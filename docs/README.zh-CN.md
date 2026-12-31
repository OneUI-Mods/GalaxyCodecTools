# Galaxy Codec Tools

[日本語](../README.md) | [English](../README.en.md) | [한국어](README.ko.md) | **简体中文** | [繁體中文](README.zh-TW.md) | [Русский](README.ru.md) | [Português (BR)](README.pt-BR.md) | [Bahasa Indonesia](README.id.md) | [Türkçe](README.tr.md) | [Español](README.es.md)

**最新版本 `v0.3.42`**

面向搭载骁龙（Snapdragon）处理器的三星 Galaxy 设备的 Vector（Xposed）模块，用于解锁和扩展原厂受限的蓝牙音频编解码器，并支持蓝牙音频接收模式。  
可使用 **aptX HD、aptX Adaptive、aptX Lossless、LHDC v5、Opus、SBC XQ**，或将 Galaxy 变成**蓝牙音频接收器（A2DP Sink）**。

---

## 功能特性

- **解锁受限蓝牙编解码器**：启用 **aptX HD**、**LHDC v5** 和 **Opus (A2DP)**，并与原厂 **SBC / AAC / aptX / LDAC / SSC** 一同使用。
- **“音频控制”标签页（应用内实时切换）**：无需来回进出开发者选项，即可在应用内实时查看并切换当前连接的 A2DP 编解码器、采样率、位深度、声道模式、LDAC 音质、LHDC v5 比特率、SBC XQ、低延迟模式（LL / ULL），以及 LE Audio 的按设备开关、播放配置文件 / 输出配置与游戏模式（与系统设置双向同步）。
- **LHDC v5 增强（Android 17 / One UI 9 运行时补丁与比特率选择）**：
  - 针对 Android 17 / One UI 9 环境下三星内置 LHDC v5 编码器出现的无法播放和崩溃问题，基于 ARM64 指令模式校验自动应用安全的运行时补丁（溢出检查、SEH 编解码器配置与双音频队列处理）。
  - 可直接在**音频控制**标签页中选择 **LHDC v5 比特率**：**自动（Auto）/ 500 kbps / 900 kbps / 1000 kbps**（实际比特率可能受接收端设备限制）。
- **SBC XQ 扩展（Dual Channel，最高达 EDR 3M 上限）**：
  - 为支持 Dual Channel 的设备大幅突破标准 SBC（最高 328 kbps）的限制，扩展至 **44.1 kHz 最高 618 kbps（bitpool 53）** 和 **48 kHz 最高 648 kbps（bitpool 51）**。
  - 可在 **关闭**、**自动（推荐 — 在 EDR 3M 上限内选择最高支持的 bitpool）**、**EDR 3M · 最高音质（618 / 648 kbps）**、**EDR 3M · 稳定优先（552 / 600 kbps，bitpool 47）**、**EDR 2M · 稳定优先（453 / 492 kbps，bitpool 38）** 之间切换。
  - **动态卸载门控实现标准 SBC ⇔ SBC XQ 实时切换**：由于三星 ADSP 在 SBC 上仅支持 Joint Stereo 和 Mono，借助动态卸载门控机制，**无需开关或重启蓝牙**即可将 SBC 在 AOSP 软件编码器与三星卸载之间即时切换，模式更改与开关切换（标准 SBC ⇔ SBC XQ）均当场实时生效，且其他编解码器的 ADSP 硬件卸载配置保持不变（仅在不支持动态切换的环境下通过同步横幅提示）。Companion 的 Bluetooth Audio HAL 补丁同时支持解除 **Dual Channel（声道模式）与采样率（44.1 / 48 kHz）** 限制。若对端设备不支持、bitpool 不足或拒绝配置，将自动回退到标准 SBC。
- **aptX Adaptive 与 aptX Lossless（实验性）**：安装内置的 Companion 模块后，可通过 Snapdragon ADSP 启用 **aptX Adaptive（44.1 / 48 / 96 kHz）** 和 **aptX Lossless（QHS，44.1 kHz）**。
- **QHS / aptX Adaptive 稳定性与连接恢复**：
  - 改进了三星 A2DP 配置响应跟踪与重试机制，实现 aptX Adaptive 的 AVDTP 协商失败自动恢复以及 QHS 启用状态的精准同步。
  - **多点连接、重启后首次连接及 SBC XQ 切换时的扬声器回退恢复**：自动检测因 A2DP 输出注册失败而回退到手机扬声器的情况（包括重启后首次连接、多点连接、SBC XQ 切换和 VoIP 通话），并自动恢复蓝牙音频输出路由。
  - **应用内重启蓝牙进程与同步横幅**：当设置与蓝牙实际运行状态不一致（例如部分 Hook 未激活或不支持动态切换环境下的 SBC 编码器切换待生效）时显示同步横幅，支持在应用内一键重启 `com.android.bluetooth`（需要 Root 权限）。
- **ADSP 硬件卸载扩展与 AVDTP 稳定性增强**：为 **aptX HD**、**AAC** 和 **LDAC** 扩展 ADSP 硬件卸载支持以降低功耗并提升播放稳定性；同时针对 AVDTP `SETCONFIG` 的瞬时竞争拒绝提供通用自动重试，防止 AAC 卸载及实时切换编解码器时发生意外回退。
- **编解码器优先级与低延迟模式**：支持原厂顺序、高音质优先、低延迟优先或自定义顺序，并可开启低延迟模式（LL / ULL，实验性）。
- **采样率（kHz）快速切换**：事件驱动的 `system_server` Hook（零空闲唤醒）可消除 A2DP 配置变更时多余的静音和淡入。在受支持的设备上，Companion 的 Audio Policy Manager（APM）补丁还可进一步缩短音频恢复前的等待时间。
- **LE Audio 增强（实验性）**：解除三星对第三方双模耳机（经典蓝牙 + LE Audio）的 LE Audio 限制，无需重新配对即可一键重新发现并连接。
  - **播放配置文件**：在包括 2-ASE 立体声型号在内的兼容耳机上，可选择高音质优先（如 155 字节帧）或低延迟优先（7.5 ms 帧 + 游戏模式）。切换时会通过短暂的 VCP 静音抑制爆音。
  - **Auracast**：优先选择 48 kHz 高音质广播，并解除 BASS 助手限制，使手机可直接为兼容的第三方耳机选择要接收的广播流。
  - **厂商扩展（实验性 · 需手动开启）**：可启用 **aptX Adaptive LE / aptX Lite** 扩展，需手机和耳机双方均支持对应编解码器。
- **高音质 HFP 通话（32 kHz SWB）**：在兼容耳机上解锁 **HFP LC3-SWB** 与 **aptX Voice**（Qualcomm SWB）。
- **通话与麦克风控制（需手动开启）**：
  - **应用通话（VoIP）期间保持高音质播放**：在 Discord、LINE 通话及游戏语音聊天（包括接入 Telecom 框架及播放启动前的 VoIP 应用）期间减少编解码器降级与扬声器回退。输出通过经典蓝牙（A2DP）或 LE Audio（48 kHz）发送到耳机，输入则使用手机内置麦克风。遇到普通运营商通话（含来电）或有线 / USB 耳机时会自动恢复原厂行为。
  - **禁用蓝牙耳机麦克风**：在录音、语音识别和 VoIP 等场景下屏蔽蓝牙麦克风输入，优先使用手机内置麦克风。不影响有线 / USB 麦克风及普通蜂窝电话。
- **蓝牙音频接收器（A2DP Sink）模式**：在不禁用正常耳机发射功能的前提下，将 iPhone、Mac 或其他 Android 设备的高音质 **AAC / SBC / Opus** 音频串流到 Galaxy 上播放。
- **完整 10 国语言本地化**：完整支持英语、日语、韩语、简体中文、繁体中文、俄语、葡萄牙语（巴西）、印度尼西亚语、土耳其语和西班牙语共 10 种语言，支持 Android 13+ 按应用设置语言（`locales_config.xml`）。开发者选项“蓝牙音频编解码器”列表的设置 Hook 中不支持项后缀同样支持全部 10 种语言。
- **内置兼容性查询与实时诊断**：在**编解码器**标签页查看各编解码器的支持情况，并在**诊断**标签页查看实时 Hook 状态或执行 3 秒**实时 ADSP 采集**（QHS、蓝牙等级、编码器等级 / Lossless 状态）。

---

## 支持的编解码器

**A2DP**

| 编解码器 | 发送（Source） | 接收（Sink） | ADSP 卸载 | 所需条件 | 备注 |
|---|:---:|:---:|:---:|---|---|
| **aptX Lossless** | ✅ | — | 专用 | Companion + 开启 QHS（通常无需重启，实时生效） | **仅限 44.1 kHz。** 需要 5/6 GHz Wi-Fi（或关闭 Wi-Fi）以及兼容耳机 |
| **aptX Adaptive** | ✅ | — | 专用 | Companion（通常无需重启，实时生效） | 44.1 / 48 / 96 kHz（24-bit）。低延迟（LL/ULL）仅限 48 kHz |
| **aptX HD** | ✅ | — | ✅ | 仅需应用 | 同时支持软件与硬件卸载 |
| **LHDC v5** | ✅ | — | — | 仅需应用 | 解锁内置编码器。支持 Android 17 / One UI 9 运行时补丁与比特率选择（Auto / 500 / 900 / 1000 kbps） |
| **Opus (A2DP)** | ✅ | ✅ | — | 仅需应用 | 发送与接收均支持 |
| **LDAC** | ✅（原厂） | — | ✅（可选） | 仅需应用（\*） | \*全音质模式卸载推荐安装 Companion（默认关闭） |
| **AAC** | ✅（原厂） | ✅ | ✅ | 仅需应用 | 支持接收来自 iPhone / Mac 的高音质音频 |
| **SBC XQ** | ✅（需手动开启） | — | —（AOSP 软件） | 仅需应用（支持实时切换） | Dual Channel 最高 618 / 648 kbps（44.1 / 48 kHz）；可与标准 SBC 切换 |
| **aptX / SBC / SSC** | ✅（原厂） | 仅 SBC ✅ | ✅（原厂） | 仅需应用 | 原厂编解码器继续完整可用 |

- 可通过应用内的**音频控制**标签页或开发者选项的**蓝牙音频编解码器**列表，在播放过程中实时切换编解码器与采样率（44.1 / 48 / 96 kHz）。
- 关于 aptX Adaptive / Lossless 的详细规格、限制与实机 ADSP 实测数据，请参阅 [aptX Adaptive / Lossless (QHS) Specifications & Constraints](APTX_ADAPTIVE_LOSSLESS_SPECS.en.md)。

**LE Audio / HFP**

| 类型 | 编解码器 / 功能 | 采样率 | 处理方式 | 备注 |
|---|---|---|---|---|
| LE Audio | **LC3** | 16 / 24 / 32 / 48 kHz | ADSP | 原厂编解码器，支持高音质与低延迟配置文件 |
| LE Audio | **Opus / Opus Hi-Res** | 48 / 96 kHz | ADSP | 需手动开启。需要手机与耳机双方支持 |
| LE Audio | **Auracast** | 24 / 48 kHz | ADSP | 优先 48 kHz 广播。可为支持 BASS 的第三方耳机选择广播 |
| LE Audio | **aptX Adaptive LE / aptX Lite** | 48 / 96 kHz | HAL / ADSP | 实验性 · 需手动开启。需要设备 Bluetooth HAL 与耳机支持 |
| HFP | **HFP LC3-SWB** | 32 kHz | ADSP / 控制器 | 即使未配置或被禁用，也可在兼容耳机上启用 LC3-SWB |
| HFP | **aptX Voice** | 32 kHz | ADSP | Qualcomm SWB。启动语音识别时保持启用 |

---

## 环境要求

| 项目 | 要求 |
|---|---|
| **支持设备** | **搭载骁龙（Snapdragon）处理器的三星 Galaxy**（`arm64-v8a`），包括 Galaxy S23 / S24 / S25 / S26 系列等。<br>**已在 Galaxy S26 Ultra 上实机验证。** 具体可用功能因机型与系统版本而异。<br>※ **不支持 Exynos / 联发科（MediaTek）机型**（会自动跳过） |
| **系统** | Android 14–17+（One UI 6.1–9+） |
| **必备环境** | **Vector**（支持原生模块 Hook 的 libxposed API 102） |
| **可选环境** | **Root（KernelSU / APatch / Magisk）** 用于安装 Companion（含 APM 补丁、aptX Adaptive / Lossless、BT Audio HAL 补丁）、应用内重启蓝牙进程以及实时 ADSP 采集。部分环境还需要挂载元模块（如 Hybrid Mount）。 |

---

## 快速开始

1. 从 [OneUI Mods Manager](https://github.com/OneUI-Mods/OneUIModsManager) 或 [Releases](https://github.com/OneUI-Mods/GalaxyCodecTools/releases) 安装签名版 APK。
2. 在 **Vector** 中启用 **Galaxy Codec Tools** 并勾选作用域：
   - **蓝牙**（`com.android.bluetooth`）— **必选**
   - **设置**（`com.android.settings`）— 推荐（用于扩展开发者选项中的编解码器列表）
   - **系统框架**（`system`）— 启用 `system_server` Hook，用于采样率快速切换、扬声器回退恢复以及通话与麦克风控制（VoIP 高音质播放 / 禁用蓝牙麦克风）。启用后请重启设备。
3. 关闭并重新开启蓝牙（或在应用内点击**重启蓝牙进程** / 重启设备），随后打开应用的**诊断**标签页确认 Hook 已生效。

---

## 使用 Companion 模块（可选）

1. 在应用的**设置**标签页中进入 **aptX Adaptive (R2.1 / R2.2)**，点击**安装**内置 Companion 模块并授予 Root 权限。
   - 借助 `mount --bind` 以及 Audio HAL / `audioserver` / 蓝牙进程的自动重启，**通常无需重启设备（0 次完整重启或软重启）即可当场实时生效**（仅在无法实时应用的环境下才会提示重启；在基于元模块的 KernelSU / APatch 环境中，仅在需要跨重启持久生效时才需配合 Hybrid Mount 等挂载元模块）。
   - 快速切换的 APM 补丁也会自动应用于受支持的设备。可在诊断报告 `[Snapshot]` 下的 `apm_fast_switch` 中查看应用状态。
2. 如需使用 aptX Adaptive，请打开 **aptX Adaptive (R2.1 / R2.2)**（如提示则重新开关一次蓝牙）并连接兼容耳机。
3. 如需体验 **aptX Lossless（QHS，实验性）**，请在同一页面打开 **aptX Lossless** 并确认立即启用。
   - QHS 的 BT NVM 覆盖层同样**通常无需重启设备即可当场实时生效**（仅在无法实时应用的环境下提示重启）。
   - **绝不会修改任何物理系统分区或签名固件。** 所有变更仅通过内存覆盖层运行且无需重启，即使在 temproot 环境下也安全顺畅（关闭开关或在未持久化时重启即可恢复原厂状态）。
   - 播放音乐时，打开**诊断**标签页并点击**实时 ADSP 采集（3 秒）**，即可现场查看 QHS 运行状态、蓝牙等级及 Lossless 编码器状态。

---

## 注意事项

- **使用 aptX Lossless / 96 kHz 高比特率建议连接 5 GHz / 6 GHz Wi-Fi（或关闭 Wi-Fi）**：连接 2.4 GHz Wi-Fi 时会触发蓝牙共存限制并压低链路等级，导致无法进入 Lossless 且限制 96 kHz 比特率。
- **低延迟模式（LL / ULL）仅支持 48 kHz**：44.1 kHz（Lossless）和 96 kHz 下会自动切换为高音质（HQ）模式。如出现明显断流，请关闭低延迟模式。
- **切换 SBC XQ**：在支持动态卸载门控的环境下，开启或关闭 SBC XQ（标准 SBC ⇔ SBC XQ）以及切换各模式均无需重启蓝牙即可即时生效（仅在不支持的环境下，才会通过同步横幅提示重启蓝牙进程）。
- **接收端（A2DP Sink）同时启用数量限制**：当发送端（Source）全部 8 个编解码器都启用时，接收端（Sink）仅能同时广播 **SBC + 另外 1 个编解码器（默认为 AAC）**。若希望同时接收 AAC 和 Opus，请关闭 1 个已解锁的发送端编解码器。
- **故障排查**：如遇无声或异常情况，请关闭对应开关并重启蓝牙进程，或在**诊断**标签页重置崩溃保护。由于未修改任何物理分区，移除模块并重启即可随时恢复原厂状态。

---

<details>
<summary><strong>技术细节、安全防护与构建说明（开发者向）</strong></summary>

### 原理与安全机制
- **动态二进制扫描与 DexKit**：通过 ARM64 指令模式匹配与 DexKit（带版本化持久缓存）动态定位 `libbluetooth_jni.so` 中的 Hook 目标，不依赖硬编码偏移量或 Build ID。
- **LHDC v5 运行时补丁**：对 `libbluetooth_jni.so` 中的 LHDC v5 编码器及相关路径进行指令模式校验，一旦发现不匹配或冲突即跳过应用，以安全方式修复 Android 17 / One UI 9 播放故障。
- **骁龙专用保护**：在非 Qualcomm 设备上自动跳过 Hook。
- **CrashGuard**：在启动后连续发生异常崩溃时自动暂停受影响的 Hook，防止崩溃循环。
- **QHS 四层回退机制**：包含严格的 TLV 长度校验（拒绝签名文件、尾随字节或未知标签）、OTA 构建/哈希追踪、启动未完成自动禁用以及蓝牙 HAL 崩溃检测与自动回滚。
- **事件驱动 SystemAudioSync**：`system_server` Hook 采用事件驱动设计，空闲时零唤醒。
- **Companion 模块管理**：应用启动时自动检测已激活 Companion 模块的版本差异，并通过设置页横幅统一管理安装与更新。
- **诊断日志导出**：保存最多 400 条按时间排序的事件日志，并对 MAC 地址进行脱敏处理（`<MAC>`），支持保存、分享与复制。
- **不支持的项目**：旧版 TWS+（双链路）、纯单声道设备、aptX Adaptive 软件编码、aptX Adaptive 作为 A2DP Sink 接收端，以及 LC3Q（仅含 ADSP 解码器，无发射端编码器）。

### 构建与测试
构建 APK 时会通过 Android NDK 自动编译并内置 Companion ZIP。运行 `bash companion/build_companion.sh` 可在 `artifacts/` 下生成独立 ZIP。  
签名发布构建请通过环境变量 `GALAXY_CODEC_SIGNING_PROPERTIES` 指定仓库外部的签名属性文件。

```bash
./gradlew -Pkotlin.incremental=false :app:testDebugUnitTest :app:lintRelease :app:assembleRelease
```

原生 C++ 单元测试（`AptxAdaptiveCodecTest`、`AptxLlCodecTest`、`SbcXqCodecTest`、`Lhdcv5RuntimePatchTest`、`AvdtTransientRetryTest`、`ElfScannerTest`、`SinkCodecTest`、`AacLatmParserTest`、`AacSinkDecoderTest`）位于 `app/src/test/cpp`。

</details>

---

## 致谢与参考

- **BT NVM 替换与 QHS 支持**：感谢 **EmilyTsum** 与 **lukemarshburn** — 参考以下仓库中的 BT NVM 替换方案使 QHS 支持成为可能：
  - [EmilyTsum/Shizuka](https://github.com/EmilyTsum/Shizuka)
  - [EmilyTsum/shizuka-galaxy](https://github.com/EmilyTsum/shizuka-galaxy)
  - [lukemarshburn/Shizuka](https://github.com/lukemarshburn/Shizuka)
- **Android 17 / One UI 9 三星 LHDC v5 修复**：感谢 **`@Fexture69`** 公开三星 LHDC v5 编码器的修复设计方案。

---

## 许可证与链接

- [MIT License](../LICENSE)
- [aptX Adaptive / Lossless (QHS) Specifications & Constraints](APTX_ADAPTIVE_LOSSLESS_SPECS.en.md)
- [OneUI Mods](https://github.com/OneUI-Mods)
- [OneUI Mods Manager](https://github.com/OneUI-Mods/OneUIModsManager)
- [Issues](https://github.com/OneUI-Mods/GalaxyCodecTools/issues)

## 支持开发

如果这个项目对你有帮助，欢迎通过 [GitHub Sponsors](https://github.com/sponsors/ryuya0124) 支持我的开发工作。

[![支持开发](https://img.shields.io/badge/Sponsor-EA4AAA?style=for-the-badge&logo=githubsponsors&logoColor=white)](https://github.com/sponsors/ryuya0124)
