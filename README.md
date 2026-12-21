# Galaxy Codec Tools

日本語 · [English](README.en.md)

**最新版 `v0.3.21`**

Galaxy Codec Tools は、Snapdragon 搭載 Samsung Galaxy 向けの Vector（libxposed API 102）モジュールです。純正 Bluetooth スタック（`libbluetooth_jni.so` / `Bluetooth.apk`）にネイティブフックと Java フックを適用し、A2DP 送信コーデックと ADSP ハードウェアオフロードを拡張します。開発者向けオプションのコーデック一覧を拡張し、Galaxy を Bluetooth オーディオ受信側（A2DP Sink）としても使えます。

## 主な機能

- **送信側（A2DP Source）の制限コーデック解放**
  - **aptX HD**（SW エンコード＋ADSP HW オフロード対応）
  - **LHDC v5**（純正スタック内蔵エンコーダを解放）
  - **Opus (A2DP)**（純正 `libopus` エンコーダ解放＋優先度 `-1` 無効化を解除）
  - 既存の **SBC / AAC / aptX / LDAC / SSC** と合わせ、端末内蔵の **全 8 コーデック** を利用可能にします。
  - **aptX Adaptive（R1.0 / R2.1 / R2.2 · 44.1 / 48 / 96 kHz）** は追加モジュール（Companion）が必要な ADSP 専用の送信機能です。初期状態ではオフです。aptX Lossless 向けの QHS は別途オンにできます（実験的）。
- **Snapdragon ADSP ハードウェアオフロード拡張**
  - **aptX HD / AAC / LDAC** の ADSP ハードウェアオフロードを有効にできます。SM8850 の実機 RF 検証では、aptX HD / aptX / AAC / SBC と **LDAC（44.1 / 48 / 88.2 / 96 kHz · 16 / 24 / 32 bit）** で `session_type=2` を確認しました。
  - **LDAC オフロードは既定でオフです。** SM-S948Q の純正 HAL は `IsOffloadLdacConfigurationValid` で `qualityIndex=HIGH` だけを許可するため、ほかの音質ではセッション開始に失敗して無音になります。Companion の LDAC 修正を適用すると、HAL が HIGH / MID / LOW / ABR の全 4 種を受け付けます。未導入・再起動前でも、対応する Bluetooth 実装では HAL の拒否時（`rc=-71`）に指定ビットレートを保ったまま品質タグを HIGH に変えて一度だけ自動で再試行します。この場合、ABR の自動調整は働きません。音切れや無音が続く場合はオフにしてください。
  - Opus / LHDC v5 を Samsung BigData が `CODEC_SBC` と誤分類した場合は ID を自動補正し、AudioFlinger が誤ったオフロードセッションを開いて無音になるのを防ぎます。
- **コーデック優先度プリセット＆カスタム順序**
  - 「純正順（解放のみ）」「汎用高音質優先」「低遅延優先」「カスタム」から選べます。「低遅延優先」は aptX Adaptive ＞ LHDC v5 ＞ aptX ＞ SBC ＞ SSC ＞ Opus ＞ aptX HD ＞ AAC ＞ LDAC の順で、低遅延モードとは独立した設定です。「汎用高音質優先」では aptX Adaptive / LDAC / LHDC v5 / aptX HD を SSC より優先し、「カスタム」ではコーデックごとに優先度を指定できます。
- **開発者向けオプションのコーデック一覧表示（`com.android.settings`）**
  - 開発者向けオプションの「Bluetooth オーディオコーデック」に端末側で利用できるコーデックを表示します。接続先が対応していないものは `（非対応）` と表示され、グレーアウトして選択できません。
- **Bluetooth 受信側（A2DP Sink）モード（送信側と共存・Bluetooth の再起動不要）**
  - Samsung 標準の `InstantProfile` 機構を利用し、**イヤホン送信（A2DP Source）を生かしたまま** Galaxy を Bluetooth オーディオ受信側として動作させます。
  - **SBC**（純正内蔵）に加え、**AAC（RFC 3016 LATM パーサ＋Android NDK `AMediaCodec` デコーダ注入）** および **Opus（純正内蔵デコーダ解放）** の受信に対応します。iPhone・Mac・Android 端末から AAC で高音質受信できます。
  - 切断時や相手端末がコーデックを切り替えたとき（`AAC ↔ SBC` など）に、Samsung の Sink サービスが自動終了するのを防ぎます。
  - **AVDTP の上限は 26 枠です。** 送信側で全 8 コーデックを有効にすると 24 枠を使うため、受信側で同時に公開できるのは **SBC + もう 1 つ（既定は AAC）** です。AAC と Opus を同時に公開するには、送信側の解放コーデックを 1 つオフにしてください。
- **コーデック対応一覧タブ＆リアルタイム診断・診断ログエクスポート**
  - 「対応一覧」タブで各コーデックの送信・受信・オフロード対応と制約を確認できます。「診断」タブではネイティブ・Java フックの状態、動的に解決した Sink 番号、RVA、スキャン・競合・ゲートの各マスク、ヒット回数、動作中のプロファイルをリアルタイムで確認できます。
  - **永続診断ログ**には時系列イベントを最大 400 行保存し、MAC アドレスを自動で `<MAC>` に置き換えます。S24 / S25 / S26 など機種ごとの問題を調べる際は、端末・OS・One UI 情報、設定、スナップショット、ネイティブ探索結果と合わせてファイル保存（SAF）・共有（`FileProvider`）・コピーができます。ログのクリアにも対応します。
- **安全な動的解決と保護機構**
  - **Snapdragon 専用ガード** により、Qualcomm / Snapdragon 以外の端末では自動的にフックをスキップします。
  - **動的バイナリスキャン＆DexKit** でフック先を特定します。ネイティブ側は固定オフセットや Build ID に依存せず、`libbluetooth_jni.so` の ARM64 命令パターンを探索します。Java 側は標準名で解決できない場合に DexKit を使用し、世代管理付きの永続キャッシュとバックグラウンド探索でメインスレッドのブロックを避けます。
  - **CrashGuard** は起動直後の異常終了が続くと対象のフックを自動停止します。アプリ内の「クラッシュ保護をリセット」をタップすると、対象プロセスの次回起動時にフックを再試行します。`com.android.settings` ではフック先が見つからなくても探索が正常に完了すれば成功とみなし、誤検知を防ぎます。
- **外観・アプリ情報**
  - アプリ全体のデザインを **Material 3** に統一しています。「設定」→「外観・アプリ情報」で **Material You（Dynamic Color）** をオンにすると、対応端末では壁紙に合わせてテーマカラーが変わります。オフ時や非対応端末では標準のブルーテーマを使います。
  - 「オープンソースライセンス」では、利用ライブラリのライセンスを共通のフルスクリーン画面で確認できます。名前・ライセンス・ID で検索し、本文を開いてコピーできます。アプリ本体のライセンスは [MIT License](LICENSE) を参照してください。

## 対応環境

- **端末** — Snapdragon 搭載 Samsung Galaxy（`arm64-v8a` 専用）。One UI 6.1〜9 世代の S24 / S25 Ultra / S26 Ultra などに対応し、Galaxy S26 Ultra（SM8850）で実機検証済みです。
- **OS** — Android 14 以降（`minSdk 34` / `targetSdk 37`、Android 14〜17+ 対応）
- **フレームワーク** — libxposed API 102 とネイティブモジュールフックに対応した Vector

## 導入方法

1. [OneUI Mods Manager](https://github.com/OneUI-Mods/OneUIModsManager) または [Releases](https://github.com/OneUI-Mods/GalaxyCodecTools/releases) から署名済みの release APK をインストールします。
2. Vector で **Galaxy Codec Tools** を有効にし、適用範囲を選択します。
   - **Bluetooth**（`com.android.bluetooth`）— 必須
   - **設定**（`com.android.settings`）— 開発者向けオプションのコーデック一覧拡張を使う場合
3. Bluetooth を一度オフにしてからオンにするか、端末を再起動します。アプリの「診断」タブでネイティブフックと Java フックが有効になっていることを確認します。

### aptX Adaptive（R2.1 / R2.2）の追加モジュール（Companion HAL）の管理

アプリの「設定」タブで aptX Adaptive（R2.1 / R2.2） 欄を開きます。初回は「内蔵モジュールを導入」をタップし、KernelSU、APatch、Magisk のいずれかでアプリに root 権限を許可してください。

稼働中の追加モジュールが APK 内蔵版より古い場合、アプリは起動時に自動更新を試みます。**「追加モジュールの更新を確認」** をタップすると手動で内蔵版と比較し、旧版ならそのまま更新を開始します。それ以外の場合は現在の状態を表示します。

追加モジュールの状態に応じて、操作ボタンの表示が切り替わります。

| 状態 | ボタン | 動作 |
| --- | --- | --- |
| HAL が未適用 | 内蔵モジュールを導入 | APK 内蔵版を導入します。 |
| 稼働中の HAL が旧版またはバージョン不明 | 内蔵モジュールを更新 | 内蔵版に更新します。自動更新に失敗した場合もここから再試行できます。 |
| 内蔵版と同じか新しい版を適用済み、または通常再起動待ち | 内蔵モジュールを再導入 | 確認ダイアログで「再導入」を選ぶと、内蔵版を再度導入します。 |

**通常再起動が必要です。** `v0.3.4` では自動更新時のポップアップを廃止し、「設定」画面上部の永続バナーに導入・更新の進行状況を表示します。準備が完了すると、バナーに「今すぐ再起動」が表示され、端末の通常再起動が完了するまで残ります。ソフトリブートでは HAL は反映されません。

1. マウント用メタモジュールが未検出の場合は、同じバナーに警告が表示されます。再起動前に Hybrid Mount などを導入し、有効にしてください。
2. 作業中のデータを保存し、バナーの「今すぐ再起動」をタップして、確認画面で「再起動」を選びます。

### aptX Adaptive（R2.1 / R2.2） の有効化と確認

1. 通常再起動後に「追加モジュールの HAL：有効」を確認し、「aptX Adaptive（R2.1 / R2.2）」をオンにします。Bluetooth を入れ直し、対応するイヤホンを接続します。
2. 「診断」タブで Adaptive のフック状態を確認し、再生中に HAL 設定とオフロード開始の回数が増えるか確認します。
3. 音が出ない場合はスイッチをオフにして Bluetooth を入れ直します。HAL も元に戻すには追加モジュールを無効化または削除して端末を通常再起動します。

通常の自動選択では、**48 kHz → 96 kHz → 44.1 kHz** の順で最初に対応する周波数を選びます。開発者向けオプションで接続先が対応する周波数を指定すると、その設定が優先されます。

ADSP への入力は全レートで **24 ビット PCM 固定**です。ADSP は下位 8 ビットがゼロの音声を 16 ビット音源と判別します。

#### aptX Lossless（QHS / BT NVM・実験的）

「コーデック解放」で Companion **v0.3.20** を導入または更新し、**aptX Lossless**（初期設定はオフ）をオンにします。この版では Android のシェルで Bluetooth NVM のファイル名を取得できない問題を修正しました。確認後、バナーから端末を通常再起動してください。オフにして通常再起動すると純正の NVM に戻ります。設定は Companion の更新を跨いで保持されます。

QHS（Qualcomm High Speed Link）の検証後、R2.2 Lossless と 44.1 kHz を広告する機器では、自動選択で **44.1 kHz** を優先します。レート指定、低遅延動作中、互換モードでは従来の選択を維持します。レートごとの仕様・2.4 GHz Wi-Fi 共存による上限キャップ・実機 ADSP 計測結果の詳細は [aptX Adaptive / Lossless（QHS）仕様・制約まとめ](docs/APTX_ADAPTIVE_LOSSLESS_SPECS.md) を参照してください。

aptX Adaptive で再生中に「診断」→ **ADSP ライブ計測（3秒）** を押すと、QHS のオーバーレイ状態と ADSP 実測値、Bluetooth の品質レベル（`br_level`）、エンコーダーのレベルやビットレートを確認できます。Lossless は計測時のエンコーダー状態を示します。実際の伝送は接続機器や電波状況に依存します。

計測には root と `diag_mdlog` が必要です。ボタンを押したときだけ計測し、一時ファイルは終了時に削除します。直近の結果と最大 8 行のログ抜粋は診断レポートに含まれます。

一時 root（temproot）でも物理パーティションは書き換えません。端末が報告した未署名 BT NVM のコピーでタグ 161・162 の先頭計 2 バイトだけを変更し、KernelSU / APatch / Magisk のオーバーレイで適用します。署名付きファームウェアや ADSP バイナリは変更・同梱しません。

1. QHS が失敗しても、aptX Adaptive / LDAC の音声 HAL は独立して動作します。
2. TLV の宣言長と実サイズの完全一致を要求し、末尾の署名などの余剰データ、未知の構造や値を拒否します。純正ハッシュとベンダービルドで OTA を検出し、純正が隠れたままビルドが変わった場合は置換を取り下げます。
3. 起動が完了しなかった場合は次回起動時に自動でオフにします。
4. 起動後に対象名と init のマウントを照合し、必要時だけ bind マウントを試します。Bluetooth HAL の連続再起動や起動直後の停止を検出すると、自動でオフにして置換を撤去します。

- **aptX Adaptive のその他の制限**
  - 通常は HQ 固定で、ABR（適応ビットレート）に対応します。「低遅延モード（実験的）」（既定はオフ）では Bluetooth の `LOW_LATENCY` パスを許可し、48 kHz で LL（受信バッファ 10～50 ms）を優先します。「aptX Adaptive ULL を試す（超低遅延・実験的）」（既定はオフ）もオンにすると ULL（10～40 ms）を優先します。44.1 / 96 kHz と互換モードでは HQ を使います。モード拒否時は ULL → LL → HQ の順に切り替え、開始失敗時は次の再試行・再構成から一段戻します。
  - 低遅延モードでは、対応する LHDC v5 機器に 20 ms から 10 ms へのエンコーダ周期の変更を要求します。標準 A2DP オフロードでは最大遅延が 0 の場合に 60 ms を試し、拒否時は 0 で一度だけ再送します。これらは設定値で、実際の再生遅延は機器によって異なります。音切れやノイズが増える場合はオフにしてください。
  - TWS+（旧 Qualcomm TrueWireless Stereo Plus、左右独立の 2 リンク）とモノラル専用機器は非対応です。単一リンクの Joint Stereo / TWS Stereo / Stereo / Dual Mono のみ対応します。
  - SW エンコード、A2DP Sink（受信側）での aptX Adaptive、aptX Voice（通話時の SWB）は非対応です。

追加モジュールは端末内の HAL のコピーに変更を加えます。R2.2 を有効にできない場合も R2.1 は引き続き利用できます。OTA 後に判定箇所を特定できない場合は起動スクリプトが置換ファイルを削除します。Bluetooth 側の必要なフックが揃わない場合も aptX Adaptive は有効になりません。

## ビルド

APK のビルド時に Android NDK 29 で追加モジュールを生成し、APK に内蔵します。単体の ZIP が必要な場合は `bash companion/build_companion.sh` で `artifacts/` に生成できます。

リリース APK は R8 によるコード縮小とリソース縮小を有効にし、ABI を `arm64-v8a`、ロケールを英語・日本語に限定して軽量化しています。ネイティブライブラリは 16 KiB ページアライメントに対応しています。

署名付きビルドでは、環境変数 `GALAXY_CODEC_SIGNING_PROPERTIES` にリポジトリ外の署名プロパティファイルを指定します。

```bash
./gradlew -Pkotlin.incremental=false :app:testDebugUnitTest :app:lintRelease :app:assembleRelease
```

C++ 単体テスト（`AptxAdaptiveCodecTest` / `ElfScannerTest` / `SinkCodecTest` / `AacLatmParserTest` / `AacSinkDecoderTest`）は `app/src/test/cpp` に配置しています。

## ライセンス・関連リンク

- [MIT License](LICENSE)
- [OneUI Mods](https://github.com/OneUI-Mods)
- [OneUI Mods Manager](https://github.com/OneUI-Mods/OneUIModsManager)
- [Issues](https://github.com/OneUI-Mods/GalaxyCodecTools/issues)
