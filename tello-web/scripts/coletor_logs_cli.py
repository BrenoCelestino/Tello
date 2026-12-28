"""Utilitário CLI offline para listar, analisar, empacotar sessões e coletar diagnóstico de ambiente."""
from __future__ import annotations

import argparse
from datetime import datetime
import json
from pathlib import Path
import shutil
import subprocess
import sys

TELLO_WEB_ROOT = Path(__file__).resolve().parents[1]
if str(TELLO_WEB_ROOT) not in sys.path:
    sys.path.insert(0, str(TELLO_WEB_ROOT))

from backend.drone_client import list_network_interfaces
from backend.log_collector import TelloLogCollector

DEFAULT_LOGS_DIR = TELLO_WEB_ROOT / "media" / "logs"


def _fmt_size(size_bytes: int) -> str:
    if size_bytes >= 1048576:
        return f"{size_bytes / 1048576:.2f} MB"
    if size_bytes >= 1024:
        return f"{size_bytes / 1024:.1f} KB"
    return f"{size_bytes} B"


def cmd_list(logs_dir: Path) -> int:
    collector = TelloLogCollector(logs_dir=logs_dir, auto_start=False)
    try:
        sessions = collector.list_sessions()
        if not sessions:
            print(f"Nenhuma sessão encontrada em {logs_dir}")
            return 0
        print(f"Sessões em {logs_dir} ({len(sessions)}):")
        for idx, s in enumerate(sessions, start=1):
            c = s.get("counts") or {}
            env = s.get("environment") or {}
            print(
                f"  {idx}. {s['sessionId']} | {env.get('lastMode', '--')} | "
                f"{s.get('durationSec', 0)}s | TX={c.get('txPackets', 0)} RX={c.get('rxPackets', 0)} | "
                f"VidRX={c.get('videoDatagramsRx', 0)} Dec={c.get('videoFramesDecoded', 0)} | "
                f"Err={c.get('errors', 0)} | {_fmt_size(int(s.get('sizeBytes', 0)))}"
            )
        return 0
    finally:
        collector.shutdown()


def cmd_analyze(logs_dir: Path, session_id: str | None, make_zip: bool) -> int:
    collector = TelloLogCollector(logs_dir=logs_dir, auto_start=False)
    try:
        sessions = collector.list_sessions()
        target_id = session_id or (sessions[0]["sessionId"] if sessions else None)
        if not target_id:
            print(f"Nenhuma sessão encontrada em {logs_dir} para analisar.")
            return 1
        analysis = collector.analyze_session(target_id)
        print(analysis["reportMarkdown"])
        if make_zip:
            zip_name, zbytes = collector.build_session_zip_bytes(target_id)
            out_zip = logs_dir / zip_name
            out_zip.write_bytes(zbytes)
            print(f"Pacote ZIP salvo em: {out_zip} ({_fmt_size(len(zbytes))})")
        return 0
    finally:
        collector.shutdown()


def cmd_diag(logs_dir: Path) -> int:
    logs_dir.mkdir(parents=True, exist_ok=True)
    stamp = datetime.now().strftime("%Y%m%d_%H%M%S")
    out_dir = logs_dir / f"diag_ambiente_{stamp}"
    out_dir.mkdir(parents=True, exist_ok=True)

    ifaces = list_network_interfaces()
    fw_text = ""
    try:
        proc = subprocess.run(
            [
                "powershell",
                "-NoProfile",
                "-Command",
                "Get-NetConnectionProfile | Select-Object Name,InterfaceAlias,NetworkCategory,IPv4Connectivity | ConvertTo-Json -Compress; "
                "Get-NetFirewallApplicationFilter -ErrorAction SilentlyContinue | Where-Object { $_.Program -like '*python*' -or $_.Program -like '*Tello*' } | "
                "Select-Object Program,InstanceID | ConvertTo-Json -Compress",
            ],
            capture_output=True,
            text=True,
            timeout=5.0,
        )
        fw_text = proc.stdout.strip() or proc.stderr.strip()
    except Exception as exc:
        fw_text = f"Erro consultando perfil de rede/firewall: {exc}"

    adb_exe = shutil.which("adb")
    adb_log_saved = None
    if adb_exe:
        try:
            devs = subprocess.run([adb_exe, "devices"], capture_output=True, text=True, timeout=4.0)
            if "\tdevice" in devs.stdout:
                lc = subprocess.run(
                    [adb_exe, "logcat", "-d", "-s", "TelloModern:V", "AndroidRuntime:E"],
                    capture_output=True,
                    text=True,
                    encoding="utf-8",
                    errors="replace",
                    timeout=8.0,
                )
                adb_path = out_dir / "android_adb_logcat.txt"
                adb_path.write_text(lc.stdout, encoding="utf-8")
                adb_log_saved = str(adb_path)
        except Exception:
            pass

    payload = {
        "timestampIso": datetime.now().isoformat(timespec="seconds"),
        "interfaces": ifaces,
        "hasTelloSubnet": any(bool(i.get("isTelloSubnet")) for i in ifaces),
        "hasVpnOrWarp": any(bool(i.get("isVpnOrWarp")) for i in ifaces),
        "windowsNetFirewallRaw": fw_text,
        "adbLogcatFile": adb_log_saved,
    }
    diag_file = out_dir / "ambiente_diagnostico.json"
    diag_file.write_text(json.dumps(payload, indent=2, ensure_ascii=False), encoding="utf-8")

    print(f"Diagnóstico salvo em: {diag_file}")
    print(f"Sub-rede Tello (192.168.10.x): {'SIM' if payload['hasTelloSubnet'] else 'NÃO'}")
    print(f"VPN/Cloudflare WARP ativo: {'SIM (ATENÇÃO!)' if payload['hasVpnOrWarp'] else 'NÃO'}")
    for i in ifaces:
        tags = []
        if i.get("isTelloSubnet"):
            tags.append("TELLO")
        if i.get("isVpnOrWarp"):
            tags.append("VPN/WARP")
        tag_str = f" [{' '.join(tags)}]" if tags else ""
        print(f"  - {i.get('alias')} -> {i.get('ip')}{tag_str}")
    if adb_log_saved:
        print(f"Logcat Android capturado em: {adb_log_saved}")
    return 0


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Coletor e analisador offline de logs do Tello Studio PC")
    parser.add_argument("--logs-dir", type=Path, default=DEFAULT_LOGS_DIR, help="Diretório de sessões de log")
    sub = parser.add_subparsers(dest="cmd")

    sub.add_parser("list", help="Lista sessões gravadas")
    p_an = sub.add_parser("analyze", help="Analisa uma sessão (padrão: mais recente)")
    p_an.add_argument("session_id", nargs="?", default=None)
    p_an.add_argument("--zip", action="store_true", help="Exporta também pacote .zip no diretório de logs")
    sub.add_parser("diag", help="Coleta diagnóstico instantâneo de rede/VPN/Firewall/ADB no Windows")

    args = parser.parse_args(argv)
    if args.cmd == "list":
        return cmd_list(args.logs_dir)
    if args.cmd == "diag":
        return cmd_diag(args.logs_dir)
    if args.cmd == "analyze":
        return cmd_analyze(args.logs_dir, args.session_id, args.zip)

    # Padrão sem argumentos: lista + analisa última sessão (se houver) + coleta diagnóstico de ambiente
    cmd_list(args.logs_dir)
    col = TelloLogCollector(logs_dir=args.logs_dir, auto_start=False)
    sessions = col.list_sessions()
    col.shutdown()
    if sessions:
        print("\n--- Análise da sessão mais recente ---")
        cmd_analyze(args.logs_dir, sessions[0]["sessionId"], make_zip=False)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
