# Galaxy Codec Tools

[日本語](README.md) · English

**Latest release `v0.3.21`**

Galaxy Codec Tools is a Vector (libxposed API 102) module for Snapdragon-powered Samsung Galaxy devices. It uses native and Java hooks in the stock Bluetooth stack (`libbluetooth_jni.so` / `Bluetooth.apk`) to unlock A2DP Source codecs and expand ADSP hardware offload. It also extends the codec list in Developer options and lets your Galaxy act as a Bluetooth audio receiver (A2DP Sink).

## Features

- **Unlock A2DP Source Codecs**
  - **aptX HD** (software encoder + ADSP hardware offload)
  - **LHDC v5** (unlocks the built-in stack encoder)
  - **Opus (A2DP)** (unlocks the built-in `libopus` encoder and removes the forced `-1` priority override)
  - Together with **SBC / AAC / aptX / LDAC / SSC**, all **8 built-in codecs** become available.
  - **aptX Adaptive (R1.0 / R2.1 / R2.2 · 44.1 / 48 / 96 kHz)** is an ADSP-only Source option that requires the Companion module. It defaults to off. You can opt in separately to experimental QHS support for aptX Lossless.
- **Snapdragon ADSP Hardware Offload Extensions**
  - You can enable ADSP hardware offload for **aptX HD / AAC / LDAC**. Over-the-air testing on SM8850 confirmed `session_type=2` for aptX HD / aptX / AAC / SBC and **LDAC (44.1 / 48 / 88.2 / 96 kHz · 16 / 24 / 32 bit)**.
  - **LDAC offload is off by default.** On the SM-S948Q, the stock HAL only allows `qualityIndex=HIGH` in `IsOffloadLdacConfigurationValid`. Other modes can cause session startup to fail, leaving playback silent. The Companion LDAC patch lets the HAL accept all four modes (HIGH / MID / LOW / ABR). Even before installation or reboot, supported Bluetooth builds automatically retry once on HAL rejection (`rc=-71`), setting the quality tag to HIGH while keeping the requested bitrate. This fallback disables adaptive bitrate control for that session. Turn off LDAC offload if audio skips or stays silent.
  - The module corrects Samsung BigData IDs when Opus / LHDC v5 is misclassified as `CODEC_SBC`. This prevents AudioFlinger from opening a mismatched offload session that can cause silence.
- **Codec Priority Presets & Custom Ordering**
  - Keep the stock order (unlock only), prefer aptX Adaptive / LDAC / LHDC v5 / aptX HD over SSC, select **Prefer low latency**, or choose **Custom** to set individual codec priorities. The low latency preset ranks aptX Adaptive > LHDC v5 > aptX > SBC > SSC > Opus > aptX HD > AAC > LDAC independently of the low latency mode switch.
- **Developer Options Codec Dialog (`com.android.settings`)**
  - **Bluetooth Audio Codec** in Developer options lists the codecs available on your phone. Codecs the connected device cannot use are labeled `(Unsupported)`, grayed out, and unavailable for selection.
- **Bluetooth receiver (A2DP Sink) mode alongside A2DP Source, without restarting Bluetooth**
  - Uses Samsung's built-in `InstantProfile` mechanism so Galaxy can act as an A2DP Sink **without disabling normal A2DP Source earphone playback**.
  - Receives **SBC** with the stock decoder, **AAC** with an RFC 3016 LATM parser and an injected Android NDK `AMediaCodec` decoder, and **Opus** by unlocking the built-in decoder. AAC supports high-quality playback from iPhone, Mac, and Android senders.
  - Keeps Samsung’s Sink service running when the sender disconnects or switches codecs (e.g. `AAC ↔ SBC`).
  - **AVDTP has 26 SEP slots.** Enabling all 8 Source codecs uses 24 slots, leaving room to advertise **SBC + one other Sink codec (AAC by default)**. To advertise both AAC and Opus on the Sink side, disable one unlocked Source codec.
- **Codec Compatibility Catalog, Live Diagnostics & Log Export**
  - The **Codecs** tab lists Source, Sink, and offload support and limitations for each codec. **Diagnostics** shows live native and Java hook status, dynamically resolved Sink indices, RVAs, scan, conflict and gate masks, hit counts, and active profiles.
  - The **persistent diagnostic log** stores up to 400 lines of events in chronological order and replaces MAC addresses with `<MAC>`. To troubleshoot across devices such as the S24 / S25 / S26, save (SAF), share (`FileProvider`), or copy the log with device, OS and One UI details, settings, snapshots, and native scan results. You can also clear the log.
- **Dynamic Resolution & Safety Guards**
  - The **Snapdragon-only guard** automatically skips hooks on devices without a Qualcomm Snapdragon chip.
  - **Dynamic binary scanning and DexKit** locate hook targets. The native scanner matches ARM64 instruction patterns in `libbluetooth_jni.so` without relying on fixed offsets or Build IDs. If standard Java names fail, DexKit uses a versioned persistent cache and background scanning to keep the main thread responsive.
  - **CrashGuard** automatically pauses the affected hooks after repeated startup crashes. Tap **Reset crash protection** in the app to retry the hooks the next time the process starts. To prevent false positives in `com.android.settings`, a completed scan counts as successful even if it finds no hook target.
- **Appearance and app info**
  - The app uses **Material 3** throughout. In **Settings → Appearance and app info**, turn on **Material You (Dynamic Color)** to match the theme to your wallpaper on supported devices. The default blue theme applies when the switch is off or the device lacks support.
  - Open **Open-source licenses** to see all library licenses in one full-screen view. Search by name, license, or ID, then open and copy the full text. For the app itself, see the [MIT License](LICENSE).

## Requirements

- **Device** — Snapdragon-powered Samsung Galaxy (`arm64-v8a` only). Supports multiple generations on One UI 6.1–9, including the S24 / S25 Ultra / S26 Ultra. Verified on Galaxy S26 Ultra (SM8850).
- **OS** — Android 14 or later (`minSdk 34` / `targetSdk 37`, Android 14–17+)
- **Framework** — Vector with support for libxposed API 102 and native module hooks

## Setup

1. Install the signed release APK from [OneUI Mods Manager](https://github.com/OneUI-Mods/OneUIModsManager) or [Releases](https://github.com/OneUI-Mods/GalaxyCodecTools/releases).
2. Enable **Galaxy Codec Tools** in Vector and select the following scopes.
   - **Bluetooth** (`com.android.bluetooth`) — required
   - **Settings** (`com.android.settings`) — optional, for the Developer Options codec dialog
3. Turn Bluetooth off and back on or reboot the device. Open **Diagnostics** in the app and verify that both native and Java hooks are active.

### Managing the Companion HAL for aptX Adaptive (R2.1 / R2.2)

Find aptX Adaptive (R2.1 / R2.2) in the app’s **Settings** tab. For the first installation, tap **Install bundled module** and grant the app root access through KernelSU, APatch, or Magisk.

At launch, the app tries to update the active Companion module if it is older than the version bundled in the APK. Tap **Check for Companion updates** to compare versions manually. If the active version is older, the update starts immediately. Otherwise, the app reports the current status.

The action button changes with the state of the Companion module.

| Status | Button | Action |
| --- | --- | --- |
| HAL inactive | Install bundled module | Installs the version bundled in the APK. |
| Active HAL is older or its version is unknown | Update bundled module | Updates to the bundled version. Use this button to retry a failed automatic update. |
| Bundled version or newer already active, or full reboot pending | Reinstall bundled module | Select **Reinstall** in the confirmation dialog to install the bundled version again. |

**A full reboot is required.** In `v0.3.4`, a persistent banner at the top of **Settings** replaces the automatic update pop-up and shows installation and update progress. Once the module is ready, the banner shows **Reboot now** and stays visible until the device completes a full reboot. A soft reboot cannot apply the HAL.

1. If no mount metamodule is detected, the same banner shows a warning. Install and enable Hybrid Mount or a similar metamodule before rebooting.
2. Save your work, tap **Reboot now** in the banner, and confirm with **Reboot**.

### Enabling and checking aptX Adaptive (R2.1 / R2.2)

1. After the full reboot, check for **Companion HAL: Active** and enable **aptX Adaptive (R2.1 / R2.2)**. Turn Bluetooth off and back on, then connect compatible headphones.
2. Check the Adaptive hook status in **Diagnostics**. During playback, look for increases in the HAL configuration and offload start counters.
3. If you hear no audio, turn the switch off and restart Bluetooth. To restore the stock HAL as well, disable or remove the Companion module and perform a full reboot.

By default, Adaptive tries **48 kHz → 96 kHz → 44.1 kHz** and selects the first supported rate. A sample rate selected in Developer options takes priority if the headphones support it.

The ADSP receives **24-bit PCM** at every sample rate. It identifies 16-bit audio by checking that the lowest eight bits are zero.

#### aptX Lossless (QHS / BT NVM, experimental)

Under **Unlock codecs**, install or update to Companion **v0.3.20** and turn on **aptX Lossless** (off by default). This release fixes Bluetooth NVM filename detection in the Android shell. Confirm, then use the banner to perform a full reboot. To restore the stock NVM, switch it off and reboot again. Your choice persists across Companion updates.

After QHS (Qualcomm High Speed Link) verification, automatic selection prefers **44.1 kHz** for receivers advertising R2.2 Lossless and 44.1 kHz. Manual rate choices, active low latency and compatibility mode retain their usual behavior. See [aptX Adaptive / Lossless (QHS) Specifications & Constraints](docs/APTX_ADAPTIVE_LOSSLESS_SPECS.en.md) for full details on per-rate behavior, the 2.4 GHz Wi-Fi coexistence cap, and real-device ADSP measurements.

During aptX Adaptive playback, open **Diagnostics** and tap **Capture live ADSP data (3 s)**. You can compare the QHS overlay status with the ADSP reading and check Bluetooth quality (`br_level`), encoder level and bitrate. Lossless indicates the encoder state at the time of capture. Actual transmission depends on the receiver and link conditions.

Capture requires root and `diag_mdlog`. It runs only on demand and deletes temporary files when finished. Diagnostic reports include the latest result and up to eight log excerpts.

Physical partitions remain unchanged, including with temporary root (temproot). KernelSU, APatch or Magisk overlays a copy of the device-reported unsigned Bluetooth NVM with just two bytes changed, the first byte of tags 161 and 162. Signed firmware and ADSP binaries remain untouched and are never bundled.

1. The aptX Adaptive / LDAC audio HAL runs independently of QHS failures.
2. Exact TLV length checks reject trailing signatures or extra bytes. Unknown structures and tag values are rejected. The stock hash and vendor build track OTA changes. A build change while the original is hidden invalidates the overlay.
3. An incomplete boot turns QHS off automatically on the next boot.
4. After startup, Companion checks the filename and mount in the init namespace, attempting a bind mount only if needed. Repeated Bluetooth HAL restarts or an immediate exit turn QHS off and remove the overlay.

- **Other aptX Adaptive limitations**
  - HQ is the default and adaptive bitrate (ABR) is supported. **Low latency mode (experimental)** enables the Bluetooth `LOW_LATENCY` path and prefers LL (10–50 ms sink buffer) at 48 kHz. **Try aptX Adaptive ULL (ultra low latency, experimental)** prefers ULL (10–40 ms) when low latency mode is on. Both switches default to off. Playback at 44.1 or 96 kHz and compatibility mode use HQ. Mode rejections trigger an immediate fallback from ULL to LL, then HQ. Startup failures lower the mode on the next retry or reconfiguration.
  - Low latency mode also requests a 10 ms encoder interval instead of 20 ms on supported LHDC v5 devices. Standard A2DP offload tries a maximum latency of 60 ms when the original value is zero and retries once with zero if rejected. Actual playback latency varies by device. Turn this off if dropouts or noise increase.
  - TWS+ (legacy Qualcomm TrueWireless Stereo Plus with separate left and right links) and mono-only devices are unsupported. Only single-link Joint Stereo, TWS Stereo, Stereo and Dual Mono are supported.
  - Software encoding, aptX Adaptive reception as an A2DP Sink and aptX Voice (super-wideband calls over HFP) are unsupported.

The Companion module patches a copy of the local HAL. R2.1 remains available if enabling R2.2 fails. If the boot script cannot locate the required check after an OTA update, it removes the overlay. aptX Adaptive stays disabled if any required Bluetooth stack hook is unavailable.

## Build

The APK build generates and bundles the Companion ZIP using Android NDK 29. To produce a standalone ZIP in `artifacts/`, run `bash companion/build_companion.sh`.

The release APK uses R8 code shrinking and resource shrinking to reduce its size. It includes only the `arm64-v8a` ABI and English and Japanese locales. Native libraries support 16 KiB page alignment.

For signed builds, set `GALAXY_CODEC_SIGNING_PROPERTIES` to the path of a signing properties file outside the repository.

```bash
./gradlew -Pkotlin.incremental=false :app:testDebugUnitTest :app:lintRelease :app:assembleRelease
```

Native C++ unit tests (`AptxAdaptiveCodecTest`, `ElfScannerTest`, `SinkCodecTest`, `AacLatmParserTest`, `AacSinkDecoderTest`) live under `app/src/test/cpp`.

## License and related links

- [MIT License](LICENSE)
- [OneUI Mods](https://github.com/OneUI-Mods)
- [OneUI Mods Manager](https://github.com/OneUI-Mods/OneUIModsManager)
- [Issues](https://github.com/OneUI-Mods/GalaxyCodecTools/issues)
