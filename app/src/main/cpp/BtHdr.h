#pragma once

#include <cstddef>
#include <cstdint>

namespace codec {
struct BtHdr {
  uint16_t event;
  uint16_t len;
  uint16_t offset;
  uint16_t layer_specific;
  uint8_t data[];
};

static_assert(offsetof(BtHdr, data) == 8);
}
