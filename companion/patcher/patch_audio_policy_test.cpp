#define PATCHER_TEST 1
#include "patch_audio_policy.cpp"
#include <cassert>
#include <fstream>

namespace {
template<class T> void put(Bytes &data, size_t pos, const T &value) {
  assert(pos + sizeof(T) <= data.size());
  std::memcpy(data.data() + pos, &value, sizeof(T));
}
template<class F> void expectError(F operation) {
  try {
    operation();
    assert(false);
  } catch (const std::runtime_error &) {}
}

constexpr size_t function = 0x1100, symtab = 0x200, rela = 0x480, dynamic = 0x500;
constexpr uint32_t nop = 0xd503201f;
uint32_t movz(unsigned reg, unsigned value) { return 0x52800000 | (value << 5) | reg; }
uint32_t bl(unsigned from, unsigned to) { return 0x94000000 | (((to - from) >> 2) & 0x3ffffff); }

void stub(Bytes &data, size_t at, unsigned off, bool bti) {
  if (bti) {
    put(data, at, 0xd503245fu);
    at += 4;
  }
  // 実行ページから 5 ページ前の GOT を参照する。
  const uint32_t pages = (-5u) & 0x1fffff;
  put(data, at, 0x90000010 | ((pages & 3) << 29) | ((pages >> 2) << 5));
  put(data, at + 4, 0xf9400211 | ((off / 8) << 10));
  put(data, at + 8, 0x91000210 | (off << 10));
  put(data, at + 12, 0xd61f0220u);
}

void muteCall(Bytes &data, unsigned pos, bool local = false) {
  put(data, pos, local ? movz(4, 2000) : 0x2a1f03e2u);
  put(data, pos + 4, local ? movz(2, 0) : movz(4, 2000));
  put(data, pos + 8, nop);
  put(data, pos + 12, bl(pos + 12, local ? 0x1040 : 0x1000));
}
void sleepCall(Bytes &data, unsigned pos, unsigned reg = 8) {
  put(data, pos, movz(reg, 1000));
  put(data, pos + 4, nop);
  put(data, pos + 8, 0x1b007e80 | (reg << 16));
  put(data, pos + 12, bl(pos + 12, 0x1020));
}

Bytes fixture(bool local = false, bool sections = true) {
  Bytes data(0x2000);
  Header h{};
  std::memcpy(h.ident, "\177ELF\002\001\001", 7);
  h.type = 3;
  h.machine = 183;
  h.version = 1;
  h.size = h.phoff = sizeof(Header);
  h.phsize = sizeof(Segment);
  h.phnum = 3;
  if (sections) {
    h.shoff = 0x800;
    h.shsize = sizeof(Section);
    h.shnum = 5;
    h.shstr = 2;
  }
  put(data, 0, h);
  put(data, h.phoff, Segment{1, 6, 0, 0x4000, 0, 0x1000, 0x1000, 4096});
  put(data, h.phoff + sizeof(Segment), Segment{1, 5, 0x1000, 0x9000, 0, 0x1000, 0x1000, 4096});
  put(data, h.phoff + 2 * sizeof(Segment), Segment{2, 6, dynamic, 0x4500, 0, 160, 160, 8});
  unsigned next = 1;
  auto addName = [&](const char *text) {
    const auto start = next;
    std::memcpy(data.data() + 0x300 + start, text, std::strlen(text));
    next += std::strlen(text) + 1;
    return start;
  };
  const auto handler = addName("_ZN7android18AudioPolicyManager24handleDeviceConfigChangeEv");
  const auto mute = addName("_ZN7android18AudioPolicyManager15setStrategyMuteEv");
  const auto sleep = addName("usleep");
  const auto label = addName(".rela.plt");
  put(data, symtab + 24, Symbol{handler, 18, 0, 4, 0x9100, 0x100});
  put(data, symtab + 48, Symbol{mute, 18, 0, uint16_t(local ? 4 : 0), local ? 0x9040u : 0u, 0});
  put(data, symtab + 72, Symbol{sleep, 18, 0, 0, 0, 0});
  put(data, rela, Rela{0x4700, (2ull << 32) | (local ? 0 : 1026), 0});
  put(data, rela + 24, Rela{0x4708, (3ull << 32) | 1026, 0});
  put(data, 0x840, Section{0, 11, 2, 0x4200, symtab, 96, 2, 1, 8, 24});
  put(data, 0x880, Section{0, 3, 2, 0x4300, 0x300, next, 0, 0, 1, 0});
  put(data, 0x8c0, Section{label, 4, 2, 0x4480, rela, 48, 1, 0, 8, 24});
  put(data, 0x900, Section{0, 1, 6, 0x9000, 0x1000, 0x1000, 0, 0, 4, 0});
  const Dynamic tags[] = {{6, 0x4200}, {5, 0x4300}, {10, next}, {11, 24}, {0x6ffffef5, 0x4600},
                          {23, 0x4480}, {2, 48}, {20, 7}, {0, 0}, {0, 0}};
  put(data, dynamic, tags);
  const uint32_t gnuHash[] = {1, 1, 1, 6, 0, 0, 1, 2, 4, 7};
  put(data, 0x600, gnuHash);
  stub(data, 0x1000, 0x700, !local);
  stub(data, 0x1020, 0x708, !local);
  muteCall(data, function, local);
  sleepCall(data, function + 16, local ? 9 : 8);
  return data;
}

void checkPatch(const Bytes &stock, size_t delay, unsigned reg) {
  verify(stock, Check::Compatible);
  expectError([&] { verify(stock, Check::Patched); });
  expectError([&] { verify(stock, Check::Complete); });
  auto expected = stock;
  put(expected, delay, movz(4, 650));
  verify(expected, Check::Patched);
  if (reg) {
    expectError([&] { verify(expected, Check::Complete); });
    auto partial = expected;
    put(expected, function + 16, movz(reg, 200));
    patch(partial);
    assert(partial == expected);
  }
  auto data = stock;
  patch(data);
  assert(data == expected);
  for (auto mode : {Check::Compatible, Check::Patched, Check::Complete}) verify(data, mode);
  patch(data);
  assert(data == expected);
}

void reject(Bytes data) {
  const auto original = data;
  expectError([&] { patch(data); });
  assert(data == original);
  for (auto mode : {Check::Compatible, Check::Patched, Check::Complete})
    expectError([&] { verify(data, mode); });
}

void testPatterns() {
  for (bool sections : {true, false}) {
    checkPatch(fixture(false, sections), function + 4, 8);  // S26 Ultra 型
    checkPatch(fixture(true, sections), function, 9);      // S23 / S24 / S25 型
  }
  auto data = fixture();
  // stp x4, x5, [sp, #-16]! は x4 を保存するだけで、直前の引数の定義を変えない。
  put(data, function + 8, 0xa9bf17e4u);
  checkPatch(data, function + 4, 8);
  // ベースの x4 を更新する stp と、x4 に読み込む ldp は定義を無効にする。
  for (auto op : {0xa9bf1486u, 0xa9ff17e4u, 0xa9ff13e5u}) {
    put(data, function + 8, op);
    reject(data);
  }
  data = fixture();
  auto header = Elf(data).header;
  header.phnum = 2;
  put(data, 0, header);
  checkPatch(data, function + 4, 8);  // .rela.plt の名前で解決
  data = fixture();
  put(data, symtab + 24 + 16, uint64_t{0});
  put(data, symtab + 72, Symbol{Elf(data).symbol(3).name, 18, 0, 4, 0x9020, 4});
  put(data, rela + 24, Rela{});
  put(data, function + 24, 0x1b147d00u);  // mul w0, w8, w20
  checkPatch(data, function + 4, 8);
  for (unsigned value : {1000, 3000}) {
    data = fixture();
    put(data, function + 4, movz(4, value));
    checkPatch(data, function + 4, 8);
  }
  for (unsigned value : {0, 649, 651, 999, 3001, 65535}) {
    data = fixture();
    put(data, function + 4, movz(4, value));
    reject(data);
  }
  for (auto op : {0x14000001u, 0x54000040u, 0xb4000020u, 0x37000020u, 0x94000001u,
                  0xd63f0100u, 0xd65f03c0u}) {
    data = fixture();
    put(data, function + 8, op);
    reject(data);
    data = fixture();
    put(data, function + 20, op);
    checkPatch(data, function + 4, 0);
  }
  for (auto op : {movz(2, 1), movz(4, 500), 0xaa0903e2u}) {
    data = fixture();
    put(data, function + 8, op);
    reject(data);
  }
  data = fixture();
  put(data, function + 20, movz(8, 5));
  checkPatch(data, function + 4, 0);
  data = fixture();
  muteCall(data, function + 48);
  reject(data);
  data = fixture();
  sleepCall(data, function + 48);
  checkPatch(data, function + 4, 0);
  for (auto op : {nop, movz(8, 999), movz(9, 1000), movz(31, 1000)}) {
    data = fixture();
    put(data, function + 16, op);
    checkPatch(data, function + 4, 0);
  }
  data = fixture();
  put(data, function + 28, nop);
  checkPatch(data, function + 4, 0);
  data = fixture();
  put(data, function + 20, movz(20, 1000));  // どちらの入力が係数か不明
  checkPatch(data, function + 4, 0);
  data = fixture();
  put(data, symtab + 24 + 16, uint64_t{12});  // 最初の bl が範囲外
  reject(data);
  data = fixture();
  put(data, symtab + 24 + 16, uint64_t{16});
  checkPatch(data, function + 4, 0);
}

void testBounds() {
  auto data = fixture();
  for (unsigned i = 2; i < 12; ++i) put(data, function + 4 * i, nop);
  put(data, function + 48, bl(function + 48, 0x1000));
  checkPatch(data, function + 4, 0);
  put(data, function + 48, nop);
  put(data, function + 52, bl(function + 52, 0x1000));
  reject(data);

  data = fixture();
  for (unsigned i = 7; i < 12; ++i) put(data, function + 4 * i, nop);
  put(data, function + 48, bl(function + 48, 0x1020));
  checkPatch(data, function + 4, 8);
  put(data, function + 48, nop);
  put(data, function + 52, bl(function + 52, 0x1020));
  checkPatch(data, function + 4, 0);

  // サイズ不明時は 0x4000 バイトより後の同型命令列を拾わない。
  data = fixture();
  data.resize(0x6000);
  put(data, sizeof(Header) + sizeof(Segment), Segment{1, 5, 0x1000, 0x9000, 0, 0x5000, 0x5000, 4096});
  put(data, symtab + 24 + 16, uint64_t{0});
  muteCall(data, function + 0x4000);
  checkPatch(data, function + 4, 8);
  muteCall(data, function + 0x3ff0);
  reject(data);
}

void testElf() {
  for (auto size : {0, 63, 0x200, 0x1120, 0x1fff}) {
    auto data = fixture();
    data.resize(size);
    reject(data);
  }
  for (size_t pos : {0, 4, 5, 18, 52, 54, 58, 62, 0x1008, 0x100c, 0x1010}) {
    auto data = fixture();
    data[pos] ^= 1;
    reject(data);
  }
  auto data = fixture();
  put(data, symtab + 48, Elf(data).symbol(1));
  reject(data);
  data = fixture();
  put(data, symtab + 24 + 16, UINT64_MAX);
  reject(data);
  data = fixture();
  put(data, 0x840 + 40, 99u);
  reject(data);
  data = fixture();
  put(data, rela + 8, (77ull << 32) | 1026);
  reject(data);
  data = fixture();
  put(data, rela + 24, Rela{0x4700, (3ull << 32) | 1026, 0});
  reject(data);
  data = fixture();
  put(data, rela, UINT64_MAX - 7);
  reject(data);
  data = fixture();
  put(data, dynamic + 80, Dynamic{23, UINT64_MAX});
  reject(data);
  data = fixture(false, false);
  put(data, 0x608, UINT32_MAX);
  reject(data);
  data = fixture(false, false);
  put(data, 0x624, 0u);
  std::fill(data.begin() + 0x628, data.begin() + 0x1000, 0);
  reject(data);
}

void testFiles() {
  char directory[] = "/tmp/patch_audio_policy.XXXXXX";
  assert(mkdtemp(directory));
  const auto input = std::string(directory) + "/input", output = std::string(directory) + "/output";
  auto data = fixture();
  auto save = [&] {
    std::ofstream file(input, std::ios::binary);
    assert(file.write(reinterpret_cast<const char *>(data.data()), data.size()));
  };
  save();
  expectError([&] { patchFile(input.c_str(), input.c_str()); });
  assert(!link(input.c_str(), output.c_str()));
  expectError([&] { patchFile(input.c_str(), output.c_str()); });
  assert(!unlink(output.c_str()));
  assert(!mkdir(output.c_str(), 0700));
  expectError([&] { patchFile(input.c_str(), output.c_str()); });
  assert(!rmdir(output.c_str()));
  patchFile(input.c_str(), output.c_str());
  assert(readFile(input.c_str()) == data);
  const auto patched = readFile(output.c_str());
  verify(patched, Check::Complete);
  data = patched;
  save();
  patchFile(input.c_str(), output.c_str());
  assert(readFile(output.c_str()) == patched);
  data[0] = 0;
  save();
  expectError([&] { patchFile(input.c_str(), output.c_str()); });
  assert(readFile(output.c_str()) == patched);
  assert(!unlink(input.c_str()) && !unlink(output.c_str()) && !rmdir(directory));
}
}

int main() {
  testPatterns();
  testBounds();
  testElf();
  testFiles();
}
