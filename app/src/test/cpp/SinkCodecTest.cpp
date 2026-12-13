// 内部のフックを直接呼び、実機やフック用ライブラリを使わずに委譲を確認する。
#include "BluetoothCodecHook.cpp"
#include <array>
#include <cassert>
#include <string>

// ホストでは NDK の代わりに比較用の固定アドレスを返す。
const A2dpDecoderInterface *codec::aacSinkDecoderInterface() noexcept {
  static const A2dpDecoderInterface decoder{};
  return &decoder;
}

namespace {
constexpr std::array<uint8_t, 9> aac{8, 0, 2, 0x80, 1, 4, 0, 0, 0};
static_assert(isAacSinkCodecInfo(aac.data()));
static_assert(!isAacSinkCodecInfo(nullptr));

const A2dpDecoderInterface stockInterface{};
const A2dpDecoderInterface *stockDecoder(const uint8_t *info) {
  return info ? &stockInterface : nullptr;
}
bool stockSupport(int index) { return index == 13; }

unsigned createCalls{}, allocCalls{}, ctorCalls{};
int lastIndex{}, lastPriority{}, ctorPriority{};
void *stockResult{}, *allocated{};
bool failAlloc{}, failCtor{};

void *stockCreate(int index, int priority) {
  ++createCalls;
  lastIndex = index;
  lastPriority = priority;
  return stockResult;
}

void *allocate(size_t size) {
  ++allocCalls;
  assert(size == 0x1e0 && lastIndex == targets.sinkAacIndex);
  allocated = failAlloc ? nullptr : ::operator new(size);
  return allocated;
}

void construct(void *self, int priority) {
  assert(self && self == allocated);
  ++ctorCalls;
  ctorPriority = priority;
  if (failCtor)
    throw 1;
}

constexpr std::array<uint8_t, 10> opus{9, 0, 0xff, 0xe0, 0, 0, 0, 1, 0, 0x92};
static_assert(isOpusSinkCodecInfo(opus.data()));
static_assert(!isOpusSinkCodecInfo(nullptr));

unsigned calls{};
const uint8_t *lastInfo{};
uint8_t stock(const uint8_t *info) {
  ++calls;
  lastInfo = info;
  return 0x37;
}

void expectStock(const uint8_t *info) {
  const auto before = calls;
  const auto hits = sinkCodecHits.load();
  assert(sinkCodecSupported(info) == 0x37);
  assert(calls == before + 1 && lastInfo == info && sinkCodecHits == hits);
}

std::string status;
jstring capture(JNIEnv *, const char *text) {
  status = text;
  return nullptr;
}

void readStatus() {
  JNINativeInterface_ functions{};
  functions.NewStringUTF = capture;
  JNIEnv env{&functions};
  Java_net_ryuya_1dev_galaxycodectools_nativebridge_NativeBindings_nativeStatus(&env, nullptr);
}

void checkInstallation() {
  static unsigned installed{};
  static unsigned failAt{};
  installHook = [](void *entry, void *replacement, void **backup) {
    assert(reinterpret_cast<Address>(entry) == ++installed);
    if (installed == 1) {
      *backup = reinterpret_cast<void *>(stockSupport);
    } else if (installed == 2) {
      assert(replacement == reinterpret_cast<void *>(createCodec));
      *backup = reinterpret_cast<void *>(stockCreate);
    } else if (installed == 5) {
      assert(replacement == reinterpret_cast<void *>(getDecoderInterface));
      *backup = failAt == 5 ? nullptr : reinterpret_cast<void *>(stockDecoder);
    } else if (installed == 4) {
      assert(replacement == reinterpret_cast<void *>(sinkCodecSupported));
      *backup = failAt == 4 ? nullptr : reinterpret_cast<void *>(stock);
    } else {
      *backup = replacement;
    }
    return 0;
  };
  removeHook = [](void *entry) {
    assert(reinterpret_cast<Address>(entry) == installed--);
    return 0;
  };
  targets = {.supported = 1, .create = 2, .update = 3};
  installTargets();
  assert(ready && installed == 3 && !originalSinkSupported.load());
  assert(std::string_view(state.load()) == "partial");
  unlockAptxHd = true;
  assert(supported(3));

  // 4 番目の元関数が取得できない場合は、登録済みの全入口を逆順に解除する。
  ready = false;
  installed = 0;
  targets.sinkSupported = 4;
  failAt = 4;
  installTargets();
  assert(!ready && installed == 0 && std::string_view(state.load()) == "hook_failed");
  failAt = 0;
  installTargets();
  assert(ready && installed == 4 && originalSinkSupported.load() == stock);
  assert(std::string_view(state.load()) == "partial");
  unlockSinkAac = true;
  assert(!supported(14));
  expectStock(aac.data());

  ready = false;
  installed = 0;
  targets.getDecoder = 5;
  failAt = 5;
  installTargets();
  assert(!ready && !supported(14) && installed == 0 && std::string_view(state.load()) == "hook_failed");
  failAt = 0;
  installTargets();
  assert(ready && installed == 5 && originalGetDecoder.load() == stockDecoder);
  assert(std::string_view(state.load()) == "installed");
  targets.sinkSbcIndex = 13;
  targets.sinkAacIndex = 14;
  targets.sinkOpusIndex = 15;
  targets.aacSinkSize = 0x1e0;
  targets.aacSinkAlloc = reinterpret_cast<Address>(allocate);
  targets.aacSinkCtor = reinterpret_cast<Address>(construct);
  // 純正の判定が真でも、解放に必要な入口が欠けた場合は AAC を許可しない。
  originalSupport = [](int) { return true; };
  for (auto *field : {&targets.aacSinkCtor, &targets.aacSinkAlloc, &targets.aacSinkSize,
                      &targets.getDecoder, &targets.sinkSupported}) {
    const auto saved = *field;
    *field = 0;
    assert(!supported(14) && !createCodec(14, 123));
    expectStock(aac.data());
    assert(getDecoderInterface(aac.data()) == &stockInterface);
    if (field == &targets.aacSinkCtor) {
      readStatus();
      assert(status.ends_with(";sink_aac_ctor=0;sink_aac_ctor_hits=0"));
    }
    *field = saved;
  }
  assert(!allocCalls && !sinkAacHits && !sinkAacCtorHits);
  originalSupport = stockSupport;
  unlockSinkAac = false;
}

void checkCreate() {
  assert(!createCodec(14, 333));
  unlockSinkAac = true;
  masterEnabled = false;
  assert(!createCodec(14, 333));
  masterEnabled = true;
  ready = false;
  assert(!createCodec(14, 333));
  ready = true;
  assert(!createCodec(15, 333));
  unlockOpus = true;
  assert(!createCodec(6, -1) && lastIndex == 6 && lastPriority == opusPriority);
  assert(priorityHits == 1);
  unlockOpus = false;

  // 純正が成功した場合は、そのオブジェクトをそのまま返す。
  int existing{};
  stockResult = &existing;
  const auto before = createCalls;
  assert(createCodec(14, 321) == &existing && createCalls == before + 1);
  assert(lastIndex == 14 && lastPriority == 321 && !allocCalls && !sinkAacCtorHits);
  stockResult = nullptr;
  failAlloc = true;
  assert(!createCodec(14, 456) && allocCalls == 1 && !ctorCalls && !sinkAacCtorHits);
  failAlloc = false;
  failCtor = true;
  assert(!createCodec(14, 789) && allocCalls == 2 && ctorCalls == 1 && !sinkAacCtorHits);
  assert(lastPriority == 789 && ctorPriority == 789);
  failCtor = false;
  auto obj = createCodec(14, -1);
  assert(obj && obj == allocated && createCalls == before + 4);
  assert(lastPriority == -1 && ctorPriority == -1 && allocCalls == 3 && ctorCalls == 2);
  assert(sinkAacCtorHits == 1 && !sinkAacHits);
  ::operator delete(obj);
  unlockSinkAac = false;
}

void checkAac() {
  assert(supported(13) && !supported(14) && supported(15));
  expectStock(aac.data());
  assert(getDecoderInterface(aac.data()) == &stockInterface);
  Java_net_ryuya_1dev_galaxycodectools_nativebridge_NativeBindings_configureSink(
      nullptr, nullptr, false, true);
  for (int disabled = 0; disabled < 2; ++disabled) {
    ready = disabled == 0;
    masterEnabled = disabled != 0;
    assert(!supported(14));
    expectStock(aac.data());
    assert(getDecoderInterface(aac.data()) == &stockInterface);
  }
  ready = masterEnabled = true;
  assert(supported(14) && !supported(15));
  expectStock(opus.data());
  assert(getDecoderInterface(opus.data()) == &stockInterface);
  assert(!getDecoderInterface(nullptr));
  for (size_t index = 0; index < 6; ++index) {
    auto invalid = aac;
    invalid[index] = std::array<uint8_t, 6>{7, 0x10, 0, 0x40, 0, 0xf0}[index];
    expectStock(invalid.data());
    assert(getDecoderInterface(invalid.data()) == &stockInterface);
  }
  assert(sinkCodecSupported(aac.data()) == 0);
  assert(getDecoderInterface(aac.data()) == aacSinkDecoderInterface());
  const uint8_t mono[]{8, 0, 2, 0xc0, 0, 0x88, 0, 0, 0};
  assert(sinkCodecSupported(mono) == 0);
  assert(getDecoderInterface(mono) == aacSinkDecoderInterface());
  assert(sinkAacHits == 1 && sinkAacDecoderHits == 2 && sinkOpusHits == 1);
}
}

int main() {
  masterEnabled = true;
  checkInstallation();
  unlockSinkOpus = true;
  ready = false;
  expectStock(opus.data());
  ready = true;
  masterEnabled = false;
  expectStock(opus.data());
  masterEnabled = true;
  unlockSinkOpus = false;
  expectStock(opus.data());
  unlockSinkOpus = true;
  expectStock(nullptr);
  for (uint8_t length = 0; length < 9; ++length)
    expectStock(&length);

  // 全コーデック種別と、ベンダー ID・コーデック ID の各バイトの相違を確認する。
  for (unsigned type = 0; type < 0xff; ++type) {
    auto other = opus;
    other[2] = type;
    expectStock(other.data());
  }
  for (size_t i = 3; i <= 8; ++i) {
    auto other = opus;
    other[i] ^= 1;
    expectStock(other.data());
  }
  auto other = opus;
  other[1] = 0x10;
  expectStock(other.data());
  other = opus;
  other[9] = 0;
  expectStock(other.data());

  const auto before = calls;
  assert(sinkCodecSupported(opus.data()) == 0);
  const uint8_t extended[]{10, 0x0f, 0xff, 0xe0, 0, 0, 0, 1, 0, 1, 0};
  assert(sinkCodecSupported(extended) == 0);
  assert(calls == before && sinkCodecHits == 2 && sinkOpusHits == 0);

  checkCreate();
  checkAac();
  readStatus();
  assert(status.ends_with(";sink_opus_hits=1;sink_supported=1;sink_codec_hits=4"
                          ";sink_aac_hits=1;sink_decoder=1;sink_aac_decoder_hits=2"
                          ";sink_aac_ctor=1;sink_aac_ctor_hits=1"));
  targets.sinkSbcIndex = 11;
  targets.sinkAacIndex = 12;
  targets.sinkOpusIndex = 13;
  unlockSinkOpus = true;
  originalSupport = [](int) { return false; };
  assert(supported(12) && supported(13) && !supported(14) && !supported(15));
  assert(!createCodec(14, 123));
  ::operator delete(createCodec(12, 123));
  assert(sinkAacCtorHits == 2);
  examined = true;
  image.baseAddress = 0x7123400000;
  targets.supported = image.baseAddress + 0x1234;
  targets.create = image.baseAddress + 0x5678;
  targets.foundMask = 0x23;
  targets.conflictMask = 4;
  targets.gateMask = 5;
  readStatus();
  assert(status.find("sink_aac_idx=12;sink_opus_idx=13;scan_mask=0x23;conflicts=0x4;gates=0x5;") != status.npos);
  assert(status.find("rva_sup=0x1234;rva_create=0x5678;rva_hal=0x0;") != status.npos);
  assert(status.find("71234") == status.npos);
  targets.sinkAacIndex = targets.sinkOpusIndex = -1;
  assert(!supported(-1) && !supported(15) && !createCodec(-1, 123));
  expectStock(opus.data());
}
