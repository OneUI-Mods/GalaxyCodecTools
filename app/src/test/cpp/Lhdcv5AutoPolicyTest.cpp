#include "Lhdcv5AutoPolicy.h"
#include <cassert>

using codec::Lhdcv5AutoPolicy;

int main() {
  for (unsigned ceiling : {5u, 6u, 7u, 8u}) {
    Lhdcv5AutoPolicy policy;
    unsigned current = 5;
    for (unsigned tick = 0; tick <= 4000; ++tick) {
      current = policy.sample(tick * 10000, 2, current, 0, ceiling);
      assert(current == std::min(5u + tick / 1000, ceiling));
    }
  }
  Lhdcv5AutoPolicy policy;
  assert(policy.sample(0, 4, 8, 1, 8) == 8);
  assert(policy.sample(10000, 5, 8, 1, 8) == 8);
  assert(policy.sample(29999, 9, 8, 1, 8) == 8);
  assert(policy.sample(30000, 5, 8, 1, 8) == 7);
  assert(policy.sample(2029999, 10, 7, 1, 8) == 7);
  assert(policy.sample(2030000, 10, 7, 1, 8) == 5);
  assert(policy.sample(4030000, 10, 5, 1, 8) == 3);
  assert(policy.sample(6030000, 10, 3, 1, 8) == 3);
  assert(policy.sample(6030001, 10, 6, 5, 8) == 5);
  assert(policy.sample(6030002, 10, 4, 6, 4) == 4);
  assert(policy.sample(6030003, 10, 0, 0, 2) == 2);
  policy.reset();
  assert(policy.sample(0, 10, 6, 0, 8) == 4);
  // 長い中断や時刻の巻き戻りを連続滞留に含めない。
  assert(policy.sample(3000000, 5, 4, 0, 8) == 4);
  assert(policy.sample(3010000, 5, 4, 0, 8) == 4);
  assert(policy.sample(3260001, 5, 4, 0, 8) == 4);
  assert(policy.sample(10000, 5, 4, 0, 8) == 4);
  assert(policy.sample(20000, 5, 4, 0, 8) == 4);
  assert(policy.sample(30000, 5, 4, 0, 8) == 3);
  policy.reset();
  for (unsigned tick = 0; tick < 40; ++tick)
    assert(policy.sample(tick * 250000, 1, 5, 0, 8) == 5);
  for (unsigned tick = 0; tick < 40; ++tick)
    assert(policy.sample(10000001 + tick * 250000, 1, 5, 0, 8) == 5);
  assert(policy.sample(20000001, 1, 5, 0, 8) == 6);
}
