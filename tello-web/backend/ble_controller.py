"""Descoberta e comunicação BLE nativa com GameSir T1d (UUIDs 8650/8651) + perfil configurável."""
from __future__ import annotations

import asyncio
from dataclasses import dataclass, asdict
import json
from pathlib import Path
import time
from typing import Any, Callable

from bleak import BleakClient, BleakScanner

GAMESIR_SERVICE_UUID = "00008650-0000-1000-8000-00805f9b34fb"
GAMESIR_NOTIFY_UUID = "00008651-0000-1000-8000-00805f9b34fb"
GAMESIR_INFO_UUID = "0000865f-0000-1000-8000-00805f9b34fb"

DPAD_MAP: dict[int, tuple[str, ...]] = {
    1: ("up",),
    2: ("up", "right"),
    3: ("right",),
    4: ("down", "right"),
    5: ("down",),
    6: ("down", "left"),
    7: ("left",),
    8: ("up", "left"),
}

DEFAULT_BUTTON_MAP: dict[str, str] = {
    "R2+Y": "takeoff_or_land",
    "R2+B": "cancel_land",
    "R1": "photo",
    "L1": "toggle_recording",
    "L2_HOLD": "fast_mode_hold",
    "L2+up": "flip_front",
    "L2+down": "flip_back",
    "L2+left": "flip_left",
    "L2+right": "flip_right",
    "A": "bounce",
    "X": "toggle_video_aspect",
    "Y": "video_keyframe",
    "up": "exposure_up",
    "down": "exposure_down",
    "C1": "throw_and_go",
    "C2": "palm_land",
    "C1+C2+L1+R1": "emergency",
}


def default_profile() -> dict[str, Any]:
    return {
        "stickMode": "mode2",  # mode2 (DJI padrão), mode1, mode3
        "deadzone": 0.08,
        "expo": 0.25,
        "invert": {"roll": False, "pitch": False, "throttle": False, "yaw": False},
        "calibration": {
            "lxMin": 0, "lxCenter": 512, "lxMax": 1023,
            "lyMin": 0, "lyCenter": 512, "lyMax": 1023,
            "rxMin": 0, "rxCenter": 512, "rxMax": 1023,
            "ryMin": 0, "ryCenter": 512, "ryMax": 1023,
        },
        "buttonMap": dict(DEFAULT_BUTTON_MAP),
    }


@dataclass(slots=True)
class T1dParsedState:
    lx_raw: int
    ly_raw: int
    rx_raw: int
    ry_raw: int
    l2_raw: int
    r2_raw: int
    dpad_raw: int
    buttons: dict[str, bool]

    def to_dict(self) -> dict[str, Any]:
        return {
            "lxRaw": self.lx_raw,
            "lyRaw": self.ly_raw,
            "rxRaw": self.rx_raw,
            "ryRaw": self.ry_raw,
            "l2Raw": self.l2_raw,
            "r2Raw": self.r2_raw,
            "dpadRaw": self.dpad_raw,
            "buttons": dict(self.buttons),
        }


def parse_t1d_packet(data: bytes | bytearray) -> T1dParsedState | None:
    """Decodifica pacote BLE de 20 bytes do GameSir T1d (característica `0x8651`).

    - Ignora broadcasts de status periódicos `0xC9 0xC6` (~5s) para evitar saltos nos sticks.
    - Reports de entrada iniciam com `0xA1` (usualmente `0xA1 0xC5`) e contêm 4 eixos 10-bit
      em `data[2..6]`, gatilhos em `data[7..8]`, botões digitais em `data[9..10]` e D-Pad em `data[11]`.
    """
    if len(data) < 12:
        return None
    if data[0] == 0xC9 and data[1] == 0xC6:
        return None
    if data[0] != 0xA1:
        return None

    lx = ((data[2] & 0xFF) << 2) | ((data[3] & 0xFF) >> 6)
    ly = ((data[3] & 0x3F) << 4) | ((data[4] & 0xFF) >> 4)
    rx = ((data[4] & 0x0F) << 6) | ((data[5] & 0xFF) >> 2)
    ry = ((data[5] & 0x03) << 8) | (data[6] & 0xFF)

    l2_raw = data[7] & 0xFF
    r2_raw = data[8] & 0xFF
    b9 = data[9] & 0xFF
    b10 = data[10] & 0xFF
    dpad = data[11] & 0x0F
    dpad_dirs = DPAD_MAP.get(dpad, ())

    buttons = {
        "A": bool(b9 & 0x01),
        "B": bool(b9 & 0x02),
        "Menu": bool(b9 & 0x04),
        "X": bool(b9 & 0x08),
        "Y": bool(b9 & 0x10),
        "L1": bool(b9 & 0x40),
        "R1": bool(b9 & 0x80),
        "L2": bool(b10 & 0x01) or l2_raw > 140,
        "R2": bool(b10 & 0x02) or r2_raw > 140,
        "C1": bool(b10 & 0x04),
        "C2": bool(b10 & 0x08),
        "L3": bool(b10 & 0x20),
        "R3": bool(b10 & 0x40),
        "up": "up" in dpad_dirs,
        "down": "down" in dpad_dirs,
        "left": "left" in dpad_dirs,
        "right": "right" in dpad_dirs,
    }
    return T1dParsedState(
        lx_raw=lx,
        ly_raw=ly,
        rx_raw=rx,
        ry_raw=ry,
        l2_raw=l2_raw,
        r2_raw=r2_raw,
        dpad_raw=dpad,
        buttons=buttons,
    )


def normalize_axis(
    raw: int,
    min_v: int,
    center_v: int,
    max_v: int,
    deadzone: float,
    expo: float,
    invert: bool = False,
) -> float:
    """Normaliza eixo 10-bit usando centro/limites calibrados, zona morta e curva expo."""
    if raw >= center_v:
        span = max(1, max_v - center_v)
        val = (raw - center_v) / span
    else:
        span = max(1, center_v - min_v)
        val = (raw - center_v) / span
    val = max(-1.0, min(1.0, val))
    if invert:
        val = -val

    dz = max(0.0, min(0.45, deadzone))
    if abs(val) <= dz:
        return 0.0
    sign = 1.0 if val > 0 else -1.0
    scaled = (abs(val) - dz) / (1.0 - dz)
    ex = max(0.0, min(0.95, expo))
    curved = scaled * ((1.0 - ex) + ex * scaled * scaled)
    return max(-1.0, min(1.0, sign * curved))


def map_sticks_by_mode(
    lx: float, ly: float, rx: float, ry: float, mode: str
) -> tuple[float, float, float, float]:
    """Mapeia sticks normalizados `(lx, ly, rx, ry)` em `(roll, pitch, throttle, yaw)`."""
    if mode == "mode1":
        # Mode 1: Esquerda = Pitch/Yaw, Direita = Throttle/Roll
        return rx, ly, ry, lx
    if mode == "mode3":
        # Mode 3: Esquerda = Pitch/Roll, Direita = Throttle/Yaw
        return lx, ly, ry, rx
    # Mode 2 padrão DJI/Tello: Esquerda = Throttle(Y)/Yaw(X), Direita = Pitch(Y)/Roll(X)
    return rx, ry, ly, lx


class BleControllerManager:
    """Gerencia descoberta BLE (`bleak`), leitura do GameSir T1d, calibração e disparo de ações."""

    def __init__(
        self,
        profile_path: Path,
        on_sticks: Callable[[float, float, float, float, bool], None] | None = None,
        on_action: Callable[[str], None] | None = None,
        on_log: Callable[[str, str, str, str], None] | None = None,
        on_packet: Callable[[bytes, T1dParsedState, dict[str, float]], None] | None = None,
    ) -> None:
        self.profile_path = Path(profile_path)
        self.profile_path.parent.mkdir(parents=True, exist_ok=True)
        self._on_sticks = on_sticks
        self._on_action = on_action
        self._on_log = on_log
        self._on_packet = on_packet
        self._last_logged_axes: tuple[float, float, float, float] = (0.0, 0.0, 0.0, 0.0)

        self.profile: dict[str, Any] = self._load_profile()
        self.client: BleakClient | None = None
        self.connected = False
        self.device_name: str | None = None
        self.device_address: str | None = None
        self.connecting = False
        self.last_error: str | None = None
        self.packets_rx: int = 0
        self.last_packet_ts: float = 0.0
        self.pilot_enabled: bool = True

        self.latest_raw = T1dParsedState(512, 512, 512, 512, 0, 0, 0, {k: False for k in (
            "A", "B", "Menu", "X", "Y", "L1", "R1", "L2", "R2", "C1", "C2", "L3", "R3", "up", "down", "left", "right"
        )})
        self.latest_axes = {"roll": 0.0, "pitch": 0.0, "throttle": 0.0, "yaw": 0.0, "lx": 0.0, "ly": 0.0, "rx": 0.0, "ry": 0.0}
        self._prev_buttons: dict[str, bool] = dict(self.latest_raw.buttons)
        self._combo_consumed_r2: bool = False
        self._combo_consumed_l2: bool = False
        self._last_scan: list[dict[str, Any]] = []

    def _log(self, level: str, title: str, detail: str) -> None:
        if self._on_log is not None:
            self._on_log(level, "BLE", title, detail)

    def _load_profile(self) -> dict[str, Any]:
        base = default_profile()
        if self.profile_path.is_file():
            try:
                loaded = json.loads(self.profile_path.read_text(encoding="utf-8"))
                for key in ("stickMode", "deadzone", "expo"):
                    if key in loaded:
                        base[key] = loaded[key]
                if isinstance(loaded.get("invert"), dict):
                    base["invert"].update(loaded["invert"])
                if isinstance(loaded.get("calibration"), dict):
                    base["calibration"].update(loaded["calibration"])
                if isinstance(loaded.get("buttonMap"), dict):
                    base["buttonMap"].update(loaded["buttonMap"])
            except Exception:
                pass
        return base

    def save_profile(self, patch: dict[str, Any]) -> dict[str, Any]:
        for key in ("stickMode", "deadzone", "expo"):
            if key in patch:
                self.profile[key] = patch[key]
        if isinstance(patch.get("invert"), dict):
            self.profile["invert"].update(patch["invert"])
        if isinstance(patch.get("calibration"), dict):
            self.profile["calibration"].update(patch["calibration"])
        if isinstance(patch.get("buttonMap"), dict):
            self.profile["buttonMap"].update(patch["buttonMap"])
        self.profile_path.write_text(
            json.dumps(self.profile, indent=2, ensure_ascii=False),
            encoding="utf-8",
        )
        self._log("INFO", "Perfil do controle salvo", f"Modo={self.profile['stickMode']} Deadzone={self.profile['deadzone']}")
        return dict(self.profile)

    async def scan_devices(self, timeout: float = 4.5, show_all: bool = False) -> list[dict[str, Any]]:
        self._log("INFO", "Buscando controles Bluetooth BLE", f"Varredura de {timeout:.1f}s...")
        try:
            discovered = await BleakScanner.discover(timeout=timeout, return_adv=True)
        except Exception as exc:
            self.last_error = f"Falha no scanner Bluetooth: {exc}"
            self._log("ERROR", "Erro na busca BLE", str(exc))
            raise

        items: list[dict[str, Any]] = []
        for dev, adv in discovered.values():
            name = (dev.name or adv.local_name or "").strip()
            uuids = [u.lower() for u in (adv.service_uuids or [])]
            is_gamesir = (
                "gamesir" in name.lower()
                or "t1d" in name.lower()
                or GAMESIR_SERVICE_UUID in uuids
            )
            if not show_all and not is_gamesir and not name:
                continue
            if not show_all and not is_gamesir:
                continue
            items.append(
                {
                    "address": dev.address,
                    "name": name or f"Dispositivo BLE ({dev.address})",
                    "rssi": adv.rssi if adv.rssi is not None else -99,
                    "isGameSir": is_gamesir,
                    "serviceUuids": uuids,
                }
            )

        if not items and not show_all:
            # Fallback mostrando dispositivos BLE com nome caso T1d use nome customizado
            for dev, adv in discovered.values():
                name = (dev.name or adv.local_name or "").strip()
                if not name:
                    continue
                uuids = [u.lower() for u in (adv.service_uuids or [])]
                items.append(
                    {
                        "address": dev.address,
                        "name": name,
                        "rssi": adv.rssi if adv.rssi is not None else -99,
                        "isGameSir": "gamesir" in name.lower() or "t1d" in name.lower() or GAMESIR_SERVICE_UUID in uuids,
                        "serviceUuids": uuids,
                    }
                )

        items.sort(key=lambda d: (not d["isGameSir"], -(d["rssi"] or -999)))
        self._last_scan = items
        self._log("INFO", "Varredura BLE concluída", f"{len(items)} dispositivo(s) listado(s)")
        return items

    async def connect(self, address: str, name: str | None = None) -> dict[str, Any]:
        await self.disconnect()
        self.connecting = True
        self.last_error = None
        try:
            def _on_disconnected(_client: BleakClient) -> None:
                self.connected = False
                self._log("WARN", "Controle BLE desconectado", self.device_address or address)
                if self._on_sticks is not None and self.pilot_enabled:
                    self._on_sticks(0.0, 0.0, 0.0, 0.0, False)

            client = BleakClient(address, disconnected_callback=_on_disconnected, timeout=12.0)
            await client.connect()
            await client.start_notify(GAMESIR_NOTIFY_UUID, self._handle_notification)
            self.client = client
            self.connected = True
            self.device_address = address
            self.device_name = name or next(
                (d["name"] for d in self._last_scan if d["address"] == address),
                f"GameSir T1d ({address})",
            )
            self._log("INFO", "Controle GameSir T1d conectado", f"{self.device_name} [{address}]")
            return self.status()
        except Exception as exc:
            self.last_error = str(exc)
            self.connected = False
            self.client = None
            self._log("ERROR", "Falha ao conectar GameSir T1d BLE", str(exc))
            raise
        finally:
            self.connecting = False

    async def disconnect(self) -> dict[str, Any]:
        client = self.client
        self.client = None
        self.connected = False
        if client is not None:
            try:
                await client.stop_notify(GAMESIR_NOTIFY_UUID)
            except Exception:
                pass
            try:
                await client.disconnect()
            except Exception:
                pass
            self._log("INFO", "Controle BLE encerrado", self.device_name or "")
        return self.status()

    def _handle_notification(self, _sender: Any, data: bytearray) -> None:
        self.inject_packet(bytes(data))

    def inject_packet(self, data: bytes) -> bool:
        """Processa um pacote bruto BLE (real ou simulado para testes)."""
        parsed = parse_t1d_packet(data)
        if parsed is None:
            return False

        self.packets_rx += 1
        self.last_packet_ts = time.time()
        self.latest_raw = parsed

        cal = self.profile["calibration"]
        dz = float(self.profile.get("deadzone", 0.08))
        expo = float(self.profile.get("expo", 0.25))

        # No hardware T1d, LY e RY aumentam de cima (0) para baixo (1023), então invertemos Y para +1 = cima
        lx = normalize_axis(parsed.lx_raw, cal["lxMin"], cal["lxCenter"], cal["lxMax"], dz, expo, invert=False)
        ly = normalize_axis(parsed.ly_raw, cal["lyMin"], cal["lyCenter"], cal["lyMax"], dz, expo, invert=True)
        rx = normalize_axis(parsed.rx_raw, cal["rxMin"], cal["rxCenter"], cal["rxMax"], dz, expo, invert=False)
        ry = normalize_axis(parsed.ry_raw, cal["ryMin"], cal["ryCenter"], cal["ryMax"], dz, expo, invert=True)

        roll, pitch, throttle, yaw = map_sticks_by_mode(lx, ly, rx, ry, self.profile.get("stickMode", "mode2"))
        inv = self.profile.get("invert", {})
        if inv.get("roll"):
            roll = -roll
        if inv.get("pitch"):
            pitch = -pitch
        if inv.get("throttle"):
            throttle = -throttle
        if inv.get("yaw"):
            yaw = -yaw

        self.latest_axes = {
            "roll": round(roll, 4),
            "pitch": round(pitch, 4),
            "throttle": round(throttle, 4),
            "yaw": round(yaw, 4),
            "lx": round(lx, 4),
            "ly": round(ly, 4),
            "rx": round(rx, 4),
            "ry": round(ry, 4),
        }

        btn = parsed.buttons
        l2_down = btn.get("L2", False)
        r2_down = btn.get("R2", False)
        fast_hold = l2_down and not any(btn.get(d, False) for d in ("up", "down", "left", "right"))

        if self._on_sticks is not None and self.pilot_enabled:
            self._on_sticks(roll, pitch, throttle, yaw, fast_hold)

        any_edge = any(btn.get(k, False) != self._prev_buttons.get(k, False) for k in btn)
        cur_axes = (roll, pitch, throttle, yaw)
        axis_moved = any(abs(a - b) >= 0.02 for a, b in zip(cur_axes, self._last_logged_axes))
        if self._on_packet is not None and (any_edge or axis_moved):
            self._last_logged_axes = cur_axes
            self._on_packet(data, parsed, dict(self.latest_axes))

        self._dispatch_button_edges(btn, r2_down, l2_down)
        self._prev_buttons = dict(btn)
        return True

    def _dispatch_button_edges(self, btn: dict[str, bool], r2_down: bool, l2_down: bool) -> None:
        if not r2_down:
            self._combo_consumed_r2 = False
        if not l2_down:
            self._combo_consumed_l2 = False

        def rising(name: str) -> bool:
            return btn.get(name, False) and not self._prev_buttons.get(name, False)

        bmap: dict[str, str] = self.profile.get("buttonMap", DEFAULT_BUTTON_MAP)

        def trigger(combo_key: str, default_action: str | None = None) -> None:
            action = bmap.get(combo_key, default_action or "")
            if not action:
                return
            self._log("INFO", "Botão/Combo BLE acionado", f"{combo_key} -> {action}")
            if self._on_action:
                self._on_action(action)

        # Emergência imediata: C1 + C2 + L1 + R1
        if all(btn.get(k, False) for k in ("C1", "C2", "L1", "R1")) and not all(
            self._prev_buttons.get(k, False) for k in ("C1", "C2", "L1", "R1")
        ):
            trigger("C1+C2+L1+R1", "emergency")
            return

        # Combos com R2 (Decolar/Pousar, Cancelar pouso)
        if r2_down:
            for face in ("Y", "B", "A", "X"):
                combo = f"R2+{face}"
                if rising(face) and combo in bmap:
                    self._combo_consumed_r2 = True
                    trigger(combo)
                    return

        # Combos com L2 (Flips oficiais do diagrama GameSir T1d no APK)
        if l2_down:
            for d in ("up", "down", "left", "right"):
                combo = f"L2+{d}"
                if rising(d) and combo in bmap:
                    self._combo_consumed_l2 = True
                    trigger(combo)
                    return

        # Botões simples (quando não usados em combo ativo)
        for single in ("R1", "L1", "A", "X", "Y", "B", "C1", "C2", "up", "down", "left", "right"):
            if single == "Y" and r2_down:
                continue
            if single in ("up", "down", "left", "right") and l2_down:
                continue
            if rising(single) and single in bmap:
                trigger(single)

    def status(self) -> dict[str, Any]:
        return {
            "connected": self.connected,
            "connecting": self.connecting,
            "deviceName": self.device_name,
            "deviceAddress": self.device_address,
            "pilotEnabled": self.pilot_enabled,
            "packetsRx": self.packets_rx,
            "lastError": self.last_error,
            "raw": self.latest_raw.to_dict(),
            "axes": dict(self.latest_axes),
            "profile": dict(self.profile),
        }
