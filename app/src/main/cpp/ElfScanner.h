#pragma once

#include <array>
#include <cstddef>
#include <cstdint>
#include <string_view>

namespace codec {
using Address = uintptr_t;

struct Range {
  Address start{}, end{};
  bool contains(Address p, size_t size) const { return p >= start && p < end && size <= end - p; }
};

struct Image {
  std::array<Range, 16> readable{}, executable{}, constants{}, writable{};
  char buildId[129]{};
  bool found{};
  Address baseAddress{};
  Address rva(Address target) const {
    return baseAddress && target >= baseAddress ? target - baseAddress : 0;
  }
  bool canRead(Address p, size_t size) const;
  bool isCode(Address p) const;
};

enum ScanBit : uint32_t {
  SupportBit = 1, CreateBit = 2, HalBit = 4, SinkBit = 8, DecoderBit = 16, CtorBit = 32,
};

struct Targets {
  Address supported{}, create{}, update{}, getInterface{}, halInfo{}, sinkSupported{}, getDecoder{};
  size_t aacSinkSize{};
  Address aacSinkAlloc{};
  Address aacSinkCtor{};
  uint32_t foundMask{}, conflictMask{};
  int32_t sinkSbcIndex{-1}, sinkAacIndex{-1}, sinkOpusIndex{-1};
  uint32_t gateMask{};
  bool hasAptxHdGate{}, hasLhdcv5Gate{}, hasOpusGate{}, hasLc3Gate{};
};

bool isBluetooth(std::string_view name);
Image findImage();
Targets resolve(const Image &image);
}
