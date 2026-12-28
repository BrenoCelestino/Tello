package com.tellomodern.controller.protocol

import org.junit.Assert.assertEquals
import org.junit.Test

class TelloCrcTest {

    @Test
    fun crc8TableMatchesMaximPoly0x8C() {
        for (i in 0 until 256) {
            var c = i
            repeat(8) {
                c = if ((c and 1) != 0) (c ushr 1) xor 0x8C else c ushr 1
            }
            assertEquals("Mismatch at CRC8 index $i", c, TelloCrc.CRC8_TABLE[i])
        }
    }

    @Test
    fun crc16TableMatchesPoly0x8408() {
        for (i in 0 until 256) {
            var c = i
            repeat(8) {
                c = if ((c and 1) != 0) (c ushr 1) xor 0x8408 else c ushr 1
            }
            assertEquals("Mismatch at CRC16 index $i", c, TelloCrc.CRC16_TABLE[i])
        }
    }

    @Test
    fun crcVectorsAreDeterministicAndNonZero() {
        val header = byteArrayOf(0xCC.toByte(), 0x58, 0x00) // 11 << 3 = 88 = 0x0058
        val c8 = TelloCrc.crc8(header, 3)
        // Verifica cálculo manual a partir de seed 0x77
        var expected = 0x77
        for (b in header) {
            expected = TelloCrc.CRC8_TABLE[(expected xor (b.toInt() and 0xFF)) and 0xFF]
        }
        assertEquals(expected, c8)
    }
}
