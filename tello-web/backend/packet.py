"""Montagem e validação do framing binário `0xCC` do protocolo Tello."""
from __future__ import annotations

from dataclasses import dataclass
from typing import Union

from .crc import crc8, crc16

START_OF_PACKET = 0xCC
HEADER_SIZE = 9
FOOTER_SIZE = 2
MIN_PACKET_SIZE = HEADER_SIZE + FOOTER_SIZE


@dataclass(slots=True)
class ParsedPacket:
    total_length: int
    pac_type: int
    cmd_id: int
    seq_num: int
    payload: bytes
    raw: bytes


@dataclass(slots=True)
class ConnAck:
    video_port: int
    raw: bytes


@dataclass(slots=True)
class TextReply:
    text: str
    raw: bytes


@dataclass(slots=True)
class InvalidPacket:
    reason: str
    raw: bytes


ParseResult = Union[ParsedPacket, ConnAck, TextReply, InvalidPacket]


def build_packet(cmd_id: int, pac_type: int, seq_num: int, payload: bytes = b"") -> bytes:
    """Empacota um frame binário Tello `0xCC` completo com CRC-8 e CRC-16."""
    total_len = MIN_PACKET_SIZE + len(payload)
    buf = bytearray(total_len)
    buf[0] = START_OF_PACKET

    encoded_size = (total_len << 3) & 0xFFFF
    buf[1] = encoded_size & 0xFF
    buf[2] = (encoded_size >> 8) & 0xFF
    buf[3] = crc8(buf, 3)

    buf[4] = pac_type & 0xFF
    buf[5] = cmd_id & 0xFF
    buf[6] = (cmd_id >> 8) & 0xFF
    buf[7] = seq_num & 0xFF
    buf[8] = (seq_num >> 8) & 0xFF

    if payload:
        buf[HEADER_SIZE : HEADER_SIZE + len(payload)] = payload

    checksum16 = crc16(buf, total_len - FOOTER_SIZE)
    buf[total_len - 2] = checksum16 & 0xFF
    buf[total_len - 1] = (checksum16 >> 8) & 0xFF
    return bytes(buf)


def parse_incoming(data: bytes) -> ParseResult:
    """Decodifica datagrama recebido na porta UDP 8889 (binário `0xCC`, `conn_ack:` ou texto)."""
    if not data:
        return InvalidPacket("Datagrama vazio", b"")

    if data.startswith(b"conn_ack:") and len(data) >= 11:
        video_port = data[9] | (data[10] << 8)
        return ConnAck(video_port=video_port, raw=data)

    if data[0] != START_OF_PACKET:
        if all(0x20 <= b <= 0x7E or b in (0x0A, 0x0D) for b in data):
            return TextReply(text=data.decode("ascii", errors="replace").strip(), raw=data)
        return InvalidPacket(f"SOF inesperado=0x{data[0]:02X}", data)

    if len(data) < MIN_PACKET_SIZE:
        return InvalidPacket(f"Pacote curto demais: {len(data)} bytes", data)

    expected_crc8 = crc8(data, 3)
    actual_crc8 = data[3]
    if expected_crc8 != actual_crc8:
        return InvalidPacket(
            f"CRC-8 inválido: esperado=0x{expected_crc8:02X} obtido=0x{actual_crc8:02X}",
            data,
        )

    size_field = data[1] | (data[2] << 8)
    declared_len = size_field >> 3
    if declared_len != len(data):
        return InvalidPacket(
            f"Tamanho divergente: declarado={declared_len} real={len(data)}",
            data,
        )

    expected_crc16 = crc16(data, len(data) - FOOTER_SIZE)
    actual_crc16 = data[-2] | (data[-1] << 8)
    if expected_crc16 != actual_crc16:
        return InvalidPacket(
            f"CRC-16 inválido: esperado=0x{expected_crc16:04X} obtido=0x{actual_crc16:04X}",
            data,
        )

    pac_type = data[4]
    cmd_id = data[5] | (data[6] << 8)
    seq_num = data[7] | (data[8] << 8)
    payload = data[HEADER_SIZE : len(data) - FOOTER_SIZE]
    return ParsedPacket(
        total_length=len(data),
        pac_type=pac_type,
        cmd_id=cmd_id,
        seq_num=seq_num,
        payload=payload,
        raw=data,
    )


def to_hex(data: bytes, max_bytes: int = 64) -> str:
    if not data:
        return ""
    head = " ".join(f"{b:02X}" for b in data[:max_bytes])
    if len(data) > max_bytes:
        head += f" ...(+{len(data) - max_bytes}B)"
    return head
