#include "AptxLlCodec.h"
#include <algorithm>
#include <cstring>
#include <mutex>
#include <string>

namespace codec {
namespace {
constexpr uint8_t rate48 = 0x10, rate44 = 0x20, stereo = 2;
constexpr int flag48 = 2, flag44 = 1, bits16 = 1;
constexpr AptxLlOta defaults{};
std::mutex diagMutex;
AptxLlDiagSnapshot diag{};
AdaptiveLayout layout{};
std::once_flag layoutOnce;

bool acceptLayout(const AdaptiveLayout &verified) {
  if (!verified.valid()) return false;
  std::call_once(layoutOnce, [&] { layout = verified; });
  return layout == verified;
}

uint16_t readLevel(const uint8_t *p) { return p[0] | (uint16_t(p[1]) << 8); }
void writeLevel(uint8_t *p, uint16_t value) {
  p[0] = uint8_t(value);
  p[1] = uint8_t(value >> 8);
}

int rateFlags(uint8_t rates) {
  return ((rates & rate48) ? flag48 : 0) | ((rates & rate44) ? flag44 : 0);
}

int readInt(const uint8_t *p) {
  int value;
  std::memcpy(&value, p, sizeof(value));
  return value;
}

void setFormat(uint8_t *obj, size_t offset, int flags) {
  const int fields[]{aptxLlCodecIndex, readInt(obj + layout.priorityOff), flags, bits16, stereo};
  std::memcpy(obj + offset, fields, sizeof(fields));
}

void savePeer(uint8_t *destination, const uint8_t *info) {
  // 旧形式の入力は 11 バイトだけの場合がある。同じ領域からの再設定にも対応する。
  const auto len = std::min<size_t>(size_t(info[0]) + 1, avdtCodecSize);
  std::memmove(destination, info, len);
  std::memset(destination + len, 0, avdtCodecSize - len);
}

bool validPeer(const uint8_t *info, AptxLlOta &peer) {
  return parseAptxLlOta(info, peer) && rateFlags(peer.rates) && (peer.channelMode & stereo);
}

bool setPeer(void *self, const uint8_t *info) {
  AptxLlOta peer;
  if (!self || !validPeer(info, peer)) {
    std::lock_guard lock(diagMutex);
    ++diag.setPeerFail;
    return false;
  }
  auto obj = static_cast<uint8_t *>(self);
#ifdef __ANDROID__
  static_assert(sizeof(std::recursive_mutex) == 0x28);
  std::lock_guard guard(*reinterpret_cast<std::recursive_mutex *>(obj + 8));
#endif
  setFormat(obj, layout.selectableOff, rateFlags(peer.rates));
  savePeer(obj + layout.peerCapsOff, info);
  std::lock_guard lock(diagMutex);
  ++diag.setPeerOk;
  return true;
}

template<bool returnsStatus>
uint8_t setConfig(void *self, const uint8_t *info, bool isCapability, uint8_t *result) {
  // Android 14 は真偽値、15 以降はステータスを返す。
  constexpr uint8_t success = returnsStatus ? 0 : 1, invalid = returnsStatus ? 0xc1 : 0;
  AptxLlOta peer;
  if (!self || !result || !validPeer(info, peer)) {
    std::lock_guard lock(diagMutex);
    ++diag.setConfigFail;
    return invalid;
  }
  auto obj = static_cast<uint8_t *>(self);
#ifdef __ANDROID__
  std::lock_guard guard(*reinterpret_cast<std::recursive_mutex *>(obj + 8));
#endif
  const int available = rateFlags(peer.rates);
  const int preferred = available & readInt(obj + layout.userOff + 8);
  const bool use48 = (preferred ? preferred : available) & flag48;
  peer.rates = use48 ? rate48 : rate44;
  peer.channelMode = stereo;
  const auto selected = buildAptxLlOta(peer);
  setFormat(obj, layout.currentOff, use48 ? flag48 : flag44);
  if (isCapability || !readInt(obj + layout.selectableOff + 8))
    setFormat(obj, layout.selectableOff, available);
  savePeer(obj + (isCapability ? layout.peerCapsOff : layout.peerConfigOff), info);
  std::memcpy(obj + layout.localOtaOff, selected.data(), selected.size());
  // 入力を出力にも使う旧形式では、呼び出し元の 11 バイトを超えて書き込まない。
  std::memcpy(result, selected.data(), result == info ? size_t(selected[0]) + 1 : selected.size());
  std::lock_guard lock(diagMutex);
  ++diag.setConfigOk;
  diag.negotiatedRateHz = use48 ? 48000 : 44100;
  diag.hasNewCaps = peer.hasNewCaps;
  return success;
}

bool init(void *) { return true; }
void debugDump(void *, int) {}

template<bool returnsStatus>
const uintptr_t *methods(uintptr_t vtable) {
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

using EncoderInit = void (*)(void *, void *, void *, void *, void *, void *);
EncoderInit stockInit{};

// ARM64 の引数レジスタをそのまま引き継ぎ、純正の初期化中だけ通常の aptX として見せる。
void aptxLlEncoderInit(void *a0, void *a1, void *a2, void *a3, void *a4, void *a5) {
  if (!a1) return stockInit(a0, a1, a2, a3, a4, a5);
  auto obj = static_cast<uint8_t *>(a1);
#ifdef __ANDROID__
  std::lock_guard guard(*reinterpret_cast<std::recursive_mutex *>(obj + 8));
#endif
  auto ota = obj + layout.localOtaOff;
  if (!isAptxLlCodecInfo(ota)) return stockInit(a0, a1, a2, a3, a4, a5);
  struct Restore {
    uint8_t *destination;
    AptxLlInfo saved{};
    ~Restore() { std::memcpy(destination, saved.data(), saved.size()); }
  } restore{ota};
  std::memcpy(restore.saved.data(), ota, restore.saved.size());
  const auto classic = buildAptxLlLegacyAptxInfo(restore.saved[9]);
  std::memcpy(ota, classic.data(), classic.size());
  stockInit(a0, a1, a2, a3, a4, a5);
}
}

bool isAptxLlCodecInfo(const uint8_t *info) {
  constexpr uint8_t header[]{0, 0xff, 0x0a, 0, 0, 0, 2, 0};
  return info && (info[0] == 10 || info[0] == 19) &&
      !std::memcmp(info + 1, header, sizeof(header)) && (!(info[10] & 2) || info[0] == 19);
}

bool isAptxLlCapabilityInfo(const uint8_t *info) {
  return isAptxLlCodecInfo(info) && ((info[9] & 0x30) == 0x30 || (info[9] & 3) == 3);
}

bool parseAptxLlOta(const uint8_t *info, AptxLlOta &ota) {
  if (!isAptxLlCodecInfo(info)) return false;
  ota = {uint8_t(info[9] & 0xf0), uint8_t(info[9] & 0x0f), bool(info[10] & 1), bool(info[10] & 2)};
  if (ota.hasNewCaps) {
    ota.targetLevel = readLevel(info + 12);
    ota.initialLevel = readLevel(info + 14);
    ota.sraMaxRate = info[16];
    ota.sraAvgTime = info[17];
    ota.goodWorkingLevel = readLevel(info + 18);
  }
  return true;
}

AptxLlInfo buildAptxLlOta(const AptxLlOta &ota) {
  // 送信専用なので双方向リンクは要求しない。拡張パラメータは相手の非ゼロ値を優先する。
  AptxLlInfo info{10, 0, 0xff, 0x0a, 0, 0, 0, 2, 0, uint8_t((ota.rates & 0x30) | (ota.channelMode & 3))};
  if (!ota.hasNewCaps) return info;
  info[0] = 19;
  info[10] = 2;
  const auto target = std::max(ota.targetLevel, defaults.targetLevel);
  writeLevel(info.data() + 12, target);
  writeLevel(info.data() + 14, std::max(ota.initialLevel ? ota.initialLevel : defaults.initialLevel, target));
  info[16] = ota.sraMaxRate ? ota.sraMaxRate : defaults.sraMaxRate;
  info[17] = ota.sraAvgTime ? ota.sraAvgTime : defaults.sraAvgTime;
  writeLevel(info.data() + 18, std::max(ota.goodWorkingLevel, target));
  return info;
}

AptxLlInfo buildAptxLlLegacyAptxInfo(uint8_t format) {
  return {9, 0, 0xff, 0x4f, 0, 0, 0, 1, 0, format};
}

const AptxLlInfo &aptxLlSourceCaps() {
  static const auto caps = buildAptxLlOta({rate48 | rate44, stereo, false, true});
  return caps;
}

bool aptxLlCodecTypeEquals(const uint8_t *a, const uint8_t *b) {
  if (!isAptxLlCodecInfo(a) || !isAptxLlCodecInfo(b)) return false;
  // 単一能力の SEP はレートとチャンネルで照合し、双方向フラグとバッファ調整値は除く。
  return isAptxLlCapabilityInfo(a) || isAptxLlCapabilityInfo(b) || (a[9] & 0x33) == (b[9] & 0x33);
}

bool aptxLlCodecEquals(const uint8_t *a, const uint8_t *b) {
  if (!isAptxLlCodecInfo(a) || !isAptxLlCodecInfo(b)) return false;
  return a[9] == b[9] && (a[10] & 3) == (b[10] & 3) &&
      (!(a[10] & 2) || !std::memcmp(a + 12, b + 12, 8));
}

int aptxLlSampleRate(const uint8_t *info) {
  if (!isAptxLlCodecInfo(info)) return -1;
  switch (info[9] & 0xf0) {
    case rate48: return 48000;
    case rate44: return 44100;
    default: return -1;
  }
}

int aptxLlChannelCount(const uint8_t *info) {
  if (!isAptxLlCodecInfo(info)) return -1;
  switch (info[9] & 0x0f) {
    case stereo: return 2;
    case 1: return 1;
    default: return -1;
  }
}

AptxLlDiagSnapshot aptxLlDiagSnapshot() {
  std::lock_guard lock(diagMutex);
  return diag;
}

void resetAptxLlDiag() {
  std::lock_guard lock(diagMutex);
  diag = {};
}

void *createAptxLl(int priority, AdaptiveAllocator allocate, uintptr_t constructor, uintptr_t vtable,
                   bool setConfigReturnsStatus, const AdaptiveLayout &verified) {
  if (!allocate || !constructor || !vtable || !acceptLayout(verified)) return nullptr;
  const auto table = setConfigReturnsStatus ? methods<true>(vtable) : methods<false>(vtable);
  auto obj = static_cast<uint8_t *>(allocate(layout.objectSize));
  if (!obj) return nullptr;
  std::memset(obj, 0, layout.objectSize);
  using LegacyConstructor = void (*)(void *, int, const std::string &, int);
  using Constructor = void (*)(void *, int, uint64_t, const std::string &, int);
  if (layout.baseCtorHasCodecId)
    reinterpret_cast<Constructor>(constructor)(obj, aptxLlCodecIndex, aptxLlCodecId, aptxLlName, priority);
  else
    reinterpret_cast<LegacyConstructor>(constructor)(obj, aptxLlCodecIndex, aptxLlName, priority);
  std::memcpy(obj, &table, sizeof(table));
  setFormat(obj, layout.currentOff, flag48);
  setFormat(obj, layout.capabilityOff, flag48 | flag44);
  const auto initial = buildAptxLlOta({rate48, stereo, false, true});
  std::memcpy(obj + layout.localOtaOff, initial.data(), initial.size());
  return obj;
}

const void *aptxLlEncoder(const void *stockAptxInterface, const AdaptiveLayout &verified) {
  if (!stockAptxInterface) return nullptr;
  AptxEncoderSlots slots{};
  std::memcpy(slots.data(), stockAptxInterface, sizeof(slots));
  if (std::find(slots.begin(), slots.begin() + 7, 0) != slots.begin() + 7 ||
      slots[0] == reinterpret_cast<uintptr_t>(aptxLlEncoderInit) || !acceptLayout(verified)) return nullptr;
  // 公開済みの表と呼び出し先は以後変更しない。
  static const auto original = slots;
  if (slots != original) return nullptr;
  static const auto wrapper = [] {
    auto copy = original;
    stockInit = reinterpret_cast<EncoderInit>(copy[0]);
    copy[0] = reinterpret_cast<uintptr_t>(aptxLlEncoderInit);
    // Samsung の送信キューはオーバーフロー時に末尾の関数を無条件で呼ぶ。
    if (!copy[8]) copy[8] = reinterpret_cast<uintptr_t>(+[](const void *) {});
    if (!copy[9]) copy[9] = reinterpret_cast<uintptr_t>(+[]() -> uint64_t { return 200; });
    return copy;
  }();
  return wrapper.data();
}
}
