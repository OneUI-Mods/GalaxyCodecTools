#pragma once

#include <algorithm>
#include <cstddef>
#include <cstdint>

namespace codec {
// キューの滞留時間で段階を選ぶ設計を提案した @Fexture69 さんに感謝。
// 呼び出し周期によらず、連続する二つの観測が同じ条件を満たす時間だけを数える。
class Lhdcv5AutoPolicy {
  uint64_t previousUs{}, quietUs{}, busyUs{}, cooldownUs{};
  size_t previousDepth{};
  bool observed{};

public:
  void reset() noexcept { *this = {}; }

  unsigned sample(uint64_t nowUs, size_t queueLen, unsigned currentIndex,
                  unsigned floor, unsigned ceiling) noexcept {
    const auto safeFloor = std::min(ceiling, std::max(floor, 3u));
    if (nowUs < previousUs) reset();
    const auto elapsed = nowUs - previousUs;
    const bool continuous = observed && elapsed <= 250000;
    quietUs = continuous && queueLen <= 2 && previousDepth <= 2 ? quietUs + elapsed : 0;
    busyUs = continuous && queueLen >= 5 && previousDepth >= 5 ? busyUs + elapsed : 0;
    previousUs = nowUs;
    previousDepth = queueLen;
    observed = true;
    cooldownUs -= std::min(cooldownUs, elapsed);

    const auto current = std::clamp(currentIndex, safeFloor, ceiling);
    if (current != currentIndex || cooldownUs) return current;
    unsigned next = current;
    if (queueLen >= 10 || busyUs >= 20000) {
      next -= std::min(current - safeFloor, queueLen >= 10 ? 2u : 1u);
    } else if (quietUs >= 10000000 && current < ceiling) {
      ++next;
    }
    if (next != current) {
      quietUs = busyUs = 0;
      cooldownUs = 2000000;
    }
    return next;
  }
};
}
