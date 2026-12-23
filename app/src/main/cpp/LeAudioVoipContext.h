#pragma once

#include <cstdint>

namespace codec {
// 端末から見た入力と出力。Override の引数には VoIP フラグがない。
struct LeAudioVoipContext {
  uint16_t sink;
  uint16_t source;
  uint8_t inVoip = 0;
  constexpr bool operator==(const LeAudioVoipContext &) const = default;
};

constexpr LeAudioVoipContext adjustLeAudioVoipContext(LeAudioVoipContext context, uint8_t inCall) noexcept {
  if (inCall != 0) return context;
  constexpr unsigned conversational = 0x0002u;
  constexpr uint16_t media = 0x0004u;
  context.sink &= ~conversational;
  // 再生側が会話ビットの除去で空になった場合だけ補い、録音だけのときは再生を作らない。
  if (context.source & conversational) {
    context.source &= ~conversational;
    if (context.source == 0) context.source = media;
  }
  context.inVoip = 0;
  return context;
}
}
