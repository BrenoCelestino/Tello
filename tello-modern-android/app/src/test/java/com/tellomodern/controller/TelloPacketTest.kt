package com.tellomodern.controller.protocol

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar
import java.util.TimeZone

class TelloPacketTest {

    @Test
    fun connReqEncodesLittleEndianPort6038() {
        val req = TelloCommands.buildConnReq(6038)
        assertEquals(11, req.size)
        assertEquals("conn_req:", String(req.copyOfRange(0, 9), Charsets.US_ASCII))
        assertEquals(0x96.toByte(), req[9])
        assertEquals(0x17.toByte(), req[10])
    }

    @Test
    fun stickPacketNeutralAndFastModeBitPacking() {
        val cal = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
            set(Calendar.HOUR_OF_DAY, 14)
            set(Calendar.MINUTE, 35)
            set(Calendar.SECOND, 50)
            set(Calendar.MILLISECOND, 0x0123)
        }
        val neutral = TelloCommands.buildStickPacket(0f, 0f, 0f, 0f, fastMode = false, calendar = cal)
        assertEquals(22, neutral.size)
        val parsedNeutral = TelloPacket.parseIncoming(neutral) as TelloPacket.ParseResult.Valid
        assertEquals(TelloCommands.CMD_STICK, parsedNeutral.packet.cmdId)
        assertEquals(TelloCommands.PT_STREAM_60, parsedNeutral.packet.pacType)
        assertEquals(0, parsedNeutral.packet.seqNum)
        val p0 = parsedNeutral.packet.payload
        assertEquals(11, p0.size)

        // Desempacota os 44 bits + fastMode
        var packed = 0L
        for (i in 0 until 6) {
            packed = packed or ((p0[i].toLong() and 0xFFL) shl (8 * i))
        }
        assertEquals(1024L, packed and 0x7FFL)
        assertEquals(1024L, (packed ushr 11) and 0x7FFL)
        assertEquals(1024L, (packed ushr 22) and 0x7FFL)
        assertEquals(1024L, (packed ushr 33) and 0x7FFL)
        assertEquals(0L, (packed ushr 44) and 0x1L)
        assertEquals(14, p0[6].toInt() and 0xFF)
        assertEquals(35, p0[7].toInt() and 0xFF)
        assertEquals(50, p0[8].toInt() and 0xFF)
        assertEquals(0x23, p0[9].toInt() and 0xFF)
        assertEquals(0x01, p0[10].toInt() and 0xFF)

        val fastFull = TelloCommands.buildStickPacket(1f, -1f, 0.5f, -0.5f, fastMode = true, calendar = cal)
        val parsedFast = TelloPacket.parseIncoming(fastFull) as TelloPacket.ParseResult.Valid
        var packedFast = 0L
        for (i in 0 until 6) {
            packedFast = packedFast or ((parsedFast.packet.payload[i].toLong() and 0xFFL) shl (8 * i))
        }
        assertEquals(1684L, packedFast and 0x7FFL)
        assertEquals(364L, (packedFast ushr 11) and 0x7FFL)
        assertEquals(1354L, (packedFast ushr 22) and 0x7FFL)
        assertEquals(694L, (packedFast ushr 33) and 0x7FFL)
        assertEquals(1L, (packedFast ushr 44) and 0x1L)
    }

    @Test
    fun largePacketOver32BytesEncodesFullUint16SizeShift() {
        val payload = ByteArray(50) { (it + 1).toByte() }
        val pkt = TelloPacket.buildPacket(0x1051, 0x50, 0x1234, payload)
        assertEquals(61, pkt.size)
        val parsed = TelloPacket.parseIncoming(pkt) as TelloPacket.ParseResult.Valid
        assertEquals(61, parsed.packet.totalLength)
        assertEquals(0x1051, parsed.packet.cmdId)
        assertEquals(0x50, parsed.packet.pacType)
        assertEquals(0x1234, parsed.packet.seqNum)
        assertArrayEquals(payload, parsed.packet.payload)
    }

    @Test
    fun corruptedCrcIsRejected() {
        val pkt = TelloCommands.buildTakeoff(42)
        val badCrc16 = pkt.copyOf().also { it[it.size - 1] = (it[it.size - 1].toInt() xor 0xFF).toByte() }
        assertTrue(TelloPacket.parseIncoming(badCrc16) is TelloPacket.ParseResult.Invalid)

        val badCrc8 = pkt.copyOf().also { it[3] = (it[3].toInt() xor 0xFF).toByte() }
        assertTrue(TelloPacket.parseIncoming(badCrc8) is TelloPacket.ParseResult.Invalid)
    }
}
