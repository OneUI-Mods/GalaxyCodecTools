# Galaxy Codec Tools

[日本語](README.md) · English

A Vector (libxposed API 102) + native hook module for Snapdragon-powered Samsung Galaxy devices that unlocks blocked Bluetooth A2DP source codecs, expands Snapdragon ADSP hardware offload, extends Developer Options, and enables Bluetooth A2DP Sink (Receiver) mode with AAC and Opus decoding.

## Features

- **Unlock A2DP Source Codecs**
  - **aptX HD** (software encoder + ADSP hardware offload)
  - **LHDC v5** (unlocks the built-in stack encoder)
  - **Opus (A2DP)** (unlocks the built-in `libopus` encoder and removes the forced `-1` priority override)
  - Together with **SBC / AAC / aptX / LDAC / SSC**, all **8 built-in codecs** become available.
  - **aptX Adaptive / Lossless (R2.2)** adds an ADSP-only Source option with the HAL companion. It defaults to off. Lossless shares the Adaptive priority setting.
- **Snapdragon ADSP Hardware Offload Extensions**
  - Enables ADSP hardware offload paths for **aptX HD**, **AAC**, and **LDAC** (`aptX HD`, `aptX`, `AAC`, and `SBC` offload verified live over RF with `session_type=2` on SM8850; `LDAC` offload defaults to OFF because QTI Audio HAL's `IsOffloadLdacConfigurationValid` rejects it on affected builds, resulting in silence).
  - Normalizes Samsung BigData codec IDs for Opus / LHDC v5 so AudioFlinger never opens a mismatched offload session.
- **Codec Priority Presets & Custom Ordering**
  - Choose between `Stock Order`, `Universal HQ`, or per-codec `Custom` priorities.
- **Developer Options Codec Dialog (`com.android.settings`)**
  - Lists device-supported codecs in Developer Options → *Bluetooth Audio Codec*, with unsupported codecs for the connected device safely grayed out and non-selectable.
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
   - **Settings** (`com.android.settings`) — optional, for the Developer Options codec dialog
3. Toggle Bluetooth OFF and ON once, then check the **Diagnostics** tab inside the app to confirm hooks are active.

### Using aptX Adaptive / Lossless

1. In **Settings**, tap **Install bundled module** under aptX Adaptive / Lossless. Grant the app root access in KernelSU, APatch, or Magisk. If you see a mount metamodule warning, install and enable Hybrid Mount or a similar metamodule before rebooting.
2. Tap **Reboot now** and confirm with **Reboot**. The HAL requires a full reboot. Check for **Companion HAL: Active**, then enable **aptX Adaptive / Lossless (R2.2)**. Restart Bluetooth and connect compatible headphones.
3. Check the Adaptive hook status in Diagnostics. During playback, look for increases in the HAL configuration and offload start counters. If audio is silent, turn the switch off and restart Bluetooth. To restore the stock HAL, disable or remove the companion and reboot.

When the active Companion is older than the bundled version, the app tries to update it at launch. If the update fails, tap **Update bundled module** to retry. If you choose **Later**, **Reboot now** stays in Settings until the next full reboot.

On first connection, Adaptive prefers **48 kHz**, then **96 kHz**, then **44.1 kHz**, even with Lossless headphones. A sample rate selected in Developer options takes priority if the headphones support it.

**aptX Lossless (R2.2) is experimental.** When the Companion HAL shows **R2.1 / R2.2**, connect Lossless headphones and select **44.1 kHz** in Developer options. Lossless transmission (up to 1.2 Mbps) depends on QHS support on both devices and radio conditions. If you hear no audio, switch back to 48 kHz.

The ADSP always receives **24-bit PCM**. It identifies 16-bit audio by checking that the lowest eight bits are zero. The Lossless counter records successful HAL configurations at 44.1 kHz. It cannot confirm the actual bitrate or lossless playback.

The companion patches a copy of the local HAL. R2.1 remains available if enabling R2.2 fails. If an OTA introduces an unsupported HAL, the boot script removes the overlay. Adaptive stays disabled if the Bluetooth stack hooks cannot all be installed.

## Build

The APK build generates and bundles the Companion ZIP using Android NDK 29. To produce a standalone ZIP in `artifacts/`, run `bash companion/build_companion.sh`.

Point `GALAXY_CODEC_SIGNING_PROPERTIES` to an external signing properties file for signed release builds:

```bash
./gradlew -Pkotlin.incremental=false :app:testDebugUnitTest :app:lintRelease :app:assembleRelease
```

Native C++ unit tests (`AptxAdaptiveCodecTest`, `ElfScannerTest`, `SinkCodecTest`, `AacLatmParserTest`, `AacSinkDecoderTest`) live under `app/src/test/cpp`.

## License

[MIT License](LICENSE)
