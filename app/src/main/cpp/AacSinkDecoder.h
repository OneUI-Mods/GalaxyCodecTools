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

using DecodedDataCallback = void (*)(uint8_t *, uint32_t);
struct A2dpDecoderInterface {
  bool (*decoder_init)(DecodedDataCallback);
  void (*decoder_cleanup)();
  bool (*decoder_decode_packet)(BtHdr *);
  void (*decoder_start)();
  void (*decoder_suspend)();
  void (*decoder_configure)(const uint8_t *);
};

static_assert(offsetof(BtHdr, data) == 8);
static_assert(sizeof(A2dpDecoderInterface) == 48);

const A2dpDecoderInterface *aacSinkDecoderInterface() noexcept;
}
