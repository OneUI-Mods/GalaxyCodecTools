#include "AptxAdaptiveCodec.h"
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
    assert(decoded.rates == 0x70 && decoded.modes == 0x3f);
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
  constexpr AdaptiveInfo expected{18, 0, 0xff, 0xd7, 0, 0, 0, 0xad, 0, 0x70, 0x2e,
                                  69, 100, 100, 100, 100, 100, 0, 0, 0};
  assert(aptxAdaptiveSourceCaps() == expected);
  AdaptiveOta decoded;
  assert(parseAptxAdaptiveOta(aptxAdaptiveSourceCaps().data(), decoded));
  assert(decoded.rates == 0x70 && decoded.modes == 0x2e && decoded.ttp == defaultTtp);

  const auto selected = buildAptxAdaptiveOta({0x10, 2});
  auto other = selected;
  other[0] = 41;
  other[11] ^= 1;
  other[19] = 0xff;
  assert(aptxAdaptiveCodecEquals(selected.data(), other.data()));
  for (auto i : {9, 10}) {
    other[i] ^= 0x80; // マスク後の値が同じでも、交渉済みのバイトが異なれば再構成する。
    assert(!aptxAdaptiveCodecEquals(selected.data(), other.data()));
    other[i] ^= 0x80;
  }
}

void checkNegotiation(uint8_t *obj, const uintptr_t *original, uint8_t success, uint8_t error) {
  auto table = load<const uintptr_t *>(obj);
  for (int i : {0, 1, 2, 3, 4, 6, 7}) assert(table[i] == original[i]);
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
  checkDepth();
  auto info = buildAptxAdaptiveOta({0x70, 0x0e, {10, 20, 30, 40, 50, 60}});
  info[0] = 41;
  assert(peer(obj, info.data()) && load<int>(obj + 0xe8) == 11);
  checkDepth();
  assert(load<AdaptiveInfo>(obj + 0x1b4) == info);
  AdaptiveInfo result{};
  assert(set(obj, nullptr, true, result.data()) == error);
  assert(set(obj, info.data(), true, nullptr) == error);
  assert(set(obj, info.data(), true, result.data()) == success);
  assert(result[0] == 18 && result[9] == 0x10 && result[10] == 2);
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
  info[10] = 2;
  info[9] = 0;
  assert(!peer(obj, info.data()) && set(obj, info.data(), true, result.data()) == error);
  checkDepth();
}

void checkVtables() {
  uintptr_t original[11]{};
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
  checkNegotiation(status, original, 0, 0xc1);
  checkNegotiation(legacy, original, 1, 0);
  ::operator delete(status);
  ::operator delete(legacy);
}

void checkHal(Ttp ttp) {
  std::array<uint8_t, 96> config{}, hal{};
  assert(!buildAptxAdaptiveHalConfig(config.data(), hal.data(), allocate));
  config[0x20] = 5;
  hal[0x58] = 3;
  auto before = hal;
  assert(!buildAptxAdaptiveHalConfig(config.data(), hal.data(), allocate) && hal == before);
  hal.fill(0);
  assert(!buildAptxAdaptiveHalConfig(config.data(), hal.data(), [](size_t) -> void * { return nullptr; }));
  constexpr std::array<uint8_t, 11> emptyCaps{};
  constexpr std::array<uint8_t, 11> r22Caps{
      0x00, 0x00, 0x01, 0x17, 0x00, 0x00, 0x0f, 0x00, 0x00, 0x00, 0x00};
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
    assert(!load<int>(p + 0x1c) && p[0x20] == 24 && load<int>(p + 0x24) == 0x1000);
    assert((load<Ttp>(p + 0x28) == Ttp{20, 50, 20, 50, 20, 50}));
    assert(load<Ttp>(p + 0x2e) == ttp && !load<int>(p + 0x34) && load<int>(p + 0x38) == 255);
    assert(load<int>(p + 0x58) == 4);
    auto data = load<uint8_t *>(p + 0x40);
    assert(load<uint8_t *>(p + 0x48) == data + 11 && load<uint8_t *>(p + 0x50) == data + 11);
    const auto &expected = hz == 44100 ? r22Caps : emptyCaps;
    assert(!std::memcmp(expected.data(), data, expected.size()));
    ::operator delete(data);
  }
}
}

int main() {
  checkOta();
  checkSourceCapsAndEquals();
  checkHal(defaultTtp);
  checkVtables();
  checkHal({10, 20, 30, 40, 50, 60});
}
