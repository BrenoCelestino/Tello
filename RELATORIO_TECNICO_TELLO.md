# Relatório Técnico de Engenharia Reversa e Modernização — DJI / Ryze Tello (`tello.apk` → `Tello Modern`)

> **Escopo & Isolamento:** Toda a investigação, clonagem do repositório [`morluto/rea`](https://github.com/morluto/rea), provisionamento de SDKs/ferramentas e compilação foi executada de forma **100% isolada** dentro da pasta do projeto (`C:\Users\breno\Desktop\Tello\`), sem instalações globais no sistema operacional.

---

## 1. Sumário Executivo e Ambiente Isolado

### 1.1 Ambiente Provisionado Localmente
| Componente | Caminho Isolado no Projeto | Versão / Função |
|---|---|---|
| Python Virtualenv | `.venv\` | Python 3.14.7 — análise estática DEX/ELF/APK |
| Repositório REA (clone) | `rea\` | `https://github.com/morluto/rea` (documentação, bridges e especificação) |
| CLI REA local | `.tools\rea-cli\` | `rea-agents@6.10.1` executado via `scripts\env.ps1` |
| JADX Headless MCP | `.tools\jadx-headless-mcp-0.7.1-all.jar` | Motor de análise estática DEX pinado pelo REA 6.10.1 (`sha256: 6e5eacf5...`) |
| Apktool | `.tools\apktool\apktool_3.0.3.jar` | Decodificação de `resources.arsc`, strings e manifesto |
| JDK Portátil | `.tools\jdk21\` | Eclipse Temurin OpenJDK `21.0.13.1` LTS |
| Node.js Portátil | `.tools\node24\` | Node.js `v24.22.3` |
| Gradle Portátil | `.tools\gradle\` | Gradle `8.11.1` (executado sempre com `--no-daemon`) |
| Android SDK | `.tools\android-sdk\` | `platforms;android-35`, `build-tools;35.0.0`, `platform-tools` (`aapt2`, `apksigner`) |
| Evidências Extraídas | `analysis\` | Outputs JSON do REA (`rea_*.json`), `deep_static_report.json`, mapas de classes |

---

## 2. Análise Forense do APK Original (`software/tello.apk`)

### 2.1 Identidade, Assinatura e Manifesto (REA + Análise Estática)
Dados verificados diretamente via `rea inspect-apk-signature`, `rea inspect-android-package`, `rea decode-android-resources` e inspeção direta do `AndroidManifest.xml`:

- **Arquivo:** `software/tello.apk` — `31.618.407 bytes` (`SHA-256: b55f2e62cd4dff960e855a549c978f611f82683e86134a4bc9f2092b3703a8af`)
- **Pacote / Versão:** `com.ryzerobotics.tello` — `versionName="1.6.8.0"`, `versionCode="160800"`
- **SDK declarado:** `minSdkVersion=18` (Android 4.3), `targetSdkVersion=30` (Android 11), `compileSdkVersion=30`
- **Assinatura:** Esquemas **v1 (JAR)** + **v2 (APK Signature Scheme v2)**, certificado autoassinado `CN=tello`, serial `1A9B4633`, validade `2018-01-09` a `2043-01-03`, SHA-256 do certificado `53c78b9d025b16620569dd06d17fd49246749f9fe8eb47f6472bbc819ba1f878` (sem assinatura v3/v3.1).
- **Componentes de UI / Serviços declarados:**
  - `Application`: **`s.h.e.l.l.S`** (`android:appComponentFactory="s.h.e.l.l.A"`) — *wrapper do empacotador iJiami em vez da classe real `MyApplication`*.
  - Principais Activities: `SplashActivity` (`MAIN`/`LAUNCHER`), `TelloCameraActivity` (cockpit de voo/FPV), `FlightModeActivity`, `FirmwareUpgradeActivity`, `IMUCalibrationActivity`, `MoreSettingActivity`, `SmallpicActivity`, `HandlePicActivity`, `HandleVidActivity`, `VideoCropActivity`, `VRPlayerActivity`, `PhotoEditNewActivity`, `ConnectGuideActivity`.
  - Serviços: `com.baidu.location.f` (`:remote`), `com.xj.gamesir.sdk.bluetooth.GamesirService`, `BluetoothBLeService`, `FloatWindowService`.
- **Permissões declaradas no APK antigo:** `INTERNET`, `ACCESS_NETWORK_STATE`, `ACCESS_WIFI_STATE`, `CHANGE_WIFI_STATE`, `ACCESS_COARSE_LOCATION`, `ACCESS_FINE_LOCATION`, `READ_EXTERNAL_STORAGE`, `WRITE_EXTERNAL_STORAGE`, `BLUETOOTH`, `BLUETOOTH_ADMIN`, `SYSTEM_ALERT_WINDOW`, `WAKE_LOCK`, `VIBRATE`, `RECEIVE_BOOT_COMPLETED`, `USE_CREDENTIALS`, `com.android.launcher.permission.READ_SETTINGS`.

### 2.2 Diagnóstico da Proteção Comercial (iJiami Enterprise)
A inspeção do `classes.dex` (`7.067.956 bytes`, `5.722` classes, `44.917` strings) via script de parser Dalvik + verificação via `rea inspect-android-method` revelou que o APK original é protegido por **iJiami Enterprise (爱加密)**:

1. **Substituição do ciclo de inicialização:** O `AndroidManifest.xml` substitui o `Application` real (`com.ryzerobotics.tello.common.base.MyApplication`) por `s.h.e.l.l.S` e o `AppComponentFactory` por `s.h.e.l.l.A`.
2. **Carregamento de packer nativo e payload criptografado:** No `attachBaseContext()` / `onCreate()` de `s.h.e.l.l.S` / `s.h.e.l.l.N`, o packer extrai `assets/ijm_lib/<abi>/libexec.so`, verifica integridade/assinatura contra `assets/signed.bin` (`37.808 B`), descriptografa `assets/ijiami.ajm` (`667.978 B`) e carrega os corpos de métodos em memória via hooks nativos na VM ART.
3. **Extração / Apagamento do bytecode Dalvik:**
   - **Total no `classes.dex`:** `16.326` métodos com bytecode apagado (`return-void` seguido de zeros) contra `30.005` métodos intactos (majoritariamente bibliotecas `com.google.protobuf`, `android.support.*`, `com.google.gson` e `<clinit>`).
   - **No pacote principal `com.ryzerobotics.tello.*`:** **`3.419` de `3.603` métodos (~94,9%) foram apagados**.
   - **Evidência direta via REA (`rea inspect-android-method`):**
     - `com.ryzerobotics.tello.gcs.core.cmd.ZOCmdSendManager.a(byte)` retornou corpo vazio: `/* JADX WARN: Invalid debug info offset */ public void a(byte b) { }`.
     - `com.ryzerobotics.tello.gcs.core.cmd.d.a()` retornou corpo vazio: `/* JADX WARN: Invalid debug info offset */ public void a() { }`.
     - Apenas inicializadores estáticos de tabelas de constantes (`<clinit>`), como `com.ryzerobotics.tello.gcs.core.a.<clinit>` (`CRC-16`) e `com.ryzerobotics.tello.gcs.core.b.<clinit>` (`CRC-8`), permaneceram intactos no DEX.

### 2.3 Por que `tello.apk` falha no Android Moderno (Android 12–16)
1. **Quebra do `libexec.so` (iJiami) no ART moderno:** A versão embarcada do `libexec.so` (~2020) depende de offsets internos não públicos de `libart.so` (`ArtMethod`, `DexFile`, `ClassLinker`) do Android 5–11. No Android 12+ (especialmente 13–16), essas estruturas mudaram, causando *crash* imediato (`SIGSEGV` / `Abort`) na inicialização antes de restaurar os 16.326 métodos.
2. **Incompatibilidade crítica de ABI em `lib/arm64-v8a/libjpegbither.so`:** Conforme verificado no cabeçalho ELF, o arquivo `lib/arm64-v8a/libjpegbither.so` (`230.784 B`) tem `EI_CLASS = 1` e `e_machine = 40 (EM_ARM)` — ou seja, é um binário **ARM 32-bit copiado por engano dentro da pasta `arm64-v8a`**, falhando em dispositivos Android modernos 64-bit-only (Pixel 7/8/9+, Snapdragon recentes sem tradução 32-bit).
3. **Alinhamento de páginas ELF de 4 KB (`0x1000`):** As bibliotecas `armeabi-v7a`, `libexec.so` e `libjpegbither.so` possuem `PT_LOAD` alinhado em `0x1000` (4 KB), incompatível com a exigência de 16 KB (`0x4000`) de dispositivos Android 15/16 modernos caso fossem recompiladas nativamente.
4. **Roteamento de Rede Wi-Fi sem Internet:** O Android moderno desconecta ou contorna interfaces Wi-Fi sem saída para a Internet (`TELLO-XXXXXX`) enviando pacotes UDP para `192.168.10.1` pela rede móvel (4G/5G), a menos que o app utilize `ConnectivityManager.bindProcessToNetwork(wifiNetwork)` ou `Network.bindSocket(datagramSocket)`.
5. **Permissões e Manifest legados:** O APK antigo usa `WRITE_EXTERNAL_STORAGE` / `READ_EXTERNAL_STORAGE` (substituídos por `MediaStore` / `READ_MEDIA_*`), exige `ACCESS_FINE_LOCATION` em vez de `NEARBY_WIFI_DEVICES` (`neverForLocation`) no Android 13+, depende de `android.support.*` v26.1.0 e omite regras modernas de `android:exported`.
6. **Impossibilidade de recompilação direta do APK original:** Como 94,9% dos métodos de `com.ryzerobotics.tello.*` não existem em bytecode no `classes.dex` (estão criptografados em `ijiami.ajm` e vinculados a `signed.bin`), reempacotar com Apktool e reassinar mantém os métodos vazios (se remover `s.h.e.l.l.S`) ou dispara o anti-tamper e o crash de ART (se mantiver `s.h.e.l.l.S`). A solução correta de engenharia é reconstruir o controlador limpo em Kotlin/AndroidX nativo moderno com o protocolo exato.

---

## 3. Inventário Completo de Todos os Binários do APK Original

### 3.1 Artefatos Principais, DEX, Recursos e Arquivos de Proteção
| Caminho no APK | Tamanho (Bytes) | SHA-256 (prefixo) | Papel / Conteúdo |
|---|---:|---|---|
| `classes.dex` | 7.067.956 | `7d94f86880d0cd59...` | Código Dalvik principal (`5.722` classes; `16.326` métodos apagados pelo packer) |
| `resources.arsc` | 728.464 | `290f86cfb8aa8ffa...` | Tabela binária de recursos compilados (`aapt`) |
| `AndroidManifest.xml` | 12.824 | `60be57172d6fadd8...` | Manifesto binário (AXML) apontando para `s.h.e.l.l.S` |
| `assets/ijiami.ajm` | 667.978 | `63e32da786757cd2...` | Repositório criptografado dos corpos Dalvik restaurados em runtime |
| `assets/signed.bin` | 37.808 | `9ecdbe0d2a3ef97d...` | Metadados de verificação de assinatura / integridade do packer iJiami |
| `assets/af.bin` | 53.872 | `94425972b8aade04...` | Payload auxiliar interno (binário proprietário embarcado nos assets) |
| `assets/asr/common.jet` | 9.781.778 | `53fbde871adf7c20...` | Banco acústico / modelo offline de voz/áudio |

### 3.2 Bibliotecas Nativas ELF (`.so`) — `lib/arm64-v8a/`, `lib/armeabi-v7a/` e `assets/ijm_lib/`
| Caminho no APK | Tamanho | Arquitetura ELF | `PT_LOAD` Align | Dependências (`DT_NEEDED`) | Funções JNI / Papel |
|---|---:|---|---|---|---|
| `assets/ijm_lib/arm64-v8a/libexec.so` | 474.220 | AArch64 (64b) | `0x10000`, `0x1000` | `libandroid`, `libc`, `libdl`, `liblog`, `libm` | Motor nativo iJiami (hooks ART + decodificação `ijiami.ajm`) |
| `assets/ijm_lib/armeabi/libexec.so` | 442.816 | ARM (32b) | `0x1000`, `0x1000` | `libandroid`, `libc`, `libdl`, `liblog`, `libm` | Motor nativo iJiami (ARM 32-bit) |
| `assets/ijm_lib/x86/libexec.so` | 446.508 | x86 (32b) | `0x1000`, `0x1000` | `libandroid`, `libc`, `libdl`, `liblog`, `libm` | Motor nativo iJiami (emulador x86) |
| `assets/ijm_lib/x86_64/libexec.so` | 475.372 | x86_64 (64b) | `0x1000`, `0x1000` | `libandroid`, `libc`, `libdl`, `liblog`, `libm` | Motor nativo iJiami (emulador x86_64) |
| `lib/arm64-v8a/libdreamDroneParser.so` | 9.992 | AArch64 (64b) | `0x10000`, `0x10000` | `libc`, `libdl`, `liblog`, `libm` | **5 JNI (`com.sdk.DreamDroneParser`)**: `decodeVideoWH`, `getWidth`, `getHeight`, `yuv420pToyuv420sp`, `yuv420spToyuv420p` |
| `lib/armeabi-v7a/libdreamDroneParser.so` | 13.464 | ARM (32b) | `0x1000`, `0x1000` | `libc`, `libdl`, `liblog`, `libm` | Mesmas 5 funções JNI em ARM 32-bit |
| `lib/arm64-v8a/libijkffmpeg.so` | 2.419.360 | AArch64 (64b) | `0x10000`, `0x10000` | `libc`, `libdl`, `libm`, `libz` | FFmpeg embarcado para decodificação/remux H.264/MP4 (`IjkPlayer`) |
| `lib/armeabi-v7a/libijkffmpeg.so` | 3.162.360 | ARM (32b) | `0x1000`, `0x1000` | `libc`, `libdl`, `libm`, `libz` | FFmpeg embarcado (ARM 32-bit) |
| `lib/arm64-v8a/libijkplayer.so` | 294.864 | AArch64 (64b) | `0x10000`, `0x10000` | `libandroid`, `libc`, `libdl`, `libijkffmpeg`, `libijksdl`, `liblog`, `libm` | **2 JNI**: `Java_createByCodecName`, `Java_createVideoFormat` (pipeline player) |
| `lib/armeabi-v7a/libijkplayer.so` | 124.840 | ARM (32b) | `0x1000`, `0x1000` | idem | idem (ARM 32-bit) |
| `lib/arm64-v8a/libijksdl.so` | 481.112 | AArch64 (64b) | `0x10000`, `0x10000` | `libEGL`, `libGLESv2`, `libOpenSLES`, `libandroid`, `libijkffmpeg`, ... | **19 JNI**: bridge `MediaCodec` + renderizador EGL/GLESv2 (`configure_surface`, `dequeueInputBuffer`, `dequeueOutputBuffer`, etc.) |
| `lib/armeabi-v7a/libijksdl.so` | 210.432 | ARM (32b) | `0x1000`, `0x1000` | idem | idem (ARM 32-bit) |
| `lib/arm64-v8a/libGamesir.so` | 72.400 | AArch64 (64b) | `0x10000`, `0x10000` | `libc`, `libdl`, `liblog`, `libm` | **32 JNI**: SDK Bluetooth/BLE de controles físicos GameSir (`decryJoyData`, `setBTMac`, mapeamento ABXY/analógicos) |
| `lib/armeabi-v7a/libGamesir.so` | 9.572 | ARM (32b) | `0x1000`, `0x1000` | `libc`, `libdl`, `liblog`, `libm` | **2 JNI**: `decryJoyData`, `setBTMac` |
| `lib/arm64-v8a/libgpuimage-library.so` | 5.448 | AArch64 (64b) | `0x10000`, `0x10000` | `libc`, `libdl`, `liblog`, `libm` | **2 JNI**: `YUVtoARBG`, `YUVtoRBGA` (conversão de frames para filtros/captura) |
| `lib/armeabi-v7a/libgpuimage-library.so` | 13.536 | ARM (32b) | `0x1000`, `0x1000` | `libc`, `libdl`, `liblog`, `libm` | idem (ARM 32-bit) |
| `lib/arm64-v8a/libphotoedithelp.so` | 54.904 | AArch64 (64b) | `0x10000`, `0x10000` | `libc`, `libdl`, `liblog`, `libm` | **22 JNI (`PhotoEditHelp`)**: editor de fotos pós-voo (`nativeApplyHDR`, `nativeApplyBW`, `nativeRotate90`, etc.) |
| `lib/armeabi-v7a/libphotoedithelp.so` | 42.216 | ARM (32b) | `0x1000`, `0x1000` | `libc`, `libdl`, `liblog`, `libm` | idem (ARM 32-bit) |
| `lib/arm64-v8a/libjpegbither.so` | 230.784 | **ARM (32b) [BUG!]** | `0x1000`, `0x1000` | `libc`, `libdl`, `libm` | Binário 32-bit colocado erroneamente em `arm64-v8a` (idêntico em SHA-256 `15eb139f...` ao `armeabi-v7a`) |
| `lib/armeabi-v7a/libjpegbither.so` | 230.784 | ARM (32b) | `0x1000`, `0x1000` | `libc`, `libdl`, `libm` | Compressão JPEG (`libjpegbither`) |
| `lib/arm64-v8a/liblocSDK8a.so` | 43.112 | AArch64 (64b) | `0x10000`, `0x10000` | `libc`, `libdl`, `liblog`, `libm`, `libz` | **18 JNI**: SDK de geolocalização Baidu (`com.baidu.location.Jni`) |
| `lib/armeabi-v7a/liblocSDK8a.so` | 30.624 | ARM (32b) | `0x1000`, `0x1000` | `libc`, `libdl`, `liblog`, `libm`, `libz` | idem (ARM 32-bit) |
| `lib/armeabi-v7a/libRoadLineRebuildAPI.so` | 267.828 | ARM (32b) | `0x1000`, `0x1000` | `libc`, `libdl`, `libm` | Apenas 32-bit — módulo herdado do SDK Baidu/reconstrução |
| `lib/armeabi-v7a/libpatchtool.so` | 66.052 | ARM (32b) | `0x1000`, `0x1000` | `libc`, `libdl`, `libm` | **7 JNI (`PatchTool`)**: `diff2patch`, `patch2apk` (atualização delta herdada da ZeroTech) |

---

## 4. Arquitetura Interna do Aplicativo Original (`com.ryzerobotics.tello.gcs.*`)

A partir dos metadados intactos das classes, campos, assinaturas e payloads `<clinit>` no `classes.dex`, foi possível mapear toda a pilha de comunicação do aplicativo original:

```mermaid
flowchart LR
    UI["TelloCameraActivity / UI\nRockerView & FlightMode"] -->|"69 métodos"| MGR["ZOCmdSendManager\n(gcs.core.cmd)"]
    MGR -->|"62 builders"| BLD["cmd.d + cmd.c + cmd.b\n(Buffer + SeqNum)"]
    MGR -->|"Loop 50Hz"| HB["gcs.core.d\n(Stick Heartbeat)"]
    BLD --> DISP["c.a / c.b Handler\n-> b.a LinkedBlockingQueue"]
    HB --> DISP
    DISP --> TX["a.d (DatagramSocket TX)\nUDP 192.168.10.1:8889"]
    TX -->|"UDP TX"| DRONE["DJI / Ryze Tello"]
    DRONE -->|"UDP RX :8889"| RX["a.c (DatagramSocket RX)\n+ gcs.core.c Parser"]
    RX -->|"SocketPacketEntity"| ROUTER["cmd.e Router\n(handlers f..s)"]
    ROUTER -->|"0x0056"| FC["cmd.g -> FlyControllerEntity\n(40 campos)"]
    ROUTER -->|"0x0062..64"| FILE["cmd.l -> ZOFileTransferNew\n(Fotos JPEG)"]
    ROUTER -->|"0x005A/B"| IMU["cmd.n -> IMUStatusEntity"]
    ROUTER -->|"Firmware"| FW["cmd.m -> FirmwareInfo / Edu"]
    DRONE -->|"UDP :6038 H.264"| VRX["a.b (Video DatagramSocket)\n-> b.b Queue"]
    VRX --> VDEC["video.d / video.e / a.a.a\nMediaCodec + OpenGL ES + DreamDroneParser"]
```

### 4.1 Mapeamento Exato das Classes Críticas no DEX
- **`gcs.core.a`** (`int a`, `int[] b`): Tabela `CRC-16` de **256 entradas** intacta em `<clinit>` (verificada matematicamente como polinômio refletido `0x8408` / inicial `0x3692`), usada para validar e assinar o rodapé dos pacotes.
- **`gcs.core.b`** (`short[] a`): Tabela `CRC-8` de **256 entradas** intacta em `<clinit>` (verificada matematicamente como polinômio refletido `0x8C` / inicial `0x77`), usada para validar o cabeçalho dos pacotes.
- **`gcs.core.c`**: Parser de datagramas que retorna `SocketPacketEntity` (`cmdId: int`, `pacType: int`, `seqNum: short`, `version: int`, `data: byte[]`).
- **`gcs.core.a.a`**: Pool de threads (`ThreadPoolExecutor`, `ExecutorService`, 2× `ScheduledExecutorService`).
- **`gcs.core.a.b` / `gcs.core.a.c` / `gcs.core.a.d`**: Sockets UDP dedicados para vídeo RX (`DatagramSocket`), comando RX (`DatagramSocket` -> `cmd.e`) e comando TX (`DatagramSocket` <- `b.a LinkedBlockingQueue`).
- **`gcs.core.cmd.ZOCmdSendManager`**: Fachada central contendo **69 métodos de controle** (decolagem, pouso, sticks `a(IIII)`, `a(IIIIJ)`, flips, modos inteligentes, vídeo, fotos, calibração, Wi-Fi, OTA).
- **`gcs.core.cmd.d`**: Construtor de pacotes binários com **62 métodos** sobre o buffer `cmd.c` e contador de sequência `cmd.b` (`short`).
- **`gcs.core.cmd.g` + `FlyControllerEntity`**: Decodificador de telemetria (`40` campos mapeando altura, velocidades norte/leste/solo, tempo de voo, flags de IMU/barômetro/óptico/vento/bateria/motores, `flyMode`, `cameraState`, etc.).
- **`com.sdk.DreamDroneParser` + `gcs.engine.video.*`**: Pipeline H.264 com `MediaCodec` (`video.a.a.a`, `video.e`), buffer SPS/PPS (`ZOSpsPpsBean`), renderização OpenGL (`video.b`, `video.c`) e utilitários nativos YUV/dimensão em `libdreamDroneParser.so`.
- **Endpoints HTTP/HTTPS encontrados nas strings do DEX (telemetria nuvem / suporte / firmware):**
  - `https://report.ryzerobotics.com/api/report/tello` (reporte de ativação/telemetria via protobuf `com.ryzerobotics.report`: `Activate.proto`, `Report.proto`, `Resp.proto`, `ErrorCode.proto`)
  - `https://mydjiflight.dji.com`
  - `https://client.vgabc.com/clientapi/`
  - `https://enchatsupport.ryzerobotics.com/visitor/ryze/chat.html?companyId=42&echatTag=guava_support&lan=en`

---

## 5. Especificação Técnica Completa da Comunicação App ↔ Drone Tello

> **Nota de Rigor Técnico:** A arquitetura de classes, campos (`SocketPacketEntity`, `FlyControllerEntity`, `IMUStatusEntity`, `ZOFileTransferNew`), IP `192.168.10.1`, e as tabelas exatas `CRC-8` (`gcs.core.b`) e `CRC-16` (`gcs.core.a`) foram observadas diretamente nos metadados e payloads `<clinit>` de `software/tello.apk`. Como os corpos Dalvik de `cmd.d` e `ZOCmdSendManager` foram apagados pelo packer iJiami no arquivo estático, o mapeamento byte-a-byte dos Command IDs, flags e formatos de payload abaixo foi corroborado contra a especificação pública consolidada do protocolo binário e SDK do Ryze/DJI Tello (usada na reconstrução e verificada via suíte de testes no projeto moderno).

### 5.1 Camada de Transporte e Portas UDP
| Canal | IP / Host | Porta UDP | Direção | Função |
|---|---|---|---|---|
| **Controle & Telemetria** | Drone `192.168.10.1` | `8889` | Bidirecional | Handshake, comandos binários `0xCC`, sticks 50 Hz, telemetria `0x0056`, logs `0x1050`/`0x1051`, fotos e comandos texto SDK |
| **Stream de Vídeo FPV** | App local (any) | `6038` | Drone → App | Stream contínuo H.264 Annex-B fragmentado (cabeçalho de 2 bytes + NALs) |
| **Estado SDK Texto (opcional)** | App local | `8890` | Drone → App | Telemetria ASCII (`pitch:...;roll:...;bat:...;`) quando o modo SDK texto está ativo |

### 5.2 Handshake Inicial (`conn_req:` / `conn_ack:`)
1. **App → Drone (`UDP :8889`):** Envia 11 bytes em ASCII + porta de vídeo em *uint16 little-endian*:
   - `"conn_req:"` (`63 6F 6E 6E 5F 72 65 71 3A`) + `[portLo, portHi]`
   - Para a porta padrão `6038` (`0x1796`), o pacote é: `63 6F 6E 6E 5F 72 65 71 3A 96 17`
2. **Drone → App:** Responde com `"conn_ack:"` + 2 bytes de porta (`63 6F 6E 6E 5F 61 63 6B 3A 96 17`).
3. **Pós-handshake imediato enviado pelo App:**
   - `0x0046` (`TIME_CMD`) — sincronização de relógio local
   - `0x0034` (`EXPOSURE_CMD`) — nível de exposição inicial
   - `0x0020` (`VIDEO_ENCODER_RATE_CMD`) — bitrate H.264 inicial
   - `0x0025` (`VIDEO_START_CMD`) — solicita início/envio de SPS/PPS e I-frame na porta `6038`
   - `0x0045` (`VERSION_MSG`), `0x1056` (`ALT_LIMIT_MSG`), `0x1057` (`LOW_BAT_THRESHOLD_MSG`)

### 5.3 Estrutura Geral do Pacote Binário (`0xCC` Framing)
Todo pacote binário tem tamanho mínimo de **11 bytes** (`9` bytes de cabeçalho + `N` bytes de payload + `2` bytes de CRC-16):

| Offset | Tamanho | Campo | Codificação / Regra |
|---:|---:|---|---|
| `0` | 1 B | `SOF` | Sempre `0xCC` |
| `1..2` | 2 B | `Size` | `uint16 LE = (totalPacketLength << 3) & 0xFFFF` (comprimento total deslocado 3 bits à esquerda) |
| `3` | 1 B | `CRC-8` | Calculado sobre os bytes `[0..2]` usando tabela `gcs.core.b` (polinômio refletido `0x8C`, seed `0x77`) |
| `4` | 1 B | `pacType` | Tipo/canal da mensagem (`0x48`, `0x50`, `0x60`, `0x68`, `0x70`) |
| `5..6` | 2 B | `cmdId` | `uint16 LE` — código identificador da função/comando |
| `7..8` | 2 B | `seqNum` | `uint16 LE` — número sequencial de transação (ou `0x0000` em `STICK_CMD`) |
| `9 .. N-3` | `L` B | `payload` | Dados específicos do comando (`L = totalPacketLength - 11`) |
| `N-2 .. N-1` | 2 B | `CRC-16` | `uint16 LE` calculado sobre `[0 .. N-3]` usando tabela `gcs.core.a` (polinômio refletido `0x8408`, seed `0x3692`) |

### 5.4 Tabelas Exaustivas de Códigos de Comunicação (`cmdId` + Comandos SDK)

#### A. Wi-Fi, Vídeo e Câmera
| `cmdId` (Hex) | Nome | `pacType` | Direção | Payload / Parâmetros |
|---|---|---:|---|---|
| `0x0011` | `SSID_MSG` | `0x48` | App ↔ Drone | Consulta SSID (`status(1) + len(1) + ASCII`) |
| `0x0012` | `SSID_CMD` | `0x68` | App → Drone | Define SSID do AP (`ASCII bytes`, aplica após reinício) |
| `0x0013` | `SSID_PASSWORD_MSG` | `0x48` | App ↔ Drone | Consulta senha WPA2 do AP |
| `0x0014` | `SSID_PASSWORD_CMD` | `0x68` | App → Drone | Define senha WPA2 (`ASCII` até 19 bytes com zero-pad) |
| `0x0015` / `0x0016` | `WIFI_REGION_MSG` / `CMD` | `0x48` / `0x68` | App ↔ Drone | Consulta/define região regulatória Wi-Fi |
| `0x001A` | `WIFI_MSG` | `0x60` | Drone → App | `[0]=strength (0..100%)`, `[1]=disturb` (força do link Wi-Fi) |
| `0x0020` | `VIDEO_ENCODER_RATE_CMD` | `0x68` | App → Drone | `[0]`: `0=Auto`, `1=1Mbps`, `2=1.5Mbps`, `3=2Mbps`, `4=3Mbps`, `5=4Mbps` |
| `0x0021` | `VIDEO_DYN_ADJ_RATE_CMD` | `0x68` | App → Drone | Ajuste dinâmico de taxa de vídeo |
| `0x0024` | `EIS_CMD` | `0x68` | App → Drone | Estabilização eletrônica de imagem |
| `0x0025` | `VIDEO_START_CMD` | `0x60` | App → Drone | Sem payload; solicita envio de SPS/PPS + stream H.264 (reenviado periodicamente a cada 1.5–2s) |
| `0x0028` | `VIDEO_RATE_QUERY` | `0x48` | App ↔ Drone | Consulta taxa atual do encoder |
| `0x0030` | `TAKE_PICTURE_COMMAND` | `0x68` | App → Drone | Sem payload; dispara captura JPEG e inicia download via `0x0062`/`0x0063` |
| `0x0031` | `VIDEO_MODE_CMD` | `0x68` | App → Drone | `[0]`: `0x00 = 4:3 (960×720 Wide)`, `0x01 = 16:9 (1280×720 Zoom)` |
| `0x0032` | `VIDEO_RECORD_CMD` | `0x68` | App → Drone | Controle de gravação |
| `0x0034` | `EXPOSURE_CMD` | `0x48` | App → Drone | `[0]`: nível de exposição (`0`, `1`, `2`) |
| `0x0035` | `LIGHT_MSG` | `0x60` | Drone → App | Estado de luminosidade / sensor inferior |
| `0x0037` | `JPEG_QUALITY_MSG` | `0x68` | App → Drone | Qualidade JPEG |

#### B. Sistema, Voo, Controle Manual e Segurança
| `cmdId` (Hex) | Nome | `pacType` | Direção | Payload / Parâmetros |
|---|---|---:|---|---|
| `0x0043` / `0x0044` | `ERROR_1_MSG` / `ERROR_2_MSG` | `0x60` | Drone → App | Códigos de erro de sistema / sensores |
| `0x0045` | `VERSION_MSG` | `0x48` | App ↔ Drone | String ASCII da versão do firmware |
| `0x0046` | `TIME_CMD` | `0x50` | App ↔ Drone | `0x00` + 5× `uint16 LE`: `hour, min, sec, ms & 0xFF, (ms >> 8) & 0xFF` (11 bytes) |
| `0x0047` | `ACTIVATION_TIME_MSG` | `0x48` | App ↔ Drone | Data/hora de ativação do drone (`ActivityDateBean`) |
| `0x0049` | `LOADER_VERSION_MSG` | `0x48` | App ↔ Drone | Versão do bootloader |
| **`0x0050`** | **`STICK_CMD` (Heartbeat)** | **`0x60`** | **App → Drone (50 Hz)** | **11 bytes:** 4 eixos × 11 bits + 1 bit `fastMode` (6 bytes LE) + 5 bytes timestamp (`h, m, s, msLo, msHi`); `seqNum = 0` |
| `0x0054` | `TAKEOFF_CMD` | `0x68` | App → Drone | Sem payload; decolagem automática (~1m) |
| `0x0055` | `LAND_CMD` | `0x68` | App → Drone | `[0]`: `0x00 = pousar`, `0x01 = cancelar pouso` |
| **`0x0056`** | **`FLIGHT_MSG` (Telemetria)** | **`0x60`** | **Drone → App (~10 Hz)** | **24+ bytes** mapeando `FlyControllerEntity` (detalhado na Seção 5.6) |
| `0x0058` | `SET_ALT_LIMIT_CMD` | `0x68` | App → Drone | `[0]=limite_metros (2..30)`, `[1]=0x00` |
| `0x005A` | `CALIBRATION_START_CMD` | `0x48` | App → Drone | Inicia rotina de calibração IMU em 6 orientações |
| `0x005B` | `CALIBRATION_STATUS_CMD` | `0x48` | App ↔ Drone | Resposta 5B: `[1]=step_mask (0..0x3F, 6 bits)`, `[3]=progress (0..100%)` |
| `0x005C` | `FLIP_CMD` | `0x70` | App → Drone | `[0]`: `0=Frente`, `1=Esquerda`, `2=Trás`, `3=Direita`, `4=Diag F-E`, `5=Diag T-E`, `6=Diag T-D`, `7=Diag F-D` |
| `0x005D` | `THROW_AND_GO_CMD` | `0x48` | App → Drone | `[0]=0x00`; habilita decolagem por arremesso |
| `0x005E` | `PALM_LAND_CMD` | `0x68` | App → Drone | `[0]=0x00`; pousa na palma da mão detectada pelo sensor inferior |
| `0x0062` | `TELLO_CMD_FILE_SIZE` | `0x50` | Drone → App | `[0]=type`, `[1..4]=size (uint32 LE)`, `[5..6]=fileId (uint16 LE)` — App ecoa o pacote como ACK |
| `0x0063` | `TELLO_CMD_FILE_DATA` | `0x50` | Drone ↔ App | Drone→App: `fileId(2) + chunk(4) + fragment(4) + size(2) + data(<=1024)`; App→Drone ACK: `complete(1) + fileId(2) + chunk(4)` |
| `0x0064` | `TELLO_CMD_FILE_COMPLETE` | `0x48` | App → Drone | `fileId(2) + totalSize(4)` confirmando arquivo completo |
| `0x0080` / `0x0081` | `SMART_VIDEO_CMD` / `STATUS` | `0x68` | App ↔ Drone | Modos automáticos de vídeo (`360°`, `Circle`, `Up & Away`) |
| `0x1050` | `LOG_HEADER_MSG` | `0x50` | Drone ↔ App | Cabeçalho de sessão de log interno; App responde ACK com payload `[0x00, idLo, idHi]` |
| `0x1051` | `LOG_DATA_MSG` | `0x50` | Drone → App | Blocos internos `0x55` cifrados por XOR (`tick[0]`): `16=ToF`, `29=MVO`, `1305=Gyro`, `1306=Control`, `2048=IMU/Atti` |
| `0x1052` | `LOG_CONFIG_MSG` | `0x50` | Drone → App | Configuração do logger de voo embarcado |
| `0x1053` | `BOUNCE_CMD` | `0x68` | App → Drone | `[0]`: `0x30 = iniciar`, `0x31 = parar` modo Bounce (0.5–1.2 m) |
| `0x1055` | `LOW_BAT_THRESHOLD_CMD` | `0x68` | App → Drone | `[0]`: limite percentual de alerta de bateria baixa (`10..50%`) |
| `0x1056` | `ALT_LIMIT_MSG` | `0x68` | App ↔ Drone | Consulta/resposta de limite de altitude (`payload[1]`) |
| `0x1057` | `LOW_BAT_THRESHOLD_MSG` | `0x68` | App ↔ Drone | Consulta/resposta de limite de bateria baixa (`payload[1]`) |
| `0x1058` / `0x1059` | `ATT_LIMIT_CMD` / `MSG` | `0x68` | App ↔ Drone | Limite de ângulo/atitude (`float32` 4 bytes) |
| ASCII `"emergency"` | `EMERGENCY_CMD` | N/A | App → Drone | Pacote texto puro `65 6D 65 72 67 65 6E 63 79` — **corte instantâneo dos 4 motores** |
| ASCII SDK | `command`, `up X`, `down X`, `cw X`, `battery?`, `speed?`, ... | N/A | App ↔ Drone | Comandos texto do SDK oficial (movimentos absolutos de `20–500 cm`, `1–3600°` e consultas) |

### 5.5 Detalhamento Bit-a-Bit do `0x0050` (`STICK_CMD`)
Enviado continuamente a **50 Hz (a cada 20 ms)**. Sem esse heartbeat, o drone entra em fail-safe e pousa automaticamente:

- **Eixos (11 bits cada, alcance `364`..`1024` centro..`1684`, fórmula `1024 + round(660 * val)`):**
  - Bits `0..10` → `axis1`: **Roll** (`Right X`: `-1.0` esquerda → `+1.0` direita)
  - Bits `11..21` → `axis2`: **Pitch** (`Right Y`: `-1.0` trás → `+1.0` frente)
  - Bits `22..32` → `axis3`: **Throttle** (`Left Y`: `-1.0` descer → `+1.0` subir)
  - Bits `33..43` → `axis4`: **Yaw** (`Left X`: `-1.0` anti-horário → `+1.0` horário)
  - Bit `44` → `axis5`: **Fast/Sport Mode** (`0` = Normal, `1` = Fast)
- **Bytes `[0..5]` do payload:** Valor inteiro de 45 bits empacotado em *little-endian* (`packed`).
- **Bytes `[6..10]` do payload:** Timestamp local `[hour, minute, second, ms & 0xFF, (ms >> 8) & 0xFF]`.

### 5.6 Mapa de Bytes da Telemetria `0x0056` (`FLIGHT_MSG` / `FlyControllerEntity`)
| Bytes | Tipo | Campo | Significado |
|---:|---|---|---|
| `0..1` | `int16 LE` | `height` | Altura estimada em **decímetros** (`15` = `1.5 m`) |
| `2..3` | `int16 LE` | `northSpeed` | Velocidade eixo Norte (`dm/s`) |
| `4..5` | `int16 LE` | `eastSpeed` | Velocidade eixo Leste (`dm/s`) |
| `6..7` | `int16 LE` | `groundSpeed` | Velocidade vertical / composta (`dm/s`) |
| `8..9` | `int16 LE` | `flyTime` | Tempo de voo acumulado (`décimos de segundo`) |
| `10` | bitfield | Sensores | `b0=imuState`, `b1=pressureState`, `b2=downVisualState`, `b3=powerState`, `b4=batteryState`, `b5=gravityState`, `b7=windState` |
| `11` | `uint8` | `imuCalibrationState` | Estado da calibração IMU |
| `12` | `uint8` | `batteryPercentage` | Porcentagem de bateria (`0–100%`) |
| `13..14` | `int16 LE` | `droneBatteryLeft` | Energia restante interna |
| `15..16` | `int16 LE` | `droneFlyTimeLeft` | Tempo restante estimado (segundos) |
| `17` | bitfield | Estado de voo | `b0=emSky`, `b1=emGround`, `b2=emOpen`, `b3=droneHover`, `b4=outageRecording`, `b5=batteryLow`, `b6=batteryLower`, `b7=factoryMode` |
| `18` | `uint8` | `flyMode` | `1=Solo`, `6=Pairando`, `10/12=Pousando`, `11=Decolando`, `24=Throw&Go`, `32=PalmLand`, `34=Bounce` |
| `19` | `uint8` | `throwFlyTimer` | Temporizador do modo Throw & Go |
| `20` | `uint8` | `cameraState` | Estado atual da câmera |
| `21` | `uint8` | `electricalMachineryState` | Estado dos ESCs/motores |
| `22` | bitfield | Frontais | `b0=frontIn`, `b1=frontOut`, `b2=frontLsc` |
| `23` | bitfield | Térmico | `b0=temperatureHeight` (alerta de superaquecimento) |

### 5.7 Stream de Vídeo H.264 (`UDP :6038`) e Registros `0x1051`
- **Vídeo (`UDP :6038`):** Cada datagrama possui **2 bytes de cabeçalho** seguidos do payload H.264 Annex-B (`00 00 00 01 ...`):
  - `byte[0]` = `frameSeq` (`0..255`, contador circular do quadro de vídeo)
  - `byte[1]` = `(isLast ? 0x80 : 0x00) | (fragSeq & 0x7F)` (índice do fragmento + flag de fim de quadro no MSB)
  - Quando todos os fragmentos de `0..fragSeq` chegam em sequência até `bit7 == 1`, obtém-se um quadro completo H.264 (SPS `NAL=7`, PPS `NAL=8`, IDR `NAL=5` ou P-frame `NAL=1`), decodificado diretamente por hardware via `android.media.MediaCodec`.
- **Logs Internos `0x1051` (`LOG_DATA_MSG`):** Contém sub-blocos iniciados por `0x55`, tamanho `uint16 LE`, checksum, `recordId (uint16 LE)` e `tick (uint32 LE)`. O payload do sub-bloco é decifrado por **XOR byte-a-byte com `tick[0]`**:
  - `ID 2048` (`LogImuAtti`): aceleração (`accX/Y/Z` @+20), giroscópio (`+32`), quaternion (`q0..q3` @+48 → convertido para Roll/Pitch/Yaw) e aceleração linear (`+64`).
  - `ID 29` (`LogNewMvoFeedback`): velocidades ópticas (`int16 / 100.0` @+2) e posição 3D (`float32` @+8).
  - `ID 16` (`LogTof`): distância do sensor Time-of-Flight (`int16` @+0).

---

## 6. Arquitetura do Novo APK Moderno (`Tello Modern`) e Verificação

### 6.1 Comparativo Técnico: APK Original (`tello.apk`) vs. `TelloModern-v1.0.0-release.apk`
| Aspecto | Original (`software/tello.apk`) | Novo (`dist/TelloModern-v1.0.0-release.apk`) |
|---|---|---|
| **Package / Versão** | `com.ryzerobotics.tello` (`1.6.8.0` / `160800`) | `com.tellomodern.controller` (`1.0.0` / `1`) |
| **SDK Mínimo / Alvo** | `minSdk 18` / `targetSdk 30` (Android 11) | **`minSdk 26` / `compileSdk 35` / `targetSdk 35` (Android 15/16)** |
| **Bibliotecas Nativas / ABI** | `.so` legados 32-bit/64-bit, `libjpegbither.so` 32-bit na pasta `arm64-v8a`, `libexec.so` (página 4 KB) | **100% Kotlin/AndroidX gerenciado + `MediaCodec` hardware** — zero `.so` quebrado, compatível com ARM64-only e páginas de 16 KB |
| **Proteção / Código** | iJiami (`s.h.e.l.l.S`, `16.326` métodos apagados) | **Código-fonte completo e auditável** em `tello-modern-android/` |
| **Permissões Modernas** | `WRITE_EXTERNAL_STORAGE`, `ACCESS_FINE_LOCATION` | `NEARBY_WIFI_DEVICES` (`neverForLocation` API 33+), `ACCESS_FINE_LOCATION` (`maxSdkVersion="32"`), fotos via `MediaStore` |
| **Roteamento Wi-Fi** | Sem `bindProcessToNetwork` (falha quando 4G/5G está ativo) | `TelloWifiBinder` (`ConnectivityManager.bindProcessToNetwork` + `Network.bindSocket` para `TRANSPORT_WIFI` sem exigir Internet) |
| **Manifesto / Exportação** | Sem `android:exported` explícito em vários componentes | Todos os componentes (`MainActivity` `exported="true"`, `FileProvider` `exported="false"`) declarados conforme API 31–35 |
| **Responsividade & Controle** | `ZOCmdSendManager` + `RockerView` acoplados a UI antiga | `DualJoystickView` multi-touch independente com *deadzone*, curva exponencial configurável, retorno automático e loop dedicado **50 Hz (`20 ms`)** |
| **Logs & Diagnóstico** | Logcat interno disperso sem console dedicado | **Console em tempo real (`LogSheetDialog`)** com buffer circular de 5.000 entradas, filtros (`CMD/TX/RX/TLM/VID/ERR`), toggle `Sticks 0x0050`, payloads HEX, cópia e exportação **`.log` + `.csv`** via `FileProvider` |

### 6.2 Estrutura do Novo Projeto (`tello-modern-android/`)
- `protocol/TelloCrc.kt`: Tabelas `CRC-8` e `CRC-16` idênticas às extraídas do `tello.apk`.
- `protocol/TelloPacket.kt`: Montagem e validação completa de framing `0xCC`, `(len << 3)`, CRC-8 e CRC-16.
- `protocol/TelloCommands.kt`: Handshake `conn_req:`, empacotamento 11-bit de `STICK_CMD` (`0x0050`), sincronização de relógio (`0x0046`), ações de voo (`0x0054`, `0x0055`, `0x005C`..`0x005E`, `0x1053`), configurações de vídeo/drone (`0x0020`, `0x0031`, `0x0034`, `0x0058`, `0x1055`, `0x005A`), foto (`0x0030`, `0x0062`..`0x0064`), `emergency` e comandos SDK texto.
- `protocol/TelloTelemetry.kt`: Decodificação de `0x0056` (`FlightData`), `0x1051` XOR (`LogDataParser` IMU/MVO/ToF), calibração (`0x005B`) e sessão de download JPEG (`PhotoDownloadSession`).
- `network/TelloWifiBinder.kt`: Monitoramento e binding exclusivo de rede Wi-Fi no Android 8–16.
- `network/TelloControllerClient.kt`: Motor UDP concorrente (thread RX de controle `8889`, thread RX de vídeo `6038` com remontagem H.264 e loop TX 50 Hz) + medição de RTT.
- `video/TelloVideoDecoder.kt`: Decodificador H.264 por hardware (`MediaCodec` com `KEY_LOW_LATENCY` em API 30+ e fila com descarte anti-latência).
- `logging/TelloLogManager.kt`: Buffer circular thread-safe + gerador de relatórios `.log` e séries temporais `.csv`.
- `ui/`: `MainActivity.kt`, `DualJoystickView.kt`, `LogSheetDialog.kt`, `LogAdapter.kt`, `SettingsDialog.kt`.

### 6.3 Resultados Reais de Compilação, Testes e Validação dos APKs
1. **Build Gradle (`gradle --no-daemon testDebugUnitTest assembleDebug assembleRelease`):**
   - Resultado: **`BUILD SUCCESSFUL`** (`90` tarefas no total).
2. **Testes Automatizados JVM + Simulador UDP (`testDebugUnitTest`):**
   - `com.tellomodern.controller.protocol.TelloCrcTest`: `3` testes, `0` falhas, `0` erros, `0` ignorados (valida todas as 256 entradas CRC-8 e CRC-16).
   - `com.tellomodern.controller.protocol.TelloPacketTest`: `4` testes, `0` falhas, `0` erros, `0` ignorados (`conn_req:6038`, `STICK_CMD` 11-bit + fastMode, pacotes >32 bytes, rejeição de CRC corrompido).
   - `com.tellomodern.controller.protocol.TelloTelemetryTest`: `3` testes, `0` falhas, `0` erros, `0` ignorados (`0x0056` 24 bytes, `0x1051` XOR IMU/MVO, remontagem JPEG).
   - `com.tellomodern.controller.TelloSimulatorIntegrationTest`: `1` teste ponta-a-ponta, `0` falhas, `0` erros, `0` ignorados (simulador UDP real validando `conn_req`/`conn_ack`, loop `0x0050` 50 Hz, `0x0054` takeoff + ACK RTT, `0x0056` telemetria, `0x1050` ACK automático de log, frame H.264 fragmentado e exportação `.log`/`.csv`).
   - **Total:** **`11/11` testes aprovados**.
3. **Verificação dos Artefatos Gerados em `dist/`:**
   - **`dist/TelloModern-v1.0.0-release.apk`:** `5.085.250 bytes` (`SHA-256: e87236e0645e9f4bcc3475cba997ab5a1500dc9d8b8175617a0da6613a46db2e`)
   - **`dist/TelloModern-v1.0.0-debug.apk`:** `6.329.525 bytes` (`SHA-256: 5db30ef2cca912ea793ab454ca9f707092e76f765d0ae17c4f4d205ab2c54ea6`)
   - **`apksigner verify --verbose --print-certs dist/TelloModern-v1.0.0-release.apk`:** `Verifies`, **APK Signature Scheme v2 = `true`**, certificado RSA 2048-bit `CN=TelloModern` (`SHA-256: e66b32e33cacef2832136b37594331318c08c2aa8629d241fbec9a3790a9bd67`).
   - **`rea inspect-apk-signature`** e **`aapt2 dump badging`**: Confirmaram `package='com.tellomodern.controller'`, `minSdkVersion='26'`, `targetSdkVersion='35'`, assinatura v2 `self_consistent: true` e `matches_apk: true`.

### 6.4 Como Instalar e Usar no Celular Android Moderno
1. Transfira `dist\TelloModern-v1.0.0-release.apk` para o celular Android (Android 8 a 16) e instale (ou via `adb install dist\TelloModern-v1.0.0-release.apk`).
2. Ligue o drone Tello e conecte o celular à rede Wi-Fi **`TELLO-XXXXXX`** (mesmo se o Android avisar "Sem conexão com a Internet", mantenha a conexão — o app força a rota Wi-Fi automaticamente).
3. Ao abrir o **Tello Modern**, conceda a permissão de dispositivos Wi-Fi próximos (`NEARBY_WIFI_DEVICES`).
4. Toque em **CONECTAR** no canto superior direito: o indicador mudará para **ONLINE**, exibirá telemetria/vídeo e você poderá controlar com os joysticks, configurar parâmetros em **CONFIG** ou inspecionar/exportar pacotes em tempo real em **LOGS**.
