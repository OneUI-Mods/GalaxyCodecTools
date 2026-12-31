# Galaxy Codec Tools

[日本語](../README.md) | [English](../README.en.md) | [한국어](README.ko.md) | [简体中文](README.zh-CN.md) | [繁體中文](README.zh-TW.md) | [Русский](README.ru.md) | [Português (BR)](README.pt-BR.md) | [Bahasa Indonesia](README.id.md) | [Türkçe](README.tr.md) | **Español**

**Última versión `v0.3.42`**

Un módulo Vector (Xposed) para dispositivos Samsung Galaxy con Snapdragon que desbloquea y amplía códecs de audio Bluetooth restringidos y añade el modo receptor.  
Usa **aptX HD, aptX Adaptive, aptX Lossless, LHDC v5, Opus y SBC XQ**, o convierte tu Galaxy en un **receptor de audio Bluetooth (A2DP Sink)**.

---

## Qué hace

- **Desbloquea códecs Bluetooth restringidos**: habilita **aptX HD**, **LHDC v5** y **Opus (A2DP)** junto con los códecs de serie **SBC / AAC / aptX / LDAC / SSC**.
- **Pestaña Controles de audio (Audio Control — cambio en vivo desde la app)**: consulta y cambia en tiempo real el códec A2DP conectado, frecuencia de muestreo, profundidad de bits, modo de canal, calidad LDAC, tasa de bits de LHDC v5, SBC XQ y modo de baja latencia (LL / ULL), así como la activación/desactivación de LE Audio por dispositivo, perfil/configuración de salida y modo juego directamente en la app sin tener que ir y volver de Opciones de Desarrollador (con sincronización bidireccional con los ajustes del sistema).
- **Mejoras de LHDC v5 (parche en tiempo de ejecución para Android 17 / One UI 9 y selector de tasa de bits)**:
  - Aplica automáticamente parches seguros en tiempo de ejecución, verificados por patrones de instrucciones ARM64 (comprobaciones de desbordamiento, configuración de códec SEH y gestión de cola de audio dual), para solucionar fallos de reproducción y cierres inesperados en el codificador LHDC v5 integrado de Samsung en Android 17 / One UI 9.
  - Selecciona la **tasa de bits de LHDC v5** directamente en la pestaña **Controles de audio** (Audio Control): **Automático (Auto) / 500 kbps / 900 kbps / 1000 kbps** (el dispositivo receptor puede limitar la tasa de bits real).
- **Expansión SBC XQ (Dual Channel hasta el límite EDR 3M)**:
  - Amplía el SBC estándar (hasta 328 kbps) en dispositivos compatibles con Dual Channel hasta **618 kbps a 44,1 kHz (bitpool 53)** y **648 kbps a 48 kHz (bitpool 51)**.
  - Elige entre **Desactivado**, **Automático (recomendado — el bitpool más alto compatible dentro de EDR 3M)**, **EDR 3M · Máxima calidad (618 / 648 kbps)**, **EDR 3M · Estable (552 / 600 kbps, bitpool 47)** o **EDR 2M · Estable (453 / 492 kbps, bitpool 38)**.
  - **Cambio en vivo entre codificador estándar (software AOSP) y offload de Samsung**: dado que el ADSP de Samsung solo admite Joint Stereo y Mono para SBC, la compuerta dinámica de offload conmuta únicamente SBC en vivo entre el codificador por software AOSP y el offload de Samsung — los cambios de modo y el encendido/apagado (SBC estándar ⇔ SBC XQ) se aplican al instante sin reiniciar el Bluetooth (apagar/encender), manteniendo intacta la descarga ADSP para el resto de códecs (solo en entornos no compatibles se indicará mediante el banner de sincronización). El parche Bluetooth Audio HAL de Companion también levanta las restricciones de **Dual Channel (modo de canal) y frecuencia de muestreo (44,1 / 48 kHz)**. Si el dispositivo no es compatible, el bitpool es insuficiente o la configuración es rechazada, vuelve automáticamente a SBC estándar.
- **aptX Adaptive y aptX Lossless (experimental)**: instala el módulo Companion integrado para habilitar **aptX Adaptive (44,1 / 48 / 96 kHz)** y **aptX Lossless (QHS, 44,1 kHz)** mediante Snapdragon ADSP.
- **Estabilidad QHS / aptX Adaptive y recuperación de conexión**:
  - El seguimiento mejorado de respuestas de configuración A2DP de Samsung y la lógica de reintentos permiten la recuperación automática ante fallos de negociación AVDTP de aptX Adaptive y una sincronización precisa del estado QHS.
  - **Recuperación ante desvío al altavoz en multipunto, primera conexión tras reiniciar y cambio de SBC XQ**: detecta fallos en el registro de salida A2DP que devuelven el audio al altavoz del teléfono (incluyendo la primera conexión tras reiniciar, conexiones multipunto, cambios de SBC XQ y llamadas VoIP) y restaura automáticamente el enrutamiento Bluetooth.
  - **Reinicio del proceso Bluetooth desde la app y banner de sincronización**: muestra un banner de sincronización cuando los ajustes y el estado real de Bluetooth difieren (como hooks inactivos o entornos que requieren reinicio para cambiar el codificador SBC) y permite reiniciar `com.android.bluetooth` con un toque (requiere root).
- **Descarga por hardware ADSP y estabilización AVDTP**: amplía la descarga (offload) por hardware ADSP para **aptX HD**, **AAC** y **LDAC**, logrando menor consumo de energía y una reproducción más estable. El reintento automático genérico ante rechazos temporales por conflicto en AVDTP `SETCONFIG` evita retrocesos de códec durante el offload de AAC y al cambiar de códec.
- **Prioridad de códecs y modo de baja latencia**: elige entre el orden de serie, prioridad de alta calidad, prioridad de baja latencia o un orden personalizado, además del modo opcional de Baja Latencia (LL / ULL).
- **Cambio rápido de frecuencia de muestreo (kHz)**: los hooks de `system_server` controlados por eventos (cero activaciones en reposo) evitan silenciamientos y apariciones graduales innecesarias al cambiar la configuración A2DP. En dispositivos compatibles, el parche Audio Policy Manager (APM) de Companion reduce aún más el tiempo hasta que se reanuda el audio.
- **Mejoras de LE Audio (experimental)**: elimina las restricciones de Samsung para auriculares dual-mode de terceros (Bluetooth Classic + LE Audio). Redescúbrelos y conéctalos con un toque sin tener que volver a emparejarlos.
  - **Perfiles de reproducción**: en auriculares compatibles, incluidos los modelos estéreo 2-ASE, prioriza calidad de audio (por ejemplo, tramas de 155 bytes) o baja latencia (tramas de 7,5 ms y modo juego). Un breve silencio mediante VCP reduce los chasquidos al cambiar de modo.
  - **Auracast**: prioriza emisiones de alta calidad a 48 kHz y desbloquea el asistente BASS para seleccionar emisiones desde tu teléfono en auriculares de terceros compatibles.
  - **Extensiones de fabricante (experimental, opcional)**: habilita extensiones para **aptX Adaptive LE / aptX Lite**. Tanto el teléfono como los auriculares deben ser compatibles con el códec.
- **Llamadas HFP en alta calidad (32 kHz SWB)**: desbloquea **HFP LC3-SWB** y **aptX Voice** (Qualcomm SWB) en auriculares compatibles.
- **Controles de llamada y micrófono (opcional)**:
  - **Mantener alta calidad de audio durante llamadas de apps (VoIP)**: reduce la degradación del códec y el desvío al altavoz en llamadas de Discord, LINE y chat de voz en juegos (incluidas apps VoIP integradas con Telecom y previas al inicio de reproducción). Escucha a través de tus auriculares por Bluetooth Classic (A2DP) o LE Audio (48 kHz) mientras usas el micrófono integrado del teléfono. El enrutamiento vuelve automáticamente al comportamiento de serie en llamadas móviles normales (incluidas entrantes) y con auriculares con cable o USB.
  - **Desactivar el micrófono de auriculares Bluetooth**: bloquea la entrada del micrófono Bluetooth en grabaciones, reconocimiento de voz y VoIP, dando prioridad al micrófono integrado del teléfono. No afecta a micrófonos con cable/USB ni a llamadas móviles convencionales.
- **Modo receptor Bluetooth (A2DP Sink)**: transmite audio de alta calidad **AAC / SBC / Opus** desde un iPhone, Mac u otro dispositivo Android hacia tu Galaxy sin desactivar la reproducción normal con auriculares.
- **Localización completa en 10 idiomas**: disponible en inglés, japonés, coreano, chino simplificado, chino tradicional, ruso, portugués (Brasil), indonesio, turco y español, con soporte para idioma por aplicación en Android 13+ (`locales_config.xml`). El hook de Ajustes para la lista de Códecs de Audio Bluetooth en Opciones de Desarrollador también traduce los sufijos de códecs no compatibles en los 10 idiomas.
- **Compatibilidad integrada y diagnóstico en vivo**: consulta los códecs compatibles en la pestaña **Códecs** e inspecciona el estado de los hooks en tiempo real o ejecuta una **captura ADSP en vivo** de 3 segundos (QHS, nivel Bluetooth, nivel de codificador / estado Lossless) en **Diagnóstico**.

---

## Códecs compatibles

**A2DP**

| Códec | Envío (Source) | Recepción (Sink) | Offload ADSP | Requisitos | Notas |
|---|:---:|:---:|:---:|---|---|
| **aptX Lossless** | ✅ | — | Dedicado | Companion + QHS ACTIVADO (normalmente se aplica en vivo sin reiniciar) | **Solo 44,1 kHz.** Requiere Wi-Fi de 5/6 GHz (o Wi-Fi desactivado) y auriculares compatibles |
| **aptX Adaptive** | ✅ | — | Dedicado | Companion (normalmente se aplica en vivo sin reiniciar) | 44,1 / 48 / 96 kHz (24 bits). Baja latencia (LL/ULL) solo a 48 kHz |
| **aptX HD** | ✅ | — | ✅ | Solo la app | Admite descarga por software y hardware |
| **LHDC v5** | ✅ | — | — | Solo la app | Desbloquea el codificador integrado. Incluye parche en tiempo de ejecución para Android 17 / One UI 9 y selector de bitrate (Auto / 500 / 900 / 1000 kbps) |
| **Opus (A2DP)** | ✅ | ✅ | — | Solo la app | Compatible tanto para envío como para recepción |
| **LDAC** | ✅ (de serie) | — | ✅ (opcional) | Solo la app (\*) | \*Se recomienda Companion para todos los modos de calidad (offload desactivado por defecto) |
| **AAC** | ✅ (de serie) | ✅ | ✅ | Solo la app | Recepción de alta calidad desde iPhone / Mac |
| **SBC XQ** | ✅ (opcional) | — | — (AOSP SW) | Solo la app (cambio en vivo) | Dual Channel hasta 618 / 648 kbps (44,1 / 48 kHz); intercambiable con SBC estándar |
| **aptX / SBC / SSC** | ✅ (de serie) | Solo SBC ✅ | ✅ (de serie) | Solo la app | Los códecs de serie siguen totalmente disponibles |

- Los códecs desbloqueados también aparecen en la pestaña **Controles de audio** y en Opciones de Desarrollador (**Códec de audio Bluetooth**), y las frecuencias de muestreo (44,1 / 48 / 96 kHz) pueden cambiarse en directo durante la reproducción.
- Para conocer en detalle el comportamiento, limitaciones y mediciones reales de ADSP de aptX Adaptive / Lossless, consulta [aptX Adaptive / Lossless (QHS) Specifications & Constraints](APTX_ADAPTIVE_LOSSLESS_SPECS.en.md).

**LE Audio / HFP**

| Tipo | Códec / Función | Frecuencia de muestreo | Procesamiento | Notas |
|---|---|---|---|---|
| LE Audio | **LC3** | 16 / 24 / 32 / 48 kHz | ADSP | Códec de serie con perfiles de Alta calidad y Baja latencia |
| LE Audio | **Opus / Opus Hi-Res** | 48 / 96 kHz | ADSP | Opcional. Requiere compatibilidad tanto en el teléfono como en los auriculares |
| LE Audio | **Auracast** | 24 / 48 kHz | ADSP | Prioriza emisiones de 48 kHz. Selecciona emisiones para auriculares de terceros con soporte BASS |
| LE Audio | **aptX Adaptive LE / aptX Lite** | 48 / 96 kHz | HAL / ADSP | Experimental, opcional. Requiere soporte de la Bluetooth HAL del teléfono y de los auriculares |
| HFP | **HFP LC3-SWB** | 32 kHz | ADSP / Controlador | Activa LC3-SWB en auriculares compatibles incluso si no está configurado o está desactivado |
| HFP | **aptX Voice** | 32 kHz | ADSP | Qualcomm SWB. Se mantiene activo al iniciar el reconocimiento de voz |

---

## Requisitos

| Elemento | Requisito |
|---|---|
| **Dispositivo** | **Samsung Galaxy con Snapdragon** (`arm64-v8a`), incluidas las series Galaxy S23 / S24 / S25 / S26.<br>**Probado en el Galaxy S26 Ultra.** La disponibilidad de funciones varía según el modelo y la versión del sistema.<br>※ **Los modelos Exynos / MediaTek no son compatibles** (se omiten automáticamente) |
| **Sistema operativo** | Android 14–17+ (One UI 6.1–9+) |
| **Obligatorio** | **Vector** (libxposed API 102 con soporte para hooks de módulos nativos) |
| **Opcional** | **Root (KernelSU / APatch / Magisk)** es necesario para instalar Companion (incluido el parche APM, aptX Adaptive / Lossless y el parche BT Audio HAL), reiniciar el proceso Bluetooth desde la app o ejecutar la captura ADSP en vivo. Algunas configuraciones también requieren un metamódulo de montaje como Hybrid Mount. |

---

## Inicio rápido

1. Instala el APK firmado desde [OneUI Mods Manager](https://github.com/OneUI-Mods/OneUIModsManager) o [Releases](https://github.com/OneUI-Mods/GalaxyCodecTools/releases).
2. Activa **Galaxy Codec Tools** en **Vector** y selecciona los ámbitos:
   - **Bluetooth** (`com.android.bluetooth`) — **Obligatorio**
   - **Ajustes** (`com.android.settings`) — Recomendado (para la lista de códecs en Opciones de Desarrollador)
   - **Marco del sistema** (`system`) — habilita los hooks de `system_server` para el cambio rápido de frecuencia de muestreo, la recuperación ante desvío al altavoz y los controles de llamada/micrófono (reproducción VoIP de alta calidad / desactivar micrófono Bluetooth). Reinicia tras activarlo.
3. Desactiva y vuelve a activar el Bluetooth (o usa **Reiniciar proceso Bluetooth** en la app / reinicia el dispositivo), luego abre **Diagnóstico** en la app para confirmar que los hooks están activos.

---

## Uso de Companion (Opcional)

1. En la pestaña **Ajustes** de la app, dentro de **aptX Adaptive (R2.1 / R2.2)**, toca **Instalar módulo integrado** y concede permisos root.
2. Companion normalmente **se aplica en vivo en el acto con 0 reinicios del dispositivo** (sin necesidad de reinicio completo ni soft reboot) mediante `mount --bind` y el reinicio automático de Audio HAL, `audioserver` y los procesos Bluetooth (solo se sugerirá reiniciar en entornos donde no sea posible aplicarlo en vivo).
   - El parche APM para cambio rápido también se aplica en los dispositivos compatibles. Revisa `apm_fast_switch` en `[Snapshot]` dentro del informe de diagnóstico para ver su estado.
3. Para usar aptX Adaptive, activa **aptX Adaptive (R2.1 / R2.2)** y conecta auriculares compatibles (reconéctalos si ya estaban conectados).
4. Para probar **aptX Lossless (QHS, experimental)**, activa **aptX Lossless** en la misma pantalla — QHS también **se aplica en vivo al instante sin reiniciar** mediante `mount --bind` y el reinicio automático de Audio HAL / `audioserver` / Bluetooth (solo se pedirá reiniciar si la aplicación en vivo no está disponible en tu entorno).
   - **Nunca se modifican las particiones del sistema ni el firmware firmado.** Todo funciona mediante un sistema de superposición (overlay) en memoria, por lo que resulta cómodo y seguro incluso con **temproot** (desactivarlo o reiniciar restaura los ajustes de serie).
   - Durante la reproducción, abre **Diagnóstico** y toca **Capturar datos ADSP en vivo (3 s)** para comprobar en directo el estado QHS, el nivel Bluetooth y el estado del codificador Lossless.

---

## Conviene saber

- **Usa Wi-Fi de 5 GHz / 6 GHz (o desactiva el Wi-Fi) para aptX Lossless / altas tasas a 96 kHz**: permanecer en Wi-Fi de 2,4 GHz activa la coexistencia Bluetooth y limita el nivel del enlace, impidiendo Lossless y restringiendo la tasa de bits a 96 kHz.
- **El modo de Baja Latencia (LL / ULL) solo funciona a 48 kHz**: 44,1 kHz (Lossless) y 96 kHz utilizan automáticamente el modo HQ. Desactívalo si aumentan los cortes de audio.
- **Cambio de SBC XQ**: en entornos compatibles con la compuerta dinámica de offload, activar o desactivar SBC XQ (SBC estándar ⇔ SBC XQ) y cambiar de modo se aplican al instante sin reiniciar Bluetooth (solo en entornos no compatibles el banner de sincronización te guiará para reiniciar el proceso Bluetooth).
- **Límite de ranuras del receptor (A2DP Sink)**: con los 8 códecs de envío (Source) activos, el lado receptor (Sink) solo puede anunciar **SBC + otro códec adicional (AAC por defecto)**. Desactiva un códec de envío desbloqueado si deseas habilitar tanto AAC como Opus para recepción.
- **Solución de problemas**: si el audio se detiene o se comporta de forma inesperada, desactiva la opción correspondiente y reinicia el proceso Bluetooth, o restablece la protección contra fallos en **Diagnóstico**. Desinstalar el módulo y reiniciar siempre restaura el comportamiento de serie.

---

<details>
<summary><strong>Detalles técnicos, protecciones de seguridad e instrucciones de compilación (Desarrolladores)</strong></summary>

### Arquitectura y seguridad
- **Escaneo binario dinámico y DexKit**: localiza los objetivos de hook en `libbluetooth_jni.so` mediante coincidencia de patrones de instrucciones ARM64 y DexKit (con caché persistente versionada) sin depender de desplazamientos fijos ni Build IDs.
- **Parche en tiempo de ejecución de LHDC v5**: verifica patrones del codificador LHDC v5 y rutas relacionadas en `libbluetooth_jni.so`, omitiendo su aplicación ante cualquier discrepancia o conflicto para resolver de forma segura los fallos de reproducción en Android 17 / One UI 9.
- **Protección exclusiva para Snapdragon**: omite automáticamente los hooks en dispositivos que no sean Qualcomm.
- **CrashGuard**: pausa los hooks afectados tras cierres repetidos al inicio para evitar bucles de fallos.
- **Respaldo QHS en 4 capas**: validación estricta de longitud TLV (rechaza archivos firmados, bytes sobrantes o etiquetas desconocidas), seguimiento de compilación/hash OTA, desactivación automática ante arranque incompleto y detección de fallos de Bluetooth HAL con reversión automática.
- **SystemAudioSync basado en eventos**: los hooks de `system_server` funcionan por eventos con cero activaciones en reposo.
- **Gestión de Companion**: detecta módulos Companion activos desactualizados al iniciar y gestiona la instalación/actualización mediante el banner de Ajustes.
- **Exportación de registros de diagnóstico**: guarda hasta 400 eventos cronológicos con direcciones MAC ocultadas (`<MAC>`) para guardar, compartir o copiar.
- **No compatible**: TWS+ heredado (doble enlace), dispositivos solo mono, codificación aptX Adaptive por software, aptX Adaptive como A2DP Sink y LC3Q (solo decodificador ADSP, sin codificador para transmisión).

### Compilación y pruebas
La compilación del APK genera e integra el ZIP de Companion con Android NDK. Ejecuta `bash companion/build_companion.sh` para obtener un ZIP independiente en `artifacts/`.  
Define `GALAXY_CODEC_SIGNING_PROPERTIES` apuntando a un archivo externo de propiedades de firma para compilaciones de lanzamiento firmadas.

```bash
./gradlew -Pkotlin.incremental=false :app:testDebugUnitTest :app:lintRelease :app:assembleRelease
```

Las pruebas unitarias nativas en C++ (`AptxAdaptiveCodecTest`, `AptxLlCodecTest`, `SbcXqCodecTest`, `Lhdcv5RuntimePatchTest`, `AvdtTransientRetryTest`, `ElfScannerTest`, `SinkCodecTest`, `AacLatmParserTest`, `AacSinkDecoderTest`) se encuentran en `app/src/test/cpp`.

</details>

---

## Agradecimientos y créditos

- **Sustitución de BT NVM y soporte QHS**: gracias a **EmilyTsum** y **lukemarshburn** — consultar los siguientes repositorios sobre cómo reemplazar BT NVM hizo posible el soporte de QHS:
  - [EmilyTsum/Shizuka](https://github.com/EmilyTsum/Shizuka)
  - [EmilyTsum/shizuka-galaxy](https://github.com/EmilyTsum/shizuka-galaxy)
  - [lukemarshburn/Shizuka](https://github.com/lukemarshburn/Shizuka)
- **Corrección de Samsung LHDC v5 para Android 17 / One UI 9**: gracias a **`@Fexture69`** por publicar el diseño de corrección para el codificador LHDC v5 de Samsung.

---

## Licencia y enlaces

- [MIT License](../LICENSE)
- [aptX Adaptive / Lossless (QHS) Specifications & Constraints](APTX_ADAPTIVE_LOSSLESS_SPECS.en.md)
- [OneUI Mods](https://github.com/OneUI-Mods)
- [OneUI Mods Manager](https://github.com/OneUI-Mods/OneUIModsManager)
- [Issues](https://github.com/OneUI-Mods/GalaxyCodecTools/issues)

## Apoya el desarrollo

Si este proyecto te resulta útil, puedes apoyar mi trabajo a través de [GitHub Sponsors](https://github.com/sponsors/ryuya0124).

[![Apoya el desarrollo](https://img.shields.io/badge/Sponsor-EA4AAA?style=for-the-badge&logo=githubsponsors&logoColor=white)](https://github.com/sponsors/ryuya0124)
