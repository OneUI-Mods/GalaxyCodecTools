# Galaxy Codec Tools

日本語 · [English](README.en.md)

**最新版 `v0.3.29`**

Snapdragon 搭載の Samsung Galaxy で、純正では制限されている Bluetooth オーディオコーデックを解放・拡張するためのアプリ（Vector モジュール）です。  
**aptX HD / aptX Adaptive / aptX Lossless / LHDC v5 / Opus** の利用や、Galaxy を **Bluetooth スピーカー（受信側）** として使うことができます。

---

## できること

- **制限されている送信コーデックを解放**: `aptX HD` / `LHDC v5` / `Opus` を有効にし、純正の `SBC / AAC / aptX / LDAC / SSC` とあわせて利用可能にします。
- **aptX Adaptive / aptX Lossless（実験的）に対応**: 内蔵モジュール（Companion）を導入すると、Snapdragon ADSP を使った **aptX Adaptive（44.1 / 48 / 96 kHz）** と **aptX Lossless（QHS・44.1 kHz）** に対応します。
- **ADSP ハードウェアオフロード拡張**: `aptX HD` / `AAC` / `LDAC` の ADSP オフロードに対応し、省電力・安定再生をサポートします。
- **コーデック優先度・低遅延モードの調整**: 「高音質優先」「低遅延優先」「カスタム順序」の切り替えや、低遅延モード（LL / ULL・実験的）の設定ができます。
- **サンプルレート（kHz）の高速切替**では、`system_server` のフックが A2DP の設定変更時に余分なミュートやフェードインを抑えます。対応端末では Companion の Audio Policy Manager（APM）パッチがミュート解除までの待ち時間をさらに短縮します。
- **LE Audio の拡張（実験的）**: 他社製デュアルモードイヤホン（Bluetooth Classic ＋ LE Audio）に対する Samsung の LE Audio 制限を解除し、再ペアリングせずにワンタップで再検出・接続できます。
  - **再生プロファイル**: 2-ASE ステレオ機器を含む対応イヤホンで「高音質優先」（155B 構成など）と「低遅延優先」（7.5 ms フレーム＋ゲームモード）を選べます。切替時は VCP で一時ミュートし、ポップノイズを抑えます。
  - **Auracast**: 48 kHz の高音質ブロードキャストを優先します。BASS アシスタントの制限を解除し、他社製の対応イヤホンで受信する配信をスマホから選べるようにします。
  - **ベンダー拡張（実験的・オプトイン）**: `aptX Adaptive LE` / `aptX Lite` の拡張を有効にできます。利用には端末とイヤホンの両方の対応が必要です。
- **HFP 高音質通話（32 kHz SWB）**: 対応イヤホンで `HFP LC3-SWB` と `aptX Voice`（Qualcomm SWB）を解放します。
- **通話・マイク制御（オプトイン）**
  - **アプリ通話（VoIP）の高音質維持**: Discord・LINE の通話やゲームのボイスチャット中も、通話用コーデックへの切替を抑え、イヤホンでの高音質再生を維持します。出力には Bluetooth Classic（A2DP）または LE Audio（48 kHz）、入力にはスマホの内蔵マイクを使います。通常の電話（キャリア通話・着信）や有線・USB ヘッドセットの使用時は自動で純正動作に戻ります。
  - **Bluetooth イヤホンのマイク無効化**: 録音・音声認識・VoIP などでイヤホンのマイク入力を無効にし、スマホの内蔵マイクを優先します。有線・USB マイクや通常の電話には影響しません。
- **Galaxy を Bluetooth オーディオ受信機（A2DP Sink）化**: イヤホン送信機能を残したまま、iPhone・Mac・他 Android 端末から **AAC / SBC / Opus** で音声を受信できます。
- **アプリ内で状態を確認**: 「対応一覧」タブで各コーデックの対応状況を確認でき、「診断」タブではフック状態や **ADSP ライブ計測（QHS・Bluetooth レベル・エンコーダーレベル／Lossless 到達状態）** を確認できます。

---

## 対応コーデック一覧

**A2DP**

| コーデック | 送信（イヤホン等へ） | 受信（他端末から） | ADSP オフロード | 必要なもの | 備考 |
|---|:---:|:---:|:---:|---|---|
| **aptX Lossless** | ✅ | — | 専用 | Companion ＋ QHS オン（要再起動） | **44.1 kHz 専用**。5/6 GHz Wi-Fi（または Wi-Fi オフ）と対応イヤホンが必要 |
| **aptX Adaptive** | ✅ | — | 専用 | Companion（要再起動） | 44.1 / 48 / 96 kHz（24-bit）。低遅延（LL/ULL）は 48 kHz 専用 |
| **aptX HD** | ✅ | — | ✅ | アプリのみ | SW / HW オフロード両対応 |
| **LHDC v5** | ✅ | — | — | アプリのみ | 端末内蔵エンコーダーを解放 |
| **Opus (A2DP)** | ✅ | ✅ | — | アプリのみ | 送受信どちらも対応 |
| **LDAC** | ✅（純正） | — | ✅（任意） | アプリのみ（※） | ※全音質でのオフロードは Companion 導入を推奨（初期設定オフ） |
| **AAC** | ✅（純正） | ✅ | ✅ | アプリのみ | iPhone / Mac からの高音質受信に対応 |
| **aptX / SBC / SSC** | ✅（純正） | SBC のみ ✅ | ✅（純正） | アプリのみ | 純正コーデックもそのまま利用可能 |

- 開発者向けオプションの「Bluetooth オーディオコーデック」一覧にも対応コーデックが表示され、再生中にサンプルレート（44.1 / 48 / 96 kHz）を切り替えられます。
- aptX Adaptive / Lossless の詳しい仕様・制約・実機計測データは [aptX Adaptive / Lossless（QHS）仕様・制約まとめ](docs/APTX_ADAPTIVE_LOSSLESS_SPECS.md) にまとめています。

**LE Audio / HFP**

| 方式 | コーデック・機能 | サンプルレート | 処理 | 備考 |
|---|---|---|---|---|
| LE Audio | **LC3** | 16 / 24 / 32 / 48 kHz | ADSP | 純正。「高音質」「低遅延」を選択可能 |
| LE Audio | **Opus / Opus Hi-Res** | 48 / 96 kHz | ADSP | オプトイン。端末とイヤホンの両方の対応が必要 |
| LE Audio | **Auracast** | 24 / 48 kHz | ADSP | 48 kHz 配信を優先。他社製の BASS 対応イヤホンでも配信を選択可能 |
| LE Audio | **aptX Adaptive LE / aptX Lite** | 48 / 96 kHz | HAL / ADSP | 実験的・オプトイン。端末の Bluetooth HAL とイヤホンの対応が必要 |
| HFP | **HFP LC3-SWB** | 32 kHz | ADSP / コントローラー | 対応機器で LC3-SWB が未設定・無効でも通話に利用可能 |
| HFP | **aptX Voice** | 32 kHz | ADSP | Qualcomm SWB。音声認識の開始時も設定を維持 |

---

## 対応環境

| 項目 | 対応条件 |
|---|---|
| **対象端末** | **Snapdragon 搭載の Samsung Galaxy**（`arm64-v8a`）<br>Galaxy S23 / S24 / S25 / S26 シリーズなど。**Galaxy S26 Ultra で実機検証済み**です。利用できる機能は機種や OS によって異なります。<br>※ **Exynos / MediaTek 搭載機は非対応**（自動スキップされます） |
| **OS** | Android 14〜17+（One UI 6.1〜9+） |
| **必須環境** | **Vector**（libxposed API 102・ネイティブフック対応） |
| **任意環境** | **root（KernelSU / APatch / Magisk）** は Companion（APM パッチ、aptX Adaptive / Lossless など）の導入や ADSP ライブ計測に必要です。環境によってはマウント用メタモジュール（Hybrid Mount 等）も必要です。 |

---

## 使い方（基本セットアップ）

1. [OneUI Mods Manager](https://github.com/OneUI-Mods/OneUIModsManager) または [Releases](https://github.com/OneUI-Mods/GalaxyCodecTools/releases) から APK をインストールします。
2. **Vector** で「Galaxy Codec Tools」を有効にし、適用範囲を選びます。
   - **Bluetooth**（`com.android.bluetooth`）— **必須**
   - **設定**（`com.android.settings`）— 開発者向けオプションの表示拡張を使う場合（推奨）
   - **システムフレームワーク**（`system`）— サンプルレートの高速切替や通話・マイク制御（VoIP の高音質維持／Bluetooth マイク無効化）で `system_server` のフックを使う場合（有効化後に端末を再起動）
3. Bluetooth を一度オフ→オン（または端末を再起動）し、アプリの「診断」タブでフックが有効になっていれば完了です。

---

## Companion を使う場合（任意）

1. アプリの「設定」タブ → **aptX Adaptive（R2.1 / R2.2）** から **「内蔵モジュールを導入」** をタップし、root 権限を許可します。
2. 画面上部のバナーから端末を **通常再起動** します（ソフトリブート不可）。
   - 高速切替の APM パッチは対応端末で適用されます。診断レポートの `[Snapshot]` にある `apm_fast_switch` で適用状態を確認できます。
3. aptX Adaptive を使う場合は、**「aptX Adaptive（R2.1 / R2.2）」** をオンにして Bluetooth を入れ直し、対応イヤホンを接続します。
4. **aptX Lossless（QHS・実験的）** も使いたい場合は、同じ画面で **「aptX Lossless」** をオンにして再度 **通常再起動** してください。
   - **システムパーティションや署名済みファームウェアは一切書き換えません**（メモリ上のオーバーレイのみで動作するため、temproot 環境でも安全です。オフにして再起動すれば純正に戻ります）。
   - 音楽再生中に「診断」タブの **「ADSP ライブ計測（3秒）」** を押すと、QHS の動作状態・Bluetooth レベル・Lossless 到達状態をその場で確認できます。

---

## 知っておくと便利な注意点

- **aptX Lossless / 96 kHz 高ビットレートには 5 GHz / 6 GHz Wi-Fi（または Wi-Fi オフ）を推奨**: 2.4 GHz Wi-Fi に接続中は共存制御により Bluetooth の上限レベルが下がり、Lossless にならず 96 kHz のビットレートも抑えられます。
- **低遅延モード（LL / ULL）は 48 kHz 専用**: 44.1 kHz（Lossless）や 96 kHz では自動で高音質（HQ）モードになります。音切れが増える場合はオフにしてください。
- **受信側（A2DP Sink）の同時有効数**: 送信側で全 8 コーデックを有効にしている場合、受信側で同時に使えるのは **SBC ＋ もう 1 つ（既定は AAC）** です。AAC と Opus を両方受信したい場合は送信側の解放コーデックを 1 つオフにしてください。
- **音が出ない・不調なとき**: 該当スイッチをオフにして Bluetooth を入れ直すか、「診断」タブからクラッシュ保護状態を確認・リセットしてください。物理パーティションは触っていないため、モジュールを外して再起動すればいつでも純正状態に戻ります。

---

<details>
<summary><strong>技術詳細・安全機構・ビルド手順（開発者向け）</strong></summary>

### 仕組みと保護機構
- **動的バイナリスキャン＆DexKit**: `libbluetooth_jni.so` の ARM64 命令パターン探索と DexKit（キャッシュ付き）でフック先を動的に解決し、OS 更新や機種差に対応します。
- **Snapdragon 専用ガード**: Qualcomm / Snapdragon 以外の端末ではフックを自動でスキップします。
- **CrashGuard**: 起動直後の異常終了が続く場合、対象のフックを自動停止してループを防ぎます。
- **QHS 4 層フォールバック**: 未署名 BT NVM の TLV 長完全一致チェック（署名付き／未知構造を拒否）、OTA 変更検出、起動未完了時の自動オフ、Bluetooth HAL 異常時の自動撤去を備えています。
- **Companion モジュール管理**: アプリ起動時に内蔵 Companion とのバージョン差を検出し、更新・再導入を上部の永続バナーから行えます。
- **永続診断ログ**: 最大 400 行のイベントログを MAC アドレス匿名化（`<MAC>`）付きで保存・共有・コピーできます。
- **非対応項目**: TWS+（旧左右独立 2 リンク）、モノラル専用機器、aptX Adaptive の SW エンコード／A2DP Sink 受信、LC3Q（ADSP デコーダーのみで送信エンコード非対応）。

### ビルド・テスト
APK ビルド時に Android NDK 29 で Companion モジュールを生成して内蔵します。単体 ZIP は `bash companion/build_companion.sh` で `artifacts/` に出力できます。  
署名付きビルドには環境変数 `GALAXY_CODEC_SIGNING_PROPERTIES` にリポジトリ外の署名プロパティファイルを指定してください。

```bash
./gradlew -Pkotlin.incremental=false :app:testDebugUnitTest :app:lintRelease :app:assembleRelease
```

C++ 単体テスト（`AptxAdaptiveCodecTest` / `ElfScannerTest` / `SinkCodecTest` / `AacLatmParserTest` / `AacSinkDecoderTest`）は `app/src/test/cpp` にあります。

</details>

---

## 謝辞・出典

以下のリポジトリから BT NVM の置き換え方法を参考にしたことで、QHS に対応できました。**EmilyTsum 氏**・**lukemarshburn 氏**に感謝します。

- [EmilyTsum/Shizuka](https://github.com/EmilyTsum/Shizuka)
- [EmilyTsum/shizuka-galaxy](https://github.com/EmilyTsum/shizuka-galaxy)
- [lukemarshburn/Shizuka](https://github.com/lukemarshburn/Shizuka)

---

## ライセンス・リンク

- [MIT License](LICENSE)
- [aptX Adaptive / Lossless（QHS）仕様・制約まとめ](docs/APTX_ADAPTIVE_LOSSLESS_SPECS.md)
- [OneUI Mods](https://github.com/OneUI-Mods)
- [OneUI Mods Manager](https://github.com/OneUI-Mods/OneUIModsManager)
- [Issues](https://github.com/OneUI-Mods/GalaxyCodecTools/issues)
