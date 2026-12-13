#pragma once

#include <cstdint>

namespace codec {
// 先頭の長さは長さ自身を含まない。ベンダー ID とコーデック ID はリトルエンディアン。
constexpr bool isOpusSinkCodecInfo(const uint8_t *info) noexcept {
  return info && info[0] >= 9 && (info[1] >> 4) == 0 && info[2] == 0xff &&
         info[3] == 0xe0 && info[4] == 0 && info[5] == 0 && info[6] == 0 &&
         info[7] == 1 && info[8] == 0 && info[9] != 0;
}

constexpr bool isAacSinkCodecInfo(const uint8_t *info) noexcept {
  return info && info[0] >= 8 && (info[1] >> 4) == 0 && info[2] == 0x02 &&
         (info[3] & 0x80) && (info[4] || (info[5] & 0xf0)) && (info[5] & 0x0c);
}
}
