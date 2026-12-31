#include "AvdtTransientRetry.h"
#include <cassert>

using namespace codec;

namespace {
constexpr uint64_t sbcId = 0, aacId = 2;

void checkCodecIds() {
  constexpr uint8_t sbc[]{6, 0, 0, 0x21, 0x15, 2, 53};
  constexpr uint8_t aac[]{8, 0, 2, 0x80, 1, 4, 0, 0, 0};
  constexpr uint8_t aptx[]{9, 0, 0xff, 0x4f, 0, 0, 0, 1, 0, 0x12};
  constexpr uint8_t hd[]{13, 0, 0xff, 0xd7, 0, 0, 0, 0x24, 0, 0x12, 0, 0, 0, 0};
  constexpr uint8_t adaptive[]{10, 0, 0xff, 0xd7, 0, 0, 0, 0xad, 0, 0x10, 2};
  constexpr uint8_t ldac[]{10, 0, 0xff, 0x2d, 1, 0, 0, 0xaa, 0, 4, 1};
  constexpr uint8_t lhdcv5[]{10, 0, 0xff, 0x3a, 5, 0, 0, 0x35, 0x4c, 1, 2};
  static_assert(codecIdFromA2dpInfo(sbc) == sbcId);
  static_assert(codecIdFromA2dpInfo(aac) == aacId);
  static_assert(codecIdFromA2dpInfo(aptx) == 0x0001'0000004f'ffULL);
  static_assert(codecIdFromA2dpInfo(hd) == 0x0024'000000d7'ffULL);
  static_assert(codecIdFromA2dpInfo(adaptive) == 0x00ad'000000d7'ffULL);
  static_assert(codecIdFromA2dpInfo(ldac) == 0x00aa'0000012d'ffULL);
  static_assert(codecIdFromA2dpInfo(lhdcv5) == 0x4c35'0000053a'ffULL);

  // 最小長の情報で、メディア種別の下位ビットとベンダー番号の上位バイトも確認する。
  constexpr uint8_t vendor[]{8, 0x0f, 0xff, 1, 2, 3, 4, 5, 6};
  constexpr uint8_t empty[]{0}, shortInfo[]{1, 0}, nonAudio[]{2, 0x10, 2};
  constexpr uint8_t shortVendor[]{7, 0, 0xff, 1, 2, 3, 4, 5};
  static_assert(codecIdFromA2dpInfo(vendor) == 0x0605'04030201'ffULL);
  static_assert(codecIdFromA2dpInfo(nullptr) == UINT64_MAX);
  static_assert(codecIdFromA2dpInfo(empty) == UINT64_MAX);
  static_assert(codecIdFromA2dpInfo(shortInfo) == UINT64_MAX);
  static_assert(codecIdFromA2dpInfo(shortVendor) == UINT64_MAX);
  static_assert(codecIdFromA2dpInfo(nonAudio) == UINT64_MAX);
}

void checkRejections() {
  static_assert(!isGenericTransientAvdtRej(0x31, 0, 9, 1));
  static_assert(isGenericTransientAvdtRej(0x81, 1, 3, 0));
  static_assert(isGenericTransientAvdtRej(0x12, 0, 3, 1));
  static_assert(isGenericTransientAvdtRej(0x13, 0, 3, 1));
  static_assert(isGenericTransientAvdtRej(0x14, 0, 5, 1));
  static_assert(isGenericTransientAvdtRej(0x31, 0, 5, 1));
  static_assert(!isGenericTransientAvdtRej(0x81, 0, 3, 1));
  static_assert(!isGenericTransientAvdtRej(0x81, 7, 3, 1));
  static_assert(!isGenericTransientAvdtRej(0x13, 7, 3, 1));
  static_assert(!isGenericTransientAvdtRej(0x31, 7, 5, 1));
  static_assert(!isGenericTransientAvdtRej(0x81, 1, 6, 1));
  static_assert(!isGenericTransientAvdtRej(0x05, 1, 3, 1));
  static_assert(!isGenericTransientAvdtRej(0x13, 1, 0, 0));
  static_assert(!isGenericTransientAvdtRej(0x13, 1, 0, 1));
  for (unsigned err = 0xc1; err <= 0xff; ++err)
    assert(!isGenericTransientAvdtRej(err, 1, 3, 1));
}

void checkRetryLimit() {
  GenericAvdtTransientRetry retry;
  GenericAvdtTransientRetry::ConsumedRetry result;
  // 毎回直前の再試行を起点とし、最初から 2 秒を超えても連続した拒否を制限する。
  for (unsigned count = 1; count <= 3; ++count) {
    const auto now = (count - 1) * 1500;
    assert(retry.noteRejection(aacId, 0x81, 1, 3, 4, now));
    assert(retry.consume(aacId, now, &result));
    assert(result.count == count && result.errCode == 0x81 && result.errParam == 1 && result.sigId == 3);
    assert(!retry.consume(aacId, now));
  }
  assert(retry.noteRejection(aacId, 0x81, 1, 3, 4, 5000));
  assert(!retry.consume(aacId, 5000));
  assert(!retry.consume(aacId, 5001));
  assert(retry.noteRejection(aacId, 0x31, 0, 5, 5, 5001));
  assert(retry.consume(aacId, 5001, &result));
  assert(result.count == 1 && result.errCode == 0x31 && result.errParam == 0 && result.sigId == 5);
}

void checkPendingRejection() {
  GenericAvdtTransientRetry retry;
  const auto reject = [&] { assert(retry.noteRejection(aacId, 0x81, 1, 3, 4, 1000)); };
  assert(!retry.consume(UINT64_MAX, 1000));
  reject();
  assert(!retry.consume(sbcId, 1000));
  assert(!retry.consume(aacId, 1000));
  reject();
  assert(!retry.consume(aacId, 999));
  assert(!retry.consume(aacId, 1000));
  reject();
  assert(!retry.consume(aacId, 1501));
  reject();
  assert(!retry.noteRejection(UINT64_MAX, 0x81, 1, 3, 4, 1000));
  assert(!retry.consume(aacId, 1000));
  reject();
  assert(!retry.noteRejection(aacId, 0xd0, 1, 3, 4, 1000));
  assert(!retry.consume(aacId, 1000));
  reject();
  assert(retry.consume(aacId, 1500));
}

void checkRetryHistory() {
  GenericAvdtTransientRetry retry;
  GenericAvdtTransientRetry::ConsumedRetry result;
  const auto reject = [&](uint64_t id) { assert(retry.noteRejection(id, 0x13, 0, 3, 2, 1000)); };
  reject(aacId);
  assert(retry.consume(aacId, 1000, &result) && result.count == 1);
  reject(aacId);
  retry.noteResponse();
  assert(!retry.consume(aacId, 1000));
  reject(aacId);
  assert(retry.consume(aacId, 1000, &result) && result.count == 2);
  reject(sbcId);
  assert(retry.consume(sbcId, 1000, &result) && result.count == 1);
  reject(sbcId);
  retry.reset();
  assert(!retry.consume(sbcId, 1000));
  reject(sbcId);
  assert(retry.consume(sbcId, 1100, &result) && result.count == 1);
  reject(sbcId);
  assert(retry.consume(sbcId, 1050, &result) && result.count == 1);
}
}

int main() {
  checkCodecIds();
  checkRejections();
  checkRetryLimit();
  checkPendingRejection();
  checkRetryHistory();
}
