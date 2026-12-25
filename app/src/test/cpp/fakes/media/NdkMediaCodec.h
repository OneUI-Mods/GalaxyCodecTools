#pragma once
#include "NdkMediaFormat.h"

// ホストテスト専用。入力は無音フレームと照合し、出力には位置を検証できる値を入れる。
enum {
  AMEDIA_OK = 0,
  AMEDIACODEC_INFO_TRY_AGAIN_LATER = -1,
  AMEDIACODEC_INFO_OUTPUT_FORMAT_CHANGED = -2,
  AMEDIACODEC_INFO_OUTPUT_BUFFERS_CHANGED = -3,
  AMEDIACODEC_BUFFER_FLAG_CODEC_CONFIG = 2,
};
struct AMediaCodecBufferInfo {
  int32_t offset, size;
  int64_t presentationTimeUs;
  uint32_t flags;
};
struct AMediaCodec {
  bool started{}, changed{};
  int queued{};
  std::array<uint8_t, 6> input{};
  std::array<uint8_t, 6> output{0, 0, 1, 2, 3, 4};
};
namespace fake {
inline AMediaFormat format;
inline int busyInputs{}, retries{}, drains{};
inline int outputCount{1}, outputSize{4}, lastTimeout{};
inline uint32_t outputFlags{};
inline int starts{}, stops{}, flushes{}, releases{}, callbacks{};
inline bool unavailable{}, invalidOutput{}, shortInput{}, failStart{};
}
inline AMediaCodec *AMediaCodec_createDecoderByType(std::string_view mime) {
  assert(mime == "audio/mp4a-latm");
  return fake::unavailable ? nullptr : new AMediaCodec;
}
inline int AMediaCodec_configure(AMediaCodec *, const AMediaFormat *format, void *, void *, int flags) {
  assert(format->mime == "audio/mp4a-latm" && format->adts == 0 && !flags);
  fake::format = *format;
  return AMEDIA_OK;
}
inline int AMediaCodec_start(AMediaCodec *codec) {
  if (fake::failStart)
    return -1;
  ++fake::starts;
  codec->started = codec->changed = true;
  return AMEDIA_OK;
}
inline int AMediaCodec_flush(AMediaCodec *codec) {
  assert(codec->started);
  ++fake::flushes;
  return AMEDIA_OK;
}
inline void AMediaCodec_stop(AMediaCodec *codec) {
  assert(codec->started);
  codec->started = false;
  ++fake::stops;
}
inline void AMediaCodec_delete(AMediaCodec *codec) {
  assert(!codec->started && !codec->queued);
  delete codec;
}
inline int AMediaCodec_dequeueInputBuffer(AMediaCodec *codec, int timeout) {
  assert(codec->started && (timeout == 5000 || timeout == 2000));
  if (timeout == 2000) ++fake::retries;
  if (fake::busyInputs > 0) {
    --fake::busyInputs;
    return AMEDIACODEC_INFO_TRY_AGAIN_LATER;
  }
  return 1;
}
inline uint8_t *AMediaCodec_getInputBuffer(AMediaCodec *codec, size_t index, size_t *capacity) {
  assert(index == 1);
  *capacity = fake::shortInput ? 5 : codec->input.size();
  return codec->input.data();
}
inline int AMediaCodec_queueInputBuffer(AMediaCodec *codec, size_t index, int offset, size_t length,
                                        uint64_t, int flags) {
  constexpr std::array<uint8_t, 6> frame{0x21, 0x10, 0x04, 0x60, 0x8c, 0x1c};
  assert(index == 1 && offset == 0 && length == frame.size() && codec->input == frame && !flags);
  codec->queued = fake::outputCount;
  return AMEDIA_OK;
}
inline int AMediaCodec_dequeueOutputBuffer(AMediaCodec *codec, AMediaCodecBufferInfo *info, int timeout) {
  fake::lastTimeout = timeout;
  ++fake::drains;
  if (codec->changed) {
    codec->changed = false;
    return AMEDIACODEC_INFO_OUTPUT_FORMAT_CHANGED;
  }
  if (!codec->queued)
    return AMEDIACODEC_INFO_TRY_AGAIN_LATER;
  *info = {2, fake::invalidOutput ? 5 : fake::outputSize, 0, fake::outputFlags};
  return 3;
}
inline uint8_t *AMediaCodec_getOutputBuffer(AMediaCodec *codec, size_t index, size_t *capacity) {
  assert(index == 3);
  *capacity = codec->output.size();
  return codec->output.data();
}
inline int AMediaCodec_releaseOutputBuffer(AMediaCodec *codec, size_t index, bool render) {
  assert(index == 3 && !render && codec->queued);
  --codec->queued;
  ++fake::releases;
  return AMEDIA_OK;
}
