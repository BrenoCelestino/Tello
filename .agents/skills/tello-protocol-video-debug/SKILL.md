---
name: tello-protocol-video-debug
description: >-
  Use when modifying, debugging, or testing the Ryze/DJI Tello PC web controller
  (`tello-web/`), H.264 UDP video streaming on port 6038, binary UDP control protocol
  on port 8889, GameSir T1d BLE (`bleak`), Windows Wi-Fi/VPN UDP capture issues, or the
  persistent log collector and PCAP exporter.
---

# Ryze/DJI Tello PC Protocol, Video H.264, BLE & Log Collector Runbook

## 1. H.264 UDP `:6038` Video Pipeline Quirks (Physical Drone vs. Defaults)

1. **`CMD_VIDEO_START` (`0x0025`) packet:** Must use `pacType = 0x60` and `seqNum = 0` (`cc 58 00 7c 60 25 00 00 00 6c 95`). Poll every `0.5s` while `frames_decoded == 0` and rate-limit keyframe requests to `>= 0.3s` on packet loss or orphan P-frames.
2. **Separate NAL datagrams:** Real Tello hardware sends `SPS` (NAL `7`), `PPS` (NAL `8`), and `IDR` (NAL `5`) in distinct `frame_seq` UDP datagrams without repeating `SPS`/`PPS` inside `IDR`, and often starts with orphan P-frames:
   - `VideoReassembler.feed_datagram()` must return `list[bytes]` (not a single buffer, or a flushed `SPS` gets overwritten when `PPS` immediately sets `is_last = True`), and must mask fragment numbers with `& 0x7F`.
   - Split Access Units into Annex-B NALs (`split_annexb_nals`), cache `_last_sps` / `_last_pps`, do not pass standalone `SPS`/`PPS` packets into `decode()`, drop pre-sync orphan P-frames cleanly, and prepend `SPS + PPS` ahead of `IDR` or after config changes.
3. **PyAV >= 14 / 19 compatibility:** Catch **`av.FFmpegError`** (never `av.AVError`, which raises `AttributeError`) and set `codec_ctx.thread_type = "SLICE"` instead of `"AUTO"` to avoid multi-frame buffering latency.
4. **Canvas fallback:** Serve `GET /api/video/latest.jpg` (`200` JPEG or `204`, `Cache-Control: no-store`) as an automatic HTTP fallback when `/ws/video` stalls, and expose live `videoDebug` (`datagramsRx`, `spsCount`, `ppsCount`, `idrCount`, `framesDecoded`, `decodeErrors`).

## 2. Windows Network, VPN/WARP & Firewall Diagnosis

- Even when `:8889` (`conn_ack:`) succeeds, an active **Cloudflare WARP (`172.16.0.2/32`)** or VPN interface commonly blocks/intercepts inbound UDP `:6038`.
- Flag `172.16.*` / `warp` interfaces (`isVpnOrWarp`), bind `video_sock` on `("", video_port)` with `SO_REUSEADDR` in `auto` mode, send a wake datagram toward the drone in `real` mode, and check `#video-diag-line` / `coletor_logs_cli.py diag`.

## 3. GameSir T1d BLE (`0x8650` / `0x8651`)

- Connect directly with `bleak` GATT notifications (do **not** pair in Windows Bluetooth Settings).
- Discard `0xC9 0xC6` periodic status broadcasts (~5s); parse only `0xA1` reports (`20B`) with 10-bit packed sticks and inverted `LY`/`RY` (`0` = up, `1023` = down).

## 4. Windows-Safe Persistent Log Collector & Tests

- Keep all open files (`.log`, `.jsonl`, `.csv`, PCAP `LINKTYPE_RAW = 101`) inside one dedicated writer thread (`TelloLogCollectorWriter`) and synchronize `STOP` / `FLUSH` via `threading.Event` before `zipfile` export or `shutil.rmtree()` to prevent `PermissionError` (`WinError 32`).
- Test path traversal guards on `TestClient` with URL-encoded `/%2e%2e` (literal `/../` is normalized client-side by `httpx` before reaching the handler).
- **Mandatory check after edits:**
  ```powershell
  $ErrorActionPreference = 'Stop'; . .\scripts\env.ps1
  Get-ChildItem C:\Users\breno\Desktop\Tello\tello-web\frontend\js\*.js | ForEach-Object { node --check $_.FullName }
  python -m pytest C:\Users\breno\Desktop\Tello\tello-web\tests -v
  ```
