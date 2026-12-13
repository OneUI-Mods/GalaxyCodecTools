#include "ElfScanner.h"
#include "NativeHookApi.h"
#include "AacSinkDecoder.h"
#include "SinkCodecPolicy.h"
#include <algorithm>
#include <atomic>
#include <cstdio>
#include <cstring>
#include <jni.h>
#include <new>

using namespace codec;

namespace {
using Support = bool (*)(int);
using SinkSupported = uint8_t (*)(const uint8_t *);
using GetDecoder = const A2dpDecoderInterface *(*)(const uint8_t *);
using Create = void *(*)(int, int);
using Alloc = void *(*)(size_t);
using SinkCtor = void (*)(void *, int);
using Update = void (*)(void *);
using GetInterface = const void *(*)(int);

std::atomic<bool> masterEnabled{}, unlockAptxHd{}, unlockLhdcv5{}, unlockOpus{}, offloadAptxHd{};
std::atomic<bool> unlockSinkOpus{}, unlockSinkAac{};
std::atomic<int32_t> opusPriority{4501};
std::atomic<uint64_t> hdHits{}, lhdcHits{}, opusHits{}, priorityHits{}, halHits{};
std::atomic<uint64_t> sinkOpusHits{}, sinkAacHits{}, sinkAacDecoderHits{}, sinkAacCtorHits{};
std::atomic<uint64_t> sinkCodecHits{};
std::atomic<Support> originalSupport{};
std::atomic<SinkSupported> originalSinkSupported{};
std::atomic<GetDecoder> originalGetDecoder{};
std::atomic<Create> originalCreate{};
std::atomic<Update> originalUpdate{};
std::atomic<InstallHook> installHook{};
std::atomic<RemoveHook> removeHook{};
std::atomic<bool> ready{}, examined{}, busy{}, pending{};
std::atomic<const char *> state{"waiting_api"};
Image image{};
Targets targets{};

bool enabled() { return ready.load() && masterEnabled.load(); }

bool hasAacSinkCtor() {
  return targets.sinkAacIndex >= 0 && targets.aacSinkAlloc && targets.aacSinkCtor && targets.aacSinkSize;
}

// 登録完了後も、受信判定・デコーダ・生成経路がすべて揃うまでは AAC を開放しない。
bool hasAacSinkPath() {
  return targets.getDecoder && targets.sinkSupported && hasAacSinkCtor();
}

bool supported(int index) noexcept {
  if (enabled()) {
    if (index == 3 && unlockAptxHd) {
      ++hdHits;
      return true;
    }
    if (index == 7 && unlockLhdcv5) {
      ++lhdcHits;
      return true;
    }
    if (index == 6 && unlockOpus) {
      ++opusHits;
      return true;
    }
    if (targets.sinkAacIndex >= 0 && index == targets.sinkAacIndex && unlockSinkAac) {
      if (!hasAacSinkPath())
        return false;
      ++sinkAacHits;
      return true;
    }
    if (targets.sinkOpusIndex >= 0 && index == targets.sinkOpusIndex && unlockSinkOpus) {
      ++sinkOpusHits;
      return true;
    }
  }
  try {
    auto original = originalSupport.load();
    return original && original(index);
  } catch (...) {
    return false;
  }
}

uint8_t sinkCodecSupported(const uint8_t *info) noexcept {
  if (enabled() && ((unlockSinkOpus && targets.sinkOpusIndex >= 0 && isOpusSinkCodecInfo(info)) ||
                    (unlockSinkAac && hasAacSinkPath() && isAacSinkCodecInfo(info)))) {
    ++sinkCodecHits;
    return 0;
  }
  // SBC、他社のベンダー形式、無効な入力はすべて純正に委ねる。
  try {
    if (auto original = originalSinkSupported.load())
      return original(info);
  } catch (...) {
  }
  // 登録途中で元関数がまだ使えない場合や例外時は許可しない。
  return 0xc2;
}

const A2dpDecoderInterface *getDecoderInterface(const uint8_t *info) noexcept {
  if (enabled() && unlockSinkAac && hasAacSinkPath() && isAacSinkCodecInfo(info)) {
    ++sinkAacDecoderHits;
    return aacSinkDecoderInterface();
  }
  try {
    if (auto original = originalGetDecoder.load())
      return original(info);
  } catch (...) {
  }
  return nullptr;
}

void *createCodec(int index, int priority) noexcept {
  if (index == 6 && priority == -1 && enabled() && unlockOpus) {
    priority = opusPriority.load();
    ++priorityHits;
  }
  void *obj = nullptr;
  try {
    auto original = originalCreate.load();
    if (!original)
      return nullptr;
    auto result = original(index, priority);
    if (result || !enabled() || !unlockSinkAac || !hasAacSinkPath() ||
        index != targets.sinkAacIndex)
      return result;

    // 純正の init() が失敗した場合のみ、同じ確保関数とコンストラクタで再生成する。
    obj = reinterpret_cast<Alloc>(targets.aacSinkAlloc)(targets.aacSinkSize);
    if (!obj)
      return nullptr;
    reinterpret_cast<SinkCtor>(targets.aacSinkCtor)(obj, priority);
    ++sinkAacCtorHits;
    return obj;
  } catch (...) {
    if (obj)
      ::operator delete(obj);
    return nullptr;
  }
}

void updateHal(void *info) noexcept {
  try {
    auto original = originalUpdate.load();
    if (!original)
      return;
    original(info);
    if (!enabled() || !unlockAptxHd || !offloadAptxHd || !targets.getInterface || !targets.halInfo)
      return;
    const auto iface =
        reinterpret_cast<Address>(reinterpret_cast<GetInterface>(targets.getInterface)(3));
    if (!iface || !image.canRead(iface, 0x40 + sizeof(Address)))
      return;
    Address callback;
    std::memcpy(&callback, reinterpret_cast<const void *>(iface + 0x40), sizeof(callback));
    if (!image.isCode(callback))
      return;
    reinterpret_cast<Update>(callback)(reinterpret_cast<void *>(targets.halInfo));
    ++halHits;
  } catch (...) {
    // 追加経路の失敗は純正の処理結果に影響させない。
  }
}

struct Transaction {
  void *installed[5]{};
  size_t count{};

  template <class F, class G> bool add(Address address, F replacement, std::atomic<G> &original) {
    if (!address)
      return true;
    void *backup = nullptr;
    auto entry = reinterpret_cast<void *>(address);
    if (installHook.load()(entry, reinterpret_cast<void *>(replacement), &backup) != 0)
      return false;
    installed[count++] = entry;
    if (!backup || backup == entry)
      return false;
    original.store(reinterpret_cast<G>(backup));
    return true;
  }

  void rollback() noexcept {
    // 解除に失敗した場合も有効化せず、残った入口は純正へ委譲する。
    while (count) {
      auto entry = installed[--count];
      try {
        removeHook.load()(entry);
      } catch (...) {
      }
    }
  }
};

void installTargets() noexcept {
  Transaction tx{};
  try {
    if (tx.add(targets.supported, supported, originalSupport) &&
        tx.add(targets.create, createCodec, originalCreate) &&
        tx.add(targets.update, updateHal, originalUpdate) &&
        tx.add(targets.sinkSupported, sinkCodecSupported, originalSinkSupported) &&
        tx.add(targets.getDecoder, getDecoderInterface, originalGetDecoder)) {
      ready = true;
      state = targets.create && targets.update && targets.sinkSupported && targets.getDecoder
                  ? "installed" : "partial";
      return;
    }
  } catch (...) {
  }
  tx.rollback();
  state = "hook_failed";
}

void attempt() noexcept {
  if (!masterEnabled || !installHook.load() || examined)
    return;
  const auto candidate = findImage();
  if (!candidate.found) {
    state = "waiting_library";
    return;
  }
  image = candidate;
  targets = resolve(image);
  examined = true;
  if (!targets.supported) {
    state = "signature_not_found";
    return;
  }
  installTargets();
}

// ローダーの通知中に別スレッドの探索を待たない。競合した通知は探索終了後に拾う。
void requestInstall() noexcept {
  pending = true;
  do {
    if (busy.exchange(true))
      return;
    pending = false;
    attempt();
    busy = false;
  } while (pending);
}

void libraryLoaded(const char *name, void *) noexcept {
  if (name && isBluetooth(name))
    requestInstall();
}
}

extern "C" [[gnu::visibility("default"), gnu::used]]
LibraryLoaded native_init(const NativeApi *api) {
  if (!api || (api->version != 1 && api->version != 2) || !api->hook || !api->unhook)
    return nullptr;
  removeHook = api->unhook;
  installHook = api->hook;
  requestInstall();
  return libraryLoaded;
}

extern "C" JNIEXPORT void JNICALL
Java_net_ryuya_1dev_galaxycodectools_nativebridge_NativeBindings_configure(
    JNIEnv *, jclass, jboolean master, jboolean hd, jboolean lhdc, jboolean opus, jboolean offload,
    jint priority) {
  if (!master)
    masterEnabled = false;
  unlockAptxHd = hd;
  unlockLhdcv5 = lhdc;
  opusPriority = std::clamp<int32_t>(priority, 1, 999999);
  unlockOpus = opus;
  offloadAptxHd = offload;
  masterEnabled = master;
  if (master && !examined)
    requestInstall();
}

extern "C" JNIEXPORT void JNICALL
Java_net_ryuya_1dev_galaxycodectools_nativebridge_NativeBindings_configureSink(
    JNIEnv *, jclass, jboolean enableSinkOpus, jboolean enableSinkAac) {
  unlockSinkOpus = enableSinkOpus;
  unlockSinkAac = enableSinkAac;
}

extern "C" JNIEXPORT jstring JNICALL
Java_net_ryuya_1dev_galaxycodectools_nativebridge_NativeBindings_nativeStatus(JNIEnv *env, jclass) {
  char buffer[1536];
  // 探索完了が公開されるまでは書き込み中の構造体に触れない。
  const bool scanned = examined.load();
  const Targets scan = scanned ? targets : Targets{};
  const auto rva = [scanned](Address target) -> unsigned long long {
    return scanned ? image.rva(target) : 0;
  };
  const bool active = ready.load();
  std::snprintf(
      buffer, sizeof(buffer),
      "state=%s;build_id=%s;is_supported=%d;create_codec=%d;update_hal=%d;"
      "sink_sbc_idx=%d;sink_aac_idx=%d;sink_opus_idx=%d;scan_mask=0x%x;conflicts=0x%x;gates=0x%x;"
      "rva_sup=0x%llx;rva_create=0x%llx;rva_hal=0x%llx;rva_sink_sup=0x%llx;"
      "rva_sink_dec=0x%llx;rva_aac_ctor=0x%llx;"
      "aptx_hd_hits=%llu;lhdcv5_hits=%llu;opus_hits=%llu;priority_hits=%llu;hal_hits=%llu;"
      "sink_opus_hits=%llu;sink_supported=%d;sink_codec_hits=%llu"
      ";sink_aac_hits=%llu;sink_decoder=%d;sink_aac_decoder_hits=%llu"
      ";sink_aac_ctor=%d;sink_aac_ctor_hits=%llu",
      masterEnabled ? state.load() : "disabled", scanned ? image.buildId : "",
      active && originalSupport.load(), active && originalCreate.load(),
      active && originalUpdate.load(), scan.sinkSbcIndex, scan.sinkAacIndex, scan.sinkOpusIndex,
      scan.foundMask, scan.conflictMask, scan.gateMask, rva(scan.supported), rva(scan.create),
      rva(scan.update), rva(scan.sinkSupported), rva(scan.getDecoder), rva(scan.aacSinkCtor),
      static_cast<unsigned long long>(hdHits.load()),
      static_cast<unsigned long long>(lhdcHits.load()),
      static_cast<unsigned long long>(opusHits.load()),
      static_cast<unsigned long long>(priorityHits.load()),
      static_cast<unsigned long long>(halHits.load()),
      static_cast<unsigned long long>(sinkOpusHits.load()), active && originalSinkSupported.load(),
      static_cast<unsigned long long>(sinkCodecHits.load()),
      static_cast<unsigned long long>(sinkAacHits.load()), active && originalGetDecoder.load(),
      static_cast<unsigned long long>(sinkAacDecoderHits.load()), active && hasAacSinkCtor(),
      static_cast<unsigned long long>(sinkAacCtorHits.load()));
  return env->NewStringUTF(buffer);
}
