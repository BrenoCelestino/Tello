"""Extrai PNGs oficiais de software/tello.apk para tello-web/frontend/assets/tello/."""
from __future__ import annotations

import shutil
import zipfile
from pathlib import Path

ASSETS_TO_EXTRACT = [
    *[f"res/mipmap-xxhdpi-v4/imu_state{i}.png" for i in range(1, 7)],
    *[f"res/mipmap-xxhdpi-v4/imu_icon_step_{i:02d}.png" for i in range(1, 7)],
    "res/mipmap-xxhdpi-v4/calibrate_ok.png",
    "res/mipmap-xxhdpi-v4/bluetooth_connect_en.png",
    "res/mipmap-xxhdpi-v4/guide_howtoconnect.png",
    "assets/gamesir_icon_conn.png",
    "assets/gamesir_icon_disconn.png",
    "res/mipmap-xxhdpi-v4/meiguoshou_zuo.png",
    "res/mipmap-xxhdpi-v4/meiguoshou_you.png",
    "res/mipmap-xxhdpi-v4/meiguoshou_fast_zuo.png",
    "res/mipmap-xxhdpi-v4/meiguoshou_fast_you.png",
    "res/mipmap-xxhdpi-v4/ribenshou_zuo.png",
    "res/mipmap-xxhdpi-v4/ribenshou_you.png",
    "res/mipmap-xxhdpi-v4/ribenshou_fast_zuo.png",
    "res/mipmap-xxhdpi-v4/ribenshou_fast_you.png",
    *[f"res/mipmap-xxhdpi-v4/new_guide{i}.png" for i in range(1, 9)],
    "res/mipmap-xxhdpi-v4/pic_guide_mode_360_s.png",
    "res/mipmap-xxhdpi-v4/pic_guide_mode_bounce_s.png",
    "res/mipmap-xxhdpi-v4/pic_guide_mode_circle_s.png",
    "res/mipmap-xxhdpi-v4/pic_guide_mode_roll_s.png",
    "res/mipmap-xxhdpi-v4/pic_guide_mode_throw_go_s.png",
    "res/mipmap-xxhdpi-v4/pic_guide_mode_up_out_s.png",
]


def main() -> None:
    tello_web_dir = Path(__file__).resolve().parent.parent
    workspace_root = tello_web_dir.parent
    apk_path = workspace_root / "software" / "tello.apk"
    dest_dir = tello_web_dir / "frontend" / "assets" / "tello"
    dest_dir.mkdir(parents=True, exist_ok=True)

    if not apk_path.is_file():
        raise FileNotFoundError(f"APK não encontrado: {apk_path}")

    extracted = []
    missing = []
    with zipfile.ZipFile(apk_path, "r") as zf:
        available = set(zf.namelist())
        for entry in ASSETS_TO_EXTRACT:
            if entry not in available:
                missing.append(entry)
                continue
            target = dest_dir / Path(entry).name
            with zf.open(entry, "r") as src, target.open("wb") as dst:
                shutil.copyfileobj(src, dst)
            extracted.append((target.name, target.stat().st_size))

    print(f"Extraídos: {len(extracted)} arquivos para {dest_dir}")
    for name, size in extracted:
        print(f"  OK {name} ({size} bytes)")
    if missing:
        raise RuntimeError(f"Assets ausentes no APK: {missing}")


if __name__ == "__main__":
    main()
