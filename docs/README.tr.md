# Galaxy Codec Tools

[日本語](../README.md) | [English](../README.en.md) | [한국어](README.ko.md) | [简体中文](README.zh-CN.md) | [繁體中文](README.zh-TW.md) | [Русский](README.ru.md) | [Português (BR)](README.pt-BR.md) | [Bahasa Indonesia](README.id.md) | **Türkçe** | [Español](README.es.md)

**Son sürüm `v0.3.42`**

Snapdragon işlemcili Samsung Galaxy cihazlarda kısıtlı Bluetooth ses kodeklerinin kilidini açan, genişleten ve alıcı modu ekleyen bir Vector (Xposed) modülüdür.  
**aptX HD, aptX Adaptive, aptX Lossless, LHDC v5, Opus ve SBC XQ** kodeklerini kullanın veya Galaxy cihazınızı bir **Bluetooth ses alıcısına (A2DP Sink)** dönüştürün.

---

## Neler Yapar

- **Kısıtlı Bluetooth kodeklerinin kilidini açar**: Stok **SBC / AAC / aptX / LDAC / SSC** kodeklerinin yanında **aptX HD**, **LHDC v5** ve **Opus (A2DP)** kodeklerini etkinleştirir.
- **Ses denetimleri (Audio Control) sekmesi (uygulama içi canlı geçiş)**: Geliştirici Seçenekleri'ne girip çıkmaya gerek kalmadan bağlı A2DP kodeğini, örnekleme hızını, bit derinliğini, kanal modunu, LDAC ses kalitesini, LHDC v5 bit hızını, SBC XQ'yu ve düşük gecikme modunu (LL / ULL); ayrıca cihaz bazlı LE Audio AÇIK/KAPALI durumunu, profil/çıkış yapılandırmasını ve oyun modunu uygulama içinden gerçek zamanlı olarak görüntüleyip değiştirebilirsiniz (işletim sistemi ayarlarıyla çift yönlü senkronize çalışır).
- **LHDC v5 geliştirmeleri (Android 17 / One UI 9 çalışma zamanı yaması ve bit hızı seçici)**:
  - Android 17 / One UI 9 üzerinde Samsung'un yerleşik LHDC v5 kodlayıcısında oluşan oynatma hatalarını ve çökmeleri gidermek için ARM64 komut deseni doğrulamasına dayalı güvenli çalışma zamanı yamalarını (taşma kontrolleri, SEH kodek yapılandırması ve çift ses kuyruğu işleme) otomatik olarak uygular.
  - **Ses denetimleri** (Audio Control) sekmesinden doğrudan **LHDC v5 bit hızını** seçebilirsiniz: **Otomatik (Auto) / 500 kbps / 900 kbps / 1000 kbps** (alıcı cihaz gerçek bit hızını sınırlayabilir).
- **SBC XQ genişletmesi (EDR 3M sınırına kadar Dual Channel)**:
  - Dual Channel destekli cihazlarda standart SBC'yi (en fazla 328 kbps) **44,1 kHz'de 618 kbps'ye (bitpool 53)** ve **48 kHz'de 648 kbps'ye (bitpool 51)** kadar genişletir.
  - **Kapalı**, **Otomatik (önerilen — EDR 3M dahilinde desteklenen en yüksek bitpool)**, **EDR 3M · En yüksek kalite (618 / 648 kbps)**, **EDR 3M · Kararlı (552 / 600 kbps, bitpool 47)** veya **EDR 2M · Kararlı (453 / 492 kbps, bitpool 38)** modlarından birini seçebilirsiniz.
  - **Standart (AOSP yazılım) ve Samsung offload kodlayıcı arasında canlı geçiş**: Samsung ADSP, SBC için yalnızca Joint Stereo ve Mono desteklediğinden, dinamik offload geçidi yalnızca SBC'yi AOSP yazılım kodlayıcısı ile Samsung stok offload arasında canlı olarak geçirir — Bluetooth'u yeniden başlatmaya (KAPAT/AÇ) gerek kalmadan mod değişiklikleri ve açma/kapama (standart SBC ⇔ SBC XQ) anında canlı olarak uygulanırken diğer tüm kodeklerin ADSP offload ayarları korunur (yalnızca desteklenmeyen ortamlarda senkronizasyon başlığıyla bilgilendirme yapılır). Companion'daki Bluetooth Audio HAL yaması ayrıca **Dual Channel (kanal modu) ve örnekleme hızı (44,1 / 48 kHz)** kısıtlamalarını da kaldırır. Desteklemeyen cihazlar, yetersiz bitpool veya reddedilen yapılandırmalar otomatik olarak standart SBC'ye geri döner.
- **aptX Adaptive ve aptX Lossless (deneysel)**: Dahili Companion modülünü kurarak Snapdragon ADSP tabanlı **aptX Adaptive (44,1 / 48 / 96 kHz)** ve **aptX Lossless (QHS, 44,1 kHz)** desteğini etkinleştirin.
- **QHS / aptX Adaptive kararlılığı ve bağlantı kurtarma**:
  - Geliştirilmiş Samsung A2DP yapılandırma yanıt takibi ve yeniden deneme mantığı, aptX Adaptive için AVDTP uzlaşma hatalarından otomatik kurtarmayı ve doğru QHS durum senkronizasyonunu sağlar.
  - **Çoklu bağlantı (multipoint), yeniden başlatma sonrası ilk bağlantı ve SBC XQ geçişinde hoparlöre düşme kurtarması**: A2DP çıkış kaydı başarısız olup sesin telefon hoparlörüne yönlendirildiği durumları (yeniden başlatma sonrası ilk bağlantı, multipoint bağlantılar, SBC XQ geçişleri ve VoIP aramaları dahil) algılar ve Bluetooth ses yönlendirmesini otomatik olarak geri yükler.
  - **Uygulama içi Bluetooth işlemini yeniden başlatma ve senkronizasyon başlığı**: Ayarlar ile canlı Bluetooth durumu arasında fark oluştuğunda (ör. etkin olmayan kancalar veya SBC kodlayıcı geçişi için yeniden başlatma gerektiren ortamlar) senkronizasyon başlığı gösterir ve `com.android.bluetooth` işlemini tek dokunuşla yeniden başlatmanızı sağlar (root gerekir).
- **ADSP donanım offload genişletmesi ve AVDTP kararlılığı**: Daha düşük güç tüketimi ve kararlı oynatma için **aptX HD**, **AAC** ve **LDAC** kodeklerinde ADSP donanım offload desteğini genişletir. AVDTP `SETCONFIG` üzerindeki geçici çakışma retlerine yönelik genel otomatik yeniden deneme mekanizması, AAC offload ve kodek geçişleri sırasında istenmeyen geri düşmeleri önler.
- **Kodek önceliği ve düşük gecikme modu**: Stok sıralama, yüksek kalite önceliği, düşük gecikme önceliği veya özel sıralama seçebilir; isteğe bağlı Düşük Gecikme (LL / ULL) modunu etkinleştirebilirsiniz.
- **Hızlı örnekleme hızı (kHz) geçişi**: Olay tabanlı `system_server` kancaları (boşta sıfır uyanma) A2DP yapılandırma değişiklikleri sırasında gereksiz sessize alma ve yumuşak geçişleri önler. Desteklenen cihazlarda Companion'ın Audio Policy Manager (APM) yaması sesin geri gelme süresini daha da kısaltır.
- **LE Audio geliştirmeleri (deneysel)**: Üçüncü taraf çift modlu kulaklıklardaki (Bluetooth Classic + LE Audio) Samsung LE Audio kısıtlamalarını kaldırır; yeniden eşleştirmeden tek dokunuşla yeniden keşfedip bağlanabilirsiniz.
  - **Oynatma profilleri**: 2-ASE stereo modeller dahil uyumlu kulaklıklarda ses kalitesi önceliği (ör. 155 bayt çerçeveler) veya düşük gecikme önceliği (7,5 ms çerçeveler ve oyun modu) seçebilirsiniz. Mod geçişlerinde kısa VCP sessize alma çıtırtı seslerini azaltır.
  - **Auracast**: Yüksek kaliteli 48 kHz yayınlara öncelik verir ve uyumlu üçüncü taraf kulaklıklar için telefonunuzdan yayın seçmenizi sağlayan BASS asistanının kilidini açar.
  - **Üretici uzantıları (deneysel, isteğe bağlı)**: **aptX Adaptive LE / aptX Lite** uzantılarını etkinleştirir. Hem telefonunuzun hem de kulaklığınızın ilgili kodeği desteklemesi gerekir.
- **Yüksek kaliteli HFP aramaları (32 kHz SWB)**: Uyumlu kulaklıklarda **HFP LC3-SWB** ve **aptX Voice** (Qualcomm SWB) desteğinin kilidini açar.
- **Arama ve mikrofon kontrolleri (isteğe bağlı)**:
  - **Uygulama aramalarında (VoIP) yüksek kaliteli oynatmayı koru**: Discord, LINE aramaları ve oyun içi sesli sohbet sırasında (Telecom entegreli ve oynatma öncesi VoIP uygulamaları dahil) kodek düşüşünü ve hoparlöre geçişi önler. Sesi Bluetooth Classic (A2DP) veya LE Audio (48 kHz) üzerinden kulaklıkla dinlerken giriş için telefonun dahili mikrofonunu kullanır. Normal hücresel aramalarda (gelen aramalar dahil) ve kablolu/USB kulaklıklarda ses yönlendirmesi otomatik olarak stok davranışa döner.
  - **Bluetooth kulaklık mikrofonunu devre dışı bırak**: Kayıt, ses tanıma ve VoIP sırasında Bluetooth mikrofon girişini engelleyerek telefonun dahili mikrofonuna öncelik verir. Kablolu/USB mikrofonları ve normal hücresel aramaları etkilemez.
- **Bluetooth alıcı (A2DP Sink) modu**: Normal kulaklık oynatımını devre dışı bırakmadan iPhone, Mac veya başka bir Android cihazdan Galaxy cihazınıza yüksek kaliteli **AAC / SBC / Opus** ses aktarın.
- **Tam 10 dil yerelleştirmesi**: İngilizce, Japonca, Korece, Basitleştirilmiş Çince, Geleneksel Çince, Rusça, Portekizce (Brezilya), Endonezce, Türkçe ve İspanyolca dillerinde kullanılabilir ve Android 13+ uygulama bazlı dil ayarlarını (`locales_config.xml`) destekler. Geliştirici Seçeneklerindeki Bluetooth Ses Kodeki listesi için Ayarlar kancası da desteklenmeyen kodek soneklerini 10 dilin tamamında yerelleştirir.
- **Yerleşik uyumluluk ve canlı tanılama**: **Kodekler** sekmesinde desteklenen kodekleri inceleyin, **Tanılama** sekmesinde canlı kanca durumunu kontrol edin veya 3 saniyelik **Canlı ADSP yakalama** (QHS, Bluetooth seviyesi, kodlayıcı seviyesi / Lossless durumu) çalıştırın.

---

## Desteklenen Kodekler

**A2DP**

| Kodek | Gönderme (Source) | Alma (Sink) | ADSP Offload | Gereksinimler | Notlar |
|---|:---:|:---:|:---:|---|---|
| **aptX Lossless** | ✅ | — | Özel | Companion + QHS AÇIK (genellikle yeniden başlatmadan anında uygulanır) | **Yalnızca 44,1 kHz.** 5/6 GHz Wi-Fi (veya Wi-Fi KAPALI) ve uyumlu kulaklık gerekir |
| **aptX Adaptive** | ✅ | — | Özel | Companion (genellikle yeniden başlatmadan anında uygulanır) | 44,1 / 48 / 96 kHz (24-bit). Düşük gecikme (LL/ULL) yalnızca 48 kHz'dir |
| **aptX HD** | ✅ | — | ✅ | Yalnızca uygulama | Hem yazılım hem donanım offload destekler |
| **LHDC v5** | ✅ | — | — | Yalnızca uygulama | Dahili kodlayıcının kilidini açar. Android 17 / One UI 9 çalışma zamanı yaması ve bit hızı seçici (Auto / 500 / 900 / 1000 kbps) içerir |
| **Opus (A2DP)** | ✅ | ✅ | — | Yalnızca uygulama | Hem gönderme hem alma desteklenir |
| **LDAC** | ✅ (stok) | — | ✅ (isteğe bağlı) | Yalnızca uygulama (\*) | \*Tüm kalite modlarında offload için Companion önerilir (varsayılan kapalı) |
| **AAC** | ✅ (stok) | ✅ | ✅ | Yalnızca uygulama | iPhone / Mac'ten yüksek kaliteli ses alımı |
| **SBC XQ** | ✅ (isteğe bağlı) | — | — (AOSP SW) | Yalnızca uygulama (anında canlı geçiş) | Dual Channel 618 / 648 kbps'ye kadar (44,1 / 48 kHz); stok SBC ile değiştirilebilir |
| **aptX / SBC / SSC** | ✅ (stok) | Yalnızca SBC ✅ | ✅ (stok) | Yalnızca uygulama | Stok kodekler tam olarak kullanılabilir kalır |

- Kilidi açılan kodekler **Ses denetimleri** sekmesinde ve Geliştirici Seçenekleri (**Bluetooth Ses Kodeki**) altında da görünür; örnekleme hızları (44,1 / 48 / 96 kHz) oynatma sırasında anlık olarak değiştirilebilir.
- aptX Adaptive / Lossless ayrıntılı davranışı, kısıtlamaları ve gerçek cihaz ADSP ölçümleri için [aptX Adaptive / Lossless (QHS) Specifications & Constraints](APTX_ADAPTIVE_LOSSLESS_SPECS.en.md) belgesine bakın.

**LE Audio / HFP**

| Tür | Kodek / Özellik | Örnekleme Hızı | İşleme | Notlar |
|---|---|---|---|---|
| LE Audio | **LC3** | 16 / 24 / 32 / 48 kHz | ADSP | Yüksek kalite ve Düşük gecikme profilleriyle stok kodek |
| LE Audio | **Opus / Opus Hi-Res** | 48 / 96 kHz | ADSP | İsteğe bağlı. Hem telefon hem kulaklık desteği gerekir |
| LE Audio | **Auracast** | 24 / 48 kHz | ADSP | 48 kHz yayınlara öncelik verir. BASS destekli üçüncü taraf kulaklıklar için yayın seçimi |
| LE Audio | **aptX Adaptive LE / aptX Lite** | 48 / 96 kHz | HAL / ADSP | Deneysel, isteğe bağlı. Telefonun Bluetooth HAL'i ve kulaklık desteği gerekir |
| HFP | **HFP LC3-SWB** | 32 kHz | ADSP / Denetleyici | Uyumlu kulaklıklarda ayarlı olmasa veya kapalı olsa bile LC3-SWB'yi etkinleştirir |
| HFP | **aptX Voice** | 32 kHz | ADSP | Qualcomm SWB. Ses tanıma başladığında etkin kalır |

---

## Gereksinimler

| Öğe | Gereksinim |
|---|---|
| **Cihaz** | **Snapdragon işlemcili Samsung Galaxy** (`arm64-v8a`), Galaxy S23 / S24 / S25 / S26 serileri dahil.<br>**Galaxy S26 Ultra üzerinde test edilmiştir.** Özellik kullanılabilirliği modele ve OS sürümüne göre değişir.<br>※ **Exynos / MediaTek modeller desteklenmez** (otomatik olarak atlanır) |
| **İşletim Sistemi** | Android 14–17+ (One UI 6.1–9+) |
| **Zorunlu** | **Vector** (yerel modül kancası destekli libxposed API 102) |
| **İsteğe Bağlı** | **Root (KernelSU / APatch / Magisk)**; Companion kurulumu (APM yaması, aptX Adaptive / Lossless ve BT Audio HAL yaması dahil), uygulama içinden Bluetooth işlemini yeniden başlatma veya Canlı ADSP yakalama için gereklidir. Bazı kurulumlarda Hybrid Mount gibi bir bağlama meta modülü de gerekir. |

---

## Hızlı Başlangıç

1. İmzalı APK'yı [OneUI Mods Manager](https://github.com/OneUI-Mods/OneUIModsManager) veya [Releases](https://github.com/OneUI-Mods/GalaxyCodecTools/releases) üzerinden kurun.
2. **Vector** içinde **Galaxy Codec Tools** modülünü etkinleştirin ve kapsamları seçin:
   - **Bluetooth** (`com.android.bluetooth`) — **Zorunlu**
   - **Ayarlar** (`com.android.settings`) — Önerilen (Geliştirici Seçenekleri kodek listesi için)
   - **Sistem Çerçevesi** (`system`) — Hızlı örnekleme hızı geçişi, hoparlöre düşme kurtarması ve arama/mikrofon kontrolleri (VoIP yüksek kaliteli oynatma / Bluetooth mikrofonunu devre dışı bırakma) için `system_server` kancalarını etkinleştirir. Etkinleştirdikten sonra cihazı yeniden başlatın.
3. Bluetooth'u kapatıp açın (veya uygulama içinden **Bluetooth işlemini yeniden başlat** seçeneğini kullanın / yeniden başlatın), ardından kancaların etkin olduğunu doğrulamak için uygulamadaki **Tanılama** sekmesini açın.

---

## Companion Kullanımı (İsteğe Bağlı)

1. Uygulamanın **Ayarlar** sekmesinde **aptX Adaptive (R2.1 / R2.2)** altındaki **Dahili modülü kur** seçeneğine dokunun ve root izni verin.
2. Companion genellikle `mount --bind` ile Audio HAL, `audioserver` ve Bluetooth işlemlerinin otomatik yeniden başlatılması sayesinde **cihazı hiç yeniden başlatmadan (0 tam veya yumuşak yeniden başlatma ile) anında canlı olarak uygulanır** (yalnızca canlı uygulanamayan ortamlarda yeniden başlatma yönlendirmesi gösterilir).
   - Hızlı geçiş için APM yaması da desteklenen cihazlarda uygulanır. Durumunu tanılama raporundaki `[Snapshot]` altında `apm_fast_switch` değerinden görebilirsiniz.
3. aptX Adaptive kullanmak için **aptX Adaptive (R2.1 / R2.2)** anahtarını açın ve uyumlu kulaklıkları bağlayın (zaten bağlıysa yeniden bağlayın).
4. **aptX Lossless (QHS, deneysel)** özelliğini denemek için aynı ekranda **aptX Lossless** anahtarını açın — QHS de `mount --bind` ve Audio HAL / `audioserver` / Bluetooth işlemlerinin otomatik yeniden başlatılmasıyla **cihazı yeniden başlatmaya gerek kalmadan anında canlı olarak uygulanır** (yalnızca canlı uygulamanın mümkün olmadığı ortamlarda yeniden başlatma önerilir).
   - **Sistem bölümleri veya imzalı ürün yazılımı hiçbir şekilde değiştirilmez.** Tamamen bellek içi katman (overlay) yöntemiyle çalıştığından **temproot** ortamlarında bile son derece rahat ve güvenlidir (kapatmak veya yeniden başlatmak stok ayarlara döndürür).
   - Müzik çalarken **Tanılama** sekmesini açıp **Canlı ADSP verisi yakala (3 sn)** seçeneğine dokunarak canlı QHS durumunu, Bluetooth seviyesini ve Lossless kodlayıcı durumunu kontrol edebilirsiniz.

---

## Bilmeniz Gerekenler

- **aptX Lossless / 96 kHz yüksek bit hızları için 5 GHz / 6 GHz Wi-Fi (veya Wi-Fi KAPALI) kullanın**: 2,4 GHz Wi-Fi bağlantısında kalmak Bluetooth birlikte çalışma mekanizmasını etkinleştirir ve bağlantı seviyesini sınırlandırarak Lossless kullanımını engeller ve 96 kHz bit hızını düşürür.
- **Düşük Gecikme modu (LL / ULL) yalnızca 48 kHz'de çalışır**: 44,1 kHz (Lossless) ve 96 kHz otomatik olarak HQ modunu kullanır. Ses kesintileri artarsa bu modu kapatın.
- **SBC XQ geçişi**: Dinamik offload geçidini destekleyen ortamlarda SBC XQ açma/kapama (standart SBC ⇔ SBC XQ) ve mod değişiklikleri Bluetooth'u yeniden başlatmadan anında yansır (yalnızca desteklenmeyen ortamlarda senkronizasyon başlığı üzerinden Bluetooth işlemini yeniden başlatmanız önerilir).
- **Alıcı (A2DP Sink) yuva sınırı**: Gönderici (Source) tarafındaki 8 kodeğin tamamı etkin olduğunda alıcı (Sink) tarafı yalnızca **SBC + bir diğer kodek (varsayılan AAC)** duyurabilir. Alıcı modunda hem AAC hem Opus kullanmak istiyorsanız kilidi açılmış gönderici kodeklerinden birini devre dışı bırakın.
- **Sorun giderme**: Ses kesilirse veya beklenmedik şekilde davranırsa ilgili anahtarı kapatıp Bluetooth işlemini yeniden başlatın ya da **Tanılama** sekmesinden çökme korumasını sıfırlayın. Modülü kaldırıp yeniden başlatmak her zaman stok davranışı geri yükler.

---

<details>
<summary><strong>Teknik Ayrıntılar, Güvenlik Korumaları ve Derleme Talimatları (Geliştiriciler)</strong></summary>

### Mimari ve Güvenlik
- **Dinamik İkili Tarama ve DexKit**: Sabit ofsetlere veya Build ID'lere bağlı kalmadan, ARM64 komut deseni eşleştirme ve DexKit (sürümlendirilmiş kalıcı önbellekli) ile `libbluetooth_jni.so` içindeki kanca hedeflerini dinamik olarak bulur.
- **LHDC v5 Çalışma Zamanı Yaması**: `libbluetooth_jni.so` içindeki LHDC v5 kodlayıcısını ve ilgili yolları desen eşleştirme ile doğrular; herhangi bir uyuşmazlık veya çakışma halinde uygulamayı atlayarak Android 17 / One UI 9 oynatma sorunlarını güvenli biçimde çözer.
- **Yalnızca Snapdragon Koruması**: Qualcomm dışı cihazlarda kancaları otomatik olarak atlar.
- **CrashGuard**: Başlangıçta tekrarlanan çökmelerden sonra etkilenen kancaları duraklatarak çökme döngülerini önler.
- **4 Katmanlı QHS Geri Dönüşü**: Sıkı TLV uzunluk doğrulaması (imzalı dosyaları, artakalan baytları veya bilinmeyen etiketleri reddeder), OTA derleme/karma (hash) takibi, tamamlanmamış önyüklemede otomatik devre dışı bırakma ve Bluetooth HAL çökme algılaması ile otomatik geri alma sunar.
- **Olay Tabanlı SystemAudioSync**: `system_server` kancaları olay tabanlı çalışır ve boşta sıfır uyanma oluşturur.
- **Companion Yönetimi**: Başlangıçta eski sürümlü aktif Companion modüllerini tespit eder ve kurulum/güncellemeleri Ayarlar başlığından yönetir.
- **Tanılama Günlüğü Dışa Aktarma**: Kaydetme, paylaşma ve kopyalama için MAC adresleri gizlenmiş (`<MAC>`) en fazla 400 kronolojik olayı saklar.
- **Desteklenmeyenler**: Eski TWS+ (çift bağlantı), yalnızca mono cihazlar, yazılımsal aptX Adaptive kodlama, A2DP Sink olarak aptX Adaptive alımı ve LC3Q (yalnızca ADSP çözücü mevcut, gönderim kodlayıcısı yok).

### Derleme ve Testler
APK derlemesi sırasında Android NDK ile Companion ZIP oluşturulup pakete gömülür. Bağımsız ZIP oluşturmak için `bash companion/build_companion.sh` komutunu çalıştırın (`artifacts/` altında üretilir).  
İmzalı sürüm derlemeleri için `GALAXY_CODEC_SIGNING_PROPERTIES` ortam değişkenini depo dışındaki bir imzalama özellikleri dosyasına ayarlayın.

```bash
./gradlew -Pkotlin.incremental=false :app:testDebugUnitTest :app:lintRelease :app:assembleRelease
```

Yerel C++ birim testleri (`AptxAdaptiveCodecTest`, `AptxLlCodecTest`, `SbcXqCodecTest`, `Lhdcv5RuntimePatchTest`, `AvdtTransientRetryTest`, `ElfScannerTest`, `SinkCodecTest`, `AacLatmParserTest`, `AacSinkDecoderTest`) `app/src/test/cpp` dizinindedir.

</details>

---

## Teşekkürler ve Katkıda Bulunanlar

- **BT NVM değişimi ve QHS desteği**: **EmilyTsum** ve **lukemarshburn**'e teşekkürler — BT NVM değişimi konusunda aşağıdaki depolardan yararlanmak QHS desteğini mümkün kıldı:
  - [EmilyTsum/Shizuka](https://github.com/EmilyTsum/Shizuka)
  - [EmilyTsum/shizuka-galaxy](https://github.com/EmilyTsum/shizuka-galaxy)
  - [lukemarshburn/Shizuka](https://github.com/lukemarshburn/Shizuka)
- **Android 17 / One UI 9 için Samsung LHDC v5 düzeltmesi**: Samsung'un LHDC v5 kodlayıcısı için düzeltme tasarımını yayımlayan **`@Fexture69`** kullanıcısına teşekkürler.

---

## Lisans ve Bağlantılar

- [MIT License](../LICENSE)
- [aptX Adaptive / Lossless (QHS) Specifications & Constraints](APTX_ADAPTIVE_LOSSLESS_SPECS.en.md)
- [OneUI Mods](https://github.com/OneUI-Mods)
- [OneUI Mods Manager](https://github.com/OneUI-Mods/OneUIModsManager)
- [Issues](https://github.com/OneUI-Mods/GalaxyCodecTools/issues)

## Geliştirmeye destek olun

Bu projeyi yararlı bulduysanız çalışmalarıma [GitHub Sponsors](https://github.com/sponsors/ryuya0124) üzerinden destek olabilirsiniz.

[![Geliştirmeye destek olun](https://img.shields.io/badge/Sponsor-EA4AAA?style=for-the-badge&logo=githubsponsors&logoColor=white)](https://github.com/sponsors/ryuya0124)
