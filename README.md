# Galaxy Codec Tools

**日本語** | [English](README.en.md) | [한국어](docs/README.ko.md) | [简体中文](docs/README.zh-CN.md) | [繁體中文](docs/README.zh-TW.md) | [Русский](docs/README.ru.md) | [Português (BR)](docs/README.pt-BR.md) | [Bahasa Indonesia](docs/README.id.md) | [Türkçe](docs/README.tr.md) | [Español](docs/README.es.md)

**最新版 `v0.3.47`**

Snapdragon 搭載の Samsung Galaxy で、純正では制限されている Bluetooth オーディオコーデックを解放・拡張するためのアプリ（Vector モジュール）です。  
**aptX HD / aptX Adaptive / aptX Lossless / LHDC v5 / Opus / SBC XQ** の利用や、Galaxy を **Bluetooth スピーカー（受信側）** として使うことができます。

---

## できること

- **制限されている送信コーデックを解放**: `aptX HD` / `LHDC v5` / `Opus` を有効にし、純正の `SBC / AAC / aptX / LDAC / SSC` とあわせて利用可能にします。
- **「オーディオ制御」タブ（アプリ内ライブ切替）**: 開発者向けオプションを行き来せずに、接続中の A2DP コーデック・サンプルレート・ビット深度・チャンネルモード・LDAC 音質・LHDC v5 ビットレート・SBC XQ・低遅延モード（LL / ULL）、および LE Audio の機器別オン／オフ・再生プロファイル／出力構成・ゲームモードをアプリ内でリアルタイムに確認・変更できます（OS 設定とも双方向同期）。
- **LHDC v5 拡張**
  - One UI 7.0 / 8.0 / 8.5 など純正 LHDC v5 がない環境では、**LHDC v5 (Beta)** でアプリ内蔵の AOSP Rust エンコーダーを試せます。既定はオフです。警告を確認して有効にした後、Bluetooth を一度オフにしてからオンにするか、端末を再起動してください。
  - Beta は非可逆のソフトウェア処理です。音途切れ、電池消費の増加、動作の不安定化が起きる場合があります。純正 LHDC v5 を搭載した端末では Beta は動作しません。
  - Android 17 / One UI 9 環境の Samsung 内蔵 LHDC v5 エンコーダーで発生する再生不能・異常終了に対し、ARM64 命令パターン検証に基づく安全なランタイムパッチ（オーバーフロー検査・SEH コーデック設定・デュアルオーディオキュー補正）を自動適用します。
  - 「オーディオ制御」タブから **自動（Auto） / 500 kbps / 900 kbps / 1000 kbps** のビットレートを選択できます（接続先の制限により実効値が下回る場合があります）。
- **SBC XQ 拡張（Dual Channel・最大 EDR 3M 上限）**:
  - Dual Channel 対応機器向けに、標準 SBC（最大 328 kbps）を大幅に上回る **44.1 kHz 最大 618 kbps（bitpool 53）／48 kHz 最大 648 kbps（bitpool 51）** まで拡張します。
  - モードは **オフ / 自動（推奨：EDR 3M 上限内で最大 bitpool を選択）/ EDR 3M・上限優先（618 / 648 kbps）/ EDR 3M・安定優先（552 / 600 kbps、bitpool 47）/ EDR 2M・安定優先（453 / 492 kbps、bitpool 38）** から選択できます。
  - **動的オフロードゲートによる標準 SBC ⇔ SBC XQ ライブ切替**: Samsung の ADSP は SBC では Joint Stereo と Mono のみに対応するため、動的オフロードゲートにより **Bluetooth のオフ／オン（再起動）なしで** SBC のみを AOSP ソフトウェアエンコーダーと Samsung オフロードの間で即座に切り替え、モード変更やオン／オフ（標準 SBC ⇔ SBC XQ）がその場でライブ反映されます（他のコーデックの ADSP オフロード設定は維持され、ライブ切替に未対応の環境のみ同期バナーで案内）。Companion の Bluetooth Audio HAL パッチによる **Dual Channel（CH モード）・サンプルレート（44.1 / 48 kHz）の制限解放**にも対応しています。接続先が非対応・bitpool 不足・拒否した場合は標準 SBC へ自動フォールバックします。
- **aptX Adaptive / aptX Lossless（実験的）に対応**: 内蔵モジュール（Companion）を導入すると、Snapdragon ADSP を使った **aptX Adaptive（44.1 / 48 / 96 kHz）** と **aptX Lossless（QHS・44.1 kHz）** に対応します。
- **QHS / aptX Adaptive 安定化＆接続復旧**:
  - Samsung の A2DP 構成応答監視とリトライ制御により、aptX Adaptive の AVDTP ネゴシエーション失敗からの自動復旧や、QHS 有効状態の正確な同期を行います。
  - **マルチポイント接続・端末再起動後の初回接続・SBC XQ 切替時のスピーカーフォールバック復旧**: A2DP 出力登録に失敗して端末スピーカーへフォールバックする現象を検知し、自動で Bluetooth 出力へ復旧します。
  - **Bluetooth プロセス再起動機能＆同期バナー**: 設定と Bluetooth 側の状態差（一部フック未反映や動的切替非対応時の SBC エンコーダー経路変更など）を検知すると同期バナーを表示し、アプリ内から Bluetooth プロセス（`com.android.bluetooth`）をワンタップで再起動できます（root 権限使用）。
- **ADSP ハードウェアオフロード拡張＆AVDTP 安定化**: `aptX HD` / `AAC` / `LDAC` の ADSP オフロードに対応し、省電力・安定再生をサポートします。AVDTP `SETCONFIG` の一時的な競合拒否に対する汎用自動リトライにより、AAC オフロードやライブコーデック切替時の意図しないフォールバックも防止します。
- **コーデック優先度・低遅延モードの調整**: 「高音質優先」「低遅延優先」「カスタム順序」の切り替えや、低遅延モード（LL / ULL・実験的）の設定ができます。
- **サンプルレート（kHz）の高速切替**: `system_server` のイベント駆動フック（アイドル起床ゼロ）が A2DP 設定変更時の余分なミュートやフェードインを抑えます。対応端末では Companion の Audio Policy Manager（APM）パッチがミュート解除までの待ち時間をさらに短縮します。
- **LE Audio の拡張（実験的）**: 他社製デュアルモードイヤホン（Bluetooth Classic ＋ LE Audio）に対する Samsung の LE Audio 制限を解除し、再ペアリングせずにワンタップで再検出・接続できます。
  - **再生プロファイル**: 2-ASE ステレオ機器を含む対応イヤホンで「高音質優先」（155B 構成など）と「低遅延優先」（7.5 ms フレーム＋ゲームモード）を選べます。切替時は VCP で一時ミュートし、ポップノイズを抑えます。
  - **Auracast**: 48 kHz の高音質ブロードキャストを優先します。BASS アシスタントの制限を解除し、他社製の対応イヤホンで受信する配信をスマホから選べるようにします。
  - **ベンダー拡張（実験的・オプトイン）**: `aptX Adaptive LE` / `aptX Lite` の拡張を有効にできます。利用には端末とイヤホンの両方の対応が必要です。
- **HFP 高音質通話（32 kHz SWB）**: 対応イヤホンで `HFP LC3-SWB` と `aptX Voice`（Qualcomm SWB）を解放します。
- **通話・マイク制御（オプトイン）**:
  - **アプリ通話（VoIP）の高音質維持**: Discord・LINE の通話やゲームのボイスチャット（Telecom 連携／再生開始前 VoIP アプリ含む）中も、通話用コーデックへの切替やスピーカーフォールバックを抑え、イヤホンでの高音質再生を維持します。出力には Bluetooth Classic（A2DP）または LE Audio（48 kHz）、入力にはスマホの内蔵マイクを使います。通常の電話（キャリア通話・着信）や有線・USB ヘッドセットの使用時は自動で純正動作に戻ります。
  - **Bluetooth イヤホンのマイク無効化**: 録音・音声認識・VoIP などでイヤホンのマイク入力を無効にし、スマホの内蔵マイクを優先します。有線・USB マイクや通常の電話には影響しません。
- **Galaxy を Bluetooth オーディオ受信機（A2DP Sink）化**: イヤホン送信機能を残したまま、iPhone・Mac・他 Android 端末から **AAC / SBC / Opus** で音声を受信できます。
- **全 10 言語対応**: アプリ UI は日本語・英語・韓国語・簡体字中国語・繁体字中国語・ロシア語・ポルトガル語（ブラジル）・インドネシア語・トルコ語・スペイン語の全 10 言語に対応し、Android 13 以降の OS アプリ別言語設定に対応します。開発者向けオプションの「Bluetooth オーディオコーデック」一覧フックにおける非対応接尾辞表示も全 10 言語に対応しています。
- **アプリ内で状態を確認**: 「対応一覧」タブで各コーデックの対応状況を確認でき、「診断」タブではフック状態や **ADSP ライブ計測（QHS・Bluetooth レベル・エンコーダーレベル／Lossless 到達状態）** を確認できます。

---

## 対応コーデック一覧

**A2DP**

| コーデック | 送信（イヤホン等へ） | 受信（他端末から） | ADSP オフロード | 必要なもの | 備考 |
|---|:---:|:---:|:---:|---|---|
| **aptX Lossless** | ✅ | — | 専用 | Companion ＋ QHS オン（通常は再起動不要でライブ適用） | **44.1 kHz 専用**。5/6 GHz Wi-Fi（または Wi-Fi オフ）と対応イヤホンが必要 |
| **aptX Adaptive** | ✅ | — | 専用 | Companion（通常は再起動不要でライブ適用） | 44.1 / 48 / 96 kHz（24-bit）。低遅延（LL/ULL）は 48 kHz 専用 |
| **aptX HD** | ✅ | — | ✅ | アプリのみ | SW / HW オフロード両対応 |
| **LHDC v5** | ✅ | — | — | アプリのみ | One UI 9 以降は純正、7.0 / 8.0 / 8.5 は内蔵ソフトウェア版（Beta）。自動 / 500 / 900 / 1000 kbps |
| **Opus (A2DP)** | ✅ | ✅ | — | アプリのみ | 送受信どちらも対応 |
| **LDAC** | ✅（純正） | — | ✅（任意） | アプリのみ（※） | ※全音質でのオフロードは Companion 導入を推奨（初期設定オフ） |
| **AAC** | ✅（純正） | ✅ | ✅ | アプリのみ | iPhone / Mac からの高音質受信に対応 |
| **SBC XQ** | ✅（オプトイン） | — | —（AOSP SW） | アプリのみ（ライブ切替対応） | Dual Channel 最大 618 / 648 kbps（44.1 / 48 kHz）。標準 SBC と切替可能 |
| **aptX / SBC / SSC** | ✅（純正） | SBC のみ ✅ | ✅（純正） | アプリのみ | 純正コーデックもそのまま利用可能 |

- アプリの「オーディオ制御」タブや開発者向けオプションの「Bluetooth オーディオコーデック」一覧から、再生中にコーデックやサンプルレート（44.1 / 48 / 96 kHz）をライブで切り替えられます。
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
| **任意環境** | **root（KernelSU / APatch / Magisk）** は Companion（APM パッチ、aptX Adaptive / Lossless、BT Audio HAL パッチなど）の導入、アプリ内 Bluetooth プロセス再起動、ADSP ライブ計測に必要です。環境によってはマウント用メタモジュール（Hybrid Mount 等）も必要です。 |

---

## 使い方（基本セットアップ）

1. [OneUI Mods Manager](https://github.com/OneUI-Mods/OneUIModsManager) または [Releases](https://github.com/OneUI-Mods/GalaxyCodecTools/releases) から APK をインストールします。
2. **Vector** で「Galaxy Codec Tools」を有効にし、適用範囲を選びます。
   - **Bluetooth**（`com.android.bluetooth`）— **必須**
   - **設定**（`com.android.settings`）— 開発者向けオプションの表示拡張を使う場合（推奨）
   - **システムフレームワーク**（`system`）— サンプルレートの高速切替、スピーカーフォールバック復旧、通話・マイク制御（VoIP の高音質維持／Bluetooth マイク無効化）で `system_server` のフックを使う場合（有効化後に端末を再起動）
3. Bluetooth を一度オフ→オン（またはアプリ内の「Bluetooth プロセスを再起動」／端末再起動）を実行し、アプリの「診断」タブでフックが有効になっていれば完了です。

---

## Companion を使う場合（任意）

1. アプリの「設定」タブ → **aptX Adaptive（R2.1 / R2.2）** から内蔵モジュールの **「導入」** をタップし、root 権限を許可します。
   - `mount --bind` と Audio HAL / `audioserver` / Bluetooth プロセスの自動再起動により、**通常は端末の再起動（フルリブート／ソフトリブート）0 回でその場でライブ適用されます**（ライブ適用できない環境のみ通常再起動を案内します。再起動後の永続適用にはメタモジュール方式の KernelSU 等で Hybrid Mount などのマウント用メタモジュールが必要です）。
   - 高速切替の APM パッチも対応端末で適用されます。診断レポートの `[Snapshot]` にある `apm_fast_switch` で適用状態を確認できます。
2. aptX Adaptive を使う場合は、**「aptX Adaptive（R2.1 / R2.2）」** をオンにして（案内が出た場合は Bluetooth を入れ直し）、対応イヤホンを接続します。
3. **aptX Lossless（QHS・実験的）** も使いたい場合は、同じ画面で **「aptX Lossless」** をオンにして有効化します。
   - QHS の BT NVM オーバーレイも **通常は端末の再起動なしでその場でライブ適用されます**（ライブ適用できない環境のみ通常再起動を案内します）。
   - **システムパーティションや署名済みファームウェアは一切書き換えません**（メモリ上のオーバーレイのみで再起動なしでも動作するため、temproot 環境でも快適かつ安全です。オフにするか永続化なしで再起動すれば純正に戻ります）。
   - 音楽再生中に「診断」タブの **「ADSP ライブ計測（3秒）」** を押すと、QHS の動作状態・Bluetooth レベル・Lossless 到達状態をその場で確認できます。

---

## 知っておくと便利な注意点

- **aptX Lossless / 96 kHz 高ビットレートには 5 GHz / 6 GHz Wi-Fi（または Wi-Fi オフ）を推奨**: 2.4 GHz Wi-Fi に接続中は共存制御により Bluetooth の上限レベルが下がり、Lossless にならず 96 kHz のビットレートも抑えられます。
- **低遅延モード（LL / ULL）は 48 kHz 専用**: 44.1 kHz（Lossless）や 96 kHz では自動で高音質（HQ）モードになります。音切れが増える場合はオフにしてください。
- **SBC XQ の切り替え**: 動的オフロードゲート対応環境では、Bluetooth を再起動することなく SBC XQ のオン／オフ（標準 SBC ⇔ SBC XQ）および各モードがその場で即時反映されます（非対応環境のみ、同期バナーから Bluetooth プロセスの再起動を案内します）。
- **受信側（A2DP Sink）の同時有効数**: 送信側で全 8 コーデックを有効にしている場合、受信側で同時に使えるのは **SBC ＋ もう 1 つ（既定は AAC）** です。AAC と Opus を両方受信したい場合は送信側の解放コーデックを 1 つオフにしてください。
- **音が出ない・不調なとき**: 該当スイッチをオフにして Bluetooth プロセスを再起動するか、「診断」タブからクラッシュ保護状態を確認・リセットしてください。物理パーティションは触っていないため、モジュールを外して再起動すればいつでも純正状態に戻ります。

---

<details>
<summary><strong>技術詳細・安全機構・ビルド手順（開発者向け）</strong></summary>

### 仕組みと保護機構
- **動的バイナリスキャン＆DexKit**: `libbluetooth_jni.so` の ARM64 命令パターン探索と DexKit（キャッシュ付き）でフック先を動的に解決し、OS 更新や機種差に対応します。
- **LHDC v5 ランタイムパッチ**: `libbluetooth_jni.so` 内の LHDC v5 エンコーダーおよび関連処理に対してパターン照合を行い、衝突・不整合がある場合は適用を見送る安全設計で Android 17 / One UI 9 での再生障害を解消します。
- **Snapdragon 専用ガード**: Qualcomm / Snapdragon 以外の端末ではフックを自動でスキップします。
- **CrashGuard**: 起動直後の異常終了が続く場合、対象のフックを自動停止してループを防ぎます。
- **QHS 4 層フォールバック**: 未署名 BT NVM の TLV 長完全一致チェック（署名付き／未知構造を拒否）、OTA 変更検出、起動未完了時の自動オフ、Bluetooth HAL 異常時の自動撤去を備えています。
- **イベント駆動 SystemAudioSync**: `system_server` 側フックはイベント駆動で動作し、待機時の不要なウェイクアップを発生させません。
- **Companion モジュール管理**: アプリ起動時に内蔵 Companion とのバージョン差を検出し、更新・再導入を上部の永続バナーから行えます。
- **永続診断ログ**: 最大 400 行のイベントログを MAC アドレス匿名化（`<MAC>`）付きで保存・共有・コピーできます。
- **非対応項目**: TWS+（旧左右独立 2 リンク）、モノラル専用機器、aptX Adaptive の SW エンコード／A2DP Sink 受信、LC3Q（ADSP デコーダーのみで送信エンコード非対応）。

### ビルド・テスト
Rust と Cargo が必要です。初回に `rustup target add aarch64-linux-android` で Android 用の標準ライブラリを用意してください。Gradle が CMake の前に外部クレートなしでエンコーダーをオフラインビルドします。出典とライセンスは [NOTICE](app/src/main/cpp/third_party/lhdcv5/NOTICE) に記載しています。

APK ビルド時に Android NDK で Companion モジュールを生成して内蔵します。単体 ZIP は `bash companion/build_companion.sh` で `artifacts/` に出力できます。  
署名付きビルドには環境変数 `GALAXY_CODEC_SIGNING_PROPERTIES` にリポジトリ外の署名プロパティファイルを指定してください。

```bash
./gradlew -Pkotlin.incremental=false :app:testDebugUnitTest :app:lintRelease :app:assembleRelease
```

C++ 単体テスト（`AptxAdaptiveCodecTest` / `AptxLlCodecTest` / `AptxLlLegacyTest` / `Lhdcv5SoftwareCodecTest` / `SbcXqCodecTest` / `Lhdcv5RuntimePatchTest` / `AvdtTransientRetryTest` / `ElfScannerTest` / `SinkCodecTest` / `AacLatmParserTest` / `AacSinkDecoderTest`）は `app/src/test/cpp` にあります。`Lhdcv5SoftwareCodecTest` ではホスト用の Rust ライブラリをリンクし、正弦波の PCM から A2DP パケットを生成して検査します。

```bash
cmake -S app/src/test/cpp -B app/build/host-tests
cmake --build app/build/host-tests
ctest --test-dir app/build/host-tests --output-on-failure
```

</details>

---

## 謝辞・出典

- **BT NVM 置き換え・QHS 対応**: 以下のリポジトリを参考にさせていただいたことで、QHS に対応できました。**EmilyTsum 氏**・**lukemarshburn 氏**に感謝します。
  - [EmilyTsum/Shizuka](https://github.com/EmilyTsum/Shizuka)
  - [EmilyTsum/shizuka-galaxy](https://github.com/EmilyTsum/shizuka-galaxy)
  - [lukemarshburn/Shizuka](https://github.com/lukemarshburn/Shizuka)
- **Android 17 / One UI 9 向け Samsung LHDC v5 修正**: Samsung 版 LHDC v5 エンコーダーの修正設計を公開してくださった **`@Fexture69`** 氏に感謝します。

---

## ライセンス・リンク

- [MIT License](LICENSE)
- [aptX Adaptive / Lossless（QHS）仕様・制約まとめ](docs/APTX_ADAPTIVE_LOSSLESS_SPECS.md)
- [OneUI Mods](https://github.com/OneUI-Mods)
- [OneUI Mods Manager](https://github.com/OneUI-Mods/OneUIModsManager)
- [Issues](https://github.com/OneUI-Mods/GalaxyCodecTools/issues)

## 開発を応援する

このプロジェクトが役に立ったら、[GitHub Sponsors](https://github.com/sponsors/ryuya0124) で開発を応援していただけるとうれしいです。

[![開発を応援する](https://img.shields.io/badge/Sponsor-EA4AAA?style=for-the-badge&logo=githubsponsors&logoColor=white)](https://github.com/sponsors/ryuya0124)
