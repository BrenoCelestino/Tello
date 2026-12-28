// controller.js — GameSir T1d (BLE nativo PC + Web Bluetooth), Gamepad API USB/BT, Teclado, Sticks Virtuais e Diagrama SVG

const GAMESIR_SERVICE_UUID = "00008650-0000-1000-8000-00805f9b34fb";
const GAMESIR_CHAR_UUID = "00008651-0000-1000-8000-00805f9b34fb";

export const ACTION_LABELS = {
  takeoff_or_land: "Decolar / Pousar Automático",
  cancel_land: "Cancelar Pouso / Zerar Sticks",
  photo: "Tirar Foto (JPG)",
  toggle_recording: "Gravar / Parar Vídeo (MP4)",
  fast_mode_hold: "Modo Rápido (segurar)",
  flip_front: "Flip Frente",
  flip_back: "Flip Trás",
  flip_left: "Flip Esquerda",
  flip_right: "Flip Direita",
  bounce: "Ativar/Desativar Modo Bounce",
  toggle_video_aspect: "Alternar Câmera 4:3 ↔ 16:9",
  video_keyframe: "Atualizar Stream (Keyframe)",
  exposure_up: "Aumentar Exposição EV",
  exposure_down: "Diminuir Exposição EV",
  throw_and_go: "Throw & Go (Jogar e Voar)",
  palm_land: "Palm Land (Pousar na Mão)",
  emergency: "EMERGÊNCIA (Cortar Motores)",
};

export const BUTTON_DOCS = {
  R2: {
    title: "R2 (Gatilho Direito)",
    equiv: "Xbox: RT · PlayStation: R2",
    items: [
      "Modificador principal de voo: segure R2 + Y para Decolar ou Pousar com segurança.",
      "Segure R2 + B para cancelar o pouso automático e parar o deslocamento no ar.",
    ],
  },
  L2: {
    title: "L2 (Gatilho Esquerdo)",
    equiv: "Xbox: LT · PlayStation: L2",
    items: [
      "Modo Rápido (Sport): segurar L2 durante o voo libera inclinação e velocidade máxima.",
      "L2 + D-Pad (↑ / ↓ / ← / →): executa Flips 360° na direção escolhida (requer bateria > 50%).",
    ],
  },
  R1: {
    title: "R1 (Ombro Direito)",
    equiv: "Xbox: RB · PlayStation: R1",
    items: [
      "Captura instantaneamente uma Foto em JPEG na galeria do computador e solicita foto em alta resolução do drone.",
    ],
  },
  L1: {
    title: "L1 (Ombro Esquerdo)",
    equiv: "Xbox: LB · PlayStation: L1",
    items: [
      "Inicia ou para a gravação da câmera em arquivo MP4 direto na pasta tello-web/media/videos/.",
    ],
  },
  Y: {
    title: "Botão Y (Superior)",
    equiv: "Xbox: Y · PlayStation: △ (Triângulo)",
    items: [
      "R2 + Y: Decola automaticamente (~1 m) se estiver no solo, ou Pousa suavemente se estiver voando.",
      "Y sozinho: solicita quadro-chave (I-Frame) para limpar artefatos no vídeo.",
    ],
  },
  A: {
    title: "Botão A (Inferior)",
    equiv: "Xbox: A · PlayStation: ✕ (Cruz)",
    items: [
      "Liga ou desliga o Modo Bounce (o Tello fica subindo e descendo entre 0,5 m e 1,2 m de altura).",
    ],
  },
  B: {
    title: "Botão B (Direita)",
    equiv: "Xbox: B · PlayStation: ○ (Bola)",
    items: [
      "R2 + B: Cancela pouso automático em andamento e zera todos os eixos no ar.",
    ],
  },
  X: {
    title: "Botão X (Esquerda)",
    equiv: "Xbox: X · PlayStation: □ (Quadrado)",
    items: [
      "Alterna o ângulo/formato da câmera entre 4:3 Wide (960×720) e 16:9 Zoom (1280×720).",
    ],
  },
  dpad: {
    title: "Direcional Digital (D-Pad)",
    equiv: "Setas ↑ ↓ ← →",
    items: [
      "Com L2 segurado: executa Flip acrobático 360° (Frente, Trás, Esquerda ou Direita).",
      "Sozinho (↑ / ↓): aumenta ou reduz o brilho/exposição EV da câmera.",
    ],
  },
  ls: {
    title: "Analógico Esquerdo (LX / LY)",
    equiv: "Modo 2 (Padrão DJI): Altitude & Rotação",
    items: [
      "Empurrar para cima/baixo: Sobe e Desce o drone (Throttle).",
      "Empurrar para esquerda/direita: Gira o nariz no próprio eixo (Yaw).",
    ],
  },
  rs: {
    title: "Analógico Direito (RX / RY)",
    equiv: "Modo 2 (Padrão DJI): Direção Horizontal",
    items: [
      "Empurrar para cima/baixo: Voa para Frente ou para Trás (Pitch).",
      "Empurrar para esquerda/direita: Desloca para Esquerda ou Direita (Roll).",
    ],
  },
  C1: {
    title: "Botão C1 (Central Esquerdo / View)",
    equiv: "GameSir T1d: C1 · Xbox: View",
    items: [
      "Ativa Throw & Go (motores giram devagar esperando você soltar o drone suavemente para cima).",
      "Em conjunto C1 + C2 + L1 + R1: Parada de Emergência (corta os motores!).",
    ],
  },
  C2: {
    title: "Botão C2 (Central Direito / Share)",
    equiv: "GameSir T1d: C2 · PlayStation: Share",
    items: [
      "Ativa Palm Land (pouso automático na palma da mão posicionada sob o drone).",
      "Em conjunto C1 + C2 + L1 + R1: Parada de Emergência (corta os motores!).",
    ],
  },
  Menu: {
    title: "Botão Power / Menu",
    equiv: "Botão central inferior",
    items: [
      "Liga/desliga o controle GameSir T1d. Atenção: NÃO aperte o botão pequeno de pareamento acima de C1 em voo para não derrubar o Bluetooth.",
    ],
  },
};

export function buildGamepadSvg(prefix) {
  return `
<svg viewBox="0 0 640 340" role="img" aria-label="Diagrama interativo do controle GameSir T1d">
  <defs>
    <linearGradient id="${prefix}-shell" x1="0" y1="0" x2="0" y2="1">
      <stop offset="0%" stop-color="#273244"/>
      <stop offset="100%" stop-color="#131a26"/>
    </linearGradient>
  </defs>
  <!-- Bumpers e Triggers -->
  <g class="gp-hit" data-gp-key="L2">
    <rect x="115" y="14" width="90" height="24" rx="8" fill="#1e293b" stroke="#475569" stroke-width="2"/>
    <text x="160" y="30" text-anchor="middle" fill="#cbd5e1" font-size="12" font-weight="700">L2 (LT)</text>
  </g>
  <g class="gp-hit" data-gp-key="L1">
    <rect x="105" y="42" width="110" height="26" rx="10" fill="#1e293b" stroke="#64748b" stroke-width="2"/>
    <text x="160" y="59" text-anchor="middle" fill="#e2e8f0" font-size="12" font-weight="700">L1 (LB)</text>
  </g>
  <g class="gp-hit" data-gp-key="R2">
    <rect x="435" y="14" width="90" height="24" rx="8" fill="#1e293b" stroke="#475569" stroke-width="2"/>
    <text x="480" y="30" text-anchor="middle" fill="#cbd5e1" font-size="12" font-weight="700">R2 (RT)</text>
  </g>
  <g class="gp-hit" data-gp-key="R1">
    <rect x="425" y="42" width="110" height="26" rx="10" fill="#1e293b" stroke="#64748b" stroke-width="2"/>
    <text x="480" y="59" text-anchor="middle" fill="#e2e8f0" font-size="12" font-weight="700">R1 (RB)</text>
  </g>

  <!-- Corpo GameSir T1d -->
  <path d="M 105 70 C 170 60 470 60 535 70 C 578 80 605 160 595 258 C 588 310 545 322 522 292 L 465 228 L 175 228 L 118 292 C 95 322 52 310 45 258 C 35 160 62 80 105 70 Z"
        fill="url(#${prefix}-shell)" stroke="#475569" stroke-width="2.5"/>

  <!-- D-Pad -->
  <g class="gp-hit" data-gp-key="dpad">
    <rect x="144" y="92" width="32" height="26" rx="5" fill="#0f172a" stroke="#64748b" data-gp-part="up"/>
    <text x="160" y="109" text-anchor="middle" fill="#94a3b8" font-size="12">↑</text>
    <rect x="144" y="146" width="32" height="26" rx="5" fill="#0f172a" stroke="#64748b" data-gp-part="down"/>
    <text x="160" y="163" text-anchor="middle" fill="#94a3b8" font-size="12">↓</text>
    <rect x="116" y="119" width="28" height="28" rx="5" fill="#0f172a" stroke="#64748b" data-gp-part="left"/>
    <text x="130" y="137" text-anchor="middle" fill="#94a3b8" font-size="12">←</text>
    <rect x="176" y="119" width="28" height="28" rx="5" fill="#0f172a" stroke="#64748b" data-gp-part="right"/>
    <text x="190" y="137" text-anchor="middle" fill="#94a3b8" font-size="12">→</text>
  </g>

  <!-- Botões centrais C1, C2, Menu -->
  <g class="gp-hit" data-gp-key="C1">
    <circle cx="268" cy="116" r="13" fill="#0f172a" stroke="#64748b" stroke-width="2"/>
    <text x="268" y="120" text-anchor="middle" fill="#cbd5e1" font-size="10" font-weight="700">C1</text>
  </g>
  <g class="gp-hit" data-gp-key="C2">
    <circle cx="372" cy="116" r="13" fill="#0f172a" stroke="#64748b" stroke-width="2"/>
    <text x="372" y="120" text-anchor="middle" fill="#cbd5e1" font-size="10" font-weight="700">C2</text>
  </g>
  <g class="gp-hit" data-gp-key="Menu">
    <circle cx="320" cy="186" r="14" fill="#0f172a" stroke="#22c55e" stroke-width="2"/>
    <text x="320" y="190" text-anchor="middle" fill="#86efac" font-size="9" font-weight="700">PWR</text>
  </g>
  <rect x="292" y="96" width="56" height="24" rx="6" fill="#0b1220" stroke="#334155"/>
  <text x="320" y="112" text-anchor="middle" fill="#38bdf8" font-size="10" font-weight="700">GameSir T1d</text>

  <!-- Face buttons Y, B, A, X -->
  <g class="gp-hit" data-gp-key="Y">
    <circle cx="480" cy="98" r="17" fill="#0f172a" stroke="#facc15" stroke-width="2"/>
    <text x="480" y="103" text-anchor="middle" fill="#fde047" font-size="13" font-weight="800">Y</text>
  </g>
  <g class="gp-hit" data-gp-key="X">
    <circle cx="440" cy="136" r="17" fill="#0f172a" stroke="#38bdf8" stroke-width="2"/>
    <text x="440" y="141" text-anchor="middle" fill="#7dd3fc" font-size="13" font-weight="800">X</text>
  </g>
  <g class="gp-hit" data-gp-key="B">
    <circle cx="520" cy="136" r="17" fill="#0f172a" stroke="#ef4444" stroke-width="2"/>
    <text x="520" y="141" text-anchor="middle" fill="#fca5a5" font-size="13" font-weight="800">B</text>
  </g>
  <g class="gp-hit" data-gp-key="A">
    <circle cx="480" cy="174" r="17" fill="#0f172a" stroke="#22c55e" stroke-width="2"/>
    <text x="480" y="179" text-anchor="middle" fill="#86efac" font-size="13" font-weight="800">A</text>
  </g>

  <!-- Stick Esquerdo (LS) -->
  <g class="gp-hit" data-gp-key="ls">
    <circle cx="222" cy="196" r="34" fill="#090e17" stroke="#475569" stroke-width="2"/>
    <circle id="${prefix}-ls-dot" cx="222" cy="196" r="16" fill="#22d3ee" fill-opacity="0.85" stroke="#ffffff" stroke-width="2"/>
    <text x="222" y="246" text-anchor="middle" fill="#94a3b8" font-size="11" font-weight="700">STICK ESQ (L)</text>
  </g>

  <!-- Stick Direito (RS) -->
  <g class="gp-hit" data-gp-key="rs">
    <circle cx="418" cy="196" r="34" fill="#090e17" stroke="#475569" stroke-width="2"/>
    <circle id="${prefix}-rs-dot" cx="418" cy="196" r="16" fill="#22d3ee" fill-opacity="0.85" stroke="#ffffff" stroke-width="2"/>
    <text x="418" y="246" text-anchor="middle" fill="#94a3b8" font-size="11" font-weight="700">STICK DIR (R)</text>
  </g>
</svg>`;
}

export class ControllerManager {
  constructor({ sendSticks, sendAction, showToast }) {
    this.sendSticks = sendSticks;
    this.sendAction = sendAction;
    this.showToast = showToast;

    this.profile = {
      stickMode: "mode2",
      deadzone: 0.08,
      expo: 0.25,
      invert: { roll: false, pitch: false, throttle: false, yaw: false },
      calibration: {
        lxMin: 0, lxCenter: 512, lxMax: 1023,
        lyMin: 0, lyCenter: 512, lyMax: 1023,
        rxMin: 0, rxCenter: 512, rxMax: 1023,
        ryMin: 0, ryCenter: 512, ryMax: 1023,
      },
      buttonMap: {},
    };

    this.pilotEnabled = true;
    this.bleBackendConnected = false;
    this.webBtDevice = null;
    this.hidGamepadName = null;

    this.vLeft = { x: 0, y: 0 };
    this.vRight = { x: 0, y: 0 };
    this.keysDown = new Set();
    this.prevHidButtons = {};
    this.prevWebBtButtons = {};

    this.latestState = {
      source: "Teclado / Virtual",
      lxRaw: 512, lyRaw: 512, rxRaw: 512, ryRaw: 512, l2Raw: 0, r2Raw: 0,
      lx: 0, ly: 0, rx: 0, ry: 0,
      roll: 0, pitch: 0, throttle: 0, yaw: 0,
      buttons: {},
    };

    this._onInspectButton = null;
  }

  initDom() {
    document.getElementById("controller-tester-svg-host").innerHTML = buildGamepadSvg("tester");
    document.getElementById("tutorial-svg-host").innerHTML = buildGamepadSvg("tut");

    this._bindVirtualStick("vstick-left", "vstick-left-knob", this.vLeft);
    this._bindVirtualStick("vstick-right", "vstick-right-knob", this.vRight);
    this._bindKeyboard();
    this._bindTutorialSvgClicks();
    this._bindUiEvents();
    this.loadProfile();
    this.selectTutorialDoc("R2");
    this._startLoop();
  }

  async loadProfile() {
    try {
      const res = await fetch("/api/controller/profile");
      if (!res.ok) return;
      const p = await res.json();
      this.profile = p;
      this.syncProfileToUi();
    } catch (_) {}
  }

  syncProfileToUi() {
    const p = this.profile;
    document.getElementById("select-profile-mode").value = p.stickMode || "mode2";
    const dz = document.getElementById("slider-deadzone");
    const ex = document.getElementById("slider-expo");
    dz.value = String(p.deadzone ?? 0.08);
    ex.value = String(p.expo ?? 0.25);
    dz.dispatchEvent(new Event("input"));
    ex.dispatchEvent(new Event("input"));

    document.getElementById("inv-roll").checked = !!p.invert?.roll;
    document.getElementById("inv-pitch").checked = !!p.invert?.pitch;
    document.getElementById("inv-throttle").checked = !!p.invert?.throttle;
    document.getElementById("inv-yaw").checked = !!p.invert?.yaw;

    const modeLabels = { mode2: "Modo 2", mode1: "Modo 1", mode3: "Modo 3" };
    document.getElementById("badge-stick-mode").textContent = modeLabels[p.stickMode] || "Modo 2";
    const hints = {
      mode2: ["Subir / Descer & Girar (Yaw)", "Frente / Trás & Esquerda / Direita"],
      mode1: ["Frente / Trás & Girar (Yaw)", "Subir / Descer & Esquerda / Direita"],
      mode3: ["Frente / Trás & Esquerda / Direita", "Subir / Descer & Girar (Yaw)"],
    };
    const [hl, hr] = hints[p.stickMode] || hints.mode2;
    document.getElementById("hint-left-stick").textContent = hl;
    document.getElementById("hint-right-stick").textContent = hr;

    const host = document.getElementById("button-map-table");
    const map = p.buttonMap || {};
    host.innerHTML = Object.entries(map)
      .map(
        ([btn, act]) => `
      <div class="map-row">
        <kbd>${btn}</kbd>
        <select data-map-btn="${btn}">
          ${Object.entries(ACTION_LABELS)
            .map(([k, lbl]) => `<option value="${k}" ${k === act ? "selected" : ""}>${lbl}</option>`)
            .join("")}
        </select>
      </div>`
      )
      .join("");

    host.querySelectorAll("select[data-map-btn]").forEach((sel) => {
      sel.addEventListener("change", () => {
        this.profile.buttonMap[sel.dataset.mapBtn] = sel.value;
      });
    });
  }

  async saveProfile(patch = null) {
    if (!patch) {
      patch = {
        stickMode: document.getElementById("select-profile-mode").value,
        deadzone: parseFloat(document.getElementById("slider-deadzone").value),
        expo: parseFloat(document.getElementById("slider-expo").value),
        invert: {
          roll: document.getElementById("inv-roll").checked,
          pitch: document.getElementById("inv-pitch").checked,
          throttle: document.getElementById("inv-throttle").checked,
          yaw: document.getElementById("inv-yaw").checked,
        },
        buttonMap: this.profile.buttonMap,
      };
    }
    const res = await fetch("/api/controller/profile", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify(patch),
    });
    if (res.ok) {
      this.profile = await res.json();
      this.syncProfileToUi();
      this.showToast("Perfil do controle salvo com sucesso!");
    }
  }

  _bindUiEvents() {
    document.getElementById("btn-ble-scan").addEventListener("click", () => this.scanBleDevices());
    document.getElementById("btn-web-bt").addEventListener("click", () => this.connectWebBluetooth());
    document.getElementById("btn-ble-disconnect").addEventListener("click", () => this.disconnectBle());
    document.getElementById("chk-pilot-enable").addEventListener("change", (e) => {
      this.pilotEnabled = e.target.checked;
    });
    document.getElementById("btn-save-profile").addEventListener("click", () => this.saveProfile());
  }

  async scanBleDevices() {
    const list = document.getElementById("ble-device-list");
    const showAll = document.getElementById("chk-ble-show-all").checked;
    list.innerHTML = '<li class="device-empty">Procurando controles Bluetooth próximos (4s)...</li>';
    try {
      const res = await fetch(`/api/ble/scan?timeout=4.0&showAll=${showAll}`);
      const data = await res.json();
      if (!data.ok) {
        list.innerHTML = `<li class="device-empty">Erro no adaptador Bluetooth: ${data.error || "verifique se o Bluetooth do PC está ligado"}</li>`;
        return;
      }
      if (!data.devices.length) {
        list.innerHTML = '<li class="device-empty">Nenhum GameSir T1d detectado. Confira se o LED do controle está piscando ou marque "Mostrar todos os dispositivos BLE".</li>';
        return;
      }
      list.innerHTML = data.devices
        .map(
          (d) => `
        <li class="device-item ${d.isGameSir ? "is-gamesir" : ""}">
          <div>
            <strong>${d.name}</strong> ${d.isGameSir ? '<span class="badge">GameSir T1d</span>' : ""}
            <div class="muted-text">${d.address} · Sinal ${d.rssi} dBm</div>
          </div>
          <button type="button" class="btn-primary btn-ble-connect" data-addr="${d.address}" data-name="${d.name}">Conectar</button>
        </li>`
        )
        .join("");
      list.querySelectorAll(".btn-ble-connect").forEach((btn) => {
        btn.addEventListener("click", () => this.connectBleAddress(btn.dataset.addr, btn.dataset.name));
      });
    } catch (err) {
      list.innerHTML = `<li class="device-empty">Falha ao consultar scanner: ${err.message}</li>`;
    }
  }

  async connectBleAddress(address, name) {
    document.getElementById("ble-status-text").textContent = `Conectando a ${name}...`;
    try {
      const res = await fetch("/api/ble/connect", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ address, name, pilotEnabled: this.pilotEnabled }),
      });
      if (!res.ok) {
        const err = await res.json().catch(() => ({}));
        throw new Error(err.detail || "Falha ao conectar BLE");
      }
      this.showToast(`Controle ${name} conectado via Bluetooth BLE!`);
    } catch (err) {
      document.getElementById("ble-status-text").textContent = `Erro: ${err.message}`;
    }
  }

  async disconnectBle() {
    if (this.webBtDevice?.gatt?.connected) {
      this.webBtDevice.gatt.disconnect();
      this.webBtDevice = null;
    }
    await fetch("/api/ble/disconnect", { method: "POST" });
  }

  async connectWebBluetooth() {
    if (!navigator.bluetooth) {
      this.showToast("Este navegador não suporta Web Bluetooth. Use o botão Procurar GameSir T1d (Bluetooth PC).", "warn");
      return;
    }
    try {
      const device = await navigator.bluetooth.requestDevice({
        filters: [{ namePrefix: "Gamesir" }, { services: [GAMESIR_SERVICE_UUID] }],
        optionalServices: [GAMESIR_SERVICE_UUID],
      });
      const server = await device.gatt.connect();
      const service = await server.getPrimaryService(GAMESIR_SERVICE_UUID);
      const ch = await service.getCharacteristic(GAMESIR_CHAR_UUID);
      await ch.startNotifications();
      ch.addEventListener("characteristicvaluechanged", (ev) => {
        this._handleWebBtPacket(new Uint8Array(ev.target.value.buffer));
      });
      device.addEventListener("gattserverdisconnected", () => {
        this.webBtDevice = null;
        this.showToast("GameSir T1d (Web Bluetooth) desconectado.", "warn");
      });
      this.webBtDevice = device;
      this.showToast(`Web Bluetooth conectado: ${device.name}`);
    } catch (err) {
      if (err.name !== "NotFoundError") {
        this.showToast(`Erro Web Bluetooth: ${err.message}`, "warn");
      }
    }
  }

  _handleWebBtPacket(d) {
    if (d.length < 12) return;
    if (d[0] === 0xc9 && d[1] === 0xc6) return;
    if (d[0] !== 0xa1) return;

    const lxRaw = (d[2] << 2) | (d[3] >> 6);
    const lyRaw = ((d[3] & 0x3f) << 4) | (d[4] >> 4);
    const rxRaw = ((d[4] & 0x0f) << 6) | (d[5] >> 2);
    const ryRaw = ((d[5] & 0x03) << 8) | d[6];
    const l2Raw = d[7];
    const r2Raw = d[8];
    const b9 = d[9];
    const b10 = d[10];
    const dpad = d[11] & 0x0f;

    const dpadMap = {
      1: ["up"], 2: ["up", "right"], 3: ["right"], 4: ["down", "right"],
      5: ["down"], 6: ["down", "left"], 7: ["left"], 8: ["up", "left"],
    };
    const dirs = dpadMap[dpad] || [];
    const buttons = {
      A: !!(b9 & 0x01), B: !!(b9 & 0x02), Menu: !!(b9 & 0x04),
      X: !!(b9 & 0x08), Y: !!(b9 & 0x10), L1: !!(b9 & 0x40), R1: !!(b9 & 0x80),
      L2: !!(b10 & 0x01) || l2Raw > 140, R2: !!(b10 & 0x02) || r2Raw > 140,
      C1: !!(b10 & 0x04), C2: !!(b10 & 0x08), L3: !!(b10 & 0x20), R3: !!(b10 & 0x40),
      up: dirs.includes("up"), down: dirs.includes("down"), left: dirs.includes("left"), right: dirs.includes("right"),
    };

    const lx = this._normalize10Bit(lxRaw, "lx", false);
    const ly = this._normalize10Bit(lyRaw, "ly", true);
    const rx = this._normalize10Bit(rxRaw, "rx", false);
    const ry = this._normalize10Bit(ryRaw, "ry", true);

    this.latestState = {
      source: `Web Bluetooth (${this.webBtDevice?.name || "T1d"})`,
      lxRaw, lyRaw, rxRaw, ryRaw, l2Raw, r2Raw,
      lx, ly, rx, ry,
      ...this._mapByMode(lx, ly, rx, ry),
      buttons,
    };

    this._dispatchButtonEdges(buttons, this.prevWebBtButtons);
    this.prevWebBtButtons = buttons;
    if (this.pilotEnabled) {
      const fast = buttons.L2 && !buttons.up && !buttons.down && !buttons.left && !buttons.right;
      this.sendSticks(this.latestState.roll, this.latestState.pitch, this.latestState.throttle, this.latestState.yaw, fast);
    }
  }

  _normalize10Bit(raw, prefix, invertY) {
    const c = this.profile.calibration || {};
    const minV = c[`${prefix}Min`] ?? 0;
    const ctrV = c[`${prefix}Center`] ?? 512;
    const maxV = c[`${prefix}Max`] ?? 1023;
    let val = raw >= ctrV ? (raw - ctrV) / Math.max(1, maxV - ctrV) : (raw - ctrV) / Math.max(1, ctrV - minV);
    val = Math.max(-1, Math.min(1, val));
    if (invertY) val = -val;
    return this._applyCurve(val);
  }

  _applyCurve(val) {
    const dz = this.profile.deadzone ?? 0.08;
    const ex = this.profile.expo ?? 0.25;
    if (Math.abs(val) <= dz) return 0;
    const s = (Math.abs(val) - dz) / (1 - dz);
    return Math.sign(val) * s * ((1 - ex) + ex * s * s);
  }

  _mapByMode(lx, ly, rx, ry) {
    const inv = this.profile.invert || {};
    let roll, pitch, throttle, yaw;
    if (this.profile.stickMode === "mode1") {
      [roll, pitch, throttle, yaw] = [rx, ly, ry, lx];
    } else if (this.profile.stickMode === "mode3") {
      [roll, pitch, throttle, yaw] = [lx, ly, ry, rx];
    } else {
      [roll, pitch, throttle, yaw] = [rx, ry, ly, lx];
    }
    if (inv.roll) roll = -roll;
    if (inv.pitch) pitch = -pitch;
    if (inv.throttle) throttle = -throttle;
    if (inv.yaw) yaw = -yaw;
    return { roll, pitch, throttle, yaw };
  }

  _dispatchButtonEdges(btn, prev) {
    const rising = (k) => !!btn[k] && !prev[k];
    const bmap = this.profile.buttonMap || {};
    if (btn.C1 && btn.C2 && btn.L1 && btn.R1 && !(prev.C1 && prev.C2 && prev.L1 && prev.R1)) {
      this.sendAction(bmap["C1+C2+L1+R1"] || "emergency");
      return;
    }
    if (btn.R2) {
      for (const f of ["Y", "B", "A", "X"]) {
        if (rising(f) && bmap[`R2+${f}`]) {
          this.sendAction(bmap[`R2+${f}`]);
          return;
        }
      }
    }
    if (btn.L2) {
      for (const d of ["up", "down", "left", "right"]) {
        if (rising(d) && bmap[`L2+${d}`]) {
          this.sendAction(bmap[`L2+${d}`]);
          return;
        }
      }
    }
    for (const k of ["R1", "L1", "A", "X", "Y", "B", "C1", "C2", "up", "down", "left", "right"]) {
      if (k === "Y" && btn.R2) continue;
      if (["up", "down", "left", "right"].includes(k) && btn.L2) continue;
      if (rising(k) && bmap[k]) {
        this.sendAction(bmap[k]);
      }
    }
    // Se tutorial aberto, inspeciona botão apertado ao vivo
    const tutDlg = document.getElementById("dialog-tutorial");
    if (tutDlg?.open) {
      for (const k of ["R2", "L2", "R1", "L1", "Y", "B", "A", "X", "C1", "C2", "Menu"]) {
        if (rising(k)) this.selectTutorialDoc(k);
      }
      if (rising("up") || rising("down") || rising("left") || rising("right")) this.selectTutorialDoc("dpad");
    }
  }

  onBackendSnapshot(snap) {
    const ble = snap.ble;
    if (!ble) return;
    this.bleBackendConnected = !!ble.connected;
    const statusText = ble.connected
      ? `Conectado: ${ble.deviceName} (${ble.packetsRx} pacotes)`
      : ble.lastError
        ? `Erro: ${ble.lastError}`
        : "Desconectado";
    document.getElementById("ble-status-text").textContent = statusText;
    document.getElementById("btn-ble-disconnect").hidden = !ble.connected && !this.webBtDevice;

    if (ble.connected && ble.raw) {
      this.latestState = {
        source: `${ble.deviceName || "GameSir T1d"} (BLE)`,
        lxRaw: ble.raw.lxRaw, lyRaw: ble.raw.lyRaw, rxRaw: ble.raw.rxRaw, ryRaw: ble.raw.ryRaw,
        l2Raw: ble.raw.l2Raw, r2Raw: ble.raw.r2Raw,
        lx: ble.axes.lx, ly: ble.axes.ly, rx: ble.axes.rx, ry: ble.axes.ry,
        roll: ble.axes.roll, pitch: ble.axes.pitch, throttle: ble.axes.throttle, yaw: ble.axes.yaw,
        buttons: ble.raw.buttons || {},
      };
      // Inspetor no tutorial se algum botão estiver pressionado
      if (document.getElementById("dialog-tutorial")?.open) {
        const activeBtn = Object.entries(this.latestState.buttons).find(([, v]) => v);
        if (activeBtn) {
          const mapKey = ["up", "down", "left", "right"].includes(activeBtn[0]) ? "dpad" : activeBtn[0];
          if (BUTTON_DOCS[mapKey]) this.selectTutorialDoc(mapKey);
        }
      }
    }
    this._renderControllerTelemetry();
  }

  _pollHidGamepad() {
    if (this.bleBackendConnected || this.webBtDevice?.gatt?.connected) return;
    const gps = navigator.getGamepads ? navigator.getGamepads() : [];
    const gp = Array.from(gps).find((g) => g && g.connected);
    if (!gp) {
      if (this.hidGamepadName) {
        this.hidGamepadName = null;
        document.getElementById("hid-gamepad-status").textContent = "Nenhum gamepad HID ativo. Pressione um botão no controle conectado.";
      }
      return;
    }
    this.hidGamepadName = gp.id;
    document.getElementById("hid-gamepad-status").textContent = `Ativo (USB/BT): ${gp.id}`;

    const lx = this._applyCurve(gp.axes[0] || 0);
    const ly = this._applyCurve(-(gp.axes[1] || 0));
    const rx = this._applyCurve(gp.axes[2] || 0);
    const ry = this._applyCurve(-(gp.axes[3] || 0));
    const b = gp.buttons;
    const buttons = {
      A: !!b[0]?.pressed, B: !!b[1]?.pressed, X: !!b[2]?.pressed, Y: !!b[3]?.pressed,
      L1: !!b[4]?.pressed, R1: !!b[5]?.pressed,
      L2: (b[6]?.value ?? 0) > 0.45, R2: (b[7]?.value ?? 0) > 0.45,
      C1: !!b[8]?.pressed, C2: !!b[9]?.pressed,
      L3: !!b[10]?.pressed, R3: !!b[11]?.pressed,
      up: !!b[12]?.pressed, down: !!b[13]?.pressed, left: !!b[14]?.pressed, right: !!b[15]?.pressed,
      Menu: !!b[16]?.pressed,
    };

    const mapped = this._mapByMode(lx, ly, rx, ry);
    this.latestState = {
      source: gp.id.split("(")[0].trim().slice(0, 22),
      lxRaw: Math.round((lx + 1) * 511.5),
      lyRaw: Math.round((-ly + 1) * 511.5),
      rxRaw: Math.round((rx + 1) * 511.5),
      ryRaw: Math.round((-ry + 1) * 511.5),
      l2Raw: Math.round((b[6]?.value ?? 0) * 255),
      r2Raw: Math.round((b[7]?.value ?? 0) * 255),
      lx, ly, rx, ry,
      ...mapped,
      buttons,
    };

    this._dispatchButtonEdges(buttons, this.prevHidButtons);
    this.prevHidButtons = buttons;

    if (this.pilotEnabled) {
      const fast = buttons.L2 && !buttons.up && !buttons.down && !buttons.left && !buttons.right;
      this.sendSticks(mapped.roll, mapped.pitch, mapped.throttle, mapped.yaw, fast);
    }
  }

  _bindVirtualStick(areaId, knobId, targetObj) {
    const area = document.getElementById(areaId);
    const knob = document.getElementById(knobId);
    let dragging = false;
    const update = (clientX, clientY) => {
      const r = area.getBoundingClientRect();
      const maxR = r.width * 0.36;
      const dx = clientX - (r.left + r.width / 2);
      const dy = clientY - (r.top + r.height / 2);
      const dist = Math.hypot(dx, dy);
      const clamp = dist > maxR ? maxR / dist : 1;
      const nx = (dx * clamp) / maxR;
      const ny = -(dy * clamp) / maxR;
      targetObj.x = nx;
      targetObj.y = ny;
      knob.style.left = `${50 + nx * 36}%`;
      knob.style.top = `${50 - ny * 36}%`;
    };
    const release = () => {
      dragging = false;
      targetObj.x = 0;
      targetObj.y = 0;
      knob.style.left = "50%";
      knob.style.top = "50%";
    };
    area.addEventListener("pointerdown", (e) => {
      dragging = true;
      area.setPointerCapture(e.pointerId);
      update(e.clientX, e.clientY);
    });
    area.addEventListener("pointermove", (e) => {
      if (dragging) update(e.clientX, e.clientY);
    });
    area.addEventListener("pointerup", release);
    area.addEventListener("pointercancel", release);
  }

  _bindKeyboard() {
    window.addEventListener("keydown", (e) => {
      if (["INPUT", "TEXTAREA", "SELECT"].includes(e.target?.tagName)) return;
      if (e.shiftKey && e.key === "Escape") {
        e.preventDefault();
        this.sendAction("emergency");
        return;
      }
      if (["ArrowUp", "ArrowDown", "ArrowLeft", "ArrowRight", " "].includes(e.key) && !document.querySelector("dialog[open]")) {
        e.preventDefault();
      }
      if (!e.repeat) {
        if (e.code === "Space" && !document.querySelector("dialog[open]")) this.sendAction("takeoff_or_land");
        else if (e.code === "KeyR" && !e.ctrlKey) this.sendAction("toggle_recording");
        else if (e.code === "KeyP") this.sendAction("photo");
      }
      this.keysDown.add(e.code);
    });
    window.addEventListener("keyup", (e) => this.keysDown.delete(e.code));
    window.addEventListener("blur", () => this.keysDown.clear());
  }

  _startLoop() {
    setInterval(() => {
      this._pollHidGamepad();

      // Se nem BLE nem WebBT nem Gamepad estiverem mexendo, combina teclado + joystick virtual
      const kbThrottle = (this.keysDown.has("KeyW") ? 0.75 : 0) + (this.keysDown.has("KeyS") ? -0.75 : 0);
      const kbYaw = (this.keysDown.has("KeyD") ? 0.75 : 0) + (this.keysDown.has("KeyA") ? -0.75 : 0);
      const kbPitch = (this.keysDown.has("ArrowUp") ? 0.75 : 0) + (this.keysDown.has("ArrowDown") ? -0.75 : 0);
      const kbRoll = (this.keysDown.has("ArrowRight") ? 0.75 : 0) + (this.keysDown.has("ArrowLeft") ? -0.75 : 0);
      const kbFast = this.keysDown.has("ShiftLeft") || this.keysDown.has("ShiftRight");

      const virtualOrKbActive =
        Math.abs(this.vLeft.x) > 0.01 ||
        Math.abs(this.vLeft.y) > 0.01 ||
        Math.abs(this.vRight.x) > 0.01 ||
        Math.abs(this.vRight.y) > 0.01 ||
        kbThrottle !== 0 || kbYaw !== 0 || kbPitch !== 0 || kbRoll !== 0;

      if (!this.bleBackendConnected && !this.webBtDevice?.gatt?.connected && !this.hidGamepadName) {
        const lx = Math.max(-1, Math.min(1, this.vLeft.x + kbYaw));
        const ly = Math.max(-1, Math.min(1, this.vLeft.y + kbThrottle));
        const rx = Math.max(-1, Math.min(1, this.vRight.x + kbRoll));
        const ry = Math.max(-1, Math.min(1, this.vRight.y + kbPitch));
        const mapped = this._mapByMode(lx, ly, rx, ry);
        this.latestState.lx = lx;
        this.latestState.ly = ly;
        this.latestState.rx = rx;
        this.latestState.ry = ry;
        this.latestState.roll = mapped.roll;
        this.latestState.pitch = mapped.pitch;
        this.latestState.throttle = mapped.throttle;
        this.latestState.yaw = mapped.yaw;
        this.latestState.source = virtualOrKbActive ? "Teclado / Virtual" : "Pronto (Teclado / USB / BLE)";
        this.sendSticks(mapped.roll, mapped.pitch, mapped.throttle, mapped.yaw, kbFast);
      } else if (virtualOrKbActive) {
        // Permite assumir controle imediato via virtual/teclado caso usuário arraste na tela
        this.sendSticks(
          this.vRight.x || kbRoll,
          this.vRight.y || kbPitch,
          this.vLeft.y || kbThrottle,
          this.vLeft.x || kbYaw,
          kbFast
        );
      }

      this._renderControllerTelemetry();
    }, 50);
  }

  _renderControllerTelemetry() {
    const s = this.latestState;
    document.getElementById("val-gamepad").textContent = s.source;
    document.getElementById("dot-gamepad").className =
      this.bleBackendConnected || this.webBtDevice?.gatt?.connected || this.hidGamepadName ? "dot online" : "dot";

    // Espelha nos joysticks da tela principal se usuário não estiver segurando manualmente
    if (this.bleBackendConnected || this.webBtDevice?.gatt?.connected || this.hidGamepadName) {
      const lk = document.getElementById("vstick-left-knob");
      const rk = document.getElementById("vstick-right-knob");
      lk.style.left = `${50 + s.lx * 36}%`;
      lk.style.top = `${50 - s.ly * 36}%`;
      rk.style.left = `${50 + s.rx * 36}%`;
      rk.style.top = `${50 - s.ry * 36}%`;
    }

    document.getElementById("read-throttle").textContent = (s.throttle ?? 0).toFixed(2);
    document.getElementById("read-yaw").textContent = (s.yaw ?? 0).toFixed(2);
    document.getElementById("read-roll").textContent = (s.roll ?? 0).toFixed(2);
    document.getElementById("read-pitch").textContent = (s.pitch ?? 0).toFixed(2);

    document.getElementById("raw-lx").textContent = s.lxRaw;
    document.getElementById("raw-ly").textContent = s.lyRaw;
    document.getElementById("raw-rx").textContent = s.rxRaw;
    document.getElementById("raw-ry").textContent = s.ryRaw;
    document.getElementById("raw-l2").textContent = s.l2Raw;
    document.getElementById("raw-r2").textContent = s.r2Raw;

    this._highlightSvg("tester", s);
    this._highlightSvg("tut", s);
  }

  _highlightSvg(prefix, s) {
    const lsDot = document.getElementById(`${prefix}-ls-dot`);
    const rsDot = document.getElementById(`${prefix}-rs-dot`);
    if (lsDot) {
      lsDot.setAttribute("cx", String(222 + (s.lx || 0) * 18));
      lsDot.setAttribute("cy", String(196 - (s.ly || 0) * 18));
    }
    if (rsDot) {
      rsDot.setAttribute("cx", String(418 + (s.rx || 0) * 18));
      rsDot.setAttribute("cy", String(196 - (s.ry || 0) * 18));
    }

    const host = document.getElementById(prefix === "tester" ? "controller-tester-svg-host" : "tutorial-svg-host");
    if (!host) return;
    host.querySelectorAll(".gp-hit").forEach((g) => {
      const k = g.dataset.gpKey;
      const pressed =
        k === "dpad"
          ? s.buttons.up || s.buttons.down || s.buttons.left || s.buttons.right
          : !!s.buttons[k];
      g.querySelectorAll("rect, circle").forEach((el) => {
        if (el.id.endsWith("-dot")) return;
        if (el.dataset.gpPart) {
          el.style.fill = s.buttons[el.dataset.gpPart] ? "#06b6d4" : "#0f172a";
        } else {
          el.style.fill = pressed ? "#06b6d4" : "#0f172a";
        }
      });
    });
  }

  _bindTutorialSvgClicks() {
    const host = document.getElementById("tutorial-svg-host");
    host.querySelectorAll(".gp-hit").forEach((g) => {
      g.style.cursor = "pointer";
      g.addEventListener("click", () => this.selectTutorialDoc(g.dataset.gpKey));
      g.addEventListener("mouseenter", () => this.selectTutorialDoc(g.dataset.gpKey));
    });
  }

  selectTutorialDoc(key) {
    const doc = BUTTON_DOCS[key];
    if (!doc) return;
    document.getElementById("tut-btn-badge").textContent = `BOTÃO ${key.toUpperCase()}`;
    document.getElementById("tut-btn-name").textContent = doc.title;
    document.getElementById("tut-btn-equiv").textContent = doc.equiv;
    document.getElementById("tut-btn-actions").innerHTML = doc.items
      .map((item) => `<div class="tut-action-item">${item}</div>`)
      .join("");
  }
}
