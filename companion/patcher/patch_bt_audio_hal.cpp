#include <algorithm>
#include <array>
#include <bit>
#include <cerrno>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <memory>
#include <stdexcept>
#include <string>
#include <string_view>
#include <sys/stat.h>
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
struct Validators { Address codec, aptx, ldac, sbc, caps, sbcSize; };
constexpr unsigned tagOff = 0x48;
using Trampoline = std::array<uint32_t, 8>;
using SbcValidator = std::array<uint32_t, 39>;
using SbcCapHelper = std::array<uint32_t, 36>;
constexpr Address fullSize = sizeof(Trampoline) + sizeof(SbcCapHelper);
constexpr unsigned copyIndex = 25;
static_assert(sizeof(Trampoline) == 32 && sizeof(SbcValidator) == 156 && fullSize == 176);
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
    // 任意機能の候補が複数ある場合は、その機能だけを除外する。
    auto optional = [](Address &entry, Address value) {
      if ((value & 3) || (entry && entry != value)) entry = UINT64_MAX;
      else entry = value;
    };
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
      else {
        if (text.find("IsOffloadLdacConfigurationValid") != text.npos) optional(found.ldac, sym.value);
        if ((sym.info & 15) != 2 || (sym.other & 3) == 1 || (sym.other & 3) == 2) continue;
        if (text.find("IsOffloadSbcConfigurationValid") != text.npos) {
          optional(found.sbc, sym.value);
          found.sbcSize = sym.size;
        }
        if (text.find("GetA2dpOffloadCodecCapabilities") != text.npos) optional(found.caps, sym.value);
        continue;
      }
      require(!(sym.value & 3) && (!*entry || *entry == sym.value),
              "検証関数のアドレスを一意に特定できません");
      *entry = sym.value;
    }
    require(found.codec, "対象シンボルがありません");
    for (auto entry : {&found.ldac, &found.sbc, &found.caps})
      if (*entry == UINT64_MAX) *entry = 0;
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

  static Address destination(Address pc, uint32_t imm, unsigned bits, unsigned scale = 4) {
    const uint32_t sign = 1u << (bits - 1);
    const int64_t delta = (int64_t((imm & (2 * sign - 1)) ^ sign) - sign) * scale;
    require(delta < 0 ? pc >= Address(-delta) : pc <= UINT64_MAX - Address(delta));
    return pc + delta;
  }
  static uint32_t branch(Address pc, Address target) {
    require(!(target & 3) && (target > pc ? target - pc < 0x8000000 : pc - target <= 0x8000000),
            "分岐先が遠すぎます");
    return 0x14000000 | (((target - pc) >> 2) & 0x3ffffff);
  }

  static bool isBranch(uint32_t op) { return (op & 0xfc000000) == 0x14000000; }
  static bool isCall(uint32_t op) { return (op & 0xfc000000) == 0x94000000; }
  static uint32_t call(Address pc, Address target) { return branch(pc, target) | 0x80000000u; }
  static bool isCodecLoad(uint32_t op) { return (op & 0xfffffc00) == 0xb8410400; }

  Address functionBody(Address entry) const {
    // 公開シンボルが「bti c / b 本体」の場合は分岐先を調べる。
    load(entry, 8, true);
    if (code(entry) == 0xd503245f && isBranch(code(entry + 4)))
      return destination(entry + 4, code(entry + 4), 26);
    return entry;
  }

  static bool preservesTag(uint32_t op, unsigned reg) {
    // 書き込み先を特定できる命令だけを許す。分岐・復帰・書き戻し付きロードなどは通さない。
    if (op == 0xd503201f) return true;
    if ((op & 31) == reg) return false;
    return (op & 0x7fe0ffe0) == 0x2a0003e0 ||  // レジスタ間の mov
           (op & 0x7f800000) == 0x52800000 ||  // 即値の movz
           (op & 0x1f000000) == 0x10000000 ||  // adr、adrp
           (op & 0x3f800000) == 0x11000000 ||  // フラグを変えない即値の add、sub
           (op & 0xbfc00000) == 0xb9400000;    // 書き戻しのない ldr w、ldr x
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
        if (reg != 31 && ((op >> 10) & 0xfff) * 4 == tagOff) {
          // Exynos 2600 ではタグの読み出しと比較の間に mov x19, x0 が入る。
          for (unsigned delta = 4; delta <= 16 && end - pc >= delta + 4; delta += 4) {
            const auto next = code(pc + delta);
            if (next == (0x71000c1f | (reg << 5))) return;
            if (!preservesTag(next, reg)) break;
          }
        }
        throw std::runtime_error("aptX のタグ位置または比較命令が一致しません");
      }
      // 読み出し前も分岐・復帰を越えない。プロローグのシステム命令は除く。
      if ((op & 0x1c000000) == 0x14000000 && (op >> 24) != 0xd5) break;
    }
    throw std::runtime_error("aptX のタグ読み出しが見つかりません");
  }

  Address firstReturn(Address body, Address end, unsigned limit = 160, bool capabilities = false) const {
    // 最初の ret または retaa で打ち切り、後続のログ処理や隣の関数を探索に含めない。
    for (auto pc = body; pc - body < limit * 4 && end - pc >= 4; pc += 4) {
      const auto op = code(pc);
      if (op == 0xd65f03c0) return pc;
      if (op == 0xd65f0bff) {
        require(code(body) == 0xd503233f, "retaa に対応する paciasp がありません");
        return pc;
      }
      if (pc != body && (op == 0xd503233f || op == 0xd503245f) &&
          !(pc == body + 4 && code(body) == 0xd503245f && op == 0xd503233f)) break;
      // 能力一覧の生成関数は大きく、復帰命令が探索範囲を越える場合がある。
      if (capabilities && pc - body == (limit - 1) * 4) return pc + 4;
    }
    throw std::runtime_error("検証関数の復帰命令が見つかりません");
  }

  Address patchSite(Address body, Address ret, Address end) const {
    Address patch = 0;
    for (auto pc = body; pc < ret; pc += 4) {
      const auto op = code(pc);
      // 同じレジスタで SessionType の 2 と 11 を判定し、両経路がここで合流する。
      if (ret - pc > 12 && (op & 0xfffffc1f) == 0x7100081f) {
        const auto reg = op & 0x3e0;
        // ccmp wN, #11, #4, ne は、種別が 2 なら Z を立て、それ以外なら 11 と比較する。
        const bool combined = code(pc + 4) == (0x7a4b1804 | reg);
        const auto jump = pc + (combined ? 8 : 12);
        if ((combined || (ret - pc > 16 && code(pc + 4) == 0x54000060 &&
                          code(pc + 8) == (0x71002c1f | reg))) &&
            (code(jump) & 0xff00001f) == 0x54000001) {
          const auto skip = destination(jump, code(jump) >> 5, 19);
          require(!patch && reg != 0x3e0 && skip > jump + 4 && skip < ret,
                  "セッション種別の分岐が不正または複数あります");
          patch = jump + 4;
        }
      }
      if (pc == patch) continue;
      require(!isCodecLoad(op), "コーデック種別の読み出し位置が不正です");
      // 旧版が Opus の比較から末尾へ分岐している場合は二重に適用しない。
      if (isBranch(op)) {
        const auto distance = end - destination(pc, op, 26);
        require(distance != sizeof(Trampoline) && distance != fullSize, "別の位置に既存のパッチがあります");
      }
    }
    require(patch && (isCodecLoad(code(patch)) || isBranch(code(patch))),
            "セッション種別判定直後のコーデック種別読み出しが見つかりません");
    return patch;
  }

  Address success(Address body, Address patch, Address ret) const {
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
    require(found, "成功時の復帰位置がありません");
    // カナリアなしの 0x50 バイトフレームでは、復元命令が壊れてもカナリア経路に戻さない。
    using Frame = std::array<uint32_t, 5>;
    constexpr Frame frame{0xd503233f, 0xd10143ff, 0xa9027bfd, 0xa90357f6, 0xa9044ff4};
    const bool pacFrame = patch - body >= sizeof(frame) &&
                          read<Frame>(offset(body, sizeof(frame), true)) == frame;
    const bool retaa = code(ret) == 0xd65f0bff;
    if (retaa || pacFrame) {
      // Exynos 2600 は retaa、2400・2500・1580 は autiasp と ret で復帰する。
      using Restore = std::array<uint32_t, 4>;
      constexpr Restore restore{0xa9444ff4, 0xa94357f6, 0xa9427bfd, 0x910143ff};
      require(pacFrame && ret - found == sizeof(restore) + (retaa ? 4 : 8) &&
              read<Restore>(offset(found + 4, sizeof(restore), true)) == restore &&
              (retaa || (code(ret - 4) == 0xd50323bf && code(ret) == 0xd65f03c0)),
              "認証付きの成功時復帰経路が一致しません");
      return found;
    }
    // 成功値を設定した直後にスタックカナリアを読み、レジスタを復元して戻る。
    require(ret - found <= 16 * 4 && (code(found + 4) & 0xfffffc00) == 0xf9401400,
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

  struct InsufficientSlack : std::runtime_error {
    using std::runtime_error::runtime_error;
  };

  struct Slack {
    Address start, va, existing;
  };

  Slack slack(size_t index, Address target, bool withSbc) const {
    const auto &s = segments[index];
    const auto end = s.va + s.filesz;
    // 分岐先は全世代で同じ。拡張前の末尾に戻して、新たに使う領域だけゼロを要求する。
    const Address existing = target ? end - target : 0;
    require(s.memsz == s.filesz && s.filesz > existing &&
            (!target || (target < end && (existing == sizeof(Trampoline) || existing == fullSize))),
            "実行セグメントの拡張サイズが不正です");
    const auto original = s.filesz - existing;
    const auto firstFree = s.offset + original;
    const auto start = (firstFree + 3) & ~Address{3};
    const auto padding = start - firstFree;
    const auto firstFreeVa = s.va + original;
    const auto length = withSbc || existing == fullSize ? fullSize : sizeof(Trampoline);
    if (start > bytes.size() || length > bytes.size() - start)
      throw InsufficientSlack("実行セグメント末尾の余白が不足しています");
    require((!existing || !padding) && firstFreeVa <= UINT64_MAX - length - padding);
    const auto va = firstFreeVa + padding;
    require(!(va & 3), "実行アドレスが整列していません");
    if (((firstFreeVa - 1) >> 12) != ((va + length - 1) >> 12) ||
        ((firstFree - 1) >> 12) != ((start + length - 1) >> 12))
      throw InsufficientSlack("実行ページの余白が不足しています");
    auto separate = [&](Address at, Address size) {
      check(at, size);
      if (size && at < start + length && at + size > firstFree)
        throw InsufficientSlack("余白が使用されています");
    };
    auto separateMemory = [&](Address at, Address size) {
      if (size && at < va + length && (at > firstFreeVa || size > firstFreeVa - at))
        throw InsufficientSlack("拡張先の仮想アドレスが使用されています");
    };
    separate(0, sizeof(Header));
    separate(header.phoff, header.phnum * sizeof(Segment));
    separate(header.shoff, header.shnum * sizeof(Section));
    for (size_t i = 0; i < segments.size(); ++i) {
      if (i == index) continue;
      const auto &other = segments[i];
      separate(other.offset, other.filesz);
      separateMemory(other.va, other.memsz);
    }
    for (unsigned i = 0; i < header.shnum; ++i) {
      const auto sh = section(i);
      if (sh.type != 8) separate(sh.offset, sh.size);
      if (sh.flags & 2) separateMemory(sh.va, sh.size);
    }
    if (!std::all_of(bytes.begin() + firstFree + existing, bytes.begin() + start + length,
                     [](uint8_t b) { return !b; }))
      throw InsufficientSlack("余白がゼロではありません");
    return {start, va, existing};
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
      // Exynos は ubfx と走査ループの間に整列用の nop が入る。空ベクタの分岐先も合わせて確認する。
      const auto loop = pc + (code(pc + 4) == 0xd503201f ? 8 : 4);
      if (ret - loop < 40) continue;
      const auto ldrb = code(loop), begin = (ldrb >> 5) & 31, byte = ldrb & 31;
      const auto end = (code(loop + 16) >> 16) & 31;
      const auto cmp = 0xeb00001fu | (end << 16) | (begin << 5);
      const auto failure = code(loop + 32);
      if (src == 31 || dst == 31 || begin == 31 || end == 31 || byte == 31 ||
          begin == end || begin == dst || end == dst || byte == dst || byte == begin || byte == end ||
          src == begin || src == end || (ldrb & 0xfffffc00) != 0x39400000 ||
          code(loop + 4) != (0x6b00001fu | (dst << 16) | (byte << 5)) ||
          code(loop + 8) != 0x540000a0 ||
          code(loop + 12) != (0x91000400u | (begin << 5) | begin) ||
          code(loop + 16) != cmp || code(loop + 20) != 0x54ffff61 ||
          code(loop + 24) != (0xaa0003e0u | (end << 16) | begin) ||
          code(loop + 28) != cmp || (failure & 0xff00001f) != 0x54000000 ||
          code(loop + 36) != 0x52800020) continue;
      const auto fail = destination(loop + 32, failure >> 5, 19);
      const auto success = loop + 36;
      if (fail <= success || fail >= ret) continue;

      // adrp + add 形式では空ベクタ判定の b.eq が置換範囲の直後に残る。
      const bool emptyBranch = code(pc - 4) == conditional(pc - 4, loop + 28, 0);
      const bool page = emptyBranch && (code(pc - 16) & 0x9f000000) != 0x10000000;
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
          code(pc - 8) == cmp && emptyBranch;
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

  // 条件分岐の変位は命令の先頭から数えた符号付き 19 ビットの語数。
  static uint32_t conditional(Address pc, Address target, unsigned condition) {
    require(!(target & 3) && (target > pc ? target - pc < 0x100000 : pc - target <= 0x100000),
            "条件分岐の範囲外です");
    return 0x54000000u | (uint32_t((target - pc) >> 2) & 0x7ffffu) << 5 | condition;
  }

  static SbcValidator sbcValidator(Address site, unsigned base, Address ok) {
    constexpr unsigned eq = 0, ne = 1, hi = 8, lt = 11, gt = 12;
    const auto fail = ok + 8;
    auto reject = [&](unsigned index, unsigned cond) { return conditional(site + index * 4, fail, cond); };
    auto loadByte = [base](unsigned offset) { return 0x39400008u | (offset << 10) | (base << 5); };
    auto mov = [](unsigned value) { return 0x52800009u | (value << 5); };
    auto sub = [](unsigned value) { return 0x51000108u | (value << 10); };
    auto cmp = [](unsigned value) { return 0x7100011fu | (value << 10); };
    constexpr uint32_t compareRegisters = 0x6b09011f;
    return {
        0xb9400808u | (base << 5), mov(44100), compareRegisters, conditional(site + 12, site + 28, eq),
        mov(48000), compareRegisters, reject(6, ne),
        loadByte(12), sub(1), cmp(3), reject(10, hi),
        loadByte(13), sub(4), cmp(12), reject(14, hi), 0x7200051f, reject(16, ne),
        loadByte(14), cmp(4), conditional(site + 76, site + 88, eq), cmp(8), reject(21, ne),
        loadByte(15), cmp(1), reject(24, hi),
        loadByte(16), sub(16), cmp(16), reject(28, hi), 0x7200091f, reject(30, ne),
        // ビットプールは符号付き 32 ビット。最小値と最大値の逆転も拒否する。
        0x2942a408u | (base << 5), cmp(2), reject(33, lt), compareRegisters, reject(35, gt),
        0x7103e93f, reject(37, gt), branch(site + 38 * 4, ok)};
  }

  static SbcCapHelper sbcCapHelper(Address va, Address copy) {
    // x0 は呼び出し元のコピー先。スタック上に 6 個のベクタの先頭・末尾・容量末尾を並べる。
    // 読み取り専用テーブルの各範囲を元のコピーコンストラクタに渡し、所有権は移さない。
    return {
        0xd102c3ff, 0xa90a7bfd, 0x10000369,
        0x9100212a, 0xa9002be9, 0xf9000bea,
        0x91001149, 0xa901a7ea, 0xf90017e9,
        0x9100112a, 0xa9032be9, 0xf90023ea,
        0x91000949, 0xa904a7ea, 0xf9002fe9,
        0x9100092a, 0xa9062be9, 0xf9003bea,
        0x91000d49, 0xa907a7ea, 0xf90047e9,
        0x52800049, 0x52801f4a, 0x29122be9, 0x910003e1,
        call(va + copyIndex * 4, copy), 0xa94a7bfd, 0x9102c3ff, 0xd65f03c0,
        44100u, 48000u, 0x01030204u, 0x100c0804u, 0x00010408u, 0x00201810u, 0u};
  }

  // adr の基準は命令自身、adrp の基準は命令を含む 4 KiB ページ。
  Address addressAt(Address pc, Address end) const {
    const auto op = code(pc), reg = op & 31;
    if (reg == 31 || (op & 0x1f000000) != 0x10000000) return 0;
    const auto imm = ((op >> 3) & 0x1ffffc) | ((op >> 29) & 3);
    if (!(op & 0x80000000)) return destination(pc, imm, 21, 1);
    if (end - pc < 8) return 0;
    const auto add = code(pc + 4);
    if ((add & 0xffc003ff) != (0x91000000u | (reg << 5) | reg)) return 0;
    return destination(pc & ~Address{4095}, imm, 21, 4096) + ((add >> 10) & 4095);
  }

  struct SbcPatch {
    Address site{}, ok{}, capability{}, callSite{}, copy{};
    unsigned base{};
    bool replaced{};
  };

  bool sbcLoads(Address site, Address ok, unsigned reg) const {
    // 下位から順に周波数、5 個のバイト項目、最小・最大ビットプールの読み出しを記録する。
    unsigned fields = 0;
    for (auto pc = site; pc < ok; pc += 4) {
      const auto op = code(pc);
      if (((op >> 5) & 31) != reg || (op & 31) == 31) continue;
      const auto imm = (op >> 10) & 4095;
      if ((op & 0xffc00000) == 0xb9400000) {
        if (imm == 2) fields |= 1;
        if (imm == 5) fields |= 0x40;
        if (imm == 6) fields |= 0x80;
      }
      if ((op & 0xffc00000) == 0x39400000 && imm >= 12 && imm <= 16) fields |= 2u << (imm - 12);
      if ((op & 0xffff8000) == 0x29428000 && ((op >> 10) & 31) != 31 &&
          ((op >> 10) & 31) != (op & 31)) fields |= 0xc0;
    }
    return fields == 0xff;
  }

  bool sbcReturn(Address site, Address ok, Address ret) const {
    if (code(ok) != 0x52800020) return false;
    const auto next = code(ok + 4);
    const auto fail = ok + 8;
    auto epilogue = ret;
    if (isBranch(next)) {
      epilogue = destination(ok + 4, next, 26);
      if (epilogue <= fail || epilogue > ret) return false;
    } else if ((next & 0xfffffc00) != 0xf9401400) return false;
    bool returnsFalse = false;
    for (auto pc = fail; pc < epilogue; pc += 4)
      if (code(pc) == 0x2a1f03e0 || code(pc) == 0x52800000) returnsFalse = true;
    if (!returnsFalse) return false;
    for (auto pc = site; pc < ok; pc += 4) {
      const auto op = code(pc);
      if ((op & 0xff000010) == 0x54000000 && (op & 15) < 14 &&
          destination(pc, op >> 5, 19) == fail) return true;
    }
    return false;
  }

  SbcPatch findSbcValidator(Address entry, Address size) const {
    const auto body = functionBody(entry);
    const auto &s = segments[load(body, 8, true)];
    // SEH では最初の ret が 169 命令目にある。関数本体のサイズが分かる場合だけ範囲を広げる。
    const auto end = s.va + s.filesz;
    const bool bounded = body == entry && size;
    if (bounded && size > end - body) return {};
    const auto ret = bounded ? firstReturn(body, body + size, 192) : firstReturn(body, end);
    SbcPatch result{};
    unsigned saved = 0;
    for (auto pc = body; pc - body < 32 * 4 && pc + 4 < ret; pc += 4) {
      const auto op = code(pc), reg = op & 31;
      if ((op & 0xffffffe0) == 0xaa0003e0 && reg >= 19 && reg <= 28) saved |= 1u << reg;
      if ((op & 0xffffffe0) != (0xb9400000u | (tagOff / 4) << 10) || reg == 31) continue;
      const auto cbz = code(pc + 4);
      if ((cbz & 0xff00001f) != (0x34000000u | reg)) continue;
      const auto target = destination(pc + 4, cbz >> 5, 19);
      if (target <= pc + 4 || target >= ret) return {};
      result.site = target;
      break;
    }
    if (!saved || !result.site || ret - result.site < sizeof(SbcValidator) + 12) return {};
    for (auto pc = result.site + sizeof(SbcValidator); ret - pc >= 12; pc += 4) {
      if (!sbcReturn(result.site, pc, ret)) continue;
      if (result.ok) return {};
      result.ok = pc;
    }
    if (!result.ok) return {};
    const auto before = read<SbcValidator>(offset(result.site, sizeof(SbcValidator), true));
    for (unsigned reg = 19; reg <= 28; ++reg) {
      if (!(saved & (1u << reg))) continue;
      // サイズ欄だけ旧版に戻った場合も、置換済みの命令列を純正として扱わない。
      const auto expected = sbcValidator(result.site, reg, result.ok);
      unsigned matches = 0;
      for (size_t i = 0; i < before.size(); ++i) matches += before[i] == expected[i];
      if (matches >= before.size() - 1) {
        result.replaced = true;
        result.base = reg;
        return result;
      }
      if (!sbcLoads(result.site, result.ok, reg)) continue;
      if (result.base) return {};
      result.base = reg;
    }
    if (!result.base) return {};
    for (auto pc = result.site; pc < result.site + 6 * 4; pc += 4) {
      const auto cap = addressAt(pc, result.ok);
      if (!cap) continue;
      if (result.capability || (code(pc) & 31) == result.base) return {};
      result.capability = cap;
    }
    if (!result.capability) return {};
    return result;
  }

  // Exynos のループでは親が 1 要素（0xb0）手前を指す。コピー先は +0xc0、タグは +0x158。
  bool sbcLoopArguments(Address body, Address pc, Address capability) const {
    const auto clear = code(pc + 4), parent = (clear >> 5) & 31;
    if (parent < 19 || parent > 28 ||
        (code(pc - 4) & 0xffffffe0) != (clear & 0xffffffe0) || (code(pc - 4) & 31) == 31 ||
        code(pc - 12) != 0xd503201f || (code(pc - 8) & 0x9f00001f) != 0x10000001) return false;
    const auto source = addressAt(pc - 8, pc);
    if (!source || (capability && source != capability)) return false;

    const auto add = 0x91030000u | (parent << 5);
    const bool hasBti = pc - body >= 52 && code(pc - 52) == 0xd503249f;
    if (!hasBti && code(pc - 16) == add) return true;
    // SEH は破棄処理の前にコピー先を保存する。処理を飛ばす経路と呼び出す経路の両方を照合する。
    if (pc - body < 48) return false;
    const auto saved = code(pc - 44) & 31;
    // S24 の bti j で始まる経路だけ、破棄処理の引数に sp + 8 を使う。
    if (hasBti && (parent != 28 || saved != 26 || code(pc - 32) != 0xf8687a88 ||
                   code(pc - 4) != 0xb9015b95)) return false;
    return saved >= 19 && saved <= 28 && saved != parent &&
           code(pc - 48) == (0xb9415808u | (parent << 5)) && code(pc - 44) == (add | saved) &&
           code(pc - 40) == 0x3100051f && code(pc - 36) == 0x540000a0 &&
           (code(pc - 32) & 0xfffffc1f) == 0xf8687808 &&
           code(pc - 28) == (hasBti ? 0x910023e0u : 0x910003e0u) &&
           code(pc - 24) == (0xaa0003e1u | (saved << 16)) && code(pc - 20) == 0xd63f0100 &&
           code(pc - 16) == (0xaa0003e0u | (saved << 16));
  }

  // x0 と x1 の設定以降は、タグの書き込みと埋め合わせ以外で引数を上書きさせない。
  bool sbcCallArguments(Address body, Address pc, Address ret, Address capability) const {
    // タグが +0x158 なら、旧形式の +0x10 をコピー先として受け付けない。
    if (pc + 4 < ret && (code(pc + 4) & 0xfffffc1f) == 0xb901581f)
      return pc - body >= 16 && sbcLoopArguments(body, pc, capability);
    Address source = 0;
    unsigned parent = 0;
    for (unsigned i = 1; i <= 5 && pc - body >= i * 4; ++i) {
      const auto at = pc - i * 4;
      const auto op = code(at);
      if ((op & 0xfffffc1f) == 0x91004000) {
        if (parent) return false;
        parent = (op >> 5) & 31;
        if (parent < 2) return false;
      } else if ((op & 0x9f00001f) == 0x10000001) {
        if (source) return false;
        source = addressAt(at, pc);
      } else if ((op & 0xffc003ff) == 0x91000021 && i < 5 && at > body &&
                 (code(at - 4) & 0x9f00001f) == 0x90000001) {
        if (source) return false;
        source = addressAt(at - 4, pc);
        ++i;
      } else if (op != 0xd503201f && (op & 0xffc00000) != 0xb9000000) return false;
      if (source && parent) break;
    }
    if (!parent || !source || (capability && source != capability)) return false;
    for (auto at = pc + 4; at < ret && at - pc <= 8; at += 4) {
      const auto op = code(at);
      if ((op & 0xffc003ff) == (0xb900001fu | (parent << 5))) return true;
      if (op == 0xd503201f) continue;
      if ((op & 0x1c000000) == 0x14000000 || (op & 31) == parent) break;
    }
    return false;
  }

  // 置換範囲の後ろにビットプール上下限の参照が残る場合、再検証でもコピー元を照合する。
  // 最小値は能力テーブルの 6 個のベクタの直後。Snapdragon は比較前にもう 1 語ロードする。
  bool checkSbcBitpoolSource(SbcPatch &patch) const {
    constexpr Address bitpoolOffset = 6 * 3 * sizeof(Address);
    for (unsigned length : {32, 36}) {
      if (patch.ok - patch.site < sizeof(SbcValidator) + length) break;
      const auto pc = patch.ok - length;
      const auto base = (code(pc + 8) >> 5) & 31;
      if (base == 31 || (code(pc + 8) & 0xfffffc00) != 0xb9400000 ||
          (code(pc + 20) & 0xffffffe0) != (0xb9400400u | (base << 5)) ||
          code(pc + 16) != conditional(pc + 16, patch.ok + 8, 12) ||
          code(patch.ok - 4) != conditional(patch.ok - 4, patch.ok + 8, 11)) continue;
      if ((code(pc) & 0x9f00001f) != (0x90000000u | base)) return false;
      const auto limit = addressAt(pc, patch.ok);
      if (limit <= bitpoolOffset || (patch.capability && patch.capability != limit - bitpoolOffset))
        return false;
      patch.capability = limit - bitpoolOffset;
      break;
    }
    return true;
  }

  bool findSbcCall(const Validators &entries, SbcPatch &patch, Address helper) const {
    if (!checkSbcBitpoolSource(patch)) return false;
    const auto body = functionBody(entries.caps);
    const auto &s = segments[load(body, 4, true)];
    const auto ret = firstReturn(body, s.va + s.filesz, 400, true);
    for (auto pc = body; pc < ret; pc += 4) {
      const auto op = code(pc);
      if (!isCall(op) || (helper && destination(pc, op, 26) != helper) ||
          !sbcCallArguments(body, pc, ret, patch.capability)) continue;
      if (patch.callSite) return false;
      patch.callSite = pc;
      patch.copy = destination(pc, op, 26);
    }
    if (!patch.callSite) return false;
    if (helper) {
      const auto pc = helper + copyIndex * 4;
      const auto op = code(pc);
      if (!isCall(op)) return false;
      patch.copy = destination(pc, op, 26);
    }
    // ヘルパー内の bl の即値が壊れて関数の途中や拡張領域を指していないかも確認する。
    if ((patch.copy >= body && patch.copy <= ret) ||
        (patch.copy >= patch.site && patch.copy <= patch.ok + 8) ||
        (helper && patch.copy >= helper - sizeof(Trampoline) && patch.copy < helper + sizeof(SbcCapHelper)))
      return false;
    for (auto entry : {entries.codec, entries.aptx, entries.sbc, entries.caps}) {
      if (entry && (patch.copy == entry || patch.copy == functionBody(entry))) return false;
    }
    const auto &segment = segments[load(patch.copy, 4, true)];
    if (patch.copy - segment.va >= 4) {
      const auto previous = code(patch.copy - 4);
      if (previous == 0xd503233f || previous == 0xd503245f || previous == 0xd503237f) return false;
    }
    const auto op = code(patch.copy);
    // 間接参照の場合は PLT エントリの adrp、ldr、add、br まで照合する。
    if ((op & 0x9f00001f) == 0x90000010) {
      load(patch.copy, 16, true);
      return (code(patch.copy + 4) & 0xffc003ff) == 0xf9400211 &&
             (code(patch.copy + 8) & 0xffc003ff) == 0x91000210 && code(patch.copy + 12) == 0xd61f0220;
    }
    return op == 0xd503233f || op == 0xd503245f || op == 0xd503237f ||
           (op & 0xffc003ff) == 0xd10003ff || (op & 0xffc003e0) == 0xa98003e0;
  }

  SbcPatch findSbc(const Validators &entries, Address helper) const {
    if (!entries.sbc) return {};
    SbcPatch patch{};
    try {
      patch = findSbcValidator(entries.sbc, entries.sbcSize);
      if (patch.site && entries.caps && patch.replaced == bool(helper) &&
          findSbcCall(entries, patch, helper)) return patch;
    } catch (const std::runtime_error &) {
      // 未知の純正実装では両方を見送る。既に拡張済みなら呼び出し元で必ずエラーにする。
    }
    require(!patch.replaced, "SBC 検証関数と能力通知の適用状態が一致しません");
    return {};
  }

  // 出力を読み直す際に元の bl と照合するため、SBC のコピー先を返す。非対応なら 0。
  Address process(bool verifyOnly, bool aptxOnly = false, bool requireSbc = false) {
    const auto entries = validators();
    const auto copy = processHal(entries, verifyOnly, aptxOnly, requireSbc);
    if (!aptxOnly && entries.ldac) processLdac(entries.ldac, verifyOnly);
    return copy;
  }

  void processLdac(Address entry, bool verifyOnly) {
    LdacPatch patch;
    try {
      patch = findLdac(entry);
    } catch (const std::runtime_error &) {
      // 未知の LDAC 実装では LDAC 部分だけを見送る。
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

  Address processHal(const Validators &entries, bool verifyOnly, bool aptxOnly, bool requireSbc) {
    if (entries.aptx) checkTag(entries.aptx);
    const auto body = functionBody(entries.codec);
    const auto index = load(body, 16, true);
    auto s = segments[index];
    const auto end = s.va + s.filesz;
    const auto ret = firstReturn(body, end);
    const auto patch = patchSite(body, ret, end);
    const bool patched = isBranch(code(patch));
    require(patched || !verifyOnly, "パッチが適用されていません");
    const auto existingTarget = patched ? destination(patch, code(patch), 26) : 0;
    require(!patched || existingTarget, "既存の分岐先が不正です");
    const auto [start, va, existing] = slack(index, existingTarget, false);
    const auto jump = branch(patch, va);
    require(va > ret && (!patched || code(patch) == jump), "実行セグメント末尾への分岐が不正です");

    const auto orig = patched ? read<uint32_t>(start) : code(patch);
    require(isCodecLoad(orig), "元のコーデック種別読み出し命令が一致しません");
    const auto n = orig & 31;
    const auto m = (orig >> 5) & 31;
    require(n < 31 && m < 31 && m != n, "レジスタを確定できません");
    const auto target = success(body, patch, ret);
    const auto compare = 0x7100201fu | (n << 5);
    const auto skip = conditional(va + 8, va + 28, 1);
    const auto loadTag = 0xb9400000u | ((tagOff / 4) << 10) | (m << 5);
    const auto resume = branch(va + 28, patch + 4);
    // 先行マウント中の旧版も全命令を照合する。再生成時は必ず新形式に置換する。
    bool legacy = false;
    if (patched) {
      const unsigned scratch = n == 9 || m == 9 ? 10 : 9;
      const Trampoline old{orig, compare, skip, loadTag | scratch, 0x7100101fu | (scratch << 5),
                           0x54000041, branch(va + 24, target), resume};
      legacy = n != scratch && m != scratch && read<Trampoline>(start) == old;
    }
    Trampoline words{};
    if (!legacy || !verifyOnly) {
      // 種別 8 でのみ wN をタグ用に再利用し、不一致なら 8 に戻して元の判定へ進む。
      words = {orig, compare, skip, loadTag | n, 0x7100101fu | (n << 5),
               conditional(va + 20, target, 0), 0x52800100u | n, resume};
      if (patched && !legacy)
        require(read<Trampoline>(start) == words, "既存のトランポリンが一致しません");
    }
    // 先行マウント判定は旧版と同じく aptX のみを確認する。
    if (patched && aptxOnly) {
      if (!verifyOnly && legacy) write(start, words);
      return 0;
    }
    const auto helper = va + sizeof(Trampoline);
    const bool extended = existing == fullSize;
    auto sbc = aptxOnly ? SbcPatch{} : findSbc(entries, extended ? helper : 0);
    require(sbc.site || (!extended && !requireSbc), "SBC の検証関数または能力通知が一致しません");
    if (sbc.site && !extended) {
      try {
        slack(index, existingTarget, true);
      } catch (const InsufficientSlack &) {
        if (requireSbc) throw;
        // 必須の 32 バイトは確認済み。追加領域がない場合は SBC だけを見送る。
        sbc = {};
      }
    }
    if (sbc.site) {
      const auto redirect = call(sbc.callSite, helper);
      const auto caps = sbcCapHelper(helper, sbc.copy);
      const auto validation = sbcValidator(sbc.site, sbc.base, sbc.ok);
      const auto site = offset(sbc.site, sizeof(validation), true);
      if (extended) {
        require(read<SbcValidator>(site) == validation, "既存の SBC 検証関数が一致しません");
        require(code(sbc.callSite) == redirect && read<SbcCapHelper>(start + sizeof(Trampoline)) == caps,
                "既存の SBC 能力通知パッチが一致しません");
      } else {
        require(!verifyOnly, "SBC パッチが適用されていません");
        write(site, validation);
        write(offset(sbc.callSite, 4, true), redirect);
        write(start + sizeof(Trampoline), caps);
      }
    }
    if (!verifyOnly && (legacy || !patched)) write(start, words);
    if (!patched) write(offset(patch, 4, true), jump);
    if (extended || (patched && !sbc.site)) return sbc.copy;
    // セクションの境界は変更せず、ローダーが参照する実行セグメントのみ拡張する。
    s.filesz = s.memsz = start + (sbc.site ? fullSize : sizeof(Trampoline)) - s.offset;
    write(header.phoff + index * sizeof(Segment), s);
    return sbc.copy;
  }
};

Bytes readFile(const char *path) {
  const std::unique_ptr<std::FILE, decltype(&std::fclose)> file(std::fopen(path, "rb"), std::fclose);
  auto *fp = file.get();
  const long length = fp && std::fseek(fp, 0, SEEK_END) == 0 ? std::ftell(fp) : -1L;
  require(length > 0 && length <= 256 * 1024 * 1024, "ファイルを読み込めません");
  Bytes data(static_cast<size_t>(length));
  require(std::fseek(fp, 0, SEEK_SET) == 0 && std::fread(data.data(), 1, data.size(), fp) == data.size());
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

void patchFile(const char *input, const char *output, bool aptxOnly = false, bool requireSbc = false) {
  struct stat source{}, target{};
  require(!stat(input, &source) && S_ISREG(source.st_mode), "入力が通常ファイルではありません");
  if (output) {
    if (!stat(output, &target)) {
      require(S_ISREG(target.st_mode), "出力が通常ファイルではありません");
      require(source.st_dev != target.st_dev || source.st_ino != target.st_ino,
              "入力ファイル自体は置換できません");
    } else {
      require(errno == ENOENT, "出力ファイルを確認できません");
    }
  }
  auto data = readFile(input);
  const auto originalCopy = Elf(data).process(!output, aptxOnly, requireSbc);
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
    require(Elf(check).process(true) == originalCopy, "SBC のコピー先が元の呼び出しと一致しません");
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
    std::fprintf(stderr, "使い方：codec_patcher audio-hal <入力.so> <出力.so> または codec_patcher audio-hal (--verify-only | --verify-sbc | --is-patched) <入力.so>\n");
    return 2;
  }
  try {
    if (std::string_view(argv[1]) == "--verify-only") patchFile(argv[2], nullptr);
    else if (std::string_view(argv[1]) == "--verify-sbc") patchFile(argv[2], nullptr, false, true);
    else if (std::string_view(argv[1]) == "--is-patched") patchFile(argv[2], nullptr, true);
    else {
      require(!std::string_view(argv[1]).starts_with("--"), "指定したオプションは使えません");
      patchFile(argv[1], argv[2]);
    }
    return 0;
  } catch (const std::exception &error) {
    std::fprintf(stderr, "%s\n", error.what());
    return 1;
  }
}
#endif
