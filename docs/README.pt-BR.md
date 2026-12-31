# Galaxy Codec Tools

[日本語](../README.md) | [English](../README.en.md) | [한국어](README.ko.md) | [简体中文](README.zh-CN.md) | [繁體中文](README.zh-TW.md) | [Русский](README.ru.md) | **Português (BR)** | [Bahasa Indonesia](README.id.md) | [Türkçe](README.tr.md) | [Español](README.es.md)

**Versão mais recente `v0.3.42`**

Um módulo Vector (Xposed) para dispositivos Samsung Galaxy com Snapdragon que desbloqueia e expande codecs de áudio Bluetooth restritos e adiciona modo receptor.  
Use **aptX HD, aptX Adaptive, aptX Lossless, LHDC v5, Opus e SBC XQ**, ou transforme seu Galaxy em um **receptor de áudio Bluetooth (A2DP Sink)**.

---

## O que ele faz

- **Desbloquear codecs Bluetooth restritos**: ativa **aptX HD**, **LHDC v5** e **Opus (A2DP)** junto aos codecs originais **SBC / AAC / aptX / LDAC / SSC**.
- **Aba Controles de áudio (Audio Control — alternância ao vivo no app)**: confira e altere em tempo real o codec A2DP conectado, taxa de amostragem, profundidade de bits, modo de canal, qualidade LDAC, taxa de bits do LHDC v5, SBC XQ e modo de baixa latência (LL / ULL), além de ativar/desativar LE Audio por dispositivo, perfil/configuração de saída e modo jogo diretamente no app sem precisar ir e voltar das Opções do Desenvolvedor (com sincronização bidirecional com as configurações do sistema).
- **Melhorias de LHDC v5 (patch em tempo de execução para Android 17 / One UI 9 e seletor de taxa de bits)**:
  - Aplica automaticamente patches seguros em tempo de execução, validados por padrão de instruções ARM64 (verificações de overflow, configuração de codec SEH e tratamento de fila de áudio duplo), para corrigir falhas de reprodução e travamentos no codificador LHDC v5 nativo da Samsung no Android 17 / One UI 9.
  - Escolha a **taxa de bits do LHDC v5** diretamente na aba **Controles de áudio** (Audio Control): **Automático (Auto) / 500 kbps / 900 kbps / 1000 kbps** (o dispositivo receptor pode limitar a taxa de bits efetiva).
- **Expansão SBC XQ (Dual Channel até o limite de EDR 3M)**:
  - Expande o SBC padrão (até 328 kbps) em dispositivos compatíveis com Dual Channel para até **618 kbps em 44,1 kHz (bitpool 53)** e **648 kbps em 48 kHz (bitpool 51)**.
  - Escolha entre **Desativado**, **Automático (recomendado — maior bitpool suportado dentro de EDR 3M)**, **EDR 3M · Qualidade máxima (618 / 648 kbps)**, **EDR 3M · Estável (552 / 600 kbps, bitpool 47)** ou **EDR 2M · Estável (453 / 492 kbps, bitpool 38)**.
  - **Alternância ao vivo entre codificador padrão (software AOSP) e offload da Samsung**: como o ADSP da Samsung suporta apenas Joint Stereo e Mono para SBC, o gate dinâmico de offload alterna somente o SBC ao vivo entre o codificador por software AOSP e o offload da Samsung — mudanças de modo e ativação/desativação (SBC padrão ⇔ SBC XQ) entram em vigor imediatamente sem reiniciar o Bluetooth (desligar/ligar), mantendo o offload ADSP intacto para todos os outros codecs (apenas em ambientes sem suporte o banner de sincronização orienta o reinício). O patch do Bluetooth Audio HAL do Companion também desbloqueia as restrições de **Dual Channel (modo de canal) e taxa de amostragem (44,1 / 48 kHz)**. Dispositivos incompatíveis, bitpool insuficiente ou configurações rejeitadas voltam automaticamente para o SBC padrão.
- **aptX Adaptive e aptX Lossless (experimental)**: instale o módulo Companion integrado para ativar **aptX Adaptive (44,1 / 48 / 96 kHz)** e **aptX Lossless (QHS, 44,1 kHz)** via Snapdragon ADSP.
- **Estabilidade QHS / aptX Adaptive e recuperação de conexão**:
  - Rastreamento aprimorado das respostas de configuração A2DP da Samsung e lógica de novas tentativas permitem recuperação automática de falhas na negociação AVDTP do aptX Adaptive e sincronização precisa do estado QHS.
  - **Recuperação de fallback para o alto-falante em conexões multiponto, primeira conexão após reinicialização e troca do SBC XQ**: detecta falhas de registro da saída A2DP que redirecionam o áudio para o alto-falante do celular (incluindo primeira conexão após reiniciar, multiponto, troca do SBC XQ e chamadas VoIP) e restaura automaticamente o roteamento Bluetooth.
  - **Reinício do processo Bluetooth no app e banner de sincronização**: exibe um banner de sincronização sempre que as configurações divergem do estado atual do Bluetooth (como hooks inativos ou ambientes que exigem reinício para alternar o codificador SBC) e permite reiniciar `com.android.bluetooth` com um toque (requer root).
- **Offload de hardware ADSP e estabilização AVDTP**: expande o offload de hardware ADSP para **aptX HD**, **AAC** e **LDAC**, oferecendo menor consumo de energia e reprodução mais estável. A nova tentativa automática genérica contra rejeições temporárias por conflito no AVDTP `SETCONFIG` evita fallbacks indesejados no offload de AAC e durante a troca de codecs.
- **Prioridade de codecs e modo de baixa latência**: escolha entre ordem original, prioridade de alta qualidade, prioridade de baixa latência ou ordem personalizada, além do modo opcional de Baixa Latência (LL / ULL).
- **Troca rápida de taxa de amostragem (kHz)**: hooks orientados a eventos no `system_server` (zero ativações em repouso) evitam silenciamentos e fade-ins desnecessários durante mudanças de configuração A2DP. Em dispositivos compatíveis, o patch do Audio Policy Manager (APM) do Companion reduz ainda mais o tempo até o áudio voltar.
- **Melhorias de LE Audio (experimental)**: remove as restrições da Samsung para fones dual-mode de terceiros (Bluetooth Classic + LE Audio). Redescubra e conecte-os com um toque sem precisar parear novamente.
  - **Perfis de reprodução**: em fones compatíveis, incluindo modelos estéreo 2-ASE, priorize qualidade de áudio (por exemplo, quadros de 155 bytes) ou baixa latência (quadros de 7,5 ms e modo jogo). Um breve silenciamento via VCP reduz estalos ao alternar modos.
  - **Auracast**: prioriza transmissões de alta qualidade em 48 kHz e desbloqueia o assistente BASS para escolher transmissões direto do celular em fones compatíveis de terceiros.
  - **Extensões de fabricante (experimental, opcional)**: ativa extensões para **aptX Adaptive LE / aptX Lite**. Tanto o celular quanto os fones precisam oferecer suporte ao codec.
- **Chamadas HFP em alta qualidade (32 kHz SWB)**: desbloqueia **HFP LC3-SWB** e **aptX Voice** (Qualcomm SWB) em fones compatíveis.
- **Controles de chamada e microfone (opcional)**:
  - **Manter reprodução em alta qualidade durante chamadas de apps (VoIP)**: reduz rebaixamento de codec e fallback para o alto-falante em chamadas do Discord, LINE e chat de voz em jogos (incluindo apps VoIP integrados ao Telecom e antes do início da reprodução). Ouça pelos fones via Bluetooth Classic (A2DP) ou LE Audio (48 kHz) usando o microfone interno do celular. O roteamento volta automaticamente ao padrão original em chamadas telefônicas comuns (incluindo recebidas) e com fones com fio ou USB.
  - **Desativar microfone do fone Bluetooth**: bloqueia a entrada de microfone Bluetooth para gravações, reconhecimento de voz e VoIP, priorizando o microfone interno do celular. Microfones com fio/USB e chamadas celulares normais não são afetados.
- **Modo receptor Bluetooth (A2DP Sink)**: receba áudio de alta qualidade **AAC / SBC / Opus** de um iPhone, Mac ou outro dispositivo Android no seu Galaxy sem desativar a reprodução normal em fones.
- **Localização completa em 10 idiomas**: disponível em inglês, japonês, coreano, chinês simplificado, chinês tradicional, russo, português (Brasil), indonésio, turco e espanhol, com suporte ao idioma por aplicativo do Android 13+ (`locales_config.xml`). O hook do app Configurações para a lista de Codecs de Áudio Bluetooth nas Opções do Desenvolvedor também traduz os sufixos de codecs não suportados em todos os 10 idiomas.
- **Compatibilidade integrada e diagnóstico ao vivo**: confira os codecs suportados na aba **Codecs** e inspecione o estado dos hooks ou execute uma **captura ADSP ao vivo** de 3 segundos (QHS, nível Bluetooth, nível do codificador / estado Lossless) em **Diagnóstico**.

---

## Codecs suportados

**A2DP**

| Codec | Envio (Source) | Recepção (Sink) | Offload ADSP | Requisitos | Observações |
|---|:---:|:---:|:---:|---|---|
| **aptX Lossless** | ✅ | — | Dedicado | Companion + QHS ativado (geralmente aplicado ao vivo, sem reiniciar) | **Somente 44,1 kHz.** Requer Wi-Fi 5/6 GHz (ou Wi-Fi desligado) e fone compatível |
| **aptX Adaptive** | ✅ | — | Dedicado | Companion (geralmente aplicado ao vivo, sem reiniciar) | 44,1 / 48 / 96 kHz (24 bits). Baixa latência (LL/ULL) apenas em 48 kHz |
| **aptX HD** | ✅ | — | ✅ | Apenas o app | Suporta offload por software e hardware |
| **LHDC v5** | ✅ | — | — | Apenas o app | Desbloqueia o codificador nativo. Inclui patch em tempo de execução para Android 17 / One UI 9 e seletor de bitrate (Auto / 500 / 900 / 1000 kbps) |
| **Opus (A2DP)** | ✅ | ✅ | — | Apenas o app | Suportado para envio e recepção |
| **LDAC** | ✅ (original) | — | ✅ (opcional) | Apenas o app (\*) | \*Companion recomendado para todos os modos de qualidade (offload desativado por padrão) |
| **AAC** | ✅ (original) | ✅ | ✅ | Apenas o app | Recepção de alta qualidade a partir de iPhone / Mac |
| **SBC XQ** | ✅ (opcional) | — | — (AOSP SW) | Apenas o app (troca ao vivo) | Dual Channel até 618 / 648 kbps (44,1 / 48 kHz); alternável com SBC padrão |
| **aptX / SBC / SSC** | ✅ (original) | Apenas SBC ✅ | ✅ (original) | Apenas o app | Codecs originais continuam totalmente disponíveis |

- Os codecs desbloqueados também aparecem na aba **Controles de áudio** e nas Opções do Desenvolvedor (**Codec de áudio Bluetooth**), e as taxas de amostragem (44,1 / 48 / 96 kHz) podem ser alternadas ao vivo durante a reprodução.
- Para detalhes sobre comportamento, limitações e medições reais de ADSP do aptX Adaptive / Lossless, consulte [aptX Adaptive / Lossless (QHS) Specifications & Constraints](APTX_ADAPTIVE_LOSSLESS_SPECS.en.md).

**LE Audio / HFP**

| Tipo | Codec / Recurso | Taxa de amostragem | Processamento | Observações |
|---|---|---|---|---|
| LE Audio | **LC3** | 16 / 24 / 32 / 48 kHz | ADSP | Codec original com perfis de Alta qualidade e Baixa latência |
| LE Audio | **Opus / Opus Hi-Res** | 48 / 96 kHz | ADSP | Opcional. Requer suporte no celular e nos fones |
| LE Audio | **Auracast** | 24 / 48 kHz | ADSP | Prefere transmissões em 48 kHz. Selecione transmissões para fones de terceiros com suporte a BASS |
| LE Audio | **aptX Adaptive LE / aptX Lite** | 48 / 96 kHz | HAL / ADSP | Experimental, opcional. Requer suporte da Bluetooth HAL do celular e dos fones |
| HFP | **HFP LC3-SWB** | 32 kHz | ADSP / Controlador | Ativa LC3-SWB em fones compatíveis mesmo quando não configurado ou desativado |
| HFP | **aptX Voice** | 32 kHz | ADSP | Qualcomm SWB. Permanece ativo ao iniciar o reconhecimento de voz |

---

## Requisitos

| Item | Requisito |
|---|---|
| **Dispositivo** | **Samsung Galaxy com Snapdragon** (`arm64-v8a`), incluindo as séries Galaxy S23 / S24 / S25 / S26.<br>**Testado no Galaxy S26 Ultra.** A disponibilidade dos recursos varia conforme o modelo e a versão do sistema.<br>※ **Modelos Exynos / MediaTek não são suportados** (ignorados automaticamente) |
| **Sistema operacional** | Android 14–17+ (One UI 6.1–9+) |
| **Obrigatório** | **Vector** (libxposed API 102 com suporte a hooks de módulos nativos) |
| **Opcional** | **Root (KernelSU / APatch / Magisk)** é necessário para instalar o Companion (incluindo patch APM, aptX Adaptive / Lossless e patch BT Audio HAL), reiniciar o processo Bluetooth pelo aplicativo ou executar a captura ADSP ao vivo. Alguns ambientes também exigem um metamódulo de montagem, como o Hybrid Mount. |

---

## Início rápido

1. Instale o APK assinado pelo [OneUI Mods Manager](https://github.com/OneUI-Mods/OneUIModsManager) ou em [Releases](https://github.com/OneUI-Mods/GalaxyCodecTools/releases).
2. Ative **Galaxy Codec Tools** no **Vector** e selecione os escopos:
   - **Bluetooth** (`com.android.bluetooth`) — **Obrigatório**
   - **Configurações** (`com.android.settings`) — Recomendado (para a lista de codecs nas Opções do Desenvolvedor)
   - **Estrutura do sistema** (`system`) — ativa hooks do `system_server` para troca rápida de taxa de amostragem, recuperação de fallback do alto-falante e controles de chamada/microfone (reprodução VoIP em alta qualidade / desativar microfone Bluetooth). Reinicie após ativar.
3. Desligue e ligue o Bluetooth novamente (ou use **Reiniciar processo Bluetooth** no app / reinicie o aparelho), depois abra **Diagnóstico** no app para confirmar que os hooks estão ativos.

---

## Como usar o Companion (Opcional)

1. Na aba **Configurações** do app, em **aptX Adaptive (R2.1 / R2.2)**, toque em **Instalar módulo integrado** e conceda permissão root.
2. O Companion normalmente é **aplicado ao vivo na hora, com 0 reinicializações do aparelho** (sem precisar de reinicialização completa nem soft reboot), por meio de `mount --bind` e do reinício automático dos processos Audio HAL, `audioserver` e Bluetooth (a reinicialização só é orientada nos ambientes em que a aplicação ao vivo não for possível).
   - O patch APM para troca rápida também é aplicado nos dispositivos compatíveis. Verifique `apm_fast_switch` em `[Snapshot]` no relatório de diagnóstico para ver o status.
3. Para usar aptX Adaptive, ative **aptX Adaptive (R2.1 / R2.2)** e conecte fones compatíveis (reconecte-os caso já estejam conectados).
4. Para testar **aptX Lossless (QHS, experimental)**, ative **aptX Lossless** na mesma tela — o QHS também é **aplicado ao vivo no ato, sem reiniciar o aparelho**, via `mount --bind` e reinício automático do Audio HAL / `audioserver` / Bluetooth (a reinicialização só será solicitada se a aplicação ao vivo não estiver disponível no seu ambiente).
   - **Nenhuma partição do sistema ou firmware assinado é modificada.** Tudo funciona exclusivamente via overlay em memória, sendo prático e seguro mesmo em ambientes **temproot** (desativar ou reiniciar restaura as configurações originais).
   - Durante a reprodução, abra **Diagnóstico** e toque em **Capturar dados ADSP ao vivo (3 s)** para verificar em tempo real o estado QHS, o nível Bluetooth e o estado do codificador Lossless.

---

## Bom saber

- **Use Wi-Fi 5 GHz / 6 GHz (ou Wi-Fi desligado) para aptX Lossless / altas taxas em 96 kHz**: permanecer no Wi-Fi 2,4 GHz ativa a coexistência com Bluetooth e limita o nível do link, impedindo o Lossless e reduzindo a taxa de bits em 96 kHz.
- **O modo de Baixa Latência (LL / ULL) funciona apenas em 48 kHz**: 44,1 kHz (Lossless) e 96 kHz usam automaticamente o modo HQ. Desative-o se ocorrerem mais falhas no áudio.
- **Alternando o SBC XQ**: em ambientes compatíveis com o gate dinâmico de offload, ativar ou desativar o SBC XQ (SBC padrão ⇔ SBC XQ) e trocar entre os modos têm efeito imediato sem reiniciar o Bluetooth (apenas em ambientes não compatíveis o banner de sincronização orientará a reiniciar o processo Bluetooth).
- **Limite de slots do receptor (A2DP Sink)**: com todos os 8 codecs de envio (Source) ativados, o lado receptor (Sink) pode anunciar **SBC + um outro codec (AAC por padrão)**. Desative um codec de envio desbloqueado se quiser ativar tanto AAC quanto Opus para recepção.
- **Solução de problemas**: se o som parar ou se comportar de forma inesperada, desative a opção correspondente e reinicie o processo Bluetooth, ou redefina a proteção contra falhas em **Diagnóstico**. Remover o módulo e reiniciar sempre restaura o comportamento original.

---

<details>
<summary><strong>Detalhes técnicos, proteções de segurança e instruções de build (Desenvolvedores)</strong></summary>

### Arquitetura e segurança
- **Varredura dinâmica de binários e DexKit**: localiza os alvos de hook em `libbluetooth_jni.so` por correspondência de padrões de instruções ARM64 e DexKit (com cache persistente versionado), sem depender de offsets fixos ou Build IDs.
- **Patch em tempo de execução do LHDC v5**: verifica padrões do codificador LHDC v5 e caminhos relacionados em `libbluetooth_jni.so`, ignorando a aplicação em caso de divergência ou conflito para corrigir com segurança os problemas de reprodução no Android 17 / One UI 9.
- **Proteção exclusiva para Snapdragon**: ignora hooks automaticamente em dispositivos que não sejam Qualcomm.
- **CrashGuard**: pausa os hooks afetados após travamentos repetidos na inicialização para evitar loops de falhas.
- **Fallback QHS em 4 camadas**: validação estrita de comprimento TLV (rejeita arquivos assinados, bytes excedentes ou tags desconhecidas), rastreamento de build/hash OTA, desativação automática em inicialização incompleta e detecção de falhas da Bluetooth HAL com reversão automática.
- **SystemAudioSync orientado a eventos**: os hooks de `system_server` operam por eventos com zero ativações em repouso.
- **Gerenciamento do Companion**: detecta módulos Companion ativos desatualizados ao iniciar e gerencia instalação/atualizações pelo banner de Configurações.
- **Exportação de logs de diagnóstico**: armazena até 400 eventos cronológicos com endereços MAC anonimizados (`<MAC>`) para salvar, compartilhar ou copiar.
- **Não suportado**: TWS+ legado (link duplo), dispositivos somente mono, codificação aptX Adaptive por software, aptX Adaptive como A2DP Sink e LC3Q (apenas decodificador ADSP, sem codificador para transmissão).

### Build e testes
O build do APK gera e empacota o ZIP do Companion usando o Android NDK. Execute `bash companion/build_companion.sh` para gerar um ZIP avulso em `artifacts/`.  
Defina `GALAXY_CODEC_SIGNING_PROPERTIES` apontando para um arquivo externo de propriedades de assinatura para builds de release assinados.

```bash
./gradlew -Pkotlin.incremental=false :app:testDebugUnitTest :app:lintRelease :app:assembleRelease
```

Os testes unitários nativos em C++ (`AptxAdaptiveCodecTest`, `AptxLlCodecTest`, `SbcXqCodecTest`, `Lhdcv5RuntimePatchTest`, `AvdtTransientRetryTest`, `ElfScannerTest`, `SinkCodecTest`, `AacLatmParserTest`, `AacSinkDecoderTest`) ficam em `app/src/test/cpp`.

</details>

---

## Agradecimentos e créditos

- **Substituição de BT NVM e suporte a QHS**: obrigado a **EmilyTsum** e **lukemarshburn** — consultar os repositórios abaixo sobre como substituir o BT NVM tornou possível o suporte a QHS:
  - [EmilyTsum/Shizuka](https://github.com/EmilyTsum/Shizuka)
  - [EmilyTsum/shizuka-galaxy](https://github.com/EmilyTsum/shizuka-galaxy)
  - [lukemarshburn/Shizuka](https://github.com/lukemarshburn/Shizuka)
- **Correção Samsung LHDC v5 para Android 17 / One UI 9**: obrigado a **`@Fexture69`** por publicar o design de correção do codificador LHDC v5 da Samsung.

---

## Licença e links

- [MIT License](../LICENSE)
- [aptX Adaptive / Lossless (QHS) Specifications & Constraints](APTX_ADAPTIVE_LOSSLESS_SPECS.en.md)
- [OneUI Mods](https://github.com/OneUI-Mods)
- [OneUI Mods Manager](https://github.com/OneUI-Mods/OneUIModsManager)
- [Issues](https://github.com/OneUI-Mods/GalaxyCodecTools/issues)

## Apoie o desenvolvimento

Se este projeto é útil para você, considere apoiar meu trabalho pelo [GitHub Sponsors](https://github.com/sponsors/ryuya0124).

[![Apoie o desenvolvimento](https://img.shields.io/badge/Sponsor-EA4AAA?style=for-the-badge&logo=githubsponsors&logoColor=white)](https://github.com/sponsors/ryuya0124)
