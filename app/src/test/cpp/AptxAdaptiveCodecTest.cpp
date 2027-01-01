#include "AptxAdaptiveCodec.h"
#include "NativeEvents.h"
#include <algorithm>
#include <cassert>
#include <cstring>
#include <string>

using namespace codec;

namespace {
constexpr size_t adaptiveCodecSize = 0x1e0;
constexpr AdaptiveLayout verified{adaptiveCodecSize, 0x40, 0x58, 0x60, 0xa0, 0xe0, 0x120,
                                 0x1a0, 0x1b4, 0x1c8, 11, 5, 8, 9, 10, true};

template<class T> T load(const uint8_t *p) {
  T value;
  std::memcpy(&value, p, sizeof(value));
  return value;
}

void *allocate(size_t n) {
  assert(n == adaptiveCodecSize || n == 11);
  return ::operator new(n);
}

void construct(void *self, int index, uint64_t id, const std::string &name, int priority) {
  auto obj = static_cast<uint8_t *>(self);
  assert(index == 5 && id == 2902513663 && name == "AptX-Adaptive" && priority == 4201);
  std::memcpy(obj + 0x58, &priority, 4);
}

void checkEncoder() {
  // Samsung の送信キューが参照する末尾の二つも実際に呼び出す。
  struct Encoder {
    void (*initialize)(const void *, void *, void *, void *);
    void (*cleanup)(), (*reset)(), (*flush)();
    uint64_t (*interval)();
    int (*frameSize)();
    void (*send)(uint64_t);
    void (*queue)(size_t);
    void (*setCurrentEncoderInfo)(const void *);
    uint64_t (*getOverflowUnit)();
  };
  static_assert(sizeof(Encoder) == 10 * sizeof(void *));
  const auto encoder = load<Encoder>(static_cast<const uint8_t *>(adaptiveEncoder()));
  assert(encoder.setCurrentEncoderInfo && encoder.getOverflowUnit);
  encoder.setCurrentEncoderInfo(nullptr);
  assert(encoder.getOverflowUnit() == 200);
  assert(encoder.frameSize() == 0);
  assert(encoder.interval() == 20);
}

void checkOta() {
  AdaptiveOta decoded;
  assert(!parseAptxAdaptiveOta(nullptr, decoded));
  AdaptiveInfo expected{18, 0, 0xff, 0xd7, 0, 0, 0, 0xad, 0, 0x10, 2, 69, 100, 100, 100, 100, 100};
  assert(buildAptxAdaptiveOta({0x10, 2}) == expected);
  for (int length : {10, 15, 16, 18, 41, 255}) {
    auto info = expected;
    info[0] = length;
    info[9] = info[10] = 0xff;
    info[11] = 9;
    info[12] = 0;
    assert(parseAptxAdaptiveOta(info.data(), decoded));
    assert(decoded.rates == 0xf0 && decoded.modes == 0x3f);
    assert(decoded.ttp[0] == (length >= 16 ? 9 : 69) && decoded.ttp[1] == 100);
    auto built = buildAptxAdaptiveOta(decoded);
    assert(built[0] == 18 && !built[17] && !built[18] && !built[19]);
  }
  for (size_t i = 2; i <= 8; ++i) {
    auto invalid = expected;
    invalid[i] ^= 1;
    assert(!isAptxAdaptiveCodecInfo(invalid.data()));
  }
  for (uint8_t length = 0; length < 10; ++length) assert(!isAptxAdaptiveCodecInfo(&length));
}

void checkSourceCapsAndEquals() {
  constexpr AdaptiveInfo expected{18, 0, 0xff, 0xd7, 0, 0, 0, 0xad, 0, 0xf0, 0x2e,
                                  69, 100, 100, 100, 100, 100, 0, 0, 0};
  assert(aptxAdaptiveSourceCaps() == expected);
  AdaptiveOta decoded;
  assert(parseAptxAdaptiveOta(aptxAdaptiveSourceCaps().data(), decoded));
  assert(decoded.rates == 0xf0 && decoded.modes == 0x2e && decoded.ttp == defaultTtp);

  const auto selected = buildAptxAdaptiveOta({0x10, 2});
  auto other = selected;
  assert(aptxAdaptiveCodecTypeEquals(selected.data(), other.data()));
  other[0] = 41;
  other[11] ^= 1;
  other[19] = 0xff;
  assert(aptxAdaptiveCodecEquals(selected.data(), other.data()));
  assert(aptxAdaptiveCodecTypeEquals(selected.data(), other.data()));
  for (auto i : {9, 10}) {
    other[i] ^= 0x80; // マスク後の値が同じでも、交渉済みのバイトが異なれば再構成する。
    assert(!aptxAdaptiveCodecEquals(selected.data(), other.data()));
    other[i] ^= 0x80;
  }
}

void checkCodecTypeEquals() {
  const auto checkBothWays = [](const AdaptiveInfo &a, const AdaptiveInfo &b, bool expected) {
    assert(aptxAdaptiveCodecTypeEquals(a.data(), b.data()) == expected);
    assert(aptxAdaptiveCodecTypeEquals(b.data(), a.data()) == expected);
  };
  const auto &caps = aptxAdaptiveSourceCaps();
  const auto config44100 = buildAptxAdaptiveOta({0x40, 0x08});
  const auto config48000 = buildAptxAdaptiveOta({0x10, 0x08});
  const auto caps96000 = buildAptxAdaptiveOta({0xa0, 0x08});
  checkBothWays(caps, config44100, true);
  checkBothWays(caps, config48000, true);
  checkBothWays(buildAptxAdaptiveOta({0x40, 0x0c}), config44100, true);
  checkBothWays(config44100, config48000, false);
  checkBothWays(config44100, buildAptxAdaptiveOta({0x40, 0x04}), false);
  for (uint8_t rate : {0x20, 0x80}) {
    const auto config96000 = buildAptxAdaptiveOta({rate, 0x08});
    checkBothWays(caps, config96000, true);
    checkBothWays(caps96000, config96000, true);
    checkBothWays(config44100, config96000, false);
    checkBothWays(config48000, config96000, false);
  }

  auto aptxHd = config44100;
  aptxHd[7] = 0x24;
  checkBothWays(caps, aptxHd, false);
  checkBothWays(config44100, aptxHd, false);
  assert(!aptxAdaptiveCodecTypeEquals(nullptr, caps.data()));
  assert(!aptxAdaptiveCodecTypeEquals(caps.data(), nullptr));
  assert(!aptxAdaptiveCodecTypeEquals(nullptr, nullptr));
}

void checkWire() {
  static_assert(avdtCodecSize == 20 && avdtAdaptiveWireSize == 43);
  AdaptiveWireInfo expected{42, 0, 0xff, 0xd7, 0, 0, 0, 0xad, 0, 0xf0, 0x2e,
                            69, 100, 100, 100, 100, 100, 0, 1, 0x17, 0, 0, 0x0f, 2, 3, 3, 3, 0, 0xaa};
  const auto checkAdvertisement = [&](bool qhs, bool r22, uint8_t rates, uint32_t features) {
    setAptxAdaptiveQhsActive(qhs);
    const auto &caps = aptxAdaptiveSourceCaps();
    const auto wire = buildAptxAdaptiveWireOta(caps.data(), true, r22);
    auto advertisement = expected;
    advertisement[9] = rates;
    advertisement[19] = uint8_t(features);
    assert(wire == advertisement && load<uint32_t>(wire.data() + 19) == features);
    std::array<uint8_t, 1 + avdtAdaptiveWireSize> tx{7};
    std::copy_n(caps.begin(), 1 + caps[0], tx.begin() + 1);
    auto end = tx.data() + 2 + caps[0];
    assert(expandAptxAdaptiveAvdtTlv(tx.data(), &end, tx.size(), r22));
    assert(end == tx.data() + tx.size() && std::equal(wire.begin(), wire.end(), tx.begin() + 1));
    assert(adaptiveDiagSnapshot().txRawBytes == wire);
  };
  // 相手から能力を受信する前の広告も、送信時点の QHS と R2.2 の状態に合わせる。
  checkAdvertisement(false, true, 0xb0, 0x0f000007);
  const auto only44100 = buildAptxAdaptiveOta({0x40, 0x2e});
  const auto singleRate = buildAptxAdaptiveWireOta(only44100.data(), true, true);
  assert(singleRate[9] == 0x40 && load<uint32_t>(singleRate.data() + 19) == 0x0f000007);
  const auto config44100 = buildAptxAdaptiveOta({0x40, 0x08});
  const auto request = buildAptxAdaptiveWireOta(config44100.data(), false, true);
  assert(request[9] == 0x40 && load<uint32_t>(request.data() + 19) == 0x0f000017);
  checkAdvertisement(true, true, 0xf0, 0x0f000017);
  checkAdvertisement(true, false, 0xb0, 0x0f000003);
  auto selected = buildAptxAdaptiveOta({0xa3, 0xc2, {5, 0, 7, 8, 9, 10}});
  expected[19] = 3;
  expected[9] = 0xa0;
  expected[10] = 2;
  expected[11] = 5;
  for (int i = 13; i <= 16; ++i) expected[i] = i - 6;
  assert(buildAptxAdaptiveWireOta(selected.data(), false, false) == expected);

  std::array<uint8_t, 48> rx{1, 0, 7};
  auto peer = rx.data() + 3;
  std::memcpy(peer, expected.data(), expected.size());
  peer[19] = 0xa5;
  peer[20] = 0x12;
  peer[21] = 0x34;
  peer[22] = 0x56;
  rx[46] = 8;
  assert(captureAptxAdaptivePeerTlv(rx.data(), rx.size(), 12));
  auto diag = adaptiveDiagSnapshot();
  assert(diag.peerRawSigId == 12 && diag.peerRawLen == 43 && diag.peerRawLosc == 42);
  assert(!std::memcmp(diag.peerRawBytes.data(), peer, 43));
  assert(load<uint32_t>(buildAptxAdaptiveWireOta(selected.data(), false, true).data() + 19) == 0x563412a5);
  assert(load<uint32_t>(buildAptxAdaptiveWireOta(selected.data(), false, false).data() + 19) == 0x563412a1);
  assert(load<uint32_t>(buildAptxAdaptiveWireOta(selected.data(), true, true).data() + 19) == 0x0f000017);
  diag = adaptiveDiagSnapshot();
  assert(diag.peerHasExt && diag.peerCapExtVer == 1 && diag.peerSupFeatures == 0x563412a5);
  assert(diag.negotiatedFeatures == 0x563412a1);
  std::array<uint8_t, 96> config{}, hal{};
  config[0x20] = 5;
  config[0x28] = 1;
  assert(buildAptxAdaptiveHalConfig(config.data(), hal.data(), allocate));
  auto data = load<uint8_t *>(hal.data() + 0x40);
  assert(data[0] == 1 && load<uint32_t>(data + 1) == 0x563412a1);
  ::operator delete(data);
  // 短い設定通知では能力を維持し、能力の再取得時は古い交渉結果を消す。
  peer[0] = 10;
  assert(captureAptxAdaptivePeerTlv(rx.data(), 14, 3));
  assert(buildAptxAdaptiveWireOta(selected.data(), false, true)[19] == 0xa5);
  assert(captureAptxAdaptivePeerTlv(rx.data(), 14, 2));
  assert(!adaptiveDiagSnapshot().peerHasExt && !adaptiveDiagSnapshot().negotiatedFeatures);
  assert(buildAptxAdaptiveWireOta(selected.data(), false, false) == expected);
  peer[0] = 22;
  peer[19] = peer[20] = peer[21] = 0;
  peer[22] = 0x0f;
  assert(captureAptxAdaptivePeerTlv(rx.data(), 26, 2));
  assert(load<uint32_t>(buildAptxAdaptiveWireOta(selected.data(), false, false).data() + 19) == 0x0f000000);
  peer[0] = 21;
  assert(captureAptxAdaptivePeerTlv(rx.data(), 25, 12));
  assert(buildAptxAdaptiveWireOta(selected.data(), false, false) == expected);
  peer[0] = 18;
  peer[18] = 0;
  assert(captureAptxAdaptivePeerTlv(rx.data(), 22, 3));
  auto r1 = expected;
  std::fill(r1.begin() + 18, r1.end(), 0);
  r1[19] = 0xaa;
  assert(buildAptxAdaptiveWireOta(selected.data(), false, true) == r1);
  assert(buildAptxAdaptiveWireOta(selected.data(), true, false) == expected);
  peer[0] = 42;
  peer[18] = 1;
  for (size_t len = 0; len < 46; ++len) assert(!captureAptxAdaptivePeerTlv(rx.data(), len, 2));
  assert(!captureAptxAdaptivePeerTlv(rx.data(), 47, 2));
  assert(!captureAptxAdaptivePeerTlv(nullptr, 50, 2));
  peer[3] ^= 1;
  assert(!captureAptxAdaptivePeerTlv(rx.data(), rx.size(), 2));
  assert(adaptiveDiagSnapshot().peerRawLosc == 18);

  // 送信側では短い IE と純正が 20 バイトで切った IE を同じ長さに展開する。
  for (int losc : {18, 19, 42, 255}) {
    std::array<uint8_t, 51> tx{1, 0, 7};
    const size_t compact = losc == 18 ? 19 : 20;
    std::memcpy(tx.data() + 3, selected.data(), compact);
    tx[3] = losc;
    const uint8_t tail[]{4, 2, 0x18, 0};
    std::memcpy(tx.data() + 3 + compact, tail, sizeof(tail));
    tx[50] = 0xcd;
    const auto original = tx;
    auto end = tx.data() + 3 + compact + sizeof(tail);
    const auto oldEnd = end;
    assert(!expandAptxAdaptiveAvdtTlv(tx.data(), &end, 49, true));
    assert(std::string_view(adaptiveDiagSnapshot().bldReason) == "overflow");
    assert(tx == original && end == oldEnd);
    assert(expandAptxAdaptiveAvdtTlv(tx.data(), &end, 50, true));
    assert(end == tx.data() + 50 && *end == 0xcd && tx[0] == 1 && !tx[1] && tx[2] == 7);
    assert(!std::memcmp(tx.data() + 3, r1.data(), 43) && !std::memcmp(end - 4, tail, sizeof(tail)));
    diag = adaptiveDiagSnapshot();
    assert(diag.txRawLen == 43 && diag.txRawBytes == r1);
  }
  for (auto caps : {AdaptiveOta{0xb0, 2}, AdaptiveOta{0xa0, 0x22}}) {
    std::array<uint8_t, 44> tx{7};
    std::memcpy(tx.data() + 1, buildAptxAdaptiveOta(caps).data(), 19);
    auto end = tx.data() + 20;
    assert(expandAptxAdaptiveAvdtTlv(tx.data(), &end, 44, true));
    // 相手が旧拡張を使う場合、QHS が有効でも広告は R2.1 に制限する。
    assert(tx[19] == 1 && tx[20] == 0x03 && tx[29] == 0xaa);
  }
  setAptxAdaptiveQhsActive(false);
  std::array<uint8_t, 64> malformed{7};
  std::memcpy(malformed.data() + 1, selected.data(), 19);
  malformed[20] = 4;
  malformed[21] = 3;
  for (size_t size : {0, 1, 8, 19, 21, 23}) {
    auto end = malformed.data() + size;
    const auto original = malformed;
    assert(!expandAptxAdaptiveAvdtTlv(malformed.data(), &end, malformed.size(), true));
    assert(original == malformed && end == malformed.data() + size);
  }
  malformed[4] = 0;
  auto end = malformed.data() + 20;
  const auto beforeNonAdaptive = adaptiveDiagSnapshot();
  assert(!captureAptxAdaptivePeerTlv(malformed.data(), 20, 2));
  assert(!expandAptxAdaptiveAvdtTlv(malformed.data(), &end, 64, true));
  assert(std::string_view(adaptiveDiagSnapshot().bldReason) == "bad_tlv");
  assert(!expandAptxAdaptiveAvdtTlv(malformed.data(), &end, 1, true));
  assert(std::string_view(adaptiveDiagSnapshot().bldReason) == "too_large");
  assert(!expandAptxAdaptiveAvdtTlv(malformed.data(), nullptr, 64, true));
  assert(std::string_view(adaptiveDiagSnapshot().bldReason) == "bad_args");
  assert(adaptiveDiagSnapshot().bldFail == beforeNonAdaptive.bldFail + 3);
  const auto afterNonAdaptive = adaptiveDiagSnapshot();
  assert(afterNonAdaptive.prsHits == beforeNonAdaptive.prsHits &&
         afterNonAdaptive.bldHits == beforeNonAdaptive.bldHits);
  std::array<uint8_t, 257> oversized{7, 255};
  std::memcpy(oversized.data() + 2, selected.data() + 1, 18);
  assert(captureAptxAdaptivePeerTlv(oversized.data(), oversized.size(), 2));
  assert(adaptiveDiagSnapshot().peerRawLen == 43 && adaptiveDiagSnapshot().peerRawLosc == 255 &&
         adaptiveDiagSnapshot().prsHits == beforeNonAdaptive.prsHits + 1);
}

// 拡張のない能力応答で前のテストの交渉状態を破棄する。
void resetPeer() {
  std::array<uint8_t, 12> tlv{7, 10, 0, 0xff, 0xd7, 0, 0, 0, 0xad, 0, 0x10, 2};
  assert(captureAptxAdaptivePeerTlv(tlv.data(), tlv.size(), 2));
  assert(!adaptiveDiagSnapshot().compatLevel && !adaptiveDiagSnapshot().peerHasExt);
}

void checkAvdtClassification() {
  using Kind = AdaptiveAvdtRejKind;
  for (auto sig : {0, 2, 7, 8, 9, 12}) {
    assert(classifyAptxAdaptiveAvdtRej(0xc1, 7, sig, 1) == Kind::Ignore);
    assert(classifyAptxAdaptiveAvdtRej(0x81, 1, sig, 0) == Kind::Ignore);
  }
  for (auto sig : {3, 5, 6}) {
    assert(classifyAptxAdaptiveAvdtRej(0x0f, 1, sig, 1) == Kind::Ignore);
    for (auto err : {0x12, 0x13, 0x14, 0x31})
      for (auto param : {0, 1, 7})
        assert(classifyAptxAdaptiveAvdtRej(err, param, sig, 0) == Kind::Transient);
    for (auto err : {0x10, 0x11, 0x18, 0x1a, 0x29, 0x81, 0xc0, 0xcf}) {
      assert(classifyAptxAdaptiveAvdtRej(err, 1, sig, 1) == Kind::Transient);
      for (auto param : {0, 7})
        assert(classifyAptxAdaptiveAvdtRej(err, param, sig, 0) ==
               (sig == 6 ? Kind::Transient : Kind::CodecConfig));
    }
    for (int err = 0xc1; err <= 0xce; ++err)
      assert(classifyAptxAdaptiveAvdtRej(err, 1, sig, 1) == (sig == 6 ? Kind::Transient : Kind::CodecConfig));
  }
}

void checkPeerSepAbort() {
  for (bool adaptive : {false, true}) {
    assert(!shouldAbortPeerSepOnAvdtRej(0x0f, 6, adaptive, 100));
    assert(shouldAbortPeerSepOnAvdtRej(0x10, 6, adaptive, 100));
    assert(shouldAbortPeerSepOnAvdtRej(0x31, 6, adaptive, 100));
    assert(shouldAbortPeerSepOnAvdtRej(0x31, 6, adaptive, 101));
    for (auto sig : {3, 7, 9}) {
      assert(!shouldAbortPeerSepOnAvdtRej(0x13, sig, adaptive, 101));
      assert(!shouldAbortPeerSepOnAvdtRej(0x13, sig, adaptive, 2202));
      assert(!shouldAbortPeerSepOnAvdtRej(0x81, sig, adaptive, 2203));
    }
  }
}

void checkTransientRetry() {
  for (auto sig : {3, 5}) {
    for (auto err : {0x12, 0x13, 0x14, 0x31, 0x18, 0x81}) {
      resetAptxAdaptiveNegotiation();
      assert(!noteAptxAdaptiveAvdtResult(true, err, 1, sig, 4, 100));
      assert(consumeAptxAdaptiveTransientRetry(100));
      assert(!consumeAptxAdaptiveTransientRetry(100));
    }
  }
  resetAptxAdaptiveNegotiation();
  const auto initial = adaptiveDiagSnapshot();
  const auto reject = [](uint64_t now) { return noteAptxAdaptiveAvdtResult(true, 0x81, 1, 3, 4, now); };
  assert(noteAptxAdaptiveAvdtResult(true, 0x31, 0, 7, 1, 100) == 0);
  assert(!consumeAptxAdaptiveTransientRetry(100));
  assert(reject(200) == 0);
  assert(!consumeAptxAdaptiveTransientRetry(199));
  assert(!consumeAptxAdaptiveTransientRetry(200));
  assert(reject(300) == 0);
  assert(!consumeAptxAdaptiveTransientRetry(801));
  assert(reject(900) == 0);
  assert(!noteAptxAdaptiveAvdtResult(false, 0, 0));
  assert(!consumeAptxAdaptiveTransientRetry(901));
  assert(reject(1000) == 0);
  assert(noteAptxAdaptiveAvdtResult(true, 0x07, 0, 3, 1, 1001) == 0);
  assert(consumeAptxAdaptiveTransientRetry(1500));
  assert(!consumeAptxAdaptiveTransientRetry(1500));
  assert(std::strstr(nativeEvents.read().data(), "AD_REJ_RETRY count=1 err=81/01 sig=3"));
  // OPEN 拒否では、直前の SETCONFIG 拒否で残った予約も破棄する。
  assert(!noteAptxAdaptiveAvdtResult(true, 0x13, 1, 3, 2, 1600));
  assert(!noteAptxAdaptiveAvdtResult(true, 0x31, 0, 6, 1, 1600));
  assert(!consumeAptxAdaptiveTransientRetry(1600));
  // 構成成功を挟んでも一時拒否の再試行には上限がある。
  for (uint64_t now : {2500, 3500, 4500}) {
    assert(!noteAptxAdaptiveAvdtResult(false, 0, 0));
    assert(!noteAptxAdaptiveAvdtResult(true, 0x13, 1, 3, 2, now));
    assert(consumeAptxAdaptiveTransientRetry(now) == (now != 4500));
  }
  for (auto err : {0x12, 0x13, 0x14, 0x31, 0x18, 0x81}) {
    const int sig = err == 0x81 ? 6 : 3;
    assert(!noteAptxAdaptiveAvdtResult(true, err, 1, sig, 4, 5000));
    assert(!consumeAptxAdaptiveTransientRetry(5000));
  }
  assert(adaptiveDiagSnapshot().llEpoch == initial.llEpoch);
  assert(adaptiveDiagSnapshot().transientRetryHits == initial.transientRetryHits + 3);
  // 最後の許可からちょうど 2 秒では構成時の 0x81 だけが互換設定へ進む。
  assert(reject(5500) == 1);
  assert(!consumeAptxAdaptiveTransientRetry(5501));
  assert(noteAptxAdaptiveAvdtResult(true, 0x31, 0, 6, 1, 5501) == 1);
  assert(!consumeAptxAdaptiveTransientRetry(5501));
  assert(adaptiveDiagSnapshot().llEpoch == initial.llEpoch + 1);
  assert(reject(5501) == 1);
  assert(consumeAptxAdaptiveTransientRetry(5501));
  assert(adaptiveDiagSnapshot().transientRetryHits == initial.transientRetryHits + 4);
  assert(reject(5502) == 1);
  assert(noteAptxAdaptiveAvdtResult(true, 0xc1, 1, 5, 1, 5503) == 2);
  assert(!consumeAptxAdaptiveTransientRetry(5503));
  assert(reject(5504) == 2);
  resetAptxAdaptiveNegotiation();
  assert(!consumeAptxAdaptiveTransientRetry(5505));
  for (uint64_t now : {5506, 5507, 5508}) {
    assert(!reject(now));
    assert(consumeAptxAdaptiveTransientRetry(now));
  }
  assert(noteAptxAdaptiveAvdtResult(true, 0x81, 1, 5, 1, 5509) == 1);
  assert(!consumeAptxAdaptiveTransientRetry(5509));
  assert(adaptiveDiagSnapshot().transientRetryHits == initial.transientRetryHits + 7);
  resetAptxAdaptiveNegotiation();
}

void checkReconnect() {
  uint8_t tlv[]{7, 10, 0, 0xff, 0xd7, 0, 0, 0, 0xad, 0, 0xf0, 2};
  assert(captureAptxAdaptivePeerTlv(tlv, sizeof(tlv), 2, 100));
  assert(noteAptxAdaptiveAvdtResult(true, 7, 0, 0, 0, 200) == 0);
  assert(noteAptxAdaptiveAvdtResult(true, 7, 0, 3, 1, 300) == 0);
  assert(noteAptxAdaptiveAvdtResult(true, 0xc2, 7, 0, 0, 400) == 0);
  assert(noteAptxAdaptiveAvdtResult(true, 0xc2, 7, 3, 1, 500) == 1);
  assert(noteAptxAdaptiveAvdtResult(true, 7, 0, 0, 0, 600) == 1);
  assert(noteAptxAdaptiveAvdtResult(true, 0x81, 1, 3, 4, 700) == 1);
  assert(noteAptxAdaptiveAvdtResult(true, 0x81, 7, 3, 4, 1000) == 2);
  assert(noteAptxAdaptiveAvdtResult(true, 0x81, 1, 3, 4, 1200) == 2);
  assert(noteAptxAdaptiveAvdtResult(true, 7, 0, 0, 0, 1500) == 2);
  tlv[10] = 0x10;
  assert(captureAptxAdaptivePeerTlv(tlv, sizeof(tlv), 3, 2000));
  tlv[10] = 0xf0;
  assert(captureAptxAdaptivePeerTlv(tlv, sizeof(tlv), 12, 15999));
  assert(adaptiveDiagSnapshot().compatLevel == 2);
  assert(captureAptxAdaptivePeerTlv(tlv, sizeof(tlv), 2, 16000));
  assert(!adaptiveDiagSnapshot().compatLevel);
  assert(std::strstr(nativeEvents.read().data(), "AD_COMPAT reset=reconnect prev=2"));
  assert(noteAptxAdaptiveAvdtResult(true, 0xc2, 7, 3, 1) == 1);
  resetAptxAdaptiveNegotiation();
  assert(!adaptiveDiagSnapshot().compatLevel);
  const auto events = nativeEvents.read();
  assert(std::strstr(events.data(), "AD_COMPAT reset=reset prev=1"));
  resetAptxAdaptiveNegotiation("disabled");
  assert(events == nativeEvents.read());
}

void checkCapabilities() {
  uint8_t sbc[]{7, 6, 0, 0, 0x21, 0x15, 2, 53};
  assert(!isCapabilityTlv(sbc, sizeof(sbc)));
  sbc[4] = 0x31;
  assert(isCapabilityTlv(sbc, sizeof(sbc)));
  sbc[4] = 0x21;
  sbc[5] = 0x1d;
  assert(isCapabilityTlv(sbc, sizeof(sbc)));
  uint8_t aac[]{7, 8, 0, 2, 0x80, 1, 4, 0, 0, 0};
  assert(!isCapabilityTlv(aac, sizeof(aac)));
  aac[6] = 0x84;
  assert(isCapabilityTlv(aac, sizeof(aac)));
  uint8_t vendor[]{7, 10, 0, 0xff, 0x4f, 0, 0, 0, 1, 0, 0x12, 0};
  assert(!isCapabilityTlv(vendor, sizeof(vendor)));
  vendor[10] = 0x32;
  assert(isCapabilityTlv(vendor, sizeof(vendor)));
  vendor[4] = 0xd7;
  vendor[8] = 0x24;
  assert(isCapabilityTlv(vendor, sizeof(vendor)));
  vendor[10] = 0x12;
  assert(!isCapabilityTlv(vendor, sizeof(vendor)));
  vendor[4] = 0x2d;
  vendor[5] = 1;
  vendor[8] = 0xaa;
  vendor[10] = 0x10;
  vendor[11] = 1;
  assert(!isCapabilityTlv(vendor, sizeof(vendor)));
  vendor[11] = 3;
  assert(isCapabilityTlv(vendor, sizeof(vendor)));
  uint8_t ad[]{7, 10, 0, 0xff, 0xd7, 0, 0, 0, 0xad, 0, 0xa0, 2};
  assert(!isAptxAdaptiveCapabilityInfo(ad + 1) && !isCapabilityTlv(ad, sizeof(ad)));
  ad[10] |= 0x10;
  assert(isAptxAdaptiveCapabilityInfo(ad + 1) && isCapabilityTlv(ad, sizeof(ad)));
  for (size_t len = 0; len < sizeof(ad); ++len) assert(!isCapabilityTlv(ad, len));
}

void checkCompatibility(uint8_t *obj) {
  const auto table = load<const uintptr_t *>(obj);
  const auto set = reinterpret_cast<uint8_t (*)(void *, const uint8_t *, bool, uint8_t *)>(table[5]);
  auto info = aptxAdaptiveSourceCaps();
  std::array<uint8_t, 44> tlv{7};
  const auto caps = buildAptxAdaptiveWireOta(info.data(), true, true);
  std::copy(caps.begin(), caps.end(), tlv.begin() + 1);
  tlv[10] = 0xf0;
  const auto peer = reinterpret_cast<bool (*)(void *, const uint8_t *)>(table[verified.setPeerSlot]);
  auto capture = [&](uint8_t sig) { assert(captureAptxAdaptivePeerTlv(tlv.data(), tlv.size(), sig)); };
  auto select = [&](uint8_t request, uint8_t rate, uint8_t mode) {
    obj[verified.userOff + 8] = request;
    AdaptiveInfo result{};
    assert(set(obj, info.data(), true, result.data()) == 0);
    assert(result[9] == rate && result[10] == mode);
    return buildAptxAdaptiveWireOta(result.data(), false, true);
  };
  auto checkHalExtension = [](uint8_t version, uint32_t features, int rate = 1, int channel = 0) {
    std::array<uint8_t, 96> config{}, hal{};
    config[0x20] = 5;
    config[0x28] = rate;
    constexpr uint16_t peerMtu = 879;
    std::memcpy(config.data(), &peerMtu, sizeof(peerMtu));
    assert(buildAptxAdaptiveHalConfig(config.data(), hal.data(), allocate));
    auto data = load<uint8_t *>(hal.data() + 0x40);
    assert(load<int>(hal.data() + 8) == peerMtu);
    std::array<uint8_t, 11> expected{};
    if (version) {
      expected = {version, uint8_t(features), uint8_t(features >> 8), uint8_t(features >> 16),
                  uint8_t(features >> 24), 2, 3, 3, 3, 0x00, 0xaa};
    }
    assert(!std::memcmp(data, expected.data(), expected.size()));
    assert(load<int>(hal.data() + 0x1c) == channel);
    const auto diag = adaptiveDiagSnapshot();
    assert(diag.halChannelMode == channel && diag.halFeatures == features && diag.halCapExtVer == version);
    ::operator delete(data);
  };
  // 自動選択だけを変更し、明示されたレート、低遅延、互換モードは優先する。
  tlv[19] = 1;
  tlv[20] = 0x97;
  capture(12);
  assert(!adaptiveDiagSnapshot().qhsActive);
  select(0, 0x10, 0x08);
  info[9] = 0x60;
  select(0, 0x20, 0x08);
  setAptxAdaptiveQhsActive(true);
  assert(adaptiveDiagSnapshot().qhsActive);
  select(0, 0x40, 0x08);
  info[9] = 0xf0;
  assert(select(0, 0x40, 0x08)[19] == 0x97);
  select(2, 0x10, 0x08);
  select(8, 0x20, 0x08);
  select(1, 0x40, 0x08);
  info[9] = 0x30;
  select(0, 0x10, 0x08);
  info[9] = 0xf0;
  setAptxAdaptiveLowLatency(true);
  select(0, 0x10, 0x08);
  assert(triggerAptxAdaptiveLlFallback("vsc_start", 1));
  select(0, 0x40, 0x08);
  setAptxAdaptiveLowLatency(false);
  assert(noteAptxAdaptiveAvdtResult(true, 0xc1, 7, 3) == 1);
  select(0, 0x10, 0x08);
  resetPeer();
  select(0, 0x10, 0x08);
  for (uint8_t features : {0x87, 0x17}) {
    tlv[20] = features;
    capture(12);
    select(0, 0x10, 0x08);
  }
  setAptxAdaptiveQhsActive(false);
  tlv[20] = 0x17;
  capture(12);
  assert(!adaptiveDiagSnapshot().peerR22Cap);
  checkHalExtension(1, 0x0f000003, 8);
  assert(peer(obj, info.data()) && load<int>(obj + verified.selectableOff + 8) == 10);
  auto wire = select(1, 0x10, 0x08);
  assert(load<uint32_t>(wire.data() + 19) == 0x0f000003);
  assert(!(load<int>(obj + verified.selectableOff + 8) & 1));
  info[9] = 0x40;
  select(1, 0x40, 0x08);
  checkHalExtension(1, 0x0f000003);
  info[9] = 0xf0;
  tlv[20] = 0x87;
  tlv[19] = 2;
  capture(2);
  assert(!adaptiveDiagSnapshot().peerR22Cap);
  tlv[19] = 1;
  capture(2);
  assert(adaptiveDiagSnapshot().peerR22Cap);
  // Cleer ARC 3 の能力で、構成要求の前後とレート切替時に同じ拡張を使う。
  info[10] = tlv[11] = 0x0a;
  capture(12);
  assert(!adaptiveDiagSnapshot().negotiatedFeatures);
  // チャネル切断中の競合では、R2.2 の拡張も 44.1 / 96 kHz の選択肢も維持する。
  assert(!noteAptxAdaptiveAvdtResult(true, 0x31, 0, 6, 1));
  assert(!consumeAptxAdaptiveTransientRetry());
  assert(!noteAptxAdaptiveAvdtResult(true, 0x81, 1, 3, 1));
  assert(consumeAptxAdaptiveTransientRetry());
  assert(peer(obj, info.data()) && load<int>(obj + verified.selectableOff + 8) == 11);
  checkHalExtension(1, 0x0f000087, 2);
  checkHalExtension(1, 0x0f000097);
  assert(select(2, 0x10, 0x08)[19] == 0x87);
  checkHalExtension(1, 0x0f000087, 2);
  assert(std::strstr(nativeEvents.read().data(), "AD_HAL_CFG hz=48000 ch=0 mtu=879 tag=0 ver=1 features=0f000087"));
  assert(select(8, 0x20, 0x08)[19] == 0x87);
  checkHalExtension(1, 0x0f000087, 8);
  info[10] = 0x02;
  select(2, 0x10, 0x02);
  checkHalExtension(1, 0x0f000087, 2, 0);
  info[10] = 0x04;
  select(2, 0x10, 0x04);
  checkHalExtension(1, 0x0f000087, 2, 2);
  info[10] = 0x22;
  select(2, 0x10, 0x20);
  checkHalExtension(1, 0x0f000087, 2);
  info[10] = 0x2e;
  assert(select(1, 0x40, 0x08)[19] == 0x97);
  checkHalExtension(1, 0x0f000097);
  checkHalExtension(1, 0x0f000087, 8);
  capture(12);
  const auto repeated = adaptiveDiagSnapshot();
  assert(repeated.negotiatedFeatures == 0x0f000097 && repeated.negotiatedRateHz == 44100 &&
         repeated.negotiatedMode == 8);
  tlv[20] ^= 1;
  assert(captureAptxAdaptivePeerTlv(tlv.data(), tlv.size(), 3, 100));
  const auto changed = adaptiveDiagSnapshot();
  assert(changed.negotiatedFeatures == 0x0f000086 && changed.negotiatedRateHz == 44100 && changed.negotiatedMode == 8);
  assert(captureAptxAdaptivePeerTlv(tlv.data(), tlv.size(), 12, 5101));
  assert(!adaptiveDiagSnapshot().negotiatedRateHz && !adaptiveDiagSnapshot().negotiatedMode);
  tlv[20] ^= 1;
  capture(12);
  assert(noteAptxAdaptiveAvdtResult(true, 0xc1, 7, 3, 1) == 1);
  capture(12);
  assert(adaptiveDiagSnapshot().compatLevel == 1);
  // R2.1 の送信機能と受信側固有の上位ビットを合成する。
  assert(select(0, 0x10, 0x08)[19] == 0x83);
  assert(select(8, 0x20, 0x08)[19] == 0x83);
  assert(select(1, 0x10, 0x08)[19] == 0x83);
  assert(noteAptxAdaptiveAvdtResult(false, 0, 0) == 1);
  assert(noteAptxAdaptiveAvdtResult(true, 0xc1, 7, 3, 1) == 2);
  assert(noteAptxAdaptiveAvdtResult(true, 0xc1, 7, 3, 1) == 2);
  assert(peer(obj, info.data()) && load<int>(obj + verified.selectableOff + 8) == 2);
  wire = select(0, 0x10, 0x08);
  assert(!wire[18] && wire[19] == 0xaa && !adaptiveDiagSnapshot().negotiatedFeatures);
  wire = select(8, 0x10, 0x08);
  assert(!wire[18] && wire[19] == 0xaa);
  info[9] = 0x40;
  select(0, 0x40, 0x08);
  checkHalExtension(0, 0);
  checkHalExtension(0, 0, 2);
  checkHalExtension(0, 0, 8);
  info[9] = 0xf0;
  auto limitedCaps = caps;
  limitedCaps[19] = 0x03;
  assert(buildAptxAdaptiveWireOta(info.data(), true, true) == limitedCaps);
  tlv[19] = 0;
  capture(2);
  assert(!adaptiveDiagSnapshot().compatLevel);
  checkHalExtension(0, 0, 2);
  tlv[19] = 1;
  tlv[20] = 0x07;
  capture(2);
  assert(!adaptiveDiagSnapshot().compatLevel);
  assert(noteAptxAdaptiveAvdtResult(true, 0xc1, 7, 3, 1) == 1);
  wire = select(0, 0x10, 0x08);
  assert(load<uint32_t>(wire.data() + 19) == 0x0f000003);
  resetAptxAdaptiveNegotiation("disconnected");
  const auto cleared = adaptiveDiagSnapshot();
  assert(!cleared.compatLevel && !cleared.negotiatedRateHz && !cleared.negotiatedFeatures && !cleared.negotiatedMode);
  resetPeer();
}

void checkNegotiation(uint8_t *obj, const uintptr_t *original, uint8_t success, uint8_t error) {
  const auto baseline = adaptiveDiagSnapshot();
  auto table = load<const uintptr_t *>(obj);
  for (int i : {-2, -1, 0, 1, 2, 3, 4, 6, 7}) assert(table[i] == original[i]);
  auto set = reinterpret_cast<uint8_t (*)(void *, const uint8_t *, bool, uint8_t *)>(table[5]);
  auto peer = reinterpret_cast<bool (*)(void *, const uint8_t *)>(table[8]);
  assert(reinterpret_cast<bool (*)(void *)>(table[9])(obj));
  // dumpsys と同じ 2 引数で呼び出し、コーデックの状態が変化しないことを確認する。
  auto dump = reinterpret_cast<void (*)(void *, int)>(table[10]);
  auto before = load<std::array<uint8_t, adaptiveCodecSize>>(obj);
  dump(obj, -1);
  assert(!std::memcmp(obj, before.data(), before.size()));
  assert(!peer(obj, nullptr) && adaptiveEncoder());
  auto checkDepth = [&] {
    for (auto offset : {verified.currentOff, verified.capabilityOff, verified.selectableOff})
      assert(load<int>(obj + offset + 12) == 2);
  };
  for (auto offset : {8, 12, 16}) assert(!load<int>(obj + verified.selectableOff + offset));
  auto info = buildAptxAdaptiveOta({0x70, 0x0e, {0x53, 0x53, 0xfa, 0x7d, 0x64, 0x7d}});
  info[0] = 41;
  assert(peer(obj, info.data()) && load<int>(obj + verified.selectableOff + 8) == 11);
  assert(load<int>(obj + verified.selectableOff + 16) == 2);
  checkDepth();
  assert(load<AdaptiveInfo>(obj + 0x1b4) == info);
  AdaptiveInfo result{};
  assert(set(obj, nullptr, true, result.data()) == error);
  assert(set(obj, info.data(), true, nullptr) == error);
  assert(set(obj, info.data(), true, result.data()) == success);
  const auto diag = adaptiveDiagSnapshot();
  assert(std::string_view(diag.peerFailure.reason) == "null" && std::string_view(diag.configFailure.reason) == "null");
  assert(diag.setPeerOk == baseline.setPeerOk + 1 && diag.setPeerFail == baseline.setPeerFail + 1);
  assert(diag.setConfigOk == baseline.setConfigOk + 1 && diag.setConfigFail == baseline.setConfigFail + 2);
  assert(result[0] == 18 && result[9] == 0x10 && result[10] == 8);
  assert(adaptiveSampleRate(result.data()) == 48000);
  assert(load<AdaptiveInfo>(obj + 0x1a0) == result && load<AdaptiveInfo>(obj + 0x1b4) == info);
  assert(load<int>(obj + 0x60) == 5 && load<int>(obj + 0x64) == 4201);
  assert(load<int>(obj + 0x68) == 2 && load<int>(obj + 0x70) == 2);
  checkDepth();
  auto select = [&](uint8_t rates, uint8_t requested, uint8_t mask, int flag, int hz) {
    info[9] = rates;
    obj[verified.userOff + 8] = requested;
    for (int depth : {0, 1, 2, 3, 4}) {
      obj[verified.userOff + 12] = depth;
      assert(set(obj, info.data(), true, result.data()) == success);
      assert(result[9] == mask && adaptiveSampleRate(result.data()) == hz);
      assert(load<int>(obj + verified.currentOff + 8) == flag);
      checkDepth();
    }
  };
  info[10] = 0x2e;
  select(0xf0, 8, 0x20, 8, 96000);
  select(0xa0, 0, 0x20, 8, 96000);
  assert(result[10] == 0x08);
  assert(adaptiveDiagSnapshot().negotiatedRateHz == 96000 && adaptiveDiagSnapshot().negotiatedMode == 0x08);
  select(0x80, 0, 0x80, 8, 96000);
  select(0xf0, 0, 0x10, 2, 48000);
  info[10] = 0x0e;
  select(0x70, 0, 0x10, 2, 48000);
  select(0x60, 0, 0x20, 8, 96000);
  select(0x40, 0, 0x40, 1, 44100);
  select(0x30, 1, 0x10, 2, 48000);
  select(0x70, 1, 0x40, 1, 44100);
  select(0x70, 8, 0x20, 8, 96000);
  select(0x70, 2, 0x10, 2, 48000);
  obj[verified.userOff + 12] = 0;
  obj[0x128] = 8;
  info[10] = 12;
  assert(set(obj, info.data(), false, result.data()) == success);
  assert(result[9] == 0x20 && result[10] == 8 && load<int>(obj + 0x68) == 8);
  assert(load<AdaptiveInfo>(obj + 0x1c8) == info && adaptiveSampleRate(result.data()) == 96000);
  checkDepth();
  obj[0x128] = 2;
  info[9] = 0x60;
  info[10] = 4;
  assert(set(obj, info.data(), false, result.data()) == success && result[9] == 0x20 && result[10] == 4);
  info[9] = 0x40;
  assert(set(obj, info.data(), false, result.data()) == success && result[9] == 0x40);
  info[10] = 1;
  assert(set(obj, info.data(), false, result.data()) == error);
  assert(std::string_view(adaptiveDiagSnapshot().configFailure.reason) == "no_stereo");
  assert(adaptiveDiagSnapshot().configFailure.modes == 1 && adaptiveDiagSnapshot().configFailure.rates == 0x40);
  info[10] = 2;
  info[9] = 0;
  assert(!peer(obj, info.data()) && set(obj, info.data(), true, result.data()) == error);
  assert(std::string_view(adaptiveDiagSnapshot().peerFailure.reason) == "no_rate");
  assert(std::string_view(adaptiveDiagSnapshot().configFailure.reason) == "no_rate");
  uint8_t shortInfo[]{0};
  assert(!peer(obj, shortInfo) && set(obj, shortInfo, true, result.data()) == error);
  assert(std::string_view(adaptiveDiagSnapshot().peerFailure.reason) == "parse");
  assert(std::string_view(adaptiveDiagSnapshot().configFailure.reason) == "parse");
  checkDepth();
}

void checkLowLatency(uint8_t *obj) {
  resetAptxAdaptiveNegotiation();
  const auto table = load<const uintptr_t *>(obj);
  const auto set = reinterpret_cast<uint8_t (*)(void *, const uint8_t *, bool, uint8_t *)>(table[5]);
  const Ttp peer{11, 12, 13, 14, 15, 16};
  const auto info = buildAptxAdaptiveOta({0xf0, 8, peer});
  auto check = [&](int flag, bool ll, bool ull = false) {
    AdaptiveInfo result{};
    obj[verified.userOff + 8] = flag;
    assert(!set(obj, info.data(), true, result.data()));
    std::array<uint8_t, 96> config{}, hal{};
    config[0x20] = 5;
    config[0x28] = flag;
    assert(buildAptxAdaptiveHalConfig(config.data(), hal.data(), allocate));
    assert(shouldUseAptxAdaptiveLowLatency(load<int>(hal.data() + 0x18)) == ll);
    assert(adaptiveDiagSnapshot().llActive == ll);
    assert(adaptiveDiagSnapshot().ullActive == ull);
    assert(load<int>(hal.data() + 0x24) == (ull ? 0x4000 : ll ? 0x2000 : 0x1000));
    assert(load<Ttp>(hal.data() + 0x28) == (ull ? Ttp{10, 20, 20, 50, 20, 50} : ll ? Ttp{10, 25, 20, 50, 20, 50} : Ttp{20, 50, 20, 50, 20, 50}));
    for (size_t i = 0; i < peer.size(); ++i) assert(hal[0x2e + i] == (peer[i] ^ 0x80));
    ::operator delete(load<uint8_t *>(hal.data() + 0x40));
    uint8_t cmd[57]{1}, out[66]{};
    assert(buildQtiAptxAdaptiveOffloadStart(cmd, sizeof(cmd), out, sizeof(out), true) == sizeof(out));
    assert(out[9] == flag && out[20] == (ull ? 40 : ll ? 50 : 150));
  };
  check(2, false);
  setAptxAdaptiveLowLatency(true);
  check(2, true);
  assert(std::strstr(nativeEvents.read().data(), "mode=2000"));
  check(8, false);
  check(1, false);
  assert(noteAptxAdaptiveAvdtResult(true, 0xc1, 7, 3) == 1);
  check(2, false);
  resetAptxAdaptiveNegotiation();
  check(2, true);
  const auto hits = adaptiveDiagSnapshot().llFallbackHits;
  triggerAptxAdaptiveLlFallback("vsc_mode", 12);
  setAptxAdaptiveLowLatency(true);
  assert(adaptiveDiagSnapshot().llFallback && adaptiveDiagSnapshot().llFallbackHits == hits + 1);
  check(2, false);
  setAptxAdaptiveLowLatency(false);
  setAptxAdaptiveLowLatency(true);
  check(2, true);
  triggerAptxAdaptiveLlFallback("vsc_start", 1);
  check(2, false);
  resetAptxAdaptiveNegotiation();
  check(2, true);
  assert(adaptiveDiagSnapshot().llFallbackHits == hits + 2);
  setAptxAdaptiveUltraLowLatency(true);
  check(2, true, true);
  const auto epoch = adaptiveDiagSnapshot().llEpoch;
  assert(!noteAptxAdaptiveAvdtResult(true, 0x13, 1, 3));
  const auto transient = adaptiveDiagSnapshot();
  assert(transient.llEpoch == epoch && transient.llActive && transient.ullActive);
  assert(noteAptxAdaptiveAvdtResult(true, 0x18, 7, 3) == 1);
  const auto incompatible = adaptiveDiagSnapshot();
  assert(incompatible.llEpoch == epoch + 1 && !incompatible.llActive && !incompatible.ullActive);
  resetAptxAdaptiveNegotiation();
  check(2, true, true);
  check(8, false);
  check(1, false);
  check(2, true, true);
  const auto previous = adaptiveDiagSnapshot();
  assert(triggerAptxAdaptiveLlFallback("hal_start", 1, previous.llEpoch));
  assert(adaptiveDiagSnapshot().ullFallbackHits == previous.ullFallbackHits + 1);
  assert(!triggerAptxAdaptiveLlFallback("vsc_start", 1, previous.llEpoch));
  check(2, true);
  assert(triggerAptxAdaptiveLlFallback("vsc_start", 1, adaptiveDiagSnapshot().llEpoch));
  check(2, false);
  resetAptxAdaptiveNegotiation();
  check(2, true, true);
  setAptxAdaptiveUltraLowLatency(false);
  setAptxAdaptiveLowLatency(false);
}

void checkQtiWire(uint8_t *obj) {
  resetAptxAdaptiveNegotiation();
  const auto table = load<const uintptr_t *>(obj);
  const auto set = reinterpret_cast<uint8_t (*)(void *, const uint8_t *, bool, uint8_t *)>(table[5]);
  uint8_t cmd[57]{1};
  cmd[7] = 1;
  cmd[19] = 0x34;
  cmd[20] = 0x12;
  cmd[21] = 0x78;
  cmd[22] = 0x56;
  cmd[23] = 0xff;
  cmd[24] = 3;
  std::array<uint8_t, 66> out{};
  auto build = [&] { return buildQtiAptxAdaptiveOffloadStart(cmd, 57, out.data(), out.size(), true); };
  assert(!build());
  auto restore = [&](const AdaptiveInfo &compact) {
    return buildQtiAptxAdaptiveOffloadStart(cmd, 57, out.data(), out.size(), true, nullptr, compact.data());
  };
  const auto compact = buildAptxAdaptiveOta({0x20, 8, {6, 7, 8, 9, 10, 11}});
  assert(restore(compact) == 66 && out[9] == 8 && out[31] == 0x20 && out[32] == 8);
  assert(!std::memcmp(out.data() + 33, compact.data() + 11, 6));
  assert(!restore(aptxAdaptiveSourceCaps()) && !restore(buildAptxAdaptiveOta({0, 8})));
  assert(!restore(buildAptxAdaptiveOta({0x10, 0})) && !restore({}));
  assert(!build() && !adaptiveDiagSnapshot().negotiatedMode);
  AdaptiveInfo result{};
  auto info = buildAptxAdaptiveOta({0xd0, 8, {11, 12, 13, 14, 15, 16}});
  obj[verified.userOff + 8] = 2;
  assert(!set(obj, info.data(), true, result.data()));
  assert(load<int>(obj + verified.selectableOff + 8) == 11);
  assert(build() == 66 && out[9] == 2 && out[22] == 42 && out[31] == 0x10 && out[32] == 8);
  assert(restore(compact) == 66 && out[9] == 2 && out[31] == 0x10);
  assert(!std::memcmp(out.data() + 33, info.data() + 11, 6));
  auto wire = buildAptxAdaptiveWireOta(info.data(), true, true);
  wire[9] = 0x41;
  wire[19] = 0x97;
  wire[42] = 0xbc;
  std::array<uint8_t, 44> tlv{7};
  auto capture = [&](uint8_t sig, uint64_t now) {
    std::copy(wire.begin(), wire.end(), tlv.begin() + 1);
    assert(captureAptxAdaptivePeerTlv(tlv.data(), tlv.size(), sig, now));
  };
  capture(3, 1000);
  assert(!set(obj, wire.data(), false, result.data()));
  assert(load<int>(obj + verified.selectableOff + 8) == 11);
  const auto selected = wire;
  wire[9] = 0xd0;
  wire[19] = 0x87;
  wire[42] = 0;
  capture(12, 1328);
  const auto state = adaptiveDiagSnapshot();
  assert(state.negotiatedRateHz == 44100 && state.negotiatedMode == 8 && state.negotiatedFeatures == 0x0f000097);
  std::array<uint8_t, 66> expected{10, 10, 0, 10, 0, 0, 0, 1, 2, 1, 0, 0x34, 0x12, 0x78, 0x56,
                                   11, 4, 1, 0, 0, 150, 0};
  std::copy(selected.begin(), selected.end(), expected.begin() + 22);
  out.fill(0xff);
  assert(build() == 66 && out == expected);
  assert(restore(compact) == 66 && out == expected);
  for (auto rate : {0x10, 0x20, 0x80, 0xa0}) {
    wire[9] = rate;
    capture(5, 1500);
    assert(build() == 66 && out[9] == (rate == 0x10 ? 2 : 8) && out[31] == rate);
  }
  cmd[23] = 0xf3;
  cmd[24] = 0xff;
  assert(build() == 66 && out[15] == 255 && out[16] == 255);
  assert(!buildQtiAptxAdaptiveOffloadStart(nullptr, 57, out.data(), 66, true));
  assert(!buildQtiAptxAdaptiveOffloadStart(cmd, 56, out.data(), 66, true));
  assert(!buildQtiAptxAdaptiveOffloadStart(cmd, 57, nullptr, 66, true));
  assert(!buildQtiAptxAdaptiveOffloadStart(cmd, 57, out.data(), 65, true));
  cmd[0] = 2;
  assert(!build());
  cmd[0] = 1;
  ++cmd[23];
  assert(!build());
  cmd[24] = 0;
  resetAptxAdaptiveNegotiation("disconnected");
  assert(!build());
  uint8_t tx[44]{7};
  std::copy_n(result.begin(), result[0] + 1, tx + 1);
  auto end = tx + 2 + result[0];
  assert(expandAptxAdaptiveAvdtTlv(tx, &end, sizeof(tx), true));
  assert(build() == 66 && !std::memcmp(tx + 1, out.data() + 22, 43));
  resetAptxAdaptiveNegotiation();
}

void checkVtables() {
  uintptr_t raw[13]{uintptr_t(-8), 0x1234};
  auto original = &raw[2];
  for (int i = 0; i < 11; ++i) original[i] = i + 1;
  auto create = [&](bool returnsStatus) {
    return static_cast<uint8_t *>(createAptxAdaptive(4201, allocate,
        reinterpret_cast<uintptr_t>(construct), reinterpret_cast<uintptr_t>(original), returnsStatus, verified));
  };
  // 両方を先に生成し、後から生成した側の ABI がもう一方に影響しないことも確認する。
  assert(!createAptxAdaptive(4201, allocate, reinterpret_cast<uintptr_t>(construct),
                             reinterpret_cast<uintptr_t>(original), true, {}));
  auto status = create(true);
  auto legacy = create(false);
  assert(status && legacy);
  for (auto obj : {status, legacy})
    for (auto offset : {8, 12, 16}) assert(!load<int>(obj + verified.selectableOff + offset));
  checkNegotiation(status, original, 0, 0xc1);
  const uint8_t compact[]{10, 0, 0xff, 0xd7, 0, 0, 0, 0xad, 0, 0x10, 8};
  const uint8_t invalid[]{0};
  assert(!aptxAdaptiveCodecEquals(nullptr, compact) && !aptxAdaptiveCodecEquals(compact, invalid));
  assert(adaptiveSampleRate(nullptr) == -1 && adaptiveSampleRate(invalid) == -1);
  auto table = load<const uintptr_t *>(status);
  auto peer = reinterpret_cast<bool (*)(void *, const uint8_t *)>(table[verified.setPeerSlot]);
  auto set = reinterpret_cast<uint8_t (*)(void *, const uint8_t *, bool, uint8_t *)>(table[verified.setConfigSlot]);
  AdaptiveInfo expected{}, result{};
  std::copy_n(compact, sizeof(compact), expected.begin());
  assert(peer(status, compact) && load<AdaptiveInfo>(status + verified.peerCapsOff) == expected);
  assert(!set(status, compact, false, result.data()));
  assert(load<AdaptiveInfo>(status + verified.peerConfigOff) == expected);
  checkLowLatency(status);
  checkQtiWire(status);
  checkCompatibility(status);
  checkNegotiation(legacy, original, 1, 0);
  ::operator delete(status);
  ::operator delete(legacy);
}

void checkHal(Ttp ttp, int expectedChannel) {
  std::array<uint8_t, 96> config{}, hal{};
  assert(!buildAptxAdaptiveHalConfig(config.data(), hal.data(), allocate));
  config[0x20] = 5;
  assert(std::string_view(adaptiveDiagSnapshot().halCfgReason) == "bad_args");
  hal[0x58] = 3;
  auto before = hal;
  assert(!buildAptxAdaptiveHalConfig(config.data(), hal.data(), allocate) && hal == before);
  assert(std::string_view(adaptiveDiagSnapshot().halCfgReason) == "bad_tag" && adaptiveDiagSnapshot().halTag == 3);
  hal.fill(0);
  assert(!buildAptxAdaptiveHalConfig(config.data(), hal.data(), [](size_t) -> void * { return nullptr; }));
  assert(std::string_view(adaptiveDiagSnapshot().halCfgReason) == "alloc_fail" && adaptiveDiagSnapshot().halCfgFail >= 3);
  constexpr std::array<uint8_t, 11> r22Caps{1, 0x17, 0, 0, 0x0f, 2, 3, 3, 3, 0x00, 0xaa};
  struct Case { int flag, depth, bitrate, hz, expectedBitrate; };
  for (auto [flag, depth, bitrate, hz, expectedBitrate] : {
      Case{0, 0, 0, 48000, 420000},
      Case{1, 0, 0, 44100, 1200000},
      Case{1, 1, 0, 44100, 1200000},
      Case{1, 2, 0, 44100, 1200000},
      Case{1, 3, 999000, 44100, 999000},
      Case{2, 1, 0, 48000, 420000},
      Case{2, 4, 0, 48000, 420000},
      Case{8, 0, 0, 96000, 420000},
      Case{8, 1, 0, 96000, 420000},
      Case{8, 3, 384000, 96000, 384000}}) {
    hal.fill(flag ? 0xff : 0);
    config[0x28] = flag;
    config[0] = flag ? 99 : 0;
    config[0x2c] = depth;
    std::memcpy(config.data() + 8, &bitrate, sizeof(bitrate));
    assert(buildAptxAdaptiveHalConfig(config.data(), hal.data(), allocate));
    auto p = hal.data();
    assert(load<int>(p) == 8 && load<int>(p + 4) == expectedBitrate);
    assert(load<int>(p + 8) == (flag ? 99 : 660) && !p[12]);
    assert(load<int>(p + 0x18) == hz);
    assert(load<int>(p + 0x1c) == expectedChannel && p[0x20] == 24 && load<int>(p + 0x24) == 0x1000);
    assert((load<Ttp>(p + 0x28) == Ttp{20, 50, 20, 50, 20, 50}));
    assert(load<Ttp>(p + 0x2e) == ttp && !load<int>(p + 0x34) && load<int>(p + 0x38) == 255);
    assert(load<int>(p + 0x58) == 4);
    auto data = load<uint8_t *>(p + 0x40);
    assert(load<uint8_t *>(p + 0x48) == data + 11 && load<uint8_t *>(p + 0x50) == data + 11);
    auto expected = r22Caps;
    if (hz != 44100) expected[1] = 0x07;
    assert(!std::memcmp(expected.data(), data, expected.size()));
    ::operator delete(data);
    if (hz == 44100) {
      hal.fill(0);
      assert(buildAptxAdaptiveHalConfig(config.data(), hal.data(), allocate, false));
      data = load<uint8_t *>(p + 0x40);
      assert(data[1] == 0x03);
      ::operator delete(data);
    }
  }
}
}

int main() {
  checkEncoder();
  checkCapabilities();
  checkAvdtClassification();
  checkPeerSepAbort();
  checkTransientRetry();
  checkReconnect();
  checkOta();
  checkSourceCapsAndEquals();
  checkCodecTypeEquals();
  checkWire();
  resetPeer();
  checkHal({197, 228, 228, 228, 228, 228}, 0);
  checkVtables();
  checkHal({0xd3, 0xd3, 0x7a, 0xfd, 0xe4, 0xfd}, 2);
}
