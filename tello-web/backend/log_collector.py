"""Coletor persistente de logs de comunicação (UDP/PCAP/BLE/Vídeo) e aplicativo para análise posterior."""
from __future__ import annotations

from datetime import datetime
import json
import logging
from pathlib import Path
import platform
import queue
import re
import shutil
import socket
import struct
import threading
import time
from typing import Any
import zipfile

import av

from .packet import to_hex

_VALID_SESSION_RE = re.compile(r"^[A-Za-z0-9._-]+$")


def _safe_inet_aton(ip: str, fallback: str) -> bytes:
    clean = (ip or "").strip().split(" ")[0]
    try:
        packed = socket.inet_aton(clean)
        if packed == b"\x00\x00\x00\x00":
            return socket.inet_aton(fallback)
        return packed
    except OSError:
        return socket.inet_aton(fallback)


def _ipv4_header_checksum(hdr: bytes) -> int:
    total = 0
    for i in range(0, len(hdr), 2):
        total += (hdr[i] << 8) + hdr[i + 1]
    while total >> 16:
        total = (total & 0xFFFF) + (total >> 16)
    return (~total) & 0xFFFF


class PcapWriter:
    """Escritor PCAP padrão Wireshark (LINKTYPE_RAW = 101 IPv4/UDP) em Python puro."""

    MAGIC = 0xA1B2C3D4
    LINKTYPE_RAW = 101

    def __init__(self, path: Path) -> None:
        self.path = Path(path)
        self._fp = open(self.path, "wb")
        self._ip_id = 1
        # Global header: magic, major=2, minor=4, zone=0, sigfigs=0, snaplen=65535, network=101
        self._fp.write(struct.pack("<IHHiIII", self.MAGIC, 2, 4, 0, 0, 65535, self.LINKTYPE_RAW))

    def write_udp_packet(
        self,
        ts_sec: float,
        src_ip: str,
        src_port: int,
        dst_ip: str,
        dst_port: int,
        payload: bytes,
    ) -> None:
        if self._fp.closed:
            return
        max_payload = 65535 - 28
        if len(payload) > max_payload:
            payload = payload[:max_payload]

        udp_len = 8 + len(payload)
        ip_total_len = 20 + udp_len
        self._ip_id = (self._ip_id + 1) & 0xFFFF

        src_bytes = _safe_inet_aton(src_ip, "127.0.0.1")
        dst_bytes = _safe_inet_aton(dst_ip, "192.168.10.1")

        raw_ip_hdr = bytearray(
            struct.pack(
                "!BBHHHBBH4s4s",
                0x45,
                0x00,
                ip_total_len,
                self._ip_id,
                0x4000,
                64,
                17,
                0,
                src_bytes,
                dst_bytes,
            )
        )
        csum = _ipv4_header_checksum(bytes(raw_ip_hdr))
        raw_ip_hdr[10] = (csum >> 8) & 0xFF
        raw_ip_hdr[11] = csum & 0xFF

        udp_hdr = struct.pack("!HHHH", src_port & 0xFFFF, dst_port & 0xFFFF, udp_len, 0)
        frame = bytes(raw_ip_hdr) + udp_hdr + payload

        sec = int(ts_sec)
        usec = max(0, min(999999, int((ts_sec - sec) * 1_000_000)))
        rec_hdr = struct.pack("<IIII", sec, usec, len(frame), len(frame))
        self._fp.write(rec_hdr)
        self._fp.write(frame)

    def flush(self) -> None:
        if not self._fp.closed:
            self._fp.flush()

    def close(self) -> None:
        if not self._fp.closed:
            self._fp.flush()
            self._fp.close()


class TelloPythonLogHandler(logging.Handler):
    """Encaminha logs do módulo `logging` Python (uvicorn, bleak, exceções) ao coletor."""

    def __init__(self, collector: "TelloLogCollector") -> None:
        super().__init__(level=logging.INFO)
        self._collector = collector
        self._local = threading.local()

    def emit(self, record: logging.LogRecord) -> None:
        if getattr(self._local, "inside", False):
            return
        if record.levelno < logging.WARNING and not record.name.startswith(("bleak", "uvicorn.error", "tello")):
            return
        self._local.inside = True
        try:
            lvl = "ERROR" if record.levelno >= logging.ERROR else ("WARN" if record.levelno >= logging.WARNING else "INFO")
            msg = self.format(record) if self.formatter else record.getMessage()
            self._collector.record_app_event(
                {
                    "id": 0,
                    "ts": int(record.created * 1000),
                    "time": datetime.fromtimestamp(record.created).strftime("%H:%M:%S.%f")[:-3],
                    "level": lvl,
                    "category": "SYS",
                    "title": f"py:{record.name}",
                    "detail": msg[:1200],
                    "cmdId": None,
                    "hex": "",
                }
            )
        except Exception:
            pass
        finally:
            self._local.inside = False


class _SessionFiles:
    """Mantém handles abertos exclusivamente na thread escritora."""

    def __init__(self, session_dir: Path, manifest: dict[str, Any]) -> None:
        self.dir = session_dir
        self.dir.mkdir(parents=True, exist_ok=True)
        self.manifest = manifest

        self.app_log = open(self.dir / "app_events.log", "a", encoding="utf-8", buffering=1)
        self.app_jsonl = open(self.dir / "app_events.jsonl", "a", encoding="utf-8")
        self.comm_jsonl = open(self.dir / "comm_packets.jsonl", "a", encoding="utf-8")
        self.csv_fp = open(self.dir / "telemetry.csv", "a", encoding="utf-8")
        self.pcap = PcapWriter(self.dir / "comm_capture.pcap")

        if (self.dir / "telemetry.csv").stat().st_size == 0:
            self.csv_fp.write(
                "timestamp_ms,iso_time,conn_state,mode,battery_pct,wifi_pct,rtt_ms,height_m,"
                "speed_ms,fly_mode,roll_deg,pitch_deg,yaw_deg,acc_x,acc_y,acc_z,tof_mm,"
                "stick_r,stick_p,stick_t,stick_y,video_fps,video_kbps,video_loss,"
                "frames_decoded,decode_errors,ble_connected\n"
            )

        self.app_log.write(
            f"# Tello Studio PC Session {manifest['sessionId']} ({manifest['startedAtIso']})\n"
            f"# OS={manifest['environment']['os']} Python={manifest['environment']['pythonVersion']} PyAV={manifest['environment']['avVersion']}\n"
        )
        self.write_manifest()

    def write_manifest(self) -> None:
        m = dict(self.manifest)
        now_ms = int(time.time() * 1000)
        start_ms = int(m.get("startedAtMs", now_ms))
        end_ms = int(m.get("endedAtMs") or now_ms)
        m["durationSec"] = round(max(0.0, (end_ms - start_ms) / 1000.0), 2)
        tmp = self.dir / "manifest.json.tmp"
        tmp.write_text(json.dumps(m, indent=2, ensure_ascii=False), encoding="utf-8")
        tmp.replace(self.dir / "manifest.json")

    def flush(self) -> None:
        for fp in (self.app_log, self.app_jsonl, self.comm_jsonl, self.csv_fp):
            if not fp.closed:
                fp.flush()
        self.pcap.flush()
        self.write_manifest()

    def close(self) -> None:
        self.manifest["active"] = False
        self.manifest["endedAtMs"] = int(time.time() * 1000)
        self.manifest["endedAtIso"] = datetime.now().isoformat(timespec="milliseconds")
        self.write_manifest()
        for fp in (self.app_log, self.app_jsonl, self.comm_jsonl, self.csv_fp):
            if not fp.closed:
                fp.flush()
                fp.close()
        self.pcap.close()


class TelloLogCollector:
    """Coletor thread-safe e não-bloqueante para persistência de sessões de log em disco."""

    def __init__(self, logs_dir: Path, auto_start: bool = True) -> None:
        self.logs_dir = Path(logs_dir)
        self.logs_dir.mkdir(parents=True, exist_ok=True)

        self._state_lock = threading.RLock()
        self._enabled: bool = True
        self._capture_packets: bool = True
        self._capture_raw_sticks_50hz: bool = False
        self._capture_raw_video_datagrams: bool = False

        self._queue: queue.Queue[tuple[Any, ...]] = queue.Queue(maxsize=30000)
        self._stop_writer = threading.Event()
        self._active: _SessionFiles | None = None
        self._active_session_id: str | None = None
        self._active_started_mono: float = time.monotonic()
        self._active_started_ms: int = int(time.time() * 1000)
        self._active_label: str = ""
        self._dropped_count: int = 0
        self._last_stick_saved_mono: float = 0.0
        self._last_stick_state: tuple[float, float, float, float, bool] | None = None

        # Contadores rápidos em memória para snapshot_dict sem I/O
        self._live_counts: dict[str, int] = self._empty_counts()
        self._session_seq = 0
        self._writer_thread: threading.Thread | None = None

        if auto_start:
            self.start_new_session(label="Sessão Automática")

    def _ensure_writer(self) -> None:
        with self._state_lock:
            if self._writer_thread is None or not self._writer_thread.is_alive():
                self._stop_writer.clear()
                self._writer_thread = threading.Thread(
                    target=self._writer_loop,
                    name="TelloLogCollectorWriter",
                    daemon=True,
                )
                self._writer_thread.start()

    @staticmethod
    def _empty_counts() -> dict[str, int]:
        return {
            "appEvents": 0,
            "warnings": 0,
            "errors": 0,
            "txPackets": 0,
            "rxPackets": 0,
            "txBytes": 0,
            "rxBytes": 0,
            "stick50HzTotal": 0,
            "videoDatagramsRx": 0,
            "videoBytesRx": 0,
            "videoSps": 0,
            "videoPps": 0,
            "videoIdr": 0,
            "videoFramesDecoded": 0,
            "videoDecodeErrors": 0,
            "videoPacketLoss": 0,
            "blePackets": 0,
            "telemetryRows": 0,
            "userNotes": 0,
            "droppedQueueItems": 0,
        }

    def get_config(self) -> dict[str, Any]:
        with self._state_lock:
            return {
                "enabled": self._enabled,
                "capturePackets": self._capture_packets,
                "captureRawSticks50Hz": self._capture_raw_sticks_50hz,
                "captureRawVideoDatagrams": self._capture_raw_video_datagrams,
            }

    def update_config(
        self,
        *,
        enabled: bool | None = None,
        capture_packets: bool | None = None,
        capture_raw_sticks_50hz: bool | None = None,
        capture_raw_video_datagrams: bool | None = None,
    ) -> dict[str, Any]:
        started_needed = False
        stop_needed = False
        with self._state_lock:
            if enabled is not None:
                prev = self._enabled
                self._enabled = bool(enabled)
                if not prev and self._enabled and self._active_session_id is None:
                    started_needed = True
                elif prev and not self._enabled and self._active_session_id is not None:
                    stop_needed = True
            if capture_packets is not None:
                self._capture_packets = bool(capture_packets)
            if capture_raw_sticks_50hz is not None:
                self._capture_raw_sticks_50hz = bool(capture_raw_sticks_50hz)
            if capture_raw_video_datagrams is not None:
                self._capture_raw_video_datagrams = bool(capture_raw_video_datagrams)
            cfg = self.get_config()

        if stop_needed:
            self.stop_session()
        elif started_needed:
            self.start_new_session(label="Sessão Retomada")
        return cfg

    def _enqueue(self, item: tuple[Any, ...], critical: bool = False) -> bool:
        if self._stop_writer.is_set() and item[0] not in ("STOP", "FLUSH", "SHUTDOWN"):
            return False
        if not critical and self._queue.qsize() >= 26000:
            with self._state_lock:
                self._dropped_count += 1
                self._live_counts["droppedQueueItems"] = self._dropped_count
            return False
        try:
            self._queue.put(item, timeout=1.0 if critical else 0.0)
            return True
        except queue.Full:
            with self._state_lock:
                self._dropped_count += 1
                self._live_counts["droppedQueueItems"] = self._dropped_count
            return False

    def _make_manifest(self, session_id: str, label: str, interfaces: list[dict[str, Any]] | None) -> dict[str, Any]:
        now_ms = int(time.time() * 1000)
        ifaces = interfaces or []
        return {
            "sessionId": session_id,
            "label": label or f"Sessão {datetime.now().strftime('%H:%M:%S')}",
            "startedAtMs": now_ms,
            "startedAtIso": datetime.now().isoformat(timespec="milliseconds"),
            "endedAtMs": None,
            "endedAtIso": None,
            "durationSec": 0.0,
            "active": True,
            "environment": {
                "pythonVersion": platform.python_version(),
                "os": f"{platform.system()} {platform.release()}",
                "avVersion": getattr(av, "__version__", "unknown"),
                "interfaces": ifaces,
                "hasTelloSubnet": any(bool(i.get("isTelloSubnet")) for i in ifaces),
                "hasVpnOrWarp": any(bool(i.get("isVpnOrWarp")) for i in ifaces),
                "lastMode": "--",
                "lastHost": "--",
                "commandPort": 8889,
                "videoPort": 6038,
                "bindIp": "--",
                "firmwareVersion": "--",
            },
            "counts": self._empty_counts(),
            "commandCounts": {},
        }

    def start_new_session(
        self,
        label: str = "",
        interfaces: list[dict[str, Any]] | None = None,
    ) -> dict[str, Any]:
        self._ensure_writer()
        with self._state_lock:
            self._enabled = True
            self._session_seq += 1
            base_id = f"session_{datetime.now().strftime('%Y%m%d_%H%M%S_%f')[:-3]}"
            sid = base_id
            idx = 2
            while (self.logs_dir / sid).exists():
                sid = f"{base_id}_{idx}"
                idx += 1

            manifest = self._make_manifest(sid, label, interfaces)
            self._active_session_id = sid
            self._active_started_mono = time.monotonic()
            self._active_started_ms = manifest["startedAtMs"]
            self._active_label = manifest["label"]
            self._live_counts = self._empty_counts()
            self._last_stick_state = None
            self._last_stick_saved_mono = 0.0

        evt = threading.Event()
        self._enqueue(("START", sid, manifest, evt), critical=True)
        evt.wait(timeout=3.0)
        return self.status_summary()

    def stop_session(self) -> dict[str, Any]:
        with self._state_lock:
            prev_sid = self._active_session_id
            self._active_session_id = None
            self._enabled = False
            wt = self._writer_thread
        if wt is not None and wt.is_alive():
            evt = threading.Event()
            self._enqueue(("STOP", evt), critical=True)
            evt.wait(timeout=3.0)
        return {"stoppedSessionId": prev_sid, **self.status_summary()}

    def update_connection_meta(
        self,
        *,
        mode: str | None = None,
        host: str | None = None,
        command_port: int | None = None,
        video_port: int | None = None,
        bind_ip: str | None = None,
        firmware_version: str | None = None,
        interfaces: list[dict[str, Any]] | None = None,
    ) -> None:
        patch: dict[str, Any] = {}
        if mode is not None:
            patch["lastMode"] = mode
        if host is not None:
            patch["lastHost"] = host
        if command_port is not None:
            patch["commandPort"] = int(command_port)
        if video_port is not None:
            patch["videoPort"] = int(video_port)
        if bind_ip is not None:
            patch["bindIp"] = bind_ip
        if firmware_version is not None:
            patch["firmwareVersion"] = firmware_version
        if interfaces is not None:
            patch["interfaces"] = interfaces
            patch["hasTelloSubnet"] = any(bool(i.get("isTelloSubnet")) for i in interfaces)
            patch["hasVpnOrWarp"] = any(bool(i.get("isVpnOrWarp")) for i in interfaces)
        if patch and self._active_session_id is not None:
            self._enqueue(("META", patch), critical=True)

    def update_video_counters(
        self,
        *,
        datagrams_rx: int,
        bytes_rx_total: int,
        sps_count: int,
        pps_count: int,
        idr_count: int,
        frames_decoded: int,
        decode_errors: int,
        packet_loss: int,
    ) -> None:
        with self._state_lock:
            if not self._enabled or self._active_session_id is None:
                return
            self._live_counts["videoDatagramsRx"] = max(self._live_counts["videoDatagramsRx"], datagrams_rx)
            self._live_counts["videoBytesRx"] = max(self._live_counts["videoBytesRx"], bytes_rx_total)
            self._live_counts["videoSps"] = max(self._live_counts["videoSps"], sps_count)
            self._live_counts["videoPps"] = max(self._live_counts["videoPps"], pps_count)
            self._live_counts["videoIdr"] = max(self._live_counts["videoIdr"], idr_count)
            self._live_counts["videoFramesDecoded"] = max(self._live_counts["videoFramesDecoded"], frames_decoded)
            self._live_counts["videoDecodeErrors"] = max(self._live_counts["videoDecodeErrors"], decode_errors)
            self._live_counts["videoPacketLoss"] = max(self._live_counts["videoPacketLoss"], packet_loss)

        self._enqueue(
            (
                "VID_STATS",
                {
                    "videoDatagramsRx": datagrams_rx,
                    "videoBytesRx": bytes_rx_total,
                    "videoSps": sps_count,
                    "videoPps": pps_count,
                    "videoIdr": idr_count,
                    "videoFramesDecoded": frames_decoded,
                    "videoDecodeErrors": decode_errors,
                    "videoPacketLoss": packet_loss,
                },
            )
        )

    def record_app_event(self, entry: dict[str, Any]) -> None:
        with self._state_lock:
            if not self._enabled or self._active_session_id is None:
                return
            self._live_counts["appEvents"] += 1
            lvl = str(entry.get("level", "INFO")).upper()
            if lvl == "WARN":
                self._live_counts["warnings"] += 1
            elif lvl == "ERROR":
                self._live_counts["errors"] += 1
            if entry.get("category") == "NOTE":
                self._live_counts["userNotes"] += 1

        record = dict(entry)
        record.setdefault("ts", int(time.time() * 1000))
        record.setdefault("isoTime", datetime.fromtimestamp(record["ts"] / 1000.0).isoformat(timespec="milliseconds"))
        record["tRelMs"] = max(0, int((time.monotonic() - self._active_started_mono) * 1000))
        self._enqueue(("EVENT", record))

    def record_comm_packet(
        self,
        *,
        direction: str,
        channel: str,
        data: bytes,
        src_ip: str,
        src_port: int,
        dst_ip: str,
        dst_port: int,
        kind: str = "",
        cmd_id: int | None = None,
        cmd_label: str = "",
        pac_type: int | None = None,
        seq_num: int | None = None,
        rtt_ms: int | None = None,
        summary: str = "",
        is_stick_50hz: bool = False,
        stick_values: tuple[float, float, float, float, bool] | None = None,
    ) -> None:
        now_wall = time.time()
        now_mono = time.monotonic()
        with self._state_lock:
            if not self._enabled or self._active_session_id is None:
                return
            if direction == "TX":
                self._live_counts["txPackets"] += 1
                self._live_counts["txBytes"] += len(data)
            else:
                self._live_counts["rxPackets"] += 1
                self._live_counts["rxBytes"] += len(data)
            if channel == "BLE_8651":
                self._live_counts["blePackets"] += 1
            if is_stick_50hz:
                self._live_counts["stick50HzTotal"] += 1

            write_packet = self._capture_packets
            if write_packet and is_stick_50hz and not self._capture_raw_sticks_50hz:
                changed = False
                if stick_values is not None:
                    if self._last_stick_state is None:
                        changed = True
                    else:
                        changed = (
                            stick_values[4] != self._last_stick_state[4]
                            or any(abs(a - b) >= 0.01 for a, b in zip(stick_values[:4], self._last_stick_state[:4]))
                        )
                    self._last_stick_state = stick_values
                if not changed and (now_mono - self._last_stick_saved_mono) < 0.5:
                    write_packet = False
                else:
                    self._last_stick_saved_mono = now_mono

        cmd_hex = f"0x{cmd_id:04X}" if cmd_id is not None else None
        pkt_rec: dict[str, Any] | None = None
        pcap_tuple: tuple[float, str, int, str, int, bytes] | None = None
        if write_packet:
            pkt_rec = {
                "ts": int(now_wall * 1000),
                "isoTime": datetime.fromtimestamp(now_wall).isoformat(timespec="milliseconds"),
                "tRelMs": max(0, int((now_mono - self._active_started_mono) * 1000)),
                "direction": direction,
                "channel": channel,
                "src": f"{src_ip}:{src_port}",
                "dst": f"{dst_ip}:{dst_port}",
                "length": len(data),
                "kind": kind or "BIN",
                "pacType": f"0x{pac_type:02X}" if pac_type is not None else None,
                "cmdId": cmd_hex,
                "cmdName": cmd_label or None,
                "seqNum": f"0x{seq_num:04X}" if seq_num is not None else None,
                "rttMs": rtt_ms,
                "summary": summary,
                "hex": to_hex(data, max_bytes=96),
            }
            if channel != "BLE_8651":
                pcap_tuple = (now_wall, src_ip, src_port, dst_ip, dst_port, data)

        self._enqueue(
            (
                "PACKET",
                channel,
                direction,
                len(data),
                cmd_hex,
                cmd_label,
                rtt_ms,
                pkt_rec,
                pcap_tuple,
                is_stick_50hz,
                channel == "BLE_8651",
            )
        )

    def record_video_event(
        self,
        *,
        event_type: str,
        summary: str,
        data: bytes = b"",
        src_ip: str = "192.168.10.1",
        src_port: int = 6038,
        local_port: int = 6038,
        is_raw_datagram: bool = False,
    ) -> None:
        with self._state_lock:
            if not self._enabled or self._active_session_id is None:
                return
            if is_raw_datagram and not self._capture_raw_video_datagrams:
                return
            write_pkt = self._capture_packets

        if not write_pkt:
            return
        now_wall = time.time()
        pkt_rec = {
            "ts": int(now_wall * 1000),
            "isoTime": datetime.fromtimestamp(now_wall).isoformat(timespec="milliseconds"),
            "tRelMs": max(0, int((time.monotonic() - self._active_started_mono) * 1000)),
            "direction": "RX",
            "channel": "VIDEO_6038",
            "src": f"{src_ip}:{src_port}",
            "dst": f"127.0.0.1:{local_port}",
            "length": len(data),
            "kind": event_type,
            "pacType": None,
            "cmdId": "VID_6038",
            "cmdName": event_type,
            "seqNum": None,
            "rttMs": None,
            "summary": summary,
            "hex": to_hex(data, max_bytes=48) if data else "",
        }
        pcap_tuple = (now_wall, src_ip or "192.168.10.1", src_port or 6038, "127.0.0.1", local_port, data) if data else None
        self._enqueue(("PACKET", "VIDEO_6038", "RX", len(data), "VID_6038", event_type, None, pkt_rec, pcap_tuple, False, False))

    def record_telemetry_row(self, row: dict[str, Any]) -> None:
        with self._state_lock:
            if not self._enabled or self._active_session_id is None:
                return
            self._live_counts["telemetryRows"] += 1
        self._enqueue(("CSV", dict(row)))

    def add_user_note(self, note: str, snapshot: dict[str, Any] | None = None) -> dict[str, Any]:
        clean = (note or "").strip()
        if not clean:
            raise ValueError("Nota vazia")
        now = datetime.now()
        detail = clean
        if snapshot:
            fd = snapshot.get("flightData") or {}
            vdbg = snapshot.get("videoDebug") or {}
            detail = (
                f"{clean} | Estado={snapshot.get('connectionState')} "
                f"Bat={fd.get('batteryPercentage', '--')}% Alt={fd.get('heightM', '--')}m "
                f"VidRX={vdbg.get('datagramsRx', 0)} Decoded={vdbg.get('framesDecoded', 0)}"
            )
        entry = {
            "id": 0,
            "ts": int(now.timestamp() * 1000),
            "time": now.strftime("%H:%M:%S.%f")[:-3],
            "level": "INFO",
            "category": "NOTE",
            "title": "Anotação do Operador",
            "detail": detail,
            "cmdId": None,
            "hex": "",
        }
        self.record_app_event(entry)
        return entry

    def flush(self, timeout: float = 2.0) -> None:
        evt = threading.Event()
        if self._enqueue(("FLUSH", evt), critical=True):
            evt.wait(timeout=timeout)

    def status_summary(self) -> dict[str, Any]:
        with self._state_lock:
            sid = self._active_session_id
            return {
                "enabled": self._enabled,
                "active": sid is not None,
                "sessionId": sid,
                "label": self._active_label if sid else None,
                "durationSec": round(max(0.0, time.monotonic() - self._active_started_mono), 1) if sid else 0.0,
                "logsDir": str(self.logs_dir),
                "config": self.get_config(),
                "counts": dict(self._live_counts),
            }

    def _writer_loop(self) -> None:
        last_flush = time.monotonic()
        while True:
            try:
                item = self._queue.get(timeout=0.35)
                self._process_item(item)
            except queue.Empty:
                pass
            now = time.monotonic()
            if self._active is not None and (now - last_flush >= 0.45):
                try:
                    self._active.flush()
                except Exception:
                    pass
                last_flush = now
            if self._stop_writer.is_set() and self._queue.empty():
                break

    def _process_item(self, item: tuple[Any, ...]) -> None:
        op = item[0]
        if op == "START":
            _, sid, manifest, evt = item
            if self._active is not None:
                self._finish_active_session()
            self._active = _SessionFiles(self.logs_dir / sid, manifest)
            evt.set()
            return

        if op == "STOP":
            _, evt = item
            if self._active is not None:
                self._finish_active_session()
            evt.set()
            return

        if op == "FLUSH":
            _, evt = item
            if self._active is not None:
                self._active.flush()
                self._refresh_report_for_dir(self._active.dir)
            evt.set()
            return

        if op == "SHUTDOWN":
            _, evt = item
            if self._active is not None:
                self._finish_active_session()
            self._stop_writer.set()
            evt.set()
            return

        sess = self._active
        if sess is None:
            return

        if op == "META":
            _, patch = item
            env = sess.manifest["environment"]
            for k, v in patch.items():
                env[k] = v
            sess.write_manifest()
        elif op == "VID_STATS":
            _, vpatch = item
            counts = sess.manifest["counts"]
            for k, v in vpatch.items():
                counts[k] = max(int(counts.get(k, 0)), int(v))
        elif op == "EVENT":
            _, rec = item
            c = sess.manifest["counts"]
            c["appEvents"] += 1
            lvl = str(rec.get("level", "INFO")).upper()
            if lvl == "WARN":
                c["warnings"] += 1
            elif lvl == "ERROR":
                c["errors"] += 1
            if rec.get("category") == "NOTE":
                c["userNotes"] += 1
            c["droppedQueueItems"] = self._dropped_count

            cmd = f" [{rec['cmdId']}]" if rec.get("cmdId") else ""
            det = f" — {rec['detail']}" if rec.get("detail") else ""
            hx = f" | HEX: {rec['hex']}" if rec.get("hex") else ""
            ts_str = rec.get("isoTime", rec.get("time", ""))
            sess.app_log.write(f"{ts_str} [{lvl}/{rec.get('category', 'SYS')}]{cmd} {rec.get('title', '')}{det}{hx}\n")
            sess.app_jsonl.write(json.dumps(rec, ensure_ascii=False) + "\n")
        elif op == "PACKET":
            _, channel, direction, raw_len, cmd_hex, cmd_label, rtt_ms, pkt_rec, pcap_tuple, is_stick, is_ble = item
            c = sess.manifest["counts"]
            if raw_len > 0 and channel != "VIDEO_6038":
                if direction == "TX":
                    c["txPackets"] += 1
                    c["txBytes"] += raw_len
                else:
                    c["rxPackets"] += 1
                    c["rxBytes"] += raw_len
            if is_stick:
                c["stick50HzTotal"] += 1
            if is_ble:
                c["blePackets"] += 1

            if cmd_hex:
                cc = sess.manifest["commandCounts"].setdefault(
                    cmd_hex,
                    {
                        "cmdId": cmd_hex,
                        "cmdName": cmd_label or cmd_hex,
                        "tx": 0,
                        "rx": 0,
                        "ack": 0,
                        "rttSumMs": 0,
                        "rttCount": 0,
                        "rttMaxMs": 0,
                    },
                )
                if cmd_label and cc["cmdName"] == cmd_hex:
                    cc["cmdName"] = cmd_label
                if direction == "TX":
                    cc["tx"] += 1
                else:
                    cc["rx"] += 1
                if rtt_ms is not None:
                    cc["ack"] += 1
                    cc["rttSumMs"] += int(rtt_ms)
                    cc["rttCount"] += 1
                    cc["rttMaxMs"] = max(cc["rttMaxMs"], int(rtt_ms))

            if pkt_rec is not None:
                sess.comm_jsonl.write(json.dumps(pkt_rec, ensure_ascii=False) + "\n")
            if pcap_tuple is not None:
                ts_sec, s_ip, s_p, d_ip, d_p, raw_bytes = pcap_tuple
                sess.pcap.write_udp_packet(ts_sec, s_ip, s_p, d_ip, d_p, raw_bytes)
        elif op == "CSV":
            _, row = item
            sess.manifest["counts"]["telemetryRows"] += 1
            ts_ms = int(row.get("timestampMs", int(time.time() * 1000)))
            iso_t = datetime.fromtimestamp(ts_ms / 1000.0).isoformat(timespec="milliseconds")
            line = (
                f"{ts_ms},{iso_t},{row.get('connState','')},{row.get('mode','')},"
                f"{row.get('batteryPct',0)},{row.get('wifiPct',0)},{row.get('rttMs',0)},"
                f"{row.get('heightM',0)},{row.get('speedMs',0)},{row.get('flyMode',0)},"
                f"{row.get('rollDeg',0)},{row.get('pitchDeg',0)},{row.get('yawDeg',0)},"
                f"{row.get('accX',0)},{row.get('accY',0)},{row.get('accZ',-1)},"
                f"{row.get('tofMm',0)},{row.get('stickR',0)},{row.get('stickP',0)},"
                f"{row.get('stickT',0)},{row.get('stickY',0)},{row.get('videoFps',0)},"
                f"{row.get('videoKbps',0)},{row.get('videoLoss',0)},"
                f"{row.get('framesDecoded',0)},{row.get('decodeErrors',0)},{int(bool(row.get('bleConnected', False)))}\n"
            )
            sess.csv_fp.write(line)

    def _finish_active_session(self) -> None:
        if self._active is None:
            return
        sess = self._active
        self._active = None
        sess.close()
        self._refresh_report_for_dir(sess.dir)

    def _validate_session_dir(self, session_id: str) -> Path:
        if not session_id or not _VALID_SESSION_RE.match(session_id) or ".." in session_id:
            raise ValueError("Identificador de sessão inválido")
        target = (self.logs_dir / session_id).resolve()
        if target.parent != self.logs_dir.resolve() or not target.is_dir():
            raise FileNotFoundError(f"Sessão não encontrada: {session_id}")
        return target

    @staticmethod
    def _dir_size_bytes(path: Path) -> int:
        return sum(p.stat().st_size for p in path.rglob("*") if p.is_file())

    def list_sessions(self) -> list[dict[str, Any]]:
        if self._active_session_id is not None:
            self.flush(timeout=1.5)
        sessions: list[dict[str, Any]] = []
        for entry in self.logs_dir.iterdir():
            if not entry.is_dir() or not entry.name.startswith("session_"):
                continue
            mpath = entry / "manifest.json"
            if not mpath.is_file():
                continue
            try:
                m = json.loads(mpath.read_text(encoding="utf-8"))
            except Exception:
                continue
            m["isActive"] = entry.name == self._active_session_id
            m["sizeBytes"] = self._dir_size_bytes(entry)
            m["files"] = sorted(p.name for p in entry.iterdir() if p.is_file())
            sessions.append(m)
        sessions.sort(key=lambda s: int(s.get("startedAtMs", 0)), reverse=True)
        return sessions

    @staticmethod
    def _compute_diagnostics(
        manifest: dict[str, Any],
        events: list[dict[str, Any]],
        packets: list[dict[str, Any]],
    ) -> list[dict[str, str]]:
        diags: list[dict[str, str]] = []
        env = manifest.get("environment") or {}
        counts = manifest.get("counts") or {}
        cmd_counts = manifest.get("commandCounts") or {}

        has_vpn = bool(env.get("hasVpnOrWarp"))
        has_tello = bool(env.get("hasTelloSubnet"))
        mode = env.get("lastMode", "--")
        tx = int(counts.get("txPackets", 0))
        rx = int(counts.get("rxPackets", 0))
        vid_rx = int(counts.get("videoDatagramsRx", 0))
        sps = int(counts.get("videoSps", 0))
        pps = int(counts.get("videoPps", 0))
        idr = int(counts.get("videoIdr", 0))
        decoded = int(counts.get("videoFramesDecoded", 0))
        dec_err = int(counts.get("videoDecodeErrors", 0))
        pkt_loss = int(counts.get("videoPacketLoss", 0))
        err_count = int(counts.get("errors", 0))
        warn_count = int(counts.get("warnings", 0))

        has_conn_ack = any(p.get("kind") == "CONN_ACK" for p in packets) or any(
            "conn_ack" in str(e.get("title", "")).lower() for e in events
        )
        has_conn_req = any(p.get("kind") == "CONN_REQ" for p in packets) or any(
            "conn_req" in str(e.get("title", "")).lower() for e in events
        )

        if mode == "real" and has_vpn:
            diags.append(
                {
                    "severity": "WARN",
                    "code": "VPN_OR_WARP_ACTIVE",
                    "title": "VPN ou Cloudflare WARP detectado durante sessão real",
                    "detail": "Interface VPN/WARP (ex.: 172.16.x) ativa pode interceptar tráfego UDP `:8889`/`:6038`. Pause a VPN antes de conectar ao Wi-Fi TELLO-XXXXXX.",
                }
            )
        if mode == "real" and not has_tello:
            diags.append(
                {
                    "severity": "WARN",
                    "code": "NO_TELLO_SUBNET",
                    "title": "Adaptador Wi-Fi na sub-rede 192.168.10.x não detectado",
                    "detail": "Nenhum IPv4 `192.168.10.x` encontrado na lista de adaptadores ao iniciar a sessão.",
                }
            )
        if has_conn_req and not has_conn_ack:
            diags.append(
                {
                    "severity": "ERROR",
                    "code": "HANDSHAKE_NO_ACK",
                    "title": "Drone não respondeu ao handshake conn_req",
                    "detail": f"Enviados {tx} pacotes sem `conn_ack:` de retorno. Verifique se o PC está no Wi-Fi do Tello e se o Firewall permite UDP para o Python da .venv.",
                }
            )
        if has_conn_ack and vid_rx == 0:
            diags.append(
                {
                    "severity": "ERROR",
                    "code": "VIDEO_NO_UDP_6038",
                    "title": "Handshake OK, mas 0 datagramas de vídeo na porta UDP 6038",
                    "detail": "O drone respondeu comandos na porta 8889, porém nenhum pacote H.264 chegou em `:6038`. Principal causa: Cloudflare WARP/VPN ou regra de entrada no Firewall do Windows.",
                }
            )
        elif vid_rx > 0 and decoded == 0:
            diags.append(
                {
                    "severity": "ERROR",
                    "code": "VIDEO_DECODE_STALLED",
                    "title": "Datagramas chegando em `:6038`, mas nenhum quadro decodificado",
                    "detail": f"RX={vid_rx} datagramas | SPS={sps} | PPS={pps} | IDR={idr} | Erros={dec_err}. Solicite um keyframe ou verifique se SPS/PPS chegaram.",
                }
            )
        elif decoded > 0:
            diags.append(
                {
                    "severity": "OK",
                    "code": "VIDEO_STREAM_OK",
                    "title": "Pipeline de vídeo H.264 operacional",
                    "detail": f"{decoded} quadros decodificados com sucesso (SPS={sps}, PPS={pps}, IDR={idr}, perda={pkt_loss}, erros={dec_err}).",
                }
            )

        if dec_err > 5 or pkt_loss > 5:
            diags.append(
                {
                    "severity": "WARN",
                    "code": "VIDEO_LOSS_OR_ERRORS",
                    "title": "Perda de pacotes ou erros no stream H.264",
                    "detail": f"Foram registrados {pkt_loss} eventos de perda no reassembler e {dec_err} avisos/erros no decoder.",
                }
            )

        if "0x0056" in cmd_counts and int(cmd_counts["0x0056"].get("rx", 0)) > 0:
            diags.append(
                {
                    "severity": "OK",
                    "code": "TELEMETRY_ACTIVE",
                    "title": "Telemetria de voo (0x0056) ativa",
                    "detail": f"{cmd_counts['0x0056']['rx']} pacotes FLIGHT_DATA recebidos durante a sessão.",
                }
            )

        if err_count > 0 or warn_count > 0:
            diags.append(
                {
                    "severity": "WARN" if err_count == 0 else "ERROR",
                    "code": "APP_WARNINGS_ERRORS",
                    "title": "Avisos ou erros registrados no aplicativo",
                    "detail": f"Foram coletados {err_count} erro(s) e {warn_count} aviso(s) em app_events.jsonl.",
                }
            )

        if not diags:
            diags.append(
                {
                    "severity": "INFO",
                    "code": "SESSION_IDLE",
                    "title": "Sessão sem tráfego de voo registrado",
                    "detail": "Nenhuma conexão ao drone ou simulador foi estabelecida ainda nesta sessão.",
                }
            )
        return diags

    @staticmethod
    def _render_report_markdown(
        manifest: dict[str, Any],
        diagnostics: list[dict[str, str]],
        command_stats: list[dict[str, Any]],
        timeline: list[dict[str, Any]],
        recent_errors: list[dict[str, Any]],
    ) -> str:
        env = manifest.get("environment") or {}
        c = manifest.get("counts") or {}
        lines = [
            f"# Relatório Técnico de Sessão — {manifest.get('sessionId')}",
            "",
            f"- **Rótulo:** {manifest.get('label')}",
            f"- **Início:** {manifest.get('startedAtIso')}",
            f"- **Término:** {manifest.get('endedAtIso') or '(sessão em andamento)'}",
            f"- **Duração:** {manifest.get('durationSec', 0)} s",
            f"- **Modo / Destino:** `{env.get('lastMode', '--')}` -> `{env.get('lastHost', '--')}:{env.get('commandPort', 8889)}` (Bind `{env.get('bindIp', '--')}`, Vídeo `:{env.get('videoPort', 6038)}`)",
            f"- **Firmware:** `{env.get('firmwareVersion', '--')}` | **Ambiente:** {env.get('os')} · Python {env.get('pythonVersion')} · PyAV {env.get('avVersion')}",
            "",
            "## Resumo Quantitativo",
            f"- **Eventos do Aplicativo:** {c.get('appEvents', 0)} (Avisos: {c.get('warnings', 0)}, Erros: {c.get('errors', 0)}, Notas: {c.get('userNotes', 0)})",
            f"- **Comunicação Controle/BLE:** TX={c.get('txPackets', 0)} pacotes ({c.get('txBytes', 0)} B) | RX={c.get('rxPackets', 0)} pacotes ({c.get('rxBytes', 0)} B) | Sticks 50Hz={c.get('stick50HzTotal', 0)} | BLE={c.get('blePackets', 0)}",
            f"- **Funil de Vídeo H.264 (:6038):** Datagramas RX={c.get('videoDatagramsRx', 0)} ({c.get('videoBytesRx', 0)} B) -> SPS={c.get('videoSps', 0)} / PPS={c.get('videoPps', 0)} / IDR={c.get('videoIdr', 0)} -> Quadros Decodificados={c.get('videoFramesDecoded', 0)} (Perdas={c.get('videoPacketLoss', 0)}, Erros Decode={c.get('videoDecodeErrors', 0)})",
            f"- **Amostras CSV de Telemetria:** {c.get('telemetryRows', 0)}",
            "",
            "## Diagnóstico Automático",
        ]
        for d in diagnostics:
            lines.append(f"- **[{d['severity']}] {d['title']}** (`{d['code']}`): {d['detail']}")

        lines.extend(["", "## Estatísticas de Comandos & Pacotes"])
        if command_stats:
            lines.append("| Cmd ID | Nome | TX | RX | ACK | RTT Médio (ms) | RTT Máx (ms) |")
            lines.append("| :--- | :--- | ---: | ---: | ---: | ---: | ---: |")
            for row in command_stats:
                lines.append(
                    f"| `{row['cmdId']}` | {row['cmdName']} | {row['tx']} | {row['rx']} | {row['ack']} | {row['rttAvgMs']} | {row['rttMaxMs']} |"
                )
        else:
            lines.append("_Nenhum comando binário trocado nesta sessão._")

        lines.extend(["", "## Erros & Avisos Recentes"])
        if recent_errors:
            for e in recent_errors[:30]:
                lines.append(f"- `{e.get('isoTime', e.get('time'))}` **[{e.get('level')}/{e.get('category')}]** {e.get('title')} — {e.get('detail')}")
        else:
            lines.append("_Nenhum erro ou aviso registrado._")

        lines.extend(["", "## Marcos na Linha do Tempo"])
        for t in timeline[:40]:
            lines.append(f"- `{t.get('isoTime', t.get('time'))}` [{t.get('category')}] **{t.get('title')}** {('— ' + t.get('detail')) if t.get('detail') else ''}")

        return "\n".join(lines) + "\n"

    def _refresh_report_for_dir(self, session_dir: Path) -> dict[str, Any] | None:
        mpath = session_dir / "manifest.json"
        if not mpath.is_file():
            return None
        try:
            manifest = json.loads(mpath.read_text(encoding="utf-8"))
        except Exception:
            return None

        events: list[dict[str, Any]] = []
        epath = session_dir / "app_events.jsonl"
        if epath.is_file():
            for line in epath.read_text(encoding="utf-8", errors="replace").splitlines():
                if line.strip():
                    try:
                        events.append(json.loads(line))
                    except Exception:
                        pass

        packets: list[dict[str, Any]] = []
        ppath = session_dir / "comm_packets.jsonl"
        if ppath.is_file():
            for line in ppath.read_text(encoding="utf-8", errors="replace").splitlines():
                if line.strip():
                    try:
                        packets.append(json.loads(line))
                    except Exception:
                        pass

        diagnostics = self._compute_diagnostics(manifest, events, packets)
        manifest["diagnostics"] = diagnostics
        mpath.write_text(json.dumps(manifest, indent=2, ensure_ascii=False), encoding="utf-8")

        command_stats: list[dict[str, Any]] = []
        for cc in (manifest.get("commandCounts") or {}).values():
            rc = int(cc.get("rttCount", 0))
            avg = round(float(cc.get("rttSumMs", 0)) / rc, 1) if rc > 0 else 0.0
            command_stats.append(
                {
                    "cmdId": cc.get("cmdId"),
                    "cmdName": cc.get("cmdName"),
                    "tx": int(cc.get("tx", 0)),
                    "rx": int(cc.get("rx", 0)),
                    "ack": int(cc.get("ack", 0)),
                    "rttAvgMs": avg,
                    "rttMaxMs": int(cc.get("rttMaxMs", 0)),
                }
            )
        command_stats.sort(key=lambda r: (-(r["tx"] + r["rx"]), str(r["cmdId"])))

        recent_errors = [e for e in events if str(e.get("level", "")).upper() in ("WARN", "ERROR")][-50:]
        timeline = [
            e
            for e in events
            if e.get("category") in ("SYS", "CMD", "VID", "BLE", "NOTE", "ERR", "WS")
            or "conn_ack" in str(e.get("title", "")).lower()
            or "ACK" in str(e.get("title", ""))
        ][-60:]

        c = manifest.get("counts") or {}
        video_funnel = {
            "datagramsRx": int(c.get("videoDatagramsRx", 0)),
            "bytesRx": int(c.get("videoBytesRx", 0)),
            "spsCount": int(c.get("videoSps", 0)),
            "ppsCount": int(c.get("videoPps", 0)),
            "idrCount": int(c.get("videoIdr", 0)),
            "framesDecoded": int(c.get("videoFramesDecoded", 0)),
            "decodeErrors": int(c.get("videoDecodeErrors", 0)),
            "packetLoss": int(c.get("videoPacketLoss", 0)),
        }

        report_md = self._render_report_markdown(manifest, diagnostics, command_stats, timeline, recent_errors)
        (session_dir / "RELATORIO_SESSAO.md").write_text(report_md, encoding="utf-8")

        return {
            "manifest": manifest,
            "diagnostics": diagnostics,
            "commandStats": command_stats,
            "videoFunnel": video_funnel,
            "timelineHighlights": timeline,
            "recentErrors": recent_errors,
            "reportMarkdown": report_md,
            "files": sorted(p.name for p in session_dir.iterdir() if p.is_file()),
        }

    def analyze_session(self, session_id: str) -> dict[str, Any]:
        sdir = self._validate_session_dir(session_id)
        if session_id == self._active_session_id:
            self.flush(timeout=2.0)
        res = self._refresh_report_for_dir(sdir)
        if res is None:
            raise FileNotFoundError(f"Manifesto inválido ou ausente em {session_id}")
        return res

    def build_session_zip_bytes(self, session_id: str) -> tuple[str, bytes]:
        sdir = self._validate_session_dir(session_id)
        if session_id == self._active_session_id:
            self.flush(timeout=2.0)
        self._refresh_report_for_dir(sdir)
        import io

        buf = io.BytesIO()
        with zipfile.ZipFile(buf, mode="w", compression=zipfile.ZIP_DEFLATED) as zf:
            for p in sorted(sdir.iterdir()):
                if p.is_file() and not p.name.endswith(".tmp"):
                    zf.write(p, arcname=f"{session_id}/{p.name}")
        return f"{session_id}.zip", buf.getvalue()

    def get_session_file_path(self, session_id: str, filename: str) -> Path:
        sdir = self._validate_session_dir(session_id)
        if session_id == self._active_session_id:
            self.flush(timeout=2.0)
        if not filename or filename != Path(filename).name or ".." in filename:
            raise ValueError("Nome de arquivo inválido")
        target = (sdir / filename).resolve()
        if target.parent != sdir or not target.is_file():
            raise FileNotFoundError(f"Arquivo não encontrado: {filename}")
        return target

    def delete_session(self, session_id: str) -> bool:
        sdir = self._validate_session_dir(session_id)
        if session_id == self._active_session_id:
            self.stop_session()
        shutil.rmtree(sdir)
        return True

    def shutdown(self) -> None:
        with self._state_lock:
            self._active_session_id = None
            wt = self._writer_thread
        if wt is None or not wt.is_alive():
            return
        evt = threading.Event()
        try:
            self._queue.put(("SHUTDOWN", evt), timeout=1.0)
            evt.wait(timeout=2.5)
        except Exception:
            self._stop_writer.set()
        if wt.is_alive():
            wt.join(timeout=2.0)
