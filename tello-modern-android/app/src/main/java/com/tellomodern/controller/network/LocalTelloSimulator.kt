package com.tellomodern.controller.network

import com.tellomodern.controller.protocol.LogDataParser
import com.tellomodern.controller.protocol.TelloCommands
import com.tellomodern.controller.protocol.TelloPacket
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.cos
import kotlin.math.sin

/**
 * Simulador UDP offline do protocolo Tello (controle :8889 e vídeo H.264 :6038) para testes no aparelho/JVM.
 * Emite SPS, PPS e IDR fragmentado em `frameSeq` distintos exatamente como o hardware físico.
 */
class LocalTelloSimulator(
    private val host: String = "127.0.0.1",
    private val listenPort: Int = 0
) {
    @Volatile var port: Int = 0
        private set

    @Volatile private var running = false
    private var ctrlSock: DatagramSocket? = null
    private var vidSock: DatagramSocket? = null

    @Volatile private var peerAddr: InetAddress? = null
    @Volatile private var peerCtrlPort: Int = 0
    @Volatile private var peerVideoPort: Int = TelloCommands.DEFAULT_VIDEO_PORT

    // Estado simulado de voo e calibração
    @Volatile private var isFlying = false
    @Volatile private var heightDm = 0f
    @Volatile private var speedN = 0f
    @Volatile private var speedE = 0f
    @Volatile private var flyMode = 1
    @Volatile private var rollDeg = 0f
    @Volatile private var pitchDeg = 0f
    @Volatile private var yawDeg = 0f
    @Volatile private var batteryPct = 86
    @Volatile private var altLimitM = 10
    @Volatile private var lowBatPct = 15
    @Volatile private var calibratingImu = false
    @Volatile private var calStartMs = 0L

    private var frameSeq = 1
    private var rxThread: Thread? = null
    private var tlmThread: Thread? = null
    private var vidThread: Thread? = null

    fun start(): Int {
        if (running) return port
        val cSock = DatagramSocket(listenPort, InetAddress.getByName(host)).apply { soTimeout = 300 }
        val vSock = DatagramSocket(0, InetAddress.getByName(host))
        ctrlSock = cSock
        vidSock = vSock
        port = cSock.localPort
        running = true

        rxThread = Thread(::rxLoop, "TelloSimRx").apply { isDaemon = true; start() }
        tlmThread = Thread(::tlmLoop, "TelloSimTlm").apply { isDaemon = true; start() }
        vidThread = Thread(::vidLoop, "TelloSimVid").apply { isDaemon = true; start() }
        return port
    }

    fun stop() {
        running = false
        try { ctrlSock?.close() } catch (_: Exception) {}
        try { vidSock?.close() } catch (_: Exception) {}
        rxThread?.join(500)
        tlmThread?.join(500)
        vidThread?.join(500)
        ctrlSock = null
        vidSock = null
    }

    private fun rxLoop() {
        val buf = ByteArray(2048)
        val dp = DatagramPacket(buf, buf.size)
        while (running) {
            val s = ctrlSock ?: break
            try {
                dp.length = buf.size
                s.receive(dp)
                val raw = dp.data.copyOf(dp.length)
                peerAddr = dp.address
                peerCtrlPort = dp.port

                if (raw.size >= 11 && String(raw, 0, 9, Charsets.US_ASCII) == "conn_req:") {
                    peerVideoPort = (raw[9].toInt() and 0xFF) or ((raw[10].toInt() and 0xFF) shl 8)
                    val ack = "conn_ack:".toByteArray(Charsets.US_ASCII) + byteArrayOf(
                        (peerVideoPort and 0xFF).toByte(),
                        ((peerVideoPort ushr 8) and 0xFF).toByte()
                    )
                    sendCtrl(ack)
                    emitVideoKeyframe()
                    continue
                }

                if (String(raw, Charsets.US_ASCII) == "emergency") {
                    isFlying = false
                    heightDm = 0f
                    flyMode = 1
                    continue
                }

                val parsed = TelloPacket.parseIncoming(raw)
                if (parsed is TelloPacket.ParseResult.Valid) {
                    handlePacket(parsed.packet)
                } else if (parsed is TelloPacket.ParseResult.TextReply) {
                    sendCtrl("ok".toByteArray(Charsets.US_ASCII))
                }
            } catch (_: SocketTimeoutException) {
            } catch (_: Exception) {
                if (!running) break
            }
        }
    }

    private fun handlePacket(pkt: TelloPacket.ParsedPacket) {
        when (pkt.cmdId) {
            TelloCommands.CMD_STICK -> {
                if (pkt.payload.size >= 6) {
                    var packed = 0L
                    for (i in 0 until 6) {
                        packed = packed or ((pkt.payload[i].toLong() and 0xFFL) shl (8 * i))
                    }
                    val r = (((packed and 0x7FFL).toInt() - 1024) / 660f)
                    val p = ((((packed ushr 11) and 0x7FFL).toInt() - 1024) / 660f)
                    val t = ((((packed ushr 22) and 0x7FFL).toInt() - 1024) / 660f)
                    val y = ((((packed ushr 33) and 0x7FFL).toInt() - 1024) / 660f)
                    if (isFlying) {
                        heightDm = (heightDm + t * 0.6f).coerceIn(2f, altLimitM * 10f)
                        yawDeg = (yawDeg + y * 2.5f) % 360f
                        rollDeg = (r * 12f)
                        pitchDeg = (-p * 12f)
                        speedN = p * 25f
                        speedE = r * 25f
                    }
                }
            }
            TelloCommands.CMD_TAKEOFF -> {
                isFlying = true
                heightDm = 12f
                flyMode = 6
                sendAck(pkt, byteArrayOf(0x00))
            }
            TelloCommands.CMD_LAND -> {
                val cancel = pkt.payload.isNotEmpty() && pkt.payload[0] == 1.toByte()
                if (!cancel) {
                    isFlying = false
                    heightDm = 0f
                    flyMode = 1
                    rollDeg = 0f
                    pitchDeg = 0f
                }
                sendAck(pkt, byteArrayOf(0x00))
            }
            TelloCommands.CMD_THROW_AND_GO -> {
                isFlying = true
                heightDm = 14f
                flyMode = 24
                sendAck(pkt, byteArrayOf(0x00))
            }
            TelloCommands.CMD_PALM_LAND -> {
                isFlying = false
                heightDm = 0f
                flyMode = 1
                sendAck(pkt, byteArrayOf(0x00))
            }
            TelloCommands.CMD_BOUNCE -> {
                val active = pkt.payload.isNotEmpty() && pkt.payload[0] == 0x30.toByte()
                if (active) { isFlying = true; heightDm = 8f; flyMode = 34 } else flyMode = if (isFlying) 6 else 1
                sendAck(pkt, byteArrayOf(0x00))
            }
            TelloCommands.CMD_FLIP, TelloCommands.CMD_TAKE_PICTURE,
            TelloCommands.CMD_VIDEO_ENCODER_RATE, TelloCommands.CMD_VIDEO_MODE,
            TelloCommands.CMD_EXPOSURE, TelloCommands.CMD_TIME -> sendAck(pkt, byteArrayOf(0x00))
            TelloCommands.CMD_VIDEO_START -> emitVideoKeyframe()
            TelloCommands.CMD_VERSION -> sendAck(pkt, "01.04.92.01-SIM".toByteArray(Charsets.US_ASCII))
            TelloCommands.CMD_ALT_LIMIT_SET -> {
                if (pkt.payload.isNotEmpty()) altLimitM = pkt.payload[0].toInt() and 0xFF
                sendAck(pkt, byteArrayOf(0x00))
            }
            TelloCommands.CMD_ALT_LIMIT_QUERY -> sendAck(pkt, byteArrayOf(0x00, altLimitM.toByte()))
            TelloCommands.CMD_LOW_BAT_SET -> {
                if (pkt.payload.isNotEmpty()) lowBatPct = pkt.payload[0].toInt() and 0xFF
                sendAck(pkt, byteArrayOf(0x00))
            }
            TelloCommands.CMD_LOW_BAT_QUERY -> sendAck(pkt, byteArrayOf(0x00, lowBatPct.toByte()))
            TelloCommands.CMD_CALIBRATE -> {
                val payloadType = if (pkt.payload.isNotEmpty()) pkt.payload[0].toInt() and 0xFF else 0
                if (payloadType == 0) {
                    calibratingImu = true
                    calStartMs = System.currentTimeMillis()
                }
                sendAck(pkt, byteArrayOf(0x00))
            }
            TelloCommands.CMD_CALIBRATION_START -> {
                calibratingImu = true
                calStartMs = System.currentTimeMillis()
                sendAck(pkt, byteArrayOf(0x00))
            }
            TelloCommands.CMD_CALIBRATION_STATUS -> {
                val elapsed = ((System.currentTimeMillis() - calStartMs).coerceAtLeast(0L) / 1000.0)
                val step = (elapsed / 0.55).toInt().coerceIn(0, 6)
                val mask = ((1 shl step) - 1) and 0x3F
                val pct = ((step * 100) / 6).coerceIn(0, 100)
                if (pct >= 100) calibratingImu = false
                sendAck(pkt, byteArrayOf(0x00, mask.toByte(), 0x00, pct.toByte(), 0x00))
            }
        }
    }

    private fun tlmLoop() {
        var tickCount = 0L
        while (running) {
            if (peerAddr != null) {
                tickCount++
                val fd = ByteArray(24)
                val bb = ByteBuffer.wrap(fd).order(ByteOrder.LITTLE_ENDIAN)
                bb.putShort(0, heightDm.toInt().toShort())
                bb.putShort(2, speedN.toInt().toShort())
                bb.putShort(4, speedE.toInt().toShort())
                bb.putShort(6, 0)
                bb.putShort(8, (tickCount * 2).toInt().toShort())
                fd[10] = 0x3F
                fd[11] = if (calibratingImu) 1 else 0
                fd[12] = batteryPct.toByte()
                bb.putShort(13, 820)
                bb.putShort(15, 640)
                fd[17] = (if (isFlying) 0x09 else 0x02).toByte()
                fd[18] = flyMode.toByte()
                sendCtrl(TelloPacket.buildPacket(TelloCommands.CMD_FLIGHT_DATA, 0x60, 0, fd))

                val t = System.currentTimeMillis() / 1000.0
                val accX: Float
                val accY: Float
                val accZ: Float
                if (calibratingImu) {
                    val step = (((System.currentTimeMillis() - calStartMs) / 550L).toInt()).coerceIn(0, 5)
                    val vecs = arrayOf(
                        floatArrayOf(0f, 0f, -1f),
                        floatArrayOf(0f, -1f, 0f),
                        floatArrayOf(0f, 1f, 0f),
                        floatArrayOf(-1f, 0f, 0f),
                        floatArrayOf(1f, 0f, 0f),
                        floatArrayOf(0f, 0f, 1f)
                    )
                    accX = vecs[step][0]; accY = vecs[step][1]; accZ = vecs[step][2]
                } else {
                    accX = (0.02 * sin(t)).toFloat()
                    accY = (0.02 * cos(t)).toFloat()
                    accZ = -1.0f
                }
                val imuPkt = buildXorImuPacket(tickCount, accX, accY, accZ, rollDeg, pitchDeg, yawDeg, (heightDm * 100f).toInt().coerceAtLeast(180))
                sendCtrl(TelloPacket.buildPacket(TelloCommands.CMD_LOG_DATA, 0x50, 0, imuPkt))
                if (tickCount % 5L == 0L) {
                    sendCtrl(TelloPacket.buildPacket(TelloCommands.CMD_WIFI_MSG, 0x60, 0, byteArrayOf(92)))
                }
            }
            try { Thread.sleep(100) } catch (_: InterruptedException) { break }
        }
    }

    private fun vidLoop() {
        while (running) {
            if (peerAddr != null) {
                emitVideoKeyframe()
            }
            try { Thread.sleep(160) } catch (_: InterruptedException) { break }
        }
    }

    @Synchronized
    private fun emitVideoKeyframe() {
        val addr = peerAddr ?: return
        val vs = vidSock ?: return
        val vp = peerVideoPort
        if (vp <= 0) return
        try {
            // Simula o comportamento exato do Tello real: SPS, PPS e IDR em `frameSeq` separados!
            val seqSps = nextFrameSeq()
            val pSps = ByteArray(2 + SPS_NAL.size).also {
                it[0] = seqSps.toByte(); it[1] = 0x80.toByte()
                System.arraycopy(SPS_NAL, 0, it, 2, SPS_NAL.size)
            }
            vs.send(DatagramPacket(pSps, pSps.size, addr, vp))

            val seqPps = nextFrameSeq()
            val pPps = ByteArray(2 + PPS_NAL.size).also {
                it[0] = seqPps.toByte(); it[1] = 0x80.toByte()
                System.arraycopy(PPS_NAL, 0, it, 2, PPS_NAL.size)
            }
            vs.send(DatagramPacket(pPps, pPps.size, addr, vp))

            val seqIdr = nextFrameSeq()
            val chunkSize = 600
            var off = 0
            var frag = 0
            while (off < IDR_NAL.size) {
                val len = minOf(chunkSize, IDR_NAL.size - off)
                val isLast = (off + len) >= IDR_NAL.size
                val b1 = frag or (if (isLast) 0x80 else 0x00)
                val pkt = ByteArray(2 + len)
                pkt[0] = seqIdr.toByte()
                pkt[1] = b1.toByte()
                System.arraycopy(IDR_NAL, off, pkt, 2, len)
                vs.send(DatagramPacket(pkt, pkt.size, addr, vp))
                off += len
                frag++
            }
        } catch (_: Exception) {
        }
    }

    private fun nextFrameSeq(): Int {
        frameSeq = (frameSeq + 1) and 0xFF
        return frameSeq
    }

    private fun sendAck(req: TelloPacket.ParsedPacket, payload: ByteArray) {
        sendCtrl(TelloPacket.buildPacket(req.cmdId, TelloCommands.PT_SET_68, req.seqNum, payload))
    }

    private fun sendCtrl(data: ByteArray) {
        val a = peerAddr ?: return
        val s = ctrlSock ?: return
        if (peerCtrlPort <= 0) return
        try {
            s.send(DatagramPacket(data, data.size, a, peerCtrlPort))
        } catch (_: Exception) {
        }
    }

    private fun buildXorImuPacket(
        tick: Long,
        accX: Float,
        accY: Float,
        accZ: Float,
        rollDeg: Float,
        pitchDeg: Float,
        yawDeg: Float,
        tofMm: Int
    ): ByteArray {
        val body = ByteArray(88)
        val bbb = ByteBuffer.wrap(body).order(ByteOrder.LITTLE_ENDIAN)
        bbb.putFloat(20, accX); bbb.putFloat(24, accY); bbb.putFloat(28, accZ)
        val rRad = Math.toRadians(rollDeg / 2.0)
        val pRad = Math.toRadians(pitchDeg / 2.0)
        val yRad = Math.toRadians(yawDeg / 2.0)
        val cr = cos(rRad); val sr = sin(rRad)
        val cp = cos(pRad); val sp = sin(pRad)
        val cy = cos(yRad); val sy = sin(yRad)
        bbb.putFloat(48, (cr * cp * cy + sr * sp * sy).toFloat())
        bbb.putFloat(52, (sr * cp * cy - cr * sp * sy).toFloat())
        bbb.putFloat(56, (cr * sp * cy + sr * cp * sy).toFloat())
        bbb.putFloat(60, (cr * cp * sy - sr * sp * cy).toFloat())

        val xorKey = (tick and 0xFFL).toInt()
        val recLen = 12 + body.size
        val imuBlk = ByteArray(recLen)
        imuBlk[0] = 0x55
        imuBlk[1] = (recLen and 0xFF).toByte()
        imuBlk[2] = ((recLen ushr 8) and 0xFF).toByte()
        imuBlk[4] = (LogDataParser.RECORD_IMU_ATTI and 0xFF).toByte()
        imuBlk[5] = ((LogDataParser.RECORD_IMU_ATTI ushr 8) and 0xFF).toByte()
        ByteBuffer.wrap(imuBlk, 6, 4).order(ByteOrder.LITTLE_ENDIAN).putInt(tick.toInt())
        for (i in body.indices) imuBlk[10 + i] = ((body[i].toInt() and 0xFF) xor xorKey).toByte()

        val tofBlk = ByteArray(14)
        tofBlk[0] = 0x55
        tofBlk[1] = 14
        tofBlk[4] = (LogDataParser.RECORD_TOF and 0xFF).toByte()
        ByteBuffer.wrap(tofBlk, 6, 4).order(ByteOrder.LITTLE_ENDIAN).putInt(tick.toInt())
        val tofLo = tofMm and 0xFF
        val tofHi = (tofMm ushr 8) and 0xFF
        tofBlk[10] = (tofLo xor xorKey).toByte()
        tofBlk[11] = (tofHi xor xorKey).toByte()

        return byteArrayOf(0x01) + imuBlk + tofBlk
    }

    companion object {
        private fun hexToBytes(hex: String): ByteArray {
            val out = ByteArray(hex.length / 2)
            var i = 0
            while (i < hex.length) {
                out[i / 2] = hex.substring(i, i + 2).toInt(16).toByte()
                i += 2
            }
            return out
        }

        // H.264 Baseline 320x240 gerado via PyAV libx264 (SPS + PPS + 3 slices IDR)
        val SPS_NAL = hexToBytes("000000016742c00dda0507e840000003004000000ca3c50aa8")
        val PPS_NAL = hexToBytes("0000000168ce0fc8")
        val IDR_NAL = hexToBytes(
            "000000016588843a118a00023471c000b4700193939393939393939393939393939393939393ae16c0010000400002042441205f2c8dcdca4dd0200b38003e4437743191c5f52b20000b007064b0e00058038325c80002c01c19721c000b007065cfe103b0c10001629400e04d231f6a20b0e5901e5b9800b29bdaf07820a020004c04964000153009736b6b6b6b6b6b6b6b6b6b6b6b6b6b6b6b0ba800200304368c6a9b61c5c25511a751f800fc864385c308349dda120005c182891d399bcb0002c0002012c100005803032e038001600010096038001600c0cb81057a040005432970038f6e880e9020e5c800c408b3c633f1448002013ee27ae9ebaebaebaebaebaebaebaebae67bd3d74f5d75d75d75d75d75d75d75d74f4f5d3d75d75d75d75d75d75d75d75d3d3e" +
                "000000016503288843a118a00023471c000b4700186301c000412c00040bc001406932070002c01c19721c000b007065cfe1c000b007065c870002c01c1973f10026880002002016070f2dcc38796e6070002a6012e61c000a9804b99393939393939393939393939393939386301c0004008038002c0d267838001600010096038001600c0cb80e00058000402580e0005803032e7838001600010096038001600c0cb80e00058000402580e0005803032e08009a20000800005c0e20e5c871072e40e004027dc87002013ee08cb7fae9ebaebaebaebaebaebaebaebae9e9eba785b0040001d010638ebaeb8fcfff07000260004320e0004c0008670949842427a7068872e352e1c41859675fed6d6d6d6d6d6d6d6d6d6d6d6d617500049b68002028994a6cb0c30cfff800ee2511886100b4bd5e2c000900014cfc0cb411636b702b15c23b2e01bffc21a4dc9e9eba7ae9696969696969696969696969696969e9eba7aebaebaebaebaebaebaebaeba7a7c0" +
                "000000016501922210e846280008d1c70002d1c00618c07000104b000102f000501a4c81c000b007065c870002c01c1973f870002c01c19721c000b007065cfc4009a2000080080581c3cb730e1e5b981c000a9804b9870002a6012e64e4e4e4e4e4e4e4e4e4e4e4e4e4e4e4e18c07000100200e000b03499e0e00058000402580e0005803032e038001600010096038001600c0cb9e0e00058000402580e0005803032e038001600010096038001600c0cb820026880002000017038839721c41cb903801009f721c00804fb8232dfeba7aebaebaebaebaebaebaebaeba7a7ae9ebaebaebaebaebaebaebaebae9e9eb859c0010018298d3283a7dd68249d391a8ff800fc82740ab20c24df57a24000b0385123877316000580004024c838001600010093240001600c0c961c000b006064b083dd020002a60cbc028cf2d3e421e97800f395f11ccc2e8e20081be59d79ed6d6d6d6d6d6d6d6d6d6d6d6d6d6d6165000408e75328013333405993e34bbfc1c000b000080499070002c0002012640e00058030325870002c018192c01084431c02859036d5e2c000b03851c0a64002622133218c144f2da22102cb82000201d8d81c41cb900d97b8a2240e004027dc80041a190d8ca3fbd3d76b6b6b6b6b6b6b6b6b6b6b6b6b6b6b6b6b6baf0"
        )
    }
}
