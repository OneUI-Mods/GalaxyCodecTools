#pragma once

#include "ElfScanner.h"
#include <sys/mman.h>

namespace codec {
struct Lhdcv5Instruction {
  Address pc{};
  uint32_t original{}, replacement{};
};

struct Lhdcv5OverflowChecks {
  std::array<Lhdcv5Instruction, 256> checks{};
  size_t count{};
  bool overflowed{}, conflict{};
};

struct Lhdcv5SehSetupCodecPatch {
  std::array<Lhdcv5Instruction, 7> instructions{};
  size_t count{};
  Address unknownPc{}, failPc{}, swPc{};
  unsigned fileReg{};
  bool conflict{};
};

struct Lhdcv5EnqueueDualAudioPatch {
  Lhdcv5Instruction instruction{};
  bool conflict{};
};

struct Lhdcv5SetCodecUserConfigPatch {
  Lhdcv5Instruction instruction{};
  uint32_t originalLimit{};
  bool conflict{};
};

using Lhdcv5Protect = int (*)(void *, size_t, int);
Lhdcv5OverflowChecks findLhdcv5OverflowChecks(const Image &image);
Lhdcv5SehSetupCodecPatch findLhdcv5SehSetupCodecPatch(const Image &image);
Lhdcv5EnqueueDualAudioPatch findLhdcv5EnqueueDualAudioPatch(const Image &image);
Lhdcv5SetCodecUserConfigPatch findLhdcv5SetCodecUserConfigPatch(const Image &image);

// 成功時は nullptr、失敗時は診断用の固定文字列を返す。
const char *applyLhdcv5OverflowPatch(const Image &, const Lhdcv5OverflowChecks &,
                                    Lhdcv5Protect protect = mprotect);
const char *applyLhdcv5SehSetupCodecPatch(const Image &, const Lhdcv5SehSetupCodecPatch &,
                                         Lhdcv5Protect protect = mprotect);
const char *applyLhdcv5EnqueueDualAudioPatch(const Image &, const Lhdcv5EnqueueDualAudioPatch &,
                                            Lhdcv5Protect protect = mprotect);
const char *applyLhdcv5SetCodecUserConfigPatch(const Image &, const Lhdcv5SetCodecUserConfigPatch &,
                                              Lhdcv5Protect protect = mprotect);
}
