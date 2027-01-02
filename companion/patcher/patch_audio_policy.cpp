#include <algorithm>
#include <bit>
#include <cerrno>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <memory>
#include <optional>
#include <set>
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

// macOS には elf.h がないため、使用する ELF64 構造体だけを定義する。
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
struct Rela { Address offset, info; int64_t addend; };
static_assert(sizeof(Header) == 64 && sizeof(Segment) == 56 && sizeof(Section) == 64 &&
              sizeof(Symbol) == 24 && sizeof(Dynamic) == 16 && sizeof(Rela) == 24);

void require(bool ok, const char *reason = "ELF の範囲外です") {
  if (!ok) throw std::runtime_error(reason);
}

struct Targets {
  Symbol handler{};
  std::set<Address> mute, sleep;
};

Address relative(Address pc, unsigned imm, unsigned bits, unsigned scale) {
  const unsigned sign = 1u << (bits - 1);
  const int64_t delta = (int64_t(imm ^ sign) - sign) * scale;
  require(delta < 0 ? pc >= Address(-delta) : pc <= UINT64_MAX - Address(delta),
          "相対アドレスが範囲外です");
  return pc + delta;
}

struct Elf {
  const Bytes &data;
  Header header;
  std::vector<Segment> loads;
  Address sym{}, str{}, strSize{}, hash{}, jmprel{}, pltSize{};
  Section symbols{}, strings{}, relocs{};

  void check(Address pos, Address size) const {
    require(pos <= data.size() && size <= data.size() - pos);
  }
  template<class T> T read(Address pos) const {
    check(pos, sizeof(T));
    T value;
    std::memcpy(&value, data.data() + pos, sizeof(T));
    return value;
  }
  const Segment &load(Address va, Address size, bool executable = false) const {
    for (const auto &s : loads) {
      if (va >= s.va && va - s.va < s.filesz && size <= s.filesz - (va - s.va) &&
          (!executable || (s.flags & 1))) return s;
    }
    throw std::runtime_error("対象アドレスをマップできません");
  }
  Address offset(Address va, Address size) const {
    const auto &s = load(va, size);
    return s.offset + (va - s.va);
  }
  Section section(unsigned index) const {
    require(index < header.shnum, "セクション番号が不正です");
    return read<Section>(header.shoff + index * sizeof(Section));
  }
  std::string_view name(const Section &table, unsigned index) const {
    require(table.type == 3 && index < table.size, "文字列表の参照が不正です");
    check(table.offset, table.size);
    auto start = reinterpret_cast<const char *>(data.data() + table.offset + index);
    auto end = static_cast<const char *>(std::memchr(start, 0, table.size - index));
    require(end != nullptr, "文字列が終端されていません");
    return {start, size_t(end - start)};
  }

  void dynamic(const Segment &s) {
    require(s.filesz && !(s.filesz % sizeof(Dynamic)) && offset(s.va, s.filesz) == s.offset,
            "PT_DYNAMIC が不正です");
    for (Address i = 0; i < s.filesz; i += sizeof(Dynamic)) {
      auto [tag, value] = read<Dynamic>(s.offset + i);
      switch (tag) {
        case 0: return;
        case 2: pltSize = value; break;   // DT_PLTRELSZ
        case 5: str = value; break;
        case 6: sym = value; break;
        case 10: strSize = value; break;
        case 11: require(value == sizeof(Symbol), "DT_SYMENT が不正です"); break;
        case 20: require(value == 7, "PLT の再配置が RELA ではありません"); break;
        case 23: jmprel = value; break;   // DT_JMPREL
        case 0x6ffffef5: hash = value; break;
      }
    }
    throw std::runtime_error("PT_DYNAMIC が終端されていません");
  }

  // 最大のバケットから最終チェーンの終端ビットまでを同じ PT_LOAD 内で読む。
  Address symbolCount() const {
    require(sym && str && strSize && hash, "動的シンボル情報が不足しています");
    const auto &s = load(hash, 16);
    const Address h = offset(hash, 16);
    const Address buckets = read<uint32_t>(h), first = read<uint32_t>(h + 4);
    const Address bloom = read<uint32_t>(h + 8), base = 16 + bloom * 8;
    require(buckets && std::has_single_bit(bloom), "GNU ハッシュのヘッダーが不正です");
    load(hash, base + buckets * 4);
    Address last = 0;
    for (Address i = 0; i < buckets; ++i) {
      const auto index = read<uint32_t>(h + base + i * 4);
      require(!index || index >= first, "GNU ハッシュのバケットが不正です");
      last = std::max<Address>(last, index);
    }
    require(last && last < data.size() / sizeof(Symbol), "GNU ハッシュの末尾が不正です");
    for (Address chain = h + base + 4 * (buckets + last - first); ; chain += 4) {
      require(chain + 4 <= s.offset + s.filesz, "GNU ハッシュが終端されていません");
      ++last;
      if (read<uint32_t>(chain) & 1) return last;
    }
  }

  void tables() {
    unsigned dynsym = 0;
    Section names{};
    if (header.shstr) names = section(header.shstr);
    for (unsigned i = 0; i < header.shnum; ++i) {
      const auto sh = section(i);
      if (sh.type != 8) check(sh.offset, sh.size);  // SHT_NOBITS はファイル領域を持たない。
      const auto label = header.shstr ? name(names, sh.name) : std::string_view{};
      if (sh.type == 11) {
        require(!dynsym && i && sh.entsize == sizeof(Symbol) && sh.size && !(sh.size % sizeof(Symbol)),
                "動的シンボル表が不正です");
        dynsym = i;
        symbols = sh;
        strings = section(sh.link);
        require(strings.type == 3 && strings.size, "動的文字列表が不正です");
      }
      if (sh.type == 4 && ((jmprel && sh.va == jmprel) || label == ".rela.plt")) {
        require(!relocs.type && sh.entsize == sizeof(Rela) && !(sh.size % sizeof(Rela)),
                "PLT 再配置表が不正です");
        relocs = sh;
      }
    }
    if (!dynsym) {
      symbols.size = symbolCount() * sizeof(Symbol);
      symbols.offset = offset(sym, symbols.size);
      strings.type = 3;
      strings.offset = offset(str, strSize);
      strings.size = strSize;
    } else {
      require((!sym || offset(sym, symbols.size) == symbols.offset) &&
              (!str || offset(str, strings.size) == strings.offset) && (!strSize || strSize == strings.size),
              "動的シンボル表とセクションが一致しません");
    }
    if (relocs.type) {
      require((!dynsym || relocs.link == dynsym) && (!pltSize || pltSize == relocs.size) &&
              (!jmprel || offset(jmprel, relocs.size) == relocs.offset),
              "PLT 再配置表とセクションが一致しません");
    } else if (jmprel || pltSize) {
      require(jmprel && pltSize && !(pltSize % sizeof(Rela)), "PLT の動的情報が不正です");
      relocs.offset = offset(jmprel, pltSize);
      relocs.size = pltSize;
    }
  }

  explicit Elf(const Bytes &bytes) : data(bytes), header(read<Header>(0)) {
    require(!std::memcmp(header.ident, "\177ELF\002\001\001", 7) && header.type == 3 &&
            header.machine == 183 && header.version == 1 && header.size == sizeof(Header) &&
            header.phnum && header.phsize == sizeof(Segment) && header.phoff >= sizeof(Header),
            "AArch64 ELF64 共有ライブラリではありません");
    check(header.phoff, header.phnum * sizeof(Segment));
    if (header.shnum) {
      require(header.shoff >= sizeof(Header) && header.shsize == sizeof(Section), "セクション表が不正です");
      check(header.shoff, header.shnum * sizeof(Section));
    } else {
      require(!header.shoff && !header.shstr, "セクション表が不完全です");
    }
    std::optional<Segment> dyn;
    for (unsigned i = 0; i < header.phnum; ++i) {
      const auto s = read<Segment>(header.phoff + i * sizeof(Segment));
      if (s.type != 1 && s.type != 2) continue;
      check(s.offset, s.filesz);
      require(s.filesz <= s.memsz && s.va <= UINT64_MAX - s.memsz, "セグメントの長さが不正です");
      if (s.type == 1) {
        require(s.align <= 1 || (std::has_single_bit(s.align) && s.va % s.align == s.offset % s.align),
                "PT_LOAD の整列が不正です");
        require(loads.empty() || loads.back().va + loads.back().memsz <= s.va,
                "PT_LOAD のアドレスが重複または逆順です");
        loads.push_back(s);
      } else {
        require(!dyn, "PT_DYNAMIC が複数あります");
        dyn = s;
      }
    }
    require(!loads.empty(), "PT_LOAD がありません");
    if (dyn) dynamic(*dyn);
    tables();
  }

  Symbol symbol(Address index) const {
    require(index < symbols.size / sizeof(Symbol), "シンボル番号が不正です");
    return read<Symbol>(symbols.offset + index * sizeof(Symbol));
  }

  // adrp の PC は bti c を含めずに求める。ldr と add のオフセットも一致させる。
  void resolvePlt(const std::set<Address> &muteGot, const std::set<Address> &sleepGot,
                  Targets &targets) const {
    if (muteGot.empty() && sleepGot.empty()) return;
    for (const auto &s : loads) {
      if (!(s.flags & 1)) continue;
      for (Address i = (4 - (s.va & 3)) & 3; i + 16 <= s.filesz; i += 4) {
        const auto pos = s.offset + i;
        const auto adrp = read<uint32_t>(pos);
        if ((adrp & 0x9f00001f) != 0x90000010) continue;
        const auto ldr = read<uint32_t>(pos + 4), add = read<uint32_t>(pos + 8);
        if ((ldr & 0xffc003ff) != 0xf9400211 || (add & 0xffc003ff) != 0x91000210) continue;
        const unsigned off = (add >> 10) & 0xfff;
        if (off != ((ldr >> 10) & 0xfff) * 8) continue;
        const auto branch = read<uint32_t>(pos + 12);
        if (branch != 0xd61f0220 && !(branch == 0xd503219f && i + 20 <= s.filesz &&
                                     read<uint32_t>(pos + 16) == 0xd61f0220)) continue;
        const auto pc = s.va + i;
        const auto imm = (((adrp >> 5) & 0x7ffff) << 2) | ((adrp >> 29) & 3);
        const auto got = relative(pc & ~Address{4095}, imm, 21, 4096) + off;
        const auto start = i >= 4 && read<uint32_t>(pos - 4) == 0xd503245f ? pc - 4 : pc;
        if (muteGot.count(got)) targets.mute.insert(start);
        if (sleepGot.count(got)) targets.sleep.insert(start);
      }
    }
  }

  Targets resolve() const {
    Targets targets;
    auto method = [](std::string_view text, std::string_view function) {
      return text.find("AudioPolicyManager") != text.npos && text.find(function) != text.npos;
    };
    for (Address i = 0; i < symbols.size / sizeof(Symbol); ++i) {
      const auto entry = symbol(i);
      const auto text = name(strings, entry.name);
      if (!entry.section || !entry.value) continue;
      require(!header.shnum || entry.section < header.shnum || entry.section >= 0xff00,
              "定義シンボルのセクション番号が不正です");
      if (method(text, "handleDeviceConfigChange")) {
        require(!targets.handler.value, "handleDeviceConfigChange が複数あります");
        targets.handler = entry;
      } else if (method(text, "setStrategyMute") || text == "usleep") {
        load(entry.value, 4, true);
        (text == "usleep" ? targets.sleep : targets.mute).insert(entry.value);
      }
    }
    require(targets.handler.value && !(targets.handler.value & 3), "対象関数を特定できません");
    std::set<Address> muteGot, sleepGot;
    for (Address i = 0; i < relocs.size; i += sizeof(Rela)) {
      const auto r = read<Rela>(relocs.offset + i);
      if (uint32_t(r.info) != 1026) continue;  // R_AARCH64_JUMP_SLOT
      const auto text = name(strings, symbol(r.info >> 32).name);
      if (!method(text, "setStrategyMute") && text != "usleep") continue;
      // GOT はメモリ上で解決されるため、ファイル末尾以降のゼロ初期化領域も許容する。
      require(!(r.offset & 7) && std::any_of(loads.begin(), loads.end(), [&](const Segment &s) {
        return s.memsz >= 8 && r.offset >= s.va && r.offset - s.va <= s.memsz - 8;
      }), "GOT のアドレスが不正です");
      (text == "usleep" ? sleepGot : muteGot).insert(r.offset);
    }
    resolvePlt(muteGot, sleepGot, targets);
    require(!targets.mute.empty(), "setStrategyMute の呼び出し先を特定できません");
    for (auto dest : targets.mute)
      require(!targets.sleep.count(dest), "setStrategyMute と usleep の呼び出し先が重複しています");
    return targets;
  }
};

bool isBranch(uint32_t op) {
  return (op & 0x7c000000) == 0x14000000 ||  // b, bl
         (op & 0xff000000) == 0x54000000 ||  // b.cond
         (op & 0x7c000000) == 0x34000000 ||  // cbz, cbnz, tbz, tbnz
         (op & 0xfe000000) == 0xd6000000;    // br, blr, ret と認証付き分岐
}

struct Site {
  Address pos;
  uint32_t op;
  unsigned imm() const { return (op >> 5) & 0xffff; }
  unsigned reg() const { return op & 31; }
  bool movz() const { return (op & 0xffe00000) == 0x52800000; }
};

struct Sites {
  Site delay{};
  std::optional<Site> scale;
};

// 同じ基本ブロックを逆順にたどり、引数が再設定されたら古い即値を採用しない。
std::optional<Site> definition(const Elf &elf, Address begin, Address end, unsigned reg) {
  if (reg == 31) return {};
  while (end > begin) {
    end -= 4;
    const auto op = elf.read<uint32_t>(end);
    if (isBranch(op)) break;
    const bool pair = (op & 0x3a000000) == 0x28000000;
    const bool single = (op & 0x3a000000) == 0x38000000;
    if (pair || single) {
      // pre/post-index のベースと ldp の第 2 レジスタも上書きされる。
      const bool update = pair ? (op & (1u << 23)) : ((op & 0x01200400) == 0x400);
      if (update && ((op >> 5) & 31) == reg) break;
      if (pair && (op & (1u << 22)) && ((op >> 10) & 31) == reg) break;
      // ペア命令のビット 23 はアドレス更新を表すため、ストアの判定には含めない。
      const bool store = pair ? (op & (1u << 22)) == 0 : (op & 0x00c00000) == 0;
      if (store) continue;
    }
    if ((op & 31) == reg) return Site{end, op};
  }
  return {};
}

Sites inspect(const Bytes &data) {
  const Elf elf(data);
  const auto calls = elf.resolve();
  const auto &fn = calls.handler;
  const auto &segment = elf.load(fn.value, fn.size ? fn.size : 4, true);
  const Address begin = segment.offset + (fn.value - segment.va);
  const Address length = fn.size ? fn.size :
      std::min<Address>(0x4000, segment.filesz - (fn.value - segment.va));
  Sites found;
  unsigned delays = 0, scales = 0;
  for (Address i = 0; i + 4 <= length; i += 4) {
    const auto pos = begin + i;
    const auto op = elf.read<uint32_t>(pos);
    if ((op & 0xfc000000) != 0x94000000) continue;
    const auto target = relative(fn.value + i, op & 0x3ffffff, 26, 4);
    if (calls.mute.count(target)) {
      const auto limit = pos - std::min<Address>(i, 12 * 4);
      const auto on = definition(elf, limit, pos, 2), delay = definition(elf, limit, pos, 4);
      if (!on || (on->op != 0x2a1f03e2 && on->op != 0x52800002) || !delay || !delay->movz()) continue;
      if (delay->imm() != 650 && (delay->imm() < 1000 || delay->imm() > 3000)) continue;
      found.delay = *delay;
      ++delays;
    } else if (calls.sleep.count(target)) {
      const auto limit = pos - std::min<Address>(i, 8 * 4);
      const auto mul = definition(elf, limit, pos, 0);
      if (!mul || (mul->op & 0xffe0fc1f) != 0x1b007c00) continue;
      const unsigned a = (mul->op >> 5) & 31, b = (mul->op >> 16) & 31;
      for (unsigned reg : {a, b}) {
        const auto scale = definition(elf, limit, mul->pos, reg);
        if (scale && scale->movz() && (scale->imm() == 1000 || scale->imm() == 200)) {
          found.scale = scale;
          ++scales;
        }
      }
    }
  }
  require(delays == 1, "ミュート解除の遅延指定を一意に特定できません");
  if (scales != 1) found.scale.reset();
  return found;
}

enum class Check { Compatible, Patched, Complete };

void verify(const Bytes &data, Check mode) {
  const auto sites = inspect(data);
  if (mode != Check::Compatible) require(sites.delay.imm() == 650, "ミュート解除の遅延が未適用です");
  if (mode == Check::Complete && sites.scale)
    require(sites.scale->imm() == 200, "usleep の待機時間が未適用です");
}

void patch(Bytes &data) {
  const auto sites = inspect(data);
  const uint32_t delay = 0x52805144;  // movz w4, #650
  std::memcpy(data.data() + sites.delay.pos, &delay, 4);
  if (sites.scale) {
    const uint32_t scale = 0x52801900 | sites.scale->reg();  // movz wR, #200
    std::memcpy(data.data() + sites.scale->pos, &scale, 4);
  }
}

Bytes readFile(const char *path) {
  const std::unique_ptr<std::FILE, decltype(&std::fclose)> file(std::fopen(path, "rb"), std::fclose);
  auto *fp = file.get();
  const long length = fp && std::fseek(fp, 0, SEEK_END) == 0 ? std::ftell(fp) : -1L;
  require(length >= 64 && length <= 256 * 1024 * 1024, "APM を読み込めないか、長さが不正です");
  Bytes data(static_cast<size_t>(length));
  require(std::fseek(fp, 0, SEEK_SET) == 0 && std::fread(data.data(), 1, data.size(), fp) == data.size() &&
          std::fgetc(fp) == EOF && !std::ferror(fp), "APM の読み込みに失敗しました");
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

void patchFile(const char *input, const char *output) {
  struct stat source{}, target{};
  require(!stat(input, &source) && S_ISREG(source.st_mode), "入力が通常ファイルではありません");
  if (!stat(output, &target)) {
    require(source.st_dev != target.st_dev || source.st_ino != target.st_ino,
            "入力ファイル自体は置換できません");
  } else {
    require(errno == ENOENT, "出力ファイルを確認できません");
  }
  auto data = readFile(input);
  patch(data);

  std::string temp = std::string(output) + ".XXXXXX";
  const int fd = mkstemp(temp.data());
  require(fd >= 0, "一時ファイルを作成できません");
  const bool written = writeAll(fd, data);
  const int closed = close(fd);
  try {
    require(written && !closed, "APM の書き込みまたは同期に失敗しました");
    const auto saved = readFile(temp.c_str());
    require(saved == data, "書き込んだ APM が一致しません");
    verify(saved, Check::Complete);
    require(!std::rename(temp.c_str(), output), "APM の置換に失敗しました");
  } catch (...) {
    std::remove(temp.c_str());
    throw;
  }
}
}

#ifndef PATCHER_TEST
int run_patch_audio_policy(int argc, char **argv) {
  if (argc != 3) {
    std::fprintf(stderr, "使い方：codec_patcher audio-policy <入力> <出力> または codec_patcher audio-policy (--verify-only | --is-patched | --check-compatible) <入力>\n");
    return 2;
  }
  try {
    const std::string_view option(argv[1]);
    if (option == "--verify-only") verify(readFile(argv[2]), Check::Complete);
    else if (option == "--is-patched") verify(readFile(argv[2]), Check::Patched);
    else if (option == "--check-compatible") verify(readFile(argv[2]), Check::Compatible);
    else {
      require(!option.starts_with("--"), "指定したオプションは使えません");
      patchFile(argv[1], argv[2]);
    }
    return 0;
  } catch (const std::exception &error) {
    std::fprintf(stderr, "%s\n", error.what());
    return 1;
  }
}
#endif
