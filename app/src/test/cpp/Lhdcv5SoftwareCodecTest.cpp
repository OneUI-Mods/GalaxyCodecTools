#include "Lhdcv5SoftwareCodec.h"
#include "lhdcv5BT.h"
#include <algorithm>
#include <cassert>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <string>

using namespace codec;
namespace {
constexpr AdaptiveLayout layout{0x1b8, 0x38, 0x58, 0x60, 0x98, 0xd0, 0x108, 0x178, 0x18c, 0x1a0,
                                10, 4, 7, 8, 9, true};
constexpr Lhdcv5Info source{13, 0, 0xff, 0x3a, 5, 0, 0, 0x35, 0x4c, 0x35, 6, 0x11, 0x40, 0};
void construct(void *self, int index, uint64_t id, const std::string &name, int priority) {
  assert(index == 11 && name == "LHDC V5" && id == 327307049727ULL && priority == 5002);
  std::memcpy(static_cast<uint8_t *>(self) + layout.priorityOff, &priority, sizeof(priority));
}
const auto api = lhdcv5SwEncoder();
unsigned rate{}, depth{}, quality{}, packets{}, samples{}, sequence{}, readCount{}, totalFrames{};
bool underflow{}, stop{}, shortRead{}, reenter{};
uint32_t readPcm(uint8_t *pcm, uint32_t len) {
  if (underflow) return 0;
  if (reenter) {
    reenter = false;
    api->send_frames(0);
    assert(!packets);
  }
  assert(len == std::max(48000u, rate) / 200 * 2 * (depth / 8));
  for (unsigned i = 0; i < len;) {
    int value = int(std::sin(2 * 3.141592653589793 * 440 * readCount++ / rate) * (1 << (depth - 2)));
    for (int channel = 0; channel < 2; ++channel) {
      for (unsigned k = 0; k < depth; k += 8) pcm[i++] = uint8_t(value >> k);
    }
  }
  return shortRead ? len / 2 : len;
}

bool enqueue(BtHdr *buf, size_t count, uint32_t bytes) {
  assert(count == 1 && buf && buf->offset == 32 && buf->len > 2 && buf->event == 0);
  unsigned timestamp;
  std::memcpy(&timestamp, buf->data, 4);
  assert(timestamp == samples);
  const unsigned frames = (buf->layer_specific & 255) >> 2;
  assert(frames && frames <= 2 && !(buf->layer_specific & 0x0100));
  assert(buf->layer_specific == (frames << 2) && buf->data[4] == (sequence & 255));
  const auto block = std::max(48000u, rate) / 200;
  samples += frames * block;
  assert(bytes == block * frames * 2 * (depth / 8) / (shortRead ? 2 : 1));
  const auto length = buf->len;
  assert(buildLhdcv5Header(buf, buf->layer_specific));
  assert(buf->offset == 30 && buf->len == length + 2 && buf->len <= api->get_effective_frame_size());
  assert(!buildLhdcv5Header(buf, buf->layer_specific));
  auto data = buf->data + buf->offset;
  assert(data[0] == frames << 2 && data[1] == buf->data[4] && data[1] == (sequence & 255));
  ++sequence;
  // Rust が出力した各フレームの先頭 10 ビットは片チャンネルのバイト数。
  unsigned pos = 2;
  for (unsigned i = 0; i < frames; ++i) {
    assert(pos + 2 < buf->len);
    const unsigned channelSize = data[pos] | ((data[pos + 1] & 3) << 8);
    assert(channelSize > 8);
    const unsigned kbps = quality == 8 ? 1000 : quality == 7 ? 900 : quality == 6 ? (rate == 44100 ? 480 : 500) :
                          quality == 3 ? (rate == 44100 ? 240 : 256) : 400;
    assert(channelSize == kbps * 50000 / ((rate == 44100 ? 73500 : 80000) * 2));
    pos += 2 + channelSize * 2;
  }
  assert(pos == buf->len);
  ++packets;
  totalFrames += frames;
  std::free(buf);
  return !stop;
}
void exercise(void *obj, uint16_t mtu) {
  const auto initial = lhdcv5SwDiagSnapshot();
  EncoderPeerParams peer{0, true, true, mtu};
  samples = packets = sequence = readCount = 0;
  api->encoder_init(&peer, obj, readPcm, enqueue);
  assert(api->get_effective_frame_size() == mtu);
  const auto interval = api->get_encoder_interval_ms();
  assert(interval == 10);
  api->feeding_reset();
  underflow = true;
  api->send_frames(0);
  assert(!packets);
  underflow = false;
  api->feeding_flush();
  for (unsigned i = 1; i <= 14; ++i) {
    api->set_transmit_queue_length(i % 3);
    api->send_frames(i * interval * 1000);
  }
  assert(packets && samples && samples <= rate * interval * 14 / 1000);
  api->feeding_reset();
  stop = shortRead = true;
  auto before = packets;
  api->send_frames(0);
  api->send_frames(20000);
  assert(packets > before);
  stop = shortRead = false;
  const auto diag = lhdcv5SwDiagSnapshot();
  assert(diag.encoderInitHits == initial.encoderInitHits + 1 && diag.lastMtu == mtu);
  assert(diag.sendHits == initial.sendHits + 17 && diag.headerHits == initial.headerHits + packets);
  assert(std::string_view(diag.lastError) == "none" && diag.encoderFailures == initial.encoderFailures);
  api->encoder_cleanup();
  api->encoder_cleanup();
  assert(!api->get_effective_frame_size());
}
}

void checkAutoBitrate() {
  HANDLE_LHDC_BT handle{};
  assert(lhdcv5BT_set_auto_bitrate_index(nullptr, 5) == LHDC_FRET_INVALID_HANDLE_CB);
  assert(!lhdcv5BT_get_handle(LHDC_VERSION_1, &handle) && handle);
  assert(!lhdcv5BT_init_encoder(handle, 96000, 24, LHDC_QUALITY_AUTO, 998, 10, 0));
  assert(!lhdcv5BT_set_max_bitrate(handle, 8));
  assert(!lhdcv5BT_set_min_bitrate(handle, 3));
  assert(lhdcv5BT_set_auto_bitrate_index(handle, 9) == LHDC_FRET_INVALID_INPUT_PARAM);
  for (auto [index, expected] : {std::pair{5u, 400u}, {6u, 500u}, {7u, 900u}, {8u, 1000u}, {3u, 256u}}) {
    uint32_t bitrate{}, mode{};
    assert(!lhdcv5BT_set_auto_bitrate_index(handle, index));
    assert(!lhdcv5BT_get_bitrate(handle, &bitrate) && bitrate == expected);
    assert(!lhdcv5_enc_ffi_get_quality_mode(handle, &mode) && mode == LHDC_QUALITY_AUTO);
  }
  assert(!lhdcv5BT_set_bitrate(handle, 6));
  assert(lhdcv5BT_set_auto_bitrate_index(handle, 5) != 0);
  assert(!lhdcv5BT_free_handle(handle));
}

int main() {
  checkAutoBitrate();
  static_assert(sizeof(A2dpEncoderInterface) == 10 * sizeof(void *));
  static_assert(offsetof(A2dpEncoderInterface, set_current_encoder_info) == 8 * sizeof(void *));
  static_assert(offsetof(A2dpEncoderInterface, get_overflow_unit) == 9 * sizeof(void *));
  assert(api->set_current_encoder_info && api->get_overflow_unit);
  api->set_current_encoder_info(nullptr);
  assert(api->get_overflow_unit() == 360);
  assert(lhdcv5SwSourceCaps() == source && isLhdcv5CapabilityInfo(source.data()));
  assert(!isLhdcv5CodecInfo(nullptr) && !buildLhdcv5Header(nullptr, 4));
  uintptr_t raw[12]{uintptr_t(-8), 0x1234};
  auto obj = static_cast<uint8_t *>(createLhdcv5Software(5002, std::malloc,
      reinterpret_cast<uintptr_t>(construct), reinterpret_cast<uintptr_t>(&raw[2]), true, layout));
  assert(obj);
  const uintptr_t *table;
  std::memcpy(&table, obj, sizeof(table));
  assert(table[-2] == raw[0] && table[-1] == raw[1]);
  auto setPeer = reinterpret_cast<bool (*)(void *, const uint8_t *)>(table[layout.setPeerSlot]);
  auto setConfig = reinterpret_cast<uint8_t (*)(void *, const uint8_t *, bool, uint8_t *)>(table[layout.setConfigSlot]);
  Lhdcv5Info out{};
  assert(!setPeer(obj, nullptr) && setConfig(obj, source.data(), true, nullptr));
  assert(setConfig(obj, source.data(), false, out.data()));
  for (unsigned i = 0; i < 12; ++i) {
    auto bad = source;
    bad[i] = i < 9 ? bad[i] ^ 1 : 0;
    assert(!setPeer(obj, bad.data()) && setConfig(obj, bad.data(), true, out.data()));
  }
  for (unsigned invalid : {1, 0x10, 0x12}) {
    auto bad = source;
    bad[11] = invalid;
    assert(!setPeer(obj, bad.data()));
  }
  auto fallback = source;
  fallback[9] = 0x24;
  assert(!setConfig(obj, fallback.data(), true, out.data()));
  assert(lhdcv5SampleRate(out.data()) == 44100 && lhdcv5BitsPerSample(out.data()) == 24);
  assert(!out[12] && obj[layout.currentOff + 24] == 9);
  for (auto pos : {12, 13}) {
    auto invalid = out;
    invalid[pos] = 0x80;
    assert(setConfig(obj, invalid.data(), false, out.data()));
  }
  for (auto [hz, flag] : {std::pair{44100, 1}, {48000, 2}, {96000, 8}, {192000, 32}}) {
    rate = hz;
    for (auto bits : {16, 24}) for (auto q : {6, 7, 8, 9}) for (bool ll : {false, true}) {
      depth = bits;
      quality = q;
      int fmt[]{flag, bits == 16 ? 1 : 2};
      uint64_t params[]{0x8000u | quality, 0x5c000000u | unsigned(ll)};
      std::memcpy(obj + layout.userOff + 8, fmt, sizeof(fmt));
      std::memcpy(obj + layout.userOff + 24, params, sizeof(params));
      assert(setPeer(obj, source.data()));
      assert(!setConfig(obj, source.data(), true, out.data()));
      assert(lhdcv5SampleRate(out.data()) == hz && lhdcv5BitsPerSample(out.data()) == bits);
      assert(lhdcv5ChannelCount(out.data()) == 2 && out[12] == (ll ? 0x40 : 0));
      if (rate <= 48000 && quality == 8) {
        quality = 7;
        params[0] = 0x8007;
      }
      assert(!std::memcmp(obj + layout.currentOff + 24, params, sizeof(params)));
      assert(lhdcv5CodecTypeEquals(source.data(), out.data()) && !lhdcv5CodecEquals(source.data(), out.data()));
      assert(!setConfig(obj, out.data(), false, out.data()));
      exercise(obj, 1000);
    }
  }
  // 同一接続で再初期化せずにビットレートを切り替え、実フレームのサイズと連番を検査する。
  static_assert(sizeof(EncoderPeerParams) == 8);
  const uint8_t samsungPeer[]{0, 0, 0, 0, 1, 1, 0xe8, 0x03};
  EncoderPeerParams peer{};
  std::memcpy(&peer, samsungPeer, sizeof(peer));
  assert(!peer.reserved && peer.edr && peer.supports3Mbps && peer.mtu == 1000);
  samples = packets = sequence = readCount = 0;
  api->encoder_init(&peer, obj, readPcm, enqueue);
  // 自動モードのまま深い滞留で二段階下がり、再開時に 400 kbps に戻る。
  api->set_transmit_queue_length(10);
  quality = 3;
  api->send_frames(0);
  assert(packets);
  api->feeding_reset();
  quality = 9;
  api->send_frames(10000);
  api->encoder_cleanup();
  samples = packets = sequence = readCount = 0;
  api->encoder_init(&peer, obj, readPcm, enqueue);
  stop = reenter = true;
  for (unsigned target : {6, 8, 7, 9, 6}) {
    const uint64_t value = 0x8000 | target;
    std::memcpy(obj + layout.userOff + 24, &value, sizeof(value));
    assert(!setConfig(obj, source.data(), true, out.data()));
    quality = target;
    const unsigned before = packets;
    api->set_transmit_queue_length(1);
    api->send_frames(before * 10000);
    assert(packets == before + 1);
  }
  // 連番が 255 から 0 に戻る前後も時刻、フレーム数、送信先を検査する。
  for (unsigned i = 5; i <= 256; ++i) api->send_frames(i * 10000);
  assert(sequence == 257);
  api->encoder_cleanup();
  stop = false;
  auto restricted = source;
  restricted[9] = 0x10;
  restricted[10] = 0xd4;
  restricted[12] = 0x80;
  assert(setPeer(obj, restricted.data()));
  uint64_t requested = 0x8008;
  std::memcpy(obj + layout.userOff + 24, &requested, 8);
  assert(!setConfig(obj, restricted.data(), true, out.data()));
  assert(out[9] == 0x10 && out[10] == 0xd4 && !out[12] && obj[layout.currentOff + 24] == 5);
  for (auto invalid : {0xc4, 0x14, 0xd2}) {
    auto mismatch = out;
    mismatch[10] = invalid;
    assert(setConfig(obj, mismatch.data(), false, out.data()));
  }
  out[12] = 0x40;
  assert(setConfig(obj, out.data(), false, out.data()));
  rate = 48000;
  depth = 16;
  quality = 5;
  exercise(obj, 660);
  const auto diag = lhdcv5SwDiagSnapshot();
  assert(diag.frames == totalFrames && diag.frames > 1000 && diag.setPeerFail && diag.setConfigFail);
  assert(!diag.encoderFailures);
  EncoderPeerParams tiny{0, false, false, 2};
  api->encoder_init(&tiny, obj, readPcm, enqueue);
  assert(!api->get_effective_frame_size());
  api->send_frames(0);
  auto failure = lhdcv5SwDiagSnapshot();
  assert(failure.encoderInitHits == diag.encoderInitHits + 1 && failure.lastMtu == 2);
  assert(failure.sendHits == diag.sendHits + 1 && failure.headerHits == diag.headerHits);
  assert(failure.encoderFailures == 1 && std::string_view(failure.lastError) == "bad_mtu");
  api->encoder_init(nullptr, obj, readPcm, enqueue);
  failure = lhdcv5SwDiagSnapshot();
  assert(failure.lastMtu == -1 && std::string_view(failure.lastError) == "bad_args");
  obj[layout.localOtaOff] ^= 1;
  api->encoder_init(&peer, obj, readPcm, enqueue);
  failure = lhdcv5SwDiagSnapshot();
  assert(failure.encoderFailures == 3 && failure.lastMtu == 1000 && std::string_view(failure.lastError) == "bad_info");
  obj[layout.localOtaOff] ^= 1;
  exercise(obj, 660);
  std::free(obj);
  std::printf("LHDC v5: %u frames\n", totalFrames);
}
