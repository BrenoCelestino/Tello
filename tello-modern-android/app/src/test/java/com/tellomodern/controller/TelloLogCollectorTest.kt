package com.tellomodern.controller

import com.tellomodern.controller.logging.TelloLogCollector
import com.tellomodern.controller.logging.TelloLogManager
import com.tellomodern.controller.protocol.TelloCommands
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.ZipFile

class TelloLogCollectorTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun persistsSessionFilesPcapAndZip() {
        val logsDir = File(tmp.root, "logs")
        val collector = TelloLogCollector(logsDir, autoStart = false)
        val st = collector.startNewSession("teste-unit")
        val sessionId = st.sessionId
        assertNotNull(sessionId)
        val logManager = TelloLogManager(collector = collector)

        logManager.log(TelloLogManager.Level.INFO, TelloLogManager.Category.SYS, "Inicio", "teste")
        logManager.log(TelloLogManager.Level.ERROR, TelloLogManager.Category.ERR, "Falha simulada", "x")
        val pkt = TelloCommands.buildStartVideo()
        collector.recordCommPacket(
            direction = "TX", channel = "control", data = pkt,
            srcIp = "192.168.10.2", srcPort = 50000, dstIp = "192.168.10.1", dstPort = 8889,
            kind = "cmd", cmdId = 0x0025, cmdLabel = "START_VIDEO", summary = "teste"
        )
        assertTrue(collector.addUserNote("nota de teste"))
        collector.flush()

        val sessionDir = File(logsDir, sessionId!!)
        assertTrue("dir da sessão: ${logsDir.list()?.toList()}", sessionDir.isDirectory)
        val pcap = File(sessionDir, "comm_capture.pcap")
        assertTrue(pcap.exists())
        val h = pcap.readBytes()
        assertTrue(h.size >= 24)
        val magicLe = (h[0].toInt() and 0xFF) or ((h[1].toInt() and 0xFF) shl 8) or
            ((h[2].toInt() and 0xFF) shl 16) or ((h[3].toInt() and 0xFF) shl 24)
        val magicBe = (h[3].toInt() and 0xFF) or ((h[2].toInt() and 0xFF) shl 8) or
            ((h[1].toInt() and 0xFF) shl 16) or ((h[0].toInt() and 0xFF) shl 24)
        assertTrue(magicLe == 0xA1B2C3D4.toInt() || magicBe == 0xA1B2C3D4.toInt())
        val linkLe = (h[20].toInt() and 0xFF) or ((h[21].toInt() and 0xFF) shl 8)
        val linkBe = (h[23].toInt() and 0xFF) or ((h[22].toInt() and 0xFF) shl 8)
        assertTrue(linkLe == 101 || linkBe == 101)
        assertTrue("pcap deve conter pacote", h.size > 24 + 16)

        assertTrue(File(sessionDir, "comm_packets.jsonl").readText().contains("START_VIDEO"))
        assertTrue(File(sessionDir, "app_events.jsonl").readText().contains("Falha simulada"))

        val analysis = collector.analyzeSession(sessionId)
        assertTrue(analysis.reportMarkdown.isNotBlank())
        assertTrue(File(sessionDir, "RELATORIO_SESSAO.md").exists())

        val zip = collector.buildSessionZipFile(sessionId, File(tmp.root, "exports"))
        assertTrue(zip.exists())
        ZipFile(zip).use { z ->
            val names = z.entries().toList().map { it.name }
            assertTrue("zip: $names", names.any { it.endsWith("comm_capture.pcap") })
        }

        assertEquals(1, collector.listSessions().count { it.sessionId == sessionId })
        collector.stopSession()
        assertTrue(collector.deleteSession(sessionId))
        assertFalse(sessionDir.exists())
        collector.shutdown()
    }
}
