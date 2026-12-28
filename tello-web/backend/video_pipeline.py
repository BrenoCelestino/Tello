"""Pipeline de vídeo H.264 UDP (:6038): remontagem, decodificação PyAV, stream JPEG, gravação MP4 e snapshots."""
from __future__ import annotations

from dataclasses import dataclass
from datetime import datetime
from fractions import Fraction
import io
from pathlib import Path
import threading
import time
from typing import Callable

import av
from PIL import Image


@dataclass(slots=True)
class VideoStats:
    fps: int = 0
    kbps: int = 0
    packet_loss: int = 0
    width: int = 0
    height: int = 0
    frames_decoded: int = 0


def split_annexb_nals(data: bytes) -> list[tuple[int, bytes]]:
    """Extrai NAL units H.264 Annex-B (start codes 3B ou 4B), normalizando cada NAL com prefixo 4B."""
    starts: list[tuple[int, int]] = []
    i = 0
    n = len(data)
    while i + 2 < n:
        if data[i] == 0 and data[i + 1] == 0:
            if i + 3 < n and data[i + 2] == 0 and data[i + 3] == 1:
                starts.append((i, 4))
                i += 4
                continue
            if data[i + 2] == 1:
                starts.append((i, 3))
                i += 3
                continue
        i += 1

    if not starts:
        return []

    result: list[tuple[int, bytes]] = []
    for idx, (pos, sc_len) in enumerate(starts):
        end = starts[idx + 1][0] if idx + 1 < len(starts) else n
        body = data[pos + sc_len : end]
        if not body:
            continue
        nal_type = body[0] & 0x1F
        result.append((nal_type, b"\x00\x00\x00\x01" + body))
    return result


class VideoReassembler:
    """Remontador de quadros H.264 fragmentados da porta UDP 6038."""

    def __init__(self) -> None:
        self._current_frame_seq: int = -1
        self._expected_frag: int = 0
        self._corrupted: bool = False
        self._buffer = bytearray()
        self._stats_start = time.monotonic()
        self._frames_in_window = 0
        self._bytes_in_window = 0
        self._loss_in_window = 0
        self.fps = 0
        self.kbps = 0
        self.packet_loss = 0
        self.datagrams_rx = 0
        self.bytes_rx_total = 0

    def reset(self) -> None:
        self._current_frame_seq = -1
        self._expected_frag = 0
        self._corrupted = False
        self._buffer.clear()
        self._stats_start = time.monotonic()
        self._frames_in_window = 0
        self._bytes_in_window = 0
        self._loss_in_window = 0
        self.fps = 0
        self.kbps = 0
        self.packet_loss = 0
        self.datagrams_rx = 0
        self.bytes_rx_total = 0

    def feed_datagram(self, data: bytes) -> tuple[list[bytes], bool]:
        """Processa um datagrama UDP. Retorna `(lista_aus_completas, need_keyframe)`."""
        if len(data) <= 2:
            return [], False

        self.datagrams_rx += 1
        self.bytes_rx_total += len(data)
        self._bytes_in_window += len(data)
        frame_seq = data[0] & 0xFF
        b1 = data[1] & 0xFF
        frag_seq = b1 & 0x7F
        is_last = (b1 & 0x80) != 0

        completed_list: list[bytes] = []
        if frame_seq != self._current_frame_seq:
            if len(self._buffer) > 4 and not self._corrupted:
                completed_list.append(bytes(self._buffer))
                self._frames_in_window += 1
            self._buffer.clear()
            self._current_frame_seq = frame_seq
            self._expected_frag = 0
            self._corrupted = False

        if frag_seq != (self._expected_frag & 0x7F):
            self._loss_in_window += 1
            self._corrupted = True
            self._buffer.clear()
        elif not self._corrupted:
            self._buffer.extend(data[2:])
            self._expected_frag += 1
            if is_last and self._buffer:
                completed_list.append(bytes(self._buffer))
                self._buffer.clear()
                self._current_frame_seq = -1
                self._frames_in_window += 1

        need_keyframe = False
        now = time.monotonic()
        elapsed = now - self._stats_start
        if elapsed >= 1.0:
            self.fps = int(round(self._frames_in_window / elapsed))
            self.kbps = int(round((self._bytes_in_window * 8.0) / elapsed / 1000.0))
            self.packet_loss = self._loss_in_window
            if self.packet_loss > 0:
                need_keyframe = True
            self._stats_start = now
            self._frames_in_window = 0
            self._bytes_in_window = 0
            self._loss_in_window = 0

        return completed_list, need_keyframe


class VideoPipeline:
    """Decodifica H.264 Annex-B em tempo real, gera JPEG para WebSocket e grava MP4 H.264."""

    def __init__(
        self,
        videos_dir: Path,
        photos_dir: Path,
        log_cb: Callable[[str, str, str, str], None] | None = None,
        pkt_event_cb: Callable[[str, str, bytes], None] | None = None,
    ) -> None:
        self.videos_dir = Path(videos_dir)
        self.photos_dir = Path(photos_dir)
        self.videos_dir.mkdir(parents=True, exist_ok=True)
        self.photos_dir.mkdir(parents=True, exist_ok=True)
        self._log_cb = log_cb
        self._pkt_event_cb = pkt_event_cb

        self._lock = threading.RLock()
        self._decoder = av.CodecContext.create("h264", "r")
        self._decoder.thread_type = "SLICE"

        self._last_sps: bytes | None = None
        self._last_pps: bytes | None = None
        self._sps_pps_dirty: bool = False
        self._decoder_ready: bool = False

        self.sps_count: int = 0
        self.pps_count: int = 0
        self.idr_count: int = 0
        self.frames_decoded: int = 0
        self.decode_errors: int = 0

        self._latest_jpeg: bytes | None = None
        self._latest_image: Image.Image | None = None
        self._frame_id: int = 0
        self._width: int = 0
        self._height: int = 0
        self._frame_event = threading.Condition()

        # Estado de gravação MP4
        self._recording = False
        self._rec_path: Path | None = None
        self._rec_container = None
        self._rec_stream = None
        self._rec_w = 0
        self._rec_h = 0
        self._rec_start_mono = 0.0
        self._rec_last_pts = -1
        self._rec_frames = 0
        self._rec_fps = 25

    def _log(self, level: str, title: str, detail: str) -> None:
        if self._log_cb is not None:
            self._log_cb(level, "VID", title, detail)

    def _pkt_event(self, event_type: str, summary: str, payload: bytes = b"") -> None:
        if self._pkt_event_cb is not None:
            self._pkt_event_cb(event_type, summary, payload)

    def reset_decoder(self) -> None:
        with self._lock:
            try:
                self._decoder = av.CodecContext.create("h264", "r")
                self._decoder.thread_type = "SLICE"
            except Exception:
                pass
            self._last_sps = None
            self._last_pps = None
            self._sps_pps_dirty = False
            self._decoder_ready = False
            self.sps_count = 0
            self.pps_count = 0
            self.idr_count = 0
            self.frames_decoded = 0
            self.decode_errors = 0
            self._width = 0
            self._height = 0
            with self._frame_event:
                self._latest_jpeg = None
                self._latest_image = None
                self._frame_id += 1
                self._frame_event.notify_all()

    def feed_h264_access_unit(self, au_bytes: bytes) -> bool:
        """Alimenta o decodificador com NALs/Access Unit. Retorna True se precisar solicitar SPS/PPS/IDR."""
        if not au_bytes:
            return False
        with self._lock:
            nals = split_annexb_nals(au_bytes)
            if not nals:
                try:
                    for pkt in self._decoder.parse(au_bytes):
                        frames = self._decoder.decode(pkt)
                        if frames:
                            self._decoder_ready = True
                            self.frames_decoded += len(frames)
                            for frame in frames:
                                self._handle_decoded_frame(frame)
                except av.FFmpegError as exc:
                    self.decode_errors += 1
                    self._decoder_ready = False
                    self._pkt_event("VID_PARSE_ERR", str(exc))
                    return True
                return False

            vcl_chunks: list[bytes] = []
            aux_chunks: list[bytes] = []
            has_idr = False

            for nal_type, nal_chunk in nals:
                if nal_type == 7:
                    self.sps_count += 1
                    if nal_chunk != self._last_sps:
                        self._last_sps = nal_chunk
                        self._sps_pps_dirty = True
                        self._pkt_event("SPS", f"SPS atualizado (#{self.sps_count}, {len(nal_chunk)}B)", nal_chunk)
                elif nal_type == 8:
                    self.pps_count += 1
                    if nal_chunk != self._last_pps:
                        self._last_pps = nal_chunk
                        self._sps_pps_dirty = True
                        self._pkt_event("PPS", f"PPS atualizado (#{self.pps_count}, {len(nal_chunk)}B)", nal_chunk)
                elif nal_type == 5:
                    self.idr_count += 1
                    has_idr = True
                    vcl_chunks.append(nal_chunk)
                    if self.idr_count <= 3 or self.idr_count % 10 == 0:
                        self._pkt_event("IDR", f"IDR Keyframe #{self.idr_count} ({len(nal_chunk)}B)")
                elif nal_type in (1, 2, 3, 4):
                    vcl_chunks.append(nal_chunk)
                else:
                    aux_chunks.append(nal_chunk)

            # Pacotes apenas com SPS / PPS / SEI (como o Tello envia antes do IDR): armazena e aguarda o IDR
            if not vcl_chunks:
                return False

            if self._last_sps is None or self._last_pps is None:
                return True

            if not self._decoder_ready and not has_idr:
                # P-frame órfão no meio do stream antes do 1º keyframe: solicita SPS/PPS/IDR
                return True

            if has_idr or not self._decoder_ready or self._sps_pps_dirty:
                payload = self._last_sps + self._last_pps + b"".join(aux_chunks) + b"".join(vcl_chunks)
                self._sps_pps_dirty = False
            else:
                payload = b"".join(aux_chunks) + b"".join(vcl_chunks)

            try:
                frames = self._decoder.decode(av.Packet(payload))
            except av.FFmpegError as exc:
                self.decode_errors += 1
                self._decoder_ready = False
                self._sps_pps_dirty = True
                self._log("WARN", "Frame H.264 aguardando keyframe", str(exc))
                self._pkt_event("VID_DEC_ERR", str(exc))
                return True
            except Exception as exc:
                self.decode_errors += 1
                self._log("WARN", "Erro inesperado no decodificador H.264", str(exc))
                self._pkt_event("VID_DEC_ERR", str(exc))
                return True

            if frames:
                was_ready = self._decoder_ready
                self._decoder_ready = True
                self.frames_decoded += len(frames)
                for frame in frames:
                    self._handle_decoded_frame(frame)
                if not was_ready:
                    self._log("INFO", "Stream H.264 sincronizado", f"Resolução {self._width}x{self._height}")
            return False

    def _handle_decoded_frame(self, frame: av.VideoFrame) -> None:
        self._width = frame.width
        self._height = frame.height

        rgb_img = frame.to_image()
        buf = io.BytesIO()
        rgb_img.save(buf, format="JPEG", quality=80)
        jpeg_bytes = buf.getvalue()

        with self._frame_event:
            self._latest_image = rgb_img
            self._latest_jpeg = jpeg_bytes
            self._frame_id += 1
            self._frame_event.notify_all()

        if self._recording:
            self._encode_recording_frame(frame)

    def _ensure_recording_container(self, width: int, height: int) -> None:
        if self._rec_container is not None:
            return
        assert self._rec_path is not None
        # Garante dimensões pares exigidas pelo YUV420p/x264
        w = max(2, width - (width % 2))
        h = max(2, height - (height % 2))
        container = av.open(str(self._rec_path), mode="w", format="mp4")
        stream = container.add_stream("libx264", rate=self._rec_fps)
        stream.width = w
        stream.height = h
        stream.pix_fmt = "yuv420p"
        stream.time_base = Fraction(1, self._rec_fps)
        stream.options = {"preset": "ultrafast", "crf": "23", "tune": "zerolatency"}
        self._rec_container = container
        self._rec_stream = stream
        self._rec_w = w
        self._rec_h = h

    def _encode_recording_frame(self, frame: av.VideoFrame) -> None:
        try:
            self._ensure_recording_container(frame.width, frame.height)
            assert self._rec_stream is not None
            assert self._rec_container is not None
            reformatted = frame.reformat(width=self._rec_w, height=self._rec_h, format="yuv420p")
            elapsed = max(0.0, time.monotonic() - self._rec_start_mono)
            pts = max(self._rec_last_pts + 1, int(elapsed * self._rec_fps))
            self._rec_last_pts = pts
            reformatted.pts = pts
            reformatted.time_base = Fraction(1, self._rec_fps)
            for pkt in self._rec_stream.encode(reformatted):
                self._rec_container.mux(pkt)
            self._rec_frames += 1
        except Exception as exc:
            self._log("ERROR", "Falha ao gravar quadro MP4", str(exc))

    def start_recording(self) -> dict:
        with self._lock:
            if self._recording and self._rec_path is not None:
                return self.recording_status()
            stamp = datetime.now().strftime("%Y%m%d_%H%M%S")
            out_path = self.videos_dir / f"tello_video_{stamp}.mp4"
            self._rec_path = out_path
            self._rec_container = None
            self._rec_stream = None
            self._rec_start_mono = time.monotonic()
            self._rec_last_pts = -1
            self._rec_frames = 0
            self._recording = True
            # Se já houver imagem decodificada em cache, grava imediatamente o primeiro frame
            if self._latest_image is not None:
                init_frame = av.VideoFrame.from_image(self._latest_image)
                self._encode_recording_frame(init_frame)
            self._log("INFO", "Gravação MP4 iniciada", out_path.name)
            return self.recording_status()

    def stop_recording(self) -> dict:
        with self._lock:
            if not self._recording:
                return {"active": False, "filename": None, "frames": 0, "sizeBytes": 0, "durationSec": 0.0}
            path = self._rec_path
            frames = self._rec_frames
            duration = round(max(0.0, time.monotonic() - self._rec_start_mono), 2)
            self._recording = False
            try:
                if self._rec_container is not None and self._rec_stream is not None:
                    for pkt in self._rec_stream.encode(None):
                        self._rec_container.mux(pkt)
            except Exception as exc:
                self._log("WARN", "Aviso no flush de gravação MP4", str(exc))
            finally:
                if self._rec_container is not None:
                    try:
                        self._rec_container.close()
                    except Exception:
                        pass
                self._rec_container = None
                self._rec_stream = None
                self._rec_path = None

            size_bytes = path.stat().st_size if (path is not None and path.exists()) else 0
            filename = path.name if path is not None else None
            self._log(
                "INFO",
                "Gravação MP4 finalizada",
                f"{filename} | {frames} quadros | {duration:.1f}s | {size_bytes} bytes",
            )
            return {
                "active": False,
                "filename": filename,
                "url": f"/media/videos/{filename}" if filename and size_bytes > 0 else None,
                "frames": frames,
                "sizeBytes": size_bytes,
                "durationSec": duration,
            }

    def recording_status(self) -> dict:
        with self._lock:
            if not self._recording or self._rec_path is None:
                return {
                    "active": False,
                    "filename": None,
                    "frames": 0,
                    "sizeBytes": 0,
                    "durationSec": 0.0,
                }
            size_bytes = self._rec_path.stat().st_size if self._rec_path.exists() else 0
            duration = round(max(0.0, time.monotonic() - self._rec_start_mono), 1)
            return {
                "active": True,
                "filename": self._rec_path.name,
                "frames": self._rec_frames,
                "sizeBytes": size_bytes,
                "durationSec": duration,
            }

    def capture_snapshot(self) -> dict | None:
        with self._lock:
            if self._latest_image is None and self._latest_jpeg is None:
                return None
            stamp = datetime.now().strftime("%Y%m%d_%H%M%S_%f")[:-3]
            out_path = self.photos_dir / f"tello_foto_{stamp}.jpg"
            if self._latest_image is not None:
                self._latest_image.save(out_path, format="JPEG", quality=95)
            elif self._latest_jpeg is not None:
                out_path.write_bytes(self._latest_jpeg)
            size = out_path.stat().st_size
            self._log("INFO", "Foto instantânea salva", f"{out_path.name} ({size} bytes)")
            return {
                "filename": out_path.name,
                "url": f"/media/photos/{out_path.name}",
                "sizeBytes": size,
            }

    def get_latest_jpeg(self) -> tuple[int, bytes | None]:
        with self._frame_event:
            return self._frame_id, self._latest_jpeg

    def wait_next_jpeg(self, last_id: int, timeout: float = 0.25) -> tuple[int, bytes | None]:
        with self._frame_event:
            if self._frame_id == last_id:
                self._frame_event.wait(timeout=timeout)
            return self._frame_id, self._latest_jpeg

    @property
    def resolution(self) -> tuple[int, int]:
        return self._width, self._height
