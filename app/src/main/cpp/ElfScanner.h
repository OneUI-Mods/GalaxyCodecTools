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
  bool canRead(Address p, size_t size) const;
  bool isCode(Address p) const;
};

struct Targets {
  Address supported{}, create{}, update{}, getInterface{}, halInfo{}, sinkSupported{}, getDecoder{};
  size_t aacSinkSize{};
  Address aacSinkAlloc{};
  Address aacSinkCtor{};
};

bool isBluetooth(std::string_view name);
Image findImage();
Targets resolve(const Image &image);
}
