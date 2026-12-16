#pragma once

#include <array>
#include <cstdio>
#include <cstring>
#include <ctime>
#include <mutex>

namespace codec {
// 音声フレームの成功は記録しない。出力時にもヒープを使わず、行末に改行を一つ確保する。
class NativeEventRing {
  static constexpr size_t count = 24, width = 128;
  std::array<std::array<char, width>, count> entries{};
  std::mutex mutex;
  unsigned long long sequence{};
  char previous[width]{};

public:
  void record(const char *type, const char *detail) {
    char message[width];
    std::snprintf(message, sizeof(message), "%s %s", type, detail);
    std::lock_guard lock(mutex);
    if (!std::strcmp(message, previous)) return;
    std::strcpy(previous, message);
    timespec now{};
    clock_gettime(CLOCK_MONOTONIC, &now);
    auto &entry = entries[sequence % count];
    std::snprintf(entry.data(), width, "%llu %llums %s", ++sequence,
                  now.tv_sec * 1000ULL + now.tv_nsec / 1000000, message);
  }

  auto read() {
    std::array<char, count * width + 1> text{};
    std::lock_guard lock(mutex);
    size_t used = 0;
    for (auto i = sequence > count ? sequence - count : 0; i < sequence; ++i) {
      const auto line = entries[i % count].data();
      if (used) text[used++] = '\n';
      const auto size = std::strlen(line);
      std::memcpy(text.data() + used, line, size);
      used += size;
    }
    return text;
  }
};

inline NativeEventRing nativeEvents;

template<class... Args> void recordEvent(const char *type, const char *format, Args... args) {
  char detail[128];
  if constexpr (sizeof...(args)) std::snprintf(detail, sizeof(detail), format, args...);
  else std::snprintf(detail, sizeof(detail), "%s", format);
  nativeEvents.record(type, detail);
}
}
