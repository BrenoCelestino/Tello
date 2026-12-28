# Tello Studio PC — Interface Web de Controle para DJI / Ryze Tello

Interface web local **100% isolada dentro desta pasta** (usando apenas `.venv` e `.cache` do projeto, sem dependências externas de Internet/CDN) para controlar o drone **DJI / Ryze Tello** pelo computador.

## Recursos Principais
- **Conexão & Rede Inteligente:** Conecta ao drone real (`192.168.10.1:8889`) detectando automaticamente a interface Wi-Fi `TELLO-XXXXXX` mesmo quando o computador está ligado a um cabo Ethernet com Internet, além de incluir **Simulador Integrado no PC** para testar tudo antes do voo.
- **Câmera Ao Vivo & Gravação MP4 / Fotos JPG:** Decodificação H.264 em tempo real via PyAV, gravação nativa em `.mp4` (`tello-web/media/videos/`) e captura de fotos `.jpg` (`tello-web/media/photos/`) com galeria embutida no navegador.
- **Status Completo de Bateria & Link:** Barra de bateria, tempo restante de voo, força Wi-Fi (`%`), latência RTT (`ms`), FPS, kbps, horizonte artificial e saúde dos sensores (`IMU`, barômetro, visão óptica, gravidade, ToF e vento).
- **Suporte Nativo ao Controle Físico (`GameSir T1d` + Gamepads USB/BT):**
  - Busca e conexão Bluetooth BLE nativa no Windows (`bleak`) para o controle oficial **GameSir T1d** (serviço `00008650`, característica `00008651`), além de **Web Bluetooth** e qualquer **Controle Xbox / PlayStation / HID USB**.
  - Mapeamento configurável, Modo 1/2/3, zona morta e curva exponencial salvos em `tello-web/config/controller_profile.json`.
- **Assistente Guiado de Calibração com Imagens:** Passo a passo ilustrado com as imagens oficiais da IMU em **6 posições**, leitura ao vivo do acelerômetro, calibração de **Centro de Gravidade (CoG)**, calibrador dos **sticks do controle** e guia visual de hélices (`CW` vs `CCW`).
- **Tutorial Interativo do Controle:** Diagrama clicável/reativo onde apertar qualquer botão no controle físico acende o mapa e explica o comando correspondente.
- **Console de Logs & Coletor Persistente:** Registro em tempo real com filtro por categoria (`TX/RX/CMD/TLM/VID/BLE/HTTP/WS/UI/NOTE/SYS/ERR`), anotações manuais, gravação automática por sessão em `tello-web/media/logs/<session_id>/` (`.jsonl`, `.log`, `.csv`, `.pcap` Wireshark e `RELATORIO_SESSAO.md`), painel web **Coletor & Análise Posterior** com exportação `.zip` e utilitário CLI `coletar_logs.bat` (`list`, `analyze --zip`, `diag`).

## Como Iniciar
1. Dê duplo-clique em **`iniciar_web.bat`** na raiz do projeto (ou execute no PowerShell dentro de `C:\Users\breno\Desktop\Tello\`):
   ```powershell
   .\scripts\start-web.ps1
   ```
2. O navegador abrirá automaticamente em **`http://127.0.0.1:8080`**.
3. Ligue o drone Tello, conecte o Wi-Fi do Windows na rede **`TELLO-XXXXXX`** e clique em **Conectar** na barra superior.
4. Para testar offline sem o drone ligado, selecione **Simulador PC (Teste Offline)** e clique em **Conectar**.
5. Para inspecionar sessões antigas ou gerar um pacote `.zip` + diagnóstico de rede offline sem abrir o navegador, execute **`coletar_logs.bat`** (`coletar_logs.bat analyze --zip` ou `coletar_logs.bat diag`).
