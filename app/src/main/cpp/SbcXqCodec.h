#pragma once

#include "AvdtSignals.h"
#include <algorithm>
#include <array>
#include <cstdint>

namespace codec {
enum class SbcXqMode : int32_t { Off = 0, Auto = 1, Max3m = 2, Xq551 = 3, Xq452 = 4 };

// Android 14 では真偽値、15 以降ではステータスを返す。
constexpr bool sbcSetCodecConfigSucceeded(uint8_t status, int apiLevel) {
  return apiLevel >= 35 ? status == 0 : status != 0;
}

// 純正側が EDR の能力に合わせて MTU を縮めたときは、小さい方を使う。
constexpr int sbcXqEncoderMtu(uint16_t effectiveMtu, uint16_t peerMtu) {
  if (!effectiveMtu || !peerMtu) return std::max(effectiveMtu, peerMtu);
  return std::min(effectiveMtu, peerMtu);
}

struct SbcXqConfig {
  bool applied{};
  const char *reason{};
  std::array<uint8_t, 7> outResult{};
  uint8_t targetBp{};
  uint32_t sampleRateHz{};
};

// デュアルチャンネル、8 サブバンド、16 ブロックで ADSP の上限（切り上げ後 584 kbps、211 バイト）を守る。
constexpr uint8_t sbcXqOffloadMaxBitpool(int sampleRateHz) {
  return sampleRateHz == 48000 ? 45 : 49;
}

// 純正が合意した周波数、フレーム構成、最小ビットプールは維持する。
inline SbcXqConfig computeSbcXqConfig(SbcXqMode mode, const uint8_t *peerInfo,
                                     const uint8_t *resultInfo, bool autoFallback, bool offload = false) {
  if (mode == SbcXqMode::Off) return {false, "off"};
  if (autoFallback) return {false, "auto_fallback"};
  if (!peerInfo || !resultInfo || peerInfo[0] < 6 || resultInfo[0] < 6 || peerInfo[2] || resultInfo[2])
    return {false, "invalid_ie"};
  if ((resultInfo[3] & 0x0f) == 0x08) return {false, "mono_selected"};
  if (!(peerInfo[3] & 0x04)) return {false, "peer_no_dual"};
  const auto samp = resultInfo[3] & 0xf0;
  if (samp != 0x20 && samp != 0x10) return {false, "unsupported_rate"};
  if ((resultInfo[4] & 0xfc) != 0x14) return {false, "unsupported_frame"};
  const auto peerMaxBp = peerInfo[6], resultMinBp = resultInfo[5];
  if (peerMaxBp < 38 || resultMinBp > 38) return {false, "peer_bitpool_too_low"};

  const uint32_t sampleRateHz = samp == 0x10 ? 48000 : 44100;
  uint8_t specCap = sampleRateHz == 48000 ? 51 : 53;
  if (offload) specCap = std::min(specCap, sbcXqOffloadMaxBitpool(sampleRateHz));
  uint8_t modeCap = specCap;
  switch (mode) {
    case SbcXqMode::Auto:
    case SbcXqMode::Max3m: break;
    case SbcXqMode::Xq551: modeCap = std::min<uint8_t>(specCap, 47); break;
    case SbcXqMode::Xq452: modeCap = std::min<uint8_t>(specCap, 38); break;
    default: return {false, "off"};
  }
  const auto targetBp = std::min(peerMaxBp, modeCap);
  if (targetBp < resultMinBp) return {false, "min_exceeds_target"};
  SbcXqConfig config{true, "applied", {}, targetBp, sampleRateHz};
  std::copy_n(resultInfo, config.outResult.size(), config.outResult.begin());
  config.outResult[3] = samp | 0x04;
  config.outResult[6] = targetBp;
  return config;
}

// 周波数別の上限は交渉済み。16 ブロック、8 サブバンドでは各フレームが 12 + 4 × bp バイトになる。
constexpr int clampSbcXqBitpoolForMtu(SbcXqMode mode, [[maybe_unused]] int sampleRateHz,
                                      int minBitpool, int maxBitpool, int peerMtu) {
  // @Fexture69 さんの指摘に感謝。未確定の MTU と極小の MTU を区別する。
  if (peerMtu <= 0) return maxBitpool;
  // 2-DH5 の上限 679 バイトに余裕を持たせ、実効 MTU が 879 の 3-DH5 も区別する。
  if (mode == SbcXqMode::Auto && peerMtu < 768) maxBitpool = std::min(maxBitpool, 38);
  maxBitpool = std::min(maxBitpool, std::max(0, (peerMtu / 2 - 12) / 4));
  return std::max(minBitpool, maxBitpool);
}

constexpr int sbcDualChannelBitrateKbps(int sampleRateHz, int subbands, int blocks, int bitpool) {
  if (sampleRateHz <= 0 || subbands <= 0 || blocks <= 0 || bitpool < 0) return 0;
  const auto frameLen = 4 + subbands + (2LL * blocks * bitpool + 7) / 8;
  const auto divisor = 1000LL * subbands * blocks;
  return (8LL * frameLen * sampleRateHz + divisor - 1) / divisor;
}

struct SbcXqHalAdjustment {
  int32_t minBp, maxBp, bitrateKbps;
  bool changed;

  constexpr int32_t bitrateBps() const { return bitrateKbps * 1000; }

  // 純正値が bps の場合だけ換算し、未設定時は Samsung / QTI の kbps を使う。
  constexpr int32_t halEncodedBitrate(int32_t existingRate) const {
    return existingRate >= 10000 ? bitrateBps() : bitrateKbps;
  }
};

constexpr SbcXqHalAdjustment computeSbcXqHalAdjustment(SbcXqMode mode, int hz, int minBp,
                                                       int maxBp, int peerMtu) {
  // 純正が上下限を同じ値に固定した場合に限り、実効 MTU に合わせて両方を下げる。
  const int lowerBound = minBp == maxBp && maxBp > 38 ? 2 : minBp;
  // 交渉後に経路が変わっても、HAL では最小ビットプールより ADSP の上限を優先する。
  const int mtuCap = clampSbcXqBitpoolForMtu(mode, hz, lowerBound, maxBp, peerMtu);
  const int targetBp = std::min<int>(mtuCap, sbcXqOffloadMaxBitpool(hz));
  return {std::min(minBp, targetBp), targetBp, sbcDualChannelBitrateKbps(hz, 8, 16, targetBp),
          targetBp != maxBp};
}

constexpr bool shouldSbcXqFallbackOnAvdtRej(uint8_t err, uint8_t param, uint8_t sig) {
  if (!isAvdtConfigSignal(sig)) return false;
  // A2DP のコーデック固有エラーはカテゴリが省略されても拾う。
  if (isA2dpCodecError(err)) return true;
  // 成功と再構成時の一時的な競合（SEP_IN_USE、BAD_STATE）は設定の拒否に含めない。
  return param == 0x07 && err != 0 && err != 0x13 && err != 0x31;
}

// 初期化時の整数除算で目標値に届く最小の入力を求める。固定費の切り捨ては純正と同じ順序で行う。
constexpr int sbcDualChannelEncoderTargetKbps(int sampleRateHz, int subbands, int blocks, int targetBitpool) {
  if (sampleRateHz <= 0 || subbands <= 0 || blocks <= 0 || targetBitpool < 0) return 0;
  const auto overhead = (16 + 4LL * subbands) / blocks;
  const auto divisor = 1000LL * subbands;
  return (2LL * sampleRateHz * (targetBitpool + overhead) + divisor - 1) / divisor;
}
}
