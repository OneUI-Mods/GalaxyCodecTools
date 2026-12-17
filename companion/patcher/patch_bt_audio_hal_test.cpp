#define PATCHER_TEST
#include "patch_bt_audio_hal.cpp"
#include <cassert>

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

void testLdac(const std::string &source, const std::string &result, bool page, bool stripped) {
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
  char temp[] = "/tmp/hal-test.XXXXXX";
  assert(mkdtemp(temp));
  std::string source = std::string(temp) + "/stock", result = std::string(temp) + "/patched";
  for (bool page : {false, true})
    for (bool stripped : {false, true}) testLdac(source, result, page, stripped);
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
      put(expected, 0x1800, Trampoline{0xb8410428, 0x7100211f, 0x540000a1, 0xb9404829,
                                       0x7100113f, 0x54000041, 0x17fffe5a, 0x17fffe3e});
      assert(patched == expected);
      patchFile(result.c_str(), nullptr);
      patchFile(result.c_str(), result.c_str());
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

      // WZR、SP、書き戻し先との重複、作業レジスタとの衝突を拒否する。
      for (auto op : {0xb841043fu, 0xb84107e8u, 0xb8410508u, 0xb841052au, 0xb8410549u}) {
        auto bad = data;
        put(bad, 0x1110, op);
        reject(bad);
      }
      for (auto op : {0xb8410429u, 0xb8410528u}) {
        auto changed = data;
        put(changed, 0x1110, op);
        Elf(changed).process(false);
        Elf(changed).process(true);
        assert(Elf(changed).code(0x4800) == op);
        assert(Elf(changed).code(0x4804) == (op == 0xb8410429 ? 0x7100213f : 0x7100211f));
        assert(Elf(changed).code(0x480c) == (op == 0xb8410429 ? 0xb940482a : 0xb940492a));
        assert(Elf(changed).code(0x4810) == 0x7100115f);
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
