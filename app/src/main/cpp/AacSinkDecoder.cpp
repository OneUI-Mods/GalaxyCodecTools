#include "AacSinkDecoder.h"
#include "NativeEvents.h"
#include "SinkCodecPolicy.h"
#include <atomic>
#include <cstring>
#include <media/NdkMediaCodec.h>
#include <media/NdkMediaFormat.h>
#include <mutex>
#include <vector>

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
AacConfig fallback{}, active{};
// PCM コールバック中の照会でも復号用のロックを取り直さない。
std::mutex diagMutex;
AacSinkDiagSnapshot diag;
std::atomic<uint64_t> decodedFrames{};

void recordConfig() {
  std::lock_guard lock(diagMutex);
  diag.activeSampleRate = active.sampleRate;
  diag.activeChannels = active.channelCount;
  diag.fallbackSampleRate = fallback.sampleRate;
  diag.fallbackChannels = fallback.channelCount;
  recordEvent("SINK_AAC", "active=%d/%d fallback=%d/%d", active.sampleRate, active.channelCount,
              fallback.sampleRate, fallback.channelCount);
}

bool failure(uint64_t AacSinkDiagSnapshot::*counter, const char *reason) {
  std::lock_guard lock(diagMutex);
  ++(diag.*counter);
  recordEvent("SINK_AAC", "%s", reason);
  return false;
}

DecodedDataCallback callback{};
uint64_t sessionGeneration{};
AacLatmParser parser;
AMediaCodec *decoder{};
uint64_t samples{};
std::array<uint8_t, UINT16_MAX> raw{};

void closeCodec() {
  if (decoder) {
    AMediaCodec_stop(decoder);
    AMediaCodec_delete(decoder);
    decoder = nullptr;
  }
  if (active.sampleRate) {
    active = {};
    recordConfig();
  }
  samples = 0;
}

void reset() {
  ++sessionGeneration;
  closeCodec();
  parser.reset();
  if (fallback.sampleRate) {
    fallback = {};
    recordConfig();
  }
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
  if (next != fallback) {
    parser.reset();
    fallback = next;
    recordConfig();
  }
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
  recordConfig();
  return true;
}

using PcmFrames = std::vector<std::vector<uint8_t>>;

bool drain(PcmFrames &frames) {
  int64_t timeoutUs = 2000;
  // 異常なデコーダーが形式変更を返し続けても、受信スレッドを占有しない。
  for (unsigned count = 0; count < 32; ++count) {
    AMediaCodecBufferInfo info{};
    const auto index = AMediaCodec_dequeueOutputBuffer(decoder, &info, timeoutUs);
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
          // 出力バッファは返却後に再利用される。フレーム境界を保ったまま退避する。
          frames.emplace_back(buffer + offset, buffer + offset + info.size);
          timeoutUs = 0;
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

bool decodeLocked(BtHdr *packet, PcmFrames &frames) {
  size_t length;
  if (!packet || !packet->len ||
      !parser.parse(packet->data + packet->offset, packet->len, raw, length, fallback)) {
    std::lock_guard guard(diagMutex);
    ++diag.parseFail;
    diag.lastParseError = packet && packet->len ? parser.lastError() : AacLatmError::InvalidArgs;
    recordEvent("SINK_AAC", "parse=%u", unsigned(diag.lastParseError));
    return false;
  }
  if (!ensureCodec(parser.config())) return failure(&AacSinkDiagSnapshot::codecFail, "configure");
  const auto drainFailed = [] {
    closeCodec();
    return failure(&AacSinkDiagSnapshot::drainFail, "drain");
  };
  auto index = AMediaCodec_dequeueInputBuffer(decoder, 5000);
  const bool retry = index == AMEDIACODEC_INFO_TRY_AGAIN_LATER;
  if (retry) {
    // 出力を引き取った後、一度だけ同じフレームの投入を再試行する。
    if (!drain(frames)) return drainFailed();
    index = AMediaCodec_dequeueInputBuffer(decoder, 2000);
    if (index < 0) {
      if (index != AMEDIACODEC_INFO_TRY_AGAIN_LATER) closeCodec();
      return failure(&AacSinkDiagSnapshot::inputTimeout, "input_timeout");
    }
  }
  size_t capacity = 0;
  auto *buffer = index < 0 ? nullptr : AMediaCodec_getInputBuffer(decoder, index, &capacity);
  if (buffer && capacity >= length) {
    std::memcpy(buffer, raw.data(), length);
    const auto timestampUs = samples * 1000000 / active.sampleRate;
    if (AMediaCodec_queueInputBuffer(decoder, index, 0, length, timestampUs, 0) == AMEDIA_OK) {
      samples += 1024;
      if (retry) {
        std::lock_guard guard(diagMutex);
        ++diag.requeuedAfterDrain;
      }
      if (!drain(frames)) return drainFailed();
      return true;
    }
  }
  // 入力バッファの所有権を返せなかった場合も含め、次のパケットで作り直す。
  closeCodec();
  return failure(&AacSinkDiagSnapshot::codecFail, "input");
}

bool decode(BtHdr *packet) {
  PcmFrames frames;
  std::unique_lock lock(mutex);
  if (!callback) return false;
  const auto deliver = callback;
  const auto generation = sessionGeneration;
  const bool ok = decodeLocked(packet, frames);
  // 再投入に失敗した場合も、それまでに回収した PCM は順に渡す。
  for (auto &frame : frames) {
    if (generation != sessionGeneration) break;
    lock.unlock();
    try {
      deliver(frame.data(), static_cast<uint32_t>(frame.size()));
      decodedFrames.fetch_add(1, std::memory_order_relaxed);
    } catch (...) {
      lock.lock();
      if (generation == sessionGeneration) closeCodec();
      return failure(&AacSinkDiagSnapshot::drainFail, "callback");
    }
    lock.lock();
  }
  return ok;
}

void start() {
  // 同期モードでは最初のフレームで開始し、フラッシュ後はそのまま入力を再開する。
}

void suspend() {
  std::lock_guard lock(mutex);
  ++sessionGeneration;
  if (decoder && AMediaCodec_flush(decoder) != AMEDIA_OK) {
    closeCodec();
    failure(&AacSinkDiagSnapshot::codecFail, "flush");
  }
}
}

AacSinkDiagSnapshot aacSinkDiagSnapshot() noexcept {
  std::lock_guard lock(diagMutex);
  auto result = diag;
  result.decodedFrames = decodedFrames.load(std::memory_order_relaxed);
  return result;
}

const A2dpDecoderInterface *aacSinkDecoderInterface() noexcept {
  static constexpr A2dpDecoderInterface interface{init, cleanup, decode, start, suspend, configure};
  return &interface;
}
}
