#include "ElfScanner.h"
#include "AptxAdaptiveCodec.h"
#include "NativeHookApi.h"
#include "AacSinkDecoder.h"
#include "SinkCodecPolicy.h"
#include <algorithm>
#ifdef __ANDROID__
#include <android/api-level.h>
#include <sys/system_properties.h>
#endif
#include <atomic>
#include <cstdio>
#include <cstring>
#include <jni.h>
#include <new>
#include <sys/mman.h>
#include <unistd.h>

using namespace codec;

namespace {
using Support = bool (*)(int);
using SinkSupported = uint8_t (*)(const uint8_t *);
using GetDecoder = const A2dpDecoderInterface *(*)(const uint8_t *);
using Create = void *(*)(int, int);
using Alloc = void *(*)(size_t);
using SinkCtor = void (*)(void *, int);
using Update = void (*)(void *);
using GetInterface = const void *(*)(int);

std::atomic<bool> masterEnabled{}, unlockAptxHd{}, unlockLhdcv5{}, unlockOpus{}, offloadAptxHd{};
std::atomic<bool> unlockSinkOpus{}, unlockSinkAac{};
std::atomic<int32_t> opusPriority{4501};
std::atomic<uint64_t> hdHits{}, lhdcHits{}, opusHits{}, priorityHits{}, halHits{};
std::atomic<uint64_t> sinkOpusHits{}, sinkAacHits{}, sinkAacDecoderHits{}, sinkAacCtorHits{};
std::atomic<uint64_t> sinkCodecHits{};
std::atomic<Support> originalSupport{};
std::atomic<SinkSupported> originalSinkSupported{};
std::atomic<GetDecoder> originalGetDecoder{};
std::atomic<Create> originalCreate{};
std::atomic<Update> originalUpdate{};
std::atomic<InstallHook> installHook{};
std::atomic<RemoveHook> removeHook{};
std::atomic<bool> ready{}, examined{}, busy{}, pending{};
std::atomic<const char *> state{"waiting_api"};
Image image{};
Targets targets{};

bool enabled() { return ready.load() && masterEnabled.load(); }

std::atomic<bool> unlockAptxAdaptive{false}, aptxAdReady{false}, adaptiveExamined{false};
std::atomic<uint64_t> aptxAdHits{}, aptxAdHalHits{}, aptxAdOffloadHits{};
std::atomic<uint64_t> aptxAdInitHits{}, aptxAdEqualsHits{}, aptxAdLosslessHits{};
std::atomic<int> aptxAdRate{0};
AptxAdaptiveTargets adaptive{};
using Info = const uint8_t *;
using IntQuery = int (*)(Info);
using Valid = bool (*)(Info);
std::atomic<IntQuery> originalIndex{}, originalBit{}, originalRate{}, originalDepth{}, originalChannels{};
std::atomic<Valid> originalSourceValid{}, originalPeerValid{};
std::atomic<bool (*)(bool, Info)> originalRtp{};
std::atomic<bool (*)(Info, Info)> originalVendorCodecTypeEquals{}, originalA2dpCodecEquals{};
std::atomic<bool (*)(int, uint8_t *)> originalVendorInitCodecConfig{};
std::atomic<bool (*)(Info, void *, uint16_t)> originalHeader{};
std::atomic<const void *(*)(Info)> originalEncoder{};
std::atomic<bool (*)(uint8_t *)> originalAdjust{};
std::atomic<const char *(*)(Info)> originalName{};
std::atomic<bool (*)(Info, uint8_t *)> originalHalConfig{};
std::atomic<void (*)(void *, void *)> originalOffload{};
std::atomic<uint8_t (*)(void *, Info, uint16_t, uint8_t *, uint8_t)> originalAvdtPrs{};
std::atomic<void (*)(uint8_t **, const void *)> originalAvdtBld{};
using SetconfigHandler = void (*)(void *, Info);
std::atomic<SetconfigHandler> originalAvdtRej{}, originalAvdtRsp{};
std::atomic<uint64_t> avdtRejHits{}, avdtRspHits{};
std::atomic<uint16_t> avdtLastRejection{};
thread_local bool g_inOffloadStart{};

bool adaptiveEnabled() { return enabled() && unlockAptxAdaptive && aptxAdReady; }
bool adaptiveInfo(Info info) { return adaptiveEnabled() && isAptxAdaptiveCodecInfo(info); }

// 登録中は元関数が未公開の場合がある。失敗時は追加経路を使わない。
template<class F, class... Args> auto delegate(const std::atomic<F> &slot, Args... args) {
  auto original = slot.load();
  return original ? original(args...) : decltype(original(args...)){};
}

uint8_t avdtMsgPrsCfgHook(void *cfg, Info p, uint16_t len, uint8_t *elem, uint8_t sigId) {
  if (adaptiveEnabled()) captureAptxAdaptivePeerTlv(p, len, sigId);
  return delegate(originalAvdtPrs, cfg, p, len, elem, sigId);
}

bool adaptiveR22Enabled() {
#ifdef __ANDROID__
  char value[PROP_VALUE_MAX]{};
  __system_property_get("persist.vendor.qcom.bluetooth.aptxadaptiver2_2_support", value);
  return std::strcmp(value, "true") == 0;
#else
  return false;
#endif
}

void avdtMsgBldCfgHook(uint8_t **p, const void *cfg) {
  auto original = originalAvdtBld.load();
  if (!original) return;
  auto start = p ? *p : nullptr;
  original(p, cfg);
  // 送信バッファのヘッダー領域を除き、純正が今回書いた TLV 部分だけを展開する。
  if (start && adaptiveEnabled()) expandAptxAdaptiveAvdtTlv(start, p, 512, adaptiveR22Enabled());
}

void avdtSetconfigRejHook(void *scb, Info data) {
  if (adaptiveEnabled()) {
    ++avdtRejHits;
    // エラーと対象パラメータは別の応答と混ざらないように一括で公開する。
    if (data) avdtLastRejection = (uint16_t(data[0]) << 8) | data[1];
  }
  if (auto original = originalAvdtRej.load()) original(scb, data);
}

void avdtSetconfigRspHook(void *scb, Info data) {
  if (adaptiveEnabled()) ++avdtRspHits;
  if (auto original = originalAvdtRsp.load()) original(scb, data);
}

void btaAvVendorOffloadStartHook(void *control, void *data) {
  struct Scope {
    bool saved = g_inOffloadStart;
    Scope() { g_inOffloadStart = true; }
    ~Scope() { g_inOffloadStart = saved; }
  } scope;
  if (auto original = originalOffload.load()) original(control, data);
}

int vendorSourceCodecIndexHook(Info info) {
  if (!adaptiveInfo(info)) return delegate(originalIndex, info);
  if (!g_inOffloadStart) return 5;
  // コントローラに渡すフレーム形式の選択時だけ aptX HD と同じ番号を使う。
  ++aptxAdOffloadHits;
  return 3;
}

bool sourceValid(Info info) { return adaptiveInfo(info) || delegate(originalSourceValid, info); }
bool peerValid(Info info) { return adaptiveInfo(info) || delegate(originalPeerValid, info); }
bool usesRtp(bool protection, Info info) {
  return adaptiveInfo(info) || delegate(originalRtp, protection, info);
}
bool vendorCodecTypeEquals(Info a, Info b) {
  // ローカル SEP の検索では送信能力と交渉済み設定を照合するため、種別だけを比較する。
  const bool left = adaptiveInfo(a);
  const bool right = adaptiveInfo(b);
  if (left || right) return left && right;
  return delegate(originalVendorCodecTypeEquals, a, b);
}
bool vendorInitCodecConfigHook(int index, uint8_t *config) {
  if (!adaptiveEnabled() || index != 5) return delegate(originalVendorInitCodecConfig, index, config);
  if (!config) return false;
  // AvdtpSepConfig の先頭にある codec_info だけを書き換える。
  const auto &caps = aptxAdaptiveSourceCaps();
  std::memcpy(config, caps.data(), caps.size());
  ++aptxAdInitHits;
  return true;
}
bool a2dpCodecEqualsHook(Info a, Info b) {
  if (!adaptiveInfo(a) || !isAptxAdaptiveCodecInfo(b)) return delegate(originalA2dpCodecEquals, a, b);
  ++aptxAdEqualsHits;
  return aptxAdaptiveCodecEquals(a, b);
}
bool buildHeader(Info info, void *buffer, uint16_t frames) {
  return adaptiveInfo(info) || delegate(originalHeader, info, buffer, frames);
}
const void *getEncoder(Info info) {
  return adaptiveInfo(info) ? adaptiveEncoder() : delegate(originalEncoder, info);
}
bool adjust(uint8_t *info) { return adaptiveInfo(info) || delegate(originalAdjust, info); }
int bigDataBit(Info info) { return adaptiveInfo(info) ? 2048 : delegate(originalBit, info); }
const char *codecName(Info info) {
  return adaptiveInfo(info) ? adaptiveName : delegate(originalName, info);
}
int trackRate(Info info) {
  return adaptiveInfo(info) ? adaptiveSampleRate(info) : delegate(originalRate, info);
}
int trackDepth(Info info) { return adaptiveInfo(info) ? adaptivePcmBits : delegate(originalDepth, info); }
int trackChannels(Info info) { return adaptiveInfo(info) ? 2 : delegate(originalChannels, info); }

bool a2dpCodecToHalConfigHook(Info config, uint8_t *hal) {
  if (adaptiveEnabled() && config && hal) {
    int type;
    std::memcpy(&type, config + 0x20, sizeof(type));
    if (type == 5) {
      if (!buildAptxAdaptiveHalConfig(config, hal, reinterpret_cast<Alloc>(adaptive.aptxAlloc)))
        return false;
      ++aptxAdHalHits;
      int sampleRateHz;
      std::memcpy(&sampleRateHz, hal + 0x18, sizeof(sampleRateHz));
      aptxAdRate = sampleRateHz;
      if (sampleRateHz == 44100) ++aptxAdLosslessHits;
      return true;
    }
  }
  return delegate(originalHalConfig, config, hal);
}

bool hasAacSinkCtor() {
  return targets.sinkAacIndex >= 0 && targets.aacSinkAlloc && targets.aacSinkCtor && targets.aacSinkSize;
}

// 登録完了後も、受信判定・デコーダ・生成経路がすべて揃うまでは AAC を開放しない。
bool hasAacSinkPath() {
  return targets.getDecoder && targets.sinkSupported && hasAacSinkCtor();
}

bool supported(int index) noexcept {
  if (enabled()) {
    if (index == 5 && unlockAptxAdaptive && aptxAdReady) {
      ++aptxAdHits;
      return true;
    }
    if (index == 3 && unlockAptxHd) {
      ++hdHits;
      return true;
    }
    if (index == 7 && targets.hasLhdcv5Gate && unlockLhdcv5) {
      ++lhdcHits;
      return true;
    }
    if (index == 6 && unlockOpus) {
      ++opusHits;
      return true;
    }
    if (targets.sinkAacIndex >= 0 && index == targets.sinkAacIndex && unlockSinkAac) {
      if (!hasAacSinkPath())
        return false;
      ++sinkAacHits;
      return true;
    }
    if (targets.sinkOpusIndex >= 0 && index == targets.sinkOpusIndex && unlockSinkOpus) {
      ++sinkOpusHits;
      return true;
    }
  }
  try {
    auto original = originalSupport.load();
    return original && original(index);
  } catch (...) {
    return false;
  }
}

uint8_t sinkCodecSupported(const uint8_t *info) noexcept {
  if (enabled() && ((unlockSinkOpus && targets.sinkOpusIndex >= 0 && isOpusSinkCodecInfo(info)) ||
                    (unlockSinkAac && hasAacSinkPath() && isAacSinkCodecInfo(info)))) {
    ++sinkCodecHits;
    return 0;
  }
  // SBC、他社のベンダー形式、無効な入力はすべて純正に委ねる。
  try {
    if (auto original = originalSinkSupported.load())
      return original(info);
  } catch (...) {
  }
  // 登録途中で元関数がまだ使えない場合や例外時は許可しない。
  return 0xc2;
}

const A2dpDecoderInterface *getDecoderInterface(const uint8_t *info) noexcept {
  if (enabled() && unlockSinkAac && hasAacSinkPath() && isAacSinkCodecInfo(info)) {
    ++sinkAacDecoderHits;
    return aacSinkDecoderInterface();
  }
  try {
    if (auto original = originalGetDecoder.load())
      return original(info);
  } catch (...) {
  }
  return nullptr;
}

void *createCodec(int index, int priority) noexcept {
  if (index == 6 && priority == -1 && enabled() && unlockOpus) {
    priority = opusPriority.load();
    ++priorityHits;
  }
  void *obj = nullptr;
  try {
    // インラインの拒否分岐を通過した場合も、無効な番号を純正の生成処理に渡さない。
    const bool inlined = targets.inlineGates();
    if (inlined && index == 3) {
      if (!enabled() || !unlockAptxHd) return nullptr;
      ++hdHits;
    }
    const bool useAdaptive = index == 5 && adaptiveEnabled();
    if (inlined && index == 5 && !useAdaptive) return nullptr;
    if (useAdaptive) {
      if (inlined) ++aptxAdHits;
#ifdef __ANDROID__
      // 実行端末の API レベルで setCodecConfig の戻り値を切り替える。
      const bool setConfigReturnsStatus = android_get_device_api_level() >= 35;
#else
      constexpr bool setConfigReturnsStatus = true;
#endif
      return createAptxAdaptive(priority, reinterpret_cast<Alloc>(adaptive.aptxAlloc),
                                adaptive.a2dpCodecConfigCtor, adaptive.aptxHdVtable,
                                setConfigReturnsStatus, adaptive.layout);
    }
    auto original = originalCreate.load();
    if (!original)
      return nullptr;
    auto result = original(index, priority);
    // 独立した対応判定がない世代は生成成功時に登録数を記録する。
    if (inlined && result && enabled()) {
      if (index == 6 && unlockOpus) ++opusHits;
      if (index == targets.sinkOpusIndex && unlockSinkOpus) ++sinkOpusHits;
      if (index == targets.sinkAacIndex && unlockSinkAac && hasAacSinkPath()) ++sinkAacHits;
    }
    if (result || !enabled() || !unlockSinkAac || !hasAacSinkPath() ||
        index != targets.sinkAacIndex)
      return result;

    // 純正の init() が失敗した場合のみ、同じ確保関数とコンストラクタで再生成する。
    obj = reinterpret_cast<Alloc>(targets.aacSinkAlloc)(targets.aacSinkSize);
    if (!obj)
      return nullptr;
    reinterpret_cast<SinkCtor>(targets.aacSinkCtor)(obj, priority);
    if (inlined) ++sinkAacHits;
    ++sinkAacCtorHits;
    return obj;
  } catch (...) {
    if (obj)
      ::operator delete(obj);
    return nullptr;
  }
}

void updateHal(void *info) noexcept {
  try {
    auto original = originalUpdate.load();
    if (!original)
      return;
    original(info);
    if (!enabled() || !unlockAptxHd || !offloadAptxHd || !targets.getInterface || !targets.halInfo)
      return;
    const auto iface =
        reinterpret_cast<Address>(reinterpret_cast<GetInterface>(targets.getInterface)(3));
    if (!iface || !image.canRead(iface, 0x40 + sizeof(Address)))
      return;
    Address callback;
    std::memcpy(&callback, reinterpret_cast<const void *>(iface + 0x40), sizeof(callback));
    if (!image.isCode(callback))
      return;
    reinterpret_cast<Update>(callback)(reinterpret_cast<void *>(targets.halInfo));
    ++halHits;
  } catch (...) {
    // 追加経路の失敗は純正の処理結果に影響させない。
  }
}

struct Transaction {
  void *installed[AptxAdaptiveTargets::hookCount]{};
  size_t count{};

  template <class F, class G> bool add(Address address, F replacement, std::atomic<G> &original) {
    if (!address)
      return true;
    if (count == std::size(installed)) return false;
    void *backup = nullptr;
    auto entry = reinterpret_cast<void *>(address);
    if (installHook.load()(entry, reinterpret_cast<void *>(replacement), &backup) != 0)
      return false;
    installed[count++] = entry;
    if (!backup || backup == entry)
      return false;
    original.store(reinterpret_cast<G>(backup));
    return true;
  }

  void rollback() noexcept {
    // 解除に失敗した場合も有効化せず、残った入口は純正へ委譲する。
    while (count) {
      auto entry = installed[--count];
      try {
        removeHook.load()(entry);
      } catch (...) {
      }
    }
  }
};

// 診断フックごとに登録を完結させ、失敗時はその入口だけを元に戻す。
void installSetconfigDiagnostic(Address address, SetconfigHandler hook, std::atomic<SetconfigHandler> &original,
                                const Transaction &required) noexcept {
  if (!address) return;
  for (size_t i = 0; i < required.count; ++i)
    if (required.installed[i] == reinterpret_cast<void *>(address)) return;
  for (auto core : {targets.supported, targets.create, targets.update, targets.sinkSupported, targets.getDecoder})
    if (address == core) return;
  Transaction tx{};
  try {
    if (tx.add(address, hook, original)) return;
  } catch (...) {
  }
  tx.rollback();
}

void installAdaptiveHooks(const AptxAdaptiveTargets &t) noexcept {
  if (!t.complete()) return;
  Transaction tx{};
  try {
    if (tx.add(t.vendorSourceCodecIndex, vendorSourceCodecIndexHook, originalIndex) &&
        tx.add(t.vendorIsSourceCodecValid, sourceValid, originalSourceValid) &&
        tx.add(t.vendorIsPeerSinkCodecValid, peerValid, originalPeerValid) &&
        tx.add(t.vendorUsesRtpHeader, usesRtp, originalRtp) &&
        tx.add(t.vendorCodecEquals, vendorCodecTypeEquals, originalVendorCodecTypeEquals) &&
        tx.add(t.vendorBuildCodecHeader, buildHeader, originalHeader) &&
        tx.add(t.vendorGetEncoderInterface, getEncoder, originalEncoder) &&
        tx.add(t.vendorAdjustCodec, adjust, originalAdjust) &&
        tx.add(t.vendorGetCodecBitForBigdata, bigDataBit, originalBit) &&
        tx.add(t.codecName, codecName, originalName) &&
        tx.add(t.getTrackSampleRate, trackRate, originalRate) &&
        tx.add(t.getTrackBitsPerSample, trackDepth, originalDepth) &&
        tx.add(t.getTrackChannelCount, trackChannels, originalChannels) &&
        tx.add(t.a2dpCodecToHalConfig, a2dpCodecToHalConfigHook, originalHalConfig) &&
        tx.add(t.btaAvVendorOffloadStart, btaAvVendorOffloadStartHook, originalOffload) &&
        tx.add(t.vendorInitCodecConfig, vendorInitCodecConfigHook, originalVendorInitCodecConfig) &&
        tx.add(t.a2dpCodecEquals, a2dpCodecEqualsHook, originalA2dpCodecEquals) &&
        tx.add(t.avdtMsgPrsCfg, avdtMsgPrsCfgHook, originalAvdtPrs) &&
        tx.add(t.avdtMsgBldCfg, avdtMsgBldCfgHook, originalAvdtBld) &&
        tx.count == AptxAdaptiveTargets::hookCount) {
      aptxAdReady = true;
      if (t.avdtSetconfigRej != t.avdtSetconfigRsp) {
        installSetconfigDiagnostic(t.avdtSetconfigRej, avdtSetconfigRejHook, originalAvdtRej, tx);
        installSetconfigDiagnostic(t.avdtSetconfigRsp, avdtSetconfigRspHook, originalAvdtRsp, tx);
      }
      return;
    }
  } catch (...) {
  }
  tx.rollback();
}

// 無効時は探索も登録もしない。起動後の初回有効化でも既存フックは再登録しない。
void attemptAdaptive() noexcept {
  if (!enabled() || !targets.create || !unlockAptxAdaptive || adaptiveExamined) return;
  adaptive = resolveAptxAdaptive(image, targets);
  adaptiveExamined = true;
  installAdaptiveHooks(adaptive);
}

// 二つの分岐を同じ保護範囲で処理し、途中で失敗した場合は両方とも元に戻す。
using Protect = int (*)(void *, size_t, int);
bool patchInlineGates(const Image &im, const Targets &t, Protect protect = mprotect) noexcept {
  const auto hd = t.inlineAptxHdPatch, lc3 = t.inlineLc3Patch;
  const auto first = std::min(hd, lc3), last = std::max(hd, lc3);
  const auto pageSize = sysconf(_SC_PAGESIZE);
  if (!t.inlineGates() || pageSize <= 0 || first == last || last - first > 0x200 ||
      !im.isCode(first) || !im.isCode(last)) return false;
  const auto page = first - first % pageSize;
  auto memory = reinterpret_cast<void *>(page);
  const auto length = (1 + (last - page) / pageSize) * pageSize;
  auto a = reinterpret_cast<uint32_t *>(hd), b = reinterpret_cast<uint32_t *>(lc3);
  const auto rx = PROT_READ | PROT_EXEC;
  if (protect(memory, length, rx | PROT_WRITE) != 0) return false;
  const auto flush = [&] {
    __builtin___clear_cache(reinterpret_cast<char *>(first), reinterpret_cast<char *>(last + 4));
  };
  // 他の変更と競合した場合はその命令を上書きしない。
  const auto swap = [](uint32_t *p, uint32_t before, uint32_t after) {
    return __atomic_compare_exchange_n(p, &before, after, false, __ATOMIC_SEQ_CST, __ATOMIC_SEQ_CST);
  };
  if (swap(a, t.inlineAptxHdOriginal, t.inlineAptxHdReplacement)) {
    if (swap(b, t.inlineLc3Original, t.inlineLc3Replacement)) {
      flush();
      if (protect(memory, length, rx) == 0) return true;
      swap(b, t.inlineLc3Replacement, t.inlineLc3Original);
    }
    swap(a, t.inlineAptxHdReplacement, t.inlineAptxHdOriginal);
    flush();
  }
  protect(memory, length, rx);
  return false;
}

void installTargets() noexcept {
  Transaction tx{};
  try {
    if (tx.add(targets.supported, supported, originalSupport) &&
        tx.add(targets.create, createCodec, originalCreate) &&
        tx.add(targets.update, updateHal, originalUpdate) &&
        tx.add(targets.sinkSupported, sinkCodecSupported, originalSinkSupported) &&
        tx.add(targets.getDecoder, getDecoderInterface, originalGetDecoder) &&
        (targets.supported || patchInlineGates(image, targets))) {
      ready = true;
      state = targets.create && targets.update && targets.sinkSupported && targets.getDecoder
                  ? "installed" : "partial";
      attemptAdaptive();
      return;
    }
  } catch (...) {
  }
  tx.rollback();
  state = "hook_failed";
}

void attempt() noexcept {
  if (!masterEnabled || !installHook.load()) return;
  if (examined) {
    attemptAdaptive();
    return;
  }
  const auto candidate = findImage();
  if (!candidate.found) {
    state = "waiting_library";
    return;
  }
  image = candidate;
  targets = resolve(image);
  examined = true;
  if (!targets.supported && (!targets.inlineGates() || targets.conflictMask)) {
    state = "signature_not_found";
    return;
  }
  installTargets();
}

// ローダーの通知中に別スレッドの探索を待たない。競合した通知は探索終了後に拾う。
void requestInstall() noexcept {
  pending = true;
  do {
    if (busy.exchange(true))
      return;
    pending = false;
    attempt();
    busy = false;
  } while (pending);
}

auto rawHex(const AdaptiveWireInfo &bytes, size_t len) {
  constexpr char digits[] = "0123456789abcdef";
  std::array<char, avdtAdaptiveWireSize * 2 + 1> result{};
  for (size_t i = 0; i < std::min(len, bytes.size()); ++i) {
    result[2 * i] = digits[bytes[i] >> 4];
    result[2 * i + 1] = digits[bytes[i] & 15];
  }
  return result;
}

void libraryLoaded(const char *name, void *) noexcept {
  if (name && isBluetooth(name))
    requestInstall();
}
}

extern "C" [[gnu::visibility("default"), gnu::used]]
LibraryLoaded native_init(const NativeApi *api) {
  if (!api || (api->version != 1 && api->version != 2) || !api->hook || !api->unhook)
    return nullptr;
  removeHook = api->unhook;
  installHook = api->hook;
  requestInstall();
  return libraryLoaded;
}

extern "C" JNIEXPORT void JNICALL
Java_net_ryuya_1dev_galaxycodectools_nativebridge_NativeBindings_configure(
    JNIEnv *, jclass, jboolean master, jboolean hd, jboolean lhdc, jboolean opus, jboolean offload,
    jint priority) {
  if (!master)
    masterEnabled = false;
  unlockAptxHd = hd;
  unlockLhdcv5 = lhdc;
  opusPriority = std::clamp<int32_t>(priority, 1, 999999);
  unlockOpus = opus;
  offloadAptxHd = offload;
  masterEnabled = master;
  if (master && !examined)
    requestInstall();
}

extern "C" JNIEXPORT void JNICALL
Java_net_ryuya_1dev_galaxycodectools_nativebridge_NativeBindings_configureSink(
    JNIEnv *, jclass, jboolean enableSinkOpus, jboolean enableSinkAac) {
  unlockSinkOpus = enableSinkOpus;
  unlockSinkAac = enableSinkAac;
}

extern "C" JNIEXPORT void JNICALL
Java_net_ryuya_1dev_galaxycodectools_nativebridge_NativeBindings_configureAptxAdaptive(
    JNIEnv *, jclass, jboolean enable) {
  unlockAptxAdaptive = enable;
  if (enable && !adaptiveExamined) requestInstall();
}

extern "C" JNIEXPORT jstring JNICALL
Java_net_ryuya_1dev_galaxycodectools_nativebridge_NativeBindings_nativeStatus(JNIEnv *env, jclass) {
  char buffer[4096];
  const auto diag = adaptiveDiagSnapshot();
  const auto rejection = avdtLastRejection.load();
  const auto peer = rawHex(diag.peerRawBytes, diag.peerRawLen);
  const auto tx = rawHex(diag.txRawBytes, diag.txRawLen);
  const auto ad = adaptiveExamined ? adaptive : AptxAdaptiveTargets{};
  // 探索完了が公開されるまでは書き込み中の構造体に触れない。
  const bool scanned = examined.load();
  const Targets scan = scanned ? targets : Targets{};
  const auto rva = [scanned](Address target) -> unsigned long long {
    return scanned ? image.rva(target) : 0;
  };
  const bool active = ready.load();
  std::snprintf(
      buffer, sizeof(buffer),
      "state=%s;build_id=%s;is_supported=%d;inline_gates=%d;create_codec=%d;update_hal=%d;"
      "sink_sbc_idx=%d;sink_aac_idx=%d;sink_opus_idx=%d;scan_mask=0x%x;conflicts=0x%x;gates=0x%x;"
      "rva_sup=0x%llx;rva_create=0x%llx;rva_hal=0x%llx;rva_sink_sup=0x%llx;"
      "rva_sink_dec=0x%llx;rva_aac_ctor=0x%llx;"
      "aptx_hd_hits=%llu;lhdcv5_hits=%llu;opus_hits=%llu;priority_hits=%llu;hal_hits=%llu;"
      "aptx_ad_ready=%d;aptx_ad_mask=0x%x;aptx_ad_conflicts=0x%x;aptx_ad_hits=%llu;"
      "aptx_ad_hal_hits=%llu;aptx_ad_offload_hits=%llu;rva_hal_cfg=0x%llx;rva_offload_start=0x%llx;"
      "aptx_ad_init_hits=%llu;aptx_ad_equals_hits=%llu;rva_vendor_init=0x%llx;rva_codec_equals=0x%llx;"
      "sink_opus_hits=%llu;sink_supported=%d;sink_codec_hits=%llu"
      ";sink_aac_hits=%llu;sink_decoder=%d;sink_aac_decoder_hits=%llu"
      ";sink_aac_ctor=%d;sink_aac_ctor_hits=%llu"
      ";aptx_ad_lossless_hits=%llu;aptx_ad_rate=%d;"
      "rva_avdt_prs=0x%llx;rva_avdt_bld=0x%llx;rva_avdt_rej=0x%llx;rva_avdt_rsp=0x%llx;"
      "aptx_ad_prs_hits=%llu;aptx_ad_bld_hits=%llu;aptx_ad_setpeer_ok=%llu;aptx_ad_setpeer_fail=%llu;"
      "aptx_ad_setcfg_ok=%llu;aptx_ad_setcfg_fail=%llu;"
      "aptx_ad_avdt_rej_hits=%llu;aptx_ad_last_rej_err=0x%x;aptx_ad_last_rej_param=0x%x;aptx_ad_avdt_rsp_hits=%llu;"
      "aptx_ad_peer_losc=%u;aptx_ad_peer_raw=%s;aptx_ad_tx_raw=%s",
      masterEnabled ? state.load() : "disabled", scanned ? image.buildId : "",
      active && ((scan.supported && originalSupport.load()) || (scan.inlineGates() && originalCreate.load())),
      active && scan.inlineGates(), active && originalCreate.load(),
      active && originalUpdate.load(), scan.sinkSbcIndex, scan.sinkAacIndex, scan.sinkOpusIndex,
      scan.foundMask, scan.conflictMask, scan.gateMask, rva(scan.supported), rva(scan.create),
      rva(scan.update), rva(scan.sinkSupported), rva(scan.getDecoder), rva(scan.aacSinkCtor),
      static_cast<unsigned long long>(hdHits.load()),
      static_cast<unsigned long long>(lhdcHits.load()),
      static_cast<unsigned long long>(opusHits.load()),
      static_cast<unsigned long long>(priorityHits.load()),
      static_cast<unsigned long long>(halHits.load()),
      aptxAdReady.load(), ad.aptxAdFoundMask, ad.aptxAdConflictMask,
      static_cast<unsigned long long>(aptxAdHits.load()),
      static_cast<unsigned long long>(aptxAdHalHits.load()),
      static_cast<unsigned long long>(aptxAdOffloadHits.load()),
      rva(ad.a2dpCodecToHalConfig), rva(ad.btaAvVendorOffloadStart),
      static_cast<unsigned long long>(aptxAdInitHits.load()),
      static_cast<unsigned long long>(aptxAdEqualsHits.load()),
      rva(ad.vendorInitCodecConfig), rva(ad.a2dpCodecEquals),
      static_cast<unsigned long long>(sinkOpusHits.load()), active && originalSinkSupported.load(),
      static_cast<unsigned long long>(sinkCodecHits.load()),
      static_cast<unsigned long long>(sinkAacHits.load()), active && originalGetDecoder.load(),
      static_cast<unsigned long long>(sinkAacDecoderHits.load()), active && hasAacSinkCtor(),
      static_cast<unsigned long long>(sinkAacCtorHits.load()),
      static_cast<unsigned long long>(aptxAdLosslessHits.load()), aptxAdRate.load(),
      rva(ad.avdtMsgPrsCfg), rva(ad.avdtMsgBldCfg), rva(ad.avdtSetconfigRej), rva(ad.avdtSetconfigRsp),
      static_cast<unsigned long long>(diag.prsHits), static_cast<unsigned long long>(diag.bldHits),
      static_cast<unsigned long long>(diag.setPeerOk), static_cast<unsigned long long>(diag.setPeerFail),
      static_cast<unsigned long long>(diag.setConfigOk), static_cast<unsigned long long>(diag.setConfigFail),
      static_cast<unsigned long long>(avdtRejHits.load()), unsigned(rejection >> 8), unsigned(rejection & 255),
      static_cast<unsigned long long>(avdtRspHits.load()), unsigned(diag.peerRawLosc), peer.data(), tx.data());
  return env->NewStringUTF(buffer);
}
