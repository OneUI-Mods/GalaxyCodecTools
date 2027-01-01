#include "SbcXqCodec.h"
#include <cassert>
#include <string_view>

using namespace codec;
using Mode = SbcXqMode;
using Info = std::array<uint8_t, 7>;

namespace {
constexpr Info peer{6, 0, 0, 0x3f, 0xff, 2, 64};
constexpr Info selected{6, 0, 0, 0x21, 0x15, 2, 35};
static_assert(sbcSetCodecConfigSucceeded(1, 34) && !sbcSetCodecConfigSucceeded(0, 34));
static_assert(sbcSetCodecConfigSucceeded(0, 35) && !sbcSetCodecConfigSucceeded(1, 35));
static_assert(!sbcSetCodecConfigSucceeded(0xc2, 36));

void checkModes() {
  struct Limits {
    Mode mode;
    uint32_t hz;
    int softwareBp, offloadBp;
  };
  constexpr Limits limits[]{
      {Mode::Auto, 44100, 53, 49},  {Mode::Auto, 48000, 51, 45},
      {Mode::Max3m, 44100, 53, 49}, {Mode::Max3m, 48000, 51, 45},
      {Mode::Xq551, 44100, 47, 47}, {Mode::Xq551, 48000, 47, 45},
      {Mode::Xq452, 44100, 38, 38}, {Mode::Xq452, 48000, 38, 38},
  };
  for (auto [mode, hz, softwareBp, offloadBp] : limits) {
    const auto rate = hz == 44100 ? 0x20 : 0x10;
    auto input = selected;
    input[3] = rate | 1;
    for (auto peerMax : {38, 41, 45, 47, 49, 51, 53, 64}) {
      auto caps = peer;
      caps[6] = peerMax;
      for (bool offload : {false, true}) {
        const auto result = computeSbcXqConfig(mode, caps.data(), input.data(), false, offload);
        auto expected = input;
        expected[3] = rate | 4;
        expected[6] = std::min(offload ? offloadBp : softwareBp, peerMax);
        assert(result.applied && result.outResult == expected && result.targetBp == expected[6]);
        assert(result.sampleRateHz == hz);
        if (offload) {
          assert(12 + 4 * result.targetBp <= 211);
          assert(sbcDualChannelBitrateKbps(hz, 8, 16, result.targetBp) <= 584);
        } else {
          assert(computeSbcXqConfig(mode, caps.data(), input.data(), false).outResult == expected);
        }
      }
    }
  }
}

void checkFallbacks() {
  const auto reject = [](std::string_view reason, Info caps, Info input, Mode mode = Mode::Auto, bool fb = false) {
    const auto result = computeSbcXqConfig(mode, caps.data(), input.data(), fb);
    assert(!result.applied && reason == result.reason && !result.targetBp);
  };
  reject("off", peer, selected, Mode::Off);
  reject("auto_fallback", peer, selected, Mode::Max3m, true);
  for (size_t index : {0, 2}) {
    auto invalid = peer;
    invalid[index] = 5;
    reject("invalid_ie", invalid, selected);
    reject("invalid_ie", peer, invalid);
  }
  auto caps = peer;
  caps[6] = 37;
  reject("peer_bitpool_too_low", caps, selected);
  caps = peer;
  caps[3] &= ~4;
  reject("peer_no_dual", caps, selected);
  auto input = selected;
  input[5] = 39;
  reject("peer_bitpool_too_low", peer, input);
  input = selected;
  input[3] = 0x28;
  reject("mono_selected", peer, input);
  for (auto rate : {0x40, 0x80, 0x30}) {
    input[3] = rate | 1;
    reject("unsupported_rate", peer, input);
  }
  input = selected;
  for (auto frame : {0x19, 0x25, 0x35, 0x1d}) {
    input[4] = frame;
    reject("unsupported_frame", peer, input);
  }
}

void checkMtu() {
  static_assert(sbcXqEncoderMtu(0, 0) == 0);
  static_assert(sbcXqEncoderMtu(663, 0) == 663);
  static_assert(sbcXqEncoderMtu(0, 767) == 767);
  static_assert(sbcXqEncoderMtu(663, 1005) == 663);
  static_assert(sbcXqEncoderMtu(879, 768) == 768);
  for (int hz : {44100, 48000}) {
    const int cap = hz == 44100 ? 53 : 51;
    const auto limit = [=](Mode mode, int mtu, int minBp = 2) {
      return clampSbcXqBitpoolForMtu(mode, hz, minBp, cap, mtu);
    };
    assert(limit(Mode::Auto, -1) == cap);
    assert(limit(Mode::Auto, 1) == 2 && limit(Mode::Max3m, 24, 0) == 0);
    assert(limit(Mode::Max3m, 327) == 37);
    for (auto mtu : {0, 768, 879, 895, 896, 999, 1005}) assert(limit(Mode::Auto, mtu) == cap);
    for (auto mtu : {328, 663, 767}) assert(limit(Mode::Auto, mtu) == 38);
    const auto reduced = limit(Mode::Auto, sbcXqEncoderMtu(663, 879));
    assert(sbcDualChannelEncoderTargetKbps(hz, 8, 16, reduced) == (hz == 44100 ? 453 : 492));
    assert(limit(Mode::Auto, 663, 40) == 40);
    assert(limit(Mode::Max3m, 663) == cap);
    assert(limit(Mode::Max3m, 328) == 38);
    assert(limit(Mode::Max3m, 399) == 46);
    assert(limit(Mode::Xq551, 400) == 47);
    assert(clampSbcXqBitpoolForMtu(Mode::Xq452, hz, 2, 38, 1005) == 38);
  }
}

void checkHalAdjustment() {
  constexpr auto full = computeSbcXqHalAdjustment(Mode::Auto, 44100, 2, 53, 879);
  static_assert(full.halEncodedBitrate(0) == 574);
  static_assert(full.halEncodedBitrate(328) == 574);
  static_assert(full.halEncodedBitrate(618) == 574);
  static_assert(full.halEncodedBitrate(9999) == 574);
  static_assert(full.halEncodedBitrate(10000) == 574000);
  static_assert(full.halEncodedBitrate(328000) == 574000);

  for (int hz : {44100, 48000}) {
    const int cap = hz == 44100 ? 53 : 51;
    const int offloadCap = hz == 44100 ? 49 : 45;
    const int kbps = hz == 44100 ? 574 : 576;
    for (int minBp : {2, 35, cap}) {
      for (int mtu : {663, 767}) {
        const auto result = computeSbcXqHalAdjustment(Mode::Auto, hz, minBp, cap, mtu);
        assert(result.changed && result.minBp == (minBp == cap ? 38 : minBp) && result.maxBp == 38);
        assert(result.bitrateKbps == (hz == 44100 ? 453 : 492));
        assert(result.bitrateBps() == (hz == 44100 ? 453000 : 492000));
      }
      for (int mtu : {0, 768, 879, 999, 1005}) {
        const auto result = computeSbcXqHalAdjustment(Mode::Auto, hz, minBp, cap, mtu);
        assert(result.changed && result.minBp == std::min(minBp, offloadCap) && result.maxBp == offloadCap);
        assert(result.bitrateKbps == kbps && result.bitrateBps() == kbps * 1000);
        assert(result.halEncodedBitrate(328) == kbps && result.halEncodedBitrate(328000) == kbps * 1000);
        const auto again = computeSbcXqHalAdjustment(Mode::Auto, hz, result.minBp, result.maxBp, mtu);
        assert(!again.changed && again.minBp == result.minBp && again.maxBp == offloadCap);
        assert(again.bitrateKbps == kbps);
      }
    }
    const auto highMin = computeSbcXqHalAdjustment(Mode::Max3m, hz, offloadCap + 1, cap, 879);
    assert(highMin.changed && highMin.minBp == offloadCap && highMin.maxBp == offloadCap);
  }
  const auto limited = computeSbcXqHalAdjustment(Mode::Auto, 44100, 40, 53, 663);
  assert(limited.minBp == 40 && limited.maxBp == 40);
  const auto fixed = computeSbcXqHalAdjustment(Mode::Max3m, 44100, 53, 53, 663);
  assert(fixed.changed && fixed.minBp == 49 && fixed.maxBp == 49);
  const auto stable = computeSbcXqHalAdjustment(Mode::Xq551, 48000, 2, 47, 879);
  assert(stable.changed && stable.maxBp == 45 && stable.bitrateKbps == 576);
}

void checkRejections() {
  for (int sig : {3, 5}) {
    // EarFun Air Pro 4 が Media Transport の競合時に返した拒否。
    assert(!shouldSbcXqFallbackOnAvdtRej(0x81, 0x01, sig));
    assert(!shouldSbcXqFallbackOnAvdtRej(0x13, 0x01, sig));
    for (int err : {0x00, 0x13, 0x31}) assert(!shouldSbcXqFallbackOnAvdtRej(err, 0x07, sig));
    for (int err : {0x29, 0x81, 0xe0}) assert(shouldSbcXqFallbackOnAvdtRej(err, 0x07, sig));
    for (int err = 0xc1; err <= 0xce; ++err) {
      for (int param : {0x00, 0x01, 0x07}) assert(shouldSbcXqFallbackOnAvdtRej(err, param, sig));
    }
    for (int err : {0xdd, 0xe2, 0xe3}) assert(shouldSbcXqFallbackOnAvdtRej(err, 0x00, sig));
    for (int err : {0x29, 0xc0, 0xcf}) assert(!shouldSbcXqFallbackOnAvdtRej(err, 0x00, sig));
  }
  for (int sig : {6, 7, 9}) {
    assert(!shouldSbcXqFallbackOnAvdtRej(0x29, 0x07, sig));
    assert(!shouldSbcXqFallbackOnAvdtRej(0xc1, 0x00, sig));
  }
}

void checkBitrates() {
  for (auto [hz, bp, kbps] : {std::array{44100, 38, 453}, {44100, 47, 552}, {44100, 49, 574},
                              {44100, 50, 585}, {44100, 53, 618}, {48000, 38, 492}, {48000, 45, 576},
                              {48000, 46, 588}, {48000, 47, 600}, {48000, 51, 648}}) {
    assert(sbcDualChannelBitrateKbps(hz, 8, 16, bp) == kbps);
    const auto hal = computeSbcXqHalAdjustment(Mode::Max3m, hz, 2, bp, 0);
    assert(hal.bitrateBps() == hal.bitrateKbps * 1000);
    const auto target = sbcDualChannelEncoderTargetKbps(hz, 8, 16, bp);
    assert(target == kbps && 4000 * target / hz - 3 == bp && 4000 * (target - 1) / hz - 3 < bp);
  }
  for (int subbands : {4, 8}) for (int blocks : {4, 8, 12, 16}) {
    const auto inverse = [=](int kbps) {
      return subbands * kbps * 1000 / (2 * 44100) - (16 + 4 * subbands) / blocks;
    };
    const auto target = sbcDualChannelEncoderTargetKbps(44100, subbands, blocks, 38);
    assert(inverse(target) == 38 && inverse(target - 1) < 38);
  }
}
}

int main() {
  checkModes();
  checkFallbacks();
  checkMtu();
  checkHalAdjustment();
  checkRejections();
  checkBitrates();
}
