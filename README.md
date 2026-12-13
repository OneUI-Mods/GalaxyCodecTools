# Galaxy Codec Tools

日本語 · [English](README.en.md)

Snapdragon 搭載 Samsung Galaxy 向けに、純正 Bluetooth スタック（`libbluetooth_jni.so` / `Bluetooth.apk`）で制限されている A2DP 送信コーデック・ADSP ハードウェアオフロード・Bluetooth 受信側（A2DP Sink）モードを解放する Vector（libxposed API 102）＋ネイティブフックモジュールです。

## 主な機能

- **送信側（A2DP Source）の制限コーデック解放**
  - **aptX HD**（SW エンコード＋ADSP HW オフロード対応）
  - **LHDC v5**（純正スタック内蔵エンコーダを解放）
  - **Opus (A2DP)**（純正 `libopus` エンコーダ解放＋優先度 `-1` 無効化を解除）
  - 既存の **SBC / AAC / aptX / LDAC / SSC** と合わせ、端末内蔵の **全 8 コーデック** を利用可能にします。
  - **aptX Adaptive / Lossless（R2.2）** は追加モジュールを使う ADSP 専用の送信機能です。初期状態ではオフです。Lossless は Adaptive と優先度を共有します。
- **Snapdragon ADSP ハードウェアオフロード拡張**
  - **aptX HD / AAC / LDAC** の ADSP ハードウェアオフロード経路を有効化できます（`aptX HD` / `aptX` / `AAC` / `SBC` オフロードは実機 RF 検証で `session_type=2` 動作を確認済み。`LDAC` オフロードは QTI Audio HAL の `IsOffloadLdacConfigurationValid` が拒否して無音になる機種があるため既定 OFF・非推奨）。
  - Opus / LHDC v5 使用時の Samsung BigData ID 誤分類（`CODEC_SBC` 誤認による無音化）を自動補正します。
- **コーデック優先度プリセット＆カスタム順序**
  - `純正順` / `汎用高音質優先` / `カスタム` から選択でき、コーデックごとの優先度を細かく調整できます。
- **開発者向けオプションのコーデック一覧表示（`com.android.settings`）**
  - 開発者向けオプションの「Bluetooth オーディオコーデック」ダイアログに端末側で利用できるコーデックを表示し、接続先が非対応のコーデックはグレーアウト＋選択不可（`（非対応）`）として安全に表示します。
- **Bluetooth 受信側（A2DP Sink）モード（送信側と共存・BT 再起動不要）**
  - Samsung 標準の `InstantProfile` 機構を利用し、**イヤホン送信（A2DP Source）を生かしたまま** Galaxy を Bluetooth オーディオ受信側として動作させます。
  - **SBC**（純正内蔵）に加え、**AAC（RFC 3016 LATM パーサ＋Android NDK `AMediaCodec` デコーダ注入）** および **Opus（純正内蔵デコーダ解放）** の受信に対応します。iPhone・Mac・Android 端末から AAC で高音質受信できます。
  - 切断や相手端末のコーデック切替時に Sink サービスが自動終了してしまう Samsung 仕様を抑止します。
  - 送信側で 8 コーデックをすべて有効にしている場合、AVDTP 上限（全 26 枠のうち送信側が 24 枠使用）により、受信側で同時公開できるのは **SBC + もう 1 つ（既定：AAC）** です。AAC と Opus を同時に公開したい場合は、送信側の解放コーデックを 1 つオフにしてください。
- **コーデック対応一覧タブ＆リアルタイム診断・診断ログエクスポート**
  - 各コーデックの送信・受信・オフロード・制約を一覧で確認でき、ネイティブフック状態・動的解決された Sink 番号・RVA・スキャン/競合マスク・ヒット回数・アクティブなプロファイル状況をリアルタイム診断できます。
  - **永続診断ログ＆エクスポート**：端末・OS・One UI・設定・スナップショット・ネイティブ探索結果・時系列イベントログ（最大 400 行、MAC アドレスは `<MAC>` に自動マスク）をファイル保存（SAF）・共有（FileProvider）・コピー・クリアでき、S24 / S25 など別機種での不具合報告・デバッグを容易にします。
- **安全な動的解決と保護機構**
  - **Snapdragon 専用ガード**：Qualcomm / Snapdragon 以外の端末では自動的に介入をスキップします。
  - **動的バイナリスキャン＆DexKit**：ネイティブ側はハードコードオフセットや Build ID に依存せず ARM64 命令パターンから動的解決、Java 側は標準名＋DexKit（世代管理永続キャッシュ付き・メインスレッド非ブロック）で解決します。
  - **CrashGuard**：起動直後の連続異常終了を検知すると自動でフックを停止し、アプリ内からワンタップで解除できます。

## 対応環境

- **端末**：Snapdragon 搭載 Samsung Galaxy（`arm64-v8a` 専用。S24 / S25 Ultra / S26 Ultra 等 One UI 6.1〜9 世代向けマルチ世代対応。実機検証：Galaxy S26 Ultra / SM8850）
- **OS**：Android 14（API 34）以降（Android 14〜17+ 対応）
- **フレームワーク**：libxposed API 102 対応の Vector（ネイティブモジュールフック対応）

## 導入方法

1. Releases から署名済み release APK をインストールします。
2. Vector で **Galaxy Codec Tools** を有効にし、適用範囲に以下を選択します：
   - **Bluetooth**（`com.android.bluetooth`）— 必須
   - **設定**（`com.android.settings`）— 開発者向けオプションのコーデック一覧拡張を使う場合
3. Bluetooth を一度 OFF → ON（または再起動）し、アプリ内の「診断」タブでネイティブフックと Java フックが有効になっていることを確認します。

### aptX Adaptive / Lossless を使う場合

1. 「設定」の aptX Adaptive / Lossless 欄で「内蔵モジュールを導入」を押し、KernelSU、APatch、Magisk のいずれかでアプリに root 権限を許可します。マウント用メタモジュールの警告が出た場合は、再起動前に Hybrid Mount などを導入して有効にしてください。
2. 「今すぐ再起動」を押し、確認画面で「再起動」を選びます。反映には通常再起動が必要です。再起動後に「追加モジュールの HAL：有効」を確認してから「aptX Adaptive / Lossless（R2.2）」をオンにします。Bluetooth を入れ直し、対応するイヤホンを接続します。
3. 診断画面でフックの状態を確認します。再生時に HAL 設定とオフロード開始の回数が増えるか確認してください。音が出ない場合はスイッチをオフにして Bluetooth を入れ直します。HAL も元に戻すには追加モジュールを無効化または削除して端末を再起動します。

稼働中の追加モジュールが内蔵版より古い場合、アプリの起動時に自動更新を試みます。失敗した場合は「内蔵モジュールを更新」から再試行できます。「あとで」を選んだ場合も、通常再起動するまで設定画面に「今すぐ再起動」が残ります。

初回接続時は、イヤホンが Lossless に対応していても、**48 kHz → 96 kHz → 44.1 kHz** の順で最初に対応する周波数を選びます。開発者向けオプションで接続先が対応する周波数を指定すると、その設定が優先されます。

**aptX Lossless（R2.2）は試験機能です。** 追加モジュールの HAL に「R2.1 / R2.2」と表示されたら、Lossless 対応イヤホンを接続し、開発者向けオプションで **44.1 kHz** を選択してください。ロスレス伝送（最大 1.2 Mbps）の可否は、端末とイヤホンの QHS 対応状況や電波環境に依存します。無音になる場合は 48 kHz に戻してください。

ADSP への PCM 入力は全レートで **24 ビット固定**です。ADSP は下位 8 ビットがゼロの音声を 16 ビット音源と判別します。診断画面の Lossless カウンターは 44.1 kHz で HAL を設定した回数です。実際の伝送ビットレートやロスレス伝送の成否は確認できません。

追加モジュールは端末内の HAL のコピーに変更を加えます。R2.2 を有効にできない場合も R2.1 は引き続き利用できます。OTA 後に判定箇所を特定できない場合は置換ファイルを削除します。Bluetooth 側の必要なフックが揃わない場合も aptX Adaptive は有効になりません。

## ビルド

APK のビルド時に Android NDK 29 で追加モジュールを生成し、APK に内蔵します。単体の ZIP が必要な場合は `bash companion/build_companion.sh` で `artifacts/` に生成できます。

- 署名付きビルド時は環境変数 `GALAXY_CODEC_SIGNING_PROPERTIES` にリポジトリ外の署名プロパティファイルを指定します。

```bash
./gradlew -Pkotlin.incremental=false :app:testDebugUnitTest :app:lintRelease :app:assembleRelease
```

C++ 単体テスト（`AptxAdaptiveCodecTest` / `ElfScannerTest` / `SinkCodecTest` / `AacLatmParserTest` / `AacSinkDecoderTest`）は `app/src/test/cpp` に配置しています。

## ライセンス

[MIT License](LICENSE)
