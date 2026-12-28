"""Command IDs, PacTypes e construtores do protocolo binário e SDK do Ryze/DJI Tello."""
from __future__ import annotations

from datetime import datetime
from enum import IntEnum

from .packet import build_packet

DRONE_DEFAULT_IP = "192.168.10.1"
DRONE_COMMAND_PORT = 8889
DEFAULT_VIDEO_PORT = 6038

# Packet types (byte [4])
PT_REQ_48 = 0x48
PT_ACK_50 = 0x50
PT_STREAM_60 = 0x60
PT_SET_68 = 0x68
PT_ACTION_70 = 0x70

# Command IDs (bytes [5..6] little-endian)
CMD_SSID_MSG = 0x0011
CMD_SSID_SET = 0x0012
CMD_SSID_PASS_MSG = 0x0013
CMD_SSID_PASS_SET = 0x0014
CMD_WIFI_REGION_MSG = 0x0015
CMD_WIFI_REGION_SET = 0x0016
CMD_WIFI_MSG = 0x001A

CMD_VIDEO_ENCODER_RATE = 0x0020
CMD_VIDEO_DYN_ADJ_RATE = 0x0021
CMD_EIS = 0x0024
CMD_VIDEO_START = 0x0025
CMD_VIDEO_RATE_QUERY = 0x0028

CMD_TAKE_PICTURE = 0x0030
CMD_VIDEO_MODE = 0x0031
CMD_VIDEO_RECORD = 0x0032
CMD_EXPOSURE = 0x0034
CMD_LIGHT_MSG = 0x0035
CMD_JPEG_QUALITY = 0x0037

CMD_ERROR_1 = 0x0043
CMD_ERROR_2 = 0x0044
CMD_VERSION = 0x0045
CMD_TIME = 0x0046
CMD_ACTIVATION_TIME = 0x0047
CMD_LOADER_VERSION = 0x0049

CMD_STICK = 0x0050
CMD_TAKEOFF = 0x0054
CMD_LAND = 0x0055
CMD_FLIGHT_DATA = 0x0056
CMD_ALT_LIMIT_SET = 0x0058
CMD_CALIBRATION_START = 0x005A
CMD_CALIBRATION_STATUS = 0x005B
CMD_FLIP = 0x005C
CMD_THROW_AND_GO = 0x005D
CMD_PALM_LAND = 0x005E

CMD_FILE_SIZE = 0x0062
CMD_FILE_DATA = 0x0063
CMD_FILE_COMPLETE = 0x0064

CMD_SMART_VIDEO = 0x0080
CMD_SMART_VIDEO_STATUS = 0x0081

CMD_LOG_HEADER = 0x1050
CMD_LOG_DATA = 0x1051
CMD_LOG_CONFIG = 0x1052
CMD_BOUNCE = 0x1053
CMD_CALIBRATE = 0x1054  # payload 0x00 = IMU, 0x01 = Center of Gravity (Gravity Calibration)
CMD_LOW_BAT_SET = 0x1055
CMD_ALT_LIMIT_QUERY = 0x1056
CMD_LOW_BAT_QUERY = 0x1057
CMD_ATT_LIMIT_SET = 0x1058
CMD_ATT_LIMIT_QUERY = 0x1059


class FlipDirection(IntEnum):
    FRONT = 0
    LEFT = 1
    BACK = 2
    RIGHT = 3
    FRONT_LEFT = 4
    BACK_LEFT = 5
    BACK_RIGHT = 6
    FRONT_RIGHT = 7


class VideoBitrate(IntEnum):
    AUTO = 0
    RATE_1M = 1
    RATE_1_5M = 2
    RATE_2M = 3
    RATE_3M = 4
    RATE_4M = 5


CMD_NAMES: dict[int, str] = {
    CMD_SSID_MSG: "SSID_MSG",
    CMD_SSID_SET: "SSID_SET",
    CMD_SSID_PASS_MSG: "SSID_PASS_MSG",
    CMD_SSID_PASS_SET: "SSID_PASS_SET",
    CMD_WIFI_REGION_MSG: "WIFI_REGION_MSG",
    CMD_WIFI_REGION_SET: "WIFI_REGION_SET",
    CMD_WIFI_MSG: "WIFI_MSG",
    CMD_VIDEO_ENCODER_RATE: "VIDEO_BITRATE",
    CMD_VIDEO_DYN_ADJ_RATE: "VIDEO_DYN_RATE",
    CMD_EIS: "EIS",
    CMD_VIDEO_START: "VIDEO_START",
    CMD_VIDEO_RATE_QUERY: "VIDEO_RATE_QUERY",
    CMD_TAKE_PICTURE: "TAKE_PICTURE",
    CMD_VIDEO_MODE: "VIDEO_MODE",
    CMD_VIDEO_RECORD: "VIDEO_RECORD",
    CMD_EXPOSURE: "EXPOSURE",
    CMD_LIGHT_MSG: "LIGHT_MSG",
    CMD_JPEG_QUALITY: "JPEG_QUALITY",
    CMD_ERROR_1: "ERROR_1",
    CMD_ERROR_2: "ERROR_2",
    CMD_VERSION: "VERSION",
    CMD_TIME: "TIME_SYNC",
    CMD_ACTIVATION_TIME: "ACTIVATION_TIME",
    CMD_LOADER_VERSION: "LOADER_VERSION",
    CMD_STICK: "STICK_CMD",
    CMD_TAKEOFF: "TAKEOFF",
    CMD_LAND: "LAND",
    CMD_FLIGHT_DATA: "FLIGHT_DATA",
    CMD_ALT_LIMIT_SET: "ALT_LIMIT_SET",
    CMD_CALIBRATION_START: "CALIBRATION_START",
    CMD_CALIBRATION_STATUS: "CALIBRATION_STATUS",
    CMD_FLIP: "FLIP",
    CMD_THROW_AND_GO: "THROW_AND_GO",
    CMD_PALM_LAND: "PALM_LAND",
    CMD_FILE_SIZE: "FILE_SIZE",
    CMD_FILE_DATA: "FILE_DATA",
    CMD_FILE_COMPLETE: "FILE_COMPLETE",
    CMD_SMART_VIDEO: "SMART_VIDEO",
    CMD_SMART_VIDEO_STATUS: "SMART_VIDEO_STATUS",
    CMD_LOG_HEADER: "LOG_HEADER",
    CMD_LOG_DATA: "LOG_DATA",
    CMD_LOG_CONFIG: "LOG_CONFIG",
    CMD_BOUNCE: "BOUNCE",
    CMD_CALIBRATE: "CALIBRATE_CMD",
    CMD_LOW_BAT_SET: "LOW_BAT_SET",
    CMD_ALT_LIMIT_QUERY: "ALT_LIMIT_QUERY",
    CMD_LOW_BAT_QUERY: "LOW_BAT_QUERY",
    CMD_ATT_LIMIT_SET: "ATT_LIMIT_SET",
    CMD_ATT_LIMIT_QUERY: "ATT_LIMIT_QUERY",
}


def cmd_name(cmd_id: int) -> str:
    return CMD_NAMES.get(cmd_id, f"CMD_0x{cmd_id:04X}")


def _clamp_axis(v: float) -> float:
    return max(-1.0, min(1.0, float(v)))


def build_conn_req(video_port: int = DEFAULT_VIDEO_PORT) -> bytes:
    return b"conn_req:" + bytes((video_port & 0xFF, (video_port >> 8) & 0xFF))


def build_stick_packet(
    roll: float,
    pitch: float,
    throttle: float,
    yaw: float,
    fast_mode: bool,
    now: datetime | None = None,
) -> bytes:
    """Empacota `0x0050` (STICK_CMD / 50 Hz): 4x11 bits + 1 bit fast_mode + timestamp 5B."""
    r = _clamp_axis(roll)
    p = _clamp_axis(pitch)
    t = _clamp_axis(throttle)
    y = _clamp_axis(yaw)

    axis1 = max(364, min(1684, 1024 + round(660.0 * r))) & 0x7FF
    axis2 = max(364, min(1684, 1024 + round(660.0 * p))) & 0x7FF
    axis3 = max(364, min(1684, 1024 + round(660.0 * t))) & 0x7FF
    axis4 = max(364, min(1684, 1024 + round(660.0 * y))) & 0x7FF
    axis5 = 1 if fast_mode else 0

    packed = (
        axis1
        | (axis2 << 11)
        | (axis3 << 22)
        | (axis4 << 33)
        | (axis5 << 44)
    )

    dt = now or datetime.now()
    ms = dt.microsecond // 1000
    payload = bytes(
        (
            packed & 0xFF,
            (packed >> 8) & 0xFF,
            (packed >> 16) & 0xFF,
            (packed >> 24) & 0xFF,
            (packed >> 32) & 0xFF,
            (packed >> 40) & 0xFF,
            dt.hour & 0xFF,
            dt.minute & 0xFF,
            dt.second & 0xFF,
            ms & 0xFF,
            (ms >> 8) & 0xFF,
        )
    )
    return build_packet(CMD_STICK, PT_STREAM_60, 0, payload)


def build_date_time_packet(seq_num: int, now: datetime | None = None) -> bytes:
    dt = now or datetime.now()
    ms = dt.microsecond // 1000
    ms_lo = ms & 0xFF
    ms_hi = (ms >> 8) & 0xFF
    payload = bytes(
        (
            0x00,
            dt.hour & 0xFF,
            (dt.hour >> 8) & 0xFF,
            dt.minute & 0xFF,
            (dt.minute >> 8) & 0xFF,
            dt.second & 0xFF,
            (dt.second >> 8) & 0xFF,
            ms_lo,
            0x00,
            ms_hi,
            0x00,
        )
    )
    return build_packet(CMD_TIME, PT_ACK_50, seq_num, payload)


def build_takeoff(seq_num: int) -> bytes:
    return build_packet(CMD_TAKEOFF, PT_SET_68, seq_num)


def build_land(seq_num: int, cancel: bool = False) -> bytes:
    return build_packet(CMD_LAND, PT_SET_68, seq_num, bytes((0x01 if cancel else 0x00,)))


def build_throw_and_go(seq_num: int) -> bytes:
    return build_packet(CMD_THROW_AND_GO, PT_REQ_48, seq_num, b"\x00")


def build_palm_land(seq_num: int) -> bytes:
    return build_packet(CMD_PALM_LAND, PT_SET_68, seq_num, b"\x00")


def build_bounce(seq_num: int, active: bool) -> bytes:
    return build_packet(CMD_BOUNCE, PT_SET_68, seq_num, bytes((0x30 if active else 0x31,)))


def build_flip(seq_num: int, direction: FlipDirection | int) -> bytes:
    return build_packet(CMD_FLIP, PT_ACTION_70, seq_num, bytes((int(direction) & 0xFF,)))


def build_start_video(seq_num: int = 0) -> bytes:
    """Pacote 0x0025 (pacType=0x60, seqNum=0 por padrão: cc 58 00 7c 60 25 00 00 00 6c 95)."""
    return build_packet(CMD_VIDEO_START, PT_STREAM_60, seq_num)


def build_set_video_bitrate(seq_num: int, bitrate: VideoBitrate | int) -> bytes:
    return build_packet(CMD_VIDEO_ENCODER_RATE, PT_SET_68, seq_num, bytes((int(bitrate) & 0xFF,)))


def build_set_video_mode(seq_num: int, zoom_169: bool) -> bytes:
    return build_packet(CMD_VIDEO_MODE, PT_SET_68, seq_num, bytes((0x01 if zoom_169 else 0x00,)))


def build_set_exposure(seq_num: int, level: int) -> bytes:
    clamped = max(0, min(2, int(level)))
    return build_packet(CMD_EXPOSURE, PT_REQ_48, seq_num, bytes((clamped,)))


def build_take_picture(seq_num: int) -> bytes:
    return build_packet(CMD_TAKE_PICTURE, PT_SET_68, seq_num)


def build_ack_log_header(seq_num: int, log_id: int) -> bytes:
    return build_packet(
        CMD_LOG_HEADER,
        PT_ACK_50,
        seq_num,
        bytes((0x00, log_id & 0xFF, (log_id >> 8) & 0xFF)),
    )


def build_set_alt_limit(seq_num: int, meters: int) -> bytes:
    clamped = max(2, min(30, int(meters)))
    return build_packet(CMD_ALT_LIMIT_SET, PT_SET_68, seq_num, bytes((clamped, 0x00)))


def build_query_alt_limit(seq_num: int) -> bytes:
    return build_packet(CMD_ALT_LIMIT_QUERY, PT_SET_68, seq_num)


def build_set_low_bat_threshold(seq_num: int, percent: int) -> bytes:
    clamped = max(10, min(50, int(percent)))
    return build_packet(CMD_LOW_BAT_SET, PT_SET_68, seq_num, bytes((clamped,)))


def build_query_low_bat_threshold(seq_num: int) -> bytes:
    return build_packet(CMD_LOW_BAT_QUERY, PT_SET_68, seq_num)


def build_query_version(seq_num: int) -> bytes:
    return build_packet(CMD_VERSION, PT_REQ_48, seq_num)


def build_calibrate_imu(seq_num: int) -> bytes:
    """Comando `0x1054` com payload `0x00` para iniciar calibração IMU de 6 eixos."""
    return build_packet(CMD_CALIBRATE, PT_SET_68, seq_num, b"\x00")


def build_calibrate_gravity(seq_num: int) -> bytes:
    """Comando `0x1054` com payload `0x01` para calibrar o Centro de Gravidade em hover."""
    return build_packet(CMD_CALIBRATE, PT_SET_68, seq_num, b"\x01")


def build_start_calibration(seq_num: int) -> bytes:
    return build_packet(CMD_CALIBRATION_START, PT_REQ_48, seq_num)


def build_query_calibration_status(seq_num: int) -> bytes:
    return build_packet(CMD_CALIBRATION_STATUS, PT_REQ_48, seq_num)


def build_file_data_ack(seq_num: int, complete: bool, file_id: int, chunk: int) -> bytes:
    payload = bytes(
        (
            0x01 if complete else 0x00,
            file_id & 0xFF,
            (file_id >> 8) & 0xFF,
            chunk & 0xFF,
            (chunk >> 8) & 0xFF,
            (chunk >> 16) & 0xFF,
            (chunk >> 24) & 0xFF,
        )
    )
    return build_packet(CMD_FILE_DATA, PT_ACK_50, seq_num, payload)


def build_file_complete_ack(seq_num: int, file_id: int, total_size: int) -> bytes:
    payload = bytes(
        (
            file_id & 0xFF,
            (file_id >> 8) & 0xFF,
            total_size & 0xFF,
            (total_size >> 8) & 0xFF,
            (total_size >> 16) & 0xFF,
            (total_size >> 24) & 0xFF,
        )
    )
    return build_packet(CMD_FILE_COMPLETE, PT_REQ_48, seq_num, payload)


def build_emergency() -> bytes:
    return b"emergency"


def build_text_command(command: str) -> bytes:
    return command.encode("ascii", errors="ignore")
