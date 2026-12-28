package com.tellomodern.controller

import com.tellomodern.controller.controller.ButtonEdgeDispatcher
import com.tellomodern.controller.controller.ControllerProfile
import com.tellomodern.controller.controller.GameSirProtocol
import com.tellomodern.controller.controller.StickMode
import com.tellomodern.controller.controller.T1dParsedState
import com.tellomodern.controller.protocol.TelloCommands
import com.tellomodern.controller.protocol.TelloPacket
import com.tellomodern.controller.video.VideoReassembler
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GameSirControllerTest {

    private fun t1dPacket(lx: Int, ly: Int, rx: Int, ry: Int, b9: Int = 0, b10: Int = 0, dpad: Int = 0): ByteArray {
        val d = ByteArray(20)
        d[0] = 0xA1.toByte()
        d[1] = 0xC5.toByte()
        d[2] = (lx ushr 2).toByte()
        d[3] = (((lx and 0x03) shl 6) or (ly ushr 4)).toByte()
        d[4] = (((ly and 0x0F) shl 4) or (rx ushr 6)).toByte()
        d[5] = (((rx and 0x3F) shl 2) or (ry ushr 8)).toByte()
        d[6] = (ry and 0xFF).toByte()
        d[9] = b9.toByte()
        d[10] = b10.toByte()
        d[11] = dpad.toByte()
        return d
    }

    @Test
    fun ignoresBroadcastAndShortPackets() {
        val bc = ByteArray(20).also { it[0] = 0xC9.toByte(); it[1] = 0xC6.toByte() }
        assertNull(GameSirProtocol.parseT1dPacket(bc))
        assertNull(GameSirProtocol.parseT1dPacket(ByteArray(5)))
    }

    @Test
    fun decodes10BitSticksAndButtons() {
        val p = GameSirProtocol.parseT1dPacket(t1dPacket(1023, 0, 300, 777, b9 = 0x10, b10 = 0x02, dpad = 3))
        assertNotNull(p)
        p!!
        assertEquals(1023, p.lxRaw)
        assertEquals(0, p.lyRaw)
        assertEquals(300, p.rxRaw)
        assertEquals(777, p.ryRaw)
        assertEquals(true, p.buttons["Y"])
        assertEquals(true, p.buttons["R2"])
        assertEquals(true, p.buttons["right"])
        assertEquals(false, p.buttons["A"])
    }

    @Test
    fun normalizeAxisDeadzoneAndRange() {
        assertEquals(0f, GameSirProtocol.normalizeAxis(520, 0, 512, 1023, 0.08f, 0f), 1e-4f)
        assertEquals(1f, GameSirProtocol.normalizeAxis(1023, 0, 512, 1023, 0.08f, 0.25f), 1e-4f)
        assertEquals(-1f, GameSirProtocol.normalizeAxis(0, 0, 512, 1023, 0.08f, 0.25f), 1e-4f)
        assertEquals(1f, GameSirProtocol.normalizeAxis(0, 0, 512, 1023, 0f, 0f, invert = true), 1e-4f)
    }

    @Test
    fun mapsSticksByMode() {
        val m2 = GameSirProtocol.mapSticksByMode(0.1f, 0.2f, 0.3f, 0.4f, StickMode.MODE2)
        assertEquals(0.3f, m2.roll); assertEquals(0.4f, m2.pitch); assertEquals(0.2f, m2.throttle); assertEquals(0.1f, m2.yaw)
        val m1 = GameSirProtocol.mapSticksByMode(0.1f, 0.2f, 0.3f, 0.4f, StickMode.MODE1)
        assertEquals(0.3f, m1.roll); assertEquals(0.2f, m1.pitch); assertEquals(0.4f, m1.throttle); assertEquals(0.1f, m1.yaw)
        val m3 = GameSirProtocol.mapSticksByMode(0.1f, 0.2f, 0.3f, 0.4f, StickMode.MODE3)
        assertEquals(0.1f, m3.roll); assertEquals(0.2f, m3.pitch); assertEquals(0.4f, m3.throttle); assertEquals(0.3f, m3.yaw)
    }

    @Test
    fun buttonCombosFireOnRisingEdgeOnly() {
        val d = ButtonEdgeDispatcher()
        val fired = mutableListOf<String>()
        val base = T1dParsedState.EMPTY_BUTTONS
        val map = ControllerProfile.DEFAULT_BUTTON_MAP

        d.processButtons(base + mapOf("R2" to true), map) { k, _ -> fired.add(k) }
        d.processButtons(base + mapOf("R2" to true, "Y" to true), map) { k, _ -> fired.add(k) }
        d.processButtons(base + mapOf("R2" to true, "Y" to true), map) { k, _ -> fired.add(k) }
        assertEquals(listOf("R2+Y"), fired.filter { it == "R2+Y" })
        assertTrue("Y isolado não deve disparar com R2", "Y" !in fired)

        fired.clear()
        d.reset()
        d.processButtons(base + mapOf("C1" to true, "C2" to true, "L1" to true, "R1" to true), map) { k, a ->
            fired.add("$k=$a")
        }
        assertEquals(listOf("C1+C2+L1+R1=emergency"), fired)
    }

    @Test
    fun commandBuildersMatchReferenceBytes() {
        assertEquals("cc58007c60250000006c95", TelloPacket.toHex(TelloCommands.buildStartVideo()).replace(" ", "").lowercase())
        val imu = TelloCommands.buildCalibrateImu(0x01E4)
        assertEquals(0xCC, imu[0].toInt() and 0xFF)
        assertEquals(0x54, imu[5].toInt() and 0xFF)
        assertEquals(0x10, imu[6].toInt() and 0xFF)
    }

    @Test
    fun reassemblerKeepsSeparateSpsPpsAndFragmentedIdr() {
        val r = VideoReassembler()
        val sps = byteArrayOf(0, 0, 0, 1, 0x67, 0x42, 0x00, 0x1E)
        val pps = byteArrayOf(0, 0, 0, 1, 0x68, 0xCE.toByte(), 0x3C, 0x80.toByte())
        val idr1 = byteArrayOf(0, 0, 0, 1, 0x65) + ByteArray(50) { 1 }
        val idr2 = ByteArray(40) { 2 }
        val frames = mutableListOf<ByteArray>()
        frames += r.feedDatagram(byteArrayOf(1, 0) + sps).frames            // SPS sem bit 0x80
        frames += r.feedDatagram(byteArrayOf(2, 0x80.toByte()) + pps).frames
        frames += r.feedDatagram(byteArrayOf(3, 0) + idr1).frames
        frames += r.feedDatagram(byteArrayOf(3, 0x81.toByte()) + idr2).frames
        frames += r.feedDatagram(byteArrayOf(4, 0x80.toByte()) + byteArrayOf(0, 0, 0, 1, 0x41, 9, 9)).frames
        val types = frames.map { it[4].toInt() and 0x1F }
        assertTrue("SPS presente: $types", 7 in types)
        assertTrue("PPS presente: $types", 8 in types)
        assertTrue("IDR presente: $types", 5 in types)
        val idr = frames.first { (it[4].toInt() and 0x1F) == 5 }
        assertEquals(idr1.size + idr2.size, idr.size)
    }
}
