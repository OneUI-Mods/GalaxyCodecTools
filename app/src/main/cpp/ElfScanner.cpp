#include "ElfScanner.h"
#include <cstring>
#ifdef __ANDROID__
#include <link.h>
#endif

namespace codec {
namespace {
constexpr uint32_t paciasp = 0xd503233f;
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

bool isPrologue(Range segment, Address pc) {
  if (!segment.contains(pc, 4))
    return false;
  const auto op = word(pc);
  const auto prev = pc >= segment.start + 4 ? word(pc - 4) : 0;
  // BTI、PAC、シャドウコールスタックが連続する場合は先頭だけを採用する。
  if (isBti(op) || op == paciasp || op == 0xf800865e)
    return !(isBti(prev) && op == paciasp) &&
           !(op == 0xf800865e && (isBti(prev) || prev == paciasp));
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
SinkCase readSinkCase(const Image &image, const std::array<Address, 3> &entries, size_t index) {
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
        if (index != 1)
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

void findAacSinkCtor(const Image &image, Address createFn, Targets &out) {
  SinkCase found{};
  int foundIndex = -1;
  const auto segment = codeRange(image, createFn);
  for (Address pc = createFn + 4; pc - createFn + 24 <= 0x120 && segment.contains(pc, 24); pc += 4) {
    if (isPrologue(segment, pc))
      break;
    Address addPc{};
    const auto table = dataAddress(segment, pc, addPc);
    if (!table || addPc - createFn + 20 > 0x120 || !segment.contains(addPc, 20))
      continue;
    const auto base = jumpBase(addPc - 4);
    if (!base)
      continue;
    const auto offsets = reinterpret_cast<const uint8_t *>(table);
    // 直前の CMP と B.HI が示す上限があれば定数領域の終端より優先する。
    unsigned limit = 18;
    if (pc >= createFn + 8 && (word(pc - 4) & 0xff00001f) == 0x54000008 &&
        (word(pc - 8) & 0xffc0001f) == 0x7100001f)
      limit = (word(pc - 8) >> 10) & 4095;
    for (unsigned k = 10; k <= 18 && k + 2 <= limit; ++k) {
      if (!inside(image.constants, table, k + 3))
        break;
      std::array<Address, 3> entries{};
      for (size_t i = 0; i < entries.size(); ++i)
        entries[i] = base + offsets[k + i] * 4;
      if (entries[0] == entries[1] || entries[1] == entries[2] || entries[0] == entries[2])
        continue;
      const auto aac = readSinkCase(image, entries, 1);
      if (!aac.ctor)
        continue;
      const auto sbc = readSinkCase(image, entries, 0);
      const auto opus = readSinkCase(image, entries, 2);
      if (sbc.size != aac.size || opus.size != aac.size ||
          sbc.alloc != aac.alloc || opus.alloc != aac.alloc)
        continue;
      if (found.ctor) {
        out.conflictMask |= CtorBit;
        return;
      }
      found = aac;
      foundIndex = k;
    }
  }
  if (found.ctor) {
    out.aacSinkSize = found.size;
    out.aacSinkAlloc = found.alloc;
    out.aacSinkCtor = found.ctor;
    out.sinkSbcIndex = foundIndex;
    out.sinkAacIndex = foundIndex + 1;
    out.sinkOpusIndex = foundIndex + 2;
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
    const auto info = dataAddress(segment, pc + 8, addPc, 0);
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

Targets resolve(const Image &image) {
  Targets result{};
  Candidate anchor{}, supported{}, opus{}, update{}, sinkSupported{}, getDecoder{};
  // 最新の関数先頭を保持し、後方探索と文字列の照合を一度の走査にまとめる。
  for (auto segment : image.executable) {
    if (!segment.start)
      break;
    Address start = 0;
    unsigned mask = 0;
    for (Address pc = segment.start; segment.contains(pc, 8); pc += 4) {
      if (isPrologue(segment, pc)) {
        start = pc;
        mask = 0;
      }
      Address addPc{};
      const Address data = dataAddress(segment, pc, addPc);
      if (!data || !inside(image.constants, data, 1))
        continue;
      for (size_t i = 0; i < texts.size(); ++i) {
        const auto size = texts[i].size() + (i == OpusPriority ? 0 : 1);
        if (!inside(image.constants, data, size) ||
            std::memcmp(reinterpret_cast<const void *>(data), texts[i].data(), size))
          continue;
        if (i == OpusPriority)
          opus.record(addPc);
        if (!start || pc - start > scanWindow) {
          // 関数を同定できない参照が残る場合、単独のアンカーには頼らない。
          if (i == AptxHd)
            anchor.conflict = true;
          break;
        }
        mask |= 1u << i;
        if (i == AptxHd)
          anchor.record(start);
        result.gateMask |= mask & (bit(AptxHd) | otherGates);
        if ((mask & bit(AptxHd)) && (mask & otherGates))
          supported.record(start);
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
  }
  if (!supported.value)
    supported = anchor;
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
  if (result.supported) {
    if (opus.unique())
      result.create = findCreate(image, opus.unique(), result.supported);
    if (result.create)
      findAacSinkCtor(image, result.create, result);
    findHal(image, update.unique(), result);
  }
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
  if (result.supported) result.foundMask |= SupportBit;
  if (result.create) result.foundMask |= CreateBit;
  if (result.update) result.foundMask |= HalBit;
  if (result.sinkSupported) result.foundMask |= SinkBit;
  if (result.getDecoder) result.foundMask |= DecoderBit;
  if (result.aacSinkCtor) result.foundMask |= CtorBit;
  return result;
}
}
