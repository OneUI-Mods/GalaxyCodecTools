#include "AacLatmParser.h"
#include <cassert>
#include <vector>

using namespace codec;

namespace {
// ステレオの無音 AAC-LC フレームと、これを含む同期語なしの固定パケット。
constexpr std::array<uint8_t, 6> silence{0x21, 0x10, 0x04, 0x60, 0x8c, 0x1c};
constexpr std::array<uint8_t, 13> stereo44100{
    0x20, 0x00, 0x12, 0x10, 0x1f, 0xe0, 0x31, 0x08, 0x80, 0x23, 0x04, 0x60, 0xe0};
constexpr std::array<uint8_t, 13> stereo48000{
    0x20, 0x00, 0x11, 0x90, 0x1f, 0xe0, 0x31, 0x08, 0x80, 0x23, 0x04, 0x60, 0xe0};
constexpr std::array<uint8_t, 8> continuation{0x83, 0x10, 0x88, 0x02, 0x30, 0x46, 0x0e, 0x00};

struct Writer {
  std::vector<uint8_t> bytes;
  size_t count{};

  void put(uint32_t value, unsigned width) {
    while (width) {
      if (count % 8 == 0)
        bytes.push_back(0);
      bytes.back() |= ((value >> --width) & 1) << (7 - count % 8);
      ++count;
    }
  }
  void payload(std::span<const uint8_t> frame) {
    for (size_t i = 0; i < frame.size() / 255; ++i)
      put(255, 8);
    put(frame.size() % 255, 8);
    for (auto byte : frame)
      put(byte, 8);
  }
};

void fixedPackets() {
  AacLatmParser parser;
  std::array<uint8_t, 6> out;
  size_t length = 99;
  assert(!parser.parse(nullptr, 1, out, length) && !length);
  assert(parser.lastError() == AacLatmError::InvalidArgs);
  assert(!parser.parse(stereo44100.data(), 65536, out, length));
  assert(!parser.parse(continuation.data(), continuation.size(), out, length));
  assert(parser.lastError() == AacLatmError::NoFallback);
  assert(parser.parse(stereo44100.data(), stereo44100.size(), out, length));
  assert(parser.lastError() == AacLatmError::None);
  assert(out == silence && length == 6);
  auto extra = continuation;
  extra[0] = 0x82;
  assert(!parser.parse(extra.data(), extra.size(), out, length));
  assert(parser.lastError() == AacLatmError::TailMismatch && !length);
  assert(parser.config().sampleRate == 44100 && parser.config().channelCount == 2);
  assert(parser.config().csd[0] == 0x12 && parser.config().csd[1] == 0x10);
  const auto previous = parser.config();
  for (size_t n = 0; n < stereo48000.size(); ++n) {
    assert(!parser.parse(stereo48000.data(), n, out, length));
    assert(length == 0 && parser.config() == previous);
  }
  for (size_t n = 0; n < continuation.size(); ++n)
    assert(!parser.parse(continuation.data(), n, out, length));
  out.fill(0);
  assert(parser.parse(continuation.data(), continuation.size(), out, length));
  assert(out == silence && length == 6 && parser.config() == previous);
  assert(parser.parse(stereo48000.data(), stereo48000.size(), out, length));
  assert(out == silence && parser.config().sampleRate == 48000);
  assert(parser.config().csd[0] == 0x11 && parser.config().csd[1] == 0x90);
  assert(parser.parse(continuation.data(), continuation.size(), out, length));
  assert(parser.config().sampleRate == 48000);
  parser.reset();
  assert(!parser.parse(continuation.data(), continuation.size(), out, length));

  // 時刻フラグ、各個数、オブジェクト型、周波数、チャンネル、各種フラグを壊す。
  for (unsigned bit : {2, 8, 12, 15, 16, 21, 25, 28, 29, 30, 31, 32, 33, 34}) {
    auto packet = stereo44100;
    packet[bit / 8] ^= 0x80 >> (bit % 8);
    if (bit == 21)
      packet[3] ^= 0x80;  // 周波数インデックス 13 は予約値。
    assert(!parser.parse(packet.data(), packet.size(), out, length));
    assert(parser.lastError() == (bit >= 16 && bit < 32 ? AacLatmError::Asc : AacLatmError::MuxHeader));
  }
  constexpr uint8_t versionA[]{0x60};
  assert(!parser.parse(versionA, 1, out, length));
}

void sizes() {
  AacLatmParser parser;
  size_t length;
  std::array<uint8_t, 1024> out{};
  for (size_t n : {0, 1, 254, 255, 256, 510, 777, 1024}) {
    std::vector<uint8_t> frame(n);
    for (size_t i = 0; i < n; ++i)
      frame[i] = static_cast<uint8_t>(i * 73 + 0xa5);
    Writer packet;
    packet.put(0x20001210, 32);
    packet.put(0x3fc, 13);
    packet.payload(frame);
    if (!n) {
      assert(!parser.parse(packet.bytes.data(), packet.bytes.size(), out, length));
      continue;
    }
    assert(!parser.parse(packet.bytes.data(), packet.bytes.size(), std::span(out).first(n - 1), length));
    assert(parser.parse(packet.bytes.data(), packet.bytes.size(), out, length));
    assert(length == n && std::equal(frame.begin(), frame.end(), out.begin()));
    Writer same;
    same.put(1, 1);
    same.payload(frame);
    out.fill(0);
    assert(parser.parse(same.bytes.data(), same.bytes.size(), out, length));
    assert(length == n && std::equal(frame.begin(), frame.end(), out.begin()));
  }
  // 宣言長が残りの入力を超える場合は、十分に大きな出力先でも失敗する。
  const uint8_t shortPayload[]{0x82, 0, 0, 0};
  assert(!parser.parse(shortPayload, sizeof(shortPayload), out, length) && !length);
  assert(parser.lastError() == AacLatmError::PayloadLen);
  const uint8_t noLength[]{0x80, 0};
  assert(!parser.parse(noLength, sizeof(noLength), out, length) && !length);
  std::vector<uint8_t> excessive(65535, 0xff);
  assert(!parser.parse(excessive.data(), excessive.size(), out, length));
}

void optionalFields() {
  for (bool version : {false, true}) {
    Writer packet;
    packet.put(0, 1);
    packet.put(version, 1);
    if (version) {
      packet.put(0, 1);
      packet.put(3, 2);
      packet.put(0xabcdef01, 32);
    }
    packet.put(1, 1);
    packet.put(0, 13);
    if (version)
      packet.put(43, 10);
    packet.put(2, 5);
    packet.put(15, 4);
    packet.put(48000, 24);
    packet.put(1, 4);
    packet.put(0, 3);
    if (version)
      packet.put(0, 3);
    packet.put(0, 3);
    packet.put(255, 8);
    packet.put(1, 1);
    if (version)
      packet.put(10, 10);
    else {
      packet.put(0x100, 9);
      packet.put(10, 9);
    }
    packet.put(1, 1);
    packet.put(0xfa, 8);
    packet.payload(silence);
    packet.put(0x155, 10);
    AacLatmParser parser;
    std::array<uint8_t, 6> out{};
    size_t length;
    for (size_t n = 0; n < packet.bytes.size(); ++n)
      assert(!parser.parse(packet.bytes.data(), n, out, length));
    assert(parser.parse(packet.bytes.data(), packet.bytes.size(), out, length));
    assert(length == 6 && out == silence && parser.config() == AacConfig::lc(3, 1));
    assert(!parser.parse(continuation.data(), continuation.size(), out, length));
  }
}
}

int main() {
  fixedPackets();
  sizes();
  optionalFields();
}
