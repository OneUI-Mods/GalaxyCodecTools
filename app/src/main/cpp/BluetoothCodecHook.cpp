#include "ElfScanner.h"
#include "Lhdcv5RuntimePatch.h"
#include "AptxAdaptiveCodec.h"
#include "AptxLlCodec.h"
#include "Lhdcv5SoftwareCodec.h"
#include "AvdtTransientRetry.h"
#include "NativeHookApi.h"
#include "NativeEvents.h"
#include <cinttypes>
#include "AacSinkDecoder.h"
#include "LeAudioVoipContext.h"
#include "SinkCodecPolicy.h"
#include "SbcXqCodec.h"
#include <algorithm>
#ifdef __ANDROID__
#include <android/api-level.h>
#include <dlfcn.h>
#include <sys/system_properties.h>
#endif
#include <atomic>
#include <bit>
#include <chrono>
#include <cstdio>
#include <cstring>
#include <jni.h>
#include <mutex>
#include <new>
#include <sys/mman.h>
#include <unistd.h>
#include <utility>

using namespace codec;

namespace {
using Support = bool (*)(int);
using SinkSupported = uint8_t (*)(const uint8_t *);
using GetDecoder = const A2dpDecoderInterface *(*)(const uint8_t *);
using Create = void *(*)(int, int);
using Alloc = void *(*)(size_t);
using SinkCtor = void (*)(void *, int);
using Update = void (*)(void *);
using GetInterface = const void *(*)(int);
using LeAudioPreferredMatch = bool (*)(const void *, const void *, uint8_t);
using LeAudioContextOverride = void (*)(void *, const uint16_t *);
using LeAudioEncodingMetadata = void (*)(void *, const void *);
using SysPropOptionalBool = uint16_t (*)(const char *);
using OsiPropGetBool = bool (*)(const char *, bool);

std::atomic<bool> masterEnabled{}, unlockAptxHd{}, unlockLhdcv5{}, unlockOpus{}, offloadAptxHd{};
std::atomic<bool> offloadLdac{}, ldacExamined{}, playbackScanned{};
std::atomic<uint64_t> ldacHalFallbackHits{};
std::atomic<bool> unlockSinkOpus{}, unlockSinkAac{};
std::atomic<bool> leAudioEnabled{false};
std::atomic<bool> leAudioPrefMatchReady{false};
std::atomic<uint64_t> leAudioPrefMatchHits{0};
std::atomic<LeAudioPreferredMatch> originalLeAudioPreferredMatch{nullptr};
std::atomic<bool> keepHighQualityInVoip{false};
std::atomic<uint64_t> leVoipCtxHits{0};
std::atomic<bool> leVoipCtxReady{false};
std::atomic<LeAudioContextOverride> originalLeAudioContextOverride{nullptr};
std::atomic<LeAudioEncodingMetadata> originalLeAudioEncodingMetadata{nullptr};
std::atomic<bool> hfpAptxVoiceEnabled{}, leAudioCodecExtEnabled{};
std::atomic<uint64_t> aptxVoicePropHits{}, leCodecExtPropHits{};
std::atomic<SysPropOptionalBool> originalSysPropOptionalBool{};
std::atomic<OsiPropGetBool> originalOsiPropGetBool{};
std::atomic<int32_t> opusPriority{4501};
std::atomic<uint64_t> hdHits{}, lhdcHits{}, opusHits{}, priorityHits{}, halHits{};
std::atomic<uint64_t> sinkOpusHits{}, sinkAacHits{}, sinkAacDecoderHits{}, sinkAacCtorHits{};
std::atomic<uint64_t> sinkCodecHits{};
std::atomic<Support> originalSupport{};
std::atomic<SinkSupported> originalSinkSupported{};
std::atomic<GetDecoder> originalGetDecoder{};
std::atomic<Create> originalCreate{};
std::atomic<Update> originalUpdate{};
std::atomic<InstallHook> installHook{};
std::atomic<RemoveHook> removeHook{};
std::atomic<bool> ready{}, examined{}, busy{}, pending{};
std::atomic<const char *> state{"waiting_api"};
Image image{};
Targets targets{};

bool enabled() { return ready.load() && masterEnabled.load(); }

std::atomic<bool> unlockAptxAdaptive{false}, aptxAdReady{false}, adaptiveExamined{false};
std::atomic<uint64_t> aptxAdHits{}, aptxAdHalHits{}, aptxAdOffloadHits{};
std::atomic<uint64_t> aptxAdInitHits{}, aptxAdEqualsHits{}, aptxAdLosslessHits{};
std::atomic<int> aptxAdRate{0};
std::atomic<bool> unlockLhdcv5Beta{}, lhdcv5SwReady{};
std::atomic<uint64_t> lhdcv5SwHits{}, lhdcv5SwInitHits{}, lhdcv5SwEncoderHits{}, lhdcv5SwCreateFail{};
std::atomic<uint64_t> lhdcv5SwTsHits{}, aptxLlTsHits{};
std::atomic<bool> unlockAptxLl{}, aptxLlReady{}, aptxLlExamined{}, sourceLoopPatched{};
std::atomic<bool> sourceListSplitPatched{}, sourceSepLoopPatched{}, sourceSepAdjustPatched{};
std::atomic<uint64_t> aptxLlHits{}, aptxLlInitHits{}, aptxLlEqualsHits{}, aptxLlEncoderHits{}, llCreateFail{};
std::atomic<const char *> llFailStep{"none"}, sourceLoopPatchError{"none"};
std::atomic<int> llFailRc{};
AptxAdaptiveTargets adaptive{};
using Info = const uint8_t *;
using IntQuery = int (*)(Info);
using Valid = bool (*)(Info);
std::atomic<IntQuery> originalIndex{}, originalBit{}, originalRate{}, originalDepth{}, originalChannels{};
std::atomic<Valid> originalSourceValid{}, originalPeerValid{};
std::atomic<bool (*)(bool, Info)> originalRtp{};
std::atomic<bool (*)(Info, Info)> originalVendorCodecTypeEquals{}, originalA2dpCodecEquals{};
std::atomic<bool (*)(int, uint8_t *)> originalVendorInitCodecConfig{};
std::atomic<bool (*)(Info, void *, uint16_t)> originalHeader{};
std::atomic<bool (*)(Info, const uint8_t *, uint32_t *)> originalPacketTimestamp{};
std::atomic<const void *(*)(Info)> originalEncoder{};
std::atomic<bool (*)(uint8_t *)> originalAdjust{};
std::atomic<const char *(*)(Info)> originalName{};
std::atomic<bool (*)(Info, uint8_t *)> originalHalConfig{};
std::atomic<void (*)(void *, void *)> originalOffload{};
std::atomic<void (*)(Info)> originalOffloadRsp{};
std::atomic<bool (*)(const void *, Info, bool, bool)> originalA2dpStarted{};
std::atomic<void (*)(void *, Info)> originalStartRejected{};
std::atomic<uint16_t (*)(Info, uint8_t)> originalAvdtStartReq{};
std::atomic<uint64_t> avdtStartRejHits{}, avdtStartReqFail{};
std::atomic<uint16_t> avdtLastStartReqRc{};
std::atomic<uint8_t (*)(void *, bool)> originalStartRequest{};
std::atomic<bool (*)(void *, const void *)> originalUpdateConfig{};
std::atomic<int (*)(void *)> originalStartSession{};

// 同じ通知の各バイトをまとめて公開する。別の通知を挟む連続リトライも集約する。
struct PlaybackProbe {
  std::atomic<uint64_t> hits{}, failures{};
  std::atomic<uint32_t> last{};
  std::atomic<int64_t> lastEventMs{-1};

  bool update(uint32_t value, bool failed = false, bool changesOnly = false) {
    if (failed) ++failures;
    const bool changed = last.exchange(value) != value;
    using namespace std::chrono;
    const auto now = duration_cast<milliseconds>(steady_clock::now().time_since_epoch()).count();
    auto previous = lastEventMs.load();
    if (!changed && previous >= 0 && (changesOnly || now - previous < 2000)) return false;
    return lastEventMs.compare_exchange_strong(previous, now) || changed;
  }
};
PlaybackProbe offloadRequest, offloadResponse, a2dpStarted, halStartRequest;

struct HalConfig {
  int sessionType{-1}, audioTag{-1}, codecType{-1}, specificTag{-1}, sampleRateHz{-1};
  bool operator==(const HalConfig &) const = default;

  void readAudio(Info config, const AptxAdaptiveTargets &layout) {
    std::memcpy(&audioTag, config + layout.halAudioTagOff, sizeof(audioTag));
    if (audioTag != 1) return;
    const auto codec = config + layout.halAudioCodecOff();
    std::memcpy(&codecType, codec, sizeof(codecType));
    std::memcpy(&specificTag, codec + 0x58, sizeof(specificTag));
  }
};

// 元の関数を呼ぶ間はロックせず、結果と呼び出し直前の構成を組にして公開する。
struct HalProbe : PlaybackProbe {
  std::mutex mutex;
  HalConfig config{};

  bool record(int result, bool failed, const HalConfig &sent) {
    std::lock_guard lock(mutex);
    ++hits;
    const bool changed = config != sent;
    config = sent;
    return update(uint32_t(result), failed, !failed) || changed;
  }

  struct Snapshot {
    uint64_t hits, failures;
    int result;
    HalConfig config;
  };
  Snapshot snapshot() {
    std::lock_guard lock(mutex);
    return {hits.load(), failures.load(), int32_t(last.load()), config};
  }
};
HalProbe halUpdateConfig, halStartSession;
std::atomic<bool> a2dpHalStarted{};
std::atomic<uint64_t> a2dpHalGeneration{};
std::mutex a2dpHalMutex;
std::atomic<uint64_t> halUpdateRecoverHits{}, halUpdateRecoverOk{};
thread_local bool inUpdateRecover{};
std::atomic<uint8_t (*)(void *, Info, uint16_t, uint8_t *, uint8_t)> originalAvdtPrs{};
std::atomic<void (*)(uint8_t **, const void *)> originalAvdtBld{};
using SetconfigHandler = void (*)(void *, Info);
std::atomic<SetconfigHandler> originalAvdtRej{}, originalAvdtRsp{};
using AvdtScbAbort = void (*)(void *, void *);
std::atomic<AvdtScbAbort> avdtScbSndAbort{};
std::atomic<uint64_t> avdtRejAbortHits{};
using DisableCurrentCodecFn = bool (*)(void *, const void *, uint8_t *, uint8_t *);
std::atomic<DisableCurrentCodecFn> originalDisableCurrentCodec{};
GenericAvdtTransientRetry genericTransientRetry;
std::atomic<uint64_t> avdtRejHits{}, avdtRspHits{};
std::atomic<uint64_t> avdtLastRejection{}, adLastRejection{}, adRejHits{}, adRspHits{};
std::atomic<uint64_t> halCalls{}, nullOrigHits{}, adCreateFail{}, sinkAacCtorFail{};
std::atomic<const char *> halSkipReason{"none"}, inlinePatchError{"none"};
std::atomic<const char *> coreFailStep{"none"}, adFailStep{"none"};
std::atomic<int> coreFailRc{}, adFailRc{};
constexpr uint64_t unknownCodec = UINT64_MAX;
std::atomic<uint64_t> lastTxCodec{unknownCodec};
thread_local uint64_t processingCodec = unknownCodec;
thread_local bool g_inOffloadStart{}, g_adaptiveOffloadMatched{};
thread_local AdaptiveInfo g_adaptiveOffloadInfo{};

bool lhdcv5SwEnabled() {
  return enabled() && !targets.hasLhdcv5Gate && unlockLhdcv5Beta && lhdcv5SwReady;
}
bool swInfo(Info info) { return lhdcv5SwEnabled() && isLhdcv5CodecInfo(info); }
bool llEnabled() { return enabled() && unlockAptxLl && aptxLlReady; }
bool llInfo(Info info) { return llEnabled() && isAptxLlCodecInfo(info); }
bool adaptiveEnabled() { return enabled() && unlockAptxAdaptive && aptxAdReady; }
bool adaptiveInfo(Info info) { return adaptiveEnabled() && isAptxAdaptiveCodecInfo(info); }
bool playbackDiagnosticsEnabled() { return adaptiveEnabled() || lhdcv5SwEnabled() || llEnabled(); }

// 登録中は元関数が未公開の場合がある。失敗時は追加経路を使わない。
template<class F> F loadOriginal(const std::atomic<F> &slot) {
  auto original = slot.load();
  if (!original) ++nullOrigHits;
  return original;
}

template<class F, class... Args> auto delegate(const std::atomic<F> &slot, Args... args) {
  auto original = loadOriginal(slot);
  return original ? original(args...) : decltype(original(args...)){};
}

using SbcSetCodecConfig = uint8_t (*)(void *, Info, bool, uint8_t *);
using IsCodecOffloadingEnabledFn = bool (*)(const void *codecConfig);
std::atomic<SbcSetCodecConfig> originalSbcSetCodecConfig{};
std::atomic<void (*)(void *)> originalSbcEncoderInit{};
std::array<std::atomic<IsCodecOffloadingEnabledFn>, 3> originalIsCodecOffloading{};
std::atomic<uint64_t> sbcXqOffloadGateHits{};
std::atomic<SbcXqMode> sbcXqMode{SbcXqMode::Off};
std::atomic<bool> sbcXqOffload{false};
std::atomic<bool> sbcXqAutoFallback{}, sbcXqPeerDual{}, sbcXqHalExamined{};
std::atomic<int> sbcXqPeerMaxBp{}, sbcXqTargetBp{}, sbcXqNegotiatedBp{}, sbcXqKbps{};
std::atomic<int> sbcXqHalBp{}, sbcXqHalMtu{}, sbcXqSwBp{}, sbcXqSwMtu{};
std::atomic<uint64_t> sbcXqHits{}, sbcXqHalHits{}, sbcXqSwHits{}, sbcXqRejHits{};
std::atomic<const char *> sbcXqReason{"off"};
// 設定更新、再交渉、拒否通知の順序を保つ。純正関数はロックの外で呼ぶ。
std::mutex sbcXqMutex;
bool sbcXqPending{};
int sbcXqHalRate{};
std::array<uint8_t, 7> sbcXqLastConfig{};

// 交渉に加えて、ソフトウェアまたは HAL のいずれかでビットプールを調整できることが必要。
bool sbcXqHooksReady() {
  return originalSbcSetCodecConfig && (originalSbcEncoderInit || originalUpdateConfig || originalHalConfig);
}

SbcXqMode effectiveSbcXqMode() {
  const auto mode = sbcXqMode.load();
  return mode != SbcXqMode::Off && sbcXqHooksReady() ? mode : SbcXqMode::Off;
}

bool sbcXqOffloadGateReady() {
  if (!ready.load() || !targets.hasSbcOffloadGate()) return false;
  for (size_t i = 0; i < targets.isCodecOffloadingEnabledCount; ++i)
    if (!originalIsCodecOffloading[i].load()) return false;
  return true;
}

// Java 側の経路変更通知を待つ間も、Dual Channel の SBC を ADSP に渡さない。
template<size_t Slot>
bool isCodecOffloadingEnabledHook(const void *codecConfig) {
  if (effectiveSbcXqMode() != SbcXqMode::Off && enabled() && codecConfig && !sbcXqAutoFallback.load()) {
    // AIDL と HIDL のどちらも先頭の 32 ビットが種別で、SBC は 1。
    int32_t codecType;
    std::memcpy(&codecType, codecConfig, sizeof(codecType));
    if (codecType == 1) {
      ++sbcXqOffloadGateHits;
      return false;
    }
  }
  return delegate(originalIsCodecOffloading[Slot], codecConfig);
}

void clearSbcXqNegotiation(const char *reason) {
  sbcXqNegotiatedBp = sbcXqTargetBp = sbcXqKbps = 0;
  sbcXqHalBp = sbcXqHalMtu = sbcXqSwBp = sbcXqSwMtu = sbcXqHalRate = 0;
  sbcXqLastConfig = {};
  sbcXqPending = false;
  sbcXqReason = reason;
}

// sbcXqMutex の保持中に、選択中のモードと累計を残して接続ごとの情報を破棄する。
void resetSbcXqNegotiation() {
  clearSbcXqNegotiation(sbcXqMode == SbcXqMode::Off ? "off" : "waiting");
  sbcXqPeerDual = false;
  sbcXqPeerMaxBp = 0;
  sbcXqAutoFallback = false;
}

void resetSbcXq(SbcXqMode mode) {
  std::lock_guard lock(sbcXqMutex);
  if (sbcXqMode == mode && !sbcXqAutoFallback && mode != SbcXqMode::Off) return;
  sbcXqMode = mode;
  resetSbcXqNegotiation();
}

int deviceApiLevel() {
#ifdef __ANDROID__
  return android_get_device_api_level();
#else
  return 35;
#endif
}

SbcXqConfig updateSbcXqNegotiation(Info peerCodecInfo, Info resultCodecConfig, bool success) {
  std::lock_guard lock(sbcXqMutex);
  const auto mode = effectiveSbcXqMode();
  if (mode == SbcXqMode::Off) return {};
  if (!success) {
    clearSbcXqNegotiation("config_failed");
    return {};
  }
  const auto config = computeSbcXqConfig(mode, peerCodecInfo, resultCodecConfig, sbcXqAutoFallback,
                                        sbcXqOffload.load());
  const bool validPeer = peerCodecInfo && peerCodecInfo[0] >= 6 && !peerCodecInfo[2];
  const bool dual = validPeer && (peerCodecInfo[3] & 4);
  const int peerMax = validPeer ? peerCodecInfo[6] : 0;
  const bool changed = sbcXqLastConfig != config.outResult || sbcXqPeerDual != dual ||
      sbcXqPeerMaxBp != peerMax || std::string_view(sbcXqReason.load()) != config.reason;
  sbcXqPeerDual = dual;
  sbcXqPeerMaxBp = peerMax;
  if (!config.applied) {
    clearSbcXqNegotiation(config.reason);
  } else {
    if (changed) {
      clearSbcXqNegotiation(config.reason);
      sbcXqLastConfig = config.outResult;
      sbcXqKbps = sbcDualChannelBitrateKbps(config.sampleRateHz, 8, 16, config.targetBp);
    }
    sbcXqNegotiatedBp = sbcXqTargetBp = config.targetBp;
    ++sbcXqHits;
  }
  if (changed)
    recordEvent("SBC_XQ_CFG", "reason=%s dual=%d peer=%d bp=%d hz=%u", config.reason, dual, peerMax,
                int(config.targetBp), config.sampleRateHz);
  return config;
}

uint8_t sbcSetCodecConfigHook(void *self, Info peerCodecInfo, bool isCapability, uint8_t *resultCodecConfig) {
  const auto orig = loadOriginal(originalSbcSetCodecConfig);
  if (!orig) return deviceApiLevel() >= 35 ? 0xff : 0;
  const auto status = orig(self, peerCodecInfo, isCapability, resultCodecConfig);
  if (sbcXqMode == SbcXqMode::Off || !enabled() || !self || !targets.hasSbcSetCodecConfig()) return status;
  auto *object = static_cast<uint8_t *>(self);
  if (!object[targets.sbcIsSourceOff]) return status;
  const auto config = updateSbcXqNegotiation(peerCodecInfo, resultCodecConfig,
                                             sbcSetCodecConfigSucceeded(status, deviceApiLevel()));
  if (!config.applied) return status;
  // 交渉状態のロックを解放してから、純正のコーデックと同じロックで OTA を更新する。
  std::lock_guard lock(*reinterpret_cast<std::recursive_mutex *>(object + 8));
  resultCodecConfig[3] = config.outResult[3];
  resultCodecConfig[6] = config.targetBp;
  auto *ota = object + targets.sbcOtaCodecConfigOff;
  if (ota[0] == 6 && ota[2] == 0) {
    ota[3] = config.outResult[3];
    ota[6] = config.targetBp;
  }
  return status;
}

// HAL への委譲中だけ呼び出し元の構成を差し替え、失敗時にも元の値を戻す。
struct SbcXqHalRestore {
  uint8_t *hal{};
  int32_t rate{}, minBp{}, maxBp{};

  ~SbcXqHalRestore() {
    if (!hal) return;
    std::memcpy(hal + 4, &rate, sizeof(rate));
    std::memcpy(hal + 0x24, &minBp, sizeof(minBp));
    std::memcpy(hal + 0x28, &maxBp, sizeof(maxBp));
  }
};

void adjustSbcXqHal(uint8_t *hal, SbcXqHalRestore *restore = nullptr) {
  const auto read = [hal](size_t offset) {
    int32_t value;
    std::memcpy(&value, hal + offset, sizeof(value));
    return value;
  };
  // channelMode、blockLength、numSubbands、allocMethod は各 1 バイト。
  if (read(0) != 1 || hal[0x1c] != 3 || hal[0x1d] != 16 || hal[0x1e] != 8) return;
  const auto mtu = read(8), hz = read(0x18), minBp = read(0x24), maxBp = read(0x28);
  if ((hz != 44100 && hz != 48000) || mtu < 0 || minBp < 0 || minBp > maxBp || maxBp > 255) return;
  std::lock_guard lock(sbcXqMutex);
  const auto mode = effectiveSbcXqMode();
  if (mode == SbcXqMode::Off || sbcXqAutoFallback) return;
  const auto adjusted = computeSbcXqHalAdjustment(mode, hz, minBp, maxBp, mtu);
  // 純正の計算が済んだ最終更新時だけ、同じ単位でビットレートを差し替える。
  const auto oldRate = restore ? read(4) : 0;
  const auto newRate = adjusted.halEncodedBitrate(oldRate);
  if (restore && (adjusted.changed || oldRate != newRate)) {
    restore->hal = hal;
    restore->rate = oldRate;
    restore->minBp = minBp;
    restore->maxBp = maxBp;
    std::memcpy(hal + 4, &newRate, sizeof(newRate));
  }
  if (adjusted.changed) {
    std::memcpy(hal + 0x24, &adjusted.minBp, sizeof(adjusted.minBp));
    std::memcpy(hal + 0x28, &adjusted.maxBp, sizeof(adjusted.maxBp));
  }
  ++sbcXqHalHits;
  const auto bp = adjusted.maxBp;
  const bool changed = sbcXqHalBp != bp || sbcXqHalMtu != mtu || sbcXqHalRate != hz;
  sbcXqHalBp = bp;
  sbcXqHalMtu = mtu;
  sbcXqHalRate = hz;
  // 経路が切り替わったら直前のソフトウェア側の値を残さない。
  sbcXqSwBp = sbcXqSwMtu = 0;
  sbcXqKbps = adjusted.bitrateKbps;
  if (changed) recordEvent("SBC_XQ_HAL", "hz=%d mtu=%d bp=%d->%d kbps=%d", hz, mtu, maxBp, bp, adjusted.bitrateKbps);
}

int readSbcEncoderMtu() {
  // 初期化関数の引数は SBC_ENC_PARAMS。ピア情報は同じ更新処理で確認した制御ブロックから読む。
  const auto base = targets.sbcEncoderMtu;
  if (!base || !image.canRead(base, 12)) return 0;
  uint16_t effectiveMtu, peerMtu;
  std::memcpy(&effectiveMtu, reinterpret_cast<Info>(base), sizeof(effectiveMtu));
  std::memcpy(&peerMtu, reinterpret_cast<Info>(base + 4 + offsetof(EncoderPeerParams, mtu)), sizeof(peerMtu));
  return sbcXqEncoderMtu(effectiveMtu, peerMtu);
}

void sbcEncoderInitHook(void *params) {
  const auto orig = loadOriginal(originalSbcEncoderInit);
  if (!orig) return;
  if (effectiveSbcXqMode() == SbcXqMode::Off || !enabled() || !params || sbcXqAutoFallback) return orig(params);
  // ソフトウェアエンコーダーには再計算前に kbps とビットプールを渡す。
  auto *bytes = static_cast<uint8_t *>(params);
  const auto read = [bytes](size_t offset) {
    int16_t value;
    std::memcpy(&value, bytes + offset, sizeof(value));
    return value;
  };
  const auto freq = read(0);
  if (read(2) != 1 || read(4) != 8 || read(8) != 16 || (freq != 2 && freq != 3))
    return orig(params);
  const int hz = freq == 2 ? 44100 : 48000;
  const int peerMtu = readSbcEncoderMtu();
  int negotiated;
  int16_t bp{};
  {
    std::lock_guard lock(sbcXqMutex);
    const auto mode = effectiveSbcXqMode();
    negotiated = sbcXqNegotiatedBp.load();
    if (mode != SbcXqMode::Off && !sbcXqAutoFallback && negotiated >= 38)
      bp = clampSbcXqBitpoolForMtu(mode, hz, sbcXqLastConfig[5], negotiated, peerMtu);
  }
  if (!bp) return orig(params);
  const uint16_t kbps = sbcDualChannelEncoderTargetKbps(hz, 8, 16, bp);
  std::memcpy(bytes + 0x0e, &kbps, sizeof(kbps));
  std::memcpy(bytes + 0x0c, &bp, sizeof(bp));
  orig(params);
  const int actual = read(0x0c);
  std::lock_guard lock(sbcXqMutex);
  ++sbcXqSwHits;
  if (sbcXqNegotiatedBp == negotiated) {
    sbcXqSwMtu = peerMtu;
    sbcXqSwBp = actual;
    sbcXqKbps = sbcDualChannelBitrateKbps(hz, 8, 16, actual);
  }
  recordEvent("SBC_XQ_SW", "hz=%d mtu=%d bp=%d actual=%d kbps=%d", hz, peerMtu, int(bp), actual, int(kbps));
}

uint16_t sysPropOptionalBoolHook(const char *key) {
  if (enabled() && hfpAptxVoiceEnabled.load() && key && std::strcmp(key, aptxVoiceKey) == 0) {
    ++aptxVoicePropHits;
    // 下位バイトが真偽値、上位バイトが値の有無を表す。
    return 0x0101u;
  }
  return delegate(originalSysPropOptionalBool, key);
}

bool osiPropGetBoolHook(const char *key, bool defaultValue) {
  if (enabled() && key) {
    if (hfpAptxVoiceEnabled.load() && std::strcmp(key, aptxVoiceKey) == 0) {
      ++aptxVoicePropHits;
      return true;
    }
    if (leAudioCodecExtEnabled.load() && (std::strcmp(key, leCodecExtKey) == 0 ||
        std::strcmp(key, "persist.vendor.qcom.bluetooth.lossless_aptx_adaptive_le.enabled") == 0)) {
      ++leCodecExtPropHits;
      return true;
    }
  }
  const auto original = loadOriginal(originalOsiPropGetBool);
  return original ? original(key, defaultValue) : defaultValue;
}

void leAudioContextOverrideHook(void *self, const uint16_t *contexts) {
  const auto orig = loadOriginal(originalLeAudioContextOverride);
  if (!orig) return;
  // マスター無効時の委譲漏れを指摘した @Fexture69 さんに感謝。
  if (!masterEnabled.load(std::memory_order_relaxed)) return orig(self, contexts);
  if (!keepHighQualityInVoip.load() || !self || !contexts) return orig(self, contexts);
  // 純正の Override は端末側の録音入力 [0] を +0x0c、再生出力 [1] を +0x0a に格納する。
  const uint8_t inCall = *(static_cast<const uint8_t *>(self) + 0x0e);
  const LeAudioVoipContext current{contexts[0], contexts[1]};
  const auto next = adjustLeAudioVoipContext(current, inCall);
  if (next == current) return orig(self, contexts);
  const uint16_t adjusted[2] = {next.sink, next.source};
  ++leVoipCtxHits;
  orig(self, adjusted);
}

void leAudioEncodingMetadataHook(void *self, const void *tracks) {
  const auto orig = loadOriginal(originalLeAudioEncodingMetadata);
  if (!orig) return;
  if (!masterEnabled.load(std::memory_order_relaxed)) return orig(self, tracks);
  // トラックの解析は純正に任せ、更新後の通話状態とエンコード用の値だけを参照する。
  orig(self, tracks);
  if (!keepHighQualityInVoip.load(std::memory_order_relaxed) || !self) return;
  auto *manager = static_cast<uint8_t *>(self);
  // 端末から見て +0x08 は入力側（sink）、+0x0a は再生出力側（source）。+0x0c の復号側は触らない。
  LeAudioVoipContext current{};
  std::memcpy(&current.sink, manager + 0x08, sizeof(current.sink));
  std::memcpy(&current.source, manager + 0x0a, sizeof(current.source));
  current.inVoip = manager[0x0f];
  const auto next = adjustLeAudioVoipContext(current, manager[0x0e]);
  if (next == current) return;
  std::memcpy(manager + 0x08, &next.sink, sizeof(next.sink));
  std::memcpy(manager + 0x0a, &next.source, sizeof(next.source));
  manager[0x0f] = next.inVoip;
  ++leVoipCtxHits;
}

// 純正の照合関数は先頭・末尾・確保領域の末尾を持つベクターを読み取るだけで、所有権は移らない。
struct VectorView {
  uintptr_t begin, end, cap;
};

bool leAudioPreferredMatchHook(const void *aseConfs, const void *reqs, uint8_t channelCount) {
  const auto orig = originalLeAudioPreferredMatch.load();
  if (!orig) return false;
  if (!enabled() || !leAudioEnabled.load() || !aseConfs || !reqs)
    return orig(aseConfs, reqs, channelCount);

  VectorView ase{}, req{};
  std::memcpy(&ase, aseConfs, sizeof(ase));
  std::memcpy(&req, reqs, sizeof(req));
  const size_t aseStride = targets.leAudioAseStride, reqStride = targets.leAudioReqStride;
  if (!ase.begin || ase.end < ase.begin || !req.begin || req.end < req.begin || !aseStride || !reqStride)
    return orig(aseConfs, reqs, channelCount);
  const size_t aseBytes = ase.end - ase.begin, reqBytes = req.end - req.begin;
  if (aseBytes % aseStride || reqBytes % reqStride) return orig(aseConfs, reqs, channelCount);
  const size_t aseCount = aseBytes / aseStride, reqCount = reqBytes / reqStride;
  if (aseCount > 1 && aseCount <= 8 && reqCount == 1) {
    // 1 台に複数の ASE がある場合、各 ASE が同じ要求を満たすか純正の判定で確認する。
    for (size_t i = 0; i < aseCount; ++i) {
      const auto begin = ase.begin + i * aseStride;
      const VectorView single{begin, begin + aseStride, begin + aseStride};
      if (!orig(&single, reqs, channelCount)) return false;
    }
    ++leAudioPrefMatchHits;
    return true;
  }
  return orig(aseConfs, reqs, channelCount);
}

// 種別、ベンダー番号、コーデック番号を一つの値で受け渡す。
constexpr uint64_t vendorCodec(uint32_t vendor, uint16_t codec) {
  return 0xff | (uint64_t(vendor) << 8) | (uint64_t(codec) << 40);
}

constexpr auto lhdcv5Id = vendorCodec(0x53a, 0x4c35);
std::atomic<bool> lhdcv5Examined{}, lhdcv5HalExamined{}, lhdcv5HalOk{}, lhdcv5EnqOk{};
std::atomic<bool> lhdcv5UserConfigExamined{}, lhdcv5UserConfigOk{};
std::atomic<const char *> lhdcv5UserConfigError{"none"};
std::atomic<Address> lhdcv5UserConfigPc{};
std::atomic<size_t> lhdcv5OvfFound{}, lhdcv5OvfPatched{};
std::atomic<const char *> lhdcv5OvfError{"none"}, lhdcv5HalError{"none"}, lhdcv5EnqError{"none"};
// @Fexture69 さんの指摘に感謝。同一ページの保護変更とフックの登録・解除を直列化する。
// キュー用のロックも兼ね、他のパッチ処理を呼び出す前に必ず解放する。
std::mutex codePatchMutex;
bool lhdcv5EnqExamined{};

void attemptLhdcv5EnqueuePatch() {
  if (!enabled() || !unlockLhdcv5 || !targets.hasLhdcv5Gate) return;
  // 送受信が重なった場合も、先に入った側の書き換えが終わるまで待つ。
  std::lock_guard lock(codePatchMutex);
  if (lhdcv5EnqExamined) return;
  lhdcv5EnqExamined = true;
  const auto plan = findLhdcv5EnqueueDualAudioPatch(image);
  const auto error = applyLhdcv5EnqueueDualAudioPatch(image, plan);
  lhdcv5EnqError = error ? error : "none";
  lhdcv5EnqOk = !error;
  recordEvent("LHDCV5_ENQ", "ok=%d err=%s", !error, lhdcv5EnqError.load());
}

// SEH の分岐は純正 LHDC の有無にかかわらず、ソフトウェア再生でも必要になる。
bool needsLhdcv5SehSetupCodecPatch() {
  return enabled() && !lhdcv5HalExamined &&
      ((targets.hasLhdcv5Gate && unlockLhdcv5) || lhdcv5SwEnabled() || llEnabled());
}

void attemptLhdcv5SehSetupCodecPatch() {
  if (!needsLhdcv5SehSetupCodecPatch() || lhdcv5HalExamined.exchange(true)) return;
  std::lock_guard lock(codePatchMutex);
  const auto hal = findLhdcv5SehSetupCodecPatch(image);
  const auto halError = applyLhdcv5SehSetupCodecPatch(image, hal);
  lhdcv5HalError = halError ? halError : "none";
  lhdcv5HalOk = !halError;
  recordEvent("LHDCV5_HAL", "ok=%d reg=%u err=%s", !halError, hal.fileReg, lhdcv5HalError.load());
}

bool needsLhdcv5SetCodecUserConfigPatch() {
  return enabled() && !lhdcv5UserConfigExamined && (lhdcv5SwEnabled() || llEnabled());
}

void attemptLhdcv5SetCodecUserConfigPatch() {
  if (!needsLhdcv5SetCodecUserConfigPatch() || lhdcv5UserConfigExamined.exchange(true)) return;
  std::lock_guard lock(codePatchMutex);
  const auto plan = findLhdcv5SetCodecUserConfigPatch(image);
  const auto error = applyLhdcv5SetCodecUserConfigPatch(image, plan);
  lhdcv5UserConfigPc = plan.instruction.pc;
  lhdcv5UserConfigError = error ? error : "none";
  lhdcv5UserConfigOk = !error;
  recordEvent("LHDCV5_USERCFG", "ok=%d limit=%u err=%s", !error, plan.originalLimit, lhdcv5UserConfigError.load());
}

void attemptLhdcv5RuntimePatches() {
  if (!enabled() || !unlockLhdcv5 || !targets.hasLhdcv5Gate || lhdcv5Examined.exchange(true)) return;
  {
    std::lock_guard lock(codePatchMutex);
    const auto checks = findLhdcv5OverflowChecks(image);
    const auto ovfError = applyLhdcv5OverflowPatch(image, checks);
    lhdcv5OvfFound = checks.count;
    lhdcv5OvfPatched = ovfError ? 0 : checks.count;
    lhdcv5OvfError = ovfError ? ovfError : "none";
    recordEvent("LHDCV5_OVF", "found=%zu patched=%zu err=%s", checks.count, lhdcv5OvfPatched.load(),
                lhdcv5OvfError.load());
  }
  // 通常は LHDC v5 の設定交渉まで Dual Audio の分岐を残す。
  if (originalAvdtBld.load() || originalAvdtPrs.load()) {
    std::lock_guard lock(codePatchMutex);
    if (!lhdcv5EnqExamined) {
      lhdcv5EnqError = "deferred";
      recordEvent("LHDCV5_ENQ", "deferred");
    }
  } else {
    attemptLhdcv5EnqueuePatch();
  }
}

struct MediaCodecId {
  uint64_t id{unknownCodec};
  uint8_t losc{};
  bool isCap{}, sbcDual{};

  bool adaptive() const { return id == vendorCodec(0xd7, 0xad); }
  auto name() const {
    std::array<char, 32> text{};
    const char *label = nullptr;
    switch (id) {
      case unknownCodec: label = "unknown"; break;
      case 0: label = "SBC"; break;
      case 2: label = "AAC"; break;
      case vendorCodec(0x4f, 0x01): label = "aptX"; break;
      case vendorCodec(0x0a, 0x02): label = "aptX-LL"; break;
      case vendorCodec(0xd7, 0x24): label = "aptX-HD"; break;
      case vendorCodec(0xd7, 0xad): label = "aptX-AD"; break;
      case vendorCodec(0x12d, 0xaa): label = "LDAC"; break;
      case lhdcv5Id: label = "LHDCv5"; break;
      case vendorCodec(0xe0, 0x01): label = "Opus"; break;
      case vendorCodec(0x75, 0x01):
      case vendorCodec(0x75, 0x0103): label = "SSC"; break;
    }
    if (label) std::snprintf(text.data(), text.size(), "%s", label);
    else if ((id & 255) == 255)
      std::snprintf(text.data(), text.size(), "vendor:%04x:%04x",
                    unsigned((id >> 8) & 0xffffffffu), unsigned((id >> 40) & 0xffffu));
    else std::snprintf(text.data(), text.size(), "type:%02x", unsigned(id));
    return text;
  }
};

// 純正の送信バッファでは長さ欄だけが元の値で、実体は最大 19 バイト。
MediaCodecId identifyCodec(Info p, size_t len, bool compact) {
  MediaCodecId found{};
  while (p && len >= 2) {
    const size_t size = compact && p[0] == 7 ? std::min<size_t>(p[1], avdtCodecSize - 1) : p[1];
    if (size > len - 2) return {};
    if (p[0] == 7) {
      if (found.losc) return {};
      const auto id = codecIdFromA2dpInfo(p + 1);
      if (id == unknownCodec) return {};
      found = {id, p[1], compact && isCapabilityTlv(p, size + 2)};
      if (p[3] == 0 && size >= 6) found.sbcDual = (p[4] & 15) == 4 && p[7] >= 38;
      if (p[3] == 0xff) {
        // 能力広告で直前の送信設定を上書きしない。LL は展開せずにそのまま判別できる。
        if (compact && found.id == vendorCodec(0x0a, 0x02)) found.isCap = isAptxLlCapabilityInfo(p + 1);
        // 周波数とビット深度が一つずつ選択されていない広告では Dual Audio を維持する。
        if (compact && found.id == lhdcv5Id)
          found.isCap = size < 10 || !std::has_single_bit(p[10] & 0x3fu) || !std::has_single_bit(p[11] & 7u);
      }
    }
    len -= size + 2;
    p += size + 2;
  }
  return len ? MediaCodecId{} : found;
}

// 起動時の設定後に Companion の検証が完了する場合も次の能力交渉に反映する。
void refreshAdaptiveQhs() {
#ifdef __ANDROID__
  char value[PROP_VALUE_MAX]{};
  __system_property_get("debug.galaxycodectools.qhs_nvm", value);
  setAptxAdaptiveQhsActive(std::strcmp(value, "1") == 0);
#endif
}

uint8_t avdtMsgPrsCfgHook(void *cfg, Info p, uint16_t len, uint8_t *elem, uint8_t sigId) {
  if (!enabled()) return delegate(originalAvdtPrs, cfg, p, len, elem, sigId);
  const auto codec = identifyCodec(p, len, false);
  struct Scope {
    uint64_t previous{processingCodec};
    ~Scope() { processingCodec = previous; }
  } scope;
  processingCodec = codec.id;
  if (codec.losc) {
    recordEvent("AVDT_PRS", "codec=%s losc=%u sig=%u", codec.name().data(), unsigned(codec.losc), unsigned(sigId));
    if (codec.id == lhdcv5Id && sigId == 3) attemptLhdcv5EnqueuePatch();
    if (codec.adaptive() && adaptiveEnabled()) {
      refreshAdaptiveQhs();
      captureAptxAdaptivePeerTlv(p, len, sigId);
    }
  }
  return delegate(originalAvdtPrs, cfg, p, len, elem, sigId);
}

bool adaptiveR22Enabled() {
#ifdef __ANDROID__
  char value[PROP_VALUE_MAX]{};
  __system_property_get("persist.vendor.qcom.bluetooth.aptxadaptiver2_2_support", value);
  return std::strcmp(value, "true") == 0;
#else
  return false;
#endif
}

void avdtMsgBldCfgHook(uint8_t **p, const void *cfg) {
  auto original = loadOriginal(originalAvdtBld);
  if (!original) return;
  auto start = p ? *p : nullptr;
  original(p, cfg);
  if (!enabled()) return;
  const auto codec = start && *p && *p >= start ? identifyCodec(start, *p - start, true) : MediaCodecId{};
  if (!codec.losc) return;
  if (!codec.isCap) {
    if (codec.id == lhdcv5Id) attemptLhdcv5EnqueuePatch();
    lastTxCodec = codec.id;
    if (effectiveSbcXqMode() != SbcXqMode::Off) {
      std::lock_guard lock(sbcXqMutex);
      // 候補の再選択ではなく、設定を実際に送信したときだけ応答待ちにする。
      sbcXqPending = codec.sbcDual && sbcXqNegotiatedBp >= 38;
    }
  }
  // 他形式の TLV は参照だけにとどめ、展開失敗にも数えない。
  if (codec.adaptive() && adaptiveEnabled()) {
    refreshAdaptiveQhs();
    expandAptxAdaptiveAvdtTlv(start, p, 512, adaptiveR22Enabled());
  } else {
    recordEvent("AVDT_BLD", "codec=%s losc=%u expanded=0 cap=%d", codec.name().data(), unsigned(codec.losc), codec.isCap);
  }
}

MediaCodecId currentCodec() {
  return {processingCodec == unknownCodec ? lastTxCodec.load() : processingCodec};
}

uint64_t avdtNowMs() {
  using namespace std::chrono;
  return duration_cast<milliseconds>(steady_clock::now().time_since_epoch()).count();
}

void avdtSetconfigRejHook(void *scb, Info data) {
  if (enabled()) {
    const auto codec = currentCodec();
    ++avdtRejHits;
    bool sbcXqFallbackTriggered = false;
    if (lastTxCodec == 0 && codec.id == 0 && data && isAvdtConfigSignal(data[4]) &&
        effectiveSbcXqMode() != SbcXqMode::Off) {
      std::lock_guard lock(sbcXqMutex);
      const bool wasPending = sbcXqPending;
      sbcXqPending = false;
      if (wasPending && sbcXqNegotiatedBp >= 38 && shouldSbcXqFallbackOnAvdtRej(data[0], data[1], data[4])) {
        sbcXqAutoFallback = true;
        sbcXqFallbackTriggered = true;
        ++sbcXqRejHits;
        recordEvent("SBC_XQ_REJ", "bp=%d err=%02x param=%02x sig=%u", sbcXqNegotiatedBp.load(),
                    unsigned(data[0]), unsigned(data[1]), unsigned(data[4]));
        clearSbcXqNegotiation("auto_fallback");
      }
    }
    // SBC XQ が今回の拒否で純正設定に戻る場合は、以前の拒否も引き継がない。
    if (data && !codec.adaptive() && codec.id != unknownCodec && !sbcXqFallbackTriggered)
      genericTransientRetry.noteRejection(codec.id, data[0], data[1], data[4], data[2], avdtNowMs());
    else
      genericTransientRetry.noteResponse();
    // 応答構造体の先頭 5 バイトだけを読み、別の通知と混ざらないよう一括で公開する。
    uint64_t fields = 0;
    if (data) {
      for (unsigned i = 0; i < 5; ++i) fields |= uint64_t(data[i]) << (8 * i);
      avdtLastRejection = fields;
    }
    if (adaptiveEnabled() && codec.adaptive()) {
      ++adRejHits;
      if (data) {
        noteAptxAdaptiveAvdtResult(true, data[0], data[1], data[4], data[2]);
        adLastRejection = fields;
      }
    }
    if (data)
      recordEvent("AVDT_REJ", "err=%02x param=%02x label=%u seid=%u sig=%u tx=%s", unsigned(data[0]),
                  unsigned(data[1]), unsigned(data[2]), unsigned(data[3]), unsigned(data[4]), codec.name().data());
    else recordEvent("AVDT_REJ", "null tx=%s", codec.name().data());
    // OPEN 拒否時は純正処理が peer_seid を消す前に ABORT をキューに積む。
    if (scb && data && shouldAbortPeerSepOnAvdtRej(data[0], data[4], adaptiveEnabled() && codec.adaptive())) {
      if (auto abortFn = avdtScbSndAbort.load()) {
        abortFn(scb, nullptr);
        ++avdtRejAbortHits;
        recordEvent("AVDT_ABORT_REJ", "err=%02x sig=%u tx=%s", unsigned(data[0]), unsigned(data[4]),
                    codec.name().data());
      }
    }
  }
  if (auto original = loadOriginal(originalAvdtRej)) original(scb, data);
}

void avdtSetconfigRspHook(void *scb, Info data) {
  if (enabled()) {
    genericTransientRetry.noteResponse();
    const auto codec = currentCodec();
    const auto hits = ++avdtRspHits;
    if (lastTxCodec == 0 && codec.id == 0 && effectiveSbcXqMode() != SbcXqMode::Off) {
      std::lock_guard lock(sbcXqMutex);
      sbcXqPending = false;
    }
    if (adaptiveEnabled() && codec.adaptive()) {
      ++adRspHits;
      noteAptxAdaptiveAvdtResult(false, 0, 0);
    }
    recordEvent("AVDT_RSP", "seid=%d count=%llu tx=%s", data ? int(data[3]) : -1,
                static_cast<unsigned long long>(hits), codec.name().data());
  }
  if (auto original = loadOriginal(originalAvdtRsp)) original(scb, data);
}

bool btaAvCoDisableCurrentCodecHook(void *btaAvCo, const void *peerAddress, uint8_t *codecInfo, uint8_t *sepInfoIdx) {
  // 構成の一時拒否の直後だけ、純正の再オープン処理に同じコーデックと SEP を渡す。
  if (adaptiveEnabled() && codecInfo && isAptxAdaptiveCodecInfo(codecInfo) && consumeAptxAdaptiveTransientRetry())
    return true;
  if (enabled() && codecInfo && !isAptxAdaptiveCodecInfo(codecInfo)) {
    const auto codecId = codecIdFromA2dpInfo(codecInfo);
    GenericAvdtTransientRetry::ConsumedRetry consumed;
    if (genericTransientRetry.consume(codecId, avdtNowMs(), &consumed)) {
      recordEvent("AVDT_REJ_RETRY", "codec=%s count=%u err=%02x/%02x sig=%u", MediaCodecId{codecId}.name().data(),
                  consumed.count, unsigned(consumed.errCode), unsigned(consumed.errParam), unsigned(consumed.sigId));
      return true;
    }
  }
  return delegate(originalDisableCurrentCodec, btaAvCo, peerAddress, codecInfo, sepInfoIdx);
}

void btaAvOffloadRspHook(Info param) {
  if (playbackDiagnosticsEnabled() && param) {
    uint16_t opcode, length;
    std::memcpy(&opcode, param, sizeof(opcode));
    std::memcpy(&length, param + 2, sizeof(length));
    if (length) {
      Info buffer;
      std::memcpy(&buffer, param + 8, sizeof(buffer));
      if (buffer) {
        const unsigned status = buffer[0], subOp = length >= 2 ? buffer[1] : 0;
        ++offloadResponse.hits;
        if (offloadResponse.update((uint32_t(opcode) << 16) | (subOp << 8) | status, status != 0))
          recordEvent("OFFLOAD_RSP", "op=%04x sub=%u st=%02x", unsigned(opcode), subOp, status);
      }
    }
  }
  if (auto original = loadOriginal(originalOffloadRsp)) original(param);
}

bool btifA2dpOnStartedHook(const void *peer, Info start, bool local, bool pendingStart) {
  if (!playbackDiagnosticsEnabled()) return delegate(originalA2dpStarted, peer, start, local, pendingStart);
  ++a2dpStarted.hits;
  // 元関数が通知を解放する可能性があるため、引数は委譲前に読み取る。
  const unsigned status = start ? start[2] : 0, initiator = start ? start[3] : 0;
  const unsigned suspending = start ? start[4] : 0;
  const bool ok = delegate(originalA2dpStarted, peer, start, local, pendingStart);
  const auto value = status | (suspending << 8) | (initiator << 16) |
                     (unsigned(pendingStart) << 24) | (unsigned(ok) << 25);
  if (a2dpStarted.update(value, status != 0))
    recordEvent("A2DP_STARTED", "st=%u susp=%u pend=%d ok=%d init=%u",
                status, suspending, pendingStart, ok, initiator);
  return ok;
}

void btaAvStartRejectedHook(void *scb, Info data) {
  if (playbackDiagnosticsEnabled()) {
    // 純正関数は第 2 引数を参照しない。イベント共用体の種別を推測して読まない。
    ++avdtStartRejHits;
    recordEvent("AVDT_START_REJ", "data=%d", data != nullptr);
  }
  delegate(originalStartRejected, scb, data);
}

uint16_t avdtStartReqHook(Info handles, uint8_t count) {
  const auto rc = delegate(originalAvdtStartReq, handles, count);
  if (rc && playbackDiagnosticsEnabled()) {
    avdtLastStartReqRc = rc;
    ++avdtStartReqFail;
    recordEvent("AVDT_START_REQ", "rc=%u", unsigned(rc));
  }
  return rc;
}

uint8_t a2dpTransportStartRequestHook(void *self, bool lowLatency) {
  const auto ack = delegate(originalStartRequest, self, lowLatency);
  if (playbackDiagnosticsEnabled()) {
    ++halStartRequest.hits;
    if (halStartRequest.update(ack | (unsigned(lowLatency) << 8)))
      recordEvent("HAL_START_REQ", "ack=%u ll=%d", unsigned(ack), lowLatency);
  }
  return ack;
}

Info readHalSession(void *self, HalConfig &sent, Info expected = nullptr);
int halClientStartSessionHook(void *self);

void resetA2dpHalSession() {
  std::lock_guard lock(a2dpHalMutex);
  a2dpHalStarted = false;
  ++a2dpHalGeneration;
}

bool halClientUpdateAudioConfigHook(void *self, const void *config) {
  const auto generation = a2dpHalGeneration.load();
  const bool sbcEnabled = enabled() && effectiveSbcXqMode() != SbcXqMode::Off;
  const bool observe = playbackDiagnosticsEnabled() || sbcEnabled;
  HalConfig sent;
  bool ok;
  {
    SbcXqHalRestore restore;
    if (config && adaptive.halAudioTagOff >= 0x68 && (observe || enabled())) {
      sent.readAudio(static_cast<Info>(config), adaptive);
      if (sbcEnabled && !sbcXqAutoFallback && sent.audioTag == 1 && sent.codecType == 1 && sent.specificTag == 0)
        adjustSbcXqHal(const_cast<uint8_t *>(static_cast<Info>(config)) + adaptive.halAudioCodecOff(), &restore);
    }
    ok = delegate(originalUpdateConfig, self, config);
    // PCM 構成は補聴器や LE Audio と共通なので、復旧先のセッション種別も確認する。
    HalConfig sessionCfg;
    if (!ok && enabled() && self && config && originalStartSession.load() &&
        a2dpHalStarted && generation == a2dpHalGeneration &&
        (sent.audioTag == 0 || sent.audioTag == 1) && !inUpdateRecover &&
        readHalSession(self, sessionCfg) != nullptr && (sessionCfg.sessionType == 1 || sessionCfg.sessionType == 2)) {
      struct RecoveryGuard {
        RecoveryGuard() { inUpdateRecover = true; }
        ~RecoveryGuard() { inUpdateRecover = false; }
      } guard;
      ++halUpdateRecoverHits;
      const int startRc = halClientStartSessionHook(self);
      if (startRc == 0 && enabled() && generation == a2dpHalGeneration)
        ok = delegate(originalUpdateConfig, self, config);
      if (ok) ++halUpdateRecoverOk;
      recordEvent("HAL_UPD_REC", "rc=%d ok=%d atag=%d", startRc, ok, sent.audioTag);
    }
  }
  if (observe && halUpdateConfig.record(ok, !ok, sent))
    recordEvent("HAL_UPD_CFG", "ok=%d atag=%d ctype=%d stag=%d", ok,
                sent.audioTag, sent.codecType, sent.specificTag);
  return ok;
}

Info readHalSession(void *self, HalConfig &sent, Info expected) {
  if (!self || !adaptive.hasLdacLayout()) return nullptr;
  Info transport;
  std::memcpy(&transport, static_cast<Info>(self) + adaptive.halTransportOff, sizeof(transport));
  if (!transport || (expected && transport != expected)) return nullptr;
  const auto audioBase = adaptive.halTransportAudioOff();
  sent.sessionType = transport[audioBase - 8];
  sent.readAudio(transport + audioBase, adaptive);
  if (sent.audioTag == 1) {
    sent.sampleRateHz = 0;
    if (sent.specificTag == 4 || (sent.codecType == 1 && sent.specificTag == 0) ||
        (sent.codecType == 5 && sent.specificTag == 2))
      std::memcpy(&sent.sampleRateHz, transport + audioBase + adaptive.halAudioCodecOff() + 0x18, sizeof(sent.sampleRateHz));
  }
  return transport;
}

bool retryLdacSession(void *self, Info transport, const HalConfig &sent) {
  // 拒否後に構成が切り替わっていたら、古いポインタにも新しいコーデックにも書き込まない。
  HalConfig current;
  if (!readHalSession(self, current, transport) || current != sent) return false;
  const auto codecBase = adaptive.halTransportAudioOff() + adaptive.halAudioCodecOff();
  auto &quality = const_cast<uint8_t *>(transport)[codecBase + 0x1d];
  if (quality < 1 || quality > 3) return false;
  // ビットレートを保ち品質を HIGH にして一度再試行する。失敗時には元の品質を復元する。
  struct RestoreQuality {
    uint8_t &quality;
    const uint8_t original;
    bool committed{};
    ~RestoreQuality() { if (!committed) quality = original; }
  } restore{quality, quality};
  quality = 0;
  if (delegate(originalStartSession, self) != 0) return false;
  restore.committed = true;
  ++ldacHalFallbackHits;
  recordEvent("LDAC_HAL_FB", "q=%u->0", unsigned(restore.original));
  return true;
}

int halClientStartSessionHook(void *self) {
  const auto generation = a2dpHalGeneration.load();
  const bool observe = playbackDiagnosticsEnabled() ||
      (enabled() && (offloadLdac || effectiveSbcXqMode() != SbcXqMode::Off));
  HalConfig sent;
  const auto transport = enabled() ? readHalSession(self, sent) : nullptr;
  uint64_t llEpoch = 0;
  if (sent.codecType == 8 && sent.specificTag == 4 && adaptiveEnabled())
    shouldUseAptxAdaptiveLowLatency(sent.sampleRateHz, &llEpoch);
  const auto start = loadOriginal(originalStartSession);
  int rc = start ? start(self) : -1;
  if (llEpoch && rc != 0 && rc != -16)
    triggerAptxAdaptiveLlFallback("hal_start", static_cast<uint8_t>(rc), llEpoch);
  if (rc == -71 && enabled() && generation == a2dpHalGeneration && offloadLdac.load() && transport &&
      sent.sessionType == 2 && sent.audioTag == 1 && sent.codecType == 5 && sent.specificTag == 2 &&
      retryLdacSession(self, transport, sent))
    rc = 0;
  if ((rc == 0 || rc == -16) && (sent.sessionType == 1 || sent.sessionType == 2 || !adaptive.hasLdacLayout())) {
    // 純正の開始処理中に切断された場合、その成功を次の接続に持ち越さない。
    std::lock_guard lock(a2dpHalMutex);
    if (enabled() && generation == a2dpHalGeneration) a2dpHalStarted = true;
  }
  // 開始済みのセッションへの再呼び出しは失敗に含めない。
  if (!observe) ++halStartSession.hits;
  else if (halStartSession.record(rc, rc != 0 && rc != -16, sent))
    recordEvent("HAL_START_SES", "rc=%d ses=%d atag=%d ctype=%d stag=%d hz=%d", rc,
                sent.sessionType, sent.audioTag, sent.codecType, sent.specificTag, sent.sampleRateHz);
  return rc;
}

struct VscComplete {
  uint16_t opcode, paramLen;
  uint8_t *paramBuf;
};
using VscCb = void (*)(VscComplete *);
using VendorCommand = void (*)(uint16_t, uint8_t, uint8_t *, VscCb);
std::atomic<VendorCommand> originalVsc{};
constexpr uint16_t standardOpcode = 0xfd5d, qtiOpcode = 0xfc0a;
std::atomic<uint64_t> qtiStartHits{}, qtiStartFail{}, qtiStopHits{};
std::atomic<unsigned> qtiLastStatus{}, qtiModeLastStatus{};

// 応答は別スレッドや送信中の再入でも届く。状態の更新だけをロック内で行う。
std::mutex qtiMutex;
constexpr uint64_t qtiPendingTimeoutMs = 5000;
uint64_t qtiPendingSinceMs{}, qtiPendingGen{};
bool qtiOwned{}, qtiStartPending{}, qtiStopPending{}, qtiStopQueued{}, qtiPriorOwned{}, nativeStartPending{};
std::atomic<bool> standardExamined{};
std::atomic<uint64_t> stdOffloadLlFallbackEpoch{}, stdOffloadLlHits{}, stdOffloadLlFallbackHits{};
std::array<uint8_t, 57> stdOffloadBackup{};
bool nativeStartPatchedLatency{};
uint64_t nativeStartLlEpoch{};
uint64_t qtiStartLlEpoch{}, qtiModeLlEpoch{}, qtiModeGen{}, qtiModeSinceMs{};
VscCb startCb{}, stopCb{};

void clearQtiModeLocked() {
  qtiModeLlEpoch = 0;
  qtiModeSinceMs = 0;
  ++qtiModeGen;
}

void clearQtiModeState() {
  std::lock_guard lock(qtiMutex);
  // 設定を無効にしてもセッションは続くため、所有権と START / STOP の応答先は維持する。
  clearQtiModeLocked();
}

uint64_t armQtiModeLocked(uint64_t epoch) {
  qtiModeLlEpoch = epoch;
  qtiModeSinceMs = avdtNowMs();
  return qtiModeGen;
}

void clearQtiPendingLocked() {
  qtiStartPending = nativeStartPending = qtiStopPending = qtiStopQueued = false;
  qtiPriorOwned = nativeStartPatchedLatency = false;
  startCb = stopCb = nullptr;
  qtiStartLlEpoch = nativeStartLlEpoch = 0;
  clearQtiModeLocked();
  qtiPendingSinceMs = 0;
  ++qtiPendingGen;
}

const char *expireStaleQtiPendingLocked(uint64_t nowMs) {
  const bool modeExpired = qtiModeLlEpoch && nowMs >= qtiModeSinceMs &&
                           nowMs - qtiModeSinceMs >= qtiPendingTimeoutMs;
  if (modeExpired) clearQtiModeLocked();
  if (!(qtiStartPending || nativeStartPending || qtiStopPending) ||
      nowMs < qtiPendingSinceMs || nowMs - qtiPendingSinceMs < qtiPendingTimeoutMs)
    return modeExpired ? "qti_mode" : nullptr;
  const char *operation = qtiStartPending ? "qti_start" : nativeStartPending ? "native_start" : "stop";
  // QTI の START が未完了なら、予約済みの STOP はまだ送信されていない。
  if (qtiStartPending) qtiOwned = qtiPriorOwned;
  else if (qtiStopPending) qtiOwned = false;
  clearQtiPendingLocked();
  return operation;
}

void resetQtiVscState(const char *reason) {
  bool active;
  {
    std::lock_guard lock(qtiMutex);
    active = qtiOwned || qtiStartPending || nativeStartPending || qtiStopPending || qtiModeLlEpoch;
    qtiOwned = false;
    clearQtiPendingLocked();
  }
  if (active) recordEvent("QTI_RESET", "reason=%s", reason);
}

// VSC の応答には要求ごとの引数を渡せない。失効やコントローラ停止のたびに入口を替え、遅着を区別する。
constexpr size_t qtiCallbackSlots = 32;
template<auto respond>
VscCb qtiCallbackFor(uint64_t generation) {
  static constexpr auto callbacks = []<size_t... slots>(std::index_sequence<slots...>) {
    return std::array<VscCb, sizeof...(slots)>{[](VscComplete *p) { respond(p, slots); }...};
  }(std::make_index_sequence<qtiCallbackSlots>{});
  return callbacks[generation % qtiCallbackSlots];
}

uint8_t vscStatus(const VscComplete *p) {
  return p && p->paramLen && p->paramBuf ? p->paramBuf[0] : 0x1f;
}

void replyStandard(VscCb cb, uint8_t status, uint8_t subop) {
  if (!cb) return;
  uint8_t params[]{status, subop};
  // STOP 失敗を純正側が START 失敗として扱わないようにする。
  VscComplete response{(status && subop == 2) ? uint16_t{2} : standardOpcode, 2, params};
  cb(&response);
}

void qtiStopResponseCb(VscComplete *p, size_t slot) {
  uint8_t status;
  VscCb cb;
  {
    std::lock_guard lock(qtiMutex);
    if (!qtiStopPending || qtiStopQueued || slot != qtiPendingGen % qtiCallbackSlots) return;
    status = vscStatus(p);
    qtiOwned = false;
    clearQtiModeLocked();
    qtiStopPending = false;
    qtiPendingSinceMs = 0;
    cb = stopCb;
    stopCb = nullptr;
  }
  qtiLastStatus = status;
  recordEvent("QTI_STOP_RSP", "st=%02x", unsigned(status));
  replyStandard(cb, status, 2);
}

void nativeStopResponseCb(VscComplete *p, size_t slot) {
  VscCb cb;
  {
    std::lock_guard lock(qtiMutex);
    if (!qtiStopPending || qtiStopQueued || slot != qtiPendingGen % qtiCallbackSlots) return;
    qtiStopPending = false;
    qtiPendingSinceMs = 0;
    cb = stopCb;
    stopCb = nullptr;
  }
  if (cb) cb(p);
}

void sendPendingStop(bool useQti, uint64_t generation) {
  {
    std::lock_guard lock(qtiMutex);
    // START の応答先から再入して Bluetooth がオフになった場合は、予約していた STOP を送らない。
    if (!qtiStopPending || generation != qtiPendingGen) return;
    qtiStopQueued = false;
    qtiPendingSinceMs = avdtNowMs();
  }
  if (!useQti) {
    uint8_t stop[]{2};
    return delegate(originalVsc, standardOpcode, sizeof(stop), stop, qtiCallbackFor<nativeStopResponseCb>(generation));
  }
  uint8_t cmd[]{0x05, 0};
  ++qtiStopHits;
  delegate(originalVsc, qtiOpcode, sizeof(cmd), cmd, qtiCallbackFor<qtiStopResponseCb>(generation));
}

void sendQtiHqMode() {
  uint8_t mode[]{0x13, 1, 5, 2, 0, 0x10};
  delegate(originalVsc, qtiOpcode, sizeof(mode), mode, nullptr);
}

void qtiModeResponseCb(VscComplete *p, size_t slot);

void sendQtiLatencyMode(bool ull, uint64_t modeGen) {
  uint8_t mode[]{0x13, 1, 5, 2, 0, static_cast<uint8_t>(ull ? 0x40 : 0x20)};
  delegate(originalVsc, qtiOpcode, sizeof(mode), mode, qtiCallbackFor<qtiModeResponseCb>(modeGen));
}

void qtiModeResponseCb(VscComplete *p, size_t slot) {
  uint64_t epoch, modeGen;
  {
    std::lock_guard lock(qtiMutex);
    if (!qtiModeLlEpoch || slot != qtiModeGen % qtiCallbackSlots) return;
    expireStaleQtiPendingLocked(avdtNowMs());
    if (!qtiModeLlEpoch) return;
    epoch = qtiModeLlEpoch;
    clearQtiModeLocked();
  }
  if (!enabled()) return;
  const auto status = vscStatus(p);
  qtiModeLastStatus = status;
  recordEvent("QTI_MODE_RSP", "st=%02x", unsigned(status));
  if (!status) return noteAptxAdaptiveLlMode(epoch);
  if (!triggerAptxAdaptiveLlFallback("vsc_mode", status, epoch)) return;
  bool retryLl;
  {
    std::lock_guard lock(qtiMutex);
    if (!enabled() || !qtiOwned || qtiStopPending || qtiModeLlEpoch || qtiStartPending || nativeStartPending) return;
    const auto state = adaptiveDiagSnapshot();
    retryLl = state.llEpoch == epoch + 1 && state.ullFallback &&
              state.latencyTier(48000) == AdaptiveLatencyTier::Ll;
    if (retryLl) modeGen = armQtiModeLocked(state.llEpoch);
    else if (state.llEpoch != epoch || !state.llFallback) return;
  }
  if (retryLl) sendQtiLatencyMode(false, modeGen);
  else sendQtiHqMode();
}

void qtiStartResponseCb(VscComplete *p, size_t slot) {
  std::unique_lock lock(qtiMutex);
  if (!qtiStartPending || slot != qtiPendingGen % qtiCallbackSlots) return;
  const auto status = vscStatus(p);
  const auto generation = qtiPendingGen;
  const bool stopping = qtiStopQueued;
  const auto llEpoch = qtiStartLlEpoch;
  const auto state = adaptiveDiagSnapshot();
  const auto tier = state.latencyTier(48000);
  const bool ll = adaptiveEnabled() && !status && !stopping && llEpoch == state.llEpoch && !qtiModeLlEpoch &&
                  tier != AdaptiveLatencyTier::Hq;
  const auto modeGen = ll ? armQtiModeLocked(llEpoch) : 0;
  qtiStartPending = false;
  qtiPendingSinceMs = stopping ? avdtNowMs() : 0;
  qtiOwned = !status || qtiPriorOwned;
  const bool useQti = qtiOwned;
  const auto cb = startCb;
  startCb = nullptr;
  lock.unlock();
  qtiLastStatus = status;
  if (status) ++qtiStartFail;
  recordEvent("QTI_START_RSP", "st=%02x", unsigned(status));
  if (status && llEpoch) triggerAptxAdaptiveLlFallback("vsc_start", status, llEpoch);
  if (!status && !stopping && adaptiveEnabled()) {
    if (ll) sendQtiLatencyMode(tier == AdaptiveLatencyTier::Ull, modeGen);
    else sendQtiHqMode();
  }
  replyStandard(cb, status, 1);
  if (stopping) sendPendingStop(useQti, generation);
}

void nativeStartResponseCb(VscComplete *p, size_t slot) {
  bool stopping, useQti;
  uint64_t generation;
  VscCb cb;
  {
    std::unique_lock lock(qtiMutex);
    if (!nativeStartPending || slot != qtiPendingGen % qtiCallbackSlots) return;
    const auto status = vscStatus(p);
    generation = qtiPendingGen;
    stopping = qtiStopQueued;
    if (nativeStartPatchedLatency) {
      nativeStartPatchedLatency = false;
      if (!status) {
        ++stdOffloadLlHits;
        uint32_t codec;
        std::memcpy(&codec, stdOffloadBackup.data() + 1, sizeof(codec));
        recordEvent("STD_LL_OK", "max_lat=60 codec=%u", unsigned(codec));
      } else if (!stopping && enabled()) {
        // 世代を保存し、切断や設定変更後の接続に拒否結果を持ち越さない。
        stdOffloadLlFallbackEpoch = nativeStartLlEpoch;
        ++stdOffloadLlFallbackHits;
        recordEvent("STD_LL_FB", "st=%02x", unsigned(status));
        auto retry = stdOffloadBackup;
        qtiPendingSinceMs = avdtNowMs();
        lock.unlock();
        return delegate(originalVsc, standardOpcode, retry.size(), retry.data(),
                        qtiCallbackFor<nativeStartResponseCb>(generation));
      }
    }
    nativeStartPending = false;
    qtiPendingSinceMs = stopping ? avdtNowMs() : 0;
    if (!status) qtiOwned = false;
    useQti = qtiOwned;
    cb = startCb;
    startCb = nullptr;
  }
  if (cb) cb(p);
  if (stopping) sendPendingStop(useQti, generation);
}

void btmVendorSpecificCommandHook(uint16_t opcode, uint8_t len, uint8_t *buf, VscCb cb) {
  const auto send = loadOriginal(originalVsc);
  if (!send) return;
  if (opcode != standardOpcode || !buf || !len) return send(opcode, len, buf, cb);
  const char *expired;
  uint64_t generation;
  if (buf[0] == 2) {
    bool busy, owned;
    {
      std::lock_guard lock(qtiMutex);
      expired = expireStaleQtiPendingLocked(avdtNowMs());
      generation = qtiPendingGen;
      busy = qtiStopPending;
      owned = qtiOwned;
      if (!busy && (owned || qtiStartPending || nativeStartPending)) {
        stopCb = cb;
        qtiStopPending = true;
        if (qtiStartPending || nativeStartPending) {
          // STOP の予約だけでは送信済み START の期限を延ばさない。
          qtiStopQueued = true;
          return;
        }
        qtiPendingSinceMs = avdtNowMs();
      }
    }
    if (expired) recordEvent("QTI_PEND_EXP", "op=%s", expired);
    if (busy) return replyStandard(cb, 0x0c, 2);
    if (owned) return sendPendingStop(true, generation);
    return send(opcode, len, buf, cb);
  }
  if (len != 57 || buf[0] != 1) return send(opcode, len, buf, cb);
  uint8_t cmd[66];
  uint64_t llEpoch = 0;
  const bool adaptiveStart = g_adaptiveOffloadMatched;
  const bool useQti = adaptiveStart && adaptiveEnabled() &&
      buildQtiAptxAdaptiveOffloadStart(buf, len, cmd, sizeof(cmd), adaptiveR22Enabled(), &llEpoch,
                                      g_adaptiveOffloadInfo.data()) == sizeof(cmd);
  // 番号を aptX HD に置き換えた後は、無効化や復元失敗でも標準 START に戻せない。
  if (adaptiveStart && !useQti) {
    recordEvent("QTI_START", "build_fail");
    return replyStandard(cb, 0x12, 1);
  }
  bool busy, trackNative, patchLatency;
  std::array<uint8_t, 57> patched;
  {
    std::lock_guard lock(qtiMutex);
    expired = expireStaleQtiPendingLocked(avdtNowMs());
    generation = qtiPendingGen;
    busy = qtiStartPending || nativeStartPending || qtiStopPending;
    const auto state = adaptiveDiagSnapshot();
    patchLatency = !useQti && enabled() && state.llRequested && !buf[5] && !buf[6] &&
                   stdOffloadLlFallbackEpoch != state.standardEpoch;
    trackNative = !useQti && (qtiOwned || patchLatency);
    if (!busy && (useQti || trackNative)) {
      clearQtiModeLocked();
      qtiPendingSinceMs = avdtNowMs();
      startCb = cb;
      if (useQti) {
        // 非同期応答は送信した START のバッファ設定と対応させる。
        qtiStartLlEpoch = llEpoch;
        qtiPriorOwned = qtiOwned;
        qtiOwned = qtiStartPending = true;
      } else {
        nativeStartPending = true;
        nativeStartPatchedLatency = patchLatency;
        if (patchLatency) {
          nativeStartLlEpoch = state.standardEpoch;
          std::memcpy(stdOffloadBackup.data(), buf, len);
          patched = stdOffloadBackup;
          patched[5] = 60;
          patched[6] = 0;
        }
      }
    }
  }
  if (expired) recordEvent("QTI_PEND_EXP", "op=%s", expired);
  if (busy) return replyStandard(cb, 0x0c, 1);
  if (!useQti) {
    return send(opcode, len, patchLatency ? patched.data() : buf,
                trackNative ? qtiCallbackFor<nativeStartResponseCb>(generation) : cb);
  }
  ++qtiStartHits;
  recordEvent("QTI_START", "rate=%u mtu=%u", unsigned(cmd[9]), unsigned(cmd[15] | (cmd[16] << 8)));
  send(qtiOpcode, sizeof(cmd), cmd, qtiCallbackFor<qtiStartResponseCb>(generation));
}

void btaAvVendorOffloadStartHook(void *control, void *data) {
  const bool observe = adaptiveEnabled();
  if (observe) ++offloadRequest.hits;
  struct Scope {
    bool saved = g_inOffloadStart;
    bool matched = g_adaptiveOffloadMatched;
    AdaptiveInfo previous = std::exchange(g_adaptiveOffloadInfo, AdaptiveInfo{});
    Scope() { g_inOffloadStart = true; g_adaptiveOffloadMatched = false; }
    ~Scope() {
      g_adaptiveOffloadInfo = saved ? previous : AdaptiveInfo{};
      g_inOffloadStart = saved;
      g_adaptiveOffloadMatched = matched;
    }
  } scope;
  if (auto original = loadOriginal(originalOffload)) original(control, data);
  const bool ad = g_adaptiveOffloadMatched;
  if (observe && offloadRequest.update(ad)) recordEvent("OFFLOAD_REQ", "ad=%d", ad);
}

int vendorSourceCodecIndexHook(Info info) {
  if (swInfo(info)) return lhdcv5SwCodecIndex;
  if (llInfo(info)) return aptxLlCodecIndex;
  if (!adaptiveInfo(info)) return delegate(originalIndex, info);
  if (!g_inOffloadStart) return 5;
  // コントローラに渡すフレーム形式の選択時だけ aptX HD と同じ番号を使う。
  g_adaptiveOffloadMatched = true;
  g_adaptiveOffloadInfo.fill(0);
  std::copy_n(info, std::min<size_t>(info[0] + 1, g_adaptiveOffloadInfo.size()), g_adaptiveOffloadInfo.begin());
  ++aptxAdOffloadHits;
  return 3;
}

bool sourceValid(Info info) { return swInfo(info) || llInfo(info) || adaptiveInfo(info) || delegate(originalSourceValid, info); }
bool peerValid(Info info) { return swInfo(info) || llInfo(info) || adaptiveInfo(info) || delegate(originalPeerValid, info); }
bool usesRtp(bool protection, Info info) {
  if (swInfo(info)) return true;
  if (llInfo(info)) return protection;
  return adaptiveInfo(info) || delegate(originalRtp, protection, info);
}
bool vendorCodecTypeEquals(Info a, Info b) {
  if (swInfo(a) || swInfo(b)) return lhdcv5CodecTypeEquals(a, b);
  if (llInfo(a) || llInfo(b)) return aptxLlCodecTypeEquals(a, b);
  // One UI は SEP 検索と再構成判定に同じ関数を使う。能力は種別だけで照合し、
  // 交渉済み設定同士ではレートやチャンネルモードの変更を検出する。
  const bool left = adaptiveInfo(a);
  const bool right = adaptiveInfo(b);
  if (left != right) return false;
  if (left) return aptxAdaptiveCodecTypeEquals(a, b);
  return delegate(originalVendorCodecTypeEquals, a, b);
}
bool vendorInitCodecConfigHook(int index, uint8_t *config) {
  if (index == lhdcv5SwCodecIndex && lhdcv5SwEnabled()) {
    if (!config) return false;
    const auto &caps = lhdcv5SwSourceCaps();
    std::memcpy(config, caps.data(), caps.size());
    ++lhdcv5SwInitHits;
    return true;
  }
  if (index == aptxLlCodecIndex && llEnabled()) {
    if (!config) return false;
    const auto &caps = aptxLlSourceCaps();
    std::memcpy(config, caps.data(), caps.size());
    ++aptxLlInitHits;
    return true;
  }
  if (!adaptiveEnabled() || index != 5) return delegate(originalVendorInitCodecConfig, index, config);
  if (!config) return false;
  // AvdtpSepConfig の先頭にある codec_info だけを書き換える。
  const auto &caps = aptxAdaptiveSourceCaps();
  std::memcpy(config, caps.data(), caps.size());
  ++aptxAdInitHits;
  return true;
}
bool a2dpCodecEqualsHook(Info a, Info b) {
  if (swInfo(a) || swInfo(b)) return lhdcv5CodecEquals(a, b);
  const bool left = llInfo(a), right = llInfo(b);
  if (left != right) return false;
  if (left) {
    ++aptxLlEqualsHits;
    return aptxLlCodecEquals(a, b);
  }
  if (!adaptiveInfo(a) || !isAptxAdaptiveCodecInfo(b)) return delegate(originalA2dpCodecEquals, a, b);
  ++aptxAdEqualsHits;
  return aptxAdaptiveCodecEquals(a, b);
}
bool a2dpGetPacketTimestampHook(Info info, const uint8_t *data, uint32_t *timestamp) {
  const bool softwareLhdc = swInfo(info);
  if (!softwareLhdc && !llInfo(info)) return delegate(originalPacketTimestamp, info, data, timestamp);
  if (!data || !timestamp) return false;
  std::memcpy(timestamp, data, sizeof(uint32_t));
  ++(softwareLhdc ? lhdcv5SwTsHits : aptxLlTsHits);
  return true;
}

bool buildHeader(Info info, void *buffer, uint16_t frames) {
  if (swInfo(info)) return buildLhdcv5Header(static_cast<BtHdr *>(buffer), frames);
  return llInfo(info) || adaptiveInfo(info) || delegate(originalHeader, info, buffer, frames);
}
const void *getEncoder(Info info) {
  if (swInfo(info)) {
    ++lhdcv5SwEncoderHits;
    return lhdcv5SwEncoder();
  }
  if (llInfo(info)) {
    static const auto kAptxClassicProbeInfo = buildAptxLlLegacyAptxInfo(0x12);
    const auto stock = delegate(originalEncoder, kAptxClassicProbeInfo.data());
    AptxEncoderSlots slots{};
    if (!stock || !image.canRead(reinterpret_cast<Address>(stock), sizeof(slots))) return nullptr;
    std::memcpy(slots.data(), stock, sizeof(slots));
    for (size_t i = 0; i < slots.size(); ++i) {
      if (i >= 7 && !slots[i]) continue;
      if (!image.isCode(slots[i])) return nullptr;
    }
    const auto encoder = aptxLlEncoder(slots.data(), adaptive.layout);
    if (encoder) ++aptxLlEncoderHits;
    return encoder;
  }
  return adaptiveInfo(info) ? adaptiveEncoder() : delegate(originalEncoder, info);
}
bool adjust(uint8_t *info) { return swInfo(info) || llInfo(info) || adaptiveInfo(info) || delegate(originalAdjust, info); }
int bigDataBit(Info info) {
  if (swInfo(info)) return 16384;
  if (llInfo(info)) return 16384;
  return adaptiveInfo(info) ? 2048 : delegate(originalBit, info);
}
const char *codecName(Info info) {
  if (swInfo(info)) return lhdcv5SwName;
  if (llInfo(info)) return aptxLlName;
  return adaptiveInfo(info) ? adaptiveName : delegate(originalName, info);
}
int trackRate(Info info) {
  if (swInfo(info)) return lhdcv5SampleRate(info);
  if (llInfo(info)) return aptxLlSampleRate(info);
  return adaptiveInfo(info) ? adaptiveSampleRate(info) : delegate(originalRate, info);
}
int trackDepth(Info info) {
  if (swInfo(info)) return lhdcv5BitsPerSample(info);
  if (llInfo(info)) return aptxLlPcmBits;
  return adaptiveInfo(info) ? adaptivePcmBits : delegate(originalDepth, info);
}
int trackChannels(Info info) {
  if (swInfo(info)) return lhdcv5ChannelCount(info);
  if (llInfo(info)) return aptxLlChannelCount(info);
  return adaptiveInfo(info) ? 2 : delegate(originalChannels, info);
}

bool a2dpCodecToHalConfigHook(Info config, uint8_t *hal) {
  if (adaptiveEnabled() && config && hal) {
    int type;
    std::memcpy(&type, config + 0x20, sizeof(type));
    if (type == 5) {
      if (!buildAptxAdaptiveHalConfig(config, hal, reinterpret_cast<Alloc>(adaptive.aptxAlloc),
                                      adaptiveR22Enabled()))
        return false;
      ++aptxAdHalHits;
      int sampleRateHz;
      std::memcpy(&sampleRateHz, hal + 0x18, sizeof(sampleRateHz));
      aptxAdRate = sampleRateHz;
      if (sampleRateHz == 44100) ++aptxAdLosslessHits;
      return true;
    }
  }
  const bool ok = delegate(originalHalConfig, config, hal);
  // 最終更新を捕捉できる場合は、ここでの仮 MTU で交渉済みの上限を下げない。
  if (ok && hal && enabled() && effectiveSbcXqMode() != SbcXqMode::Off &&
      !(originalUpdateConfig.load() && adaptive.halAudioTagOff >= 0x68)) adjustSbcXqHal(hal);
  return ok;
}

bool hasAacSinkCtor() {
  return targets.sinkAacIndex >= 0 && targets.aacSinkAlloc && targets.aacSinkCtor && targets.aacSinkSize;
}

// 登録完了後も、受信判定・デコーダ・生成経路がすべて揃うまでは AAC を開放しない。
bool hasAacSinkPath() {
  return targets.getDecoder && targets.sinkSupported && hasAacSinkCtor();
}

bool supported(int index) noexcept {
  if (index == lhdcv5SwCodecIndex && lhdcv5SwEnabled()) {
    ++lhdcv5SwHits;
    return true;
  }
  if (index == aptxLlCodecIndex && llEnabled()) {
    ++aptxLlHits;
    return true;
  }
  if (enabled()) {
    if (index == 5 && unlockAptxAdaptive && aptxAdReady) {
      ++aptxAdHits;
      return true;
    }
    if (index == 3 && unlockAptxHd) {
      ++hdHits;
      return true;
    }
    if (index == 7 && targets.hasLhdcv5Gate && unlockLhdcv5) {
      ++lhdcHits;
      return true;
    }
    if (index == 6 && unlockOpus) {
      ++opusHits;
      return true;
    }
    if (targets.sinkAacIndex >= 0 && index == targets.sinkAacIndex && unlockSinkAac) {
      if (!hasAacSinkPath())
        return false;
      ++sinkAacHits;
      return true;
    }
    if (targets.sinkOpusIndex >= 0 && index == targets.sinkOpusIndex && unlockSinkOpus) {
      ++sinkOpusHits;
      return true;
    }
  }
  try {
    auto original = loadOriginal(originalSupport);
    return original && original(index);
  } catch (...) {
    return false;
  }
}

uint8_t sinkCodecSupported(const uint8_t *info) noexcept {
  if (enabled() && ((unlockSinkOpus && targets.sinkOpusIndex >= 0 && isOpusSinkCodecInfo(info)) ||
                    (unlockSinkAac && hasAacSinkPath() && isAacSinkCodecInfo(info)))) {
    ++sinkCodecHits;
    return 0;
  }
  // SBC、他社のベンダー形式、無効な入力はすべて純正に委ねる。
  try {
    if (auto original = loadOriginal(originalSinkSupported))
      return original(info);
  } catch (...) {
  }
  // 登録途中で元関数がまだ使えない場合や例外時は許可しない。
  return 0xc2;
}

const A2dpDecoderInterface *getDecoderInterface(const uint8_t *info) noexcept {
  if (enabled() && unlockSinkAac && hasAacSinkPath() && isAacSinkCodecInfo(info)) {
    ++sinkAacDecoderHits;
    return aacSinkDecoderInterface();
  }
  try {
    if (auto original = loadOriginal(originalGetDecoder))
      return original(info);
  } catch (...) {
  }
  return nullptr;
}

void *createCodec(int index, int priority) noexcept {
  if (index == 6 && priority == -1 && enabled() && unlockOpus) {
    priority = opusPriority.load();
    ++priorityHits;
  }
  const bool useAdaptive = index == 5 && adaptiveEnabled();
  const bool useLl = index == aptxLlCodecIndex && llEnabled();
  const bool useLhdc = index == lhdcv5SwCodecIndex && lhdcv5SwEnabled();
  // @Fexture69 さんの提案に感謝。拡張した範囲の空き番号だけを除外し、受信側は純正に任せる。
  if (sourceLoopPatched && !useLl && !useLhdc) {
    const int originalLimit = int((targets.inlineSourceLoopOriginal >> 10) & 0xfff);
    const int limit = int(targets.sourceLoopLimit());
    if (index >= originalLimit && index < limit) return nullptr;
  }
  bool constructingAac = false;
  try {
    // インラインの拒否分岐を通過した場合も、無効な番号を純正の生成処理に渡さない。
    const bool inlined = targets.inlineGates();
    if (inlined && index == 3) {
      if (!enabled() || !unlockAptxHd) return nullptr;
      ++hdHits;
    }
    if (inlined && index == 5 && !useAdaptive) return nullptr;
    if (useAdaptive || useLl || useLhdc) {
      if (inlined) ++(useLhdc ? lhdcv5SwHits : useLl ? aptxLlHits : aptxAdHits);
      const bool setConfigReturnsStatus = deviceApiLevel() >= 35;
      const auto create = useLhdc ? createLhdcv5Software : useLl ? createAptxLl : createAptxAdaptive;
      auto result = create(priority, reinterpret_cast<Alloc>(adaptive.aptxAlloc),
                           adaptive.a2dpCodecConfigCtor, adaptive.aptxHdVtable,
                           setConfigReturnsStatus, adaptive.layout);
      if (!result) ++(useLhdc ? lhdcv5SwCreateFail : useLl ? llCreateFail : adCreateFail);
      return result;
    }
    auto original = loadOriginal(originalCreate);
    if (!original)
      return nullptr;
    auto result = original(index, priority);
    // 独立した対応判定がない世代は生成成功時に登録数を記録する。
    if (inlined && result && enabled()) {
      if (index == 6 && unlockOpus) ++opusHits;
      if (index == targets.sinkOpusIndex && unlockSinkOpus) ++sinkOpusHits;
      if (index == targets.sinkAacIndex && unlockSinkAac && hasAacSinkPath()) ++sinkAacHits;
    }
    if (result || !enabled() || !unlockSinkAac || !hasAacSinkPath() ||
        index != targets.sinkAacIndex)
      return result;

    // 純正の init() が失敗した場合のみ、同じ確保関数とコンストラクタで再生成する。
    constructingAac = true;
    auto obj = reinterpret_cast<Alloc>(targets.aacSinkAlloc)(targets.aacSinkSize);
    if (!obj) {
      ++sinkAacCtorFail;
      return nullptr;
    }
    reinterpret_cast<SinkCtor>(targets.aacSinkCtor)(obj, priority);
    if (inlined) ++sinkAacHits;
    ++sinkAacCtorHits;
    return obj;
  } catch (...) {
    if (useAdaptive) ++adCreateFail;
    if (useLl) ++llCreateFail;
    if (useLhdc) ++lhdcv5SwCreateFail;
    if (constructingAac) ++sinkAacCtorFail;
    // libbluetooth_jni.so 側の確保領域は別アロケータの ::operator delete で解放しない。
    // 例外時はヒープ破壊を避けるためリークを許容する。
    return nullptr;
  }
}

void updateHal(void *info) noexcept {
  ++halCalls;
  const auto skip = [](const char *reason) {
    if (std::strcmp(halSkipReason.exchange(reason), reason))
      recordEvent("HAL_UPD", "skip=%s", reason);
  };
  try {
    auto original = loadOriginal(originalUpdate);
    if (!original) return skip("no_target");
    original(info);
    if (!enabled() || !unlockAptxHd || !offloadAptxHd) return halSkipReason.store("disabled");
    if (!targets.getInterface || !targets.halInfo) return skip("no_target");
    const auto iface = reinterpret_cast<Address>(reinterpret_cast<GetInterface>(targets.getInterface)(3));
    if (!iface) return skip("no_iface");
    if (!image.canRead(iface, 0x40 + sizeof(Address))) return skip("unreadable");
    Address callback;
    std::memcpy(&callback, reinterpret_cast<const void *>(iface + 0x40), sizeof(callback));
    if (!callback) return halSkipReason.store("no_callback");
    if (!image.isCode(callback)) return skip("not_code");
    reinterpret_cast<Update>(callback)(reinterpret_cast<void *>(targets.halInfo));
    ++halHits;
    halSkipReason = "none";
    recordEvent("HAL_UPD", "aptX-HD ok");
  } catch (...) {
    skip("exception");
  }
}

struct HookBackend {
  InstallHook install{installHook.load()};
  RemoveHook remove{removeHook.load()};
};

HookBackend callAudioBackend() noexcept {
#ifdef __ANDROID__
  // Dobby が公開されていない環境では既存の Xposed のネイティブ API を使う。
  const auto install = reinterpret_cast<InstallHook>(dlsym(RTLD_DEFAULT, "DobbyHook"));
  const auto remove = reinterpret_cast<RemoveHook>(dlsym(RTLD_DEFAULT, "DobbyDestroy"));
  if (install && remove) return {install, remove};
#endif
  return {};
}

struct Transaction {
  HookBackend backend{};
  static constexpr size_t capacity = AptxAdaptiveTargets::hookCount + 4;
  static_assert(capacity >= 16);
  void *installed[capacity]{};
  struct SharedSlot {
    void *slot{};
    void (*clear)(void *){};
  } shared[capacity]{};
  size_t count{}, reused{};
  const char *step{"none"};
  int rc{};

  template <class F, class G> bool add(const char *name, Address address, F replacement, std::atomic<G> &original) {
    if (!address) return true;
    step = name;
    rc = -1;
    if (count == std::size(installed)) return false;
    void *backup = nullptr;
    auto entry = reinterpret_cast<void *>(address);
    std::lock_guard lock(codePatchMutex);
    rc = backend.install(entry, reinterpret_cast<void *>(replacement), &backup);
    if (rc != 0) return false;
    installed[count++] = entry;
    if (!backup || backup == entry) {
      rc = -2;
      return false;
    }
    original.store(reinterpret_cast<G>(backup));
    // 共有しない入口も、解除に成功したときだけ退避先を破棄する。
    shared[count - 1] = {&original, [](void *slot) { static_cast<std::atomic<G> *>(slot)->store(nullptr); }};
    return true;
  }

  template<class F> bool ensure(const char *name, Address address, F hook, std::atomic<F> &original) {
    if (original.load()) {
      ++reused;
      return true;
    }
    if (!address) {
      step = name;
      rc = -1;
      return false;
    }
    return add(name, address, hook, original);
  }

  template<class F> bool share(const char *name, Address address, Address core, F hook, std::atomic<F> &original) {
    // 既存の診断フックを再利用した場合は、失敗時の解除対象に含めない。
    if (!core || !original.load()) return add(name, address, hook, original);
    if (core != address) {
      step = name;
      rc = -3;
      return false;
    }
    ++reused;
    return true;
  }

  void rollback() noexcept {
    // 解除に失敗した場合も有効化せず、残った入口は純正へ委譲する。
    while (count) {
      auto entry = installed[--count];
      try {
        std::lock_guard lock(codePatchMutex);
        if (backend.remove(entry) == 0 && shared[count].clear)
          shared[count].clear(shared[count].slot);
      } catch (...) {
      }
    }
  }
};

// 診断フックごとに登録を完結させ、失敗時はその入口だけを元に戻す。
template<class F>
void installDiagnostic(const char *name, Address address, F hook, std::atomic<F> &original,
                       const Transaction &required, HookBackend backend = {}) noexcept {
  if (!address || original.load()) return;
  for (size_t i = 0; i < required.count; ++i)
    if (required.installed[i] == reinterpret_cast<void *>(address)) return;
  for (auto core : {targets.supported, targets.create, targets.update, targets.sinkSupported, targets.getDecoder})
    if (address == core) return;
  Transaction tx{backend};
  try {
    if (tx.add(name, address, hook, original)) return;
  } catch (...) {
  }
  tx.rollback();
  recordEvent("HOOK", "optional=%s rc=%d", name, tx.rc);
}

bool installVendorHooks(Transaction &tx, const AptxAdaptiveTargets &t, bool withAdaptive) {
  return tx.ensure("vendorSourceCodecIndex", t.vendorSourceCodecIndex, vendorSourceCodecIndexHook, originalIndex) &&
      tx.ensure("vendorIsSourceCodecValid", t.vendorIsSourceCodecValid, sourceValid, originalSourceValid) &&
      tx.ensure("vendorIsPeerSinkCodecValid", t.vendorIsPeerSinkCodecValid, peerValid, originalPeerValid) &&
      tx.ensure("vendorUsesRtpHeader", t.vendorUsesRtpHeader, usesRtp, originalRtp) &&
      tx.ensure("vendorCodecEquals", t.vendorCodecEquals, vendorCodecTypeEquals, originalVendorCodecTypeEquals) &&
      tx.ensure("vendorBuildCodecHeader", t.vendorBuildCodecHeader, buildHeader, originalHeader) &&
      tx.ensure("vendorGetEncoderInterface", t.vendorGetEncoderInterface, getEncoder, originalEncoder) &&
      tx.ensure("vendorAdjustCodec", t.vendorAdjustCodec, adjust, originalAdjust) &&
      tx.ensure("vendorGetCodecBitForBigdata", t.vendorGetCodecBitForBigdata, bigDataBit, originalBit) &&
      tx.ensure("codecName", t.codecName, codecName, originalName) &&
      tx.ensure("getTrackSampleRate", t.getTrackSampleRate, trackRate, originalRate) &&
      tx.ensure("getTrackBitsPerSample", t.getTrackBitsPerSample, trackDepth, originalDepth) &&
      tx.ensure("getTrackChannelCount", t.getTrackChannelCount, trackChannels, originalChannels) &&
      (!withAdaptive || (tx.ensure("a2dpCodecToHalConfig", t.a2dpCodecToHalConfig, a2dpCodecToHalConfigHook, originalHalConfig) &&
          tx.add("btaAvVendorOffloadStart", t.btaAvVendorOffloadStart, btaAvVendorOffloadStartHook, originalOffload))) &&
      tx.ensure("vendorInitCodecConfig", t.vendorInitCodecConfig, vendorInitCodecConfigHook, originalVendorInitCodecConfig) &&
      tx.ensure("a2dpCodecEquals", t.a2dpCodecEquals, a2dpCodecEqualsHook, originalA2dpCodecEquals);
}

void installPlaybackDiagnostics(const AptxAdaptiveTargets &t, const Transaction &tx) noexcept {
  installDiagnostic("btaAvOffloadRsp", t.btaAvOffloadRsp, btaAvOffloadRspHook, originalOffloadRsp, tx);
  installDiagnostic("btifA2dpOnStarted", t.btifA2dpOnStarted, btifA2dpOnStartedHook, originalA2dpStarted, tx);
  installDiagnostic("btaAvStartRejected", t.btaAvStartRejected, btaAvStartRejectedHook, originalStartRejected, tx);
  installDiagnostic("avdtStartReq", t.avdtStartReq, avdtStartReqHook, originalAvdtStartReq, tx);
  installDiagnostic("a2dpTransportStartRequest", t.a2dpTransportStartRequest,
                    a2dpTransportStartRequestHook, originalStartRequest, tx);
  installDiagnostic("halClientUpdateAudioConfig", t.halClientUpdateAudioConfig,
                    halClientUpdateAudioConfigHook, originalUpdateConfig, tx);
  installDiagnostic("halClientStartSession", t.halClientStartSession,
                    halClientStartSessionHook, originalStartSession, tx);
}

void installAdaptiveHooks(const AptxAdaptiveTargets &t) noexcept {
  if (!t.complete()) {
    adFailStep = "resolve";
    adFailRc = -1;
    recordEvent("HOOK", "ad=resolve mask=%x conflicts=%x", t.aptxAdFoundMask, t.aptxAdConflictMask);
    return;
  }
  Transaction tx{};
  try {
    if (installVendorHooks(tx, t, true) &&
        tx.share("avdtMsgPrsCfg", t.avdtMsgPrsCfg, targets.avdtMsgPrsCfg, avdtMsgPrsCfgHook, originalAvdtPrs) &&
        tx.share("avdtMsgBldCfg", t.avdtMsgBldCfg, targets.avdtMsgBldCfg, avdtMsgBldCfgHook, originalAvdtBld) &&
        tx.count + tx.reused == AptxAdaptiveTargets::hookCount) {
      installDiagnostic("btmVendorSpecificCommand", t.btmVendorSpecificCommand,
                        btmVendorSpecificCommandHook, originalVsc, tx);
      aptxAdReady = true;
      adFailStep = "none";
      adFailRc = 0;
      recordEvent("HOOK", "ad=installed");
      if (t.avdtSetconfigRej != t.avdtSetconfigRsp) {
        installDiagnostic("avdtSetconfigRej", t.avdtSetconfigRej, avdtSetconfigRejHook, originalAvdtRej, tx);
        installDiagnostic("avdtSetconfigRsp", t.avdtSetconfigRsp, avdtSetconfigRspHook, originalAvdtRsp, tx);
      }
      installPlaybackDiagnostics(t, tx);
      return;
    }
  } catch (...) {
  }
  tx.rollback();
  adFailStep = tx.step;
  adFailRc = tx.rc;
  recordEvent("HOOK", "ad=%s rc=%d", tx.step, tx.rc);
}

using Protect = int (*)(void *, size_t, int);
struct SourceInstruction {
  Address pc;
  uint32_t original, replacement;
  const char *invalidError, *writeError, *changedError, *restoreError, *rollbackError;
  static constexpr int rx = PROT_READ | PROT_EXEC;

  bool replace(uint32_t before, uint32_t after) const noexcept {
    if (!__atomic_compare_exchange_n(reinterpret_cast<uint32_t *>(pc), &before, after, false,
                                     __ATOMIC_SEQ_CST, __ATOMIC_SEQ_CST)) return false;
    __builtin___clear_cache(reinterpret_cast<char *>(pc), reinterpret_cast<char *>(pc + 4));
    return true;
  }

  // 復旧時の保護変更は一度再試行し、他者が変更した命令は上書きしない。
  bool rollback(size_t size, Protect protect, bool writable = false) const noexcept {
    auto page = reinterpret_cast<void *>(pc - pc % size);
    const auto restore = [&](int mode) {
      return protect(page, size, mode) == 0 || protect(page, size, mode) == 0;
    };
    if (!writable && !restore(rx | PROT_WRITE)) return false;
    const bool restored = replace(replacement, original);
    return restore(rx) && restored;
  }

  const char *apply(size_t size, Protect protect) const noexcept {
    auto page = reinterpret_cast<void *>(pc - pc % size);
    if (protect(page, size, rx | PROT_WRITE) != 0) return writeError;
    const bool written = replace(original, replacement);
    if (protect(page, size, rx) == 0) return written ? nullptr : changedError;
    // RX に戻せなかったページは書き込み可能なうちに元の命令へ戻す。
    const bool restored = written ? rollback(size, protect, true) : protect(page, size, rx) == 0;
    return restored ? restoreError : rollbackError;
  }
};

bool patchSourceLoop(const Image &im, const Targets &t, Protect protect = mprotect) noexcept {
  std::lock_guard lock(codePatchMutex);
  if (sourceLoopPatched) return true;
  sourceLoopPatchError = "invalid_target";
  const auto pageSize = sysconf(_SC_PAGESIZE);
  if (!t.hasSourceLoopPatch() || pageSize <= 0 || !protect) return false;
  // 純正 LHDC v5 がある世代では全箇所で従来の aptX LL 用の上限を維持する。
  const auto limit = t.sourceLoopLimit();
  // 検索範囲を広げてから登録と生成を許可する。復旧時は逆順で検索範囲を最後に戻す。
  const SourceInstruction patches[] = {
      {t.sourceSepAdjustPatch, t.sourceSepAdjustOriginal,
       (t.sourceSepAdjustOriginal & ~(0xfffu << 10)) | (limit << 10),
       "sep_adj_invalid_target", "sep_adj_protect_write", "sep_adj_changed", "sep_adj_restore_rx",
       "sep_adj_rollback_failed"},
      {t.sourceSepLoopPatch, t.sourceSepLoopOriginal,
       (t.sourceSepLoopOriginal & ~(0xffffu << 5)) | (limit << 5),
       "sep_invalid_target", "sep_protect_write", "sep_changed", "sep_restore_rx", "sep_rollback_failed"},
      {t.inlineSourceListSplitPatch, t.inlineSourceListSplitOriginal,
       (t.inlineSourceListSplitOriginal & ~(0xfffu << 10)) | ((limit - 1) << 10),
       "split_invalid_target", "split_protect_write", "split_changed", "split_restore_rx", "split_rollback_failed"},
      {t.inlineSourceLoopPatch, t.inlineSourceLoopOriginal,
       (t.inlineSourceLoopOriginal & ~(0xfffu << 10)) | (limit << 10),
       "invalid_target", "protect_write", "changed", "restore_rx", "rollback_failed"},
  };
  for (size_t i = 0; i < std::size(patches); ++i) {
    if (!patches[i].pc) continue;
    const auto pc = patches[i].pc;
    if (!im.isCode(pc) || std::any_of(patches, patches + i, [pc](const auto &p) { return p.pc == pc; })) {
      sourceLoopPatchError = patches[i].invalidError;
      return false;
    }
  }
  for (size_t i = 0; i < std::size(patches); ++i) {
    if (!patches[i].pc) continue;
    if (auto error = patches[i].apply(pageSize, protect)) {
      while (i) {
        const auto &previous = patches[--i];
        if (previous.pc && !previous.rollback(pageSize, protect)) error = previous.rollbackError;
      }
      sourceLoopPatchError = error;
      return false;
    }
  }
  sourceListSplitPatched = t.inlineSourceListSplitPatch != 0;
  sourceSepLoopPatched = t.sourceSepLoopPatch != 0;
  sourceSepAdjustPatched = t.sourceSepAdjustPatch != 0;
  sourceLoopPatchError = "none";
  sourceLoopPatched = true;
  return true;
}

enum class SoftwareHookResult { Installed, Failed, Disabled };

SoftwareHookResult installSoftwareCodecHooks(const AptxAdaptiveTargets &t) noexcept {
  const bool loopReady = targets.hasSourceLoopPatch();
  if (!loopReady || !t.llComplete()) {
    llFailStep = loopReady ? "resolve" : "loop_patch";
    if (!loopReady) {
      if (targets.sourceLoopConflict) sourceLoopPatchError = "loop_conflict";
      else if (targets.sourceSepRequired && !targets.sourceSepReady)
        sourceLoopPatchError = targets.sourceSepCapacity && targets.sourceSepCapacity < targets.sourceLoopLimit()
            ? "sep_capacity" : "sep_unverified";
      else if (!targets.sourceSepAdjustReady) sourceLoopPatchError = "sep_adj_unverified";
      else sourceLoopPatchError = "invalid_target";
    }
    llFailRc = -1;
    recordEvent("HOOK", "ll=%s mask=%x conflicts=%x", llFailStep.load(), t.aptxAdFoundMask, t.aptxAdConflictMask);
    return SoftwareHookResult::Failed;
  }
  Transaction tx{};
  try {
    if (installVendorHooks(tx, t, false) &&
        (!t.a2dpGetPacketTimestamp || tx.ensure("a2dpGetPacketTimestamp", t.a2dpGetPacketTimestamp,
                                               a2dpGetPacketTimestampHook, originalPacketTimestamp)) &&
        tx.count + tx.reused == 15u + (t.a2dpGetPacketTimestamp ? 1u : 0u)) {
      tx.step = "loop_patch";
      tx.rc = -1;
      const bool sw = t.canInjectLhdcv5(targets);
      // 登録中の無効化は探索失敗に数えず、再有効化時にもう一度試す。
      if (!enabled() || (!unlockAptxLl && !(sw && unlockLhdcv5Beta))) {
        tx.rollback();
        return SoftwareHookResult::Disabled;
      }
      if (patchSourceLoop(image, targets)) {
        llFailStep = "none";
        llFailRc = 0;
        aptxLlReady = true;
        lhdcv5SwReady = sw;
        attemptLhdcv5SehSetupCodecPatch();
        attemptLhdcv5SetCodecUserConfigPatch();
        installPlaybackDiagnostics(t, tx);
        recordEvent("HOOK", "ll=installed lhdcv5_sw=%d", sw);
        return SoftwareHookResult::Installed;
      }
    }
  } catch (...) {
  }
  tx.rollback();
  llFailStep = tx.step;
  llFailRc = tx.rc;
  recordEvent("HOOK", "ll=%s rc=%d patch=%s", tx.step, tx.rc, sourceLoopPatchError.load());
  return SoftwareHookResult::Failed;
}

void installSbcXqHooks(const Transaction &required) noexcept {
  installDiagnostic("sbcEncoderInit", targets.sbcEncoderInit, sbcEncoderInitHook, originalSbcEncoderInit, required);
  if (targets.hasSbcSetCodecConfig())
    installDiagnostic("sbcSetCodecConfig", targets.sbcSetCodecConfig,
                      sbcSetCodecConfigHook, originalSbcSetCodecConfig, required);
  if (!targets.hasSbcOffloadGate()) return;
  constexpr std::array hooks{isCodecOffloadingEnabledHook<0>, isCodecOffloadingEnabledHook<1>,
                             isCodecOffloadingEnabledHook<2>};
  for (size_t i = 0; i < targets.isCodecOffloadingEnabledCount; ++i)
    installDiagnostic("IsCodecOffloadingEnabled", targets.isCodecOffloadingEnabled[i],
                      hooks[i], originalIsCodecOffloading[i], required);
}

bool needsSoftwareCodecHooks() {
  const bool wantLhdc = unlockLhdcv5Beta && !targets.hasLhdcv5Gate && targets.sinkSbcIndex >= 12;
  return targets.create && (unlockAptxLl || wantLhdc) && !aptxLlExamined;
}

// どの機能を先に有効にしても、フック前の探索結果を再利用する。
void attemptPlaybackHooks() noexcept {
  if (!enabled()) return;
  const bool wantAdaptive = targets.create && unlockAptxAdaptive && !adaptiveExamined;
  const bool wantLl = needsSoftwareCodecHooks();
  const bool wantLdac = offloadLdac && !ldacExamined;
  const bool wantStandard = !standardExamined && adaptiveDiagSnapshot().llRequested;
  const bool wantSbc = sbcXqMode != SbcXqMode::Off;
  if (!wantAdaptive && !wantLl && !wantLdac && !wantStandard && !wantSbc) return;
  if (wantAdaptive) {
    adaptiveExamined = true;
    installAdaptiveHooks(adaptive);
  }
  // LDAC 単独でもセッション切替後の更新失敗を検出する。Adaptive で登録済みの入口は再利用する。
  if ((wantSbc || (wantLdac && !(wantAdaptive && aptxAdReady))) && adaptive.halAudioTagOff >= 0x68)
    installDiagnostic("halClientUpdateAudioConfig", adaptive.halClientUpdateAudioConfig,
                      halClientUpdateAudioConfigHook, originalUpdateConfig, {});
  if (wantSbc) {
    installDiagnostic("halClientStartSession", adaptive.halClientStartSession,
                      halClientStartSessionHook, originalStartSession, {});
    if (adaptive.hasHalConfig())
      installDiagnostic("a2dpCodecToHalConfig", adaptive.a2dpCodecToHalConfig,
                        a2dpCodecToHalConfigHook, originalHalConfig, {});
    if (!sbcXqHooksReady()) installSbcXqHooks({});
    sbcXqHalExamined = true;
  }
  if (wantLl) aptxLlExamined = installSoftwareCodecHooks(adaptive) != SoftwareHookResult::Disabled;
  if (wantStandard) {
    standardExamined = true;
    if (!(wantAdaptive && aptxAdReady))
      installDiagnostic("btmVendorSpecificCommand", adaptive.btmVendorSpecificCommand,
                        btmVendorSpecificCommandHook, originalVsc, {});
  }
  if (wantLdac) {
    ldacExamined = true;
    // 同じ登録処理で Adaptive が既に試した場合は二重にフックしない。
    if (!(wantAdaptive && aptxAdReady) && adaptive.hasLdacLayout())
      installDiagnostic("halClientStartSession", adaptive.halClientStartSession,
                        halClientStartSessionHook, originalStartSession, {});
  }
}

// 二つの分岐を同じ保護範囲で処理し、途中で失敗した場合は両方とも元に戻す。
bool patchInlineGates(const Image &im, const Targets &t, Protect protect = mprotect) noexcept {
  std::lock_guard lock(codePatchMutex);
  inlinePatchError = "invalid_target";
  const auto hd = t.inlineAptxHdPatch, lc3 = t.inlineLc3Patch;
  const auto first = std::min(hd, lc3), last = std::max(hd, lc3);
  const auto pageSize = sysconf(_SC_PAGESIZE);
  if (!t.inlineGates() || pageSize <= 0 || first == last || last - first > 0x200 ||
      !im.isCode(first) || !im.isCode(last)) return false;
  const auto page = first - first % pageSize;
  auto memory = reinterpret_cast<void *>(page);
  const auto length = (1 + (last - page) / pageSize) * pageSize;
  auto a = reinterpret_cast<uint32_t *>(hd), b = reinterpret_cast<uint32_t *>(lc3);
  const auto rx = PROT_READ | PROT_EXEC;
  inlinePatchError = "protect_write";
  if (protect(memory, length, rx | PROT_WRITE) != 0) return false;
  const auto flush = [&] {
    __builtin___clear_cache(reinterpret_cast<char *>(first), reinterpret_cast<char *>(last + 4));
  };
  // 他の変更と競合した場合はその命令を上書きしない。
  const auto swap = [](uint32_t *p, uint32_t before, uint32_t after) {
    return __atomic_compare_exchange_n(p, &before, after, false, __ATOMIC_SEQ_CST, __ATOMIC_SEQ_CST);
  };
  inlinePatchError = "hd_changed";
  if (swap(a, t.inlineAptxHdOriginal, t.inlineAptxHdReplacement)) {
    inlinePatchError = "lc3_changed";
    if (swap(b, t.inlineLc3Original, t.inlineLc3Replacement)) {
      flush();
      if (protect(memory, length, rx) == 0) {
        inlinePatchError = "none";
        return true;
      }
      inlinePatchError = "restore_rx";
      swap(b, t.inlineLc3Replacement, t.inlineLc3Original);
    }
    swap(a, t.inlineAptxHdReplacement, t.inlineAptxHdOriginal);
    flush();
  }
  if (protect(memory, length, rx) != 0) inlinePatchError = "restore_rx";
  return false;
}

// ABORT はフックせず、コアの再有効化時にも探索済みの送信関数を使う。
void refreshAvdtAbortTarget() {
  const auto address = enabled() ? targets.avdtScbSndAbortReq : 0;
  avdtScbSndAbort.store(address ? reinterpret_cast<AvdtScbAbort>(address) : nullptr);
}

void installTargets() noexcept {
  Transaction tx{};
  avdtScbSndAbort = nullptr;
  // 通話コンテキストの登録と解除は A2DP 本体の成否から独立させる。
  if (targets.leAudioContextOverride || targets.leAudioEncodingMetadata) {
    const auto backend = callAudioBackend();
    installDiagnostic("leAudioContextOverride", targets.leAudioContextOverride,
                      leAudioContextOverrideHook, originalLeAudioContextOverride, tx, backend);
    installDiagnostic("leAudioEncodingMetadata", targets.leAudioEncodingMetadata,
                      leAudioEncodingMetadataHook, originalLeAudioEncodingMetadata, tx, backend);
    leVoipCtxReady = originalLeAudioContextOverride.load() || originalLeAudioEncodingMetadata.load();
  }
  if (!targets.supported && (!targets.inlineGates() || targets.conflictMask)) {
    state = "signature_not_found";
    coreFailStep = "resolve";
    coreFailRc = -1;
    recordEvent("HOOK", "core=resolve mask=%x conflicts=%x", targets.foundMask, targets.conflictMask);
    return;
  }
  try {
    if (tx.add("supported", targets.supported, supported, originalSupport) &&
        tx.add("create", targets.create, createCodec, originalCreate) &&
        tx.add("update", targets.update, updateHal, originalUpdate) &&
        tx.add("sinkSupported", targets.sinkSupported, sinkCodecSupported, originalSinkSupported) &&
        tx.add("getDecoder", targets.getDecoder, getDecoderInterface, originalGetDecoder) &&
        (targets.supported || patchInlineGates(image, targets))) {
      coreFailStep = "none";
      coreFailRc = 0;
      ready = true;
      refreshAvdtAbortTarget();
      state = targets.create && targets.update && targets.sinkSupported && targets.getDecoder
                  ? "installed" : "partial";
      recordEvent("HOOK", "core=%s", state.load());
      installDiagnostic("avdtMsgPrsCfg", targets.avdtMsgPrsCfg, avdtMsgPrsCfgHook, originalAvdtPrs, tx);
      installDiagnostic("avdtMsgBldCfg", targets.avdtMsgBldCfg, avdtMsgBldCfgHook, originalAvdtBld, tx);
      if (targets.avdtSetconfigRej != targets.avdtSetconfigRsp) {
        installDiagnostic("avdtSetconfigRej", targets.avdtSetconfigRej, avdtSetconfigRejHook, originalAvdtRej, tx);
        installDiagnostic("avdtSetconfigRsp", targets.avdtSetconfigRsp, avdtSetconfigRspHook, originalAvdtRsp, tx);
      }
      installDiagnostic("btaAvCoDisableCurrentCodec", targets.btaAvCoDisableCurrentCodec,
                        btaAvCoDisableCurrentCodecHook, originalDisableCurrentCodec, tx);
      if (targets.hasLeAudioPreferredMatch()) {
        installDiagnostic("leAudioPreferredMatch", targets.leAudioPreferredMatch,
                          leAudioPreferredMatchHook, originalLeAudioPreferredMatch, tx);
        leAudioPrefMatchReady = originalLeAudioPreferredMatch.load() != nullptr;
      }
      installDiagnostic("sysPropOptionalBool", targets.sysPropOptionalBool,
                        sysPropOptionalBoolHook, originalSysPropOptionalBool, tx);
      installDiagnostic("osiPropGetBool", targets.osiPropGetBool,
                        osiPropGetBoolHook, originalOsiPropGetBool, tx);
      // 起動時にオフでも、後から SBC の経路を切り替えられるようにする。
      installSbcXqHooks(tx);
      attemptPlaybackHooks();
      attemptLhdcv5SehSetupCodecPatch();
      attemptLhdcv5SetCodecUserConfigPatch();
      attemptLhdcv5RuntimePatches();
      return;
    }
  } catch (...) {
  }
  avdtScbSndAbort = nullptr;
  tx.rollback();
  coreFailStep = tx.rc ? tx.step : "inline_gates";
  coreFailRc = tx.rc ? tx.rc : -1;
  recordEvent("HOOK", "core=%s rc=%d patch=%s", coreFailStep.load(), coreFailRc.load(), inlinePatchError.load());
  state = "hook_failed";
}

void attempt() noexcept {
  if (!masterEnabled || !installHook.load()) return;
  if (examined) {
    attemptPlaybackHooks();
    attemptLhdcv5SehSetupCodecPatch();
    attemptLhdcv5SetCodecUserConfigPatch();
    attemptLhdcv5RuntimePatches();
    return;
  }
  const auto candidate = findImage();
  if (!candidate.found) {
    state = "waiting_library";
    return;
  }
  image = candidate;
  targets = resolve(image);
  // 生成関数や受信判定の先頭が書き換わる前に、後から有効化する機能も含めて境界を確定する。
  adaptive = resolveAptxAdaptive(image, targets, false);
  playbackScanned = true;
  examined = true;
  installTargets();
}

// ローダーの通知中に別スレッドの探索を待たない。競合した通知は探索終了後に拾う。
void requestInstall() noexcept {
  pending = true;
  do {
    if (busy.exchange(true))
      return;
    pending = false;
    attempt();
    busy = false;
  } while (pending);
}

auto rawHex(const AdaptiveWireInfo &bytes, size_t len) {
  constexpr char digits[] = "0123456789abcdef";
  std::array<char, avdtAdaptiveWireSize * 2 + 1> result{};
  for (size_t i = 0; i < std::min(len, bytes.size()); ++i) {
    result[2 * i] = digits[bytes[i] >> 4];
    result[2 * i + 1] = digits[bytes[i] & 15];
  }
  return result;
}

void libraryLoaded(const char *name, void *) noexcept {
  if (name && isBluetooth(name))
    requestInstall();
}
}

extern "C" [[gnu::visibility("default"), gnu::used]]
LibraryLoaded native_init(const NativeApi *api) {
  if (!api || (api->version != 1 && api->version != 2) || !api->hook || !api->unhook)
    return nullptr;
  removeHook = api->unhook;
  installHook = api->hook;
  requestInstall();
  return libraryLoaded;
}

extern "C" JNIEXPORT void JNICALL
Java_net_ryuya_1dev_galaxycodectools_nativebridge_NativeBindings_configure(
    JNIEnv *, jclass, jboolean master, jboolean hd, jboolean lhdc, jboolean opus, jboolean offload,
    jint priority, jboolean ldac) {
  if (!master) {
    masterEnabled = false;
    resetA2dpHalSession();
    clearQtiModeState();
    lastTxCodec = unknownCodec;
    genericTransientRetry.reset();
    resetSbcXq(SbcXqMode::Off);
    resetAptxAdaptiveNegotiation("disabled");
  }
  unlockAptxHd = hd;
  unlockLhdcv5 = lhdc;
  opusPriority = std::clamp<int32_t>(priority, 1, 999999);
  unlockOpus = opus;
  offloadAptxHd = offload;
  offloadLdac = ldac;
  masterEnabled = master;
  refreshAvdtAbortTarget();
  if (master && (!examined || (ldac && !ldacExamined) || (lhdc && targets.hasLhdcv5Gate && !lhdcv5Examined) ||
                 (unlockAptxAdaptive && !adaptiveExamined) || needsSoftwareCodecHooks() ||
                 (sbcXqMode != SbcXqMode::Off && (!sbcXqHalExamined || !sbcXqHooksReady())) ||
                 (!standardExamined && adaptiveDiagSnapshot().llRequested) ||
                 needsLhdcv5SehSetupCodecPatch() || needsLhdcv5SetCodecUserConfigPatch()))
    requestInstall();
}

extern "C" JNIEXPORT void JNICALL
Java_net_ryuya_1dev_galaxycodectools_nativebridge_NativeBindings_configureSbcXq(
    JNIEnv *, jclass, jint mode) {
  const auto next = mode >= int(SbcXqMode::Auto) && mode <= int(SbcXqMode::Xq452)
      ? static_cast<SbcXqMode>(mode) : SbcXqMode::Off;
  const bool wasOff = sbcXqMode.load() == SbcXqMode::Off;
  resetSbcXq(next);
  // 常設のフックが揃っている場合も、有効化時に再生経路の診断を開始する。
  if (next != SbcXqMode::Off && (wasOff || !sbcXqHalExamined || !sbcXqHooksReady())) requestInstall();
}

extern "C" JNIEXPORT void JNICALL
Java_net_ryuya_1dev_galaxycodectools_nativebridge_NativeBindings_configureSbcXqOffload(
    JNIEnv *, jclass, jboolean offload) {
  const bool next = offload != JNI_FALSE;
  std::lock_guard lock(sbcXqMutex);
  if (sbcXqOffload == next) return;
  sbcXqOffload = next;
  resetSbcXqNegotiation();
}

extern "C" JNIEXPORT void JNICALL
Java_net_ryuya_1dev_galaxycodectools_nativebridge_NativeBindings_configureSink(
    JNIEnv *, jclass, jboolean enableSinkOpus, jboolean enableSinkAac) {
  unlockSinkOpus = enableSinkOpus;
  unlockSinkAac = enableSinkAac;
}

extern "C" JNIEXPORT void JNICALL
Java_net_ryuya_1dev_galaxycodectools_nativebridge_NativeBindings_configureLeAudio(
    JNIEnv *, jclass, jboolean enabled) {
  leAudioEnabled = enabled != JNI_FALSE;
}

extern "C" JNIEXPORT void JNICALL
Java_net_ryuya_1dev_galaxycodectools_nativebridge_NativeBindings_configureCallAudio(
    JNIEnv *, jclass, jboolean enabled) {
  keepHighQualityInVoip = enabled != JNI_FALSE;
}

extern "C" JNIEXPORT void JNICALL
Java_net_ryuya_1dev_galaxycodectools_nativebridge_NativeBindings_configureBluetoothExtensions(
    JNIEnv *, jclass, jboolean enableHfpAptxVoice, jboolean enableLeAudioCodecExt) {
  hfpAptxVoiceEnabled = enableHfpAptxVoice != JNI_FALSE;
  leAudioCodecExtEnabled = enableLeAudioCodecExt != JNI_FALSE;
}

extern "C" JNIEXPORT void JNICALL
Java_net_ryuya_1dev_galaxycodectools_nativebridge_NativeBindings_configureAptxAdaptive(
    JNIEnv *, jclass, jboolean enable) {
  const bool wasEnabled = unlockAptxAdaptive.exchange(enable);
  refreshAdaptiveQhs();
  if (wasEnabled && !enable) {
    clearQtiModeState();
    resetAptxAdaptiveNegotiation("disabled");
  }
  if (enable && !adaptiveExamined) requestInstall();
}

extern "C" JNIEXPORT void JNICALL
Java_net_ryuya_1dev_galaxycodectools_nativebridge_NativeBindings_configureLhdcv5Beta(
    JNIEnv *, jclass, jboolean enable) {
  unlockLhdcv5Beta = enable;
  if (enable && ((!aptxLlExamined && (!examined || !targets.hasLhdcv5Gate)) ||
                 needsLhdcv5SehSetupCodecPatch() || needsLhdcv5SetCodecUserConfigPatch()))
    requestInstall();
}

extern "C" JNIEXPORT void JNICALL
Java_net_ryuya_1dev_galaxycodectools_nativebridge_NativeBindings_configureAptxLl(
    JNIEnv *, jclass, jboolean enable) {
  unlockAptxLl = enable;
  if (enable && (!aptxLlExamined || needsLhdcv5SehSetupCodecPatch() || needsLhdcv5SetCodecUserConfigPatch()))
    requestInstall();
}

extern "C" JNIEXPORT void JNICALL
Java_net_ryuya_1dev_galaxycodectools_nativebridge_NativeBindings_configureLowLatency(
    JNIEnv *, jclass, jboolean enable) {
  setAptxAdaptiveLowLatency(enable);
  if (enable && !standardExamined) requestInstall();
}

extern "C" JNIEXPORT void JNICALL
Java_net_ryuya_1dev_galaxycodectools_nativebridge_NativeBindings_configureUltraLowLatency(
    JNIEnv *, jclass, jboolean enable) {
  setAptxAdaptiveUltraLowLatency(enable);
}

extern "C" JNIEXPORT void JNICALL
Java_net_ryuya_1dev_galaxycodectools_nativebridge_NativeBindings_resetAptxAdaptiveNegotiation(
    JNIEnv *env, jclass, jstring reason) {
  const char *text = reason ? env->GetStringUTFChars(reason, nullptr) : nullptr;
  const auto cause = text && *text ? text : "reset";
  resetA2dpHalSession();
  // 別の機器の切断でも通知されるため、コントローラ停止時だけ応答先と所有権を破棄する。
  if (std::strcmp(cause, "bt_off") == 0) resetQtiVscState(cause);
  else clearQtiModeState();
  resetAptxAdaptiveNegotiation(cause);
  if (text) env->ReleaseStringUTFChars(reason, text);
  genericTransientRetry.reset();
  std::lock_guard lock(sbcXqMutex);
  resetSbcXqNegotiation();
}

extern "C" JNIEXPORT jstring JNICALL
Java_net_ryuya_1dev_galaxycodectools_nativebridge_NativeBindings_nativeStatus(JNIEnv *env, jclass) {
  char buffer[12288];
  const auto response = offloadResponse.last.load(), started = a2dpStarted.last.load();
  const auto request = halStartRequest.last.load();
  const auto update = halUpdateConfig.snapshot(), session = halStartSession.snapshot();
  // 復号数はデコーダーが PCM を引き渡した回数。デコーダーの取得回数とは分けて報告する。
  const auto aac = aacSinkDiagSnapshot();
  const auto adRejection = adLastRejection.load();
  refreshAdaptiveQhs();
  const auto diag = adaptiveDiagSnapshot();
  const auto ll = aptxLlDiagSnapshot();
  const auto sw = lhdcv5SwDiagSnapshot();
  const auto rejection = avdtLastRejection.load();
  const auto peer = rawHex(diag.peerRawBytes, diag.peerRawLen);
  const auto tx = rawHex(diag.txRawBytes, diag.txRawLen);
  const auto ad = playbackScanned ? adaptive : AptxAdaptiveTargets{};
  // 探索完了が公開されるまでは書き込み中の構造体に触れない。
  const bool scanned = examined.load();
  const Targets scan = scanned ? targets : Targets{};
  const auto rva = [scanned](Address target) -> unsigned long long {
    return scanned ? image.rva(target) : 0;
  };
  const bool active = ready.load();
  const auto length = std::snprintf(
      buffer, sizeof(buffer),
      "state=%s;build_id=%s;is_supported=%d;inline_gates=%d;create_codec=%d;update_hal=%d;"
      "sink_sbc_idx=%d;sink_aac_idx=%d;sink_opus_idx=%d;scan_mask=0x%x;conflicts=0x%x;gates=0x%x;"
      "rva_sup=0x%llx;rva_create=0x%llx;rva_hal=0x%llx;rva_sink_sup=0x%llx;"
      "rva_sink_dec=0x%llx;rva_aac_ctor=0x%llx;"
      "aptx_hd_hits=%llu;lhdcv5_hits=%llu;opus_hits=%llu;priority_hits=%llu;hal_hits=%llu;"
      "lhdcv5_ovf_found=%zu;lhdcv5_ovf_patched=%zu;lhdcv5_ovf_err=%s;"
      "lhdcv5_hal_ok=%d;lhdcv5_hal_err=%s;lhdcv5_enq_ok=%d;lhdcv5_enq_err=%s;"
      "lhdcv5_usercfg_ok=%d;lhdcv5_usercfg_err=%s;rva_usercfg_patch=0x%llx;"
      "aptx_ad_ready=%d;aptx_ad_mask=0x%x;aptx_ad_conflicts=0x%x;aptx_ad_hits=%llu;"
      "aptx_ad_hal_hits=%llu;aptx_ad_offload_hits=%llu;rva_hal_cfg=0x%llx;rva_offload_start=0x%llx;"
      "aptx_ad_init_hits=%llu;aptx_ad_equals_hits=%llu;rva_vendor_init=0x%llx;rva_codec_equals=0x%llx;"
      "sink_opus_hits=%llu;sink_supported=%d;sink_codec_hits=%llu"
      ";sink_aac_hits=%llu;sink_decoder=%d;sink_aac_decoder_hits=%llu"
      ";sink_aac_ctor=%d;sink_aac_ctor_hits=%llu"
      ";aptx_ad_lossless_hits=%llu;aptx_ad_rate=%d;aptx_ad_qhs=%d"
      ";aptx_voice_prop_ready=%d;aptx_voice_prop_hits=%" PRIu64 ";rva_sys_prop_opt=0x%llx"
      ";osi_prop_bool_ready=%d;le_codec_ext_prop_hits=%" PRIu64 ";rva_osi_prop_bool=0x%llx"
      ";le_voip_ctx_ready=%d;le_voip_ctx_hits=%llu;rva_le_voip_ctx=0x%llx;rva_le_voip_enc=0x%llx"
      ";le_pref_match_ready=%d;le_pref_match_hits=%" PRIu64 ";rva_le_pref_match=0x%" PRIxPTR
      ";le_ase_stride=0x%zx;le_req_stride=0x%zx;"
      "rva_avdt_prs=0x%llx;rva_avdt_bld=0x%llx;rva_avdt_rej=0x%llx;rva_avdt_rsp=0x%llx;"
      "rva_avdt_abort=0x%llx;rva_disable_codec=0x%llx;"
      "aptx_ad_prs_hits=%llu;aptx_ad_bld_hits=%llu;aptx_ad_setpeer_ok=%llu;aptx_ad_setpeer_fail=%llu;"
      "aptx_ad_setcfg_ok=%llu;aptx_ad_setcfg_fail=%llu;"
      "avdt_rej_hits=%" PRIu64 ";avdt_rsp_hits=%" PRIu64 ";avdt_last_rej_err=0x%x;avdt_last_rej_param=0x%x;"
      "avdt_last_rej_label=%u;avdt_last_rej_seid=%u;avdt_last_rej_sig=%u;"
      "avdt_rej_abort_hits=%" PRIu64 ";"
      "hal_calls=%" PRIu64 ";hal_skip_reason=%s;core_fail_step=%s;core_fail_rc=%d;ad_fail_step=%s;ad_fail_rc=%d;"
      "inline_patch_err=%s;null_orig_hits=%" PRIu64 ";ad_create_fail=%" PRIu64 ";sink_aac_ctor_fail=%" PRIu64 ";"
      "sink_aac_decoded_frames=%" PRIu64 ";sink_aac_parse_fail=%" PRIu64 ";sink_aac_codec_fail=%" PRIu64 ";"
      "sink_aac_input_timeout=%" PRIu64 ";sink_aac_drain_fail=%" PRIu64 ";sink_aac_requeued_after_drain=%" PRIu64 ";"
      "sink_aac_last_parse_error=%u;sink_aac_active_sample_rate=%d;sink_aac_active_channels=%d;"
      "sink_aac_fallback_sample_rate=%d;sink_aac_fallback_channels=%d;"
      "aptx_ad_setpeer_reason=%s;aptx_ad_setpeer_losc=%u;aptx_ad_setpeer_rates=0x%x;aptx_ad_setpeer_modes=0x%x;"
      "aptx_ad_setcfg_reason=%s;aptx_ad_setcfg_losc=%u;aptx_ad_setcfg_rates=0x%x;aptx_ad_setcfg_modes=0x%x;"
      "aptx_ad_bld_fail=%" PRIu64 ";aptx_ad_bld_reason=%s;aptx_ad_hal_cfg_fail=%" PRIu64 ";"
      "aptx_ad_hal_cfg_reason=%s;aptx_ad_hal_tag=%d;aptx_ad_peer_has_ext=%d;aptx_ad_peer_cap_ext_ver=%u;"
      "aptx_ad_peer_sup_features=0x%x;aptx_ad_negotiated_features=0x%x;aptx_ad_negotiated_rate_hz=%d;"
      "aptx_ad_negotiated_mode=0x%x;aptx_ad_peer_sig=%u;"
      "aptx_ad_compat_level=%u;aptx_ad_r22_peer_cap=%d;"
      "aptx_ad_rej_retry_hits=%" PRIu64 ";"
      "aptx_ad_avdt_rej_hits=%llu;aptx_ad_last_rej_err=0x%x;aptx_ad_last_rej_param=0x%x;aptx_ad_avdt_rsp_hits=%llu;"
      "aptx_ad_peer_losc=%u;aptx_ad_peer_raw=%s;aptx_ad_tx_raw=%s;"
      "aptx_ll_ready=%d;aptx_ll_hits=%llu;aptx_ll_init_hits=%llu;aptx_ll_equals_hits=%llu;aptx_ll_enc_hits=%llu;"
      "ll_create_fail=%" PRIu64 ";ll_fail_step=%s;ll_fail_rc=%d;loop_patch=%d;rva_loop_patch=0x%llx;"
      "aptx_ll_setpeer_ok=%llu;aptx_ll_setpeer_fail=%llu;aptx_ll_setcfg_ok=%llu;aptx_ll_setcfg_fail=%llu;"
      "aptx_ll_rate=%d;aptx_ll_new_caps=%d;loop_patch_err=%s;"
      "split_patch=%d;rva_split_patch=0x%llx;sep_patch=%d;rva_sep_patch=0x%llx;sep_limit=%u;sep_cap=%u;"
      "sep_adj_patch=%d;rva_sep_adj_patch=0x%llx;sep_adj_limit=%u;"
      "lhdcv5_sw_ready=%d;lhdcv5_sw_enabled=%d;lhdcv5_sw_hits=%" PRIu64 ";lhdcv5_sw_init_hits=%" PRIu64 ";"
      "lhdcv5_sw_enc_hits=%" PRIu64 ";lhdcv5_sw_frames=%" PRIu64 ";lhdcv5_sw_rate=%d;"
      "lhdcv5_sw_setpeer_ok=%" PRIu64 ";lhdcv5_sw_setpeer_fail=%" PRIu64 ";"
      "lhdcv5_sw_setcfg_ok=%" PRIu64 ";lhdcv5_sw_setcfg_fail=%" PRIu64 ";"
      "lhdcv5_sw_create_fail=%" PRIu64 ";lhdcv5_sw_enc_fail=%" PRIu64 ";"
      "sbc_xq_ready=%d;sbc_xq_sw_ready=%d;sbc_xq_hal_ready=%d;sbc_xq_mode=%d;sbc_xq_offload=%d;"
      "sbc_xq_offload_gate_ready=%d;sbc_xq_offload_gate_count=%zu;sbc_xq_offload_gate_hits=%" PRIu64 ";"
      "sbc_xq_hits=%" PRIu64 ";sbc_xq_hal_hits=%" PRIu64 ";sbc_xq_sw_hits=%" PRIu64 ";sbc_xq_rej_hits=%" PRIu64 ";"
      "sbc_xq_fb=%d;sbc_xq_peer_dual=%d;sbc_xq_peer_max_bp=%d;sbc_xq_target_bp=%d;"
      "sbc_xq_hal_bp=%d;sbc_xq_hal_mtu=%d;sbc_xq_sw_bp=%d;sbc_xq_sw_mtu=%d;sbc_xq_kbps=%d;sbc_xq_reason=%s;"
      "rva_sbc_setcfg=0x%llx;rva_sbc_enc_init=0x%llx;"
      "rva_offload_rsp=0x%llx;rva_a2dp_started=0x%llx;rva_hal_start_req=0x%llx;"
      "rva_hal_upd_cfg=0x%llx;rva_hal_start_ses=0x%llx;"
      "rva_start_rej=0x%llx;avdt_start_rej_hits=%" PRIu64 ";rva_avdt_start_req=0x%llx;"
      "avdt_start_req_fail=%" PRIu64 ";avdt_last_start_req_rc=%u;"
      "rva_pkt_ts=0x%llx;rva_vendor_enc=0x%llx;"
      "lhdcv5_sw_enc_init_hits=%" PRIu64 ";lhdcv5_sw_send_hits=%" PRIu64 ";"
      "lhdcv5_sw_ts_hits=%" PRIu64 ";lhdcv5_sw_hdr_hits=%" PRIu64 ";"
      "lhdcv5_sw_enc_mtu=%d;lhdcv5_sw_enc_err=%s;aptx_ll_ts_hits=%" PRIu64 ";"
      "rva_btm_vsc=0x%llx;qti_offload_start_hits=%" PRIu64 ";qti_offload_start_fail=%" PRIu64 ";"
      "qti_offload_stop_hits=%" PRIu64 ";qti_offload_last_status=0x%x;"
      "std_offload_ll_hits=%llu;std_offload_ll_fb=%d;std_offload_ll_fb_hits=%llu;"
      "aptx_ad_ull_req=%d;aptx_ad_ull_active=%d;aptx_ad_ull_fb=%d;aptx_ad_ull_fb_hits=%llu;"
      "aptx_ad_ll_req=%d;aptx_ad_ll_active=%d;aptx_ad_ll_fb=%d;aptx_ad_ll_fb_hits=%llu;qti_mode_last_status=0x%x;"
      "offload_req_hits=%" PRIu64 ";offload_rsp_hits=%" PRIu64 ";offload_rsp_fail=%" PRIu64 ";"
      "offload_rsp_last_status=0x%x;offload_rsp_last_subop=%u;"
      "a2dp_started_hits=%" PRIu64 ";a2dp_started_fail=%" PRIu64 ";"
      "a2dp_started_last_status=%u;a2dp_started_last_suspending=%u;"
      "hal_start_req_hits=%" PRIu64 ";hal_start_req_last_ack=%u;"
      "hal_upd_cfg_hits=%" PRIu64 ";hal_upd_cfg_fail=%" PRIu64 ";"
      "hal_start_ses_hits=%" PRIu64 ";hal_start_ses_fail=%" PRIu64 ";hal_start_ses_last_rc=%d;"
      "hal_start_req_low_latency=%u;hal_upd_cfg_last_ok=%d;"
      "hal_upd_cfg_atag=%d;hal_upd_cfg_ctype=%d;hal_upd_cfg_stag=%d;"
      "hal_start_ses_type=%d;hal_start_ses_atag=%d;hal_start_ses_ctype=%d;hal_start_ses_stag=%d;"
      "hal_start_ses_hz=%d;ldac_hal_fb_hits=%llu;"
      "hal_upd_rec=%" PRIu64 "/%" PRIu64 ";"
      "aptx_ad_hal_cap_ext_ver=%u;aptx_ad_hal_ch_mode=%d;aptx_ad_hal_features=0x%x",
      masterEnabled ? state.load() : "disabled", scanned ? image.buildId : "",
      active && ((scan.supported && originalSupport.load()) || (scan.inlineGates() && originalCreate.load())),
      active && scan.inlineGates(), active && originalCreate.load(),
      active && originalUpdate.load(), scan.sinkSbcIndex, scan.sinkAacIndex, scan.sinkOpusIndex,
      scan.foundMask, scan.conflictMask, scan.gateMask, rva(scan.supported), rva(scan.create),
      rva(scan.update), rva(scan.sinkSupported), rva(scan.getDecoder), rva(scan.aacSinkCtor),
      static_cast<unsigned long long>(hdHits.load()),
      static_cast<unsigned long long>(lhdcHits.load()),
      static_cast<unsigned long long>(opusHits.load()),
      static_cast<unsigned long long>(priorityHits.load()),
      static_cast<unsigned long long>(halHits.load()),
      lhdcv5OvfFound.load(), lhdcv5OvfPatched.load(), lhdcv5OvfError.load(),
      lhdcv5HalOk.load(), lhdcv5HalError.load(), lhdcv5EnqOk.load(), lhdcv5EnqError.load(),
      lhdcv5UserConfigOk.load(), lhdcv5UserConfigError.load(), rva(lhdcv5UserConfigPc.load()),
      aptxAdReady.load(), ad.aptxAdFoundMask, ad.aptxAdConflictMask,
      static_cast<unsigned long long>(aptxAdHits.load()),
      static_cast<unsigned long long>(aptxAdHalHits.load()),
      static_cast<unsigned long long>(aptxAdOffloadHits.load()),
      rva(ad.a2dpCodecToHalConfig), rva(ad.btaAvVendorOffloadStart),
      static_cast<unsigned long long>(aptxAdInitHits.load()),
      static_cast<unsigned long long>(aptxAdEqualsHits.load()),
      rva(ad.vendorInitCodecConfig), rva(ad.a2dpCodecEquals),
      static_cast<unsigned long long>(sinkOpusHits.load()), active && originalSinkSupported.load(),
      static_cast<unsigned long long>(sinkCodecHits.load()),
      static_cast<unsigned long long>(sinkAacHits.load()), active && originalGetDecoder.load(),
      static_cast<unsigned long long>(sinkAacDecoderHits.load()), active && hasAacSinkCtor(),
      static_cast<unsigned long long>(sinkAacCtorHits.load()),
      static_cast<unsigned long long>(aptxAdLosslessHits.load()), aptxAdRate.load(), diag.qhsActive,
      originalSysPropOptionalBool.load() != nullptr, aptxVoicePropHits.load(), rva(scan.sysPropOptionalBool),
      originalOsiPropGetBool.load() != nullptr, leCodecExtPropHits.load(), rva(scan.osiPropGetBool),
      leVoipCtxReady.load(), static_cast<unsigned long long>(leVoipCtxHits.load()), rva(scan.leAudioContextOverride),
      rva(scan.leAudioEncodingMetadata),
      leAudioPrefMatchReady.load(), leAudioPrefMatchHits.load(), static_cast<uintptr_t>(rva(scan.leAudioPreferredMatch)),
      scan.leAudioAseStride, scan.leAudioReqStride,
      rva(scan.avdtMsgPrsCfg ? scan.avdtMsgPrsCfg : ad.avdtMsgPrsCfg),
      rva(scan.avdtMsgBldCfg ? scan.avdtMsgBldCfg : ad.avdtMsgBldCfg),
      rva(scan.avdtSetconfigRej ? scan.avdtSetconfigRej : ad.avdtSetconfigRej),
      rva(scan.avdtSetconfigRsp ? scan.avdtSetconfigRsp : ad.avdtSetconfigRsp),
      rva(scan.avdtScbSndAbortReq), rva(scan.btaAvCoDisableCurrentCodec),
      static_cast<unsigned long long>(diag.prsHits), static_cast<unsigned long long>(diag.bldHits),
      static_cast<unsigned long long>(diag.setPeerOk), static_cast<unsigned long long>(diag.setPeerFail),
      static_cast<unsigned long long>(diag.setConfigOk), static_cast<unsigned long long>(diag.setConfigFail),
      avdtRejHits.load(), avdtRspHits.load(), unsigned(rejection & 255), unsigned((rejection >> 8) & 255),
      unsigned((rejection >> 16) & 255), unsigned((rejection >> 24) & 255), unsigned((rejection >> 32) & 255),
      avdtRejAbortHits.load(),
      halCalls.load(), halSkipReason.load(), coreFailStep.load(), coreFailRc.load(), adFailStep.load(), adFailRc.load(),
      inlinePatchError.load(), nullOrigHits.load(), adCreateFail.load(), sinkAacCtorFail.load(),
      aac.decodedFrames, aac.parseFail, aac.codecFail, aac.inputTimeout, aac.drainFail, aac.requeuedAfterDrain,
      unsigned(aac.lastParseError), aac.activeSampleRate, aac.activeChannels, aac.fallbackSampleRate, aac.fallbackChannels,
      diag.peerFailure.reason, unsigned(diag.peerFailure.losc), unsigned(diag.peerFailure.rates), unsigned(diag.peerFailure.modes),
      diag.configFailure.reason, unsigned(diag.configFailure.losc), unsigned(diag.configFailure.rates), unsigned(diag.configFailure.modes),
      diag.bldFail, diag.bldReason, diag.halCfgFail, diag.halCfgReason, diag.halTag, diag.peerHasExt,
      unsigned(diag.peerCapExtVer), diag.peerSupFeatures, diag.negotiatedFeatures, diag.negotiatedRateHz,
      unsigned(diag.negotiatedMode), unsigned(diag.peerRawSigId), unsigned(diag.compatLevel), diag.peerR22Cap,
      diag.transientRetryHits,
      static_cast<unsigned long long>(adRejHits.load()), unsigned(adRejection & 255), unsigned((adRejection >> 8) & 255),
      static_cast<unsigned long long>(adRspHits.load()), unsigned(diag.peerRawLosc), peer.data(), tx.data(),
      aptxLlReady.load(), static_cast<unsigned long long>(aptxLlHits.load()),
      static_cast<unsigned long long>(aptxLlInitHits.load()), static_cast<unsigned long long>(aptxLlEqualsHits.load()),
      static_cast<unsigned long long>(aptxLlEncoderHits.load()), llCreateFail.load(), llFailStep.load(), llFailRc.load(),
      sourceLoopPatched.load(), rva(scan.inlineSourceLoopPatch),
      static_cast<unsigned long long>(ll.setPeerOk), static_cast<unsigned long long>(ll.setPeerFail),
      static_cast<unsigned long long>(ll.setConfigOk), static_cast<unsigned long long>(ll.setConfigFail),
      ll.negotiatedRateHz, ll.hasNewCaps, sourceLoopPatchError.load(),
      sourceListSplitPatched.load(), rva(scan.inlineSourceListSplitPatch),
      sourceSepLoopPatched.load(), rva(scan.sourceSepLoopPatch), scan.sourceSepStockLimit, scan.sourceSepCapacity,
      sourceSepAdjustPatched.load(), rva(scan.sourceSepAdjustPatch), scan.sourceSepAdjustStockLimit,
      lhdcv5SwReady.load(), lhdcv5SwEnabled(), lhdcv5SwHits.load(), lhdcv5SwInitHits.load(),
      lhdcv5SwEncoderHits.load(), sw.frames, sw.rate, sw.setPeerOk, sw.setPeerFail,
      sw.setConfigOk, sw.setConfigFail, lhdcv5SwCreateFail.load(), sw.encoderFailures,
      active && originalSbcSetCodecConfig.load(), active && originalSbcEncoderInit.load(),
      active && (originalUpdateConfig.load() || originalHalConfig.load()), int(effectiveSbcXqMode()), sbcXqOffload.load(),
      sbcXqOffloadGateReady(), scan.isCodecOffloadingEnabledCount, sbcXqOffloadGateHits.load(),
      sbcXqHits.load(), sbcXqHalHits.load(), sbcXqSwHits.load(), sbcXqRejHits.load(),
      sbcXqAutoFallback.load(), sbcXqPeerDual.load(), sbcXqPeerMaxBp.load(), sbcXqTargetBp.load(),
      sbcXqHalBp.load(), sbcXqHalMtu.load(), sbcXqSwBp.load(), sbcXqSwMtu.load(), sbcXqKbps.load(), sbcXqReason.load(),
      rva(scan.sbcSetCodecConfig), rva(scan.sbcEncoderInit),
      // 登録失敗を未到達と誤診しないよう、実際に観測できる入口だけを公開する。
      rva(originalOffloadRsp ? ad.btaAvOffloadRsp : 0), rva(originalA2dpStarted ? ad.btifA2dpOnStarted : 0),
      rva(originalStartRequest ? ad.a2dpTransportStartRequest : 0),
      rva(originalUpdateConfig ? ad.halClientUpdateAudioConfig : 0), rva(originalStartSession ? ad.halClientStartSession : 0),
      rva(originalStartRejected ? ad.btaAvStartRejected : 0), avdtStartRejHits.load(),
      rva(originalAvdtStartReq ? ad.avdtStartReq : 0), avdtStartReqFail.load(), unsigned(avdtLastStartReqRc.load()),
      rva(originalPacketTimestamp ? ad.a2dpGetPacketTimestamp : 0), rva(originalEncoder ? ad.vendorGetEncoderInterface : 0),
      sw.encoderInitHits, sw.sendHits, lhdcv5SwTsHits.load(), sw.headerHits,
      sw.lastMtu, sw.lastError, aptxLlTsHits.load(),
      rva(originalVsc ? ad.btmVendorSpecificCommand : 0), qtiStartHits.load(), qtiStartFail.load(),
      qtiStopHits.load(), qtiLastStatus.load(),
      static_cast<unsigned long long>(stdOffloadLlHits.load()), stdOffloadLlFallbackEpoch == diag.standardEpoch,
      static_cast<unsigned long long>(stdOffloadLlFallbackHits.load()),
      diag.ullRequested, diag.ullActive, diag.ullFallback, static_cast<unsigned long long>(diag.ullFallbackHits),
      diag.llRequested, diag.llActive, diag.llFallback, static_cast<unsigned long long>(diag.llFallbackHits),
      qtiModeLastStatus.load(),
      offloadRequest.hits.load(), offloadResponse.hits.load(), offloadResponse.failures.load(),
      response & 255, (response >> 8) & 255, a2dpStarted.hits.load(), a2dpStarted.failures.load(),
      started & 255, (started >> 8) & 255, halStartRequest.hits.load(), request & 255,
      update.hits, update.failures, session.hits, session.failures, session.result, request >> 8, update.result,
      update.config.audioTag, update.config.codecType, update.config.specificTag, session.config.sessionType,
      session.config.audioTag, session.config.codecType, session.config.specificTag, session.config.sampleRateHz,
      static_cast<unsigned long long>(ldacHalFallbackHits.load()),
      halUpdateRecoverHits.load(), halUpdateRecoverOk.load(),
      unsigned(diag.halCapExtVer), diag.halChannelMode, diag.halFeatures);
  if (length < 0 || size_t(length) >= sizeof(buffer)) return env->NewStringUTF("state=status_overflow");
  return env->NewStringUTF(buffer);
}

extern "C" JNIEXPORT jstring JNICALL
Java_net_ryuya_1dev_galaxycodectools_nativebridge_NativeBindings_nativeEvents(JNIEnv *env, jclass) {
  return env->NewStringUTF(nativeEvents.read().data());
}
