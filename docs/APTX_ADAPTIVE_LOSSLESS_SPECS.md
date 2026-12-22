# aptX Adaptive / aptX Lossless（QHS）仕様・制約まとめ

日本語 · [English](APTX_ADAPTIVE_LOSSLESS_SPECS.en.md)

Galaxy Codec Tools（`v0.3.21` 以降）および Companion モジュール（`v0.3.20` 以降）における **aptX Adaptive / aptX Lossless（QHS）** の仕様・制約・実機（Galaxy S26 Ultra `SM-S948Q` / WCN7881 ＋ EarFun Air Pro 4）での ADSP 検証結果をまとめたドキュメントです。

---

## 1. サンプルレート別の仕様と制限

| サンプルレート | エンコーダー経路 | aptX Lossless | QHS の効果 | 低遅延（LL / ULL） | 特徴 |
|---|---|---|---|---|---|
| **44.1 kHz / 24-bit** | **R2.2 / R3** | **対応（唯一）** | **最大 Lv.5（State 12 / 968 B）** | 不可（自動で HQ） | **aptX Lossless 専用レート**。QHS 有効・非 2.4 GHz Wi-Fi・良好電波で真の Lossless 到達 |
| **48.0 kHz / 24-bit** | **R2.1** | 非対応 | 非可逆 HQ / LL 動作 | **対応（唯一）** | **低遅延モード（LL / ULL）専用レート** |
| **96.0 kHz / 24-bit** | **R2.1（96 kHz）** | 非対応 | **最大 Lv.5（650 kbps）** | 不可（自動で HQ） | 非可逆ハイレゾ。QHS 有効で BR/EDR 時（340〜420 kbps）から **650 kbps** まで拡張 |

- ADSP への入力は全レートで **24-bit PCM 固定**です（下位 8 bit が 0 の音声は 16-bit 音源として判別され、44.1 kHz では Lossless 化されます）。
- AVDTP / HAL 構成で Lossless 機能ビット（`0x10`）が有効になるのは **44.1 kHz かつ R2.2 有効時のみ**です。48 kHz や 96 kHz に切り替えると自動で非可逆（R2.1）経路へ切り替わります。

---

## 2. Wi-Fi 帯域（2.4 GHz 共存制御）の制約

**2.4 GHz Wi-Fi に接続しているだけで、通信していないアイドル状態・至近距離でも Bluetooth の共存制御（ADSP 側 `Wi-fi 2.4GHz = 1`）が働き、`br_level` の上限が `3` にキャップされます。**

| 条件（至近距離・QHS 有効） | Wi-Fi 2.4 GHz 認識 | `br_level` 上限 | 44.1 kHz の挙動 | 96 kHz の挙動 |
|---|---|---|---|---|
| **5 GHz / 6 GHz Wi-Fi（または Wi-Fi オフ）** | 無効 (`0`) | **Level 5** | **Lossless（State 12・968 B / 960 B）** | **650 kbps**（1,920 B） |
| **2.4 GHz Wi-Fi 接続中** | 有効 (`1`) | **Level 3** | **`STATE_ENCLEVEL_3`（768 B / 760 B）止まり** | **460 kbps**（1,920 B）止まり |

- **aptX Lossless（44.1 kHz）および 96 kHz 650 kbps のフル性能を使うには、5 GHz / 6 GHz Wi-Fi（または Wi-Fi オフ）が必須**です。

---

## 3. QHS（Qualcomm High Speed Link）の有無による違い

| 状態 | `br_level` 上限 | 44.1 kHz Lossless | 96 kHz 最大ビットレート |
|---|---|---|---|
| **QHS 無効（純正 BT NVM / BR-EDR のみ）** | **Level 3** | 不可 | 340〜420 kbps |
| **QHS 有効（BT NVM オーバーレイ適用）** | **Level 5** | **可能（State 12）** | **650 kbps** |

- QHS を機能させるには、**端末側（QHS 有効化＋通常再起動）** と **イヤホン側（Snapdragon Sound / R2.2 Lossless・QHS 対応）** の両方が対応している必要があります。
- **Galaxy S25 / S25 Ultra（WCN7850 / Hamilton）** の BT NVM では、Tag 161 の先頭バイトの純正値 `0x02` にも対応しています。純正 Bluetooth コントローラファームウェアでは、QHS 有効時にレベルが変わると音が途切れる場合があります。気になる場合は **QHS をオフにして通常再起動**すると、純正の BT NVM 設定に戻ります。他社のファームウェアへの差し替えは行いません。

---

## 4. 「Bluetooth レベル」と「エンコーダーレベル」の違い

ADSP 内部では以下の 2 つのレベルが別々に動作します。

1. **Bluetooth レベル（`br_level` / `rfLevelCap`：1〜5）**
   - Bluetooth コントローラが電波強度（RSSI）や 2.4 GHz Wi-Fi 共存状況から決定する **「使ってよい帯域の上限」**。
2. **エンコーダーレベル（ステート／ビットレート）**
   - ADSP エンコーダーが上記上限の範囲内で実際に選んでいる **「符号化品質の段階」**。
   - **44.1 kHz（R2.2 / R3）**: `STATE_ENCLEVEL_2` → `STATE_ENCLEVEL_3`（768 B / 760 B）→ Level 4 → **`State 12 / STATE_ENCLEVEL_5_LOSSLESS`（968 B / 960 B）**
   - **96 kHz（R2.1）**: `br_level 2` = **284 kbps**（1,520 B） / `br_level 3` = **460 kbps**（1,920 B） / `br_level 5` = **650 kbps**（1,920 B）

### 実機 ADSP 検証データ（SM-S948Q ＋ EarFun Air Pro 4）

| 検証条件 | Wi-Fi 2.4 GHz | QHS | `br_level` / `rfLevelCap` | エンコーダー状態 / ビットレート | RSSI | ADSP エラー |
|---|---|---|---|---|---|---|
| 44.1 kHz × 6 GHz Wi-Fi（移動あり・25 秒） | `0` | `1` | **5** | **Lossless（State 12・968 B / 960 B）** | -36〜-81 dBm | 0 件 |
| 44.1 kHz × 2.4 GHz Wi-Fi（アイドル・至近距離） | `1` | `1` | **3** | **`STATE_ENCLEVEL_3`（768 B / 760 B）** | -38〜-42 dBm | 0 件 |
| 44.1 kHz × 2.4 GHz Wi-Fi（51.6 Mbps 負荷＋距離低下） | `1` | `1` | **3 → 2 → 1 → 2** | **`STATE_ENCLEVEL_3 → STATE_ENCLEVEL_2`** | -38〜-83 dBm | 0 件 |
| 96 kHz × 6 GHz Wi-Fi（至近距離） | `0` | `1` | **5** | **R2.1 HQ・650 kbps**（1,920 B） | -42〜-49 dBm | 0 件 |
| 96 kHz × 2.4 GHz Wi-Fi（35.8 Mbps 負荷・至近距離） | `1` | `1` | **3** | **R2.1 HQ・460 kbps**（1,920 B） | -36〜-43 dBm | 0 件 |
| 96 kHz × 6 GHz Wi-Fi（中距離） | `0` | `1` | **2** | **R2.1 HQ・284 kbps**（1,520 B） | -54〜-86 dBm | 0 件 |

- 電波悪化や 2.4 GHz 負荷時は、音切れや ADSP エラーを起こさず自動でレベル降下・復帰します。
- ただし、両手でイヤホンを完全に塞ぐような急激な物理遮蔽はレベル遷移より先に RF 断（片耳途切れ等）を起こす場合があります。

---

## 5. Galaxy Codec Tools の優先順位・運用ルール

### サンプルレート自動選択の優先順位
1. **開発者向けオプションでの明示指定**（44.1 / 48 / 96 kHz）が最優先
2. **低遅延モード（LL / ULL）オン時**は **48 kHz** を優先
3. 上記がデフォルト（自動）かつ **QHS 有効＋Lossless 対応イヤホン接続時**に限り、自動で **44.1 kHz（Lossless）** を優先
4. それ以外の通常自動選択は **48 kHz → 96 kHz → 44.1 kHz** の順

### 再生中のサンプルレート切替（`v0.3.21` 以降）
- 開発者向けオプションから `44.1 kHz ↔ 48.0 kHz ↔ 96.0 kHz`（およびシステム選択）を切り替えた際、AVDTP 再構成と ADSP オフロード再起動が正しく実行され、無音にならず即時反映されます。

### QHS スイッチの安全性・反映ルール
- 初期設定は **オフ**（オプトイン）です。オン／オフの反映には **通常再起動** が必要です。
- 物理パーティションや署名済みファームウェアは書き換えず、起動時オーバーレイのみで適用します（temproot 環境でも安全）。
- 非対応ファーム（署名付き・余剰バイトあり・未知の TLV 構造）・OTA 更新・起動未完了・Bluetooth HAL の異常再起動を検出した場合は、自動でオフに戻して純正設定へフォールバックします。

### ADSP ライブ計測（「診断」タブ）
- 常駐せず、ボタンを押したときだけ 3 秒間 root 権限（`diag_mdlog`）で計測し、`QHS`・`br_level`・エンコーダーレベル／ビットレート・RSSI・2.4 GHz Wi-Fi 状態を表示します。

### その他の非対応項目
- TWS+（左右独立 2 リンク）およびモノラル専用機器
- ソフトウェアエンコード（ADSP ハードウェアオフロード専用）
- A2DP Sink（受信側）としての aptX Adaptive
- aptX Voice（通話時の SWB）

---

## 6. 出典・謝辞

以下のリポジトリから BT NVM の置き換え方法を参考にしたことで、QHS に対応できました。**EmilyTsum 氏**・**lukemarshburn 氏**に感謝します。

- [EmilyTsum/Shizuka](https://github.com/EmilyTsum/Shizuka)
- [EmilyTsum/shizuka-galaxy](https://github.com/EmilyTsum/shizuka-galaxy)
- [lukemarshburn/Shizuka](https://github.com/lukemarshburn/Shizuka)
