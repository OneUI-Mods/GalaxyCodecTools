# aptX Adaptive / aptX Lossless (QHS) Specifications & Constraints

[日本語](APTX_ADAPTIVE_LOSSLESS_SPECS.md) · English

This document summarizes the behavior, constraints, and real-device ADSP measurements (Galaxy S26 Ultra `SM-S948Q` / WCN7881 + EarFun Air Pro 4) for **aptX Adaptive / aptX Lossless (QHS)** in Galaxy Codec Tools (`v0.3.21`+) and the Companion module (`v0.3.20`+).

---

## 1. Per-Sample-Rate Capabilities & Limits

| Sample Rate | Encoder Path | aptX Lossless | QHS Effect | Low Latency (LL / ULL) | Notes |
|---|---|---|---|---|---|
| **44.1 kHz / 24-bit** | **R2.2 / R3** | **Supported (only rate)** | **Up to Lv.5 (State 12 / 968 B)** | No (HQ only) | **Dedicated aptX Lossless rate.** Reaches true Lossless with QHS ON, non-2.4 GHz Wi-Fi, and strong RF |
| **48.0 kHz / 24-bit** | **R2.1** | No | Lossy HQ / LL | **Supported (only rate)** | **Dedicated Low-Latency (LL / ULL) rate** |
| **96.0 kHz / 24-bit** | **R2.1 (96 kHz)** | No | **Up to Lv.5 (650 kbps)** | No (HQ only) | Lossy Hi-Res. QHS raises max bitrate from 340–420 kbps (BR/EDR) up to **650 kbps** |

- The ADSP always receives **24-bit PCM** across all rates (16-bit audio has zeroed lower 8 bits and is encoded losslessly at 44.1 kHz).
- The Lossless feature bit (`0x10`) in AVDTP / HAL configuration is enabled **only at 44.1 kHz with R2.2 active**. Switching to 48 kHz or 96 kHz automatically switches to the lossy R2.1 path.

---

## 2. Wi-Fi Band Constraint (2.4 GHz Coexistence Cap)

**Merely being connected to 2.4 GHz Wi-Fi—even when idle and at close range—triggers Bluetooth coexistence (`Wi-fi 2.4GHz = 1` in ADSP) and caps `br_level` at `3`.**

| Condition (Close Range, QHS ON) | ADSP `Wi-fi 2.4GHz` | Max `br_level` | 44.1 kHz Behavior | 96 kHz Behavior |
|---|---|---|---|---|
| **5 GHz / 6 GHz Wi-Fi (or Wi-Fi OFF)** | `0` (inactive) | **Level 5** | **Lossless (State 12 · 968 B / 960 B)** | **650 kbps** (1,920 B) |
| **2.4 GHz Wi-Fi Connected** | `1` (active) | **Level 3** | **Capped at `STATE_ENCLEVEL_3` (768 B / 760 B)** | **Capped at 460 kbps** (1,920 B) |

- **5 GHz / 6 GHz Wi-Fi (or Wi-Fi OFF) is required** to achieve full QHS performance (44.1 kHz Lossless or 96 kHz 650 kbps).

---

## 3. With vs. Without QHS (Qualcomm High Speed Link)

| Mode | Max `br_level` | 44.1 kHz Lossless | Max 96 kHz Bitrate |
|---|---|---|---|
| **QHS OFF (Stock BT NVM / BR-EDR only)** | **Level 3** | Unavailable | 340–420 kbps |
| **QHS ON (BT NVM Overlay Active)** | **Level 5** | **Available (State 12)** | **650 kbps** |

- Both the phone (QHS enabled + full reboot) and the receiver (Snapdragon Sound / R2.2 Lossless & QHS capable) must support QHS.
- On the **Galaxy S25 / S25 Ultra (WCN7850 / Hamilton)**, the patcher accepts the stock value `0x02` in the first byte of BT NVM Tag 161. With QHS enabled, the stock Bluetooth controller firmware may cause brief audio dropouts during level changes. If this bothers you, **turn QHS off and perform a full reboot** to restore the stock BT NVM settings. The module never substitutes firmware from another vendor.

---

## 4. Bluetooth Level vs. Encoder Level

The ADSP tracks two separate levels:

1. **Bluetooth Level (`br_level` / `rfLevelCap`, 1–5)**
   - The **maximum allowed link tier** reported by the Bluetooth controller based on RSSI and 2.4 GHz Wi-Fi coexistence.
2. **Encoder Level (State / Bitrate)**
   - The **actual encoding tier** chosen by the ADSP encoder within that cap:
   - **44.1 kHz (R2.2 / R3)**: `STATE_ENCLEVEL_2` → `STATE_ENCLEVEL_3` (768 B / 760 B) → Level 4 → **`State 12 / STATE_ENCLEVEL_5_LOSSLESS` (968 B / 960 B)**
   - **96 kHz (R2.1)**: `br_level 2` = **284 kbps** (1,520 B) / `br_level 3` = **460 kbps** (1,920 B) / `br_level 5` = **650 kbps** (1,920 B)

### Real-Device ADSP Measurements (SM-S948Q + EarFun Air Pro 4)

| Scenario | Wi-Fi 2.4 GHz | QHS | `br_level` / `rfLevelCap` | Encoder State / Bitrate | RSSI | ADSP Errors |
|---|---|---|---|---|---|---|
| 44.1 kHz × 6 GHz Wi-Fi (25 s, moving) | `0` | `1` | **5** | **Lossless (State 12 · 968 B / 960 B)** | -36 to -81 dBm | 0 |
| 44.1 kHz × 2.4 GHz Wi-Fi (idle, close) | `1` | `1` | **3** | **`STATE_ENCLEVEL_3` (768 B / 760 B)** | -38 to -42 dBm | 0 |
| 44.1 kHz × 2.4 GHz Wi-Fi (51.6 Mbps load + distance) | `1` | `1` | **3 → 2 → 1 → 2** | **`STATE_ENCLEVEL_3 → STATE_ENCLEVEL_2`** | -38 to -83 dBm | 0 |
| 96 kHz × 6 GHz Wi-Fi (close) | `0` | `1` | **5** | **R2.1 HQ · 650 kbps** (1,920 B) | -42 to -49 dBm | 0 |
| 96 kHz × 2.4 GHz Wi-Fi (35.8 Mbps load, close) | `1` | `1` | **3** | **R2.1 HQ · 460 kbps** (1,920 B) | -36 to -43 dBm | 0 |
| 96 kHz × 6 GHz Wi-Fi (mid-range) | `0` | `1` | **2** | **R2.1 HQ · 284 kbps** (1,520 B) | -54 to -86 dBm | 0 |

- Under normal RF degradation or 2.4 GHz Wi-Fi load, the encoder scales down and recovers smoothly with zero ADSP errors or dropouts.
- Severe sudden physical shielding (e.g., completely cupping both earbuds with both hands) can cause an RF drop before scaling reacts.

---

## 5. Galaxy Codec Tools Rules & Safety Guarantees

### Automatic Sample Rate Priority
1. **Manual Developer Options selection** (44.1 / 48 / 96 kHz) always takes highest priority.
2. **Low-Latency Mode (LL / ULL) enabled** prefers **48 kHz**.
3. Otherwise (System Default), when **QHS is active and the peer advertises R2.2 Lossless**, **44.1 kHz** is preferred automatically.
4. In all other cases, automatic selection tries **48 kHz → 96 kHz → 44.1 kHz**.

### Live Sample Rate Switching (`v0.3.21`+)
- Switching between `44.1 kHz ↔ 48.0 kHz ↔ 96.0 kHz` (or System Default) in Developer Options during playback properly triggers AVDTP reconfiguration and ADSP offload restart without muting audio.

### QHS Toggle & Fallback Safety
- Off by default (opt-in); requires a **full reboot** to enable or disable.
- Uses an in-memory overlay only—**physical partitions and signed firmware are never modified** (temproot-safe).
- Automatically disables QHS and restores stock settings on incompatible/signed NVM files, OTA build changes, incomplete boot, or Bluetooth HAL crash/restart loops.

### Live ADSP Capture (**Diagnostics** tab)
- Runs strictly on demand for 3 seconds via root (`diag_mdlog`) with no background service, reporting live `QHS`, `br_level`, encoder level/bitrate, RSSI, and 2.4 GHz Wi-Fi status.

### Unsupported Features
- Legacy TWS+ (dual-link) and mono-only devices
- Software encoding (ADSP hardware offload only)
- aptX Adaptive reception as an A2DP Sink
- aptX Voice (super-wideband HFP calls)

---

## 6. References & Credits

Thanks to **EmilyTsum** and **lukemarshburn** — referencing the following repositories for how to replace BT NVM made QHS support possible:

- [EmilyTsum/Shizuka](https://github.com/EmilyTsum/Shizuka)
- [EmilyTsum/shizuka-galaxy](https://github.com/EmilyTsum/shizuka-galaxy)
- [lukemarshburn/Shizuka](https://github.com/lukemarshburn/Shizuka)
