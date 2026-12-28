"""Testes integrados ponta-a-ponta do servidor web Tello (UI, Simulador UDP, H.264->MP4, BLE, Calibração e Logs)."""
from __future__ import annotations

from pathlib import Path
import struct
import sys
import time

import av
from fastapi.testclient import TestClient

ROOT = Path(__file__).resolve().parents[1]
if str(ROOT) not in sys.path:
    sys.path.insert(0, str(ROOT))

from backend.server import create_app


def _make_t1d_report(lx: int = 512, ly: int = 512, rx: int = 512, ry: int = 512, r2: int = 0, b9: int = 0, b10: int = 0) -> bytes:
    buf = bytearray(20)
    buf[0], buf[1] = 0xA1, 0xC5
    buf[2] = (lx >> 2) & 0xFF
    buf[3] = ((lx & 0x03) << 6) | ((ly >> 4) & 0x3F)
    buf[4] = ((ly & 0x0F) << 4) | ((rx >> 6) & 0x0F)
    buf[5] = ((rx & 0x3F) << 2) | ((ry >> 8) & 0x03)
    buf[6] = ry & 0xFF
    buf[8] = r2 & 0xFF
    buf[9] = b9 & 0xFF
    buf[10] = b10 & 0xFF
    return bytes(buf)


def test_static_assets_and_images_served(tmp_path: Path) -> None:
    app = create_app(logs_dir=tmp_path / "logs")
    with TestClient(app) as client:
        for path in (
            "/",
            "/styles.css",
            "/js/app.js",
            "/js/controller.js",
            "/js/calibration.js",
            "/js/media_logs.js",
            "/assets/tello/imu_state1.png",
            "/assets/tello/imu_state6.png",
            "/assets/tello/imu_icon_step_01.png",
            "/assets/tello/imu_icon_step_06.png",
            "/assets/tello/bluetooth_connect_en.png",
            "/assets/tello/calibrate_ok.png",
            "/assets/diagrams/tello_props.svg",
            "/assets/diagrams/tello_cog_hover.svg",
        ):
            r = client.get(path)
            assert r.status_code == 200, f"Falha ao servir {path}: {r.status_code}"


def test_full_cockpit_simulator_video_mp4_calibration_ble_e2e(tmp_path: Path) -> None:
    app = create_app(logs_dir=tmp_path / "logs")
    videos_dir = ROOT / "media" / "videos"
    photos_dir = ROOT / "media" / "photos"
    created_files: list[Path] = []

    with TestClient(app) as client:
        try:
            # 1. Conectar ao Simulador PC
            r = client.post("/api/connect", json={"mode": "simulator"})
            assert r.status_code == 200

            deadline = time.monotonic() + 6.0
            status = {}
            while time.monotonic() < deadline:
                status = client.get("/api/status").json()
                if (
                    status["connectionState"] == "CONNECTED"
                    and status["firmwareVersion"] == "01.04.92.01-SIM"
                    and status["flightData"]["batteryPercentage"] > 0
                ):
                    break
                time.sleep(0.1)

            assert status["connectionState"] == "CONNECTED"
            assert status["flightData"]["batteryPercentage"] == 86
            assert status["wifiSignal"] > 0

            # 2. WebSocket de vídeo entregando quadros JPEG decodificados do H.264 ao vivo + fallback HTTP
            with client.websocket_connect("/ws/video") as vid_ws:
                jpeg_frame = vid_ws.receive_bytes()
                assert jpeg_frame[:3] == b"\xff\xd8\xff"

            http_frame = client.get("/api/video/latest.jpg")
            assert http_frame.status_code == 200
            assert http_frame.content[:3] == b"\xff\xd8\xff"
            st_vid = client.get("/api/status").json()
            assert st_vid["videoDebug"]["framesDecoded"] > 0
            assert st_vid["videoDebug"]["spsCount"] > 0
            assert st_vid["videoDebug"]["ppsCount"] > 0

            # 3. WebSocket de telemetria + sticks vindos do frontend
            with client.websocket_connect("/ws/telemetry") as tlm_ws:
                tlm_ws.send_json({"type": "sticks", "roll": 0.25, "pitch": 0.0, "throttle": 0.5, "yaw": 0.0, "fast": False})
                payload = tlm_ws.receive_json()
                assert payload["connectionState"] == "CONNECTED"
                assert "ble" in payload

            # 4. Gravação real MP4 da câmera e validação com PyAV
            rec_start = client.post("/api/recording/start").json()
            assert rec_start["active"] is True
            rec_name = rec_start["filename"]
            created_files.append(videos_dir / rec_name)

            time.sleep(1.3)
            rec_stop = client.post("/api/recording/stop").json()
            assert rec_stop["active"] is False
            assert rec_stop["sizeBytes"] > 1000
            assert rec_stop["frames"] >= 5

            mp4_path = videos_dir / rec_name
            assert mp4_path.is_file()
            with av.open(str(mp4_path), mode="r") as container:
                vstream = container.streams.video[0]
                assert vstream.width == 640
                assert vstream.height == 480
                decoded = sum(1 for _ in container.decode(video=0))
                assert decoded >= 5

            # 5. Foto instantânea
            snap_res = client.post("/api/media/snapshot").json()
            assert snap_res["photo"] is not None
            photo_name = snap_res["photo"]["filename"]
            created_files.append(photos_dir / photo_name)
            assert (photos_dir / photo_name).is_file()

            # 6. Calibração IMU (6 passos) & Calibração de Centro de Gravidade (CoG)
            assert client.post("/api/calibration/imu/start").status_code == 200
            cal_deadline = time.monotonic() + 4.0
            cal_ok = False
            while time.monotonic() < cal_deadline:
                st = client.get("/api/status").json()
                cs = st.get("calibrationStatus")
                if cs and cs["stepsDone"] >= 2:
                    cal_ok = True
                    break
                time.sleep(0.15)
            assert cal_ok

            grav_res = client.post("/api/calibration/gravity/start").json()
            assert grav_res["ok"] is True
            assert grav_res["status"]["gravityCalibrationRemainingSec"] > 10.0

            # 7. Simular controle físico GameSir T1d BLE injetando pacote no BleControllerManager
            app.state.ctx.ble.inject_packet(_make_t1d_report(lx=1000, ly=100, rx=900, ry=200, r2=255, b9=0x10, b10=0x02))
            fly_deadline = time.monotonic() + 2.0
            st_after_ble = client.get("/api/status").json()
            assert st_after_ble["sticks"]["throttle"] > 0.5
            assert st_after_ble["sticks"]["roll"] > 0.5
            while time.monotonic() < fly_deadline and not st_after_ble["flightData"]["isFlying"]:
                time.sleep(0.08)
                st_after_ble = client.get("/api/status").json()
            assert st_after_ble["flightData"]["isFlying"] is True

            # 8. Exportação de logs (.log e .csv) e galeria + remoção limpa dos arquivos de teste
            log_txt = client.get("/api/logs/export.log")
            csv_txt = client.get("/api/logs/export.csv")
            assert log_txt.status_code == 200 and "Handshake conn_ack" in log_txt.text
            assert csv_txt.status_code == 200 and "battery_pct,wifi_pct" in csv_txt.text

            media_list = client.get("/api/media/list").json()
            assert any(v["filename"] == rec_name for v in media_list["videos"])
            assert any(p["filename"] == photo_name for p in media_list["photos"])

            assert client.delete(f"/api/media/videos/{rec_name}").status_code == 200
            assert client.delete(f"/api/media/photos/{photo_name}").status_code == 200

            assert client.post("/api/disconnect").json()["connectionState"] == "DISCONNECTED"
        finally:
            for fp in created_files:
                if fp.exists():
                    fp.unlink()
