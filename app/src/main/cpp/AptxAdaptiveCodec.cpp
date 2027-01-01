#include "AptxAdaptiveCodec.h"
#include "AvdtSignals.h"
#include "NativeEvents.h"
#include <algorithm>
#include <atomic>
#include <bit>
#include <chrono>
#include <cstring>
#include <mutex>
#include <string>

namespace codec {
namespace {
// 仮想関数から参照する配置は、最初のインスタンスを公開する前に一度だけ確定する。
AdaptiveLayout layout{};
std::once_flag layoutOnce;
constexpr int stereo = 2, bits24 = 2;
constexpr uint8_t rateMask = 0xf0;
constexpr uint8_t stereoMask = 0x02 | 0x04 | 0x08 | 0x20;

template<class T> T read(const uint8_t *data, size_t offset) {
  T value;
  std::memcpy(&value, data + offset, sizeof(T));
  return value;
}
template<class T> void write(uint8_t *data, size_t offset, T value) {
  std::memcpy(data + offset, &value, sizeof(T));
}

struct Rate { int flag, hz; uint8_t mask; };
constexpr Rate defaultRate{2, 48000, 0x10};
constexpr Rate losslessRate{1, 44100, 0x40};
constexpr Rate rates[]{defaultRate, {8, 96000, 0xa0}, losslessRate};

int rateFlags(uint8_t mask) {
  int flags = 0;
  for (auto rate : rates)
    if (mask & rate.mask) flags |= rate.flag;
  return flags;
}

struct PeerExtension {
  bool hasPeerExt{};
  uint8_t peerCapExtVer{};
  uint32_t peerSupFeatures{};
};

struct TransientRejection {
  uint8_t errCode{}, errParam{}, sigId{};
  uint64_t atMs{};
};
constexpr unsigned maxTransientRetries = 3;
constexpr uint64_t transientRetryWindowMs = 2000, transientRejectionLifetimeMs = 500;

std::mutex diagMutex;
AdaptiveDiagSnapshot diag{};
uint64_t lastRejectMs{};
TransientRejection pendingTransientRej{};
unsigned transientRetryCount{};
uint64_t lastTransientRetryMs{};
AdaptiveWireInfo selectedWire{};
bool selectedValid{}, selectedFromPeer{};
uint64_t selectedAtMs{};
// 診断用の受信履歴には構成要求も入るため、能力応答だけを別に保持する。
std::array<uint8_t, 256> lastCapability{};

uint64_t monotonicNowMs() {
  using namespace std::chrono;
  return duration_cast<milliseconds>(steady_clock::now().time_since_epoch()).count();
}

bool inTransientRetryWindow(uint64_t now, uint64_t since) {
  return now >= since && now - since <= transientRetryWindowMs;
}

void resetNegotiationLocked(const char *reason, bool keepSelection = false) {
  const auto prev = diag.compatLevel;
  diag.compatLevel = 0;
  ++diag.llEpoch;
  diag.llFallback = diag.llActive = false;
  diag.ullFallback = diag.ullActive = false;
  if (!keepSelection) {
    diag.negotiatedFeatures = 0;
    diag.negotiatedRateHz = 0;
    diag.negotiatedMode = 0;
    selectedValid = selectedFromPeer = false;
    selectedWire.fill(0);
    selectedAtMs = 0;
  }
  lastRejectMs = 0;
  pendingTransientRej = {};
  transientRetryCount = 0;
  lastTransientRetryMs = 0;
  if (prev) recordEvent("AD_COMPAT", "reset=%s prev=%u", reason ? reason : "reset", unsigned(prev));
}

bool useLegacyExtension(const AdaptiveDiagSnapshot &state) {
  return state.compatLevel >= 2 || (state.peerHasExt && !state.peerCapExtVer);
}

bool limitToR21(const AdaptiveDiagSnapshot &state) {
  return state.compatLevel > 0 || (state.peerHasExt && !state.peerR22Cap);
}

constexpr std::array<uint8_t, 4> setupPreference{2, 3, 3, 3};

uint32_t localFeatures(bool r22) {
  return r22 ? 0x0f000017u : 0x0f000003u;
}

uint32_t mergedFeatures(const AdaptiveDiagSnapshot &state, bool r22) {
  const auto local = localFeatures(r22 && !limitToR21(state));
  if (!state.peerHasExt) return local;
  // 先頭バイトは上位 4 ビットの和集合と下位 4 ビットの積集合を使い、残りは相手の値を維持する。
  const auto sink = state.peerSupFeatures;
  return (sink & 0xffffff00u) | ((sink | local) & 0xf0u) | ((sink & local) & 0x0fu);
}

uint8_t effectivePeerRates(uint8_t rawRates, const AdaptiveDiagSnapshot &state) {
  // 単一レートの相手では接続を優先する。
  if (limitToR21(state) && rawRates != 0x40) rawRates &= ~0x40;
  if (state.compatLevel >= 2 && (rawRates & defaultRate.mask)) rawRates &= ~0xa0;
  return rawRates;
}

const char *validate(const void *self, const uint8_t *info, AdaptiveOta &peer) {
  if (!self || !info) return "null";
  if (!parseAptxAdaptiveOta(info, peer)) return "parse";
  if (!peer.rates) return "no_rate";
  if (!(peer.modes & stereoMask)) return "no_stereo";
  return nullptr;
}

void negotiationFailure(bool config, const uint8_t *info, const char *reason) {
  std::lock_guard lock(diagMutex);
  ++(config ? diag.setConfigFail : diag.setPeerFail);
  auto &failure = config ? diag.configFailure : diag.peerFailure;
  failure.reason = reason;
  failure.losc = info ? info[0] : 0;
  failure.rates = failure.losc >= 9 ? info[9] : 0;
  failure.modes = failure.losc >= 10 ? info[10] : 0;
  recordEvent(config ? "AD_CFG" : "AD_PEER", "%s losc=%u rates=%x modes=%x",
              reason, unsigned(failure.losc), unsigned(failure.rates), unsigned(failure.modes));
}

// 末尾まで検証してから選んだ IE を返す。送信側だけは純正のコピー上限を考慮する。
template<class Byte> Byte *findAdaptiveInfo(Byte *tlv, size_t len, bool compact) {
  if (!tlv) return nullptr;
  Byte *found = nullptr;
  while (len) {
    if (len < 2) return nullptr;
    const bool codec = tlv[0] == 7;
    const size_t payload = compact && codec ? std::min<size_t>(tlv[1], avdtCodecSize - 1) : tlv[1];
    if (payload > len - 2) return nullptr;
    if (codec && isAptxAdaptiveCodecInfo(tlv + 1)) {
      if (found) return nullptr;
      found = tlv + 1;
    }
    len -= 2 + payload;
    tlv += 2 + payload;
  }
  return found;
}

PeerExtension parseExtension(const uint8_t *info) {
  if (info[0] < 18) return {};
  if (!info[18]) return {true, 0, 0};
  if (info[0] < 22) return {};
  return {true, info[18], read<uint32_t>(info, 19)};
}

// HAL は別のスレッドから呼ばれるため、交渉済みの 6 バイトを一括で公開する。
uint64_t pack(const Ttp &ttp) {
  uint64_t value = 0;
  std::memcpy(&value, ttp.data(), ttp.size());
  return value;
}
std::atomic<uint64_t> negotiatedTtp{pack(defaultTtp)};

void setFormat(uint8_t *obj, size_t offset, int flags) {
  write(obj, offset, 5);
  write(obj, offset + 4, read<int>(obj, layout.priorityOff));
  write(obj, offset + 8, flags);
  write(obj, offset + 12, bits24);
  write(obj, offset + 16, stereo);
}

// @Fexture69 さんの指摘に感謝。短い要素の末尾を越えて読まず、以前の交渉内容も残さない。
void savePeer(uint8_t *destination, const uint8_t *info) {
  const size_t n = std::min<size_t>(size_t(info[0]) + 1, avdtCodecSize);
  std::memmove(destination, info, n);
  std::memset(destination + n, 0, avdtCodecSize - n);
}

bool setPeer(void *self, const uint8_t *info) {
  AdaptiveOta peer;
  if (const auto reason = validate(self, info, peer)) {
    negotiationFailure(false, info, reason);
    return false;
  }
  auto obj = static_cast<uint8_t *>(self);
#ifdef __ANDROID__
  static_assert(sizeof(std::recursive_mutex) == 0x28);
  std::lock_guard guard(*reinterpret_cast<std::recursive_mutex *>(obj + 8));
#endif
  std::lock_guard lock(diagMutex);
  setFormat(obj, layout.selectableOff, rateFlags(effectivePeerRates(peer.rates, diag)));
  savePeer(obj + layout.peerCapsOff, info);
  ++diag.setPeerOk;
  recordEvent("AD_PEER", "rates=%x modes=%x ext=%u features=%08x", unsigned(peer.rates),
              unsigned(peer.modes), unsigned(diag.peerCapExtVer), diag.peerSupFeatures);
  return true;
}

template<bool returnsStatus>
uint8_t setConfig(void *self, const uint8_t *info, bool isCapability, uint8_t *result) {
  // 呼び出し側は戻り値の下位 8 ビットで判定する。成功時の値は ABI によって逆になる。
  constexpr uint8_t success = returnsStatus ? 0 : 1;  // A2DP_SUCCESS / true
  constexpr uint8_t invalid = returnsStatus ? 0xc1 : 0;  // A2DP_INVALID_PARAMS / false
  AdaptiveOta peer;
  if (const auto reason = result ? validate(self, info, peer) : "null") {
    negotiationFailure(true, info, reason);
    return invalid;
  }
  auto obj = static_cast<uint8_t *>(self);
#ifdef __ANDROID__
  std::lock_guard guard(*reinterpret_cast<std::recursive_mutex *>(obj + 8));
#endif
  const auto state = adaptiveDiagSnapshot();
  const bool compat = state.compatLevel > 0;
  peer.rates = effectivePeerRates(peer.rates, state);
  const auto available = rateFlags(peer.rates);
  const auto preferred = available & read<int>(obj, layout.userOff + 8);
  // 低遅延や明示指定を優先し、双方が対応する自動選択時だけ 44.1 kHz を先に試す。
  const bool preferLossless = preferred == 0 && state.qhsActive && !compat &&
      (!state.llRequested || state.llFallback) && state.peerHasExt && state.peerR22Cap &&
      (state.peerSupFeatures & 0x10u) != 0 && (available & losslessRate.flag);
  const int candidates = preferLossless ? losslessRate.flag : (preferred ? preferred : available);
  int rateHz = 0;
  for (auto rate : rates) {
    if (!(candidates & rate.flag)) continue;
    const uint8_t selected = peer.rates & rate.mask;
    if (!selected) continue;
    // 96 kHz の二つの表現を同時に設定しない。
    peer.rates = selected & 0x20 ? 0x20 : selected & static_cast<uint8_t>(-selected);
    rateHz = rate.hz;
    setFormat(obj, layout.currentOff, rate.flag);
    break;
  }
  if (!rateHz) {
    negotiationFailure(true, info, "no_match");
    return invalid;
  }
  constexpr std::array<uint8_t, 4> normalModes{0x08, 0x20, 0x02, 0x04};
  constexpr std::array<uint8_t, 4> compatModes{0x08, 0x02, 0x04, 0x20};
  for (auto mode : compat ? compatModes : normalModes) {
    if (!(peer.modes & mode)) continue;
    peer.modes = mode;
    break;
  }
  // 相手から指定された単一レートで選択可能なレート一覧を狭めない。
  if (isCapability || !read<int>(obj, layout.selectableOff + 8))
    setFormat(obj, layout.selectableOff, available);
  savePeer(obj + (isCapability ? layout.peerCapsOff : layout.peerConfigOff), info);
  auto selected = buildAptxAdaptiveOta(peer);
  write(obj, layout.localOtaOff, selected);
  std::memcpy(result, selected.data(), selected.size());
  std::lock_guard lock(diagMutex);
  negotiatedTtp = pack(peer.ttp);
  ++diag.setConfigOk;
  diag.negotiatedRateHz = rateHz;
  diag.negotiatedMode = peer.modes;
  recordEvent("AD_CFG", "hz=%d mode=%x cap=%d", rateHz, unsigned(peer.modes), int(isCapability));
  return success;
}

bool init(void *) { return true; }
// dumpsys から呼ばれる debug_codec_dump(int fd)。aptX HD 固有の情報は出力しない。
void debugDump(void *, int) {}

template<bool returnsStatus>
const uintptr_t *adaptiveMethods(uintptr_t vtable) {
  static const auto entries = [vtable] {
    auto table = layout.copyVtable(vtable);
    table[vtablePrefix + layout.setConfigSlot] = reinterpret_cast<uintptr_t>(setConfig<returnsStatus>);
    table[vtablePrefix + layout.setPeerSlot] = reinterpret_cast<uintptr_t>(setPeer);
    table[vtablePrefix + layout.initSlot] = reinterpret_cast<uintptr_t>(init);
    table[vtablePrefix + layout.debugDumpSlot] = reinterpret_cast<uintptr_t>(debugDump);
    return table;
  }();
  return entries.data() + vtablePrefix;
}

// オフロード開始前の問い合わせ専用。音声データの生成は ADSP に任せる。
struct Encoder {
  void (*initialize)(const void *, void *, void *, void *);
  void (*cleanup)(), (*reset)(), (*flush)();
  uint64_t (*interval)();
  int (*frameSize)();
  void (*send)(uint64_t);
  void (*queue)(size_t);
  void (*setCurrentEncoderInfo)(const void *);
  uint64_t (*getOverflowUnit)();
};
static_assert(sizeof(Encoder) == 10 * sizeof(void *));
}

const void *adaptiveEncoder() {
  static const Encoder encoder{
      [](const void *, void *, void *, void *) {}, [] {}, [] {}, [] {},
      []() -> uint64_t { return 20; },
      // btif_a2dp_get_peer_mtu() が実際の peer_mtu を 660 に制限しないよう、AOSPA と同じく 0 を返す。
      [] { return 0; }, [](uint64_t) {}, [](size_t) {},
      [](const void *) {}, []() -> uint64_t { return 200; }};
  return &encoder;
}

bool isAptxAdaptiveCodecInfo(const uint8_t *info) {
  return info && info[0] >= 10 && info[2] == 0xff && read<uint32_t>(info, 3) == 0xd7 &&
         read<uint16_t>(info, 7) == 0xad;
}

bool isAptxAdaptiveCapabilityInfo(const uint8_t *info) {
  // 96 kHz の 0xa0 は 2 ビットでも 1 種類のレートとして数える。
  return isAptxAdaptiveCodecInfo(info) &&
      (std::popcount(unsigned(rateFlags(info[9]))) > 1 || std::popcount(info[10] & 0x3fu) > 1);
}

// 検証済みのメディアコーデック要素を一つ受け取る。長さは実際に格納された範囲に制限する。
bool isCapabilityTlv(const uint8_t *p, size_t len) {
  if (!p || len < 4 || p[0] != 7 || (p[2] >> 4)) return false;
  const auto size = std::min<size_t>(p[1], len - 2);
  const auto multiple = [](unsigned bits) { return std::popcount(bits) > 1; };
  if (p[3] == 0 && size >= 6)
    return multiple(p[4] >> 4) || multiple(p[4] & 15) || multiple(p[5] >> 4) ||
           multiple((p[5] >> 2) & 3) || multiple(p[5] & 3);
  if (p[3] == 2 && size >= 8)
    return multiple(p[4]) || multiple(p[5] | ((p[6] & 0xf0u) << 8)) || multiple((p[6] >> 2) & 3);
  if (p[3] != 0xff || size < 9) return false;
  const auto vendor = read<uint32_t>(p, 4);
  const auto id = read<uint16_t>(p, 8);
  if ((vendor == 0x4f && id == 1) || (vendor == 0xd7 && id == 0x24))
    return multiple(p[10] >> 4) || multiple(p[10] & 15);
  if (size < 10) return false;
  if (vendor == 0x12d && id == 0xaa) return multiple(p[10] & 0x3f) || multiple(p[11] & 7);
  return isAptxAdaptiveCapabilityInfo(p + 1);
}

bool parseAptxAdaptiveOta(const uint8_t *info, AdaptiveOta &ota) {
  if (!isAptxAdaptiveCodecInfo(info)) return false;
  ota.rates = info[9] & rateMask;
  ota.modes = info[10] & 0x3f;
  ota.ttp = defaultTtp;
  // 受信した長さが 42 でも純正の領域は先頭 20 バイトしか保持しない。
  if (info[0] >= 16)
    for (size_t i = 0; i < ota.ttp.size(); ++i)
      if (info[11 + i]) ota.ttp[i] = info[11 + i];
  return true;
}

AdaptiveInfo buildAptxAdaptiveOta(const AdaptiveOta &ota) {
  AdaptiveInfo info{18, 0, 0xff, 0xd7, 0, 0, 0, 0xad, 0, ota.rates, ota.modes};
  std::copy(ota.ttp.begin(), ota.ttp.end(), info.begin() + 11);
  return info;
}

AdaptiveDiagSnapshot adaptiveDiagSnapshot() {
  std::lock_guard lock(diagMutex);
  return diag;
}

void setAptxAdaptiveQhsActive(bool enabled) {
  std::lock_guard lock(diagMutex);
  diag.qhsActive = enabled;
}

void setAptxAdaptiveLowLatency(bool enabled) {
  std::lock_guard lock(diagMutex);
  if (enabled == diag.llRequested) return;
  ++diag.llEpoch;
  ++diag.standardEpoch;
  diag.ullFallback = diag.ullActive = false;
  if (enabled) diag.llFallback = false;
  else diag.llActive = false;
  diag.llRequested = enabled;
}

void setAptxAdaptiveUltraLowLatency(bool enabled) {
  std::lock_guard lock(diagMutex);
  if (enabled == diag.ullRequested) return;
  ++diag.llEpoch;
  diag.ullRequested = enabled;
  diag.ullFallback = diag.ullActive = false;
}

bool shouldUseAptxAdaptiveLowLatency(int rateHz, uint64_t *epoch) {
  std::lock_guard lock(diagMutex);
  const bool ll = diag.latencyTier(rateHz) != AdaptiveLatencyTier::Hq;
  if (epoch) *epoch = ll ? diag.llEpoch : 0;
  return ll;
}

// 切断や設定の入れ直しより前の応答で、次の交渉を HQ に固定しない。
bool triggerAptxAdaptiveLlFallback(const char *reason, uint8_t status, uint64_t epoch) {
  std::lock_guard lock(diagMutex);
  if ((epoch && epoch != diag.llEpoch) || !diag.llRequested) return false;
  if (diag.latencyTier(48000) == AdaptiveLatencyTier::Ull) {
    diag.ullFallback = true;
    diag.ullActive = diag.llActive = false;
    ++diag.ullFallbackHits;
    ++diag.llEpoch;
    recordEvent("AD_ULL_FB", "reason=%s st=%02x", reason, unsigned(status));
    return true;
  }
  if (diag.llFallback) return true;
  diag.llFallback = true;
  diag.llActive = false;
  ++diag.llFallbackHits;
  recordEvent("AD_LL_FB", "reason=%s st=%02x", reason, unsigned(status));
  return true;
}

void noteAptxAdaptiveLlMode(uint64_t epoch) {
  std::lock_guard lock(diagMutex);
  if (epoch != diag.llEpoch) return;
  const auto tier = diag.latencyTier(48000);
  diag.llActive = tier != AdaptiveLatencyTier::Hq;
  diag.ullActive = tier == AdaptiveLatencyTier::Ull;
}

void resetAptxAdaptiveNegotiation(const char *reason) {
  std::lock_guard lock(diagMutex);
  // Adaptive だけの無効化は標準オフロードの接続状態に影響させない。
  if (!reason || std::strcmp(reason, "disabled") != 0) ++diag.standardEpoch;
  resetNegotiationLocked(reason);
}

AdaptiveAvdtRejKind classifyAptxAdaptiveAvdtRej(uint8_t errCode, uint8_t errParam, uint8_t sigId, uint8_t label) {
  using Kind = AdaptiveAvdtRejKind;
  if (errCode < 0x10 || (!sigId && !label)) return Kind::Ignore;
  // OPEN の時点では相手が既に構成を受理している。
  if (sigId == 6) return Kind::Transient;
  if (!isAvdtConfigSignal(sigId)) return Kind::Ignore;
  if (errCode == 0x12 || errCode == 0x13 || errCode == 0x14 || errCode == 0x31)
    return Kind::Transient;
  // カテゴリの指定があり、メディアコーデック以外での拒否なら構成を維持する。
  if (!isA2dpCodecError(errCode) && errParam != 0 && errParam != 0x07) return Kind::Transient;
  return Kind::CodecConfig;
}

bool shouldAbortPeerSepOnAvdtRej(uint8_t errCode, uint8_t sigId, bool, uint64_t) {
  // OPEN 拒否時だけ受理済みの構成を解放する。SEP_IN_USE への再度の ABORT は応答待ちで通信を塞ぐ。
  return sigId == 6 && errCode >= 0x10;
}

uint8_t noteAptxAdaptiveAvdtResult(bool rejected, uint8_t errCode, uint8_t errParam,
                                   uint8_t sigId, uint8_t label, uint64_t nowMs) {
  std::lock_guard lock(diagMutex);
  if (!rejected) {
    // 構成に成功しても短時間の再試行回数はリセットしない。
    pendingTransientRej = {};
    if (diag.compatLevel > 0) recordEvent("AD_COMPAT", "ok level=%u", unsigned(diag.compatLevel));
    return diag.compatLevel;
  }
  if (sigId == 6) {
    // OPEN 拒否後は ABORT の応答直後でも相手の SEP が解放中のため、即時の再構成を避ける。
    pendingTransientRej = {};
    return diag.compatLevel;
  }
  const auto kind = classifyAptxAdaptiveAvdtRej(errCode, errParam, sigId, label);
  if (kind == AdaptiveAvdtRejKind::Ignore) return diag.compatLevel;
  const auto now = nowMs ? nowMs : monotonicNowMs();
  if (kind == AdaptiveAvdtRejKind::Transient) {
    // 再試行を使い切っても構成時のリソース不足が続く場合だけ、互換設定へ進む。
    const bool persistentResourceError = isAvdtConfigSignal(sigId) && errCode == 0x81 &&
        transientRetryCount >= maxTransientRetries && inTransientRetryWindow(now, lastTransientRetryMs);
    if (!persistentResourceError) {
      pendingTransientRej = {errCode, errParam, sigId, now};
      return diag.compatLevel;
    }
  }
  pendingTransientRej = {};
  lastRejectMs = now;
  if (diag.compatLevel < 2) {
    ++diag.compatLevel;
    ++diag.llEpoch;
    diag.ullActive = diag.llActive = false;
    recordEvent("AD_COMPAT", "level=%u rej=%02x/%02x", unsigned(diag.compatLevel),
                unsigned(errCode), unsigned(errParam));
  }
  return diag.compatLevel;
}

bool consumeAptxAdaptiveTransientRetry(uint64_t nowMs) {
  std::lock_guard lock(diagMutex);
  if (!pendingTransientRej.sigId) return false;
  const auto rejection = pendingTransientRej;
  pendingTransientRej = {};
  const auto now = nowMs ? nowMs : monotonicNowMs();
  if (now < rejection.atMs || now - rejection.atMs > transientRejectionLifetimeMs) return false;
  if (!inTransientRetryWindow(now, lastTransientRetryMs)) transientRetryCount = 0;
  if (transientRetryCount >= maxTransientRetries) return false;
  ++transientRetryCount;
  lastTransientRetryMs = now;
  ++diag.transientRetryHits;
  recordEvent("AD_REJ_RETRY", "count=%u err=%02x/%02x sig=%u", transientRetryCount,
              unsigned(rejection.errCode), unsigned(rejection.errParam), unsigned(rejection.sigId));
  return true;
}

bool captureAptxAdaptivePeerTlv(const uint8_t *tlv, size_t len, uint8_t sigId, uint64_t nowMs) {
  const auto info = findAdaptiveInfo(tlv, len, false);
  if (!info) return false;
  std::lock_guard lock(diagMutex);
  ++diag.prsHits;
  const bool capability = sigId == 2 || sigId == 12;
  const auto now = nowMs ? nowMs : monotonicNowMs();
  // イヤホン主導の構成要求の直後に初回の能力応答が届くことがある。
  const bool keepSelection = capability && selectedValid && selectedFromPeer &&
      now >= selectedAtMs && now - selectedAtMs <= 5000;
  const auto rawLen = std::min<size_t>(1 + info[0], avdtAdaptiveWireSize);
  if (capability) {
    const size_t size = 1 + info[0];
    const bool changed = std::memcmp(lastCapability.data(), info, size) != 0;
    if (changed || (diag.compatLevel && now >= lastRejectMs + 15000ULL))
      resetNegotiationLocked("reconnect", keepSelection);
    if (changed) std::copy_n(info, size, lastCapability.begin());
  }
  diag.peerRawLosc = info[0];
  diag.peerRawSigId = sigId;
  diag.peerRawLen = rawLen;
  diag.peerRawBytes.fill(0);
  std::copy_n(info, diag.peerRawLen, diag.peerRawBytes.begin());
  // 能力応答に拡張がなければ、以前の接続先の機能を引き継がない。
  if (capability || info[0] >= 18) {
    const auto ext = parseExtension(info);
    if (!keepSelection && (!ext.hasPeerExt || diag.peerHasExt != ext.hasPeerExt || diag.peerCapExtVer != ext.peerCapExtVer ||
        diag.peerSupFeatures != ext.peerSupFeatures))
      diag.negotiatedFeatures = 0;
    diag.peerHasExt = ext.hasPeerExt;
    diag.peerCapExtVer = ext.peerCapExtVer;
    diag.peerSupFeatures = ext.peerSupFeatures;
    diag.peerR22Cap = diag.peerHasExt && diag.peerCapExtVer == 1 && (diag.peerSupFeatures & 0x80u) != 0;
  }
  if (isAvdtConfigSignal(sigId) && info[0] == avdtAdaptiveCodecLen) {
    std::copy_n(info, selectedWire.size(), selectedWire.begin());
    selectedValid = selectedFromPeer = true;
    selectedAtMs = now;
    diag.negotiatedFeatures = info[18] == 1 ? read<uint32_t>(info, 19) : 0;
  }
  return true;
}

static AdaptiveWireInfo makeWire(const uint8_t *compactInfo, bool isCapability, bool r22Enabled,
                                 const AdaptiveDiagSnapshot &state) {
  AdaptiveOta ota;
  if (!parseAptxAdaptiveOta(compactInfo, ota)) return {};
  const bool allowR22 = r22Enabled && !limitToR21(state);
  const bool allowLosslessCap = allowR22 && state.qhsActive;
  uint32_t features = localFeatures(allowR22);
  if (isCapability && !allowLosslessCap) {
    // 相手主導の 44.1 kHz Lossless 選択を防ぐ。単一レートの広告は空にしない。
    if (ota.rates != losslessRate.mask) ota.rates &= ~losslessRate.mask;
    features &= ~0x10u;
  }
  AdaptiveWireInfo wire{avdtAdaptiveCodecLen, 0, 0xff, 0xd7, 0, 0, 0, 0xad, 0, ota.rates, ota.modes};
  std::copy(ota.ttp.begin(), ota.ttp.end(), wire.begin() + 11);
  if (!isCapability) {
    if (useLegacyExtension(state)) {
      wire[18] = 0;
      wire[19] = 0xaa;
      return wire;
    }
    features = mergedFeatures(state, r22Enabled);
    // 能力広告と異なり、構成要求で Lossless を選べるのは 44.1 kHz の R2.2 だけ。
    if (!(ota.rates & losslessRate.mask) || !allowR22) features &= ~0x10u;
  }
  wire[18] = 1;
  write(wire.data(), 19, features);
  write(wire.data(), 23, setupPreference);
  wire[28] = 0xaa;
  return wire;
}

static AdaptiveWireInfo buildWireLocked(const uint8_t *compactInfo, bool isCapability, bool r22Enabled) {
  auto wire = makeWire(compactInfo, isCapability, r22Enabled, diag);
  if (!isCapability && wire[0]) diag.negotiatedFeatures = wire[18] == 1 ? read<uint32_t>(wire.data(), 19) : 0;
  return wire;
}

AdaptiveWireInfo buildAptxAdaptiveWireOta(const uint8_t *compactInfo, bool isCapability, bool r22Enabled) {
  std::lock_guard lock(diagMutex);
  return buildWireLocked(compactInfo, isCapability, r22Enabled);
}

static AdaptiveWireInfo offloadWireLocked(bool r22Enabled) {
  if (selectedValid && selectedWire[0] == avdtAdaptiveCodecLen && isAptxAdaptiveCodecInfo(selectedWire.data()))
    return selectedWire;
  // 送受信を観測できなかった場合だけ、交渉済みの値から診断状態を変更せずに再構築する。
  if (!diag.negotiatedMode) return {};
  for (auto rate : rates) {
    if (rate.hz != diag.negotiatedRateHz) continue;
    AdaptiveOta ota{uint8_t(rate.hz == 96000 ? 0x20 : rate.mask), diag.negotiatedMode};
    const auto packed = negotiatedTtp.load();
    std::memcpy(ota.ttp.data(), &packed, ota.ttp.size());
    return makeWire(buildAptxAdaptiveOta(ota).data(), false, r22Enabled, diag);
  }
  return {};
}

size_t buildQtiAptxAdaptiveOffloadStart(const uint8_t *stdCmd, size_t stdLen, uint8_t *outCmd,
                                      size_t outCap, bool r22Enabled, uint64_t *llEpoch,
                                      const uint8_t *compactInfo) {
  if (!stdCmd || stdLen != 57 || stdCmd[0] != 1 || !outCmd || outCap < 66) return 0;
  const auto mtu = read<uint16_t>(stdCmd, 23);
  if (mtu > 65523) return 0;
  std::lock_guard lock(diagMutex);
  auto wire = offloadWireLocked(r22Enabled);
  if (!wire[0]) {
    // 交渉履歴が消えた場合だけ、今回の START で選択された単一構成から復元する。
    if (!isAptxAdaptiveCodecInfo(compactInfo) || isAptxAdaptiveCapabilityInfo(compactInfo) ||
        !(compactInfo[9] & rateMask) || !(compactInfo[10] & stereoMask)) return 0;
    wire = makeWire(compactInfo, false, r22Enabled, diag);
  }
  if (wire[0] != avdtAdaptiveCodecLen || !isAptxAdaptiveCodecInfo(wire.data())) return 0;
  const auto rate = wire[9] & 0xf0;
  uint8_t cmd[66]{0x0a, 10, 0, 10, 0, 0, 0, stdCmd[7], 2};
  cmd[9] = rate == 0x40 ? 1 : (rate == 0x20 || rate == 0x80 || rate == 0xa0) ? 8 : 2;
  std::memcpy(cmd + 11, stdCmd + 19, 4);
  write(cmd, 15, static_cast<uint16_t>(mtu + 12));
  cmd[17] = 1;
  const auto tier = diag.latencyTier(rate == 0x10 ? 48000 : 0);
  const bool useLl = tier != AdaptiveLatencyTier::Hq;
  cmd[20] = tier == AdaptiveLatencyTier::Ull ? 40 : useLl ? 50 : 150;
  if (llEpoch) *llEpoch = useLl ? diag.llEpoch : 0;
  std::copy(wire.begin(), wire.end(), cmd + 22);
  std::memcpy(outCmd, cmd, sizeof(cmd));
  return sizeof(cmd);
}

bool expandAptxAdaptiveAvdtTlv(uint8_t *start, uint8_t **endPtr, size_t maxTotalBytes, bool r22Enabled) {
  const auto fail = [r22Enabled](const char *reason, unsigned losc = 0, int cap = -1) {
    std::lock_guard lock(diagMutex);
    ++diag.bldFail;
    diag.bldReason = reason;
    recordEvent("AVDT_BLD", "codec=aptX-AD losc=%u expanded=0 r22=%d cap=%d error=%s",
                losc, int(r22Enabled), cap, reason);
    return false;
  };
  if (!start || !endPtr || !*endPtr || *endPtr < start) return fail("bad_args");
  const size_t len = *endPtr - start;
  if (len > maxTotalBytes) return fail("too_large");
  const auto info = findAdaptiveInfo(start, len, true);
  if (!info) return fail("bad_tlv");
  const size_t oldSize = 1 + std::min<size_t>(info[0], avdtCodecSize - 1);
  const size_t growth = avdtAdaptiveWireSize - oldSize;
  const bool isCap = isAptxAdaptiveCapabilityInfo(info);
  if (growth > maxTotalBytes - len) return fail("overflow", info[0], isCap);
  // リセットと送信設定の公開が前後しないよう、機能ビットと全体を同時に更新する。
  std::lock_guard lock(diagMutex);
  const auto wire = buildWireLocked(info, isCap, r22Enabled);
  auto tail = info + oldSize;
  std::memmove(tail + growth, tail, *endPtr - tail);
  std::memcpy(info, wire.data(), wire.size());
  *endPtr += growth;
  if (!isCap) {
    selectedWire = wire;
    selectedValid = true;
    selectedFromPeer = false;
    selectedAtMs = monotonicNowMs();
  }
  ++diag.bldHits;
  diag.txRawLen = wire.size();
  diag.txRawBytes = wire;
  recordEvent("AVDT_BLD", "codec=aptX-AD losc=%u expanded=1 r22=%d cap=%d features=%08x",
              unsigned(wire[0]), int(r22Enabled), int(isCap), read<uint32_t>(wire.data(), 19));
  return true;
}

const AdaptiveInfo &aptxAdaptiveSourceCaps() {
  // 送信側の登録時には交渉前の全対応レートとチャンネルモードを通知する。
  static const auto caps = buildAptxAdaptiveOta({rateMask, stereoMask});
  return caps;
}

bool aptxAdaptiveCodecTypeEquals(const uint8_t *a, const uint8_t *b) {
  if (!isAptxAdaptiveCodecInfo(a) || !isAptxAdaptiveCodecInfo(b)) return false;
  const auto isCaps = [](const uint8_t *info) {
    // SEP 照合では 96 kHz の両ビット（0xa0）だけを持つ場合も能力として扱う。
    return isAptxAdaptiveCapabilityInfo(info) || std::popcount(unsigned(info[9] & rateMask)) > 1;
  };
  if (isCaps(a) || isCaps(b)) return true;
  return aptxAdaptiveCodecEquals(a, b);
}

bool aptxAdaptiveCodecEquals(const uint8_t *a, const uint8_t *b) {
  if (!isAptxAdaptiveCodecInfo(a) || !isAptxAdaptiveCodecInfo(b)) return false;
  return a[9] == b[9] && a[10] == b[10];
}

int adaptiveSampleRate(const uint8_t *info) {
  if (!isAptxAdaptiveCodecInfo(info)) return -1;
  for (auto rate : rates)
    if (info[9] & rate.mask) return rate.hz;
  return -1;
}

void *createAptxAdaptive(int priority, AdaptiveAllocator allocate, uintptr_t constructor,
                         uintptr_t vtable, bool setConfigReturnsStatus, const AdaptiveLayout &verified) {
  if (!allocate || !constructor || !vtable || !verified.valid()) return nullptr;
  std::call_once(layoutOnce, [&] { layout = verified; });
  if (layout != verified) return nullptr;
  using LegacyConstructor = void (*)(void *, int, const std::string &, int);
  using Constructor = void (*)(void *, int, uint64_t, const std::string &, int);
  const auto methods = setConfigReturnsStatus ? adaptiveMethods<true>(vtable)
                                              : adaptiveMethods<false>(vtable);
  auto obj = static_cast<uint8_t *>(allocate(layout.objectSize));
  if (!obj) return nullptr;
  std::memset(obj, 0, layout.objectSize);
  // 純正の基底コンストラクタが再帰ミューテックスと短い文字列を構築する。
  try {
    if (layout.baseCtorHasCodecId)
      reinterpret_cast<Constructor>(constructor)(obj, 5, adaptiveCodecId, adaptiveName, priority);
    else
      reinterpret_cast<LegacyConstructor>(constructor)(obj, 5, adaptiveName, priority);
  } catch (...) {
    // libbluetooth_jni.so 側の確保領域は別アロケータの ::operator delete で解放しない。
    // 例外時はヒープ破壊を避けるためリークを許容する。
    throw;
  }
  write(obj, 0, methods);
  setFormat(obj, layout.currentOff, defaultRate.flag);
  setFormat(obj, layout.capabilityOff, rateFlags(rateMask));
  write(obj, layout.localOtaOff, buildAptxAdaptiveOta({defaultRate.mask, stereo}));
  return obj;
}

bool buildAptxAdaptiveHalConfig(const uint8_t *config, uint8_t *hal, AdaptiveAllocator allocate,
                                bool r22Enabled) {
  const auto fail = [](const char *reason, int tag = 0) {
    std::lock_guard lock(diagMutex);
    ++diag.halCfgFail;
    diag.halCfgReason = reason;
    diag.halTag = tag;
    recordEvent("AD_HAL_CFG", "%s tag=%d", reason, tag);
    return false;
  };
  if (!config || !hal || !allocate || read<int>(config, 0x20) != 5) return fail("bad_args");
  const int tag = read<int>(hal, 0x58);
  if (tag != 0 && tag != -1) return fail("bad_tag", tag);
  auto rate = defaultRate;
  for (auto entry : rates)
    if (entry.flag == read<int>(config, 0x28)) rate = entry;
  auto mtu = read<uint16_t>(config, 0);
  auto bitrate = read<uint32_t>(config, 8);
  const int effectiveMtu = mtu ? int(mtu) : 660;
  // btaudio_offload_if.so の aptx_mode |= (sink_cap[0] << 8) | sink_cap[1] は Qualcomm R2.1/R2.2 の正規手順。
  // ADSP の aptx_adaptive_enc_module.so.1 も sinkCapability[0..10] を先頭からそのまま読む。
  std::array<uint8_t, 11> sinkCaps{};
  const auto state = adaptiveDiagSnapshot();
  // QTI の HAL はデュアルモノ以外をジョイントステレオとして受け取る。
  const int channelMode = state.negotiatedMode == 0x04 ? 2 : 0;
  uint32_t halFeatures = 0;
  if (!useLegacyExtension(state)) {
    sinkCaps[0] = 1;
    // @Fexture69 さんの指摘に感謝。R2.2 を切った後に前回の交渉結果を流用しない。
    halFeatures = r22Enabled && state.negotiatedFeatures
        ? state.negotiatedFeatures : mergedFeatures(state, r22Enabled);
    // HAL の再構成が先行した場合も、前のレートの Lossless 設定を渡さない。
    if (rate.hz != 44100 || !r22Enabled || limitToR21(state)) halFeatures &= ~0x10u;
    write(sinkCaps.data(), 1, halFeatures);
    write(sinkCaps.data(), 5, setupPreference);
    sinkCaps[9] = 0x00;
    sinkCaps[10] = 0xaa;
  }
  uint8_t *data;
  try { data = static_cast<uint8_t *>(allocate(sinkCaps.size())); }
  catch (...) { return fail("alloc_fail", tag); }
  if (!data) return fail("alloc_fail", tag);
  std::memcpy(data, sinkCaps.data(), sinkCaps.size());
  // 途中で失敗しても元の共用体に触れない。ベクターの所有権は純正の破棄処理に渡す。
  std::memset(hal, 0, 96);
  write(hal, 0, 8);
  write(hal, 4, bitrate ? bitrate : (rate.hz == 44100 ? 1200000u : 420000u));
  write(hal, 8, effectiveMtu);
  write(hal, 0x18, rate.hz);
  write(hal, 0x1c, channelMode);
  hal[0x20] = adaptivePcmBits;
  std::lock_guard lock(diagMutex);
  const auto tier = diag.latencyTier(rate.hz);
  const bool useLl = tier != AdaptiveLatencyTier::Hq;
  const bool ull = tier == AdaptiveLatencyTier::Ull;
  const auto mode = ull ? 0x4000u : useLl ? 0x2000u : 0x1000u;
  write(hal, 0x24, mode);
  write(hal, 0x28, ull ? Ttp{10, 20, 20, 50, 20, 50} :
        useLl ? Ttp{10, 25, 20, 50, 20, 50} : Ttp{20, 50, 20, 50, 20, 50});
  // オフロード側が最上位ビットを反転して復元するのは TTP だけ。
  const auto packed = negotiatedTtp.load();
  Ttp ttp{};
  std::memcpy(ttp.data(), &packed, ttp.size());
  for (size_t i = 0; i < ttp.size(); ++i) hal[0x2e + i] = static_cast<uint8_t>(ttp[i] ^ 0x80u);
  write(hal, 0x38, 255);
  write(hal, 0x40, data);
  write(hal, 0x48, data + sinkCaps.size());
  write(hal, 0x50, data + sinkCaps.size());
  write(hal, 0x58, 4);
  diag.llActive = useLl;
  diag.ullActive = ull;
  diag.halChannelMode = channelMode;
  diag.halFeatures = halFeatures;
  diag.halCapExtVer = sinkCaps[0];
  recordEvent("AD_HAL_CFG", "hz=%d ch=%d mtu=%d tag=%d ver=%u features=%08x mode=%x",
              rate.hz, channelMode, effectiveMtu, tag, unsigned(sinkCaps[0]), halFeatures, mode);
  return true;
}
}
