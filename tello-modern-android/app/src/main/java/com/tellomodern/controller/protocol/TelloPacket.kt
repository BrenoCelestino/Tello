package com.tellomodern.controller.protocol

/**
 * Montagem e validação do framing binário `0xCC` do protocolo Tello.
 *
 * Layout do frame (mínimo 11 bytes):
 *  - [0]     : 0xCC (START_OF_PACKET)
 *  - [1..2]  : ((totalLen << 3) & 0xFFFF) little-endian
 *  - [3]     : CRC-8 sobre os bytes [0..2] com seed 0x77
 *  - [4]     : pacType (tipo/direção do pacote, ex: 0x48, 0x50, 0x60, 0x68, 0x70)
 *  - [5..6]  : cmdId (uint16 little-endian)
 *  - [7..8]  : seqNum (uint16 little-endian)
 *  - [9..N-3]: payload (0..N-11 bytes)
 *  - [N-2..N-1]: CRC-16 sobre os bytes [0..N-3] com seed 0x3692 (little-endian)
 */
object TelloPacket {

    const val START_OF_PACKET: Byte = 0xCC.toByte()
    const val HEADER_SIZE = 9
    const val FOOTER_SIZE = 2
    const val MIN_PACKET_SIZE = HEADER_SIZE + FOOTER_SIZE

    data class ParsedPacket(
        val totalLength: Int,
        val pacType: Int,
        val cmdId: Int,
        val seqNum: Int,
        val payload: ByteArray,
        val raw: ByteArray
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is ParsedPacket) return false
            return totalLength == other.totalLength &&
                pacType == other.pacType &&
                cmdId == other.cmdId &&
                seqNum == other.seqNum &&
                payload.contentEquals(other.payload)
        }

        override fun hashCode(): Int {
            var result = totalLength
            result = 31 * result + pacType
            result = 31 * result + cmdId
            result = 31 * result + seqNum
            result = 31 * result + payload.contentHashCode()
            return result
        }
    }

    sealed class ParseResult {
        data class Valid(val packet: ParsedPacket) : ParseResult()
        data class ConnAck(val videoPort: Int, val raw: ByteArray) : ParseResult()
        data class TextReply(val text: String, val raw: ByteArray) : ParseResult()
        data class Invalid(val reason: String, val raw: ByteArray) : ParseResult()
    }

    fun buildPacket(
        cmdId: Int,
        pacType: Int,
        seqNum: Int,
        payload: ByteArray = ByteArray(0)
    ): ByteArray {
        val totalLen = MIN_PACKET_SIZE + payload.size
        val buf = ByteArray(totalLen)
        buf[0] = START_OF_PACKET

        // Campo de tamanho: comprimento total deslocado 3 bits à esquerda em uint16 LE
        val encodedSize = (totalLen shl 3) and 0xFFFF
        buf[1] = (encodedSize and 0xFF).toByte()
        buf[2] = ((encodedSize ushr 8) and 0xFF).toByte()
        buf[3] = TelloCrc.crc8(buf, 3).toByte()

        buf[4] = (pacType and 0xFF).toByte()
        buf[5] = (cmdId and 0xFF).toByte()
        buf[6] = ((cmdId ushr 8) and 0xFF).toByte()
        buf[7] = (seqNum and 0xFF).toByte()
        buf[8] = ((seqNum ushr 8) and 0xFF).toByte()

        if (payload.isNotEmpty()) {
            System.arraycopy(payload, 0, buf, HEADER_SIZE, payload.size)
        }

        val crc16 = TelloCrc.crc16(buf, totalLen - FOOTER_SIZE)
        buf[totalLen - 2] = (crc16 and 0xFF).toByte()
        buf[totalLen - 1] = ((crc16 ushr 8) and 0xFF).toByte()
        return buf
    }

    fun parseIncoming(data: ByteArray, length: Int = data.size): ParseResult {
        if (length <= 0) {
            return ParseResult.Invalid("Empty datagram", ByteArray(0))
        }
        val slice = if (length == data.size) data else data.copyOf(length)

        // Verifica handshake "conn_ack:<2 bytes port LE>"
        if (slice.size >= 11 &&
            slice[0] == 'c'.code.toByte() &&
            slice[1] == 'o'.code.toByte() &&
            slice[2] == 'n'.code.toByte() &&
            slice[3] == 'n'.code.toByte() &&
            slice[4] == '_'.code.toByte() &&
            slice[5] == 'a'.code.toByte() &&
            slice[6] == 'c'.code.toByte() &&
            slice[7] == 'k'.code.toByte() &&
            slice[8] == ':'.code.toByte()
        ) {
            val videoPort = (slice[9].toInt() and 0xFF) or ((slice[10].toInt() and 0xFF) shl 8)
            return ParseResult.ConnAck(videoPort, slice)
        }

        if (slice[0] != START_OF_PACKET) {
            val printable = slice.all { b ->
                val v = b.toInt() and 0xFF
                v in 0x20..0x7E || v == 0x0A || v == 0x0D
            }
            return if (printable) {
                ParseResult.TextReply(String(slice, Charsets.US_ASCII).trim(), slice)
            } else {
                ParseResult.Invalid("Unexpected SOF=0x%02X".format(slice[0].toInt() and 0xFF), slice)
            }
        }

        if (slice.size < MIN_PACKET_SIZE) {
            return ParseResult.Invalid("Packet too short: ${slice.size} bytes", slice)
        }

        val expectedCrc8 = TelloCrc.crc8(slice, 3)
        val actualCrc8 = slice[3].toInt() and 0xFF
        if (expectedCrc8 != actualCrc8) {
            return ParseResult.Invalid(
                "CRC-8 mismatch: expected=0x%02X actual=0x%02X".format(expectedCrc8, actualCrc8),
                slice
            )
        }

        val sizeField = (slice[1].toInt() and 0xFF) or ((slice[2].toInt() and 0xFF) shl 8)
        val declaredLen = sizeField ushr 3
        if (declaredLen != slice.size) {
            return ParseResult.Invalid(
                "Length mismatch: declared=$declaredLen actual=${slice.size}",
                slice
            )
        }

        val expectedCrc16 = TelloCrc.crc16(slice, slice.size - FOOTER_SIZE)
        val actualCrc16 = (slice[slice.size - 2].toInt() and 0xFF) or
            ((slice[slice.size - 1].toInt() and 0xFF) shl 8)
        if (expectedCrc16 != actualCrc16) {
            return ParseResult.Invalid(
                "CRC-16 mismatch: expected=0x%04X actual=0x%04X".format(expectedCrc16, actualCrc16),
                slice
            )
        }

        val pacType = slice[4].toInt() and 0xFF
        val cmdId = (slice[5].toInt() and 0xFF) or ((slice[6].toInt() and 0xFF) shl 8)
        val seqNum = (slice[7].toInt() and 0xFF) or ((slice[8].toInt() and 0xFF) shl 8)
        val payload = slice.copyOfRange(HEADER_SIZE, slice.size - FOOTER_SIZE)

        return ParseResult.Valid(
            ParsedPacket(
                totalLength = slice.size,
                pacType = pacType,
                cmdId = cmdId,
                seqNum = seqNum,
                payload = payload,
                raw = slice
            )
        )
    }

    fun toHex(bytes: ByteArray, maxBytes: Int = 64): String {
        if (bytes.isEmpty()) return ""
        val count = minOf(bytes.size, maxBytes)
        val sb = StringBuilder(count * 3)
        for (i in 0 until count) {
            if (i > 0) sb.append(' ')
            sb.append("%02X".format(bytes[i].toInt() and 0xFF))
        }
        if (bytes.size > maxBytes) {
            sb.append(" ...(+").append(bytes.size - maxBytes).append("B)")
        }
        return sb.toString()
    }
}
