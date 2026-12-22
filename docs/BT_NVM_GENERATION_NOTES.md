# Galaxy 各世代の BT NVM パラメータ比較メモ

Galaxy S23〜S26 世代の Snapdragon 搭載モデルと Qualcomm 公式 `linux-firmware` の BT NVM（TLV 形式）を比較した。S24〜S25 世代（`HAMILTON_C.2.0.1` 系）だけに、S23・S26 世代および Qualcomm 公式とは異なるパラメータ値が見られた。

## 比較表

| 機種 | チップ / NVM | FW ブランチ | Tag 161 `[0]` | Tag 162 `[0]` | Tag 162 `[40..47]` | Tag 155 `[14]` | Tag 62 `[16..17]` |
|---|---|---|---:|---:|---|---:|---|
| Galaxy S23 Ultra (`dm3q`) | WCN7850 (`hmtnv20.b21/.bin`) | `HAMILTON_C.2.0.0-00649` | `0x02` | `0x00` | `ff ff 4f 0c 00 00 00 00` | `0xff` | `14 50` |
| Galaxy S24 Ultra (`e3q`) | WCN7850 (`hmtnv20.b20/.b39/.b3c`) | `HAMILTON_C.2.0.1-00314` | `0x02` | `0x00` | `ff ff 5f 00 00 00 00 00` | `0x06` | `8c 3c` |
| Galaxy Z Fold 6 (`q6q`) | WCN7850 (`hmtnv20.b20/.b39/.b3c`) | `HAMILTON_C.2.0.1-00314` | `0x02` | `0x00` | `ff ff 5f 00 00 00 00 00` | `0x06` | `8c 3c` |
| Galaxy S25 / S25 Ultra (`pa1q`/`pa3q`) | WCN7850 (`hmtnv20.b20/.b39/.b3c`) | `HAMILTON_C.2.0.1-00353` | `0x02` | `0x00` | `ff ff 5f 00 00 00 00 00` | `0x06` | `8c 3c` |
| Galaxy S26 Ultra (`m3q`) | WCN7881 (`gngbtnv20.b3f`) | `GANGES` | `0x00` | `0x00` | `ff ff 4f 0c 40 00 00 00` | — | `00 54` |
| Qualcomm 公式 WCN7850 (`linux-firmware`) | WCN7850 (`hmtnv20.bin/.b*`) | `HAMILTON.2.0.1-00349` | `0x03` | `0x01` | `ff ff 4f 0c 88 00 00 00` | `0xff` | `00 54` |
| Qualcomm 公式 WCN6855 (`linux-firmware`) | WCN6855 (`hpnv21.*`) | — | — | — | `ff ff 4f 00 00 00 00 00` | — | — |

## 主な差異

- **Tag 162 `[42]`** は S24 Ultra・Z Fold 6・S25 / S25 Ultra（`HAMILTON_C.2.0.1` 系）のみ `0x5f`（bit 4 = `1`）で、S23 Ultra・S26 Ultra・Qualcomm 公式の WCN6855 と WCN7850 はすべて `0x4f` だった。
- **Tag 162 `[43..44]`** は `HAMILTON_C.2.0.1` 系で `00 00` だった。S23 Ultra・Qualcomm 公式 WCN7850・S26 Ultra はいずれも `[43]` が `0x0c` で、`[44]` はそれぞれ `0x00`、`0x88`、`0x40` だった。
- **その他の共通差異** として、`HAMILTON_C.2.0.1` 系では Tag 155 `[14]` が `0x06`、Tag 62 `[16..17]` が `8c 3c` で共通していた。Tag 162 `[48..73]` の閾値テーブル（`uint16` × 13）は全世代で同一だった。

## 補足

`.tlv` ファームウェアにはチップ内蔵マスク ROM に対する RAM パッチの差分のみが含まれるため、バイナリ比較だけでは Tag 162 `[40..47]` の各ビットの厳密な仕様や動作との直接的な因果関係は確定できない。
