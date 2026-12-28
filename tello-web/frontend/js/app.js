// app.js — Orquestrador WebSockets, HUD FPV, Fallbacks de Plataforma Web Moderna e Tema

import { ControllerManager } from "/js/controller.js";
import { CalibrationWizard } from "/js/calibration.js";
import { MediaAndLogsManager } from "/js/media_logs.js";

class TelloStudioApp {
  constructor() {
    this.connected = false;
    this.connectionState = "DISCONNECTED";
    this.videoAspect169 = false;
    this.exposureLevel = 0;

    this.tlmWs = null;
    this.vidWs = null;
    this.lastSticksSent = 0;
    this.hasVideoFrame = false;
    this.lastWsVideoMs = 0;
    this._latestVidBuffer = null;
    this._drawingFrame = false;
    this._httpFallbackBusy = false;

    this.mediaLogs = new MediaAndLogsManager({ showToast: this.showToast.bind(this) });
    this.controller = new ControllerManager({
      sendSticks: this.sendSticks.bind(this),
      sendAction: this.sendAction.bind(this),
      showToast: this.showToast.bind(this),
    });
    this.calibration = new CalibrationWizard({
      controllerMgr: this.controller,
      showToast: this.showToast.bind(this),
    });
  }

  boot() {
    this._installModernWebFallbacks();
    this._setupThemeToggle();
    this._setupTabs();
    this._setupSliders();
    this._setupFlightUi();

    this.mediaLogs.initDom();
    this.controller.initDom();
    this.calibration.initDom();

    this.refreshNetworkInterfaces();
    this._openWebSockets();
  }

  _installModernWebFallbacks() {
    // Fallback offline caso comando declarativo commandfor/command não seja nativo
    if (!("commandForElement" in HTMLButtonElement.prototype)) {
      document.addEventListener("click", (ev) => {
        const btn = ev.target.closest("button[commandfor]");
        if (!btn) return;
        const target = document.getElementById(btn.getAttribute("commandfor"));
        if (!target || typeof target.showModal !== "function") return;
        const cmd = btn.getAttribute("command");
        if (cmd === "show-modal" && !target.open) target.showModal();
        else if (cmd === "close" && target.open) target.close();
      });
    }

    // Fallback offline para closedby="any" em <dialog>
    if (!("closedBy" in HTMLDialogElement.prototype)) {
      const outside = (e, dlg) => {
        const r = dlg.getBoundingClientRect();
        return e.clientX < r.left || e.clientX > r.right || e.clientY < r.top || e.clientY > r.bottom;
      };
      document.querySelectorAll('dialog[closedby="any"]').forEach((dlg) => {
        let downOut = false;
        dlg.addEventListener("pointerdown", (e) => {
          downOut = outside(e, dlg);
        });
        dlg.addEventListener("pointerup", (e) => {
          if (downOut && outside(e, dlg)) dlg.close();
        });
      });
    }
  }

  _setupThemeToggle() {
    const saved = localStorage.getItem("tello-theme");
    if (saved === "light" || saved === "dark") {
      document.documentElement.dataset.theme = saved;
    }
    document.getElementById("btn-theme-toggle").addEventListener("click", () => {
      const cur = document.documentElement.dataset.theme || "dark";
      const nxt = cur === "dark" ? "light" : "dark";
      document.documentElement.dataset.theme = nxt;
      localStorage.setItem("tello-theme", nxt);
    });
  }

  _setupTabs() {
    const hasFocusGroup = Object.hasOwn(HTMLElement.prototype, "focusGroup");

    document.querySelectorAll('[role="tablist"]').forEach((tablist) => {
      const tabs = Array.from(tablist.querySelectorAll('[role="tab"]'));
      const panels = tabs.map((t) => document.querySelector(`[role="tabpanel"][aria-labelledby="${t.id}"]`));

      const selectTab = (tab, moveFocus = false) => {
        tabs.forEach((t, idx) => {
          const active = t === tab;
          t.setAttribute("aria-selected", active ? "true" : "false");
          t.toggleAttribute("focusgroupstart", active);
          const panel = panels[idx];
          if (panel) {
            if (active) {
              panel.removeAttribute("hidden");
              panel.tabIndex = 0;
            } else {
              panel.setAttribute("hidden", "until-found");
              panel.removeAttribute("tabindex");
            }
          }
        });
        tab.scrollIntoView({ block: "nearest", inline: "nearest" });
        if (moveFocus) tab.focus();
      };

      tabs.forEach((tab, idx) => {
        tab.addEventListener("click", () => selectTab(tab));
        const panel = panels[idx];
        panel?.addEventListener("beforematch", () => selectTab(tab));
        if (!hasFocusGroup) {
          tab.addEventListener("keydown", (e) => {
            let nextIdx = -1;
            if (e.key === "ArrowRight") nextIdx = (idx + 1) % tabs.length;
            else if (e.key === "ArrowLeft") nextIdx = (idx - 1 + tabs.length) % tabs.length;
            else if (e.key === "Home") nextIdx = 0;
            else if (e.key === "End") nextIdx = tabs.length - 1;
            if (nextIdx >= 0) {
              e.preventDefault();
              selectTab(tabs[nextIdx], true);
            }
          });
        }
      });
    });
  }

  _setupSliders() {
    document.querySelectorAll('input[type="range"]').forEach((slider) => {
      const syncCssProps = () => {
        slider.style.setProperty("--attr-min", slider.min || "0");
        slider.style.setProperty("--attr-max", slider.max || "100");
        slider.style.setProperty("--control-value", slider.value);
      };
      syncCssProps();
      slider.addEventListener("input", syncCssProps);
    });

    const altSlider = document.getElementById("slider-alt-limit");
    altSlider.addEventListener("input", () => {
      document.getElementById("val-alt-limit").textContent = `${altSlider.value} m`;
    });
    altSlider.addEventListener("change", () => {
      fetch("/api/settings", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ altLimitMeters: Number(altSlider.value) }),
      });
    });

    const batSlider = document.getElementById("slider-low-bat");
    batSlider.addEventListener("input", () => {
      document.getElementById("val-low-bat").textContent = `${batSlider.value}%`;
    });
    batSlider.addEventListener("change", () => {
      fetch("/api/settings", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ lowBatThresholdPct: Number(batSlider.value) }),
      });
    });

    const dzSlider = document.getElementById("slider-deadzone");
    dzSlider.addEventListener("input", () => {
      document.getElementById("val-deadzone").textContent = `${Math.round(Number(dzSlider.value) * 100)}%`;
    });
    const expoSlider = document.getElementById("slider-expo");
    expoSlider.addEventListener("input", () => {
      document.getElementById("val-expo").textContent = `${Math.round(Number(expoSlider.value) * 100)}%`;
    });
  }

  _setupFlightUi() {
    document.getElementById("btn-connect").addEventListener("click", () => {
      if (this.connectionState === "DISCONNECTED") {
        this.connectDrone(document.getElementById("select-mode").value);
      } else {
        this.disconnectDrone();
      }
    });
    document.getElementById("btn-quick-real").addEventListener("click", () => this.connectDrone("real"));
    document.getElementById("btn-quick-sim").addEventListener("click", () => this.connectDrone("simulator"));
    document.getElementById("btn-refresh-net").addEventListener("click", () => this.refreshNetworkInterfaces());

    document.getElementById("btn-takeoff").addEventListener("click", () => this.sendAction("takeoff"));
    document.getElementById("btn-land").addEventListener("click", () => this.sendAction("land"));
    document.getElementById("btn-cancel-land").addEventListener("click", () => this.sendAction("cancel_land"));
    document.getElementById("btn-throw").addEventListener("click", () => this.sendAction("throw_and_go"));
    document.getElementById("btn-palm").addEventListener("click", () => this.sendAction("palm_land"));
    document.getElementById("btn-bounce").addEventListener("click", () => this.sendAction("bounce"));
    document.getElementById("btn-fast").addEventListener("click", () => this.sendAction("fast_mode"));
    document.getElementById("btn-emergency").addEventListener("click", () => this.sendAction("emergency"));

    document.querySelectorAll("[data-flip]").forEach((btn) => {
      btn.addEventListener("click", () => {
        fetch("/api/command", {
          method: "POST",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify({ action: "flip", direction: Number(btn.dataset.flip) }),
        });
      });
    });

    document.getElementById("btn-aspect").addEventListener("click", () => {
      this.videoAspect169 = !this.videoAspect169;
      fetch("/api/settings", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ videoZoom169: this.videoAspect169 }),
      });
    });

    document.getElementById("btn-ev").addEventListener("click", () => {
      this.exposureLevel = (this.exposureLevel + 1) % 3;
      fetch("/api/settings", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ exposureLevel: this.exposureLevel }),
      });
    });

    document.getElementById("select-bitrate").addEventListener("change", (e) => {
      fetch("/api/settings", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ bitrate: Number(e.target.value) }),
      });
    });

    document.getElementById("btn-keyframe").addEventListener("click", () => this.sendAction("video_keyframe"));
    document.getElementById("btn-fullscreen").addEventListener("click", () => {
      const vp = document.getElementById("fpv-viewport");
      if (!document.fullscreenElement) vp.requestFullscreen?.();
      else document.exitFullscreen?.();
    });
  }

  async refreshNetworkInterfaces() {
    const sel = document.getElementById("select-bind-ip");
    try {
      const res = await fetch("/api/network-interfaces");
      const data = await res.json();
      const opts = ['<option value="auto">Rede: Auto (Wi-Fi Tello 192.168.10.x)</option>'];
      for (const iface of data.interfaces || []) {
        const tag = iface.isTelloSubnet ? " ★ [TELLO]" : "";
        opts.push(`<option value="${iface.ip}">${iface.alias} (${iface.ip})${tag}</option>`);
      }
      sel.innerHTML = opts.join("");
    } catch (_) {}
  }

  async connectDrone(mode) {
    document.getElementById("select-mode").value = mode;
    const bindIp = document.getElementById("select-bind-ip").value;
    await fetch("/api/connect", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ mode, bindIp }),
    });
  }

  async disconnectDrone() {
    await fetch("/api/disconnect", { method: "POST" });
  }

  sendSticks(roll, pitch, throttle, yaw, fast = false) {
    if (!this.tlmWs || this.tlmWs.readyState !== WebSocket.OPEN) return;
    const now = performance.now();
    if (now - this.lastSticksSent < 30) return;
    this.lastSticksSent = now;
    this.tlmWs.send(JSON.stringify({ type: "sticks", roll, pitch, throttle, yaw, fast }));
  }

  async sendAction(action) {
    try {
      const res = await fetch("/api/command", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ action }),
      });
      if (action === "emergency") {
        this.showToast("EMERGÊNCIA: comando de corte imediato enviado aos motores!", "warn");
      } else if (action === "toggle_recording" && res.ok) {
        const d = await res.json();
        if (d.recording) this.mediaLogs.updateRecordingUi(d.recording);
      } else if (action === "photo" && res.ok) {
        const d = await res.json();
        if (d.photo) this.showToast(`Foto salva: ${d.photo.filename}`, "info", d.photo.url);
      }
    } catch (_) {}
  }

  async _drawJpegBuffer(buf) {
    this._latestVidBuffer = buf;
    if (this._drawingFrame) return;
    this._drawingFrame = true;
    const canvas = document.getElementById("fpv-canvas");
    const ctx2d = canvas.getContext("2d");
    try {
      while (this._latestVidBuffer) {
        const cur = this._latestVidBuffer;
        this._latestVidBuffer = null;
        const blob = new Blob([cur], { type: "image/jpeg" });
        if (typeof createImageBitmap === "function") {
          const bmp = await createImageBitmap(blob);
          if (canvas.width !== bmp.width || canvas.height !== bmp.height) {
            canvas.width = bmp.width;
            canvas.height = bmp.height;
          }
          ctx2d.drawImage(bmp, 0, 0);
          bmp.close();
        } else {
          const url = URL.createObjectURL(blob);
          await new Promise((resolve, reject) => {
            const img = new Image();
            img.onload = () => {
              if (canvas.width !== img.naturalWidth || canvas.height !== img.naturalHeight) {
                canvas.width = img.naturalWidth;
                canvas.height = img.naturalHeight;
              }
              ctx2d.drawImage(img, 0, 0);
              URL.revokeObjectURL(url);
              resolve();
            };
            img.onerror = (e) => {
              URL.revokeObjectURL(url);
              reject(e);
            };
            img.src = url;
          });
        }
        if (!this._firstCanvasFrameLogged) {
          this._firstCanvasFrameLogged = true;
          this.mediaLogs.queueClientLog("INFO", "UI", "Primeiro quadro exibido no canvas FPV", `${canvas.width}x${canvas.height}`);
        }
        this.hasVideoFrame = true;
        document.getElementById("empty-video-overlay").hidden = true;
      }
    } catch (_) {
    } finally {
      this._drawingFrame = false;
    }
  }

  _openWebSockets() {
    const proto = location.protocol === "https:" ? "wss:" : "ws:";

    const connectTlm = () => {
      this.tlmWs = new WebSocket(`${proto}//${location.host}/ws/telemetry`);
      this.tlmWs.onopen = () => this.mediaLogs.queueClientLog("INFO", "UI", "WS telemetria aberto no navegador");
      this.tlmWs.onmessage = (ev) => {
        const snap = JSON.parse(ev.data);
        this._renderSnapshot(snap);
      };
      this.tlmWs.onclose = () => setTimeout(connectTlm, 1200);
    };

    const connectVideo = () => {
      this.vidWs = new WebSocket(`${proto}//${location.host}/ws/video`);
      this.vidWs.binaryType = "arraybuffer";
      this.vidWs.onopen = () => this.mediaLogs.queueClientLog("INFO", "UI", "WS vídeo aberto no navegador");
      this.vidWs.onmessage = (ev) => {
        this.lastWsVideoMs = performance.now();
        this._drawJpegBuffer(ev.data);
      };
      this.vidWs.onclose = () => setTimeout(connectVideo, 1500);
    };

    connectTlm();
    connectVideo();
  }

  async _fetchHttpFallbackFrame() {
    if (this._httpFallbackBusy) return;
    this._httpFallbackBusy = true;
    try {
      const res = await fetch(`/api/video/latest.jpg?t=${Date.now()}`, { cache: "no-store" });
      if (res.status === 200) {
        if (!this._httpFallbackLogged) {
          this._httpFallbackLogged = true;
          this.mediaLogs.queueClientLog("WARN", "UI", "Fallback HTTP /api/video/latest.jpg ativado para exibição");
        }
        const buf = await res.arrayBuffer();
        await this._drawJpegBuffer(buf);
      }
    } catch (_) {
    } finally {
      this._httpFallbackBusy = false;
    }
  }

  _renderSnapshot(snap) {
    this.connectionState = snap.connectionState || "DISCONNECTED";
    const isOnline = this.connectionState === "CONNECTED";
    if (this.connectionState === "DISCONNECTED") {
      this.hasVideoFrame = false;
      this.lastWsVideoMs = 0;
      this._firstCanvasFrameLogged = false;
      this._httpFallbackLogged = false;
    }
    document.getElementById("btn-connect").textContent = this.connectionState === "DISCONNECTED" ? "Conectar" : "Desconectar";
    document.getElementById("val-conn").textContent = isOnline
      ? snap.mode === "simulator"
        ? "SIMULADOR ON"
        : "ONLINE"
      : this.connectionState === "CONNECTING"
        ? "CONECTANDO"
        : "OFFLINE";
    document.getElementById("dot-conn").className =
      isOnline ? "dot online" : this.connectionState === "CONNECTING" ? "dot connecting" : "dot";
    document.getElementById("last-command-label").textContent = snap.lastCommandLabel || "Pronto";

    const vdbg = snap.videoDebug || {};
    if (isOnline && (vdbg.framesDecoded || 0) > 0 && performance.now() - this.lastWsVideoMs > 1200) {
      this._fetchHttpFallbackFrame();
    }

    document.getElementById("empty-video-overlay").hidden =
      this.hasVideoFrame || (isOnline && snap.videoResolution !== "--");

    const diagEl = document.getElementById("video-diag-line");
    if (diagEl) {
      if (this.connectionState === "DISCONNECTED" || this.hasVideoFrame) {
        diagEl.textContent = "";
      } else {
        const rx = vdbg.datagramsRx || 0;
        const hint =
          isOnline && rx === 0
            ? " — Sem datagramas UDP na porta 6038 (pausar Cloudflare WARP/VPN ou verificar Firewall para Wi-Fi TELLO-XXXXXX)"
            : "";
        diagEl.textContent = `Aguardando vídeo H.264 UDP :6038 — Pacotes RX: ${rx} | SPS: ${vdbg.spsCount || 0} | PPS: ${vdbg.ppsCount || 0} | IDR: ${vdbg.idrCount || 0}${hint}`;
      }
    }

    const fd = snap.flightData || {};
    const bat = fd.batteryPercentage ?? 0;
    document.getElementById("val-bat").textContent = isOnline ? `${bat}%` : "--%";
    const remMin = Math.floor((fd.droneFlyTimeLeftSec || 0) / 60);
    const remSec = String((fd.droneFlyTimeLeftSec || 0) % 60).padStart(2, "0");
    document.getElementById("val-bat-time").textContent = isOnline ? `(${remMin}:${remSec})` : "";
    const fill = document.getElementById("bat-bar-fill");
    fill.style.width = `${isOnline ? Math.min(100, Math.max(0, bat)) : 0}%`;
    fill.style.backgroundColor = bat <= 20 ? "var(--danger)" : bat <= 40 ? "var(--warn)" : "var(--ok)";

    document.getElementById("val-wifi").textContent = isOnline ? `${snap.wifiSignal ?? 0}%` : "--%";
    document.getElementById("val-rtt").textContent = isOnline ? `${snap.lastRttMs ?? 0} ms` : "-- ms";

    // HUD FPV
    document.getElementById("hud-fly-mode").textContent = isOnline ? fd.flyModeLabel || "PRONTO" : "OFFLINE";
    document.getElementById("hud-video-stats").textContent = `${snap.videoFps || 0} FPS · ${snap.videoKbps || 0} kbps · ${snap.videoResolution || "--"}`;
    document.getElementById("hud-alt").textContent = `${Number(fd.heightM || 0).toFixed(1)} m`;
    document.getElementById("hud-spd").textContent = `${Number(fd.speedMs || 0).toFixed(1)} m/s`;
    const ft = fd.flyTimeSec || 0;
    document.getElementById("hud-fly-time").textContent = `${String(Math.floor(ft / 60)).padStart(2, "0")}:${String(ft % 60).padStart(2, "0")}`;

    const imu = snap.imu || {};
    document.getElementById("hud-tof").textContent = imu.tofRawDistance ? `${imu.tofRawDistance} mm` : "--";
    document.getElementById("hud-fw").textContent = snap.firmwareVersion || "--";

    document.getElementById("val-roll").textContent = `${Number(imu.rollDeg || 0).toFixed(1)}°`;
    document.getElementById("val-pitch").textContent = `${Number(imu.pitchDeg || 0).toFixed(1)}°`;
    document.getElementById("val-yaw").textContent = `${Number(imu.yawDeg || 0).toFixed(1)}°`;
    document.getElementById("val-acc").textContent = `${Number(imu.accX || 0).toFixed(2)}, ${Number(imu.accY || 0).toFixed(2)}, ${Number(imu.accZ || -1).toFixed(2)} g`;

    const hLine = document.getElementById("hud-horizon-line");
    if (hLine) {
      hLine.setAttribute("transform", `translate(110,${60 + (imu.pitchDeg || 0) * 1.1}) rotate(${-(imu.rollDeg || 0)})`);
    }

    const setBadge = (id, ok) => {
      const el = document.getElementById(id);
      if (el) el.className = `sensor-badge ${isOnline ? (ok ? "ok" : "warn") : ""}`;
    };
    setBadge("sens-imu", fd.imuOk);
    setBadge("sens-baro", fd.pressureOk);
    setBadge("sens-vis", fd.downVisualOk);
    setBadge("sens-grav", fd.gravityOk);
    document.getElementById("sens-wind").hidden = !fd.windWarning;

    // Alertas críticos
    const banner = document.getElementById("alert-banner");
    const alerts = [];
    if (isOnline && fd.batteryLower) alerts.push("BATERIA CRÍTICA! Pouse imediatamente.");
    else if (isOnline && fd.batteryLow) alerts.push(`Bateria baixa (${bat}%). Prepare-se para pousar.`);
    if (isOnline && fd.windWarning) alerts.push("Vento forte detectado — cuidado com deriva horizontal.");
    if (isOnline && fd.temperatureHigh) alerts.push("Temperatura elevada detectada no drone.");
    if (alerts.length) {
      banner.textContent = alerts.join(" · ");
      banner.hidden = false;
    } else {
      banner.hidden = true;
    }

    // Botões rápidos
    document.getElementById("btn-fast").classList.toggle("active", !!snap.fastMode);
    document.getElementById("btn-bounce").classList.toggle("active", !!snap.bounceActive);
    this.videoAspect169 = !!snap.videoZoom169;
    this.exposureLevel = snap.exposureLevel ?? 0;
    document.getElementById("btn-aspect").textContent = this.videoAspect169 ? "16:9 Zoom" : "4:3 Wide";
    document.getElementById("btn-ev").textContent = `EV ${this.exposureLevel}`;

    this.controller.onBackendSnapshot(snap);
    this.calibration.onTelemetry(snap);
    this.mediaLogs.updateRecordingUi(snap.recording);
    if (snap.logCollector) {
      this.mediaLogs.updateCollectorUi(snap.logCollector);
    }
    if (snap.newLogs?.length) {
      this.mediaLogs.appendLogs(snap.newLogs);
    }
  }

  showToast(text, kind = "info", mediaUrl = null) {
    const area = document.getElementById("toast-area");
    const div = document.createElement("div");
    div.className = "toast-msg";
    const span = document.createElement("span");
    span.textContent = text;
    div.appendChild(span);

    if (mediaUrl) {
      const a = document.createElement("a");
      a.href = mediaUrl;
      a.target = "_blank";
      a.rel = "noopener";
      a.className = "btn-secondary link-btn";
      a.textContent = "Abrir / Baixar";
      div.appendChild(a);
    }

    area.prepend(div);
    while (area.children.length > 3) area.lastElementChild.remove();
    setTimeout(() => div.remove(), 7500);
  }
}

window.addEventListener("DOMContentLoaded", () => {
  const app = new TelloStudioApp();
  app.boot();
});
