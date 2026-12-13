#pragma once
#include <array>
#include <cassert>
#include <cstdint>
#include <cstring>
#include <string_view>

struct AMediaFormat {
  std::string_view mime{};
  int rate{}, channels{}, adts{-1};
  std::array<uint8_t, 2> csd{};
};
inline AMediaFormat *AMediaFormat_new() { return new AMediaFormat; }
inline void AMediaFormat_delete(AMediaFormat *format) { delete format; }
inline void AMediaFormat_setString(AMediaFormat *format, std::string_view name, const char *value) {
  assert(name == "mime");
  format->mime = value;
}
inline void AMediaFormat_setInt32(AMediaFormat *format, std::string_view name, int value) {
  if (name == "sample-rate")
    format->rate = value;
  else if (name == "channel-count")
    format->channels = value;
  else {
    assert(name == "is-adts");
    format->adts = value;
  }
}
inline void AMediaFormat_setBuffer(AMediaFormat *format, std::string_view name, const void *data,
                                   size_t size) {
  assert(name == "csd-0" && size == format->csd.size());
  std::memcpy(format->csd.data(), data, size);
}
