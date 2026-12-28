"""Servidor web FastAPI + WebSockets + API REST para controle do Ryze/DJI Tello pelo computador."""
from __future__ import annotations

import asyncio
from contextlib import asynccontextmanager
import logging
from pathlib import Path
import time
from typing import Any

from fastapi import FastAPI, HTTPException, Query, Request, Response, WebSocket, WebSocketDisconnect
from fastapi.responses import FileResponse, PlainTextResponse
from fastapi.staticfiles import StaticFiles
from pydantic import BaseModel

from .ble_controller import BleControllerManager
from .commands import DEFAULT_VIDEO_PORT, DRONE_COMMAND_PORT, DRONE_DEFAULT_IP
from .drone_client import DroneClient, TelloLogManager, list_network_interfaces
from .log_collector import TelloLogCollector, TelloPythonLogHandler
from .simulator import TelloSimulator

TELLO_WEB_ROOT = Path(__file__).resolve().parent.parent
FRONTEND_DIR = TELLO_WEB_ROOT / "frontend"
MEDIA_DIR = TELLO_WEB_ROOT / "media"
PHOTOS_DIR = MEDIA_DIR / "photos"
VIDEOS_DIR = MEDIA_DIR / "videos"
LOGS_DIR = MEDIA_DIR / "logs"
CONFIG_DIR = TELLO_WEB_ROOT / "config"


class AppContext:
    def __init__(self, logs_dir: Path | None = None) -> None:
        self.logs_dir = Path(logs_dir) if logs_dir is not None else LOGS_DIR
        for d in (PHOTOS_DIR, VIDEOS_DIR, self.logs_dir, CONFIG_DIR):
            d.mkdir(parents=True, exist_ok=True)
        self.log_collector = TelloLogCollector(logs_dir=self.logs_dir, auto_start=False)
        self.log_manager = TelloLogManager(collector=self.log_collector)
        self.drone = DroneClient(
            photos_dir=PHOTOS_DIR,
            videos_dir=VIDEOS_DIR,
            log_manager=self.log_manager,
        )
        self.simulator: TelloSimulator | None = None
        self.ble = BleControllerManager(
            profile_path=CONFIG_DIR / "controller_profile.json",
            on_sticks=self._on_controller_sticks,
            on_action=self.execute_action,
            on_log=self.log_manager.log,
            on_packet=self._on_ble_packet,
        )
        self.drone._ble_connected_provider = lambda: self.ble.connected
        self._py_log_handler = TelloPythonLogHandler(self.log_collector)

    def _on_controller_sticks(self, r: float, p: float, t: float, y: float, fast: bool) -> None:
        self.drone.set_sticks(r, p, t, y, fast_hold=fast)

    def _on_ble_packet(self, raw: bytes, parsed: Any, axes: dict[str, float]) -> None:
        pressed = ",".join(k for k, v in parsed.buttons.items() if v) or "axes"
        self.log_collector.record_comm_packet(
            direction="RX",
            channel="BLE_8651",
            data=raw,
            src_ip="127.0.0.2",
            src_port=8651,
            dst_ip="127.0.0.1",
            dst_port=8651,
            kind="BLE_REPORT",
            cmd_label="BLE_T1D",
            summary=f"btn=[{pressed}] R={axes['roll']:.2f} P={axes['pitch']:.2f} T={axes['throttle']:.2f} Y={axes['yaw']:.2f}",
        )

    def execute_action(self, action: str) -> dict[str, Any]:
        act = action.strip()
        if act == "takeoff":
            self.drone.takeoff()
        elif act == "land":
            self.drone.land(cancel=False)
        elif act == "cancel_land":
            self.drone.reset_sticks()
            self.drone.land(cancel=True)
        elif act == "takeoff_or_land":
            self.drone.takeoff_or_land()
        elif act == "emergency":
            self.drone.emergency()
        elif act == "throw_and_go":
            self.drone.throw_and_go()
        elif act == "palm_land":
            self.drone.palm_land()
        elif act == "bounce":
            self.drone.toggle_bounce()
        elif act == "photo":
            snap = self.drone.take_picture()
            return {"ok": True, "action": act, "photo": snap}
        elif act == "toggle_recording":
            if self.drone.video_pipeline.recording_status().get("active"):
                return {"ok": True, "action": act, "recording": self.drone.video_pipeline.stop_recording()}
            return {"ok": True, "action": act, "recording": self.drone.video_pipeline.start_recording()}
        elif act == "fast_mode":
            self.drone.toggle_fast_mode()
        elif act == "toggle_video_aspect":
            cur = self.drone.snapshot_dict()["videoZoom169"]
            self.drone.set_video_mode(not cur)
        elif act == "video_keyframe":
            self.drone.request_video_keyframe()
        elif act == "exposure_up":
            cur = self.drone.snapshot_dict()["exposureLevel"]
            self.drone.set_exposure(min(2, cur + 1))
        elif act == "exposure_down":
            cur = self.drone.snapshot_dict()["exposureLevel"]
            self.drone.set_exposure(max(0, cur - 1))
        elif act == "flip_front":
            self.drone.flip(0)
        elif act == "flip_left":
            self.drone.flip(1)
        elif act == "flip_back":
            self.drone.flip(2)
        elif act == "flip_right":
            self.drone.flip(3)
        else:
            raise ValueError(f"Ação desconhecida: {act}")
        return {"ok": True, "action": act}

    async def shutdown(self) -> None:
        await self.ble.disconnect()
        self.drone.disconnect()
        if self.simulator is not None:
            self.simulator.stop()
            self.simulator = None
        root_logger = logging.getLogger()
        if self._py_log_handler in root_logger.handlers:
            root_logger.removeHandler(self._py_log_handler)
        self.log_collector.shutdown()


# ---- Modelos Pydantic ----
class ConnectRequest(BaseModel):
    mode: str = "real"  # "real" | "simulator"
    host: str = DRONE_DEFAULT_IP
    commandPort: int = DRONE_COMMAND_PORT
    videoPort: int = DEFAULT_VIDEO_PORT
    bindIp: str = "auto"


class CommandRequest(BaseModel):
    action: str
    direction: int | None = None
    text: str | None = None


class SettingsRequest(BaseModel):
    bitrate: int | None = None
    videoZoom169: bool | None = None
    exposureLevel: int | None = None
    altLimitMeters: int | None = None
    lowBatThresholdPct: int | None = None
    verboseSticks: bool | None = None
    verboseTelemetry: bool | None = None


class BleConnectRequest(BaseModel):
    address: str
    name: str | None = None
    pilotEnabled: bool = True


class CollectorConfigRequest(BaseModel):
    enabled: bool | None = None
    capturePackets: bool | None = None
    captureRawSticks50Hz: bool | None = None
    captureRawVideoDatagrams: bool | None = None


class CollectorSessionRequest(BaseModel):
    label: str = ""


class CollectorNoteRequest(BaseModel):
    note: str


class ClientLogEntry(BaseModel):
    level: str = "INFO"
    category: str = "UI"
    title: str
    detail: str = ""


class ClientLogsBatchRequest(BaseModel):
    entries: list[ClientLogEntry]


def create_app(logs_dir: Path | None = None) -> FastAPI:
    ctx = AppContext(logs_dir=logs_dir)

    @asynccontextmanager
    async def lifespan(_app: FastAPI):
        root_logger = logging.getLogger()
        root_logger.addHandler(ctx._py_log_handler)
        if ctx.log_collector.get_config()["enabled"] and not ctx.log_collector.status_summary()["active"]:
            ctx.log_collector.start_new_session(
                label="Sessão Automática",
                interfaces=list_network_interfaces(),
            )
        try:
            yield
        finally:
            await ctx.shutdown()

    app = FastAPI(title="Tello Studio PC", version="1.0.0", lifespan=lifespan)
    app.state.ctx = ctx

    @app.middleware("http")
    async def log_http_requests(request: Request, call_next):
        t0 = time.monotonic()
        path = request.url.path
        method = request.method
        try:
            response = await call_next(request)
        except Exception as exc:
            dt_ms = round((time.monotonic() - t0) * 1000, 1)
            ctx.log_manager.log("ERROR", "HTTP", f"{method} {path} -> EXCEÇÃO", f"{dt_ms}ms | {exc}")
            raise
        dt_ms = round((time.monotonic() - t0) * 1000, 1)
        is_mut = method in ("POST", "PUT", "DELETE") and path != "/api/logs/client"
        if response.status_code >= 400 or is_mut:
            lvl = "ERROR" if response.status_code >= 500 else ("WARN" if response.status_code >= 400 else "INFO")
            ctx.log_manager.log(lvl, "HTTP", f"{method} {path} -> {response.status_code}", f"{dt_ms}ms")
        return response

    # ---- Status & Rede ----
    @app.get("/api/status")
    def get_status() -> dict[str, Any]:
        snap = ctx.drone.snapshot_dict()
        snap["ble"] = ctx.ble.status()
        snap["simulatorRunning"] = ctx.simulator is not None
        return snap

    @app.get("/api/network-interfaces")
    def get_network_interfaces() -> dict[str, Any]:
        return {"interfaces": list_network_interfaces()}

    @app.post("/api/connect")
    def post_connect(req: ConnectRequest) -> dict[str, Any]:
        if req.mode == "simulator":
            if ctx.simulator is None:
                ctx.simulator = TelloSimulator(host="127.0.0.1", port=0)
                sim_port = ctx.simulator.start()
            else:
                sim_port = ctx.simulator.port
            # Porta de vídeo aleatória (0) evita conflito em múltiplos ciclos ou outra instância
            return ctx.drone.connect(
                host="127.0.0.1",
                command_port=sim_port,
                video_port=0 if req.videoPort == DEFAULT_VIDEO_PORT else req.videoPort,
                bind_ip="127.0.0.1",
                mode="simulator",
            )
        return ctx.drone.connect(
            host=req.host,
            command_port=req.commandPort,
            video_port=req.videoPort,
            bind_ip=req.bindIp,
            mode="real",
        )

    @app.post("/api/disconnect")
    def post_disconnect() -> dict[str, Any]:
        res = ctx.drone.disconnect()
        if ctx.simulator is not None:
            ctx.simulator.stop()
            ctx.simulator = None
        return res

    # ---- Comandos & Configurações ----
    @app.post("/api/command")
    def post_command(req: CommandRequest) -> dict[str, Any]:
        if req.action == "flip":
            if req.direction is None:
                raise HTTPException(status_code=400, detail="direction obrigatório para flip")
            ctx.drone.flip(req.direction)
            return {"ok": True, "action": "flip", "direction": req.direction}
        if req.action == "sdk_text":
            if not req.text:
                raise HTTPException(status_code=400, detail="text obrigatório para sdk_text")
            ctx.drone.send_sdk_text(req.text)
            return {"ok": True, "action": "sdk_text", "text": req.text}
        try:
            return ctx.execute_action(req.action)
        except ValueError as exc:
            raise HTTPException(status_code=400, detail=str(exc))

    @app.post("/api/settings")
    def post_settings(req: SettingsRequest) -> dict[str, Any]:
        if req.bitrate is not None:
            ctx.drone.set_video_bitrate(req.bitrate)
        if req.videoZoom169 is not None:
            ctx.drone.set_video_mode(req.videoZoom169)
        if req.exposureLevel is not None:
            ctx.drone.set_exposure(req.exposureLevel)
        if req.altLimitMeters is not None:
            ctx.drone.set_alt_limit(req.altLimitMeters)
        if req.lowBatThresholdPct is not None:
            ctx.drone.set_low_bat_threshold(req.lowBatThresholdPct)
        if req.verboseSticks is not None:
            ctx.log_manager.log_verbose_sticks = req.verboseSticks
        if req.verboseTelemetry is not None:
            ctx.log_manager.log_verbose_telemetry = req.verboseTelemetry
        return {"ok": True, "status": ctx.drone.snapshot_dict()}

    # ---- Gravação de Câmera & Galeria ----
    @app.post("/api/recording/start")
    def post_rec_start() -> dict[str, Any]:
        return ctx.drone.video_pipeline.start_recording()

    @app.post("/api/recording/stop")
    def post_rec_stop() -> dict[str, Any]:
        return ctx.drone.video_pipeline.stop_recording()

    @app.post("/api/media/snapshot")
    def post_snapshot() -> dict[str, Any]:
        snap = ctx.drone.take_picture()
        return {"ok": True, "photo": snap}

    @app.get("/api/media/list")
    def get_media_list() -> dict[str, Any]:
        videos = sorted(
            [
                {
                    "filename": p.name,
                    "url": f"/media/videos/{p.name}",
                    "sizeBytes": p.stat().st_size,
                    "modifiedTs": int(p.stat().st_mtime * 1000),
                }
                for p in VIDEOS_DIR.glob("*.mp4")
            ],
            key=lambda x: x["modifiedTs"],
            reverse=True,
        )
        photos = sorted(
            [
                {
                    "filename": p.name,
                    "url": f"/media/photos/{p.name}",
                    "sizeBytes": p.stat().st_size,
                    "modifiedTs": int(p.stat().st_mtime * 1000),
                }
                for p in PHOTOS_DIR.glob("*.jpg")
            ],
            key=lambda x: x["modifiedTs"],
            reverse=True,
        )
        return {"videos": videos, "photos": photos}

    @app.delete("/api/media/{kind}/{filename}")
    def delete_media(kind: str, filename: str) -> dict[str, Any]:
        if kind not in ("videos", "photos"):
            raise HTTPException(status_code=400, detail="Tipo de mídia inválido")
        if filename != Path(filename).name or ".." in filename:
            raise HTTPException(status_code=400, detail="Nome de arquivo inválido")
        target = (VIDEOS_DIR if kind == "videos" else PHOTOS_DIR) / filename
        if not target.is_file():
            raise HTTPException(status_code=404, detail="Arquivo não encontrado")
        target.unlink()
        return {"ok": True}

    # ---- Calibrações ----
    @app.post("/api/calibration/imu/start")
    def post_cal_imu_start() -> dict[str, Any]:
        ctx.drone.start_imu_calibration()
        return {"ok": True, "status": ctx.drone.snapshot_dict()}

    @app.post("/api/calibration/imu/stop")
    def post_cal_imu_stop() -> dict[str, Any]:
        ctx.drone.stop_imu_calibration()
        return {"ok": True}

    @app.post("/api/calibration/gravity/start")
    def post_cal_gravity_start() -> dict[str, Any]:
        ctx.drone.start_gravity_calibration()
        return {"ok": True, "status": ctx.drone.snapshot_dict()}

    # ---- Controle Físico BLE (GameSir T1d) & Perfil ----
    @app.get("/api/ble/scan")
    async def get_ble_scan(
        timeout: float = Query(4.0, ge=1.0, le=12.0),
        showAll: bool = Query(False),
    ) -> dict[str, Any]:
        try:
            devices = await ctx.ble.scan_devices(timeout=timeout, show_all=showAll)
            return {"ok": True, "devices": devices}
        except Exception as exc:
            return {"ok": False, "devices": [], "error": str(exc)}

    @app.post("/api/ble/connect")
    async def post_ble_connect(req: BleConnectRequest) -> dict[str, Any]:
        ctx.ble.pilot_enabled = req.pilotEnabled
        try:
            st = await ctx.ble.connect(req.address, name=req.name)
            return {"ok": True, "ble": st}
        except Exception as exc:
            raise HTTPException(status_code=500, detail=str(exc))

    @app.post("/api/ble/disconnect")
    async def post_ble_disconnect() -> dict[str, Any]:
        return {"ok": True, "ble": await ctx.ble.disconnect()}

    @app.get("/api/controller/profile")
    def get_controller_profile() -> dict[str, Any]:
        return ctx.ble.profile

    @app.post("/api/controller/profile")
    def post_controller_profile(patch: dict[str, Any]) -> dict[str, Any]:
        return ctx.ble.save_profile(patch)

    # ---- Logs & Coletor Persistente ----
    @app.get("/api/logs")
    def get_logs(afterId: int = Query(0, ge=0), limit: int = Query(300, ge=1, le=2000)) -> dict[str, Any]:
        return {"logs": ctx.log_manager.list_logs(after_id=afterId, limit=limit)}

    @app.post("/api/logs/clear")
    def post_logs_clear() -> dict[str, Any]:
        ctx.log_manager.clear()
        return {"ok": True}

    @app.get("/api/logs/export.log")
    def get_logs_export() -> PlainTextResponse:
        return PlainTextResponse(
            ctx.log_manager.export_log_text(),
            headers={"Content-Disposition": 'attachment; filename="tello_logs.log"'},
        )

    @app.get("/api/logs/export.csv")
    def get_csv_export() -> PlainTextResponse:
        return PlainTextResponse(
            ctx.log_manager.export_csv_text(),
            media_type="text/csv; charset=utf-8",
            headers={"Content-Disposition": 'attachment; filename="tello_telemetry.csv"'},
        )

    @app.get("/api/logs/collector")
    def get_collector_status() -> dict[str, Any]:
        return {
            "collector": ctx.log_collector.status_summary(),
            "sessions": ctx.log_collector.list_sessions(),
        }

    @app.post("/api/logs/collector/config")
    def post_collector_config(req: CollectorConfigRequest) -> dict[str, Any]:
        cfg = ctx.log_collector.update_config(
            enabled=req.enabled,
            capture_packets=req.capturePackets,
            capture_raw_sticks_50hz=req.captureRawSticks50Hz,
            capture_raw_video_datagrams=req.captureRawVideoDatagrams,
        )
        return {"ok": True, "config": cfg, "collector": ctx.log_collector.status_summary()}

    @app.post("/api/logs/collector/session/new")
    def post_collector_new_session(req: CollectorSessionRequest) -> dict[str, Any]:
        st = ctx.log_collector.start_new_session(
            label=req.label,
            interfaces=list_network_interfaces(),
        )
        snap = ctx.drone.snapshot_dict()
        if snap["connectionState"] != "DISCONNECTED":
            ctx.log_collector.update_connection_meta(
                mode=snap["mode"],
                host=snap["host"],
                command_port=snap["commandPort"],
                video_port=snap["videoPort"],
                bind_ip=str(snap["bindIp"]),
                firmware_version=snap["firmwareVersion"],
            )
        return {"ok": True, "collector": st, "sessions": ctx.log_collector.list_sessions()}

    @app.post("/api/logs/collector/session/stop")
    def post_collector_stop_session() -> dict[str, Any]:
        st = ctx.log_collector.stop_session()
        return {"ok": True, "collector": st, "sessions": ctx.log_collector.list_sessions()}

    @app.post("/api/logs/collector/note")
    def post_collector_note(req: CollectorNoteRequest) -> dict[str, Any]:
        try:
            entry = ctx.log_collector.add_user_note(req.note, snapshot=ctx.drone.snapshot_dict())
            return {"ok": True, "entry": entry}
        except ValueError as exc:
            raise HTTPException(status_code=400, detail=str(exc))

    @app.post("/api/logs/client")
    def post_client_logs(req: ClientLogsBatchRequest) -> dict[str, Any]:
        accepted = 0
        for item in req.entries[:100]:
            lvl = item.level.upper() if item.level.upper() in ("DEBUG", "INFO", "WARN", "ERROR") else "INFO"
            cat = item.category.upper()[:8] or "UI"
            ctx.log_manager.log(lvl, cat, item.title[:200], item.detail[:1200])
            accepted += 1
        return {"ok": True, "accepted": accepted}

    @app.get("/api/logs/sessions")
    def get_log_sessions() -> dict[str, Any]:
        return {"sessions": ctx.log_collector.list_sessions()}

    @app.get("/api/logs/sessions/{session_id}/analysis")
    def get_session_analysis(session_id: str) -> dict[str, Any]:
        try:
            return ctx.log_collector.analyze_session(session_id)
        except ValueError as exc:
            raise HTTPException(status_code=400, detail=str(exc))
        except FileNotFoundError as exc:
            raise HTTPException(status_code=404, detail=str(exc))

    @app.get("/api/logs/sessions/{session_id}/bundle.zip")
    def get_session_zip(session_id: str) -> Response:
        try:
            zip_name, data = ctx.log_collector.build_session_zip_bytes(session_id)
        except ValueError as exc:
            raise HTTPException(status_code=400, detail=str(exc))
        except FileNotFoundError as exc:
            raise HTTPException(status_code=404, detail=str(exc))
        return Response(
            content=data,
            media_type="application/zip",
            headers={"Content-Disposition": f'attachment; filename="{zip_name}"'},
        )

    @app.get("/api/logs/sessions/{session_id}/file/{filename}")
    def get_session_file(session_id: str, filename: str) -> FileResponse:
        try:
            target = ctx.log_collector.get_session_file_path(session_id, filename)
        except ValueError as exc:
            raise HTTPException(status_code=400, detail=str(exc))
        except FileNotFoundError as exc:
            raise HTTPException(status_code=404, detail=str(exc))
        return FileResponse(target, filename=target.name)

    @app.delete("/api/logs/sessions/{session_id}")
    def delete_log_session(session_id: str) -> dict[str, Any]:
        try:
            ctx.log_collector.delete_session(session_id)
            return {"ok": True}
        except ValueError as exc:
            raise HTTPException(status_code=400, detail=str(exc))
        except FileNotFoundError as exc:
            raise HTTPException(status_code=404, detail=str(exc))

    # ---- WebSockets ----
    @app.websocket("/ws/telemetry")
    async def ws_telemetry(ws: WebSocket) -> None:
        await ws.accept()
        ctx.log_manager.log("INFO", "WS", "Cliente WebSocket /ws/telemetry conectado")
        last_log_id = 0

        async def _rx_loop() -> None:
            while True:
                msg = await ws.receive_json()
                mtype = msg.get("type")
                if mtype == "sticks":
                    ctx.drone.set_sticks(
                        msg.get("roll", 0.0),
                        msg.get("pitch", 0.0),
                        msg.get("throttle", 0.0),
                        msg.get("yaw", 0.0),
                        fast_hold=msg.get("fast"),
                    )
                elif mtype == "action":
                    action = str(msg.get("action", ""))
                    if action:
                        try:
                            ctx.execute_action(action)
                        except Exception as exc:
                            ctx.log_manager.log("WARN", "WS", f"Erro ação WS '{action}'", str(exc))

        rx_task = asyncio.create_task(_rx_loop())
        try:
            while True:
                snap = ctx.drone.snapshot_dict()
                snap["ble"] = ctx.ble.status()
                logs = ctx.log_manager.list_logs(after_id=last_log_id, limit=80)
                if logs:
                    last_log_id = logs[-1]["id"]
                snap["newLogs"] = logs
                await ws.send_json(snap)
                await asyncio.sleep(0.05)  # 20 Hz
        except (WebSocketDisconnect, asyncio.CancelledError):
            pass
        except Exception as exc:
            ctx.log_manager.log("WARN", "WS", "Erro /ws/telemetry", str(exc))
        finally:
            rx_task.cancel()
            try:
                await rx_task
            except Exception:
                pass
            ctx.log_manager.log("INFO", "WS", "Cliente WebSocket /ws/telemetry desconectado")

    @app.websocket("/ws/video")
    async def ws_video(ws: WebSocket) -> None:
        await ws.accept()
        ctx.log_manager.log("INFO", "WS", "Cliente WebSocket /ws/video conectado")
        last_frame_id = 0
        try:
            while True:
                fid, jpeg = await asyncio.to_thread(ctx.drone.video_pipeline.wait_next_jpeg, last_frame_id, 0.25)
                if jpeg is not None and fid != last_frame_id:
                    last_frame_id = fid
                    await ws.send_bytes(jpeg)
                else:
                    await asyncio.sleep(0.01)
        except (WebSocketDisconnect, asyncio.CancelledError):
            pass
        except Exception as exc:
            ctx.log_manager.log("WARN", "WS", "Erro /ws/video", str(exc))
        finally:
            ctx.log_manager.log("INFO", "WS", "Cliente WebSocket /ws/video desconectado")

    @app.get("/api/video/latest.jpg")
    def get_latest_video_frame() -> Response:
        _fid, jpeg = ctx.drone.video_pipeline.get_latest_jpeg()
        if jpeg is None:
            return Response(status_code=204, headers={"Cache-Control": "no-store"})
        return Response(content=jpeg, media_type="image/jpeg", headers={"Cache-Control": "no-store"})

    # ---- Arquivos estáticos & SPA ----
    app.mount("/assets", StaticFiles(directory=str(FRONTEND_DIR / "assets")), name="assets")
    app.mount("/media", StaticFiles(directory=str(MEDIA_DIR)), name="media")
    app.mount("/js", StaticFiles(directory=str(FRONTEND_DIR / "js")), name="js")

    @app.get("/styles.css")
    def get_styles() -> FileResponse:
        return FileResponse(FRONTEND_DIR / "styles.css", media_type="text/css")

    @app.get("/")
    def get_index() -> FileResponse:
        return FileResponse(FRONTEND_DIR / "index.html", media_type="text/html")

    return app


app = create_app()
