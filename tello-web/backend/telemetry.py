"""Decodificadores de telemetria (`0x0056`), logs internos XOR (`0x1051`), calibração (`0x005B`) e fotos (`0x0062..64`)."""
from __future__ import annotations

from dataclasses import dataclass, field
import math
import struct

RECORD_TOF = 16
RECORD_MVO = 29
RECORD_GYRO = 1305
RECORD_CONTROL = 1306
RECORD_IMU_ATTI = 2048


@dataclass(slots=True)
class FlightData:
    height_dm: int = 0
    north_speed_dm_s: int = 0
    east_speed_dm_s: int = 0
    ground_speed_dm_s: int = 0
    fly_time_ds: int = 0
    imu_ok: bool = False
    pressure_ok: bool = False
    down_visual_ok: bool = False
    power_ok: bool = False
    battery_state_ok: bool = False
    gravity_ok: bool = False
    wind_warning: bool = False
    imu_calibration_state: int = 0
    battery_percentage: int = 0
    drone_battery_left: int = 0
    drone_fly_time_left_sec: int = 0
    em_sky: bool = False
    em_ground: bool = False
    em_open: bool = False
    drone_hover: bool = False
    outage_recording: bool = False
    battery_low: bool = False
    battery_lower: bool = False
    factory_mode: bool = False
    fly_mode: int = 0
    throw_fly_timer: int = 0
    camera_state: int = 0
    electrical_machinery_state: int = 0
    front_in: bool = False
    front_out: bool = False
    front_lsc: bool = False
    temperature_high: bool = False

    @property
    def height_meters(self) -> float:
        return self.height_dm / 10.0

    @property
    def speed_m_s(self) -> float:
        return math.hypot(self.north_speed_dm_s / 10.0, self.east_speed_dm_s / 10.0)

    @property
    def fly_time_seconds(self) -> int:
        return self.fly_time_ds // 10

    @property
    def is_flying(self) -> bool:
        return self.em_sky or self.height_dm > 0 or self.fly_mode in (6, 11, 12)

    def fly_mode_label(self) -> str:
        return {
            0: "PRONTO",
            1: "SOLO",
            6: "PAIRANDO",
            10: "POUSANDO",
            11: "DECOLANDO",
            12: "POUSANDO",
            24: "THROW & GO",
            32: "PALM LAND",
            34: "BOUNCE",
        }.get(self.fly_mode, f"MODO {self.fly_mode}")

    @classmethod
    def decode(cls, data: bytes) -> "FlightData | None":
        if len(data) < 24:
            return None
        height_dm, north, east, ground, fly_time = struct.unpack_from("<hhhhh", data, 0)
        b10 = data[10]
        imu_cal = data[11]
        bat_pct = data[12]
        bat_left, fly_left = struct.unpack_from("<hh", data, 13)
        b17 = data[17]
        fly_mode = data[18]
        throw_timer = data[19]
        cam_state = data[20]
        esc_state = data[21]
        b22 = data[22]
        b23 = data[23]
        return cls(
            height_dm=height_dm,
            north_speed_dm_s=north,
            east_speed_dm_s=east,
            ground_speed_dm_s=ground,
            fly_time_ds=fly_time,
            imu_ok=bool(b10 & 0x01),
            pressure_ok=bool((b10 >> 1) & 0x01),
            down_visual_ok=bool((b10 >> 2) & 0x01),
            power_ok=bool((b10 >> 3) & 0x01),
            battery_state_ok=bool((b10 >> 4) & 0x01),
            gravity_ok=bool((b10 >> 5) & 0x01),
            wind_warning=bool((b10 >> 7) & 0x01),
            imu_calibration_state=imu_cal,
            battery_percentage=bat_pct,
            drone_battery_left=bat_left,
            drone_fly_time_left_sec=fly_left,
            em_sky=bool(b17 & 0x01),
            em_ground=bool((b17 >> 1) & 0x01),
            em_open=bool((b17 >> 2) & 0x01),
            drone_hover=bool((b17 >> 3) & 0x01),
            outage_recording=bool((b17 >> 4) & 0x01),
            battery_low=bool((b17 >> 5) & 0x01),
            battery_lower=bool((b17 >> 6) & 0x01),
            factory_mode=bool((b17 >> 7) & 0x01),
            fly_mode=fly_mode,
            throw_fly_timer=throw_timer,
            camera_state=cam_state,
            electrical_machinery_state=esc_state,
            front_in=bool(b22 & 0x01),
            front_out=bool((b22 >> 1) & 0x01),
            front_lsc=bool((b22 >> 2) & 0x01),
            temperature_high=bool(b23 & 0x01),
        )

    def to_dict(self) -> dict:
        return {
            "heightDm": self.height_dm,
            "heightM": round(self.height_meters, 2),
            "northSpeedDmS": self.north_speed_dm_s,
            "eastSpeedDmS": self.east_speed_dm_s,
            "groundSpeedDmS": self.ground_speed_dm_s,
            "speedMs": round(self.speed_m_s, 2),
            "flyTimeSec": self.fly_time_seconds,
            "imuOk": self.imu_ok,
            "pressureOk": self.pressure_ok,
            "downVisualOk": self.down_visual_ok,
            "powerOk": self.power_ok,
            "batteryStateOk": self.battery_state_ok,
            "gravityOk": self.gravity_ok,
            "windWarning": self.wind_warning,
            "imuCalibrationState": self.imu_calibration_state,
            "batteryPercentage": self.battery_percentage,
            "droneBatteryLeft": self.drone_battery_left,
            "droneFlyTimeLeftSec": self.drone_fly_time_left_sec,
            "emSky": self.em_sky,
            "emGround": self.em_ground,
            "droneHover": self.drone_hover,
            "batteryLow": self.battery_low,
            "batteryLower": self.battery_lower,
            "flyMode": self.fly_mode,
            "flyModeLabel": self.fly_mode_label(),
            "cameraState": self.camera_state,
            "temperatureHigh": self.temperature_high,
            "isFlying": self.is_flying,
        }


@dataclass(slots=True)
class ImuTelemetry:
    tick: int = 0
    acc_x: float = 0.0
    acc_y: float = 0.0
    acc_z: float = -1.0
    gyro_x: float = 0.0
    gyro_y: float = 0.0
    gyro_z: float = 0.0
    roll_deg: float = 0.0
    pitch_deg: float = 0.0
    yaw_deg: float = 0.0
    mvo_vel_x: float = 0.0
    mvo_vel_y: float = 0.0
    mvo_vel_z: float = 0.0
    mvo_pos_x: float = 0.0
    mvo_pos_y: float = 0.0
    mvo_pos_z: float = 0.0
    tof_raw_distance: int = 0
    has_imu: bool = False
    has_mvo: bool = False

    def to_dict(self) -> dict:
        return {
            "tick": self.tick,
            "accX": round(self.acc_x, 3),
            "accY": round(self.acc_y, 3),
            "accZ": round(self.acc_z, 3),
            "gyroX": round(self.gyro_x, 3),
            "gyroY": round(self.gyro_y, 3),
            "gyroZ": round(self.gyro_z, 3),
            "rollDeg": round(self.roll_deg, 2),
            "pitchDeg": round(self.pitch_deg, 2),
            "yawDeg": round(self.yaw_deg, 2),
            "mvoVelX": round(self.mvo_vel_x, 2),
            "mvoVelY": round(self.mvo_vel_y, 2),
            "mvoVelZ": round(self.mvo_vel_z, 2),
            "mvoPosX": round(self.mvo_pos_x, 2),
            "mvoPosY": round(self.mvo_pos_y, 2),
            "mvoPosZ": round(self.mvo_pos_z, 2),
            "tofRawDistance": self.tof_raw_distance,
            "hasImu": self.has_imu,
            "hasMvo": self.has_mvo,
        }


@dataclass(slots=True)
class CalibrationStatus:
    step_mask: int
    progress: int

    @property
    def steps_done(self) -> int:
        return (self.step_mask & 0x3F).bit_count()

    @property
    def is_done(self) -> bool:
        return self.progress >= 100

    @classmethod
    def decode(cls, payload: bytes) -> "CalibrationStatus | None":
        if len(payload) < 4:
            return None
        return cls(step_mask=payload[1] & 0xFF, progress=payload[3] & 0xFF)

    def to_dict(self) -> dict:
        return {
            "stepMask": self.step_mask,
            "progress": self.progress,
            "stepsDone": self.steps_done,
            "isDone": self.is_done,
        }


def quaternion_to_euler_deg(q0: float, q1: float, q2: float, q3: float) -> tuple[float, float, float]:
    sinr_cosp = 2.0 * (q0 * q1 + q2 * q3)
    cosr_cosp = 1.0 - 2.0 * (q1 * q1 + q2 * q2)
    roll = math.degrees(math.atan2(sinr_cosp, cosr_cosp))

    sinp = max(-1.0, min(1.0, 2.0 * (q0 * q2 - q3 * q1)))
    pitch = math.degrees(math.asin(sinp))

    siny_cosp = 2.0 * (q0 * q3 + q1 * q2)
    cosy_cosp = 1.0 - 2.0 * (q2 * q2 + q3 * q3)
    yaw = math.degrees(math.atan2(siny_cosp, cosy_cosp))
    return roll, pitch, yaw


def parse_log_data(payload: bytes, current: ImuTelemetry) -> ImuTelemetry:
    """Decodifica payload `0x1051` (`LOG_DATA_MSG`) XORado com `tick[0]`."""
    if len(payload) < 13:
        return current
    pos = 1 if (payload[0] != 0x55 and payload[1] == 0x55) else 0
    updated = ImuTelemetry(
        tick=current.tick,
        acc_x=current.acc_x,
        acc_y=current.acc_y,
        acc_z=current.acc_z,
        gyro_x=current.gyro_x,
        gyro_y=current.gyro_y,
        gyro_z=current.gyro_z,
        roll_deg=current.roll_deg,
        pitch_deg=current.pitch_deg,
        yaw_deg=current.yaw_deg,
        mvo_vel_x=current.mvo_vel_x,
        mvo_vel_y=current.mvo_vel_y,
        mvo_vel_z=current.mvo_vel_z,
        mvo_pos_x=current.mvo_pos_x,
        mvo_pos_y=current.mvo_pos_y,
        mvo_pos_z=current.mvo_pos_z,
        tof_raw_distance=current.tof_raw_distance,
        has_imu=current.has_imu,
        has_mvo=current.has_mvo,
    )

    while pos + 12 <= len(payload):
        if payload[pos] != 0x55:
            break
        rec_total_len = payload[pos + 1] | (payload[pos + 2] << 8)
        if rec_total_len < 12 or pos + rec_total_len > len(payload):
            break
        rec_id = payload[pos + 4] | (payload[pos + 5] << 8)
        tick = struct.unpack_from("<I", payload, pos + 6)[0]
        xor_key = payload[pos + 6]
        rec_len = rec_total_len - 12
        if rec_len > 0:
            dec = bytes(b ^ xor_key for b in payload[pos + 10 : pos + 10 + rec_len])
            if rec_id == RECORD_IMU_ATTI and len(dec) >= 64:
                acc_x, acc_y, acc_z, gyro_x, gyro_y, gyro_z = struct.unpack_from("<ffffff", dec, 20)
                q0, q1, q2, q3 = struct.unpack_from("<ffff", dec, 48)
                roll, pitch, yaw = quaternion_to_euler_deg(q0, q1, q2, q3)
                updated.tick = tick
                updated.acc_x = acc_x
                updated.acc_y = acc_y
                updated.acc_z = acc_z
                updated.gyro_x = gyro_x
                updated.gyro_y = gyro_y
                updated.gyro_z = gyro_z
                updated.roll_deg = roll
                updated.pitch_deg = pitch
                updated.yaw_deg = yaw
                updated.has_imu = True
            elif rec_id == RECORD_MVO and len(dec) >= 20:
                vx, vy, vz = struct.unpack_from("<hhh", dec, 2)
                px, py, pz = struct.unpack_from("<fff", dec, 8)
                updated.mvo_vel_x = vx / 100.0
                updated.mvo_vel_y = vy / 100.0
                updated.mvo_vel_z = vz / 100.0
                updated.mvo_pos_x = px
                updated.mvo_pos_y = py
                updated.mvo_pos_z = pz
                updated.has_mvo = True
            elif rec_id == RECORD_TOF and len(dec) >= 2:
                updated.tof_raw_distance = struct.unpack_from("<h", dec, 0)[0]
        pos += rec_total_len
    return updated


@dataclass
class PhotoDownloadSession:
    file_id: int
    total_size: int
    buffer: bytearray = field(init=False)
    received_fragments: set[int] = field(default_factory=set)
    chunk_masks: dict[int, int] = field(default_factory=dict)
    bytes_received: int = 0

    def __post_init__(self) -> None:
        self.buffer = bytearray(max(0, self.total_size))

    def is_done(self) -> bool:
        return self.total_size > 0 and self.bytes_received >= self.total_size

    def data(self) -> bytes:
        return bytes(self.buffer)

    def on_fragment(self, chunk: int, fragment: int, size: int, payload: bytes, payload_offset: int) -> bool:
        if size <= 0 or payload_offset + size > len(payload):
            return False
        if fragment in self.received_fragments:
            return False
        self.received_fragments.add(fragment)

        dest_offset = fragment * 1024
        if dest_offset < len(self.buffer):
            copy_len = min(size, len(self.buffer) - dest_offset)
            self.buffer[dest_offset : dest_offset + copy_len] = payload[
                payload_offset : payload_offset + copy_len
            ]
        self.bytes_received += size

        old_mask = self.chunk_masks.get(chunk, 0)
        new_mask = old_mask | (1 << (fragment % 8))
        self.chunk_masks[chunk] = new_mask
        return new_mask == 0xFF and old_mask != 0xFF
