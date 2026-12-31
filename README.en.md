# Galaxy Codec Tools

[日本語](README.md) | **English** | [한국어](docs/README.ko.md) | [简体中文](docs/README.zh-CN.md) | [繁體中文](docs/README.zh-TW.md) | [Русский](docs/README.ru.md) | [Português (BR)](docs/README.pt-BR.md) | [Bahasa Indonesia](docs/README.id.md) | [Türkçe](docs/README.tr.md) | [Español](docs/README.es.md)

**Latest release `v0.3.42`**

A Vector (Xposed) module for Snapdragon-powered Samsung Galaxy devices that unlocks and expands restricted Bluetooth audio codecs and adds receiver mode.  
Use **aptX HD, aptX Adaptive, aptX Lossless, LHDC v5, Opus, and SBC XQ**, or turn your Galaxy into a **Bluetooth audio receiver (A2DP Sink)**.

---

## What It Does

- **Unlock restricted Bluetooth codecs**: Enables **aptX HD**, **LHDC v5**, and **Opus (A2DP)** alongside stock **SBC / AAC / aptX / LDAC / SSC**.
- **In-app live switching ("Audio controls" tab)**: View and switch the active A2DP codec, sample rate, bit depth, channel mode, LDAC audio quality, LHDC v5 bitrate, SBC XQ, and Low-Latency mode (LL / ULL) — plus per-device LE Audio on/off, playback profile / output configuration, and game mode — live in real time without jumping back and forth to Developer Options (synced two-way with OS settings).
- **LHDC v5 enhancements (Android 17 / One UI 9 runtime patch & bitrate selector)**:
  - Automatically applies safe, ARM64 instruction-pattern-verified runtime patches (overflow checks, SEH codec setup, and dual-audio queue handling) to fix playback failures and crashes in Samsung's built-in LHDC v5 encoder on Android 17 / One UI 9.
  - Choose the **LHDC v5 bitrate** directly in the **Audio controls** tab: **Auto / 500 kbps / 900 kbps / 1000 kbps** (the receiver may cap the actual bitrate).
- **SBC XQ expansion (Dual Channel up to the EDR 3M ceiling)**:
  - Expands standard SBC (up to 328 kbps) on Dual Channel-capable devices to up to **618 kbps at 44.1 kHz (bitpool 53)** and **648 kbps at 48 kHz (bitpool 51)**.
  - Select from **Off**, **Automatic (recommended — highest supported bitpool within EDR 3M)**, **EDR 3M · Highest quality (618 / 648 kbps)**, **EDR 3M · Stable (552 / 600 kbps, bitpool 47)**, or **EDR 2M · Stable (453 / 492 kbps, bitpool 38)**.
  - **Live standard SBC ⇔ SBC XQ switching via dynamic offload gating**: Because Samsung's ADSP supports only Joint Stereo and Mono for SBC, dynamic offload gating switches only SBC between the AOSP software encoder and Samsung offload **live on the fly without toggling or restarting Bluetooth** — both mode changes and turning SBC XQ on/off apply immediately while keeping ADSP offload intact for all other codecs (if live gating is unavailable on a setup, a sync banner guides you). The Companion Bluetooth Audio HAL patch also unlocks **Dual Channel (channel mode) and sample rate (44.1 / 48 kHz)** restrictions. Unsupported devices, insufficient bitpools, or rejected configurations automatically fall back to standard SBC.
- **aptX Adaptive & aptX Lossless (experimental)**: Install the bundled Companion module to enable Snapdragon ADSP **aptX Adaptive (44.1 / 48 / 96 kHz)** and **aptX Lossless (QHS, 44.1 kHz)**.
- **QHS / aptX Adaptive stability & connection recovery**:
  - Improved Samsung A2DP configuration response tracking and retry logic enable automatic AVDTP negotiation recovery for aptX Adaptive and accurate QHS status synchronization.
  - **Speaker fallback recovery for multipoint, first-boot connections, and SBC XQ switching**: Detects A2DP output registration failures that fall back to the phone speaker (including on first boot after reboot, multipoint connections, SBC XQ switches, and VoIP calls) and automatically restores Bluetooth audio routing.
  - **In-app Bluetooth process restart & sync banner**: Displays a sync banner whenever settings and live Bluetooth state diverge (such as inactive hooks or pending SBC encoder switches on setups without live gating) and lets you restart `com.android.bluetooth` in one tap (requires root).
- **ADSP hardware offload & AVDTP stability**: Expands ADSP hardware offload for **aptX HD**, **AAC**, and **LDAC** for lower power draw and stable playback, with generic automatic retry on transient AVDTP `SETCONFIG` contention rejects to prevent unintended codec fallbacks during AAC offload and live codec switches.
- **Codec priority & low-latency mode**: Choose from stock order, high-quality priority, low-latency priority, or custom order, plus optional Low-Latency (LL / ULL) mode.
- **Fast sample rate switching (kHz)**: Event-driven `system_server` hooks (zero idle wakeups) prevent unnecessary muting and fade-ins during A2DP configuration changes. On supported devices, the Companion Audio Policy Manager (APM) patch further reduces the delay before audio resumes.
- **LE Audio enhancements (experimental)**: Lift Samsung's LE Audio restrictions on third-party dual-mode earbuds (Bluetooth Classic + LE Audio). Rediscover and connect to them in one tap without re-pairing.
  - **Playback profiles**: On compatible earbuds, including 2-ASE stereo models, prioritize audio quality (e.g., 155-byte frames) or low latency (7.5 ms frames and game mode). A brief VCP mute reduces pops when switching modes.
  - **Auracast**: Prioritize high-quality 48 kHz broadcasts and unlock the BASS assistant to select broadcasts from your phone for compatible third-party earbuds.
  - **Vendor extensions (experimental, opt-in)**: Enable extensions for **aptX Adaptive LE / aptX Lite**. Both your phone and earbuds must support the codec.
- **High-quality HFP calls (32 kHz SWB)**: Unlock **HFP LC3-SWB** and **aptX Voice** (Qualcomm SWB) on compatible headsets.
- **Call & microphone controls (opt-in)**:
  - **Keep high-quality playback during app calls (VoIP)**: Reduce codec downgrades and speaker fallbacks during Discord or LINE calls and in-game voice chat (including Telecom-integrated and pre-playback VoIP apps). Listen through your earbuds over Bluetooth Classic (A2DP) or LE Audio (48 kHz) and use the phone's built-in mic. Audio routing automatically returns to stock for cellular calls (including incoming calls) and wired or USB headsets.
  - **Disable the Bluetooth headset mic**: Block Bluetooth mic input for recording, voice recognition, and VoIP, giving priority to the phone's built-in mic. This leaves wired and USB microphones and regular cellular calls unaffected.
- **Bluetooth receiver (A2DP Sink) mode**: Stream high-quality **AAC / SBC / Opus** audio from an iPhone, Mac, or another Android device to your Galaxy without disabling normal earphone playback.
- **Full 10-language localization**: Available in English, Japanese, Korean, Simplified Chinese, Traditional Chinese, Russian, Portuguese (Brazil), Indonesian, Turkish, and Spanish, with Android 13+ per-app language settings (`locales_config.xml`) support. The Settings app hook for the Developer Options Bluetooth Audio Codec list also localizes unsupported-codec suffixes across all 10 languages.
- **Built-in compatibility & live diagnostics**: Check supported codecs in the **Codecs** tab and inspect live hook status or run a 3-second **Live ADSP capture** (QHS, Bluetooth level, encoder level / Lossless status) in **Diagnostics**.

---

## Supported Codecs

**A2DP**

| Codec | Send (Source) | Receive (Sink) | ADSP Offload | Requirements | Notes |
|---|:---:|:---:|:---:|---|---|
| **aptX Lossless** | ✅ | — | Dedicated | Companion + QHS ON (usually live-applied, no reboot) | **44.1 kHz only.** Requires 5/6 GHz Wi-Fi (or Wi-Fi OFF) and a compatible headset |
| **aptX Adaptive** | ✅ | — | Dedicated | Companion (usually live-applied, no reboot) | 44.1 / 48 / 96 kHz (24-bit). Low-latency (LL/ULL) is 48 kHz only |
| **aptX HD** | ✅ | — | ✅ | App only | Supports both SW and HW offload |
| **LHDC v5** | ✅ | — | — | App only | Unlocks the built-in encoder. Includes Android 17 / One UI 9 runtime patch & bitrate selector (Auto / 500 / 900 / 1000 kbps) |
| **Opus (A2DP)** | ✅ | ✅ | — | App only | Supported for both sending and receiving |
| **LDAC** | ✅ (stock) | — | ✅ (optional) | App only (\*) | \*Companion recommended for all quality modes (offload off by default) |
| **AAC** | ✅ (stock) | ✅ | ✅ | App only | High-quality receiver support for iPhone / Mac |
| **SBC XQ** | ✅ (opt-in) | — | — (AOSP SW) | App only (live switching) | Dual Channel up to 618 / 648 kbps (44.1 / 48 kHz); switchable with stock SBC |
| **aptX / SBC / SSC** | ✅ (stock) | SBC only ✅ | ✅ (stock) | App only | Stock codecs remain fully available |

- Unlocked codecs and sample rates (44.1 / 48 / 96 kHz) can be switched live during playback from the in-app **Audio controls** tab or Developer Options (**Bluetooth Audio Codec**).
- For detailed aptX Adaptive / Lossless behavior, constraints, and real-device ADSP measurements, see [aptX Adaptive / Lossless (QHS) Specifications & Constraints](docs/APTX_ADAPTIVE_LOSSLESS_SPECS.en.md).

**LE Audio / HFP**

| Type | Codec / Feature | Sample Rate | Processing | Notes |
|---|---|---|---|---|
| LE Audio | **LC3** | 16 / 24 / 32 / 48 kHz | ADSP | Stock codec with High quality and Low latency profiles |
| LE Audio | **Opus / Opus Hi-Res** | 48 / 96 kHz | ADSP | Opt-in. Requires support on both the phone and earbuds |
| LE Audio | **Auracast** | 24 / 48 kHz | ADSP | Prefers 48 kHz broadcasts. Select broadcasts for third-party earbuds with BASS support |
| LE Audio | **aptX Adaptive LE / aptX Lite** | 48 / 96 kHz | HAL / ADSP | Experimental, opt-in. Requires support from the phone's Bluetooth HAL and earbuds |
| HFP | **HFP LC3-SWB** | 32 kHz | ADSP / Controller | Enables LC3-SWB on compatible headsets even when unset or disabled |
| HFP | **aptX Voice** | 32 kHz | ADSP | Qualcomm SWB. Stays enabled when voice recognition starts |

---

## Requirements

| Item | Requirement |
|---|---|
| **Device** | **Snapdragon-powered Samsung Galaxy** (`arm64-v8a`), including the Galaxy S23 / S24 / S25 / S26 series.<br>**Tested on the Galaxy S26 Ultra.** Feature availability varies by model and OS version.<br>※ **Exynos / MediaTek models are unsupported** (automatically skipped) |
| **OS** | Android 14–17+ (One UI 6.1–9+) |
| **Required** | **Vector** (libxposed API 102 with native module hook support) |
| **Optional** | **Root (KernelSU / APatch / Magisk)** is required to install Companion (including APM patch, aptX Adaptive / Lossless, and BT Audio HAL patch), restart the Bluetooth process from inside the app, or run Live ADSP capture. Some setups also require a mount metamodule such as Hybrid Mount. |

---

## Quick Start

1. Install the signed APK from [OneUI Mods Manager](https://github.com/OneUI-Mods/OneUIModsManager) or [Releases](https://github.com/OneUI-Mods/GalaxyCodecTools/releases).
2. Enable **Galaxy Codec Tools** in **Vector** and select scopes:
   - **Bluetooth** (`com.android.bluetooth`) — **Required**
   - **Settings** (`com.android.settings`) — Recommended (for the Developer Options codec list)
   - **System Framework** (`system`) — Enables `system_server` hooks for fast sample rate switching, speaker fallback recovery, and call & microphone controls (VoIP high-quality playback / Bluetooth mic disable). Reboot after enabling it.
3. Toggle Bluetooth off and back on (or use **Restart Bluetooth process** in the app / reboot), then open **Diagnostics** in the app to confirm the hooks are active.

---

## Using Companion (Optional)

1. In the app's **Settings** tab under **aptX Adaptive (R2.1 / R2.2)**, tap **Install** for the bundled Companion module and grant root permission.
   - Via `mount --bind` and automatic restarts of the Audio HAL, `audioserver`, and Bluetooth processes, **Companion usually applies live on the spot with zero device reboots** (no full or soft reboot needed; the app prompts for a full reboot only on setups where live application is unavailable. On metamodule-based KernelSU / APatch setups, a mount metamodule such as Hybrid Mount is needed to persist across reboots).
   - The APM patch for fast switching also applies on supported devices. Check `apm_fast_switch` under `[Snapshot]` in the diagnostic report to see its status.
2. To use aptX Adaptive, turn on **aptX Adaptive (R2.1 / R2.2)** (toggle Bluetooth off/on if prompted) and connect compatible headphones.
3. To try **aptX Lossless (QHS, experimental)**, turn on **aptX Lossless** on the same screen and confirm activation.
   - QHS BT NVM overlay activation also **usually applies live on the spot with zero device reboots** (prompting for a reboot only on setups where live application is unavailable).
   - **No physical system partitions or signed firmware are ever modified.** Everything runs via an in-memory overlay with no reboot required, making it smooth and safe even on temproot setups (turning it off or rebooting without persistence restores stock settings).
   - During playback, open **Diagnostics** and tap **Capture live ADSP data (3 s)** to check live QHS status, Bluetooth level, and Lossless encoder state.

---

## Good to Know

- **Use 5 GHz / 6 GHz Wi-Fi (or Wi-Fi OFF) for aptX Lossless / 96 kHz high bitrates**: Staying on 2.4 GHz Wi-Fi activates Bluetooth coexistence and caps the link level, preventing Lossless and limiting 96 kHz bitrate.
- **Low-Latency mode (LL / ULL) works at 48 kHz only**: 44.1 kHz (Lossless) and 96 kHz automatically use HQ mode. Turn it off if dropouts increase.
- **Switching SBC XQ**: On setups supporting dynamic offload gating, turning SBC XQ on/off (standard SBC ⇔ SBC XQ) and changing modes take effect immediately without restarting Bluetooth (only unsupported setups prompt you via the sync banner to restart the Bluetooth process).
- **Receiver (A2DP Sink) slot limit**: With all 8 Source codecs enabled, the Sink side can advertise **SBC + one other codec (AAC by default)**. Disable one unlocked Source codec if you want both AAC and Opus enabled for receiving.
- **Troubleshooting**: If audio stops or behaves unexpectedly, turn off the toggle and restart the Bluetooth process, or reset crash protection in **Diagnostics**. Removing the module and rebooting always restores stock behavior.

---

<details>
<summary><strong>Technical Details, Safety Guards & Build Instructions (Developers)</strong></summary>

### Architecture & Safety
- **Dynamic Binary Scanning & DexKit**: Locates hook targets in `libbluetooth_jni.so` via ARM64 instruction pattern matching and DexKit (with versioned persistent cache) without relying on hardcoded offsets or Build IDs.
- **LHDC v5 Runtime Patch**: Pattern-matches the LHDC v5 encoder and related paths in `libbluetooth_jni.so`, skipping application on any mismatch or conflict to safely resolve Android 17 / One UI 9 playback issues.
- **Snapdragon-Only Guard**: Automatically skips hooking on non-Qualcomm devices.
- **CrashGuard**: Pauses affected hooks after repeated startup crashes to prevent crash loops.
- **4-Layer QHS Fallback**: Strict TLV length validation (rejects signed files, trailing bytes, or unknown tags), OTA build/hash tracking, incomplete-boot auto-disable, and Bluetooth HAL crash detection with automatic rollback.
- **Event-Driven SystemAudioSync**: `system_server` hooks are event-driven with zero idle wakeups.
- **Companion Management**: Detects outdated active Companion modules on launch and manages installation/updates via the Settings banner.
- **Diagnostic Log Export**: Stores up to 400 chronological events with MAC addresses redacted (`<MAC>`) for save/share/copy.
- **Unsupported**: Legacy TWS+ (dual-link), mono-only devices, software aptX Adaptive encoding, aptX Adaptive as an A2DP Sink, and LC3Q (ADSP decoder only, no encoder for transmission).

### Build & Tests
The APK build generates and bundles the Companion ZIP with Android NDK. Run `bash companion/build_companion.sh` for a standalone ZIP under `artifacts/`.  
Set `GALAXY_CODEC_SIGNING_PROPERTIES` to an external signing properties file for signed release builds.

```bash
./gradlew -Pkotlin.incremental=false :app:testDebugUnitTest :app:lintRelease :app:assembleRelease
```

Native C++ unit tests (`AptxAdaptiveCodecTest`, `AptxLlCodecTest`, `SbcXqCodecTest`, `Lhdcv5RuntimePatchTest`, `AvdtTransientRetryTest`, `ElfScannerTest`, `SinkCodecTest`, `AacLatmParserTest`, `AacSinkDecoderTest`) live in `app/src/test/cpp`.

</details>

---

## Acknowledgements & Credits

- **BT NVM replacement & QHS support**: Thanks to **EmilyTsum** and **lukemarshburn** — referencing the following repositories for how to replace BT NVM made QHS support possible:
  - [EmilyTsum/Shizuka](https://github.com/EmilyTsum/Shizuka)
  - [EmilyTsum/shizuka-galaxy](https://github.com/EmilyTsum/shizuka-galaxy)
  - [lukemarshburn/Shizuka](https://github.com/lukemarshburn/Shizuka)
- **Samsung LHDC v5 fix for Android 17 / One UI 9**: Thanks to **`@Fexture69`** for publishing the fix design for Samsung's LHDC v5 encoder.

---

## License & Links

- [MIT License](LICENSE)
- [aptX Adaptive / Lossless (QHS) Specifications & Constraints](docs/APTX_ADAPTIVE_LOSSLESS_SPECS.en.md)
- [OneUI Mods](https://github.com/OneUI-Mods)
- [OneUI Mods Manager](https://github.com/OneUI-Mods/OneUIModsManager)
- [Issues](https://github.com/OneUI-Mods/GalaxyCodecTools/issues)

## Support development

If this project helps you, consider supporting my work on [GitHub Sponsors](https://github.com/sponsors/ryuya0124).

[![Support development](https://img.shields.io/badge/Sponsor-EA4AAA?style=for-the-badge&logo=githubsponsors&logoColor=white)](https://github.com/sponsors/ryuya0124)
