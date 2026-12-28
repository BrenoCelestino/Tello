package com.tellomodern.controller

import com.tellomodern.controller.logging.TelloLogManager
import com.tellomodern.controller.network.TelloControllerClient
import com.tellomodern.controller.protocol.TelloCommands
import com.tellomodern.controller.protocol.TelloPacket
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Teste de integração ponta-a-ponta com simulador UDP local do protocolo Tello.
 * Valida handshake `conn_req`/`conn_ack`, loop de sticks `0x0050` 50 Hz, comandos + RTT ACK,
 * telemetria `0x0056`, ACK automático de `0x1050`, remontagem de frames H.264 e exportação de logs.
 */
class TelloSimulatorIntegrationTest {

    @Test
    fun fullProtocolSessionWithUdpSimulator() {
        // Aloca portas UDP livres para drone simulado e vídeo do cliente
        val droneSock = DatagramSocket(0, InetAddress.getByName("127.0.0.1")).apply {
            soTimeout = 3000
        }
        val tmpVideoProbe = DatagramSocket(0, InetAddress.getByName("127.0.0.1"))
        val videoPort = tmpVideoProbe.localPort
        tmpVideoProbe.close()

        val logManager = TelloLogManager()
        logManager.logVerboseSticks = true
        val receivedVideoFrames = CopyOnWriteArrayList<ByteArray>()
        val videoLatch = CountDownLatch(1)
        val connectedLatch = CountDownLatch(1)
        val stickReceivedLatch = CountDownLatch(2)
        val takeoffReceivedLatch = CountDownLatch(1)
        val logAckReceivedLatch = CountDownLatch(1)

        val client = TelloControllerClient(
            logManager = logManager,
            droneHost = "127.0.0.1",
            dronePort = droneSock.localPort,
            localControlPort = 0,
            localVideoPort = videoPort
        )
        client.onVideoFrame = { frame ->
            receivedVideoFrames.add(frame)
            videoLatch.countDown()
        }

        val simRunning = booleanArrayOf(true)
        var clientAddr: InetAddress? = null
        var clientPort = 0

        val simThread = Thread {
            val buf = ByteArray(2048)
            val dp = DatagramPacket(buf, buf.size)
            while (simRunning[0]) {
                try {
                    dp.length = buf.size
                    droneSock.receive(dp)
                    clientAddr = dp.address
                    clientPort = dp.port
                    val raw = dp.data.copyOf(dp.length)

                    if (raw.size >= 9 && String(raw.copyOfRange(0, 9), Charsets.US_ASCII) == "conn_req:") {
                        val ack = "conn_ack:".toByteArray(Charsets.US_ASCII) + byteArrayOf(
                            (videoPort and 0xFF).toByte(),
                            ((videoPort ushr 8) and 0xFF).toByte()
                        )
                        droneSock.send(DatagramPacket(ack, ack.size, clientAddr, clientPort))
                        connectedLatch.countDown()

                        // Envia telemetria 0x0056 (bateria 78%, altura 15 dm = 1.5m)
                        val fd = ByteArray(24).apply {
                            this[0] = 15; this[1] = 0
                            this[12] = 78
                            this[17] = 0x01 // emSky
                            this[18] = 6 // hovering
                        }
                        val fdPkt = TelloPacket.buildPacket(TelloCommands.CMD_FLIGHT_DATA, 0x60, 0, fd)
                        droneSock.send(DatagramPacket(fdPkt, fdPkt.size, clientAddr, clientPort))

                        // Envia LOG_HEADER 0x1050 para validar ACK automático
                        val lhPayload = ByteArray(56).apply {
                            this[0] = 0x34; this[1] = 0x12 // logId = 0x1234
                        }
                        val lhPkt = TelloPacket.buildPacket(TelloCommands.CMD_LOG_HEADER, 0x50, 0, lhPayload)
                        droneSock.send(DatagramPacket(lhPkt, lhPkt.size, clientAddr, clientPort))

                        // Envia 1 frame H.264 fragmentado em 2 pacotes UDP na porta de vídeo
                        val vidSock = DatagramSocket()
                        val frag0 = byteArrayOf(0x05, 0x00, 0x00, 0x00, 0x00, 0x01, 0x67, 0x42)
                        val frag1 = byteArrayOf(0x05, 0x81.toByte(), 0x00, 0x00, 0x00, 0x01, 0x68, 0xCE.toByte())
                        vidSock.send(DatagramPacket(frag0, frag0.size, clientAddr, videoPort))
                        vidSock.send(DatagramPacket(frag1, frag1.size, clientAddr, videoPort))
                        vidSock.close()
                        continue
                    }

                    val parsed = TelloPacket.parseIncoming(raw)
                    if (parsed is TelloPacket.ParseResult.Valid) {
                        when (parsed.packet.cmdId) {
                            TelloCommands.CMD_STICK -> stickReceivedLatch.countDown()
                            TelloCommands.CMD_TAKEOFF -> {
                                val ack = TelloPacket.buildPacket(
                                    TelloCommands.CMD_TAKEOFF,
                                    0x68,
                                    parsed.packet.seqNum,
                                    byteArrayOf(0x00)
                                )
                                droneSock.send(DatagramPacket(ack, ack.size, clientAddr, clientPort))
                                takeoffReceivedLatch.countDown()
                            }
                            TelloCommands.CMD_LOG_HEADER -> {
                                if (parsed.packet.payload.size >= 3 &&
                                    parsed.packet.payload[1] == 0x34.toByte() &&
                                    parsed.packet.payload[2] == 0x12.toByte()
                                ) {
                                    logAckReceivedLatch.countDown()
                                }
                            }
                        }
                    }
                } catch (_: Exception) {
                }
            }
        }.apply {
            isDaemon = true
            start()
        }

        try {
            client.connect()
            assertTrue("Handshake conn_req/conn_ack falhou", connectedLatch.await(3, TimeUnit.SECONDS))
            assertTrue("Loop de sticks 0x0050 não enviou pacotes", stickReceivedLatch.await(3, TimeUnit.SECONDS))
            assertTrue("ACK automático de LOG_HEADER não recebido", logAckReceivedLatch.await(3, TimeUnit.SECONDS))
            assertTrue("Frame de vídeo fragmentado não foi remontado", videoLatch.await(3, TimeUnit.SECONDS))

            client.setSticks(0.4f, -0.4f, 0.2f, -0.2f)
            client.takeoff()
            assertTrue("Takeoff 0x0054 não recebido pelo simulador", takeoffReceivedLatch.await(3, TimeUnit.SECONDS))

            // Aguarda processamento da telemetria no cliente
            Thread.sleep(250)
            val snap = client.snapshot.value
            assertEquals(TelloControllerClient.ConnectionState.CONNECTED, snap.connectionState)
            assertEquals(78, snap.flightData.batteryPercentage)
            assertEquals(1.5f, snap.flightData.heightMeters, 0.01f)

            assertTrue(receivedVideoFrames.isNotEmpty())
            val expectedFrame = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x67, 0x42, 0x00, 0x00, 0x00, 0x01, 0x68, 0xCE.toByte())
            assertArrayEquals(expectedFrame, receivedVideoFrames[0])

            val exportedLog = logManager.exportLogText()
            assertTrue(exportedLog.contains("Handshake conn_ack recebido"))
            assertTrue(exportedLog.contains("DECOLAR"))
            val exportedCsv = logManager.exportTelemetryCsv()
            assertTrue(exportedCsv.contains("timestamp_ms,battery_pct"))
        } finally {
            simRunning[0] = false
            client.disconnect()
            droneSock.close()
        }
    }
}
