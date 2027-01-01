#include "ElfScanner.h"
#include <algorithm>
#include <bit>
#include <cstring>
#ifdef __ANDROID__
#include <link.h>
#endif

namespace codec {
namespace {
constexpr uint32_t paciasp = 0xd503233f;
constexpr uint32_t saveShadowCallStack = 0xf800865e;
constexpr std::string_view aacChannelError = "Unknown AAC channel_mode={}";
constexpr std::string_view sourceSepLog = "Skipping the codec index for codec index {}";
// 最初の四つは診断用ゲートマスクのビット順と一致させる。
enum TextIndex : size_t {
  AptxHd, Lhdcv5, Opus, Lc3, OpusPriority, HalDisabled, HalUpdate, SinkSupport, Decoder, TextCount,
};
constexpr std::array<std::string_view, TextCount> texts{
    "Disable APTX HD", "Disable LHDCV5", "Disable OPUS", "Disable LC3",
    "OPUS codec disabled, updated priority to ", "disabled APTX HD codec",
    "btif_a2dp_source_update_hal_codec_info", "A2DP_IsSinkCodecSupported", "A2DP_GetDecoderInterface"};
constexpr uint32_t bit(TextIndex index) { return 1u << index; }
constexpr uint32_t otherGates = bit(Lhdcv5) | bit(Opus) | bit(Lc3);
constexpr uint32_t halMarkers = bit(HalDisabled) | bit(HalUpdate);
constexpr Address scanWindow = 0x500;

bool inside(const std::array<Range, 16> &ranges, Address p, size_t size) {
  for (auto r : ranges) {
    if (!r.start)
      break;
    if (r.contains(p, size))
      return true;
  }
  return false;
}

uint32_t word(Address p) {
  uint32_t value;
  std::memcpy(&value, reinterpret_cast<const void *>(p), sizeof(value));
  return value;
}

int64_t signedValue(uint32_t value, unsigned bits) {
  const auto sign = 1u << (bits - 1);
  return static_cast<int64_t>(value ^ sign) - sign;
}

int64_t adrOffset(uint32_t op) {
  return signedValue(((op >> 3) & 0x1ffffc) | ((op >> 29) & 3), 21);
}

bool isBti(uint32_t op) { return op == 0xd503245f || op == 0xd50324df; }

bool isReturn(uint32_t op) {
  return (op & 0xfffffc1f) == 0xd65f0000 || op == 0xd65f0bff || op == 0xd65f0fff;
}

bool isPrologue(Range segment, Address pc) {
  if (!segment.contains(pc, 4))
    return false;
  const auto op = word(pc);
  const auto prev = pc >= segment.start + 4 ? word(pc - 4) : 0;
  // BTI、PAC、シャドウコールスタックが連続する場合は先頭だけを採用する。
  if (isBti(op) || op == paciasp || op == saveShadowCallStack)
    return !((isBti(prev) || prev == saveShadowCallStack) && op == paciasp) &&
           !(op == saveShadowCallStack && (isBti(prev) || prev == paciasp));
  const bool boundary = (prev & 0xfffffc1f) == 0xd65f0000 ||
      (prev & 0xfc000000) == 0x14000000 || prev == 0xd503201f ||
      (prev & 0xffe0001f) == 0xd4200000;
  return boundary && ((op & 0xff8003ff) == 0xd10003ff ||
                      (op & 0xffe003e0) == 0xa9a003e0);
}

Range codeRange(const Image &image, Address pc) {
  for (auto segment : image.executable)
    if (segment.contains(pc, 4))
      return segment;
  return {};
}

// 分岐を越えず、ロードペアの第 2 出力やベースの書き戻しも考慮する。
bool invalidatesPage(uint32_t op, unsigned reg) {
  if ((op & 0x1c000000) == 0x14000000)
    return (op & 0xfffff01f) != 0xd503201f;
  if ((op & 0x0a000000) == 0x08000000) {
    const bool pair = (op & 0x3a000000) == 0x28000000;
    const bool writeBack = pair ? (op & (1u << 23)) :
        (op & 0x3b200400) == 0x38000400;
    if (writeBack && ((op >> 5) & 31) == reg)
      return true;
    if (pair && (op & (1u << 22)) && ((op >> 10) & 31) == reg)
      return true;
    if ((pair || (op & 0x3a000000) == 0x38000000) && !(op & 0x00c00000))
      return false;
  }
  return (op & 31) == reg;
}

// ADD の位置も返し、後続の分岐表や呼び出しの探索起点を合わせる。
Address dataAddress(Range segment, Address pc, Address &addPc, int reg = -1) {
  const auto page = word(pc);
  const auto rd = page & 31;
  if ((page & 0x9f000000) != 0x90000000 || rd == 31 ||
      (reg >= 0 && rd != static_cast<unsigned>(reg)))
    return 0;
  for (Address offset = 4; offset <= 16 && segment.contains(pc, offset + 4); offset += 4) {
    const auto op = word(pc + offset);
    if ((op & 0xffc003e0) == (0x91000000 | (rd << 5))) {
      if ((op & 31) == 31 || (reg >= 0 && (op & 31) != rd))
        return 0;
      addPc = pc + offset;
      return (pc & ~Address{4095}) + adrOffset(page) * 4096 + ((op >> 10) & 4095);
    }
    if (invalidatesPage(op, rd) || isPrologue(segment, pc + offset))
      break;
  }
  return 0;
}

Address branch(Address pc) {
  const auto op = word(pc);
  if ((op & 0xfc000000) != 0x94000000)
    return 0;
  return pc + signedValue(op & 0x3ffffff, 26) * 4;
}

// 複数の関数が一致した場合は選ばない。
struct Candidate {
  Address value{};
  bool conflict{};
  void record(Address p) {
    if (value && value != p)
      conflict = true;
    value = p;
  }
  Address unique() const { return conflict ? 0 : value; }
};

// 文字列参照の前後を含め、次の関数先頭までに mov w0, #0xc2 があることを確認する。
bool rejectsUnsupportedCodec(Range segment, Address start) {
  for (Address pc = start + 4; pc - start <= scanWindow && segment.contains(pc, 4); pc += 4) {
    const auto op = word(pc);
    if (isPrologue(segment, pc))
      break;
    if (op == 0x52801840)
      return true;
  }
  return false;
}

Address findCreate(const Image &image, Address ref, Address supported) {
  bool checked = false;
  const auto segment = codeRange(image, ref);
  for (Address pc = ref + 4; pc <= ref + 0x60 && segment.contains(pc, 4); pc += 4) {
    if (isPrologue(segment, pc))
      break;
    const auto target = branch(pc);
    if (!target)
      continue;
    if (checked) {
      if (target != supported && image.isCode(target) && isPrologue(codeRange(image, target), target))
        return target;
      return 0;
    }
    checked = target == supported;
  }
  return 0;
}

// ADRP と ADD で得た表から 1 バイトを読み、ADR の基準位置に 4 倍して加える。
// レジスタ番号は固定せず、表の参照から間接分岐まで値の受け渡しを確認する。
Address jumpBase(Address pc) {
  const auto tableReg = word(pc + 4) & 31;
  const auto adr = word(pc + 8);
  const auto load = word(pc + 12);
  const auto add = word(pc + 16);
  const auto baseReg = adr & 31;
  const auto indexReg = (load >> 16) & 31;
  const auto offsetReg = load & 31;
  const auto dest = add & 31;
  if ((adr & 0x9f000000) != 0x10000000 || baseReg == 31 || baseReg == tableReg ||
      (load & 0xffe0fc00) != 0x38606800 || ((load >> 5) & 31) != tableReg ||
      indexReg == 31 || indexReg == tableReg || indexReg == baseReg ||
      offsetReg == 31 || offsetReg == baseReg ||
      (add & 0xffffffe0) != (0x8b000800 | (offsetReg << 16) | (baseReg << 5)) ||
      dest == 31 || word(pc + 20) != (0xd61f0000 | (dest << 5)))
    return 0;
  return pc + 8 + adrOffset(adr);
}

struct SinkCase {
  size_t size{};
  Address alloc{}, ctor{};
};

// 隣の分岐先や共通の初期化処理に入った後の BL は採用しない。
SinkCase readSinkCase(const Image &image, const std::array<Address, 3> &entries, size_t index,
                      bool requireCtor = true) {
  SinkCase result{};
  const auto start = entries[index];
  const auto segment = codeRange(image, start);
  for (Address pc = start; pc - start < 12 * 4 && image.isCode(pc); pc += 4) {
    if (pc != start && (pc == entries[0] || pc == entries[1] || pc == entries[2]))
      break;
    const auto op = word(pc);
    if (isPrologue(segment, pc) || (op & 0xfc000000) == 0x14000000 || (op & 0xfe000000) == 0xd6000000)
      break;
    if ((op & 0xffe0001f) == 0x52800000) {
      const auto size = (op >> 5) & 0xffff;
      if (result.size || size < 0x100 || size > 0x1000 || size % 8)
        return {};
      result.size = size;
    } else if ((op & 0xfc000000) == 0x94000000) {
      const auto target = branch(pc);
      if (!result.size || !image.isCode(target))
        return {};
      if (!result.alloc) {
        result.alloc = target;
        if (!requireCtor)
          return result;
      } else {
        if (target == result.alloc || !isPrologue(codeRange(image, target), target))
          return {};
        result.ctor = target;
        return result;
      }
    }
  }
  return {};
}

Address conditional(Address pc, unsigned condition) {
  const auto op = word(pc);
  if ((op & 0xff00001f) != (0x54000000 | condition)) return 0;
  return pc + signedValue((op >> 5) & 0x7ffff, 19) * 4;
}

uint32_t jump(Address from, Address to) {
  return 0x14000000 | (((to - from) >> 2) & 0x3ffffff);
}

Address directTarget(Address pc);
Range functionRange(const Image &image, Address start, size_t limit);

// 加算と比較の間で保存レジスタを MOV または ADRP + ADD で設定する。
// 生成失敗時の CBZ とループ末尾の B が同じ加算に戻ることも確認する。
Address inlineSourceLimit(const Image &image, Range fn, const Targets &out) {
  if (!out.inlineGates() || !fn.contains(out.inlineAptxHdPatch, 4)) return 0;
  const auto args = conditional(out.inlineAptxHdPatch, 1);
  if (!fn.contains(args, 12) || branch(args + 4) != out.create) return 0;
  const auto cbz = word(args + 8);
  if ((cbz & 0xff00001f) != 0xb4000000) return 0;
  const auto loop = args + 8 + signedValue((cbz >> 5) & 0x7ffff, 19) * 4;
  if (!fn.contains(loop, 16)) return 0;
  const auto increment = word(loop), op = word(loop + 4);
  const auto reg = increment & 31, saved = op & 31;
  if (reg < 19 || reg > 28 || saved < 19 || saved > 28 || reg == saved ||
      increment != (0x11000400 | (reg << 5) | reg)) return 0;
  auto cmp = loop + 8;
  if ((op & 0xffe0ffe0) == 0xaa0003e0) {
    const auto source = (op >> 16) & 31;
    if (source < 19 || source > 28 || source == saved) return 0;
  } else {
    Address add{};
    const auto target = dataAddress(fn, loop + 4, add, saved);
    if (add != loop + 8 || !image.isCode(target) || !isPrologue(codeRange(image, target), target)) return 0;
    cmp += 4;
  }
  if (!fn.contains(cmp, 8) || cmp + 8 > out.inlineLc3Patch ||
      word(cmp) != (0x7100201f | (reg << 5))) return 0;
  const auto exit = conditional(cmp + 4, 0);
  if (!fn.contains(exit, 4) || exit <= args + 12 || word(exit - 4) != jump(exit - 4, loop)) return 0;
  return cmp;
}

// ノード確保直後に送信側の最後の番号を超えると受信側へ進む比較を探す。
Candidate sourceListSplit(Range fn, unsigned stockLimit) {
  Candidate split{};
  const auto expected = 0x7100001fu | ((stockLimit - 1) << 10);
  for (auto pc = fn.start; fn.contains(pc, 16); pc += 4) {
    if (word(pc) != 0x52800300 || !branch(pc + 4)) continue;
    for (auto cmp = pc + 8; cmp <= pc + 12; cmp += 4) {
      const auto op = word(cmp);
      if ((op & 0x7f80001f) != 0x7100001f && (op & 0x7f00001f) != 0x6b00001f) continue;
      for (auto q = cmp + 4; q <= cmp + 8 && fn.contains(q, 4); q += 4) {
        const auto sink = conditional(q, 0xc);
        if (!sink) continue;
        // 振り分けのある版で比較値や分岐先が不明なまま生成上限だけを広げない。
        if ((op & 0xfffffc1f) != expected || ((op >> 5) & 31) == 31 ||
            sink <= q || !fn.contains(sink, 4)) split.conflict = true;
        else split.record(cmp);
      }
    }
  }
  return split;
}

// Opus の優先度ログがある初期化関数だけを調べる。複数一致でも他の機能には影響させない。
void findSourceLoopPatch(const Image &image, Address start, Targets &out) {
  const auto fn = functionRange(image, start, 0x800);
  Candidate candidate{};
  if (const auto limit = inlineSourceLimit(image, fn, out)) candidate.record(limit);
  for (auto pc = fn.start; fn.contains(pc, 12); pc += 4) {
    const auto add = word(pc), reg = add & 31;
    if ((add & 0xfffffc00) != 0x11000400 || reg == 31 || ((add >> 5) & 31) != reg) continue;
    const auto cmp = word(pc + 4), limit = (cmp >> 10) & 0xfff;
    if ((cmp & 0xffc003ff) != (0x7100001fu | (reg << 5)) || limit < 8 || limit > 10) continue;
    if ((word(pc + 8) & 0xff00001e) == 0x54000000) candidate.record(pc + 4);
  }
  out.sourceLoopConflict |= candidate.conflict;
  const auto address = candidate.unique();
  if (!address) return;
  out.inlineSourceLoopPatch = address;
  out.inlineSourceLoopOriginal = word(address);
  // ループでは排他的上限、振り分けでは送信側の最後の番号と比較する。
  const auto limit = out.sourceLoopLimit();
  out.inlineSourceLoopReplacement = (out.inlineSourceLoopOriginal & ~(0xfffu << 10)) | (limit << 10);
  const auto stockLimit = (out.inlineSourceLoopOriginal >> 10) & 0xfff;
  const auto split = sourceListSplit(fn, stockLimit);
  out.sourceLoopConflict |= split.conflict;
  if (const auto cmp = split.unique()) {
    out.inlineSourceListSplitPatch = cmp;
    out.inlineSourceListSplitOriginal = word(cmp);
    out.inlineSourceListSplitReplacement = (out.inlineSourceListSplitOriginal & ~(0xfffu << 10)) |
        ((limit - 1) << 10);
  }
}

void findInline(const Image &image, Address start, Address ref, Targets &out) {
  const auto fn = functionRange(image, start, 0x800);
  if (!fn.contains(ref, 4)) return;
  const auto logLimit = ref + 0x60;
  Address log = ref + 4;
  while (log <= logLimit && fn.contains(log, 4) && !branch(log)) log += 4;
  if (log > logLimit || !fn.contains(log, 16) || !image.isCode(branch(log))) return;
  constexpr uint32_t nop = 0xd503201f;
  Address create{}, hd{}, lc3{};
  uint32_t replaceHd = nop;
  if (word(log + 4) == 0x528000c0 && word(log + 8) == 0x12800001) {
    // Android 14 は無効な Opus と通常の生成経路が同じ関数を呼ぶ。
    create = branch(log + 12);
    if (!create) return;
    for (auto p = std::max(start, log - 0x200); p + 24 <= ref; p += 4) {
      const auto reg = (word(p) >> 5) & 31;
      const auto cmp = 0x7100001f | (reg << 5);
      if (reg == 31 || word(p) != (cmp | (3 << 10)) || word(p + 8) != (cmp | (5 << 10)) ||
          word(p + 16) != (cmp | (6 << 10))) continue;
      const auto skip = conditional(p + 4, 0), skip5 = conditional(p + 12, 0);
      const auto args = conditional(p + 20, 1);
      if (args < p + 24 || args + 12 > ref || skip < args + 12 || skip >= ref ||
          skip5 < args + 12 || skip5 >= ref || skip == skip5 ||
          word(args) != (0x2a0003e0 | (reg << 16)) ||
          (word(args + 4) & 0xffe0ffff) != 0x2a0003e1 || branch(args + 8) != create) continue;
      if (hd) {
        out.conflictMask |= SupportBit;
        return;
      }
      hd = p + 4;
      lc3 = p + 12;
      // 優先度指定時は別の CMP から同じ拒否処理に合流する。両経路を一命令で戻す。
      if (word(skip - 8) == word(p)) {
        if (conditional(skip - 4, 1) != p + 8 || word(skip) != 0x52800289) return;
        hd = skip;
        replaceHd = jump(skip, args);
      }
    }
  } else {
    if ((word(log + 4) & 0xffc0001f) != 0xb9400000) return;
    auto p = log + 8;
    // 保存レジスタをゼロにする MOV だけを一命令許可する。
    const auto op = word(p), reg = op & 31;
    if ((op & 0xffffffe0) == 0x2a1f03e0 && reg >= 19 && reg <= 28) p += 4;
    // Android 15 は別のレジスタから w0 を設定する経路を飛び越える。
    if (word(p) == 0x14000002) {
      if (!fn.contains(p, 8) || (word(p + 4) & 0xffe0ffff) != 0x2a0003e0) return;
      p += 8;
    }
    if (!fn.contains(p, 32)) return;
    // アライメント用の NOP があっても、分岐先と置換先は必ず引数のロードに合わせる。
    const auto callSite = word(p + 24) == nop ? p + 28 : p + 24;
    if (!fn.contains(callSite, 8) || word(p) != 0x7100141f || word(p + 8) != 0x71000c1f ||
        conditional(p + 12, 1) != callSite || (word(p + 16) & 0xffe0001f) != 0x52800008 ||
        (word(p + 20) & 0xfc000000) != 0x14000000 ||
        (word(callSite) & 0xffc0001f) != 0xb9400001) return;
    const auto skip = conditional(p + 4, 0);
    if (!fn.contains(skip, 8) || skip >= ref || directTarget(p + 20) != skip + 4 ||
        (word(skip) & 0xffe0001f) != 0x52800008) return;
    create = branch(callSite + 4);
    hd = p + 12;
    lc3 = p + 4;
    replaceHd = jump(hd, callSite);
  }
  if (!hd || !image.isCode(create) || fn.contains(create, 4) || create == branch(log) ||
      !isPrologue(codeRange(image, create), create)) return;
  out.create = create;
  out.inlineAptxHdPatch = hd;
  out.inlineLc3Patch = lc3;
  out.inlineAptxHdOriginal = word(hd);
  out.inlineLc3Original = word(lc3);
  out.inlineAptxHdReplacement = replaceHd;
  out.inlineLc3Replacement = nop;
  out.gateMask = bit(AptxHd) | bit(Lc3);
}

std::string_view constant(const Image &image, Address address) {
  for (auto r : image.constants) {
    if (!r.contains(address, 1)) continue;
    auto data = reinterpret_cast<const char *>(address);
    const auto limit = std::min<size_t>(128, r.end - address);
    auto length = strnlen(data, limit);
    if (length < limit) return {data, length};
    break;
  }
  return {};
}

struct CreateCases {
  std::array<Address, 19> entries{};
  size_t initSlot{};
  bool conflict{};
  std::array<Address, 3> group(unsigned first, unsigned last) const {
    return {entries[first], entries[first + 1], entries[last]};
  }
};

// 分岐表と比較木を同じ番号表に変換する。初期化失敗時のデストラクタは除く。
CreateCases createCases(const Image &image, Address create) {
  CreateCases result{};
  auto fn = functionRange(image, create, 0x400);
  bool tableFound = false;
  unsigned indexReg = 31;
  for (auto pc = fn.start; fn.contains(pc, 8); pc += 4) {
    const auto op = word(pc);
    if ((op & 0xffc003ff) == 0xf9400108 && word(pc + 4) == 0xd63f0100) {
      const auto slot = (op >> 10) & 4095;
      if (slot >= 4) {
        if (result.initSlot) result.conflict = true;
        result.initSlot = slot;
      }
    }
    if ((op & 0xffc0001f) == 0x7100001f) {
      auto k = (op >> 10) & 4095;
      const auto reg = (op >> 5) & 31;
      if (reg == 31 || k >= result.entries.size()) continue;
      auto entry = conditional(pc + 4, 0);
      if (!entry && fn.contains(conditional(pc + 4, 1), 4)) entry = pc + 8;
      if (!fn.contains(entry, 4) || (word(entry) & 0xffe0001f) != 0x52800000) continue;
      if (tableFound || (indexReg != 31 && indexReg != reg) || result.entries[k]) result.conflict = true;
      indexReg = reg;
      result.entries[k] = entry;
      continue;
    }
    Address add{};
    auto table = dataAddress(fn, pc, add);
    if (!table || !fn.contains(add, 20)) continue;
    const auto base = jumpBase(add - 4);
    if (!base || !fn.contains(base, 4)) continue;
    unsigned limit = result.entries.size() - 1;
    if (pc >= create + 8 && conditional(pc - 4, 8) &&
        (word(pc - 8) & 0xffc0001f) == 0x7100001f)
      limit = (word(pc - 8) >> 10) & 4095;
    else if (pc >= create + 16 && conditional(pc - 8, 8) &&
             (word(pc - 16) & 0xffc0001f) == 0x7100001f &&
             (word(pc - 4) & 0xffe0ffe0) == 0x2a0003e0 &&
             ((word(pc - 4) >> 16) & 31) == ((word(pc - 16) >> 5) & 31))
      limit = (word(pc - 16) >> 10) & 4095;
    // Android 14 の後段の表は上限 11 で、先頭の表とは別に全コーデックを生成する。
    if (limit < 10 || limit >= result.entries.size() ||
        (add + 20 > create + 0x120 && limit != 11)) continue;
    if (tableFound || indexReg != 31) result.conflict = true;
    tableFound = true;
    for (unsigned k = 0; k <= limit && inside(image.constants, table, k + 1); ++k) {
      auto entry = base + 4 * reinterpret_cast<const uint8_t *>(table)[k];
      if (fn.contains(entry, 4)) result.entries[k] = entry;
    }
  }
  return result;
}

bool ctorReferences(const Image &image, Address ctor, std::string_view name) {
  auto fn = functionRange(image, ctor, 0x80);
  for (auto p = fn.start; fn.contains(p, 4) && !branch(p); p += 4) {
    Address add{};
    if (constant(image, dataAddress(fn, p, add)) == name) return true;
  }
  return false;
}

void findAacSinkCtor(const Image &image, Address createFn, Targets &out) {
  const auto cases = createCases(image, createFn);
  if (cases.conflict) {
    out.conflictMask |= CtorBit;
    return;
  }
  out.initSlot = cases.initSlot;
  SinkCase found{};
  int first = -1, last = -1;
  for (unsigned k = 8; k + 2 < cases.entries.size(); ++k) {
    // 旧版では AAC と Opus の間に LDAC が入る。両方の名前を確認して区別する。
    const auto entries = cases.group(k, k + 2);
    if (!entries[0] || !entries[1] || !entries[2] || entries[0] == entries[1] ||
        entries[1] == entries[2] || entries[0] == entries[2]) continue;
    const auto aac = readSinkCase(image, entries, 1);
    if (!aac.ctor || ctorReferences(image, aac.ctor, "LDAC SINK")) continue;
    auto opusIndex = k + 2;
    auto opus = readSinkCase(image, entries, 2);
    if (opus.ctor && ctorReferences(image, opus.ctor, "LDAC SINK")) {
      if (++opusIndex >= cases.entries.size()) continue;
      opus = readSinkCase(image, cases.group(k, opusIndex), 2);
      if (!opus.ctor || !ctorReferences(image, opus.ctor, "Opus SINK")) continue;
    } else if (k < 10) continue;
    const auto sbc = readSinkCase(image, entries, 0, false);
    if (sbc.size != aac.size || opus.size != aac.size ||
        sbc.alloc != aac.alloc || opus.alloc != aac.alloc) continue;
    if (found.ctor) {
      out.conflictMask |= CtorBit;
      return;
    }
    found = aac;
    first = k;
    last = opusIndex;
  }
  if (found.ctor) {
    out.aacSinkSize = found.size;
    out.aacSinkAlloc = found.alloc;
    out.aacSinkCtor = found.ctor;
    out.sinkSbcIndex = first;
    out.sinkAacIndex = first + 1;
    out.sinkOpusIndex = last;
  }
}

void findHal(const Image &image, Address start, Targets &out) {
  if (!start)
    return;
  if (start == out.supported || start == out.create) {
    out.conflictMask |= HalBit;
    return;
  }
  const auto segment = codeRange(image, start);
  for (Address pc = start + 4; pc + 16 < start + 0x200 && segment.contains(pc, 20); pc += 4) {
    if (isPrologue(segment, pc))
      break;
    if (pc < start + 8 || word(pc) != 0xf9402008 ||
        (word(pc - 4) & 0xff00001f) != 0xb4000000 || (word(pc + 4) & 0xff00001f) != 0xb4000008)
      continue;
    const auto getter = branch(pc - 8);
    Address addPc{};
    auto info = dataAddress(segment, pc + 8, addPc, 0);
    // Android 14 はループ外でアドレスを確定し、保存レジスタから渡す。
    if ((word(pc + 8) & 0xffe0ffff) == 0xaa0003e0) {
      const auto reg = (word(pc + 8) >> 16) & 31;
      if (reg < 19 || reg > 28) continue;
      for (auto q = start; q < pc; q += 4) {
        Address add{};
        if (auto value = dataAddress(segment, q, add, reg)) {
          info = value;
          q = add;
        } else if ((word(q) & 0x1c000000) != 0x14000000 && invalidatesPage(word(q), reg)) {
          info = 0;
        }
      }
      addPc = pc + 8;
    }
    if (!info || !segment.contains(addPc, 8) || word(addPc + 4) != 0xd63f0100)
      continue;
    if (!image.isCode(getter) || getter == start || getter == out.supported ||
        getter == out.create || !inside(image.writable, info, sizeof(void *)))
      continue;
    if (out.update) {
      out.conflictMask |= HalBit;
      out.update = out.getInterface = out.halInfo = 0;
      return;
    }
    out.update = start;
    out.getInterface = getter;
    out.halInfo = info;
  }
}

#ifdef __ANDROID__
void readNotes(Image &image, Address p, size_t bytes) {
  if (!image.canRead(p, bytes))
    return;
  const auto end = p + bytes;
  while (end - p >= sizeof(ElfW(Nhdr))) {
    ElfW(Nhdr) note;
    std::memcpy(&note, reinterpret_cast<const void *>(p), sizeof(note));
    p += sizeof(note);
    const size_t names = (size_t(note.n_namesz) + 3) & ~size_t{3};
    const size_t data = (size_t(note.n_descsz) + 3) & ~size_t{3};
    if (names + data > end - p)
      break;
    if (note.n_type == NT_GNU_BUILD_ID && note.n_namesz == 4 &&
        !std::memcmp(reinterpret_cast<const void *>(p), "GNU", 4) && data <= 64) {
      constexpr char digits[] = "0123456789abcdef";
      auto id = reinterpret_cast<const uint8_t *>(p + names);
      for (size_t i = 0; i < note.n_descsz; ++i) {
        image.buildId[2 * i] = digits[id[i] >> 4];
        image.buildId[2 * i + 1] = digits[id[i] & 15];
      }
      image.buildId[2 * note.n_descsz] = 0;
      return;
    }
    p += names + data;
  }
}

int inspect(dl_phdr_info *dso, size_t, void *context) {
  if (!dso || !dso->dlpi_name || !isBluetooth(dso->dlpi_name))
    return 0;
  auto &image = *static_cast<Image *>(context);
  if (image.found) {
    image = {};
    return 1;
  }
  size_t reads = 0, codes = 0, constants = 0, writes = 0;
  for (size_t i = 0; i < dso->dlpi_phnum; ++i) {
    const auto &h = dso->dlpi_phdr[i];
    if (h.p_type != PT_LOAD)
      continue;
    const auto start = dso->dlpi_addr + h.p_vaddr;
    if (reads == image.readable.size() || start < dso->dlpi_addr ||
        h.p_memsz > UINTPTR_MAX - start || h.p_filesz > h.p_memsz)
      return 1;
    if (!image.baseAddress || start < image.baseAddress)
      image.baseAddress = start;
    if (!(h.p_flags & PF_R))
      continue;
    const Range range{start, start + h.p_memsz};
    image.readable[reads++] = range;
    if (h.p_flags & PF_W)
      image.writable[writes++] = range;
    else if (h.p_flags & PF_X)
      image.executable[codes++] = {start, start + h.p_filesz};
    else
      image.constants[constants++] = {start, start + h.p_filesz};
  }
  for (size_t i = 0; i < dso->dlpi_phnum; ++i) {
    const auto &h = dso->dlpi_phdr[i];
    if (h.p_type == PT_NOTE)
      readNotes(image, dso->dlpi_addr + h.p_vaddr, h.p_filesz);
  }
  image.found = true;
  return 0;
}
#endif
}

bool Image::canRead(Address p, size_t size) const { return inside(readable, p, size); }
bool Image::isCode(Address p) const { return !(p & 3) && inside(executable, p, 4); }
bool preservesRegister(uint32_t op, unsigned reg) {
  if (op == 0xd503201f) return true;
  // 即値演算、レジスタ演算、通常のロード・ストアに限定する。未知の命令では打ち切る。
  if ((op & 0x1c000000) == 0x10000000 || (op & 0x0e000000) == 0x0a000000 ||
      (op & 0xfff00000) == 0xd5300000) return (op & 31) != reg;
  // アトミック命令ではストアと同じビット配置でも汎用レジスタに値を返すことがある。
  if ((op & 0x3a000000) == 0x28000000 || (op & 0x3b000000) == 0x39000000 ||
      (op & 0x3b200000) == 0x38000000 || (op & 0x3b200c00) == 0x38200800)
    return !invalidatesPage(op, reg);
  return false;
}
bool isBluetooth(std::string_view name) {
  return name == "libbluetooth_jni.so" || name.ends_with("/libbluetooth_jni.so");
}

Image findImage() {
  Image image{};
#ifdef __ANDROID__
  dl_iterate_phdr(inspect, &image);
#endif
  return image;
}

namespace {
void findAvdtBuilder(const Image &, Address, Candidate &);

// キーを x0 に設定した直後の最初の呼び出しだけを数える。分岐や引数の再代入を越えない。
struct PropertyCalls {
  Candidate target{};
  Address firstCall{};
  bool repeated{};

  void observe(const Image &image, Range segment, Address load) {
    if ((word(load) & 31) != 0) return;
    for (Address offset = 4; offset <= 6 * 4 && segment.contains(load, offset + 4); offset += 4) {
      const auto pc = load + offset;
      const auto callee = branch(pc);
      if (callee) {
        if (!image.isCode(callee)) return;
        target.record(callee);
        if (!firstCall) firstCall = pc;
        if (firstCall != pc) repeated = true;
        return;
      }
      if (invalidatesPage(word(pc), 0) || isPrologue(segment, pc)) return;
    }
  }
};

// 参照回数によらず、値と有効フラグを w0 にまとめる命令まで確認する。
bool returnsOptionalBool(const Image &image, Address start) {
  if (!start || !isPrologue(codeRange(image, start), start)) return false;
  const auto fn = functionRange(image, start, scanWindow);
  for (auto pc = fn.start + 4; pc < fn.end; pc += 4) {
    const auto op = word(pc);
    if ((op & 0xffe0fc1f) == 0x2a002000) return true;
    if (isReturn(op)) break;
  }
  return false;
}

bool invalidatesRegister(uint32_t op, unsigned reg) {
  // 空配列などを除外する条件分岐は、分岐しない経路のレジスタを変更しない。
  if ((op & 0xff000010) == 0x54000000 ||
      (op & 0x7e000000) == 0x34000000 ||
      (op & 0x7e000000) == 0x36000000) return false;
  // スタック保護用の MRS は出力先だけを書き換える。
  if ((op & 0xfff00000) == 0xd5300000) return (op & 31) == reg;
  return invalidatesPage(op, reg);
}

// 「Override」の先頭 2 バイトに続く 3 個の MOVK が同じレジスタで定数を完成させることを確認する。
bool loadsOverride(Range segment, Address pc) {
  const auto first = word(pc);
  const auto reg = first & 31;
  if ((first & ~31u) != (0xd2800000u | (0x764fu << 5)) || reg == 31) return false;
  constexpr uint32_t parts[] = {0, 0x7265, 0x6972, 0x6564};
  unsigned seen = 0;
  for (Address offset = 4; offset <= 40 && segment.contains(pc, offset + 4); offset += 4) {
    const auto op = word(pc + offset);
    if ((op & 0xff80001f) == (0xf2800000u | reg)) {
      const auto part = (op >> 21) & 3;
      if (!part || ((op >> 5) & 0xffff) != parts[part] || (seen & (1u << part))) return false;
      seen |= 1u << part;
      if (seen == 0xe) return true;
    } else if (invalidatesRegister(op, reg) || isPrologue(segment, pc + offset)) {
      return false;
    }
  }
  return false;
}

Address prologueStart(Range segment, Address load, Address limit) {
  // フレーム確保の直前に並ぶ BTI・PAC・シャドウコールスタック退避を入口に含める。
  const auto entry = [&](Address pc) {
    while (pc >= segment.start + 4) {
      const auto prev = word(pc - 4);
      if (!isBti(prev) && prev != paciasp && prev != saveShadowCallStack) break;
      pc -= 4;
      if (isPrologue(segment, pc)) break;
    }
    return pc;
  };
  Address frame = 0;
  for (Address pc = load; pc > segment.start && load - pc < limit;) {
    const auto op = word(pc -= 4);
    if (isReturn(op)) break;
    if (op == paciasp) return entry(pc);
    const bool subSp = (op & 0xff8003ff) == 0xd10003ff;
    const bool pushFrame = (op & 0xffc07fff) == 0xa9807bfd;
    if (subSp || pushFrame) return entry(pc);
    // オフセット指定の STP の前に SUB や PACIASP があればそちらを優先する。
    if ((op & 0xffc07fff) == 0xa9007bfd) frame = entry(pc);
  }
  return frame;
}

// 最後の送受信 UUID の判定後、開始番号をゼロにした経路だけを追う。
// 受信側では上限を先に設定してから開始番号に 12 や 13 を代入する版もある。
Candidate sourceSepLimit(Range setup, unsigned indexReg, unsigned limitReg) {
  Address source{}, sink{};
  for (auto pc = setup.start; pc < setup.end; pc += 4) {
    const auto op = word(pc);
    if ((op & 31) == 31) continue;
    if ((op & ~31u) == 0x52822140) source = pc;
    if ((op & ~31u) == 0x52822160) sink = pc;
  }
  if (!source || !sink) return {};
  setup.start = std::max(source, sink) + 4;
  // A25 では UUID 不一致時の既定経路にも同じ MOV がある。送信側の開始点を
  // 一致時の経路に限定し、そこから共通の上限設定への分岐は許可する。
  auto end = setup.end;
  if (source > sink && setup.contains(source + 4, 8)) {
    const auto cmp = word(source + 4);
    const auto other = conditional(source + 8, 1);
    if ((cmp & 0xfffffc1f) == (0x6b00001f | ((word(source) & 31) << 16)) &&
        other > source + 8 && setup.contains(other, 4)) {
      setup.start = source + 12;
      end = other;
    }
  }
  Candidate candidate{};
  for (auto pc = setup.start; pc < end; pc += 4) {
    if (word(pc) != (0x2a1f03e0 | indexReg)) continue;
    for (auto q = pc + 4; q <= pc + 16 && q < end; q += 4) {
      const auto op = word(q);
      const bool jumpToLimit = (op & 0xfc000000) == 0x14000000;
      const auto mov = jumpToLimit ? directTarget(q) : q;
      if (setup.contains(mov, 4) && (word(mov) & 0xffe0001f) == (0x52800000 | limitReg))
        candidate.record(mov);
      if (invalidatesPage(op, indexReg)) break;
    }
  }
  // 分岐先が受信上限で、その後に受信側の開始番号が入る場合は採用しない。
  if (const auto mov = candidate.unique()) {
    for (auto pc = mov + 4; pc <= mov + 16 && pc < setup.end; pc += 4) {
      const auto op = word(pc);
      if ((op & 0xffe0001f) == (0x52800000 | indexReg)) return {};
      if (invalidatesPage(op, indexReg)) break;
    }
  }
  return candidate;
}

// 各 32 バイト要素のアドレス計算について、同じ添字を検査する CMP と B.HS を照合する。
// 比較と分岐の間にストアが入る版もある。別の要素の検査は流用しない。
bool sourceSepBounds(Range body, uint32_t &capacity) {
  uint32_t minimum = UINT32_MAX;
  bool complete = true;
  auto begin = body.start;
  for (auto pc = body.start; pc < body.end; pc += 4) {
    const auto add = word(pc);
    if ((add & 0xffe0fc00) != 0x8b001400) continue;
    const auto index = (add >> 16) & 31;
    bool guarded = false, hasBoundsBranch = false;
    for (auto q = pc; q > begin && pc - q < 24;) {
      const auto op = word(q -= 4);
      if (conditional(q, 2) > pc) {
        hasBoundsBranch = true;
      } else if (hasBoundsBranch && (op & 0xffc003ff) == (0x7100001f | (index << 5))) {
        minimum = std::min(minimum, (op >> 10) & 0xfff);
        guarded = true;
        hasBoundsBranch = false;
      } else if (invalidatesPage(op, index) || ((op & 0x0a000000) != 0x08000000 && op != 0xd503201f)) {
        break;
      }
    }
    complete &= guarded && index != 31;
    begin = pc + 4;
  }
  if (minimum == UINT32_MAX) return false;
  capacity = minimum;
  return complete;
}

// 送信側だけが第 2 引数のハンドルを照合する。ログ出力の長さは機種ごとに異なるので、
// ループの出口から逆算して、照合失敗時の戻り先と一致時の二つの書き込みを確認する。
bool sourceSepAdjustLoop(Range fn, Address loop, unsigned limit) {
  const auto increment = word(loop), advance = word(loop + 4);
  const auto cmp = word(loop + 8), stock = (cmp >> 10) & 0xfff;
  const auto index = (cmp >> 5) & 31, ptr = advance & 31;
  if ((cmp & 0xffc0001f) != 0xf100001f ||
      increment != (0x91000400 | (index << 5) | index) ||
      advance != (0x91008000 | (ptr << 5) | ptr) ||
      (stock < limit && (stock < 8 || stock > 10))) return false;
  const auto exit = conditional(loop + 12, 0);
  constexpr size_t tailSize = 11 * 4;
  if (!fn.contains(exit, 4) || exit < loop + 16 + tailSize) return false;
  const auto check = exit - tailSize;
  const auto load = word(check), value = load & 31, cbz = word(check + 4);
  const auto handleCmp = word(check + 8), handle = (handleCmp >> 16) & 31;
  if (value == 31 || load != (0x385fe000 | (ptr << 5) | value) ||
      (cbz & 0xff00001f) != (0x34000000 | value) ||
      check + 4 + signedValue((cbz >> 5) & 0x7ffff, 19) * 4 != loop ||
      handleCmp != (0x6b00001f | (handle << 16) | (value << 5)) ||
      conditional(check + 12, 1) != loop) return false;

  // seps[0] は SCB + 0x10、各要素は 32 バイト。設定領域に達する拡張は拒否する。
  const auto cfg = word(check + 16), scb = (cfg >> 5) & 31, cfgOff = (cfg >> 10) & 0xfff;
  const auto tbz = word(check + 28);
  if ((cfg & 0xffc0001f) != 0x91000001 || cfgOff < 0x10 + std::max(limit, stock) * 0x20 ||
      word(check + 20) != (0xaa0003e0 | (ptr << 16)) || !branch(check + 24) ||
      (tbz & 0xfff8001f) != 0x36000000 ||
      check + 28 + signedValue((tbz >> 5) & 0x3fff, 14) * 4 != loop) return false;
  const auto storeIndex = word(exit - 12), reload = word(exit - 8), storeHandle = word(exit - 4);
  const auto handleOff = (storeHandle >> 10) & 0xfff, loaded = reload & 31;
  if ((storeIndex & 0xffc003ff) != (0x39000000 | (scb << 5) | index) ||
      (reload & ~31u) != (0x385fe000 | (ptr << 5)) || loaded == 31 || loaded == scb ||
      (storeHandle & 0xffc003ff) != (0x39000000 | (scb << 5) | loaded) ||
      handleOff < cfgOff || ((storeIndex >> 10) & 0xfff) != handleOff + 6) return false;

  // 呼び出しをまたぐ四つの値が別々の保存レジスタにあり、同じ SCB を指すことを確認する。
  uint32_t saved = 0;
  for (auto reg : {index, ptr, handle, scb}) {
    if (reg < 19 || reg > 28 || reg == value || (saved & (1u << reg))) return false;
    saved |= 1u << reg;
  }
  bool hasScb = false, hasHandle = false, hasIndex = false, hasPtr = false;
  for (auto pc = fn.start; pc < loop; pc += 4) {
    const auto op = word(pc);
    if (op == (0xaa0003e0 | scb)) hasScb = true;
    if (op == (0x12001c20 | handle)) hasHandle = true;
    if (op == (0xaa1f03e0 | index)) hasIndex = true;
    if (hasScb && op == (0x91004800 | (scb << 5) | ptr)) hasPtr = true;
  }
  return hasHandle && hasIndex && hasPtr;
}

// 登録上限が既に十分な One UI 9 でも、ハンドル検索の上限は別に検証する。
void findSourceSepAdjustPatch(const Image &image, const Candidate &function, Targets &out) {
  out.sourceLoopConflict |= function.conflict;
  if (!function.unique() || (out.sourceSepRequired && !out.sourceSepReady)) return;
  const auto fn = functionRange(image, function.value, scanWindow);
  const auto limit = out.sourceLoopLimit();
  Candidate candidate{};
  for (auto pc = fn.start; fn.contains(pc, 16); pc += 4) {
    if (sourceSepAdjustLoop(fn, pc, limit)) candidate.record(pc + 8);
  }
  out.sourceLoopConflict |= candidate.conflict;
  const auto cmp = candidate.unique();
  if (!cmp) return;
  out.sourceSepAdjustStockLimit = (word(cmp) >> 10) & 0xfff;
  if (out.sourceSepAdjustStockLimit < limit) {
    out.sourceSepAdjustPatch = cmp;
    out.sourceSepAdjustOriginal = word(cmp);
    out.sourceSepAdjustReplacement = (out.sourceSepAdjustOriginal & ~(0xfffu << 10)) | (limit << 10);
  }
  out.sourceSepAdjustReady = true;
}

// 通常の文字列走査で参照を収集し、受信 SBC の番号が確定してから上限を判定する。
struct SourceSepScan {
  Candidate function{}, loop{};
  Address loopEnd{};

  void observe(const Image &image, Range segment, Address start, Address ref) {
    // 登録処理がインライン化された版では、先頭からログまで約 0x1250 バイトあり、
    // 途中の早期リターンで逆向きの探索が止まる。その場合は順方向で確認した入口を使う。
    constexpr size_t window = 0x2000;
    const auto entry = prologueStart(segment, ref, window);
    const auto fn = functionRange(image, entry ? entry : start, window);
    if (!fn.contains(ref, 4)) {
      function.conflict = true;
      return;
    }
    function.record(fn.start);
    for (auto pc = ref; pc <= ref + 0x80 && fn.contains(pc, 12); pc += 4) {
      const auto add = word(pc), index = add & 31;
      if (index == 31 || add != (0x11000400 | (index << 5) | index)) continue;
      const auto end = conditional(pc + 8, 0);
      if (end <= pc + 8 || !fn.contains(end, 4)) continue;
      const auto cmp = word(pc + 4);
      const auto left = (cmp >> 5) & 31, right = (cmp >> 16) & 31;
      if ((cmp & 0xffc003ff) == (0x7100001f | (index << 5)) ||
          ((cmp & 0xffe0fc1f) == 0x6b00001f && left != 31 && right != 31 && left != right &&
           (index == left || index == right))) {
        loop.record(pc);
        loopEnd = end;
      }
    }
  }

  void findSourceSepLoopPatch(const Image &image, Targets &out) const {
    out.sourceSepRequired = function.value || function.conflict;
    // 文字列だけが残り、参照命令を解決できない版でも未検証の拡張を許可しない。
    if (!out.sourceSepRequired) {
      for (const auto range : image.constants) {
        if (!range.start) break;
        if (!range.contains(range.start, sourceSepLog.size())) continue;
        const std::string_view data(reinterpret_cast<const char *>(range.start), range.end - range.start);
        if (data.find(sourceSepLog) != data.npos) {
          out.sourceSepRequired = true;
          break;
        }
      }
      return;
    }
    out.sourceLoopConflict |= function.conflict || loop.conflict;
    const auto pc = loop.unique();
    if (!function.unique() || !pc) return;
    const auto cmp = word(pc + 4);
    Address mov{};
    if ((cmp & 0xffe0fc1f) == 0x6b00001f) {
      const auto index = word(pc) & 31, left = (cmp >> 5) & 31, right = (cmp >> 16) & 31;
      const auto candidate = sourceSepLimit({function.value, pc}, index, left == index ? right : left);
      out.sourceLoopConflict |= candidate.conflict;
      mov = candidate.unique();
      if (!mov || !image.isCode(mov)) return;
      out.sourceSepStockLimit = (word(mov) >> 5) & 0xffff;
    } else {
      out.sourceSepStockLimit = (cmp >> 10) & 0xfff;
    }
    const auto limit = out.sourceLoopLimit();
    if (out.sourceSepStockLimit >= limit) {
      out.sourceSepReady = true;
      return;
    }
    // One UI 7 の即値比較は診断だけに使う。配列が狭い版や検査の欠けた版も変更しない。
    const Range body{pc + 12, loopEnd};
    if (!sourceSepBounds(body, out.sourceSepCapacity) || out.sourceSepCapacity < limit ||
        !mov || !out.sourceSepStockLimit) return;
    out.sourceSepLoopPatch = mov;
    out.sourceSepLoopOriginal = word(mov);
    out.sourceSepLoopReplacement = (out.sourceSepLoopOriginal & ~(0xffffu << 5)) | (limit << 5);
    out.sourceSepReady = true;
  }
};

// レジスタ退避と交互に並ぶこともあるため、確定した入口から即値ロード直前までを調べる。
bool hasCallContextFields(Address start, Address load) {
  bool readsCall = false, writesVoip = false;
  for (Address pc = start; pc < load; pc += 4) {
    const auto op = word(pc);
    if ((op & ~31u) == (0x39400000u | (0x0eu << 10))) readsCall = true;
    if ((op & ~31u) == (0x39000000u | (0x0fu << 10))) writesVoip = true;
  }
  return readsCall && writesVoip;
}

// 純正は両方向をまとめてゼロ初期化する場合と、方向別に半語を書き込む場合がある。
bool hasEncodingContextFields(Range fn) {
  bool writesSink = false, writesSource = false, readsCall = false, writesVoip = false;
  for (Address pc = fn.start; pc < fn.end; pc += 4) {
    const auto op = word(pc);
    if (isReturn(op)) break;
    const auto base = (op >> 5) & 31;
    if (base == 31) continue;
    const auto access = op & 0xfffffc00u;
    if ((base == 0 || base == 19) &&
        ((access == (0xb9000000u | (0x08u / 4 << 10)) && (op & 31) == 31) ||
         access == (0x79000000u | (0x08u / 2 << 10)))) writesSink = true;
    if (access == (0x79000000u | (0x0au / 2 << 10))) writesSource = true;
    if (access == (0x39400000u | (0x0eu << 10))) readsCall = true;
    if (access == (0x39000000u | (0x0fu << 10))) writesVoip = true;
  }
  return writesSink && writesSource && readsCall && writesVoip;
}

// 無条件分岐や呼び出しを越えず、使用したレジスタを最後に定義した命令まで戻る。
Address previousDefinition(Range fn, Address pc, unsigned reg) {
  while (pc > fn.start) {
    const auto op = word(pc -= 4);
    if (invalidatesRegister(op, reg)) return pc;
  }
  return 0;
}

// 別の定数の一部を混ぜないよう、同じレジスタの MOVK 3 個と MOVZ を逆順にたどる。
uint64_t leAudioStrideFactor(Range fn, Address pc, unsigned reg) {
  uint64_t inverse = 0;
  unsigned parts = 0;
  while ((pc = previousDefinition(fn, pc, reg))) {
    const auto op = word(pc);
    const auto part = (op >> 21) & 3;
    if (parts & (1u << part)) return 0;
    parts |= 1u << part;
    inverse |= uint64_t((op >> 5) & 0xffff) << (16 * part);
    if ((op & 0xff800000) == 0xf2800000) continue;
    if ((op & 0xff800000) != 0xd2800000 || parts != 15 || !(inverse & 1)) return 0;
    // 奇数の逆元は 1 ビットから始め、反復ごとに正しいビット数を倍にする。
    uint64_t factor = 1;
    for (int i = 0; i < 6; ++i) factor *= 2 - inverse * factor;
    return factor;
  }
  return 0;
}

// ASR の出力を消費する MUL だけを使う。乗算がなければ要素サイズは 2 のべき乗。
size_t leAudioStride(Range fn, Address shiftPc) {
  const auto shift = (word(shiftPc) >> 16) & 63;
  const auto reg = word(shiftPc) & 31;
  if (shift < 3 || shift > 12 || reg == 31) return 0;
  uint64_t factor = 0;
  for (auto pc = shiftPc + 4; pc < fn.end; pc += 4) {
    const auto op = word(pc);
    const auto left = (op >> 5) & 31, right = (op >> 16) & 31;
    if ((op & 0xffe0fc00) == 0x9b007c00 && (left == reg || right == reg)) {
      const auto other = left == reg ? right : left;
      if (other == 31 || other == reg || (op & 31) == 31) return 0;
      const auto next = leAudioStrideFactor(fn, pc, other);
      if (!next || next > (0x1000u >> shift) || (factor && factor != next)) return 0;
      factor = next;
    }
    if (invalidatesRegister(op, reg)) break;
  }
  const auto stride = (factor ? factor : 1) << shift;
  // ポインタを進める ADD と照合する。文字列アドレスを作る ADRP + ADD は除外する。
  for (auto pc = shiftPc + 4; pc < fn.end; pc += 4) {
    const auto op = word(pc);
    const auto dest = op & 31;
    if ((op & 0xff800000) != 0x91000000 || dest == 31 || dest != ((op >> 5) & 31)) continue;
    const auto increment = ((op >> 10) & 4095) << ((op & (1u << 22)) ? 12 : 0);
    if (increment != stride) continue;
    const auto previous = previousDefinition(fn, pc, dest);
    if (!previous || (word(previous) & 0x9f000000) != 0x90000000) return stride;
  }
  return 0;
}

void resolveLeAudioPreferredMatch(const Image &image, Targets &out) {
  if (!out.leAudioPreferredMatch) return;
  // S26 Ultra の約 0x410 バイトの関数で、ループ末尾の加算まで照合する。
  const auto fn = functionRange(image, out.leAudioPreferredMatch, scanWindow);
  out.leAudioPreferredMatch = 0;
  Candidate strides[2]{};
  for (auto pc = fn.start; pc < fn.end; pc += 4) {
    const auto shift = word(pc);
    if ((shift & 0xffc0fc00) != 0x9340fc00) continue;
    const auto diff = (shift >> 5) & 31;
    const auto subPc = previousDefinition(fn, pc, diff);
    if (diff == 31 || !subPc || (word(subPc) & 0xffe0fc00) != 0xcb000000) continue;
    const auto begin = (word(subPc) >> 16) & 31, end = (word(subPc) >> 5) & 31;
    if (begin == end || begin == 31 || end == 31) continue;
    // end - begin の両辺は、元の x0 または x1 から同時に読み込まれたものに限る。
    const auto load = previousDefinition(fn, subPc, begin);
    if (!load || load != previousDefinition(fn, subPc, end)) continue;
    const auto pair = word(load);
    const auto argument = (pair >> 5) & 31;
    if ((pair & 0xfffffc1f) != (0xa9400000 | (end << 10) | begin) ||
        argument > 1 || previousDefinition(fn, load, argument)) continue;
    const auto stride = leAudioStride(fn, pc);
    if (!stride) return;
    strides[argument].record(stride);
  }
  out.leAudioPreferredMatch = fn.start;
  out.leAudioAseStride = strides[0].unique();
  out.leAudioReqStride = strides[1].unique();
  if (!out.hasLeAudioPreferredMatch()) {
    out.leAudioPreferredMatch = 0;
    out.leAudioAseStride = out.leAudioReqStride = 0;
  }
}
}

Address findLeAudioContextOverride(const Image &image) {
  Candidate candidate{};
  for (auto segment : image.executable) {
    if (!segment.start) break;
    for (Address pc = segment.start; segment.contains(pc, 16); pc += 4) {
      if (!loadsOverride(segment, pc)) continue;
      auto start = prologueStart(segment, pc, scanWindow);
      // フレーム確保を遅らせた版では、通話フラグの操作が退避命令より前にある。
      // 別の関数を取り込まないよう、最初に確認できた境界で探索を止める。
      if (start && !hasCallContextFields(start, pc) && !isBti(word(start))) {
        for (auto p = start; p > segment.start && pc - p < scanWindow;) {
          const auto op = word(p -= 4);
          if (isBti(op)) {
            start = p;
            break;
          }
          if (isReturn(op) || (op & 0xffe0001f) == 0xd4200000) {
            start = p + 4;
            break;
          }
          if (isPrologue(segment, p) || branch(p)) break;
        }
      }
      if (start && hasCallContextFields(start, pc)) candidate.record(start);
      if (candidate.conflict) return 0;
    }
  }
  return candidate.unique();
}

Address findLeAudioEncodingMetadata(const Image &image) {
  constexpr Address limit = 0x600;
  Candidate candidate{};
  for (auto segment : image.executable) {
    if (!segment.start) break;
    for (Address pc = segment.start; segment.contains(pc, 8); pc += 4) {
      Address addPc{};
      const auto data = dataAddress(segment, pc, addPc);
      if (!data || constant(image, data) != "SetEncodingSessionMetadata") continue;
      const auto start = prologueStart(segment, pc, limit);
      if (!start || start == candidate.value) continue;
      const auto fn = functionRange(image, start, limit);
      if (!fn.contains(addPc, 4) || !hasEncodingContextFields(fn)) continue;
      candidate.record(start);
      if (candidate.conflict) return 0;
    }
  }
  return candidate.unique();
}

namespace {
// 既存の文字列走査に相乗りし、SBC の候補だけを必須マスクと独立に集計する。
struct SbcScan {
  Candidate config{}, fallback{}, update{};
  Address updateLog{};

  void observe(Range segment, Address pc, std::string_view label) {
    Candidate *candidate;
    if (label == "min/max bitpool: source caps min/max = 0x{:x}/0x{:x} sink info min/max = 0x{:x}/0x{:x}"
                 "result min/max = 0x{:x}/0x{:x}") candidate = &config;
    else if (label == "cannot match min/max bitpool: local caps min/max = 0x{:x}/0x{:x} peer info min/max = 0x{:x}/0x{:x}")
      candidate = &fallback;
    else if (label == "MTU={}, peer_mtu={} min_bitpool={} max_bitpool={}") candidate = &update;
    else return;
    for (auto at = pc; at > segment.start && pc - at < 0x4000;) {
      if (!isPrologue(segment, at -= 4)) continue;
      candidate->record(at);
      if (candidate == &update && !updateLog) updateLog = pc;
      return;
    }
  }

  void findSbcSetCodecConfig(const Image &image, Targets &out) const {
    const auto start = config.value ? config.unique() : fallback.unique();
    if (!start) return;
    const auto fn = functionRange(image, start, 0x200);
    Candidate ota{}, source{};
    for (auto pc = start; fn.contains(pc, 4); pc += 4) {
      const auto op = word(pc);
      if (branch(pc) || isReturn(op)) break;
      const auto reg = op & 31;
      if ((op & ~31u) != 0xaa0003e0 || !reg || reg == 31) continue;
      // 同一の this から導かれた三つの配列だけを使う。呼び出しをまたぐ退避レジスタも追跡する。
      std::array<uint32_t, 64> offsets{}, loads{};
      size_t count = 0, loadCount = 0;
      for (auto p = pc + 4; fn.contains(p, 4); p += 4) {
        const auto insn = word(p);
        if (isReturn(insn)) break;
        if (branch(p) || (insn & 0xfffffc1f) == 0xd63f0000) {
          if (reg < 19) break;
          continue;
        }
        if (((insn >> 5) & 31) == reg) {
          const auto off = (insn >> 10) & 0xfff;
          if ((insn & 0xffc00000) == 0x91000000 && count < offsets.size())
            offsets[count++] = off;
          // 整列済みの配列は先頭の 16 バイトを直接読み込む場合がある。
          if ((insn & 0xffc00000) == 0x3dc00000 && count < offsets.size())
            offsets[count++] = off * 16;
          if ((insn & 0xffc00000) == 0x39400000 && off <= 0x400 && loadCount < loads.size())
            loads[loadCount++] = off;
        }
        if ((insn & 0xffc00000) != 0x3dc00000 && invalidatesRegister(insn, reg)) break;
      }
      const auto has = [&](uint32_t off) {
        return std::find(offsets.begin(), offsets.begin() + count, off) != offsets.begin() + count;
      };
      for (size_t i = 0; i < count; ++i) {
        const auto base = offsets[i];
        if (base < 0x100 || base > 0x400 || !has(base + avdtCodecSize) || !has(base + 2 * avdtCodecSize))
          continue;
        ota.record(base);
        for (size_t j = 0; j < loadCount; ++j)
          if (loads[j] > base + 2 * avdtCodecSize) source.record(loads[j]);
      }
    }
    if (!ota.unique() || !source.unique()) return;
    out.sbcSetCodecConfig = start;
    out.sbcOtaCodecConfigOff = ota.unique();
    out.sbcIsSourceOff = source.unique();
  }

  // 引数先頭の周波数とチャンネルモードを半ワードで読むことを確認する。
  static bool readsEncoderParams(const Image &image, Address target) {
    const auto fn = functionRange(image, target, 0x60);
    bool rate = false, mode = false;
    for (auto pc = fn.start; fn.contains(pc, 4); pc += 4) {
      const auto op = word(pc);
      rate |= (op & ~31u) == 0x79400000;
      mode |= (op & ~31u) == 0x79400400;
      if (rate && mode) return true;
      if (isBti(op) || op == paciasp || op == saveShadowCallStack) continue;
      if (isReturn(op) || invalidatesRegister(op, 0)) break;
    }
    return false;
  }

  // 更新ログの直前で、実効 MTU の保存とピア MTU の取得に共通する基点を探す。
  // ピア情報は基点 + 4、Samsung 版の peer_mtu はその先頭から 6 バイトの位置にある。
  Address encoderMtu(const Image &image, Range fn) const {
    Candidate mtu{};
    if (!fn.contains(updateLog, 4)) return 0;
    for (auto pc = std::max(fn.start, updateLog - 0x60); pc < updateLog; pc += 4) {
      Address add{};
      const auto base = dataAddress(fn, pc, add);
      if (!base || (base & 1) || !inside(image.writable, base, 12)) continue;
      const auto reg = word(add) & 31;
      if (reg == 31) continue;
      const auto store = 0x79000000u | (reg << 5);
      const auto load = 0x79401400u | (reg << 5);
      for (auto p = add + 4; p + 4 < updateLog; p += 4) {
        const auto first = word(p), second = word(p + 4);
        if (((first & ~31u) == store && (second & ~31u) == load) ||
            ((first & ~31u) == load && (first & 31) != reg && (second & ~31u) == store)) {
          mtu.record(base);
          break;
        }
        if (branch(p) && reg >= 19 && reg <= 28) continue;
        if (!preservesRegister(first, reg)) break;
      }
    }
    return mtu.unique();
  }

  void findSbcEncoderInit(const Image &image, Targets &out) const {
    if (!update.unique()) return;
    const auto fn = functionRange(image, update.unique(), 0x4000);
    const auto addsToX0 = [](uint32_t op) { return (op & 0xffc0001f) == 0x91000000; };
    Candidate init{};
    Address previous = 0;
    for (auto pc = fn.start + 4; fn.contains(pc, 4); pc += 4) {
      const auto target = branch(pc);
      if (!target) {
        if ((word(pc) & 0xfffffc1f) == 0xd63f0000) previous = 0;
        continue;
      }
      // ログ関数も連続して呼ばれるため、必ず呼び出し先の引数の読み方を照合する。
      const bool repeated = target == previous;
      previous = pc > updateLog ? target : 0;
      if (fn.contains(target, 4) || !image.isCode(target)) continue;
      if (!readsEncoderParams(image, target)) continue;
      const auto prev = word(pc - 4);
      const bool argument = addsToX0(prev) ||
          (pc >= fn.start + 8 && !invalidatesRegister(prev, 0) && addsToX0(word(pc - 8)));
      if (repeated || argument) init.record(target);
    }
    out.sbcEncoderInit = init.unique();
    if (out.sbcEncoderInit) out.sbcEncoderMtu = encoderMtu(image, fn);
  }
};
}

Targets resolve(const Image &image) {
  SbcScan sbc{};
  SourceSepScan sep{};
  Candidate parser{}, builder{}, rejection{}, response{}, abortReq{}, disableCurrentCodec{};
  Candidate preferredMatch{}, sepAdjust{};
  PropertyCalls voice{}, extension{};
  Targets result{};
  Address opusStart{};
  uint32_t anchorGates{}, supportedGates{};
  Candidate anchor{}, supported{}, opus{}, update{}, sinkSupported{}, getDecoder{};
  // 最新の関数先頭を保持し、後方探索と文字列の照合を一度の走査にまとめる。
  for (auto segment : image.executable) {
    if (!segment.start)
      break;
    Address start = 0;
    bool hasMatchName = false, hasMatchLog = false;
    bool hasDisableName = false, hasDisableLog = false;
    bool hasAdjustName = false, hasAdjustLog = false, hasSinkAdjustName = false;
    bool hasOffloadName = false, hasHalConversion = false;
    // ログの出現順に依存しないよう、関数の末尾で単独の判定だけを確定する。
    const auto finishOffload = [&] {
      if (!start || !hasOffloadName) return;
      if (hasHalConversion) {
        result.offloadCheckInHalConfig = true;
        return;
      }
      auto &entries = result.isCodecOffloadingEnabled;
      auto &count = result.isCodecOffloadingEnabledCount;
      if (count == entries.size()) result.isCodecOffloadingEnabledConflict = true;
      else entries[count++] = start;
    };
    unsigned mask = 0;
    for (Address pc = segment.start; segment.contains(pc, 8); pc += 4) {
      if (isPrologue(segment, pc)) {
        finishOffload();
        start = pc;
        hasMatchName = hasMatchLog = false;
        hasDisableName = hasDisableLog = false;
        hasAdjustName = hasAdjustLog = hasSinkAdjustName = false;
        hasOffloadName = hasHalConversion = false;
        mask = 0;
      }
      Address addPc{};
      const auto op = word(pc);
      const bool direct = (op & 0x9f000000) == 0x10000000;
      const Address data = direct ? pc + adrOffset(op) : dataAddress(segment, pc, addPc);
      if (!data) continue;
      const auto label = constant(image, data);
      sbc.observe(segment, pc, label);
      // AIDL、SEH AIDL、HIDL のログが参照する関数名を完全一致で照合する。
      // 同じ入口での複数参照は一つとし、所属が不明な参照があれば部分的に採用しない。
      if (label == "IsCodecOffloadingEnabled") {
        hasOffloadName = true;
        if (!start || pc - start >= 0x4000) result.isCodecOffloadingEnabledConflict = true;
      }
      // 変換処理に判定がインライン化された版では、第 2 引数が HAL の出力先になる。
      if (label == aacChannelError) hasHalConversion = true;
      if (label == aptxVoiceKey) voice.observe(image, segment, direct ? pc : addPc);
      if (label == leCodecExtKey) extension.observe(image, segment, direct ? pc : addPc);
      if (start) {
        if (label == "avdt_msg_prs_cfg") parser.record(start);
        if (label == "avdt_scb_hdl_setconfig_rej") rejection.record(start);
        if (label == "avdt_scb_hdl_setconfig_rsp") response.record(start);
        if (label == "avdt_scb_snd_abort_req") abortReq.record(start);
        // 診断文は送受信で共通なので、同一関数内の関数名も完全一致で確認する。
        if (label == "bta_av_adjust_seps_idx") hasAdjustName = true;
        if (label == "bta_av_sink_adjust_seps_idx") hasSinkAdjustName = true;
        if (label == "avdt_handle: {} codec: {}") hasAdjustLog = true;
        if (hasAdjustName && hasAdjustLog) {
          sepAdjust.record(start);
          sepAdjust.conflict |= hasSinkAdjustName;
        }
        // 同一関数内の名前と診断文を順不同で照合し、必須マスクとは独立に候補を絞る。
        if (label == "DisableCurrentCodec") hasDisableName = true;
        if (label.find("current codec") != std::string_view::npos) hasDisableLog = true;
        if (hasDisableName && hasDisableLog) disableCurrentCodec.record(start);
        if (label == "IsAseConfigMatchedWithPreferredRequirements") hasMatchName = true;
        if (label.find("Channel count not supported") != std::string_view::npos ||
            label.find("Ase cfg: Octets per frame={}") != std::string_view::npos ||
            label.find("Missing sampling frequencies capability") != std::string_view::npos)
          hasMatchLog = true;
        if (hasMatchName && hasMatchLog) preferredMatch.record(start);
      }
      if (direct) continue;
      if (label.empty()) continue;
      if (label == sourceSepLog) sep.observe(image, segment, start, addPc);
      for (size_t i = 0; i < texts.size(); ++i) {
        if (i == OpusPriority || i == HalDisabled) {
          if (label.find(texts[i]) == std::string_view::npos) continue;
        } else if (label != texts[i]) continue;
        if (i == OpusPriority) {
          opus.record(addPc);
          opusStart = start;
        }
        if (!start || pc - start > scanWindow) {
          // 関数を同定できない参照が残る場合、単独のアンカーには頼らない。
          if (i == AptxHd)
            anchor.conflict = true;
          break;
        }
        mask |= 1u << i;
        if (i == AptxHd)
          anchor.record(start);
        // 別関数のログから LHDCv5 対応を推定しない。
        if (mask & bit(AptxHd)) {
          anchorGates = mask & (bit(AptxHd) | otherGates);
          if (mask & otherGates) {
            supported.record(start);
            supportedGates = anchorGates;
          }
        }
        if ((mask & halMarkers) == halMarkers)
          update.record(start);
        if (i == SinkSupport && rejectsUnsupportedCodec(segment, start))
          sinkSupported.record(start);
        if (i == Decoder)
          getDecoder.record(start);
        // 他の候補が競合で除外されても、両方の文字列を参照する入口は採用しない。
        if ((mask & bit(Decoder)) && ((mask & (bit(SinkSupport) | bit(AptxHd))) ||
                                      (mask & halMarkers) == halMarkers))
          getDecoder.conflict = true;
        break;
      }
    }
    finishOffload();
  }
  if (!supported.value) {
    supported = anchor;
    supportedGates = anchorGates;
  }
  if (supported.unique()) result.gateMask = supportedGates;
  if (!supported.value && !supported.conflict && opus.unique() && opusStart)
    findInline(image, opusStart, opus.unique(), result);
  result.hasAptxHdGate = result.gateMask & bit(AptxHd);
  result.hasLhdcv5Gate = result.gateMask & bit(Lhdcv5);
  result.hasOpusGate = result.gateMask & bit(Opus);
  result.hasLc3Gate = result.gateMask & bit(Lc3);
  if (supported.conflict) result.conflictMask |= SupportBit;
  if (opus.conflict) result.conflictMask |= CreateBit;
  if (update.conflict) result.conflictMask |= HalBit;
  if (sinkSupported.conflict) result.conflictMask |= SinkBit;
  if (getDecoder.conflict) result.conflictMask |= DecoderBit;
  result.supported = supported.unique();
  if (result.supported && opus.unique())
    result.create = findCreate(image, opus.unique(), result.supported);
  if (result.supported || result.inlineGates()) {
    if (result.create)
      findAacSinkCtor(image, result.create, result);
    findHal(image, update.unique(), result);
  }
  if (opus.unique() && opusStart && result.sinkSbcIndex > 10)
    findSourceLoopPatch(image, opusStart, result);
  sep.findSourceSepLoopPatch(image, result);
  findSourceSepAdjustPatch(image, sepAdjust, result);
  const auto sink = sinkSupported.unique();
  if (sink && sink != result.supported && sink != result.create && sink != result.update &&
      sink != result.getInterface && sink != result.halInfo)
    result.sinkSupported = sink;
  const auto decoder = getDecoder.unique();
  if (decoder && decoder != result.supported && decoder != result.create && decoder != result.update &&
      decoder != result.getInterface && decoder != result.halInfo && decoder != result.sinkSupported)
    result.getDecoder = decoder;
  if (sink && !result.sinkSupported) result.conflictMask |= SinkBit;
  if (decoder && !result.getDecoder) result.conflictMask |= DecoderBit;
  if (result.supported || result.inlineGates()) result.foundMask |= SupportBit;
  if (result.create) result.foundMask |= CreateBit;
  if (result.update) result.foundMask |= HalBit;
  if (result.sinkSupported) result.foundMask |= SinkBit;
  if (result.getDecoder) result.foundMask |= DecoderBit;
  if (result.aacSinkCtor) result.foundMask |= CtorBit;
  findAvdtBuilder(image, parser.unique(), builder);
  const auto optional = [&](const Candidate &candidate) -> Address {
    const auto target = candidate.unique();
    if (!target) return 0;
    for (auto other : {&parser, &builder, &rejection, &response, &abortReq})
      if (&candidate != other && other->value == target) return 0;
    for (auto reserved : {result.supported, result.create, result.update, result.getInterface,
                          result.sinkSupported, result.getDecoder, result.aacSinkCtor, result.aacSinkAlloc})
      if (reserved == target) return 0;
    return target;
  };
  result.avdtMsgPrsCfg = optional(parser);
  result.avdtMsgBldCfg = optional(builder);
  result.avdtSetconfigRej = optional(rejection);
  result.avdtSetconfigRsp = optional(response);
  result.avdtScbSndAbortReq = optional(abortReq);
  result.leAudioPreferredMatch = optional(preferredMatch);
  resolveLeAudioPreferredMatch(image, result);
  const auto propertyTarget = [&](const PropertyCalls &calls) -> Address {
    const auto address = optional(calls.target);
    return address != result.leAudioPreferredMatch && address != result.halInfo ? address : 0;
  };
  const auto sys = propertyTarget(voice);
  const auto osi = propertyTarget(extension);
  // 同じキーを複数回使う二引数版を、一引数の関数として登録しない。
  if (sys != osi && returnsOptionalBool(image, sys)) result.sysPropOptionalBool = sys;
  if (extension.repeated && osi != result.sysPropOptionalBool) result.osiPropGetBool = osi;
  const auto contextTarget = [&](Address address) -> Address {
    if (address == result.leAudioPreferredMatch || address == result.sysPropOptionalBool ||
        address == result.osiPropGetBool || address == result.halInfo) return 0;
    return optional(Candidate{address});
  };
  result.leAudioContextOverride = contextTarget(findLeAudioContextOverride(image));
  const auto encoding = contextTarget(findLeAudioEncodingMetadata(image));
  if (encoding != result.leAudioContextOverride) result.leAudioEncodingMetadata = encoding;
  sbc.findSbcSetCodecConfig(image, result);
  sbc.findSbcEncoderInit(image, result);
  const auto mediaTarget = [&](Address address) {
    if (address == result.leAudioContextOverride || address == result.leAudioEncodingMetadata) return Address{};
    return contextTarget(address);
  };
  result.sbcSetCodecConfig = mediaTarget(result.sbcSetCodecConfig);
  result.sbcEncoderInit = mediaTarget(result.sbcEncoderInit);
  const auto disable = mediaTarget(disableCurrentCodec.unique());
  if (disable != result.sbcSetCodecConfig && disable != result.sbcEncoderInit)
    result.btaAvCoDisableCurrentCodec = disable;
  if (result.sbcSetCodecConfig == result.sbcEncoderInit) result.sbcSetCodecConfig = result.sbcEncoderInit = 0;
  if (!result.sbcEncoderInit) result.sbcEncoderMtu = 0;
  if (!result.sbcSetCodecConfig) result.sbcOtaCodecConfigOff = result.sbcIsSourceOff = 0;
  for (size_t i = 0; i < result.isCodecOffloadingEnabledCount; ++i) {
    const auto entry = result.isCodecOffloadingEnabled[i];
    if (!mediaTarget(entry) || entry == result.sbcSetCodecConfig || entry == result.sbcEncoderInit ||
        entry == result.btaAvCoDisableCurrentCodec)
      result.isCodecOffloadingEnabledConflict = true;
  }
  if (result.isCodecOffloadingEnabledConflict) {
    result.isCodecOffloadingEnabled = {};
    result.isCodecOffloadingEnabledCount = 0;
  }
  return result;
}

namespace {
// ビットの順序は診断用のマスクと共通。生成経路は一組として判定する。
enum AdaptiveBit : size_t {
  SourceIndex, SourceValid, PeerValid, UsesRtp, Equals, BuildHeader, Encoder, Adjust,
  BigData, Name, SampleRate, Depth, Channels, HalConfig, Offload,
  VendorInit, CodecEquals, Factory, AvdtPrs, AvdtBld, Count,
  AvdtRej = Count, AvdtRsp, OffloadRsp, A2dpStarted, StartRej, AvdtStartReq,
  StartRequest, UpdateConfig, StartSession, SehStartRequest, SehUpdate, SehSession,
  CommonUpdate, CommonSession, CommonSehUpdate, CommonSehSession, MatchCount,
  // 以下は関数内の照合専用で、診断用のマスクには含めない。
  AidlTag = MatchCount, HalAccess, ReturnsName, PacketTimestamp,
  OffloadFailure, StartBusy, TransportUpdate, UnsupportedCodec,
  OffloadCallback, OffloadStop, A2dpTransportTag, StartRequestName,
  A2dpClientFile, ClientTag, UpdateConfigName, SessionInactive, StartSessionName, SessionStarted,
  SehTransportTag, SehTransportFile, SehClientTag, SehClientFile, CommonClientFile, CommonSehClientFile,
  NameCaller, SampleRateCaller, DepthCaller, ChannelsCaller
};
static_assert(ChannelsCaller < 64);
static_assert(AptxAdaptiveTargets::halConfigBit == (1u << HalConfig));
static_assert(AptxAdaptiveTargets::llRequired == (AptxAdaptiveTargets::required &
    ~((1u << HalConfig) | (1u << Offload) | (1u << AvdtPrs) | (1u << AvdtBld))));
static_assert(Factory == 17 && Count == AptxAdaptiveTargets::hookCount + 1);
constexpr std::array<Address AptxAdaptiveTargets::*, Count> fields{
    &AptxAdaptiveTargets::vendorSourceCodecIndex, &AptxAdaptiveTargets::vendorIsSourceCodecValid,
    &AptxAdaptiveTargets::vendorIsPeerSinkCodecValid, &AptxAdaptiveTargets::vendorUsesRtpHeader,
    &AptxAdaptiveTargets::vendorCodecEquals, &AptxAdaptiveTargets::vendorBuildCodecHeader,
    &AptxAdaptiveTargets::vendorGetEncoderInterface, &AptxAdaptiveTargets::vendorAdjustCodec,
    &AptxAdaptiveTargets::vendorGetCodecBitForBigdata, &AptxAdaptiveTargets::codecName,
    &AptxAdaptiveTargets::getTrackSampleRate, &AptxAdaptiveTargets::getTrackBitsPerSample,
    &AptxAdaptiveTargets::getTrackChannelCount, &AptxAdaptiveTargets::a2dpCodecToHalConfig,
    &AptxAdaptiveTargets::btaAvVendorOffloadStart, &AptxAdaptiveTargets::vendorInitCodecConfig,
    &AptxAdaptiveTargets::a2dpCodecEquals, nullptr, // 生成経路は adaptiveFactory で判定する。
    &AptxAdaptiveTargets::avdtMsgPrsCfg, &AptxAdaptiveTargets::avdtMsgBldCfg};
static_assert(!fields[Factory] && fields[AvdtPrs] && fields[AvdtBld]);
constexpr std::pair<std::string_view, AdaptiveBit> markers[]{
    {"VS_HCI_START_A2DP_MEDIA successful", OffloadRsp}, {"Offload failed for subopcode= {}", OffloadFailure},
    {"offload_vendor_callback", OffloadCallback}, {"VS_HCI_STOP_A2DP_MEDIA successful", OffloadStop},
    {"## ON A2DP STARTED ## peer {} p_av_start:{}", A2dpStarted},
    {"bta_av_start_rejected", StartRej}, {"AVDT_StartReq", AvdtStartReq},
    {"unable to start stream: already pending", StartRequest},
    {"unable to start stream: busy with pending command {}", StartBusy},
    {"A2DP_CTRL_CMD_START in progress", StartRequest}, {"busy in pending_cmd={}", StartBusy},
    {"BTAudioA2dpAIDL", A2dpTransportTag}, {"StartRequest", StartRequestName},
    {"BTAudioA2dpSehAIDL", SehTransportTag}, {"BTAudioClientSehAIDL", SehClientTag},
    {"packages/modules/Bluetooth/system/audio_hal_interface/seh_aidl/a2dp/a2dp_encoding_aidl.cc", SehTransportFile},
    {"packages/modules/Bluetooth/system/audio_hal_interface/seh_aidl/a2dp_encoding_aidl.cc", SehTransportFile},
    {"packages/modules/Bluetooth/system/audio_hal_interface/aidl/a2dp/client_interface_aidl.cc", A2dpClientFile},
    {"packages/modules/Bluetooth/system/audio_hal_interface/seh_aidl/a2dp/client_interface_aidl.cc", SehClientFile},
    {"packages/modules/Bluetooth/system/audio_hal_interface/aidl/client_interface_aidl.cc", CommonClientFile},
    {"packages/modules/Bluetooth/system/audio_hal_interface/seh_aidl/client_interface_aidl.cc", CommonSehClientFile},
    {"BTAudioClientAIDL", ClientTag}, {"UpdateAudioConfig", UpdateConfigName},
    {"BluetoothAudioHal session has not started", SessionInactive},
    {"StartSession", StartSessionName}, {"session started already", SessionStarted},
    {"provider_->UpdateAudioConfig SessionType={}", UpdateConfig},
    {"transport_->UpdateAudioConfig SessionType={}", TransportUpdate},
    {"default_audio_config={}", StartSession}, {": Unsupported CodecSpecific=", UnsupportedCodec},
    {"avdt_msg_prs_cfg", AvdtPrs}, {"avdt_scb_hdl_setconfig_rej", AvdtRej},
    {"avdt_scb_hdl_setconfig_rsp", AvdtRsp},
    {"A2DP_SourceCodecIndex", SourceIndex}, {"getCodecSpecificConfig", SourceValid},
    {"A2DP_IsSinkCodecSupported", PeerValid}, {"A2DP_UsesRtpHeader", UsesRtp},
    {"unsupported codec id 0x{:x}", UsesRtp}, {"A2DP_CodecEquals", CodecEquals},
    {"A2DP_CodecTypeEquals", Equals}, {"A2DP_InitCodecConfig", VendorInit},
    {"A2DP_BuildCodecHeader", BuildHeader},
    {"A2DP_GetEncoderInterface", Encoder}, {"A2DP_AdjustCodec", Adjust},
    {"A2DP_GetCodecBitForBigdata", BigData}, {"aptX-HD", Name},
    {"A2DP_CodecName", NameCaller}, {"A2DP_GetTrackSampleRate", SampleRateCaller},
    {"A2DP_GetTrackBitsPerSample", DepthCaller}, {"A2DP_GetTrackChannelCount", ChannelsCaller},
    {aacChannelError, HalConfig}, {"bluetooth-a2dp-aidl", AidlTag}, {"BTAudioCodecStatusAIDL", AidlTag},
    {"bta_av_offload_codec_builder", Offload}, {"A2DP_GetPacketTimestamp", PacketTimestamp}};

Address directTarget(Address pc) {
  const auto op = word(pc);
  if ((op & 0x7c000000) != 0x14000000) return 0;
  return pc + signedValue(op & 0x3ffffff, 26) * 4;
}

Range functionRange(const Image &image, Address start, size_t limit) {
  auto segment = codeRange(image, start);
  if (!segment.start) return {};
  auto end = start + 4;
  while (end - start < limit && segment.contains(end, 4) && !isPrologue(segment, end))
    end += 4;
  return {start, end};
}

// 標準 START の間接呼び出しと同じレジスタに読み込まれる関数だけを採用する。
Address findVendorCommand(const Image &image, Address start) {
  const auto fn = functionRange(image, start, 0x4000);
  Candidate result{};
  for (auto pc = start; fn.contains(pc, 12); pc += 4) {
    if (word(pc) != 0x529faba0 || word(pc + 4) != 0x52800721 ||
        (word(pc + 8) & 0xfffffc1f) != 0xd63f0000) continue;
    const auto reg = (word(pc + 8) >> 5) & 31;
    if (reg < 2 || reg == 31) continue;
    const auto begin = pc - std::min<Address>(pc - start, 48);
    for (auto load = pc; load > begin;) {
      const auto op = word(load -= 4);
      if ((op & 0xffc0001f) != (0xf9400000 | reg)) {
        if (invalidatesPage(op, reg)) break;
        continue;
      }
      const auto base = (op >> 5) & 31;
      for (auto page = load; base != 31 && page > begin;) {
        const auto adrp = word(page -= 4);
        if ((adrp & 0x9f00001f) != (0x90000000 | base)) {
          if (invalidatesPage(adrp, base)) break;
          continue;
        }
        const Address slot = (page & ~Address{4095}) + adrOffset(adrp) * 4096 + ((op >> 10) & 4095) * 8;
        uint64_t value{};
        if (!image.canRead(slot, sizeof(value))) break;
        std::memcpy(&value, reinterpret_cast<const void *>(slot), sizeof(value));
        if (image.isCode(value)) result.record(value);
        else if (value && value <= UINTPTR_MAX - image.baseAddress && image.isCode(image.baseAddress + value))
          result.record(image.baseAddress + value);
        break;
      }
      break;
    }
  }
  return result.unique();
}

// 構築関数はログを持たないため、解析関数の近傍でコピー上限とサービス分類を照合する。
void findAvdtBuilder(const Image &image, Address anchor, Candidate &builder) {
  if (!anchor) return;
  const auto segment = codeRange(image, anchor);
  const auto begin = anchor - std::min<Address>(anchor - segment.start, 0x4000);
  for (auto pc = begin; segment.contains(pc, 4) && pc <= anchor + 0x4000; pc += 4) {
    if (pc == anchor || !isPrologue(segment, pc)) continue;
    const auto fn = functionRange(image, pc, 0x304);
    if (fn.end - pc > 0x300) continue;
    bool codecLimit = false, protectionLimit = false, codec = false, protection = false, delay = false;
    for (auto p = pc; p < fn.end; p += 4) {
      const auto op = word(p);
      const auto cmp = op & 0x7ffffc1f;
      const auto mov = op & 0xffffffe0;
      codecLimit |= cmp == (0x7100001f | (0x14 << 10));
      protectionLimit |= cmp == (0x7100001f | (0x5a << 10));
      codec |= mov == (0x52800000 | (7 << 5));
      protection |= mov == (0x52800000 | (4 << 5));
      delay |= mov == (0x52800000 | (8 << 5));
    }
    if (codecLimit && protectionLimit && codec && protection && delay) builder.record(pc);
  }
}

bool immediate(uint32_t op, unsigned value) {
  return (value < 4096 && (op & 0x7ffffc1f) == (0x7100001f | (value << 10))) ||
         (op & 0x7fffffe0) == (0x52800000 | (value << 5)) ||
         (value < 32 && (op & 0x7fff0c10) == (0x7a400800 | (value << 16)));
}

// BL や関数内の分岐を除き、実行領域にある末尾呼び出し先だけを返す。
Address externalTail(const Image &image, Range fn, Address pc) {
  if ((word(pc) & 0xfc000000) != 0x14000000) return 0;
  const auto target = directTarget(pc);
  return !fn.contains(target, 4) && image.isCode(target) ? target : 0;
}

constexpr size_t dispatcherLimit = 0x300;

// w0 の比較先を数える。同じインデックスの再比較や他の引数の比較は含めない。
bool vendorInitDispatcher(Range fn) {
  uint32_t indices = 0;
  for (auto pc = fn.start; pc < fn.end; pc += 4) {
    const auto op = word(pc);
    // プロローグのない隣の関数の比較を拾わない。
    if (op == 0xd65f03c0) break;
    if ((op & 0xffc003ff) != 0x7100001f) continue;
    const auto index = (op >> 10) & 4095;
    if (index >= 2 && index <= 8 && index != 5) indices |= 1u << index;
  }
  return std::popcount(indices) >= 4;
}

// 両方の IE からコーデック種別を読む入口に限る。読み出し先のレジスタは固定しない。
bool readsBothCodecTypes(Range fn) {
  bool first = false, second = false;
  for (auto pc = fn.start; pc < fn.end; pc += 4) {
    const auto op = word(pc);
    if ((op & 31) == 31) continue;
    first |= (op & 0xffffffe0) == 0x39400800;  // 第 1 引数のオフセット 2 を読む。
    second |= (op & 0xffffffe0) == 0x39400820; // 第 2 引数のオフセット 2 を読む。
  }
  return first && second;
}

struct Dispatcher {
  bool valid{}, rtp{}, index{}, tail{}, zeroMove{}, oneMove{}, secondArgVendor{};
};

// ベンダー ID とコーデック ID の不一致が同じ次のケースに進み、
// 一致したときだけ aptX HD の番号を返す小関数へ末尾分岐する。
bool aptxHdIndexTail(const Image &image, Range fn, Address pc, Address target) {
  if (pc < fn.start + 16 || !fn.contains(pc + 4, 4) ||
      conditional(pc - 12, 1) != pc + 4 || conditional(pc - 4, 1) != pc + 4) return false;
  const auto vendor = word(pc - 16), codec = word(pc - 8);
  if ((vendor & 0xfffffc1f) != (0x7100001f | (0xd7 << 10)) ||
      (codec & 0xfffffc1f) != (0x7100001f | (0x24 << 10)) ||
      (vendor & 0x3e0) == (codec & 0x3e0)) return false;
  const auto helper = functionRange(image, target, 0x40);
  const auto mov = target + (isBti(word(target)) ? 4 : 0);
  return helper.contains(mov, 8) && word(mov) == 0x52800060 && word(mov + 4) == 0xd65f03c0;
}

Dispatcher vendorDispatcher(const Image &image, Range fn) {
  Dispatcher result{};
  bool vendor = false, hd = false, aptx = false, one = false;
  for (auto pc = fn.start; pc < fn.end; pc += 4) {
    const auto op = word(pc);
    vendor |= immediate(op, 0xd7);
    hd |= immediate(op, 0x24);
    aptx |= immediate(op, 0x4f);
    one |= immediate(op, 1);
    result.index |= op == 0x52800060; // aptX HD のインデックスを w0 に返す。
    if (const auto target = externalTail(image, fn, pc)) {
      result.tail = true;
      if (vendor && hd && !result.index) result.index = aptxHdIndexTail(image, fn, pc, target);
    }
    const auto masked = op & 0xffffffe0;
    // Equals も [x1, #2] を読むため、[x1, #3] からのベンダー ID 読み出しに限定する。
    result.secondArgVendor |= masked == 0xb8403020;
    // 戻り値を一時レジスタで組み立ててから w0 に移す場合もある。
    result.zeroMove |= masked == 0x2a1f03e0 || masked == 0x52800000;
    result.oneMove |= masked == 0x52800020;
  }
  result.valid = vendor && hd;
  result.rtp = aptx && one;
  return result;
}

// 基底コンストラクタで第 2 引数を保存したレジスタから、各設定の先頭を追跡する。
AdaptiveLayout deriveLayout(Range parent, size_t size, size_t init, bool codecId) {
  std::array<size_t, 6> offsets{};
  size_t count = 0;
  unsigned index = 1;
  bool saved = false;
  unsigned savedOffset = 0;
  for (auto p = parent.start; parent.contains(p, 4); p += 4) {
    const auto op = word(p);
    if (!saved && (op & 0xffffffe0) == 0x2a0103e0 && (op & 31) >= 19 && (op & 31) <= 28) {
      index = op & 31;
      saved = true;
    }
    // Android 14 では文字列の構築後に元の番号を別レジスタへ読み直す。
    if (savedOffset && (op & 0xffffffe0) == (0xb9400260 | (savedOffset << 10)))
      index = op & 31;
    if ((op & 31) != index || index == 31) continue;
    size_t offset;
    if ((op & 0xffc003e0) == 0x29000260 && !(op & (1u << 21))) offset = ((op >> 15) & 63) * 4;
    else if ((op & 0xffc003e0) == 0xb9000260) offset = ((op >> 10) & 4095) * 4;
    else continue;
    if (offset < 0x50) {
      if ((op & 0xffc003e0) == 0xb9000260) savedOffset = offset / 4;
      continue;
    }
    if (count == offsets.size()) return {};
    offsets[count++] = offset;
  }
  if (count < 5 || init < 4 || init > 14) return {};
  std::sort(offsets.begin(), offsets.begin() + count);
  const auto stride = offsets[1] - offsets[0];
  for (size_t i = 2; i < count; ++i)
    if (offsets[i] != offsets[0] + i * stride) return {};
  const auto ota = offsets[0] + count * stride;
  AdaptiveLayout layout{size, stride, offsets[0] - 8, offsets[0], offsets[1], offsets[2], offsets[3],
                        ota, ota + avdtCodecSize, ota + 2 * avdtCodecSize,
                        init + 2, init - 4, init - 1, init, init + 1, codecId};
  return layout.valid() ? layout : AdaptiveLayout{};
}

void adaptiveFactory(const Image &image, const Targets &core, AptxAdaptiveTargets &out) {
  if (!core.create || !core.hasLc3Gate) return;
  const auto cases = createCases(image, core.create);
  const auto entries = cases.group(2, 4);
  if (cases.conflict || !entries[1] || entries[1] == entries[0] || entries[1] == entries[2]) return;
  const auto hd = readSinkCase(image, entries, 1);
  if (!hd.ctor || (core.aacSinkAlloc && core.aacSinkAlloc != hd.alloc)) return;
  out.aptxCodecSize = hd.size;
  out.aptxAlloc = hd.alloc;
  out.aptxHdCtor = hd.ctor;
  auto ctor = functionRange(image, hd.ctor, 0x180);
  Address parent = 0;
  bool low = false, codecId = false, legacy = false;
  AdaptiveLayout layout{};
  Candidate table{};
  for (auto p = ctor.start; ctor.contains(p, 4); p += 4) {
    if (!parent) {
      const auto op = word(p);
      // 5 引数版は w2 に aptX HD の ID、4 引数版は w3 に優先度を渡す。
      if (op == 0x529affe2) low = true;
      else if (op == 0x72a48002 && low) codecId = true;
      else if (op == 0x2a0103e3) legacy = true;
      else if (low && !branch(p) && invalidatesPage(op, 2)) return;
      parent = branch(p);
      if (!parent) continue;
      if (!image.isCode(parent) || parent == hd.ctor || parent == hd.alloc ||
          codecId == legacy || low != codecId) return;
      layout = deriveLayout(functionRange(image, parent, 0x240), hd.size, cases.initSlot, codecId);
      if (!layout.valid()) return;
      continue;
    }
    Address add{};
    const auto methods = dataAddress(ctor, p, add);
    const auto bytes = layout.vtableCount * sizeof(Address);
    constexpr size_t prefixBytes = vtablePrefix * sizeof(Address);
    if (methods < prefixBytes || methods % sizeof(Address) ||
        !image.canRead(methods - prefixBytes, bytes + prefixBytes)) continue;
    const auto reg = word(add) & 31;
    for (auto q = add + 4; q <= add + 24 && ctor.contains(q, 4); q += 4) {
      if (word(q) == (0xf9000260 | reg)) {
        std::array<Address, 16> slots{};
        std::memcpy(slots.data(), reinterpret_cast<const void *>(methods), bytes);
        for (size_t i = 0; i < layout.vtableCount; ++i)
          if (!image.isCode(slots[i])) return;
        for (auto i : {layout.setConfigSlot, layout.setPeerSlot})
          if (std::max(slots[i], hd.ctor) - std::min(slots[i], hd.ctor) > 0x10000) return;
        table.record(methods);
        break;
      }
      if (invalidatesPage(word(q), reg)) break;
    }
  }
  if (table.conflict) out.aptxAdConflictMask |= 1u << Factory;
  if (!table.unique()) return;
  out.layout = layout;
  out.a2dpCodecConfigCtor = parent;
  out.aptxHdVtable = table.unique();
  out.aptxAdFoundMask |= 1u << Factory;
}

struct AdaptiveScan {
  const Image &image;
  std::array<Candidate, MatchCount> matches{};
  // 型比較と設定比較が別関数の場合は型比較を優先する。名前とトラック情報は
  // インラインの入口がない場合に限り、ログを持つ関数の直接呼び出し先を使う。
  struct Fallback {
    AdaptiveBit caller, entry;
    Candidate candidate{};
  };
  std::array<Fallback, 5> fallbacks{{
      {CodecEquals, Equals}, {NameCaller, Name}, {SampleRateCaller, SampleRate},
      {DepthCaller, Depth}, {ChannelsCaller, Channels}}};
  Candidate sourceCaller{}, channelSibling{};
  Candidate packetTimestamp{};
  Address previousHd{}, previousFrame{};
  std::array<Address, 16> starts{};
  size_t startCount{};

  void tracks(Range fn) {
    bool fnSampleRate = false, fnDepth = false, fnChannels = false;
    bool byte = false;
    uint32_t frame = 0;
    for (auto pc = fn.start; pc < fn.end; pc += 4) {
      auto op = word(pc);
      if ((op & 0xffffffe0) == 0x39405fe0) byte = true;
      if ((op & 0xff8003ff) == 0xd10003ff) frame = op;
      const auto target = externalTail(image, fn, pc);
      if (!target) continue;
      auto helper = functionRange(image, target, 0x180);
      bool hz48 = false, hz44 = false, depth = false, chByte = false;
      for (auto p = target; p < helper.end; p += 4) {
        auto instruction = word(p);
        hz48 |= immediate(instruction, 48000);
        hz44 |= immediate(instruction, 44100);
        depth |= instruction == 0x52800300;
        chByte |= (instruction & 0xffffffe0) == 0x39405fe0;
      }
      fnSampleRate |= hz48 && hz44;
      fnDepth |= depth && !hz48 && !hz44;
      fnChannels |= chByte && !hz48 && !hz44 && !depth;
    }
    // 別コーデックの分岐でも同じバイトを読むため、全分岐を調べてから入口を一つに分類する。
    if (fnSampleRate) matches[SampleRate].record(fn.start);
    else if (fnDepth) matches[Depth].record(fn.start);
    else {
      if (fnChannels) matches[Channels].record(fn.start);
      // チャンネル数を示すバイトは、関数本体または末尾分岐先で読み出す。
      if (previousHd && previousHd == matches[Depth].unique() && frame && frame == previousFrame &&
          (byte || fnChannels) && fn.start - previousHd <= 0x800) channelSibling.record(fn.start);
    }
    previousHd = fn.start;
    previousFrame = frame;
  }

  void inspect(Range fn, uint64_t mask, bool hd) {
    if (!fn.start || fn.end - fn.start > 0x4000) return;
    if (mask & (1ULL << PacketTimestamp)) packetTimestamp.record(fn.start);
    if (mask & (1ULL << CodecEquals)) {
      // 比較関数にも aptX HD の識別子があるが、トラック情報の取得関数ではない。
      if (readsBothCodecTypes(fn)) matches[CodecEquals].record(fn.start);
    } else if (mask & (1ULL << Name)) {
      if ((mask & (1ULL << ReturnsName)) && fn.end - fn.start <= 0x240 &&
          (hd || vendorDispatcher(image, fn).valid)) matches[Name].record(fn.start);
    } else if (hd && !(mask & (1ULL << PacketTimestamp))) {
      // 隣接するパケット時刻の取得関数も aptX HD の識別子を持つため除外する。
      tracks(fn);
    }
    if (!mask) return;
    for (auto index : {AvdtPrs, AvdtRej, AvdtRsp, A2dpStarted, StartRej, AvdtStartReq})
      if (mask & (1ULL << index)) matches[index].record(fn.start);
    // 旧版には開始成功のログがないため、同じコールバックの停止成功と失敗を組にする。
    const auto has = [mask](AdaptiveBit bit) { return (mask & (1ULL << bit)) != 0; };
    if (has(OffloadFailure) && (has(OffloadRsp) || (has(OffloadCallback) && has(OffloadStop))))
      matches[OffloadRsp].record(fn.start);
    // One UI 7 は SEH にも通常のタグを使う。HIDL や受信側と同文のログだけでは採用しない。
    if (has(StartRequest) && has(StartBusy)) {
      if (has(SehTransportFile) && has(StartRequestName) && (has(SehTransportTag) || has(A2dpTransportTag)))
        matches[SehStartRequest].record(fn.start);
      else if (!has(SehTransportFile) && !has(SehTransportTag) &&
               (has(AidlTag) || (has(A2dpTransportTag) && has(StartRequestName))))
        matches[StartRequest].record(fn.start);
    }
    // 専用版と共通版が同居する。更新と開始を別ファイルから組み合わせない。
    const auto client = [&](AdaptiveBit update, AdaptiveBit session, bool common) {
      if (has(UpdateConfigName) && (common || has(SessionInactive))) matches[update].record(fn.start);
      if (has(StartSessionName) && has(SessionStarted)) matches[session].record(fn.start);
    };
    if (has(SehClientFile) && has(SehClientTag)) client(SehUpdate, SehSession, false);
    if (has(CommonSehClientFile) && (has(SehClientTag) || has(ClientTag)))
      client(CommonSehUpdate, CommonSehSession, true);
    if (has(A2dpClientFile) && has(ClientTag)) client(UpdateConfig, StartSession, false);
    if (has(CommonClientFile) && has(ClientTag)) client(CommonUpdate, CommonSession, true);
    if (!has(SehClientFile) && !has(CommonSehClientFile) && !has(CommonClientFile) && !has(SehClientTag)) {
      if (has(UpdateConfig) && has(TransportUpdate)) matches[UpdateConfig].record(fn.start);
      if (has(StartSession) && has(UnsupportedCodec)) matches[StartSession].record(fn.start);
    }
    constexpr auto halMask = (1ULL << HalConfig) | (1ULL << AidlTag) | (1ULL << HalAccess);
    if ((mask & halMask) == halMask) matches[HalConfig].record(fn.start);
    if ((mask & (1ULL << Offload)) && startCount < starts.size()) starts[startCount++] = fn.start;
    else if (mask & (1ULL << Offload)) matches[Offload].conflict = true;
    const auto callers = mask & ((1ULL << Name) - 1);
    const bool init = mask & (1ULL << VendorInit);
    const auto hasCaller = [mask](const Fallback &f) { return (mask & (1ULL << f.caller)) != 0; };
    const bool fallback = std::any_of(fallbacks.begin(), fallbacks.end(), hasCaller);
    if (!callers && !fallback && !init) return;
    for (auto pc = fn.start; pc < fn.end; pc += 4) {
      auto target = directTarget(pc);
      if (!target || fn.contains(target, 4) || !image.isCode(target)) continue;
      const auto callee = functionRange(image, target, dispatcherLimit);
      // BL のほか、関数先頭への末尾分岐でも同じ比較条件を要求する。
      if (init && (branch(pc) || isPrologue(codeRange(image, target), target)) &&
          vendorInitDispatcher(callee)) matches[VendorInit].record(target);
      if (!callers && !fallback) continue;
      const auto dispatcher = vendorDispatcher(image, callee);
      if (!dispatcher.valid) continue;
      if (fallback) {
        for (auto &f : fallbacks)
          if (hasCaller(f)) f.candidate.record(target);
      }
      for (unsigned i = 0; i < Name; ++i) {
        if (!(callers & (1ULL << i))) continue;
        // 同じ呼び出し元がインデックス取得とエンコーダー取得の両方を行う。
        // 隣接するプロローグなしの RTP 判定は第 2 引数からベンダー ID を読む。
        if (i == PeerValid && dispatcher.secondArgVendor) continue;
        if (i == SourceIndex && !dispatcher.index) continue;
        if (i == Encoder && (dispatcher.index || !dispatcher.tail)) continue;
        if (i == UsesRtp && !dispatcher.rtp) continue;
        matches[i].record(target);
        // オフロードの照合には、別の入口にも同じログがある場合を含めない。
        if (callers == (1ULL << SourceIndex)) sourceCaller.record(fn.start);
      }
    }
  }

  void scan(Range segment) {
    Address start = 0;
    uint64_t mask = 0;
    bool hd = false;
    for (auto pc = segment.start; segment.contains(pc, 4); pc += 4) {
      if (isPrologue(segment, pc)) {
        inspect({start, pc}, mask, hd);
        mask = 0;
        hd = false;
        start = pc;
      }
      if (!start) continue;
      auto op = word(pc);
      const auto access = op & 0xffffffe0;
      if (access == 0xb9402000 || access == 0xb9405820 || access == 0xb9005820)
        mask |= 1ULL << HalAccess;
      if ((op & 0xffffffe0) == (0x52800000 | (0xd7ff << 5))) {
        for (auto p = pc + 4; p <= pc + 16 && segment.contains(p, 4); p += 4) {
          auto next = word(p);
          if (next == (0x72a00000u | (0x2400 << 5) | (op & 31))) hd = true;
          if (invalidatesPage(next, op & 31) || isPrologue(segment, p)) break;
        }
      }
      Address add = pc;
      auto data = (op & 0x9f000000) == 0x10000000 ? pc + adrOffset(op) :
                  dataAddress(segment, pc, add);
      if (!data || !inside(image.constants, data, 1)) continue;
      for (auto [label, index] : markers) {
        if (!inside(image.constants, data, label.size() + 1) ||
            std::memcmp(reinterpret_cast<const void *>(data), label.data(), label.size() + 1))
          continue;
        mask |= 1ULL << index;
        // インライン展開された名前の参照と、x0 で名前を返す関数を区別する。
        if (index == Name && (word(add) & 31) == 0) {
          // Android 16 は保存レジスタを復帰する共通の出口に分岐する。
          if (segment.contains(add, 8) && (word(add + 4) & 0xfc000000) == 0x14000000) {
            auto exit = directTarget(add + 4);
            if (exit > add && exit - start < 0x240 && segment.contains(exit, 16) &&
                word(exit) == 0xf9400bf3 && word(exit + 4) == 0xa8c27bfd) {
              auto restore = exit + (word(exit + 8) == 0xd50323bf ? 12 : 8);
              if (segment.contains(restore, 8) && word(restore) == 0xf85f8e5e &&
                  word(restore + 4) == 0xd65f03c0) mask |= 1ULL << ReturnsName;
            }
          }
          for (auto p = add + 4; p <= add + 8 && segment.contains(p, 4); p += 4) {
            if (isPrologue(segment, p)) break;
            if (word(p) == 0xd65f03c0) mask |= 1ULL << ReturnsName;
          }
        }
        break;
      }
    }
    inspect({start, segment.end & ~Address{3}}, mask, hd);
  }

  // ログのない関数は同じ実行領域内で前後 0x1000 バイトまで探す。
  template <typename Visit>
  void nearby(Address anchor, Visit visit) {
    const auto segment = codeRange(image, anchor);
    const auto begin = anchor - std::min<Address>(anchor - segment.start, 0x1000);
    for (auto pc = begin; segment.contains(pc, 4) && pc <= anchor + 0x1000; pc += 4) {
      if (pc == anchor || !isPrologue(segment, pc)) continue;
      const auto fn = functionRange(image, pc, dispatcherLimit);
      const auto dispatcher = vendorDispatcher(image, fn);
      if (dispatcher.valid) visit(fn, dispatcher);
    }
  }

  void nearbyPeer() {
    const auto source = matches[SourceValid].unique();
    if (!source || matches[PeerValid].value) return;
    // 両方の検証関数が同じヘルパーに末尾分岐することを確認する。
    const auto fn = functionRange(image, source, dispatcherLimit);
    std::array<Address, dispatcherLimit / 4> helpers{};
    size_t count = 0;
    for (auto pc = source; pc < fn.end; pc += 4)
      if (auto target = externalTail(image, fn, pc)) helpers[count++] = target;
    if (!count) return;
    const auto end = helpers.begin() + count;
    nearby(source, [&](Range other, Dispatcher dispatcher) {
      if (!dispatcher.tail) return;
      for (auto pc = other.start; pc < other.end; pc += 4) {
        const auto target = externalTail(image, other, pc);
        if (target && std::find(helpers.begin(), end, target) != end) {
          matches[PeerValid].record(other.start);
          break;
        }
      }
    });
  }

  void nearbyRtp() {
    const auto peer = matches[PeerValid].unique();
    const auto source = matches[SourceValid].unique();
    if ((!peer && !source) || matches[UsesRtp].value) return;
    nearby(peer ? peer : source, [&](Range fn, Dispatcher dispatcher) {
      // SSC への末尾分岐がある場合も、第 2 引数の読み出しで識別できる。
      if (fn.start != source && fn.start != peer && fn.start != matches[Equals].unique() &&
          dispatcher.rtp && dispatcher.oneMove && dispatcher.secondArgVendor &&
          (dispatcher.zeroMove || dispatcher.tail))
        matches[UsesRtp].record(fn.start);
    });
  }

  void finish() {
    findAvdtBuilder(image, matches[AvdtPrs].unique(), matches[AvdtBld]);
    nearbyPeer();
    // 候補がない場合や競合時は、ビット深度と同じフレームを持つ直後の関数に絞る。
    if (!matches[Channels].unique() && channelSibling.unique()) matches[Channels] = channelSibling;
    for (const auto &f : fallbacks) {
      auto &match = matches[f.entry];
      if (!match.value && !match.conflict) match = f.candidate;
    }
    nearbyRtp();
    for (size_t i = 0; i < startCount; ++i) {
      auto fn = functionRange(image, starts[i], 0x4000);
      unsigned comparisons = 0;
      bool callsSource = false;
      for (auto pc = fn.start; pc < fn.end; pc += 4) {
        const auto callee = branch(pc);
        if (callee && callee == sourceCaller.unique()) callsSource = true;
        // Android 16 の呼び出し元にはログがない。ベンダー番号取得への末尾分岐で照合する。
        if (callee && !callsSource && matches[SourceIndex].unique()) {
          const auto helper = functionRange(image, callee, dispatcherLimit);
          for (auto p = helper.start; p < helper.end; p += 4) {
            if (externalTail(image, helper, p) == matches[SourceIndex].unique()) {
              callsSource = true;
              break;
            }
          }
        }
        auto op = word(pc);
        if ((op & 0x7fc0001f) == 0x7100001f) {
          unsigned value = (op >> 10) & 4095;
          if (value <= 8) comparisons |= 1u << value;
        }
      }
      if (callsSource || (comparisons & 0x15c) == 0x15c) matches[Offload].record(fn.start);
    }
  }
};

// 更新と開始の両方でクライアントと構成の配置が一致したときだけ公開する。
void resolveHalOffsets(const Image &image, AptxAdaptiveTargets &out) {
  const auto update = functionRange(image, out.halClientUpdateAudioConfig, 0x180);
  const auto start = functionRange(image, out.halClientStartSession, 0x240);
  if (!update.start || !start.start) return;
  // 分岐を挟むため、引数レジスタと呼び出し先が保存するレジスタを区別する。
  const auto clobbers = [](uint32_t op, unsigned reg) {
    if ((op & 0xfff00000) == 0xd5300000) return (op & 31) == reg;
    if ((op & 0x1c000000) != 0x14000000) return invalidatesPage(op, reg);
    const bool call = (op & 0xfc000000) == 0x94000000 || (op & 0xfffffc1f) == 0xd63f0000;
    return call && reg < 19;
  };
  Candidate transport{}, audioBase{}, tag{};
  bool selfArg = true, configArg = true;
  unsigned savedConfig = 32;
  for (auto pc = update.start; pc < update.end; pc += 4) {
    const auto op = word(pc), rd = op & 31, rn = (op >> 5) & 31;
    // セッション種別の前に仮想関数表がある版も、分岐や上書きを越えずに照合する。
    if (selfArg && (op & 0xffc003e0) == 0xf9400000 && rd != 31) {
      for (auto p = pc + 4; p - pc <= 6 * 4 && p < update.end; p += 4) {
        const auto load = word(p);
        if ((load & 0xffc003e0) == (0x39400000 | (rd << 5)) && (load & 31) != 31) {
          const auto session = (load >> 10) & 4095;
          if (session == 0 || session == 8) {
            const auto offset = ((op >> 10) & 4095) * 8;
            if (!offset) return;
            transport.record(offset);
            audioBase.record(session + 8);
          }
        }
        if (!preservesRegister(load, rd) || isPrologue(update, p)) break;
      }
    }
    if ((op & 0xffc00000) == 0xb9400000 && ((configArg && rn == 1) || rn == savedConfig)) {
      const auto offset = ((op >> 10) & 4095) * 4;
      if (offset >= 0x60 && offset <= 0x90) tag.record(offset);
    }
    if (configArg && (op & 0xffffffe0) == 0xaa0103e0 && rd >= 19 && rd <= 28) savedConfig = rd;
    else if (savedConfig < 31 && clobbers(op, savedConfig)) savedConfig = 32;
    if (clobbers(op, 0)) selfArg = false;
    if (clobbers(op, 1)) configArg = false;
  }
  const auto offset = transport.unique(), audioTag = tag.unique(), base = audioBase.unique();
  if (!offset || !base || audioTag < 0x68) return;
  const auto transportTag = audioTag + base;

  // 開始側は x19 に退避した this を使う。大きなオフセットのレジスタ経由にも対応する。
  selfArg = true;
  bool savedSelf = false;
  unsigned offsetReg = 32;
  for (auto pc = start.start; pc < start.end; pc += 4) {
    const auto op = word(pc), rd = op & 31;
    if (selfArg && op == 0xaa0003f3) savedSelf = true;
    else if (clobbers(op, 19)) savedSelf = false;
    if (clobbers(op, 0)) selfArg = false;
    // One UI 7 はエラー時のエピローグを先に置く。直後の正常経路を指す CBZ だけを追う。
    if (savedSelf && (op & 0xff000000) == 0x34000000) {
      const auto next = pc + signedValue((op >> 5) & 0x7ffff, 19) * 4;
      if (next > pc && start.contains(next, 4) && isReturn(word(next - 4))) {
        pc = next - 4;
        offsetReg = 32;
        continue;
      }
    }
    if ((op & 0xffffffe0) == (0x52800000 | (offset << 5)) && rd != 31) offsetReg = rd;
    else if (offsetReg < 31 && clobbers(op, offsetReg)) offsetReg = 32;
    if (!savedSelf || rd == 31) continue;
    const bool direct = (op & 0xffffffe0) == (0xf9400260 | ((offset / 8) << 10));
    const bool unscaled = offset <= 255 && (op & 0xffffffe0) == (0xf8400260 | (offset << 12));
    const bool indexed = offsetReg < 31 && (op & 0xffffffe0) == (0xf8606a60 | (offsetReg << 16));
    if (!direct && !indexed && !unscaled) continue;
    // 開始側も同じポインタから、更新側で求めた位置のタグを読むことを確認する。
    for (auto p = pc + 4; p - pc <= 0x40 && p < start.end; p += 4) {
      const auto load = word(p);
      if ((load & 0xffffffe0) == (0xb9400000 | (rd << 5) | ((transportTag / 4) << 10))) {
        out.halTransportOff = offset;
        out.halAudioTagOff = audioTag;
        out.halTransportAudioTagOff = transportTag;
        return;
      }
      if ((load & 0xff000010) != 0x54000000 && invalidatesPage(load, rd)) break;
    }
  }
}
}

AptxAdaptiveTargets resolveAptxAdaptive(const Image &image, const Targets &core,
                                        bool useCoreAvdt) {
  AptxAdaptiveTargets out{};
  adaptiveFactory(image, core, out);
  AdaptiveScan scan{image};
  for (auto segment : image.executable)
    if (segment.start) scan.scan(segment);
  out.a2dpGetPacketTimestamp = scan.packetTimestamp.unique();
  // 個別の HAL 変換しかない旧版でも、独立して照合できるセッション開始は探索する。
  const bool sessionOnly = core.inlineGates() && !scan.matches[HalConfig].value;
  // 同一系統内の競合を別系統への切替で隠さず、選んだ組の候補だけを使う。
  const bool seh = scan.matches[SehStartRequest].value || scan.matches[SehUpdate].value ||
                   scan.matches[SehSession].value ||
                   (!scan.matches[UpdateConfig].value && !scan.matches[StartSession].value &&
                    (scan.matches[CommonSehUpdate].value || scan.matches[CommonSehSession].value));
  const auto update = seh ? SehUpdate : UpdateConfig;
  const auto session = seh ? SehSession : StartSession;
  const bool common = !scan.matches[update].value && !scan.matches[session].value;
  const auto selectedUpdate = common ? (seh ? CommonSehUpdate : CommonUpdate) : update;
  const auto selectedSession = common ? (seh ? CommonSehSession : CommonSession) : session;
  if (sessionOnly && !core.hasSourceLoopPatch() && !scan.matches[selectedSession].unique()) return out;
  const auto factory = out;
  scan.finish();
  // コア登録後はフックされた先頭命令から関数境界を再検出できない。
  // 任意診断の登録前に確定した候補だけを再利用し、未検出なら通常の探索結果に従う。
  if (useCoreAvdt) {
    if (core.avdtMsgPrsCfg) scan.matches[AvdtPrs] = {core.avdtMsgPrsCfg};
    if (core.avdtMsgBldCfg) scan.matches[AvdtBld] = {core.avdtMsgBldCfg};
    if (core.avdtSetconfigRej) scan.matches[AvdtRej] = {core.avdtSetconfigRej};
    if (core.avdtSetconfigRsp) scan.matches[AvdtRsp] = {core.avdtSetconfigRsp};
  }
  const auto reserved = [&](Address target) {
    for (auto entry : core.isCodecOffloadingEnabled)
      if (entry == target) return true;
    for (auto p : {core.supported, core.create, core.update, core.getInterface, core.sinkSupported,
                   core.getDecoder, core.aacSinkCtor, core.aacSinkAlloc, core.avdtScbSndAbortReq,
                   core.btaAvCoDisableCurrentCodec, core.sbcSetCodecConfig, core.sbcEncoderInit,
                   core.leAudioContextOverride, core.leAudioEncodingMetadata, core.leAudioPreferredMatch,
                   core.sysPropOptionalBool, core.osiPropGetBool, out.a2dpGetPacketTimestamp,
                   out.aptxAlloc, out.aptxHdCtor, out.a2dpCodecConfigCtor})
      if (p == target) return true;
    return false;
  };
  for (size_t i = 0; i < fields.size(); ++i) {
    if (i == Factory) continue;
    auto candidate = scan.matches[i];
    auto target = candidate.unique();
    if (candidate.conflict) out.aptxAdConflictMask |= 1u << i;
    if (!target) continue;
    if (reserved(target)) out.aptxAdConflictMask |= 1u << i;
    for (size_t j = 0; j < i; ++j)
      if (fields[j] && out.*fields[j] == target) out.aptxAdConflictMask |= (1u << i) | (1u << j);
    out.*fields[i] = target;
    out.aptxAdFoundMask |= 1u << i;
  }
  // 診断専用の候補が重複しても必須フックのマスクには反映しない。
  const auto optional = [&](AdaptiveBit index) -> Address {
    const auto target = scan.matches[index].unique();
    if (!target || reserved(target)) return 0;
    for (auto field : fields)
      if (field && out.*field == target) return 0;
    return target;
  };
  const auto rej = optional(AvdtRej), rsp = optional(AvdtRsp);
  if (rej != rsp) {
    out.avdtSetconfigRej = rej;
    out.avdtSetconfigRsp = rsp;
  }
  const auto playback = [&](AdaptiveBit index) -> Address {
    const auto target = optional(index);
    if (!target || target == core.avdtMsgPrsCfg || target == core.avdtMsgBldCfg ||
        target == core.avdtSetconfigRej || target == core.avdtSetconfigRsp) return 0;
    for (size_t i = AvdtRej; i < MatchCount; ++i)
      if (i != index && scan.matches[i].unique() == target) return 0;
    return target;
  };
  // 旧版でも独立した診断は残し、Adaptive の部分一致は公開しない。
  const bool partial = sessionOnly && !out.llComplete();
  auto result = partial ? factory : out;
  result.btaAvOffloadRsp = playback(OffloadRsp);
  result.btifA2dpOnStarted = playback(A2dpStarted);
  result.btaAvStartRejected = playback(StartRej);
  result.avdtStartReq = playback(AvdtStartReq);
  result.halSehAidl = seh;
  result.a2dpTransportStartRequest = playback(seh ? SehStartRequest : StartRequest);
  result.halClientUpdateAudioConfig = playback(selectedUpdate);
  result.halClientStartSession = playback(selectedSession);
  resolveHalOffsets(image, result);
  if (partial) return result;
  const auto vsc = findVendorCommand(image, out.btaAvVendorOffloadStart);
  if (vsc && !reserved(vsc) && vsc != core.avdtMsgPrsCfg && vsc != core.avdtMsgBldCfg &&
      vsc != core.avdtSetconfigRej && vsc != core.avdtSetconfigRsp &&
      std::none_of(scan.matches.begin(), scan.matches.end(), [vsc](const auto &m) { return m.value == vsc; }))
    result.btmVendorSpecificCommand = vsc;
  return result;
}
}
