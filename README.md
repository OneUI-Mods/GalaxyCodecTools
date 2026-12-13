# Galaxy Codec Tools

日本語 · [English](README.en.md)

Snapdragon 搭載 Samsung Galaxy 向けに、純正 Bluetooth スタック（`libbluetooth_jni.so` / `Bluetooth.apk`）で制限されている A2DP 送信コーデック・ADSP ハードウェアオフロード・Bluetooth 受信側（A2DP Sink）モードを解放する Vector（libxposed API 102）＋ネイティブフックモジュールです。

## 主な機能

- **送信側（A2DP Source）の制限コーデック解放**
  - **aptX HD**（SW エンコード＋ADSP HW オフロード対応）
  - **LHDC v5**（純正スタック内蔵エンコーダを解放）
  - **Opus (A2DP)**（純正 `libopus` エンコーダ解放＋優先度 `-1` 無効化を解除）
  - 既存の **SBC / AAC / aptX / LDAC / SSC** と合わせ、端末内蔵の **全 8 コーデック** を利用可能にします。
  - ※ **aptX Adaptive / aptX Lossless** は BT ファームウェア側（`a2dp_offload_v2_support = 0`）および A2DP スタック非収録のため対象外です。
- **Snapdragon ADSP ハードウェアオフロード拡張**
  - **aptX HD / AAC / LDAC** の ADSP ハードウェアオフロード経路を有効化できます（`AAC` / `SBC` オフロードは実機で `session_type=2` 動作を確認済み）。
  - Opus / LHDC v5 使用時の Samsung BigData ID 誤分類（`CODEC_SBC` 誤認による無音化）を自動補正します。
- **コーデック優先度プリセット＆カスタム順序**
  - `純正順` / `汎用高音質優先` / `カスタム` から選択でき、コーデックごとの優先度を細かく調整できます。
- **開発者向けオプションの全 8 コーデック一覧表示（`com.android.settings`）**
  - 開発者向けオプションの「Bluetooth オーディオコーデック」ダイアログに端末対応の全 8 コーデックを表示し、接続先が非対応のコーデックはグレーアウト＋選択不可（`（非対応）`）として安全に表示します。
- **Bluetooth 受信側（A2DP Sink）モード（送信側と共存・BT 再起動不要）**
  - Samsung 標準の `InstantProfile` 機構を利用し、**イヤホン送信（A2DP Source）を生かしたまま** Galaxy を Bluetooth オーディオ受信側として動作させます。
  - **SBC**（純正内蔵）に加え、**AAC（RFC 3016 LATM パーサ＋Android NDK `AMediaCodec` デコーダ注入）** および **Opus（純正内蔵デコーダ解放）** の受信に対応します。iPhone・Mac・Android 端末から AAC で高音質受信できます。
  - 切断や相手端末のコーデック切替時に Sink サービスが自動終了してしまう Samsung 仕様を抑止します。
  - 送信側で 8 コーデックをすべて有効にしている場合、AVDTP 上限（全 26 枠のうち送信側が 24 枠使用）により、受信側で同時公開できるのは **SBC + もう 1 つ（既定：AAC）** です。AAC と Opus を同時に公開したい場合は、送信側の解放コーデックを 1 つオフにしてください。
- **コーデック対応一覧タブ＆リアルタイム診断**
  - 各コーデックの送信・受信・オフロード・制約を一覧で確認でき、ネイティブフック状態・ヒット回数・アクティブなプロファイル状況をリアルタイム診断できます。
- **安全な動的解決と保護機構**
  - **Snapdragon 専用ガード**：Qualcomm / Snapdragon 以外の端末では自動的に介入をスキップします。
  - **動的バイナリスキャン＆DexKit**：ネイティブ側はハードコードオフセットや Build ID に依存せず ARM64 命令パターンから動的解決、Java 側は標準名＋DexKit（世代管理永続キャッシュ付き・メインスレッド非ブロック）で解決します。
  - **CrashGuard**：起動直後の連続異常終了を検知すると自動でフックを停止し、アプリ内からワンタップで解除できます。

## 対応環境

- **端末**：Snapdragon 搭載 Samsung Galaxy（`arm64-v8a` 専用、実機検証：Galaxy S26 Ultra / SM8850）
- **OS**：Android 17（API 37）以降
- **フレームワーク**：libxposed API 102 対応の Vector（ネイティブモジュールフック対応）

## 導入方法

1. Releases から署名済み release APK をインストールします。
2. Vector で **Galaxy Codec Tools** を有効にし、適用範囲に以下を選択します：
   - **Bluetooth**（`com.android.bluetooth`）— 必須
   - **設定**（`com.android.settings`）— 開発者向けオプションの 8 コーデック一覧拡張を使う場合
3. Bluetooth を一度 OFF → ON（または再起動）し、アプリ内の「診断」タブでネイティブフックと Java フックが有効になっていることを確認します。

## ビルド

- 署名付きビルド時は環境変数 `GALAXY_CODEC_SIGNING_PROPERTIES` にリポジトリ外の署名プロパティファイルを指定します。

```bash
./gradlew -Pkotlin.incremental=false :app:testDebugUnitTest :app:lintRelease :app:assembleRelease
```

C++ 単体テスト（`ElfScannerTest` / `SinkCodecTest` / `AacLatmParserTest` / `AacSinkDecoderTest`）は `app/src/test/cpp` に配置しています。

## ライセンス

[MIT License](LICENSE)
