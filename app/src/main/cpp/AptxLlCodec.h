#pragma once

#include "AptxAdaptiveCodec.h"

namespace codec {
constexpr int aptxLlCodecIndex = 10;
constexpr uint64_t aptxLlCodecId = 0x02000affULL;
constexpr char aptxLlName[] = "AptX-LL";
constexpr int aptxLlPcmBits = 16;
using AptxLlInfo = std::array<uint8_t, avdtCodecSize>;
using AptxEncoderSlots = std::array<uintptr_t, 10>;
static_assert(sizeof(AptxEncoderSlots) == 10 * sizeof(void *));

struct AptxLlOta {
  uint8_t rates{}, channelMode{};
  bool bidirect{}, hasNewCaps{};
  uint16_t targetLevel{180}, initialLevel{360};
  uint8_t sraMaxRate{50}, sraAvgTime{1};
  uint16_t goodWorkingLevel{180};
};

struct AptxLlDiagSnapshot {
  uint64_t setPeerOk{}, setPeerFail{}, setConfigOk{}, setConfigFail{};
  int negotiatedRateHz{};
  bool hasNewCaps{};
};

bool isAptxLlCodecInfo(const uint8_t *info);
bool isAptxLlCapabilityInfo(const uint8_t *info);
bool parseAptxLlOta(const uint8_t *info, AptxLlOta &ota);
AptxLlInfo buildAptxLlOta(const AptxLlOta &ota);
AptxLlInfo buildAptxLlLegacyAptxInfo(uint8_t format);
const AptxLlInfo &aptxLlSourceCaps();
bool aptxLlCodecTypeEquals(const uint8_t *a, const uint8_t *b);
bool aptxLlCodecEquals(const uint8_t *a, const uint8_t *b);
int aptxLlSampleRate(const uint8_t *info);
int aptxLlChannelCount(const uint8_t *info);
AptxLlDiagSnapshot aptxLlDiagSnapshot();
void resetAptxLlDiag();
void *createAptxLl(int priority, AdaptiveAllocator allocate, uintptr_t constructor, uintptr_t vtable,
                   bool setConfigReturnsStatus, const AdaptiveLayout &verified);
const void *aptxLlEncoder(const void *stockAptxInterface, const AdaptiveLayout &verified);
}
