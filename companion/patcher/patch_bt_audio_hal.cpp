#include <algorithm>
#include <array>
#include <bit>
#include <cerrno>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <fstream>
#include <stdexcept>
#include <string>
#include <string_view>
#include <unistd.h>
#include <vector>

namespace {
using Bytes = std::vector<uint8_t>;
using Address = uint64_t;
static_assert(std::endian::native == std::endian::little);

// macOS でも同じ形式で検証するため、必要な ELF64 の項目だけを定義する。
struct Header {
  uint8_t ident[16];
  uint16_t type, machine;
  uint32_t version;
  Address entry, phoff, shoff;
  uint32_t flags;
  uint16_t size, phsize, phnum, shsize, shnum, shstr;
};
struct Segment {
  uint32_t type, flags;
  Address offset, va, physical, filesz, memsz, align;
};
struct Section {
  uint32_t name, type;
  Address flags, va, offset, size;
  uint32_t link, info;
  Address alignment, entsize;
};
struct Symbol {
  uint32_t name;
  uint8_t info, other;
  uint16_t section;
  Address value, size;
};
struct Dynamic { Address tag, value; };
struct Validators { Address codec, aptx, ldac; };
constexpr unsigned tagOff = 0x48;
using Trampoline = std::array<uint32_t, 8>;
static_assert(sizeof(Trampoline) == 32);
static_assert(sizeof(Header) == 64 && sizeof(Segment) == 56 && sizeof(Section) == 64 &&
              sizeof(Symbol) == 24);

void require(bool ok, const char *reason = "ELF の範囲外です") {
  if (!ok) throw std::runtime_error(reason);
}

struct Elf {
  Bytes &bytes;
  Header header;
  std::vector<Segment> segments;

  void check(Address offset, Address size) const {
    require(offset <= bytes.size() && size <= bytes.size() - offset);
  }
  template<class T> T read(Address offset) const {
    check(offset, sizeof(T));
    T value;
    std::memcpy(&value, bytes.data() + offset, sizeof(value));
    return value;
  }
  template<class T> void write(Address offset, const T &value) {
    check(offset, sizeof(T));
    std::memcpy(bytes.data() + offset, &value, sizeof(value));
  }
  explicit Elf(Bytes &data) : bytes(data), header(read<Header>(0)) {
    require(!std::memcmp(header.ident, "\177ELF\002\001", 6) && header.machine == 183 &&
            header.phsize == sizeof(Segment) && header.phnum, "AArch64 ELF64 ではありません");
    check(header.phoff, header.phnum * sizeof(Segment));
    if (header.shnum) {
      require(header.shsize == sizeof(Section));
      check(header.shoff, header.shnum * sizeof(Section));
    }
    for (unsigned i = 0; i < header.phnum; ++i) {
      auto s = read<Segment>(header.phoff + i * sizeof(Segment));
      check(s.offset, s.filesz);
      require(s.va <= UINT64_MAX - s.memsz && (s.type != 1 || s.memsz >= s.filesz));
      segments.push_back(s);
    }
  }

  size_t load(Address va, Address count, bool executable = false) const {
    for (size_t i = 0; i < segments.size(); ++i) {
      const auto &s = segments[i];
      if (s.type == 1 && (!executable || (s.flags & 1)) && va >= s.va &&
          va - s.va < s.filesz && count <= s.filesz - (va - s.va)) return i;
    }
    throw std::runtime_error("対象アドレスをマップできません");
  }
  Address offset(Address va, Address count, bool executable = false) const {
    const auto &s = segments[load(va, count, executable)];
    return s.offset + (va - s.va);
  }
  Section section(unsigned i) const {
    require(i < header.shnum);
    return read<Section>(header.shoff + i * sizeof(Section));
  }
  Validators symbols(Address table, Address count, Address strings, Address length) const {
    require(count <= bytes.size() / sizeof(Symbol));
    check(table, count * sizeof(Symbol));
    check(strings, length);
    Validators found{};
    bool ambiguousLdac = false;
    for (Address i = 0; i < count; ++i) {
      auto sym = read<Symbol>(table + i * sizeof(Symbol));
      if (!sym.section || !sym.value || !sym.name || !(sym.info >> 4)) continue;
      require(sym.name < length);
      const auto *name = reinterpret_cast<const char *>(bytes.data() + strings + sym.name);
      auto end = static_cast<const char *>(std::memchr(name, 0, length - sym.name));
      require(end != nullptr);
      const std::string_view text(name, end - name);
      if (text.find("BluetoothAudioCodecs") == text.npos) continue;
      Address *entry = nullptr;
      if (text.find("IsOffloadCodecConfigurationValid") != text.npos) entry = &found.codec;
      else if (text.find("IsOffloadAptxConfigurationValid") != text.npos) entry = &found.aptx;
      else if (text.find("IsOffloadLdacConfigurationValid") != text.npos) {
        if ((sym.value & 3) || (found.ldac && found.ldac != sym.value)) ambiguousLdac = true;
        found.ldac = sym.value;
        continue;
      } else continue;
      require(!(sym.value & 3) && (!*entry || *entry == sym.value),
              "検証関数のアドレスを一意に特定できません");
      *entry = sym.value;
    }
    require(found.codec, "対象シンボルがありません");
    if (ambiguousLdac) found.ldac = 0;
    return found;
  }

  // GNU ハッシュの最後のバケットから終端ビットまで進んでシンボル数を求める。
  Validators dynamicSymbols(const Segment &s) const {
    Address sym = 0, str = 0, size = 0, hash = 0;
    for (Address i = 0; i + sizeof(Dynamic) <= s.filesz; i += sizeof(Dynamic)) {
      const auto [tag, value] = read<Dynamic>(s.offset + i);
      if (!tag) break;
      if (tag == 6) sym = value;
      if (tag == 5) str = value;
      if (tag == 10) size = value;
      if (tag == 11) require(value == sizeof(Symbol));
      if (tag == 0x6ffffef5) hash = value;
    }
    require(sym && str && hash, "動的シンボル情報が不足しています");
    auto h = offset(hash, 16);
    const Address buckets = read<uint32_t>(h), first = read<uint32_t>(h + 4);
    const Address base = 16 + Address(read<uint32_t>(h + 8)) * 8;
    offset(hash, base + buckets * 4);
    Address last = 0;
    for (Address i = 0; i < buckets; ++i)
      last = std::max<Address>(last, read<uint32_t>(h + base + 4 * i));
    require(last && last >= first);
    const auto &segment = segments[load(hash, 16)];
    Address chain = h + base + 4 * (buckets + last - first);
    for (;;) {
      require(chain + 4 <= segment.offset + segment.filesz);
      ++last;
      if (read<uint32_t>(chain) & 1) break;
      chain += 4;
    }
    if (!size) {
      const auto &strings = segments[load(str, 1)];
      size = strings.filesz - (str - strings.va);
    }
    return symbols(offset(sym, last * sizeof(Symbol)), last, offset(str, size), size);
  }
  Validators validators() const {
    for (unsigned i = 0; i < header.shnum; ++i) {
      auto table = section(i);
      if (table.type != 11) continue;
      auto strings = section(table.link);
      require(strings.type == 3 && table.entsize == sizeof(Symbol) && !(table.size % sizeof(Symbol)));
      return symbols(table.offset, table.size / sizeof(Symbol), strings.offset, strings.size);
    }
    for (const auto &s : segments)
      if (s.type == 2) return dynamicSymbols(s);
    throw std::runtime_error("動的シンボル表がありません");
  }

  uint32_t code(Address va) const { return read<uint32_t>(offset(va, 4, true)); }

  static Address destination(Address pc, uint32_t imm, unsigned bits) {
    const uint32_t sign = 1u << (bits - 1);
    const int64_t delta = (int64_t((imm & (2 * sign - 1)) ^ sign) - sign) * 4;
    require(delta < 0 ? pc >= Address(-delta) : pc <= UINT64_MAX - Address(delta));
    return pc + delta;
  }
  static uint32_t branch(Address pc, Address target) {
    require(!(target & 3) && (target > pc ? target - pc < 0x8000000 : pc - target <= 0x8000000),
            "分岐先が遠すぎます");
    return 0x14000000 | (((target - pc) >> 2) & 0x3ffffff);
  }

  static bool isBranch(uint32_t op) { return (op & 0xfc000000) == 0x14000000; }
  static bool isCodecLoad(uint32_t op) { return (op & 0xfffffc00) == 0xb8410400; }

  Address functionBody(Address entry) const {
    // 公開シンボルが「bti c / b 本体」の場合は分岐先を調べる。
    load(entry, 8, true);
    if (code(entry) == 0xd503245f && isBranch(code(entry + 4)))
      return destination(entry + 4, code(entry + 4), 26);
    return entry;
  }

  void checkTag(Address entry) const {
    const auto body = functionBody(entry);
    const auto &s = segments[load(body, 8, true)];
    const auto end = s.va + s.filesz;
    // aptX 検証関数の最初の ldr wN, [x0, #即値] とタグ値 3 の比較を照合する。
    for (auto pc = body; pc - body < 16 * 4 && end - pc >= 8; pc += 4) {
      const auto op = code(pc);
      if ((op & 0xffc003e0) == 0xb9400000) {
        const auto reg = op & 31;
        require(reg != 31 && ((op >> 10) & 0xfff) * 4 == tagOff &&
                code(pc + 4) == (0x71000c1f | (reg << 5)),
                "aptX のタグ位置または比較命令が一致しません");
        return;
      }
      if ((op & 0x7c000000) == 0x14000000 || op == 0xd65f03c0) break;
    }
    throw std::runtime_error("aptX のタグ読み出しが見つかりません");
  }

  Address firstReturn(Address body, Address end) const {
    // 最初の ret で打ち切り、後続のログ処理や隣の関数を探索に含めない。
    for (auto pc = body; pc - body < 160 * 4 && end - pc >= 4; pc += 4) {
      const auto op = code(pc);
      if (op == 0xd65f03c0) return pc;
      if (pc != body && (op == 0xd503233f || op == 0xd503245f)) break;
    }
    throw std::runtime_error("検証関数の復帰命令が見つかりません");
  }

  Address patchSite(Address body, Address ret, Address end) const {
    Address patch = 0;
    for (auto pc = body; pc < ret; pc += 4) {
      const auto op = code(pc);
      // 同じレジスタで SessionType の 2 と 11 を判定し、両経路がここで合流する。
      if (ret - pc > 16 && (op & 0xfffffc1f) == 0x7100081f &&
          code(pc + 4) == 0x54000060 && code(pc + 8) == (0x71002c1f | (op & 0x3e0)) &&
          (code(pc + 12) & 0xff00001f) == 0x54000001) {
        const auto skip = destination(pc + 12, code(pc + 12) >> 5, 19);
        require(!patch && ((op >> 5) & 31) != 31 && skip > pc + 16 && skip < ret,
                "セッション種別の分岐が不正または複数あります");
        patch = pc + 16;
      }
      if (pc == patch) continue;
      require(!isCodecLoad(op), "コーデック種別の読み出し位置が不正です");
      // 旧版が Opus の比較から末尾へ分岐している場合は二重に適用しない。
      if (isBranch(op) && end >= sizeof(Trampoline))
        require(destination(pc, op, 26) != end - sizeof(Trampoline),
                "別の位置に既存のパッチがあります");
    }
    require(patch && (isCodecLoad(code(patch)) || isBranch(code(patch))),
            "セッション種別判定直後のコーデック種別読み出しが見つかりません");
    return patch;
  }

  Address success(Address patch, Address ret) const {
    Address found = 0;
    for (auto pc = patch + 4; pc < ret; pc += 4) {
      const auto op = code(pc);
      // bl の戻り値を tbnz で直接判定する型と、tbz で失敗を除いて b で進む型。
      if ((op & 0xfc000000) != 0x94000000 && op != 0xd503249f) continue;
      auto jump = pc + 4;
      const bool tbz = (code(jump) & 0xfff8001f) == 0x36000000;
      if (tbz) jump += 4;
      const auto test = code(jump);
      Address target;
      if (!tbz && (test & 0xfff8001f) == 0x37000000)
        target = destination(jump, test >> 5, 14);
      else if (isBranch(test))
        target = destination(jump, test, 26);
      else continue;
      if (target <= patch || target >= ret || code(target) != 0x52800020) continue;
      require(!found || found == target, "成功分岐の行き先が複数あります");
      found = target;
    }
    // 成功値を設定した直後にスタックカナリアを読み、レジスタを復元して戻る。
    require(found && ret - found <= 16 * 4 && (code(found + 4) & 0xfffffc00) == 0xf9401400,
            "成功時の復帰位置がありません");
    for (auto pc = found + 4; pc < ret; pc += 4) {
      const auto op = code(pc);
      // ログ呼び出しや戻り値の上書きを伴う経路を成功と誤認しない。
      if ((op & 0xff00001f) == 0x54000001) continue;  // カナリア不一致時の b.ne
      require((op & 0x1c000000) != 0x14000000 || op == 0xd50323bf,
              "成功時の復帰経路に予期しない分岐があります");
      require((op & 31) != 0,
              "成功時の復帰命令列が不正です");
    }
    return found;
  }

  Address slack(size_t index, bool patched) const {
    auto s = segments[index];
    // 検証時も拡張前の境界に戻して、同じページ内の未使用領域かを調べる。
    if (patched) {
      require(s.filesz > sizeof(Trampoline) && s.filesz == s.memsz,
              "拡張済みの実行セグメントが不正です");
      s.filesz -= sizeof(Trampoline);
      s.memsz = s.filesz;
    }
    const auto end = s.offset + s.filesz;
    const auto start = (end + 3) & ~Address{3};
    check(start, sizeof(Trampoline));
    const auto size = start + sizeof(Trampoline) - s.offset;
    require(s.memsz == s.filesz && size <= ((s.filesz + 4095) & ~Address{4095}) &&
            s.va <= UINT64_MAX - size && ((s.va + s.filesz - 1) >> 12) == ((s.va + size - 1) >> 12),
            "実行ページの余白が不足しています");
    auto separate = [&](Address at, Address length) {
      check(at, length);
      require(!length || at >= start + sizeof(Trampoline) || at + length <= end, "余白が使用されています");
    };
    separate(0, sizeof(Header));
    separate(header.phoff, header.phnum * sizeof(Segment));
    separate(header.shoff, header.shnum * sizeof(Section));
    for (size_t i = 0; i < segments.size(); ++i) {
      if (i == index) continue;
      const auto &other = segments[i];
      separate(other.offset, other.filesz);
      if (other.type == 1)
        require(other.va >= s.va + size || other.va + other.memsz <= s.va + s.filesz);
    }
    for (unsigned i = 0; i < header.shnum; ++i) {
      auto sh = section(i);
      if (sh.type != 8) separate(sh.offset, sh.size);
    }
    if (patched) {
      require(start == end, "既存の分岐先が整列していません");
    } else {
      require(std::all_of(bytes.begin() + start, bytes.begin() + start + sizeof(Trampoline),
                          [](uint8_t b) { return !b; }), "余白がゼロではありません");
    }
    return start;
  }

  using LdacWords = std::array<uint32_t, 4>;
  struct LdacPatch {
    Address site{};
    LdacWords words{};
    bool patched{};
  };

  // 置換後も残る品質の抽出命令を起点に、ベクタ走査のレジスタと全分岐を照合する。
  LdacPatch findLdac(Address entry) const {
    const auto body = functionBody(entry);
    const auto &segment = segments[load(body, 4, true)];
    const auto ret = firstReturn(body, segment.va + segment.filesz);
    LdacPatch found{};
    for (auto pc = body; pc < ret && ret - pc >= 44; pc += 4) {
      const auto extract = code(pc);
      if (pc - body < 16 || (extract & 0xfffffc00) != 0xd368bc00) continue;
      const auto dst = extract & 31, src = (extract >> 5) & 31;
      const auto ldrb = code(pc + 4), begin = (ldrb >> 5) & 31, byte = ldrb & 31;
      const auto end = (code(pc + 20) >> 16) & 31;
      const auto cmp = 0xeb00001fu | (end << 16) | (begin << 5);
      const auto failure = code(pc + 36);
      if (src == 31 || dst == 31 || begin == 31 || end == 31 || byte == 31 ||
          begin == end || begin == dst || end == dst || byte == dst || byte == begin || byte == end ||
          src == begin || src == end || (ldrb & 0xfffffc00) != 0x39400000 ||
          code(pc + 8) != (0x6b00001fu | (dst << 16) | (byte << 5)) ||
          code(pc + 12) != 0x540000a0 ||
          code(pc + 16) != (0x91000400u | (begin << 5) | begin) ||
          code(pc + 20) != cmp || code(pc + 24) != 0x54ffff61 ||
          code(pc + 28) != (0xaa0003e0u | (end << 16) | begin) ||
          code(pc + 32) != cmp || (failure & 0xff00001f) != 0x54000000 ||
          code(pc + 40) != 0x52800020) continue;
      const auto fail = destination(pc + 36, failure >> 5, 19);
      const auto success = pc + 40;
      if (fail <= success || fail >= ret) continue;

      // adrp + add 形式では空ベクタ判定の b.eq が置換範囲の直後に残る。
      const bool page = code(pc - 4) == 0x54000120 &&
                        (code(pc - 16) & 0x9f000000) != 0x10000000;
      if (page && pc - body < 20) continue;
      const auto site = pc - (page ? 20 : 16);
      const auto before = read<LdacWords>(offset(site, 16, true));
      const auto base = before[0] & 31;
      const bool address = page
          ? (before[0] & 0x9f000000) == 0x90000000 &&
            (before[1] & 0xffc003ff) == (0x91000000u | (base << 5) | base)
          : (before[0] & 0x9f000000) == 0x10000000;
      const bool stock = address && base != 31 && base != src &&
          code(pc - 12) == (0xa9400000u | (end << 10) | (base << 5) | begin) &&
          code(pc - 8) == cmp && code(pc - 4) == 0x54000120;
      const auto imm19 = uint32_t((fail - (site + 8)) >> 2);
      const LdacWords words{extract, 0x71000c1fu | (dst << 5),
                            0x54000008u | ((imm19 & 0x7ffff) << 5), branch(site + 12, success)};
      // 既存パッチの一命令だけが壊れた場合も、未知の純正実装として通過させない。
      if (!stock) {
        unsigned matches = 0;
        for (size_t i = 0; i < words.size(); ++i) matches += before[i] == words[i];
        if (matches < 3) continue;
      }
      if (found.site) return {};
      found = {site, words, !stock};
    }
    return found;
  }

  void process(bool verifyOnly, bool aptxOnly = false) {
    const auto entries = validators();
    processAptx(entries, verifyOnly);
    if (aptxOnly || !entries.ldac) return;
    LdacPatch patch;
    try {
      patch = findLdac(entries.ldac);
    } catch (const std::runtime_error &) {
      // 未知の LDAC 実装では従来の aptX Adaptive だけを適用する。
      return;
    }
    if (!patch.site) return;
    const auto at = offset(patch.site, sizeof(patch.words), true);
    if (patch.patched) {
      require(read<LdacWords>(at) == patch.words, "既存の LDAC パッチが一致しません");
      return;
    }
    require(!verifyOnly, "LDAC パッチが適用されていません");
    write(at, patch.words);
  }

  void processAptx(const Validators &entries, bool verifyOnly) {
    if (entries.aptx) checkTag(entries.aptx);
    const auto body = functionBody(entries.codec);
    const auto index = load(body, 16, true);
    auto s = segments[index];
    const auto end = s.va + s.filesz;
    const auto ret = firstReturn(body, end);
    const auto patch = patchSite(body, ret, end);
    const bool patched = isBranch(code(patch));
    require(patched || !verifyOnly, "パッチが適用されていません");
    const auto start = slack(index, patched);
    const auto va = s.va + (start - s.offset);
    const auto jump = branch(patch, va);
    require(va > ret && (!patched || code(patch) == jump), "実行セグメント末尾への分岐が不正です");

    const auto orig = patched ? read<uint32_t>(start) : code(patch);
    require(isCodecLoad(orig), "元のコーデック種別読み出し命令が一致しません");
    const auto n = orig & 31;
    const auto m = (orig >> 5) & 31;
    const unsigned scratch = n == 9 || m == 9 ? 10 : 9;
    require(n < 31 && m < 31 && m != n && m != scratch && n != scratch,
            "レジスタを確定できません");
    const auto target = success(patch, ret);
    // 元のロードで xM を config まで進め、種別 8 かつタグ 4 の場合だけ成功へ進む。
    // それ以外は元の分岐表または比較列の先頭に戻す。
    const Trampoline words{
        orig, 0x7100201fu | (n << 5), 0x540000a1,
        0xb9400000u | ((tagOff / 4) << 10) | (m << 5) | scratch,
        0x7100101fu | (scratch << 5), 0x54000041,
        branch(va + 24, target), branch(va + 28, patch + 4)};
    if (patched) {
      require(read<Trampoline>(start) == words, "既存のトランポリンが一致しません");
      return;
    }
    write(offset(patch, 4, true), jump);
    write(start, words);
    // セクションの境界は変更せず、ローダーが参照する実行セグメントのみ拡張する。
    s.filesz = s.memsz = start + sizeof(Trampoline) - s.offset;
    write(header.phoff + index * sizeof(Segment), s);
  }
};

Bytes readFile(const char *path) {
  std::ifstream file(path, std::ios::binary | std::ios::ate);
  auto length = file.tellg();
  require(length > 0 && length <= 256 * 1024 * 1024, "ファイルを読み込めません");
  Bytes data(static_cast<size_t>(length));
  require(bool(file.seekg(0).read(reinterpret_cast<char *>(data.data()), length)));
  return data;
}

bool writeAll(int fd, const Bytes &data) {
  size_t offset = 0;
  while (offset < data.size()) {
    const auto written = ::write(fd, data.data() + offset, data.size() - offset);
    if (written < 0 && errno == EINTR) continue;
    if (written <= 0) return false;
    offset += static_cast<size_t>(written);
  }
  while (::fsync(fd) != 0) {
    if (errno != EINTR) return false;
  }
  return true;
}

void patchFile(const char *input, const char *output, bool aptxOnly = false) {
  auto data = readFile(input);
  Elf(data).process(!output, aptxOnly);
  if (!output) return;
  std::string temp = std::string(output) + ".XXXXXX";
  int fd = mkstemp(temp.data());
  require(fd >= 0, "一時ファイルを作成できません");
  const bool written = writeAll(fd, data);
  const auto closed = close(fd);
  try {
    require(written && !closed, "書き込みまたは同期に失敗しました");
    auto check = readFile(temp.c_str());
    require(check == data);
    Elf(check).process(true);
    require(!std::rename(temp.c_str(), output), "置換に失敗しました");
  } catch (...) {
    std::remove(temp.c_str());
    throw;
  }
}
}

#ifndef PATCHER_TEST
int run_patch_bt_audio_hal(int argc, char **argv) {
  if (argc != 3) {
    std::fprintf(stderr, "使い方：codec_patcher audio-hal <入力.so> <出力.so> または codec_patcher audio-hal (--verify-only | --is-patched) <入力.so>\n");
    return 2;
  }
  try {
    if (std::string_view(argv[1]) == "--verify-only") patchFile(argv[2], nullptr);
    else if (std::string_view(argv[1]) == "--is-patched") patchFile(argv[2], nullptr, true);
    else patchFile(argv[1], argv[2]);
    return 0;
  } catch (const std::exception &error) {
    std::fprintf(stderr, "%s\n", error.what());
    return 1;
  }
}
#endif
