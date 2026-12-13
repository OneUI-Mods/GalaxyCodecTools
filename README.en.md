# Galaxy Codec Tools

[日本語](README.md) · English

A Vector (libxposed API 102) + native hook module for Snapdragon-powered Samsung Galaxy devices that unlocks blocked Bluetooth A2DP source codecs, expands Snapdragon ADSP hardware offload, extends Developer Options, and enables Bluetooth A2DP Sink (Receiver) mode with AAC and Opus decoding.

## Features

- **Unlock A2DP Source Codecs**
  - **aptX HD** (software encoder + ADSP hardware offload)
  - **LHDC v5** (unlocks the built-in stack encoder)
  - **Opus (A2DP)** (unlocks the built-in `libopus` encoder and removes the forced `-1` priority override)
  - Together with **SBC / AAC / aptX / LDAC / SSC**, all **8 built-in codecs** become available.
  - *Note:* **aptX Adaptive / aptX Lossless** are excluded because the stock BT firmware (`a2dp_offload_v2_support = 0`) and A2DP stack do not include them.
- **Snapdragon ADSP Hardware Offload Extensions**
  - Enables ADSP hardware offload paths for **aptX HD**, **AAC**, and **LDAC** (verified live with `session_type=2` on Snapdragon SM8850).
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
- **Codec Compatibility Catalog & Live Diagnostics**
  - Inspect per-codec Source, Sink, and offload capabilities alongside real-time native/Java hook diagnostics.
- **Dynamic Resolution & Safety Guards**
  - **Snapdragon-Only Guard**: Automatically skips hooking on non-Snapdragon devices.
  - **Dynamic Binary Scanner & DexKit**: Resolves `libbluetooth_jni.so` targets dynamically without hardcoded offsets or Build IDs, and uses DexKit (with versioned persistent cache and non-blocking background resolution) as fallback for Java targets.
  - **CrashGuard**: Automatically disarms hooks on consecutive startup crashes and can be reset from the app UI.

## Requirements

- **Device**: Snapdragon-powered Samsung Galaxy (`arm64-v8a` only; verified on Galaxy S26 Ultra / SM8850)
- **OS**: Android 17 (API 37) or later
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
