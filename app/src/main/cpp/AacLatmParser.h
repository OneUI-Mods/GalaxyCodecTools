#pragma once

#include <algorithm>
#include <array>
#include <cstddef>
#include <cstdint>
#include <span>

namespace codec {
struct AacConfig {
  inline static constexpr std::array<int, 13> rates{
      96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350};
  int sampleRate{};
  int channelCount{};
  std::array<uint8_t, 2> csd{};

  static constexpr AacConfig lc(size_t index, int channels) {
    if (index >= rates.size() || (channels != 1 && channels != 2))
      return {};
    const auto asc = (2u << 11) | (index << 7) | (channels << 3);
    return {rates[index], channels, {static_cast<uint8_t>(asc >> 8), static_cast<uint8_t>(asc)}};
  }
  bool operator==(const AacConfig &) const = default;
};

enum class AacLatmError : uint8_t {
  None, InvalidArgs, MuxHeader, Asc, NoFallback, PayloadLen, TailMismatch, PayloadRead
};

// 同期語のない AudioMuxElement を一つずつ扱う。単一の AAC-LC ストリームに限定する。
class AacLatmParser {
  class Bits {
    const uint8_t *data;
    size_t position{}, limit;

  public:
    Bits(const uint8_t *bytes, size_t size) : data(bytes), limit(size * 8) {}
    size_t remaining() const { return limit - position; }
    bool skip(size_t count) {
      if (count > remaining())
        return false;
      position += count;
      return true;
    }
    bool read(unsigned count, uint32_t &value) {
      if (count > 32 || count > remaining())
        return false;
      value = 0;
      while (count) {
        const unsigned available = 8 - (position & 7);
        const unsigned take = std::min(count, available);
        const unsigned chunk = data[position / 8] >> (available - take);
        value = (value << take) | (chunk & ((1u << take) - 1));
        position += take;
        count -= take;
      }
      return true;
    }
    bool expect(unsigned count, uint32_t expected) {
      uint32_t value;
      return read(count, value) && value == expected;
    }
    bool latmValue(uint32_t &value) {
      uint32_t extra;
      return read(2, extra) && read(8 * (extra + 1), value);
    }
  };

  struct Mux {
    AacConfig config{};
    uint32_t otherBits{};
  } cached{};

  static bool readAsc(Bits &bits, AacConfig &config) {
    uint32_t type, index, channels;
    if (!bits.read(5, type))
      return false;
    if (type == 31) {
      uint32_t extension;
      if (!bits.read(6, extension))
        return false;
      type = 32 + extension;
    }
    if (type != 2 || !bits.read(4, index))
      return false;
    if (index == 15) {
      // 明示周波数は同じ周波数の標準インデックスへ変換し、常に 2 バイトの ASC にする。
      uint32_t frequency;
      if (!bits.read(24, frequency))
        return false;
      const auto &rates = AacConfig::rates;
      index = std::find(rates.begin(), rates.end(), static_cast<int>(frequency)) - rates.begin();
    }
    if (!bits.read(4, channels) || !bits.expect(3, 0))
      return false;
    config = AacConfig::lc(index, channels);
    return config.sampleRate != 0;
  }

  AacLatmError error{};

  bool readMux(Bits &bits, Mux &mux) {
    uint32_t version, ignored;
    if (!bits.read(1, version) ||
        (version && (!bits.expect(1, 0) || !bits.latmValue(ignored))))
      return false;
    // 全ストリーム同時刻、サブフレーム・プログラム・レイヤーは各一つ。
    if (!bits.expect(1, 1) || !bits.expect(6 + 4 + 3, 0))
      return false;
    error = AacLatmError::Asc;
    uint32_t ascBits = 0;
    if (version && (!bits.latmValue(ascBits) || ascBits > bits.remaining()))
      return false;
    const auto before = bits.remaining();
    if (!readAsc(bits, mux.config))
      return false;
    const auto consumed = before - bits.remaining();
    if (version && (ascBits < consumed || !bits.skip(ascBits - consumed)))
      return false;

    error = AacLatmError::MuxHeader;
    uint32_t other, crc;
    if (!bits.expect(3, 0) || !bits.skip(8) || !bits.read(1, other))
      return false;
    mux.otherBits = 0;
    if (other) {
      if (version) {
        if (!bits.latmValue(mux.otherBits))
          return false;
      } else {
        uint32_t more, part;
        do {
          if (mux.otherBits > (UINT32_MAX >> 8) || !bits.read(1, more) || !bits.read(8, part))
            return false;
          mux.otherBits = (mux.otherBits << 8) | part;
        } while (more);
      }
    }
    return bits.read(1, crc) && (!crc || bits.skip(8));
  }

public:
  void reset() noexcept { cached = {}; error = {}; }
  AacLatmError lastError() const noexcept { return error; }
  const AacConfig &config() const noexcept { return cached.config; }

  bool parse(const uint8_t *data, size_t size, std::span<uint8_t> output, size_t &length,
             AacConfig fallback = {}) noexcept {
    length = 0;
    error = AacLatmError::InvalidArgs;
    if (!data || !size || size > UINT16_MAX)
      return false;
    error = AacLatmError::MuxHeader;
    Bits bits(data, size);
    Mux next = cached;
    uint32_t same;
    if (!bits.read(1, same))
      return false;
    if (!same) {
      if (!readMux(bits, next))
        return false;
    } else if (!next.config.sampleRate) {
      // 接続途中で受信を始めた場合だけ、選択済みの CIE で初期設定を補う。
      error = AacLatmError::NoFallback;
      if (!fallback.sampleRate)
        return false;
      next.config = fallback;
    }

    error = AacLatmError::PayloadLen;
    size_t bytes = 0;
    uint32_t part;
    do {
      if (!bits.read(8, part) || part > output.size() - bytes)
        return false;
      bytes += part;
      if (bytes > bits.remaining() / 8)
        return false;
    } while (part == 255);
    if (!bytes)
      return false;
    error = AacLatmError::TailMismatch;
    const auto tail = bits.remaining() - bytes * 8;
    if (tail < next.otherBits || tail - next.otherBits >= 8)
      return false;

    // ペイロード先頭がバイト境界にない場合も、上位ビットから順に取り出す。
    error = AacLatmError::PayloadRead;
    for (size_t i = 0; i < bytes; ++i) {
      uint32_t byte;
      if (!bits.read(8, byte))
        return false;
      output[i] = static_cast<uint8_t>(byte);
    }
    // 切り詰められた新設定で継続パケットの復号を壊さない。
    cached = next;
    error = AacLatmError::None;
    length = bytes;
    return true;
  }
};
}
