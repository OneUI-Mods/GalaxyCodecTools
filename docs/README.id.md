# Galaxy Codec Tools

[日本語](../README.md) | [English](../README.en.md) | [한국어](README.ko.md) | [简体中文](README.zh-CN.md) | [繁體中文](README.zh-TW.md) | [Русский](README.ru.md) | [Português (BR)](README.pt-BR.md) | **Bahasa Indonesia** | [Türkçe](README.tr.md) | [Español](README.es.md)

**Rilis terbaru `v0.3.42`**

Modul Vector (Xposed) untuk perangkat Samsung Galaxy bertenaga Snapdragon yang membuka kunci dan memperluas codec audio Bluetooth yang dibatasi, sekaligus menambahkan mode penerima.  
Gunakan **aptX HD, aptX Adaptive, aptX Lossless, LHDC v5, Opus, dan SBC XQ**, atau ubah Galaxy Anda menjadi **penerima audio Bluetooth (A2DP Sink)**.

---

## Fitur Utama

- **Buka kunci codec Bluetooth yang dibatasi**: Mengaktifkan **aptX HD**, **LHDC v5**, dan **Opus (A2DP)** berdampingan dengan codec bawaan **SBC / AAC / aptX / LDAC / SSC**.
- **Tab Kontrol audio (Audio Control — peralihan langsung di dalam aplikasi)**: Pantau dan ubah secara real-time codec A2DP yang sedang terhubung, sample rate, kedalaman bit, mode saluran, kualitas LDAC, bitrate LHDC v5, SBC XQ, dan mode latensi rendah (LL / ULL), serta ON/OFF LE Audio per perangkat, profil/konfigurasi output, dan mode game langsung di dalam aplikasi tanpa perlu bolak-balik ke Opsi Pengembang (tersinkronisasi dua arah dengan pengaturan OS).
- **Peningkatan LHDC v5 (patch runtime Android 17 / One UI 9 & pemilih bitrate)**:
  - Secara otomatis menerapkan patch runtime yang aman berbasis verifikasi pola instruksi ARM64 (pemeriksaan overflow, konfigurasi codec SEH, dan penanganan antrean dual-audio) untuk memperbaiki kegagalan pemutaran dan crash pada encoder LHDC v5 bawaan Samsung di Android 17 / One UI 9.
  - Pilih **bitrate LHDC v5** langsung dari tab **Kontrol audio** (Audio Control): **Otomatis (Auto) / 500 kbps / 900 kbps / 1000 kbps** (perangkat penerima dapat membatasi bitrate efektif).
- **Ekspansi SBC XQ (Dual Channel hingga batas EDR 3M)**:
  - Memperluas SBC standar (maksimal 328 kbps) pada perangkat yang mendukung Dual Channel hingga **618 kbps pada 44,1 kHz (bitpool 53)** dan **648 kbps pada 48 kHz (bitpool 51)**.
  - Pilih antara **Mati**, **Otomatis (direkomendasikan — bitpool tertinggi yang didukung dalam batas EDR 3M)**, **EDR 3M · Kualitas tertinggi (618 / 648 kbps)**, **EDR 3M · Stabil (552 / 600 kbps, bitpool 47)**, atau **EDR 2M · Stabil (453 / 492 kbps, bitpool 38)**.
  - **Peralihan langsung encoder standar (perangkat lunak AOSP) vs. offload Samsung**: Karena ADSP Samsung hanya mendukung Joint Stereo dan Mono untuk SBC, gerbang offload dinamis mengalihkan hanya SBC secara langsung antara encoder perangkat lunak AOSP dan offload Samsung — perubahan mode maupun ON/OFF (SBC standar ⇔ SBC XQ) langsung beralih seketika tanpa memulai ulang Bluetooth (OFF/ON), sambil tetap mempertahankan offload ADSP untuk codec lainnya (hanya pada lingkungan yang belum mendukung, banner sinkronisasi akan memberikan panduan). Patch Bluetooth Audio HAL dari Companion juga membuka pembatasan **Dual Channel (mode kanal) dan sample rate (44,1 / 48 kHz)**. Perangkat yang tidak mendukung, bitpool tidak mencukupi, atau konfigurasi yang ditolak akan otomatis kembali ke SBC standar.
- **aptX Adaptive & aptX Lossless (eksperimental)**: Pasang modul Companion bawaan untuk mengaktifkan **aptX Adaptive (44,1 / 48 / 96 kHz)** dan **aptX Lossless (QHS, 44,1 kHz)** menggunakan Snapdragon ADSP.
- **Stabilitas QHS / aptX Adaptive & pemulihan koneksi**:
  - Pelacakan respons konfigurasi A2DP Samsung dan logika percobaan ulang yang disempurnakan memungkinkan pemulihan otomatis saat negosiasi AVDTP aptX Adaptive gagal serta sinkronisasi status QHS yang akurat.
  - **Pemulihan fallback speaker untuk multipoint, koneksi pertama setelah reboot, dan peralihan SBC XQ**: Mendeteksi kegagalan pendaftaran output A2DP yang menyebabkan audio jatuh ke speaker ponsel (termasuk saat koneksi pertama setelah reboot, multipoint, perpindahan SBC XQ, dan panggilan VoIP) lalu secara otomatis memulihkan rute audio Bluetooth.
  - **Mulai ulang proses Bluetooth dari dalam aplikasi & banner sinkronisasi**: Menampilkan banner sinkronisasi saat pengaturan dan status Bluetooth aktif tidak selaras (seperti hook belum aktif atau lingkungan yang memerlukan mulai ulang untuk peralihan jalur encoder SBC), dan memungkinkan Anda memulai ulang `com.android.bluetooth` dalam satu ketukan (memerlukan root).
- **Offload perangkat keras ADSP & stabilisasi AVDTP**: Memperluas offload perangkat keras ADSP untuk **aptX HD**, **AAC**, dan **LDAC** demi konsumsi daya lebih rendah dan pemutaran yang stabil. Percobaan ulang otomatis generik terhadap penolakan konflik sementara pada AVDTP `SETCONFIG` mencegah fallback codec saat offload AAC maupun peralihan codec.
- **Prioritas codec & mode latensi rendah**: Pilih urutan bawaan, prioritas kualitas tinggi, prioritas latensi rendah, atau urutan kustom, ditambah mode Latensi Rendah (LL / ULL) opsional.
- **Peralihan cepat sample rate (kHz)**: Hook `system_server` berbasis peristiwa (nol wakeup saat idle) mencegah bisu (mute) dan fade-in yang tidak perlu saat perubahan konfigurasi A2DP. Pada perangkat yang didukung, patch Audio Policy Manager (APM) dari Companion semakin mempersingkat jeda sebelum audio kembali terdengar.
- **Peningkatan LE Audio (eksperimental)**: Menghapus pembatasan LE Audio Samsung pada earbud dual-mode pihak ketiga (Bluetooth Classic + LE Audio). Temukan ulang dan hubungkan dalam satu ketukan tanpa perlu memasangkan ulang.
  - **Profil pemutaran**: Pada earbud yang kompatibel, termasuk model stereo 2-ASE, prioritaskan kualitas audio (misalnya frame 155 byte) atau latensi rendah (frame 7,5 ms dan mode game). Bisu singkat lewat VCP mengurangi suara letupan saat berpindah mode.
  - **Auracast**: Memprioritaskan siaran berkualitas tinggi 48 kHz dan membuka asisten BASS agar Anda dapat memilih siaran langsung dari ponsel untuk earbud pihak ketiga yang kompatibel.
  - **Ekstensi vendor (eksperimental, opt-in)**: Mengaktifkan ekstensi **aptX Adaptive LE / aptX Lite**. Ponsel dan earbud sama-sama harus mendukung codec tersebut.
- **Panggilan HFP berkualitas tinggi (32 kHz SWB)**: Membuka kunci **HFP LC3-SWB** dan **aptX Voice** (Qualcomm SWB) pada headset yang kompatibel.
- **Kontrol panggilan & mikrofon (opt-in)**:
  - **Pertahankan pemutaran berkualitas tinggi saat panggilan aplikasi (VoIP)**: Mengurangi penurunan kualitas codec dan fallback ke speaker selama panggilan Discord, LINE, dan obrolan suara dalam game (termasuk aplikasi VoIP terintegrasi Telecom maupun sebelum pemutaran dimulai). Dengarkan melalui earbud lewat Bluetooth Classic (A2DP) atau LE Audio (48 kHz) dan gunakan mikrofon bawaan ponsel. Perutean audio otomatis kembali ke bawaan untuk panggilan seluler (termasuk panggilan masuk) dan headset kabel atau USB.
  - **Nonaktifkan mikrofon headset Bluetooth**: Memblokir input mikrofon Bluetooth untuk perekaman, pengenalan suara, dan VoIP sehingga memprioritaskan mikrofon bawaan ponsel. Mikrofon kabel/USB serta panggilan seluler biasa tidak terpengaruh.
- **Mode penerima Bluetooth (A2DP Sink)**: Terima streaming audio berkualitas tinggi **AAC / SBC / Opus** dari iPhone, Mac, atau perangkat Android lain ke Galaxy Anda tanpa menonaktifkan pemutaran earphone biasa.
- **Lokalisasi penuh 10 bahasa**: Tersedia dalam bahasa Inggris, Jepang, Korea, Mandarin Sederhana, Mandarin Tradisional, Rusia, Portugis (Brasil), Indonesia, Turki, dan Spanyol, lengkap dengan dukungan bahasa per aplikasi Android 13+ (`locales_config.xml`). Hook aplikasi Pengaturan untuk daftar Codec Audio Bluetooth di Opsi Pengembang juga melokalkan akhiran codec tidak didukung dalam semua 10 bahasa.
- **Pemeriksaan kompatibilitas & diagnostik langsung bawaan**: Periksa codec yang didukung di tab **Codec** dan pantau status hook aktif atau jalankan **Tangkapan ADSP langsung** 3 detik (QHS, level Bluetooth, level encoder / status Lossless) di tab **Diagnostik**.

---

## Codec yang Didukung

**A2DP**

| Codec | Kirim (Source) | Terima (Sink) | Offload ADSP | Persyaratan | Catatan |
|---|:---:|:---:|:---:|---|---|
| **aptX Lossless** | ✅ | — | Khusus | Companion + QHS AKTIF (umumnya aktif langsung tanpa reboot) | **Khusus 44,1 kHz.** Memerlukan Wi-Fi 5/6 GHz (atau Wi-Fi MATI) dan headset kompatibel |
| **aptX Adaptive** | ✅ | — | Khusus | Companion (umumnya aktif langsung tanpa reboot) | 44,1 / 48 / 96 kHz (24-bit). Latensi rendah (LL/ULL) hanya pada 48 kHz |
| **aptX HD** | ✅ | — | ✅ | Aplikasi saja | Mendukung offload SW dan HW |
| **LHDC v5** | ✅ | — | — | Aplikasi saja | Membuka encoder bawaan. Termasuk patch runtime Android 17 / One UI 9 & pemilih bitrate (Auto / 500 / 900 / 1000 kbps) |
| **Opus (A2DP)** | ✅ | ✅ | — | Aplikasi saja | Didukung untuk pengiriman dan penerimaan |
| **LDAC** | ✅ (bawaan) | — | ✅ (opsional) | Aplikasi saja (\*) | \*Companion disarankan untuk semua mode kualitas (offload mati secara default) |
| **AAC** | ✅ (bawaan) | ✅ | ✅ | Aplikasi saja | Mendukung penerimaan kualitas tinggi dari iPhone / Mac |
| **SBC XQ** | ✅ (opt-in) | — | — (AOSP SW) | Aplikasi saja (peralihan langsung) | Dual Channel hingga 618 / 648 kbps (44,1 / 48 kHz); dapat dialihkan dengan SBC standar |
| **aptX / SBC / SSC** | ✅ (bawaan) | Hanya SBC ✅ | ✅ (bawaan) | Aplikasi saja | Codec bawaan tetap tersedia sepenuhnya |

- Codec yang dibuka juga muncul di tab **Kontrol audio** dan Opsi Pengembang (**Codec Audio Bluetooth**), serta sample rate (44,1 / 48 / 96 kHz) dapat diganti langsung saat pemutaran berlangsung.
- Untuk perilaku mendetail, batasan, dan data pengukuran ADSP perangkat nyata dari aptX Adaptive / Lossless, lihat [aptX Adaptive / Lossless (QHS) Specifications & Constraints](APTX_ADAPTIVE_LOSSLESS_SPECS.en.md).

**LE Audio / HFP**

| Jenis | Codec / Fitur | Sample Rate | Pemrosesan | Catatan |
|---|---|---|---|---|
| LE Audio | **LC3** | 16 / 24 / 32 / 48 kHz | ADSP | Codec bawaan dengan profil Kualitas tinggi dan Latensi rendah |
| LE Audio | **Opus / Opus Hi-Res** | 48 / 96 kHz | ADSP | Opt-in. Memerlukan dukungan di ponsel dan earbud |
| LE Audio | **Auracast** | 24 / 48 kHz | ADSP | Memprioritaskan siaran 48 kHz. Pilih siaran untuk earbud pihak ketiga dengan dukungan BASS |
| LE Audio | **aptX Adaptive LE / aptX Lite** | 48 / 96 kHz | HAL / ADSP | Eksperimental, opt-in. Memerlukan dukungan dari Bluetooth HAL ponsel dan earbud |
| HFP | **HFP LC3-SWB** | 32 kHz | ADSP / Pengontrol | Mengaktifkan LC3-SWB pada headset kompatibel meski belum diatur atau dinonaktifkan |
| HFP | **aptX Voice** | 32 kHz | ADSP | Qualcomm SWB. Tetap aktif saat pengenalan suara dimulai |

---

## Persyaratan

| Item | Persyaratan |
|---|---|
| **Perangkat** | **Samsung Galaxy bertenaga Snapdragon** (`arm64-v8a`), termasuk seri Galaxy S23 / S24 / S25 / S26.<br>**Telah diuji di Galaxy S26 Ultra.** Ketersediaan fitur bervariasi tergantung model dan versi OS.<br>※ **Model Exynos / MediaTek tidak didukung** (dilewati otomatis) |
| **OS** | Android 14–17+ (One UI 6.1–9+) |
| **Wajib** | **Vector** (libxposed API 102 dengan dukungan hook modul native) |
| **Opsional** | **Root (KernelSU / APatch / Magisk)** diperlukan untuk memasang Companion (termasuk patch APM, aptX Adaptive / Lossless, dan patch BT Audio HAL), memulai ulang proses Bluetooth dari dalam aplikasi, atau menjalankan tangkapan ADSP langsung. Sebagian konfigurasi juga memerlukan metamodul mount seperti Hybrid Mount. |

---

## Mulai Cepat

1. Pasang APK bertanda tangan dari [OneUI Mods Manager](https://github.com/OneUI-Mods/OneUIModsManager) atau [Releases](https://github.com/OneUI-Mods/GalaxyCodecTools/releases).
2. Aktifkan **Galaxy Codec Tools** di **Vector** dan pilih cakupan (scope):
   - **Bluetooth** (`com.android.bluetooth`) — **Wajib**
   - **Pengaturan** (`com.android.settings`) — Direkomendasikan (untuk daftar codec di Opsi Pengembang)
   - **Kerangka Kerja Sistem** (`system`) — Mengaktifkan hook `system_server` untuk peralihan cepat sample rate, pemulihan fallback speaker, serta kontrol panggilan & mikrofon (pemutaran VoIP berkualitas tinggi / nonaktifkan mikrofon Bluetooth). Reboot setelah mengaktifkannya.
3. Matikan lalu nyalakan kembali Bluetooth (atau gunakan **Mulai ulang proses Bluetooth** di aplikasi / reboot), lalu buka **Diagnostik** di aplikasi untuk memastikan hook sudah aktif.

---

## Menggunakan Companion (Opsional)

1. Di tab **Pengaturan** aplikasi pada bagian **aptX Adaptive (R2.1 / R2.2)**, ketuk **Pasang modul bawaan** dan berikan izin root.
2. Companion umumnya **diterapkan langsung di tempat dengan 0 kali reboot perangkat** (tanpa perlu reboot penuh maupun soft reboot) berkat `mount --bind` serta mulai ulang otomatis Audio HAL, `audioserver`, dan proses Bluetooth (reboot hanya akan dipandu pada lingkungan yang tidak dapat menerapkan secara langsung).
   - Patch APM untuk peralihan cepat juga diterapkan pada perangkat yang didukung. Periksa `apm_fast_switch` di bawah `[Snapshot]` dalam laporan diagnostik untuk melihat statusnya.
3. Untuk menggunakan aptX Adaptive, aktifkan **aptX Adaptive (R2.1 / R2.2)** lalu sambungkan headphone yang kompatibel (sambungkan ulang bila sudah terhubung).
4. Untuk mencoba **aptX Lossless (QHS, eksperimental)**, aktifkan **aptX Lossless** di layar yang sama — QHS juga **diterapkan langsung di tempat tanpa perlu reboot** melalui `mount --bind` dan mulai ulang otomatis Audio HAL / `audioserver` / Bluetooth (reboot hanya dipandu apabila penerapan langsung tidak tersedia di lingkungan Anda).
   - **Partisi sistem fisik maupun firmware bertanda tangan sama sekali tidak diubah.** Semuanya berjalan melalui sistem overlay di memori sehingga nyaman dan aman bahkan pada lingkungan **temproot** (mematikannya atau melakukan reboot akan mengembalikan pengaturan bawaan).
   - Saat memutar musik, buka **Diagnostik** lalu ketuk **Tangkap data ADSP langsung (3 dtk)** untuk melihat status QHS, level Bluetooth, dan status encoder Lossless secara langsung.

---

## Perlu Diketahui

- **Gunakan Wi-Fi 5 GHz / 6 GHz (atau matikan Wi-Fi) untuk aptX Lossless / bitrate tinggi 96 kHz**: Tetap terhubung ke Wi-Fi 2,4 GHz mengaktifkan koeksistensi Bluetooth dan membatasi level tautan, sehingga menghalangi Lossless dan membatasi bitrate 96 kHz.
- **Mode Latensi Rendah (LL / ULL) hanya bekerja pada 48 kHz**: 44,1 kHz (Lossless) dan 96 kHz otomatis memakai mode HQ. Matikan jika audio sering terputus.
- **Mengalihkan SBC XQ**: Pada lingkungan yang mendukung gerbang offload dinamis, menyalakan/mematikan SBC XQ (SBC standar ⇔ SBC XQ) serta mengganti mode langsung diterapkan seketika tanpa memulai ulang Bluetooth (hanya pada lingkungan yang belum mendukung, banner sinkronisasi akan memandu untuk memulai ulang proses Bluetooth).
- **Batas slot penerima (A2DP Sink)**: Jika seluruh 8 codec pengirim (Source) diaktifkan, sisi penerima (Sink) hanya dapat mengiklankan **SBC + satu codec lainnya (default AAC)**. Nonaktifkan satu codec pengirim yang dibuka bila Anda ingin mengaktifkan AAC dan Opus sekaligus untuk penerimaan.
- **Pemecahan masalah**: Jika audio berhenti atau berperilaku tidak normal, matikan tombol terkait lalu mulai ulang proses Bluetooth, atau atur ulang perlindungan crash di **Diagnostik**. Menghapus modul dan melakukan reboot selalu mengembalikan perilaku bawaan pabrik.

---

<details>
<summary><strong>Detail Teknis, Pengaman & Panduan Build (Pengembang)</strong></summary>

### Arsitektur & Keamanan
- **Pemindaian Biner Dinamis & DexKit**: Menemukan target hook di `libbluetooth_jni.so` melalui pencocokan pola instruksi ARM64 dan DexKit (dengan cache persisten berversi) tanpa bergantung pada offset statis atau Build ID.
- **Patch Runtime LHDC v5**: Mencocokkan pola encoder LHDC v5 dan jalur terkait di `libbluetooth_jni.so`, lalu melewati penerapan jika ditemukan ketidakcocokan atau konflik demi memperbaiki masalah pemutaran Android 17 / One UI 9 secara aman.
- **Pengaman Khusus Snapdragon**: Secara otomatis melewati hook pada perangkat non-Qualcomm.
- **CrashGuard**: Menjeda hook yang terdampak setelah crash berulang saat startup untuk mencegah crash loop.
- **Fallback QHS 4 Lapis**: Validasi ketat panjang TLV (menolak file bertanda tangan, byte berlebih, atau tag tidak dikenal), pelacakan build/hash OTA, penonaktifan otomatis jika boot tidak selesai, serta deteksi crash Bluetooth HAL dengan rollback otomatis.
- **SystemAudioSync Berbasis Peristiwa**: Hook `system_server` bekerja berdasarkan peristiwa dengan nol wakeup saat idle.
- **Manajemen Companion**: Mendeteksi modul Companion aktif yang kedaluwarsa saat aplikasi dibuka dan mengelola pemasangan/pembaruan lewat banner Pengaturan.
- **Ekspor Log Diagnostik**: Menyimpan hingga 400 peristiwa kronologis dengan alamat MAC disamarkan (`<MAC>`) untuk disimpan, dibagikan, atau disalin.
- **Tidak didukung**: TWS+ lama (dual-link), perangkat khusus mono, encoding perangkat lunak aptX Adaptive, aptX Adaptive sebagai A2DP Sink, dan LC3Q (hanya decoder ADSP, tanpa encoder untuk transmisi).

### Build & Pengujian
Proses build APK membangun dan menyertakan ZIP Companion dengan Android NDK. Jalankan `bash companion/build_companion.sh` untuk menghasilkan ZIP mandiri di `artifacts/`.  
Atur `GALAXY_CODEC_SIGNING_PROPERTIES` ke file properti penandatanganan eksternal untuk build rilis bertanda tangan.

```bash
./gradlew -Pkotlin.incremental=false :app:testDebugUnitTest :app:lintRelease :app:assembleRelease
```

Uji unit C++ native (`AptxAdaptiveCodecTest`, `AptxLlCodecTest`, `SbcXqCodecTest`, `Lhdcv5RuntimePatchTest`, `AvdtTransientRetryTest`, `ElfScannerTest`, `SinkCodecTest`, `AacLatmParserTest`, `AacSinkDecoderTest`) berada di `app/src/test/cpp`.

</details>

---

## Ucapan Terima Kasih & Kredit

- **Penggantian BT NVM & dukungan QHS**: Terima kasih kepada **EmilyTsum** dan **lukemarshburn** — merujuk repositori berikut tentang cara mengganti BT NVM memungkinkan hadirnya dukungan QHS:
  - [EmilyTsum/Shizuka](https://github.com/EmilyTsum/Shizuka)
  - [EmilyTsum/shizuka-galaxy](https://github.com/EmilyTsum/shizuka-galaxy)
  - [lukemarshburn/Shizuka](https://github.com/lukemarshburn/Shizuka)
- **Perbaikan Samsung LHDC v5 untuk Android 17 / One UI 9**: Terima kasih kepada **`@Fexture69`** yang telah memublikasikan rancangan perbaikan untuk encoder LHDC v5 Samsung.

---

## Lisensi & Tautan

- [MIT License](../LICENSE)
- [aptX Adaptive / Lossless (QHS) Specifications & Constraints](APTX_ADAPTIVE_LOSSLESS_SPECS.en.md)
- [OneUI Mods](https://github.com/OneUI-Mods)
- [OneUI Mods Manager](https://github.com/OneUI-Mods/OneUIModsManager)
- [Issues](https://github.com/OneUI-Mods/GalaxyCodecTools/issues)

## Dukung pengembangan

Jika proyek ini bermanfaat bagi Anda, Anda bisa mendukung pengembangannya melalui [GitHub Sponsors](https://github.com/sponsors/ryuya0124).

[![Dukung pengembangan](https://img.shields.io/badge/Sponsor-EA4AAA?style=for-the-badge&logo=githubsponsors&logoColor=white)](https://github.com/sponsors/ryuya0124)
