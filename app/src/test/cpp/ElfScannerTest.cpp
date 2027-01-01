#include "ElfScanner.h"
#include <algorithm>
#include <cassert>
#include <cstring>

using namespace codec;

namespace {
constexpr uint32_t paciasp = 0xd503233f;
constexpr uint32_t reject = 0x52801840;
constexpr char decoderName[] = "A2DP_GetDecoderInterface";
constexpr char sinkName[] = "A2DP_IsSinkCodecSupported";

// 命令と文字列を別ページに置き、実際の配置から ADRP と ADD の即値を作る。
struct Fixture {
  char strings[2048]{};
  alignas(4096) uint32_t code[1280]{};
  Address halInfo{};
  size_t used = 0, bytes = 0;

  Address next() const { return reinterpret_cast<Address>(code + used); }
  void emit(uint32_t op) { code[used++] = op; }
  void addressPair(Address address, uint32_t reg) {
    const auto pages = static_cast<uint32_t>((address >> 12) - (next() >> 12));
    emit(0x90000000 | reg | ((pages & 3) << 29) | (((pages >> 2) & 0x7ffff) << 5));
    emit(0x91000000 | (reg << 5) | reg | ((address & 4095) << 10));
  }
  void reference(const char *name, uint32_t reg = 8) {
    assert(bytes + std::strlen(name) + 1 <= sizeof(strings));
    addressPair(reinterpret_cast<Address>(strings + bytes), reg);
    std::strcpy(strings + bytes, name);
    bytes += std::strlen(name) + 1;
  }
  void source() {
    emit(paciasp);
    reference("Disable APTX HD");
    reference("Disable LHDCV5");
    reference("Disable OPUS");
  }
  Image image() const {
    Image image{};
    image.constants[0] = {reinterpret_cast<Address>(strings), reinterpret_cast<Address>(strings + bytes)};
    const auto info = reinterpret_cast<Address>(&halInfo);
    image.writable[0] = {info, info + sizeof(halInfo)};
    image.executable[0] = {reinterpret_cast<Address>(code), next()};
    return image;
  }
  Targets scan() const { return resolve(image()); }
};

uint32_t call(Address pc, Address target) {
  return 0x94000000 | (((target - pc) >> 2) & 0x3ffffff);
}

uint32_t tail(Address pc, Address target) { return call(pc, target) & 0x7fffffff; }

constexpr uint32_t movSize(uint32_t size) { return 0x52800000 | (size << 5); }

uint32_t condition(Address pc, Address dest, unsigned cond) {
  return 0x54000000 | ((((dest - pc) >> 2) & 0x7ffff) << 5) | cond;
}

void checkSbcOffloadGate() {
  constexpr char name[] = "IsCodecOffloadingEnabled";
  Fixture f;
  f.source();
  f.emit(paciasp);
  f.reference("aidl/a2dp/codec_status_aidl.cc");
  f.reference("IsCodecOffloadingEnabledForDevice");
  const auto core = f.scan();
  assert(!core.hasSbcOffloadGate() && !core.isCodecOffloadingEnabledConflict);
  std::array<Address, 3> entries{};
  for (size_t i = 0; i < entries.size(); ++i) {
    entries[i] = f.next();
    f.emit(paciasp);
    if (i == 1) f.reference("seh_aidl/a2dp/codec_status_aidl.cc");
    if (i == 2) f.reference("hidl/codec_status_hidl.cc");
    f.reference(name);
    f.reference(name, 10);
    const auto found = f.scan();
    assert(found.hasSbcOffloadGate() && found.isCodecOffloadingEnabledCount == i + 1);
    assert(found.isCodecOffloadingEnabled == entries);
    assert(found.foundMask == core.foundMask && found.conflictMask == core.conflictMask);
  }
  const auto expectConflict = [](const Targets &t) {
    assert(!t.hasSbcOffloadGate() && t.isCodecOffloadingEnabledConflict);
    assert(!t.isCodecOffloadingEnabledCount && !t.conflictMask);
    for (auto entry : t.isCodecOffloadingEnabled) assert(!entry);
  };
  for (int i = 0; i < 2; ++i) {
    f.emit(paciasp);
    f.reference(name);
    expectConflict(f.scan());
  }
  // 一つでも既存の入口と重なれば、他の候補も採用しない。
  Fixture overlap;
  overlap.source();
  overlap.reference(name);
  overlap.emit(paciasp);
  overlap.reference(name);
  const auto reserved = overlap.scan();
  assert(reserved.supported);
  expectConflict(reserved);
  Fixture optional;
  optional.emit(paciasp);
  optional.reference("avdt_scb_hdl_setconfig_rej");
  optional.reference(name);
  const auto rejection = optional.scan();
  assert(rejection.avdtSetconfigRej);
  expectConflict(rejection);
}

void checkSbcSetCodecConfig() {
  constexpr char success[] = "min/max bitpool: source caps min/max = 0x{:x}/0x{:x} sink info min/max = 0x{:x}/0x{:x}"
                             "result min/max = 0x{:x}/0x{:x}";
  constexpr char failure[] = "cannot match min/max bitpool: local caps min/max = 0x{:x}/0x{:x} peer info min/max = 0x{:x}/0x{:x}";
  for (const auto *label : {success, failure}) {
    Fixture f;
    f.source();
    const auto core = f.scan();
    const auto start = f.next();
    const uint32_t reg = label == success ? 19 : 24;
    const uint32_t base = label == success ? 0x1a0 : 0x178;
    const auto add = [=](unsigned off) { return 0x91000009 | (reg << 5) | (off << 10); };
    const auto load = [=](unsigned off) { return 0x39400009 | (reg << 5) | (off << 10); };
    f.emit(paciasp);
    const auto first = f.used;
    f.emit(0xaa0003e0 | reg);
    f.emit(add(base + 0x14));
    f.emit(load(base + 0x3c));
    const auto lastArray = f.used;
    f.emit(add(base + 0x28));
    f.emit(add(base));
    f.emit(load(base + 0x28));
    f.emit(load(0x401));
    const auto other = f.used;
    while (f.next() < start + 0x114) f.emit(0xd503201f);
    const auto late = f.used;
    while (f.next() < start + 0x600) f.emit(0xd503201f);
    f.reference(label);
    const auto expect = [&](bool found) {
      const auto t = f.scan();
      assert(t.hasSbcSetCodecConfig() == found);
      assert(t.sbcSetCodecConfig == (found ? start : 0));
      assert(t.sbcOtaCodecConfigOff == (found ? base : 0));
      assert(t.sbcIsSourceOff == (found ? base + 0x3c : 0));
      assert(t.foundMask == core.foundMask && t.conflictMask == core.conflictMask);
    };
    expect(true);
    if (base % 16 == 0) {
      // 同じ番号のベクトルレジスタに読み込んでも基準の汎用レジスタは変化しない。
      const auto vectorLoad = 0x3dc00000u | ((base / 16) << 10) | (reg << 5) | reg;
      f.code[lastArray + 1] = vectorLoad;
      expect(true);
      f.code[lastArray + 1] = vectorLoad | (31u << 5);
      expect(false);
      f.code[lastArray + 1] = vectorLoad ^ (1u << 22);
      expect(false);
      f.code[lastArray + 1] = add(base);
    }
    f.code[first] |= 1u << 16;
    expect(false);
    f.code[first] ^= 1u << 16;
    f.code[first + 1] = add(base + 0x10);
    expect(false);
    f.code[first + 1] = add(base + 0x14);
    f.code[other] = load(base + 0x3d);
    expect(false);
    f.code[other] = load(base + 0x3c);
    expect(true);
    // S26 Ultra の 3 個目の配列参照は先頭 +0x114 の add x9, x19, #0x1c8。
    f.code[lastArray] = 0xd503201f;
    expect(false);
    f.code[late] = add(base + 0x28);
    expect(true);
    // 走査範囲内で記録用配列の容量を超える同種の命令が続く場合も確認する。
    f.code[lastArray] = add(base + 0x28);
    std::fill_n(f.code + other, 65, add(base));
    expect(true);
    std::fill_n(f.code + other, 65, load(base + 0x3c));
    expect(true);
    f.emit(paciasp);
    f.reference(label);
    expect(false);
  }
}

void checkSbcEncoderInit() {
  Fixture f;
  f.source();
  const auto core = f.scan();
  const auto init = f.next();
  f.emit(paciasp);
  f.emit(0x79400408); // x0 + 2 からチャンネルモードを読む。
  const auto rate = f.used;
  f.emit(0x79400009); // x0 から周波数を読む。
  f.emit(0xd65f03c0);
  const auto other = f.next();
  f.emit(paciasp);
  f.emit(0x79400009);
  f.emit(0x79400408);
  f.emit(0xd65f03c0);
  const auto log = f.next();
  f.emit(paciasp);
  f.emit(0xd65f03c0);
  f.emit(paciasp);
  alignas(4) uint8_t control[12]{};
  const auto base = reinterpret_cast<Address>(control);
  f.addressPair(base, 20);
  const auto saved = f.used;
  f.emit(call(f.next(), log));
  const auto pair = f.used;
  f.emit(0x79000289); // 実効 MTU を保存する。
  f.emit(0x79401688); // 同じ基点からピア情報の MTU を読む。
  f.reference("MTU={}, peer_mtu={} min_bitpool={} max_bitpool={}");
  const auto expect = [&](Address address) {
    const auto t = f.scan();
    assert(t.sbcEncoderInit == address && !t.hasSbcSetCodecConfig());
    assert(t.foundMask == core.foundMask && t.conflictMask == core.conflictMask);
  };
  f.emit(0x91004260); // x19 + 16 を第 1 引数にする。
  const auto firstCall = f.used;
  f.emit(call(f.next(), init));
  expect(init);
  auto im = f.image();
  assert(!resolve(im).sbcEncoderMtu);
  im.writable[0] = {base, base + sizeof(control)};
  assert(resolve(im).sbcEncoderMtu == base);
  std::swap(f.code[pair], f.code[pair + 1]);
  assert(resolve(im).sbcEncoderMtu == base);
  f.code[pair] ^= 1u << 5;
  assert(!resolve(im).sbcEncoderMtu);
  f.code[pair] ^= 1u << 5;
  f.code[saved] = 0xaa0003f4; // 保存レジスタが別の値で上書きされた。
  assert(!resolve(im).sbcEncoderMtu);
  f.code[saved] = call(reinterpret_cast<Address>(f.code + saved), log);
  --im.writable[0].end;
  assert(!resolve(im).sbcEncoderMtu);
  f.code[rate] |= 1u << 5;
  expect(0);
  f.code[rate] ^= 1u << 5;
  // S26 Ultra では同じログ関数を連続で呼ぶ。プロローグだけでは初期化関数とみなさない。
  f.emit(call(f.next(), log));
  f.emit(call(f.next(), log));
  expect(init);
  f.emit(0x91127a60); // add x0, x19, #0x49e
  const auto gap = f.used;
  f.emit(0xd1004a74); // sub x20, x19, #0x12
  f.emit(call(f.next(), init));
  expect(init);
  // 2 回目の呼び出しだけでも 2 命令前の ADD から特定できる。
  f.code[firstCall] = 0xd503201f;
  expect(init);
  f.code[gap] = 0xaa1303e0; // x0 を上書きすると ADD は根拠にならない。
  expect(0);
  f.emit(call(f.next(), init));
  expect(init);
  f.code[rate] |= 1u << 5;
  expect(0);
  f.code[rate] ^= 1u << 5;
  expect(init);
  f.emit(call(f.next(), other));
  expect(init);
  f.emit(call(f.next(), other));
  expect(0);
  --f.used;
  f.emit(paciasp);
  f.emit(call(f.next(), other));
  f.emit(call(f.next(), other));
  expect(init);
  f.reference("MTU={}, peer_mtu={} min_bitpool={} max_bitpool={}");
  expect(0);
}

void checkBluetoothProperties() {
  constexpr char voice[] = "bluetooth.hfp.codec_aptx_voice.enabled";
  constexpr char extension[] = "bluetooth.core.le_audio.codec_extension_aidl.enabled";
  constexpr uint32_t nop = 0xd503201f, ret = 0xd65f03c0;
  Fixture f;
  f.source();
  const auto core = f.scan();
  const auto expect = [&](Address sys, Address osi) {
    const auto t = f.scan();
    assert(t.sysPropOptionalBool == sys && t.osiPropGetBool == osi);
    assert(t.foundMask == core.foundMask && t.conflictMask == core.conflictMask);
    assert(t.supported == core.supported && t.gateMask == core.gateMask);
  };
  expect(0, 0);
  const auto sys = f.next();
  const auto prologue = f.used;
  f.emit(paciasp);
  const auto combine = f.used;
  f.emit(0x2a092100); // w8 と 8 ビット左シフトした w9 を w0 にまとめる。
  f.emit(ret);
  const auto osi = f.next();
  f.emit(paciasp);
  f.emit(ret);
  f.emit(paciasp);
  const auto voiceStart = f.used;
  f.reference(voice, 0);
  f.emit(call(f.next(), sys));
  expect(sys, 0);
  f.code[prologue] = nop;
  expect(0, 0);
  f.code[prologue] = paciasp;
  f.code[combine] |= 1; // 出力が w1 の場合は根拠にならない。
  expect(0, 0);
  // 最初の有効な参照を取り除き、以降は引数の設定と呼び出しまでの距離だけを検証する。
  f.used = voiceStart;
  f.code[combine] &= ~1u;
  f.reference(voice, 8);
  f.emit(call(f.next(), sys));
  f.reference(voice, 0);
  f.emit(0xaa1f03e0); // x0 を上書きする。
  f.emit(call(f.next(), sys));
  f.reference(voice, 0);
  for (int i = 0; i < 6; ++i) f.emit(nop);
  f.emit(call(f.next(), sys));
  expect(0, 0);
  f.reference(voice, 8);
  f.code[f.used - 1] &= ~31u; // ページの基準は x8、加算結果は x0。
  for (int i = 0; i < 5; ++i) f.emit(nop);
  f.emit(call(f.next(), sys));
  expect(sys, 0);

  const auto patchCall = [&](size_t index, Address target) {
    f.code[index] = call(reinterpret_cast<Address>(f.code + index), target);
  };
  const auto first = f.used;
  f.reference(extension, 0);
  f.emit(0x2a1f03e1); // 既定値を偽にする。
  const auto call1 = f.used;
  f.emit(call(f.next(), osi));
  expect(sys, 0);
  patchCall(call1, sys);
  expect(0, 0); // 二引数版の参照が一つでも、同じ入口に一引数版を登録しない。
  patchCall(call1, osi);
  f.reference(extension, 0);
  f.emit(0x52800021); // 既定値を真にする。
  const auto call2 = f.used;
  f.emit(call(f.next(), osi));
  expect(sys, osi);
  patchCall(call1, sys);
  expect(sys, 0);
  patchCall(call2, sys);
  expect(0, sys); // 両方のキーが同じ入口を指すときは二引数版だけを登録する。
  for (auto target : {core.supported, f.next() + 16}) {
    patchCall(call1, target);
    patchCall(call2, target);
    expect(sys, 0);
  }
  patchCall(call1, osi);
  patchCall(call2, osi);
  f.code[first + 2] = tail(reinterpret_cast<Address>(f.code + first + 2), osi);
  expect(sys, 0);
  f.code[first + 2] = nop;
  f.strings[f.bytes - 1] = 'x'; // 読み取り範囲に終端がない。
  expect(sys, 0);
  f.strings[f.bytes - 1] = 0;
  f.reference(voice, 0);
  f.emit(call(f.next(), osi));
  expect(0, osi); // 通話側の競合は拡張側に波及させない。
}

void checkRepeatedVoiceCallsWithDefaultArgument() {
  Fixture f;
  f.source();
  const auto osi = f.next();
  f.emit(paciasp);
  f.emit(0x2a0103e0); // 第二引数の既定値を w0 に返す。
  f.emit(0xd65f03c0);
  f.emit(paciasp);
  const auto referenceTwice = [&](const char *key) {
    for (auto defaultValue : {0x2a1f03e1u, 0x52800021u}) {
      f.reference(key, 0);
      f.emit(defaultValue); // w1 に偽または真を設定する。
      f.emit(call(f.next(), osi));
    }
  };
  referenceTwice(aptxVoiceKey);
  const auto voiceOnly = f.scan();
  assert(!voiceOnly.sysPropOptionalBool && !voiceOnly.osiPropGetBool);
  referenceTwice(leCodecExtKey);
  const auto shared = f.scan();
  assert(!shared.sysPropOptionalBool && shared.osiPropGetBool == osi);
}

void checkLeAudioContextOverride() {
  constexpr uint32_t nop = 0xd503201f, ret = 0xd65f03c0;
  constexpr uint32_t readCall = 0x39403809, writeVoip = 0x39003c0a;
  Fixture f;
  f.source();
  f.emit(ret);
  const auto core = f.scan();
  const auto expect = [&](Address address) {
    assert(findLeAudioContextOverride(f.image()) == address);
    const auto t = f.scan();
    assert(t.leAudioContextOverride == address);
    assert(t.foundMask == core.foundMask && t.conflictMask == core.conflictMask);
    assert(t.supported == core.supported);
  };
  const auto emitName = [&](unsigned gap) {
    f.emit(0xd28ec9e8); // x8 に「Ov」を読み込む。
    f.emit(0xf2ae4ca8);
    for (unsigned i = 0; i < gap; ++i) f.emit(nop);
    f.emit(0xf2cd2e48);
    f.emit(0xf2ecac88);
  };
  const auto start = f.next();
  const auto head = f.used;
  f.emit(paciasp);
  f.emit(0xd10083ff);
  f.emit(0xa9017bfd);
  const auto fields = f.used;
  f.emit(readCall);
  f.emit(writeVoip);
  const auto name = f.used;
  emitName(7);
  expect(start); // 最後の MOVK が先頭からちょうど 40 バイト。
  std::swap(f.code[head + 2], f.code[fields]);
  expect(start); // 通話フラグの読み出しがフレームポインタの退避より前にある場合。
  std::swap(f.code[head + 2], f.code[fields]);
  for (auto index : {fields, fields + 1}) {
    const auto saved = f.code[index];
    f.code[index] = nop;
    expect(0);
    f.code[index] = saved | 0x20; // 基準が x0 以外の参照は除外する。
    expect(0);
    f.code[index] = saved;
  }
  f.code[name + 1] ^= 1; // 別のレジスタの MOVK を混ぜない。
  expect(0);
  f.code[name + 1] ^= 1;
  f.code[name + 2] = 0xd2800008; // 途中で x8 を上書きする。
  expect(0);
  f.used = name;
  emitName(8);
  expect(0);
  f.used = name;
  emitName(0);
  // S26 Ultra では PACIASP とスタック確保の間に x18 への戻り先退避が入る。
  f.code[head + 1] = 0xf800865e;
  f.code[head + 2] = 0xd10103ff;
  expect(start);
  f.code[head] = 0xd503245f;
  f.code[head + 2] = 0xa9bf7bfd;
  expect(start);
  f.code[head] = nop;
  expect(start + 4);
  f.code[head + 1] = 0xd10083ff;
  f.code[head + 2] = 0xa9017bfd;
  expect(start + 4);
  f.code[head + 1] = nop;
  f.code[head + 2] = 0xa9bf7bfd;
  expect(start + 8);
  // One UI 8.5 の通話判定は退避命令より前にある。隣の関数のフィールドは使わない。
  f.used = head;
  f.emit(0xd503245f);
  f.emit(readCall);
  f.emit(writeVoip);
  f.emit(0xf800865e);
  f.emit(paciasp);
  f.emit(0xd100c3ff);
  emitName(0);
  expect(start);
  f.code[head] = nop;
  expect(start);
  f.code[head] = 0xd4200020;
  expect(start + 4);
  f.code[head + 2] = ret;
  expect(0);
  f.code[head + 2] = writeVoip;
  f.emit(ret);
  f.emit(paciasp);
  f.emit(readCall);
  f.emit(writeVoip);
  emitName(0);
  expect(0); // 二つの関数が一致した場合はどちらにも登録しない。
}

void checkLeAudioEncodingMetadata() {
  constexpr char name[] = "SetEncodingSessionMetadata";
  constexpr uint32_t nop = 0xd503201f, ret = 0xd65f03c0;
  Fixture f;
  f.source();
  f.emit(ret);
  const auto core = f.scan();
  const auto expect = [&](Address address) {
    assert(findLeAudioEncodingMetadata(f.image()) == address);
    const auto t = f.scan();
    assert(t.leAudioEncodingMetadata == address && !t.leAudioContextOverride);
    assert(t.foundMask == core.foundMask && t.conflictMask == core.conflictMask);
    assert(t.supported == core.supported);
  };
  const auto emitFunction = [&] {
    f.emit(paciasp);
    f.emit(0xf800865e); // x18 に戻り先を退避する。
    f.emit(0xd10103ff);
    f.emit(0xb900081f); // 両方向を一括で初期化する。
    f.emit(0x39403a68); // x19 の通話フラグを読む。
    f.reference(name);
    f.emit(0x79001669); // 再生用の半語を書き込む。
    f.emit(0x39003e7f); // 仮想通話フラグを消す。
  };
  const auto start = f.next();
  const auto head = f.used;
  emitFunction();
  expect(start);
  for (auto index : {head + 3, head + 4, head + 5, head + 6, head + 7, head + 8}) {
    const auto saved = f.code[index];
    f.code[index] = nop;
    expect(0);
    f.code[index] = saved;
  }
  f.code[head + 3] = 0xb9000808; // 任意の値の一括書き込みは初期化とみなさない。
  expect(0);
  f.code[head + 3] = 0x79001268; // x19 を基準にした半語の書き込みにも対応する。
  expect(start);
  f.reference(name, 10);
  expect(start); // 同じ関数からの複数参照は重複扱いしない。
  f.code[head + 8] = nop;
  const auto tail = f.used;
  f.emit(paciasp);
  f.emit(0x39003e7f);
  expect(0); // 隣の関数の書き込みを混ぜない。
  f.code[tail] = ret;
  expect(0); // 次の関数にプロローグがなくても戻り命令で打ち切る。
  f.used = tail;
  while (f.used - head < 0x600 / 4 - 1) f.emit(nop);
  f.emit(0x39003e7f);
  expect(start);
  f.code[f.used - 1] = nop;
  f.emit(0x39003e7f);
  expect(0); // 先頭から 0x600 バイト以降は対象外。
  f.code[head + 8] = 0x39003e7f;
  f.emit(ret);
  emitFunction();
  expect(0);
}

void checkLeAudioPreferredMatch() {
  constexpr char name[] = "IsAseConfigMatchedWithPreferredRequirements";
  constexpr uint32_t nop = 0xd503201f;
  Fixture f;
  f.source();
  const auto core = f.scan();
  const auto start = f.next();
  f.emit(paciasp);
  f.emit(0xd53bd048); // スタック保護用のスレッドポインタを取得する。
  const auto load = f.used;
  f.emit(0xa9402408); // x0 から x8、x9 に読み込む。
  f.emit(0xa9402c2a); // x1 から x10、x11 に読み込む。
  f.emit(0xcb080129);
  f.emit(0xcb0a016a);
  // 実機の二つの逆数を交互に組み立て、乗算のオペランドの順序も入れ替える。
  const auto constants = f.used;
  for (unsigned part = 0; part < 4; ++part) {
    const auto move = (part ? 0xf2800000u : 0xd2800000u) | (part << 21);
    f.emit(move | (((0xd37a6f4de9bd37a7ULL >> (16 * part)) & 0xffff) << 5) | 12);
    f.emit(move | (((0x8f9c18f9c18f9c19ULL >> (16 * part)) & 0xffff) << 5) | 13);
  }
  const auto shift = f.used;
  f.emit(0x9345fd29);
  f.emit(0x9344fd4a);
  f.emit(0x9b0c7d29);
  f.emit(0x9b0a7daa);
  const auto increment = f.used;
  f.emit(0x9100037b | (0x2e0 << 10));
  f.emit(0x9100039c | (0x290 << 10));
  f.reference(name);
  const auto expectMissing = [&] {
    const auto t = f.scan();
    assert(!t.leAudioPreferredMatch && !t.leAudioAseStride && !t.leAudioReqStride);
    assert(t.foundMask == core.foundMask && t.conflictMask == core.conflictMask && t.supported == core.supported);
  };
  expectMissing();
  f.reference("Ase cfg: Octets per frame={}");
  const auto t = f.scan();
  assert(t.hasLeAudioPreferredMatch() && t.leAudioPreferredMatch == start);
  assert(t.leAudioAseStride == 0x2e0 && t.leAudioReqStride == 0x290);
  assert(t.foundMask == core.foundMask && t.conflictMask == core.conflictMask);
  for (auto index : {load, load + 1, load + 2, load + 3, constants, constants + 7,
                     shift, shift + 1, shift + 2, shift + 3, increment, increment + 1}) {
    const auto saved = f.code[index];
    f.code[index] = nop;
    expectMissing();
    f.code[index] = saved;
  }
  f.code[constants] ^= 1u << 5; // 偶数に変更する。
  expectMissing();
  f.code[constants] ^= 1u << 5;
  f.code[load + 1] ^= 1u << 5; // 両方を x0 から読み込む。
  expectMissing();
  f.code[load + 1] ^= 1u << 5;

  // 乗算のない場合も、両端のサイズとシフト付きの加算を照合する。
  f.code[shift] = 0x9347fd29;
  f.code[shift + 1] = 0x934cfd4a;
  f.code[shift + 2] = f.code[shift + 3] = nop;
  f.code[increment] = 0x9100037b | (0x80 << 10);
  f.code[increment + 1] = 0x9140039c | (1 << 10);
  const auto powers = f.scan();
  assert(powers.hasLeAudioPreferredMatch() && powers.leAudioAseStride == 0x80 && powers.leAudioReqStride == 0x1000);
  const auto savedSize = f.used;
  f.emit(0xa9402408);
  f.emit(0xcb080129);
  f.emit(0x9348fd29);
  f.emit(0x9100037b | (0x100 << 10));
  expectMissing(); // x0 のサイズが一意に決まらない。
  f.used = savedSize;
  f.emit(paciasp);
  f.reference("Channel count not supported");
  assert(f.scan().hasLeAudioPreferredMatch());
  f.reference(name);
  expectMissing(); // 同じ診断文と関数名の組が別の関数にもある。
}

void checkS26UltraPreferredMatch() {
  constexpr uint32_t nop = 0xd503201f;
  Fixture f;
  const auto start = f.next();
  const auto padTo = [&](size_t offset) {
    while (f.next() < start + offset) f.emit(nop);
  };
  // S26 Ultra の 0x56ef40 を基準に、空配列と要素数不一致の分岐先をそろえる。
  const auto earlyReturn = start + 0x35c;
  f.emit(paciasp);
  padTo(0x34);
  f.emit(0xa9402408); // x0 から x8、x9 に読み込む。
  f.emit(0x381bc3a2); // w2 をスタックに退避する。
  f.emit(0xeb09011f);
  const auto emptyCheck = f.used;
  f.emit(condition(f.next(), earlyReturn, 0));
  f.emit(0xa9402c2a); // x1 から x10、x11 に読み込む。
  f.emit(0xaa0103f3);
  f.emit(0xeb0b015f);
  f.emit(condition(f.next(), earlyReturn, 0));
  // x23 と x24 の逆数を組み立てる途中で、各配列の差分を求めてシフトする。
  f.emit(0xd286f4f7);
  f.emit(0xd2938338);
  f.emit(0xcb080129); // x9 から x8 を引く。
  f.emit(0xf2bd37b7);
  f.emit(0xcb0a016a); // x11 から x10 を引く。
  f.emit(0xf2b831f8);
  f.emit(0x9345fd29); // x9 を 5 ビット算術右シフトする。
  f.emit(0xf2cde9b7);
  f.emit(0x9344fd4a); // x10 を 4 ビット算術右シフトする。
  f.emit(0xf2c31f38);
  f.emit(0xf2fa6f57);
  f.emit(0xf2f1f398);
  f.emit(0x9b177d29); // x9 に x23 を掛ける。
  f.emit(0x9b187d4a); // x10 に x24 を掛ける。
  f.emit(0xeb0a013f);
  f.emit(condition(f.next(), earlyReturn, 1));

  // 呼び出し後に再利用された x0 は元の引数として扱わない。
  f.emit(call(f.next(), start + 0x410));
  f.emit(0xa9402408);
  f.emit(0xcb080129);
  f.emit(0x9348fd29);
  f.emit(0x9100037b | (0x100 << 10));
  // 関数後半にループ末尾の加算がある場合も照合する。
  padTo(0x300);
  f.emit(0x9100037b | (0x2e0 << 10));
  const auto reqIncrement = f.used;
  constexpr uint32_t addReq = 0x9100039c | (0x290 << 10);
  f.emit(addReq);
  padTo(0x35c);
  f.reference("Channel count not supported");
  f.reference("IsAseConfigMatchedWithPreferredRequirements");
  padTo(0x400);
  f.reference("Ase cfg: Octets per frame={}");
  padTo(0x410);
  f.emit(paciasp);
  f.emit(addReq);
  f.emit(0xd65f03c0);

  const auto expectMatch = [&] {
    const auto t = f.scan();
    assert(t.hasLeAudioPreferredMatch() && t.leAudioPreferredMatch == start);
    assert(t.leAudioAseStride == 0x2e0 && t.leAudioReqStride == 0x290);
  };
  const auto expectMissing = [&] {
    const auto t = f.scan();
    assert(!t.leAudioPreferredMatch && !t.leAudioAseStride && !t.leAudioReqStride);
  };
  expectMatch();
  f.code[reqIncrement] = nop;
  expectMissing(); // 隣の関数にある同じ加算は使わない。
  f.code[reqIncrement] = addReq;
  // x9 を検査する条件分岐でも、読み込んだ値はそのまま使える。
  for (auto op : {0xb40018e9u, 0x350018e9u, 0x360018e9u, 0x370018e9u}) {
    f.code[emptyCheck] = op;
    expectMatch();
  }
  // 無条件分岐、復帰、呼び出し、実際の上書きでは探索を止める。
  for (auto op : {0x14000002u, 0xd61f0100u, 0xd65f03c0u, 0x94000002u, 0xd63f0100u,
                  0xaa0103e9u, 0xaa0003e1u}) {
    f.code[emptyCheck] = op;
    expectMissing();
  }
}

// 送信側は第 2 引数を保存してハンドルを照合する。受信側は同じ診断文を使うが照合しない。
size_t emitSepAdjust(Fixture &f, unsigned stock, bool sink = false) {
  f.emit(paciasp);
  f.emit(0xaa0003f3); // SCB を x19 に保存する。
  if (!sink) f.emit(0x12001c37); // 第 2 引数の下位 8 ビットを w23 に保存する。
  f.emit(0xaa1f03f8);
  f.emit(0x91004a75); // x21 は先頭要素のコーデック情報を指す。
  f.reference("avdt_handle: {} codec: {}", 22);
  f.emit(tail(f.next(), f.next() + 20));
  const auto loop = f.next();
  f.emit(0x91000718);
  f.emit(0x910082b5);
  const auto cmp = f.used;
  f.emit(0xf100031f | (stock << 10));
  f.emit(0);
  f.reference(sink ? "bta_av_sink_adjust_seps_idx" : "bta_av_adjust_seps_idx");
  f.emit(0x385fe2a8);
  f.emit(0x34000008 | ((((loop - f.next()) >> 2) & 0x7ffff) << 5));
  if (!sink) {
    f.emit(0x6b17011f);
    f.emit(condition(f.next(), loop, 1));
  }
  f.emit(sink ? 0x91080a61 : 0x910fea61);
  f.emit(0xaa1503e0);
  f.emit(call(f.next(), loop + 4));
  f.emit(0x36000000 | ((((loop - f.next()) >> 2) & 0x3fff) << 5));
  f.emit(0x39128a78);
  f.emit(0x385fe2a8);
  f.emit(0x39127268);
  f.code[cmp + 1] = condition(loop + 12, f.next(), 0);
  f.emit(0xd65f03c0);
  return cmp;
}

enum class InlinePath { Direct, Split, ClearSaved, Aligned, SavedMove };

void checkInlineTree(InlinePath path, unsigned logOffset = 4) {
  const bool split = path == InlinePath::Split;
  const bool savedMove = path == InlinePath::SavedMove;
  const bool clearSaved = path == InlinePath::ClearSaved || savedMove;
  const bool aligned = path == InlinePath::Aligned;
  Fixture f;
  emitSepAdjust(f, 13);
  const auto alloc = f.next();
  f.emit(paciasp);
  f.emit(0xd65f03c0);
  const auto ctor = f.next();
  f.emit(0xd503245f);
  f.emit(0xf800865e);
  f.emit(paciasp);
  f.emit(0xd65f03c0);
  const auto ldac = f.next();
  f.emit(paciasp);
  f.reference("LDAC SINK");
  f.emit(0xd65f03c0);
  const auto opus = f.next();
  f.emit(paciasp);
  const auto opusName = f.bytes;
  f.reference("Opus SINK");
  f.emit(0xd65f03c0);
  const auto create = f.next();
  f.emit(0xd503245f);
  f.emit(0xf800865e);
  f.emit(paciasp);
  const auto tree = f.used;
  // Android 15 は 14 が LDAC、15 が Opus。最後の番号だけ不一致なら飛ばす。
  const unsigned last = split ? 4 : 3;
  for (unsigned i = 0; i <= last; ++i) {
    const auto index = i == 0 ? 3 : 11 + i;
    f.emit(0x710002bf | (index << 10));
    f.emit(0);
  }
  for (unsigned n = 0; n <= last; ++n) {
    const auto i = n ? n - 1 : last;
    auto pos = tree + 2 * i + 1;
    f.code[pos] = condition(reinterpret_cast<Address>(f.code + pos), f.next() + (i == last ? 24 : 0), i == last);
    f.emit(movSize(0x1b8));
    f.emit(call(f.next(), alloc));
    f.emit(0x2a1303e1);
    f.emit(0xaa0003f4);
    f.emit(call(f.next(), i == last ? opus : i == 3 ? ldac : ctor));
    f.emit(0x14000001);
  }
  f.emit(0xf9402108);
  f.emit(0xd63f0100);
  f.emit(0xd65f03c0);
  f.emit(0xd503245f);
  f.emit(0xf800865e);
  f.emit(paciasp);
  auto skip = f.next();
  f.emit(0x52806968);
  f.emit(0xd503201f);
  const auto loop = f.next();
  const auto loopAt = f.used;
  const auto cmpAt = loopAt + (savedMove ? 2 : 3);
  const auto cmp = reinterpret_cast<Address>(f.code + cmpAt);
  if (clearSaved || aligned) {
    f.emit(0x110006f7); // add w23, w23, #1
    if (savedMove) f.emit(0xaa1a03fb); // mov x27, x26
    else f.addressPair(alloc, 20);
    f.emit(0x710022ff); // cmp w23, #8
    f.emit(0); // ループの出口は後で設定する。
  }
  f.reference("OPUS codec disabled, updated priority to {}");
  const auto ref = f.next() - 4;
  while (f.next() < ref + logOffset) f.emit(0xd503201f);
  const auto logAt = f.used;
  f.emit(call(f.next(), alloc));
  f.emit(0xb9404fe0);
  if (clearSaved) f.emit(0x2a1f03fa); // mov w26, wzr
  if (split || clearSaved) {
    f.emit(0x14000002);
    f.emit(0x2a1703e0);
  }
  f.emit(0x7100141f);
  const auto lc3 = f.next();
  f.emit(condition(f.next(), skip, 0));
  f.emit(0x71000c1f);
  const auto hd = f.next();
  const auto hdAt = f.used;
  const auto callSite = hd + (aligned ? 16 : 12);
  f.emit(condition(hd, callSite, 1));
  f.emit(0x52806888);
  f.emit(tail(f.next(), skip + 4));
  if (aligned) f.emit(0xd503201f);
  const auto argsAt = f.used;
  f.emit(0xb9404be1);
  f.emit(call(f.next(), create));
  if (clearSaved || aligned) {
    f.emit(0xb4000000 | ((((loop - f.next()) >> 2) & 0x7ffff) << 5)); // cbz x0, loop
    f.emit(tail(f.next(), loop));
    f.code[cmpAt + 1] = condition(cmp + 4, f.next(), 0);
    f.emit(0xd65f03c0);
  }
  auto t = f.scan();
  if (logOffset > 0x60) {
    assert(!t.inlineGates() && !t.create);
    return;
  }
  assert(!t.conflictMask && t.create == create && t.inlineGates() && !t.supported);
  assert(t.gateMask == 9 && !t.hasLhdcv5Gate && t.hasLc3Gate && t.hasAptxHdGate);
  assert(t.inlineAptxHdPatch == hd && t.inlineAptxHdReplacement == tail(hd, callSite));
  assert(t.inlineLc3Patch == lc3 && t.inlineLc3Replacement == 0xd503201f);
  assert(t.sinkSbcIndex == 12 && t.sinkAacIndex == 13 && t.sinkOpusIndex == (split ? 15 : 14));
  assert(t.initSlot == 8 && t.aacSinkSize == 0x1b8 && t.aacSinkCtor == ctor && t.aacSinkAlloc == alloc);
  if (split) {
    f.strings[opusName] = '_';
    assert(f.scan().sinkOpusIndex == -1);
    f.strings[opusName] = 'O';
  }
  auto ad = resolveAptxAdaptive(f.image(), t);
  assert(ad.aptxHdCtor == ctor && ad.aptxCodecSize == 0x1b8 && !ad.complete());
  const auto reject = [&](size_t at, uint32_t op) {
    const auto saved = f.code[at];
    f.code[at] = op;
    const auto bad = f.scan();
    assert(!bad.inlineGates() && !bad.create && !bad.gateMask && !bad.hasSourceLoopPatch());
    f.code[at] = saved;
  };
  if (clearSaved) {
    for (auto reg : {19u, 28u}) {
      f.code[logAt + 2] = 0x2a1f03e0 | reg;
      assert(f.scan().inlineGates());
    }
    f.code[logAt + 2] = 0x2a1f03fa;
    for (auto op : {0x2a1f03f2u, 0x2a1f03fdu, 0x2a1803fau, 0xaa1f03fau, 0xd503201fu})
      reject(logAt + 2, op);
    reject(logAt + 3, 0x14000003);
    reject(logAt + 4, 0x2a1703e1);
  }
  if (aligned) {
    reject(logAt - 2, call(ref + logOffset - 8, alloc)); // 先にある BL を越えない。
    reject(logAt - 1, paciasp);
    reject(hdAt + 3, 0xd503203f); // NOP 以外のヒント命令
    reject(hdAt, condition(hd, callSite - 4, 1)); // NOP への分岐
    reject(argsAt, 0xd503201f);
    reject(argsAt, 0xb9404be2);
    reject(argsAt + 1, tail(callSite + 4, create));
    reject(argsAt + 1, call(callSite + 4, alloc));
  }
  if (clearSaved || aligned) {
    assert(t.hasSourceLoopPatch() && t.inlineSourceLoopPatch == cmp);
    assert(t.inlineSourceLoopOriginal == 0x710022ff && t.inlineSourceLoopReplacement == 0x710032ff);
    // MOV の直後や末尾の BL の手前で実行領域が終わる場合も、範囲外を読まない。
    for (auto length = logAt + 4; length <= argsAt + 1; ++length) {
      auto im = f.image();
      im.executable[0].end = reinterpret_cast<Address>(f.code + length);
      assert(!resolve(im).inlineGates());
    }
    // 補助ループだけが壊れた場合、コアの解決結果は維持する。
    const auto rejectLoop = [&](size_t at, uint32_t op) {
      const auto original = f.code[at];
      f.code[at] = op;
      const auto bad = f.scan();
      assert(bad.inlineGates() && bad.create == create && !bad.hasSourceLoopPatch());
      f.code[at] = original;
    };
    for (auto at = loopAt; at <= cmpAt + 1; ++at)
      rejectLoop(at, f.code[at] ^ 1);
    for (auto at : {argsAt + 2, argsAt + 3}) rejectLoop(at, f.code[at] ^ 1);
    if (savedMove) {
      // W レジスタ、シフト付き ORR、保存範囲外、自己代入、カウンタの上書きを拒否する。
      for (auto op : {0x2a1a03fbu, 0xaa1a07fbu, 0xaa1203fbu, 0xaa1d03fbu, 0xaa1a03f2u,
                      0xaa1a03fdu, 0xaa1b03fbu, 0xaa1a03f7u, 0xd503201fu})
        rejectLoop(loopAt + 1, op);
      rejectLoop(cmpAt, 0x710022df); // cmp w22, #8
      rejectLoop(cmpAt, 0x710026ff); // cmp w23, #9
      rejectLoop(cmpAt + 1, condition(cmp + 4, callSite + 12, 0));
      for (auto op : {0xaa1303fcu, 0xaa1c03f3u}) {
        f.code[loopAt + 1] = op;
        assert(f.scan().inlineSourceLoopPatch == cmp);
      }
      f.code[loopAt + 1] = 0xaa1a03fb;
    }
    const auto end = f.used;
    f.emit(0x11000673);
    f.emit(0x7100267f);
    f.emit(0x54ffffa1);
    assert(!f.scan().hasSourceLoopPatch());
    f.used = end;
  }
  f.code[tree] ^= 32;
  assert(f.scan().conflictMask & CtorBit);
  f.code[tree] ^= 32;
  f.code[hdAt] ^= 32;
  assert(!f.scan().inlineGates());
  f.code[hdAt] ^= 32;
  f.reference("OPUS codec disabled, updated priority to {}");
  assert(!f.scan().inlineGates() && (f.scan().conflictMask & CreateBit));
}

void checkInlineLegacy() {
  Fixture f;
  const auto log = f.next();
  f.emit(paciasp);
  f.emit(0xd65f03c0);
  const auto create = f.next();
  f.emit(0xd503245f);
  f.emit(0xf800865e);
  f.emit(paciasp);
  f.emit(0xd65f03c0);
  f.emit(0xd503245f);
  f.emit(0xf800865e);
  f.emit(paciasp);
  auto p = f.next();
  f.emit(0x71000f1f);
  f.emit(condition(f.next(), p + 52, 0));
  f.emit(0x7100171f);
  f.emit(condition(f.next(), p + 40, 0));
  f.emit(0x71001b1f);
  f.emit(condition(f.next(), p + 28, 1));
  f.emit(0xd503201f);
  f.emit(0x2a1803e0);
  f.emit(0x2a1c03e1);
  f.emit(call(f.next(), create));
  f.emit(0xd503201f);
  const auto extra = f.used;
  f.emit(0x71000f1f);
  f.emit(condition(f.next(), p + 8, 1));
  f.emit(0x52800289);
  f.reference("%s:%d %s: %s: OPUS codec disabled, updated priority to %d");
  f.emit(call(f.next(), log));
  f.emit(0x528000c0);
  f.emit(0x12800001);
  f.emit(call(f.next(), create));
  auto t = f.scan();
  assert(t.inlineGates() && t.create == create && t.gateMask == 9);
  assert(t.inlineAptxHdPatch == p + 52 && t.inlineAptxHdReplacement == tail(p + 52, p + 28));
  assert(t.inlineLc3Patch == p + 12 && t.inlineLc3Replacement == 0xd503201f);
  f.code[extra] = f.code[extra + 1] = 0xd503201f;
  t = f.scan();
  assert(t.inlineAptxHdPatch == p + 4 && t.inlineAptxHdReplacement == 0xd503201f);
  --f.bytes;
  assert(!f.scan().inlineGates());
  ++f.bytes;
  f.code[f.used - 1] = call(f.next() - 4, log);
  assert(!f.scan().inlineGates());
}

void checkAidl16() {
  Fixture f;
  auto start = f.next();
  f.emit(0xd503245f);
  f.emit(0xf800865e);
  f.emit(paciasp);
  f.reference("BTAudioCodecStatusAIDL");
  f.reference("Unknown AAC channel_mode={}");
  auto scan = [&] { return resolveAptxAdaptive(f.image(), {}).a2dpCodecToHalConfig; };
  assert(!scan());
  for (auto op : {0xb9405820u, 0xb9005820u, 0xb9402008u}) {
    f.emit(op);
    assert(scan() == start);
    --f.used;
  }
  // 同じ入口を二引数の HAL 変換と一引数のオフロード判定の両方に使わない。
  f.emit(0xb9402008);
  f.reference("IsCodecOffloadingEnabled");
  const auto merged = f.scan();
  assert(!merged.hasSbcOffloadGate() && merged.offloadCheckInHalConfig);
  assert(!merged.isCodecOffloadingEnabled[0] && !merged.isCodecOffloadingEnabledCount && !merged.conflictMask);
  const auto ad = resolveAptxAdaptive(f.image(), merged);
  assert(ad.a2dpCodecToHalConfig == start && ad.hasHalConfig() && !ad.aptxAdConflictMask);
  const auto reserved = resolveAptxAdaptive(f.image(), {.isCodecOffloadingEnabled = {start}});
  assert(!reserved.hasHalConfig() && reserved.aptxAdConflictMask == AptxAdaptiveTargets::halConfigBit);
  Fixture separate;
  separate.emit(paciasp);
  separate.reference("IsCodecOffloadingEnabled");
  separate.emit(paciasp);
  separate.reference("Unknown AAC channel_mode={}");
  assert(separate.scan().hasSbcOffloadGate());
  separate.reference("IsCodecOffloadingEnabled");
  assert(!separate.scan().hasSbcOffloadGate());
  assert(separate.scan().isCodecOffloadingEnabledCount == 1);
  Fixture reversed;
  reversed.emit(paciasp);
  reversed.reference("IsCodecOffloadingEnabled");
  reversed.reference("Unknown AAC channel_mode={}");
  const auto inlineFirst = reversed.scan();
  assert(inlineFirst.offloadCheckInHalConfig && !inlineFirst.isCodecOffloadingEnabledCount);
}

void checkPlaybackDiagnostics() {
  Fixture f;
  auto function = [&](std::initializer_list<const char *> labels) {
    const auto address = f.next();
    f.emit(paciasp);
    for (const auto label : labels) f.reference(label);
    f.emit(0xd65f03c0);
    return address;
  };
  const auto response = function({"VS_HCI_START_A2DP_MEDIA successful", "Offload failed for subopcode= {}"});
  const auto started = function({"## ON A2DP STARTED ## peer {} p_av_start:{}"});
  const auto rejected = function({"bta_av_start_rejected"});
  const auto avdt = function({"AVDT_StartReq"});
  function({"AVDT_StartReq failed for peer {} result:{}"});
  const auto pending = "unable to start stream: already pending";
  const auto busy = "unable to start stream: busy with pending command {}";
  function({pending, busy});
  const auto request = function({pending, busy, "bluetooth-a2dp-aidl"});
  const auto update = function({"provider_->UpdateAudioConfig SessionType={}", "transport_->UpdateAudioConfig SessionType={}"});
  --f.used;
  f.emit(0xaa0103f5);
  f.emit(0xf95e3808);
  f.emit(0x39400108);
  const auto configLoad = f.used;
  f.emit(0xb9407ab9);
  f.emit(0xd65f03c0);
  const auto session = function({"default_audio_config={}", ": Unsupported CodecSpecific="});
  --f.used;
  f.emit(0xaa0003f3);
  f.emit(0x52878e19);
  f.emit(0xd503201f);
  const auto transportLoad = f.used;
  f.emit(0xf8796a68);
  f.emit(0x39400109);
  f.emit(0xb9408116);
  f.emit(0xd65f03c0);
  function({"default_audio_config={}"});
  function({": Unsupported CodecSpecific="});
  for (bool delayed : {false, true}) {
    const auto t = resolveAptxAdaptive(f.image(), {}, delayed);
    assert(t.btaAvOffloadRsp == response && t.btifA2dpOnStarted == started);
    assert(t.btaAvStartRejected == rejected && t.avdtStartReq == avdt);
    assert(t.a2dpTransportStartRequest == request && t.halClientUpdateAudioConfig == update);
    assert(t.halClientStartSession == session && !t.aptxAdConflictMask && !t.aptxAdFoundMask);
    assert(t.halTransportOff == 0x3c70 && t.halAudioTagOff == 0x78 && t.halTransportAudioTagOff == 0x80);
  }
  for (auto index : {configLoad - 1, configLoad, transportLoad - 2, transportLoad, transportLoad + 2}) {
    f.code[index] ^= 1u << 10;
    const auto t = resolveAptxAdaptive(f.image(), {});
    assert(!t.halTransportOff && !t.halAudioTagOff && !t.halTransportAudioTagOff);
    f.code[index] ^= 1u << 10;
  }
  assert(resolveAptxAdaptive(f.image(), {}).hasLdacLayout());
  f.code[configLoad] -= 2u << 10;
  f.code[transportLoad + 2] -= 2u << 10;
  const Targets legacy{.create = 1, .inlineAptxHdPatch = 2, .inlineLc3Patch = 3,
                       .inlineAptxHdReplacement = 4, .inlineLc3Replacement = 5};
  for (const auto &core : {Targets{}, legacy}) {
    const auto ldac = resolveAptxAdaptive(f.image(), core, true);
    assert(ldac.hasLdacLayout() && ldac.halClientStartSession == session && !ldac.aptxAdFoundMask);
  }
  f.code[configLoad] += 2u << 10;
  f.code[transportLoad + 2] += 2u << 10;
  // 即値を入れたレジスタが上書きされた場合は追跡を打ち切る。
  f.code[transportLoad - 1] = movSize(8) | 25;
  assert(!resolveAptxAdaptive(f.image(), {}).halTransportOff);
  f.code[transportLoad] = 0xf95e3a68;
  f.code[configLoad] = 0xb9407839;
  f.code[configLoad - 3] = 0xd503201f;
  assert(resolveAptxAdaptive(f.image(), {}).halTransportAudioTagOff == 0x80);
  function({"## ON A2DP STARTED ## peer {} p_av_start:{}"});
  const auto ambiguous = resolveAptxAdaptive(f.image(), {.avdtSetconfigRej = response}, true);
  assert(!ambiguous.btifA2dpOnStarted && !ambiguous.btaAvOffloadRsp && !ambiguous.aptxAdConflictMask);
  assert(ambiguous.halClientStartSession == session);
  const auto reserved = resolveAptxAdaptive(f.image(), {.btaAvCoDisableCurrentCodec = response}, true);
  assert(!reserved.btaAvOffloadRsp && reserved.halClientStartSession == session && !reserved.aptxAdConflictMask);
  const auto blocked = resolveAptxAdaptive(f.image(), {.create = rejected, .avdtSetconfigRsp = avdt});
  assert(!blocked.avdtStartReq && !blocked.btaAvStartRejected);
  const auto overlap = resolveAptxAdaptive(f.image(), {.sbcSetCodecConfig = rejected, .leAudioContextOverride = avdt});
  assert(!overlap.avdtStartReq && !overlap.btaAvStartRejected && !overlap.aptxAdConflictMask);
  function({"bta_av_start_rejected", "AVDT_StartReq"});
  const auto conflict = resolveAptxAdaptive(f.image(), {});
  assert(!conflict.avdtStartReq && !conflict.btaAvStartRejected && !conflict.aptxAdConflictMask);
}

void checkOneUi8PlaybackDiagnostics() {
  Fixture f;
  auto function = [&](std::initializer_list<const char *> labels) {
    const auto address = f.next();
    f.emit(paciasp);
    for (const auto label : labels) f.reference(label);
    f.emit(0xd65f03c0);
    return address;
  };
  auto request = [&](const char *tag) {
    return function({tag, "StartRequest", "unable to start stream: already pending",
                     "unable to start stream: busy with pending command {}"});
  };
  const auto file = "packages/modules/Bluetooth/system/audio_hal_interface/aidl/a2dp/client_interface_aidl.cc";
  // 受信側の初期化や他のトランスポートが同じログを出しても、送信側を一意に選ぶ。
  request("BTAudioA2dpSehAIDL");
  request("BTAudioA2dpHIDL");
  function({"init", "default_audio_config {}", "a2dp_decoding"});
  function({"BTAudioClientSehAIDL", "StartSession", "session started already"});
  function({"BTAudioClientAIDL", "UpdateAudioConfig", "BluetoothAudioHal session has not started"});
  const auto wrong = resolveAptxAdaptive(f.image(), {});
  assert(!wrong.a2dpTransportStartRequest && !wrong.halClientUpdateAudioConfig && !wrong.halClientStartSession);
  const auto transport = request("BTAudioA2dpAIDL");
  const auto response = function({"offload_vendor_callback", "VS_HCI_STOP_A2DP_MEDIA successful",
                                  "Offload failed for subopcode= {}"});
  const auto update = function({file, "BTAudioClientAIDL", "UpdateAudioConfig", "BluetoothAudioHal session has not started"});
  const auto session = function({file, "BTAudioClientAIDL", "StartSession", "session started already"});
  const auto found = resolveAptxAdaptive(f.image(), {});
  assert(found.a2dpTransportStartRequest == transport && found.btaAvOffloadRsp == response);
  assert(found.halClientUpdateAudioConfig == update && found.halClientStartSession == session);
  assert(!found.halTransportOff && !found.halAudioTagOff && !found.aptxAdConflictMask && !found.aptxAdFoundMask);
  // 同じ引数やタグの候補が複数あれば、必須マスクに影響を与えず診断だけを見送る。
  request("BTAudioA2dpAIDL");
  const auto conflict = resolveAptxAdaptive(f.image(), {});
  assert(!conflict.a2dpTransportStartRequest && !conflict.aptxAdConflictMask);
  assert(conflict.halClientUpdateAudioConfig == update && conflict.halClientStartSession == session);
}

void checkHalFamilies() {
  constexpr auto aosp = "packages/modules/Bluetooth/system/audio_hal_interface/aidl/a2dp/client_interface_aidl.cc";
  constexpr auto common = "packages/modules/Bluetooth/system/audio_hal_interface/aidl/client_interface_aidl.cc";
  constexpr auto seh = "packages/modules/Bluetooth/system/audio_hal_interface/seh_aidl/a2dp/client_interface_aidl.cc";
  constexpr auto commonSeh = "packages/modules/Bluetooth/system/audio_hal_interface/seh_aidl/client_interface_aidl.cc";
  for (const bool legacy : {false, true}) {
    Fixture f;
    const auto scan = [&] { return resolveAptxAdaptive(f.image(), {}); };
    auto client = [&](const char *file, const char *tag, bool session) {
      const auto start = f.next();
      f.emit(paciasp);
      f.reference(file);
      f.reference(tag);
      f.reference(session ? "StartSession" : "UpdateAudioConfig");
      f.reference(session ? "session started already" : "BluetoothAudioHal session has not started");
      return start;
    };
    auto request = [&](const char *file, const char *tag) {
      const auto start = f.next();
      f.emit(paciasp);
      f.reference(file);
      f.reference(tag);
      f.reference("StartRequest");
      f.reference(legacy ? "A2DP_CTRL_CMD_START in progress" : "unable to start stream: already pending");
      f.reference(legacy ? "busy in pending_cmd={}" : "unable to start stream: busy with pending command {}");
      return start;
    };
    request("aidl", "BTAudioA2dpAIDL");
    const auto plainUpdate = client(legacy ? common : aosp, "BTAudioClientAIDL", false);
    f.emit(0xf9403808);
    f.emit(0xaa0103f5);
    f.emit(0x910003f4);
    f.emit(0x39402108);
    f.emit(0xb94072ac);
    const auto plainSession = client(legacy ? common : aosp, "BTAudioClientAIDL", true);
    f.emit(0xaa0003f3);
    f.emit(0xf9403a68);
    f.emit(0xb9408109);
    const auto plain = scan();
    assert(plain.halClientUpdateAudioConfig == plainUpdate && plain.halClientStartSession == plainSession);
    assert(!plain.halSehAidl && plain.halTransportOff == 0x70 && plain.halAudioTagOff == 0x70);
    assert(plain.hasLdacLayout() && plain.halTransportAudioOff() == 16);
    const auto transport = request(legacy ?
        "packages/modules/Bluetooth/system/audio_hal_interface/seh_aidl/a2dp_encoding_aidl.cc" :
        "packages/modules/Bluetooth/system/audio_hal_interface/seh_aidl/a2dp/a2dp_encoding_aidl.cc",
        legacy ? "BTAudioA2dpAIDL" : "BTAudioA2dpSehAIDL");
    const auto file = legacy ? commonSeh : seh;
    const auto tag = legacy ? "BTAudioClientAIDL" : "BTAudioClientSehAIDL";
    if (!legacy) {
      client(commonSeh, tag, false);
      client(commonSeh, tag, true);
    }
    const auto update = client(file, tag, false);
    f.emit(0xf9403400);
    const auto gap = f.used;
    for (int i = 0; i < 5; ++i) f.emit(0xd503201f);
    f.emit(0x39402008);
    f.emit(0xb940682c);
    const auto partial = scan();
    assert(partial.halClientUpdateAudioConfig == update && !partial.hasLdacLayout());
    const auto start = client(file, tag, true);
    f.emit(0xaa0003f3);
    if (legacy) {
      f.emit(0x34000068); // エラー時の復帰を飛び越えて正常経路へ進む。
      f.emit(0xa9414ff4);
      f.emit(0xd65f03c0);
    }
    f.emit(legacy ? 0xf8468268 : 0xf9403668);
    f.emit(0xb9407909);
    const auto selected = scan();
    assert(selected.halSehAidl && selected.a2dpTransportStartRequest == transport);
    assert(selected.halClientUpdateAudioConfig == update && selected.halClientStartSession == start);
    assert(selected.hasLdacLayout() && selected.halTransportOff == 0x68 && selected.halAudioTagOff == 0x68);
    assert(selected.halTransportAudioTagOff == 0x78 && !selected.aptxAdConflictMask);
    for (auto clobber : {0x52800000u, 0xaa0103e0u, 0xa94003e1u, 0x14000001u, 0x34000009u, 0x39400009u,
                         0xf8228020u, 0xd53bd041u}) {
      f.code[gap] = clobber;
      assert(!scan().hasLdacLayout());
    }
    // オフセット 0 の別候補を、後続の有効な候補で上書きしない。
    f.code[gap - 1] = 0xf9400008;
    f.code[gap] = 0x39402109;
    f.code[gap + 1] = 0xf9403400;
    assert(!scan().hasLdacLayout());
    f.code[gap - 1] = 0xf9403400;
    f.code[gap + 1] = 0xd503201f;
    f.code[gap] = 0xd503201f;
    std::swap(f.code[gap + 5], f.code[gap + 6]);
    assert(!scan().hasLdacLayout());
    std::swap(f.code[gap + 5], f.code[gap + 6]);
    client(file, tag, true);
    const auto ambiguous = scan();
    assert(!ambiguous.halClientStartSession && !ambiguous.hasLdacLayout() && !ambiguous.aptxAdConflictMask);
  }
  Fixture f;
  f.emit(paciasp);
  f.reference("bta_av_start_rejected");
  f.reference("AVDT_StartReq");
  const auto duplicate = resolveAptxAdaptive(f.image(), {});
  assert(!duplicate.btaAvStartRejected && !duplicate.avdtStartReq);
  const auto session = f.next();
  f.emit(paciasp);
  f.reference(commonSeh);
  f.reference("BTAudioClientSehAIDL");
  f.reference("StartSession");
  f.reference("session started already");
  const auto commonOnly = resolveAptxAdaptive(f.image(), {});
  assert(commonOnly.halSehAidl && commonOnly.halClientStartSession == session && !commonOnly.hasLdacLayout());
}

void checkScheduledHal() {
  Fixture f;
  const auto getter = f.next();
  f.emit(0xd503245f);
  f.emit(0xd65f03c0);
  f.source();
  const auto update = f.next();
  f.emit(0xd503245f);
  f.emit(0xf800865e);
  f.reference("%s: disabled APTX HD codec");
  f.reference("btif_a2dp_source_update_hal_codec_info");
  f.emit(call(f.next(), getter));
  f.emit(0xb4000000);
  f.emit(0xf9402008);
  f.emit(0xb4000008);
  const auto info = reinterpret_cast<Address>(&f.halInfo);
  f.addressPair(info, 0);
  const auto add = f.code[--f.used];
  const auto middle = f.used;
  f.emit(0xf90003e0); // x0 を退避してもレジスタの内容は変わらない。
  f.emit(add);
  f.emit(0xd63f0100);
  const auto scan = f.scan();
  assert(scan.update == update && scan.halInfo == info && scan.getInterface == getter);
  assert(scan.foundMask == (SupportBit | HalBit) && !scan.conflictMask);
  f.code[middle] = 0xf94003e0; // x0 がロードで上書きされた場合は不採用。
  assert(!f.scan().update);
  f.code[middle] = 0xa94003e1; // ペアロードの第 2 レジスタが x0 の場合も同様。
  assert(!f.scan().update);
}

struct SourceRegistration : Fixture {
  static constexpr char log[] = "Skipping the codec index for codec index {}";
  static constexpr uint32_t nop = 0xd503201f;
  size_t loop{}, split{}, uuid{}, zero{}, sep{}, increment{}, bound{}, secondBound{}, adjust{};
  Address at(size_t i) const { return reinterpret_cast<Address>(code + i); }

  explicit SourceRegistration(unsigned first = 12, bool lhdcv5Gate = false) {
    const auto alloc = next();
    emit(paciasp);
    emit(0xd65f03c0);
    const auto ctor = next();
    emit(paciasp);
    emit(0xd65f03c0);
    const auto support = next();
    emit(paciasp);
    reference("Disable APTX HD");
    reference("Disable LC3");
    if (lhdcv5Gate) reference("Disable LHDCV5");
    const auto create = next();
    emit(paciasp);
    for (unsigned i = first; i < first + 3; ++i) {
      emit(0x710002bf | (i << 10));
      emit(condition(next(), next() + 4, 0));
      emit(movSize(0x1b8));
      emit(call(next(), alloc));
      emit(call(next(), ctor));
      emit(0xd65f03c0);
    }
    const auto init = next();
    emit(paciasp);
    emit(0x11000739); // w25 を 1 増やして 8 と比較する。
    loop = used;
    emit(0x7100233f);
    emit(condition(next(), next() + 12, 0));
    reference("OPUS codec disabled, updated priority to {}");
    emit(call(next(), support));
    emit(call(next(), create));
    // 上限 11 の試験では旧探索範囲の外に振り分けを置く。
    if (first == 11) while (next() < init + 0x640) emit(nop);
    emit(movSize(0x18));
    emit(call(next(), alloc));
    split = used;
    emit(0x71001eff); // w23 が 7 を超えたら受信側へ進む。
    emit(0xf9000814);
    emit(condition(next(), next() + 8, 0xc));
    emit(nop);
    emit(0xd65f03c0);
    for (unsigned i = 0; i < 6; ++i) emit(nop);

    const auto registration = next();
    emit(paciasp);
    // 登録処理の手前に早期リターンがあり、ログまで 0x1000 を超える実装を再現する。
    if (first == 12) {
      emit(0xd65f03c0);
      while (next() < registration + 0x1100) emit(nop);
    }
    uuid = used;
    emit(movSize(0x110b) | 8);
    emit(movSize(0x110a) | 8);
    emit(movSize(15) | 23);
    emit(movSize(12) | 24);
    emit(tail(next(), next() + 12));
    zero = used;
    emit(0x2a1f03f8); // 送信側の開始番号は 0。
    sep = used;
    emit(movSize(8) | 23);
    reference(log, 3);
    increment = used;
    emit(0x11000718);
    emit(0x6b1802ff); // w23 と w24 を比較する。
    emit(0);
    bound = used;
    emit(0x71004d1f); // 添字 w8 の上限は 19。
    emit(condition(next(), next() + 8 * 4, 2));
    emit(0x8b0816c1);
    secondBound = used;
    emit(0x71004d1f);
    emit(0xb801212a); // 比較と分岐の間にストアが入る。
    emit(0x3c802120);
    emit(condition(next(), next() + 8, 2));
    emit(0x8b0816c8);
    code[increment + 2] = condition(at(increment + 2), next(), 0);
    emit(0xd65f03c0);
    adjust = emitSepAdjust(*this, lhdcv5Gate ? 9 : 8);
    assert(used <= std::size(code));
  }
};

void checkSourceRegistration() {
  AptxAdaptiveTargets software{};
  software.aptxAdFoundMask = AptxAdaptiveTargets::llRequired;
  software.layout = {0x1b8, 0x38, 0x58, 0x60, 0x98, 0xd0, 0x108, 0x178, 0x18c, 0x1a0, 10, 4, 7, 8, 9, true};
  assert(software.llComplete());
  for (unsigned stock : {8u, 9u, 10u}) {
    SourceRegistration f;
    f.code[f.loop] = 0x7100033f | (stock << 10);
    f.code[f.split] = 0x710002ff | ((stock - 1) << 10);
    f.code[f.sep] = movSize(stock) | 23;
    f.code[f.adjust] = 0xf100031f | (stock << 10);
    const auto t = f.scan();
    assert(t.hasSourceLoopPatch() && t.inlineSourceLoopPatch == f.at(f.loop));
    assert(t.inlineSourceListSplitPatch == f.at(f.split) && t.inlineSourceListSplitReplacement == 0x71002eff);
    assert(t.sourceSepAdjustStockLimit == stock && t.sourceSepAdjustReplacement == 0xf100331f);
    assert(t.sourceSepStockLimit == stock && t.sourceSepLoopPatch == f.at(f.sep));
    // 登録ログのない版でも、検索側だけの拡張は有効。
    auto *log = std::search(f.strings, f.strings + f.bytes, f.log, f.log + std::strlen(f.log));
    assert(log != f.strings + f.bytes);
    *log = '_';
    const auto searchOnly = f.scan();
    assert(!searchOnly.sourceSepRequired && !searchOnly.sourceSepReady && !searchOnly.sourceSepLoopPatch);
    assert(searchOnly.sourceSepAdjustPatch == f.at(f.adjust) && searchOnly.hasSourceLoopPatch());
    f.code[f.split] += 1u << 10;
    const auto mismatch = f.scan();
    assert(mismatch.sourceLoopConflict && !mismatch.hasSourceLoopPatch() && !mismatch.inlineSourceListSplitPatch);
  }
  for (auto limit : {11u, 12u}) {
    SourceRegistration f(limit);
    const auto t = f.scan();
    assert(t.hasSourceLoopPatch() && !t.sourceLoopConflict && t.sourceSepRequired && t.sourceSepReady);
    assert(software.canInjectLhdcv5(t) == (limit == 12));
    assert(t.inlineSourceLoopPatch == f.at(f.loop) && t.inlineSourceLoopOriginal == 0x7100233f);
    assert(t.inlineSourceLoopReplacement == (0x7100033f | (limit << 10)));
    assert(t.inlineSourceListSplitPatch == f.at(f.split) && t.inlineSourceListSplitOriginal == 0x71001eff);
    assert(t.inlineSourceListSplitReplacement == (0x710002ff | ((limit - 1) << 10)));
    assert(t.sourceSepStockLimit == 8 && t.sourceSepCapacity == 19);
    assert(t.sourceSepLoopPatch == f.at(f.sep) && t.sourceSepLoopOriginal == (movSize(8) | 23));
    assert(t.sourceSepLoopReplacement == (movSize(limit) | 23));
    assert(t.sourceSepAdjustReady && t.sourceSepAdjustPatch == f.at(f.adjust));
    assert(t.sourceSepAdjustStockLimit == 8 && t.sourceSepAdjustOriginal == 0xf100231f);
    assert(t.sourceSepAdjustReplacement == (0xf100031f | (limit << 10)));
    auto incomplete = t;
    incomplete.sourceSepAdjustOriginal = 0;
    assert(!incomplete.hasSourceLoopPatch());
    incomplete = t;
    incomplete.sourceSepAdjustReplacement = 0;
    assert(!incomplete.hasSourceLoopPatch());
    incomplete = t;
    incomplete.sourceSepLoopPatch = 0;
    assert(!incomplete.hasSourceLoopPatch());
    f.code[f.increment + 1] = 0x6b17031f; // 比較の左右が逆でも上限レジスタは同じ。
    assert(f.scan().sourceSepLoopPatch == f.at(f.sep));
  }
  // One UI 9 では純正 LHDC v5 があるので、送信 SEP が 11 個でも aptX LL を登録できる。
  SourceRegistration oneUi9(12, true);
  oneUi9.code[oneUi9.secondBound] = 0x71002d1f;
  const auto gated = oneUi9.scan();
  assert(gated.hasLhdcv5Gate && gated.sinkSbcIndex == 12 && gated.sourceSepCapacity == 11);
  assert(gated.sourceLoopLimit() == 11 && gated.hasSourceLoopPatch() && gated.sourceSepReady);
  assert(gated.sourceSepLoopReplacement == (movSize(11) | 23) && !software.canInjectLhdcv5(gated));
  // One UI 7 の固定長配列は拡張せず、生成・登録を両方とも止める。
  SourceRegistration legacy;
  legacy.code[legacy.increment] = 0x110006f7;
  legacy.code[legacy.increment + 1] = 0x710022ff;
  legacy.code[legacy.bound] = legacy.code[legacy.secondBound] = 0x7100211f;
  const auto old = legacy.scan();
  assert(old.sourceSepRequired && !old.sourceSepReady && !old.sourceSepLoopPatch);
  assert(old.sourceSepStockLimit == 8 && old.sourceSepCapacity == 8);
  assert(!old.sourceSepAdjustPatch && !old.sourceSepAdjustReady);
  assert(!old.hasSourceLoopPatch() && !software.canInjectLhdcv5(old));
  legacy.code[legacy.increment + 1] = 0x710036ff;
  assert(legacy.scan().sourceSepReady && !legacy.scan().sourceSepLoopPatch);

  // One UI 9 では登録上限 13 を維持し、検索だけを 9 から 11 に広げる。
  SourceRegistration stock(13, true);
  stock.code[stock.split] = stock.nop;
  stock.code[stock.sep] = movSize(13) | 23;
  stock.code[stock.bound] = stock.code[stock.secondBound] = stock.nop;
  const auto current = stock.scan();
  assert(current.hasSourceLoopPatch() && !current.inlineSourceListSplitPatch && current.sourceSepReady);
  assert(current.sourceSepStockLimit == 13 && !current.sourceSepLoopPatch && !current.sourceSepCapacity);
  assert(current.sourceLoopLimit() == 11 && current.sourceSepAdjustReady && current.sourceSepAdjustStockLimit == 9);
  assert(current.sourceSepAdjustPatch == stock.at(stock.adjust) && current.sourceSepAdjustReplacement == 0xf1002f1f);
  stock.code[stock.adjust] = 0xf1002f1f;
  const auto sufficient = stock.scan();
  assert(sufficient.hasSourceLoopPatch() && sufficient.sourceSepAdjustReady && !sufficient.sourceSepAdjustPatch);
  assert(sufficient.sourceSepAdjustStockLimit == 11);
  stock.code[stock.adjust] = stock.nop;
  assert(!stock.scan().hasSourceLoopPatch());
}

void checkSourceSepAdjustFailures() {
  SourceRegistration f;
  const auto cmp = f.adjust;
  const auto reject = [&] {
    const auto t = f.scan();
    assert(t.sourceSepLoopPatch && t.sourceSepReady && !t.sourceSepAdjustReady && !t.sourceSepAdjustPatch);
    assert(!t.hasSourceLoopPatch() && !t.conflictMask);
    return t.sourceLoopConflict;
  };
  const auto replace = [&](size_t at, uint32_t op) {
    const auto saved = f.code[at];
    f.code[at] = op;
    reject();
    f.code[at] = saved;
  };
  // 片方の文字列だけを参照する場合や、別の関数の診断文を拾った場合は不採用。
  replace(cmp - 5, f.nop);
  replace(cmp + 2, f.nop);
  replace(cmp - 3, paciasp);
  replace(cmp - 8, 0x12001c36); // 照合対象が第 2 引数と異なる。
  replace(cmp - 6, 0x91004a95); // 要素の先頭が別の SCB に属する。
  replace(cmp - 2, 0x91000738);
  replace(cmp - 1, 0x910042b5);
  replace(cmp, 0x7100231f); // 32 ビット比較
  replace(cmp, 0xf1001f1f); // 受信側の上限 7
  replace(cmp, 0xf100233f); // 加算した添字と異なる。
  replace(cmp + 1, f.code[cmp + 1] ^ 1);
  replace(cmp + 1, condition(f.at(cmp + 1), f.next(), 0));
  replace(cmp + 4, 0x385fe288); // ポインタが異なる。
  replace(cmp + 5, f.code[cmp + 5] ^ 32); // 戻り先が異なる。
  replace(cmp + 6, f.nop);
  replace(cmp + 7, f.code[cmp + 7] ^ 1);
  replace(cmp + 8, 0x91000261 | (0x18f << 10)); // 12 要素には 1 バイト足りない。
  replace(cmp + 8, 0x910fea81);
  replace(cmp + 11, f.nop);
  replace(cmp + 12, 0x39128a79);
  replace(cmp + 13, 0x385fe2a9);
  replace(cmp + 14, 0x39127668); // 書き込み先の差が 6 ではない。
  f.code[cmp + 8] = 0x91000261 | (0x190 << 10);
  assert(f.scan().hasSourceLoopPatch());
  f.used = cmp - 10;
  reject();
  const auto sink = emitSepAdjust(f, 7, true);
  assert(!reject());
  const auto source = emitSepAdjust(f, 8);
  assert(f.scan().sourceSepAdjustPatch == f.at(source));
  // 受信側の名前だけを残し、命令列をすべて送信側と同じにしても採用しない。
  const auto name = f.code[source + 3];
  f.code[source + 3] = f.code[sink + 3];
  reject();
  f.code[source + 3] = name;
  assert(f.scan().hasSourceLoopPatch());
  const auto duplicate = f.used;
  emitSepAdjust(f, 8);
  assert(reject());
  f.code[duplicate] = f.nop; // 同じ関数内に二つの候補がある場合も競合とする。
  assert(reject());
  f.used = duplicate;
  f.reference("bta_av_sink_adjust_seps_idx");
  assert(reject()); // 同じ関数内に送受信の両方の名前がある場合も拒否する。
}

void checkSourceSepBranches() {
  SourceRegistration f;
  // A25 は送信 UUID と一致した経路と既定経路に別々の上限設定を持つ。
  const auto mov = f.uuid;
  f.code[mov - 5] = movSize(0x110b) | 8;
  f.code[mov - 4] = movSize(0x110a) | 8;
  f.code[mov - 3] = 0x6b08015f;
  f.code[mov - 2] = condition(f.at(mov - 2), f.at(f.zero), 1);
  f.code[mov - 1] = 0x2a1f03f8;
  f.code[mov] = movSize(8) | 23;
  f.code[mov + 1] = tail(f.at(mov + 1), f.at(f.sep + 1));
  assert(f.scan().sourceSepLoopPatch == f.at(mov));
  const auto skip = f.code[mov - 2];
  f.code[mov - 2] = f.nop;
  const auto conflict = f.scan();
  assert(conflict.sourceLoopConflict && !conflict.sourceSepReady && !conflict.hasSourceLoopPatch());
  // S24 はゼロ初期化後に受信側を飛び越えて上限設定に合流する。
  f.code[mov - 2] = skip;
  f.code[mov] = 0x39036bff;
  f.code[mov + 1] = tail(f.at(mov + 1), f.at(f.sep));
  f.code[f.zero] = f.nop;
  assert(f.scan().sourceSepLoopPatch == f.at(f.sep));
  f.code[mov + 1] = tail(f.at(mov + 1), f.at(mov + 2));
  assert(!f.scan().hasSourceLoopPatch());
}

void checkSourceRegistrationFailures() {
  SourceRegistration f;
  const auto reject = [&] {
    const auto t = f.scan();
    assert(t.sourceSepRequired && !t.sourceSepReady && !t.sourceSepLoopPatch && !t.hasSourceLoopPatch());
    return t;
  };
  f.code[f.secondBound] = 0x71002d1f;
  assert(reject().sourceSepCapacity == 11);
  f.code[f.secondBound] = 0x71004d3f; // 別の添字の検査では代用できない。
  reject();
  f.code[f.secondBound] = f.nop;
  reject();
  f.code[f.bound] = f.nop;
  assert(!reject().sourceSepCapacity);
  f.code[f.bound] = f.code[f.secondBound] = 0x71004d1f;
  f.code[f.zero] = movSize(12) | 24;
  reject();
  f.code[f.zero] = 0x2a1f03f8;
  f.code[f.uuid] = f.nop;
  reject();
  f.code[f.uuid] = movSize(0x110b) | 8;
  f.code[f.increment + 1] = 0x6b1902ff;
  reject();
  f.code[f.increment + 1] = 0x6b1802ff;
  assert(f.scan().hasSourceLoopPatch());
  // ログは存在するが参照元が検証できなければ拡張しない。
  const auto adrp = f.code[f.sep + 1];
  f.code[f.sep + 1] = f.nop;
  reject();
  f.code[f.sep + 1] = adrp;
  const auto branch = f.code[f.split + 2];
  f.code[f.split + 2] = condition(f.at(f.split + 2), f.at(f.split), 0xc);
  assert(!f.scan().inlineSourceListSplitPatch && !f.scan().hasSourceLoopPatch());
  f.code[f.split + 2] = branch;
  const auto compare = f.code[f.split];
  for (auto op : {0x71003effu, 0xf1001effu, 0x6b1802ffu}) {
    f.code[f.split] = op;
    assert(f.scan().sourceLoopConflict && !f.scan().hasSourceLoopPatch());
  }
  f.code[f.split] = compare;
  std::copy_n(f.code + f.split - 2, 5, f.code + f.split + 4);
  const auto conflict = f.scan();
  assert(conflict.sourceLoopConflict && !conflict.hasSourceLoopPatch() && !conflict.conflictMask);
  f.code[f.split + 4] = f.nop;
  assert(f.scan().hasSourceLoopPatch());
  f.emit(paciasp);
  f.reference(f.log);
  assert(reject().sourceLoopConflict);
}

void checkSinkCtor(unsigned first = 13) {
  Fixture f;
  const auto alloc = f.next();
  f.emit(0xd503245f);
  f.emit(0xd65f03c0);
  const auto ctor = f.next();
  f.emit(first == 13 ? paciasp : 0xf800865e);
  f.emit(0xd65f03c0);
  emitSepAdjust(f, 13);
  const auto source = f.next();
  f.source();
  f.emit(paciasp);
  const auto loop = f.used;
  for (unsigned i = 0; i < 2; ++i) {
    f.emit(0x11000673); // w19 を 1 増やす。
    f.emit(0x7100267f); // w19 と 9 を比較する。
    f.emit(i == 0 ? 0x54000040 : 0xd503201f);
  }
  f.reference("OPUS codec disabled, updated priority to {}");
  f.emit(call(f.next(), source));
  f.emit(call(f.next(), f.next() + 4));
  const auto create = f.next();
  const auto createIndex = f.used;
  f.emit(paciasp);
  f.emit(0x71003ebf); // 上限の 15 と比較する。
  f.emit(0x54000088); // 上限を超えた場合の分岐
  auto *table = reinterpret_cast<uint8_t *>(f.strings + f.bytes);
  f.bytes += first + 3;
  const auto dispatch = f.used;
  f.addressPair(reinterpret_cast<Address>(table), 9);
  f.emit(0x1000008a); // 基準位置を 16 バイト先に置く。
  f.emit(0x3868692b); // 表から 1 バイトを読み出す。
  f.emit(0x8b0b094a); // 4 倍して基準位置に加える。
  f.emit(0xd61f0140); // 計算したアドレスへ分岐する。
  const auto base = f.used;
  std::array<size_t, 3> moves{};
  for (size_t i = 0; i < moves.size(); ++i) {
    table[first + i] = f.used - base;
    if (i == 1)
      f.emit(0xd503249f); // AAC だけ分岐先に BTI を置く。
    moves[i] = f.used;
    f.emit(movSize(0x1e0));
    f.emit(call(f.next(), alloc));
    f.emit(0x2a1303e1); // 優先度を渡す。
    f.emit(0xaa0003f4); // 確保したアドレスを退避する。
    f.emit(call(f.next(), i == 1 ? ctor : source));
    f.emit(0x14000001);
  }
  const auto detected = [&](size_t size) {
    const auto found = f.scan();
    assert(found.create == create && found.aacSinkSize == size);
    assert(found.sinkSbcIndex == int(first) && found.sinkAacIndex == int(first + 1));
    assert(found.sinkOpusIndex == int(first + 2) && found.conflictMask == 0);
    assert(found.foundMask == (SupportBit | CreateBit | CtorBit));
    assert(found.aacSinkAlloc == alloc && found.aacSinkCtor == ctor);
  };
  const auto rejected = [&] {
    const auto found = f.scan();
    assert(found.create == create);
    assert(found.sinkAacIndex == -1 && found.sinkSbcIndex == -1 && found.sinkOpusIndex == -1);
    assert(!found.aacSinkSize && !found.aacSinkAlloc && !found.aacSinkCtor);
  };
  const auto rejectWord = [&](size_t at, uint32_t op) {
    const auto saved = f.code[at];
    f.code[at] = op;
    rejected();
    f.code[at] = saved;
  };
  detected(0x1e0);
  const auto unique = f.scan();
  assert(unique.hasSourceLoopPatch() == (first > 10));
  if (first > 10) {
    assert(unique.inlineSourceLoopPatch == reinterpret_cast<Address>(f.code + loop + 1));
    assert(unique.hasLhdcv5Gate && unique.inlineSourceLoopOriginal == 0x7100267f &&
           unique.inlineSourceLoopReplacement == 0x71002e7f);
    f.code[loop + 5] = 0x54ffffa1;
    const auto ambiguous = f.scan();
    assert(!ambiguous.hasSourceLoopPatch() && !ambiguous.inlineSourceLoopPatch && !ambiguous.conflictMask);
    f.code[loop + 5] = 0xd503201f;
    for (auto limit : {7u, 8u, 10u, 11u}) {
      f.code[loop + 1] = 0x7100027f | (limit << 10);
      assert(f.scan().hasSourceLoopPatch() == (limit >= 8 && limit <= 10));
    }
    f.code[loop + 1] = unique.inlineSourceLoopOriginal;
    f.code[loop] ^= 1;
    assert(!f.scan().hasSourceLoopPatch());
    f.code[loop] ^= 1;
  } else assert(!unique.inlineSourceLoopPatch && !unique.inlineSourceLoopReplacement);
  // 同じ表にもう一組あるときも、誤ったコンストラクタを選ばない。
  table[first + 3] = table[first];
  ++f.bytes;
  const auto compare = f.code[dispatch - 2];
  f.code[dispatch - 2] = (compare & ~0x003ffc00u) | ((first + 3) << 10);
  rejected();
  assert(f.scan().conflictMask == CtorBit);
  f.code[dispatch - 2] = compare;
  --f.bytes;
  ++table[first + 1]; // BTI を通らず MOVZ から始まる場合も検出する。
  detected(0x1e0);
  --table[first + 1];
  for (auto i : {0, 2}) {
    rejectWord(moves[i], movSize(0x200));
    const auto at = moves[i] + 1;
    rejectWord(at, call(reinterpret_cast<Address>(f.code + at), source));
  }
  rejectWord(2, 0xd503201f); // コンストラクタの先頭が不明な場合は拒否する。
  const auto aac = moves[1];
  rejectWord(aac + 4, call(reinterpret_cast<Address>(f.code + aac + 4), alloc));
  rejectWord(aac + 4, 0x94001000); // 実行領域外への呼び出し
  rejectWord(aac + 1, 0x94001000);
  rejectWord(aac + 3, 0x14000001); // 共通処理への分岐を越えない。
  rejectWord(dispatch - 1, paciasp);
  rejectWord(dispatch + 3, f.code[dispatch + 3] ^ (1u << 5));
  rejectWord(dispatch + 4, f.code[dispatch + 4] ^ (1u << 16));
  rejectWord(dispatch + 4, f.code[dispatch + 4] ^ (1u << 10));
  rejectWord(dispatch + 5, f.code[dispatch + 5] ^ (1u << 5));
  const auto offset = table[first + 1];
  table[first + 1] = 255;
  rejected();
  table[first + 1] = table[first];
  rejected();
  table[first + 1] = offset;
  --f.bytes;
  rejected();
  ++f.bytes;
  // 全分岐で同じサイズでも、範囲外または非整列なら採用しない。
  for (auto size : {0xf8, 0x101, 0x1008, 0x100, 0x1000}) {
    for (auto at : moves)
      f.code[at] = movSize(size);
    if (size == 0x100 || size == 0x1000)
      detected(size);
    else
      rejected();
  }

  // コンストラクタ呼び出しが 13 命令目なら拒否し、12 命令目なら採用する。
  table[first + 1] = f.used - base;
  f.emit(movSize(0x1000));
  f.emit(call(f.next(), alloc));
  for (int i = 0; i < 10; ++i)
    f.emit(0xd503201f);
  f.emit(call(f.next(), ctor));
  rejected();
  f.used -= 2;
  f.emit(call(f.next(), ctor));
  detected(0x1000);

  // 表を参照する命令列を探索範囲の末尾に移し、後方を指す ADR も検証する。
  const auto placeDispatch = [&](size_t end) {
    f.used = createIndex + end / 4 - 6;
    f.addressPair(reinterpret_cast<Address>(table), 9);
    const auto delta = static_cast<uint32_t>(base - f.used);
    f.emit(0x1000000a | ((delta & 0x7ffff) << 5));
    for (size_t i = 3; i < 6; ++i)
      f.emit(f.code[dispatch + i]);
  };
  placeDispatch(0x120);
  rejected(); // 有効な命令列が 2 つある。
  assert(f.scan().conflictMask == CtorBit);
  f.code[dispatch] = 0xd503201f;
  detected(0x1000);
  placeDispatch(0x124);
  rejected();
}

void checkAdaptiveBounds() {
  // 関数長と ADD から RET までの距離はいずれも上限を含む。
  Fixture name;
  const auto start = name.next();
  name.emit(paciasp);
  name.emit(movSize(0xd7ff) | 8);
  name.emit(0x72a48008);
  name.reference("aptX-HD", 0);
  const auto afterAdd = name.used;
  name.emit(0xd65f03c0);
  name.used = 0x240 / 4;
  const auto scanName = [&] { return resolveAptxAdaptive(name.image(), {}).codecName; };
  assert(scanName() == start);
  name.emit(0xd503201f);
  assert(!scanName());
  --name.used;
  name.code[afterAdd] = 0xd503201f;
  name.code[afterAdd + 2] = 0xd65f03c0;
  assert(!scanName());
  name.code[afterAdd + 1] = 0xd65f03c0;
  assert(scanName() == start);
  name.code[afterAdd] = paciasp; // 次の関数の RET は数えない。
  assert(!scanName());

  // 共通の検証先を持つ候補が探索範囲の境界、範囲外、複数の場合を確認する。
  for (int distance : {-0x1004, -0x1000, 0x1000, 0x1004}) {
    Fixture f;
    const auto helper = f.next();
    f.emit(paciasp);
    f.emit(0xd65f03c0);
    const auto dispatcher = [&] {
      const auto entry = f.next();
      f.emit(paciasp);
      f.emit(0x7100001f | (0xd7 << 10));
      f.emit(0x7100001f | (0x24 << 10));
      f.emit(tail(f.next(), helper));
      return entry;
    };
    const auto first = f.used;
    const auto lower = dispatcher();
    f.used = first + (distance < 0 ? -distance : distance) / 4;
    const auto upper = dispatcher();
    const auto source = distance < 0 ? upper : lower;
    const auto peer = distance < 0 ? lower : upper;
    f.emit(paciasp);
    f.reference("getCodecSpecificConfig");
    f.emit(call(f.next(), source));
    const auto scan = [&] { return resolveAptxAdaptive(f.image(), {}); };
    auto t = scan();
    assert(t.vendorIsSourceCodecValid == source);
    const bool inRange = distance == -0x1000 || distance == 0x1000;
    assert(t.vendorIsPeerSinkCodecValid == (inRange ? peer : 0));
    if (!inRange) continue;
    const auto end = f.used;
    f.used = first + 0x800 / 4;
    dispatcher();
    f.used = end;
    t = scan();
    assert(!t.vendorIsPeerSinkCodecValid && t.aptxAdConflictMask == (1u << 2));
  }
}

Address emitVendorInit(Fixture &f) {
  const auto start = f.next();
  f.emit(0xd503245f);
  for (unsigned index : {2, 3, 6, 8}) f.emit(0x7100001f | (index << 10));
  f.emit(0xd65f03c0);
  return start;
}

Address emitCodecEquals(Fixture &f, const char *label, Address vendor = 0) {
  const auto start = f.next();
  f.emit(paciasp);
  f.emit(0x39400808); // 第 1 引数から種別を読む。
  f.emit(0x3940082a); // 第 2 引数から種別を読む。
  f.reference(label);
  f.emit(vendor ? tail(f.next(), vendor) : 0xd65f03c0);
  return start;
}

void checkVendorTails() {
  Fixture f;
  const auto scan = [&] { return resolveAptxAdaptive(f.image(), {}); };
  const auto helper = f.next();
  f.emit(0xd503245f);
  f.emit(movSize(3));
  f.emit(0xd65f03c0);
  const auto index = f.next();
  f.emit(0xd503245f);
  f.emit(0xb8403009); // ldur w9, [x0, #3]
  f.emit(0x78407008); // ldurh w8, [x0, #7]
  f.emit(0x71035d3f); // cmp w9, #0xd7
  const auto skip = f.used;
  f.emit(condition(f.next(), f.next() + 16, 1));
  f.emit(0x7100911f); // cmp w8, #0x24
  f.emit(condition(f.next(), f.next() + 8, 1));
  const auto site = f.used;
  f.emit(tail(f.next(), helper));
  f.emit(movSize(20));
  f.emit(0xd65f03c0);
  f.emit(paciasp);
  f.reference("A2DP_SourceCodecIndex");
  f.reference("A2DP_GetEncoderInterface");
  f.emit(tail(f.next(), index));
  auto t = scan();
  assert(t.vendorSourceCodecIndex == index && !t.vendorGetEncoderInterface);
  const auto reject = [&](size_t at, uint32_t op) {
    const auto saved = f.code[at];
    f.code[at] = op;
    assert(!scan().vendorSourceCodecIndex);
    f.code[at] = saved;
  };
  reject(1, movSize(3) | 8); // w8 への代入
  reject(1, movSize(4));
  reject(2, 0xd503201f); // RET なし
  reject(skip, f.code[skip] + 32); // 不一致時の分岐先が異なる。
  reject(skip + 1, 0x7100913f); // 両方の ID を同じ w9 で比較している。
  reject(site, f.code[site] | 0x80000000); // BL
  reject(site, 0x14000001); // 関数内への B
  const auto thunk = f.next();
  f.emit(0xd503245f);
  f.emit(tail(f.next(), helper));
  reject(site, tail(reinterpret_cast<Address>(f.code + site), thunk)); // 2 段目は追わない。

  const auto source = f.next();
  f.emit(paciasp);
  f.emit(0x71035d3f);
  f.emit(0x7100911f);
  f.emit(0xd65f03c0);
  f.emit(paciasp);
  f.reference("getCodecSpecificConfig");
  f.emit(call(f.next(), source));
  const auto rtp = [&] {
    const auto entry = f.next();
    f.emit(0xd503245f);
    f.emit(0xb8403029); // ldur w9, [x1, #3]
    f.emit(0x71013d3f);
    f.emit(0x7100051f);
    f.emit(0x71035d3f);
    f.emit(0x7100911f);
    f.emit(0x12000000); // and w0, w0, #1
    f.emit(tail(f.next(), thunk));
    f.emit(movSize(1));
    f.emit(0xd65f03c0);
    return entry;
  };
  const auto first = rtp();
  assert(scan().vendorUsesRtpHeader == first);
  const auto second = rtp();
  t = scan();
  assert(!t.vendorUsesRtpHeader && t.aptxAdConflictMask == (1u << 3));
  // 型比較で確定した入口を RTP として二重に採用しない。
  emitCodecEquals(f, "A2DP_CodecTypeEquals", first);
  t = scan();
  assert(t.vendorCodecEquals == first && t.vendorUsesRtpHeader == second && !t.aptxAdConflictMask);
}

void checkVendorFallbacks() {
  Fixture f;
  const auto scan = [&] { return resolveAptxAdaptive(f.image(), {}); };
  const auto dispatcher = [&] {
    const auto entry = f.next();
    f.emit(0xd503245f);
    f.emit(0x71035d3f);
    f.emit(0x7100911f);
    f.emit(0xd65f03c0);
    return entry;
  };
  const auto full = dispatcher(), type = dispatcher(), other = dispatcher();
  const auto equals = emitCodecEquals(f, "A2DP_CodecEquals", full);
  assert(scan().vendorCodecEquals == full);
  const auto fullTail = f.used - 1;
  f.code[fullTail] |= 0x80000000;
  f.emit(tail(f.next(), other));
  auto t = scan();
  assert(!t.vendorCodecEquals && t.aptxAdConflictMask == (1u << 4));
  emitCodecEquals(f, "A2DP_CodecTypeEquals", type);
  t = scan(); // フォールバック同士の競合は一意な型比較に影響しない。
  assert(t.a2dpCodecEquals == equals && t.vendorCodecEquals == type && !t.aptxAdConflictMask);
  f.code[fullTail] = 0xd503201f;
  const auto end = f.used;
  emitCodecEquals(f, "A2DP_CodecTypeEquals", other);
  t = scan();
  assert(!t.vendorCodecEquals && t.aptxAdConflictMask == (1u << 4));
  f.used = end;

  const auto log = f.next();
  f.emit(paciasp);
  f.emit(0x71035d3f); // コーデック ID の比較がない。
  f.emit(0xd65f03c0);
  const auto caller = [&](const char *label, Address target) {
    f.emit(paciasp);
    f.reference(label);
    f.emit(call(f.next(), log));
    f.emit(tail(f.next(), target));
  };
  caller("A2DP_CodecName", log);
  caller("A2DP_CodecNameExtra", other);
  assert(!scan().codecName);
  const auto name = dispatcher(), rate = dispatcher(), depth = dispatcher(), channels = dispatcher();
  caller("A2DP_CodecName", name);
  f.code[f.used - 1] |= 0x80000000; // BL でも同じ呼び出し先を採用する。
  f.emit(0xd65f03c0);
  assert(scan().codecName == name);
  caller("A2DP_CodecName", name);
  caller("A2DP_GetTrackSampleRate", rate);
  caller("A2DP_GetTrackBitsPerSample", depth);
  caller("A2DP_GetTrackChannelCount", channels);
  t = scan();
  assert(t.codecName == name && t.getTrackSampleRate == rate && t.getTrackBitsPerSample == depth &&
         t.getTrackChannelCount == channels && !t.aptxAdConflictMask);
  const auto inlineName = [&] {
    const auto entry = f.next();
    f.emit(paciasp);
    f.emit(movSize(0xd7ff) | 8);
    f.emit(0x72a48008);
    f.reference("aptX-HD", 0);
    f.emit(0xd65f03c0);
    return entry;
  };
  const auto beforeInline = f.used;
  const auto primary = inlineName();
  assert(scan().codecName == primary);
  inlineName();
  t = scan(); // 直接候補の競合はフォールバックで解消しない。
  assert(!t.codecName && t.aptxAdConflictMask == (1u << 9));
  f.used = beforeInline;
  caller("A2DP_CodecName", other);
  caller("A2DP_GetTrackSampleRate", other);
  caller("A2DP_GetTrackBitsPerSample", other);
  caller("A2DP_GetTrackChannelCount", other);
  t = scan();
  assert(!t.codecName && !t.getTrackSampleRate && !t.getTrackBitsPerSample && !t.getTrackChannelCount);
  assert(t.aptxAdConflictMask == (15u << 9));
}

void checkAdaptiveSepAndEquals() {
  Fixture f;
  const auto scan = [&] { return resolveAptxAdaptive(f.image(), {}); };
  const auto first = emitVendorInit(f);
  const auto second = emitVendorInit(f);
  f.emit(paciasp);
  f.reference("A2DP_InitCodecConfigAac");
  f.emit(call(f.next(), first));
  for (auto label : {"A2DP_CodecEqualsSbc", "A2DP_CodecEqualsAac", "A2DP_CodecEquals is true(LDAC)",
                     "A2DP_CodecTypeEquals", "A2DP_VendorCodecEqualsAptxHd"})
    emitCodecEquals(f, label);
  assert(!scan().aptxAdFoundMask && !scan().aptxAdConflictMask);

  f.emit(paciasp);
  f.reference("A2DP_InitCodecConfig");
  const auto site = f.used;
  f.emit(call(f.next(), first));
  const auto loads = f.used + 1;
  const auto equals = emitCodecEquals(f, "A2DP_CodecEquals");
  auto t = scan();
  assert(t.vendorInitCodecConfig == first && t.a2dpCodecEquals == equals);
  assert(t.aptxAdFoundMask == (3u << 15) && !t.aptxAdConflictMask && !t.complete());
  for (auto i : {loads, loads + 1}) {
    const auto load = f.code[i];
    f.code[i] ^= 1u << 10; // 読み出し位置が片方でも違えば採用しない。
    assert(!scan().a2dpCodecEquals);
    f.code[i] = load | 31; // 読み出した値を破棄する場合も除外する。
    assert(!scan().a2dpCodecEquals);
    f.code[i] = load;
  }
  // 同一値の重複、別レジスタ、範囲外、単なる即値の代入では 4 種類に達しない。
  const auto saved = f.code[4];
  for (auto op : {f.code[1], saved | 32u, 0x7100041fu, movSize(8)}) {
    f.code[4] = op;
    assert(!scan().vendorInitCodecConfig);
  }
  f.code[4] = saved;
  f.code[site] &= 0x7fffffff; // 末尾呼び出しにも対応する。
  assert(scan().vendorInitCodecConfig == first);
  ++f.code[site]; // 比較が揃っていても関数の途中への分岐は採用しない。
  assert(!scan().vendorInitCodecConfig);
  --f.code[site];
  f.emit(paciasp);
  f.reference("A2DP_InitCodecConfig");
  f.emit(call(f.next(), first));
  assert(!scan().aptxAdConflictMask);
  f.emit(call(f.next(), second));
  t = scan();
  assert(!t.vendorInitCodecConfig && t.a2dpCodecEquals == equals && t.aptxAdConflictMask == (1u << 15));
  emitCodecEquals(f, "A2DP_CodecEquals");
  t = scan();
  assert(!t.aptxAdFoundMask && t.aptxAdConflictMask == (3u << 15));
}

Address emitAvdtBuilder(Fixture &f) {
  const auto entry = f.next();
  f.emit(paciasp);
  f.emit(0x7100001f | (0x14 << 10) | (9 << 5));
  f.emit(0x7100001f | (0x5a << 10) | (11 << 5));
  for (auto value : {7, 4, 8}) f.emit(movSize(value) | 9);
  f.emit(0xd65f03c0);
  return entry;
}

void checkDisableCurrentCodec() {
  constexpr char name[] = "DisableCurrentCodec";
  constexpr char log[] = "Failed to disable current codec for peer {}";
  for (bool nameFirst : {false, true}) {
    Fixture f;
    f.source();
    const auto core = f.scan();
    const auto expect = [&](Address address) {
      const auto t = f.scan();
      assert(t.btaAvCoDisableCurrentCodec == address && t.supported == core.supported);
      assert(t.foundMask == core.foundMask && t.conflictMask == core.conflictMask);
    };
    expect(0);
    f.emit(paciasp);
    f.reference(nameFirst ? name : log);
    expect(0);
    f.emit(paciasp);
    f.reference(nameFirst ? log : name);
    expect(0);
    f.emit(paciasp);
    f.reference("TryDisableCurrentCodec");
    f.reference(log);
    expect(0);
    const auto start = f.next();
    f.emit(paciasp);
    f.reference(nameFirst ? name : log);
    f.reference(nameFirst ? log : name);
    f.reference(log);
    expect(start);
    // 異なる二つの関数が一致したら、任意フックだけを見送る。
    f.emit(paciasp);
    f.reference(name);
    f.reference(log);
    expect(0);
  }
  Fixture f;
  f.source();
  f.reference(name);
  f.reference(log);
  const auto core = f.scan();
  assert(core.supported && !core.btaAvCoDisableCurrentCodec && !core.conflictMask);
  Fixture shared;
  const auto reject = shared.next();
  shared.emit(paciasp);
  shared.reference("avdt_scb_hdl_setconfig_rej");
  shared.reference(name);
  shared.reference(log);
  const auto t = shared.scan();
  assert(t.avdtSetconfigRej == reject && !t.btaAvCoDisableCurrentCodec && !t.conflictMask);
}

void checkAvdtScan() {
  {
    Fixture standalone;
    const auto rejectAddress = standalone.next();
    standalone.emit(paciasp);
    standalone.reference("avdt_scb_hdl_setconfig_rej");
    const auto responseAddress = standalone.next();
    standalone.emit(paciasp);
    standalone.reference("avdt_scb_hdl_setconfig_rsp");
    const auto abortAddress = standalone.next();
    standalone.emit(paciasp);
    standalone.reference("avdt_scb_snd_abort_req");
    auto core = standalone.scan();
    assert(core.avdtSetconfigRej == rejectAddress && core.avdtSetconfigRsp == responseAddress);
    assert(core.avdtScbSndAbortReq == abortAddress);
    assert(!core.foundMask && !core.conflictMask);
    standalone.emit(paciasp);
    standalone.reference("avdt_scb_snd_abort_req");
    core = standalone.scan();
    assert(!core.avdtScbSndAbortReq && core.avdtSetconfigRej == rejectAddress && core.avdtSetconfigRsp == responseAddress);
    assert(!core.foundMask && !core.conflictMask);
    standalone.emit(paciasp);
    standalone.reference("avdt_scb_hdl_setconfig_rej");
    core = standalone.scan();
    assert(!core.avdtSetconfigRej && core.avdtSetconfigRsp == responseAddress && !core.conflictMask);
    standalone.emit(paciasp);
    standalone.reference("avdt_scb_hdl_setconfig_rsp");
    core = standalone.scan();
    assert(!core.avdtSetconfigRej && !core.avdtSetconfigRsp && !core.conflictMask);
  }
  {
    // 同じ関数を拒否ハンドラと ABORT 送信関数の両方に使わない。
    Fixture shared;
    shared.emit(paciasp);
    shared.reference("avdt_scb_hdl_setconfig_rej");
    shared.reference("avdt_scb_snd_abort_req");
    const auto core = shared.scan();
    assert(!core.avdtSetconfigRej && !core.avdtScbSndAbortReq && !core.conflictMask);
  }
  Fixture f;
  const auto parser = f.next();
  f.emit(paciasp);
  f.reference("avdt_msg_prs_cfg");
  const auto start = f.used;
  const auto builder = emitAvdtBuilder(f);
  const auto scan = [&] { return resolveAptxAdaptive(f.image(), {}); };
  assert(scan().avdtMsgPrsCfg == parser && scan().avdtMsgBldCfg == builder);
  assert(f.scan().avdtMsgPrsCfg == parser && f.scan().avdtMsgBldCfg == builder);
  const auto collision = resolveAptxAdaptive(f.image(), {.avdtScbSndAbortReq = builder});
  assert(collision.aptxAdConflictMask == (1u << 19));
  for (size_t i = 1; i <= 5; ++i) {
    const auto saved = f.code[start + i];
    f.code[start + i] = 0xd503201f;
    assert(scan().aptxAdFoundMask == (1u << 18));
    f.code[start + i] = saved;
  }
  auto split = f.image();
  split.executable[1] = {builder, f.next()};
  split.executable[0].end = builder;
  assert(!resolveAptxAdaptive(split, {}).avdtMsgBldCfg);
  f.used = start + 0x300 / 4;
  assert(scan().avdtMsgBldCfg == builder);
  f.emit(0xd503201f);
  assert(!scan().avdtMsgBldCfg);
  f.used = start + 0x300 / 4;
  emitAvdtBuilder(f);
  assert(!scan().avdtMsgBldCfg && scan().aptxAdConflictMask == (1u << 19));
  f.emit(paciasp);
  f.reference("avdt_msg_prs_cfg");
  assert(!scan().avdtMsgPrsCfg && scan().aptxAdConflictMask == (1u << 18));
}

void checkPacketTimestamp() {
  Fixture f;
  const auto start = f.next();
  f.emit(paciasp);
  f.reference("A2DP_GetPacketTimestamp");
  f.reference("A2DP_GetPacketTimestamp");
  auto result = resolveAptxAdaptive(f.image(), {});
  assert(result.a2dpGetPacketTimestamp == start && !result.aptxAdFoundMask && !result.aptxAdConflictMask);
  f.emit(paciasp);
  f.reference("A2DP_GetPacketTimestamp");
  result = resolveAptxAdaptive(f.image(), {});
  assert(!result.a2dpGetPacketTimestamp && !result.aptxAdFoundMask && !result.aptxAdConflictMask);
}

void checkAdaptive() {
  Fixture f;
  std::array<Address, 13> raw{};
  auto slots = &raw[2];
  const auto alloc = f.next();
  f.emit(paciasp);
  f.emit(0xd65f03c0);
  const auto parent = f.next();
  f.emit(paciasp);
  f.emit(0x2a0103f4);
  const auto stores = f.used;
  const auto emitOffsets = [&](unsigned stride) {
    for (unsigned i = 0; i < 5; ++i) {
      const auto offset = 0x60 + stride * i;
      f.code[stores + i] = i < 3 ? 0x29002274 | ((offset / 4) << 15)
                                 : 0xb9000274 | ((offset / 4) << 10);
    }
  };
  emitOffsets(0x40);
  f.used += 5;
  f.emit(0xd65f03c0);
  const auto ctor = f.next();
  f.emit(paciasp);
  const auto codecId = f.used;
  f.emit(0x529affe2);
  f.emit(0x72a48002);
  f.emit(call(f.next(), parent));
  f.addressPair(reinterpret_cast<Address>(slots), 8);
  f.emit(0xf9000268);
  f.emit(0xd65f03c0);
  const auto source = f.next();
  f.source();
  f.reference("Disable LC3");
  f.emit(paciasp);
  f.reference("OPUS codec disabled, updated priority to {}");
  f.emit(call(f.next(), source));
  f.emit(call(f.next(), f.next() + 4));
  f.emit(paciasp);
  auto table = reinterpret_cast<uint8_t *>(f.strings + f.bytes);
  f.bytes += 10;
  table[2] = 4;
  table[4] = 5;
  f.addressPair(reinterpret_cast<Address>(table), 9);
  f.emit(0x1000008a);
  f.emit(0x3868692b);
  f.emit(0x8b0b094a);
  f.emit(0xd61f0140);
  const auto size = f.used;
  f.emit(movSize(0x1e0));
  f.emit(call(f.next(), alloc));
  f.emit(call(f.next(), ctor));
  f.emit(0x14000001);
  const auto init = f.used;
  f.emit(0xf9402508);
  f.emit(0xd63f0100);
  f.emit(0xd65f03c0);

  constexpr const char *labels[]{
      "A2DP_SourceCodecIndex", "getCodecSpecificConfig", "A2DP_IsSinkCodecSupported",
      "A2DP_UsesRtpHeader", "A2DP_CodecTypeEquals", "A2DP_BuildCodecHeader",
      "A2DP_GetEncoderInterface", "A2DP_AdjustCodec", "A2DP_GetCodecBitForBigdata"};
  const auto validator = f.next();
  f.emit(paciasp);
  f.emit(0xd65f03c0);
  Address caller{};
  size_t indexMove{}, peerTail{}, encoderTail{}, vendorLoad{}, zeroMove{}, oneMove{}, sscTail{};
  std::array<Address, 9> dispatch{};
  for (size_t i = 0; i < dispatch.size(); ++i) {
    dispatch[i] = f.next();
    f.emit(paciasp);
    f.emit(0x7100001f | (0xd7 << 10));
    f.emit(0x7100001f | (0x24 << 10));
    if (i == 0) {
      indexMove = f.used;
      f.emit(movSize(3));
      f.emit(tail(f.next(), parent)); // 末尾分岐があってもエンコーダーではない。
    } else if (i == 1 || i == 2) {
      if (i == 2) peerTail = f.used;
      f.emit(tail(f.next(), validator));
    } else if (i == 3) {
      vendorLoad = f.used;
      f.emit(0xb8403035); // ldur w21, [x1, #3]
      zeroMove = f.used;
      f.emit(0x2a1f03e8);
      f.emit(0x7100001f | (0x4f << 10));
      oneMove = f.used;
      f.emit(movSize(1) | 8);
      f.emit(0x2a0803e0); // w8 から w0 へ戻り値を移す。
      sscTail = f.used;
      f.emit(tail(f.next(), parent)); // SSC 用の外部関数へ末尾分岐する。
    } else if (i == 6) {
      encoderTail = f.used;
      f.emit(tail(f.next(), parent));
    }
    f.emit(0xd65f03c0);
    if (!i) caller = f.next();
    f.emit(paciasp);
    f.reference(labels[i]);
    // ヘッダー、エンコーダー、統計の呼び出し元にも同じログがある。
    if (i == 5 || i == 6 || i == 8) f.reference(labels[0]);
    if (i == 6) f.emit(call(f.next(), dispatch[0]));
    f.emit(call(f.next(), dispatch[i]) & (i % 2 ? 0x7fffffff : 0xffffffff));
    f.emit(0xd65f03c0);
  }
  const auto hz = f.next();
  f.emit(paciasp);
  f.emit(movSize(48000));
  f.emit(movSize(44100));
  f.emit(0x39405fe8);
  f.emit(0xd65f03c0);
  const auto bits = f.next();
  f.emit(paciasp);
  f.emit(movSize(24));
  f.emit(0x39405fe8);
  f.emit(0xd65f03c0);
  const auto channelHelper = f.next();
  f.emit(paciasp);
  const auto load = f.used;
  f.emit(0x39405fe8);
  f.emit(0xd65f03c0);
  auto hd = [&] {
    auto start = f.next();
    f.emit(paciasp);
    f.emit(0xd10243ff); // sub sp, sp, #0x90
    f.emit(movSize(0xd7ff) | 8);
    f.emit(0x72a48008);
    return start;
  };
  hd(); // setCodecOtaConfig 内の名前参照は x0 を返さない。
  f.reference("aptX-HD");
  f.emit(0xd65f03c0);
  auto name = hd();
  f.reference("aptX-HD", 0);
  const auto nameAdd = f.used - 1;
  f.emit(0xd503201f);
  const auto nameRet = f.used;
  f.emit(0xd65f03c0);
  // 他のコーデックの分岐に同じバイト読み出しがあっても、関数全体で判定する。
  auto rate = hd();
  f.emit(tail(f.next(), channelHelper));
  f.emit(tail(f.next(), hz));
  f.emit(tail(f.next(), bits));
  auto depth = hd();
  f.emit(tail(f.next(), bits));
  f.emit(tail(f.next(), channelHelper));
  const auto channelFrame = f.used + 1;
  auto channels = hd();
  const auto channelByte = f.used;
  f.emit(0xd503201f);
  const auto channelTail = f.used;
  f.emit(tail(f.next(), channelHelper));
  const auto timestamp = hd();
  const auto timestampLabel = f.bytes;
  f.reference("A2DP_GetPacketTimestamp");
  f.emit(tail(f.next(), channelHelper));
  // SEH と HIDL も AAC のエラー文字列を参照する。
  constexpr char aac[] = "Unknown AAC channel_mode={}";
  constexpr char aidl[] = "bluetooth-a2dp-aidl";
  f.emit(paciasp);
  f.reference(aac);
  f.reference("bluetooth-a2dp-seh");
  f.emit(0xb9402008);
  f.emit(paciasp);
  f.reference(aac);
  f.reference("bluetooth-a2dp-hidl");
  f.emit(0xb9005829);
  const auto hal = f.next();
  f.emit(paciasp);
  f.reference(aidl);
  const auto access = f.used;
  f.emit(0xb9402008);
  f.reference(aac);
  const auto offload = f.next();
  f.emit(paciasp);
  f.reference("bta_av_offload_codec_builder");
  const auto sourceCall = f.used;
  f.emit(call(f.next(), caller));
  const auto slot = reinterpret_cast<Address>(&f.halInfo);
  f.addressPair(slot, 9);
  --f.used;
  f.emit(0xd503201f);
  f.emit(0xf9400128 | (((slot & 4095) / 8) << 10));
  f.emit(0x529faba0);
  f.emit(0x52800721);
  const auto indirect = f.used;
  f.emit(0xd63f0100);
  f.emit(0xd65f03c0);
  const auto vsc = f.next();
  f.emit(paciasp);
  f.emit(0xd65f03c0);
  const auto vendorInit = emitVendorInit(f);
  f.emit(paciasp);
  f.reference("A2DP_InitCodecConfig");
  f.emit(call(f.next(), alloc));
  const auto initCall = f.used;
  f.emit(call(f.next(), vendorInit));
  const auto typeLoad = f.used + 1;
  const auto equals = emitCodecEquals(f, "A2DP_CodecEquals");
  const auto builder = emitAvdtBuilder(f);
  const auto parser = f.next();
  f.emit(paciasp);
  f.reference("avdt_msg_prs_cfg");
  const auto rej = f.next();
  f.emit(paciasp);
  f.reference("avdt_scb_hdl_setconfig_rej");
  const auto rsp = f.next();
  f.emit(paciasp);
  f.reference("avdt_scb_hdl_setconfig_rsp");
  raw.fill(parent);
  Image image = f.image();
  image.readable[0] = {reinterpret_cast<Address>(raw.data()), reinterpret_cast<Address>(slots + 11)};
  const auto core = resolve(image);
  assert(core.hasLc3Gate && core.supported && core.create);
  const auto scan = [&] { return resolveAptxAdaptive(image, core); };
  auto t = scan();
  image.readable[0].start += sizeof(Address);
  assert(!scan().aptxHdVtable);
  image.readable[0].start -= sizeof(Address);
  assert(t.complete() && t.aptxAdFoundMask == 0xfffff && !t.aptxAdConflictMask);
  // インライン判定の旧世代では、HAL と AVDTP の入口がなくても送信側を探索する。
  auto legacyCore = core;
  legacyCore.supported = 0;
  legacyCore.sinkSbcIndex = 11;
  legacyCore.inlineSourceLoopPatch = legacyCore.inlineAptxHdPatch = legacyCore.inlineLc3Patch = 1;
  legacyCore.inlineSourceLoopOriginal = legacyCore.inlineSourceLoopReplacement = 1;
  legacyCore.sourceSepAdjustStockLimit = 11;
  legacyCore.sourceSepAdjustReady = true;
  legacyCore.inlineAptxHdReplacement = legacyCore.inlineLc3Replacement = 1;
  const auto end = image.executable[0].end;
  image.executable[0].end = builder;
  f.code[access] = f.code[sourceCall] = 0xd503201f;
  const auto software = resolveAptxAdaptive(image, legacyCore);
  assert(software.llComplete() && !software.complete() && !software.a2dpCodecToHalConfig);
  assert(software.a2dpGetPacketTimestamp == timestamp);
  assert(!software.avdtMsgBldCfg && !software.avdtMsgPrsCfg && !software.btaAvVendorOffloadStart);
  image.executable[0].end = end;
  f.code[access] = 0xb9402008;
  f.code[sourceCall] = call(reinterpret_cast<Address>(f.code + sourceCall), caller);
  auto ll = t;
  ll.aptxAdFoundMask = AptxAdaptiveTargets::llRequired;
  ll.aptxAdConflictMask = (3u << 13) | (3u << 18);
  assert(ll.llComplete() && !ll.complete());
  for (unsigned i = 0; i < 20; ++i) {
    if (!(AptxAdaptiveTargets::llRequired & (1u << i))) continue;
    auto missing = ll;
    missing.aptxAdFoundMask ^= 1u << i;
    assert(!missing.llComplete());
    auto duplicate = ll;
    duplicate.aptxAdConflictMask |= 1u << i;
    assert(!duplicate.llComplete());
  }
  ll.layout = {};
  assert(!ll.llComplete());
  assert(t.avdtMsgPrsCfg == parser && t.avdtMsgBldCfg == builder);
  assert(t.avdtSetconfigRej == rej && t.avdtSetconfigRsp == rsp);
  // コア登録で AVDTP の関数先頭が分岐に置き換わった後でも、同じ入口を再利用する。
  for (auto entry : {parser, builder, rej, rsp}) *reinterpret_cast<uint32_t *>(entry) = 0x14000000;
  const auto shared = resolveAptxAdaptive(image, core, true);
  assert(shared.complete() && shared.avdtMsgPrsCfg == parser && shared.avdtMsgBldCfg == builder);
  assert(shared.avdtSetconfigRej == rej && shared.avdtSetconfigRsp == rsp);
  for (auto entry : {parser, builder, rej, rsp}) *reinterpret_cast<uint32_t *>(entry) = paciasp;
  image.executable[0].end = rej;
  assert(scan().complete() && !scan().avdtSetconfigRej && !scan().avdtSetconfigRsp);
  image.executable[0].end = f.next();
  auto conflict = core;
  conflict.update = rej;
  const auto optional = resolveAptxAdaptive(image, conflict);
  assert(optional.complete() && !optional.avdtSetconfigRej && optional.avdtSetconfigRsp == rsp);
  assert(t.vendorInitCodecConfig == vendorInit && t.a2dpCodecEquals == equals);
  assert(t.vendorCodecEquals == dispatch[4]);
  assert(t.aptxAlloc == alloc && t.aptxHdCtor == ctor && t.a2dpCodecConfigCtor == parent);
  assert(t.aptxHdVtable == reinterpret_cast<Address>(slots));
  assert(t.layout.valid() && t.layout.baseCtorHasCodecId && t.layout.objectSize == 0x1e0);
  assert(t.layout.stride == 0x40 && t.layout.localOtaOff == 0x1a0 && t.layout.initSlot == 9);
  assert(t.layout.setConfigSlot == 5 && t.layout.setPeerSlot == 8 && t.layout.debugDumpSlot == 10);
  f.code[codecId + 1] = 0xd503201f;
  assert(!scan().complete());
  f.code[codecId] = 0x2a0103e3;
  assert(scan().complete() && !scan().layout.baseCtorHasCodecId);
  f.code[codecId] = 0x529affe2;
  f.code[codecId + 1] = 0x72a48002;
  f.code[size] = movSize(0x1b8);
  assert(!scan().complete());
  emitOffsets(0x38);
  f.code[init] = 0xf9402108;
  auto older = scan();
  assert(older.complete() && older.layout.objectSize == 0x1b8 && older.layout.stride == 0x38);
  assert(older.layout.localOtaOff == 0x178 && older.layout.peerConfigOff == 0x1a0);
  assert(older.layout.setConfigSlot == 4 && older.layout.setPeerSlot == 7 &&
         older.layout.initSlot == 8 && older.layout.debugDumpSlot == 9);
  // 設定が 6 個の版でも末尾のサイズが一致する場合だけ採用する。
  f.code[stores + 5] = 0xb9017a74;
  assert(!scan().complete());
  f.code[size] = movSize(0x1f0);
  assert(scan().complete() && scan().layout.localOtaOff == 0x1b0);
  f.code[stores + 5] = 0xd65f03c0;
  f.code[size] = movSize(0x1b8);
  f.code[stores + 3] += 1024;
  assert(!scan().complete());
  emitOffsets(0x40);
  f.code[size] = movSize(0x1e0);
  f.code[init] = 0xf9403d08; // 16 スロットの上限を超える。
  assert(!scan().complete());
  f.code[init] = 0xf9402508;
  static const uint32_t distantMethod = paciasp;
  const auto far = reinterpret_cast<Address>(&distantMethod);
  image.executable[1] = {far, far + 4};
  for (auto i : {5, 8}) {
    slots[i] = far;
    assert(!scan().complete());
    slots[i] = parent;
  }
  image.executable[1] = {};
  assert(t.vendorSourceCodecIndex == dispatch[0] && t.vendorUsesRtpHeader == dispatch[3]);
  assert(t.vendorIsSourceCodecValid == dispatch[1] && t.vendorIsPeerSinkCodecValid == dispatch[2]);
  assert(t.vendorBuildCodecHeader == dispatch[5] && t.vendorGetEncoderInterface == dispatch[6]);
  assert(t.a2dpGetPacketTimestamp == timestamp);
  assert(t.vendorGetCodecBitForBigdata == dispatch[8] && t.codecName == name);
  assert(t.getTrackSampleRate == rate && t.getTrackBitsPerSample == depth);
  assert(t.getTrackChannelCount == channels && t.a2dpCodecToHalConfig == hal);
  assert(t.btaAvVendorOffloadStart == offload);
  f.halInfo = vsc;
  image.readable[1] = {slot, slot + 7};
  assert(!scan().btmVendorSpecificCommand);
  image.readable[1].end++;
  assert(scan().btmVendorSpecificCommand == vsc);
  image.baseAddress = reinterpret_cast<Address>(f.code);
  f.halInfo -= image.baseAddress;
  assert(scan().btmVendorSpecificCommand == vsc);
  f.code[indirect] = 0xd63f0140;
  assert(!scan().btmVendorSpecificCommand);
  f.code[indirect] = 0xd63f0100;
  f.halInfo = UINTPTR_MAX;
  assert(!scan().btmVendorSpecificCommand && scan().complete());
  for (auto at : {size, load, sourceCall, indexMove, nameRet, access, initCall, typeLoad}) {
    auto original = f.code[at];
    f.code[at] = 0xd503201f;
    assert(!scan().complete());
    f.code[at] = original;
  }
  f.code[indexMove] |= 8; // w8 に 3 を入れるだけでは不十分。
  assert(!scan().vendorSourceCodecIndex);
  f.code[indexMove] = movSize(3);
  const auto encoderBranch = f.code[encoderTail];
  f.code[encoderTail] |= 0x80000000; // BL は末尾分岐ではない。
  assert(!scan().vendorGetEncoderInterface);
  f.code[encoderTail] = 0x14000001; // 同じ関数内への分岐も除外する。
  assert(!scan().vendorGetEncoderInterface);
  f.code[encoderTail] = encoderBranch;
  f.code[nameAdd] |= 1;
  assert(!scan().codecName);
  f.code[nameAdd] &= ~1u;
  f.code[access] = 0xb9005829; // 書き込みだけでも AIDL を識別できる。
  assert(scan().a2dpCodecToHalConfig == hal);
  const auto channelBranch = f.code[channelTail];
  f.code[channelTail] = 0x39405fe9; // 呼び出し元に読み出しがある旧形式。
  assert(scan().getTrackChannelCount == channels);
  f.code[channelTail] = channelBranch;
  // ログを消して候補を競合させ、ビット深度の直後にある同一フレームの関数で絞り込む。
  f.strings[timestampLabel] = '_';
  t = scan();
  assert(!t.a2dpGetPacketTimestamp);
  assert(t.complete() && t.getTrackChannelCount == channels); // 末尾分岐先だけで読む場合。
  f.code[channelByte] = 0x39405fe9;
  t = scan();
  assert(t.complete() && t.getTrackChannelCount == channels);
  f.code[channelFrame] = 0xd10103ff; // フレームの大きさが異なる場合は競合を残す。
  t = scan();
  assert(!t.getTrackChannelCount && t.aptxAdConflictMask == (1u << 12));
  f.code[channelFrame] = 0xd10243ff;
  f.code[channelByte] = 0xd503201f;
  f.strings[timestampLabel] = 'A';

  const auto label = [&](size_t i) {
    auto end = f.strings + f.bytes;
    auto p = std::search(f.strings, end, labels[i], labels[i] + std::strlen(labels[i]));
    assert(p != end);
    return p;
  };
  auto rtpLabel = label(3);
  auto peerLabel = label(2);
  *rtpLabel = '_';
  assert(scan().complete() && scan().vendorUsesRtpHeader == dispatch[3]);
  const auto sscBranch = f.code[sscTail];
  f.code[sscTail] = 0xd503201f; // SSC への分岐がない場合も対象。
  assert(scan().vendorUsesRtpHeader == dispatch[3]);
  f.code[vendorLoad] = 0xb8403015; // 第 1 引数 x0 からの読み出しは除外する。
  assert(!scan().vendorUsesRtpHeader);
  f.code[vendorLoad] = 0x39400829; // Equals と同じ ldrb w9, [x1, #2] だけでは除外する。
  assert(!scan().vendorUsesRtpHeader);
  f.code[vendorLoad] = 0xb8403035;
  assert(scan().vendorUsesRtpHeader == dispatch[3]);
  f.code[sscTail] = sscBranch;
  *peerLabel = '_';
  t = scan();
  assert(t.complete() && t.vendorIsPeerSinkCodecValid == dispatch[2]);
  f.code[peerTail] |= 0x80000000;
  t = scan(); // PeerValid がなくても SourceValid を基準に探せる。
  assert(!t.vendorIsPeerSinkCodecValid && t.vendorUsesRtpHeader == dispatch[3]);
  *peerLabel = 'A';
  assert(scan().complete()); // ログで特定できた場合は共通の末尾分岐を要求しない。
  f.code[peerTail] &= 0x7fffffff;
  f.code[zeroMove] = movSize(0) | 9;
  assert(scan().vendorUsesRtpHeader == dispatch[3]);
  f.code[zeroMove] = 0xd503201f;
  assert(scan().vendorUsesRtpHeader == dispatch[3]);
  f.code[sscTail] = 0xd503201f; // ゼロの代入も外部への末尾分岐もない。
  assert(!scan().vendorUsesRtpHeader);
  f.code[sscTail] = sscBranch;
  f.code[zeroMove] = 0x2a1f03e8;
  f.code[oneMove] = 0x7100041f; // 1 との比較だけでは戻り値とみなさない。
  assert(!scan().vendorUsesRtpHeader);
  f.code[oneMove] = movSize(1) | 8;
  *rtpLabel = 'A';
  slots[10] = f.next();
  assert(!scan().complete());
  slots[10] = parent;
  f.emit(paciasp);
  f.reference("avdt_scb_hdl_setconfig_rej");
  image.executable[0].end = f.next();
  image.constants[0].end = reinterpret_cast<Address>(f.strings + f.bytes);
  const auto ambiguous = scan();
  assert(ambiguous.complete() && !ambiguous.avdtSetconfigRej && ambiguous.avdtSetconfigRsp == rsp);
  f.emit(paciasp);
  f.reference(aac);
  f.reference(aidl);
  image.executable[0].end = f.next();
  image.constants[0].end = reinterpret_cast<Address>(f.strings + f.bytes);
  assert(scan().complete()); // 両方のログだけでは競合しない。
  f.emit(0xb940200a);
  image.executable[0].end = f.next();
  assert(!scan().complete() && scan().aptxAdConflictMask == (1u << 13));
  assert(resolve(image).foundMask == core.foundMask && !resolve(image).conflictMask);
}
}

int main() {
  checkSbcOffloadGate();
  checkSbcSetCodecConfig();
  checkSbcEncoderInit();
  checkBluetoothProperties();
  checkRepeatedVoiceCallsWithDefaultArgument();
  checkLeAudioContextOverride();
  checkLeAudioEncodingMetadata();
  checkLeAudioPreferredMatch();
  checkS26UltraPreferredMatch();
  checkInlineTree(InlinePath::Direct);
  checkInlineTree(InlinePath::Split);
  checkInlineTree(InlinePath::ClearSaved, 0x1c);
  checkInlineTree(InlinePath::SavedMove, 0x1c);
  checkInlineTree(InlinePath::Aligned, 0x44);
  checkInlineTree(InlinePath::Aligned, 0x60);
  checkInlineTree(InlinePath::Aligned, 0x64);
  checkInlineLegacy();
  checkAidl16();
  checkScheduledHal();
  checkPlaybackDiagnostics();
  checkOneUi8PlaybackDiagnostics();
  checkHalFamilies();
  checkSourceRegistration();
  checkSourceSepAdjustFailures();
  checkSourceSepBranches();
  checkSourceRegistrationFailures();
  checkSinkCtor();
  checkSinkCtor(11);
  checkSinkCtor(12);
  checkSinkCtor(10);
  for (auto first : {0xd503245fu, 0xd50324dfu, 0xf800865eu, paciasp, 0xd10103ffu, 0xa9bf7bfdu}) {
    Fixture f;
    f.emit(0xd65f03c0);
    const auto start = f.next();
    f.emit(first);
    f.reference("Disable APTX HD");
    assert(f.scan().supported == start && f.scan().gateMask == 1);
    f.reference("Disable LC3");
    assert(f.scan().gateMask == 9 && f.scan().hasLc3Gate && f.scan().hasAptxHdGate);
    f.emit(paciasp);
    f.reference("Disable APTX HD");
    assert(f.scan().supported == start);
    f.reference("Disable OPUS");
    assert(!f.scan().supported && f.scan().conflictMask == SupportBit);
  }
  for (int gap = 0; gap <= 4; ++gap) {
    Fixture f;
    const auto start = f.next();
    f.emit(0xd503245f);
    f.emit(paciasp);
    f.emit(0xf800865e);
    for (int i = 0; i < 200; ++i) f.emit(0xd503201f);
    f.reference("Disable APTX HD");
    const auto add = f.code[--f.used];
    const auto middle = f.used;
    for (int i = 0; i < gap; ++i) f.emit(0xaa0003e9);
    f.emit(add ^ 1);
    f.reference("Disable OPUS");
    f.emit(paciasp);
    f.reference("OPUS codec disabled, updated priority to %d");
    f.emit(call(f.next(), start));
    f.emit(call(f.next(), f.next() + 4));
    const auto create = f.next();
    f.emit(0xd50324df);
    const auto scan = f.scan();
    if (gap == 4) {
      assert(!scan.supported);
      continue;
    }
    assert(scan.supported == start && scan.create == create);
    assert(scan.hasOpusGate && !scan.hasLhdcv5Gate && scan.gateMask == 5);
    if (gap) {
      f.code[middle] = 0xaa0003e8;
      assert(!f.scan().supported);
    }
  }
  Fixture unrelated;
  unrelated.source();
  unrelated.strings[sizeof("Disable APTX HD")] = '_';
  unrelated.emit(paciasp);
  unrelated.reference("Disable LHDCV5");
  assert(unrelated.scan().supported && !unrelated.scan().hasLhdcv5Gate);
  Fixture outside;
  outside.reference("Disable APTX HD");
  outside.emit(paciasp);
  outside.reference("Disable APTX HD");
  assert(!outside.scan().supported);
  outside.reference("Disable OPUS");
  assert(outside.scan().supported);
  Fixture ambiguous;
  for (int i = 0; i < 2; ++i) {
    ambiguous.emit(paciasp);
    ambiguous.reference("Disable APTX HD");
  }
  assert(!ambiguous.scan().supported && ambiguous.scan().conflictMask == SupportBit);
  Image sample{};
  sample.baseAddress = 0x70000000;
  assert(sample.rva(0x70001234) == 0x1234 && !sample.rva(0));
  assert(!Image{}.rva(0x70001234));
  Fixture both;
  const auto source = both.next();
  both.source();
  const auto sink = both.next();
  both.emit(paciasp);
  both.reference(sinkName);
  assert(!both.scan().sinkSupported);
  both.emit(reject);
  assert(both.scan().sinkSupported == sink);
  both.reference(sinkName);
  assert(both.scan().sinkSupported == sink);
  both.emit(paciasp);
  both.emit(reject);
  both.reference(sinkName);
  assert(!both.scan().sinkSupported);
  assert(both.scan().supported == source);

  Fixture overlap;
  overlap.source();
  overlap.reference(sinkName);
  overlap.emit(reject);
  assert(overlap.scan().supported && !overlap.scan().sinkSupported);

  Fixture split;
  split.reference(sinkName);
  split.emit(reject);
  assert(!split.scan().sinkSupported);
  split.emit(paciasp);
  split.reference(sinkName);
  const auto second = split.next();
  split.emit(paciasp);
  split.emit(reject);
  split.reference("A2DP_IsSinkCodecSupportedSbc");
  assert(!split.scan().sinkSupported);
  split.reference(sinkName);
  // 文字列ポインタを別の出力レジスタに渡しても検出する。
  split.code[split.used - 1] ^= 1;
  assert(split.scan().sinkSupported == second);
  // ADD の入力レジスタが対応しない命令対は参照として扱わない。
  split.code[split.used - 1] ^= 1u << 5;
  assert(!split.scan().sinkSupported);

  Fixture decoder;
  decoder.reference(decoderName);
  assert(!decoder.scan().getDecoder);
  const auto entry = decoder.next();
  decoder.emit(paciasp);
  decoder.emit(0x3940080a);
  decoder.reference("A2DP_GetDecoderInterfaceAac");
  assert(!decoder.scan().getDecoder);
  decoder.reference(decoderName);
  decoder.code[decoder.used - 1] ^= 2;
  assert(decoder.scan().getDecoder == entry);
  decoder.code[decoder.used - 1] ^= 1u << 5;
  assert(!decoder.scan().getDecoder);
  decoder.reference(decoderName);
  decoder.reference(decoderName);
  assert(decoder.scan().getDecoder == entry);
  decoder.emit(paciasp);
  decoder.reference(decoderName);
  assert(!decoder.scan().getDecoder);

  Fixture shared;
  shared.source();
  shared.reference(decoderName);
  assert(shared.scan().supported && !shared.scan().getDecoder);
  shared.emit(paciasp);
  shared.reference(sinkName);
  shared.emit(reject);
  shared.reference(decoderName);
  assert(shared.scan().sinkSupported && !shared.scan().getDecoder);

  Fixture distinct;
  distinct.emit(paciasp);
  distinct.reference(sinkName);
  distinct.emit(reject);
  distinct.reference(decoderName);
  assert(distinct.scan().sinkSupported && !distinct.scan().getDecoder);
  distinct.emit(paciasp);
  distinct.reference(sinkName);
  distinct.emit(reject);
  assert(!distinct.scan().sinkSupported && !distinct.scan().getDecoder);

  Fixture complete;
  complete.source();
  complete.emit(paciasp);
  complete.reference(sinkName);
  complete.emit(reject);
  complete.emit(paciasp);
  complete.reference(decoderName);
  const auto found = complete.scan();
  assert(found.supported && found.sinkSupported && found.getDecoder);
  assert(found.foundMask == (SupportBit | SinkBit | DecoderBit));
  assert(found.gateMask == 7 && !found.conflictMask);
  assert(both.scan().conflictMask == SinkBit);
  assert(decoder.scan().conflictMask == DecoderBit);
  checkDisableCurrentCodec();
  checkAvdtScan();
  checkAdaptiveBounds();
  checkVendorTails();
  checkVendorFallbacks();
  checkAdaptiveSepAndEquals();
  checkPacketTimestamp();
  checkAdaptive();
}
