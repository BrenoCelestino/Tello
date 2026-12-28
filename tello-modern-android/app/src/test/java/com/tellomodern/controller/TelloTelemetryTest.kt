package com.tellomodern.controller.protocol

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class TelloTelemetryTest {

    @Test
    fun flightData24BytesDecodesAllFieldsAndFlags() {
        val b = ByteArray(24)
        // height = 25 dm (2.5m), north=12, east=-5, ground=13, flyTime=120 ds (12s)
        b[0] = 25; b[1] = 0
        b[2] = 12; b[3] = 0
        b[4] = (-5).toByte(); b[5] = (-1).toByte()
        b[6] = 13; b[7] = 0
        b[8] = 120; b[9] = 0
        b[10] = 0b1001_1111.toByte() // imu, pressure, downVisual, power, batteryState, windWarning
        b[11] = 2
        b[12] = 84 // battery %
        b[13] = 0x10; b[14] = 0x00
        b[15] = 0x58; b[16] = 0x02 // 600s
        b[17] = 0b0010_1001.toByte() // emSky, droneHover, batteryLow
        b[18] = 6 // HOVERING
        b[19] = 0
        b[20] = 1
        b[21] = 0
        b[22] = 0b0000_0101.toByte()
        b[23] = 0x01 // temperatureHigh

        val fd = FlightData.decode(b)
        assertNotNull(fd)
        fd!!
        assertEquals(2.5f, fd.heightMeters, 0.01f)
        assertEquals(84, fd.batteryPercentage)
        assertEquals(12, fd.flyTimeSeconds)
        assertEquals(6, fd.flyMode)
        assertTrue(fd.imuOk)
        assertTrue(fd.pressureOk)
        assertTrue(fd.downVisualOk)
        assertTrue(fd.windWarning)
        assertTrue(fd.emSky)
        assertTrue(fd.droneHover)
        assertTrue(fd.batteryLow)
        assertTrue(fd.temperatureHigh)
        assertTrue(fd.isFlying)
    }

    @Test
    fun logDataXorDecryptionRecoversImuAndMvo() {
        // Constrói registro IMU (ID=2048, payload 88B) + MVO (ID=29, payload 20B)
        val xorKey = 0x5A
        val imuDec = ByteArray(88)
        val bbImu = ByteBuffer.wrap(imuDec).order(ByteOrder.LITTLE_ENDIAN)
        // Quaternion identidade (q0=1, q1=0, q2=0, q3=0) -> roll=0, pitch=0, yaw=0
        bbImu.putFloat(48, 1.0f)
        bbImu.putFloat(20, 0.1f)
        bbImu.putFloat(28, -9.81f)

        val imuRecLen = 12 + imuDec.size // 100
        val imuBlock = ByteArray(imuRecLen)
        imuBlock[0] = 0x55
        imuBlock[1] = (imuRecLen and 0xFF).toByte()
        imuBlock[2] = ((imuRecLen ushr 8) and 0xFF).toByte()
        imuBlock[4] = (2048 and 0xFF).toByte()
        imuBlock[5] = ((2048 ushr 8) and 0xFF).toByte()
        imuBlock[6] = xorKey.toByte()
        for (i in imuDec.indices) imuBlock[10 + i] = ((imuDec[i].toInt() and 0xFF) xor xorKey).toByte()

        val mvoDec = ByteArray(20)
        val bbMvo = ByteBuffer.wrap(mvoDec).order(ByteOrder.LITTLE_ENDIAN)
        bbMvo.putShort(2, 150) // 1.50 m/s
        bbMvo.putFloat(8, 3.25f)
        val mvoRecLen = 12 + mvoDec.size // 32
        val mvoBlock = ByteArray(mvoRecLen)
        mvoBlock[0] = 0x55
        mvoBlock[1] = (mvoRecLen and 0xFF).toByte()
        mvoBlock[2] = ((mvoRecLen ushr 8) and 0xFF).toByte()
        mvoBlock[4] = 29
        mvoBlock[5] = 0
        mvoBlock[6] = xorKey.toByte()
        for (i in mvoDec.indices) mvoBlock[10 + i] = ((mvoDec[i].toInt() and 0xFF) xor xorKey).toByte()

        // Prefixa 1 byte de sequência como ocorre no 0x1051 real
        val fullPayload = byteArrayOf(0x01) + imuBlock + mvoBlock
        val out = LogDataParser.parseLogData(fullPayload, ImuTelemetry())

        assertTrue(out.hasImu)
        assertTrue(out.hasMvo)
        assertEquals(0f, out.rollDeg, 0.01f)
        assertEquals(0f, out.pitchDeg, 0.01f)
        assertEquals(0f, out.yawDeg, 0.01f)
        assertEquals(-9.81f, out.accZ, 0.01f)
        assertEquals(1.50f, out.mvoVelX, 0.01f)
        assertEquals(3.25f, out.mvoPosX, 0.01f)
    }

    @Test
    fun photoDownloadReassemblesChunkFragments() {
        val total = 8 * 1024
        val original = ByteArray(total) { (it % 251).toByte() }
        val session = PhotoDownloadSession(fileId = 7, totalSize = total)

        for (frag in 0 until 8) {
            val doneChunk = session.onFragment(
                chunk = 0L,
                fragment = frag,
                size = 1024,
                payload = original,
                payloadOffset = frag * 1024
            )
            assertEquals(frag == 7, doneChunk)
        }
        assertTrue(session.isDone())
        assertArrayEquals(original, session.data())
    }
}
