#pragma once

#include "Lhdcv5RuntimePatch.h"
#include <cassert>
#include <cstring>

namespace codec::test {
inline uint32_t cond(int delta, unsigned condition) {
  return 0x54000000 | ((uint32_t(delta) & 0x7ffff) << 5) | condition;
}

inline uint32_t branch(int delta) { return 0x14000000 | (uint32_t(delta) & 0x3ffffff); }

// 実機と同じ相対アドレス指定で SEH の分岐とログ参照を組み立てる。
struct Lhdcv5PatchFixture {
  uint32_t code[2048]{};
  char data[4096]{};
  size_t used{};

  Address pc(int i) const { return reinterpret_cast<Address>(code + i); }
  Image image() const {
    Image im{};
    im.executable[0] = im.readable[0] = {pc(0), pc(2048)};
    im.constants[0] = im.readable[1] = {reinterpret_cast<Address>(data), reinterpret_cast<Address>(data + used)};
    return im;
  }
  Address store(const void *bytes, size_t size) {
    assert(used + size <= sizeof(data));
    auto *dest = data + used;
    std::memcpy(dest, bytes, size);
    used += size;
    return reinterpret_cast<Address>(dest);
  }
  void pair(int i, unsigned reg, Address address) {
    const auto pages = uint32_t((address >> 12) - (pc(i) >> 12));
    code[i] = 0x90000000 | ((pages & 3) << 29) | (((pages >> 2) & 0x7ffff) << 5) | reg;
    code[i + 1] = 0x91000000 | ((address & 4095) << 10) | (reg << 5) | reg;
  }
  Address text(int i, const char *s, unsigned reg = 8) {
    const auto address = store(s, std::strlen(s) + 1);
    pair(i, reg, address);
    return address;
  }
  void userConfig(int i, unsigned limit) {
    text(i - 45, "SetCodecUserConfig", 25);
    code[i - 1] = 0xb94002e2;
    code[i] = 0x7100005f | (limit << 10);
    code[i + 1] = cond(63, 12);
    code[i + 2] = 0xf9400660;
    code[i + 3] = 0x39404663;
    code[i + 4] = 0xaa1403e1;
    code[i + 5] = 0x80000000 | branch(95);
    text(i + 118, "FindPeerSink");
  }
  Address setup(int i, unsigned fileReg, bool stockLhdc, bool legacyPath = false) {
    code[i - 20] = 0x7100191f;
    code[i - 19] = cond(10, 0);
    code[i - 18] = stockLhdc ? 0x7100211f : 0x71001d1f;
    code[i - 17] = cond(17, 1);
    code[i] = 0x52803088;
    const auto file = text(i + 1, legacyPath ?
        "packages/modules/Bluetooth/system/audio_hal_interface/seh_aidl/a2dp_encoding_aidl.cc" :
        "packages/modules/Bluetooth/system/audio_hal_interface/seh_aidl/a2dp/a2dp_encoding_aidl.cc", 9);
    text(i + (stockLhdc ? 7 : 6), "Unknown codec_type={}", 3);
    code[i + 25] = branch(-65);
    code[i - 40] = 0x94000001;
    text(i - 35, "Failed to get SehCodecConfiguration", 3);
    code[i + 50] = 0x52805768;
    text(i + 51, "setup_codec", 12);
    text(i + 54, "Switching BluetoothAudio HAL to Software", 3);
    code[i + 58] = 0xa90783e0 | (12 << 10) | fileReg;
    return file;
  }
};
}
