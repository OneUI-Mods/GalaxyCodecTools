#include "ElfScanner.h"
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
  char strings[512]{};
  alignas(4096) uint32_t code[128]{};
  size_t used = 0, bytes = 0;

  Address next() const { return reinterpret_cast<Address>(code + used); }
  void emit(uint32_t op) { code[used++] = op; }
  void addressPair(Address address, uint32_t reg) {
    const auto pages = static_cast<uint32_t>((address >> 12) - (next() >> 12));
    emit(0x90000000 | reg | ((pages & 3) << 29) | (((pages >> 2) & 0x7ffff) << 5));
    emit(0x91000000 | (reg << 5) | reg | ((address & 4095) << 10));
  }
  void reference(const char *name) {
    addressPair(reinterpret_cast<Address>(strings + bytes), 8);
    std::strcpy(strings + bytes, name);
    bytes += std::strlen(name) + 1;
  }
  void source() {
    emit(paciasp);
    reference("Disable APTX HD");
    reference("Disable LHDCV5");
    reference("Disable OPUS");
  }
  Targets scan() const {
    Image image{};
    image.constants[0] = {reinterpret_cast<Address>(strings), reinterpret_cast<Address>(strings + bytes)};
    image.executable[0] = {reinterpret_cast<Address>(code), next()};
    return resolve(image);
  }
};

uint32_t call(Address pc, Address target) {
  return 0x94000000 | (((target - pc) >> 2) & 0x3ffffff);
}

constexpr uint32_t movSize(uint32_t size) { return 0x52800000 | (size << 5); }

void checkSinkCtor() {
  Fixture f;
  const auto alloc = f.next();
  f.emit(0xd503245f);
  const auto ctor = f.next();
  f.emit(paciasp);
  const auto source = f.next();
  f.source();
  f.emit(paciasp);
  f.reference("OPUS codec disabled, updated priority to {}");
  f.emit(call(f.next(), source));
  f.emit(call(f.next(), f.next() + 4));
  const auto create = f.next();
  const auto createIndex = f.used;
  f.emit(paciasp);
  f.emit(0x71003ebf); // 上限の 15 と比較する。
  f.emit(0x54000088); // 上限を超えた場合の分岐
  auto *table = reinterpret_cast<uint8_t *>(f.strings + f.bytes);
  f.bytes += 16;
  const auto dispatch = f.used;
  f.addressPair(reinterpret_cast<Address>(table), 9);
  f.emit(0x1000008a); // 基準位置を 16 バイト先に置く。
  f.emit(0x3868692b); // 表から 1 バイトを読み出す。
  f.emit(0x8b0b094a); // 4 倍して基準位置に加える。
  f.emit(0xd61f0140); // 計算したアドレスへ分岐する。
  const auto base = f.used;
  std::array<size_t, 3> moves{};
  for (size_t i = 0; i < moves.size(); ++i) {
    table[13 + i] = f.used - base;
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
    assert(found.aacSinkAlloc == alloc && found.aacSinkCtor == ctor);
  };
  const auto rejected = [&] {
    const auto found = f.scan();
    assert(found.create == create);
    assert(!found.aacSinkSize && !found.aacSinkAlloc && !found.aacSinkCtor);
  };
  const auto rejectWord = [&](size_t at, uint32_t op) {
    const auto saved = f.code[at];
    f.code[at] = op;
    rejected();
    f.code[at] = saved;
  };
  detected(0x1e0);
  ++table[14]; // BTI を通らず MOVZ から始まる場合も検出する。
  detected(0x1e0);
  --table[14];
  for (auto i : {0, 2}) {
    rejectWord(moves[i], movSize(0x200));
    const auto at = moves[i] + 1;
    rejectWord(at, call(reinterpret_cast<Address>(f.code + at), source));
  }
  rejectWord(1, 0xd503201f); // コンストラクタ先頭に PACIASP がない。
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
  const auto offset = table[14];
  table[14] = 255;
  rejected();
  table[14] = table[13];
  rejected();
  table[14] = offset;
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
  table[14] = f.used - base;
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
  f.code[dispatch] = 0xd503201f;
  detected(0x1000);
  placeDispatch(0x124);
  rejected();
}
}

int main() {
  checkSinkCtor();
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
}
