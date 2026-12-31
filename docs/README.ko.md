# Galaxy Codec Tools

[日本語](../README.md) | [English](../README.en.md) | **한국어** | [简体中文](README.zh-CN.md) | [繁體中文](README.zh-TW.md) | [Русский](README.ru.md) | [Português (BR)](README.pt-BR.md) | [Bahasa Indonesia](README.id.md) | [Türkçe](README.tr.md) | [Español](README.es.md)

**최신 릴리스 `v0.3.42`**

Snapdragon 탑재 Samsung Galaxy 기기에서 순정 상태로 제한된 블루투스 오디오 코덱을 해제·확장하고 수신 모드를 추가하는 Vector(Xposed) 모듈입니다.  
**aptX HD, aptX Adaptive, aptX Lossless, LHDC v5, Opus, SBC XQ**를 사용하거나 Galaxy를 **블루투스 오디오 수신기(A2DP Sink)**로 활용할 수 있습니다.

---

## 주요 기능

- **제한된 블루투스 코덱 해제**: 순정 **SBC / AAC / aptX / LDAC / SSC**와 함께 **aptX HD**, **LHDC v5**, **Opus (A2DP)**를 활성화합니다.
- **앱 내 실시간 전환 ('오디오 제어' 탭)**: 개발자 옵션을 오갈 필요 없이 연결된 기기의 A2DP 코덱, 샘플 레이트, 비트 심도, 채널 모드, LDAC 음질, LHDC v5 비트레이트, SBC XQ, 저지연 모드(LL / ULL)는 물론 LE Audio의 기기별 켜기/끄기, 재생 프로파일/출력 구성, 게임 모드까지 앱 내에서 실시간으로 확인하고 변경할 수 있습니다(OS 설정과 양방향 동기화).
- **LHDC v5 확장 (Android 17 / One UI 9 런타임 패치 및 비트레이트 선택)**:
  - Android 17 / One UI 9 환경의 삼성 내장 LHDC v5 인코더에서 발생하는 재생 실패 및 비정상 종료를 해결하기 위해 ARM64 명령어 패턴 검증에 기반한 안전한 런타임 패치(오버플로 검사, SEH 코덱 설정, 듀얼 오디오 큐 처리)를 자동으로 적용합니다.
  - **오디오 제어** 탭에서 **LHDC v5 비트레이트**를 직접 선택할 수 있습니다: **자동(Auto) / 500 kbps / 900 kbps / 1000 kbps** (수신 기기의 제한에 따라 실제 비트레이트가 낮아질 수 있습니다).
- **SBC XQ 확장 (Dual Channel · 최대 EDR 3M 상한)**:
  - Dual Channel 지원 기기에서 표준 SBC(최대 328 kbps)를 크게 뛰어넘는 **44.1 kHz 최대 618 kbps (bitpool 53)** 및 **48 kHz 최대 648 kbps (bitpool 51)**까지 확장합니다.
  - 모드는 **끄기**, **자동 (권장 — EDR 3M 범위 내 최대 bitpool 선택)**, **EDR 3M · 최고 음질 (618 / 648 kbps)**, **EDR 3M · 안정성 우선 (552 / 600 kbps, bitpool 47)**, **EDR 2M · 안정성 우선 (453 / 492 kbps, bitpool 38)** 중에서 선택할 수 있습니다.
  - **동적 오프로드 게이트를 통한 표준 SBC ⇔ SBC XQ 실시간 전환**: 삼성 ADSP는 SBC에서 Joint Stereo와 Mono만 지원하므로, 동적 오프로드 게이트를 통해 **블루투스를 껐다 켜거나 재시작할 필요 없이** SBC만 AOSP 소프트웨어 인코더와 삼성 오프로드 사이에서 즉시 실시간으로 전환되어 모드 변경 및 켜기/끄기(표준 SBC ⇔ SBC XQ)가 바로 반영됩니다(다른 코덱의 ADSP 오프로드 설정은 그대로 유지되며, 실시간 전환 미지원 환경에서만 동기화 배너로 안내). Companion의 Bluetooth Audio HAL 패치는 **Dual Channel(채널 모드) 및 샘플 레이트(44.1 / 48 kHz)** 제한 해제도 지원합니다. 미지원 기기, bitpool 부족 또는 구성 거부 시 표준 SBC로 자동 폴백합니다.
- **aptX Adaptive 및 aptX Lossless (실험적)**: 내장 Companion 모듈을 설치하면 Snapdragon ADSP 기반의 **aptX Adaptive (44.1 / 48 / 96 kHz)**와 **aptX Lossless (QHS, 44.1 kHz)**를 사용할 수 있습니다.
- **QHS / aptX Adaptive 안정화 및 연결 복구**:
  - 개선된 삼성 A2DP 구성 응답 추적 및 재시도 로직을 통해 aptX Adaptive의 AVDTP 협상 실패 시 자동 복구와 정확한 QHS 상태 동기화를 지원합니다.
  - **멀티포인트, 재부팅 후 첫 연결 및 SBC XQ 전환 시 스피커 폴백 복구**: A2DP 출력 등록 실패로 기기 스피커로 폴백되는 현상(재부팅 후 첫 연결, 멀티포인트 연결, SBC XQ 전환, VoIP 통화 포함)을 감지하여 자동으로 블루투스 오디오 라우팅을 복구합니다.
  - **앱 내 블루투스 프로세스 재시작 및 동기화 배너**: 설정과 실제 블루투스 상태가 불일치할 때(일부 훅 미적용 또는 동적 전환 미지원 환경에서의 SBC 인코더 전환 대기 등) 동기화 배너를 표시하며, 앱 내에서 원탭으로 `com.android.bluetooth`를 재시작할 수 있습니다(루트 권한 필요).
- **ADSP 하드웨어 오프로드 확장 및 AVDTP 안정화**: **aptX HD**, **AAC**, **LDAC**의 ADSP 하드웨어 오프로드를 확장하여 전력 소모를 줄이고 안정적인 재생을 지원하며, AVDTP `SETCONFIG`의 일시적 경합 거부에 대한 범용 자동 재시도로 AAC 오프로드 및 실시간 코덱 전환 시 의도치 않은 폴백을 방지합니다.
- **코덱 우선순위 및 저지연 모드**: 순정 순서, 고음질 우선, 저지연 우선 또는 사용자 지정 순서를 선택할 수 있으며, 선택적 저지연 모드(LL / ULL)도 설정할 수 있습니다.
- **고속 샘플 레이트(kHz) 전환**: 이벤트 기반 `system_server` 훅(유휴 웨이크업 0)이 A2DP 구성 변경 시 불필요한 음소거와 페이드인을 억제합니다. 지원 기기에서는 Companion의 Audio Policy Manager(APM) 패치가 오디오 재개까지의 지연 시간을 더욱 단축합니다.
- **LE Audio 확장 (실험적)**: 타사 듀얼 모드 이어버드(Bluetooth Classic + LE Audio)에 대한 삼성의 LE Audio 제한을 해제하여 재페어링 없이 원탭으로 다시 검색하고 연결할 수 있습니다.
  - **재생 프로파일**: 2-ASE 스테레오 모델을 포함한 호환 이어버드에서 고음질 우선(예: 155바이트 프레임) 또는 저지연 우선(7.5 ms 프레임 + 게임 모드)을 선택할 수 있습니다. 모드 전환 시 짧은 VCP 음소거로 팝 노이즈를 줄입니다.
  - **Auracast**: 고음질 48 kHz 브로드캐스트를 우선하며, BASS 어시스턴트 제한을 해제해 호환되는 타사 이어버드에서 수신할 방송을 스마트폰에서 직접 선택할 수 있습니다.
  - **벤더 확장 (실험적 · 옵트인)**: **aptX Adaptive LE / aptX Lite** 확장을 활성화할 수 있습니다. 스마트폰과 이어버드 양쪽 모두 해당 코덱을 지원해야 합니다.
- **고음질 HFP 통화 (32 kHz SWB)**: 호환 헤드셋에서 **HFP LC3-SWB** 및 **aptX Voice**(Qualcomm SWB)를 해제합니다.
- **통화 및 마이크 제어 (옵트인)**:
  - **앱 통화(VoIP) 중 고음질 재생 유지**: Discord, LINE 통화 및 게임 음성 채팅(Telecom 연동 및 재생 시작 전 VoIP 앱 포함) 중 코덱 저하와 스피커 폴백을 억제합니다. 출력은 Bluetooth Classic(A2DP) 또는 LE Audio(48 kHz)로 이어버드를 통해 재생하고, 입력은 스마트폰 내장 마이크를 사용합니다. 일반 전화(이동통신 통화·수신 전화)나 유선/USB 헤드셋 사용 시에는 자동으로 순정 동작으로 돌아갑니다.
  - **블루투스 헤드셋 마이크 비활성화**: 녹음, 음성 인식, VoIP 등에서 블루투스 마이크 입력을 차단하고 스마트폰 내장 마이크를 우선 사용합니다. 유선/USB 마이크와 일반 이동통신 통화에는 영향을 주지 않습니다.
- **블루투스 수신기(A2DP Sink) 모드**: 일반 이어폰 송신 기능을 유지한 채 iPhone, Mac 또는 다른 Android 기기에서 Galaxy로 고음질 **AAC / SBC / Opus** 오디오를 수신할 수 있습니다.
- **10개 언어 완전 현지화**: 영어, 일본어, 한국어, 중국어(간체), 중국어(번체), 러시아어, 포르투갈어(브라질), 인도네시아어, 튀르키예어, 스페인어 등 총 10개 언어를 지원하며 Android 13+ 앱별 언어 설정(`locales_config.xml`)에 대응합니다. 개발자 옵션의 블루투스 오디오 코덱 목록에 대한 설정 앱 훅의 미지원 코덱 접미사도 10개 언어 모두 지원합니다.
- **내장 호환성 확인 및 실시간 진단**: **코덱** 탭에서 지원 코덱을 확인하고, **진단** 탭에서 실시간 훅 상태를 점검하거나 3초간 **실시간 ADSP 캡처**(QHS, 블루투스 레벨, 인코더 레벨 / Lossless 상태)를 실행할 수 있습니다.

---

## 지원 코덱 목록

**A2DP**

| 코덱 | 송신 (Source) | 수신 (Sink) | ADSP 오프로드 | 필요 조건 | 비고 |
|---|:---:|:---:|:---:|---|---|
| **aptX Lossless** | ✅ | — | 전용 | Companion + QHS 켜기 (일반적으로 재부팅 없이 즉시 적용) | **44.1 kHz 전용.** 5/6 GHz Wi-Fi(또는 Wi-Fi 끄기) 및 호환 헤드셋 필요 |
| **aptX Adaptive** | ✅ | — | 전용 | Companion (일반적으로 재부팅 없이 즉시 적용) | 44.1 / 48 / 96 kHz (24-bit). 저지연(LL/ULL)은 48 kHz 전용 |
| **aptX HD** | ✅ | — | ✅ | 앱만 필요 | SW 및 HW 오프로드 모두 지원 |
| **LHDC v5** | ✅ | — | — | 앱만 필요 | 내장 인코더 해제. Android 17 / One UI 9 런타임 패치 및 비트레이트 선택(Auto / 500 / 900 / 1000 kbps) 지원 |
| **Opus (A2DP)** | ✅ | ✅ | — | 앱만 필요 | 송신 및 수신 모두 지원 |
| **LDAC** | ✅ (순정) | — | ✅ (선택) | 앱만 필요 (\*) | \*모든 음질 모드에서 오프로드 사용 시 Companion 권장 (기본값 꺼짐) |
| **AAC** | ✅ (순정) | ✅ | ✅ | 앱만 필요 | iPhone / Mac 고음질 수신 지원 |
| **SBC XQ** | ✅ (옵트인) | — | — (AOSP SW) | 앱만 필요 (실시간 전환 지원) | Dual Channel 최대 618 / 648 kbps (44.1 / 48 kHz); 표준 SBC와 전환 가능 |
| **aptX / SBC / SSC** | ✅ (순정) | SBC만 ✅ | ✅ (순정) | 앱만 필요 | 순정 코덱 그대로 사용 가능 |

- 앱의 **오디오 제어** 탭이나 개발자 옵션(**블루투스 오디오 코덱**)에서 재생 중에 코덱 및 샘플 레이트(44.1 / 48 / 96 kHz)를 실시간으로 전환할 수 있습니다.
- aptX Adaptive / Lossless의 상세 동작, 제약 사항 및 실기기 ADSP 측정 데이터는 [aptX Adaptive / Lossless (QHS) Specifications & Constraints](APTX_ADAPTIVE_LOSSLESS_SPECS.en.md)를 참고하세요.

**LE Audio / HFP**

| 방식 | 코덱 / 기능 | 샘플 레이트 | 처리 | 비고 |
|---|---|---|---|---|
| LE Audio | **LC3** | 16 / 24 / 32 / 48 kHz | ADSP | 순정 코덱. 고음질 및 저지연 프로파일 지원 |
| LE Audio | **Opus / Opus Hi-Res** | 48 / 96 kHz | ADSP | 옵트인. 스마트폰과 이어버드 양쪽 모두 지원 필요 |
| LE Audio | **Auracast** | 24 / 48 kHz | ADSP | 48 kHz 브로드캐스트 우선. BASS 지원 타사 이어버드에서 방송 선택 가능 |
| LE Audio | **aptX Adaptive LE / aptX Lite** | 48 / 96 kHz | HAL / ADSP | 실험적 · 옵트인. 기기의 Bluetooth HAL과 이어버드 지원 필요 |
| HFP | **HFP LC3-SWB** | 32 kHz | ADSP / 컨트롤러 | 호환 헤드셋에서 미설정·비활성화 상태여도 LC3-SWB 활성화 |
| HFP | **aptX Voice** | 32 kHz | ADSP | Qualcomm SWB. 음성 인식 시작 시에도 활성화 유지 |

---

## 요구 사항

| 항목 | 요구 조건 |
|---|---|
| **대상 기기** | **Snapdragon 탑재 Samsung Galaxy** (`arm64-v8a`) — Galaxy S23 / S24 / S25 / S26 시리즈 등.<br>**Galaxy S26 Ultra에서 실기기 검증 완료.** 사용 가능한 기능은 기종 및 OS 버전에 따라 다릅니다.<br>※ **Exynos / MediaTek 모델은 미지원** (자동으로 건너뜀) |
| **OS** | Android 14–17+ (One UI 6.1–9+) |
| **필수 환경** | **Vector** (네이티브 모듈 훅을 지원하는 libxposed API 102) |
| **선택 환경** | **루트 (KernelSU / APatch / Magisk)**는 Companion(APM 패치, aptX Adaptive / Lossless, BT Audio HAL 패치 포함) 설치, 앱 내 블루투스 프로세스 재시작 및 실시간 ADSP 캡처에 필요합니다. 환경에 따라 Hybrid Mount 같은 마운트 메타모듈이 필요할 수 있습니다. |

---

## 빠른 시작

1. [OneUI Mods Manager](https://github.com/OneUI-Mods/OneUIModsManager) 또는 [Releases](https://github.com/OneUI-Mods/GalaxyCodecTools/releases)에서 서명된 APK를 설치합니다.
2. **Vector**에서 **Galaxy Codec Tools**를 활성화하고 적용 범위(스코프)를 선택합니다:
   - **블루투스** (`com.android.bluetooth`) — **필수**
   - **설정** (`com.android.settings`) — 권장 (개발자 옵션 코덱 목록 표시용)
   - **시스템 프레임워크** (`system`) — 고속 샘플 레이트 전환, 스피커 폴백 복구, 통화 및 마이크 제어(VoIP 고음질 재생 / 블루투스 마이크 비활성화)를 위한 `system_server` 훅을 활성화합니다. 활성화 후 기기를 재부팅하세요.
3. 블루투스를 껐다가 다시 켜거나(또는 앱 내 **블루투스 프로세스 재시작** / 기기 재부팅), 앱의 **진단** 탭을 열어 훅이 활성화되었는지 확인합니다.

---

## Companion 사용 방법 (선택 사항)

1. 앱의 **설정** 탭에서 **aptX Adaptive (R2.1 / R2.2)** 항목 아래의 내장 Companion 모듈 **설치**를 탭하고 루트 권한을 허용합니다.
   - `mount --bind`와 Audio HAL / `audioserver` / 블루투스 프로세스 자동 재시작을 통해 **일반적으로 기기 재부팅(일반 재부팅/소프트 리부트) 0회로 그 자리에서 즉시 실시간 적용됩니다** (실시간 적용이 불가능한 환경에서만 재부팅을 안내하며, 재부팅 후에도 유지하려면 메타모듈 방식의 KernelSU 등에서 Hybrid Mount 같은 마운트 메타모듈이 필요합니다).
   - 고속 전환용 APM 패치도 지원 기기에서 자동 적용됩니다. 진단 리포트의 `[Snapshot]` 항목 아래 `apm_fast_switch`에서 적용 상태를 확인할 수 있습니다.
2. aptX Adaptive를 사용하려면 **aptX Adaptive (R2.1 / R2.2)**를 켜고(안내가 표시되면 블루투스를 껐다 켠 뒤) 호환 헤드폰을 연결합니다.
3. **aptX Lossless (QHS, 실험적)**도 사용하려면 같은 화면에서 **aptX Lossless**를 켜고 바로 활성화합니다.
   - QHS BT NVM 오버레이 역시 **일반적으로 기기 재부팅 없이 그 자리에서 즉시 실시간 적용됩니다** (실시간 적용이 불가능한 환경에서만 재부팅 안내).
   - **물리적 시스템 파티션이나 서명된 펌웨어는 일절 수정하지 않습니다.** 모든 작업이 재부팅 없이 메모리 오버레이로만 동작하므로 temproot 환경에서도 쾌적하고 안전하게 사용할 수 있습니다(스위치를 끄거나 영구 마운트 없이 재부팅하면 순정 상태로 복원됩니다).
   - 음악 재생 중 **진단** 탭에서 **실시간 ADSP 데이터 캡처 (3초)**를 탭하면 실시간 QHS 상태, 블루투스 레벨, Lossless 인코더 상태를 확인할 수 있습니다.

---

## 알아두면 좋은 점

- **aptX Lossless / 96 kHz 고비트레이트에는 5 GHz / 6 GHz Wi-Fi(또는 Wi-Fi 끄기)를 권장합니다**: 2.4 GHz Wi-Fi에 연결된 상태에서는 블루투스 공존 제어가 작동해 링크 레벨 상한이 낮아지므로 Lossless가 동작하지 않거나 96 kHz 비트레이트가 제한됩니다.
- **저지연 모드(LL / ULL)는 48 kHz 전용입니다**: 44.1 kHz(Lossless) 및 96 kHz에서는 자동으로 고음질(HQ) 모드로 동작합니다. 끊김이 잦다면 꺼 주세요.
- **SBC XQ 전환**: 동적 오프로드 게이트 지원 환경에서는 블루투스를 재시작하지 않아도 SBC XQ 켜기/끄기(표준 SBC ⇔ SBC XQ) 및 각 모드 변경이 즉시 반영됩니다(미지원 환경에서만 동기화 배너를 통해 블루투스 프로세스 재시작을 안내합니다).
- **수신기(A2DP Sink) 동시 슬롯 제한**: 송신(Source) 코덱 8개를 모두 활성화한 상태에서는 수신(Sink) 측에서 **SBC + 추가 코덱 1개(기본값 AAC)**만 광고할 수 있습니다. AAC와 Opus를 모두 수신하려면 해제한 송신 코덱 중 1개를 꺼 주세요.
- **문제 해결**: 소리가 나지 않거나 동작이 불안정하면 해당 스위치를 끄고 블루투스 프로세스를 재시작하거나 **진단** 탭에서 충돌 보호를 초기화하세요. 물리 파티션을 건드리지 않으므로 모듈을 제거하고 재부팅하면 언제든 순정 상태로 돌아갑니다.

---

<details>
<summary><strong>기술 상세 · 안전 장치 · 빌드 안내 (개발자용)</strong></summary>

### 아키텍처 및 안전 장치
- **동적 바이너리 스캔 및 DexKit**: 하드코딩된 오프셋이나 Build ID에 의존하지 않고 ARM64 명령어 패턴 매칭과 DexKit(버전 관리 영구 캐시 포함)으로 `libbluetooth_jni.so`의 훅 대상을 동적으로 탐색합니다.
- **LHDC v5 런타임 패치**: `libbluetooth_jni.so` 내 LHDC v5 인코더 및 관련 경로를 패턴 매칭하며, 불일치나 충돌이 감지되면 적용을 건너뛰는 안전 설계로 Android 17 / One UI 9 재생 오류를 해결합니다.
- **Snapdragon 전용 가드**: Qualcomm 이외의 기기에서는 훅을 자동으로 건너뜁니다.
- **CrashGuard**: 시작 직후 충돌이 반복되면 영향을 받는 훅을 자동으로 일시 중지하여 부트/크래시 루프를 방지합니다.
- **4계층 QHS 폴백**: 엄격한 TLV 길이 검증(서명된 파일, 잔여 바이트, 알 수 없는 태그 거부), OTA 빌드/해시 추적, 부팅 미완료 시 자동 비활성화, Bluetooth HAL 충돌 감지 및 자동 롤백을 갖추고 있습니다.
- **이벤트 기반 SystemAudioSync**: `system_server` 훅은 이벤트 기반으로 동작하며 유휴 상태 웨이크업이 전혀 발생하지 않습니다.
- **Companion 관리**: 앱 실행 시 구버전 활성 Companion 모듈을 감지하여 설정 배너에서 설치 및 업데이트를 관리합니다.
- **진단 로그 내보내기**: MAC 주소를 익명화(`<MAC>`)하여 최대 400줄의 시간순 이벤트를 저장·공유·복사할 수 있습니다.
- **미지원 항목**: 구형 TWS+(듀얼 링크), 모노 전용 기기, 소프트웨어 aptX Adaptive 인코딩, A2DP Sink 수신용 aptX Adaptive, LC3Q(ADSP 디코더 전용으로 송신 인코더 미지원).

### 빌드 및 테스트
APK 빌드 시 Android NDK로 Companion ZIP을 생성해 함께 번들링합니다. 단독 ZIP은 `bash companion/build_companion.sh` 실행 시 `artifacts/`에 출력됩니다.  
서명된 릴리스 빌드에는 환경 변수 `GALAXY_CODEC_SIGNING_PROPERTIES`에 저장소 외부의 서명 프로퍼티 파일 경로를 지정하세요.

```bash
./gradlew -Pkotlin.incremental=false :app:testDebugUnitTest :app:lintRelease :app:assembleRelease
```

네이티브 C++ 단위 테스트(`AptxAdaptiveCodecTest`, `AptxLlCodecTest`, `SbcXqCodecTest`, `Lhdcv5RuntimePatchTest`, `AvdtTransientRetryTest`, `ElfScannerTest`, `SinkCodecTest`, `AacLatmParserTest`, `AacSinkDecoderTest`)는 `app/src/test/cpp`에 있습니다.

</details>

---

## 감사의 글 및 출처

- **BT NVM 교체 및 QHS 지원**: 아래 저장소의 BT NVM 교체 방식을 참고하여 QHS 지원을 구현할 수 있었습니다. **EmilyTsum**님과 **lukemarshburn**님께 감사드립니다:
  - [EmilyTsum/Shizuka](https://github.com/EmilyTsum/Shizuka)
  - [EmilyTsum/shizuka-galaxy](https://github.com/EmilyTsum/shizuka-galaxy)
  - [lukemarshburn/Shizuka](https://github.com/lukemarshburn/Shizuka)
- **Android 17 / One UI 9용 삼성 LHDC v5 수정**: 삼성 LHDC v5 인코더 수정 설계를 공개해 주신 **`@Fexture69`**님께 감사드립니다.

---

## 라이선스 및 링크

- [MIT License](../LICENSE)
- [aptX Adaptive / Lossless (QHS) Specifications & Constraints](APTX_ADAPTIVE_LOSSLESS_SPECS.en.md)
- [OneUI Mods](https://github.com/OneUI-Mods)
- [OneUI Mods Manager](https://github.com/OneUI-Mods/OneUIModsManager)
- [Issues](https://github.com/OneUI-Mods/GalaxyCodecTools/issues)

## 개발 후원하기

이 프로젝트가 도움이 되었다면 [GitHub Sponsors](https://github.com/sponsors/ryuya0124)를 통해 개발을 후원해 주세요.

[![개발 후원하기](https://img.shields.io/badge/Sponsor-EA4AAA?style=for-the-badge&logo=githubsponsors&logoColor=white)](https://github.com/sponsors/ryuya0124)
