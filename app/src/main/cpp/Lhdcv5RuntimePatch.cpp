#include "Lhdcv5RuntimePatch.h"
#include <algorithm>
#include <cstring>
#include <span>
#include <unistd.h>

namespace codec {
namespace {
// Samsung 版 LHDC v5 の修正設計を公開してくださった @Fexture69 に感謝します。
constexpr uint32_t nop = 0xd503201f;
constexpr uint32_t bl = 0x94000000;
constexpr uint32_t b = 0x14000000;

uint32_t word(Address pc) {
  uint32_t op;
  std::memcpy(&op, reinterpret_cast<const void *>(pc), sizeof(op));
  return op;
}

int64_t signExtend(uint32_t value, unsigned bits) {
  const auto sign = 1u << (bits - 1);
  return static_cast<int64_t>(value ^ sign) - sign;
}

Address branchTarget(Address pc, uint32_t op) {
  if ((op & 0x7c000000) == b) return pc + signExtend(op & 0x3ffffff, 26) * 4;
  if ((op & 0xff000000) == 0x54000000 || (op & 0x7e000000) == 0x34000000)
    return pc + signExtend((op >> 5) & 0x7ffff, 19) * 4;
  if ((op & 0x7e000000) == 0x36000000) return pc + signExtend((op >> 5) & 0x3fff, 14) * 4;
  return 0;
}

// 同じレジスタを使う隣接した ADRP と ADD だけを受け付ける。
Address pairAddress(Address pc, unsigned reg, uint32_t page, uint32_t add) {
  if (reg == 31 || (page & 0x9f00001f) != (0x90000000 | reg) ||
      (add & 0xffc003ff) != (0x91000000 | (reg << 5) | reg)) return 0;
  const auto pages = signExtend(((page >> 3) & 0x1ffffc) | ((page >> 29) & 3), 21);
  return (pc & ~Address{4095}) + pages * 4096 + ((add >> 10) & 4095);
}

Address pairAddress(Address pc, unsigned reg) {
  return pairAddress(pc, reg, word(pc), word(pc + 4));
}

bool matches(const Image &im, Address data, std::string_view text, bool terminated = true) {
  if (!data || !im.canRead(data, text.size() + terminated)) return false;
  const auto *p = reinterpret_cast<const char *>(data);
  return !std::memcmp(p, text.data(), text.size()) && (!terminated || !p[text.size()]);
}

Address reference(const Image &im, Range code, Address first, Address last, std::string_view text) {
  for (auto pc = std::max(first, code.start); pc <= last && code.contains(pc, 8); pc += 4)
    if (matches(im, pairAddress(pc, word(pc) & 31), text)) return pc;
  return 0;
}

enum Panic : unsigned { Add, Sub, Mul, Neg, PanicCount };
using Thunks = std::array<Address, PanicCount>;
constexpr std::array<std::string_view, PanicCount> messages{
    "attempt to add with overflow", "attempt to subtract with overflow",
    "attempt to multiply with overflow", "attempt to negate with overflow"};

bool isBti(uint32_t op) { return (op & 0xffffff3f) == 0xd503241f; }

Address thunkEntry(Range code, Address ref) {
  for (unsigned i = 1; i <= 6 && code.contains(ref - 4 * i, 4); ++i) {
    auto pc = ref - 4 * i;
    const auto op = word(pc);
    if ((op & 0xffc07fff) == 0xa9807bfd || (op & 0xffc07fff) == 0xa9007bfd) {
      if (code.contains(pc - 4, 4) && word(pc - 4) == 0xd503233f) pc -= 4;
    } else if (op != 0xd503233f && !isBti(op)) {
      if (branchTarget(pc, op)) break;
      continue;
    }
    if (code.contains(pc - 4, 4) && isBti(word(pc - 4))) pc -= 4;
    return pc;
  }
  return 0;
}

bool findThunks(const Image &im, Thunks &thunks) {
  for (auto code : im.executable) {
    for (auto pc = code.start; code.contains(pc, 12); pc += 4) {
      if ((word(pc) & 0x9f00001f) != 0x90000000) continue;
      const auto text = pairAddress(pc, 0);
      if (!text) continue;
      auto call = pc + 8;
      // Rust の文字列は終端を持たず、長さを w1 に渡す場合がある。
      if ((word(call) & 0xffe0001f) == 0x52800001) call += 4;
      if (!code.contains(call, 4) || (word(call) & 0xfc000000) != bl) continue;
      for (unsigned kind = 0; kind < PanicCount; ++kind) {
        if (!matches(im, text, messages[kind], false)) continue;
        const auto entry = thunkEntry(code, pc);
        if (!entry) continue;
        if (thunks[kind] || std::find(thunks.begin(), thunks.end(), entry) != thunks.end()) return false;
        thunks[kind] = entry;
      }
    }
  }
  return true;
}

enum class Source { Other, Dsp, Accum };

Source panicSource(const Image &im, Address block) {
  struct Location { uint64_t ptr, len; uint32_t line, col; } loc{};
  const auto address = pairAddress(block, 0);
  if (!im.canRead(address, sizeof(loc))) return Source::Other;
  std::memcpy(&loc, reinterpret_cast<const void *>(address), sizeof(loc));
  if (!loc.len || loc.len > 4096 || !im.canRead(loc.ptr, loc.len)) return Source::Other;
  const std::string_view path(reinterpret_cast<const char *>(loc.ptr), loc.len);
  if (path.find("audio/codecs/lhdcv5/") == path.npos || path.find("lhdc_api") != path.npos)
    return Source::Other;
  const auto name = path.substr(path.rfind('/') + 1);
  if (name == "accum.rs") return Source::Accum;
  if (name == "process.rs" || name == "kiss_fft.rs" || name == "lhdc_enc_freq_process.rs" ||
      name == "arith.rs" || name == "math.rs" || name == "lhdc_level.rs") return Source::Dsp;
  return Source::Other;
}

Panic panicKind(const Thunks &thunks, Address call) {
  const auto op = word(call);
  if ((op & 0xfc000000) != bl) return PanicCount;
  const auto target = branchTarget(call, op);
  return static_cast<Panic>(std::find(thunks.begin(), thunks.end(), target) - thunks.begin());
}

bool signedCheck(Range code, Address pc, Panic kind) {
  const auto cond = word(pc) & 15;
  if (cond != (kind == Mul ? 1u : kind == Neg ? 0u : 6u)) return false;
  for (unsigned i = 1; i <= 6 && code.contains(pc - 4 * i, 4); ++i) {
    const auto op = word(pc - 4 * i);
    if ((op & 0x3f000000) == 0x31000000 || (op & 0x3f000000) == 0x2b000000) {
      if (kind == Mul) return (op & 0xffe0fc1f) == 0xeb20c01f;
      if (kind == Neg) return (op & 0xff20001f) == 0x6b00001f;
      return !(op & 0x80000000);
    }
    // 別の命令が NZCV を更新する場合や制御が移る場合、さらに前の演算は採用しない。
    if ((op & 0x7f000000) == 0x72000000 || (op & 0x7f000000) == 0x6a000000 ||
        (op & 0x3fe00000) == 0x3a000000 || (op & 0x3fe00000) == 0x3a400000 ||
        (op & 0x5f203c00) == 0x1e202000 || (op & 0x5f200c00) == 0x1e200400 ||
        (op & 0xffffffe0) == 0xd51b4200 || (op & 0xfe000000) == 0xd6000000 ||
        branchTarget(pc - 4 * i, op)) return false;
  }
  return false;
}
}

Lhdcv5OverflowChecks findLhdcv5OverflowChecks(const Image &im) {
  Lhdcv5OverflowChecks result{};
  Thunks thunks{};
  if (!findThunks(im, thunks)) return {.conflict = true};
  if (std::find(thunks.begin(), thunks.end(), 0) != thunks.end()) return {};
  Address minPc = UINTPTR_MAX, maxPc = 0;
  // accum.rs の範囲は分岐の位置ではなく、確認済みの DSP パニックブロックから決める。
  for (auto code : im.executable) {
    for (auto pc = code.start; code.contains(pc, 12); pc += 4) {
      if (panicKind(thunks, pc + 8) == PanicCount || panicSource(im, pc) != Source::Dsp) continue;
      minPc = std::min(minPc, pc);
      maxPc = std::max(maxPc, pc);
    }
  }
  if (!maxPc) return {};
  for (auto code : im.executable) {
    for (auto pc = code.start; code.contains(pc, 4); pc += 4) {
      const auto op = word(pc);
      if ((op & 0xff000010) != 0x54000000) continue;
      const auto block = branchTarget(pc, op);
      if (block < minPc || block > maxPc || !code.contains(block, 12)) continue;
      const auto kind = panicKind(thunks, block + 8);
      if (kind == PanicCount || panicSource(im, block) == Source::Other || !signedCheck(code, pc, kind)) continue;
      if (result.count == result.checks.size()) {
        result.overflowed = true;
        return result;
      }
      result.checks[result.count++] = {pc, op, nop};
    }
  }
  return result;
}

namespace {
bool movLine(uint32_t op) { return (op & 0xffe0001f) == 0x52800008; }

unsigned setupFileRegister(const Image &im, Range code, Address swPc) {
  const auto fn = reference(im, code, swPc, swPc + 0x3c, "setup_codec");
  if (!fn || reference(im, code, fn + 8, swPc + 0x3c, "setup_codec")) return 0;
  const auto fnReg = word(fn) & 31;
  unsigned result = 0;
  for (auto pc = fn + 8; pc <= swPc + 0x40 && code.contains(pc, 4); pc += 4) {
    const auto op = word(pc);
    if (branchTarget(pc, op)) break;
    if (!result && (op & 0x9f00001f) == (0x90000000 | fnReg)) return 0;
    if ((op & 0xffc003e0) != 0xa90003e0 || ((op >> 10) & 31) != fnReg) continue;
    const auto fileReg = op & 31;
    if (fileReg < 19 || fileReg > 28 || fileReg == fnReg || result) return 0;
    result = fileReg;
  }
  return result;
}

Lhdcv5SehSetupCodecPatch setupPatch(const Image &im, Range code, Address pc) {
  constexpr auto filePath = "packages/modules/Bluetooth/system/audio_hal_interface/seh_aidl/a2dp/a2dp_encoding_aidl.cc";
  constexpr auto legacyFilePath = "packages/modules/Bluetooth/system/audio_hal_interface/seh_aidl/a2dp_encoding_aidl.cc";
  const bool stockLhdc = word(pc + 8) == 0x7100211f;
  const size_t count = stockLhdc ? 7 : 6;
  const auto unknown = branchTarget(pc + 12, word(pc + 12));
  if (!code.contains(unknown, count * 4) || !movLine(word(unknown))) return {};
  const auto file = pairAddress(unknown + 4, 9);
  if (!matches(im, file, filePath) && !matches(im, file, legacyFilePath)) return {};
  const auto message = reference(im, code, unknown, unknown + 0x68, "Unknown codec_type={}");
  if (!message || unknown + count * 4 > message) return {};
  Address fail = 0;
  for (auto p = message + 8; p <= unknown + 0x68 && code.contains(p, 4); p += 4) {
    if ((word(p) & 0xfc000000) != b) continue;
    const auto log = branchTarget(p, word(p));
    if (!code.contains(log, 4) || (word(log) & 0xfc000000) != bl) return {};
    fail = log + 4;
    break;
  }
  if (!fail || !reference(im, code, fail, fail + 0x40, "Failed to get SehCodecConfiguration")) return {};
  const auto swRef = reference(im, code, unknown + 0x60, unknown + 0x600,
                               "Switching BluetoothAudio HAL to Software");
  if (!swRef) return {};
  Address sw = 0;
  for (unsigned i = 1; i <= 10; ++i) {
    if (movLine(word(swRef - i * 4))) {
      sw = swRef - i * 4;
      break;
    }
  }
  if (!sw || sw < pc) return {};
  const auto reg = setupFileRegister(im, code, sw);
  if (!reg) return {};
  // 既存の各入口は先頭の比較を通る必要がある。途中に直接飛ぶ経路があれば変更しない。
  for (auto p = std::max(code.start, pc - 0x300); p <= sw + 0x300 && code.contains(p, 4); p += 4) {
    const auto dest = branchTarget(p, word(p));
    if (dest > unknown && dest < unknown + count * 4) return {};
  }
  Lhdcv5SehSetupCodecPatch plan{.unknownPc = unknown, .failPc = fail, .swPc = sw, .fileReg = reg};
  const auto emit = [&](uint32_t op) {
    const auto address = unknown + plan.count * 4;
    plan.instructions[plan.count++] = {address, word(address), op};
  };
  // 分岐先とファイル名のアドレスは生成した命令から復元し、即値の折り返しを検出する。
  const auto emitBranch = [&](uint32_t opcode, Address target) {
    const auto address = unknown + plan.count * 4;
    const auto delta = uint32_t((target - address) >> 2);
    const auto op = opcode | (opcode == b ? delta & 0x3ffffff : (delta & 0x7ffff) << 5);
    emit(op);
    return branchTarget(address, op) == target;
  };
  const auto filePc = unknown + (count - 3) * 4;
  if (stockLhdc) {
    // One UI 9 は純正 LHDC V5（7）と aptX LL（10）だけをソフトウェアへ送る。
    emit(0x71001d1f);
    if (!emitBranch(0x54000000, filePc)) return {};
    emit(0x7100291f);
    if (!emitBranch(0x54000001, fail)) return {};
  } else {
    // One UI 7～8.5 は 10 を引いた符号なしの値で aptX LL（10）と LHDC V5 Beta（11）を選ぶ。
    emit(0x51002908);
    emit(0x7100051f);
    if (!emitBranch(0x54000008, fail)) return {};
  }
  const auto pages = uint32_t((file >> 12) - (filePc >> 12));
  const auto page = 0x90000000 | ((pages & 3) << 29) | (((pages >> 2) & 0x7ffff) << 5) | reg;
  const auto add = 0x91000000 | (uint32_t(file & 4095) << 10) | (reg << 5) | reg;
  if (pairAddress(filePc, reg, page, add) != file) return {};
  emit(page);
  emit(add);
  if (!emitBranch(b, sw) || plan.count != count) return {};
  return plan;
}
}

Lhdcv5SehSetupCodecPatch findLhdcv5SehSetupCodecPatch(const Image &im) {
  Lhdcv5SehSetupCodecPatch result{};
  for (auto code : im.executable) {
    for (auto pc = code.start; code.contains(pc, 16); pc += 4) {
      if (word(pc) != 0x7100191f || (word(pc + 4) & 0xff00001f) != 0x54000000 ||
          (word(pc + 8) != 0x7100211f && word(pc + 8) != 0x71001d1f) ||
          (word(pc + 12) & 0xff00001f) != 0x54000001) continue;
      const auto plan = setupPatch(im, code, pc);
      if (!plan.unknownPc) continue;
      if (result.unknownPc) return {.conflict = true};
      result = plan;
    }
  }
  return result;
}

Lhdcv5EnqueueDualAudioPatch findLhdcv5EnqueueDualAudioPatch(const Image &im) {
  Lhdcv5EnqueueDualAudioPatch plan{};
  for (auto code : im.executable) {
    for (auto pc = code.start; code.contains(pc, 8); pc += 4) {
      if (word(pc) != 0x79400c08) continue;
      // 退避やログのアドレス計算が間に入る版でも、同じ w8 のビット検査だけを採用する。
      auto test = pc + 4;
      for (; test - pc <= 12 * 4 && code.contains(test, 4); test += 4)
        if (!preservesRegister(word(test), 8)) break;
      if (test - pc > 12 * 4 || !code.contains(test, 4)) continue;
      const auto op = word(test);
      if ((op & 0xfff8001f) != 0x37400008) continue;
      const auto target = branchTarget(test, op);
      if (!code.contains(target, 4) ||
          !reference(im, code, pc - 0x40, test - 8, "btif_a2dp_source_enqueue_callback") ||
          !reference(im, code, target, target + 0x40, "btif_a2dp_source_enqueue_callback_2nd")) continue;
      for (auto p = target; p <= target + 0x50 && code.contains(p, 4); p += 4) {
        if (word(p) != 0x12177908) continue;
        if (plan.instruction.pc) return {.conflict = true};
        plan.instruction = {test, op, nop};
        break;
      }
    }
  }
  return plan;
}

namespace {
// FindPeerSink の引数設定は順不同で各一回だけ許し、途中に別の処理があれば除外する。
bool callsFindPeerSink(const Image &im, Range code, Address pc, Address fallback) {
  unsigned peerReg = 32;
  bool loadedAddress = false, loadedEndpoint = false, movedPeer = false;
  for (auto p = pc + 8; p <= pc + 24 && code.contains(p, 4) && p < fallback; p += 4) {
    const auto op = word(p);
    if (op == nop) continue;
    if ((op & 0xfc000000) == bl) {
      const auto target = branchTarget(p, op);
      if (!loadedAddress || !loadedEndpoint || !movedPeer || !im.isCode(target)) return false;
      if (target >= pc - 4 && target <= p) return false;
      const auto first = pc - std::min<Address>(pc - code.start, 0x100);
      if (reference(im, code, first, pc - 8, "SetCodecUserConfig")) return true;
      for (auto segment : im.executable)
        if (segment.contains(target, 4))
          return reference(im, segment, target, target + 0x80, "FindPeerSink");
      return false;
    }
    // mov x1, xM は転送元のビットだけを除き、転送先の x1 も照合する。
    if (!movedPeer && (op & 0xffe0ffff) == 0xaa0003e1 && ((op >> 16) & 31) != 31) {
      movedPeer = true;
      continue;
    }
    const auto base = (op >> 5) & 31;
    if (base == 31 || (peerReg != 32 && peerReg != base)) return false;
    peerReg = base;
    if (!loadedAddress && (op & 0xfffffc1f) == 0xf9400400) loadedAddress = true;
    else if (!loadedEndpoint && (op & 0xfffffc1f) == 0x39404403) loadedEndpoint = true;
    else return false;
  }
  return false;
}
}

Lhdcv5SetCodecUserConfigPatch findLhdcv5SetCodecUserConfigPatch(const Image &im) {
  Lhdcv5SetCodecUserConfigPatch plan{};
  for (auto code : im.executable) {
    for (auto pc = code.start + 4; code.contains(pc, 24); pc += 4) {
      const auto op = word(pc);
      if ((op != 0x71001c5f && op != 0x7100205f && op != 0x7100245f) ||
          (word(pc - 4) & 0xfffffc1f) != 0xb9400002) continue;
      const auto branch = word(pc + 4);
      if ((branch & 0xff00001f) != 0x5400000c) continue;
      const auto fallback = branchTarget(pc + 4, branch);
      if (fallback <= pc + 4 || !code.contains(fallback, 4) || !callsFindPeerSink(im, code, pc, fallback)) continue;
      if (plan.instruction.pc) return {.conflict = true};
      plan.instruction = {pc, op, (op & ~(0xfffu << 10)) | (11u << 10)};
      plan.originalLimit = (op >> 10) & 0xfff;
    }
  }
  return plan;
}

namespace {
bool replace(const Lhdcv5Instruction &change, bool undo) {
  auto *ptr = reinterpret_cast<uint32_t *>(change.pc);
  auto expected = undo ? change.replacement : change.original;
  const auto next = undo ? change.original : change.replacement;
  return __atomic_compare_exchange_n(ptr, &expected, next, false, __ATOMIC_SEQ_CST, __ATOMIC_SEQ_CST);
}

using Changes = std::span<const Lhdcv5Instruction>;

void flush(Changes changes) {
  if (changes.empty()) return;
  __builtin___clear_cache(reinterpret_cast<char *>(changes.front().pc),
                          reinterpret_cast<char *>(changes.back().pc + 4));
}

// 変更対象の全ページで保護変更に成功してから命令を書き換える。
const char *apply(const Image &im, Changes changes, Lhdcv5Protect protect) {
  const auto size = sysconf(_SC_PAGESIZE);
  if (size <= 0 || !protect || changes.empty()) return "invalid_target";
  const auto page = [&](size_t i) {
    const auto pc = changes[i].pc;
    return reinterpret_cast<void *>(pc - pc % size);
  };
  constexpr int rx = PROT_READ | PROT_EXEC;
  constexpr int rwx = rx | PROT_WRITE;
  Address last = 0;
  for (const auto &change : changes) {
    if (!im.isCode(change.pc) || change.pc <= last) return "invalid_target";
    last = change.pc;
  }
  // 同じページの命令はまとめて処理し、間にある無関係なページは保護変更しない。
  const auto nextPage = [&](size_t i) {
    auto *p = page(i);
    do { ++i; } while (i < changes.size() && page(i) == p);
    return i;
  };
  size_t opened = 0, written = 0, closed = 0;
  const char *error = nullptr;
  for (; opened < changes.size(); opened = nextPage(opened)) {
    if (protect(page(opened), size, rwx)) {
      error = "protect_write";
      break;
    }
  }
  if (!error) {
    for (; written < changes.size(); ++written) {
      if (!replace(changes[written], false)) {
        error = "changed";
        break;
      }
    }
  }
  while (!error && closed < changes.size()) {
    const auto end = nextPage(closed);
    flush(changes.subspan(closed, end - closed));
    if (protect(page(closed), size, rx)) {
      error = "restore_rx";
      break;
    }
    closed = end;
  }
  if (!error) return nullptr;

  bool restored = true;
  while (opened) {
    auto *p = page(opened - 1);
    const auto end = opened;
    do { --opened; } while (opened && page(opened - 1) == p);
    // 復元中の一時的な保護変更失敗も一度再試行する。
    const auto restoreProtection = [&](int mode) {
      return protect(p, size, mode) == 0 || protect(p, size, mode) == 0;
    };
    if (end <= closed && !restoreProtection(rwx)) {
      restored = false;
      continue;
    }
    const auto limit = std::min(end, written);
    if (opened < limit) {
      // 競合相手の命令は上書きしない。他のページの復元は最後まで続ける。
      for (auto i = limit; i > opened; --i)
        if (!replace(changes[i - 1], true)) restored = false;
      flush(changes.subspan(opened, limit - opened));
    }
    if (!restoreProtection(rx)) restored = false;
  }
  return restored ? error : "rollback_failed";
}
}

const char *applyLhdcv5OverflowPatch(const Image &im, const Lhdcv5OverflowChecks &plan, Lhdcv5Protect protect) {
  if (plan.conflict) return "conflict";
  if (plan.overflowed || plan.count > plan.checks.size()) return "overflow";
  if (!plan.count) return "not_found";
  return apply(im, {plan.checks.data(), plan.count}, protect);
}

const char *applyLhdcv5SehSetupCodecPatch(const Image &im, const Lhdcv5SehSetupCodecPatch &plan,
                                         Lhdcv5Protect protect) {
  if (plan.conflict) return "conflict";
  if (!plan.unknownPc || !plan.count || plan.count > plan.instructions.size()) return "not_found";
  return apply(im, {plan.instructions.data(), plan.count}, protect);
}

const char *applyLhdcv5EnqueueDualAudioPatch(const Image &im, const Lhdcv5EnqueueDualAudioPatch &plan,
                                            Lhdcv5Protect protect) {
  if (plan.conflict) return "conflict";
  if (!plan.instruction.pc) return "not_found";
  return apply(im, {&plan.instruction, 1}, protect);
}

const char *applyLhdcv5SetCodecUserConfigPatch(const Image &im, const Lhdcv5SetCodecUserConfigPatch &plan,
                                              Lhdcv5Protect protect) {
  if (plan.conflict) return "conflict";
  if (!plan.instruction.pc) return "not_found";
  return apply(im, {&plan.instruction, 1}, protect);
}
}
