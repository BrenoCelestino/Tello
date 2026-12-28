"""Motor UDP concorrente do Ryze/DJI Tello para PC (Windows), com logs e auto-bind Wi-Fi."""
from __future__ import annotations

from collections import deque
from dataclasses import dataclass
from datetime import datetime
import json
from pathlib import Path
import socket
import subprocess
import threading
import time
from typing import Any, Callable

from .commands import (
    CMD_ALT_LIMIT_QUERY,
    CMD_ALT_LIMIT_SET,
    CMD_BOUNCE,
    CMD_CALIBRATE,
    CMD_CALIBRATION_START,
    CMD_CALIBRATION_STATUS,
    CMD_EXPOSURE,
    CMD_FILE_COMPLETE,
    CMD_FILE_DATA,
    CMD_FILE_SIZE,
    CMD_FLIGHT_DATA,
    CMD_FLIP,
    CMD_LAND,
    CMD_LOG_DATA,
    CMD_LOG_HEADER,
    CMD_LOW_BAT_QUERY,
    CMD_LOW_BAT_SET,
    CMD_PALM_LAND,
    CMD_STICK,
    CMD_TAKE_PICTURE,
    CMD_TAKEOFF,
    CMD_THROW_AND_GO,
    CMD_TIME,
    CMD_VERSION,
    CMD_VIDEO_ENCODER_RATE,
    CMD_VIDEO_MODE,
    CMD_VIDEO_START,
    CMD_WIFI_MSG,
    DEFAULT_VIDEO_PORT,
    DRONE_COMMAND_PORT,
    DRONE_DEFAULT_IP,
    FlipDirection,
    VideoBitrate,
    build_ack_log_header,
    build_bounce,
    build_calibrate_gravity,
    build_calibrate_imu,
    build_conn_req,
    build_date_time_packet,
    build_emergency,
    build_file_complete_ack,
    build_file_data_ack,
    build_flip,
    build_land,
    build_palm_land,
    build_query_alt_limit,
    build_query_calibration_status,
    build_query_low_bat_threshold,
    build_query_version,
    build_set_alt_limit,
    build_set_exposure,
    build_set_low_bat_threshold,
    build_set_video_bitrate,
    build_set_video_mode,
    build_start_calibration,
    build_start_video,
    build_stick_packet,
    build_take_picture,
    build_takeoff,
    build_text_command,
    build_throw_and_go,
    cmd_name,
)
from .packet import ConnAck, InvalidPacket, ParsedPacket, TextReply, parse_incoming, to_hex
from .telemetry import (
    CalibrationStatus,
    FlightData,
    ImuTelemetry,
    PhotoDownloadSession,
    parse_log_data,
)
from .log_collector import TelloLogCollector
from .video_pipeline import VideoPipeline, VideoReassembler


def list_network_interfaces() -> list[dict[str, Any]]:
    """Lista interfaces IPv4 locais instantaneamente e destaca Wi-Fi Tello (192.168.10.x) e VPN/WARP."""
    seen: dict[str, dict[str, Any]] = {}
    try:
        for info in socket.getaddrinfo(socket.gethostname(), None, socket.AF_INET):
            ip = info[4][0]
            if ip and not ip.startswith("127.") and not ip.startswith("169.254."):
                seen[ip] = {
                    "ip": ip,
                    "alias": "Adaptador Local",
                    "isTelloSubnet": ip.startswith("192.168.10."),
                    "isVpnOrWarp": ip.startswith("172.16."),
                }
    except Exception:
        pass

    try:
        proc = subprocess.run(
            [
                "powershell",
                "-NoProfile",
                "-Command",
                "Get-NetIPAddress -AddressFamily IPv4 | Where-Object { $_.IPAddress -ne '127.0.0.1' } | "
                "Select-Object InterfaceAlias,IPAddress | ConvertTo-Json -Compress",
            ],
            capture_output=True,
            text=True,
            timeout=1.5,
        )
        if proc.returncode == 0 and proc.stdout.strip():
            raw = json.loads(proc.stdout.strip())
            rows = raw if isinstance(raw, list) else [raw]
            for r in rows:
                ip = str(r.get("IPAddress", "")).strip()
                alias = str(r.get("InterfaceAlias", "Rede")).strip()
                if ip and not ip.startswith("169.254."):
                    seen[ip] = {
                        "ip": ip,
                        "alias": alias,
                        "isTelloSubnet": ip.startswith("192.168.10."),
                        "isVpnOrWarp": ip.startswith("172.16.") or ("warp" in alias.lower()),
                    }
    except Exception:
        pass

    items = list(seen.values())
    items.sort(key=lambda x: (not x["isTelloSubnet"], x.get("isVpnOrWarp", False), x["alias"], x["ip"]))
    return items


class TelloLogManager:
    """Buffer circular thread-safe de logs de pacotes + séries temporais CSV + ponte para coletor em disco."""

    def __init__(
        self,
        max_entries: int = 5000,
        max_csv: int = 36000,
        collector: TelloLogCollector | None = None,
    ) -> None:
        self._lock = threading.Lock()
        self._entries: deque[dict[str, Any]] = deque(maxlen=max_entries)
        self._csv_rows: deque[dict[str, Any]] = deque(maxlen=max_csv)
        self._seq_id = 0
        self.collector = collector
        self.log_verbose_sticks = False
        self.log_verbose_telemetry = False

    def log(
        self,
        level: str,
        category: str,
        title: str,
        detail: str = "",
        cmd_id: int | None = None,
        hex_payload: str = "",
    ) -> None:
        now = datetime.now()
        with self._lock:
            self._seq_id += 1
            entry = {
                "id": self._seq_id,
                "ts": int(now.timestamp() * 1000),
                "time": now.strftime("%H:%M:%S.%f")[:-3],
                "level": level,
                "category": category,
                "title": title,
                "detail": detail,
                "cmdId": f"0x{cmd_id:04X}" if cmd_id is not None else None,
                "hex": hex_payload,
            }
            self._entries.append(entry)
        if self.collector is not None:
            self.collector.record_app_event(entry)

    def record_csv(self, row: dict[str, Any]) -> None:
        with self._lock:
            self._csv_rows.append(row)
        if self.collector is not None:
            self.collector.record_telemetry_row(row)

    def list_logs(self, after_id: int = 0, limit: int = 300) -> list[dict[str, Any]]:
        with self._lock:
            if after_id > 0:
                res = [e for e in self._entries if e["id"] > after_id]
                return res[-limit:]
            return list(self._entries)[-limit:]

    def clear(self) -> None:
        with self._lock:
            self._entries.clear()
            self._csv_rows.clear()

    def export_log_text(self) -> str:
        with self._lock:
            lines = []
            for e in self._entries:
                cmd = f" [{e['cmdId']}]" if e["cmdId"] else ""
                hx = f" | HEX: {e['hex']}" if e["hex"] else ""
                det = f" — {e['detail']}" if e["detail"] else ""
                lines.append(f"{e['time']} [{e['level']}/{e['category']}]{cmd} {e['title']}{det}{hx}")
            return "\n".join(lines) + "\n"

    def export_csv_text(self) -> str:
        header = "timestamp_ms,battery_pct,wifi_pct,height_m,speed_ms,fly_mode,roll_deg,pitch_deg,yaw_deg,rtt_ms,video_fps,video_kbps\n"
        with self._lock:
            rows = [
                f"{r['timestampMs']},{r['batteryPct']},{r['wifiPct']},{r['heightM']},{r['speedMs']},"
                f"{r['flyMode']},{r['rollDeg']},{r['pitchDeg']},{r['yawDeg']},{r['rttMs']},{r['videoFps']},{r['videoKbps']}"
                for r in self._csv_rows
            ]
        return header + ("\n".join(rows) + "\n" if rows else "")


@dataclass
class _PendingCmd:
    cmd_id: int
    sent_mono: float


class DroneClient:
    """Motor de controle/telemetria/vídeo UDP do Tello em tempo real."""

    def __init__(
        self,
        photos_dir: Path,
        videos_dir: Path,
        log_manager: TelloLogManager | None = None,
    ) -> None:
        self.log_manager = log_manager or TelloLogManager()
        self.photos_dir = Path(photos_dir)
        self.photos_dir.mkdir(parents=True, exist_ok=True)
        self.video_pipeline = VideoPipeline(
            videos_dir=videos_dir,
            photos_dir=self.photos_dir,
            log_cb=lambda lvl, cat, title, det: self.log_manager.log(lvl, cat, title, det),
            pkt_event_cb=self._on_video_pipeline_event,
        )
        self.reassembler = VideoReassembler()

        self._lock = threading.RLock()
        self._running = False
        self._mode = "real"
        self._drone_host = DRONE_DEFAULT_IP
        self._drone_port = DRONE_COMMAND_PORT
        self._local_ctrl_ip = "127.0.0.1"
        self._local_ctrl_port = 0
        self._local_video_port = DEFAULT_VIDEO_PORT
        self._bind_ip_used: str | None = None

        self._connection_state = "DISCONNECTED"  # DISCONNECTED | CONNECTING | CONNECTED
        self._flight_data = FlightData()
        self._imu = ImuTelemetry()
        self._wifi_signal = 0
        self._firmware_version = "--"
        self._alt_limit_m = 10
        self._low_bat_pct = 15
        self._fast_mode = False
        self._video_bitrate = VideoBitrate.RATE_3M
        self._video_zoom_169 = False
        self._exposure_level = 0
        self._bounce_active = False
        self._calibration_status: CalibrationStatus | None = None
        self._calibration_polling = False
        self._gravity_cal_until: float = 0.0
        self._last_rtt_ms = 0
        self._last_command_label = "Pronto"
        self._last_photo_info: dict[str, Any] | None = None

        self._stick_roll = 0.0
        self._stick_pitch = 0.0
        self._stick_throttle = 0.0
        self._stick_yaw = 0.0
        self._controller_fast_hold = False

        self._seq_counter = 0x01E4
        self._pending: dict[tuple[int, int], _PendingCmd] = {}
        self._photo_sessions: dict[int, PhotoDownloadSession] = {}

        self._control_sock: socket.socket | None = None
        self._video_sock: socket.socket | None = None
        self._threads: list[threading.Thread] = []

        self._last_rx_mono = 0.0
        self._last_conn_req_mono = 0.0
        self._last_video_start_mono = 0.0
        self._last_video_kf_req_mono = 0.0
        self._last_cal_poll_mono = 0.0
        self._first_video_rx_logged = False
        self._last_video_loss_logged = 0
        self._ble_connected_provider: Callable[[], bool] | None = None

    def _on_video_pipeline_event(self, event_type: str, summary: str, payload: bytes) -> None:
        col = self.log_manager.collector
        if col is not None:
            col.record_video_event(
                event_type=event_type,
                summary=summary,
                data=payload,
                src_ip=self._drone_host,
                src_port=self._drone_port,
                local_port=self._local_video_port,
                is_raw_datagram=False,
            )

    def _next_seq(self) -> int:
        with self._lock:
            self._seq_counter = (self._seq_counter + 1) & 0xFFFF
            if self._seq_counter == 0:
                self._seq_counter = 1
            return self._seq_counter

    def set_sticks(
        self,
        roll: float,
        pitch: float,
        throttle: float,
        yaw: float,
        fast_hold: bool | None = None,
    ) -> None:
        self._stick_roll = max(-1.0, min(1.0, float(roll)))
        self._stick_pitch = max(-1.0, min(1.0, float(pitch)))
        self._stick_throttle = max(-1.0, min(1.0, float(throttle)))
        self._stick_yaw = max(-1.0, min(1.0, float(yaw)))
        if fast_hold is not None:
            self._controller_fast_hold = bool(fast_hold)

    def reset_sticks(self) -> None:
        self._stick_roll = 0.0
        self._stick_pitch = 0.0
        self._stick_throttle = 0.0
        self._stick_yaw = 0.0
        self._controller_fast_hold = False

    def connect(
        self,
        host: str = DRONE_DEFAULT_IP,
        command_port: int = DRONE_COMMAND_PORT,
        video_port: int = DEFAULT_VIDEO_PORT,
        bind_ip: str = "auto",
        mode: str = "real",
    ) -> dict[str, Any]:
        self.disconnect()
        with self._lock:
            ifaces = list_network_interfaces()
            resolved_bind: str = ""
            if bind_ip and bind_ip not in ("auto", "0.0.0.0"):
                resolved_bind = bind_ip
            elif mode == "real" and host == DRONE_DEFAULT_IP:
                for iface in ifaces:
                    if iface["isTelloSubnet"]:
                        resolved_bind = iface["ip"]
                        break

            self._mode = mode
            self._drone_host = host
            self._drone_port = int(command_port)
            self._local_video_port = int(video_port)
            self._bind_ip_used = resolved_bind or "0.0.0.0 (Padrão)"

            c_sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
            c_sock.settimeout(0.5)
            c_sock.setsockopt(socket.SOL_SOCKET, socket.SO_RCVBUF, 256 * 1024)
            c_sock.bind((resolved_bind, 0))
            ctrl_addr = c_sock.getsockname()
            self._local_ctrl_ip = resolved_bind or ("127.0.0.1" if host == "127.0.0.1" else "0.0.0.0")
            self._local_ctrl_port = int(ctrl_addr[1])

            video_bind_host = "" if bind_ip in ("auto", "", "0.0.0.0") else resolved_bind
            v_sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
            v_sock.settimeout(0.5)
            v_sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            v_sock.setsockopt(socket.SOL_SOCKET, socket.SO_RCVBUF, 512 * 1024)
            v_sock.bind((video_bind_host, self._local_video_port))
            actual_vport = v_sock.getsockname()[1]
            self._local_video_port = actual_vport
            if mode == "real":
                try:
                    v_sock.sendto(b"\x00", (self._drone_host, self._drone_port))
                except Exception:
                    pass

            self._control_sock = c_sock
            self._video_sock = v_sock
            self.reassembler.reset()
            self.video_pipeline.reset_decoder()
            self._pending.clear()
            self._photo_sessions.clear()
            self._calibration_status = None
            self._calibration_polling = False
            self._gravity_cal_until = 0.0
            self.reset_sticks()

            self._running = True
            self._connection_state = "CONNECTING"
            self._last_rx_mono = time.monotonic()
            self._last_conn_req_mono = 0.0
            self._last_video_start_mono = 0.0
            self._last_video_kf_req_mono = 0.0
            self._last_video_loss_logged = 0
            self._first_video_rx_logged = False
            self._last_command_label = f"Conectando ({host}:{command_port})..."

            if self.log_manager.collector is not None:
                self.log_manager.collector.update_connection_meta(
                    mode=mode,
                    host=host,
                    command_port=command_port,
                    video_port=actual_vport,
                    bind_ip=self._bind_ip_used,
                    interfaces=ifaces,
                )

            self.log_manager.log(
                "INFO",
                "SYS",
                "Iniciando sessão Tello",
                f"Modo={mode} Destino={host}:{command_port} Bind={self._bind_ip_used} Vídeo=:{actual_vport}",
            )

            self._threads = [
                threading.Thread(target=self._control_rx_loop, name="TelloCtrlRx", daemon=True),
                threading.Thread(target=self._video_rx_loop, name="TelloVidRx", daemon=True),
                threading.Thread(target=self._tick_50hz_loop, name="TelloTick50Hz", daemon=True),
            ]
            for t in self._threads:
                t.start()

            return self.snapshot_dict()

    def disconnect(self) -> dict[str, Any]:
        with self._lock:
            was_running = self._running
            self._running = False
            self._calibration_polling = False
            self._gravity_cal_until = 0.0
            self.reset_sticks()
            c_sock = self._control_sock
            v_sock = self._video_sock
            self._control_sock = None
            self._video_sock = None
            threads = list(self._threads)
            self._threads.clear()

        if self.video_pipeline.recording_status().get("active"):
            self.video_pipeline.stop_recording()

        for s in (c_sock, v_sock):
            if s is not None:
                try:
                    s.close()
                except Exception:
                    pass

        for t in threads:
            if t.is_alive() and t is not threading.current_thread():
                t.join(timeout=1.2)

        with self._lock:
            self._connection_state = "DISCONNECTED"
            self._last_command_label = "Desconectado"
            self._pending.clear()
            self._photo_sessions.clear()

        if was_running:
            self.log_manager.log("INFO", "SYS", "Sessão encerrada", "Sockets fechados e sticks zerados")
        return self.snapshot_dict()

    def _record_tx_packet(
        self,
        data: bytes,
        *,
        label: str = "",
        summary: str = "",
        stick_values: tuple[float, float, float, float, bool] | None = None,
    ) -> None:
        col = self.log_manager.collector
        if col is None:
            return
        if data.startswith(b"conn_req:") and len(data) >= 11:
            vport = data[9] | (data[10] << 8)
            col.record_comm_packet(
                direction="TX",
                channel="CTRL_8889",
                data=data,
                src_ip=self._local_ctrl_ip,
                src_port=self._local_ctrl_port,
                dst_ip=self._drone_host,
                dst_port=self._drone_port,
                kind="CONN_REQ",
                cmd_label=label or "CONN_REQ",
                summary=summary or f"videoPort={vport}",
            )
            return

        parsed = parse_incoming(data)
        if isinstance(parsed, ParsedPacket):
            cname = cmd_name(parsed.cmd_id)
            col.record_comm_packet(
                direction="TX",
                channel="CTRL_8889",
                data=data,
                src_ip=self._local_ctrl_ip,
                src_port=self._local_ctrl_port,
                dst_ip=self._drone_host,
                dst_port=self._drone_port,
                kind=cname,
                cmd_id=parsed.cmd_id,
                cmd_label=label or cname,
                pac_type=parsed.pac_type,
                seq_num=parsed.seq_num,
                summary=summary,
                is_stick_50hz=(parsed.cmd_id == CMD_STICK),
                stick_values=stick_values,
            )
            return

        kind = "TEXT" if isinstance(parsed, TextReply) else "RAW"
        col.record_comm_packet(
            direction="TX",
            channel="CTRL_8889",
            data=data,
            src_ip=self._local_ctrl_ip,
            src_port=self._local_ctrl_port,
            dst_ip=self._drone_host,
            dst_port=self._drone_port,
            kind=kind,
            cmd_label=label or kind,
            summary=summary or (parsed.text if isinstance(parsed, TextReply) else ""),
        )

    def _send_raw(
        self,
        data: bytes,
        *,
        label: str = "",
        summary: str = "",
        stick_values: tuple[float, float, float, float, bool] | None = None,
    ) -> None:
        sock = self._control_sock
        if sock is None or not self._running:
            return
        try:
            sock.sendto(data, (self._drone_host, self._drone_port))
            self._record_tx_packet(data, label=label, summary=summary, stick_values=stick_values)
        except Exception as exc:
            if self._running:
                self.log_manager.log("ERROR", "ERR", "Falha envio UDP", str(exc))

    def _send_binary(
        self,
        cmd_id: int,
        seq_num: int,
        label: str,
        packet: bytes,
        track_ack: bool = False,
        quiet_ui: bool = False,
    ) -> None:
        if track_ack:
            self._pending[(cmd_id, seq_num)] = _PendingCmd(cmd_id=cmd_id, sent_mono=time.monotonic())
        self._send_raw(packet, label=label, summary=f"seq=0x{seq_num:04X}")
        if not quiet_ui:
            self._last_command_label = label
        self.log_manager.log(
            "INFO",
            "TX",
            label,
            f"cmd=0x{cmd_id:04X} seq=0x{seq_num:04X} len={len(packet)}B",
            cmd_id=cmd_id,
            hex_payload=to_hex(packet),
        )

    # ---- Comandos de voo e câmera ----
    def toggle_fast_mode(self) -> bool:
        self._fast_mode = not self._fast_mode
        self.log_manager.log(
            "INFO",
            "CMD",
            "Modo de velocidade alterado",
            "FAST (Sport)" if self._fast_mode else "NORMAL (Precisão)",
        )
        return self._fast_mode

    def takeoff(self) -> None:
        seq = self._next_seq()
        self._send_binary(CMD_TAKEOFF, seq, "DECOLAR", build_takeoff(seq), track_ack=True)

    def land(self, cancel: bool = False) -> None:
        seq = self._next_seq()
        label = "CANCELAR POUSO" if cancel else "POUSAR"
        self._send_binary(CMD_LAND, seq, label, build_land(seq, cancel=cancel), track_ack=True)

    def takeoff_or_land(self) -> None:
        if self._flight_data.is_flying:
            self.land(cancel=False)
        else:
            self.takeoff()

    def throw_and_go(self) -> None:
        seq = self._next_seq()
        self._send_binary(CMD_THROW_AND_GO, seq, "THROW & GO", build_throw_and_go(seq), track_ack=True)

    def palm_land(self) -> None:
        seq = self._next_seq()
        self._send_binary(CMD_PALM_LAND, seq, "PALM LAND", build_palm_land(seq), track_ack=True)

    def toggle_bounce(self) -> bool:
        nxt = not self._bounce_active
        self._bounce_active = nxt
        seq = self._next_seq()
        self._send_binary(CMD_BOUNCE, seq, "BOUNCE ON" if nxt else "BOUNCE OFF", build_bounce(seq, nxt), track_ack=True)
        return nxt

    def flip(self, direction: int) -> None:
        fd = FlipDirection(int(direction))
        seq = self._next_seq()
        self._send_binary(CMD_FLIP, seq, f"FLIP {fd.name}", build_flip(seq, fd), track_ack=True)

    def take_picture(self) -> dict[str, Any] | None:
        snap = self.video_pipeline.capture_snapshot()
        seq = self._next_seq()
        self._send_binary(CMD_TAKE_PICTURE, seq, "FOTO", build_take_picture(seq), track_ack=True)
        if snap is not None:
            self._last_photo_info = snap
        return snap

    def emergency(self) -> None:
        self.reset_sticks()
        raw = build_emergency()
        self._send_raw(raw)
        self._last_command_label = "EMERGÊNCIA ENVIADA"
        self.log_manager.log(
            "WARN",
            "CMD",
            "EMERGENCY STOP",
            "Comando ASCII 'emergency' disparado — corte imediato de motores",
            hex_payload=to_hex(raw),
        )

    def request_video_keyframe(self) -> None:
        self._send_binary(CMD_VIDEO_START, 0, "Solicitar Keyframe Vídeo", build_start_video(0), quiet_ui=True)

    def set_video_bitrate(self, rate: int) -> None:
        br = VideoBitrate(int(rate))
        self._video_bitrate = br
        seq = self._next_seq()
        self._send_binary(CMD_VIDEO_ENCODER_RATE, seq, f"Bitrate {br.name}", build_set_video_bitrate(seq, br), track_ack=True)

    def set_video_mode(self, zoom_169: bool) -> None:
        self._video_zoom_169 = bool(zoom_169)
        seq = self._next_seq()
        label = "Vídeo 16:9 Zoom" if self._video_zoom_169 else "Vídeo 4:3 Wide"
        self._send_binary(CMD_VIDEO_MODE, seq, label, build_set_video_mode(seq, self._video_zoom_169), track_ack=True)

    def set_exposure(self, level: int) -> None:
        clamped = max(0, min(2, int(level)))
        self._exposure_level = clamped
        seq = self._next_seq()
        self._send_binary(CMD_EXPOSURE, seq, f"Exposição EV {clamped}", build_set_exposure(seq, clamped), track_ack=True)

    def set_alt_limit(self, meters: int) -> None:
        clamped = max(2, min(30, int(meters)))
        self._alt_limit_m = clamped
        seq = self._next_seq()
        self._send_binary(CMD_ALT_LIMIT_SET, seq, f"Limite Alt {clamped}m", build_set_alt_limit(seq, clamped), track_ack=True)
        qseq = self._next_seq()
        self._send_binary(CMD_ALT_LIMIT_QUERY, qseq, "Consultar Alt", build_query_alt_limit(qseq), track_ack=True, quiet_ui=True)

    def set_low_bat_threshold(self, percent: int) -> None:
        clamped = max(10, min(50, int(percent)))
        self._low_bat_pct = clamped
        seq = self._next_seq()
        self._send_binary(CMD_LOW_BAT_SET, seq, f"Bat Baixa {clamped}%", build_set_low_bat_threshold(seq, clamped), track_ack=True)
        qseq = self._next_seq()
        self._send_binary(CMD_LOW_BAT_QUERY, qseq, "Consultar Bat Baixa", build_query_low_bat_threshold(qseq), track_ack=True, quiet_ui=True)

    def start_imu_calibration(self) -> None:
        self._calibration_status = CalibrationStatus(step_mask=0, progress=0)
        self._calibration_polling = True
        seq1 = self._next_seq()
        self._send_binary(CMD_CALIBRATE, seq1, "Calibrar IMU (0x1054)", build_calibrate_imu(seq1), track_ack=True)
        seq2 = self._next_seq()
        self._send_binary(CMD_CALIBRATION_START, seq2, "Iniciar Rotina IMU (0x005A)", build_start_calibration(seq2), track_ack=False)

    def stop_imu_calibration(self) -> None:
        self._calibration_polling = False
        self.log_manager.log("INFO", "CMD", "Monitoramento IMU pausado", "")

    def start_gravity_calibration(self) -> None:
        self.reset_sticks()
        self._gravity_cal_until = time.monotonic() + 15.0
        seq = self._next_seq()
        self._send_binary(
            CMD_CALIBRATE,
            seq,
            "Calibrar Centro de Gravidade (CoG)",
            build_calibrate_gravity(seq),
            track_ack=True,
        )

    def send_sdk_text(self, text: str) -> None:
        clean = text.strip()
        if not clean:
            return
        raw = build_text_command(clean)
        self._send_raw(raw)
        self.log_manager.log("INFO", "TX", "Texto SDK", clean, hex_payload=to_hex(raw))

    # ---- Loops internos ----
    def _tick_50hz_loop(self) -> None:
        period = 0.020
        next_t = time.monotonic()
        while self._running:
            now = time.monotonic()
            state = self._connection_state

            if state == "CONNECTING":
                if now - self._last_conn_req_mono >= 0.85:
                    self._last_conn_req_mono = now
                    req = build_conn_req(self._local_video_port)
                    self._send_raw(req)
                    self.log_manager.log(
                        "INFO",
                        "TX",
                        "Handshake conn_req",
                        f"Solicitando vídeo na porta {self._local_video_port}",
                        hex_payload=to_hex(req),
                    )
            elif state == "CONNECTED":
                if now - self._last_rx_mono > 4.5:
                    self.log_manager.log(
                        "WARN",
                        "ERR",
                        "Timeout de telemetria",
                        "Sem pacotes do drone há >4.5s — reconectando",
                    )
                    self.reset_sticks()
                    self._connection_state = "CONNECTING"
                    self._last_command_label = "Reconectando..."
                    self._last_conn_req_mono = 0.0
                else:
                    eff_fast = self._fast_mode or self._controller_fast_hold
                    stick_pkt = build_stick_packet(
                        roll=self._stick_roll,
                        pitch=self._stick_pitch,
                        throttle=self._stick_throttle,
                        yaw=self._stick_yaw,
                        fast_mode=eff_fast,
                    )
                    self._send_raw(
                        stick_pkt,
                        label="STICK 50Hz",
                        summary=f"R={self._stick_roll:.2f} P={self._stick_pitch:.2f} T={self._stick_throttle:.2f} Y={self._stick_yaw:.2f} fast={eff_fast}",
                        stick_values=(self._stick_roll, self._stick_pitch, self._stick_throttle, self._stick_yaw, eff_fast),
                    )
                    if self.log_manager.log_verbose_sticks:
                        self.log_manager.log(
                            "DEBUG",
                            "TX",
                            "STICK 50Hz",
                            f"R={self._stick_roll:.2f} P={self._stick_pitch:.2f} T={self._stick_throttle:.2f} Y={self._stick_yaw:.2f} fast={eff_fast}",
                            cmd_id=CMD_STICK,
                            hex_payload=to_hex(stick_pkt),
                        )

                    video_interval = 0.5 if self.video_pipeline.frames_decoded == 0 else 1.5
                    if now - self._last_video_start_mono >= video_interval:
                        self._last_video_start_mono = now
                        self._send_raw(build_start_video(0), label="VIDEO_START (poll)", summary="req_iframe")

                    if self._calibration_polling and (now - self._last_cal_poll_mono >= 0.2):
                        self._last_cal_poll_mono = now
                        cseq = self._next_seq()
                        self._send_raw(build_query_calibration_status(cseq), label="CALIBRATION_STATUS poll", summary=f"seq=0x{cseq:04X}")

            next_t += period
            sleep_for = next_t - time.monotonic()
            if sleep_for > 0:
                time.sleep(sleep_for)
            else:
                next_t = time.monotonic()

    def _control_rx_loop(self) -> None:
        last_csv_mono = 0.0
        while self._running:
            sock = self._control_sock
            if sock is None:
                break
            try:
                data, addr = sock.recvfrom(4096)
            except TimeoutError:
                continue
            except OSError:
                break
            except Exception as exc:
                if self._running:
                    self.log_manager.log("ERROR", "ERR", "Erro socket controle", str(exc))
                continue

            self._last_rx_mono = time.monotonic()
            parsed = parse_incoming(data)
            col = self.log_manager.collector
            if isinstance(parsed, ConnAck):
                if col is not None:
                    col.record_comm_packet(
                        direction="RX",
                        channel="CTRL_8889",
                        data=data,
                        src_ip=addr[0],
                        src_port=addr[1],
                        dst_ip=self._local_ctrl_ip,
                        dst_port=self._local_ctrl_port,
                        kind="CONN_ACK",
                        cmd_label="CONN_ACK",
                        summary=f"videoPort={parsed.video_port}",
                    )
                self._handle_conn_ack(parsed)
            elif isinstance(parsed, ParsedPacket):
                last_csv_mono = self._handle_binary_packet(parsed, last_csv_mono, peer=addr)
            elif isinstance(parsed, TextReply):
                if col is not None:
                    col.record_comm_packet(
                        direction="RX",
                        channel="CTRL_8889",
                        data=data,
                        src_ip=addr[0],
                        src_port=addr[1],
                        dst_ip=self._local_ctrl_ip,
                        dst_port=self._local_ctrl_port,
                        kind="TEXT",
                        cmd_label="TEXT_REPLY",
                        summary=parsed.text,
                    )
                self.log_manager.log(
                    "INFO",
                    "RX",
                    "Resposta Texto",
                    parsed.text,
                    hex_payload=to_hex(parsed.raw),
                )
            elif isinstance(parsed, InvalidPacket):
                if col is not None:
                    col.record_comm_packet(
                        direction="RX",
                        channel="CTRL_8889",
                        data=data,
                        src_ip=addr[0],
                        src_port=addr[1],
                        dst_ip=self._local_ctrl_ip,
                        dst_port=self._local_ctrl_port,
                        kind="INVALID",
                        cmd_label="INVALID_PACKET",
                        summary=parsed.reason,
                    )
                self.log_manager.log(
                    "WARN",
                    "ERR",
                    "Pacote inválido",
                    parsed.reason,
                    hex_payload=to_hex(parsed.raw),
                )

    def _handle_conn_ack(self, ack: ConnAck) -> None:
        already = self._connection_state == "CONNECTED"
        self._connection_state = "CONNECTED"
        self._last_command_label = f"Conectado (Vídeo:{ack.video_port})"
        self.log_manager.log(
            "INFO",
            "RX",
            "Handshake conn_ack recebido",
            f"Drone online! Porta vídeo={ack.video_port}",
            hex_payload=to_hex(ack.raw),
        )
        if not already:
            s1 = self._next_seq()
            self._send_binary(CMD_TIME, s1, "Sync Data/Hora", build_date_time_packet(s1), quiet_ui=True)
            s2 = self._next_seq()
            self._send_binary(CMD_EXPOSURE, s2, "Exposição inicial", build_set_exposure(s2, self._exposure_level), quiet_ui=True)
            s3 = self._next_seq()
            self._send_binary(CMD_VIDEO_ENCODER_RATE, s3, "Bitrate inicial", build_set_video_bitrate(s3, self._video_bitrate), quiet_ui=True)
            self._send_binary(CMD_VIDEO_START, 0, "Iniciar Stream Vídeo", build_start_video(0), quiet_ui=True)
            self._last_video_start_mono = time.monotonic()
            s5 = self._next_seq()
            self._send_binary(CMD_VERSION, s5, "Consultar Firmware", build_query_version(s5), track_ack=True, quiet_ui=True)
            s6 = self._next_seq()
            self._send_binary(CMD_ALT_LIMIT_QUERY, s6, "Consultar Alt Limite", build_query_alt_limit(s6), track_ack=True, quiet_ui=True)
            s7 = self._next_seq()
            self._send_binary(CMD_LOW_BAT_QUERY, s7, "Consultar Bat Baixa", build_query_low_bat_threshold(s7), track_ack=True, quiet_ui=True)

    def _handle_binary_packet(
        self,
        pkt: ParsedPacket,
        last_csv_mono: float,
        peer: tuple[str, int] | None = None,
    ) -> float:
        pend = self._pending.pop((pkt.cmd_id, pkt.seq_num), None)
        rtt: int | None = None
        if pend is not None:
            rtt = max(0, int((time.monotonic() - pend.sent_mono) * 1000))
            self._last_rtt_ms = rtt
            self.log_manager.log(
                "INFO",
                "RX",
                f"ACK {cmd_name(pkt.cmd_id)}",
                f"seq=0x{pkt.seq_num:04X} | RTT={rtt}ms | len={len(pkt.payload)}B",
                cmd_id=pkt.cmd_id,
                hex_payload=to_hex(pkt.payload),
            )

        cid = pkt.cmd_id
        rx_summary = f"len={len(pkt.payload)}B"
        if cid == CMD_FLIGHT_DATA:
            fd = FlightData.decode(pkt.payload)
            if fd is not None:
                self._flight_data = fd
                rx_summary = f"Bat={fd.battery_percentage}% Alt={fd.height_meters:.1f}m Mode={fd.fly_mode_label()}"
                now = time.monotonic()
                if now - last_csv_mono >= 0.2:
                    last_csv_mono = now
                    ble_conn = self._ble_connected_provider() if self._ble_connected_provider else False
                    self.log_manager.record_csv(
                        {
                            "timestampMs": int(time.time() * 1000),
                            "connState": self._connection_state,
                            "mode": self._mode,
                            "batteryPct": fd.battery_percentage,
                            "wifiPct": self._wifi_signal,
                            "heightM": round(fd.height_meters, 2),
                            "speedMs": round(fd.speed_m_s, 2),
                            "flyMode": fd.fly_mode,
                            "rollDeg": round(self._imu.roll_deg, 2),
                            "pitchDeg": round(self._imu.pitch_deg, 2),
                            "yawDeg": round(self._imu.yaw_deg, 2),
                            "accX": round(self._imu.acc_x, 3),
                            "accY": round(self._imu.acc_y, 3),
                            "accZ": round(self._imu.acc_z, 3),
                            "tofMm": self._imu.tof_raw_distance,
                            "stickR": round(self._stick_roll, 3),
                            "stickP": round(self._stick_pitch, 3),
                            "stickT": round(self._stick_throttle, 3),
                            "stickY": round(self._stick_yaw, 3),
                            "rttMs": self._last_rtt_ms,
                            "videoFps": self.reassembler.fps,
                            "videoKbps": self.reassembler.kbps,
                            "videoLoss": self.reassembler.packet_loss,
                            "framesDecoded": self.video_pipeline.frames_decoded,
                            "decodeErrors": self.video_pipeline.decode_errors,
                            "bleConnected": ble_conn,
                        }
                    )
                if self.log_manager.log_verbose_telemetry:
                    self.log_manager.log(
                        "DEBUG",
                        "TLM",
                        "FLIGHT_DATA",
                        f"Alt={fd.height_meters:.1f}m Bat={fd.battery_percentage}% Mode={fd.fly_mode_label()}",
                        cmd_id=cid,
                        hex_payload=to_hex(pkt.payload),
                    )
        elif cid == CMD_WIFI_MSG:
            if pkt.payload:
                self._wifi_signal = pkt.payload[0] & 0xFF
                rx_summary = f"WiFi={self._wifi_signal}%"
        elif cid == CMD_VERSION:
            ver = pkt.payload.decode("ascii", errors="ignore").strip("\x00 ").strip()
            if ver:
                self._firmware_version = ver
                rx_summary = f"FW={ver}"
                if self.log_manager.collector is not None:
                    self.log_manager.collector.update_connection_meta(firmware_version=ver)
                self.log_manager.log("INFO", "TLM", "Versão Firmware", ver, cmd_id=cid)
        elif cid == CMD_ALT_LIMIT_QUERY:
            if len(pkt.payload) >= 2 and 1 <= pkt.payload[1] <= 100:
                self._alt_limit_m = pkt.payload[1]
                rx_summary = f"altLimit={self._alt_limit_m}m"
        elif cid == CMD_LOW_BAT_QUERY:
            if len(pkt.payload) >= 2 and 5 <= pkt.payload[1] <= 90:
                self._low_bat_pct = pkt.payload[1]
                rx_summary = f"lowBat={self._low_bat_pct}%"
        elif cid == CMD_LOG_HEADER:
            if len(pkt.payload) >= 2:
                log_id = pkt.payload[0] | (pkt.payload[1] << 8)
                rx_summary = f"logId={log_id}"
                self._send_raw(build_ack_log_header(self._next_seq(), log_id), label="ACK LOG_HEADER", summary=f"logId={log_id}")
        elif cid == CMD_LOG_DATA:
            self._imu = parse_log_data(pkt.payload, self._imu)
            rx_summary = f"R={self._imu.roll_deg:.1f} P={self._imu.pitch_deg:.1f} Y={self._imu.yaw_deg:.1f}"
        elif cid == CMD_CALIBRATION_STATUS:
            cs = CalibrationStatus.decode(pkt.payload)
            if cs is not None:
                self._calibration_status = cs
                rx_summary = f"progress={cs.progress}% steps={cs.steps_done}/6"
                self.log_manager.log(
                    "INFO",
                    "TLM",
                    "Calibração IMU",
                    f"Progresso={cs.progress}% Passos={cs.steps_done}/6 mask=0x{cs.step_mask:02X}",
                    cmd_id=cid,
                )
                if cs.is_done:
                    self._calibration_polling = False
        elif cid == CMD_FILE_SIZE:
            self._handle_file_size(pkt)
        elif cid == CMD_FILE_DATA:
            self._handle_file_data(pkt)
        elif pend is None:
            self.log_manager.log(
                "DEBUG",
                "RX",
                cmd_name(cid),
                f"pt=0x{pkt.pac_type:02X} seq=0x{pkt.seq_num:04X} len={len(pkt.payload)}",
                cmd_id=cid,
                hex_payload=to_hex(pkt.payload),
            )

        col = self.log_manager.collector
        if col is not None:
            s_ip, s_port = peer if peer else (self._drone_host, self._drone_port)
            col.record_comm_packet(
                direction="RX",
                channel="CTRL_8889",
                data=pkt.raw,
                src_ip=s_ip,
                src_port=s_port,
                dst_ip=self._local_ctrl_ip,
                dst_port=self._local_ctrl_port,
                kind=cmd_name(cid),
                cmd_id=cid,
                cmd_label=cmd_name(cid),
                pac_type=pkt.pac_type,
                seq_num=pkt.seq_num,
                rtt_ms=rtt,
                summary=rx_summary,
            )
        return last_csv_mono

    def _handle_file_size(self, pkt: ParsedPacket) -> None:
        if len(pkt.payload) < 7:
            return
        size = int.from_bytes(pkt.payload[1:5], "little")
        file_id = int.from_bytes(pkt.payload[5:7], "little")
        if size > 0:
            self._photo_sessions[file_id] = PhotoDownloadSession(file_id=file_id, total_size=size)
        self._send_raw(pkt.raw, label="ACK FILE_SIZE", summary=f"fileId={file_id}")
        self.log_manager.log("INFO", "RX", "Início download foto drone", f"fileId={file_id} size={size}B", cmd_id=pkt.cmd_id)

    def _handle_file_data(self, pkt: ParsedPacket) -> None:
        data = pkt.payload
        if len(data) < 12:
            return
        file_id = int.from_bytes(data[0:2], "little")
        chunk = int.from_bytes(data[2:6], "little")
        fragment = int.from_bytes(data[6:10], "little")
        frag_size = int.from_bytes(data[10:12], "little")
        session = self._photo_sessions.get(file_id)
        if session is None:
            return
        chunk_completed = session.on_fragment(chunk, fragment, frag_size, data, 12)
        if chunk_completed:
            self._send_raw(build_file_data_ack(self._next_seq(), False, file_id, chunk), label="ACK FILE_DATA")
        if session.is_done():
            self._send_raw(build_file_data_ack(self._next_seq(), True, file_id, chunk), label="ACK FILE_DATA DONE")
            self._send_raw(build_file_complete_ack(self._next_seq(), file_id, session.total_size), label="ACK FILE_COMPLETE")
            self._photo_sessions.pop(file_id, None)
            jpeg = session.data()
            stamp = datetime.now().strftime("%Y%m%d_%H%M%S_%f")[:-3]
            out_path = self.photos_dir / f"tello_drone_{stamp}.jpg"
            out_path.write_bytes(jpeg)
            self._last_photo_info = {
                "filename": out_path.name,
                "url": f"/media/photos/{out_path.name}",
                "sizeBytes": len(jpeg),
            }
            self.log_manager.log(
                "INFO",
                "RX",
                "Foto do drone salva",
                f"{out_path.name} ({len(jpeg)} bytes)",
                cmd_id=CMD_FILE_COMPLETE,
            )

    def _video_rx_loop(self) -> None:
        last_stats_sync = 0.0
        while self._running:
            sock = self._video_sock
            if sock is None:
                break
            try:
                data, addr = sock.recvfrom(4096)
            except TimeoutError:
                if self._connection_state == "CONNECTED":
                    self._send_raw(build_start_video(0), label="VIDEO_START (timeout)", summary="retry")
                continue
            except OSError:
                break
            except Exception as exc:
                if self._running:
                    self.log_manager.log("ERROR", "ERR", "Erro socket vídeo", str(exc))
                continue

            col = self.log_manager.collector
            if not self._first_video_rx_logged:
                self._first_video_rx_logged = True
                self.log_manager.log(
                    "INFO",
                    "VID",
                    "Primeiro datagrama UDP de vídeo recebido",
                    f"Origem={addr[0]}:{addr[1]} len={len(data)}B portaLocal=:{self._local_video_port}",
                )
                if col is not None:
                    col.record_video_event(
                        event_type="FIRST_UDP_VIDEO",
                        summary=f"1º datagrama H.264 len={len(data)}B",
                        data=data,
                        src_ip=addr[0],
                        src_port=addr[1],
                        local_port=self._local_video_port,
                        is_raw_datagram=False,
                    )

            if col is not None:
                col.record_video_event(
                    event_type="UDP_6038",
                    summary=f"fseq={data[0] if len(data) > 0 else -1} b1=0x{data[1]:02X}" if len(data) > 1 else f"len={len(data)}",
                    data=data,
                    src_ip=addr[0],
                    src_port=addr[1],
                    local_port=self._local_video_port,
                    is_raw_datagram=True,
                )

            aus, need_kf = self.reassembler.feed_datagram(data)
            req_kf = need_kf
            for au in aus:
                if self.video_pipeline.feed_h264_access_unit(au):
                    req_kf = True

            if self.reassembler.packet_loss > 0 and self.reassembler.packet_loss != self._last_video_loss_logged:
                self._last_video_loss_logged = self.reassembler.packet_loss
                self.log_manager.log(
                    "WARN",
                    "VID",
                    "Perda de fragmentos H.264 na porta 6038",
                    f"perdasJanela={self.reassembler.packet_loss} fps={self.reassembler.fps}",
                )

            now = time.monotonic()
            if col is not None and (aus or (now - last_stats_sync >= 0.3)):
                last_stats_sync = now
                col.update_video_counters(
                    datagrams_rx=self.reassembler.datagrams_rx,
                    bytes_rx_total=self.reassembler.bytes_rx_total,
                    sps_count=self.video_pipeline.sps_count,
                    pps_count=self.video_pipeline.pps_count,
                    idr_count=self.video_pipeline.idr_count,
                    frames_decoded=self.video_pipeline.frames_decoded,
                    decode_errors=self.video_pipeline.decode_errors,
                    packet_loss=self.reassembler.packet_loss,
                )

            if req_kf and self._connection_state == "CONNECTED":
                if now - self._last_video_kf_req_mono >= 0.3:
                    self._last_video_kf_req_mono = now
                    self._send_raw(build_start_video(0), label="VIDEO_START (keyframe)", summary="loss/orphan")

    def snapshot_dict(self) -> dict[str, Any]:
        w, h = self.video_pipeline.resolution
        grav_remaining = max(0.0, self._gravity_cal_until - time.monotonic())
        col = self.log_manager.collector
        return {
            "mode": self._mode,
            "host": self._drone_host,
            "commandPort": self._drone_port,
            "videoPort": self._local_video_port,
            "bindIp": self._bind_ip_used,
            "connectionState": self._connection_state,
            "flightData": self._flight_data.to_dict(),
            "imu": self._imu.to_dict(),
            "wifiSignal": self._wifi_signal,
            "firmwareVersion": self._firmware_version,
            "altLimitMeters": self._alt_limit_m,
            "lowBatThresholdPct": self._low_bat_pct,
            "fastMode": self._fast_mode or self._controller_fast_hold,
            "videoBitrate": int(self._video_bitrate),
            "videoZoom169": self._video_zoom_169,
            "exposureLevel": self._exposure_level,
            "bounceActive": self._bounce_active,
            "calibrationStatus": self._calibration_status.to_dict() if self._calibration_status else None,
            "gravityCalibrationRemainingSec": round(grav_remaining, 1),
            "lastRttMs": self._last_rtt_ms,
            "videoFps": self.reassembler.fps,
            "videoKbps": self.reassembler.kbps,
            "videoPacketLoss": self.reassembler.packet_loss,
            "videoResolution": f"{w}x{h}" if w and h else "--",
            "videoDebug": {
                "datagramsRx": self.reassembler.datagrams_rx,
                "spsCount": self.video_pipeline.sps_count,
                "ppsCount": self.video_pipeline.pps_count,
                "idrCount": self.video_pipeline.idr_count,
                "framesDecoded": self.video_pipeline.frames_decoded,
                "decodeErrors": self.video_pipeline.decode_errors,
            },
            "recording": self.video_pipeline.recording_status(),
            "lastCommandLabel": self._last_command_label,
            "lastPhoto": self._last_photo_info,
            "logCollector": col.status_summary() if col is not None else None,
            "sticks": {
                "roll": round(self._stick_roll, 3),
                "pitch": round(self._stick_pitch, 3),
                "throttle": round(self._stick_throttle, 3),
                "yaw": round(self._stick_yaw, 3),
                "fast": self._fast_mode or self._controller_fast_hold,
            },
        }
