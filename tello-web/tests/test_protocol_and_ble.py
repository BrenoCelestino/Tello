"""Testes unitários do protocolo binário Tello, calibração IMU/CoG e parser BLE do GameSir T1d."""
from __future__ import annotations

from datetime import datetime
from pathlib import Path
import struct
import sys

ROOT = Path(__file__).resolve().parents[1]
if str(ROOT) not in sys.path:
    sys.path.insert(0, str(ROOT))

from backend.ble_controller import BleControllerManager, parse_t1d_packet
from backend.commands import (
    CMD_CALIBRATE,
    CMD_CALIBRATION_START,
    CMD_CALIBRATION_STATUS,
    CMD_STICK,
    CMD_TAKEOFF,
    PT_REQ_48,
    PT_SET_68,
    build_calibrate_gravity,
    build_calibrate_imu,
    build_conn_req,
    build_start_calibration,
    build_stick_packet,
)
from backend.crc import crc8, crc16
from backend.packet import ConnAck, InvalidPacket, ParsedPacket, build_packet, parse_incoming
from backend.telemetry import CalibrationStatus, FlightData, ImuTelemetry, RECORD_IMU_ATTI, parse_log_data


def _encode_t1d_packet(
    *,
    header: tuple[int, int] = (0xA1, 0xC5),
    lx: int = 512,
    ly: int = 512,
    rx: int = 512,
    ry: int = 512,
    l2: int = 0,
    r2: int = 0,
    b9: int = 0,
    b10: int = 0,
    dpad: int = 0,
) -> bytes:
    buf = bytearray(20)
    buf[0], buf[1] = header
    buf[2] = (lx >> 2) & 0xFF
    buf[3] = ((lx & 0x03) << 6) | ((ly >> 4) & 0x3F)
    buf[4] = ((ly & 0x0F) << 4) | ((rx >> 6) & 0x0F)
    buf[5] = ((rx & 0x3F) << 2) | ((ry >> 8) & 0x03)
    buf[6] = ry & 0xFF
    buf[7] = l2 & 0xFF
    buf[8] = r2 & 0xFF
    buf[9] = b9 & 0xFF
    buf[10] = b10 & 0xFF
    buf[11] = dpad & 0x0F
    return bytes(buf)


def test_conn_req_and_large_packet_framing() -> None:
    req = build_conn_req(6038)
    assert req == b"conn_req:\x96\x17"
    ack = parse_incoming(b"conn_ack:\x96\x17")
    assert isinstance(ack, ConnAck)
    assert ack.video_port == 6038

    payload = bytes(range(30))  # 30 + 11 = 41 bytes (> 32 bytes valida uint16 LE size field)
    pkt = build_packet(0x0046, 0x50, 0x1234, payload)
    assert len(pkt) == 41
    assert pkt[0] == 0xCC
    assert (pkt[1] | (pkt[2] << 8)) == (41 << 3)
    assert pkt[3] == crc8(pkt, 3)

    parsed = parse_incoming(pkt)
    assert isinstance(parsed, ParsedPacket)
    assert parsed.cmd_id == 0x0046
    assert parsed.seq_num == 0x1234
    assert parsed.payload == payload

    tampered = bytearray(pkt)
    tampered[-1] ^= 0xFF
    assert isinstance(parse_incoming(bytes(tampered)), InvalidPacket)


def test_stick_and_calibration_packets() -> None:
    dt = datetime(2026, 1, 1, 14, 35, 12, 456000)
    stick = build_stick_packet(roll=1.0, pitch=-1.0, throttle=0.5, yaw=0.0, fast_mode=True, now=dt)
    parsed = parse_incoming(stick)
    assert isinstance(parsed, ParsedPacket)
    assert parsed.cmd_id == CMD_STICK
    assert len(parsed.payload) == 11
    packed = int.from_bytes(parsed.payload[:6], "little")
    assert (packed & 0x7FF) == 1684
    assert ((packed >> 11) & 0x7FF) == 364
    assert ((packed >> 22) & 0x7FF) == 1354
    assert ((packed >> 33) & 0x7FF) == 1024
    assert ((packed >> 44) & 0x01) == 1

    imu_pkt = parse_incoming(build_calibrate_imu(77))
    assert isinstance(imu_pkt, ParsedPacket)
    assert imu_pkt.cmd_id == CMD_CALIBRATE
    assert imu_pkt.pac_type == PT_SET_68
    assert imu_pkt.payload == b"\x00"

    grav_pkt = parse_incoming(build_calibrate_gravity(78))
    assert isinstance(grav_pkt, ParsedPacket)
    assert grav_pkt.cmd_id == CMD_CALIBRATE
    assert grav_pkt.payload == b"\x01"

    start_cal = parse_incoming(build_start_calibration(79))
    assert isinstance(start_cal, ParsedPacket)
    assert start_cal.cmd_id == CMD_CALIBRATION_START
    assert start_cal.pac_type == PT_REQ_48

    cs = CalibrationStatus.decode(bytes((0x00, 0x07, 0x00, 50, 0x00)))
    assert cs is not None
    assert cs.steps_done == 3
    assert cs.progress == 50


def test_flight_data_and_imu_xor_decoding() -> None:
    raw_fd = struct.pack(
        "<hhhhhBBBhhBBBBBBB",
        18, 12, -8, 14, 150,
        0x3F, 2, 79, 790, 540,
        0x09, 6, 0, 0, 0, 0, 0,
    )
    fd = FlightData.decode(raw_fd)
    assert fd is not None
    assert fd.height_meters == 1.8
    assert fd.battery_percentage == 79
    assert fd.imu_calibration_state == 2
    assert fd.imu_ok and fd.pressure_ok and fd.down_visual_ok and fd.gravity_ok
    assert fd.is_flying

    tick = 0x1234562B
    xor_key = tick & 0xFF
    imu_rec = bytearray(88)
    struct.pack_into("<ffffff", imu_rec, 20, 0.01, 0.02, -0.99, 0.1, -0.2, 0.3)
    struct.pack_into("<ffff", imu_rec, 48, 1.0, 0.0, 0.0, 0.0)
    enc = bytes(b ^ xor_key for b in imu_rec)
    rec_len = 12 + len(enc)
    blk = bytearray(rec_len)
    blk[0] = 0x55
    struct.pack_into("<H", blk, 1, rec_len)
    struct.pack_into("<H", blk, 4, RECORD_IMU_ATTI)
    struct.pack_into("<I", blk, 6, tick)
    blk[10 : 10 + len(enc)] = enc

    tlm = parse_log_data(b"\x01" + bytes(blk), ImuTelemetry())
    assert tlm.has_imu
    assert abs(tlm.acc_z + 0.99) < 1e-4


def test_gamesir_t1d_ble_parser_and_actions(tmp_path: Path) -> None:
    # Broadcast periódico 0xC9 0xC6 deve ser descartado para evitar salto de stick
    assert parse_t1d_packet(_encode_t1d_packet(header=(0xC9, 0xC6), lx=999)) is None

    pkt = _encode_t1d_packet(lx=900, ly=100, rx=512, ry=512, l2=200, b9=0x10, b10=0x01, dpad=1)
    parsed = parse_t1d_packet(pkt)
    assert parsed is not None
    assert parsed.lx_raw == 900
    assert parsed.ly_raw == 100
    assert parsed.buttons["Y"] is True
    assert parsed.buttons["L2"] is True
    assert parsed.buttons["up"] is True

    sticks_seen: list[tuple[float, float, float, float, bool]] = []
    actions_seen: list[str] = []

    mgr = BleControllerManager(
        profile_path=tmp_path / "profile.json",
        on_sticks=lambda r, p, t, y, f: sticks_seen.append((r, p, t, y, f)),
        on_action=lambda act: actions_seen.append(act),
    )

    # Movimento stick + combo R2+Y -> takeoff_or_land
    mgr.inject_packet(_encode_t1d_packet(lx=1023, ly=0, rx=1023, ry=512, r2=255, b9=0x10, b10=0x02))
    assert sticks_seen
    roll, pitch, throttle, yaw, _fast = sticks_seen[-1]
    assert roll > 0.9
    assert throttle > 0.9
    assert yaw > 0.9
    assert "takeoff_or_land" in actions_seen

    # L2 + D-Pad cima -> flip_front
    mgr.inject_packet(_encode_t1d_packet(l2=240, b10=0x01, dpad=1))
    assert "flip_front" in actions_seen

    # R1 -> foto; L1 -> gravação
    mgr.inject_packet(_encode_t1d_packet(b9=0x80))
    mgr.inject_packet(_encode_t1d_packet(b9=0x40))
    assert "photo" in actions_seen
    assert "toggle_recording" in actions_seen

    # Combo emergência C1+C2+L1+R1
    mgr.inject_packet(_encode_t1d_packet(b9=0xC0, b10=0x0C))
    assert "emergency" in actions_seen


def test_real_tello_separate_sps_pps_idr_and_orphan_pframes(tmp_path: Path) -> None:
    from fractions import Fraction
    import av
    from PIL import Image
    from backend.commands import build_start_video
    from backend.video_pipeline import VideoPipeline, VideoReassembler, split_annexb_nals

    # 1. Packet 0x0025 exatamente igual ao wire oficial do Tello (pacType=0x60, seq=0)
    assert build_start_video() == bytes.fromhex("cc58007c60250000006c95")

    # 2. Gera sequência H.264 real (IDR multi-slice + 7 P-frames)
    enc = av.CodecContext.create("libx264", "w")
    enc.width, enc.height = 640, 480
    enc.pix_fmt = "yuv420p"
    enc.time_base = Fraction(1, 30)
    enc.framerate = Fraction(30, 1)
    enc.gop_size = 30
    enc.max_b_frames = 0
    enc.options = {"preset": "ultrafast", "tune": "zerolatency", "x264-params": "annexb=1:slices=2"}
    enc.open()

    encoded_frames: list[bytes] = []
    for idx in range(8):
        img = Image.new("RGB", (640, 480), ((idx * 30) % 255, 80, 180))
        vf = av.VideoFrame.from_image(img).reformat(640, 480, "yuv420p")
        vf.pts = idx
        encoded_frames.append(b"".join(bytes(p) for p in enc.encode(vf)))

    nals0 = split_annexb_nals(encoded_frames[0])
    sps = next(c for t, c in nals0 if t == 7)
    pps = next(c for t, c in nals0 if t == 8)
    idr = b"".join(c for t, c in nals0 if t == 5)
    pframes = [b"".join(c for t, c in split_annexb_nals(f) if t in (1, 2, 3, 4)) for f in encoded_frames[1:]]

    reasm = VideoReassembler()
    vp = VideoPipeline(tmp_path / "v", tmp_path / "p")

    # Simula stream UDP 6038:
    # (a) 2 P-frames órfãos iniciais antes do primeiro SPS/PPS -> NÃO deve dar crash nem AttributeError!
    for seq, pf in enumerate(pframes[:2], start=10):
        aus, _ = reasm.feed_datagram(bytes((seq, 0x80)) + pf)
        for au in aus:
            assert vp.feed_h264_access_unit(au) is True  # pede SPS/PPS

    # (b) SPS isolado no frame_seq=20 SEM bit 0x80 e imediatamente seguido por PPS no frame_seq=21 COM 0x80
    # (testa ausência de sobrescrita de `completed` no VideoReassembler!)
    aus1, _ = reasm.feed_datagram(bytes((20, 0x00)) + sps)
    for au in aus1:
        vp.feed_h264_access_unit(au)
    aus2, _ = reasm.feed_datagram(bytes((21, 0x80)) + pps)
    for au in aus2:
        vp.feed_h264_access_unit(au)
    assert vp.sps_count >= 1
    assert vp.pps_count >= 1

    # (c) IDR fragmentado no frame_seq=22 sem SPS/PPS no datagrama
    chunks = [idr[i : i + 1000] for i in range(0, len(idr), 1000)]
    for idx, ch in enumerate(chunks):
        b1 = (0x80 if idx == len(chunks) - 1 else 0x00) | idx
        aus, _ = reasm.feed_datagram(bytes((22, b1)) + ch)
        for au in aus:
            vp.feed_h264_access_unit(au)

    # (d) 7 P-frames subsequentes
    for fseq, pf in enumerate(pframes, start=23):
        aus, _ = reasm.feed_datagram(bytes((fseq, 0x80)) + pf)
        for au in aus:
            vp.feed_h264_access_unit(au)

    assert vp.idr_count >= 1
    assert vp.frames_decoded >= 7
    assert vp.decode_errors == 0
    _fid, jpeg = vp.get_latest_jpeg()
    assert jpeg is not None and jpeg[:3] == b"\xff\xd8\xff"
    assert vp.resolution == (640, 480)
