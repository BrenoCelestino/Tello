"""Simulador UDP local completo do Ryze/DJI Tello (protocolo 0xCC, vídeo H.264 ao vivo e calibração IMU/CoG)."""
from __future__ import annotations

from fractions import Fraction
import math
import socket
import struct
import threading
import time

import av
from PIL import Image, ImageDraw

from .commands import (
    CMD_ALT_LIMIT_QUERY,
    CMD_ALT_LIMIT_SET,
    CMD_BOUNCE,
    CMD_CALIBRATE,
    CMD_CALIBRATION_START,
    CMD_CALIBRATION_STATUS,
    CMD_FLIGHT_DATA,
    CMD_FLIP,
    CMD_LAND,
    CMD_LOG_DATA,
    CMD_LOW_BAT_QUERY,
    CMD_LOW_BAT_SET,
    CMD_PALM_LAND,
    CMD_STICK,
    CMD_TAKE_PICTURE,
    CMD_TAKEOFF,
    CMD_THROW_AND_GO,
    CMD_TIME,
    CMD_VERSION,
    CMD_VIDEO_MODE,
    CMD_WIFI_MSG,
    PT_ACK_50,
    PT_REQ_48,
    PT_SET_68,
    PT_STREAM_60,
)
from .packet import ParsedPacket, TextReply, build_packet, parse_incoming
from .telemetry import RECORD_IMU_ATTI


def _decode_stick_payload(payload: bytes) -> tuple[float, float, float, float, bool]:
    if len(payload) < 6:
        return 0.0, 0.0, 0.0, 0.0, False
    packed = int.from_bytes(payload[:6], "little")
    a1 = (packed & 0x7FF) - 1024
    a2 = ((packed >> 11) & 0x7FF) - 1024
    a3 = ((packed >> 22) & 0x7FF) - 1024
    a4 = ((packed >> 33) & 0x7FF) - 1024
    fast = bool((packed >> 44) & 0x01)
    return a1 / 660.0, a2 / 660.0, a3 / 660.0, a4 / 660.0, fast


def _euler_to_quaternion(roll_deg: float, pitch_deg: float, yaw_deg: float) -> tuple[float, float, float, float]:
    r = math.radians(roll_deg) * 0.5
    p = math.radians(pitch_deg) * 0.5
    y = math.radians(yaw_deg) * 0.5
    cr, sr = math.cos(r), math.sin(r)
    cp, sp = math.cos(p), math.sin(p)
    cy, sy = math.cos(y), math.sin(y)
    q0 = cr * cp * cy + sr * sp * sy
    q1 = sr * cp * cy - cr * sp * sy
    q2 = cr * sp * cy + sr * cp * sy
    q3 = cr * cp * sy - sr * sp * cy
    return q0, q1, q2, q3


# Vetores esperados de acelerômetro (g) para cada uma das 6 orientações oficiais do Tello
_IMU_STEP_ACCELS: dict[int, tuple[float, float, float]] = {
    1: (0.0, 0.0, -1.0),   # Passo 1: horizontal normal (barriga p/ baixo)
    2: (0.0, -1.0, 0.0),   # Passo 2: lateral 1
    3: (0.0, 1.0, 0.0),    # Passo 3: lateral 2
    4: (1.0, 0.0, 0.0),    # Passo 4: câmera para baixo
    5: (-1.0, 0.0, 0.0),   # Passo 5: câmera para cima
    6: (0.0, 0.0, 1.0),    # Passo 6: invertido (topo p/ baixo)
}


class TelloSimulator:
    """Simulador UDP para testes e demonstração local sem o hardware físico."""

    def __init__(self, host: str = "127.0.0.1", port: int = 0) -> None:
        self.host = host
        self.requested_port = port
        self.port = port

        self._running = False
        self._ctrl_sock: socket.socket | None = None
        self._vid_sock: socket.socket | None = None
        self._client_addr: tuple[str, int] | None = None
        self._client_video_port: int = 6038

        self._rx_thread: threading.Thread | None = None
        self._sim_thread: threading.Thread | None = None

        # Estado físico simulado
        self.battery_pct = 86
        self.wifi_signal = 94
        self.height_m = 0.0
        self.north_speed = 0.0
        self.east_speed = 0.0
        self.yaw_deg = 0.0
        self.roll_deg = 0.0
        self.pitch_deg = 0.0
        self.fly_mode = 1  # SOLO
        self.em_sky = False
        self.fly_time_sec = 0.0
        self.alt_limit = 15
        self.low_bat_pct = 15
        self.video_169 = False

        # Calibração simulada IMU (6 passos) & CoG
        self._imu_cal_active = False
        self._imu_cal_start = 0.0
        self._imu_cal_mask = 0
        self._imu_cal_progress = 0
        self._imu_cal_state = 0
        self._gravity_ok = True

        self._last_sticks = (0.0, 0.0, 0.0, 0.0, False)
        self._frame_seq = 0
        self._tick_counter = 100
        self._encoder = None
        self._encoder_wh = (0, 0)

    def start(self) -> int:
        if self._running:
            return self.port
        c_sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        c_sock.settimeout(0.25)
        c_sock.bind((self.host, self.requested_port))
        self.port = c_sock.getsockname()[1]

        v_sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        self._ctrl_sock = c_sock
        self._vid_sock = v_sock
        self._running = True

        self._rx_thread = threading.Thread(target=self._rx_loop, name="TelloSimRx", daemon=True)
        self._sim_thread = threading.Thread(target=self._sim_loop, name="TelloSimLoop", daemon=True)
        self._rx_thread.start()
        self._sim_thread.start()
        return self.port

    def stop(self) -> None:
        self._running = False
        for s in (self._ctrl_sock, self._vid_sock):
            if s is not None:
                try:
                    s.close()
                except Exception:
                    pass
        self._ctrl_sock = None
        self._vid_sock = None
        for t in (self._rx_thread, self._sim_thread):
            if t is not None and t.is_alive() and t is not threading.current_thread():
                t.join(timeout=1.2)
        self._rx_thread = None
        self._sim_thread = None
        self._encoder = None

    def _send_ctrl(self, data: bytes) -> None:
        if self._ctrl_sock is not None and self._client_addr is not None:
            try:
                self._ctrl_sock.sendto(data, self._client_addr)
            except Exception:
                pass

    def _rx_loop(self) -> None:
        while self._running:
            sock = self._ctrl_sock
            if sock is None:
                break
            try:
                data, addr = sock.recvfrom(4096)
            except TimeoutError:
                continue
            except OSError:
                break

            if data.startswith(b"conn_req:") and len(data) >= 11:
                self._client_addr = addr
                self._client_video_port = data[9] | (data[10] << 8)
                ack = b"conn_ack:" + bytes((self._client_video_port & 0xFF, (self._client_video_port >> 8) & 0xFF))
                self._send_ctrl(ack)
                continue

            parsed = parse_incoming(data)
            if isinstance(parsed, TextReply):
                if parsed.text == "emergency":
                    self.em_sky = False
                    self.height_m = 0.0
                    self.fly_mode = 1
                self._send_ctrl(b"ok")
                continue

            if not isinstance(parsed, ParsedPacket):
                continue

            self._client_addr = addr
            self._handle_packet(parsed)

    def _handle_packet(self, pkt: ParsedPacket) -> None:
        cid = pkt.cmd_id
        seq = pkt.seq_num

        if cid == CMD_STICK:
            self._last_sticks = _decode_stick_payload(pkt.payload)
            return
        if cid == CMD_TAKEOFF:
            self.em_sky = True
            self.height_m = max(1.0, self.height_m)
            self.fly_mode = 6
            self._send_ctrl(build_packet(CMD_TAKEOFF, PT_SET_68, seq, b"\x00"))
        elif cid == CMD_LAND:
            cancel = len(pkt.payload) >= 1 and pkt.payload[0] == 1
            if not cancel:
                self.em_sky = False
                self.height_m = 0.0
                self.fly_mode = 1
            self._send_ctrl(build_packet(CMD_LAND, PT_SET_68, seq, b"\x00"))
        elif cid == CMD_BOUNCE:
            active = len(pkt.payload) >= 1 and pkt.payload[0] == 0x30
            if active and self.em_sky:
                self.fly_mode = 34
            elif self.em_sky:
                self.fly_mode = 6
            self._send_ctrl(build_packet(CMD_BOUNCE, PT_SET_68, seq, b"\x00"))
        elif cid == CMD_THROW_AND_GO:
            self.em_sky = True
            self.height_m = 1.2
            self.fly_mode = 6
            self._send_ctrl(build_packet(CMD_THROW_AND_GO, PT_REQ_48, seq, b"\x00"))
        elif cid == CMD_PALM_LAND:
            self.em_sky = False
            self.height_m = 0.0
            self.fly_mode = 1
            self._send_ctrl(build_packet(CMD_PALM_LAND, PT_SET_68, seq, b"\x00"))
        elif cid == CMD_FLIP:
            self._send_ctrl(build_packet(CMD_FLIP, PT_ACK_50, seq, b"\x00"))
        elif cid == CMD_TAKE_PICTURE:
            self._send_ctrl(build_packet(CMD_TAKE_PICTURE, PT_SET_68, seq, b"\x00"))
        elif cid == CMD_VERSION:
            self._send_ctrl(build_packet(CMD_VERSION, PT_REQ_48, seq, b"01.04.92.01-SIM"))
        elif cid == CMD_TIME:
            self._send_ctrl(build_packet(CMD_TIME, PT_ACK_50, seq, b"\x00"))
        elif cid == CMD_ALT_LIMIT_SET and pkt.payload:
            self.alt_limit = pkt.payload[0]
            self._send_ctrl(build_packet(CMD_ALT_LIMIT_SET, PT_SET_68, seq, b"\x00"))
        elif cid == CMD_ALT_LIMIT_QUERY:
            self._send_ctrl(build_packet(CMD_ALT_LIMIT_QUERY, PT_SET_68, seq, bytes((0x00, self.alt_limit))))
        elif cid == CMD_LOW_BAT_SET and pkt.payload:
            self.low_bat_pct = pkt.payload[0]
            self._send_ctrl(build_packet(CMD_LOW_BAT_SET, PT_SET_68, seq, b"\x00"))
        elif cid == CMD_LOW_BAT_QUERY:
            self._send_ctrl(build_packet(CMD_LOW_BAT_QUERY, PT_SET_68, seq, bytes((0x00, self.low_bat_pct))))
        elif cid == CMD_VIDEO_MODE and pkt.payload:
            self.video_169 = pkt.payload[0] == 1
            self._send_ctrl(build_packet(CMD_VIDEO_MODE, PT_SET_68, seq, b"\x00"))
        elif cid == CMD_CALIBRATE:
            mode = pkt.payload[0] if pkt.payload else 0
            if mode == 0:
                self._start_imu_sequence()
            else:
                self._gravity_ok = True
            self._send_ctrl(build_packet(CMD_CALIBRATE, PT_SET_68, seq, b"\x00"))
        elif cid == CMD_CALIBRATION_START:
            self._start_imu_sequence()
            self._send_ctrl(build_packet(CMD_CALIBRATION_START, PT_REQ_48, seq, b"\x00"))
        elif cid == CMD_CALIBRATION_STATUS:
            self._send_ctrl(
                build_packet(
                    CMD_CALIBRATION_STATUS,
                    PT_REQ_48,
                    seq,
                    bytes((0x00, self._imu_cal_mask, 0x00, self._imu_cal_progress, 0x00)),
                )
            )
        else:
            self._send_ctrl(build_packet(cid, PT_ACK_50, seq, b"\x00"))

    def _start_imu_sequence(self) -> None:
        self._imu_cal_active = True
        self._imu_cal_start = time.monotonic()
        self._imu_cal_mask = 0x01
        self._imu_cal_state = 1
        self._imu_cal_progress = 10

    def _sim_loop(self) -> None:
        frame_interval = 0.05  # 20 fps
        last_tlm = 0.0
        next_t = time.monotonic()
        pts_idx = 0

        while self._running:
            now = time.monotonic()
            r, p, t, y, fast = self._last_sticks
            speed_scale = 1.8 if fast else 1.0

            if self.em_sky:
                self.fly_time_sec += frame_interval
                self.height_m = max(0.2, min(float(self.alt_limit), self.height_m + t * 0.05 * speed_scale))
                self.yaw_deg = (self.yaw_deg + y * 3.0 * speed_scale + 180.0) % 360.0 - 180.0
                self.pitch_deg = p * 14.0 * speed_scale
                self.roll_deg = r * 14.0 * speed_scale
                self.north_speed = p * 2.5 * speed_scale
                self.east_speed = r * 2.5 * speed_scale
            else:
                self.pitch_deg *= 0.7
                self.roll_deg *= 0.7
                self.north_speed = 0.0
                self.east_speed = 0.0

            if self._imu_cal_active:
                elapsed = now - self._imu_cal_start
                step = min(6, 1 + int(elapsed / 0.35))
                self._imu_cal_state = step
                self._imu_cal_mask = (1 << step) - 1
                self._imu_cal_progress = min(100, int((elapsed / 2.1) * 100))
                if self._imu_cal_progress >= 100:
                    self._imu_cal_mask = 0x3F
                    self._imu_cal_active = False

            if self._client_addr is not None:
                if now - last_tlm >= 0.1:
                    last_tlm = now
                    self._emit_telemetry()
                self._emit_video_frame(pts_idx)
                pts_idx += 1

            next_t += frame_interval
            sl = next_t - time.monotonic()
            if sl > 0:
                time.sleep(sl)
            else:
                next_t = time.monotonic()

    def _emit_telemetry(self) -> None:
        height_dm = int(round(self.height_m * 10))
        n_dm = int(round(self.north_speed * 10))
        e_dm = int(round(self.east_speed * 10))
        g_dm = int(round(math.hypot(n_dm, e_dm)))
        ft_ds = int(round(self.fly_time_sec * 10))

        b10 = 0x3F  # imu, pressure, down_visual, power, battery, gravity ok
        b17 = (0x01 if self.em_sky else 0x02) | (0x08 if self.em_sky else 0x00)
        if self.battery_pct <= self.low_bat_pct:
            b17 |= 0x20

        payload = struct.pack(
            "<hhhhhBBBhhBBBBBBB",
            height_dm,
            n_dm,
            e_dm,
            g_dm,
            ft_ds,
            b10,
            self._imu_cal_state,
            self.battery_pct,
            self.battery_pct * 10,
            max(0, int(self.battery_pct * 7.5)),
            b17,
            self.fly_mode,
            0,
            0,
            0,
            0,
            0,
        )
        self._send_ctrl(build_packet(CMD_FLIGHT_DATA, PT_STREAM_60, 0, payload))
        self._send_ctrl(build_packet(CMD_WIFI_MSG, PT_STREAM_60, 0, bytes((self.wifi_signal, 0))))

        # Envia também pacote 0x1051 XORado com acelerômetro/atitude/ToF
        self._tick_counter += 1
        xor_key = self._tick_counter & 0xFF
        ax, ay, az = _IMU_STEP_ACCELS.get(self._imu_cal_state if self._imu_cal_active else 1, (0.0, 0.0, -1.0))
        q0, q1, q2, q3 = _euler_to_quaternion(self.roll_deg, self.pitch_deg, self.yaw_deg)

        imu_rec = bytearray(88)
        struct.pack_into("<ffffff", imu_rec, 20, ax, ay, az, 0.01, -0.01, 0.0)
        struct.pack_into("<ffff", imu_rec, 48, q0, q1, q2, q3)
        enc_imu = bytes(b ^ xor_key for b in imu_rec)
        rec_len = 12 + len(enc_imu)
        block = bytearray(rec_len)
        block[0] = 0x55
        struct.pack_into("<H", block, 1, rec_len)
        struct.pack_into("<H", block, 4, RECORD_IMU_ATTI)
        struct.pack_into("<I", block, 6, self._tick_counter)
        block[10 : 10 + len(enc_imu)] = enc_imu
        self._send_ctrl(build_packet(CMD_LOG_DATA, PT_ACK_50, 0, b"\x00" + bytes(block)))

    def _ensure_encoder(self, width: int, height: int) -> None:
        if self._encoder is not None and self._encoder_wh == (width, height):
            return
        ctx = av.CodecContext.create("libx264", "w")
        ctx.width = width
        ctx.height = height
        ctx.pix_fmt = "yuv420p"
        ctx.time_base = Fraction(1, 20)
        ctx.framerate = Fraction(20, 1)
        ctx.gop_size = 15
        ctx.max_b_frames = 0
        ctx.options = {
            "preset": "ultrafast",
            "tune": "zerolatency",
            "x264-params": "repeat-headers=1:annexb=1",
        }
        ctx.open()
        self._encoder = ctx
        self._encoder_wh = (width, height)

    def _emit_video_frame(self, pts_idx: int) -> None:
        if self._vid_sock is None or self._client_addr is None:
            return
        w, h = (640, 360) if self.video_169 else (640, 480)
        self._ensure_encoder(w, h)
        assert self._encoder is not None

        img = Image.new("RGB", (w, h), (16, 28, 44))
        draw = ImageDraw.Draw(img)
        # Horizonte dinâmico proporcional ao pitch/roll simulado
        cy = h // 2 + int(self.pitch_deg * 4)
        dy = int(math.sin(math.radians(self.roll_deg)) * 180)
        draw.polygon([(0, cy - dy), (w, cy + dy), (w, h), (0, h)], fill=(28, 52, 42))
        draw.line([(0, cy - dy), (w, cy + dy)], fill=(56, 189, 248), width=3)

        # Marcador animado para provar variação entre frames gravados em MP4
        orb_x = int(w * 0.5 + math.sin(pts_idx * 0.18 - math.radians(self.yaw_deg)) * 160)
        orb_y = int(h * 0.35 + math.cos(pts_idx * 0.12) * 35)
        draw.ellipse((orb_x - 16, orb_y - 16, orb_x + 16, orb_y + 16), fill=(34, 211, 238), outline=(255, 255, 255), width=2)
        draw.text((18, 16), f"TELLO SIMULATOR LIVE | ALT {self.height_m:.1f}m | BAT {self.battery_pct}% | F#{pts_idx}", fill=(226, 232, 240))

        frame = av.VideoFrame.from_image(img).reformat(width=w, height=h, format="yuv420p")
        frame.pts = pts_idx
        pkts = self._encoder.encode(frame)
        if not pkts:
            return
        payload = b"".join(bytes(p) for p in pkts)
        if not payload:
            return

        # Separa NAL units exatamente como o Tello físico faz nos keyframes (SPS, PPS e IDR em frame_seq distintos)
        from .video_pipeline import split_annexb_nals

        nals = split_annexb_nals(payload)
        if not nals:
            if not payload.startswith(b"\x00\x00\x00\x01") and not payload.startswith(b"\x00\x00\x01"):
                payload = b"\x00\x00\x00\x01" + payload
            access_units = [payload]
        else:
            sps_p = [c for t, c in nals if t == 7]
            pps_p = [c for t, c in nals if t == 8]
            idr_p = [c for t, c in nals if t == 5]
            other_vcl = [c for t, c in nals if t in (1, 2, 3, 4)]
            access_units = []
            if sps_p:
                access_units.append(b"".join(sps_p))
            if pps_p:
                access_units.append(b"".join(pps_p))
            if idr_p:
                access_units.append(b"".join(idr_p))
            elif other_vcl:
                access_units.append(b"".join(other_vcl))

        chunk_size = 1380
        target = (self._client_addr[0], self._client_video_port)
        for au_bytes in access_units:
            chunks = [au_bytes[i : i + chunk_size] for i in range(0, len(au_bytes), chunk_size)]
            self._frame_seq = (self._frame_seq + 1) & 0xFF
            for idx, chunk in enumerate(chunks):
                is_last = idx == len(chunks) - 1
                b1 = (0x80 if is_last else 0x00) | (idx & 0x7F)
                try:
                    self._vid_sock.sendto(bytes((self._frame_seq, b1)) + chunk, target)
                except Exception:
                    break
