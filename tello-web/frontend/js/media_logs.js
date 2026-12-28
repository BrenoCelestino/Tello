// media_logs.js — Gravação MP4, Fotos, Console de Logs, Telemetria Cliente & Coletor Persistente

function el(tag, className = "", text = "") {
  const node = document.createElement(tag);
  if (className) node.className = className;
  if (text !== "") node.textContent = text;
  return node;
}

function fmtSize(bytes) {
  const b = Number(bytes || 0);
  if (b >= 1048576) return `${(b / 1048576).toFixed(2)} MB`;
  if (b >= 1024) return `${(b / 1024).toFixed(1)} KB`;
  return `${b} B`;
}

export class MediaAndLogsManager {
  constructor({ showToast }) {
    this.showToast = showToast;
    this.logs = [];
    this.isRecording = false;
    this.collectorStatus = null;
    this.sessions = [];
    this.selectedSessionId = null;

    this._clientQueue = [];
    this._clientTimer = null;
    this._lastRefreshMs = 0;
  }

  initDom() {
    document.getElementById("btn-record").addEventListener("click", () => this.toggleRecording());
    document.getElementById("btn-photo").addEventListener("click", () => this.takePhoto());
    document.getElementById("btn-refresh-media").addEventListener("click", () => this.refreshMediaList());
    document.getElementById("btn-clear-logs").addEventListener("click", () => this.clearLogs());
    document.getElementById("log-filter-cat").addEventListener("change", () => this.renderLogs());
    document.getElementById("log-search").addEventListener("input", () => this.renderLogs());

    document.getElementById("btn-add-log-note")?.addEventListener("click", () => this.submitOperatorNote());
    document.getElementById("input-log-note")?.addEventListener("keydown", (e) => {
      if (e.isComposing || e.keyCode === 229) return;
      if (e.key === "Enter") {
        e.preventDefault();
        this.submitOperatorNote();
      }
    });

    document.getElementById("btn-col-new-session")?.addEventListener("click", () => this.startNewSession());
    document.getElementById("btn-col-toggle")?.addEventListener("click", () => this.toggleCollectorActive());
    document.getElementById("btn-refresh-sessions")?.addEventListener("click", () => this.refreshCollectorState());

    const bindColSwitch = (id, field) => {
      document.getElementById(id)?.addEventListener("change", (e) => {
        this.updateCollectorConfig({ [field]: e.target.checked });
      });
    };
    bindColSwitch("chk-col-enabled", "enabled");
    bindColSwitch("chk-col-packets", "capturePackets");
    bindColSwitch("chk-col-sticks50", "captureRawSticks50Hz");
    bindColSwitch("chk-col-vidraw", "captureRawVideoDatagrams");

    document.getElementById("chk-verbose-sticks").addEventListener("change", (e) => {
      fetch("/api/settings", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ verboseSticks: e.target.checked }),
      });
    });
    document.getElementById("chk-verbose-tlm").addEventListener("change", (e) => {
      fetch("/api/settings", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ verboseTelemetry: e.target.checked }),
      });
    });

    // Captura erros globais do aplicativo web no navegador para análise posterior
    window.addEventListener("error", (ev) => {
      this.queueClientLog("ERROR", "UI", "Erro JS no navegador", `${ev.message || "Erro"} (${ev.filename || ""}:${ev.lineno || 0})`);
    });
    window.addEventListener("unhandledrejection", (ev) => {
      const reason = ev.reason instanceof Error ? `${ev.reason.name}: ${ev.reason.message}` : String(ev.reason || "Rejection");
      this.queueClientLog("ERROR", "UI", "Promise rejeitada no navegador", reason);
    });

    // Atualiza galeria e sessões quando o modal é aberto
    const dlg = document.getElementById("dialog-media");
    const obs = new MutationObserver(() => {
      if (dlg.open) {
        this.refreshMediaList();
        this.refreshCollectorState();
        this.renderLogs();
      }
    });
    obs.observe(dlg, { attributes: true, attributeFilter: ["open"] });

    this.refreshCollectorState();
  }

  queueClientLog(level, category, title, detail = "") {
    if (!title) return;
    this._clientQueue.push({ level, category, title, detail });
    if (this._clientQueue.length > 100) {
      this._clientQueue = this._clientQueue.slice(-100);
    }
    if (level === "ERROR") {
      this._flushClientLogs();
      return;
    }
    if (!this._clientTimer) {
      this._clientTimer = setTimeout(() => this._flushClientLogs(), 600);
    }
  }

  async _flushClientLogs() {
    if (this._clientTimer) {
      clearTimeout(this._clientTimer);
      this._clientTimer = null;
    }
    if (!this._clientQueue.length) return;
    const batch = this._clientQueue.splice(0, 50);
    try {
      const opts = {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ entries: batch }),
      };
      if (typeof AbortSignal !== "undefined" && typeof AbortSignal.timeout === "function") {
        opts.signal = AbortSignal.timeout(4000);
      }
      await fetch("/api/logs/client", opts);
    } catch (err) {
      if (err instanceof DOMException && (err.name === "TimeoutError" || err.name === "AbortError")) {
        return;
      }
    }
  }

  async submitOperatorNote() {
    const input = document.getElementById("input-log-note");
    if (!input) return;
    const note = input.value.trim();
    if (!note) return;
    const res = await fetch("/api/logs/collector/note", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ note }),
    });
    if (res.ok) {
      input.value = "";
      this.showToast("Nota registrada no coletor de logs.");
    }
  }

  async updateCollectorConfig(patch) {
    const res = await fetch("/api/logs/collector/config", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify(patch),
    });
    if (res.ok) {
      const data = await res.json();
      if (data.collector) this.updateCollectorUi(data.collector);
      this.refreshCollectorState();
    }
  }

  async startNewSession() {
    const res = await fetch("/api/logs/collector/session/new", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ label: "" }),
    });
    if (res.ok) {
      const data = await res.json();
      if (data.collector) this.updateCollectorUi(data.collector);
      this.renderSessionsTable(data.sessions || []);
      this.showToast(`Nova sessão iniciada: ${data.collector?.sessionId || ""}`);
    }
  }

  async toggleCollectorActive() {
    const isActive = !!this.collectorStatus?.active;
    const endpoint = isActive ? "/api/logs/collector/session/stop" : "/api/logs/collector/session/new";
    const opts = isActive
      ? { method: "POST" }
      : { method: "POST", headers: { "Content-Type": "application/json" }, body: JSON.stringify({ label: "Sessão Retomada" }) };
    const res = await fetch(endpoint, opts);
    if (res.ok) {
      const data = await res.json();
      if (data.collector) this.updateCollectorUi(data.collector);
      this.renderSessionsTable(data.sessions || []);
      this.showToast(isActive ? "Coleta pausada e sessão fechada em disco." : "Coleta retomada em nova sessão.");
    }
  }

  async refreshCollectorState() {
    try {
      const res = await fetch("/api/logs/collector");
      if (!res.ok) return;
      const data = await res.json();
      if (data.collector) this.updateCollectorUi(data.collector);
      this.sessions = data.sessions || [];
      this.renderSessionsTable(this.sessions);
    } catch (_) {}
  }

  updateCollectorUi(col) {
    if (!col) return;
    this.collectorStatus = col;

    const topDot = document.getElementById("top-log-dot");
    if (topDot) topDot.classList.toggle("recording", !!col.active);

    const badge = document.getElementById("collector-badge");
    if (badge) {
      badge.textContent = col.active ? "COLETOR EM DISCO ATIVO" : "COLETOR PAUSADO";
    }

    const info = document.getElementById("collector-active-info");
    if (info) {
      info.textContent = col.active
        ? `Sessão atual: ${col.sessionId} (${col.durationSec || 0}s)`
        : "Nenhuma sessão ativa gravando em disco";
    }

    const counts = col.counts || {};
    const metrics = document.getElementById("collector-metrics-line");
    if (metrics) {
      metrics.textContent =
        `Eventos: ${counts.appEvents || 0} (Err: ${counts.errors || 0} · Warn: ${counts.warnings || 0}) · ` +
        `TX/RX: ${counts.txPackets || 0}/${counts.rxPackets || 0} · ` +
        `Vídeo RX: ${counts.videoDatagramsRx || 0} (Dec: ${counts.videoFramesDecoded || 0}) · Pasta: tello-web/media/logs/`;
    }

    const btnToggle = document.getElementById("btn-col-toggle");
    if (btnToggle) {
      btnToggle.textContent = col.active ? "Pausar Coleta" : "Retomar Coleta";
    }

    const btnDlActive = document.getElementById("btn-col-download-active");
    if (btnDlActive) {
      if (col.sessionId) {
        btnDlActive.hidden = false;
        btnDlActive.href = `/api/logs/sessions/${encodeURIComponent(col.sessionId)}/bundle.zip`;
        btnDlActive.download = `${col.sessionId}.zip`;
      } else {
        btnDlActive.hidden = true;
      }
    }

    const cfg = col.config || {};
    const syncCheck = (id, val) => {
      const box = document.getElementById(id);
      if (box && document.activeElement !== box) box.checked = !!val;
    };
    syncCheck("chk-col-enabled", cfg.enabled);
    syncCheck("chk-col-packets", cfg.capturePackets);
    syncCheck("chk-col-sticks50", cfg.captureRawSticks50Hz);
    syncCheck("chk-col-vidraw", cfg.captureRawVideoDatagrams);

    const dlgOpen = document.getElementById("dialog-media")?.open;
    const now = Date.now();
    if (dlgOpen && now - this._lastRefreshMs > 3000) {
      this._lastRefreshMs = now;
      this.refreshCollectorState();
    }
  }

  renderSessionsTable(sessions) {
    const tbody = document.getElementById("sessions-tbody");
    if (!tbody) return;

    if (!sessions || !sessions.length) {
      const tr = el("tr");
      const th = el("th", "", "Nenhuma sessão salva");
      th.scope = "row";
      const td = el("td", "muted-text", "Os logs da sessão aparecerão aqui.");
      td.colSpan = 4;
      tr.append(th, td);
      tbody.replaceChildren(tr);
      return;
    }

    const rows = sessions.map((s) => {
      const env = s.environment || {};
      const c = s.counts || {};
      const tr = el("tr");

      const th = el("th");
      th.scope = "row";
      th.append(el("div", "", s.sessionId));
      th.append(el("small", "muted-text", `${s.isActive ? "● ATIVA · " : ""}${s.label || ""}`));

      const tdMode = el("td");
      tdMode.textContent = `${env.lastMode || "--"} · ${s.durationSec || 0}s · Ev:${c.appEvents || 0} Err:${c.errors || 0}`;

      const tdComm = el("td");
      tdComm.textContent = `TX:${c.txPackets || 0} RX:${c.rxPackets || 0} | Vid:${c.videoDatagramsRx || 0} (Dec:${c.videoFramesDecoded || 0})`;

      const tdSize = el("td", "", fmtSize(s.sizeBytes));

      const tdAct = el("td");
      const wrap = el("div", "row-actions");

      const btnAnalyze = el("button", "btn-secondary", "Analisar");
      btnAnalyze.type = "button";
      btnAnalyze.addEventListener("click", () => this.analyzeSession(s.sessionId));

      const linkZip = el("a", "btn-outline link-btn", ".zip");
      linkZip.href = `/api/logs/sessions/${encodeURIComponent(s.sessionId)}/bundle.zip`;
      linkZip.download = `${s.sessionId}.zip`;

      const btnDel = el("button", "btn-outline", "Excluir");
      btnDel.type = "button";
      btnDel.addEventListener("click", () => this.deleteSession(s.sessionId));

      wrap.append(btnAnalyze, linkZip, btnDel);
      tdAct.append(wrap);
      tr.append(th, tdMode, tdComm, tdSize, tdAct);
      return tr;
    });

    tbody.replaceChildren(...rows);
  }

  async analyzeSession(sessionId) {
    const res = await fetch(`/api/logs/sessions/${encodeURIComponent(sessionId)}/analysis`);
    if (!res.ok) {
      this.showToast("Não foi possível carregar análise desta sessão.", "warn");
      return;
    }
    const data = await res.json();
    this.selectedSessionId = sessionId;
    this.renderSessionAnalysis(data);
  }

  renderSessionAnalysis(data) {
    const panel = document.getElementById("session-analysis-panel");
    if (!panel || !data?.manifest) return;
    panel.hidden = false;

    const m = data.manifest;
    const env = m.environment || {};
    const vf = data.videoFunnel || {};

    document.getElementById("analysis-title").textContent = `Análise Posterior: ${m.sessionId}`;
    document.getElementById("analysis-subtitle").textContent =
      `Modo: ${env.lastMode || "--"} | Destino: ${env.lastHost || "--"}:${env.commandPort || 8889} | ` +
      `FW: ${env.firmwareVersion || "--"} | Duração: ${m.durationSec || 0}s | ` +
      `Funil Vídeo: RX=${vf.datagramsRx || 0} -> SPS=${vf.spsCount || 0} / PPS=${vf.ppsCount || 0} / IDR=${vf.idrCount || 0} -> Decodificados=${vf.framesDecoded || 0}`;

    // Links de download
    const dlHost = document.getElementById("analysis-download-links");
    const dlNodes = [];
    const zipLink = el("a", "btn-primary link-btn", "Baixar Tudo (.zip)");
    zipLink.href = `/api/logs/sessions/${encodeURIComponent(m.sessionId)}/bundle.zip`;
    zipLink.download = `${m.sessionId}.zip`;
    dlNodes.push(zipLink);
    for (const fname of data.files || []) {
      const a = el("a", "btn-outline link-btn", fname);
      a.href = `/api/logs/sessions/${encodeURIComponent(m.sessionId)}/file/${encodeURIComponent(fname)}`;
      a.download = fname;
      dlNodes.push(a);
    }
    dlHost.replaceChildren(...dlNodes);

    // Diagnósticos automáticos
    const diagHost = document.getElementById("analysis-diags-list");
    const diagNodes = (data.diagnostics || []).map((d) => {
      const box = el("div", `diag-item ${d.severity || "INFO"}`);
      const title = el("strong", "", `[${d.severity}] ${d.title}`);
      const detail = el("div", "muted-text", d.detail);
      box.append(title, detail);
      return box;
    });
    diagHost.replaceChildren(...diagNodes);

    // Tabela de comandos binários
    const cmdTbody = document.getElementById("analysis-cmd-tbody");
    const cmdRows = (data.commandStats || []).map((row) => {
      const tr = el("tr");
      const th = el("th", "", String(row.cmdId || ""));
      th.scope = "row";
      tr.append(
        th,
        el("td", "", String(row.cmdName || "")),
        el("td", "", String(row.tx ?? 0)),
        el("td", "", String(row.rx ?? 0)),
        el("td", "", String(row.ack ?? 0)),
        el("td", "", `${row.rttAvgMs ?? 0} / ${row.rttMaxMs ?? 0} ms`)
      );
      return tr;
    });
    if (!cmdRows.length) {
      const tr = el("tr");
      const th = el("th", "", "--");
      th.scope = "row";
      const td = el("td", "muted-text", "Nenhum comando binário registrado nesta sessão.");
      td.colSpan = 5;
      tr.append(th, td);
      cmdRows.push(tr);
    }
    cmdTbody.replaceChildren(...cmdRows);

    // Erros, avisos e marcos
    const errHost = document.getElementById("analysis-errors-list");
    const items = (data.recentErrors && data.recentErrors.length) ? data.recentErrors : (data.timelineHighlights || []);
    const errNodes = items.map((e) => this._buildLogLineNode(e));
    if (!errNodes.length) {
      errNodes.push(el("div", "log-line", "Nenhum erro, aviso ou marco registrado nesta sessão."));
    }
    errHost.replaceChildren(...errNodes);
  }

  async deleteSession(sessionId) {
    const res = await fetch(`/api/logs/sessions/${encodeURIComponent(sessionId)}`, { method: "DELETE" });
    if (res.ok) {
      if (this.selectedSessionId === sessionId) {
        const panel = document.getElementById("session-analysis-panel");
        if (panel) panel.hidden = true;
        this.selectedSessionId = null;
      }
      this.showToast(`Sessão removida: ${sessionId}`);
      this.refreshCollectorState();
    }
  }

  async toggleRecording() {
    const endpoint = this.isRecording ? "/api/recording/stop" : "/api/recording/start";
    const res = await fetch(endpoint, { method: "POST" });
    if (!res.ok) return;
    const data = await res.json();
    if (!this.isRecording && data.active) {
      this.isRecording = true;
      this.showToast(`Gravação iniciada: ${data.filename}`);
    } else if (!data.active) {
      this.isRecording = false;
      this.showToast(
        `Vídeo salvo: ${data.filename} (${Math.round((data.sizeBytes || 0) / 1024)} KB)`,
        "info",
        data.url
      );
      this.refreshMediaList();
    }
    this.updateRecordingUi(data);
  }

  async takePhoto() {
    const res = await fetch("/api/media/snapshot", { method: "POST" });
    if (!res.ok) return;
    const data = await res.json();
    if (data.photo) {
      this.showToast(`Foto salva: ${data.photo.filename}`, "info", data.photo.url);
      this.refreshMediaList();
    } else {
      this.showToast("Comando de foto enviado ao drone (aguarde quadro de vídeo para snapshot local).");
    }
  }

  updateRecordingUi(rec) {
    if (!rec) return;
    this.isRecording = !!rec.active;
    const btn = document.getElementById("btn-record");
    const lbl = document.getElementById("btn-record-label");
    const badge = document.getElementById("hud-rec-badge");
    const timer = document.getElementById("hud-rec-timer");
    const info = document.getElementById("rec-file-info");

    btn.classList.toggle("recording", this.isRecording);
    lbl.textContent = this.isRecording ? "Parar Gravação (MP4)" : "Gravar Câmera (MP4)";
    badge.hidden = !this.isRecording;

    if (this.isRecording) {
      const sec = Math.floor(rec.durationSec || 0);
      const mm = String(Math.floor(sec / 60)).padStart(2, "0");
      const ss = String(sec % 60).padStart(2, "0");
      timer.textContent = `${mm}:${ss}`;
      info.textContent = `${rec.filename || ""} · ${Math.round((rec.sizeBytes || 0) / 1024)} KB`;
    } else {
      info.textContent = "";
    }
  }

  async refreshMediaList() {
    const res = await fetch("/api/media/list");
    if (!res.ok) return;
    const data = await res.json();
    const vHost = document.getElementById("videos-list");
    const pHost = document.getElementById("photos-list");

    const buildItem = (item, kind) => {
      const row = el("div", "media-item");
      const left = el("div");
      left.append(el("strong", "", item.filename), el("div", "muted-text", fmtSize(item.sizeBytes)));

      const acts = el("div", "row-actions");
      const btnPlay = el("button", "btn-secondary", kind === "videos" ? "Assistir" : "Ver");
      btnPlay.type = "button";
      btnPlay.addEventListener("click", () => this._preview(kind === "videos" ? "video" : "photo", item.url));

      const dl = el("a", "btn-outline link-btn", "Baixar");
      dl.href = item.url;
      dl.download = item.filename;

      const btnDel = el("button", "btn-outline", "Excluir");
      btnDel.type = "button";
      btnDel.addEventListener("click", async () => {
        await fetch(`/api/media/${kind}/${encodeURIComponent(item.filename)}`, { method: "DELETE" });
        this.refreshMediaList();
      });

      acts.append(btnPlay, dl, btnDel);
      row.append(left, acts);
      return row;
    };

    const videoNodes = (data.videos || []).map((v) => buildItem(v, "videos"));
    if (!videoNodes.length) videoNodes.push(el("div", "muted-text", "Nenhum vídeo gravado ainda."));
    vHost.replaceChildren(...videoNodes);

    const photoNodes = (data.photos || []).map((p) => buildItem(p, "photos"));
    if (!photoNodes.length) photoNodes.push(el("div", "muted-text", "Nenhuma foto capturada ainda."));
    pHost.replaceChildren(...photoNodes);
  }

  _preview(kind, url) {
    const box = document.getElementById("media-preview-box");
    box.hidden = false;
    if (kind === "video") {
      const v = document.createElement("video");
      v.src = url;
      v.controls = true;
      v.autoplay = true;
      box.replaceChildren(v);
    } else {
      const img = document.createElement("img");
      img.src = url;
      img.alt = "Foto capturada do Tello";
      box.replaceChildren(img);
    }
  }

  _buildLogLineNode(e) {
    const line = el("div", `log-line ${e.level || "INFO"}`);
    line.append(el("span", "", `${e.time || ""} [${e.category || "SYS"}] `));
    if (e.cmdId) {
      line.append(el("b", "", `${e.cmdId} `));
    }
    line.append(el("strong", "", e.title || ""));
    if (e.detail) {
      line.append(document.createTextNode(` — ${e.detail}`));
    }
    if (e.hex) {
      line.append(document.createTextNode(" "));
      line.append(el("span", "log-hex", e.hex));
    }
    return line;
  }

  appendLogs(newLogs) {
    if (!newLogs || !newLogs.length) return;
    this.logs.push(...newLogs);
    if (this.logs.length > 2000) {
      this.logs = this.logs.slice(-2000);
    }
    if (document.getElementById("dialog-media")?.open) {
      this.renderLogs();
    }
  }

  renderLogs() {
    const cat = document.getElementById("log-filter-cat").value;
    const q = document.getElementById("log-search").value.trim().toLowerCase();
    const consoleEl = document.getElementById("log-console");

    const filtered = this.logs
      .filter((e) => cat === "ALL" || e.category === cat)
      .filter((e) => {
        if (!q) return true;
        return `${e.title} ${e.detail} ${e.cmdId || ""} ${e.hex || ""}`.toLowerCase().includes(q);
      })
      .slice(-250);

    consoleEl.replaceChildren(...filtered.map((e) => this._buildLogLineNode(e)));
    consoleEl.scrollTop = consoleEl.scrollHeight;
  }

  async clearLogs() {
    await fetch("/api/logs/clear", { method: "POST" });
    this.logs = [];
    this.renderLogs();
  }
}
