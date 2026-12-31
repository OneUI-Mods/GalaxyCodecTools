#pragma once

#include "AptxAdaptiveCodec.h"
#include "BtHdr.h"

namespace codec {
constexpr int lhdcv5SwCodecIndex = 11;
constexpr uint64_t lhdcv5SwCodecId = (0x4c35ULL << 24) | (0x053aULL << 8) | 0xffULL;
static_assert(lhdcv5SwCodecId == 327307049727ULL);
constexpr char lhdcv5SwName[] = "LHDC V5";
using Lhdcv5Info = std::array<uint8_t, avdtCodecSize>;

struct Lhdcv5SwDiagSnapshot {
  uint64_t setPeerOk{}, setPeerFail{}, setConfigOk{}, setConfigFail{}, frames{}, encoderFailures{};
  uint64_t encoderInitHits{}, sendHits{}, headerHits{};
  int rate{}, lastMtu{};
  const char *lastError{"none"};
};

// Samsung のピア情報は EDR フラグの前に独自の 4 バイトを持つ。
struct EncoderPeerParams {
  uint32_t reserved{};
  bool edr{}, supports3Mbps{};
  uint16_t mtu{};
};
static_assert(offsetof(EncoderPeerParams, edr) == 4 &&
              offsetof(EncoderPeerParams, supports3Mbps) == 5 &&
              offsetof(EncoderPeerParams, mtu) == 6);
using SourceRead = uint32_t (*)(uint8_t *, uint32_t);
using SourceEnqueue = bool (*)(BtHdr *, size_t, uint32_t);
struct A2dpEncoderInterface {
  void (*encoder_init)(const EncoderPeerParams *, void *, SourceRead, SourceEnqueue);
  void (*encoder_cleanup)();
  void (*feeding_reset)();
  void (*feeding_flush)();
  uint64_t (*get_encoder_interval_ms)();
  int (*get_effective_frame_size)();
  void (*send_frames)(uint64_t);
  void (*set_transmit_queue_length)(size_t);
  void (*set_current_encoder_info)(const void *);
  uint64_t (*get_overflow_unit)();
};
static_assert(sizeof(A2dpEncoderInterface) == 10 * sizeof(void *));

const Lhdcv5Info &lhdcv5SwSourceCaps();
bool isLhdcv5CodecInfo(const uint8_t *info);
bool isLhdcv5CapabilityInfo(const uint8_t *info);
bool lhdcv5CodecTypeEquals(const uint8_t *a, const uint8_t *b);
bool lhdcv5CodecEquals(const uint8_t *a, const uint8_t *b);
int lhdcv5SampleRate(const uint8_t *info);
int lhdcv5BitsPerSample(const uint8_t *info);
int lhdcv5ChannelCount(const uint8_t *info);
void *createLhdcv5Software(int priority, AdaptiveAllocator allocate, uintptr_t constructor,
                           uintptr_t vtable, bool setConfigReturnsStatus, const AdaptiveLayout &verified);
const A2dpEncoderInterface *lhdcv5SwEncoder();
bool buildLhdcv5Header(BtHdr *buffer, uint16_t frames);
Lhdcv5SwDiagSnapshot lhdcv5SwDiagSnapshot();
}
