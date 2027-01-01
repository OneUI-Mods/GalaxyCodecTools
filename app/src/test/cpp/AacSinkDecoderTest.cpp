#include "AacSinkDecoder.h"
#include <media/NdkMediaCodec.h>
#include <new>

using namespace codec;
using namespace fake;

namespace {
void receive(uint8_t *pcm, uint32_t size) {
  assert(size == 4 && pcm[0] == 1 && pcm[3] == 4);
  ++callbacks;
}
}

int main() {
  const auto &api = *aacSinkDecoderInterface();
  constexpr uint8_t full[]{0x20, 0, 0x12, 0x10, 0x1f, 0xe0, 0x31, 8, 0x80, 0x23, 4, 0x60, 0xe0};
  constexpr uint8_t same[]{0x83, 0x10, 0x88, 2, 0x30, 0x46, 0x0e, 0};
  alignas(BtHdr) uint8_t storage[sizeof(BtHdr) + 7 + sizeof(full)]{};
  auto *packet = new (storage) BtHdr{};
  packet->offset = 7;
  assert(!api.decoder_init(nullptr));
  assert(api.decoder_init(receive));
  api.decoder_start();
  assert(!api.decoder_decode_packet(nullptr) && !api.decoder_decode_packet(packet));
  const auto decode = [&](const auto &payload) {
    packet->len = sizeof(payload);
    std::memcpy(packet->data + packet->offset, payload, sizeof(payload));
    return api.decoder_decode_packet(packet);
  };
  assert(!decode(same));
  assert(aacSinkDiagSnapshot().lastParseError == AacLatmError::NoFallback);
  unavailable = true;
  assert(!decode(full));
  unavailable = false;
  failStart = true;
  assert(!decode(full));
  failStart = false;
  assert(decode(full) && decode(same));
  assert(starts == 1 && callbacks == 2 && releases == 2);
  assert(format.rate == 44100 && format.channels == 2 && format.csd[0] == 0x12 && format.csd[1] == 0x10);
  api.decoder_suspend();
  assert(flushes == 1 && decode(same) && starts == 1);
  constexpr uint8_t mono[]{8, 0, 2, 0x80, 0, 0x88, 0, 0, 0};
  api.decoder_configure(mono);
  assert(decode(same) && starts == 2 && stops == 1);
  assert(format.rate == 48000 && format.channels == 1 && format.csd[0] == 0x11 && format.csd[1] == 0x88);
  assert(decode(full) && starts == 3 && stops == 2 && callbacks == 5);
  invalidOutput = true;
  assert(!decode(same) && callbacks == 5 && releases == 6 && stops == 3);
  invalidOutput = false;
  shortInput = true;
  assert(!decode(same) && stops == 4);
  shortInput = false;
  assert(decode(same));
  auto before = aacSinkDiagSnapshot();
  assert(before.activeSampleRate == 44100 && before.activeChannels == 2);
  assert(before.fallbackSampleRate == 48000 && before.fallbackChannels == 1);
  assert(before.codecFail == 3 && before.drainFail == 1 && before.parseFail == 3);
  const auto previousDrains = drains, previousCallbacks = callbacks;
  busyInputs = 1;
  assert(decode(same) && retries == 1 && callbacks == previousCallbacks + 1);
  assert(drains == previousDrains + 3);
  auto after = aacSinkDiagSnapshot();
  assert(after.requeuedAfterDrain == 1 && after.decodedFrames == before.decodedFrames + 1);
  assert(!after.inputTimeout);
  busyInputs = 2;
  assert(!decode(same) && retries == 2 && !busyInputs);
  assert(aacSinkDiagSnapshot().inputTimeout == 1 && aacSinkDiagSnapshot().decodedFrames == after.decodedFrames);
  const auto frames = aacSinkDiagSnapshot().decodedFrames;
  outputCount = 0;
  assert(decode(same) && lastTimeout == 2000 && aacSinkDiagSnapshot().decodedFrames == frames);
  outputCount = 1;
  outputSize = 0;
  assert(decode(same) && lastTimeout == 2000 && aacSinkDiagSnapshot().decodedFrames == frames);
  outputSize = 4;
  outputFlags = AMEDIACODEC_BUFFER_FLAG_CODEC_CONFIG;
  assert(decode(same) && lastTimeout == 2000 && aacSinkDiagSnapshot().decodedFrames == frames);
  outputFlags = 0;
  outputCount = 2;
  assert(decode(same) && lastTimeout == 0 && aacSinkDiagSnapshot().decodedFrames == frames + 2);
  assert(aacSinkDiagSnapshot().decodedFrames == static_cast<uint64_t>(callbacks));
  api.decoder_cleanup();
  assert(!aacSinkDiagSnapshot().activeSampleRate && !aacSinkDiagSnapshot().fallbackChannels);
  assert(starts == stops && !decode(full));
  assert(api.decoder_init(receive) && !decode(same));
  api.decoder_cleanup();

  // 二つとも返却済みの状態で再入し、同じコールバックを再登録しても古い残りは渡さない。
  static int previousReleases{};
  previousReleases = releases;
  const auto delivered = aacSinkDiagSnapshot().decodedFrames;
  static DecodedDataCallback reenter = [](uint8_t *pcm, uint32_t size) {
    const auto &decoder = *aacSinkDecoderInterface();
    assert(releases == previousReleases + 2);
    decoder.decoder_suspend();
    decoder.decoder_cleanup();
    assert(decoder.decoder_init(reenter));
    receive(pcm, size);
  };
  assert(api.decoder_init(reenter) && decode(full));
  assert(aacSinkDiagSnapshot().decodedFrames == delivered + 1 && starts == stops);
  assert(!decode(same));
  api.decoder_cleanup();

  const auto failures = aacSinkDiagSnapshot().drainFail;
  assert(api.decoder_init([](uint8_t *, uint32_t) { throw 1; }));
  assert(!decode(full) && starts == stops);
  assert(aacSinkDiagSnapshot().drainFail == failures + 1);
  api.decoder_cleanup();
}
