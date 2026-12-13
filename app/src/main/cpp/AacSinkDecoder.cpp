#include "AacSinkDecoder.h"
#include "AacLatmParser.h"
#include "SinkCodecPolicy.h"
#include <cstring>
#include <media/NdkMediaCodec.h>
#include <media/NdkMediaFormat.h>
#include <mutex>

namespace codec {
namespace {
constexpr char mime[] = "audio/mp4a-latm";

// 複数候補を含む能力通知は選択済みの設定として使わない。
AacConfig configFromCie(const uint8_t *info) {
  if (!isAacSinkCodecInfo(info))
    return {};
  const unsigned rateMask = (info[4] << 4) | (info[5] >> 4);
  const auto channels = info[5] & 0x0c;
  if (channels != 0x08 && channels != 0x04)
    return {};
  // CIE の最下位ビットは 96 kHz、最上位ビットは 8 kHz。
  for (unsigned index = 0; index < 12; ++index) {
    if (rateMask == (1u << index))
      return AacConfig::lc(index, channels == 0x08 ? 1 : 2);
  }
  return {};
}

// 純正の受信デコーダーと同様、全入口で一つのセッションを共有する。
std::mutex mutex;
DecodedDataCallback callback{};
AacLatmParser parser;
AacConfig fallback{}, active{};
AMediaCodec *decoder{};
uint64_t samples{};
std::array<uint8_t, UINT16_MAX> raw{};

void closeCodec() {
  if (decoder) {
    AMediaCodec_stop(decoder);
    AMediaCodec_delete(decoder);
    decoder = nullptr;
  }
  active = {};
  samples = 0;
}

void reset() {
  closeCodec();
  parser.reset();
  fallback = {};
  callback = nullptr;
}

bool init(DecodedDataCallback cb) {
  std::lock_guard lock(mutex);
  reset();
  callback = cb;
  return cb != nullptr;
}

void cleanup() {
  std::lock_guard lock(mutex);
  reset();
}

void configure(const uint8_t *info) {
  std::lock_guard lock(mutex);
  const auto next = configFromCie(info);
  if (next != fallback)
    parser.reset();
  fallback = next;
}

bool ensureCodec(const AacConfig &config) {
  if (decoder && active == config)
    return true;
  closeCodec();
  auto *candidate = AMediaCodec_createDecoderByType(mime);
  if (!candidate)
    return false;
  auto *format = AMediaFormat_new();
  if (!format) {
    AMediaCodec_delete(candidate);
    return false;
  }
  AMediaFormat_setString(format, "mime", mime);
  AMediaFormat_setInt32(format, "sample-rate", config.sampleRate);
  AMediaFormat_setInt32(format, "channel-count", config.channelCount);
  AMediaFormat_setBuffer(format, "csd-0", config.csd.data(), config.csd.size());
  AMediaFormat_setInt32(format, "is-adts", 0);
  const auto result = AMediaCodec_configure(candidate, format, nullptr, nullptr, 0);
  AMediaFormat_delete(format);
  if (result != AMEDIA_OK || AMediaCodec_start(candidate) != AMEDIA_OK) {
    AMediaCodec_delete(candidate);
    return false;
  }
  decoder = candidate;
  active = config;
  return true;
}

bool drain() {
  // 異常なデコーダーが形式変更を返し続けても、受信スレッドを占有しない。
  for (unsigned count = 0; count < 32; ++count) {
    AMediaCodecBufferInfo info{};
    const auto index = AMediaCodec_dequeueOutputBuffer(decoder, &info, 2000);
    if (index == AMEDIACODEC_INFO_TRY_AGAIN_LATER)
      return true;
    if (index == AMEDIACODEC_INFO_OUTPUT_FORMAT_CHANGED ||
        index == AMEDIACODEC_INFO_OUTPUT_BUFFERS_CHANGED)
      continue;
    if (index < 0)
      return false;
    bool valid = info.size >= 0 && info.offset >= 0;
    if (valid && info.size && !(info.flags & AMEDIACODEC_BUFFER_FLAG_CODEC_CONFIG)) {
      size_t capacity = 0;
      auto *buffer = AMediaCodec_getOutputBuffer(decoder, index, &capacity);
      const auto offset = static_cast<size_t>(info.offset);
      valid = buffer && offset <= capacity && static_cast<size_t>(info.size) <= capacity - offset;
      if (valid) {
        try {
          callback(buffer + offset, info.size);
        } catch (...) {
          valid = false;
        }
      }
    }
    if (AMediaCodec_releaseOutputBuffer(decoder, index, false) != AMEDIA_OK || !valid)
      return false;
  }
  return false;
}

bool decode(BtHdr *packet) {
  if (!packet || !packet->len)
    return false;
  std::lock_guard lock(mutex);
  size_t length;
  if (!callback || !parser.parse(packet->data + packet->offset, packet->len, raw, length, fallback) ||
      !ensureCodec(parser.config()))
    return false;

  const auto index = AMediaCodec_dequeueInputBuffer(decoder, 5000);
  if (index == AMEDIACODEC_INFO_TRY_AGAIN_LATER) {
    // 出力待ちで入力が詰まっている場合は、既存の PCM を先に引き取る。
    if (!drain())
      closeCodec();
    return false;
  }
  size_t capacity = 0;
  auto *buffer = index < 0 ? nullptr : AMediaCodec_getInputBuffer(decoder, index, &capacity);
  if (buffer && capacity >= length) {
    std::memcpy(buffer, raw.data(), length);
    const auto timestampUs = samples * 1000000 / active.sampleRate;
    if (AMediaCodec_queueInputBuffer(decoder, index, 0, length, timestampUs, 0) == AMEDIA_OK) {
      samples += 1024;
      if (drain())
        return true;
    }
  }
  // 入力バッファの所有権を返せなかった場合も含め、次のパケットで作り直す。
  closeCodec();
  return false;
}

void start() {
  // 同期モードでは最初のフレームで開始し、フラッシュ後はそのまま入力を再開する。
}

void suspend() {
  std::lock_guard lock(mutex);
  if (decoder && AMediaCodec_flush(decoder) != AMEDIA_OK)
    closeCodec();
}
}

const A2dpDecoderInterface *aacSinkDecoderInterface() noexcept {
  static constexpr A2dpDecoderInterface interface{init, cleanup, decode, start, suspend, configure};
  return &interface;
}
}
