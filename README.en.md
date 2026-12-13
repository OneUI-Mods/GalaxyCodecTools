# Galaxy Codec Tools

[日本語](README.md) · English

A Vector (libxposed API 102) + native hook module for Snapdragon-powered Samsung Galaxy devices that unlocks blocked Bluetooth A2DP source codecs, expands Snapdragon ADSP hardware offload, extends Developer Options, and enables Bluetooth A2DP Sink (Receiver) mode with AAC and Opus decoding.

## Features

- **Unlock A2DP Source Codecs**
  - **aptX HD** (software encoder + ADSP hardware offload)
  - **LHDC v5** (unlocks the built-in stack encoder)
  - **Opus (A2DP)** (unlocks the built-in `libopus` encoder and removes the forced `-1` priority override)
  - Together with **SBC / AAC / aptX / LDAC / SSC**, all **8 built-in codecs** become available.
  - *Note:* **aptX Adaptive / aptX Lossless** remain outside the scope of a standalone Vector module. Live binary inspection on Galaxy S26 Ultra (WCN7881) confirmed that while Hexagon ADSP (`aptx_adaptive_enc_module.so.1`), PAL (`CODEC_TYPE_APTX_AD`), and `btaudio_offload_if.so` are present in `/vendor`, four independent blockers prevent pure Xposed/Vector activation: (1) no ARM64 software encoder exists (`libaptXAdaptiveEnc*.so` are `EM_QDSP6` Hexagon DSP ELFs), (2) `libbluetooth_jni.so` does not include `a2dp_vendor_aptx_adaptive`, (3) vendor `audiohalservice.qti` (`libbluetooth_audio_session_aidl.so`, outside Zygote) hard-rejects `CodecType::APTX_ADAPTIVE` and returns `STATUS_UNKNOWN_TRANSACTION (-74)` for `getProviderInfo`, and (4) BT controller firmware reports `a2dp_source_offload_capability_mask = 31 (0x1f)` and `a2dp_offload_v2_support = 0`.
- **Snapdragon ADSP Hardware Offload Extensions**
  - Enables ADSP hardware offload paths for **aptX HD**, **AAC**, and **LDAC** (`aptX HD`, `aptX`, `AAC`, and `SBC` offload verified live over RF with `session_type=2` on SM8850; `LDAC` offload defaults to OFF because QTI Audio HAL's `IsOffloadLdacConfigurationValid` rejects it on affected builds, resulting in silence).
  - Normalizes Samsung BigData codec IDs for Opus / LHDC v5 so AudioFlinger never opens a mismatched offload session.
- **Codec Priority Presets & Custom Ordering**
  - Choose between `Stock Order`, `Universal HQ`, or per-codec `Custom` priorities.
- **Full 8-Codec Developer Options Dialog (`com.android.settings`)**
  - Lists all 8 device-supported codecs in Developer Options → *Bluetooth Audio Codec*, with unsupported codecs for the connected device safely grayed out and non-selectable.
- **Bluetooth Receiver (A2DP Sink) Mode (Coexists with A2DP Source, No BT Reboot Required)**
  - Uses Samsung's built-in `InstantProfile` mechanism so Galaxy can act as an A2DP Sink **without disabling normal A2DP Source earphone playback**.
  - Supports **SBC** (built-in), **AAC** (via custom RFC 3016 LATM bitstream parser + Android NDK `AMediaCodec` decoder injection — ideal for iPhone, Mac, and Android senders), and **Opus** (unlocks the built-in decoder).
  - Suppresses Samsung's automatic Sink shutdown on disconnect or peer codec reconfiguration (`AAC ↔ SBC`).
  - *AVDTP Slot Note:* Enabling all 8 Source codecs uses 24 of the 26 AVDTP SEP slots, leaving room for **SBC + 1 additional Sink codec (default: AAC)**. Disable one unlocked Source codec if you want to advertise both AAC and Opus Sink simultaneously.
- **Codec Compatibility Catalog, Live Diagnostics & Log Export**
  - Inspect per-codec Source, Sink, and offload capabilities alongside real-time native/Java hook diagnostics, dynamically resolved Sink indices, RVAs, and scan/conflict/gate masks.
  - **Persistent Diagnostic Log & Export**: Records up to 400 privacy-sanitized timeline events (MAC addresses masked as `<MAC>`) alongside device, One UI, settings, snapshot, and native scanner details, with Save (SAF), Share (`FileProvider`), Copy, and Clear actions for easy cross-device debugging (S24 / S25 / S26).
- **Dynamic Resolution & Safety Guards**
  - **Snapdragon-Only Guard**: Automatically skips hooking on non-Snapdragon devices.
  - **Dynamic Binary Scanner & DexKit**: Resolves `libbluetooth_jni.so` targets dynamically without hardcoded offsets or Build IDs, and uses DexKit (with versioned persistent cache and non-blocking background resolution) as fallback for Java targets.
  - **CrashGuard**: Automatically disarms hooks on consecutive startup crashes and can be reset from the app UI.

## Requirements

- **Device**: Snapdragon-powered Samsung Galaxy (`arm64-v8a` only; multi-generation support for Galaxy S24 / S25 Ultra / S26 Ultra on One UI 6.1–9; verified on Galaxy S26 Ultra / SM8850)
- **OS**: Android 14 (API 34) or later (Android 14–17+)
- **Framework**: Vector supporting libxposed API 102 and native module hooks

## Setup

1. Install the signed release APK from Releases.
2. Enable **Galaxy Codec Tools** in Vector and select the scopes:
   - **Bluetooth** (`com.android.bluetooth`) — required
   - **Settings** (`com.android.settings`) — optional, for the 8-codec Developer Options dialog
3. Toggle Bluetooth OFF and ON once, then check the **Diagnostics** tab inside the app to confirm hooks are active.

## Build

Point `GALAXY_CODEC_SIGNING_PROPERTIES` to an external signing properties file for signed release builds:

```bash
./gradlew -Pkotlin.incremental=false :app:testDebugUnitTest :app:lintRelease :app:assembleRelease
```

Native C++ unit tests (`ElfScannerTest`, `SinkCodecTest`, `AacLatmParserTest`, `AacSinkDecoderTest`) live under `app/src/test/cpp`.

## License

[MIT License](LICENSE)
