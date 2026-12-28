"""Testes ponta-a-ponta do Coletor Persistente de Logs (.pcap, .jsonl, .csv, ZIP, análise e CLI)."""
from __future__ import annotations

import io
import json
from pathlib import Path
import struct
import sys
import time
import zipfile

from fastapi.testclient import TestClient

ROOT = Path(__file__).resolve().parents[1]
if str(ROOT) not in sys.path:
    sys.path.insert(0, str(ROOT))

from backend.server import create_app
from scripts import coletor_logs_cli


def _make_t1d_report(lx: int = 512, ly: int = 512, rx: int = 512, ry: int = 512, b9: int = 0) -> bytes:
    buf = bytearray(20)
    buf[0], buf[1] = 0xA1, 0xC5
    buf[2] = (lx >> 2) & 0xFF
    buf[3] = ((lx & 0x03) << 6) | ((ly >> 4) & 0x3F)
    buf[4] = ((ly & 0x0F) << 4) | ((rx >> 6) & 0x0F)
    buf[5] = ((rx & 0x3F) << 2) | ((ry >> 8) & 0x03)
    buf[6] = ry & 0xFF
    buf[9] = b9 & 0xFF
    return bytes(buf)


def test_persistent_log_collector_capture_analysis_zip_and_cli(tmp_path: Path) -> None:
    logs_dir = tmp_path / "logs"
    app = create_app(logs_dir=logs_dir)

    with TestClient(app) as client:
        col_init = client.get("/api/logs/collector").json()
        sid = col_init["collector"]["sessionId"]
        assert sid and col_init["collector"]["active"] is True

        # 1. Conecta ao simulador e aguarda vídeo H.264 decodificado
        assert client.post("/api/connect", json={"mode": "simulator"}).status_code == 200
        deadline = time.monotonic() + 6.0
        st = {}
        while time.monotonic() < deadline:
            st = client.get("/api/status").json()
            if st["connectionState"] == "CONNECTED" and st["videoDebug"]["framesDecoded"] > 0:
                break
            time.sleep(0.1)
        assert st["connectionState"] == "CONNECTED"
        assert st["videoDebug"]["framesDecoded"] > 0

        # 2. Canal WebSocket + comandos + controle BLE + nota do operador + logs do cliente JS
        with client.websocket_connect("/ws/telemetry") as ws:
            snap = ws.receive_json()
            assert "logCollector" in snap

        assert client.post("/api/command", json={"action": "takeoff"}).status_code == 200
        assert client.post("/api/command", json={"action": "land"}).status_code == 200

        # Pacote BLE com botão A pressionado -> gera BLE_8651 + ação bounce (sem gravar JPEG extra)
        app.state.ctx.ble.inject_packet(_make_t1d_report(lx=760, ly=300, b9=0x01))
        app.state.ctx.ble.inject_packet(_make_t1d_report(lx=512, ly=512, b9=0x00))

        assert client.post("/api/logs/collector/note", json={"note": "Teste <script>xss</script> & voo estavel"}).status_code == 200
        assert (
            client.post(
                "/api/logs/client",
                json={"entries": [{"level": "WARN", "category": "UI", "title": "Aviso JS <teste>", "detail": "detalhe"}]},
            ).status_code
            == 200
        )
        time.sleep(0.35)  # garante amostra CSV 5Hz

        assert client.post("/api/disconnect").status_code == 200

        # 3. Análise posterior via API REST
        an_res = client.get(f"/api/logs/sessions/{sid}/analysis")
        assert an_res.status_code == 200
        analysis = an_res.json()
        counts = analysis["manifest"]["counts"]
        assert counts["txPackets"] > 0
        assert counts["rxPackets"] > 0
        assert counts["videoDatagramsRx"] > 0
        assert counts["videoFramesDecoded"] > 0
        assert counts["blePackets"] >= 1
        assert counts["telemetryRows"] >= 1
        assert counts["userNotes"] >= 1

        cmd_ids = {r["cmdId"] for r in analysis["commandStats"]}
        assert "0x0050" in cmd_ids  # STICK_CMD
        assert "0x0025" in cmd_ids  # VIDEO_START
        assert "0x0056" in cmd_ids  # FLIGHT_DATA
        assert analysis["videoFunnel"]["framesDecoded"] > 0
        assert any(d["code"] == "VIDEO_STREAM_OK" for d in analysis["diagnostics"])
        assert "Relatório Técnico de Sessão" in analysis["reportMarkdown"]

        # 4. Download do pacote .zip completo e validação do .pcap Wireshark + arquivos
        zip_res = client.get(f"/api/logs/sessions/{sid}/bundle.zip")
        assert zip_res.status_code == 200
        with zipfile.ZipFile(io.BytesIO(zip_res.content), mode="r") as zf:
            names = {Path(n).name for n in zf.namelist()}
            expected = {
                "manifest.json",
                "app_events.log",
                "app_events.jsonl",
                "comm_packets.jsonl",
                "comm_capture.pcap",
                "telemetry.csv",
                "RELATORIO_SESSAO.md",
            }
            assert expected.issubset(names)

            pcap_bytes = zf.read(f"{sid}/comm_capture.pcap")
            magic, v_maj, v_min, _z, _sf, snaplen, linktype = struct.unpack("<IHHiIII", pcap_bytes[:24])
            assert magic == 0xA1B2C3D4
            assert (v_maj, v_min) == (2, 4)
            assert snaplen == 65535
            assert linktype == 101  # LINKTYPE_RAW IPv4
            assert len(pcap_bytes) > 24 + 16 + 28
            _ts_s, _ts_u, incl_len, _orig_len = struct.unpack("<IIII", pcap_bytes[24:40])
            ip_pkt = pcap_bytes[40 : 40 + incl_len]
            assert ip_pkt[0] == 0x45 and ip_pkt[9] == 17  # IPv4 + UDP

            events_text = zf.read(f"{sid}/app_events.jsonl").decode("utf-8")
            assert "<script>xss</script>" in events_text

            packets_rows = [
                json.loads(line)
                for line in zf.read(f"{sid}/comm_packets.jsonl").decode("utf-8").splitlines()
                if line.strip()
            ]
            assert any(p["kind"] == "CONN_REQ" for p in packets_rows)
            assert any(p["kind"] == "CONN_ACK" for p in packets_rows)
            assert any(p["channel"] == "BLE_8651" for p in packets_rows)

        # 5. Arquivo individual e proteção contra path traversal
        md_res = client.get(f"/api/logs/sessions/{sid}/file/RELATORIO_SESSAO.md")
        assert md_res.status_code == 200
        assert client.get(f"/api/logs/sessions/{sid}/file/%2e%2e").status_code in (400, 404)
        assert client.get(f"/api/logs/sessions/{sid}/file/inexistente.txt").status_code == 404

        # 6. CLI offline list & analyze --zip (enquanto sessão pode estar gravando ou fechada)
        assert coletor_logs_cli.main(["--logs-dir", str(logs_dir), "list"]) == 0
        assert coletor_logs_cli.main(["--logs-dir", str(logs_dir), "analyze", sid, "--zip"]) == 0
        assert (logs_dir / f"{sid}.zip").is_file()

        # 7. Rotação para nova sessão e exclusão sem lock no Windows (inclusive sessão ativa)
        rot_res = client.post("/api/logs/collector/session/new", json={"label": "Segunda Sessão"})
        assert rot_res.status_code == 200
        sid2 = rot_res.json()["collector"]["sessionId"]
        assert sid2 != sid

        del1 = client.delete(f"/api/logs/sessions/{sid}")
        assert del1.status_code == 200
        assert not (logs_dir / sid).exists()

        del2 = client.delete(f"/api/logs/sessions/{sid2}")
        assert del2.status_code == 200
        assert not (logs_dir / sid2).exists()
