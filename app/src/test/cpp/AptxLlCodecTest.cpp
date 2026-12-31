#include "AptxLlCodec.h"
#include <algorithm>
#include <cassert>
#include <cstring>
#include <string>
#include <sys/mman.h>
#include <unistd.h>

using namespace codec;

namespace {
constexpr AptxLlInfo source{19, 0, 0xff, 0x0a, 0, 0, 0, 2, 0, 0x32, 2, 0,
                            0xb4, 0, 0x68, 1, 50, 1, 0xb4, 0};
constexpr AptxLlInfo legacy{10, 0, 0xff, 0x0a, 0, 0, 0, 2, 0, 0x22, 0};
constexpr AdaptiveLayout layout{0x1b8, 0x38, 0x58, 0x60, 0x98, 0xd0, 0x108, 0x178, 0x18c, 0x1a0,
                                10, 4, 7, 8, 9, true};

void checkOta() {
  assert(aptxLlSourceCaps() == source);
  AptxLlOta ota;
  assert(!isAptxLlCodecInfo(nullptr) && !isAptxLlCapabilityInfo(nullptr) && !parseAptxLlOta(nullptr, ota));
  assert(isAptxLlCapabilityInfo(source.data()) && !isAptxLlCapabilityInfo(legacy.data()));
  assert(parseAptxLlOta(legacy.data(), ota) && !ota.hasNewCaps && !ota.bidirect);
  assert(ota.rates == 0x20 && ota.channelMode == 2 && buildAptxLlOta(ota) == legacy);
  assert(parseAptxLlOta(source.data(), ota) && ota.hasNewCaps && buildAptxLlOta(ota) == source);
  for (int size : {0, 8, 9, 10, 11, 18, 20, 255}) {
    auto bad = source;
    bad[0] = size;
    assert(!isAptxLlCodecInfo(bad.data()) && !isAptxLlCapabilityInfo(bad.data()));
    assert(!parseAptxLlOta(bad.data(), ota));
  }
  for (int field = 1; field <= 8; ++field) {
    auto bad = source;
    bad[field] ^= 1;
    assert(!isAptxLlCodecInfo(bad.data()) && !isAptxLlCapabilityInfo(bad.data()));
    assert(!aptxLlCodecTypeEquals(source.data(), bad.data()));
  }
  auto peer = source;
  peer[10] = 3;
  std::fill(peer.begin() + 12, peer.end(), 0);
  peer[12] = 2;
  assert(parseAptxLlOta(peer.data(), ota) && ota.bidirect);
  assert(buildAptxLlOta(ota) == source);
  ota = {0x10, 2, true, true, 600, 2, 33, 4, 700};
  const auto selected = buildAptxLlOta(ota);
  assert(parseAptxLlOta(selected.data(), ota) && !ota.bidirect);
  assert(ota.targetLevel == 600 && ota.initialLevel == 600 && ota.goodWorkingLevel == 700);
  assert(ota.sraMaxRate == 33 && ota.sraAvgTime == 4);
  assert(aptxLlCodecTypeEquals(selected.data(), source.data()));
  assert(aptxLlCodecTypeEquals(source.data(), legacy.data()));
  assert(!aptxLlCodecTypeEquals(legacy.data(), selected.data()));
  assert(!aptxLlCodecEquals(legacy.data(), selected.data()) && !aptxLlCodecEquals(nullptr, source.data()));
  assert(aptxLlCodecEquals(selected.data(), selected.data()));
  peer[9] = selected[9];
  assert(!isAptxLlCapabilityInfo(peer.data()) && !isAptxLlCapabilityInfo(selected.data()));
  assert(aptxLlCodecTypeEquals(peer.data(), selected.data()) && !aptxLlCodecEquals(peer.data(), selected.data()));
  peer[10] = selected[10];
  assert(aptxLlCodecTypeEquals(selected.data(), peer.data()) && !aptxLlCodecEquals(selected.data(), peer.data()));
  assert(aptxLlSampleRate(legacy.data()) == 44100 && aptxLlSampleRate(selected.data()) == 48000);
  assert(aptxLlChannelCount(selected.data()) == 2 && aptxLlChannelCount(nullptr) == -1);
  for (uint8_t format : {0x52, 0x1a}) {
    peer[9] = format;
    assert(selected[9] == 0x12 && !isAptxLlCapabilityInfo(peer.data()));
    assert(aptxLlCodecTypeEquals(peer.data(), selected.data()));
    assert(aptxLlCodecTypeEquals(selected.data(), peer.data()));
    assert(!aptxLlCodecEquals(peer.data(), selected.data()));
  }
  peer[9] = 0x11;
  assert(!aptxLlCodecTypeEquals(peer.data(), selected.data()));
  assert(aptxLlChannelCount(peer.data()) == 1);
  peer[9] = 0x43;
  assert(aptxLlChannelCount(peer.data()) == -1 && aptxLlSampleRate(peer.data()) == -1);
  assert(aptxLlSampleRate(nullptr) == -1 && aptxLlSampleRate(source.data()) == -1);
}

void constructLegacy(void *self, int index, const std::string &name, int priority) {
  assert(index == 10 && name == "AptX-LL" && priority == 3501);
  std::memcpy(static_cast<uint8_t *>(self) + layout.priorityOff, &priority, sizeof(priority));
}

void construct(void *self, int index, uint64_t id, const std::string &name, int priority) {
  assert(id == 33557247);
  constructLegacy(self, index, name, priority);
}

std::array<void *, 6> expectedArgs{};
AptxLlInfo expectedDuringInit{};
bool throwDuringInit{};
unsigned calls{};
void stockInit(void *a0, void *a1, void *a2, void *a3, void *a4, void *a5) {
  const std::array args{a0, a1, a2, a3, a4, a5};
  assert(args == expectedArgs);
  auto ota = static_cast<uint8_t *>(a1) + layout.localOtaOff;
  assert(!std::memcmp(ota, expectedDuringInit.data(), avdtCodecSize));
  ++calls;
  if (throwDuringInit) throw 1;
}

void checkEncoder(uint8_t *obj, const AdaptiveLayout &verified) {
  static_assert(sizeof(AptxEncoderSlots) == 10 * sizeof(void *));
  AptxEncoderSlots stock{};
  stock.fill(reinterpret_cast<uintptr_t>(stockInit));
  stock[7] = stock[8] = stock[9] = 0;
  static const void *received{};
  if (verified.baseCtorHasCodecId) {
    stock[8] = reinterpret_cast<uintptr_t>(+[](const void *info) { received = info; });
    stock[9] = reinterpret_cast<uintptr_t>(+[]() -> uint64_t { return 321; });
  }
  assert(!aptxLlEncoder(nullptr, verified) && !aptxLlEncoder(stock.data(), {}));
  for (int i = 0; i < 7; ++i) {
    auto invalid = stock;
    invalid[i] = 0;
    assert(!aptxLlEncoder(invalid.data(), verified));
  }
  const auto encoder = static_cast<const uintptr_t *>(aptxLlEncoder(stock.data(), verified));
  assert(encoder && encoder[0] != stock[0] && std::equal(stock.begin() + 1, stock.begin() + 8, encoder + 1));
  assert(encoder[8] && encoder[9]);
  if (stock[8]) assert(encoder[8] == stock[8] && encoder[9] == stock[9]);
  reinterpret_cast<void (*)(const void *)>(encoder[8])(obj);
  assert(received == (stock[8] ? obj : nullptr));
  assert(reinterpret_cast<uint64_t (*)()>(encoder[9])() == (stock[9] ? 321u : 200u));
  assert(encoder == aptxLlEncoder(stock.data(), verified) && !aptxLlEncoder(encoder, verified));
  const auto init = reinterpret_cast<decltype(&stockInit)>(encoder[0]);
  expectedArgs = {obj + 1, obj, obj + 2, obj + 3, obj + 4, obj + 5};
  auto ota = obj + layout.localOtaOff;
  for (const auto &saved : {buildAptxLlOta({0x10, 2, false, true}), legacy}) {
    std::memcpy(ota, saved.data(), saved.size());
    expectedDuringInit = {9, 0, 0xff, 0x4f, 0, 0, 0, 1, 0, saved[9]};
    for (bool fail : {false, true}) {
      throwDuringInit = fail;
      try {
        init(obj + 1, obj, obj + 2, obj + 3, obj + 4, obj + 5);
        assert(!fail);
      } catch (int) { assert(fail); }
      assert(!std::memcmp(ota, saved.data(), saved.size()));
    }
  }
  assert(calls == 4);
}

void checkNegotiation(bool returnsStatus) {
  resetAptxLlDiag();
  auto verified = layout;
  verified.baseCtorHasCodecId = returnsStatus;
  uintptr_t raw[12]{uintptr_t(-8), 0x1234};
  const auto constructor = returnsStatus ? reinterpret_cast<uintptr_t>(construct) :
                                          reinterpret_cast<uintptr_t>(constructLegacy);
  auto allocate = +[](size_t size) -> void * { return new uint8_t[size]; };
  const auto vtable = reinterpret_cast<uintptr_t>(&raw[2]);
  assert(!createAptxLl(3501, allocate, constructor, vtable, returnsStatus, {}));
  auto obj = static_cast<uint8_t *>(createAptxLl(3501, allocate, constructor, vtable, returnsStatus, verified));
  assert(obj);
  const uintptr_t *table;
  std::memcpy(&table, obj, sizeof(table));
  assert(table[-2] == raw[0] && table[-1] == raw[1]);
  assert(reinterpret_cast<bool (*)(void *)>(table[layout.initSlot])(obj));
  const auto setPeer = reinterpret_cast<bool (*)(void *, const uint8_t *)>(table[layout.setPeerSlot]);
  const auto setConfig = reinterpret_cast<uint8_t (*)(void *, const uint8_t *, bool, uint8_t *)>(table[layout.setConfigSlot]);
  const int success = returnsStatus ? 0 : 1, failure = returnsStatus ? 0xc1 : 0;
  AptxLlInfo result{};
  auto bad = source;
  bad[9] = 0x31;
  assert(!setPeer(obj, bad.data()) && setConfig(obj, bad.data(), true, result.data()) == failure);
  bad[9] = 0x42;
  assert(!setPeer(obj, bad.data()) && setConfig(obj, bad.data(), false, result.data()) == failure);
  assert(setPeer(obj, source.data()) && obj[layout.selectableOff + 8] == 3);
  assert(setConfig(obj, source.data(), true, result.data()) == success);
  assert(result[9] == 0x12 && obj[layout.currentOff] == 10 && obj[layout.currentOff + 12] == 1);
  assert(aptxLlDiagSnapshot().negotiatedRateHz == 48000 && aptxLlDiagSnapshot().hasNewCaps);
  obj[layout.userOff + 8] = 1;
  assert(setConfig(obj, source.data(), true, result.data()) == success && result[9] == 0x22);
  obj[layout.userOff + 8] = 8;
  assert(setConfig(obj, source.data(), true, result.data()) == success && result[9] == 0x12);

  // 入力の 11 バイト目の直後から読み書きを禁止し、過剰なコピーを確実に検出する。
  const size_t page = sysconf(_SC_PAGESIZE);
  auto pages = static_cast<uint8_t *>(mmap(nullptr, page * 2, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANON, -1, 0));
  assert(pages != MAP_FAILED && !mprotect(pages + page, page, PROT_NONE));
  auto shortInfo = pages + page - 11;
  std::memcpy(shortInfo, legacy.data(), 11);
  std::memset(obj + layout.peerConfigOff, 0xff, avdtCodecSize);
  assert(setConfig(obj, shortInfo, false, result.data()) == success && result == legacy);
  assert(obj[layout.selectableOff + 8] == 3 && !std::memcmp(obj + layout.peerConfigOff, legacy.data(), avdtCodecSize));
  assert(setPeer(obj, shortInfo) && !std::memcmp(obj + layout.peerCapsOff, legacy.data(), avdtCodecSize));
  assert(setConfig(obj, shortInfo, true, result.data()) == success && result == legacy);
  assert(!std::memcmp(obj + layout.localOtaOff, legacy.data(), avdtCodecSize));
  assert(setConfig(obj, shortInfo, false, shortInfo) == success && !std::memcmp(shortInfo, legacy.data(), 11));
  assert(!munmap(pages, page * 2));
  const auto diag = aptxLlDiagSnapshot();
  assert(diag.setPeerOk == 2 && diag.setPeerFail == 2 && diag.setConfigOk == 6 && diag.setConfigFail == 2);
  assert(diag.negotiatedRateHz == 44100 && !diag.hasNewCaps);
  checkEncoder(obj, verified);
  delete[] obj;
}
}

int main(int argc, char **) {
  checkOta();
  checkNegotiation(argc == 1);
}
