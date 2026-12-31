# Galaxy Codec Tools

[日本語](../README.md) | [English](../README.en.md) | [한국어](README.ko.md) | [简体中文](README.zh-CN.md) | **繁體中文** | [Русский](README.ru.md) | [Português (BR)](README.pt-BR.md) | [Bahasa Indonesia](README.id.md) | [Türkçe](README.tr.md) | [Español](README.es.md)

**最新版本 `v0.3.42`**

專為搭載 Snapdragon 處理器的 Samsung Galaxy 裝置打造的 Vector（Xposed）模組，可解鎖並擴充原廠受限的藍牙音訊編解碼器，同時加入藍牙音訊接收模式。  
可使用 **aptX HD、aptX Adaptive、aptX Lossless、LHDC v5、Opus 與 SBC XQ**，或將 Galaxy 變成**藍牙音訊接收器（A2DP Sink）**。

---

## 功能特色

- **解鎖受限的藍牙編解碼器**：啟用 **aptX HD**、**LHDC v5** 與 **Opus (A2DP)**，並與原廠 **SBC / AAC / aptX / LDAC / SSC** 一併使用。
- **「音訊控制」分頁（應用程式內即時切換）**：無需來回切換開發人員選項，即可在應用程式內即時檢視並變更目前連線的 A2DP 編解碼器、取樣率、位元深度、聲道模式、LDAC 音質、LHDC v5 位元率、SBC XQ、低延遲模式（LL / ULL），以及 LE Audio 的個別裝置開關、播放設定檔／輸出設定與遊戲模式（與系統設定雙向同步）。
- **LHDC v5 強化（Android 17 / One UI 9 執行階段修補與位元率選擇）**：
  - 針對 Android 17 / One UI 9 環境中三星內建 LHDC v5 編碼器發生的無法播放與閃退問題，依據 ARM64 指令模式驗證自動套用安全的執行階段修補（溢位檢查、SEH 編解碼器設定與雙音訊佇列處理）。
  - 可直接在**音訊控制**分頁中選擇 **LHDC v5 位元率**：**自動（Auto）/ 500 kbps / 900 kbps / 1000 kbps**（實際位元率可能會受接收端裝置限制）。
- **SBC XQ 擴充（Dual Channel，最高達 EDR 3M 上限）**：
  - 為支援 Dual Channel 的裝置大幅突破標準 SBC（最高 328 kbps）的上限，擴充至 **44.1 kHz 最高 618 kbps（bitpool 53）** 與 **48 kHz 最高 648 kbps（bitpool 51）**。
  - 可選擇 **關閉**、**自動（建議 — 在 EDR 3M 上限內選擇最高支援的 bitpool）**、**EDR 3M · 最高音質（618 / 648 kbps）**、**EDR 3M · 穩定優先（552 / 600 kbps，bitpool 47）** 或 **EDR 2M · 穩定優先（453 / 492 kbps，bitpool 38）**。
  - **動態卸載閘控實現標準 SBC ⇔ SBC XQ 即時切換**：由於三星 ADSP 在 SBC 上僅支援 Joint Stereo 與 Mono，透過動態卸載閘控機制，**無需開關或重新啟動藍牙**即可將 SBC 在 AOSP 軟體編碼器與三星卸載之間即時切換，模式變更與開關切換（標準 SBC ⇔ SBC XQ）皆當場即時生效，且其他編解碼器的 ADSP 硬體卸載設定皆維持不變（僅在不支援動態切換的環境下透過同步橫幅提示）。Companion 的 Bluetooth Audio HAL 修補同時可解除 **Dual Channel（聲道模式）與取樣率（44.1 / 48 kHz）** 的限制。若連線裝置不支援、bitpool 不足或拒絕組態，會自動回退至標準 SBC。
- **aptX Adaptive 與 aptX Lossless（實驗性）**：安裝內建的 Companion 模組後，即可透過 Snapdragon ADSP 啟用 **aptX Adaptive（44.1 / 48 / 96 kHz）** 與 **aptX Lossless（QHS，44.1 kHz）**。
- **QHS / aptX Adaptive 穩定化與連線復原**：
  - 強化三星 A2DP 組態回應追蹤與重試機制，支援 aptX Adaptive 的 AVDTP 協商失敗自動復原，並精準同步 QHS 啟用狀態。
  - **多點連線、重新啟動後首次連線及切換 SBC XQ 時的喇叭回退復原**：自動偵測因 A2DP 輸出註冊失敗而回退至手機喇叭的狀況（包含重新啟動後首次連線、多點連線、切換 SBC XQ 與 VoIP 通話），並自動還原藍牙音訊路由。
  - **應用程式內重新啟動藍牙程序與同步橫幅**：當設定與藍牙即時狀態不一致（例如部分 Hook 尚未啟用或不支援動態切換環境下的 SBC 編碼器切換待生效）時會顯示同步橫幅，並可於應用程式內一鍵重新啟動 `com.android.bluetooth`（需要 root 權限）。
- **ADSP 硬體卸載擴充與 AVDTP 穩定化**：擴充 **aptX HD**、**AAC** 與 **LDAC** 的 ADSP 硬體卸載支援以降低耗電並提升播放穩定度；同時針對 AVDTP `SETCONFIG` 的暫時性競爭拒絕提供通用自動重試，防止 AAC 卸載與即時切換編解碼器時發生非預期回退。
- **編解碼器優先順序與低延遲模式**：可在原廠順序、高音質優先、低延遲優先或自訂順序間切換，並提供選用的低延遲模式（LL / ULL，實驗性）。
- **取樣率（kHz）快速切換**：事件驅動的 `system_server` Hook（閒置零喚醒）可避免 A2DP 組態變更時產生多餘的靜音與淡入。在支援的裝置上，Companion 的 Audio Policy Manager（APM）修補能進一步縮短音訊恢復前的等待時間。
- **LE Audio 強化（實驗性）**：解除三星對第三方雙模耳機（傳統藍牙 + LE Audio）的 LE Audio 限制，無需重新配對即可一鍵重新搜尋並連線。
  - **播放設定檔**：在包含 2-ASE 立體聲機型在內的相容耳機上，可選擇高音質優先（例如 155 位元組訊框）或低延遲優先（7.5 ms 訊框 + 遊戲模式）。切換模式時會透過短暫 VCP 靜音降低爆音。
  - **Auracast**：優先選用 48 kHz 高音質廣播，並解鎖 BASS 助理限制，讓手機能為相容的第三方耳機直接挑選要接收的廣播串流。
  - **廠商擴充（實驗性 · 選用開啟）**：可啟用 **aptX Adaptive LE / aptX Lite** 擴充。需手機與耳機雙方皆支援該編解碼器。
- **高音質 HFP 通話（32 kHz SWB）**：於相容耳機解鎖 **HFP LC3-SWB** 與 **aptX Voice**（Qualcomm SWB）。
- **通話與麥克風控制（選用開啟）**：
  - **應用程式通話（VoIP）期間維持高音質播放**：在 Discord、LINE 通話及遊戲語音聊天（包含整合 Telecom 與尚未開始播放的 VoIP 應用程式）期間減少編解碼器降級與喇叭回退。輸出經由傳統藍牙（A2DP）或 LE Audio（48 kHz）傳送至耳機，輸入則使用手機內建麥克風。遇一般行動網路通話（含來電）或有線 / USB 耳機時，音訊路由會自動恢復原廠行為。
  - **停用藍牙耳機麥克風**：於錄音、語音辨識與 VoIP 期間阻擋藍牙麥克風輸入，優先使用手機內建麥克風。不會影響有線 / USB 麥克風及一般行動網路通話。
- **藍牙音訊接收器（A2DP Sink）模式**：在不影響正常耳機發射播放的前提下，從 iPhone、Mac 或其他 Android 裝置串流高音質 **AAC / SBC / Opus** 音訊至 Galaxy。
- **完整 10 國語言在地化**：支援英文、日文、韓文、簡體中文、繁體中文、俄文、葡萄牙文（巴西）、印尼文、土耳其文與西班牙文共 10 種語言，並支援 Android 13+ 應用程式個別語言設定（`locales_config.xml`）。開發人員選項「藍牙音訊轉碼器」清單的設定應用程式 Hook 中，不支援項目後綴亦完整支援全部 10 種語言。
- **內建相容性檢查與即時診斷**：在**編解碼器**分頁查看各編解碼器的支援狀態，並於**診斷**分頁檢視即時 Hook 狀態或執行 3 秒**即時 ADSP 擷取**（QHS、藍牙等級、編碼器等級 / Lossless 狀態）。

---

## 支援的編解碼器

**A2DP**

| 編解碼器 | 發送（Source） | 接收（Sink） | ADSP 卸載 | 必要條件 | 備註 |
|---|:---:|:---:|:---:|---|---|
| **aptX Lossless** | ✅ | — | 專用 | Companion + 開啟 QHS（通常無需重新啟動，即時套用） | **僅限 44.1 kHz。** 需搭配 5/6 GHz Wi-Fi（或關閉 Wi-Fi）與相容耳機 |
| **aptX Adaptive** | ✅ | — | 專用 | Companion（通常無需重新啟動，即時套用） | 44.1 / 48 / 96 kHz（24-bit）。低延遲（LL/ULL）僅限 48 kHz |
| **aptX HD** | ✅ | — | ✅ | 僅需應用程式 | 同時支援軟體與硬體卸載 |
| **LHDC v5** | ✅ | — | — | 僅需應用程式 | 解鎖內建編碼器。支援 Android 17 / One UI 9 執行階段修補與位元率選擇（Auto / 500 / 900 / 1000 kbps） |
| **Opus (A2DP)** | ✅ | ✅ | — | 僅需應用程式 | 發送與接收皆支援 |
| **LDAC** | ✅（原廠） | — | ✅（選用） | 僅需應用程式（\*） | \*全音質模式卸載建議安裝 Companion（預設關閉） |
| **AAC** | ✅（原廠） | ✅ | ✅ | 僅需應用程式 | 支援接收來自 iPhone / Mac 的高音質音訊 |
| **SBC XQ** | ✅（選用開啟） | — | —（AOSP 軟體） | 僅需應用程式（支援即時切換） | Dual Channel 最高 618 / 648 kbps（44.1 / 48 kHz）；可與標準 SBC 切換 |
| **aptX / SBC / SSC** | ✅（原廠） | 僅 SBC ✅ | ✅（原廠） | 僅需應用程式 | 原廠編解碼器維持完整可用 |

- 可透過應用程式內的**音訊控制**分頁或開發人員選項（**藍牙音訊轉碼器**），於播放期間即時切換編解碼器與取樣率（44.1 / 48 / 96 kHz）。
- 關於 aptX Adaptive / Lossless 的詳細規格、限制與實機 ADSP 實測資料，請參閱 [aptX Adaptive / Lossless (QHS) Specifications & Constraints](APTX_ADAPTIVE_LOSSLESS_SPECS.en.md)。

**LE Audio / HFP**

| 類型 | 編解碼器 / 功能 | 取樣率 | 處理方式 | 備註 |
|---|---|---|---|---|
| LE Audio | **LC3** | 16 / 24 / 32 / 48 kHz | ADSP | 原廠編解碼器，支援高音質與低延遲設定檔 |
| LE Audio | **Opus / Opus Hi-Res** | 48 / 96 kHz | ADSP | 選用開啟。需手機與耳機雙方皆支援 |
| LE Audio | **Auracast** | 24 / 48 kHz | ADSP | 優先選用 48 kHz 廣播。可為支援 BASS 的第三方耳機挑選廣播 |
| LE Audio | **aptX Adaptive LE / aptX Lite** | 48 / 96 kHz | HAL / ADSP | 實驗性 · 選用開啟。需裝置 Bluetooth HAL 與耳機支援 |
| HFP | **HFP LC3-SWB** | 32 kHz | ADSP / 控制器 | 即使未設定或停用，仍可在相容耳機上啟用 LC3-SWB |
| HFP | **aptX Voice** | 32 kHz | ADSP | Qualcomm SWB。啟動語音辨識時維持啟用 |

---

## 系統需求

| 項目 | 需求條件 |
|---|---|
| **支援裝置** | **搭載 Snapdragon 處理器的 Samsung Galaxy**（`arm64-v8a`），包含 Galaxy S23 / S24 / S25 / S26 系列等。<br>**已於 Galaxy S26 Ultra 實機驗證。** 可用功能會依機型與系統版本有所不同。<br>※ **不支援 Exynos / MediaTek 機型**（會自動略過） |
| **作業系統** | Android 14–17+（One UI 6.1–9+） |
| **必要環境** | **Vector**（支援原生模組 Hook 的 libxposed API 102） |
| **選用環境** | **root（KernelSU / APatch / Magisk）** 用於安裝 Companion（含 APM 修補、aptX Adaptive / Lossless 與 BT Audio HAL 修補）、在應用程式內重新啟動藍牙程序以及執行即時 ADSP 擷取。部分環境亦需要掛載元模組（例如 Hybrid Mount）。 |

---

## 快速開始

1. 從 [OneUI Mods Manager](https://github.com/OneUI-Mods/OneUIModsManager) 或 [Releases](https://github.com/OneUI-Mods/GalaxyCodecTools/releases) 安裝已簽署的 APK。
2. 在 **Vector** 中啟用 **Galaxy Codec Tools** 並勾選作用域：
   - **藍牙**（`com.android.bluetooth`）— **必要**
   - **設定**（`com.android.settings`）— 建議勾選（用於擴充開發人員選項編解碼器清單）
   - **系統架構**（`system`）— 啟用 `system_server` Hook，支援取樣率快速切換、喇叭回退復原及通話與麥克風控制（VoIP 高音質播放 / 停用藍牙麥克風）。啟用後請重新啟動裝置。
3. 將藍牙關閉再重新開啟（或在應用程式內點擊**重新啟動藍牙程序** / 重新啟動裝置），接著開啟應用程式的**診斷**分頁確認 Hook 已生效。

---

## 使用 Companion 模組（選用）

1. 在應用程式的**設定**分頁中，於 **aptX Adaptive (R2.1 / R2.2)** 下方點選**安裝**內建 Companion 模組並授予 root 權限。
   - 透過 `mount --bind` 以及 Audio HAL / `audioserver` / 藍牙處理程序的自動重新啟動，**通常無需重新啟動裝置（0 次完整重開機或軟重開機）即可當場即時套用生效**（僅在無法即時套用的環境下才會提示重新啟動；在採用元模組機制的 KernelSU / APatch 環境中，僅於需要跨重開機持久生效時才需搭配 Hybrid Mount 等掛載元模組）。
   - 快速切換用的 APM 修補亦會於支援的裝置上自動套用。可在診斷報告 `[Snapshot]` 下的 `apm_fast_switch` 確認套用狀態。
2. 若要使用 aptX Adaptive，請開啟 **aptX Adaptive (R2.1 / R2.2)**（若出現提示則重新開關一次藍牙）並連線相容耳機。
3. 若想嘗試 **aptX Lossless（QHS，實驗性）**，請在同一畫面開啟 **aptX Lossless** 並確認立即啟用。
   - QHS 的 BT NVM 覆蓋層同樣**通常無需重新啟動裝置即可當場即時套用生效**（僅在無法即時套用的環境下提示重新啟動）。
   - **絕不修改任何實體系統分割區或已簽署韌體。** 所有運作皆僅透過記憶體覆蓋層且無需重開機，即使在 temproot 環境下也安全順暢（關閉開關或於未持久化時重新啟動即可還原原廠設定）。
   - 音樂播放期間，開啟**診斷**分頁並點選**擷取即時 ADSP 資料（3 秒）**，即可即時確認 QHS 狀態、藍牙等級與 Lossless 編碼器狀態。

---

## 注意事項

- **使用 aptX Lossless / 96 kHz 高位元率建議連線 5 GHz / 6 GHz Wi-Fi（或關閉 Wi-Fi）**：連線至 2.4 GHz Wi-Fi 會啟用藍牙共存機制並壓低連線等級上限，導致無法達到 Lossless 並限制 96 kHz 位元率。
- **低延遲模式（LL / ULL）僅支援 48 kHz**：在 44.1 kHz（Lossless）與 96 kHz 下會自動改用高音質（HQ）模式。若斷音變多，請關閉此模式。
- **切換 SBC XQ**：在支援動態卸載閘控的環境下，開啟或關閉 SBC XQ（標準 SBC ⇔ SBC XQ）以及切換各模式皆無需重新啟動藍牙即可立即生效（僅在不支援的環境下，才會透過同步橫幅提示重新啟動藍牙程序）。
- **接收端（A2DP Sink）同時啟用上限**：當發送端（Source）全部 8 個編解碼器皆啟用時，接收端（Sink）只能同時廣播 **SBC + 另外 1 個編解碼器（預設為 AAC）**。若希望同時接收 AAC 與 Opus，請停用其中 1 個已解鎖的發送端編解碼器。
- **疑難排解**：若出現無聲或行為異常，請關閉該功能開關並重新啟動藍牙程序，或於**診斷**分頁重設閃退保護。由於完全未動到實體分割區，移除模組並重新啟動隨時都能恢復原廠狀態。

---

<details>
<summary><strong>技術細節、安全防護與建置說明（開發者專用）</strong></summary>

### 架構與安全機制
- **動態二進位掃描與 DexKit**：透過 ARM64 指令模式比對與 DexKit（具版本化持久快取）動態解析 `libbluetooth_jni.so` 中的 Hook 目標，不依賴寫死的偏移量或 Build ID。
- **LHDC v5 執行階段修補**：對 `libbluetooth_jni.so` 內的 LHDC v5 編碼器及相關路徑進行模式比對，遇任何不符或衝突即略過套用，安全排除 Android 17 / One UI 9 的播放問題。
- **Snapdragon 專用防護**：於非 Qualcomm 裝置上自動略過 Hook。
- **CrashGuard**：若啟動初期反覆發生閃退，會自動暫停受影響的 Hook 以防止閃退迴圈。
- **四層 QHS 回退機制**：具備嚴格 TLV 長度驗證（拒絕已簽署檔案、尾端多餘位元組或未知標籤）、OTA 版本／雜湊追蹤、未完成開機自動停用，以及 Bluetooth HAL 閃退偵測與自動還原。
- **事件驅動 SystemAudioSync**：`system_server` Hook 採事件驅動運作，閒置時零喚醒。
- **Companion 模組管理**：應用程式啟動時自動偵測已啟用的舊版 Companion 模組，並透過設定橫幅管理安裝與更新。
- **診斷日誌匯出**：依時間順序保存最多 400 筆事件日誌，並將 MAC 位址匿名化（`<MAC>`），方便儲存、分享與複製。
- **不支援項目**：舊版 TWS+（雙鏈路）、純單聲道裝置、aptX Adaptive 軟體編碼、aptX Adaptive 作為 A2DP Sink 接收端，以及 LC3Q（僅具 ADSP 解碼器，無發送端編碼器）。

### 建置與測試
建置 APK 時會使用 Android NDK 自動編譯並內建 Companion ZIP。執行 `bash companion/build_companion.sh` 可於 `artifacts/` 產生獨立 ZIP。  
簽署正式版建置請將環境變數 `GALAXY_CODEC_SIGNING_PROPERTIES` 指向儲存庫外部的簽署屬性檔案。

```bash
./gradlew -Pkotlin.incremental=false :app:testDebugUnitTest :app:lintRelease :app:assembleRelease
```

原生 C++ 單元測試（`AptxAdaptiveCodecTest`、`AptxLlCodecTest`、`SbcXqCodecTest`、`Lhdcv5RuntimePatchTest`、`AvdtTransientRetryTest`、`ElfScannerTest`、`SinkCodecTest`、`AacLatmParserTest`、`AacSinkDecoderTest`）位於 `app/src/test/cpp`。

</details>

---

## 致謝與來源

- **BT NVM 替換與 QHS 支援**：感謝 **EmilyTsum** 與 **lukemarshburn** — 參考以下儲存庫的 BT NVM 替換方式使 QHS 支援得以實現：
  - [EmilyTsum/Shizuka](https://github.com/EmilyTsum/Shizuka)
  - [EmilyTsum/shizuka-galaxy](https://github.com/EmilyTsum/shizuka-galaxy)
  - [lukemarshburn/Shizuka](https://github.com/lukemarshburn/Shizuka)
- **Android 17 / One UI 9 三星 LHDC v5 修正**：感謝 **`@Fexture69`** 公開三星 LHDC v5 編碼器的修正設計。

---

## 授權條款與連結

- [MIT License](../LICENSE)
- [aptX Adaptive / Lossless (QHS) Specifications & Constraints](APTX_ADAPTIVE_LOSSLESS_SPECS.en.md)
- [OneUI Mods](https://github.com/OneUI-Mods)
- [OneUI Mods Manager](https://github.com/OneUI-Mods/OneUIModsManager)
- [Issues](https://github.com/OneUI-Mods/GalaxyCodecTools/issues)

## 支持開發

如果這個專案對你有幫助，歡迎透過 [GitHub Sponsors](https://github.com/sponsors/ryuya0124) 支持我的開發工作。

[![支持開發](https://img.shields.io/badge/Sponsor-EA4AAA?style=for-the-badge&logo=githubsponsors&logoColor=white)](https://github.com/sponsors/ryuya0124)
