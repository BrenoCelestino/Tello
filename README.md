# Tello — Controle Moderno Web (PC) e Android para DJI / Ryze Tello

Projeto de reimplementação moderna de controle para o drone **DJI / Ryze Tello**, baseado em análise técnica documentada em [`RELATORIO_TECNICO_TELLO.md`](RELATORIO_TECNICO_TELLO.md). Contém:

- **`tello-web/`** — Interface web local (Python / FastAPI / WebSockets / PyAV / Bleak) com vídeo ao vivo, telemetria, suporte a GameSir T1d / gamepads USB/BT, simulador offline e coletor de logs.
- **`tello-modern-android/`** — Aplicativo Android moderno em Kotlin (`compileSdk=35`, `minSdk=26`, `targetSdk=35`).
- **`analysis/`** — Artefatos e relatórios da análise técnica do protocolo.
- **`scripts/`** — Scripts auxiliares PowerShell/Python de ambiente e execução (`env.ps1`, `start-web.ps1`, `bootstrap_tools.py`).

> **Política de Backup:** Nenhum APK original (`software/tello.apk`), APK compilado (`dist/*.apk`), executável, cache (`.cache/`), ambiente virtual (`.venv/`), repositório externo (`rea/`) ou demais arquivos de `.tools/` é versionado neste repositório. Apenas a chave de assinatura release Android (`.tools/tello-modern-release.jks`) está incluída neste backup privado.

---

## Pré-requisitos

### Para `tello-web` (PC Windows)
- **Python 3.12+** (com `pip` e `venv`).
- Dependências em [`requirements.txt`](requirements.txt) (mesmas de [`tello-web/requirements.txt`](tello-web/requirements.txt)): `fastapi`, `uvicorn`, `websockets`, `av`, `bleak`, `pillow`, `pytest`, `httpx`.
- Adaptador **Wi-Fi** para conectar na rede `TELLO-XXXXXX` (ou usar o **Simulador PC Offline** integrado).
- **Bluetooth BLE** opcional (para o controle físico **GameSir T1d** via `bleak`).

### Para `tello-modern-android` (App Android)
- **JDK 17** ou **JDK 21**.
- **Android SDK Platform 35** (`compileSdk = 35`, `minSdk = 26`, `targetSdk = 35`).
- **Gradle 8.11.1**.

---

## Como Instalar e Rodar `tello-web` (após `git clone`)

```powershell
git clone https://github.com/BrenoCelestino/Tello.git
cd Tello
python -m venv .venv
.\.venv\Scripts\python.exe -m pip install -r requirements.txt
```

### Executar a Interface Web
- **Atalho (Windows):**
  ```powershell
  .\iniciar_web.bat
  ```
- **Ou diretamente via Python da `.venv`:**
  ```powershell
  cd tello-web
  ..\.venv\Scripts\python.exe -m uvicorn tello_web_entry:app --host 127.0.0.1 --port 8080
  ```
- Abra **`http://127.0.0.1:8080`** no navegador. Para testar sem drone, selecione **Simulador PC (Teste Offline)** e clique em **Conectar**.

### Coletor de Logs e Testes Automatizados
```powershell
# Coletor de logs (CLI)
.\coletar_logs.bat list
.\coletar_logs.bat analyze --zip
.\coletar_logs.bat diag

# Suíte de testes
.\.venv\Scripts\python.exe -m pytest tello-web\tests -v
```

---

## Como Compilar `tello-modern-android`

1. Configure `JAVA_HOME` (JDK 17/21) e `ANDROID_HOME` (Android SDK com Platform 35).
2. Dentro de `tello-modern-android/`, execute:
   ```powershell
   gradle assembleDebug --no-daemon
   ```
   Para build `release` assinado, a chave `.tools/tello-modern-release.jks` já está versionada neste repositório privado; basta definir as variáveis de ambiente `TELLO_KEYSTORE_PASS` e `TELLO_KEY_PASS`.

> **Nota sobre `scripts/bootstrap_tools.py`:** Se quiser baixar automaticamente o toolchain isolado local (JDK, Node, Android command-line tools, Gradle), ajuste a constante `ROOT` no topo de `scripts/bootstrap_tools.py` para o caminho onde você clonou o repositório.
