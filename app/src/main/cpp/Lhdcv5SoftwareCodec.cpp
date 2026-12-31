#include "Lhdcv5SoftwareCodec.h"
#include "Lhdcv5AutoPolicy.h"
#include "lhdcv5BT.h"
#include <ctime>
#include <algorithm>
#include <atomic>
#include <bit>
#include <cstdlib>
#include <cstring>
#include <memory>
#include <mutex>
#include <string>

namespace codec {
namespace {
// LOSC は先頭の長さ自身を含まない。末尾の拡張機能と可逆モードは送信しない。
constexpr Lhdcv5Info caps{13, 0, 0xff, 0x3a, 5, 0, 0, 0x35, 0x4c, 0x35, 6, 0x11, 0x40, 0};
constexpr size_t wireSize = caps[0] + 1;
constexpr uint64_t qualityTag = 0x8000, llTag = 0x5c000000;
constexpr uint8_t lowLatency = 0x40;
struct Rate { uint8_t mask; int flag, hz; };
// ユーザー指定がない場合は AOSP の選択順に従う。
constexpr Rate rates[]{{0x10, 2, 48000}, {0x20, 1, 44100}, {0x04, 8, 96000}, {1, 32, 192000}};
constexpr unsigned maxQuality[]{8, 5, 6, 7}, minQuality[]{0, 1, 3, 5};
unsigned maximum(uint8_t field) { return maxQuality[(field >> 4) & 3]; }
unsigned minimum(uint8_t field) { return minQuality[field >> 6]; }

int rateFlags(uint8_t field) {
  int flags = 0;
  for (auto r : rates) if (field & r.mask) flags |= r.flag;
  return flags;
}
int depthFlags(uint8_t field) { return ((field & 4) ? 1 : 0) | (field & 2); }

AdaptiveLayout layout{};
std::once_flag layoutOnce;
std::mutex diagMutex;
Lhdcv5SwDiagSnapshot diag{};

template<class T> T load(const uint8_t *address) {
  T value;
  std::memcpy(&value, address, sizeof(value));
  return value;
}
void setFormat(uint8_t *obj, size_t offset, int rate, int depth) {
  const int fields[]{lhdcv5SwCodecIndex, load<int>(obj + layout.priorityOff), rate, depth, 2};
  std::memcpy(obj + offset, fields, sizeof(fields));
}
void savePeer(uint8_t *dst, const uint8_t *info) {
  std::memmove(dst, info, wireSize);
  std::memset(dst + wireSize, 0, avdtCodecSize - wireSize);
}

bool setPeer(void *self, const uint8_t *info) {
  if (!self || !isLhdcv5CodecInfo(info)) {
    std::lock_guard lock(diagMutex);
    ++diag.setPeerFail;
    return false;
  }
  auto obj = static_cast<uint8_t *>(self);
#ifdef __ANDROID__
  static_assert(sizeof(std::recursive_mutex) == 0x28);
  std::lock_guard guard(*reinterpret_cast<std::recursive_mutex *>(obj + 8));
#endif
  setFormat(obj, layout.selectableOff, rateFlags(info[9]), depthFlags(info[10]));
  savePeer(obj + layout.peerCapsOff, info);
  std::lock_guard lock(diagMutex);
  ++diag.setPeerOk;
  return true;
}

bool validConfig(const uint8_t *info) {
  return isLhdcv5CodecInfo(info) && !isLhdcv5CapabilityInfo(info) &&
      !(info[9] & ~caps[9]) && !(info[10] & 9) && info[11] == caps[11] &&
      !(info[12] & ~lowLatency) && !info[13];
}

void requestQuality(void *owner, const Lhdcv5Info &selected, unsigned quality);

template<bool returnsStatus>
uint8_t setConfig(void *self, const uint8_t *info, bool capability, uint8_t *result) {
  const auto fail = []() -> uint8_t {
    std::lock_guard lock(diagMutex);
    ++diag.setConfigFail;
    return returnsStatus ? 0xc1 : 0;
  };
  if (!self || !result || !(capability ? isLhdcv5CodecInfo(info) : validConfig(info))) return fail();
  auto obj = static_cast<uint8_t *>(self);
#ifdef __ANDROID__
  std::lock_guard guard(*reinterpret_cast<std::recursive_mutex *>(obj + 8));
#endif
  auto peer = obj + layout.peerCapsOff;
  if (!capability && isLhdcv5CodecInfo(peer) &&
      (!(info[9] & peer[9]) || !(info[10] & peer[10] & 6) || (info[12] & ~peer[12]) ||
       maximum(info[10]) > maximum(peer[10]) || minimum(info[10]) < minimum(peer[10]))) return fail();

  const auto user = obj + layout.userOff;
  const int availableRates = rateFlags(info[9]), depths = depthFlags(info[10]);
  const int preferredRate = availableRates & load<int>(user + 8);
  const int preferredDepth = depths & load<int>(user + 12);
  auto selected = caps;
  for (auto rate : rates) {
    if ((preferredRate ? preferredRate : availableRates) & rate.flag) {
      selected[9] = rate.mask;
      break;
    }
  }
  selected[10] = (info[10] & 0xf0) | (((preferredDepth ? preferredDepth : depths) & 2) ? 2 : 4);
  const auto specific1 = load<uint64_t>(user + 24), specific2 = load<uint64_t>(user + 32);
  const auto requested = unsigned(specific1 & 0xff);
  const auto ceiling = lhdcv5SampleRate(selected.data()) <= 48000
      ? std::min(maximum(info[10]), 7u) : maximum(info[10]);
  const auto quality = (specific1 & 0xc000) == qualityTag && requested >= 5 && requested <= 8
      ? std::clamp(requested, minimum(info[10]), ceiling) : 9u;
  const bool ll = !capability || (specific2 & 0xff000001) == (llTag | 1);
  selected[12] = ll ? (info[12] & lowLatency) : 0;
  const uint64_t specific[]{(specific1 & ~0xc0ffULL) | qualityTag | quality,
                            (specific2 & ~0xff000001ULL) | llTag | (selected[12] ? 1 : 0)};
  setFormat(obj, layout.currentOff, rateFlags(selected[9]), depthFlags(selected[10]));
  std::memcpy(obj + layout.currentOff + 24, specific, sizeof(specific));
  if (capability || !load<int>(obj + layout.selectableOff + 8))
    setFormat(obj, layout.selectableOff, availableRates, depths);
  savePeer(capability ? peer : obj + layout.peerConfigOff, info);
  std::memcpy(obj + layout.localOtaOff, selected.data(), selected.size());
  std::memcpy(result, selected.data(), wireSize);
  requestQuality(self, selected, quality);
  std::lock_guard lock(diagMutex);
  ++diag.setConfigOk;
  diag.rate = lhdcv5SampleRate(selected.data());
  return returnsStatus ? 0 : 1;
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

// 先頭のタイムスタンプ、RTP、AVDTP および下位層のヘッダを後から格納できるようにする。
constexpr size_t packetBytes = 4096 + 16;
constexpr uint16_t payloadOffset = 32, headerSize = 2;
constexpr unsigned maxPcmBytes = 960 * 2 * 3;
struct Encoder {
  void *owner{};
  Lhdcv5Info format{};
  HANDLE_LHDC_BT handle{};
  SourceRead read{};
  SourceEnqueue enqueue{};
  uint32_t rate{}, depth{}, samples{}, mtu{}, interval{10}, quality{}, requested{}, ceiling{}, floor{};
  Lhdcv5AutoPolicy autoPolicy{};
  unsigned autoIndex{};
  uint32_t timestamp{}, pendingBytes{};
  uint8_t sequence{};
  uint64_t lastUs{}, credit{};
  bool started{};
};
// C 側の ABR 状態はプロセスで一つ。外部のコールバック中にはロックを保持しない。
std::mutex encoderMutex;
Encoder encoder;
uint64_t generation{};

unsigned boundedQuality(unsigned quality) {
  return quality >= 5 && quality <= 8 ? std::clamp(quality, encoder.floor, encoder.ceiling) : LHDC_QUALITY_AUTO;
}

// ビットレートだけの変更では OTA が変わらず、スタックが encoder_init を呼ばない場合がある。
void requestQuality(void *owner, const Lhdcv5Info &selected, unsigned quality) {
  std::lock_guard lock(encoderMutex);
  if (encoder.handle && encoder.owner == owner && encoder.format == selected)
    encoder.requested = boundedQuality(quality);
}

void closeEncoder() {
  ++generation;
  if (encoder.handle) lhdcv5BT_free_handle(encoder.handle);
  encoder = {};
}
void cleanup() {
  std::lock_guard lock(encoderMutex);
  closeEncoder();
}
void encoderError(const char *reason) {
  closeEncoder();
  std::lock_guard lock(diagMutex);
  ++diag.encoderFailures;
  diag.lastError = reason;
}

bool resetAuto(Encoder &e) {
  e.autoPolicy.reset();
  if (e.quality != LHDC_QUALITY_AUTO) return true;
  e.autoIndex = std::clamp(5u, e.floor, e.ceiling);
  return !lhdcv5BT_set_auto_bitrate_index(e.handle, e.autoIndex);
}

void startEncoder() {
  auto &e = encoder;
  if (lhdcv5BT_get_handle(LHDC_VERSION_1, &e.handle) || !e.handle) return encoderError("handle");
  if (lhdcv5BT_init_encoder(e.handle, e.rate, e.depth, e.quality, e.mtu - headerSize, e.interval, 0))
    return encoderError("init");
  if (lhdcv5BT_set_max_bitrate(e.handle, e.ceiling)) return encoderError("max_br");
  if (lhdcv5BT_set_min_bitrate(e.handle, e.floor)) return encoderError("min_br");
  if (lhdcv5BT_set_bitrate(e.handle, e.quality)) return encoderError("set_br");
  if (!resetAuto(e)) return encoderError("auto_br");
  if (lhdcv5BT_get_block_Size(e.handle, &e.samples) || !e.samples || e.samples > 960)
    return encoderError("block");
  std::lock_guard lock(diagMutex);
  diag.lastError = "none";
}
void encoderInit(const EncoderPeerParams *peer, void *self, SourceRead read, SourceEnqueue enqueue) {
  {
    std::lock_guard lock(diagMutex);
    ++diag.encoderInitHits;
    diag.lastMtu = peer ? int(peer->mtu) : -1;
  }
  Lhdcv5Info info{};
  unsigned quality = 9;
  if (self && layout.valid()) {
    auto obj = static_cast<uint8_t *>(self);
#ifdef __ANDROID__
    std::lock_guard guard(*reinterpret_cast<std::recursive_mutex *>(obj + 8));
#endif
    std::memcpy(info.data(), obj + layout.localOtaOff, info.size());
    auto specific = load<uint64_t>(obj + layout.currentOff + 24);
    if ((specific & 0xc000) == qualityTag) quality = specific & 0xff;
  }
  std::lock_guard lock(encoderMutex);
  closeEncoder();
  if (!peer || !self || !read || !enqueue) return encoderError("bad_args");
  if (!validConfig(info.data())) return encoderError("bad_info");
  if (peer->mtu < LHDC_MTU_MIN + headerSize) return encoderError("bad_mtu");
  auto &e = encoder;
  e.owner = self;
  e.format = info;
  e.read = read;
  e.enqueue = enqueue;
  e.rate = lhdcv5SampleRate(info.data());
  e.depth = lhdcv5BitsPerSample(info.data());
  e.mtu = std::min<unsigned>(peer->mtu, packetBytes - sizeof(BtHdr) - payloadOffset);
  // @Fexture69 さんの検証に感謝。低遅延フラグにかかわらず送信間隔を短く保つ。
  e.interval = 10;
  e.floor = minimum(info[10]);
  e.ceiling = maximum(info[10]);
  if (e.rate <= 48000) e.ceiling = std::min(e.ceiling, 7u);
  // 分割送信は行わない。44.1 kHz も 240 サンプル単位なので 5 ms より少し長い。
  constexpr unsigned kbps[]{64, 160, 192, 256, 320, 400, 500, 900, 1000};
  while (e.ceiling > 5 && uint64_t(kbps[e.ceiling]) * 1000 * std::max(e.rate, 48000u) >
         uint64_t(e.mtu - headerSize - 4) * 1600 * e.rate) --e.ceiling;
  e.floor = std::min(e.floor, e.ceiling);
  e.quality = e.requested = boundedQuality(quality);
  startEncoder();
}

void resetFeeding() {
  std::lock_guard lock(encoderMutex);
  auto &e = encoder;
  if (!e.handle) return;
  ++generation;
  e.started = false;
  e.credit = 0;
  // 未送信のフレームは Rust のリングバッファにも残るため、再開前に破棄する。
  if (e.pendingBytes) {
    lhdcv5BT_free_handle(e.handle);
    e.handle = nullptr;
    e.pendingBytes = 0;
    startEncoder();
  } else if (!resetAuto(e)) {
    return encoderError("auto_br");
  }
}
uint64_t intervalMs() {
  std::lock_guard lock(encoderMutex);
  return encoder.interval;
}
int frameSize() {
  std::lock_guard lock(encoderMutex);
  return int(encoder.mtu);
}
void queueLength(size_t length) {
  std::lock_guard lock(encoderMutex);
  auto &e = encoder;
  if (!e.handle || e.quality != LHDC_QUALITY_AUTO) return;
  timespec now{};
  if (clock_gettime(CLOCK_MONOTONIC, &now)) return;
  const auto nowUs = uint64_t(now.tv_sec) * 1000000 + now.tv_nsec / 1000;
  const auto next = e.autoPolicy.sample(nowUs, length, e.autoIndex, e.floor, e.ceiling);
  if (next != e.autoIndex && !lhdcv5BT_set_auto_bitrate_index(e.handle, next))
    e.autoIndex = next;
}

void sendFrames(uint64_t nowUs) {
  {
    std::lock_guard lock(diagMutex);
    ++diag.sendHits;
  }
  // 読み出し中や送信中の再入で、同じ時間分の PCM を二重に消費しない。
  static std::atomic_flag sending;
  if (sending.test_and_set()) return;
  struct Reset { ~Reset() { sending.clear(); } } reset;
  std::unique_lock lock(encoderMutex);
  auto &e = encoder;
  if (!e.handle) return;
  const auto session = generation;
  const auto elapsed = e.started && nowUs >= e.lastUs ? nowUs - e.lastUs : e.interval * 1000;
  e.lastUs = nowUs;
  e.started = true;
  const auto block = uint64_t(e.samples) * 1000000;
  e.credit = std::min(block * 16, e.credit + e.rate * std::min<uint64_t>(elapsed, 80000));
  const auto size = e.samples * 2 * (e.depth / 8);
  std::array<uint8_t, maxPcmBytes> pcm;
  while (e.credit >= block) {
    // 送信待ちのフレームをすべて渡した後で切り替え、時刻と連番は維持する。
    if (!e.pendingBytes && e.requested != e.quality) {
      e.quality = e.requested;
      if (e.quality == LHDC_QUALITY_AUTO) {
        // 固定から自動へ戻すには C 側の ABR テーブルも初期化する必要がある。
        lhdcv5BT_free_handle(e.handle);
        e.handle = nullptr;
        startEncoder();
        if (!e.handle) return;
      } else if (lhdcv5BT_set_bitrate(e.handle, e.quality)) {
        return encoderError("set_br");
      }
    }
    std::unique_ptr<BtHdr, decltype(&std::free)> packet(static_cast<BtHdr *>(std::malloc(packetBytes)), std::free);
    if (!packet) return;
    const auto read = e.read;
    lock.unlock();
    const auto count = read(pcm.data(), size);
    lock.lock();
    if (generation != session || !count || count > size) return;
    if (count < size) std::memset(pcm.data() + count, 0, size - count);
    e.credit -= block;
    e.pendingBytes += count;
    uint32_t written{}, frames{};
    if (lhdcv5BT_encode(e.handle, pcm.data(), size, packet->data + payloadOffset,
                        e.mtu - headerSize, &written, &frames) ||
        written > e.mtu - headerSize || frames > 63 || bool(written) != bool(frames)) return encoderError("encode");
    if (!frames) continue;
    packet->event = 0;
    packet->offset = payloadOffset;
    packet->len = uint16_t(written);
    // Samsung はビット 8 で Dual Audio の送信先を選ぶ。連番は時刻の直後に退避する。
    packet->layer_specific = uint16_t(frames << 2);
    std::memcpy(packet->data, &e.timestamp, sizeof(e.timestamp));
    packet->data[4] = e.sequence++;
    e.timestamp += frames * e.samples;
    const auto bytes = e.pendingBytes;
    e.pendingBytes = 0;
    const auto enqueue = e.enqueue;
    {
      std::lock_guard diagLock(diagMutex);
      diag.frames += frames;
    }
    // 成否にかかわらず、引き渡したパケットは AOSP の enqueue 側が解放する。
    lock.unlock();
    if (!enqueue(packet.release(), 1, bytes)) return;
    lock.lock();
    if (session != generation) return;
  }
}
}

const Lhdcv5Info &lhdcv5SwSourceCaps() { return caps; }
bool isLhdcv5CodecInfo(const uint8_t *info) {
  return info && info[0] == caps[0] && !std::memcmp(info + 1, caps.data() + 1, 8) &&
      (info[9] & caps[9]) && (info[10] & 6) && (info[11] & 0x11) == 0x11 &&
      minimum(info[10]) <= maximum(info[10]);
}
bool isLhdcv5CapabilityInfo(const uint8_t *info) {
  return isLhdcv5CodecInfo(info) &&
      (std::popcount(unsigned(info[9] & caps[9])) > 1 || std::popcount(unsigned(info[10] & 7)) > 1);
}
bool lhdcv5CodecTypeEquals(const uint8_t *a, const uint8_t *b) {
  return isLhdcv5CodecInfo(a) && isLhdcv5CodecInfo(b) &&
      (isLhdcv5CapabilityInfo(a) || isLhdcv5CapabilityInfo(b) || lhdcv5CodecEquals(a, b));
}
bool lhdcv5CodecEquals(const uint8_t *a, const uint8_t *b) {
  return isLhdcv5CodecInfo(a) && isLhdcv5CodecInfo(b) && !std::memcmp(a + 9, b + 9, wireSize - 9);
}
int lhdcv5SampleRate(const uint8_t *info) {
  if (isLhdcv5CodecInfo(info))
    for (auto r : rates) if ((info[9] & caps[9]) == r.mask) return r.hz;
  return -1;
}
int lhdcv5BitsPerSample(const uint8_t *info) {
  if (!isLhdcv5CodecInfo(info)) return -1;
  return (info[10] & 7) == 4 ? 16 : (info[10] & 7) == 2 ? 24 : -1;
}
int lhdcv5ChannelCount(const uint8_t *info) { return isLhdcv5CodecInfo(info) ? 2 : -1; }

void *createLhdcv5Software(int priority, AdaptiveAllocator allocate, uintptr_t constructor,
                           uintptr_t vtable, bool returnsStatus, const AdaptiveLayout &verified) {
  if (!allocate || !constructor || !vtable || !verified.valid() || verified.stride < 40 ||
      !verified.baseCtorHasCodecId) return nullptr;
  std::call_once(layoutOnce, [&] { layout = verified; });
  if (layout != verified) return nullptr;
  const auto table = returnsStatus ? methods<true>(vtable) : methods<false>(vtable);
  auto obj = static_cast<uint8_t *>(allocate(layout.objectSize));
  if (!obj) return nullptr;
  std::memset(obj, 0, layout.objectSize);
  using Constructor = void (*)(void *, int, uint64_t, const std::string &, int);
  reinterpret_cast<Constructor>(constructor)(obj, lhdcv5SwCodecIndex, lhdcv5SwCodecId, lhdcv5SwName, priority);
  std::memcpy(obj, &table, sizeof(table));
  setFormat(obj, layout.currentOff, 2, 2);
  setFormat(obj, layout.capabilityOff, rateFlags(caps[9]), depthFlags(caps[10]));
  auto initial = caps;
  initial[9] = 0x10;
  initial[10] = 2;
  initial[12] = 0;
  std::memcpy(obj + layout.localOtaOff, initial.data(), initial.size());
  return obj;
}

const A2dpEncoderInterface *lhdcv5SwEncoder() {
  static const A2dpEncoderInterface api{encoderInit, cleanup, resetFeeding, resetFeeding,
                                        intervalMs, frameSize, sendFrames, queueLength,
                                        [](const void *) {}, []() -> uint64_t { return 360; }};
  return &api;
}
bool buildLhdcv5Header(BtHdr *buffer, uint16_t frames) {
  if (!buffer || buffer->offset != payloadOffset || !buffer->len || !(frames & 0xfc) ||
      (frames & 3) || buffer->len > packetBytes - sizeof(BtHdr) - payloadOffset) return false;
  buffer->offset -= headerSize;
  buffer->len += headerSize;
  buffer->data[buffer->offset] = uint8_t(frames);
  buffer->data[buffer->offset + 1] = buffer->data[4];
  std::lock_guard lock(diagMutex);
  ++diag.headerHits;
  return true;
}
Lhdcv5SwDiagSnapshot lhdcv5SwDiagSnapshot() {
  std::lock_guard lock(diagMutex);
  return diag;
}
}
