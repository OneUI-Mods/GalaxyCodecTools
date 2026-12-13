#pragma once

#include <array>
#include <cstddef>
#include <cstdint>

namespace codec {
constexpr size_t avdtCodecSize = 20;
struct AdaptiveLayout {
  size_t objectSize{}, stride{}, priorityOff{}, currentOff{}, capabilityOff{}, selectableOff{}, userOff{};
  size_t localOtaOff{}, peerCapsOff{}, peerConfigOff{};
  size_t vtableCount{}, setConfigSlot{}, setPeerSlot{}, initSlot{}, debugDumpSlot{};
  bool baseCtorHasCodecId{};

  bool operator==(const AdaptiveLayout &) const = default;
  bool valid() const {
    if (objectSize > 0x1000 || objectSize < 0x100 || currentOff < 0x50 ||
        currentOff >= objectSize || currentOff % 8 || stride < 24 || stride % 8 ||
        stride >= objectSize || initSlot < 4 || initSlot > 14) return false;
    return priorityOff == currentOff - 8 && capabilityOff == currentOff + stride &&
        selectableOff == currentOff + 2 * stride && userOff == currentOff + 3 * stride &&
        (localOtaOff == currentOff + 5 * stride || localOtaOff == currentOff + 6 * stride) &&
        peerCapsOff == localOtaOff + avdtCodecSize && peerConfigOff == peerCapsOff + avdtCodecSize &&
        ((peerConfigOff + avdtCodecSize + 7) & ~size_t{7}) == objectSize &&
        setConfigSlot == initSlot - 4 && setPeerSlot == initSlot - 1 &&
        debugDumpSlot == initSlot + 1 && vtableCount == debugDumpSlot + 1;
  }
};
constexpr uint64_t adaptiveCodecId = 0xad00d7ffULL;
constexpr char adaptiveName[] = "AptX-Adaptive";
// ADSP は 16-bit PCM を受け付けず、24-bit 入力の下位 8 bit がゼロなら 16-bit 音源と判定する。
constexpr int adaptivePcmBits = 24;
using AdaptiveAllocator = void *(*)(size_t);
using AdaptiveInfo = std::array<uint8_t, avdtCodecSize>;
using Ttp = std::array<uint8_t, 6>;
constexpr Ttp defaultTtp{69, 100, 100, 100, 100, 100};

struct AdaptiveOta {
  uint8_t rates{}, modes{};
  Ttp ttp = defaultTtp;
};

bool isAptxAdaptiveCodecInfo(const uint8_t *info);
bool parseAptxAdaptiveOta(const uint8_t *info, AdaptiveOta &ota);
AdaptiveInfo buildAptxAdaptiveOta(const AdaptiveOta &ota);
const AdaptiveInfo &aptxAdaptiveSourceCaps();
bool aptxAdaptiveCodecEquals(const uint8_t *a, const uint8_t *b);
int adaptiveSampleRate(const uint8_t *info);
bool buildAptxAdaptiveHalConfig(const uint8_t *config, uint8_t *hal, AdaptiveAllocator allocate);
// setCodecConfig の戻り値は Android 14 では bool、Android 15 以降では tA2DP_STATUS。
void *createAptxAdaptive(int priority, AdaptiveAllocator allocate, uintptr_t constructor,
                         uintptr_t vtable, bool setConfigReturnsStatus, const AdaptiveLayout &layout);
const void *adaptiveEncoder();
}
