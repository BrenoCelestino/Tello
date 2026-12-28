// calibration.js — Assistente Guiado de IMU (6 posições com imagens oficiais), CoG, Sticks e Hélices

const IMU_WIZARD_STEPS = [
  {
    idx: 0,
    badge: "ETAPA 0 DE 7 — PREPARAÇÃO OBRIGATÓRIA",
    title: "Remova as 4 hélices e apoie o drone em mesa nivelada",
    photo: "/assets/tello/imu_icon_step_01.png",
    blueprint: "/assets/tello/imu_state1.png",
    desc: "Antes de iniciar a rotina de calibração da IMU (`0x1054` / `0x005A`), prepare o drone em segurança:",
    bullets: [
      "Desligue os motores e confirme que a bateria está acima de 50%.",
      "REMOVA todas as 4 hélices com cuidado usando a ferramenta plástica.",
      "Coloque o Tello ligado sobre uma mesa firme, perfeitamente plana e livre de vibrações.",
      "Clique em 'Iniciar Calibração IMU no Drone' abaixo ou avance os passos para estudar as 6 posições.",
    ],
    check: null,
  },
  {
    idx: 1,
    badge: "POSIÇÃO 1 DE 6 — HORIZONTAL NORMAL",
    title: "Apoie o drone na horizontal normal (pés para baixo)",
    photo: "/assets/tello/imu_icon_step_01.png",
    blueprint: "/assets/tello/imu_state1.png",
    desc: "Mantenha o Tello apoiado normalmente pelos 4 pés sobre a mesa, com a carcaça branca TELLO para cima e a câmera apontada para você.",
    bullets: [
      "Não toque nem empurre o drone enquanto o sensor coleta os dados desta face.",
      "O LED frontal piscará verde rápido quando esta posição for concluída (pode levar 20–40s no drone real).",
    ],
    check: (imu) => Math.abs(imu.accZ) >= 0.78,
  },
  {
    idx: 2,
    badge: "POSIÇÃO 2 DE 6 — LATERAL (TAMPA BRANCA À ESQUERDA)",
    title: "Vire o drone de lado com a tampa branca TELLO à esquerda",
    photo: "/assets/tello/imu_icon_step_02.png",
    blueprint: "/assets/tello/imu_state2.png",
    desc: "Gire o Tello 90° apoiando-o em pé sobre os protetores laterais, de forma que a tampa branca fique virada para a ESQUERDA, a barriga preta para a direita e a câmera para frente.",
    bullets: [
      "Segure suavemente apenas se a superfície escorregar, mantendo-o totalmente imóvel até a confirmação.",
      "Aguarde o LED frontal piscar verde rápido para avançar para a Posição 3.",
    ],
    check: (imu) => Math.abs(imu.accY) >= 0.78,
  },
  {
    idx: 3,
    badge: "POSIÇÃO 3 DE 6 — LATERAL OPOSTA (TAMPA BRANCA À DIREITA)",
    title: "Vire para o outro lado com a tampa branca TELLO à direita",
    photo: "/assets/tello/imu_icon_step_03.png",
    blueprint: "/assets/tello/imu_state3.png",
    desc: "Apoie o Tello em pé sobre o lado oposto: agora a tampa branca fica virada para a DIREITA, as frestas pretas inferiores para a esquerda e a câmera apontando para frente.",
    bullets: [
      "Certifique-se de que ambos os motores desse lado estão bem apoiados e o drone não balança.",
      "Aguarde o sinal verde antes de virar para a Posição 4.",
    ],
    check: (imu) => Math.abs(imu.accY) >= 0.78,
  },
  {
    idx: 4,
    badge: "POSIÇÃO 4 DE 6 — NARIZ / CÂMERA PARA BAIXO",
    title: "Deixe o drone em pé com a câmera apoiada para baixo",
    photo: "/assets/tello/imu_icon_step_04.png",
    blueprint: "/assets/tello/imu_state4.png",
    desc: "Posicione o Tello verticalmente apoiado na parte frontal: o recorte da bateria e o logotipo TELLO invertido ficam voltados para CIMA e a lente da câmera aponta para a mesa.",
    bullets: [
      "Mantenha o corpo bem vertical sem inclinação lateral.",
      "Aguarde o LED piscar verde rápido confirmando a captura vertical frontal.",
    ],
    check: (imu) => Math.abs(imu.accX) >= 0.78,
  },
  {
    idx: 5,
    badge: "POSIÇÃO 5 DE 6 — NARIZ / CÂMERA PARA CIMA",
    title: "Apoie pela traseira com a câmera apontando para cima",
    photo: "/assets/tello/imu_icon_step_05.png",
    blueprint: "/assets/tello/imu_state5.png",
    desc: "Apoie a traseira/compartimento da bateria verticalmente sobre a mesa (logotipo TELLO legível na parte inferior) e deixe a câmera apontando diretamente para o teto.",
    bullets: [
      "Evite pressionar ou fechar as aberturas de ventilação sob risco de aquecimento.",
      "Aguarde a conclusão da quinta face.",
    ],
    check: (imu) => Math.abs(imu.accX) >= 0.78,
  },
  {
    idx: 6,
    badge: "POSIÇÃO 6 DE 6 — INVERTIDO (BARRIGA PARA CIMA)",
    title: "Vire de cabeça para baixo apoiando a tampa branca na mesa",
    photo: "/assets/tello/imu_icon_step_06.png",
    blueprint: "/assets/tello/imu_state6.png",
    desc: "Coloque o Tello de costas na mesa com os 4 eixos dos motores apontando para baixo e a barriga preta (grade/sensores inferiores) virada para cima.",
    bullets: [
      "Última face! Mantenha o drone completamente parado até o progresso atingir 100%.",
    ],
    check: (imu) => Math.abs(imu.accZ) >= 0.78,
  },
  {
    idx: 7,
    badge: "CALIBRAÇÃO CONCLUÍDA COM SUCESSO",
    title: "Reinicie o drone e reinstale as hélices (CW e CCW)",
    photo: "/assets/tello/calibrate_ok.png",
    blueprint: "/assets/diagrams/tello_props.svg",
    desc: "A calibração dos 6 eixos da IMU foi concluída!",
    bullets: [
      "Desligue e ligue novamente o Tello pelo botão lateral antes do próximo voo.",
      "Confira na aba 'Hélices & Sensores' as diagonais exatas (Com Marca CW vs Sem Marca CCW) ao recolocar as hélices.",
    ],
    check: null,
  },
];

export class CalibrationWizard {
  constructor({ controllerMgr, showToast }) {
    this.controller = controllerMgr;
    this.showToast = showToast;
    this.currentStep = 0;
    this.autoFollowDrone = true;
    this.lastImu = { accX: 0, accY: 0, accZ: -1 };
    this.cogTimerInterval = null;

    // Captura de limites dos sticks do controle
    this.stickExtentsActive = false;
    this.tempCal = null;
  }

  initDom() {
    const dots = document.getElementById("cal-steps-dots");
    dots.innerHTML = [1, 2, 3, 4, 5, 6]
      .map((n) => `<button type="button" class="step-chip" data-cal-step="${n}">Posição ${n}</button>`)
      .join("");
    dots.querySelectorAll(".step-chip").forEach((el) => {
      el.addEventListener("click", () => {
        this.autoFollowDrone = false;
        this.setStep(Number(el.dataset.calStep));
      });
    });

    document.getElementById("btn-cal-prev").addEventListener("click", () => {
      this.autoFollowDrone = false;
      this.setStep(Math.max(0, this.currentStep - 1));
    });
    document.getElementById("btn-cal-next").addEventListener("click", () => {
      this.autoFollowDrone = false;
      this.setStep(Math.min(7, this.currentStep + 1));
    });
    document.getElementById("btn-cal-start-imu").addEventListener("click", () => this.startImuCalibration());
    document.getElementById("btn-cal-gravity").addEventListener("click", () => this.startGravityCalibration());

    // Sticks do controle
    document.getElementById("btn-sc-center").addEventListener("click", () => this.captureStickCenter());
    document.getElementById("btn-sc-extents").addEventListener("click", () => this.captureStickExtents());
    document.getElementById("btn-sc-save").addEventListener("click", () => this.saveStickCalibration());
    document.getElementById("btn-sc-reset").addEventListener("click", () => this.resetStickCalibration());

    this.renderStep();
    setInterval(() => this._renderStickCalCanvas(), 60);
  }

  setStep(idx) {
    this.currentStep = Math.max(0, Math.min(7, idx));
    this.renderStep();
  }

  renderStep() {
    const st = IMU_WIZARD_STEPS[this.currentStep];
    document.getElementById("cal-step-badge").textContent = st.badge;
    document.getElementById("cal-step-title").textContent = st.title;
    document.getElementById("cal-step-desc").textContent = st.desc;
    document.getElementById("cal-step-photo").src = st.photo;
    document.getElementById("cal-step-blueprint").src = st.blueprint;
    document.getElementById("cal-step-bullets").innerHTML = st.bullets.map((b) => `<li>${b}</li>`).join("");

    document.querySelectorAll("#cal-steps-dots .step-chip").forEach((el) => {
      const n = Number(el.dataset.calStep);
      el.classList.toggle("active", n === this.currentStep);
    });
  }

  async startImuCalibration() {
    this.autoFollowDrone = true;
    this.setStep(1);
    const res = await fetch("/api/calibration/imu/start", { method: "POST" });
    if (res.ok) {
      this.showToast("Rotina de calibração IMU iniciada! Posicione o drone conforme o guia.");
    }
  }

  async startGravityCalibration() {
    const res = await fetch("/api/calibration/gravity/start", { method: "POST" });
    if (res.ok) {
      this.showToast("Calibração de Centro de Gravidade (CoG) iniciada! Não mexa nos controles por 15s.");
      const endTs = Date.now() + 15000;
      clearInterval(this.cogTimerInterval);
      this.cogTimerInterval = setInterval(() => {
        const rem = Math.max(0, (endTs - Date.now()) / 1000);
        document.getElementById("cog-timer-pill").textContent = `${rem.toFixed(1)} s`;
        document.getElementById("cog-status-text").textContent =
          rem > 0 ? "Calibrando equilíbrio em hover..." : "Calibração concluída!";
        if (rem <= 0) {
          clearInterval(this.cogTimerInterval);
        }
      }, 200);
    }
  }

  onTelemetry(snap) {
    const imu = snap.imu || {};
    this.lastImu = imu;
    const ax = Number(imu.accX ?? 0).toFixed(2);
    const ay = Number(imu.accY ?? 0).toFixed(2);
    const az = Number(imu.accZ ?? -1).toFixed(2);
    document.getElementById("cal-accel-vals").textContent = `X: ${ax}g · Y: ${ay}g · Z: ${az}g`;

    const st = IMU_WIZARD_STEPS[this.currentStep];
    const matchEl = document.getElementById("cal-orient-match");
    if (st.check && imu.hasImu) {
      const ok = st.check(imu);
      matchEl.textContent = ok ? "Posição compatível com a etapa!" : "Gire para a orientação mostrada";
      matchEl.className = ok ? "match-pill ok" : "match-pill";
    } else {
      matchEl.textContent = snap.connectionState === "CONNECTED" ? "Sensor ativo" : "Modo estudo offline";
      matchEl.className = "match-pill";
    }

    const cs = snap.calibrationStatus;
    const fd = snap.flightData || {};
    if (cs) {
      document.getElementById("cal-progress-fill").style.width = `${cs.progress}%`;
      document.getElementById("cal-drone-pct").textContent = `${cs.progress}%`;
      document.getElementById("cal-progress-text").textContent = `Passos concluídos pelo drone: ${cs.stepsDone}/6`;
      document.querySelectorAll("#cal-steps-dots .step-chip").forEach((el) => {
        const n = Number(el.dataset.calStep);
        el.classList.toggle("done", !!(cs.stepMask & (1 << (n - 1))));
      });
      if (this.autoFollowDrone) {
        if (cs.isDone) this.setStep(7);
        else if (fd.imuCalibrationState >= 1 && fd.imuCalibrationState <= 6) {
          this.setStep(fd.imuCalibrationState);
        }
      }
    }

    // Diagnóstico de sensores na aba Hélices & Sensores
    const diag = document.getElementById("sensor-diag-grid");
    diag.innerHTML = [
      ["IMU (Giroscópio/Acel.)", fd.imuOk ? "OK" : "Atenção"],
      ["Barômetro (Pressão)", fd.pressureOk ? "OK" : "Atenção"],
      ["Visão Óptica Inferior", fd.downVisualOk ? "OK" : "Baixa luz / Chão"],
      ["Gravidade / CoG", fd.gravityOk ? "Calibrado" : "Pendente"],
      ["Sensor ToF Altura", imu.tofRawDistance ? `${imu.tofRawDistance} mm` : "--"],
      ["Estado Bateria", fd.batteryStateOk ? "OK" : "Verificar"],
    ]
      .map(([k, v]) => `<div class="sensor-card"><span>${k}</span><b>${v}</b></div>`)
      .join("");
  }

  captureStickCenter() {
    const s = this.controller.latestState;
    this.tempCal = {
      ...(this.controller.profile.calibration || {}),
      lxCenter: s.lxRaw,
      lyCenter: s.lyRaw,
      rxCenter: s.rxRaw,
      ryCenter: s.ryRaw,
    };
    this.controller.profile.calibration = this.tempCal;
    this.showToast(`Centro neutro capturado: L(${s.lxRaw},${s.lyRaw}) R(${s.rxRaw},${s.ryRaw})`);
  }

  captureStickExtents() {
    const base = this.tempCal || { ...(this.controller.profile.calibration || {}) };
    base.lxMin = this.controller.latestState.lxRaw;
    base.lxMax = this.controller.latestState.lxRaw;
    base.lyMin = this.controller.latestState.lyRaw;
    base.lyMax = this.controller.latestState.lyRaw;
    base.rxMin = this.controller.latestState.rxRaw;
    base.rxMax = this.controller.latestState.rxRaw;
    base.ryMin = this.controller.latestState.ryRaw;
    base.ryMax = this.controller.latestState.ryRaw;
    this.tempCal = base;
    this.stickExtentsActive = true;
    this.showToast("Gire os dois analógicos até o fim do curso durante 5 segundos!");
    setTimeout(() => {
      this.stickExtentsActive = false;
      this.showToast("Limites capturados! Clique em 'Salvar Calibração do Controle'.");
    }, 5000);
  }

  async saveStickCalibration() {
    await this.controller.saveProfile({ calibration: this.controller.profile.calibration });
  }

  async resetStickCalibration() {
    const def = {
      lxMin: 0, lxCenter: 512, lxMax: 1023,
      lyMin: 0, lyCenter: 512, lyMax: 1023,
      rxMin: 0, rxCenter: 512, rxMax: 1023,
      ryMin: 0, ryCenter: 512, ryMax: 1023,
    };
    this.controller.profile.calibration = def;
    await this.controller.saveProfile({ calibration: def });
  }

  _renderStickCalCanvas() {
    const dlg = document.getElementById("dialog-calibration");
    if (!dlg?.open) return;
    const s = this.controller.latestState;

    if (this.stickExtentsActive && this.tempCal) {
      this.tempCal.lxMin = Math.min(this.tempCal.lxMin, s.lxRaw);
      this.tempCal.lxMax = Math.max(this.tempCal.lxMax, s.lxRaw);
      this.tempCal.lyMin = Math.min(this.tempCal.lyMin, s.lyRaw);
      this.tempCal.lyMax = Math.max(this.tempCal.lyMax, s.lyRaw);
      this.tempCal.rxMin = Math.min(this.tempCal.rxMin, s.rxRaw);
      this.tempCal.rxMax = Math.max(this.tempCal.rxMax, s.rxRaw);
      this.tempCal.ryMin = Math.min(this.tempCal.ryMin, s.ryRaw);
      this.tempCal.ryMax = Math.max(this.tempCal.ryMax, s.ryRaw);
      this.controller.profile.calibration = this.tempCal;
    }

    const cal = this.controller.profile.calibration || {};
    document.getElementById("sc-lx").textContent = s.lxRaw;
    document.getElementById("sc-ly").textContent = s.lyRaw;
    document.getElementById("sc-rx").textContent = s.rxRaw;
    document.getElementById("sc-ry").textContent = s.ryRaw;
    document.getElementById("sc-lx-range").textContent = `${cal.lxMin}..${cal.lxCenter}..${cal.lxMax}`;
    document.getElementById("sc-ly-range").textContent = `${cal.lyMin}..${cal.lyCenter}..${cal.lyMax}`;
    document.getElementById("sc-rx-range").textContent = `${cal.rxMin}..${cal.rxCenter}..${cal.rxMax}`;
    document.getElementById("sc-ry-range").textContent = `${cal.ryMin}..${cal.ryCenter}..${cal.ryMax}`;

    const cv = document.getElementById("stick-cal-canvas");
    const ctx = cv.getContext("2d");
    ctx.clearRect(0, 0, cv.width, cv.height);

    const drawBox = (cx, cy, rawX, rawY, label) => {
      const r = 82;
      ctx.strokeStyle = "#334155";
      ctx.lineWidth = 2;
      ctx.strokeRect(cx - r, cy - r, r * 2, r * 2);
      ctx.beginPath();
      ctx.moveTo(cx - r, cy);
      ctx.lineTo(cx + r, cy);
      ctx.moveTo(cx, cy - r);
      ctx.lineTo(cx, cy + r);
      ctx.stroke();

      const px = cx + ((rawX - 512) / 512) * r;
      const py = cy + ((rawY - 512) / 512) * r;
      ctx.fillStyle = "#22d3ee";
      ctx.beginPath();
      ctx.arc(px, py, 9, 0, Math.PI * 2);
      ctx.fill();

      ctx.fillStyle = "#cbd5e1";
      ctx.font = "12px system-ui";
      ctx.fillText(label, cx - 42, cy + r + 18);
    };

    drawBox(140, 110, s.lxRaw, s.lyRaw, "Stick Esquerdo");
    drawBox(380, 110, s.rxRaw, s.ryRaw, "Stick Direito");
  }
}
