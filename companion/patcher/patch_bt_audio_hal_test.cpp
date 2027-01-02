#include "patch_bt_audio_hal.cpp"
#include <cassert>
#include <filesystem>
#include <fstream>

namespace {
template<class T> void put(Bytes &data, size_t offset, T value) {
  assert(offset + sizeof(T) <= data.size());
  std::memcpy(data.data() + offset, &value, sizeof(T));
}

enum class Layout { JumpTable, WithoutSsc, WithSsc };

Bytes fixture(Layout layout, bool stripped) {
  Bytes data(0x2000);
  Header h{};
  std::memcpy(h.ident, "\177ELF\002\001", 6);
  h.machine = 183;
  h.phoff = 64;
  h.phsize = sizeof(Segment);
  h.phnum = 3;
  put(data, 64, Segment{1, 4, 0, 0x1000, 0, 0x1000, 0x1000, 4096});
  put(data, 120, Segment{1, 5, 0x1000, 0x4000, 0, 0x800, 0x800, 4096});
  put(data, 176, Segment{2, 4, 0x500, 0x1500, 0, 80, 80, 8});
  if (!stripped) {
    h.shoff = 0x200;
    h.shsize = sizeof(Section);
    h.shnum = 4;
    put(data, 0x240, Section{0, 11, 0, 0x1300, 0x300, 72, 2, 0, 8, 24});
    put(data, 0x280, Section{0, 3, 0, 0x1400, 0x400, 256, 0, 0, 1, 0});
    put(data, 0x2c0, Section{0, 1, 6, 0x4000, 0x1000, 0x800, 0, 0, 4, 0});
  }
  put(data, 0, h);
  put(data, 0x318, Symbol{1, 0x12, 0, 1, 0x4700, 8});
  std::strcpy(reinterpret_cast<char *>(data.data() + 0x401),
              "_ZN20BluetoothAudioCodecs32IsOffloadCodecConfigurationValid");
  put(data, 0x330, Symbol{128, 0x12, 0, 1, 0x4710, 8});
  std::strcpy(reinterpret_cast<char *>(data.data() + 0x480),
              "_ZN20BluetoothAudioCodecs31IsOffloadAptxConfigurationValid");
  put(data, 0x500, std::array<Dynamic, 5>{{{6, 0x1300}, {5, 0x1400}, {10, 256},
                                          {0x6ffffef5, 0x1600}, {0, 0}}});
  put(data, 0x600, std::array<uint32_t, 9>{1, 1, 1, 0, 0, 0, 1, 2, 1});
  put(data, 0x1700, 0xd503245fu);
  put(data, 0x1704, Elf::branch(0x4704, 0x4100));
  put(data, 0x1710, 0xd503245fu);
  put(data, 0x1714, Elf::branch(0x4714, 0x4500));
  put(data, 0x1500, std::array<uint32_t, 4>{0xd503233f, 0xb9404808, 0x71000d1f, 0xd65f03c0});

  // セッション種別が 2 または 11 のとき、0x4110 で種別をロードする。
  put(data, 0x1100, std::array<uint32_t, 5>{
      0x7100091f, 0x54000060, 0x71002d1f, 0x540002a1, 0xb8410428});
  if (layout == Layout::JumpTable) {
    // S23・S24 の範囲判定、分岐表、間接分岐と bti j。
    put(data, 0x1114, std::array<uint32_t, 10>{
        0x51000508, 0x7100211f, 0x54000268, 0xd503201f, 0x10000009,
        0x1000008a, 0x3868692b, 0x8b0b094a, 0xd61f0140, 0xd503249f});
  } else {
    // S25 は 5、S26 は 7 の比較の後で Opus を判定する。
    put(data, 0x1114, std::array<uint32_t, 10>{
        0x71000d1f, 0x5400008c, 0x7100051f, 0x540000e0, 0x14000011,
        layout == Layout::WithSsc ? 0x71001d1fu : 0x7100151fu,
        0x54000100, 0x7100251f, 0x540001a1, 0xd503201f});
  }
  // 2 本の成功分岐は 0x4180 に合流する。0x4160 の mov はログの引数。
  put(data, 0x113c, std::array<uint32_t, 17>{
      0xaa0103e0, 0x940000f0, 0x36000120, 0x1400000e,
      0xd503249f, 0xaa0103e0, 0x940000eb, 0x37000140, 0x14000003,
      0x52800020, 0x940000e7, 0x2a1f03e0, 0x14000006,
      0xd503249f, 0xaa0103e0, 0x940000e2, 0x3607ff60});
  if (layout == Layout::WithSsc) {
    // S26 の成功分岐はすべて tbz の次の b を使う。
    put(data, 0x1158, 0x36000080u);
    put(data, 0x115c, 0x14000009u);
  }
  put(data, 0x1180, std::array<uint32_t, 11>{
      0x52800020, 0xf94016a8, 0xf85f83a9, 0xeb09011f, 0x54000201,
      0xa9454ff4, 0xa94457f6, 0xa9437bfd, 0x910183ff, 0xd50323bf, 0xd65f03c0});
  return data;
}

void save(const std::string &path, const Bytes &data) {
  std::ofstream file(path, std::ios::binary);
  assert(file.write(reinterpret_cast<const char *>(data.data()), data.size()));
}

Bytes ldacFixture(bool page, bool stripped) {
  auto stock = fixture(Layout::WithSsc, stripped);
  if (!stripped) put(stock, 0x240 + offsetof(Section, size), Address{96});
  put(stock, 0x620, 2u);
  put(stock, 0x624, 1u);
  put(stock, 0x348, Symbol{64, 0x12, 0, 1, 0x4720, 8});
  std::strcpy(reinterpret_cast<char *>(stock.data() + 0x440),
              "_ZN20BluetoothAudioCodecs31IsOffloadLdacConfigurationValid");
  put(stock, 0x1720, 0xd503245fu);
  put(stock, 0x1724, Elf::branch(0x4724, 0x4300));
  put(stock, 0x1300, std::array<uint32_t, 20>{
      0xd503233f, 0xd0000269, 0x9106a129, 0xa9402528, 0xeb09011f, 0x54000120,
      0xd368be8a, 0x3940010b, 0x6b0a017f, 0x540000a0, 0x91000508, 0xeb09011f,
      0x54ffff61, 0xaa0903e8, 0xeb09011f, 0x54000060, 0x52800020, 0x14000002,
      0x2a1f03e0, 0xd65f03c0});
  if (!page) {
    put(stock, 0x1304, 0xd503201fu);
    put(stock, 0x1308, 0x10270869u);
  }
  return stock;
}

void testLdac(const std::string &source, const std::string &result, bool page, bool stripped) {
  auto stock = ldacFixture(page, stripped);
  auto check = [&](const Bytes &data, bool aptxOnly) {
    save(source, data);
    try { patchFile(source.c_str(), nullptr, aptxOnly); }
    catch (const std::runtime_error &) { return false; }
    return true;
  };
  // --is-patched は旧版も検出し、--verify-only は両方の適用を要求する。
  auto old = stock;
  Elf(old).process(false, true);
  assert(!check(stock, true) && !check(stock, false));
  assert(check(old, true) && !check(old, false));
  auto expected = old;
  const auto site = page ? 0x1304 : 0x1308;
  put(expected, site, Elf::LdacWords{0xd368be8a, 0x71000d5f,
      page ? 0x540001e8u : 0x540001c8u, page ? 0x1400000cu : 0x1400000bu});
  for (const auto *input : {&stock, &old, &expected}) {
    save(source, *input);
    patchFile(source.c_str(), result.c_str());
    assert(readFile(source.c_str()) == *input && readFile(result.c_str()) == expected);
    assert(check(expected, true) && check(expected, false));
  }
  for (int i = 0; i < 4; ++i) {
    auto damaged = expected;
    damaged[site + i * 4] ^= 1;
    assert(check(damaged, true) && !check(damaged, false));
  }
  // シンボル欠落・不明な命令列・走査先の不一致では LDAC を変更しない。
  for (int at : {0x348, 0x1724, site, 0x130c, 0x1310, 0x1314, 0x1318, 0x131c,
                 0x1320, 0x1324, 0x1328, 0x132c, 0x1330, 0x1334, 0x1338, 0x133c, 0x1340, 0x134c}) {
    auto unknown = stock;
    put(unknown, at, 0u);
    auto onlyAptx = unknown;
    Elf(onlyAptx).process(false, true);
    Elf(unknown).process(false);
    assert(unknown == onlyAptx && check(unknown, false));
  }
}

// 実機の検証部分と同じ分岐距離を使い、能力コピーは先頭から 160 命令より後に置く。
void putAddress(Bytes &data, Address pc, unsigned reg, Address target, bool page) {
  const uint32_t imm = page ? (target >> 12) - (pc >> 12) : target - (pc + 4);
  const auto adr = 0x10000000u | ((imm & 3) << 29) | (((imm >> 2) & 0x7ffff) << 5) | reg;
  put(data, pc - 0x3000, page ? adr | 0x80000000u : 0xd503201fu);
  put(data, pc - 0x3000 + 4, page ? 0x91000000u | (uint32_t(target & 4095) << 10) | (reg << 5) | reg : adr);
}

void putCopy(Bytes &data, Address pc, bool page, Address cap) {
  const auto at = pc - 0x3000;
  const unsigned parent = page ? 22 : 19;
  put(data, at - 16, 0x91004000u | (parent << 5));
  putAddress(data, pc - 12, 1, cap, page);
  put(data, at - 4, page ? 0xd503201fu : 0xb900a808u | (parent << 5));
  put(data, at, 0x80000000u | Elf::branch(pc, 0x5600));
  put(data, at + 4, 0xd503201fu);
  put(data, at + (page ? 8 : 4), (page ? 0xb900881fu : 0xb900a81fu) | (parent << 5));
}

Bytes sbcFixture(bool page, bool stripped, unsigned reg) {
  auto data = ldacFixture(page, stripped);
  data.resize(0x3000);
  put(data, 120, Segment{1, 5, 0x1000, 0x4000, 0, 0x1800, 0x1800, 4096});
  if (!stripped) {
    put(data, 0x240 + offsetof(Section, size), Address{144});
    put(data, 0x280, Section{0, 3, 0, 0x1800, 0x800, 512, 0, 0, 1, 0});
    put(data, 0x2c0 + offsetof(Section, size), Address{0x1800});
  }
  std::memcpy(data.data() + 0x800, data.data() + 0x400, 256);
  put(data, 0x510, Dynamic{5, 0x1800});
  put(data, 0x520, Dynamic{10, 512});
  put(data, 0x624, std::array<uint32_t, 3>{2, 2, 1});
  put(data, 0x360, Symbol{256, 0x12, 0, 1, 0x4730, 8});
  put(data, 0x378, Symbol{320, 0x12, 0, 1, 0x4740, 8});
  std::strcpy(reinterpret_cast<char *>(data.data() + 0x900),
              "_ZN20BluetoothAudioCodecs30IsOffloadSbcConfigurationValid");
  std::strcpy(reinterpret_cast<char *>(data.data() + 0x940),
              "_ZN20BluetoothAudioCodecs31GetA2dpOffloadCodecCapabilities");
  put(data, 0x1730, 0xd503245fu);
  put(data, 0x1734, Elf::branch(0x4734, 0x4a00));
  put(data, 0x1740, 0xd503245fu);
  put(data, 0x1744, Elf::branch(0x4744, 0x5000));
  for (auto at = 0x1a00; at < 0x2600; at += 4) put(data, at, 0xd503201fu);
  put(data, 0x1a00, 0xd503233fu);
  put(data, 0x1a28, 0xaa0003e0u | reg);
  put(data, 0x1a34, 0xb9404808u);
  put(data, 0x1a38, 0x340003a8u);
  const Address cap = stripped ? 0x7c070 : 0x1a00;
  putAddress(data, 0x4aac, reg == 28 ? 27 : 28, cap, page);
  put(data, 0x1ab4, 0xb9400801u | (reg << 5));
  for (unsigned i = 0; i < 5; ++i)
    put(data, 0x1abc + 4 * i, (0x39403002u + i * 1025) | (reg << 5));
  if (page) {
    put(data, 0x1ad0, 0xb9401407u | (reg << 5));
    put(data, 0x1ad4, 0xb9401808u | (reg << 5));
  } else put(data, 0x1ad0, 0x2942a007u | (reg << 5));
  put(data, 0x1c00, 0x5400006bu);
  put(data, 0x1c04, 0x52800020u);
  put(data, 0x1c08, 0x14000007u);
  put(data, 0x1c0c, 0x94000100u);
  put(data, 0x1c20, 0x2a1f03e0u);
  put(data, 0x1c24, 0xf94016a8u);
  put(data, 0x1c50, 0xd65f03c0u);
  put(data, 0x2000, 0xd503233fu);
  putCopy(data, 0x528c, page, cap);
  put(data, 0x2510, 0xd65f03c0u);
  put(data, 0x2600, 0xd503233fu);
  put(data, 0x2604, 0xa9be7bfdu);
  put(data, 0x2610, 0xd65f03c0u);
  return data;
}

bool accepts(Bytes data, bool verify = true, bool sbc = false) {
  try { Elf(data).process(verify, false, sbc); }
  catch (const std::runtime_error &) { return false; }
  return true;
}

void testScheduledTag() {
  auto stock = fixture(Layout::WithSsc, false);
  // SM-S942N の ldr w8 / mov x19, x0 / cmp w8, #3 / b.ne。
  put(stock, 0x1504, std::array<uint32_t, 4>{0xb9404808, 0xaa0003f3, 0x71000d1f, 0x54000541});
  auto patched = stock;
  Elf(patched).process(false);
  assert(accepts(patched));
  // 分岐、呼び出し、復帰、同じレジスタへの書き込み、未知の命令は越えない。
  for (auto op : {0x14000001u, 0x94000001u, 0x54000021u, 0x34000029u, 0xb5000029u,
                  0x36000029u, 0x37000029u, 0xd61f0120u, 0xd63f0120u, 0xd65f03c0u,
                  0xd65f0bffu, 0x2a0003e8u, 0xaa0003e8u, 0x91000508u, 0xb9400008u,
                  0xf9400008u, 0xa9402009u, 0xf8408509u, 0x52800068u, 0xffffffffu}) {
    auto bad = stock;
    put(bad, 0x1508, op);
    assert(!accepts(bad, false));
    bad = patched;
    put(bad, 0x1508, op);
    assert(!accepts(bad));
  }
  auto bad = stock;
  put(bad, 0x1500, 0x54000021u);
  assert(!accepts(bad, false));
  // レジスタ番号を変えても 4 命令目までは許可し、5 命令目と別レジスタの比較は拒否する。
  put(stock, 0x1504, std::array<uint32_t, 6>{
      0xb9404809, 0xaa0003f3, 0xd503201f, 0x910003fd, 0x71000d3f, 0x71000d3f});
  assert(accepts(stock, false));
  put(stock, 0x1514, 0xd503201fu);
  assert(!accepts(stock, false));
  put(stock, 0x1514, 0x71000d1fu);
  assert(!accepts(stock, false));
}

enum class ExynosLayout { A55, S24, S26 };

void testExynos(ExynosLayout layout) {
  auto stock = sbcFixture(true, false, 19);
  putAddress(stock, 0x5280, 1, 0x1a00, false);
  put(stock, 0x2294, 0xd503201fu);
  // 置換範囲より後ろの最小・最大ビットプール参照は、同じ能力テーブルの +0x90 を指す。
  putAddress(stock, 0x4be4, 10, 0x1a90, true);
  put(stock, 0x1bec, std::array<uint32_t, 6>{
      0xb940014b, 0x6b09017f, 0x540000cc, 0xb9400549, 0x6b08013f, 0x5400006b});
  if (layout == ExynosLayout::A55) {
    // SM-A556B はシンボルが本体を指し、最初の ret は先頭から 0x2a0 バイト先。
    put(stock, 0x360, Symbol{256, 0x12, 0, 1, 0x4a00, 0x340});
    put(stock, 0x1a00, 0xd101c3ffu);
    put(stock, 0x1c50, 0xd503201fu);
    put(stock, 0x1ca0, 0xd65f03c0u);
    // 破棄処理の前に x26 に保存し、合流後に x0 へ移す。
    put(stock, 0x225c, std::array<uint32_t, 9>{
        0xb9415a68, 0x9103027a, 0x3100051f, 0x540000a0, 0xf8687aa8,
        0x910003e0, 0xaa1a03e1, 0xd63f0100, 0xaa1a03e0});
    put(stock, 0x2288, 0xb9015a76u);
    put(stock, 0x2290, 0xb9015a7fu);
  } else {
    // S24 と S26 は同じ 0x50 バイトフレームを使い、認証付き復帰の長さが異なる。
    put(stock, 0x1704, Elf::branch(0x4704, 0x40e8));
    put(stock, 0x10e8, std::array<uint32_t, 10>{
        0xd503233f, 0xd10143ff, 0xa9027bfd, 0xa90357f6, 0xa9044ff4,
        0x910083fd, 0x39400008, 0x7100091f, 0x7a4b1904, 0x540002a1});
    put(stock, 0x1180, std::array<uint32_t, 5>{
        0x52800020, 0xa9444ff4, 0xa94357f6, 0xa9427bfd, 0x910143ff});
    put(stock, 0x1508, std::array<uint32_t, 3>{0xaa0003f3, 0x71000d1f, 0x54000541});
    if (layout == ExynosLayout::S24) {
      put(stock, 0x1194, std::array<uint32_t, 2>{0xd50323bf, 0xd65f03c0});
      // SEH の破棄処理は x0 に sp + 8、コピー処理は x0 に x26 を渡す。
      put(stock, 0x2258, std::array<uint32_t, 10>{
          0xd503249f, 0xb9415b88, 0x9103039a, 0x3100051f, 0x540000a0,
          0xf8687a88, 0x910023e0, 0xaa1a03e1, 0xd63f0100, 0xaa1a03e0});
      put(stock, 0x2288, 0xb9015b95u);
      put(stock, 0x2290, 0xb9015b9fu);
    } else {
      put(stock, 0x1194, 0xd65f0bffu);
      put(stock, 0x1c50, 0xd65f0bffu);
      put(stock, 0x2510, 0xd65f0bffu);
      put(stock, 0x227c, 0x91030280u);
      put(stock, 0x2288, 0xb9015a95u);
      put(stock, 0x2290, 0xb9015a9fu);
    }
  }
  // LDAC の整列用 nop と空ベクタ判定の飛び先を一緒に変更する。
  std::memmove(stock.data() + 0x1320, stock.data() + 0x131c, 13 * 4);
  put(stock, 0x1314, 0x54000140u);
  put(stock, 0x131c, 0xd503201fu);
  auto patched = stock;
  assert(Elf(patched).process(false) == 0x5600);
  assert(Elf(patched).process(true, false, true) == 0x5600);
  assert(Elf(patched).code(0x4110) == 0x140005bc);
  assert(Elf(patched).code(0x4aac) == 0xb9400a68);
  assert(Elf(patched).code(0x528c) == 0x94000165);
  const Elf::LdacWords expected{0xd368be8a, 0x71000d5f, 0x54000208, 0x1400000d};
  assert(Elf(patched).read<Elf::LdacWords>(0x1304) == expected);
  const auto once = patched;
  Elf(patched).process(false);
  assert(patched == once);

  if (layout != ExynosLayout::A55) {
    // 保存・復元の各命令が壊れた場合は、初回適用、検証、再適用のすべてで拒否する。
    auto reject = [&](int at, auto value) {
      auto bad = stock;
      put(bad, at, value);
      assert(!accepts(bad, false));
      bad = patched;
      put(bad, at, value);
      assert(!accepts(bad) && !accepts(bad, true, true) && !accepts(bad, false));
    };
    for (int at : {0x10e8, 0x10ec, 0x10f0, 0x10f4, 0x10f8, 0x1104, 0x1108, 0x110c,
                   0x1180, 0x1184, 0x1188, 0x118c, 0x1190, 0x1194})
      reject(at, Elf(stock).read<uint32_t>(at) ^ 1u);
    reject(0x1184, 0xf94016a8u);  // カナリア読み出しへのすり替え
    reject(0x1194, 0xd65f03c0u);  // 認証なしで復帰
    if (layout == ExynosLayout::S24) {
      reject(0x1198, 0xd65f03c1u);
      reject(0x1194, std::array<uint32_t, 3>{0xd503201f, 0xd50323bf, 0xd65f03c0});
    } else {
      reject(0x1194, std::array<uint32_t, 2>{0xd503201f, 0xd65f0bff});
    }
  }

  // 能力の参照元・引数・タグ・関数境界のどれかが違えば SBC の両側を残す。
  auto skipSbc = [&](Bytes data) {
    const auto before = data;
    assert(Elf(data).process(false) == 0 && accepts(data) && !accepts(data, true, true));
    assert(std::equal(data.begin() + 0x1a00, data.begin() + 0x2514, before.begin() + 0x1a00));
  };
  auto rejectArguments = [&](int at, uint32_t op) {
    auto bad = stock;
    put(bad, at, op);
    skipSbc(bad);
    bad = patched;
    put(bad, at, op);
    assert(!accepts(bad) && !accepts(bad, true, true) && !accepts(bad, false));
  };
  const auto parent = Elf(stock).code(0x5290) & 0x3e0;
  rejectArguments(0x227c, 0x91004000u | parent);
  rejectArguments(0x1be8, Elf(stock).code(0x4be8) ^ 0x400u);
  rejectArguments(0x1be8, 0xd503201fu);
  for (auto at : {0x227c, 0x2280, 0x2284, 0x2288, 0x2290}) {
    rejectArguments(at, Elf(stock).read<uint32_t>(at) ^ 0x400u);
    rejectArguments(at, 0u);
  }
  if (layout == ExynosLayout::A55) {
    auto shortSymbol = stock;
    put(shortSymbol, 0x360 + offsetof(Symbol, size), Address{0x2a0});
    skipSbc(shortSymbol);
  }
  if (layout != ExynosLayout::S26) {
    for (int at = 0x225c; at <= 0x2278; at += 4) rejectArguments(at, 0u);
  }
  if (layout == ExynosLayout::S24) {
    // bti j、関数表、スタック位置、コピー先、タグ保存元を別の有効な命令に差し替える。
    rejectArguments(0x2258, 0xd503201fu);
    rejectArguments(0x226c, 0xf8687aa8u);
    rejectArguments(0x2270, 0x910003e0u);
    rejectArguments(0x2270, 0x910043e0u);
    rejectArguments(0x227c, 0x91030380u);
    rejectArguments(0x2288, 0xb9015b96u);
  }
  auto wrongBranch = stock;
  put(wrongBranch, 0x1314, 0x54000120u);
  assert(Elf(wrongBranch).process(false) == 0x5600 && Elf(wrongBranch).code(0x4304) == 0xd0000269);
}

int verifyCli(std::string option, std::string path) {
  char command[] = "audio-hal";
  char *args[] = {command, option.data(), path.data()};
  return run_patch_bt_audio_hal(3, args);
}

// 元のロードで更新される xM と wN 以外のレジスタが全経路で保存されることを調べる。
void testPaths(Bytes &data, unsigned n, unsigned m) {
  Elf elf(data);
  for (unsigned codec : {0, 7, 8, 9}) {
    for (unsigned tag : {0, 3, 4, 5}) {
      std::array<Address, 31> regs{};
      for (size_t i = 0; i < regs.size(); ++i) regs[i] = 0x123400000000ull + i;
      const auto before = regs;
      Address pc = 0x4800;
      bool equal = false, loadedTag = false;
      for (unsigned steps = 0; pc >= 0x4800 && pc < 0x4820; ++steps) {
        assert(steps < 8);
        const auto op = elf.code(pc);
        const unsigned dest = op & 31, base = (op >> 5) & 31;
        if ((op & 0xfffffc00) == 0xb8410400) {
          assert(pc == 0x4800 && dest == n && base == m);
          regs[dest] = codec;
          regs[base] += 16;
        } else if ((op & 0xffc0001f) == 0x7100001f) {
          equal = regs.at(base) == ((op >> 10) & 0xfff);
        } else if ((op & 0xff00001e) == 0x54000000) {
          if (equal != bool(op & 1)) {
            pc = Elf::destination(pc, op >> 5, 19);
            continue;
          }
        } else if ((op & 0xffc00000) == 0xb9400000) {
          assert(regs.at(base) + ((op >> 10) & 0xfff) * 4 == before[m] + 16 + 0x48);
          regs.at(dest) = tag;
          loadedTag = true;
        } else if ((op & 0xffe00000) == 0x52800000) {
          regs.at(dest) = (op >> 5) & 0xffff;
        } else {
          assert(Elf::isBranch(op));
          pc = Elf::destination(pc, op, 26);
          continue;
        }
        pc += 4;
      }
      const bool accepted = codec == 8 && tag == 4;
      assert(loadedTag == (codec == 8));
      assert(pc == (accepted ? 0x4180 : 0x4114));
      assert(regs[n] == (accepted ? tag : codec) && regs[m] == before[m] + 16);
      for (unsigned i = 0; i < regs.size(); ++i)
        if (i != n && i != m) assert(regs[i] == before[i]);
    }
  }
}

void testFiles(const std::string &source, const std::string &result) {
  const auto data = fixture(Layout::JumpTable, false);
  save(source, data);
  auto reject = [](const std::string &input, const std::string &output) {
    try { patchFile(input.c_str(), output.c_str()); assert(false); }
    catch (const std::runtime_error &) {}
  };
  reject(source, source);
  assert(!link(source.c_str(), result.c_str()));
  reject(source, result);
  assert(!unlink(result.c_str()));
  assert(!symlink(source.c_str(), result.c_str()));
  reject(source, result);
  assert(!unlink(result.c_str()));
  assert(!mkdir(result.c_str(), 0700));
  reject(source, result);
  reject(result, source);
  assert(!rmdir(result.c_str()));
  // 未知のオプションと同名の有効な入力が実在しても、出力を作らない。
  const auto previous = std::filesystem::current_path();
  std::filesystem::current_path(std::filesystem::path(source).parent_path());
  save("--unknown", data);
  assert(verifyCli("--unknown", result) != 0 && !std::filesystem::exists(result));
  assert(!unlink("--unknown"));
  std::filesystem::current_path(previous);
  assert(readFile(source.c_str()) == data);
}

void testSbc(const std::string &source, const std::string &result, bool page, bool stripped) {
  const auto reg = page ? 28u : 19u;
  const auto stock = sbcFixture(page, stripped, reg);
  auto aptx = stock;
  Elf(aptx).process(false, true);
  auto old = aptx;
  put(old, page ? 0x1304 : 0x1308, Elf::LdacWords{0xd368be8a, 0x71000d5f,
      page ? 0x540001e8u : 0x540001c8u, page ? 0x1400000cu : 0x1400000bu});
  for (const auto &legacy : {aptx, old}) {
    save(source, legacy);
    assert(verifyCli("--is-patched", source) == 0);
    assert(!accepts(legacy) && !accepts(legacy, true, true));
  }
  // 別途アセンブルした全命令を比較し、期待値に生成側のエンコーダーを使わない。
  SbcValidator validator{
      0xb9400a68, 0x52958889, 0x6b09011f, 0x54000080, 0x52977009, 0x6b09011f, 0x54000a41,
      0x39403268, 0x51000508, 0x71000d1f, 0x540009c8, 0x39403668, 0x51001108, 0x7100311f,
      0x54000948, 0x7200051f, 0x54000901, 0x39403a68, 0x7100111f, 0x54000060, 0x7100211f,
      0x54000861, 0x39403e68, 0x7100051f, 0x54000808, 0x39404268, 0x51004108, 0x7100411f,
      0x54000788, 0x7200091f, 0x54000741, 0x2942a668, 0x7100091f, 0x540006eb, 0x6b09011f,
      0x540006ac, 0x7103e93f, 0x5400066c, 0x14000030};
  for (auto i : {0, 7, 11, 17, 22, 25, 31}) validator[i] += (reg - 19) << 5;
  constexpr SbcCapHelper helper{
      0xd102c3ff, 0xa90a7bfd, 0x10000369, 0x9100212a, 0xa9002be9, 0xf9000bea,
      0x91001149, 0xa901a7ea, 0xf90017e9, 0x9100112a, 0xa9032be9, 0xf90023ea,
      0x91000949, 0xa904a7ea, 0xf9002fe9, 0x9100092a, 0xa9062be9, 0xf9003bea,
      0x91000d49, 0xa907a7ea, 0xf90047e9, 0x52800049, 0x52801f4a, 0x29122be9,
      0x910003e1, 0x97ffff5f, 0xa94a7bfd, 0x9102c3ff, 0xd65f03c0, 44100, 48000,
      0x01030204, 0x100c0804, 0x00010408, 0x00201810, 0};
  auto expected = old;
  put(expected, 0x1aac, validator);
  put(expected, 0x228c, 0x94000165u);
  put(expected, 0x2820, helper);
  put(expected, 120 + offsetof(Segment, filesz), Address{0x18b0});
  put(expected, 120 + offsetof(Segment, memsz), Address{0x18b0});
  // SBC 適用済みの旧版も検証時はそのまま認識し、書き出す際は新形式に統一する。
  auto legacy = expected;
  put(legacy, 0x2800, Trampoline{0xb8410428, 0x7100211f, 0x540000a1, 0xb9404829,
                                 0x7100113f, 0x54000041, 0x17fffa5a, 0x17fffa3e});
  assert(accepts(legacy, true, true));
  for (const auto &input : {stock, aptx, old, expected, legacy}) {
    save(source, input);
    patchFile(source.c_str(), result.c_str());
    assert(readFile(source.c_str()) == input && readFile(result.c_str()) == expected);
    for (auto option : {"--verify-only", "--is-patched", "--verify-sbc"})
      assert(verifyCli(option, result) == 0);
  }

  // 検証関数と呼び出し命令、ヘルパー内の分岐、定数、末尾のゼロを独立に壊す。
  auto reject = [&](const Bytes &bad) {
    assert(!accepts(bad) && !accepts(bad, true, true) && !accepts(bad, false));
  };
  for (const auto &[begin, count] : {std::pair{0x1aac, 39}, {0x228c, 1}, {0x2820, 36}}) {
    for (int i = 0; i < count; ++i) {
      for (int bit = 0; bit < 32; ++bit) {
        auto bad = expected;
        bad[begin + i * 4 + bit / 8] ^= 1u << (bit % 8);
        reject(bad);
      }
    }
  }
  for (auto at : {0x360, 0x378, 0x1a28, 0x1a34, 0x1a38, 0x1c04, 0x1c08, 0x1c20, 0x227c,
                  0x2284, page ? 0x2294 : 0x2290, 0x2600}) {
    auto bad = expected;
    put(bad, at, 0u);
    reject(bad);
  }
  auto damagedLdac = expected;
  damagedLdac[page ? 0x1304 : 0x1308] ^= 1;
  reject(damagedLdac);
  for (Address size : {0x1820, 0x1824, 0x18ac, 0x18b4}) {
    auto partial = expected;
    put(partial, 120 + offsetof(Segment, filesz), size);
    put(partial, 120 + offsetof(Segment, memsz), size);
    reject(partial);
  }
  auto partial = old;
  put(partial, 0x1aac, validator);
  reject(partial);
  partial[0x1aac] ^= 1;
  reject(partial);
  auto wrongCopy = expected;
  put(wrongCopy, 0x2884, 0x97ffff60u);
  reject(wrongCopy);
  put(wrongCopy, 0x2884, 0x80000000u | Elf::branch(0x5884, 0x4a00));
  reject(wrongCopy);

  // 未知の純正レイアウトでは、SBC の片側だけを書き換えない。
  auto skip = [&](Bytes data) {
    put(data, 0x348, Symbol{});
    auto onlyAptx = data;
    Elf(onlyAptx).process(false, true);
    Elf(data).process(false);
    assert(data == onlyAptx && accepts(data) && !accepts(data, true, true));
  };
  for (auto at : {0x360, 0x378, 0x1a28, 0x1a34, 0x1a38, 0x1ab0, 0x1ab4, 0x1abc, 0x1ac0,
                  0x1ac4, 0x1ac8, 0x1acc, 0x1ad0, 0x1c00, 0x1c04, 0x1c08, 0x1c20, 0x1c50,
                  0x227c, 0x2284, 0x228c, page ? 0x2294 : 0x2290}) {
    auto unknown = stock;
    put(unknown, at, 0u);
    skip(unknown);
  }
  auto mismatch = stock;
  putAddress(mismatch, 0x5280, 1, stripped ? 0x7c078 : 0x1a08, page);
  skip(mismatch);
  // Snapdragon は末尾の比較の前にスタックから最大値を再ロードする。
  auto retained = stock;
  putAddress(retained, 0x4be0, 8, (stripped ? 0x7c070 : 0x1a00) + 0x90, true);
  put(retained, 0x1be8, std::array<uint32_t, 7>{
      0xb9400109, 0x6b19013f, 0x540000ec, 0xb9400508, 0xb94007e9, 0x6b09011f, 0x5400006b});
  assert(Elf(retained).process(false) == 0x5600 && accepts(retained, true, true));
  putAddress(retained, 0x5280, 1, stripped ? 0x7c078 : 0x1a08, page);
  reject(retained);
  auto duplicate = stock;
  putCopy(duplicate, 0x5300, page, stripped ? 0x7c070 : 0x1a00);
  skip(duplicate);
  // 別の能力を参照する呼び出しは、旧版からの更新後も元のまま残る。
  auto other = stock;
  putCopy(other, 0x5300, !page, 0x1b00);
  Elf(other).process(false);
  assert(accepts(other, true, true) && Elf(other).code(0x5300) == 0x940000c0);
  auto canary = stock;
  put(canary, 0x1c08, 0xf94016a8u);
  Elf(canary).process(false);
  assert(accepts(canary, true, true));
  auto indirect = stock;
  put(indirect, 0x2600, std::array<uint32_t, 4>{0x90000010, 0xf9400211, 0x91000210, 0xd61f0220});
  assert(Elf(indirect).process(false) == 0x5600);
  assert(Elf(indirect).process(true, false, true) == 0x5600);
  indirect[0x260c] ^= 1;
  reject(indirect);
  // 39 語ちょうどのときも最後の b が成功位置を指す。1 語不足なら変更しない。
  for (unsigned count : {38, 39}) {
    auto narrow = sbcFixture(page, stripped, 23);
    const auto ok = 0x1aac + count * 4;
    put(narrow, ok - 4, 0x5400006bu);
    put(narrow, ok, std::array<uint32_t, 4>{0x52800020, 0x14000002, 0x2a1f03e0, 0xd65f03c0});
    if (count == 38) skip(narrow);
    else {
      Elf(narrow).process(false);
      assert(accepts(narrow, true, true) && Elf(narrow).code(0x4aac + 38 * 4) == 0x14000001);
    }
  }
  auto outside = stock;
  put(outside, 0x2200, 0xd65f03c0u);
  skip(outside);
  for (unsigned name : {256, 320}) {
    auto ambiguous = stock;
    put(ambiguous, 0x390, Symbol{name, 0x12, 0, 1, 0x4750, 8});
    if (!stripped) put(ambiguous, 0x240 + offsetof(Section, size), Address{168});
    put(ambiguous, 0x62c, 2u);
    put(ambiguous, 0x630, 1u);
    skip(ambiguous);
  }
  // 旧版の末尾から先も、ページ境界、他のマッピング、使用済みバイトを越えない。
  auto fallback = [&](Bytes input) {
    save(source, input);
    assert(!accepts(input, false, true));
    patchFile(source.c_str(), result.c_str());
    auto output = readFile(result.c_str());
    assert(accepts(output) && !accepts(output, true, true));
    assert(Elf(output).code(0x4300 + (page ? 4 : 8)) == 0xd368be8a);
    assert(Elf(output).code(0x4aac) == Elf(input).code(0x4aac));
    assert(Elf(output).code(0x528c) == Elf(input).code(0x528c));
    assert(std::equal(input.begin() + 0x2820, input.end(), output.begin() + 0x2820));
    auto again = output;
    Elf(again).process(false);
    assert(again == output);
  };
  for (auto input : {stock, old}) {
    input[0x28af] = 1;
    fallback(input);
  }
  for (const auto &input : {stock, old, expected}) {
    for (bool memory : {false, true}) {
      auto overlap = input;
      put(overlap, 232, Segment{1, 4, memory ? 0x2900u : 0x28a8u, memory ? 0x58a8u : 0x6900u, 0, 8, 8, 4096});
      put(overlap, offsetof(Header, phnum), uint16_t{4});
      if (input == expected) reject(overlap); else fallback(overlap);
    }
    if (!stripped) {
      auto overlap = input;
      put(overlap, 0x2c0 + offsetof(Section, size), Address{0x1824});
      reject(overlap);
    }
  }
  auto boundary = stock;
  boundary.resize(0x3100);
  put(boundary, 120, Segment{1, 5, 0x1000, 0x4000, 0, 0x1f60, 0x1f60, 4096});
  auto minimal = stock;
  minimal.resize(0x2820);
  fallback(minimal);
  // ページ境界まで 32 バイト以上、176 バイト未満しか残っていない。
  assert(Elf(boundary).process(false) == 0 && accepts(boundary) && !accepts(boundary, true, true));
}

void testWriteAll() {
  const Bytes data{0, 1, 2, 0xff};
  assert(!writeAll(-1, data));

  // パイプへの書き込み自体は成功しても、同期できなければ失敗として扱う。
  int fds[2];
  assert(pipe(fds) == 0);
  assert(!writeAll(fds[1], data));
  assert(close(fds[1]) == 0);
  Bytes received(data.size());
  assert(read(fds[0], received.data(), received.size()) == ssize_t(received.size()));
  assert(received == data);
  assert(close(fds[0]) == 0);
}
}

int main() {
  testWriteAll();
  testScheduledTag();
  for (auto layout : {ExynosLayout::A55, ExynosLayout::S24, ExynosLayout::S26})
    testExynos(layout);
  char temp[] = "/tmp/hal-test.XXXXXX";
  assert(mkdtemp(temp));
  std::string source = std::string(temp) + "/stock", result = std::string(temp) + "/patched";
  testFiles(source, result);
  for (bool page : {false, true})
    for (bool stripped : {false, true}) {
      testLdac(source, result, page, stripped);
      testSbc(source, result, page, stripped);
    }
  for (const auto layout : {Layout::JumpTable, Layout::WithoutSsc, Layout::WithSsc}) {
    for (bool stripped : {false, true}) {
      const auto data = fixture(layout, stripped);
      save(source, data);
      patchFile(source.c_str(), result.c_str());
      assert(readFile(source.c_str()) == data);
      const auto patched = readFile(result.c_str());

      // ヘッダーのサイズ 2 項目、元の 1 命令と末尾の 8 命令以外は全バイト不変。
      auto expected = data;
      put(expected, 120 + offsetof(Segment, filesz), Address{0x820});
      put(expected, 120 + offsetof(Segment, memsz), Address{0x820});
      put(expected, 0x1110, 0x140001bcu);
      put(expected, 0x1800, Trampoline{0xb8410428, 0x7100211f, 0x540000a1, 0xb9404828,
                                       0x7100111f, 0x54ffcb60, 0x52800108, 0x17fffe3e});
      assert(patched == expected);
      patchFile(result.c_str(), nullptr);
      testPaths(expected, 8, 1);
      auto legacy = expected;
      put(legacy, 0x1800, Trampoline{0xb8410428, 0x7100211f, 0x540000a1, 0xb9404829,
                                     0x7100113f, 0x54000041, 0x17fffe5a, 0x17fffe3e});
      save(source, legacy);
      assert(verifyCli("--is-patched", source) == 0 && accepts(legacy));
      patchFile(source.c_str(), result.c_str());
      assert(readFile(result.c_str()) == patched);

      // 失敗時には入力も既存の出力も変更しない。
      auto reject = [&](const Bytes &bad, bool verifyOnly = false) {
        save(source, bad);
        bool failed = false;
        try { patchFile(source.c_str(), verifyOnly ? nullptr : result.c_str()); }
        catch (const std::runtime_error &) { failed = true; }
        assert(failed && readFile(source.c_str()) == bad && readFile(result.c_str()) == patched);
      };
      reject(data, true);
      reject(Bytes{1, 2, 3});
      auto shortFile = data;
      shortFile.resize(0x181f);
      reject(shortFile);
      auto overlap = data;
      put(overlap, 64 + 3 * sizeof(Segment), Segment{1, 4, 0x1810, 0x6810, 0, 16, 16, 4096});
      put(overlap, offsetof(Header, phnum), uint16_t{4});
      reject(overlap);
      auto page = data;
      page.resize(0x2100);
      put(page, 120, Segment{1, 5, 0x1000, 0x4000, 0, 0xff0, 0xff0, 4096});
      reject(page);
      if (!stripped) {
        for (auto bad : {data, patched}) {
          put(bad, 0x2c0 + offsetof(Section, size), Address{0x810});
          reject(bad);
          reject(bad, true);
        }
      }

      // 比較の欠損・レジスタ不一致・別の分岐先・重複ロード・不正なタグ位置。
      for (auto at : {0, 18, 0x406, 0x1100, 0x1104, 0x1108, 0x110c, 0x1111,
                      0x1180, 0x1185, 0x11a8, 0x1505, 0x1508, 0x1800, 0x181f}) {
        auto bad = data;
        bad[at] ^= 4;
        reject(bad);
      }
      auto duplicate = data;
      put(duplicate, 0x1114, 0xb8410428u);
      reject(duplicate);
      auto mismatch = data;
      put(mismatch, 0x1108, 0x71002d3fu);
      reject(mismatch);
      auto clobber = data;
      put(clobber, 0x1188, 0x2a1f03e0u);
      reject(clobber);
      put(clobber, 0x1188, 0x94000001u);
      reject(clobber);
      auto ambiguous = data;
      put(ambiguous, 0x1148, Elf::branch(0x4148, 0x4160));
      reject(ambiguous);
      auto noBranch = data;
      put(noBranch, 0x1148, 0xd503201fu);
      put(noBranch, 0x1158, 0xd503201fu);
      reject(noBranch);
      auto outside = noBranch;
      put(outside, 0x1148, Elf::branch(0x4148, 0x41ac));
      put(outside, 0x11ac, std::array<uint32_t, 3>{0x52800020, 0xf94016a8, 0xd65f03c0});
      reject(outside);
      if (layout != Layout::WithSsc) {
        auto onlyTbnz = data;
        put(onlyTbnz, 0x1148, 0xd503201fu);
        Elf(onlyTbnz).process(false);
        Elf(onlyTbnz).process(true);
      }

      // 元命令・比較・タグ読み出し・復帰先のどの命令が壊れても再適用しない。
      for (auto at : {0x1110, 0x1180, 0x1505, 0x1800, 0x1804, 0x1808, 0x180c,
                      0x1810, 0x1814, 0x1818, 0x181c}) {
        auto bad = patched;
        bad[at] ^= 1;
        reject(bad, true);
        reject(bad);
      }
      auto wrongEnd = patched;
      put(wrongEnd, 120 + offsetof(Segment, filesz), Address{0x824});
      put(wrongEnd, 120 + offsetof(Segment, memsz), Address{0x824});
      reject(wrongEnd, true);
      reject(wrongEnd);
      auto oldPatch = patched;
      put(oldPatch, 0x1110, 0xb8410428u);
      put(oldPatch, 0x1130, Elf::branch(0x4130, 0x4800));
      reject(oldPatch, true);
      reject(oldPatch);

      // WZR、SP、書き戻し先との重複を拒否する。
      for (auto op : {0xb841043fu, 0xb84107e8u, 0xb8410508u}) {
        auto bad = data;
        put(bad, 0x1110, op);
        reject(bad);
      }
      // w9 と w10 が両方使われている場合にも別のレジスタを壊さない。
      for (auto op : {0xb8410429u, 0xb8410528u, 0xb841052au, 0xb8410549u}) {
        auto changed = data;
        put(changed, 0x1110, op);
        Elf(changed).process(false);
        Elf(changed).process(true);
        testPaths(changed, op & 31, (op >> 5) & 31);
        if (op == 0xb8410429u) {
          auto alternate = changed;
          put(alternate, 0x1800, Trampoline{op, 0x7100213f, 0x540000a1, 0xb940482a,
                                            0x7100115f, 0x54000041, 0x17fffe5a, 0x17fffe3e});
          assert(accepts(alternate));
          Elf(alternate).process(false);
          assert(alternate == changed);
          alternate = legacy;
          alternate[0x1818] ^= 1;
          assert(!accepts(alternate) && !accepts(alternate, false));
        }
      }
      // aptX の個別シンボルを公開しない構成でも主関数を検証する。
      auto noAptx = data;
      put(noAptx, 0x330, Symbol{});
      Elf(noAptx).process(false);
      Elf(noAptx).process(true);
    }
  }
  std::remove(source.c_str());
  std::remove(result.c_str());
  rmdir(temp);
  return 0;
}
