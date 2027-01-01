#pragma once

#include <array>
#include <cstddef>
#include <cstdint>
#include <cstring>

namespace codec {
// 純正の構造体には短い形式だけを格納し、AVDTP の送受信境界で変換する。
constexpr size_t avdtCodecSize = 20;
constexpr size_t avdtAdaptiveCodecLen = 42;
constexpr size_t avdtAdaptiveWireSize = avdtAdaptiveCodecLen + 1;
using AdaptiveWireInfo = std::array<uint8_t, avdtAdaptiveWireSize>;

struct AdaptiveFailure {
  const char *reason{"none"};
  uint8_t losc{}, rates{}, modes{};
};

enum class AdaptiveLatencyTier : uint8_t { Hq = 0, Ll = 1, Ull = 2 };
enum class AdaptiveAvdtRejKind { Ignore, Transient, CodecConfig };

struct AdaptiveDiagSnapshot {
  AdaptiveFailure peerFailure{}, configFailure{};
  uint64_t bldFail{}, halCfgFail{};
  const char *bldReason{"none"}, *halCfgReason{"none"};
  int halTag{}, halChannelMode{};
  uint32_t halFeatures{};
  uint8_t halCapExtVer{};
  bool peerHasExt{}, peerR22Cap{}, qhsActive{};
  uint8_t compatLevel{};
  bool ullRequested{}, ullFallback{}, ullActive{};
  uint64_t ullFallbackHits{}, standardEpoch{1};
  bool llRequested{}, llFallback{}, llActive{};
  uint64_t llFallbackHits{}, llEpoch{1};

  uint8_t peerCapExtVer{}, negotiatedMode{};
  uint32_t peerSupFeatures{}, negotiatedFeatures{};
  int negotiatedRateHz{};
  uint64_t setPeerOk{}, setPeerFail{}, setConfigOk{}, setConfigFail{};
  uint64_t prsHits{}, bldHits{}, transientRetryHits{};
  uint8_t peerRawLosc{}, peerRawSigId{};
  size_t peerRawLen{}, txRawLen{};
  AdaptiveWireInfo peerRawBytes{}, txRawBytes{};

  AdaptiveLatencyTier latencyTier(int rateHz) const {
    if (!llRequested || llFallback || compatLevel || rateHz != 48000) return AdaptiveLatencyTier::Hq;
    return ullRequested && !ullFallback ? AdaptiveLatencyTier::Ull : AdaptiveLatencyTier::Ll;
  }
};

AdaptiveDiagSnapshot adaptiveDiagSnapshot();
void setAptxAdaptiveQhsActive(bool enabled);
void setAptxAdaptiveUltraLowLatency(bool enabled);
void setAptxAdaptiveLowLatency(bool enabled);
bool shouldUseAptxAdaptiveLowLatency(int rateHz, uint64_t *epoch = nullptr);
bool triggerAptxAdaptiveLlFallback(const char *reason, uint8_t status, uint64_t epoch = 0);
void noteAptxAdaptiveLlMode(uint64_t epoch);
void resetAptxAdaptiveNegotiation(const char *reason = "reset");
bool isAptxAdaptiveCapabilityInfo(const uint8_t *info);
bool isCapabilityTlv(const uint8_t *p, size_t len);
AdaptiveAvdtRejKind classifyAptxAdaptiveAvdtRej(uint8_t errCode, uint8_t errParam, uint8_t sigId, uint8_t label);
bool shouldAbortPeerSepOnAvdtRej(uint8_t errCode, uint8_t sigId, bool isAdaptive, uint64_t nowMs = 0);
uint8_t noteAptxAdaptiveAvdtResult(bool rejected, uint8_t errCode, uint8_t errParam,
                                   uint8_t sigId = 0, uint8_t label = 0, uint64_t nowMs = 0);
bool consumeAptxAdaptiveTransientRetry(uint64_t nowMs = 0);
bool captureAptxAdaptivePeerTlv(const uint8_t *tlv, size_t len, uint8_t sigId, uint64_t nowMs = 0);
AdaptiveWireInfo buildAptxAdaptiveWireOta(const uint8_t *compactInfo, bool isCapability, bool r22Enabled);
size_t buildQtiAptxAdaptiveOffloadStart(const uint8_t *stdCmd, size_t stdLen, uint8_t *outCmd,
                                      size_t outCap, bool r22Enabled, uint64_t *llEpoch = nullptr,
                                      const uint8_t *compactInfo = nullptr);
bool expandAptxAdaptiveAvdtTlv(uint8_t *start, uint8_t **endPtr, size_t maxTotalBytes, bool r22Enabled);

// @Fexture69 さんの指摘に感謝。Itanium ABI の先頭への変位と型情報も元の表から引き継ぐ。
constexpr size_t vtablePrefix = 2;
struct AdaptiveLayout {
  size_t objectSize{}, stride{}, priorityOff{}, currentOff{}, capabilityOff{}, selectableOff{}, userOff{};
  size_t localOtaOff{}, peerCapsOff{}, peerConfigOff{};
  size_t vtableCount{}, setConfigSlot{}, setPeerSlot{}, initSlot{}, debugDumpSlot{};
  bool baseCtorHasCodecId{};

  auto copyVtable(uintptr_t vtable) const {
    std::array<uintptr_t, 16 + vtablePrefix> table{};
    std::memcpy(table.data(), reinterpret_cast<const uintptr_t *>(vtable) - vtablePrefix,
                (vtableCount + vtablePrefix) * sizeof(uintptr_t));
    return table;
  }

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
bool aptxAdaptiveCodecTypeEquals(const uint8_t *a, const uint8_t *b);
bool aptxAdaptiveCodecEquals(const uint8_t *a, const uint8_t *b);
int adaptiveSampleRate(const uint8_t *info);
bool buildAptxAdaptiveHalConfig(const uint8_t *config, uint8_t *hal, AdaptiveAllocator allocate,
                                bool r22Enabled = true);
// setCodecConfig の戻り値は Android 14 では bool、Android 15 以降では tA2DP_STATUS。
void *createAptxAdaptive(int priority, AdaptiveAllocator allocate, uintptr_t constructor,
                         uintptr_t vtable, bool setConfigReturnsStatus, const AdaptiveLayout &layout);
const void *adaptiveEncoder();
}
