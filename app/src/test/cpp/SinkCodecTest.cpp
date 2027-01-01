#include <cassert>
#include <sys/mman.h>
#include "ElfScanner.h"

// ホストではテスト用の配列に命令を書き込むだけなので、実行権限は要求しない。
static unsigned protectionCalls{};
static int protectTestPage(void *, size_t, int mode) {
  const bool writing = protectionCalls++ % 2 == 0;
  assert(mode == (PROT_READ | PROT_EXEC | (writing ? PROT_WRITE : 0)));
  return 0;
}

// 内部のフックを直接呼び、実機やフック用ライブラリを使わずに委譲を確認する。
static codec::Image loadedImage{};
#define findImage() loadedImage
#define mprotect protectTestPage
#include "BluetoothCodecHook.cpp"
#undef mprotect
#undef findImage
#include "Lhdcv5PatchFixture.h"
#include "LeAudioVoipContext.h"
#include <array>
#include <string>
#include <tuple>
#include <vector>

AacSinkDiagSnapshot codec::aacSinkDiagSnapshot() noexcept { return {}; }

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
static_assert([] {
  auto info = opus;
  for (unsigned bits : {0x12, 0x82, 0x90}) {
    info[9] = bits;
    if (isOpusSinkCodecInfo(info.data())) return false;
  }
  info[9] = 0x89;
  return isOpusSinkCodecInfo(info.data());
}());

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

void checkInlineHooks() {
  alignas(8) uint32_t code[]{0x54000061, 0x54fff720};
  const auto start = reinterpret_cast<Address>(code);
  Image im{};
  im.executable[0] = {start, start + sizeof(code)};
  targets = {.create = 1, .inlineAptxHdPatch = start, .inlineLc3Patch = start + 4,
             .inlineAptxHdReplacement = 0x14000003, .inlineLc3Replacement = 0xd503201f,
             .inlineAptxHdOriginal = code[0], .inlineLc3Original = code[1]};
  static unsigned calls{}, fail{};
  auto protect = +[](void *, size_t, int mode) {
    ++calls;
    assert(mode == (PROT_READ | PROT_EXEC | (calls == 1 ? PROT_WRITE : 0)));
    return fail == calls ? -1 : 0;
  };
  for (fail = 1; fail <= 2; ++fail) {
    calls = 0;
    assert(!patchInlineGates(im, targets, protect));
    assert(calls == (fail == 1 ? 1 : 3));
    assert(code[0] == targets.inlineAptxHdOriginal && code[1] == targets.inlineLc3Original);
  }
  fail = calls = 0;
  code[1] = 0;
  assert(!patchInlineGates(im, targets, protect));
  assert(code[0] == targets.inlineAptxHdOriginal && !code[1]);
  code[1] = targets.inlineLc3Original;
  calls = 0;
  assert(patchInlineGates(im, targets, protect) && calls == 2);
  assert(code[0] == targets.inlineAptxHdReplacement && code[1] == targets.inlineLc3Replacement);
  originalSupport = stockSupport;
  originalCreate = stockCreate;
  ready = examined = true;
  readStatus();
  assert(status.find("is_supported=1;inline_gates=1;create_codec=1;") != status.npos);
  const auto before = createCalls;
  const auto hits = hdHits.load();
  masterEnabled = false;
  assert(!createCodec(3, 11) && !createCodec(5, 22));
  masterEnabled = true;
  unlockAptxHd = unlockAptxAdaptive = false;
  assert(!createCodec(3, 11) && !createCodec(5, 22) && createCalls == before);
  unlockAptxHd = unlockLhdcv5 = true;
  assert(!supported(7));
  stockResult = code;
  assert(createCodec(3, 11) == code && createCalls == before + 1 && lastPriority == 11);
  assert(hdHits == hits + 1 && createCodec(7, 33) == code && lastIndex == 7);
  // Android 16 の短い仮想関数表とオブジェクトを実際に使用して交渉する。
  const auto adHits = aptxAdHits.load();
  uintptr_t raw[12]{uintptr_t(-8), 0x1234};
  adaptive.layout = {0x1b8, 0x38, 0x58, 0x60, 0x98, 0xd0, 0x108,
                     0x178, 0x18c, 0x1a0, 10, 4, 7, 8, 9, true};
  adaptive.aptxHdVtable = reinterpret_cast<Address>(&raw[2]);
  adaptive.aptxAlloc = reinterpret_cast<Address>(+[](size_t bytes) {
    assert(bytes == 0x1b8);
    return ::operator new(bytes);
  });
  adaptive.a2dpCodecConfigCtor = reinterpret_cast<Address>(
      +[](void *p, int index, uint64_t id, const std::string &name, int priority) {
        assert(index == 5 && id == adaptiveCodecId && name == adaptiveName && priority == 4201);
        std::memcpy(static_cast<uint8_t *>(p) + 0x58, &priority, 4);
      });
  unlockAptxAdaptive = true;
  aptxAdReady = false;
  assert(!createCodec(5, 4201) && aptxAdHits == adHits);
  aptxAdReady = true;
  const auto obj = static_cast<uint8_t *>(createCodec(5, 4201));
  assert(obj && aptxAdHits == adHits + 1 && createCalls == before + 2);
  const uintptr_t *table;
  std::memcpy(&table, obj, sizeof(table));
  assert(reinterpret_cast<bool (*)(void *)>(table[8])(obj));
  auto setPeer = reinterpret_cast<bool (*)(void *, Info)>(table[7]);
  auto setConfig = reinterpret_cast<uint8_t (*)(void *, Info, bool, uint8_t *)>(table[4]);
  auto caps = aptxAdaptiveSourceCaps();
  AdaptiveInfo negotiated{};
  assert(setPeer(obj, caps.data()) && !std::memcmp(obj + 0x18c, caps.data(), caps.size()));
  assert(!setConfig(obj, caps.data(), false, negotiated.data()));
  assert(trackRate(negotiated.data()) == 48000 && trackDepth(negotiated.data()) == 24);
  obj[adaptive.layout.userOff + 12] = 1;
  obj[adaptive.layout.userOff + 8] = 1;
  assert(!setConfig(obj, caps.data(), false, negotiated.data()));
  assert(trackRate(negotiated.data()) == 44100 && trackDepth(negotiated.data()) == 24);
  obj[adaptive.layout.userOff + 8] = 8;
  assert(!setConfig(obj, caps.data(), false, negotiated.data()));
  assert(trackRate(negotiated.data()) == 96000 && trackDepth(negotiated.data()) == 24);
  assert(!std::memcmp(obj + 0x178, negotiated.data(), negotiated.size()));
  assert(!std::memcmp(obj + 0x1a0, caps.data(), caps.size()));
  ::operator delete(obj);
  // 純正側の領域を模した静的バッファは例外時にも解放してはならない。
  adaptive.aptxAlloc = reinterpret_cast<Address>(+[](size_t bytes) -> void * {
    alignas(16) static uint8_t storage[0x1b8];
    assert(bytes == sizeof(storage));
    return storage;
  });
  adaptive.a2dpCodecConfigCtor = reinterpret_cast<Address>(
      +[](void *, int, uint64_t, const std::string &, int) { throw 1; });
  const auto failures = adCreateFail.load();
  assert(!createCodec(5, 4201) && adCreateFail == failures + 1);
  targets.hasLhdcv5Gate = true;
  assert(supported(7));
}

void checkPlaybackScanOrder() {
  using codec::test::branch;
  codec::test::Lhdcv5PatchFixture f;
  constexpr uint32_t entry = 0xd503233f;
  const auto call = [&](int from, int to) { f.code[from] = branch(to - from) | 0x80000000; };
  f.code[0] = entry;
  f.text(1, "Disable APTX HD");
  f.text(3, "Disable OPUS");
  f.code[10] = entry;
  f.text(11, "OPUS codec disabled, updated priority to {}");
  call(13, 0);
  call(14, 20);
  f.code[20] = entry;
  call(21, 50);
  f.code[30] = entry;
  f.text(31, "A2DP_IsSinkCodecSupported");
  f.code[33] = 0x52801840;
  call(34, 60);
  for (int i : {50, 60}) {
    f.code[i] = entry;
    f.code[i + 1] = 0x71035d3f;
    f.code[i + 2] = 0x7100911f;
    f.code[i + 3] = 0xd65f03c0;
  }
  loadedImage = f.image();
  loadedImage.found = true;
  static int installed{};
  installHook = [](void *address, void *hook, void **backup) {
    assert(examined && playbackScanned && adaptive.vendorIsPeerSinkCodecValid && !adaptive.aptxAdConflictMask);
    ++installed;
    *static_cast<uint32_t *>(address) = 0x14000001;
    *backup = hook;
    return 0;
  };
  masterEnabled = true;
  ready = examined = playbackScanned = unlockAptxAdaptive = unlockAptxLl = unlockLhdcv5Beta = false;
  adaptiveExamined = false;
  attempt();
  assert(ready && installed == 3 && targets.create == f.pc(20) && targets.sinkSupported == f.pc(30));
  assert(!adaptiveExamined && adaptive.vendorIsPeerSinkCodecValid == f.pc(60));
  // 書き換え後は隣の関数まで一つに見え、再探索すると別の候補と競合する。
  const auto patched = resolveAptxAdaptive(image, targets, true);
  assert(!patched.vendorIsPeerSinkCodecValid && (patched.aptxAdConflictMask & (1u << 2)));
  Java_net_ryuya_1dev_galaxycodectools_nativebridge_NativeBindings_configureAptxAdaptive(nullptr, nullptr, true);
  assert(adaptiveExamined && adaptive.vendorIsPeerSinkCodecValid == f.pc(60) && !adaptive.aptxAdConflictMask);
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
  assert(std::string_view(coreFailStep.load()) == "getDecoder" && coreFailRc == -2);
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
      assert(status.find(";sink_aac_ctor=0;sink_aac_ctor_hits=0;aptx_ad_lossless_hits=0;aptx_ad_rate=0;") != status.npos);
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
  // テスト用アロケータの所有者が例外時の領域を回収する。
  ::operator delete(allocated);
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

unsigned initCalls{}, equalsCalls{};
uint8_t *lastConfig{};
Info lastLeft{}, lastRight{};

bool stockInit(int index, uint8_t *config) {
  ++initCalls;
  lastIndex = index;
  lastConfig = config;
  return index == 5;
}

bool stockEquals(Info a, Info b) {
  ++equalsCalls;
  lastLeft = a;
  lastRight = b;
  return a != b;
}

void checkAdaptiveDelegation(const AdaptiveInfo &info) {
  std::array<uint8_t, avdtCodecSize + 2> sep;
  sep.fill(0xaa);
  auto config = sep.data() + 1;
  auto a = info.data();
  auto expectInit = [&](int index, uint8_t *out) {
    const auto before = initCalls;
    assert(vendorInitCodecConfigHook(index, out) == (index == 5));
    assert(initCalls == before + 1 && lastIndex == index && lastConfig == out);
  };
  auto expectDelegation = [](auto hook, Info left, Info right) {
    const auto before = equalsCalls;
    assert(hook(left, right) == (left != right));
    assert(equalsCalls == before + 1 && lastLeft == left && lastRight == right);
  };
  for (auto gate : {&masterEnabled, &ready, &unlockAptxAdaptive, &aptxAdReady}) {
    *gate = false;
    expectInit(5, config);
    expectInit(5, nullptr);
    expectDelegation(vendorCodecTypeEquals, a, a);
    expectDelegation(a2dpCodecEqualsHook, a, a);
    *gate = true;
  }
  for (int index : {-1, 2, 3, 4, 6, 7, 8, 15}) expectInit(index, config);
  expectInit(3, nullptr);
  assert(std::all_of(sep.begin(), sep.end(), [](uint8_t byte) { return byte == 0xaa; }));
  const auto beforeInit = initCalls;
  assert(!vendorInitCodecConfigHook(5, nullptr));
  assert(vendorInitCodecConfigHook(5, config) && initCalls == beforeInit);
  assert(sep.front() == 0xaa && sep.back() == 0xaa);
  assert(!std::memcmp(config, aptxAdaptiveSourceCaps().data(), avdtCodecSize));

  const uint8_t shortInfo[]{9};
  constexpr std::array<uint8_t, 15> aptxHd{14, 0, 0xff, 0xd7, 0, 0, 0, 0x24, 0, 0x12};
  for (Info other : {Info{}, opus.data(), aptxHd.data(), static_cast<Info>(shortInfo)}) {
    expectDelegation(a2dpCodecEqualsHook, other, a);
    expectDelegation(a2dpCodecEqualsHook, a, other);
    expectDelegation(a2dpCodecEqualsHook, other, other);
    expectDelegation(vendorCodecTypeEquals, other, other);
    assert(!vendorCodecTypeEquals(other, a) && !vendorCodecTypeEquals(a, other));
  }
  expectDelegation(vendorCodecTypeEquals, opus.data(), aac.data());
  const auto beforeEquals = equalsCalls;
  auto b = info;
  b[11] ^= 1;
  // ローカル SEP の検索では、送信能力と交渉済み設定でレート・モード・TTP が異なる。
  assert(vendorCodecTypeEquals(config, b.data()) && vendorCodecTypeEquals(b.data(), config));
  assert(vendorCodecTypeEquals(a, b.data()) && a2dpCodecEqualsHook(a, b.data()));
  b[9] = 0x20;
  assert(!a2dpCodecEqualsHook(a, b.data()));
  b[9] = a[9];
  b[10] = 8;
  assert(!a2dpCodecEqualsHook(a, b.data()) && equalsCalls == beforeEquals);
}

void checkAvdtDelegation(const AdaptiveInfo &info) {
  static int parsed{}, built{}, rejected{}, responded{};
  originalAvdtPrs = [](void *, Info p, uint16_t len, uint8_t *elem, uint8_t sigId) -> uint8_t {
    ++parsed;
    assert(len == 44 && p[0] == 7 && sigId == 12);
    *elem = 7;
    return 0x39;
  };
  originalAvdtBld = [](uint8_t **p, const void *cfg) {
    ++built;
    *(*p)++ = 7;
    std::memcpy(*p, cfg, 19);
    *p += 19;
  };
  originalAvdtRej = [](void *, Info) { ++rejected; };
  originalAvdtRsp = [](void *, Info) { ++responded; };
  uint8_t rx[44]{7}, tx[512]{}, elem{};
  const auto caps = buildAptxAdaptiveWireOta(aptxAdaptiveSourceCaps().data(), true, true);
  std::memcpy(rx + 1, caps.data(), caps.size());
  // 受信する相手の対応レートは、この端末の QHS 設定に依存しない。
  rx[10] = 0xf0;
  rx[20] = 0x87;
  uint8_t error[]{0xc1, 7, 3, 4, 3};
  for (bool active : {false, true}) {
    unlockAptxAdaptive = active;
    auto end = tx;
    assert(avdtMsgPrsCfgHook(nullptr, rx, sizeof(rx), &elem, 12) == 0x39 && elem == 7);
    avdtMsgBldCfgHook(&end, info.data());
    assert(end == tx + (active ? 44 : 20) && tx[1] == (active ? 42 : 18));
    avdtSetconfigRejHook(nullptr, error);
    avdtSetconfigRspHook(nullptr, nullptr);
    assert(adaptiveDiagSnapshot().compatLevel == (active ? 1 : 0));
  }
  avdtSetconfigRejHook(nullptr, nullptr);
  assert(parsed == 2 && built == 2 && rejected == 3 && responded == 2);
  readStatus();
  assert(status.find("aptx_ad_compat_level=1;aptx_ad_r22_peer_cap=1;") != status.npos);
  const auto events = nativeEvents.read();
  assert(std::strstr(events.data(), "AD_COMPAT level=1 rej=c1/07"));
  assert(std::strstr(events.data(), "AVDT_REJ err=c1 param=07"));
  assert(std::strstr(events.data(), "AD_COMPAT ok level=1"));
  assert(!std::strstr(events.data(), "AD_COMPAT level=2 rej=00/00"));
  assert(status.find("aptx_ad_prs_hits=1;aptx_ad_bld_hits=1;") != status.npos);
  assert(status.find("aptx_ad_avdt_rej_hits=2;aptx_ad_last_rej_err=0xc1;aptx_ad_last_rej_param=0x7;"
                     "aptx_ad_avdt_rsp_hits=1;aptx_ad_peer_losc=42;aptx_ad_peer_raw=2a00ffd7000000ad00f02e") != status.npos);
  assert(status.find(";aptx_ad_tx_raw=2a00ffd7000000ad001002") != status.npos);
  const auto raw = status.find("aptx_ad_tx_raw=") + std::strlen("aptx_ad_tx_raw=");
  assert(status.find(';', raw) - raw == 86);
  assert(status.find("avdt_rej_hits=3;avdt_rsp_hits=2;avdt_last_rej_err=0xc1;avdt_last_rej_param=0x7;"
                     "avdt_last_rej_label=3;avdt_last_rej_seid=4;avdt_last_rej_sig=3;") != status.npos);
  originalAvdtBld = [](uint8_t **p, const void *cfg) {
    const auto info = static_cast<Info>(cfg);
    *(*p)++ = 7;
    std::memcpy(*p, info, 1 + info[0]);
    *p += 1 + info[0];
  };
  const auto failures = adaptiveDiagSnapshot().bldFail;
  const auto check = [&](Info config, const char *name) {
    auto end = tx;
    avdtMsgBldCfgHook(&end, config);
    assert(end == tx + 2 + config[0] && !std::memcmp(tx + 1, config, 1 + config[0]));
    assert(std::string_view(identifyCodec(tx, end - tx, true).name().data()) == name);
    error[0] = 0x42;
    avdtSetconfigRejHook(nullptr, error);
    avdtSetconfigRspHook(nullptr, error);
  };
  uint8_t sbc[]{6, 0, 0, 0, 0, 0, 0};
  uint8_t sbcCaps[]{6, 0, 0, 0xff, 0xff, 2, 53};
  auto end = tx;
  avdtMsgBldCfgHook(&end, sbcCaps);
  assert(lastTxCodec == vendorCodec(0xd7, 0xad));
  assert(std::strstr(nativeEvents.read().data(), "codec=SBC losc=6 expanded=0 cap=1"));
  check(sbc, "SBC");
  assert(lastTxCodec == 0);
  check(aac.data(), "AAC");
  check(opus.data(), "Opus");
  for (const auto &[vendor, codec, name] : {
      std::tuple{0x4f, 1, "aptX"}, {0xd7, 0x24, "aptX-HD"}, {0x12d, 0xaa, "LDAC"},
      {0x53a, 0x4c35, "LHDCv5"}, {0x75, 0x103, "SSC"}, {0x1234, 0x5678, "vendor:1234:5678"}}) {
    uint8_t config[]{9, 0, 0xff, uint8_t(vendor), uint8_t(vendor >> 8), 0, 0,
                     uint8_t(codec), uint8_t(codec >> 8), 0};
    check(config, name);
    for (size_t len = 0; len < sizeof(config) + 1; ++len) assert(!identifyCodec(tx, len, true).losc);
  }
  assert(adaptiveDiagSnapshot().bldFail == failures);
  readStatus();
  assert(status.find("avdt_rej_hits=12;avdt_rsp_hits=11;avdt_last_rej_err=0x42;") != status.npos);
  assert(status.find("aptx_ad_avdt_rej_hits=2;aptx_ad_last_rej_err=0xc1;aptx_ad_last_rej_param=0x7;"
                     "aptx_ad_avdt_rsp_hits=1;") != status.npos);
  const auto ring = nativeEvents.read();
  assert(std::strstr(ring.data(), "tx=vendor:1234:5678"));
  assert(std::count(ring.begin(), ring.end(), '\n') == 23);
  // 能力の異なる次の接続には前回の拒否を引き継がない。
  rx[20] = 0x83;
  assert(captureAptxAdaptivePeerTlv(rx, sizeof(rx), 2));
  readStatus();
  assert(status.find("aptx_ad_compat_level=0;aptx_ad_r22_peer_cap=1;") != status.npos);
  NativeEventRing local;
  for (int i = 0; i < 30; ++i) {
    char detail[16];
    std::snprintf(detail, sizeof(detail), "sig=%d", i);
    local.record("AVDT_PRS", detail);
    local.record("AVDT_PRS", detail);
  }
  const auto lines = local.read();
  assert(std::string_view(lines.data()).starts_with("7 ") && std::strstr(lines.data(), "\n30 "));
  assert(std::count(lines.begin(), lines.end(), '\n') == 23);
}

void checkAdaptiveDisableCurrentCodec(const AdaptiveInfo &info) {
  resetAptxAdaptiveNegotiation();
  static int owner{}, peer{}, delegated{};
  static uint8_t sep{};
  originalDisableCurrentCodec = [](void *self, const void *address, uint8_t *codec, uint8_t *index) {
    assert(self == &owner && address == &peer && index == &sep);
    ++delegated;
    *index = 8;
    if (codec) codec[0] = 9;
    return codec == nullptr;
  };
  auto invoke = [](uint8_t *codec) {
    sep = 10;
    return btaAvCoDisableCurrentCodecHook(&owner, &peer, codec, &sep);
  };
  auto expectStock = [&] {
    auto copy = info;
    const auto before = delegated;
    assert(!invoke(copy.data()) && delegated == before + 1 && copy[0] == 9 && sep == 8);
  };
  auto expectRetry = [&] {
    auto copy = info;
    const auto before = delegated;
    assert(invoke(copy.data()) && delegated == before && copy == info && sep == 10);
  };
  uint8_t tx[512]{};
  auto end = tx;
  avdtMsgBldCfgHook(&end, info.data());
  assert(currentCodec().adaptive());
  const uint8_t busy[]{0x13, 1, 4, 10, 3}, resource[]{0x81, 1, 4, 10, 3};
  const uint8_t openRejected[]{0x31, 0, 5, 10, 6}, unsupported[]{0xc1, 7, 6, 10, 5};
  expectStock();
  // OPEN 拒否の直後は同じ SEP への即時再試行を要求しない。
  avdtSetconfigRspHook(nullptr, nullptr);
  avdtSetconfigRejHook(nullptr, openRejected);
  expectStock();
  assert(!adaptiveDiagSnapshot().compatLevel);
  avdtSetconfigRejHook(nullptr, busy);
  // 無効時や別のコーデックの呼び出しでは、一時拒否を消費しない。
  unlockAptxAdaptive = false;
  expectStock();
  unlockAptxAdaptive = true;
  auto classic = buildAptxLlLegacyAptxInfo(0x12);
  assert(!invoke(classic.data()) && sep == 8);
  assert(invoke(nullptr) && sep == 8);
  expectRetry();
  expectStock();
  avdtSetconfigRejHook(nullptr, resource);
  avdtSetconfigRspHook(nullptr, nullptr);
  expectStock();
  for (int i = 0; i < 2; ++i) {
    avdtSetconfigRspHook(nullptr, nullptr);
    avdtSetconfigRejHook(nullptr, busy);
    expectRetry();
  }
  avdtSetconfigRspHook(nullptr, nullptr);
  avdtSetconfigRejHook(nullptr, busy);
  expectStock();
  assert(!adaptiveDiagSnapshot().compatLevel);
  avdtSetconfigRejHook(nullptr, resource);
  expectStock();
  assert(adaptiveDiagSnapshot().compatLevel == 1);
  readStatus();
  assert(status.find(";aptx_ad_rej_retry_hits=3;") != status.npos);
  assert(std::strstr(nativeEvents.read().data(), "AD_REJ_RETRY count=3 err=13/01 sig=3"));
  resetAptxAdaptiveNegotiation();
  avdtSetconfigRejHook(nullptr, unsupported);
  expectStock();
  assert(adaptiveDiagSnapshot().compatLevel == 1);
  resetAptxAdaptiveNegotiation();
  originalDisableCurrentCodec = nullptr;
}

void checkPeerSepAbortOrder() {
  struct Stream {
    unsigned peerSeid{10}, abortSeid{}, delegated{};
  };
  const auto original = originalAvdtRej.load();
  const auto previousCodec = lastTxCodec.load();
  avdtScbSndAbort = [](void *scb, void *data) {
    assert(scb && !data);
    auto &stream = *static_cast<Stream *>(scb);
    assert(!stream.delegated && !stream.abortSeid);
    stream.abortSeid = stream.peerSeid;
  };
  originalAvdtRej = [](void *scb, Info) {
    if (!scb) return;
    auto &stream = *static_cast<Stream *>(scb);
    ++stream.delegated;
    stream.peerSeid = 0;
  };
  const uint8_t open[]{0x31, 0, 1, 10, 6}, busy[]{0x13, 1, 2, 10, 3};
  const auto reject = [](Info data, bool expectAbort) {
    Stream stream{};
    const auto hits = avdtRejAbortHits.load();
    avdtSetconfigRejHook(&stream, data);
    assert(stream.delegated == 1 && !stream.peerSeid);
    assert(stream.abortSeid == (expectAbort ? 10u : 0u) && avdtRejAbortHits == hits + expectAbort);
  };
  lastTxCodec = 0;
  reject(open, true);
  assert(std::strstr(nativeEvents.read().data(), "AVDT_ABORT_REJ err=31 sig=6 tx=SBC"));
  reject(busy, false);
  reject(nullptr, false);
  avdtSetconfigRejHook(nullptr, open);
  masterEnabled = false;
  reject(open, false);
  masterEnabled = true;
  lastTxCodec = vendorCodec(0xd7, 0xad);
  reject(open, true);
  assert(!consumeAptxAdaptiveTransientRetry());
  reject(busy, false);
  reject(busy, false);
  readStatus();
  assert(status.find(";avdt_rej_abort_hits=2;") != status.npos);
  assert(std::strstr(nativeEvents.read().data(), "AVDT_ABORT_REJ err=31 sig=6 tx=aptX-AD"));
  assert(!std::strstr(nativeEvents.read().data(), "AVDT_ABORT_REJ err=13 sig=3"));
  avdtScbSndAbort = nullptr;
  reject(open, false);
  originalAvdtRej = original;
  lastTxCodec = previousCodec;
  resetAptxAdaptiveNegotiation();
}

void checkCoreDiagnostics() {
  ready = unlockAptxAdaptive = aptxAdReady = false;
  originalAvdtPrs = nullptr;
  originalAvdtBld = nullptr;
  originalAvdtRej = originalAvdtRsp = nullptr;
  targets = {.supported = 1, .avdtMsgPrsCfg = 2, .avdtMsgBldCfg = 3,
             .avdtSetconfigRej = 4, .avdtSetconfigRsp = 5, .avdtScbSndAbortReq = 7, .btaAvCoDisableCurrentCodec = 6};
  static int calls{};
  static bool failDisable = true;
  installHook = [](void *entry, void *hook, void **backup) {
    ++calls;
    assert(reinterpret_cast<Address>(entry) == Address(calls));
    if (calls == 4) assert(hook == reinterpret_cast<void *>(avdtSetconfigRejHook));
    if (calls == 5) assert(hook == reinterpret_cast<void *>(avdtSetconfigRspHook));
    if (calls == 6) {
      assert(hook == reinterpret_cast<void *>(btaAvCoDisableCurrentCodecHook));
      if (failDisable) return -7;
    }
    *backup = reinterpret_cast<void *>(stockSupport);
    return 0;
  };
  installTargets();
  assert(ready && calls == 6 && originalAvdtPrs && originalAvdtBld && originalAvdtRej && originalAvdtRsp);
  assert(!originalDisableCurrentCodec && !coreFailRc);
  assert(reinterpret_cast<Address>(avdtScbSndAbort.load()) == 7);
  image.baseAddress = 1;
  readStatus();
  assert(status.find(";rva_avdt_abort=0x6;") != status.npos);
  const auto configure = Java_net_ryuya_1dev_galaxycodectools_nativebridge_NativeBindings_configure;
  configure(nullptr, nullptr, false, true, true, true, false, 4501, false);
  assert(!avdtScbSndAbort);
  configure(nullptr, nullptr, true, true, true, true, false, 4501, false);
  assert(reinterpret_cast<Address>(avdtScbSndAbort.load()) == 7 && calls == 6);
  calls = 0;
  failDisable = false;
  targets.avdtScbSndAbortReq = 0;
  originalAvdtPrs = nullptr;
  originalAvdtBld = nullptr;
  originalAvdtRej = originalAvdtRsp = nullptr;
  installTargets();
  assert(ready && calls == 6 && originalDisableCurrentCodec && !avdtScbSndAbort);
  readStatus();
  assert(status.find(";rva_disable_codec=0x5;") != status.npos);
}

// Override の並びは録音入力、再生出力の順。会話以外の用途はそのまま残す。
static_assert(adjustLeAudioVoipContext({0x0002, 0x0002}, 0) == LeAudioVoipContext{0, 4});
static_assert(adjustLeAudioVoipContext({0x0002, 0x0000}, 0) == LeAudioVoipContext{0, 0});
static_assert(adjustLeAudioVoipContext({0x0000, 0x0002}, 0) == LeAudioVoipContext{0, 4});
static_assert(adjustLeAudioVoipContext({0x0002, 0x0006}, 0) == LeAudioVoipContext{0, 4});
static_assert(adjustLeAudioVoipContext({0x0002, 0x0002}, 1) == LeAudioVoipContext{2, 2});
static_assert(adjustLeAudioVoipContext({0x0020, 0x0010}, 0) == LeAudioVoipContext{0x20, 0x10});

// エンコード情報の VoIP フラグは実通話中だけ維持する。
static_assert(adjustLeAudioVoipContext({2, 2, 1}, 0) == LeAudioVoipContext{0, 4, 0});
static_assert(adjustLeAudioVoipContext({2, 0, 1}, 0) == LeAudioVoipContext{0, 0, 0});
static_assert(adjustLeAudioVoipContext({2, 2, 1}, 255) == LeAudioVoipContext{2, 2, 1});

void checkLeAudioContextOverride() {
  static uint8_t manager[16]{};
  static uint16_t contexts[2]{2, 2};
  static uint16_t sink{}, source{};
  static bool copied{}, fail = true;
  static unsigned calls{};
  static const auto stock = +[](void *self, const uint16_t *values) {
    ++calls;
    assert(!self || self == manager);
    copied = values && values != contexts;
    sink = values ? values[0] : 0;
    source = values ? values[1] : 0;
  };
  installHook = [](void *entry, void *hook, void **backup) {
    if (reinterpret_cast<Address>(entry) == targets.supported) {
      *backup = reinterpret_cast<void *>(stockSupport);
      return 0;
    }
    assert(reinterpret_cast<Address>(entry) == targets.leAudioContextOverride);
    assert(hook == reinterpret_cast<void *>(leAudioContextOverrideHook));
    if (fail) return -1;
    *backup = reinterpret_cast<void *>(stock);
    return 0;
  };
  examined = masterEnabled = true;
  ready = false;
  image.baseAddress = 0x1000;
  targets = {.supported = 0x1100, .leAudioContextOverride = 0x1200};
  installTargets();
  assert(ready && !leVoipCtxReady && !originalLeAudioContextOverride.load());
  fail = false;
  ready = false;
  targets.supported = 0;
  installTargets();
  assert(!ready && leVoipCtxReady && originalLeAudioContextOverride.load() == stock);
  assert(std::string_view(state.load()) == "signature_not_found");
  const auto configure = Java_net_ryuya_1dev_galaxycodectools_nativebridge_NativeBindings_configureCallAudio;
  leAudioContextOverrideHook(manager, contexts);
  assert(!copied && sink == 2 && source == 2);
  configure(nullptr, nullptr, JNI_TRUE);
  for (auto call : {1, 255}) {
    manager[0x0e] = call;
    leAudioContextOverrideHook(manager, contexts);
    assert(!copied && sink == 2 && source == 2);
  }
  manager[0x0e] = 0;
  leAudioContextOverrideHook(nullptr, contexts);
  assert(!copied && sink == 2 && source == 2);
  leAudioContextOverrideHook(manager, nullptr);
  assert(!copied && calls == 5 && !leVoipCtxHits);
  leAudioContextOverrideHook(manager, contexts);
  assert(copied && sink == 0 && source == 4 && contexts[0] == 2 && contexts[1] == 2);
  contexts[0] = 0;
  contexts[1] = 0x12;
  leAudioContextOverrideHook(manager, contexts);
  assert(copied && sink == 0 && source == 0x10);
  contexts[0] = 0x22;
  contexts[1] = 0x10;
  leAudioContextOverrideHook(manager, contexts);
  assert(copied && sink == 0x20 && source == 0x10);
  contexts[0] = 0;
  leAudioContextOverrideHook(manager, contexts);
  assert(!copied && sink == 0 && source == 0x10);
  configure(nullptr, nullptr, JNI_FALSE);
  contexts[0] = 2;
  leAudioContextOverrideHook(manager, contexts);
  assert(!copied && sink == 2 && source == 0x10 && calls == 10 && leVoipCtxHits == 3);
  masterEnabled = false;
  configure(nullptr, nullptr, JNI_TRUE);
  leAudioContextOverrideHook(manager, contexts);
  assert(!copied && sink == 2 && calls == 11 && leVoipCtxHits == 3);
  masterEnabled = true;
  configure(nullptr, nullptr, JNI_FALSE);
  readStatus();
  assert(status.find(";le_voip_ctx_ready=1;le_voip_ctx_hits=3;rva_le_voip_ctx=0x200;") != status.npos);
}

void checkLeAudioEncodingMetadata() {
  struct Manager {
    uint64_t header;
    uint16_t sink, source, decoding;
    uint8_t inCall, inVoip;
    bool operator==(const Manager &) const = default;
  };
  static_assert(sizeof(Manager) == 16);
  static Manager manager{}, updated{};
  static unsigned calls{};
  static bool fail = true;
  static const auto stock = +[](void *self, const void *tracks) {
    ++calls;
    assert(tracks == &updated);
    if (self) *static_cast<Manager *>(self) = updated;
  };
  installHook = [](void *entry, void *hook, void **backup) {
    const auto address = reinterpret_cast<Address>(entry);
    if (address == targets.supported) {
      *backup = reinterpret_cast<void *>(stockSupport);
      return 0;
    }
    if (address == targets.leAudioContextOverride) return -1;
    assert(address == targets.leAudioEncodingMetadata && hook == reinterpret_cast<void *>(leAudioEncodingMetadataHook));
    if (fail) return -1;
    *backup = reinterpret_cast<void *>(stock);
    return 0;
  };
  originalLeAudioContextOverride = nullptr;
  leVoipCtxHits = 0;
  ready = false;
  examined = true;
  image.baseAddress = 0x1000;
  targets = {.supported = 0x1100, .leAudioContextOverride = 0x1200, .leAudioEncodingMetadata = 0x1300};
  installTargets();
  assert(ready && !leVoipCtxReady && !originalLeAudioEncodingMetadata.load());
  fail = false;
  installTargets();
  assert(ready && leVoipCtxReady && !originalLeAudioContextOverride.load() && originalLeAudioEncodingMetadata == stock);

  // 純正が呼び出し中に通話状態を更新する。復号側と先頭の領域は常に保存する。
  const auto expect = [&](uint16_t sink, uint16_t source, uint8_t voip, unsigned hits) {
    const Manager expected{updated.header, sink, source, updated.decoding, updated.inCall, voip};
    const auto before = calls;
    leAudioEncodingMetadataHook(&manager, &updated);
    assert(calls == before + 1 && manager == expected && leVoipCtxHits == hits);
  };
  updated = {0x1234, 2, 2, 0x8022, 0, 1};
  keepHighQualityInVoip = false;
  expect(2, 2, 1, 0);
  keepHighQualityInVoip = true;
  leAudioEncodingMetadataHook(nullptr, &updated);
  assert(calls == 2 && !leVoipCtxHits);
  masterEnabled = false;
  expect(2, 2, 1, 0);
  masterEnabled = true;
  for (auto call : {1, 255}) {
    updated.inCall = call;
    expect(2, 2, 1, 0);
  }
  updated.inCall = 0;
  expect(0, 4, 0, 1);
  updated.inVoip = 0;
  updated.sink = 0x8020;
  updated.source = 0x12;
  expect(0x8020, 0x10, 0, 2);
  updated.sink = 0x22;
  updated.source = 0;
  expect(0x20, 0, 0, 3);
  updated.sink = 0;
  expect(0, 0, 0, 3);
  updated.inVoip = 1;
  expect(0, 0, 0, 4);
  keepHighQualityInVoip = false;
  readStatus();
  assert(status.find(";le_voip_ctx_ready=1;le_voip_ctx_hits=4;rva_le_voip_ctx=0x200;rva_le_voip_enc=0x300;") != status.npos);
}

void checkLeAudioPreferredMatch() {
  static VectorView ase{0x2000, 0x2300, 0x3000}, req{0x4000, 0x4100, 0x4200};
  static unsigned delegated{}, checked{}, rejectAt{};
  static const auto match = +[](const void *configs, const void *requirements, uint8_t channels) {
    assert(requirements == &req && channels == 2);
    if (configs == &ase) {
      ++delegated;
      return true;
    }
    const auto &single = *static_cast<const VectorView *>(configs);
    assert(single.begin == ase.begin + checked * targets.leAudioAseStride);
    assert(single.end == single.begin + targets.leAudioAseStride && single.cap == single.end);
    return ++checked != rejectAt;
  };
  static bool fail = true;
  installHook = [](void *entry, void *hook, void **backup) {
    if (reinterpret_cast<Address>(entry) == targets.supported) {
      *backup = reinterpret_cast<void *>(stockSupport);
      return 0;
    }
    assert(reinterpret_cast<Address>(entry) == targets.leAudioPreferredMatch);
    assert(hook == reinterpret_cast<void *>(leAudioPreferredMatchHook));
    if (fail) return -1;
    *backup = reinterpret_cast<void *>(match);
    return 0;
  };
  masterEnabled = ready = false;
  examined = true;
  image.baseAddress = 0x1000;
  targets = {.supported = 0x1100, .leAudioPreferredMatch = 0x1140, .leAudioAseStride = 0x180, .leAudioReqStride = 0x100};
  installTargets();
  assert(ready && !leAudioPrefMatchReady && !originalLeAudioPreferredMatch.load());
  const auto invoke = [] { return leAudioPreferredMatchHook(&ase, &req, 2); };
  assert(!invoke());
  fail = false;
  installTargets();
  assert(ready && leAudioPrefMatchReady && originalLeAudioPreferredMatch.load() == match);
  Java_net_ryuya_1dev_galaxycodectools_nativebridge_NativeBindings_configureLeAudio(nullptr, nullptr, JNI_TRUE);
  assert(invoke() && delegated == 1);
  Java_net_ryuya_1dev_galaxycodectools_nativebridge_NativeBindings_configureLeAudio(nullptr, nullptr, JNI_FALSE);
  masterEnabled = true;
  assert(invoke() && delegated == 2);
  Java_net_ryuya_1dev_galaxycodectools_nativebridge_NativeBindings_configureLeAudio(nullptr, nullptr, JNI_TRUE);
  assert(invoke() && checked == 2 && leAudioPrefMatchHits == 1);
  assert(ase.begin == 0x2000 && ase.end == 0x2300 && ase.cap == 0x3000);
  checked = 0;
  rejectAt = 2;
  ase.end = ase.begin + 8 * targets.leAudioAseStride;
  assert(!invoke() && checked == 2 && leAudioPrefMatchHits == 1);
  checked = rejectAt = 0;
  assert(invoke() && checked == 8 && leAudioPrefMatchHits == 2);
  // 範囲外、端数、単一の ASE、左右別の要求はそのまま純正関数へ渡す。
  for (auto end : {0x2d80, 0x2301, 0x2180, 0x2000, 0x1fff}) {
    ase.end = end;
    assert(invoke());
  }
  ase.end = 0x2300;
  req.end = 0x4200;
  assert(invoke());
  req.end = 0x4101;
  assert(invoke());
  assert(delegated == 9 && checked == 8 && leAudioPrefMatchHits == 2);
  readStatus();
  assert(status.find(";le_pref_match_ready=1;le_pref_match_hits=2;rva_le_pref_match=0x140;"
                     "le_ase_stride=0x180;le_req_stride=0x100;rva_avdt_prs=") != status.npos);
}

void checkBluetoothProperties() {
  static unsigned sysCalls{}, osiCalls{};
  static const auto sys = +[](const char *key) -> uint16_t {
    ++sysCalls;
    return key ? 0x0100u : 0;
  };
  static const auto osi = +[](const char *, bool fallback) {
    ++osiCalls;
    return fallback;
  };
  static bool failSys = true;
  installHook = [](void *entry, void *hook, void **backup) {
    const auto address = reinterpret_cast<Address>(entry);
    if (address == targets.supported) {
      *backup = reinterpret_cast<void *>(stockSupport);
    } else if (address == targets.sysPropOptionalBool) {
      assert(hook == reinterpret_cast<void *>(sysPropOptionalBoolHook));
      if (failSys) return -1;
      *backup = reinterpret_cast<void *>(sys);
    } else {
      assert(address == targets.osiPropGetBool && hook == reinterpret_cast<void *>(osiPropGetBoolHook));
      *backup = reinterpret_cast<void *>(osi);
    }
    return 0;
  };
  examined = true;
  image.baseAddress = 0x1000;
  targets = {.supported = 0x1100, .sysPropOptionalBool = 0x1200, .osiPropGetBool = 0x1300};
  installTargets();
  assert(ready && !originalSysPropOptionalBool.load() && originalOsiPropGetBool.load() == osi);
  failSys = false;
  installTargets();
  assert(ready && originalSysPropOptionalBool.load() == sys);
  const auto configure = Java_net_ryuya_1dev_galaxycodectools_nativebridge_NativeBindings_configureBluetoothExtensions;
  masterEnabled = false;
  configure(nullptr, nullptr, JNI_TRUE, JNI_TRUE);
  assert(sysPropOptionalBoolHook(aptxVoiceKey) == 0x0100 && !osiPropGetBoolHook(leCodecExtKey, false));
  masterEnabled = true;
  configure(nullptr, nullptr, JNI_TRUE, JNI_FALSE);
  assert(sysPropOptionalBoolHook(aptxVoiceKey) == 0x0101 && osiPropGetBoolHook(aptxVoiceKey, false));
  assert(!osiPropGetBoolHook(leCodecExtKey, false) && sysPropOptionalBoolHook(leCodecExtKey) == 0x0100);
  assert(sysPropOptionalBoolHook(nullptr) == 0 && osiPropGetBoolHook(nullptr, true));
  configure(nullptr, nullptr, JNI_FALSE, JNI_TRUE);
  assert(sysPropOptionalBoolHook(aptxVoiceKey) == 0x0100 && !osiPropGetBoolHook(aptxVoiceKey, false));
  assert(osiPropGetBoolHook(leCodecExtKey, false));
  assert(osiPropGetBoolHook("persist.vendor.qcom.bluetooth.lossless_aptx_adaptive_le.enabled", false));
  assert(!osiPropGetBoolHook("bluetooth.core.le_audio.codec_extension_aidl.enabled.extra", false));
  assert(sysCalls == 4 && osiCalls == 5);
  readStatus();
  assert(status.find(";aptx_voice_prop_ready=1;aptx_voice_prop_hits=2;rva_sys_prop_opt=0x200;"
                     "osi_prop_bool_ready=1;le_codec_ext_prop_hits=2;rva_osi_prop_bool=0x300;") != status.npos);
}

void checkStartDiagnostics() {
  static uint8_t handles[]{3, 7};
  static int rejected{}, requests{};
  static uint16_t result{};
  originalStartRejected = [](void *scb, Info data) {
    assert(scb == handles && data == (rejected == 0 ? nullptr : handles));
    ++rejected;
  };
  originalAvdtStartReq = [](Info values, uint8_t count) {
    assert(values == handles && count == 2 && values[0] == 3 && values[1] == 7);
    ++requests;
    return result;
  };
  btaAvStartRejectedHook(handles, nullptr);
  btaAvStartRejectedHook(handles, handles);
  assert(rejected == 2 && avdtStartRejHits == 2);
  assert(avdtStartReqHook(handles, 2) == 0 && !avdtStartReqFail);
  result = 0x101;
  assert(avdtStartReqHook(handles, 2) == result && avdtStartReqFail == 1);
  result = 0;
  assert(avdtStartReqHook(handles, 2) == 0 && avdtLastStartReqRc == 0x101);
  unlockAptxAdaptive = false;
  result = 7;
  btaAvStartRejectedHook(handles, handles);
  assert(avdtStartReqHook(handles, 2) == result && requests == 4 && rejected == 3);
  unlockAptxAdaptive = true;
  readStatus();
  const auto start = status.find("rva_start_rej=0x1b;avdt_start_rej_hits=2;rva_avdt_start_req=0x1c;"
                                 "avdt_start_req_fail=1;avdt_last_start_req_rc=257;");
  assert(start != status.npos && start > status.find(";rva_offload_rsp="));
  const auto events = nativeEvents.read();
  assert(std::strstr(events.data(), "AVDT_START_REJ data=0"));
  assert(std::strstr(events.data(), "AVDT_START_REQ rc=257"));
  assert(!std::strstr(events.data(), "AVDT_START_REQ rc=7"));
}

void checkPlaybackHooks() {
  static int responses{};
  originalOffloadRsp = [](Info) { ++responses; };
  originalA2dpStarted = [](const void *peer, Info data, bool local, bool pending) {
    assert(peer == nullptr && local);
    return data && pending;
  };
  originalStartRequest = [](void *, bool lowLatency) -> uint8_t { return lowLatency ? 0xfe : 1; };
  originalUpdateConfig = [](void *, const void *config) { return config != nullptr; };
  originalStartSession = [](void *self) { return self ? -22 : 0; };
  originalOffload = [](void *, void *) {};
  btaAvVendorOffloadStartHook(nullptr, nullptr);
  uint8_t param[16]{0x34, 0x12};
  btaAvOffloadRspHook(nullptr);
  btaAvOffloadRspHook(param);
  param[2] = 1;
  btaAvOffloadRspHook(param);
  assert(responses == 3 && !offloadResponse.hits);
  const uint8_t success[]{0}, rejected[]{0x12, 3};
  Info buffer = success;
  std::memcpy(param + 8, &buffer, sizeof(buffer));
  btaAvOffloadRspHook(param);
  assert(offloadResponse.hits == 1 && !offloadResponse.failures && offloadResponse.last == 0x12340000);
  buffer = rejected;
  std::memcpy(param + 8, &buffer, sizeof(buffer));
  param[2] = 2;
  btaAvOffloadRspHook(param);
  assert(responses == 5);
  assert(!btifA2dpOnStartedHook(nullptr, nullptr, true, false));
  const uint8_t start[]{0, 0, 7, 1, 1};
  assert(btifA2dpOnStartedHook(nullptr, start, true, true));
  assert(halClientUpdateAudioConfigHook(nullptr, start));
  assert(!halClientStartSessionHook(nullptr));
  for (int i = 0; i < 40; ++i) {
    assert(a2dpTransportStartRequestHook(nullptr, true) == 0xfe);
    assert(!halClientUpdateAudioConfigHook(nullptr, nullptr));
    assert(halClientStartSessionHook(param) == -22);
  }
  readStatus();
  assert(status.find("rva_offload_rsp=0x15;rva_a2dp_started=0x16;rva_hal_start_req=0x17;"
                     "rva_hal_upd_cfg=0x18;rva_hal_start_ses=0x19;") != status.npos);
  assert(status.find("offload_req_hits=3;offload_rsp_hits=2;offload_rsp_fail=1;"
                     "offload_rsp_last_status=0x12;offload_rsp_last_subop=3;") != status.npos);
  assert(status.find("a2dp_started_hits=2;a2dp_started_fail=1;a2dp_started_last_status=7;"
                     "a2dp_started_last_suspending=1;") != status.npos);
  assert(status.find("hal_start_req_hits=40;hal_start_req_last_ack=254;hal_upd_cfg_hits=41;hal_upd_cfg_fail=40;"
                     "hal_start_ses_hits=41;hal_start_ses_fail=40;hal_start_ses_last_rc=-22;"
                     "hal_start_req_low_latency=1;hal_upd_cfg_last_ok=0;") != status.npos);
  const auto events = nativeEvents.read();
  for (const auto line : {"OFFLOAD_REQ ad=1", "OFFLOAD_REQ ad=0", "OFFLOAD_RSP op=1234 sub=3 st=12",
                          "A2DP_STARTED st=7 susp=1 pend=1 ok=1", "HAL_START_REQ ack=254 ll=1",
                          "HAL_UPD_CFG ok=0", "HAL_START_SES rc=-22"})
    assert(std::strstr(events.data(), line));
  unlockAptxAdaptive = false;
  assert(a2dpTransportStartRequestHook(nullptr, false) == 1 && halStartRequest.hits == 40);
  assert(halClientStartSessionHook(param) == -22 && halStartSession.hits == 42);
  unlockAptxAdaptive = true;
  assert(status.find("hal_upd_cfg_atag=-1;hal_upd_cfg_ctype=-1;hal_upd_cfg_stag=-1;"
                     "hal_start_ses_type=-1;hal_start_ses_atag=-1;hal_start_ses_ctype=-1;"
                     "hal_start_ses_stag=-1;hal_start_ses_hz=-1;") != status.npos);

  adaptive.halTransportOff = 0x20;
  adaptive.halAudioTagOff = 0x78;
  adaptive.halTransportAudioTagOff = 0x80;
  uint8_t client[0x28]{}, transport[0x84]{2};
  Info pointer = transport;
  std::memcpy(client + 0x20, &pointer, sizeof(pointer));
  transport[0x80] = 1;
  transport[0x10] = 8;
  transport[0x68] = 4;
  auto setRate = [&](int rate) { std::memcpy(transport + 0x28, &rate, sizeof(rate)); };
  resetAptxAdaptiveNegotiation();
  setAptxAdaptiveLowLatency(true);
  setRate(48000);
  originalStartSession = [](void *) { return -16; };
  assert(halClientStartSessionHook(client) == -16 && !adaptiveDiagSnapshot().llFallback);
  originalStartSession = [](void *) { return -71; };
  setRate(96000);
  assert(halClientStartSessionHook(client) == -71 && !adaptiveDiagSnapshot().llFallback);
  setRate(48000);
  assert(halClientUpdateAudioConfigHook(client, transport + 8));
  assert(halClientStartSessionHook(client) == -71);
  assert(adaptiveDiagSnapshot().llFallback && !shouldUseAptxAdaptiveLowLatency(48000));
  assert(std::strstr(nativeEvents.read().data(), "AD_LL_FB reason=hal_start"));
  setAptxAdaptiveLowLatency(false);
  readStatus();
  assert(status.size() < 6144);
  assert(status.find("hal_upd_cfg_atag=1;hal_upd_cfg_ctype=8;hal_upd_cfg_stag=4;"
                     "hal_start_ses_type=2;hal_start_ses_atag=1;hal_start_ses_ctype=8;"
                     "hal_start_ses_stag=4;hal_start_ses_hz=48000;") != status.npos);
  setRate(44100);
  assert(halClientStartSessionHook(client) == -71);
  const auto failures = nativeEvents.read();
  for (const auto line : {"HAL_UPD_CFG ok=1 atag=1 ctype=8 stag=4",
                          "HAL_START_SES rc=-71 ses=2 atag=1 ctype=8 stag=4 hz=48000",
                          "HAL_START_SES rc=-71 ses=2 atag=1 ctype=8 stag=4 hz=44100"})
    assert(std::strstr(failures.data(), line));
  originalStartSession = [](void *) { return 0; };
  transport[0x68] = 2;
  assert(!halClientStartSessionHook(client));
  assert(halStartSession.snapshot().config.sampleRateHz == 0);
  recordEvent("TEST", "marker");
  const auto before = nativeEvents.read();
  for (int i = 0; i < 40; ++i) assert(!halClientStartSessionHook(client));
  assert(nativeEvents.read() == before);
  transport[0x80] = 0;
  assert(!halClientStartSessionHook(client));
  assert(halStartSession.snapshot().config.codecType == -1);
  std::memset(client, 0, sizeof(client));
  assert(!halClientStartSessionHook(client));
  assert(halStartSession.snapshot().config == HalConfig{});
  adaptive.halTransportOff = adaptive.halAudioTagOff = adaptive.halTransportAudioTagOff = 0;
}

void checkHalUpdateRecovery() {
  const auto saved = adaptive;
  adaptive.halAudioTagOff = 0x68;
  adaptive.halTransportAudioTagOff = 0x70;
  adaptive.halSehAidl = true;
  unlockAptxAdaptive = false;
  assert(enabled() && !playbackDiagnosticsEnabled() && effectiveSbcXqMode() == SbcXqMode::Off);
  const auto sessions = halStartSession.hits.exchange(0);
  struct Client {
    std::array<int, 0x6c / 4> config{};
    uint8_t transport[0x74]{1};
    Info pointer = transport;
    int updates{}, starts{}, startRc{};
    bool started{}, reenter{}, reject{}, disconnect{};
  };
  adaptive.halTransportOff = offsetof(Client, pointer);
  assert(adaptive.hasLdacLayout());
  a2dpHalStarted = false;
  originalUpdateConfig = [](void *self, const void *config) {
    auto &client = *static_cast<Client *>(self);
    assert(config == client.config.data());
    ++client.updates;
    return client.started && !client.reject;
  };
  originalStartSession = [](void *self) {
    auto &client = *static_cast<Client *>(self);
    assert(++client.starts == 1);
    if (client.reenter) assert(!halClientUpdateAudioConfigHook(self, client.config.data()));
    if (client.disconnect)
      Java_net_ryuya_1dev_galaxycodectools_nativebridge_NativeBindings_resetAptxAdaptiveNegotiation(
          nullptr, nullptr, nullptr);
    client.started = client.startRc == 0;
    return client.startRc;
  };
  auto update = [](Client &client) { return halClientUpdateAudioConfigHook(&client, client.config.data()); };
  Client first, other;
  other.transport[0] = 2;
  assert(!update(other) && !other.starts && other.updates == 1);
  assert(halClientStartSessionHook(&first) == 0 && halStartSession.hits == 1 && a2dpHalStarted);
  assert(update(first) && first.starts == 1 && first.updates == 1);
  assert(update(other) && other.starts == 1 && other.updates == 3);
  assert(std::strstr(nativeEvents.read().data(), "HAL_UPD_REC rc=0 ok=1 atag=0"));
  for (int session : {3, 4, 5, 8}) {
    Client nonA2dp;
    nonA2dp.transport[0] = session;
    assert(!update(nonA2dp) && !nonA2dp.starts && nonA2dp.updates == 1);
  }
  Client unknown;
  unknown.pointer = nullptr;
  assert(!update(unknown) && !unknown.starts);
  adaptive.halTransportOff = 0;
  Client noLayout;
  assert(!update(noLayout) && !noLayout.starts);
  adaptive.halTransportOff = offsetof(Client, pointer);
  for (int tag : {2, 3}) {
    Client le;
    le.config.back() = tag;
    assert(!update(le) && !le.starts && le.updates == 1);
  }
  Client busy;
  busy.config.back() = 1;
  busy.startRc = -16;
  assert(!update(busy) && busy.starts == 1 && busy.updates == 1);
  assert(std::strstr(nativeEvents.read().data(), "HAL_UPD_REC rc=-16 ok=0 atag=1"));
  Client nested;
  nested.config.back() = 1;
  nested.reenter = true;
  assert(update(nested) && nested.starts == 1 && nested.updates == 3 && !inUpdateRecover);
  Client rejected;
  rejected.reject = true;
  assert(!update(rejected) && rejected.starts == 1 && rejected.updates == 2);
  Client disabled;
  masterEnabled = false;
  assert(!update(disabled) && !disabled.starts);
  masterEnabled = true;
  readStatus();
  assert(status.find(";hal_upd_rec=4/2;") != status.npos);
  Java_net_ryuya_1dev_galaxycodectools_nativebridge_NativeBindings_resetAptxAdaptiveNegotiation(
      nullptr, nullptr, nullptr);
  Client failed, hearingAid, disconnected, resumed, waiting;
  failed.startRc = -71;
  hearingAid.transport[0] = 3;
  disconnected.disconnect = true;
  assert(!a2dpHalStarted && !update(waiting) && !waiting.starts);
  assert(halClientStartSessionHook(&failed) == -71 && !a2dpHalStarted);
  assert(!halClientStartSessionHook(&hearingAid) && !a2dpHalStarted);
  assert(!halClientStartSessionHook(&disconnected) && !a2dpHalStarted);
  assert(!update(waiting) && !waiting.starts);
  Client busyHearingAid;
  busyHearingAid.transport[0] = 3;
  busyHearingAid.startRc = -16;
  assert(halClientStartSessionHook(&busyHearingAid) == -16 && !a2dpHalStarted);
  resumed.startRc = -16;
  assert(halClientStartSessionHook(&resumed) == -16 && a2dpHalStarted);
  const auto generation = a2dpHalGeneration.load();
  Java_net_ryuya_1dev_galaxycodectools_nativebridge_NativeBindings_configureAptxAdaptive(nullptr, nullptr, false);
  assert(a2dpHalStarted && a2dpHalGeneration == generation);
  assert(update(waiting) && waiting.starts == 1);
  originalStartSession = nullptr;
  assert(!update(disabled) && !disabled.starts);
  halStartSession.hits = sessions;
  adaptive = saved;
  unlockAptxAdaptive = true;
}

void checkLdacFallback() {
  unlockAptxAdaptive = false;
  offloadLdac = true;
  adaptive.halTransportOff = 0x20;
  adaptive.halAudioTagOff = 0x70;
  adaptive.halTransportAudioTagOff = 0x78;
  uint8_t client[0x28]{};
  static uint8_t transport[0x84]{2};
  Info pointer = transport;
  std::memcpy(client + 0x20, &pointer, sizeof(pointer));
  transport[0x78] = transport[0x80] = 1;
  transport[0x10] = 5;
  transport[0x68] = 2;
  const int hz = 96000, bitrate = 660000;
  std::memcpy(transport + 0x28, &hz, sizeof(hz));
  std::memcpy(transport + 0x14, &bitrate, sizeof(bitrate));
  auto &quality = transport[0x2d];
  static int calls, first, retry;
  originalStartSession = [](void *) {
    if (++calls == 1) {
      // LDAC の開始処理中に設定が再送されても再試行を失効させない。
      Java_net_ryuya_1dev_galaxycodectools_nativebridge_NativeBindings_configureAptxAdaptive(nullptr, nullptr, false);
      return first;
    }
    assert(calls == 2 && transport[0x2d] == 0);
    return retry;
  };
  auto run = [&](int result, int expectedCalls = 1) {
    calls = 0;
    assert(halClientStartSessionHook(client) == result && calls == expectedCalls);
    assert(!std::memcmp(transport + 0x14, &bitrate, sizeof(bitrate)));
  };
  auto before = halStartSession.snapshot();
  first = -71;
  for (int q : {1, 2, 3}) {
    quality = q;
    run(0, 2);
    assert(!quality && ldacHalFallbackHits == unsigned(q));
    const auto after = halStartSession.snapshot();
    assert(!after.result && after.hits == before.hits + q && after.failures == before.failures);
    assert(after.config.sampleRateHz == hz && after.config.codecType == 5);
  }
  readStatus();
  assert(status.find(";ldac_hal_fb_hits=3;") != status.npos);
  assert(std::strstr(nativeEvents.read().data(), "LDAC_HAL_FB q=3->0"));
  quality = 3;
  retry = -22;
  run(-71, 2);
  assert(quality == 3 && halStartSession.snapshot().result == -71);
  assert(halStartSession.failures == before.failures + 1);
  for (int rc : {0, -16}) {
    first = rc;
    run(rc);
    assert(quality == 3 && halStartSession.failures == before.failures + 1);
  }
  first = -71;
  for (int q : {0, 4, 255}) {
    quality = q;
    run(first);
    assert(quality == q);
  }
  quality = 1;
  for (int offset : {0, 0x78, 0x10, 0x68}) {
    transport[offset] ^= 1;
    run(first);
    transport[offset] ^= 1;
  }
  adaptive.halTransportAudioTagOff = 0x80;
  run(first);
  adaptive.halTransportAudioTagOff = 0x78;
  for (auto gate : {&masterEnabled, &ready, &offloadLdac}) {
    *gate = false;
    run(first);
    *gate = true;
  }
  // 復旧経路でも LDAC の拒否を一度だけ再試行し、成功時だけ構成を再送する。
  static int updates;
  const auto savedUpdate = originalUpdateConfig.exchange(+[](void *, const void *) { return ++updates == 2; });
  calls = retry = updates = 0;
  assert(halClientUpdateAudioConfigHook(client, transport + 8));
  assert(calls == 2 && updates == 2 && !quality && ldacHalFallbackHits == 4);
  originalUpdateConfig = savedUpdate;
  quality = 1;
  std::memset(client, 0, sizeof(client));
  run(first);
  adaptive.halTransportOff = 0;
  run(first);
  assert(quality == 1 && ldacHalFallbackHits == 4);
  adaptive.halTransportAudioTagOff = adaptive.halAudioTagOff = 0;
  offloadLdac = false;
  unlockAptxAdaptive = true;
}

void checkHalPayloadPositions() {
  // 先頭の仮想関数表と共用体の配置は別々に検査する。別の品質位置には番兵を置く。
  const auto saved = adaptive;
  offloadLdac = true;
  adaptive.halTransportOff = 0x68;
  for (int layout : {0, 1, 2}) {
    const bool seh = layout == 2;
    const size_t base = layout == 0 ? 8 : 16;
    const size_t codec = base + (seh ? 0 : 8);
    adaptive.halSehAidl = seh;
    adaptive.halAudioTagOff = seh ? 0x68 : (layout == 0 ? 0x78 : 0x70);
    adaptive.halTransportAudioTagOff = seh ? 0x78 : 0x80;
    uint8_t client[0x70]{}, transport[0x84]{};
    Info pointer = transport;
    std::memcpy(client + 0x68, &pointer, sizeof(pointer));
    transport[base - 8] = 2;
    transport[adaptive.halTransportAudioTagOff] = 1;
    transport[codec] = 5;
    transport[codec + 0x58] = 2;
    const int hz = 88200;
    std::memcpy(transport + codec + 0x18, &hz, sizeof(hz));
    transport[codec + 0x1d] = 3;
    transport[codec == 16 ? 0x35 : 0x2d] = 1;
    const auto before = std::to_array(transport);
    assert(halClientUpdateAudioConfigHook(client, transport + base));
    const auto sent = halUpdateConfig.snapshot().config;
    assert(sent.audioTag == 1 && sent.codecType == 5 && sent.specificTag == 2);
    static int calls;
    calls = 0;
    originalStartSession = [](void *self) {
      Info data;
      std::memcpy(&data, static_cast<Info>(self) + 0x68, sizeof(data));
      const size_t quality = adaptive.halSehAidl || adaptive.halAudioTagOff == 0x78 ? 0x2d : 0x35;
      assert(data[quality] == (++calls == 1 ? 3 : 0));
      return -71;
    };
    assert(halClientStartSessionHook(client) == -71 && calls == 2);
    assert(halStartSession.snapshot().config.sampleRateHz == hz && before == std::to_array(transport));
    calls = 0;
    originalStartSession = [](void *self) {
      ++calls;
      std::memset(static_cast<uint8_t *>(self) + 0x68, 0, sizeof(Info));
      return -71;
    };
    assert(halClientStartSessionHook(client) == -71 && calls == 1 && before == std::to_array(transport));
    std::memcpy(client + 0x68, &pointer, sizeof(pointer));
    calls = 0;
    originalStartSession = [](void *self) {
      ++calls;
      uint8_t *data;
      std::memcpy(&data, static_cast<Info>(self) + 0x68, sizeof(data));
      data[adaptive.halTransportAudioTagOff] = 0;
      return -71;
    };
    assert(halClientStartSessionHook(client) == -71 && calls == 1);
    transport[adaptive.halTransportAudioTagOff] = 1;
    assert(before == std::to_array(transport));
    calls = 0;
    originalStartSession = [](void *) -> int {
      if (++calls == 1) return -71;
      throw 1;
    };
    try {
      halClientStartSessionHook(client);
      assert(false);
    } catch (int) {
      assert(calls == 2 && before == std::to_array(transport));
    }
  }
  adaptive = saved;
  offloadLdac = false;
}

// 各試行を独立したプロセスとして再現し、共有済みのフックは別の試験で検証する。
void clearVendorHooks() {
  originalHalConfig = nullptr;
  originalIndex = originalBit = originalRate = originalDepth = originalChannels = nullptr;
  originalSourceValid = originalPeerValid = nullptr;
  originalRtp = nullptr;
  originalVendorCodecTypeEquals = originalA2dpCodecEquals = nullptr;
  originalHeader = nullptr;
  originalPacketTimestamp = nullptr;
  originalEncoder = nullptr;
  originalAdjust = nullptr;
  originalName = nullptr;
  originalVendorInitCodecConfig = nullptr;
}

AptxAdaptiveTargets playbackTargets() {
  return {
      .layout = {0x1b8, 0x38, 0x58, 0x60, 0x98, 0xd0, 0x108, 0x178, 0x18c, 0x1a0, 10, 4, 7, 8, 9, true},
      .vendorSourceCodecIndex = 1, .vendorIsSourceCodecValid = 2, .vendorIsPeerSinkCodecValid = 3,
      .vendorUsesRtpHeader = 4, .vendorCodecEquals = 5, .vendorBuildCodecHeader = 6,
      .vendorGetEncoderInterface = 7, .vendorAdjustCodec = 8, .vendorGetCodecBitForBigdata = 9,
      .codecName = 10, .getTrackSampleRate = 11, .getTrackBitsPerSample = 12,
      .getTrackChannelCount = 13, .a2dpCodecToHalConfig = 14, .btaAvVendorOffloadStart = 15,
      .vendorInitCodecConfig = 16, .a2dpCodecEquals = 17,
      .avdtMsgPrsCfg = 18, .avdtMsgBldCfg = 19};
}

void checkAdaptiveHooks() {
  const auto info = buildAptxAdaptiveOta({0x10, 2});
  originalSupport = stockSupport;
  static int count{};
  static int failure{};
  static int optionalCalls{};
  installHook = [](void *entry, void *replacement, void **backup) {
    const auto address = reinterpret_cast<Address>(entry);
    if (address >= 22 && address <= 29) {
      const std::array hooks{reinterpret_cast<void *>(btaAvOffloadRspHook),
          reinterpret_cast<void *>(btifA2dpOnStartedHook), reinterpret_cast<void *>(a2dpTransportStartRequestHook),
          reinterpret_cast<void *>(halClientUpdateAudioConfigHook), reinterpret_cast<void *>(halClientStartSessionHook),
          reinterpret_cast<void *>(btmVendorSpecificCommandHook), reinterpret_cast<void *>(btaAvStartRejectedHook),
          reinterpret_cast<void *>(avdtStartReqHook)};
      assert(replacement == hooks[address - 22]);
      ++optionalCalls;
      if (failure == int(address)) return -1;
      *backup = reinterpret_cast<void *>(stockSupport);
      return 0;
    }
    if (address == 20 || address == 21) {
      ++optionalCalls;
      assert(replacement == reinterpret_cast<void *>(address == 20 ? avdtSetconfigRejHook : avdtSetconfigRspHook));
      if (failure == int(address)) return -1;
      *backup = reinterpret_cast<void *>(+[](void *, Info) {});
      return 0;
    }
    if (++count == failure) {
      --count;
      return -1;
    }
    assert(reinterpret_cast<Address>(entry) == Address(count));
    *backup = reinterpret_cast<void *>(stockSupport);
    if (count == 5) {
      assert(replacement == reinterpret_cast<void *>(vendorCodecTypeEquals));
      *backup = reinterpret_cast<void *>(stockEquals);
    } else if (count == 16) {
      assert(replacement == reinterpret_cast<void *>(vendorInitCodecConfigHook));
      *backup = reinterpret_cast<void *>(stockInit);
    } else if (count == 17) {
      assert(replacement == reinterpret_cast<void *>(a2dpCodecEqualsHook));
      *backup = reinterpret_cast<void *>(stockEquals);
    } else if (count == 18) {
      assert(replacement == reinterpret_cast<void *>(avdtMsgPrsCfgHook));
    } else if (count == 19) {
      assert(replacement == reinterpret_cast<void *>(avdtMsgBldCfgHook));
    }
    return 0;
  };
  removeHook = [](void *entry) {
    assert(reinterpret_cast<Address>(entry) == Address(count--));
    return 0;
  };
  auto t = playbackTargets();
  unlockAptxAdaptive = true;
  installAdaptiveHooks(t);
  assert(!count && !aptxAdReady);
  for (unsigned bit = 0; bit < 20; ++bit) {
    t.aptxAdFoundMask = AptxAdaptiveTargets::required ^ (1u << bit);
    t.aptxAdConflictMask = 0;
    installAdaptiveHooks(t);
    assert(!count && !aptxAdReady);
    t.aptxAdFoundMask = AptxAdaptiveTargets::required;
    t.aptxAdConflictMask = 1u << bit;
    installAdaptiveHooks(t);
    assert(!count && !aptxAdReady);
  }
  t.aptxAdConflictMask = 0;
  for (failure = 1; failure <= 19; ++failure) {
    installAdaptiveHooks(t);
    assert(!count && !aptxAdReady && !supported(5));
    assert(adFailRc == -1 && std::string_view(adFailStep.load()) != "none");
    assert(ready && std::string_view(state.load()) == "installed" && supported(13));
    assert(originalGetDecoder == stockDecoder);
  }
  installAdaptiveHooks(t);
  assert(count == 19 && aptxAdReady && !optionalCalls);
  for (auto conflict : {1, 18, 19, 21}) {
    count = 0;
    aptxAdReady = false;
    clearVendorHooks();
    t.avdtSetconfigRej = conflict;
    t.avdtSetconfigRsp = conflict == 21 ? 21 : 0;
    installAdaptiveHooks(t);
    assert(count == 19 && aptxAdReady && !optionalCalls);
  }
  t.avdtSetconfigRej = 20;
  t.avdtSetconfigRsp = 21;
  for (auto fail : {20, 21, 0}) {
    count = optionalCalls = 0;
    failure = fail;
    aptxAdReady = false;
    clearVendorHooks();
    originalAvdtRej = originalAvdtRsp = nullptr;
    installAdaptiveHooks(t);
    assert(count == 19 && aptxAdReady && optionalCalls == 2);
    assert(bool(originalAvdtRej.load()) == (fail != 20) && bool(originalAvdtRsp.load()) == (fail != 21));
  }
  // コアですでに登録された 4 箇所は再登録もロールバックもしない。
  targets.avdtMsgPrsCfg = 18;
  targets.avdtMsgBldCfg = 19;
  targets.avdtSetconfigRej = 20;
  targets.avdtSetconfigRsp = 21;
  count = optionalCalls = 0;
  aptxAdReady = false;
  clearVendorHooks();
  installAdaptiveHooks(t);
  assert(count == 17 && !optionalCalls && aptxAdReady);
  t.btaAvOffloadRsp = 22;
  t.btifA2dpOnStarted = 23;
  t.a2dpTransportStartRequest = 24;
  t.halClientUpdateAudioConfig = 25;
  t.halClientStartSession = 26;
  t.btmVendorSpecificCommand = 27;
  t.btaAvStartRejected = 28;
  t.avdtStartReq = 29;
  for (auto fail : {22, 23, 24, 25, 26, 27, 28, 29, 0}) {
    count = optionalCalls = 0;
    failure = fail;
    aptxAdReady = false;
    clearVendorHooks();
    originalVsc = nullptr;
    originalOffloadRsp = nullptr;
    originalA2dpStarted = nullptr;
    originalStartRequest = nullptr;
    originalUpdateConfig = nullptr;
    originalStartSession = nullptr;
    originalStartRejected = nullptr;
    originalAvdtStartReq = nullptr;
    installAdaptiveHooks(t);
    assert(count == 17 && optionalCalls == 8 && aptxAdReady && !adFailRc);
    assert(bool(originalStartRejected.load()) == (fail != 28));
    assert(bool(originalAvdtStartReq.load()) == (fail != 29));
    assert(bool(originalVsc.load()) == (fail != 27));
    assert(bool(originalOffloadRsp.load()) == (fail != 22));
    assert(bool(originalA2dpStarted.load()) == (fail != 23));
    assert(bool(originalStartRequest.load()) == (fail != 24));
    assert(bool(originalUpdateConfig.load()) == (fail != 25));
    assert(bool(originalStartSession.load()) == (fail != 26));
  }
  // LDAC 単独でも更新と開始を登録し、後から Adaptive が同じ入口を再利用する。
  count = optionalCalls = 0;
  unlockAptxAdaptive = aptxAdReady = false;
  clearVendorHooks();
  originalUpdateConfig = nullptr;
  originalStartSession = nullptr;
  adaptive = t;
  adaptive.halTransportOff = 0x20;
  adaptive.halAudioTagOff = 0x70;
  adaptive.halTransportAudioTagOff = 0x78;
  playbackScanned = true;
  examined = true;
  auto configureLdac = [](bool enabled) {
    Java_net_ryuya_1dev_galaxycodectools_nativebridge_NativeBindings_configure(
        nullptr, nullptr, true, true, true, true, true, 4501, enabled);
  };
  configureLdac(true);
  assert(!count && optionalCalls == 2 && originalUpdateConfig.load() && originalStartSession.load() && ldacExamined);
  assert(!adaptiveExamined && !aptxAdReady);
  configureLdac(false);
  configureLdac(true);
  // Adaptive が無効でも標準オフロードの入口を単独で登録し、後で再利用する。
  originalVsc = nullptr;
  masterEnabled = false;
  Java_net_ryuya_1dev_galaxycodectools_nativebridge_NativeBindings_configureLowLatency(nullptr, nullptr, true);
  assert(!originalVsc && !standardExamined);
  configureLdac(true);
  assert(!count && optionalCalls == 3 && originalVsc.load() && !adaptiveExamined);
  Java_net_ryuya_1dev_galaxycodectools_nativebridge_NativeBindings_configureLowLatency(nullptr, nullptr, false);
  masterEnabled = false;
  Java_net_ryuya_1dev_galaxycodectools_nativebridge_NativeBindings_configureAptxAdaptive(nullptr, nullptr, true);
  assert(!adaptiveExamined && !aptxAdReady);
  configureLdac(true);
  assert(count == 17 && optionalCalls == 3 && aptxAdReady);
  configureLdac(false);
  checkAdaptiveDelegation(info);
  originalIndex = [](Info) { return 77; };
  originalHalConfig = [](Info, uint8_t *) { return false; };
  unlockAptxAdaptive = false;
  assert(!supported(5) && vendorSourceCodecIndexHook(info.data()) == 77);
  unlockAptxAdaptive = true;
  assert(supported(5) && aptxAdHits == 1);
  assert(vendorSourceCodecIndexHook(info.data()) == 5);
  assert(vendorSourceCodecIndexHook(opus.data()) == 77);
  assert(vendorCodecTypeEquals(info.data(), info.data()));
  assert(sourceValid(info.data()) && peerValid(info.data()) && usesRtp(false, info.data()));
  assert(bigDataBit(info.data()) == 2048 && trackRate(info.data()) == 48000);
  assert(trackDepth(info.data()) == 24 && trackChannels(info.data()) == 2);
  assert(std::string_view(codecName(info.data())) == "AptX-Adaptive");
  assert(getEncoder(info.data()) && buildHeader(info.data(), nullptr, 0));
  originalOffload = [](void *p, void *nested) {
    assert(g_inOffloadStart && vendorSourceCodecIndexHook(static_cast<Info>(p)) == 3);
    const auto saved = g_adaptiveOffloadInfo;
    if (nested) {
      auto different = buildAptxAdaptiveOta({0x40, 8});
      btaAvVendorOffloadStartHook(different.data(), nullptr);
    }
    assert(g_inOffloadStart && g_adaptiveOffloadInfo == saved);
  };
  auto copy = info;
  btaAvVendorOffloadStartHook(copy.data(), copy.data());
  assert(g_adaptiveOffloadInfo == AdaptiveInfo{});
  assert(!g_inOffloadStart && aptxAdOffloadHits == 2 && vendorSourceCodecIndexHook(info.data()) == 5);
  adaptive = t;
  adaptive.aptxAlloc = reinterpret_cast<Address>(+[](size_t n) { return ::operator new(n); });
  uint8_t config[96]{}, hal[96]{};
  assert(!a2dpCodecToHalConfigHook(config, hal));
  config[0x20] = 5;
  config[0x2c] = 1; // 上位から 16-bit を指定されても、ADSP には 24-bit を渡す。
  assert(a2dpCodecToHalConfigHook(config, hal) && aptxAdHalHits == 1);
  assert(hal[0x20] == 24);
  assert(!a2dpCodecToHalConfigHook(config, hal) && aptxAdHalHits == 1);
  void *data;
  std::memcpy(&data, hal + 0x40, sizeof(data));
  ::operator delete(data);
  adaptiveExamined = true;
  examined = true;
  image.baseAddress = 1;
  readStatus();
  assert(status.find("aptx_ad_ready=1;aptx_ad_mask=0xfffff;aptx_ad_conflicts=0x0;") != status.npos);
  assert(status.find("aptx_ad_init_hits=1;aptx_ad_equals_hits=3;") != status.npos);
  assert(status.find("rva_vendor_init=0xf;rva_codec_equals=0x10;") != status.npos);
  assert(status.find("aptx_ad_hits=1;aptx_ad_hal_hits=1;aptx_ad_offload_hits=2;") != status.npos);
  assert(status.find(";aptx_ad_lossless_hits=0;aptx_ad_rate=48000;") != status.npos);
  assert(status.find("rva_avdt_prs=0x11;rva_avdt_bld=0x12;rva_avdt_rej=0x13;rva_avdt_rsp=0x14;") != status.npos);
  assert(status.find("aptx_ad_peer_losc=0;aptx_ad_peer_raw=;aptx_ad_tx_raw=;aptx_ll_ready=0;") != status.npos);
  assert(status.find("rva_btm_vsc=0x1a;") != status.npos);
  assert(status.ends_with("aptx_ad_hal_ch_mode=0;aptx_ad_hal_features=0xf000003"));
  checkStartDiagnostics();
  checkHalUpdateRecovery();
  checkPlaybackHooks();
  checkLdacFallback();
  checkHalPayloadPositions();
  checkAvdtDelegation(info);
  checkAdaptiveDisableCurrentCodec(info);
  checkPeerSepAbortOrder();
  for (int flag : {1, 8}) {
    std::memset(hal, 0, sizeof(hal));
    config[0x28] = flag;
    assert(a2dpCodecToHalConfigHook(config, hal));
    assert(hal[0x20] == 24);
    assert(!a2dpCodecToHalConfigHook(config, hal));
    readStatus();
    assert(status.find(flag == 1 ? ";aptx_ad_lossless_hits=1;aptx_ad_rate=44100"
                                     : ";aptx_ad_lossless_hits=1;aptx_ad_rate=96000") != status.npos);
    std::memcpy(&data, hal + 0x40, sizeof(data));
    ::operator delete(data);
  }
  assert(aptxAdHalHits == 3);
}

void checkSourcePatchTransaction() {
  const size_t pageSize = sysconf(_SC_PAGESIZE);
  const size_t stride = pageSize / sizeof(uint32_t);
  constexpr std::array<uint32_t, 4> originals{0x7100233f, 0x71001eff, 0x52800117, 0xf100231f};
  std::vector<uint32_t> code(originals.size() * stride);
  const auto pc = reinterpret_cast<Address>(code.data());
  image = {};
  image.baseAddress = pc - 16;
  static std::array<Address, originals.size()> pages{};
  static std::array<bool, originals.size()> writable{};
  static unsigned calls{}, failAt{};
  for (size_t i = 0; i < originals.size(); ++i) {
    code[i * stride] = originals[i];
    const auto address = pc + i * pageSize;
    image.executable[i] = {address, address + 4};
    pages[i] = address - address % pageSize;
  }
  targets = {.inlineSourceLoopPatch = pc, .inlineSourceLoopOriginal = originals[0],
             .inlineSourceLoopReplacement = 0x7100333f, .inlineSourceListSplitPatch = pc + pageSize,
             .inlineSourceListSplitOriginal = originals[1], .inlineSourceListSplitReplacement = 0x71002eff,
             .sourceSepLoopPatch = pc + 2 * pageSize, .sourceSepLoopOriginal = originals[2],
             .sourceSepLoopReplacement = 0x52800197, .sourceSepStockLimit = 8, .sourceSepCapacity = 19,
             .sourceSepAdjustPatch = pc + 3 * pageSize, .sourceSepAdjustOriginal = originals[3],
             .sourceSepAdjustReplacement = 0xf100331f, .sourceSepAdjustStockLimit = 8, .sourceSepAdjustReady = true,
             .sourceSepRequired = true, .sourceSepReady = true, .sinkSbcIndex = 12};
  const auto protect = +[](void *page, size_t size, int mode) {
    assert(size == pages[1] - pages[0]);
    const auto it = std::find(pages.begin(), pages.end(), reinterpret_cast<Address>(page));
    assert(it != pages.end());
    auto &open = writable[it - pages.begin()];
    assert(mode == (PROT_READ | PROT_EXEC | (open ? 0 : PROT_WRITE)));
    if (++calls == failAt) return -1;
    open = !open;
    return 0;
  };
  const auto expectFailure = [&](unsigned failure, const char *error, size_t changed = SIZE_MAX) {
    calls = 0;
    failAt = failure;
    if (changed < originals.size()) code[changed * stride] ^= 1;
    assert(!patchSourceLoop(image, targets, protect));
    assert(!sourceLoopPatched && !sourceListSplitPatched && !sourceSepLoopPatched && !sourceSepAdjustPatched);
    assert(std::string_view(sourceLoopPatchError.load()) == error);
    for (size_t i = 0; i < originals.size(); ++i) {
      assert(!writable[i]);
      // 競合した命令は変更せず、それより前の命令はすべて元に戻す。
      assert(code[i * stride] == (originals[i] ^ unsigned(i == changed)));
    }
    if (changed < originals.size()) code[changed * stride] ^= 1;
  };
  targets.inlineSourceListSplitPatch = targets.sourceSepAdjustPatch;
  expectFailure(0, "split_invalid_target");
  assert(!calls);
  targets.inlineSourceListSplitPatch = pc + pageSize;
  targets.sourceSepLoopPatch += 4;
  expectFailure(0, "sep_invalid_target");
  assert(!calls);
  targets.sourceSepLoopPatch -= 4;
  targets.sourceSepAdjustPatch += 4;
  expectFailure(0, "sep_adj_invalid_target");
  assert(!calls);
  targets.sourceSepAdjustPatch = 0;
  expectFailure(0, "invalid_target");
  assert(!calls);
  targets.sourceSepAdjustPatch = pc + 3 * pageSize;
  targets.sourceSepAdjustReady = false;
  expectFailure(0, "invalid_target");
  installSoftwareCodecHooks({});
  assert(std::string_view(sourceLoopPatchError.load()) == "sep_adj_unverified");
  targets.sourceSepAdjustReady = true;
  expectFailure(1, "sep_adj_protect_write");
  expectFailure(2, "sep_adj_restore_rx");
  expectFailure(0, "sep_adj_changed", 3);
  expectFailure(3, "sep_protect_write");
  expectFailure(4, "sep_restore_rx");
  expectFailure(0, "sep_changed", 2);
  expectFailure(5, "split_protect_write");
  expectFailure(6, "split_restore_rx");
  expectFailure(0, "split_changed", 1);
  expectFailure(7, "protect_write");
  expectFailure(8, "restore_rx");
  expectFailure(0, "changed", 0);
  // 復旧中に前のページの保護変更が一度失敗しても、最後まで巻き戻す。
  expectFailure(9, "changed", 0);
  expectFailure(13, "changed", 0);
  targets.inlineSourceListSplitPatch = 0;
  expectFailure(5, "protect_write");
  targets.inlineSourceListSplitPatch = pc + pageSize;
  targets.sourceSepReady = false;
  targets.sourceSepCapacity = 8;
  installSoftwareCodecHooks({});
  assert(std::string_view(llFailStep.load()) == "loop_patch");
  assert(std::string_view(sourceLoopPatchError.load()) == "sep_capacity");
  targets.sourceSepReady = true;
  targets.sourceSepCapacity = 19;
  examined = true;
  for (bool gate : {false, true}) {
    calls = failAt = 0;
    targets.hasLhdcv5Gate = gate;
    assert(patchSourceLoop(image, targets, protect));
    assert(sourceLoopPatched && sourceListSplitPatched && sourceSepLoopPatched && sourceSepAdjustPatched);
    assert(code[0] == (gate ? 0x71002f3fu : 0x7100333fu));
    assert(code[stride] == (gate ? 0x71002affu : 0x71002effu));
    assert(code[2 * stride] == (gate ? 0x52800177u : 0x52800197u));
    assert(code[3 * stride] == (gate ? 0xf1002f1fu : 0xf100331fu));
    assert(patchSourceLoop(image, targets, protect) && calls == 8);
    readStatus();
    char expected[256];
    std::snprintf(expected, sizeof(expected),
                  ";loop_patch_err=none;split_patch=1;rva_split_patch=0x%zx;sep_patch=1;"
                  "rva_sep_patch=0x%zx;sep_limit=8;sep_cap=19;"
                  "sep_adj_patch=1;rva_sep_adj_patch=0x%zx;sep_adj_limit=8;",
                  pageSize + 16, 2 * pageSize + 16, 3 * pageSize + 16);
    assert(status.find(expected) != status.npos);
    for (size_t i = 0; i < originals.size(); ++i) {
      assert(!writable[i]);
      code[i * stride] = originals[i];
    }
    sourceLoopPatched = sourceListSplitPatched = sourceSepLoopPatched = sourceSepAdjustPatched = false;
  }
  // One UI 9 の登録と振り分けは変更せず、生成上限と検索上限を一緒に 11 にする。
  targets.inlineSourceListSplitPatch = targets.sourceSepLoopPatch = 0;
  targets.sourceSepStockLimit = 13;
  targets.sourceSepAdjustStockLimit = 9;
  targets.sourceSepAdjustOriginal = code[3 * stride] = 0xf10026ff;
  targets.sourceSepAdjustReplacement = 0xf1002eff;
  calls = 0;
  failAt = 4;
  assert(!patchSourceLoop(image, targets, protect));
  assert(code[0] == originals[0] && code[3 * stride] == 0xf10026ff && !sourceSepAdjustPatched);
  calls = failAt = 0;
  assert(patchSourceLoop(image, targets, protect) && calls == 4);
  assert(sourceLoopPatched && !sourceListSplitPatched && !sourceSepLoopPatched && sourceSepAdjustPatched);
  assert(code[0] == 0x71002f3f && code[3 * stride] == 0xf1002eff);
  assert(code[stride] == originals[1] && code[2 * stride] == originals[2]);
  readStatus();
  assert(status.find(";sep_patch=0;rva_sep_patch=0x0;sep_limit=13;") != status.npos);
  assert(status.find(";sep_adj_patch=1;") != status.npos && status.find(";sep_adj_limit=9;") != status.npos);
  sourceLoopPatched = sourceSepAdjustPatched = false;
  image = {};
  targets = {};
}

void checkAptxLlHooks() {
  static std::array<bool, 21> hooked{};
  static Address failAt{};
  static bool interrupt{};
  installHook = [](void *entry, void *, void **backup) {
    auto address = reinterpret_cast<Address>(entry);
    assert(address && address < hooked.size() && !hooked[address]);
    if (address == failAt) return -7;
    if (interrupt) unlockAptxLl = false;
    hooked[address] = true;
    *backup = reinterpret_cast<void *>(stockSupport);
    return 0;
  };
  removeHook = [](void *entry) {
    auto address = reinterpret_cast<Address>(entry);
    assert(hooked.at(address));
    hooked[address] = false;
    return 0;
  };
  auto count = [] { return std::count(hooked.begin(), hooked.end(), true); };
  auto configure = [](bool enable) {
    Java_net_ryuya_1dev_galaxycodectools_nativebridge_NativeBindings_configureAptxLl(nullptr, nullptr, enable);
  };
  static unsigned protects{}, failProtect{};
  auto protect = +[](void *, size_t, int mode) {
    ++protects;
    assert(mode == (PROT_READ | PROT_EXEC | (protects == 1 ? PROT_WRITE : 0)));
    return protects == failProtect ? -1 : 0;
  };
  uint32_t code = 0x7100267f;
  const auto pc = reinterpret_cast<Address>(&code);
  image = {};
  image.baseAddress = pc - 16;
  image.executable[0] = {pc, pc + 4};
  targets = {.create = 1, .inlineSourceLoopPatch = pc, .inlineSourceLoopOriginal = code,
             .inlineSourceLoopReplacement = 0x71002e7f, .sourceSepAdjustStockLimit = 13,
             .sourceSepAdjustReady = true, .sinkSbcIndex = 11};
  masterEnabled = ready = playbackScanned = examined = true;
  aptxAdReady = adaptiveExamined = unlockAptxAdaptive = false;
  offloadLdac = false;
  standardExamined = true;
  clearVendorHooks();
  adaptive = playbackTargets();
  adaptive.aptxAdFoundMask = AptxAdaptiveTargets::llRequired;
  originalSupport = stockSupport;
  originalCreate = stockCreate;
  stockResult = nullptr;
  configure(false);
  assert(!llEnabled() && !sourceLoopPatched && !aptxLlExamined && !supported(10));
  assert(!createCodec(10, 3501) && lastIndex == 10 && !count());
  readStatus();
  assert(status.find("aptx_ll_ready=0;") != status.npos && status.find(";loop_patch=0;") != status.npos);
  targets.sinkSbcIndex = 10;
  configure(true);
  assert(!aptxLlReady && !count() && std::string_view(llFailStep.load()) == "loop_patch");
  targets.sinkSbcIndex = 11;
  installSoftwareCodecHooks({});
  assert(!aptxLlReady && !count() && std::string_view(llFailStep.load()) == "resolve");
  for (failProtect = 1; failProtect <= 2; ++failProtect) {
    protects = 0;
    assert(!patchSourceLoop(image, targets, protect));
    assert(!sourceLoopPatched && code == targets.inlineSourceLoopOriginal);
  }
  protects = failProtect = 0;
  code ^= 1;
  assert(!patchSourceLoop(image, targets, protect) && code == (targets.inlineSourceLoopOriginal ^ 1));
  code ^= 1;
  failAt = 17;
  installSoftwareCodecHooks(adaptive);
  assert(!count() && !originalIndex && !originalVendorInitCodecConfig && llFailRc == -7);
  adaptive.a2dpGetPacketTimestamp = failAt = 20;
  installSoftwareCodecHooks(adaptive);
  assert(!count() && !originalIndex && !originalPacketTimestamp && llFailRc == -7);
  assert(std::string_view(llFailStep.load()) == "a2dpGetPacketTimestamp");
  failAt = 0;
  image.executable[0] = {};
  installSoftwareCodecHooks(adaptive);
  assert(!count() && !originalIndex && !originalPacketTimestamp && !aptxLlReady && !sourceLoopPatched);
  adaptive.a2dpGetPacketTimestamp = 0;
  image.executable[0] = {pc, pc + 4};
  // フック登録中に設定がオフになったら全入口を戻し、次のオンで再試行する。
  aptxLlExamined = false;
  interrupt = true;
  configure(true);
  assert(!unlockAptxLl && !aptxLlExamined && !aptxLlReady && !count() && !sourceLoopPatched);
  interrupt = false;
  protects = 0;
  assert(patchSourceLoop(image, targets, protect) && code == targets.inlineSourceLoopReplacement);
  assert(patchSourceLoop(image, targets, protect) && protects == 2);
  configure(true);
  assert(llEnabled() && aptxLlExamined && count() == 15 && !hooked[14] && !hooked[15]);
  assert(supported(10) && !supported(5));
  // 先に LL を登録した場合、Adaptive の途中失敗で共通の入口を解除しない。
  adaptive.aptxAdFoundMask = AptxAdaptiveTargets::required;
  unlockAptxAdaptive = true;
  failAt = 15;
  installAdaptiveHooks(adaptive);
  assert(!aptxAdReady && llEnabled() && count() == 15 && originalIndex && !hooked[14]);
  failAt = 0;
  installAdaptiveHooks(adaptive);
  assert(aptxAdReady && llEnabled() && count() == 19);
  AptxLlInfo caps{};
  assert(vendorInitCodecConfigHook(10, caps.data()) && caps == aptxLlSourceCaps());
  std::array<uint8_t, 1 + avdtCodecSize> tlv{7};
  std::copy(caps.begin(), caps.end(), tlv.begin() + 1);
  const auto identified = identifyCodec(tlv.data(), tlv.size(), true);
  assert(identified.isCap && std::string_view(identified.name().data()) == "aptX-LL");
  auto selected = buildAptxLlOta({0x10, 2, false, true});
  const auto info = selected.data();
  assert(sourceValid(info) && peerValid(info) && adjust(info) && buildHeader(info, nullptr, 0));
  assert(!usesRtp(false, info) && usesRtp(true, info));
  g_inOffloadStart = true;
  assert(vendorSourceCodecIndexHook(info) == 10 && bigDataBit(info) == 16384);
  g_inOffloadStart = false;
  assert(std::string_view(codecName(info)) == "AptX-LL" && trackRate(info) == 48000);
  assert(trackDepth(info) == 16 && trackChannels(info) == 2);
  assert(vendorCodecTypeEquals(caps.data(), info) && a2dpCodecEqualsHook(info, info));
  const auto ad = aptxAdaptiveSourceCaps().data();
  assert(!vendorCodecTypeEquals(ad, info) && !vendorCodecTypeEquals(info, ad));
  assert(!a2dpCodecEqualsHook(info, ad) && !a2dpCodecEqualsHook(ad, info));
  static AptxEncoderSlots slots{};
  slots.fill(pc);
  slots[7] = 0;
  originalEncoder = [](Info probe) -> const void * {
    assert(!std::memcmp(probe, buildAptxLlLegacyAptxInfo(0x12).data(), 10));
    return slots.data();
  };
  assert(!getEncoder(info));
  image.readable[0] = {reinterpret_cast<Address>(slots.data()), reinterpret_cast<Address>(slots.data() + 8)};
  assert(!getEncoder(info));
  image.readable[0].end = reinterpret_cast<Address>(slots.data() + slots.size());
  for (auto i : {6, 7, 8, 9}) {
    slots[i] = pc + 4;
    assert(!getEncoder(info));
    slots[i] = i == 6 ? pc : 0;
  }
  assert(getEncoder(info));
  uintptr_t raw[12]{uintptr_t(-8), 0x1234};
  adaptive.aptxHdVtable = reinterpret_cast<Address>(&raw[2]);
  adaptive.aptxAlloc = reinterpret_cast<Address>(+[](size_t n) { return ::operator new(n); });
  adaptive.a2dpCodecConfigCtor = reinterpret_cast<Address>(+[](void *, int index, uint64_t id,
                                                               const std::string &name, int priority) {
    assert(index == 10 && id == aptxLlCodecId && name == aptxLlName && priority == 3501);
  });
  auto object = createCodec(10, 3501);
  assert(object);
  ::operator delete(object);
  readStatus();
  assert(status.find("aptx_ll_ready=1;aptx_ll_hits=1;aptx_ll_init_hits=1;aptx_ll_equals_hits=1;aptx_ll_enc_hits=1;") != status.npos);
  assert(status.find("ll_create_fail=0;ll_fail_step=none;ll_fail_rc=0;loop_patch=1;rva_loop_patch=0x10;") != status.npos);
  assert(status.find("lhdcv5_usercfg_ok=0;lhdcv5_usercfg_err=not_found;rva_usercfg_patch=0x0;") != status.npos);
  assert(status.find("aptx_ll_new_caps=") < status.find("rva_offload_rsp="));
  configure(false);
  lastIndex = -1;
  assert(!supported(10) && !createCodec(10, 3501) && supported(5) && !llInfo(info));
  assert(!createCodec(9, 0) && lastIndex == -1);
  assert(!createCodec(11, 0) && lastIndex == 11);
  // Adaptive が先の場合や同時に有効にした場合も、登録回数は一つの入口につき一回。
  for (bool together : {false, true}) {
    clearVendorHooks();
    hooked.fill(false);
    aptxLlExamined = adaptiveExamined = aptxAdReady = aptxLlReady = false;
    unlockAptxLl = together;
    attemptPlaybackHooks();
    assert(aptxAdReady && count() == 19);
    if (!together) {
      sourceLoopPatched = false;
      image.executable[0] = {};
      configure(true);
      assert(!aptxLlReady && aptxAdReady && count() == 19 && originalIndex);
      sourceLoopPatched = true;
      aptxLlExamined = false;
      configure(true);
    }
    assert(llEnabled() && count() == 19);
  }
  // Beta 単独でも共通フックを登録する。旧世代の Sink SBC と純正 LHDC には触れない。
  auto beta = [](bool enable) {
    Java_net_ryuya_1dev_galaxycodectools_nativebridge_NativeBindings_configureLhdcv5Beta(nullptr, nullptr, enable);
  };
  clearVendorHooks();
  hooked.fill(false);
  configure(false);
  aptxLlExamined = adaptiveExamined = aptxAdReady = aptxLlReady = unlockAptxAdaptive = false;
  beta(true);
  assert(!lhdcv5SwReady && !lhdcv5SwEnabled() && !count() && !supported(11));
  targets.hasLhdcv5Gate = true;
  targets.sinkSbcIndex = 13;
  attemptPlaybackHooks();
  assert(!adaptive.canInjectLhdcv5(targets) && !lhdcv5SwReady && !count());
  // 純正搭載時はスキャナーの上限が 12 でも、aptX LL 用の実際の比較値を 11 に保つ。
  targets.inlineSourceLoopReplacement = 0x7100327f;
  image.executable[0] = {pc, pc + 4};
  code = targets.inlineSourceLoopOriginal;
  protects = 0;
  sourceLoopPatched = false;
  assert(patchSourceLoop(image, targets, protect) && code == 0x71002e7f);
  targets.hasLhdcv5Gate = false;
  targets.sinkSbcIndex = 12;
  assert(adaptive.canInjectLhdcv5(targets));
  code = targets.inlineSourceLoopOriginal;
  protects = 0;
  sourceLoopPatched = false;
  assert(patchSourceLoop(image, targets, protect) && code == 0x7100327f);
  adaptive.a2dpGetPacketTimestamp = 20;
  attemptPlaybackHooks();
  assert(count() == 16 && hooked[20] && originalPacketTimestamp && lhdcv5SwReady && lhdcv5SwEnabled() && !llEnabled());
  assert(supported(11) && !supported(10) && !supported(7));
  assert(!createCodec(10, 3501));
  Lhdcv5Info sw{};
  assert(vendorInitCodecConfigHook(11, sw.data()) && sw == lhdcv5SwSourceCaps());
  auto format = sw;
  format[9] = 4;
  format[10] = 2;
  auto bytes = format.data();
  assert(sourceValid(bytes) && peerValid(bytes) && adjust(bytes) && usesRtp(false, bytes));
  assert(vendorSourceCodecIndexHook(bytes) == 11 && bigDataBit(bytes) == 16384);
  assert(trackRate(bytes) == 96000 && trackDepth(bytes) == 24 && trackChannels(bytes) == 2);
  assert(std::string_view(codecName(bytes)) == "LHDC V5" && getEncoder(bytes) == lhdcv5SwEncoder());
  assert(vendorCodecTypeEquals(sw.data(), bytes) && !a2dpCodecEqualsHook(sw.data(), bytes));
  assert(!vendorCodecTypeEquals(bytes, info) && !a2dpCodecEqualsHook(info, bytes));
  assert(!buildHeader(bytes, nullptr, 4));
  adaptive.a2dpCodecConfigCtor = reinterpret_cast<Address>(+[](void *, int index, uint64_t id,
                                                               const std::string &name, int priority) {
    assert(index == 11 && id == lhdcv5SwCodecId && name == lhdcv5SwName && priority == 5002);
  });
  auto software = createCodec(11, 5002);
  assert(software);
  readStatus();
  assert(status.find("lhdcv5_sw_ready=1;lhdcv5_sw_enabled=1;lhdcv5_sw_hits=1;") != status.npos);
  assert(status.find("lhdcv5_sw_init_hits=1;lhdcv5_sw_enc_hits=1;") != status.npos);
  assert(status.find("lhdcv5_sw_create_fail=0;") != status.npos);
  configure(true);
  assert(llEnabled() && lhdcv5SwEnabled() && count() == 16);
  static unsigned delegated{};
  originalPacketTimestamp = [](Info, const uint8_t *, uint32_t *timestamp) {
    ++delegated;
    *timestamp = 42;
    return false;
  };
  const uint8_t data[]{0xff, 0x78, 0x56, 0x34, 0x12, 0x9a};
  uint32_t timestamp{};
  for (Info codecInfo : {Info(bytes), Info(info)}) {
    assert(!a2dpGetPacketTimestampHook(codecInfo, nullptr, &timestamp));
    assert(!a2dpGetPacketTimestampHook(codecInfo, data, nullptr));
    timestamp = 0;
    assert(a2dpGetPacketTimestampHook(codecInfo, data + 1, &timestamp) && timestamp == 0x12345678);
  }
  assert(!delegated && lhdcv5SwTsHits == 1 && aptxLlTsHits == 1);
  assert(!a2dpGetPacketTimestampHook(aac.data(), data, &timestamp) && delegated == 1 && timestamp == 42);
  image.baseAddress = 1;
  readStatus();
  const auto playback = status.find(";rva_offload_rsp=");
  const auto timestampFields = status.find("rva_pkt_ts=0x13;rva_vendor_enc=0x6;"
      "lhdcv5_sw_enc_init_hits=0;lhdcv5_sw_send_hits=0;lhdcv5_sw_ts_hits=1;lhdcv5_sw_hdr_hits=0;"
      "lhdcv5_sw_enc_mtu=0;lhdcv5_sw_enc_err=none;aptx_ll_ts_hits=1;");
  assert(timestampFields != status.npos && timestampFields > playback);
  // 実エンコーダーの最初のパケットを時刻取得からヘッダ生成まで通す。
  const EncoderPeerParams peer{0, true, true, 1000};
  const auto encoder = lhdcv5SwEncoder();
  encoder->encoder_init(&peer, software, [](uint8_t *pcm, uint32_t size) {
    std::memset(pcm, 0, size);
    return size;
  }, [](BtHdr *packet, size_t, uint32_t) {
    const auto codecInfo = lhdcv5SwSourceCaps().data();
    uint32_t packetTime = UINT32_MAX;
    assert(a2dpGetPacketTimestampHook(codecInfo, packet->data, &packetTime) && !packetTime);
    assert(buildHeader(codecInfo, packet, packet->layer_specific));
    assert(packet->data[packet->offset] == packet->layer_specific && !packet->data[packet->offset + 1]);
    std::free(packet);
    return false;
  });
  encoder->send_frames(0);
  encoder->encoder_cleanup();
  ::operator delete(software);
  readStatus();
  assert(status.find("lhdcv5_sw_enc_init_hits=1;lhdcv5_sw_send_hits=1;lhdcv5_sw_ts_hits=2;lhdcv5_sw_hdr_hits=1;"
                     "lhdcv5_sw_enc_mtu=1000;lhdcv5_sw_enc_err=none;aptx_ll_ts_hits=1;") != status.npos);
  targets.hasLhdcv5Gate = true;
  assert(!lhdcv5SwEnabled() && !swInfo(bytes));
  assert(!a2dpGetPacketTimestampHook(bytes, data, &timestamp) && delegated == 2);
  targets.hasLhdcv5Gate = false;
  beta(false);
  assert(llEnabled() && !lhdcv5SwEnabled() && !createCodec(11, 5002));
  lhdcv5SwReady = false;

}

void checkQtiCommands() {
  masterEnabled = ready = unlockAptxAdaptive = aptxAdReady = true;
  resetAptxAdaptiveNegotiation();
  static uint8_t start[57]{1}, stop[]{2};
  static VscCb completion{};
  static unsigned calls{}, replies{};
  static uint16_t opcode{}, replyOpcode{};
  static uint8_t subop{}, replyStatus{}, replySubop{}, buffer{}, modeByte{};
  static auto reply = +[](VscComplete *p) {
    assert(qtiMutex.try_lock());
    qtiMutex.unlock();
    assert(p && p->paramLen == 2);
    ++replies;
    replyOpcode = p->opcode;
    replyStatus = p->paramBuf[0];
    replySubop = p->paramBuf[1];
  };
  originalVsc = [](uint16_t op, uint8_t len, uint8_t *buf, VscCb cb) {
    assert(qtiMutex.try_lock());
    qtiMutex.unlock();
    ++calls;
    opcode = op;
    subop = buf[0];
    completion = cb;
    if (op != 0xfc0a) {
      if (len == 57) {
        buffer = buf[5];
        assert(!buf[6] && !std::memcmp(buf, start, 5) && !std::memcmp(buf + 7, start + 7, 50));
      }
      return;
    }
    if (subop == 10) {
      assert(len == 66 && buf[1] == 10 && buf[9] == 2 && buf[22] == 42 && cb);
      buffer = buf[20];
    } else if (subop == 0x13) {
      const uint8_t prefix[]{0x13, 1, 5, 2, 0};
      assert(len == 6 && !std::memcmp(buf, prefix, sizeof(prefix)));
      modeByte = buf[5];
      assert((modeByte == 0x10 && !cb) || ((modeByte == 0x20 || modeByte == 0x40) &&
             cb == qtiCallbackFor<qtiModeResponseCb>(qtiModeGen)));
    } else {
      assert(len == 2 && subop == 5 && !buf[1] && cb);
    }
  };
  auto finish = [](uint8_t result) {
    uint8_t params[]{result, subop};
    VscComplete p{opcode, 2, params};
    const auto callback = completion;
    completion = nullptr;
    assert(callback);
    callback(&p);
  };
  auto native = [] { btmVendorSpecificCommandHook(0xfd5d, 57, start, reply); };
  auto halt = [] { btmVendorSpecificCommandHook(0xfd5d, 1, stop, reply); };
  static auto currentInfo = aptxAdaptiveSourceCaps();
  originalOffload = [](void *, void *) {
    assert(g_inOffloadStart && !g_adaptiveOffloadMatched && g_adaptiveOffloadInfo == AdaptiveInfo{});
    auto info = currentInfo;
    assert(vendorSourceCodecIndexHook(info.data()) == 3);
    info.fill(0);
    btmVendorSpecificCommandHook(0xfd5d, 57, start, reply);
  };
  auto begin = [] {
    btaAvVendorOffloadStartHook(nullptr, nullptr);
    assert(!g_inOffloadStart && !g_adaptiveOffloadMatched && g_adaptiveOffloadInfo == AdaptiveInfo{});
  };
  native();
  assert(opcode == 0xfd5d && completion == reply);
  halt();
  assert(opcode == 0xfd5d && subop == 2 && completion == reply);
  const auto sent = calls;
  begin();
  assert(calls == sent && replies == 1 && replyOpcode == standardOpcode && replyStatus == 0x12 && replySubop == 1);
  assert(!qtiOwned && !nativeStartPending && !qtiStartPending && !startCb);
  assert(std::strstr(nativeEvents.read().data(), "QTI_START build_fail"));
  std::array<uint8_t, 44> tlv{7};
  auto wire = buildAptxAdaptiveWireOta(buildAptxAdaptiveOta({0x10, 8}).data(), false, false);
  std::copy(wire.begin(), wire.end(), tlv.begin() + 1);
  assert(captureAptxAdaptivePeerTlv(tlv.data(), tlv.size(), 3));
  begin();
  assert(opcode == 0xfc0a && subop == 10 && qtiStartPending && buffer == 150);
  finish(0);
  assert(subop == 0x13 && replies == 2 && replyOpcode == 0xfd5d && !replyStatus && replySubop == 1);
  unlockAptxAdaptive = false;
  halt();
  assert(opcode == 0xfc0a && subop == 5);
  finish(0x12);
  assert(replyOpcode == 2 && replyStatus == 0x12 && replySubop == 2 && !qtiOwned);
  halt();
  assert(opcode == standardOpcode && subop == 2 && completion == reply);
  finish(0);
  assert(replyOpcode == 0xfd5d && !replyStatus && replySubop == 2 && !qtiOwned);
  unlockAptxAdaptive = true;

  // START 完了前の STOP は一件だけ保留し、モード変更を省略する。
  begin();
  auto before = calls;
  native();
  assert(replyStatus == 12 && replySubop == 1 && replyOpcode == 0xfd5d);
  halt();
  halt();
  assert(calls == before && replyStatus == 12 && replySubop == 2 && replyOpcode == 2);
  finish(0);
  assert(calls == before + 1 && subop == 5 && !replyStatus && replySubop == 1);
  finish(0);
  assert(!qtiOwned && !qtiStopPending);

  // 初回失敗では所有権を残さず、再開失敗では直前の所有権を維持する。
  begin();
  completion(nullptr);
  assert(replyStatus == 0x1f && !qtiOwned);
  begin();
  finish(0);
  begin();
  finish(1);
  assert(qtiOwned && replyStatus == 1);
  for (uint8_t error : {1, 0}) {
    native();
    assert(opcode == 0xfd5d && completion != reply && nativeStartPending);
    halt();
    assert(qtiStopQueued);
    finish(error);
    assert(replyStatus == error && replySubop == 1 && replyOpcode == 0xfd5d);
    assert(opcode == (error ? 0xfc0a : 0xfd5d) && subop == (error ? 5 : 2));
    finish(0);
    assert(!qtiOwned && !qtiStopPending && !replyStatus && replySubop == 2);
    if (error) {
      begin();
      finish(0);
    }
  }
  native();
  assert(completion == reply);
  readStatus();
  assert(status.find("qti_offload_start_hits=6;qti_offload_start_fail=2;qti_offload_stop_hits=3;"
                     "qti_offload_last_status=0x0;") != status.npos);

  // 所有権を取得できなかった最初の START の予約停止は標準コマンドに戻す。
  begin();
  halt();
  assert(qtiStopQueued && !qtiPriorOwned);
  finish(0x12);
  assert(!qtiOwned && opcode == standardOpcode && subop == 2 && qtiStopPending);
  finish(0);
  assert(!qtiStopPending && replySubop == 2);

  auto enable = [](bool on) {
    Java_net_ryuya_1dev_galaxycodectools_nativebridge_NativeBindings_configureLowLatency(nullptr, nullptr, on);
  };
  enable(true);
  start[5] = 7;
  native();
  assert(completion == reply && buffer == 7);
  start[5] = 0;
  native();
  assert(buffer == 60 && !start[5] && nativeStartPending);
  finish(0);
  assert(stdOffloadLlHits == 1 && !nativeStartPending);
  const auto priorReplies = replies;
  native();
  finish(12);
  assert(!buffer && replies == priorReplies && nativeStartPending && !nativeStartPatchedLatency);
  halt();
  assert(qtiStopQueued);
  finish(0);
  assert(replies == priorReplies + 1 && subop == 2 && opcode == standardOpcode);
  finish(0);
  assert(!qtiStopPending && replies == priorReplies + 2);
  native();
  assert(!buffer && completion == reply);
  readStatus();
  assert(status.find("std_offload_ll_hits=1;std_offload_ll_fb=1;std_offload_ll_fb_hits=1;") != status.npos);
  enable(false);
  enable(true);
  native();
  assert(buffer == 60);
  finish(12);
  finish(12);
  assert(!nativeStartPending && replyStatus == 12);
  setAptxAdaptiveUltraLowLatency(true);
  begin();
  assert(buffer == 40);
  finish(0);
  assert(modeByte == 0x40);
  finish(0);
  assert(adaptiveDiagSnapshot().ullActive);
  begin();
  finish(0);
  setAptxAdaptiveUltraLowLatency(false);
  setAptxAdaptiveUltraLowLatency(true);
  before = calls;
  finish(12);
  assert(calls == before && !adaptiveDiagSnapshot().ullFallback);
  begin();
  finish(0);
  assert(modeByte == 0x40);
  const auto oldUllMode = completion;
  finish(12);
  assert(modeByte == 0x20 && adaptiveDiagSnapshot().ullFallback);
  oldUllMode(nullptr);
  assert(qtiModeLlEpoch && !adaptiveDiagSnapshot().llFallback);
  finish(12);
  assert(modeByte == 0x10 && adaptiveDiagSnapshot().llFallback && !completion);
  halt();
  finish(0);
  setAptxAdaptiveUltraLowLatency(false);
  enable(false);
  enable(true);
  begin();
  assert(buffer == 50);
  finish(0);
  assert(modeByte == 0x20);
  before = calls;
  finish(0);
  assert(calls == before && !adaptiveDiagSnapshot().llFallback);
  readStatus();
  assert(status.find("aptx_ad_ll_req=1;aptx_ad_ll_active=1;aptx_ad_ll_fb=0;") != status.npos);

  // 設定を入れ直した後に届いた前回の応答は、今回の交渉に反映しない。
  begin();
  finish(0);
  enable(false);
  enable(true);
  before = calls;
  finish(0x12);
  assert(calls == before && !adaptiveDiagSnapshot().llFallback);
  begin();
  finish(0);
  before = calls;
  finish(0x0c);
  assert(calls == before + 1 && modeByte == 0x10 && !completion);
  assert(std::strstr(nativeEvents.read().data(), "QTI_MODE_RSP st=0c"));
  assert(std::strstr(nativeEvents.read().data(), "AD_LL_FB reason=vsc_mode st=0c"));
  readStatus();
  const auto ll = status.find("aptx_ad_ll_req=1;aptx_ad_ll_active=0;aptx_ad_ll_fb=1;aptx_ad_ll_fb_hits=");
  assert(ll != status.npos && ll > status.find("rva_offload_rsp="));
  assert(status.find("qti_mode_last_status=0xc;", ll) != status.npos);
  begin();
  assert(buffer == 150);
  finish(0);
  assert(modeByte == 0x10 && !completion);
  halt();
  finish(0);

  enable(false);
  enable(true);
  begin();
  assert(buffer == 50);
  finish(0x12);
  assert(adaptiveDiagSnapshot().llFallback && !qtiOwned);
  assert(std::strstr(nativeEvents.read().data(), "AD_LL_FB reason=vsc_start st=12"));
  begin();
  assert(buffer == 150);
  finish(0);
  assert(modeByte == 0x10);
  enable(false);
  enable(true);
  begin();
  finish(0);
  assert(modeByte == 0x20);
  // STOP 待ちの間に遅れて届いたモード拒否では再送しない。
  const auto late = completion;
  halt();
  before = calls;
  late(nullptr);
  assert(calls == before && qtiStopPending && adaptiveDiagSnapshot().llFallback);
  finish(0);
  enable(false);
  enable(true);
  begin();
  resetAptxAdaptiveNegotiation("disconnected");
  finish(0x12);
  assert(!adaptiveDiagSnapshot().llFallback && !qtiOwned);
  native();
  assert(buffer == 60);
  finish(12);
  finish(0);
  native();
  assert(!buffer && completion == reply);
  resetAptxAdaptiveNegotiation("bt_off");
  native();
  assert(buffer == 60);
  halt();
  finish(12);
  assert(subop == 2 && !nativeStartPending && replyStatus == 12);
  finish(0);
  native();
  assert(buffer == 60);
  enable(false);
  enable(true);
  finish(12);
  assert(!buffer && nativeStartPending);
  finish(0);
  native();
  assert(buffer == 60);
  finish(0);
  enable(false);

  // 応答を落とし、実時間を待たずに次のコマンドで期限切れを検出させる。
  auto agePending = [] {
    std::lock_guard lock(qtiMutex);
    assert(qtiPendingSinceMs && !expireStaleQtiPendingLocked(qtiPendingSinceMs + 4999));
    qtiPendingSinceMs = avdtNowMs() - 5001;
    return qtiPendingGen;
  };
  auto assertReset = [](uint64_t generation) {
    std::lock_guard lock(qtiMutex);
    assert(qtiPendingGen == generation + 1 && !qtiPendingSinceMs && !qtiOwned && !qtiPriorOwned);
    assert(!qtiStartPending && !nativeStartPending && !qtiStopPending && !qtiStopQueued);
    assert(!nativeStartPatchedLatency && !startCb && !stopCb && !qtiModeLlEpoch);
  };
  auto ignoreLate = [](VscCb callback) {
    const auto sent = calls, delivered = replies;
    const auto events = nativeEvents.read();
    uint8_t data[]{0, subop};
    VscComplete success{opcode, 2, data};
    callback(&success);
    callback(nullptr);
    assert(calls == sent && replies == delivered && nativeEvents.read() == events);
  };
  assert(captureAptxAdaptivePeerTlv(tlv.data(), tlv.size(), 3));
  // 同じ低遅延設定で再開しても、前回の応答は今回のモード要求を消費しない。
  enable(true);
  begin();
  finish(0);
  const auto oldMode = completion;
  assert(oldMode && qtiModeLlEpoch && qtiModeSinceMs);
  begin();
  assert(!qtiModeLlEpoch && !qtiModeSinceMs);
  finish(0);
  assert(completion && completion != oldMode && modeByte == 0x20);
  ignoreLate(oldMode);
  assert(qtiModeLlEpoch && !adaptiveDiagSnapshot().llFallback);
  {
    std::lock_guard lock(qtiMutex);
    const auto since = qtiModeSinceMs;
    assert(!expireStaleQtiPendingLocked(since + 4999) && qtiModeLlEpoch);
    assert(expireStaleQtiPendingLocked(since + 5000) && !qtiModeLlEpoch && !qtiModeSinceMs && qtiOwned);
  }
  ignoreLate(completion);
  begin();
  finish(0);
  const auto stoppedMode = completion;
  halt();
  finish(0x12);
  assert(!qtiOwned && !qtiModeLlEpoch && !qtiModeSinceMs);
  ignoreLate(stoppedMode);

  // 無効化後の応答は呼び出し元へ返し、追加の送信を行わない。
  native();
  assert(nativeStartPatchedLatency);
  masterEnabled = false;
  before = calls;
  finish(12);
  assert(calls == before && !nativeStartPending && replyStatus == 12);
  masterEnabled = true;
  begin();
  masterEnabled = false;
  before = calls;
  finish(0);
  assert(calls == before && !qtiModeLlEpoch && !replyStatus);
  masterEnabled = true;
  halt();
  finish(0);
  enable(false);
  begin();
  uint64_t generation;
  {
    std::lock_guard lock(qtiMutex);
    generation = qtiPendingGen;
    assert(qtiStartPending && !expireStaleQtiPendingLocked(qtiPendingSinceMs + 4999));
    assert(expireStaleQtiPendingLocked(qtiPendingSinceMs + 5000));
  }
  assertReset(generation);
  ignoreLate(completion);
  begin();
  const auto lateStart = completion;
  halt();
  assert(qtiStartPending && qtiStopQueued);
  generation = agePending();
  begin();
  assert(qtiPendingGen == generation + 1 && qtiStartPending && !qtiPriorOwned && !qtiStopQueued && !stopCb);
  assert(std::strstr(nativeEvents.read().data(), "QTI_PEND_EXP op=qti_start"));
  ignoreLate(lateStart);
  assert(qtiStartPending && startCb == reply);
  finish(0);
  assert(qtiOwned && !qtiPendingSinceMs);

  // 再開が失効した場合は元の所有権で STOP を送り、STOP 自体が失効したら純正に戻す。
  begin();
  assert(qtiPriorOwned);
  agePending();
  halt();
  assert(opcode == qtiOpcode && subop == 5 && qtiOwned && qtiStopPending);
  const auto lateStop = completion;
  generation = agePending();
  halt();
  assertReset(generation);
  assert(opcode == standardOpcode && completion == reply);
  assert(std::strstr(nativeEvents.read().data(), "QTI_PEND_EXP op=stop"));
  ignoreLate(lateStop);

  // 標準 START も同じ期限で解放し、古い拒否応答で再送やフォールバックを起こさない。
  enable(true);
  native();
  assert(nativeStartPending && nativeStartPatchedLatency);
  const auto lateNativeStart = completion;
  generation = agePending();
  native();
  assert(qtiPendingGen == generation + 1 && nativeStartPending && nativeStartPatchedLatency);
  assert(std::strstr(nativeEvents.read().data(), "QTI_PEND_EXP op=native_start"));
  ignoreLate(lateNativeStart);
  halt();
  finish(0);
  assert(opcode == standardOpcode && subop == 2 && qtiStopPending && !qtiStopQueued);
  const auto lateNativeStop = completion;
  generation = qtiPendingGen;
  const auto reset = [](const char *cause) {
    static const char *value;
    value = cause;
    JNINativeInterface_ functions{};
    functions.GetStringUTFChars = [](JNIEnv *, jstring, jboolean *) { return value; };
    functions.ReleaseStringUTFChars = [](JNIEnv *, jstring, const char *text) { assert(text == value); };
    JNIEnv env{&functions};
    _jstring reason{};
    Java_net_ryuya_1dev_galaxycodectools_nativebridge_NativeBindings_resetAptxAdaptiveNegotiation(
        &env, nullptr, &reason);
  };
  Java_net_ryuya_1dev_galaxycodectools_nativebridge_NativeBindings_resetAptxAdaptiveNegotiation(
      nullptr, nullptr, nullptr);
  assert(qtiPendingGen == generation && qtiStopPending && stopCb == reply);
  reset("bt_off");
  assertReset(generation);
  ignoreLate(lateNativeStop);

  auto disableMaster = +[] {
    Java_net_ryuya_1dev_galaxycodectools_nativebridge_NativeBindings_configure(
        nullptr, nullptr, false, false, false, false, false, 4501, false);
  };
  auto disableAdaptive = +[] {
    Java_net_ryuya_1dev_galaxycodectools_nativebridge_NativeBindings_configureAptxAdaptive(nullptr, nullptr, false);
  };
  for (auto disable : {disableAdaptive, disableMaster}) {
    // HAL のリセットはマスター無効化時だけ行い、標準 START と予約済み STOP はどちらでも維持する。
    masterEnabled = unlockAptxAdaptive = true;
    a2dpHalStarted = true;
    const auto halGeneration = a2dpHalGeneration.load();
    const auto nativeReplies = replies;
    native();
    halt();
    generation = qtiPendingGen;
    assert(nativeStartPending && nativeStartPatchedLatency && qtiStopQueued);
    disable();
    if (disable == disableAdaptive) {
      const auto epoch = adaptiveDiagSnapshot().llEpoch;
      disableAdaptive();
      assert(adaptiveDiagSnapshot().llEpoch == epoch);
      assert(a2dpHalStarted && a2dpHalGeneration == halGeneration);
    } else {
      assert(!enabled() && !a2dpHalStarted && a2dpHalGeneration == halGeneration + 1);
    }
    assert(qtiPendingGen == generation && nativeStartPending && startCb == reply && qtiStopQueued && stopCb == reply);
    finish(0);
    assert(replies == nativeReplies + 1 && replySubop == 1 && !replyStatus && !nativeStartPending);
    assert(opcode == standardOpcode && subop == 2 && qtiStopPending && !qtiStopQueued);
    masterEnabled = unlockAptxAdaptive = true;
    disable();
    finish(0);
    assert(replies == nativeReplies + 2 && replySubop == 2 && !replyStatus && !qtiStopPending);

    // QTI の開始待ちと停止待ちでそれぞれ無効化しても、応答は一度ずつ返す。
    masterEnabled = unlockAptxAdaptive = true;
    enable(false);
    assert(captureAptxAdaptivePeerTlv(tlv.data(), tlv.size(), 3));
    const auto qtiReplies = replies;
    begin();
    assert(qtiStartPending && qtiOwned);
    generation = qtiPendingGen;
    before = calls;
    disable();
    if (disable == disableAdaptive) assert(a2dpHalStarted && a2dpHalGeneration == halGeneration);
    assert(qtiPendingGen == generation && qtiStartPending && startCb == reply);
    finish(0);
    assert(replies == qtiReplies + 1 && replyOpcode == standardOpcode && replySubop == 1 && !replyStatus);
    assert(calls == before && qtiOwned && !qtiStartPending && !startCb);
    masterEnabled = unlockAptxAdaptive = true;
    halt();
    assert(opcode == qtiOpcode && subop == 0x05);
    disable();
    assert(qtiPendingGen == generation && qtiOwned && qtiStopPending && stopCb == reply);
    finish(0);
    assert(replies == qtiReplies + 2 && replyOpcode == standardOpcode && replySubop == 2 && !replyStatus);
    assert(!qtiOwned && !qtiStopPending && !stopCb);

    // 再生中の無効化ではモード応答だけを失効させ、後続の停止を QTI に送る。
    masterEnabled = unlockAptxAdaptive = true;
    enable(true);
    assert(captureAptxAdaptivePeerTlv(tlv.data(), tlv.size(), 3));
    begin();
    finish(0);
    assert(qtiOwned && qtiModeLlEpoch && qtiModeSinceMs && completion);
    generation = qtiPendingGen;
    const auto modeGeneration = qtiModeGen;
    const auto repliesBeforeStop = replies;
    disable();
    assert(qtiOwned && qtiPendingGen == generation && !qtiStartPending && !qtiStopPending);
    assert(!qtiModeLlEpoch && !qtiModeSinceMs && qtiModeGen == modeGeneration + 1);
    ignoreLate(completion);
    halt();
    assert(opcode == qtiOpcode && subop == 0x05 && qtiOwned && qtiStopPending);
    finish(0);
    assert(replies == repliesBeforeStop + 1 && replyOpcode == standardOpcode && replySubop == 2 && !replyStatus);
    assert(!qtiOwned && !qtiStopPending && !stopCb);
  }

  // 別の機器の切断後も所有権と応答先を保持し、予約した停止まで完了する。
  masterEnabled = unlockAptxAdaptive = true;
  enable(true);
  assert(captureAptxAdaptivePeerTlv(tlv.data(), tlv.size(), 3));
  begin();
  finish(0);
  assert(qtiOwned && !qtiStartPending && qtiModeLlEpoch);
  const auto pendingMode = completion;
  reset("disconnected");
  assert(qtiOwned && !qtiModeLlEpoch);
  ignoreLate(pendingMode);
  // 交渉情報が消えた状態で変換できなくても、純正の START は発行しない。
  before = calls;
  begin();
  assert(calls == before && replyStatus == 0x12 && qtiOwned && !nativeStartPending && !startCb);
  enable(false);
  currentInfo = buildAptxAdaptiveOta({0x10, 8});
  begin();
  assert(opcode == qtiOpcode && subop == 10 && !adaptiveDiagSnapshot().negotiatedMode);
  halt();
  assert(qtiOwned && qtiPriorOwned && qtiStartPending && qtiStopQueued && startCb && stopCb);
  generation = qtiPendingGen;
  const auto pendingReplies = replies;
  reset("disconnected");
  assert(qtiPendingGen == generation && qtiStartPending && qtiStopQueued && startCb == reply && stopCb == reply);
  finish(0);
  assert(replies == pendingReplies + 1 && replySubop == 1 && !replyStatus && opcode == qtiOpcode && subop == 5);
  reset("disconnected");
  assert(qtiOwned && qtiStopPending && stopCb == reply);
  finish(0);
  assert(replies == pendingReplies + 2 && replySubop == 2 && !replyStatus && !qtiOwned && !qtiStopPending);

  // コントローラ停止時だけ保留中の開始と停止を破棄し、遅着した応答を無視する。
  begin();
  halt();
  generation = qtiPendingGen;
  reset("bt_off");
  assertReset(generation);
  assert(std::strstr(nativeEvents.read().data(), "QTI_RESET reason=bt_off"));
  ignoreLate(completion);
  native();
  assert(completion == reply);
}

struct SbcHalClient {
  using Config = std::array<int32_t, 0x70 / 4>;
  Config expected{};
  uint8_t transport[0x74]{2};
  Info pointer = transport;
  bool success{};
  int calls{};

  static bool update(void *self, const void *config) {
    auto &client = *static_cast<SbcHalClient *>(self);
    ++client.calls;
    assert(!std::memcmp(config, client.expected.data(), sizeof(client.expected)));
    return client.success;
  }
};

void checkSbcHalUpdate(Info hal, int oldRate, int fullRate, int limitedRate) {
  SbcHalClient client;
  adaptive.halTransportOff = offsetof(SbcHalClient, pointer);
  adaptive.halTransportAudioTagOff = 0x70;
  a2dpHalStarted = false;
  SbcHalClient::Config config{};
  const int base = adaptive.halSehAidl ? 0 : 8;
  std::memcpy(config.data() + base / 4, hal, 0x2c);
  config[0x68 / 4] = 1;
  config[(base + 4) / 4] = oldRate;
  auto &mtu = config[(base + 8) / 4], &minBp = config[(base + 0x24) / 4];
  const auto update = [&](int low, int high, int expectedRate, bool success = true) {
    const auto before = config;
    client.expected = config;
    client.expected[(base + 4) / 4] = expectedRate;
    client.expected[(base + 0x24) / 4] = low;
    client.expected[(base + 0x28) / 4] = high;
    client.success = success;
    const int calls = client.calls;
    assert(halClientUpdateAudioConfigHook(&client, config.data()) == success);
    assert(config == before && client.calls == calls + 1);
  };
  const auto hits = sbcXqHalHits.load();
  for (int offset : {0x68, base, base + 0x58, base + 0x1c, base + 0x1d, base + 0x1e}) {
    auto &value = reinterpret_cast<uint8_t *>(config.data())[offset];
    value ^= 1;
    update(2, 53, oldRate);
    value ^= 1;
  }
  sbcXqAutoFallback = true;
  update(2, 53, oldRate);
  sbcXqAutoFallback = false;
  masterEnabled = false;
  update(2, 53, oldRate);
  masterEnabled = true;
  assert(sbcXqHalHits == hits);

  for (int actualMtu : {879, 999, 1005}) {
    mtu = actualMtu;
    update(2, 49, fullRate);
    assert(sbcXqHalMtu == actualMtu && sbcXqHalBp == 49 && sbcXqKbps == 574);
  }
  mtu = 663;
  update(2, 38, limitedRate);
  minBp = 53;
  const auto failures = halUpdateConfig.failures.load();
  update(38, 38, limitedRate, false);
  assert(sbcXqHalHits == hits + 5 && sbcXqHalMtu == 663 && sbcXqHalBp == 38 && sbcXqKbps == 453);
  assert(halUpdateConfig.failures == failures + 1);
  // 復旧後の再試行にも同じ調整済みの構成を渡し、呼び出し元には元の構成を返す。
  const auto start = originalStartSession.exchange(+[](void *self) {
    static_cast<SbcHalClient *>(self)->success = true;
    return 0;
  });
  const auto before = config;
  const auto callsBeforeRetry = client.calls;
  a2dpHalStarted = true;
  assert(halClientUpdateAudioConfigHook(&client, config.data()));
  assert(client.calls == callsBeforeRetry + 2 && config == before);
  assert(halUpdateConfig.failures == failures + 1);
  originalStartSession = start;
  const auto startFailures = halStartSession.failures.load();
  assert(halClientStartSessionHook(nullptr) == -16 && halStartSession.failures == startFailures);
  assert(halClientStartSessionHook(&client) == -22 && halStartSession.failures == startFailures + 1);
  const auto events = nativeEvents.read();
  for (auto key : {"SBC_XQ_HAL hz=44100 mtu=879 bp=53->49 kbps=574", "HAL_UPD_CFG ok=0", "HAL_START_SES rc=-22"})
    assert(std::strstr(events.data(), key));
}

void checkSbcOffloadGate() {
  masterEnabled = examined = playbackScanned = standardExamined = true;
  unlockAptxAdaptive = unlockAptxLl = offloadLdac = ready = false;
  adaptive = {};
  adaptive.a2dpCodecToHalConfig = 0x1600;
  originalHalConfig = nullptr;
  sbcXqHalExamined = false;
  resetSbcXq(SbcXqMode::Off);
  targets = {.supported = 0x1000, .sbcSetCodecConfig = 0x1100, .sbcOtaCodecConfigOff = 0x1a0,
             .sbcIsSourceOff = 0x1dc, .sbcEncoderInit = 0x1200,
             .isCodecOffloadingEnabled = {0x1300, 0x1400, 0x1500}, .isCodecOffloadingEnabledCount = 3};
  static std::array<IsCodecOffloadingEnabledFn, 3> hooks{};
  static std::array<int, 3> delegated{};
  static const void *last{};
  installHook = [](void *entry, void *hook, void **backup) {
    const auto address = reinterpret_cast<Address>(entry);
    if (address == targets.supported) *backup = reinterpret_cast<void *>(stockSupport);
    else if (address == targets.sbcSetCodecConfig) {
      assert(hook == reinterpret_cast<void *>(sbcSetCodecConfigHook));
      *backup = reinterpret_cast<void *>(+[](void *, Info, bool, uint8_t *) -> uint8_t { return 0; });
    } else if (address == targets.sbcEncoderInit) {
      assert(hook == reinterpret_cast<void *>(sbcEncoderInitHook));
      *backup = reinterpret_cast<void *>(+[](void *) {});
    } else if (address == adaptive.a2dpCodecToHalConfig) {
      assert(hook == reinterpret_cast<void *>(a2dpCodecToHalConfigHook));
      *backup = reinterpret_cast<void *>(+[](Info, uint8_t *) { return true; });
    } else {
      const auto slot = (address - 0x1300) / 0x100;
      assert(slot < hooks.size() && !hooks[slot]);
      hooks[slot] = reinterpret_cast<IsCodecOffloadingEnabledFn>(hook);
      constexpr std::array originals{
          +[](const void *p) { ++delegated[0]; last = p; return true; },
          +[](const void *p) { ++delegated[1]; last = p; return false; },
          +[](const void *p) { ++delegated[2]; last = p; return true; }};
      *backup = reinterpret_cast<void *>(originals[slot]);
    }
    return 0;
  };
  // オフ起動でも全入口を登録する。一つだけ退避先が欠けた場合も準備完了にしない。
  installTargets();
  assert(sbcXqHooksReady() && sbcXqOffloadGateReady());
  const auto saved = originalIsCodecOffloading[1].exchange(nullptr);
  readStatus();
  assert(status.find("sbc_xq_offload_gate_ready=0;sbc_xq_offload_gate_count=3;") != status.npos);
  originalIsCodecOffloading[1] = saved;
  ready = false;
  assert(!sbcXqOffloadGateReady());
  ready = true;
  const int32_t sbc = 1, aacType = 2, ldac = 5;
  const auto expectStock = [&](const void *config) {
    const auto hits = sbcXqOffloadGateHits.load();
    for (size_t i = 0; i < hooks.size(); ++i) {
      const auto before = delegated[i];
      assert(hooks[i](config) == (i != 1));
      assert(delegated[i] == before + 1 && last == config);
    }
    assert(sbcXqOffloadGateHits == hits);
  };
  expectStock(&sbc);
  const auto configure = Java_net_ryuya_1dev_galaxycodectools_nativebridge_NativeBindings_configureSbcXq;
  const auto master = Java_net_ryuya_1dev_galaxycodectools_nativebridge_NativeBindings_configure;
  master(nullptr, nullptr, false, false, false, false, false, 4501, false);
  configure(nullptr, nullptr, int(SbcXqMode::Auto));
  assert(sbcXqHooksReady() && !sbcXqHalExamined && !originalHalConfig);
  master(nullptr, nullptr, true, false, false, false, false, 4501, false);
  assert(sbcXqHalExamined && originalHalConfig);
  const auto before = delegated;
  for (auto hook : hooks) assert(!hook(&sbc));
  assert(delegated == before && sbcXqOffloadGateHits == 3);
  expectStock(&aacType);
  expectStock(&ldac);
  expectStock(nullptr);
  sbcXqAutoFallback = true;
  expectStock(&sbc);
  sbcXqAutoFallback = false;
  masterEnabled = false;
  expectStock(&sbc);
  masterEnabled = true;
  configure(nullptr, nullptr, int(SbcXqMode::Off));
  expectStock(&sbc);
  sbcXqOffloadGateHits = UINT64_MAX;
  readStatus();
  assert(status.find("sbc_xq_offload_gate_ready=1;sbc_xq_offload_gate_count=3;"
                     "sbc_xq_offload_gate_hits=18446744073709551615;") < status.find(";rva_offload_rsp="));
  assert(status.size() < 12288 && status.find(";aptx_ad_hal_features=") != status.npos);
  for (auto &slot : originalIsCodecOffloading) slot = nullptr;
  sbcXqOffloadGateHits = 0;
  originalSbcSetCodecConfig = nullptr;
  originalSbcEncoderInit = nullptr;
}

// 本体や Adaptive の登録とは独立に SBC 経路を有効にし、実際のバイト位置と委譲順を調べる。
void checkSbcXqHooks() {
  masterEnabled = ready = examined = playbackScanned = true;
  unlockAptxAdaptive = unlockAptxLl = offloadLdac = false;
  standardExamined = true;
  clearVendorHooks();
  originalUpdateConfig = nullptr;
  originalStartSession = nullptr;
  image.baseAddress = 0x10000;
  targets = {.sbcSetCodecConfig = 0x10100, .sbcOtaCodecConfigOff = 0x1a0,
             .sbcIsSourceOff = 0x1dc, .sbcEncoderInit = 0x10200};
  adaptive = playbackTargets();
  static int installations{}, swCalls{};
  static bool halSuccess = true;
  static uint8_t configStatus = 0;
  installHook = [](void *entry, void *hook, void **original) {
    ++installations;
    const auto address = reinterpret_cast<Address>(entry);
    if (address == targets.sbcSetCodecConfig) {
      assert(hook == reinterpret_cast<void *>(sbcSetCodecConfigHook));
      *original = reinterpret_cast<void *>(+[](void *, Info, bool, uint8_t *result) -> uint8_t {
        constexpr uint8_t stock[]{6, 0, 0, 0x21, 0x15, 2, 35};
        std::memcpy(result, stock, sizeof(stock));
        return configStatus;
      });
    } else if (address == targets.sbcEncoderInit) {
      assert(hook == reinterpret_cast<void *>(sbcEncoderInitHook));
      *original = reinterpret_cast<void *>(+[](void *params) {
        ++swCalls;
        auto *fields = static_cast<int16_t *>(params);
        if (fields && fields[7] != 328) {
          assert((fields[6] == 53 && fields[7] == 618) || (fields[6] == 38 && fields[7] == 453));
          fields[6] = 4000 * fields[7] / 44100 - 3;
        }
      });
    } else if (address == adaptive.halClientUpdateAudioConfig) {
      assert(hook == reinterpret_cast<void *>(halClientUpdateAudioConfigHook));
      *original = reinterpret_cast<void *>(SbcHalClient::update);
    } else if (address == adaptive.halClientStartSession) {
      assert(hook == reinterpret_cast<void *>(halClientStartSessionHook));
      *original = reinterpret_cast<void *>(+[](void *self) { return self ? -22 : -16; });
    } else {
      assert(address == adaptive.a2dpCodecToHalConfig && hook == reinterpret_cast<void *>(a2dpCodecToHalConfigHook));
      *original = reinterpret_cast<void *>(+[](Info, uint8_t *) { return halSuccess; });
    }
    return 0;
  };
  const auto configure = [](int mode) {
    Java_net_ryuya_1dev_galaxycodectools_nativebridge_NativeBindings_configureSbcXq(nullptr, nullptr, mode);
  };
  const auto setOffload = [](bool offload) {
    Java_net_ryuya_1dev_galaxycodectools_nativebridge_NativeBindings_configureSbcXqOffload(nullptr, nullptr, offload);
  };
  configure(0);
  assert(!installations);
  // 一部の候補が競合、または未検出でも本体を巻き戻さない。
  const auto complete = targets;
  adaptive.aptxAdConflictMask = AptxAdaptiveTargets::halConfigBit;
  targets.sbcIsSourceOff = 0;
  targets.sbcEncoderInit = 0;
  configure(1);
  assert(!installations && ready);
  adaptive.aptxAdConflictMask = 0;
  targets = complete;
  configure(1);
  configure(1);
  assert(installations == 3);

  // 後から Adaptive を登録しても、SBC 単独で登録した HAL 変換は共有される。
  Transaction tx{};
  tx.backend.install = [](void *entry, void *hook, void **original) {
    assert(reinterpret_cast<Address>(entry) != adaptive.a2dpCodecToHalConfig);
    *original = hook;
    return 0;
  };
  tx.backend.remove = [](void *) { return 0; };
  assert(installVendorHooks(tx, adaptive, true));
  assert(tx.count == 16 && tx.reused == 1);
  tx.rollback();
  assert(originalHalConfig.load() && !originalOffload.load() && !originalIndex.load());

  struct SbcObject {
    uintptr_t vtable{};
    std::recursive_mutex mutex;
    uint8_t storage[0x1e0]{};
  } object;
  static_assert(offsetof(SbcObject, mutex) == 8 && offsetof(SbcObject, storage) < 0x1a0);
  auto *self = reinterpret_cast<uint8_t *>(&object);
  uint8_t peer[]{6, 0, 0, 0x3f, 0xff, 2, 53}, result[7]{};
  auto *ota = self + 0x1a0;
  ota[0] = 6;
  const auto negotiate = [&] { return sbcSetCodecConfigHook(self, peer, true, result); };
  assert(!negotiate() && result[3] == 0x21 && !sbcXqHits);
  self[0x1dc] = 1;
  const auto encoder = originalSbcEncoderInit.exchange(nullptr);
  const auto converter = originalHalConfig.exchange(nullptr);
  assert(!negotiate() && result[3] == 0x21 && !sbcXqHits);
  readStatus();
  assert(status.find("sbc_xq_ready=1;sbc_xq_sw_ready=0") != status.npos);
  assert(status.find("sbc_xq_mode=0") != status.npos);
  originalHalConfig = converter;
  readStatus();
  assert(status.find("sbc_xq_sw_ready=0;sbc_xq_hal_ready=1;sbc_xq_mode=1") != status.npos);
  configStatus = 0xc2;
  assert(negotiate() == 0xc2 && result[3] == 0x21 && !sbcXqHits);
  configStatus = 0;
  ota[2] = 2;
  assert(!negotiate() && result[3] == 0x24 && result[6] == 53 && !ota[3] && !ota[6]);
  ota[2] = 0;
  setOffload(true);
  assert(!sbcXqNegotiatedBp && !sbcXqPeerDual && !sbcXqKbps);
  assert(!negotiate() && result[6] == 49 && ota[6] == 49 && sbcXqKbps == 574);
  setOffload(true);
  assert(sbcXqNegotiatedBp == 49 && sbcXqKbps == 574);
  readStatus();
  assert(status.find("sbc_xq_offload=1;") != status.npos);
  setOffload(false);
  assert(!sbcXqNegotiatedBp && !sbcXqPeerDual && !sbcXqKbps);
  assert(!negotiate() && ota[3] == 0x24 && ota[6] == 53 && sbcXqNegotiatedBp == 53);
  assert(!ota[4] && !ota[5] && sbcXqPeerDual && sbcXqKbps == 618);

  int32_t fields[12]{};
  auto *hal = reinterpret_cast<uint8_t *>(fields);
  fields[0] = 1;
  fields[2] = 663;
  fields[6] = 44100;
  hal[0x1c] = 3;  // デュアルチャンネル
  hal[0x1d] = 16; // ブロック長
  hal[0x1e] = 8;  // サブバンド数
  hal[0x1f] = 1;  // ビット割り当て方式
  fields[9] = 2;
  fields[10] = 53;
  const auto convert = [&] { return a2dpCodecToHalConfigHook(nullptr, hal); };
  halSuccess = false;
  assert(!convert() && fields[10] == 53 && !sbcXqHalHits);
  halSuccess = true;
  hal[0x1c] = 2;
  assert(convert() && fields[10] == 53 && !sbcXqHalHits);
  hal[0x1c] = 3;
  hal[0x1d] = 12;
  assert(convert() && fields[10] == 53 && !sbcXqHalHits);
  hal[0x1d] = 16;
  hal[0x1e] = 4;
  assert(convert() && fields[10] == 53 && !sbcXqHalHits);
  hal[0x1e] = 8;
  assert(convert() && fields[10] == 38 && sbcXqHalHits == 1 && sbcXqKbps == 453);
  assert(hal[0x1c] == 3 && hal[0x1d] == 16 && hal[0x1e] == 8 && hal[0x1f] == 1);
  originalSbcEncoderInit = encoder;
  readStatus();
  const auto persistent = status.substr(0, status.find(";rva_offload_rsp="));
  for (const auto *field : {"sbc_xq_ready=1", "sbc_xq_sw_ready=1", "sbc_xq_hal_ready=1", "sbc_xq_mode=1",
       "sbc_xq_offload=0", "sbc_xq_hal_bp=38", "sbc_xq_hal_mtu=663", "sbc_xq_kbps=453", "sbc_xq_reason=applied",
       "rva_sbc_setcfg=0x100", "rva_sbc_enc_init=0x200"}) assert(persistent.find(field) != status.npos);

  adaptive.halClientUpdateAudioConfig = 0x10300;
  adaptive.halClientStartSession = 0x10400;
  adaptive.halAudioTagOff = 0x64;
  // 探索結果に後から追加した入口は次回の登録処理で拾う。
  attemptPlaybackHooks();
  assert(installations == 4 && originalStartSession.load() && !originalUpdateConfig.load());
  fields[9] = fields[10] = 53;
  assert(convert() && fields[9] == 38 && fields[10] == 38);
  // 更新側の構成を識別できる場合は、変換時の仮 MTU では変更しない。
  adaptive.halAudioTagOff = 0x68;
  attemptPlaybackHooks();
  configure(1);
  assert(installations == 5 && originalUpdateConfig.load());
  fields[9] = 2;
  fields[10] = 53;
  assert(convert() && fields[10] == 53 && sbcXqHalHits == 2);
  originalSbcEncoderInit = nullptr;
  // 交渉時にオフロードを想定していなくても、HAL には ADSP の上限内の値だけを渡す。
  checkSbcHalUpdate(hal, 328, 574, 453);
  checkSbcHalUpdate(hal, 328000, 574000, 453000);
  adaptive.halSehAidl = true;
  checkSbcHalUpdate(hal, 328000, 574000, 453000);
  adaptive.halSehAidl = false;
  originalHalConfig = nullptr;
  readStatus();
  assert(status.find("sbc_xq_sw_ready=0;sbc_xq_hal_ready=1;sbc_xq_mode=1") != status.npos);
  originalSbcEncoderInit = encoder;
  const auto update = originalUpdateConfig.exchange(nullptr);
  assert(effectiveSbcXqMode() == SbcXqMode::Auto);
  originalUpdateConfig = update;

  int16_t params[]{2, 3, 8, 2, 16, 0, 26, 328};
  sbcEncoderInitHook(params);
  assert(params[7] == 328 && swCalls == 1 && !sbcXqSwHits);
  params[1] = 1;
  sbcEncoderInitHook(params);
  assert(params[6] == 53 && params[7] == 618 && swCalls == 2 && sbcXqSwHits == 1 && sbcXqSwBp == 53);
  // HAL の値に依存せず、同じ交渉のままでも初期化時のピア情報に追従する。
  struct EncoderState {
    uint16_t effectiveMtu{}, padding{};
    EncoderPeerParams peer{};
  } control;
  static_assert(offsetof(EncoderState, peer) == 4);
  targets.sbcEncoderMtu = reinterpret_cast<Address>(&control);
  image.readable[0] = {targets.sbcEncoderMtu, targets.sbcEncoderMtu + sizeof(control)};
  for (auto [mtu, effective, expected] : {std::tuple{663, 663, 38}, {767, 0, 38}, {768, 768, 53},
                                         {1005, 663, 38}, {1005, 879, 53}, {0, 0, 53}}) {
    control.peer.mtu = mtu;
    control.effectiveMtu = effective;
    sbcEncoderInitHook(params);
    assert(sbcXqNegotiatedBp == 53 && sbcXqSwBp == expected && params[6] == expected);
    assert(sbcXqSwMtu == sbcXqEncoderMtu(effective, mtu) && sbcXqKbps == params[7]);
  }
  assert(swCalls == 8 && sbcXqSwHits == 7);
  targets.sbcEncoderMtu = 0;
  image.readable[0] = {};
  adjustSbcXqHal(hal);
  assert(sbcXqHalBp == 38 && !sbcXqSwBp && sbcXqKbps == 453);
  assert(std::strstr(nativeEvents.read().data(), "SBC_XQ_SW"));
  peer[6] = 37;
  assert(!negotiate() && result[3] == 0x21 && !sbcXqNegotiatedBp && !sbcXqHalBp && !sbcXqSwBp);
  assert(std::string_view(sbcXqReason.load()) == "peer_bitpool_too_low");
  params[7] = 328;
  sbcEncoderInitHook(params);
  assert(params[7] == 328 && swCalls == 9 && sbcXqSwHits == 7);

  originalAvdtRej = originalAvdtRsp = +[](void *, Info) {};
  originalAvdtBld = +[](uint8_t **p, const void *cfg) {
    *(*p)++ = 7;
    std::memcpy(*p, cfg, 7);
    *p += 7;
  };
  uint8_t message[8]{};
  const auto send = [&] {
    auto *end = message;
    avdtMsgBldCfgHook(&end, result);
    assert(lastTxCodec == 0);
  };
  const uint8_t unsupported[]{0x29, 7, 3, 4, 3}, sepInUse[]{0x13, 7, 3, 4, 3};
  const uint8_t badState[]{0x31, 7, 3, 4, 5}, noError[]{0, 7, 3, 4, 3};
  const uint8_t transportRej[]{0x81, 1, 3, 4, 3}, openRej[]{0x29, 7, 3, 4, 6};
  send();
  avdtSetconfigRejHook(nullptr, unsupported);
  assert(!sbcXqAutoFallback && !sbcXqPending);
  peer[6] = 53;
  // Media Transport の競合後も、旧設定とソフトウェア設定の両方で交渉済みの値を維持する。
  for (bool offload : {true, false}) {
    setOffload(offload);
    const int bp = offload ? 49 : 53;
    assert(!negotiate() && result[3] == 0x24 && result[6] == bp);
    send();
    avdtSetconfigRejHook(nullptr, transportRej);
    assert(!sbcXqPending && !sbcXqAutoFallback && !sbcXqRejHits);
    send();
    assert(!negotiate() && result[3] == 0x24 && result[6] == bp && sbcXqPending);
    for (Info data : {Info(openRej), Info(nullptr)}) {
      avdtSetconfigRejHook(nullptr, data);
      assert(sbcXqPending && !sbcXqAutoFallback);
    }
    avdtSetconfigRspHook(nullptr, nullptr);
    assert(!sbcXqPending && sbcXqNegotiatedBp == bp);
  }
  assert(!negotiate() && !sbcXqPending);
  // 複数の周波数を含む能力広告は、新たな設定送信にも応答待ちの解除にもならない。
  result[3] = 0x34;
  send();
  assert(!sbcXqPending);
  result[3] = 0x24;
  send();
  assert(sbcXqPending);
  result[3] = 0x3f;
  send();
  assert(sbcXqPending);
  avdtSetconfigRspHook(nullptr, nullptr);
  assert(!negotiate() && !sbcXqPending);
  avdtSetconfigRejHook(nullptr, unsupported);
  assert(!sbcXqAutoFallback && sbcXqNegotiatedBp == 53);
  for (Info data : {Info(sepInUse), Info(badState), Info(noError)}) {
    send();
    assert(sbcXqPending);
    avdtSetconfigRejHook(nullptr, data);
    assert(!sbcXqPending && !sbcXqAutoFallback && !sbcXqRejHits && sbcXqNegotiatedBp == 53);
  }
  assert(std::strstr(nativeEvents.read().data(), "AVDT_REJ err=13"));
  assert(std::strstr(nativeEvents.read().data(), "AVDT_REJ err=31"));
  send();
  result[3] = 0x21;
  send();
  assert(!sbcXqPending && !negotiate());
  send();
  avdtSetconfigRejHook(nullptr, unsupported);
  assert(sbcXqAutoFallback && sbcXqRejHits == 1 && !sbcXqNegotiatedBp);
  assert(std::strstr(nativeEvents.read().data(), "SBC_XQ_REJ bp=53 err=29 param=07 sig=3"));
  assert(!negotiate() && result[3] == 0x21 && std::string_view(sbcXqReason.load()) == "auto_fallback");
  const auto disconnect = [] {
    Java_net_ryuya_1dev_galaxycodectools_nativebridge_NativeBindings_resetAptxAdaptiveNegotiation(
        nullptr, nullptr, nullptr);
    assert(sbcXqMode == SbcXqMode::Auto && std::string_view(sbcXqReason.load()) == "waiting");
    assert(!sbcXqPeerDual && !sbcXqPeerMaxBp && !sbcXqPending && !sbcXqNegotiatedBp && !sbcXqKbps);
  };
  disconnect();
  assert(!sbcXqAutoFallback && !negotiate() && result[3] == 0x24);
  send();
  disconnect();
  assert(!negotiate() && !sbcXqPending);
  send();
  avdtSetconfigRejHook(nullptr, unsupported);
  assert(sbcXqAutoFallback && sbcXqRejHits == 2);
  configure(1);
  assert(!sbcXqAutoFallback && !negotiate() && result[3] == 0x24);
  send();
  avdtSetconfigRejHook(nullptr, unsupported);
  assert(sbcXqAutoFallback && sbcXqRejHits == 3);
  Java_net_ryuya_1dev_galaxycodectools_nativebridge_NativeBindings_configure(
      nullptr, nullptr, false, false, false, false, false, 0, false);
  assert(!sbcXqAutoFallback && !sbcXqNegotiatedBp && !negotiate() && result[3] == 0x21);
  Java_net_ryuya_1dev_galaxycodectools_nativebridge_NativeBindings_resetAptxAdaptiveNegotiation(
      nullptr, nullptr, nullptr);
  assert(sbcXqMode == SbcXqMode::Off && std::string_view(sbcXqReason.load()) == "off");
  const auto events = nativeEvents.read();
  for (auto key : {"SBC_XQ_CFG", "SBC_XQ_REJ"})
    assert(std::strstr(events.data(), key));
}

void checkGenericDisableCurrentCodec() {
  ready = masterEnabled = true;
  unlockAptxAdaptive = false;
  genericTransientRetry.reset();
  originalAvdtBld = [](uint8_t **p, const void *cfg) {
    const auto size = 1 + static_cast<Info>(cfg)[0];
    *(*p)++ = 7;
    std::memcpy(*p, cfg, size);
    *p += size;
  };
  originalAvdtRej = originalAvdtRsp = +[](void *, Info) {};
  originalDisableCurrentCodec = [](void *, const void *, uint8_t *info, uint8_t *sep) {
    info[0] = 0;
    *sep = 0;
    return false;
  };
  const auto send = [](Info info) {
    uint8_t tx[avdtCodecSize + 1]{};
    auto end = tx;
    avdtMsgBldCfgHook(&end, info);
  };
  const auto disable = [](auto info, bool retry) {
    const auto before = info;
    uint8_t sep = 6;
    assert(btaAvCoDisableCurrentCodecHook(nullptr, nullptr, info.data(), &sep) == retry);
    if (retry) assert(info == before && sep == 6);
    else assert(!info[0] && !sep);
  };
  const uint8_t transport[]{0x81, 1, 4, 6, 3}, unsupported[]{0x12, 7, 5, 6, 3};
  const std::array<uint8_t, 7> sbc{6, 0, 0, 0x24, 0x15, 2, 53};

  // SBC XQ のフォールバック時には直前の一時拒否を破棄し、次の AAC には影響させない。
  originalSbcSetCodecConfig = [](void *, Info, bool, uint8_t *) -> uint8_t { return 0; };
  originalSbcEncoderInit = [](void *) {};
  resetSbcXq(SbcXqMode::Auto);
  sbcXqNegotiatedBp = 53;
  send(sbc.data());
  avdtSetconfigRejHook(nullptr, transport);
  send(sbc.data());
  avdtSetconfigRejHook(nullptr, unsupported);
  assert(sbcXqAutoFallback);
  disable(sbc, false);

  send(aac.data());
  avdtSetconfigRejHook(nullptr, transport);
  avdtSetconfigRspHook(nullptr, nullptr);
  disable(aac, false);
  for (unsigned attempt = 1; attempt <= 4; ++attempt) {
    send(aac.data());
    avdtSetconfigRejHook(nullptr, transport);
    disable(aac, attempt <= 3);
  }
  assert(std::strstr(nativeEvents.read().data(), "AVDT_REJ_RETRY codec=AAC count=3 err=81/01 sig=3"));

  avdtSetconfigRejHook(nullptr, transport);
  Java_net_ryuya_1dev_galaxycodectools_nativebridge_NativeBindings_configure(
      nullptr, nullptr, false, false, false, false, false, 0, false);
  masterEnabled = true;
  disable(aac, false);
  send(aac.data());
  avdtSetconfigRejHook(nullptr, transport);
  disable(aac, true);
}
}

// 実際のライブラリがない状態で、適用を試みた時点と保留中を区別する。
void checkLhdcv5Deferral() {
  image = {};
  targets = {};
  unlockAptxLl = unlockLhdcv5Beta = lhdcv5HalExamined = false;
  ready = masterEnabled = unlockLhdcv5 = true;
  attemptLhdcv5SehSetupCodecPatch();
  attemptLhdcv5RuntimePatches();
  assert(!lhdcv5Examined && !lhdcv5HalExamined);
  targets.hasLhdcv5Gate = true;
  unlockLhdcv5 = false;
  attemptLhdcv5SehSetupCodecPatch();
  attemptLhdcv5RuntimePatches();
  assert(!lhdcv5Examined && !lhdcv5HalExamined);
  unlockLhdcv5 = true;
  auto build = +[](uint8_t **end, const void *cfg) {
    const auto bytes = static_cast<Info>(cfg);
    std::memcpy(*end, bytes, bytes[1] + 2);
    *end += bytes[1] + 2;
  };
  auto parse = +[](void *, Info, uint16_t, uint8_t *, uint8_t sig) -> uint8_t {
    if (sig == 3) assert(lhdcv5EnqExamined);
    return 1;
  };
  uint8_t config[]{7, 13, 0, 0xff, 0x3a, 5, 0, 0, 0x35, 0x4c, 0x10, 2, 1, 1, 0};
  for (int mode = 0; mode < 3; ++mode) {
    lhdcv5Examined = lhdcv5EnqExamined = lhdcv5HalExamined = false;
    originalAvdtBld = mode == 0 ? build : nullptr;
    originalAvdtPrs = mode == 1 ? parse : nullptr;
    attemptLhdcv5SehSetupCodecPatch();
    attemptLhdcv5RuntimePatches();
    assert(lhdcv5HalExamined && lhdcv5Examined && lhdcv5EnqExamined == (mode == 2));
    if (mode != 2) {
      readStatus();
      assert(status.find("lhdcv5_ovf_found=0;lhdcv5_ovf_patched=0;lhdcv5_ovf_err=not_found;"
                         "lhdcv5_hal_ok=0;lhdcv5_hal_err=not_found;lhdcv5_enq_ok=0;lhdcv5_enq_err=deferred;")
             != status.npos);
      assert(status.find("aptx_ad_hal_features=") != status.npos);
    }
    if (mode == 0) {
      uint8_t tx[sizeof(config)]{};
      const auto send = [&] {
        auto end = tx;
        avdtMsgBldCfgHook(&end, config);
        assert(end == tx + sizeof(tx));
      };
      config[10] = 0x35;
      send();
      config[10] = 0x10;
      config[11] = 6;
      send();
      config[11] = 2;
      config[4] = 0x39;
      send();
      config[4] = 0x3a;
      assert(!lhdcv5EnqExamined);
      send();
    } else if (mode == 1) {
      for (auto sig : {2, 9, 12}) {
        assert(avdtMsgPrsCfgHook(nullptr, config, sizeof(config), nullptr, sig) == 1);
        assert(!lhdcv5EnqExamined);
      }
      assert(avdtMsgPrsCfgHook(nullptr, config, sizeof(config), nullptr, 3) == 1);
    }
    assert(lhdcv5EnqExamined && std::string_view(lhdcv5EnqError.load()) == "not_found");
    const auto events = nativeEvents.read();
    assert(std::strstr(events.data(), "LHDCV5_OVF") && std::strstr(events.data(), "LHDCV5_HAL") &&
           std::strstr(events.data(), "LHDCV5_ENQ ok=0"));
    recordEvent("TEST", "once");
    const auto before = nativeEvents.read();
    attemptLhdcv5SehSetupCodecPatch();
    attemptLhdcv5RuntimePatches();
    attemptLhdcv5EnqueuePatch();
    assert(before == nativeEvents.read());
  }
}

void checkSoftwarePlaybackDiagnostics() {
  const auto before = offloadResponse.hits.load();
  const auto started = a2dpStarted.hits.load(), requests = halStartRequest.hits.load();
  const auto updates = halUpdateConfig.hits.load(), sessions = halStartSession.hits.load();
  static unsigned responses{};
  originalOffloadRsp = [](Info) { ++responses; };
  originalA2dpStarted = [](const void *, Info, bool local, bool) { return local; };
  originalStartRequest = [](void *, bool) -> uint8_t { return 3; };
  originalUpdateConfig = [](void *, const void *config) { return config == nullptr; };
  originalStartSession = [](void *) { return -71; };
  uint8_t param[16]{0x34, 0x12, 1};
  const uint8_t result[]{1};
  Info buffer = result;
  std::memcpy(param + 8, &buffer, sizeof(buffer));
  const auto delegated = responses;
  btaAvOffloadRspHook(param);
  assert(responses == delegated + 1 && offloadResponse.hits == before + 1);
  assert(btifA2dpOnStartedHook(nullptr, nullptr, true, false) && a2dpStarted.hits == started + 1);
  assert(a2dpTransportStartRequestHook(nullptr, false) == 3 && halStartRequest.hits == requests + 1);
  assert(halClientUpdateAudioConfigHook(nullptr, nullptr) && halUpdateConfig.hits == updates + 1);
  assert(halClientStartSessionHook(nullptr) == -71 && halStartSession.hits == sessions + 1);
}

void checkLegacySehSetupCodec() {
  using Fixture = codec::test::Lhdcv5PatchFixture;
  const auto configure = Java_net_ryuya_1dev_galaxycodectools_nativebridge_NativeBindings_configure;
  const auto beta = Java_net_ryuya_1dev_galaxycodectools_nativebridge_NativeBindings_configureLhdcv5Beta;
  const auto lowLatency = Java_net_ryuya_1dev_galaxycodectools_nativebridge_NativeBindings_configureAptxLl;
  static unsigned diagnostics{};
  installHook = [](void *entry, void *replacement, void **backup) {
    const auto address = reinterpret_cast<Address>(entry);
    if (address >= 21 && address <= 25) {
      const std::array hooks{reinterpret_cast<void *>(btaAvOffloadRspHook),
          reinterpret_cast<void *>(btifA2dpOnStartedHook), reinterpret_cast<void *>(a2dpTransportStartRequestHook),
          reinterpret_cast<void *>(halClientUpdateAudioConfigHook), reinterpret_cast<void *>(halClientStartSessionHook)};
      assert(replacement == hooks[address - 21]);
      ++diagnostics;
    }
    *backup = reinterpret_cast<void *>(stockSupport);
    return 0;
  };
  removeHook = [](void *) { return 0; };
  enum class Order { MasterFirst, CodecFirst, BeforeCore };
  for (auto enable : {beta, lowLatency}) for (auto order : {Order::MasterFirst, Order::CodecFirst, Order::BeforeCore}) {
    protectionCalls = 0;
    alignas(4096) Fixture fixture;
    fixture.setup(400, 25, false);
    fixture.userConfig(800, 7);
    fixture.code[100] = 0x7100267f;
    image = fixture.image();
    image.baseAddress = fixture.pc(0);
    targets = {.supported = 29, .create = 30, .inlineSourceLoopPatch = fixture.pc(100),
               .inlineSourceLoopOriginal = fixture.code[100], .inlineSourceLoopReplacement = 0x7100327f,
               .sourceSepAdjustStockLimit = 13, .sourceSepAdjustReady = true, .sinkSbcIndex = 12};
    adaptive = playbackTargets();
    adaptive.aptxAdFoundMask = AptxAdaptiveTargets::llRequired;
    adaptive.a2dpGetPacketTimestamp = 20;
    adaptive.btaAvOffloadRsp = 21;
    adaptive.btifA2dpOnStarted = 22;
    adaptive.a2dpTransportStartRequest = 23;
    adaptive.halClientUpdateAudioConfig = 24;
    adaptive.halClientStartSession = 25;
    originalOffloadRsp = nullptr;
    originalA2dpStarted = nullptr;
    originalStartRequest = nullptr;
    originalUpdateConfig = nullptr;
    originalStartSession = nullptr;
    diagnostics = 0;
    clearVendorHooks();
    ready = order != Order::BeforeCore;
    examined = playbackScanned = standardExamined = true;
    lhdcv5HalExamined = lhdcv5HalOk = lhdcv5Examined = lhdcv5EnqExamined = false;
    lhdcv5UserConfigExamined = lhdcv5UserConfigOk = false;
    aptxLlExamined = aptxLlReady = lhdcv5SwReady = sourceLoopPatched = false;
    unlockAptxLl = unlockLhdcv5Beta = unlockAptxAdaptive = false;
    configure(nullptr, nullptr, order != Order::CodecFirst, false, false, false, false, 4501, false);
    // 準備済みでも両方の設定がオフなら探索も書き換えも開始しない。
    const auto originalLimit = fixture.code[800];
    aptxLlReady = lhdcv5SwReady = true;
    attemptLhdcv5SetCodecUserConfigPatch();
    assert(!lhdcv5UserConfigExamined && !protectionCalls && fixture.code[800] == originalLimit);
    aptxLlReady = lhdcv5SwReady = false;
    enable(nullptr, nullptr, true);
    if (order == Order::CodecFirst) {
      assert(!lhdcv5UserConfigExamined && !lhdcv5HalExamined && !aptxLlExamined);
      configure(nullptr, nullptr, true, false, false, false, false, 4501, false);
    } else if (order == Order::BeforeCore) {
      assert(!lhdcv5UserConfigExamined && !lhdcv5HalExamined && !aptxLlExamined);
      installTargets();
    }
    assert(lhdcv5SwEnabled() == (enable == beta) && llEnabled() == (enable == lowLatency));
    assert(lhdcv5HalExamined && lhdcv5HalOk && !lhdcv5Examined && !lhdcv5EnqExamined);
    assert(fixture.code[400] == 0x51002908 && fixture.code[405] == codec::test::branch(45));
    assert(lhdcv5UserConfigOk && fixture.code[800] == 0x71002c5f);
    assert(!aptxAdReady && diagnostics == 5);
    checkSoftwarePlaybackDiagnostics();
    readStatus();
    assert(status.find("lhdcv5_hal_ok=1;lhdcv5_hal_err=none;") != status.npos);
    assert(status.find("lhdcv5_usercfg_ok=1;lhdcv5_usercfg_err=none;rva_usercfg_patch=0xc80;") != status.npos);
    assert(status.find("aptx_ad_hal_features=") != status.npos);
    attempt();
    assert(lhdcv5HalOk && lhdcv5UserConfigOk && protectionCalls == 6 && diagnostics == 5);
    image = {};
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
  const uint8_t extended[]{10, 0x0f, 0xff, 0xe0, 0, 0, 0, 1, 0, 0x89, 0};
  assert(sinkCodecSupported(extended) == 0);
  assert(calls == before && sinkCodecHits == 2 && sinkOpusHits == 0);

  checkCreate();
  checkAac();
  readStatus();
  assert(status.find(";sink_opus_hits=1;sink_supported=1;sink_codec_hits=4"
                          ";sink_aac_hits=1;sink_decoder=1;sink_aac_decoder_hits=2"
                          ";sink_aac_ctor=1;sink_aac_ctor_hits=1;aptx_ad_lossless_hits=0;aptx_ad_rate=0;") != status.npos);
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
  checkAdaptiveHooks();
  checkInlineHooks();
  assert(sinkAacCtorFail == 2);
  const auto missing = nullOrigHits.load();
  originalUpdate = nullptr;
  updateHal(nullptr);
  assert(nullOrigHits == missing + 1 && std::string_view(halSkipReason.load()) == "no_target");
  originalUpdate = [](void *) {};
  offloadAptxHd = false;
  const auto beforeSkip = nativeEvents.read();
  updateHal(nullptr);
  assert(std::string_view(halSkipReason.load()) == "disabled" && nativeEvents.read() == beforeSkip);
  static Address iface[9]{};
  masterEnabled = ready = unlockAptxHd = offloadAptxHd = true;
  targets.getInterface = reinterpret_cast<Address>(+[](int) -> const void * { return iface; });
  targets.halInfo = 1;
  const auto base = reinterpret_cast<Address>(iface);
  image.readable[0] = {base, base + sizeof(iface)};
  updateHal(nullptr);
  assert(std::string_view(halSkipReason.load()) == "no_callback" && nativeEvents.read() == beforeSkip);
  iface[8] = 1;
  updateHal(nullptr);
  assert(std::strstr(nativeEvents.read().data(), "HAL_UPD skip=not_code"));
  recordEvent("TEST", "marker");
  const auto after = nativeEvents.read();
  updateHal(nullptr);
  assert(nativeEvents.read() == after);
  checkCoreDiagnostics();
  checkQtiCommands();
  checkSourcePatchTransaction();
  checkAptxLlHooks();
  checkLeAudioPreferredMatch();
  checkLeAudioContextOverride();
  checkLeAudioEncodingMetadata();
  checkBluetoothProperties();
  checkSbcOffloadGate();
  checkSbcXqHooks();
  checkGenericDisableCurrentCodec();
  checkLhdcv5Deferral();
  checkLegacySehSetupCodec();
  checkPlaybackScanOrder();
}
