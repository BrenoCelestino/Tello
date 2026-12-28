package com.tellomodern.controller.network

import com.tellomodern.controller.logging.TelloLogCollector
import com.tellomodern.controller.logging.TelloLogManager
import com.tellomodern.controller.protocol.CalibrationStatus
import com.tellomodern.controller.protocol.FlightData
import com.tellomodern.controller.protocol.ImuTelemetry
import com.tellomodern.controller.protocol.LogDataParser
import com.tellomodern.controller.protocol.PhotoDownloadSession
import com.tellomodern.controller.protocol.TelloCommands
import com.tellomodern.controller.protocol.TelloPacket
import com.tellomodern.controller.video.TelloVideoDecoder
import com.tellomodern.controller.video.VideoReassembler
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Motor de comunicação UDP em tempo real para o Ryze/DJI Tello (Modo Real & Simulador Local).
 */
class TelloControllerClient(
    private val logManager: TelloLogManager,
    private val droneHost: String = TelloCommands.DRONE_DEFAULT_IP,
    private val dronePort: Int = TelloCommands.DRONE_COMMAND_PORT,
    private val localControlPort: Int = 0,
    private val localVideoPort: Int = TelloCommands.DEFAULT_VIDEO_PORT,
    private val socketBinder: ((DatagramSocket) -> Unit)? = null
) {

    enum class ConnectionState {
        DISCONNECTED,
        CONNECTING,
        CONNECTED
    }

    data class TelloSnapshot(
        val mode: String = "real",
        val host: String = TelloCommands.DRONE_DEFAULT_IP,
        val commandPort: Int = TelloCommands.DRONE_COMMAND_PORT,
        val videoPort: Int = TelloCommands.DEFAULT_VIDEO_PORT,
        val connectionState: ConnectionState = ConnectionState.DISCONNECTED,
        val flightData: FlightData = FlightData(),
        val imu: ImuTelemetry = ImuTelemetry(),
        val wifiSignal: Int = 0,
        val firmwareVersion: String = "--",
        val altLimitMeters: Int = 10,
        val lowBatThresholdPct: Int = 15,
        val fastMode: Boolean = false,
        val videoBitrate: TelloCommands.VideoBitrate = TelloCommands.VideoBitrate.RATE_3M,
        val videoZoom169: Boolean = false,
        val exposureLevel: Int = 0,
        val bounceActive: Boolean = false,
        val calibrationStatus: CalibrationStatus? = null,
        val gravityCalibrationRemainingSec: Double = 0.0,
        val lastRttMs: Long = 0,
        val videoFps: Int = 0,
        val videoKbps: Int = 0,
        val videoPacketLoss: Int = 0,
        val videoDatagramsRx: Int = 0,
        val videoDebug: TelloVideoDecoder.VideoDebugStats = TelloVideoDecoder.VideoDebugStats(),
        val recording: TelloVideoDecoder.RecordingStatus = TelloVideoDecoder.RecordingStatus(),
        val lastCommandLabel: String = "Pronto",
        val stickRoll: Float = 0f,
        val stickPitch: Float = 0f,
        val stickThrottle: Float = 0f,
        val stickYaw: Float = 0f
    )

    var onVideoFrame: ((ByteArray) -> Unit)? = null
    var onPhotoReceived: ((ByteArray) -> Unit)? = null
    var controllerConnectedProvider: (() -> Boolean)? = null

    private val reassembler = VideoReassembler()
    private val _snapshot = MutableStateFlow(TelloSnapshot())
    val snapshot: StateFlow<TelloSnapshot> = _snapshot.asStateFlow()

    @Volatile private var running = false
    @Volatile private var activeMode = "real"
    @Volatile private var activeHost = droneHost
    @Volatile private var activeDronePort = dronePort
    @Volatile private var activeVideoPort = localVideoPort
    @Volatile private var localCtrlIp = "127.0.0.1"
    @Volatile private var activeCtrlPort = 0

    @Volatile private var stickRoll = 0f
    @Volatile private var stickPitch = 0f
    @Volatile private var stickThrottle = 0f
    @Volatile private var stickYaw = 0f
    @Volatile private var fastMode = false
    @Volatile private var controllerFastHold = false

    @Volatile private var lastPacketRxMs = 0L
    @Volatile private var lastConnReqTxMs = 0L
    @Volatile private var lastVideoStartTxMs = 0L
    @Volatile private var lastVideoKfReqMs = 0L
    @Volatile private var lastCalPollMs = 0L
    @Volatile private var calibrationPolling = false
    @Volatile private var gravityCalUntilMs = 0L
    @Volatile private var firstVideoRxLogged = false
    @Volatile private var lastVideoLossLogged = 0

    private val seqCounter = AtomicInteger(0x01E4)
    private val pendingCmds = ConcurrentHashMap<Long, Pair<Int, Long>>()
    private val photoSessions = ConcurrentHashMap<Int, PhotoDownloadSession>()

    @Volatile private var controlSocket: DatagramSocket? = null
    @Volatile private var videoSocket: DatagramSocket? = null

    private var droneAddress: InetAddress? = null
    private var scheduler: ScheduledExecutorService? = null
    private var controlRxThread: Thread? = null
    private var videoRxThread: Thread? = null

    fun setSticks(roll: Float, pitch: Float, throttle: Float, yaw: Float, fastHold: Boolean? = null) {
        stickRoll = roll.coerceIn(-1f, 1f)
        stickPitch = pitch.coerceIn(-1f, 1f)
        stickThrottle = throttle.coerceIn(-1f, 1f)
        stickYaw = yaw.coerceIn(-1f, 1f)
        if (fastHold != null) {
            controllerFastHold = fastHold
        }
        updateSnapshot {
            it.copy(
                stickRoll = stickRoll,
                stickPitch = stickPitch,
                stickThrottle = stickThrottle,
                stickYaw = stickYaw,
                fastMode = fastMode || controllerFastHold
            )
        }
    }

    fun resetSticks() {
        stickRoll = 0f
        stickPitch = 0f
        stickThrottle = 0f
        stickYaw = 0f
        controllerFastHold = false
        updateSnapshot {
            it.copy(
                stickRoll = 0f,
                stickPitch = 0f,
                stickThrottle = 0f,
                stickYaw = 0f,
                fastMode = fastMode
            )
        }
    }

    fun toggleFastMode(): Boolean {
        fastMode = !fastMode
        updateSnapshot { it.copy(fastMode = fastMode || controllerFastHold) }
        logManager.log(
            TelloLogManager.Level.INFO,
            TelloLogManager.Category.CMD,
            "Modo de velocidade alterado",
            if (fastMode) "FAST (Sport)" else "NORMAL (Precisão)"
        )
        return fastMode
    }

    fun updateVideoDecoderStats(stats: TelloVideoDecoder.VideoDebugStats) {
        updateSnapshot { it.copy(videoDebug = stats) }
        logManager.collector?.updateVideoCounters(
            datagramsRx = reassembler.datagramsRx,
            bytesRx = reassembler.bytesRxTotal,
            sps = stats.spsCount,
            pps = stats.ppsCount,
            idr = stats.idrCount,
            decoded = stats.framesDecoded,
            decodeErrors = stats.decodeErrors,
            packetLoss = reassembler.packetLoss
        )
    }

    fun updateRecordingStatus(rec: TelloVideoDecoder.RecordingStatus) {
        updateSnapshot { it.copy(recording = rec) }
    }

    fun onDecoderPipelineEvent(eventType: String, summary: String, payload: ByteArray) {
        logManager.collector?.recordVideoEvent(
            eventType = eventType,
            summary = summary,
            data = payload,
            srcIp = activeHost,
            srcPort = activeDronePort,
            localPort = activeVideoPort,
            isRawDatagram = false
        )
    }

    @JvmOverloads
    @Synchronized
    fun connect(
        host: String = droneHost,
        commandPort: Int = dronePort,
        videoPort: Int = localVideoPort,
        mode: String = "real"
    ) {
        if (running) return
        running = true
        activeMode = mode
        activeHost = host
        activeDronePort = commandPort
        activeVideoPort = videoPort
        resetSticks()
        reassembler.reset()
        pendingCmds.clear()
        photoSessions.clear()
        calibrationPolling = false
        gravityCalUntilMs = 0L
        firstVideoRxLogged = false
        lastVideoLossLogged = 0
        lastPacketRxMs = System.currentTimeMillis()
        lastConnReqTxMs = 0L
        lastVideoStartTxMs = 0L
        lastVideoKfReqMs = 0L

        updateSnapshot {
            it.copy(
                mode = mode,
                host = host,
                commandPort = commandPort,
                videoPort = videoPort,
                connectionState = ConnectionState.CONNECTING,
                calibrationStatus = null,
                gravityCalibrationRemainingSec = 0.0,
                videoFps = 0,
                videoKbps = 0,
                videoPacketLoss = 0,
                videoDatagramsRx = 0,
                videoDebug = TelloVideoDecoder.VideoDebugStats(),
                lastCommandLabel = "Conectando ($host:$commandPort)..."
            )
        }

        try {
            droneAddress = InetAddress.getByName(host)
            val cSock = DatagramSocket(localControlPort).apply {
                reuseAddress = true
                soTimeout = 500
                receiveBufferSize = 256 * 1024
                socketBinder?.invoke(this)
            }
            val vSock = DatagramSocket(null).apply {
                reuseAddress = true
                bind(java.net.InetSocketAddress(videoPort))
                soTimeout = 500
                receiveBufferSize = 512 * 1024
                socketBinder?.invoke(this)
            }
            activeCtrlPort = cSock.localPort
            activeVideoPort = vSock.localPort
            localCtrlIp = if (host == "127.0.0.1") "127.0.0.1" else "0.0.0.0"

            if (mode == "real") {
                try {
                    val wake = byteArrayOf(0x00)
                    vSock.send(DatagramPacket(wake, wake.size, droneAddress, activeDronePort))
                } catch (_: Exception) {
                }
            }

            controlSocket = cSock
            videoSocket = vSock

            updateSnapshot { it.copy(videoPort = activeVideoPort) }
            logManager.collector?.updateConnectionMeta(
                mode = mode,
                host = host,
                commandPort = commandPort,
                videoPort = activeVideoPort
            )
            logManager.log(
                TelloLogManager.Level.INFO,
                TelloLogManager.Category.SYS,
                "Iniciando sessão Tello",
                "Modo=$mode Destino=$host:$commandPort Porta vídeo=:$activeVideoPort"
            )

            controlRxThread = Thread(::controlRxLoop, "TelloControlRx").apply { isDaemon = true; start() }
            videoRxThread = Thread(::videoRxLoop, "TelloVideoRx").apply { isDaemon = true; start() }
            scheduler = Executors.newSingleThreadScheduledExecutor { r ->
                Thread(r, "TelloStick50Hz").apply { isDaemon = true }
            }
            scheduler?.scheduleAtFixedRate(::tick50Hz, 0L, 20L, TimeUnit.MILLISECONDS)
        } catch (e: Exception) {
            logManager.log(
                TelloLogManager.Level.ERROR,
                TelloLogManager.Category.ERR,
                "Falha ao abrir sockets UDP",
                e.message ?: e.javaClass.simpleName
            )
            disconnect()
        }
    }

    @Synchronized
    fun disconnect() {
        val wasRunning = running
        running = false
        calibrationPolling = false
        gravityCalUntilMs = 0L
        resetSticks()
        scheduler?.shutdownNow()
        scheduler = null
        try { controlSocket?.close() } catch (_: Exception) {}
        try { videoSocket?.close() } catch (_: Exception) {}
        controlSocket = null
        videoSocket = null
        controlRxThread = null
        videoRxThread = null
        pendingCmds.clear()
        photoSessions.clear()

        updateSnapshot {
            it.copy(
                connectionState = ConnectionState.DISCONNECTED,
                videoFps = 0,
                videoKbps = 0,
                gravityCalibrationRemainingSec = 0.0,
                lastCommandLabel = "Desconectado"
            )
        }
        if (wasRunning) {
            logManager.log(
                TelloLogManager.Level.INFO,
                TelloLogManager.Category.SYS,
                "Sessão encerrada",
                "Sockets fechados e sticks zerados"
            )
        }
    }

    private fun nextSeq(): Int {
        while (true) {
            val cur = seqCounter.get()
            val next = ((cur + 1) and 0xFFFF).let { if (it == 0) 1 else it }
            if (seqCounter.compareAndSet(cur, next)) return next
        }
    }

    private fun key(cmdId: Int, seqNum: Int): Long =
        ((cmdId.toLong() and 0xFFFFL) shl 16) or (seqNum.toLong() and 0xFFFFL)

    fun takeoff() {
        val seq = nextSeq()
        sendBinary(TelloCommands.CMD_TAKEOFF, seq, "DECOLAR", TelloCommands.buildTakeoff(seq), trackAck = true)
    }

    @JvmOverloads
    fun land(cancel: Boolean = false) {
        val seq = nextSeq()
        val label = if (cancel) "CANCELAR POUSO" else "POUSAR"
        sendBinary(TelloCommands.CMD_LAND, seq, label, TelloCommands.buildLand(seq, cancel), trackAck = true)
    }

    fun cancelLand() {
        resetSticks()
        land(cancel = true)
    }

    fun takeoffOrLand() {
        if (_snapshot.value.flightData.isFlying) land(cancel = false) else takeoff()
    }

    fun throwAndGo() {
        val seq = nextSeq()
        sendBinary(TelloCommands.CMD_THROW_AND_GO, seq, "THROW & GO", TelloCommands.buildThrowAndGo(seq), trackAck = true)
    }

    fun palmLand() {
        val seq = nextSeq()
        sendBinary(TelloCommands.CMD_PALM_LAND, seq, "PALM LAND", TelloCommands.buildPalmLand(seq), trackAck = true)
    }

    fun toggleBounce(): Boolean {
        val next = !_snapshot.value.bounceActive
        val seq = nextSeq()
        updateSnapshot { it.copy(bounceActive = next) }
        sendBinary(
            TelloCommands.CMD_BOUNCE,
            seq,
            if (next) "BOUNCE ON" else "BOUNCE OFF",
            TelloCommands.buildBounce(seq, next),
            trackAck = true
        )
        return next
    }

    fun flip(direction: TelloCommands.FlipDirection) {
        val seq = nextSeq()
        sendBinary(TelloCommands.CMD_FLIP, seq, "FLIP ${direction.label}", TelloCommands.buildFlip(seq, direction), trackAck = true)
    }

    fun takePicture() {
        val seq = nextSeq()
        sendBinary(TelloCommands.CMD_TAKE_PICTURE, seq, "FOTO", TelloCommands.buildTakePicture(seq), trackAck = true)
    }

    fun requestVideoKeyframe() {
        sendBinary(TelloCommands.CMD_VIDEO_START, 0, "Solicitar Keyframe Vídeo", TelloCommands.buildStartVideo(0), quietUi = true)
    }

    fun emergencyStop() {
        resetSticks()
        val raw = TelloCommands.buildEmergency()
        sendRaw(raw, label = "EMERGENCY", summary = "emergency")
        updateSnapshot { it.copy(lastCommandLabel = "EMERGÊNCIA ENVIADA") }
        logManager.log(
            TelloLogManager.Level.WARN,
            TelloLogManager.Category.CMD,
            "EMERGENCY STOP",
            "Comando ASCII 'emergency' disparado — corte imediato de motores",
            hexPayload = TelloPacket.toHex(raw)
        )
    }

    fun setVideoBitrate(bitrate: TelloCommands.VideoBitrate) {
        updateSnapshot { it.copy(videoBitrate = bitrate) }
        val seq = nextSeq()
        sendBinary(TelloCommands.CMD_VIDEO_ENCODER_RATE, seq, "Bitrate ${bitrate.label}", TelloCommands.buildSetVideoBitrate(seq, bitrate), trackAck = true)
    }

    fun setVideoMode(zoom169: Boolean) {
        updateSnapshot { it.copy(videoZoom169 = zoom169) }
        val seq = nextSeq()
        sendBinary(
            TelloCommands.CMD_VIDEO_MODE,
            seq,
            if (zoom169) "Vídeo 16:9 Zoom" else "Vídeo 4:3 Wide",
            TelloCommands.buildSetVideoMode(seq, zoom169),
            trackAck = true
        )
    }

    fun setExposure(level: Int) {
        val clamped = level.coerceIn(0, 2)
        updateSnapshot { it.copy(exposureLevel = clamped) }
        val seq = nextSeq()
        sendBinary(TelloCommands.CMD_EXPOSURE, seq, "Exposição $clamped", TelloCommands.buildSetExposure(seq, clamped), trackAck = true)
    }

    fun setAltLimit(meters: Int) {
        val clamped = meters.coerceIn(2, 30)
        val seq = nextSeq()
        sendBinary(TelloCommands.CMD_ALT_LIMIT_SET, seq, "Limite Alt ${clamped}m", TelloCommands.buildSetAltLimit(seq, clamped), trackAck = true)
        val qSeq = nextSeq()
        sendBinary(TelloCommands.CMD_ALT_LIMIT_QUERY, qSeq, "Consultar Alt", TelloCommands.buildQueryAltLimit(qSeq), trackAck = true, quietUi = true)
    }

    fun setLowBatteryThreshold(percent: Int) {
        val clamped = percent.coerceIn(10, 50)
        val seq = nextSeq()
        sendBinary(TelloCommands.CMD_LOW_BAT_SET, seq, "Bateria Baixa $clamped%", TelloCommands.buildSetLowBatThreshold(seq, clamped), trackAck = true)
        val qSeq = nextSeq()
        sendBinary(TelloCommands.CMD_LOW_BAT_QUERY, qSeq, "Consultar Bateria Baixa", TelloCommands.buildQueryLowBatThreshold(qSeq), trackAck = true, quietUi = true)
    }

    fun startImuCalibration() {
        updateSnapshot { it.copy(calibrationStatus = CalibrationStatus(stepMask = 0, progress = 0)) }
        calibrationPolling = true
        val seq1 = nextSeq()
        sendBinary(TelloCommands.CMD_CALIBRATE, seq1, "Calibrar IMU (0x1054)", TelloCommands.buildCalibrateImu(seq1), trackAck = true)
        val seq2 = nextSeq()
        sendBinary(TelloCommands.CMD_CALIBRATION_START, seq2, "Iniciar Rotina IMU (0x005A)", TelloCommands.buildStartCalibration(seq2), trackAck = false)
    }

    fun stopImuCalibration() {
        calibrationPolling = false
    }

    fun startGravityCalibration() {
        resetSticks()
        gravityCalUntilMs = System.currentTimeMillis() + 15_000L
        updateSnapshot { it.copy(gravityCalibrationRemainingSec = 15.0) }
        val seq = nextSeq()
        sendBinary(
            TelloCommands.CMD_CALIBRATE,
            seq,
            "Calibrar Centro de Gravidade (CoG)",
            TelloCommands.buildCalibrateGravity(seq),
            trackAck = true
        )
    }

    fun sendRawSdkCommand(text: String) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        val raw = TelloCommands.buildTextCommand(clean)
        sendRaw(raw, label = "TEXT_SDK", summary = clean)
        logManager.log(
            TelloLogManager.Level.INFO,
            TelloLogManager.Category.TX,
            "Texto SDK",
            clean,
            hexPayload = TelloPacket.toHex(raw)
        )
    }

    private fun tick50Hz() {
        if (!running) return
        val now = System.currentTimeMillis()
        val state = _snapshot.value.connectionState

        if (gravityCalUntilMs > 0L) {
            val remSec = ((gravityCalUntilMs - now).coerceAtLeast(0L)) / 1000.0
            if (remSec <= 0.0) gravityCalUntilMs = 0L
            updateSnapshot { it.copy(gravityCalibrationRemainingSec = Math.round(remSec * 10.0) / 10.0) }
        }

        if (state == ConnectionState.CONNECTING) {
            if (now - lastConnReqTxMs >= 850L) {
                lastConnReqTxMs = now
                val req = TelloCommands.buildConnReq(activeVideoPort)
                sendRaw(req, label = "CONN_REQ", summary = "videoPort=$activeVideoPort")
                logManager.log(
                    TelloLogManager.Level.INFO,
                    TelloLogManager.Category.TX,
                    "Handshake conn_req",
                    "Solicitando vídeo na porta $activeVideoPort",
                    hexPayload = TelloPacket.toHex(req)
                )
            }
            return
        }

        if (state == ConnectionState.CONNECTED) {
            if (now - lastPacketRxMs > 4500L) {
                logManager.log(
                    TelloLogManager.Level.WARN,
                    TelloLogManager.Category.ERR,
                    "Timeout de telemetria",
                    "Sem pacotes do drone há >4.5s — reconectando"
                )
                resetSticks()
                updateSnapshot {
                    it.copy(
                        connectionState = ConnectionState.CONNECTING,
                        lastCommandLabel = "Reconectando..."
                    )
                }
                lastConnReqTxMs = 0L
                return
            }

            val effFast = fastMode || controllerFastHold
            val stickPkt = TelloCommands.buildStickPacket(stickRoll, stickPitch, stickThrottle, stickYaw, effFast)
            sendRaw(
                stickPkt,
                label = "STICK 50Hz",
                summary = "R=%.2f P=%.2f T=%.2f Y=%.2f fast=$effFast".format(stickRoll, stickPitch, stickThrottle, stickYaw),
                stickAxes = floatArrayOf(stickRoll, stickPitch, stickThrottle, stickYaw),
                stickFast = effFast
            )
            if (logManager.logVerboseSticks) {
                logManager.log(
                    TelloLogManager.Level.DEBUG,
                    TelloLogManager.Category.TX,
                    "STICK 50Hz",
                    "R=%.2f P=%.2f T=%.2f Y=%.2f fast=$effFast".format(stickRoll, stickPitch, stickThrottle, stickYaw),
                    cmdId = TelloCommands.CMD_STICK,
                    hexPayload = TelloPacket.toHex(stickPkt)
                )
            }

            val vidInterval = if (_snapshot.value.videoDebug.framesDecoded == 0) 500L else 1500L
            if (now - lastVideoStartTxMs >= vidInterval) {
                lastVideoStartTxMs = now
                sendRaw(TelloCommands.buildStartVideo(0), label = "VIDEO_START (poll)", summary = "req_iframe")
            }

            if (calibrationPolling && (now - lastCalPollMs >= 200L)) {
                lastCalPollMs = now
                val seq = nextSeq()
                sendRaw(TelloCommands.buildQueryCalibrationStatus(seq), label = "CALIBRATION_STATUS poll")
            }
        }
    }

    private fun controlRxLoop() {
        val buf = ByteArray(4096)
        val dp = DatagramPacket(buf, buf.size)
        var lastCsvMs = 0L

        while (running) {
            val sock = controlSocket ?: break
            try {
                dp.length = buf.size
                sock.receive(dp)
                lastPacketRxMs = System.currentTimeMillis()
                val raw = dp.data.copyOf(dp.length)
                val peerIp = dp.address?.hostAddress ?: activeHost
                val peerPort = dp.port
                val col = logManager.collector

                when (val parsed = TelloPacket.parseIncoming(raw, raw.size)) {
                    is TelloPacket.ParseResult.ConnAck -> {
                        col?.recordCommPacket(
                            direction = "RX",
                            channel = "CTRL_8889",
                            data = raw,
                            srcIp = peerIp,
                            srcPort = peerPort,
                            dstIp = localCtrlIp,
                            dstPort = activeCtrlPort,
                            kind = "CONN_ACK",
                            cmdLabel = "CONN_ACK",
                            summary = "videoPort=${parsed.videoPort}"
                        )
                        handleConnAck(parsed.videoPort, parsed.raw)
                    }
                    is TelloPacket.ParseResult.Valid -> handleBinaryPacket(parsed.packet, peerIp, peerPort, lastCsvMs) { lastCsvMs = it }
                    is TelloPacket.ParseResult.TextReply -> {
                        col?.recordCommPacket(
                            direction = "RX",
                            channel = "CTRL_8889",
                            data = raw,
                            srcIp = peerIp,
                            srcPort = peerPort,
                            dstIp = localCtrlIp,
                            dstPort = activeCtrlPort,
                            kind = "TEXT",
                            cmdLabel = "TEXT_REPLY",
                            summary = parsed.text
                        )
                        logManager.log(TelloLogManager.Level.INFO, TelloLogManager.Category.RX, "Resposta Texto", parsed.text, hexPayload = TelloPacket.toHex(parsed.raw))
                    }
                    is TelloPacket.ParseResult.Invalid -> {
                        col?.recordCommPacket(
                            direction = "RX",
                            channel = "CTRL_8889",
                            data = raw,
                            srcIp = peerIp,
                            srcPort = peerPort,
                            dstIp = localCtrlIp,
                            dstPort = activeCtrlPort,
                            kind = "INVALID",
                            cmdLabel = "INVALID",
                            summary = parsed.reason
                        )
                        logManager.log(TelloLogManager.Level.WARN, TelloLogManager.Category.ERR, "Pacote inválido descartado", parsed.reason, hexPayload = TelloPacket.toHex(parsed.raw))
                    }
                }
            } catch (_: SocketTimeoutException) {
            } catch (e: Exception) {
                if (running) {
                    logManager.log(TelloLogManager.Level.ERROR, TelloLogManager.Category.ERR, "Erro no socket de controle", e.message ?: e.javaClass.simpleName)
                }
            }
        }
    }

    private fun handleConnAck(videoPort: Int, raw: ByteArray) {
        val alreadyConnected = _snapshot.value.connectionState == ConnectionState.CONNECTED
        updateSnapshot {
            it.copy(
                connectionState = ConnectionState.CONNECTED,
                lastCommandLabel = "Conectado (Vídeo:$videoPort)"
            )
        }
        logManager.log(
            TelloLogManager.Level.INFO,
            TelloLogManager.Category.RX,
            "Handshake conn_ack recebido",
            "Drone pronto! Porta vídeo confirmada=$videoPort",
            hexPayload = TelloPacket.toHex(raw)
        )
        if (!alreadyConnected) {
            val snap = _snapshot.value
            val s1 = nextSeq()
            sendBinary(TelloCommands.CMD_TIME, s1, "Sync Data/Hora", TelloCommands.buildDateTimePacket(s1), quietUi = true)
            val s2 = nextSeq()
            sendBinary(TelloCommands.CMD_EXPOSURE, s2, "Exposição inicial", TelloCommands.buildSetExposure(s2, snap.exposureLevel), quietUi = true)
            val s3 = nextSeq()
            sendBinary(TelloCommands.CMD_VIDEO_ENCODER_RATE, s3, "Bitrate inicial", TelloCommands.buildSetVideoBitrate(s3, snap.videoBitrate), quietUi = true)
            sendBinary(TelloCommands.CMD_VIDEO_START, 0, "Iniciar Stream Vídeo", TelloCommands.buildStartVideo(0), quietUi = true)
            lastVideoStartTxMs = System.currentTimeMillis()
            val s5 = nextSeq()
            sendBinary(TelloCommands.CMD_VERSION, s5, "Consultar Firmware", TelloCommands.buildQueryVersion(s5), trackAck = true, quietUi = true)
            val s6 = nextSeq()
            sendBinary(TelloCommands.CMD_ALT_LIMIT_QUERY, s6, "Consultar Alt Limite", TelloCommands.buildQueryAltLimit(s6), trackAck = true, quietUi = true)
            val s7 = nextSeq()
            sendBinary(TelloCommands.CMD_LOW_BAT_QUERY, s7, "Consultar Bat Baixa", TelloCommands.buildQueryLowBatThreshold(s7), trackAck = true, quietUi = true)
        }
    }

    private fun handleBinaryPacket(
        pkt: TelloPacket.ParsedPacket,
        peerIp: String,
        peerPort: Int,
        lastCsvMs: Long,
        updateLastCsvMs: (Long) -> Unit
    ) {
        val pending = pendingCmds.remove(key(pkt.cmdId, pkt.seqNum))
        var rttMs: Long? = null
        if (pending != null) {
            val rtt = ((System.nanoTime() - pending.second) / 1_000_000L).coerceAtLeast(0L)
            rttMs = rtt
            updateSnapshot { it.copy(lastRttMs = rtt) }
            logManager.log(
                TelloLogManager.Level.INFO,
                TelloLogManager.Category.RX,
                "ACK ${TelloCommands.cmdName(pkt.cmdId)}",
                "seq=0x%04X | RTT=${rtt}ms | len=${pkt.payload.size}B".format(pkt.seqNum),
                cmdId = pkt.cmdId,
                hexPayload = TelloPacket.toHex(pkt.payload)
            )
        }

        var rxSummary = "len=${pkt.payload.size}B"
        when (pkt.cmdId) {
            TelloCommands.CMD_FLIGHT_DATA -> {
                val fd = FlightData.decode(pkt.payload) ?: return
                rxSummary = "Bat=${fd.batteryPercentage}% Alt=${String.format(java.util.Locale.US, "%.1f", fd.heightMeters)}m Mode=${fd.flyModeLabel()}"
                updateSnapshot { it.copy(flightData = fd) }
                val now = System.currentTimeMillis()
                if (now - lastCsvMs >= 200L) {
                    updateLastCsvMs(now)
                    val s = _snapshot.value
                    logManager.recordTelemetryCsv(
                        TelloLogManager.TelemetryCsvRow(
                            timestampMs = now,
                            batteryPct = fd.batteryPercentage,
                            wifiPct = s.wifiSignal,
                            heightM = fd.heightMeters,
                            speedMs = fd.speedMetersPerSec,
                            flyMode = fd.flyMode,
                            rollDeg = s.imu.rollDeg,
                            pitchDeg = s.imu.pitchDeg,
                            yawDeg = s.imu.yawDeg,
                            rttMs = s.lastRttMs,
                            videoFps = s.videoFps,
                            videoKbps = s.videoKbps,
                            connState = s.connectionState.name,
                            mode = s.mode,
                            accX = s.imu.accX,
                            accY = s.imu.accY,
                            accZ = s.imu.accZ,
                            tofMm = s.imu.tofRawDistance,
                            stickR = stickRoll,
                            stickP = stickPitch,
                            stickT = stickThrottle,
                            stickY = stickYaw,
                            videoLoss = s.videoPacketLoss,
                            framesDecoded = s.videoDebug.framesDecoded,
                            decodeErrors = s.videoDebug.decodeErrors,
                            controllerConnected = controllerConnectedProvider?.invoke() ?: false
                        )
                    )
                }
                if (logManager.logVerboseTelemetry) {
                    logManager.log(TelloLogManager.Level.DEBUG, TelloLogManager.Category.TLM, "FLIGHT_DATA", rxSummary, cmdId = pkt.cmdId, hexPayload = TelloPacket.toHex(pkt.payload))
                }
            }
            TelloCommands.CMD_WIFI_MSG -> if (pkt.payload.isNotEmpty()) {
                val strength = pkt.payload[0].toInt() and 0xFF
                rxSummary = "WiFi=$strength%"
                updateSnapshot { it.copy(wifiSignal = strength) }
            }
            TelloCommands.CMD_VERSION -> {
                val ver = String(pkt.payload, Charsets.US_ASCII).trim { it <= ' ' || it == '\u0000' }
                if (ver.isNotEmpty()) {
                    rxSummary = "FW=$ver"
                    updateSnapshot { it.copy(firmwareVersion = ver) }
                    logManager.collector?.updateConnectionMeta(firmwareVersion = ver)
                    logManager.log(TelloLogManager.Level.INFO, TelloLogManager.Category.TLM, "Versão do Firmware", ver, cmdId = pkt.cmdId)
                }
            }
            TelloCommands.CMD_ALT_LIMIT_QUERY -> if (pkt.payload.size >= 2) {
                val alt = pkt.payload[1].toInt() and 0xFF
                if (alt in 1..100) {
                    rxSummary = "altLimit=${alt}m"
                    updateSnapshot { it.copy(altLimitMeters = alt) }
                }
            }
            TelloCommands.CMD_LOW_BAT_QUERY -> if (pkt.payload.size >= 2) {
                val pct = pkt.payload[1].toInt() and 0xFF
                if (pct in 5..90) {
                    rxSummary = "lowBat=$pct%"
                    updateSnapshot { it.copy(lowBatThresholdPct = pct) }
                }
            }
            TelloCommands.CMD_LOG_HEADER -> if (pkt.payload.size >= 2) {
                val logId = (pkt.payload[0].toInt() and 0xFF) or ((pkt.payload[1].toInt() and 0xFF) shl 8)
                rxSummary = "logId=0x%04X".format(logId)
                sendRaw(TelloCommands.buildAckLogHeader(nextSeq(), logId), label = "ACK LOG_HEADER", summary = rxSummary)
            }
            TelloCommands.CMD_LOG_DATA -> {
                val updated = LogDataParser.parseLogData(pkt.payload, _snapshot.value.imu)
                rxSummary = "R=%.1f P=%.1f Y=%.1f".format(updated.rollDeg, updated.pitchDeg, updated.yawDeg)
                updateSnapshot { it.copy(imu = updated) }
            }
            TelloCommands.CMD_CALIBRATION_STATUS -> {
                val cs = CalibrationStatus.decode(pkt.payload)
                if (cs != null) {
                    rxSummary = "progress=${cs.progress}% steps=${cs.stepsDone}/6"
                    updateSnapshot { it.copy(calibrationStatus = cs) }
                    logManager.log(
                        TelloLogManager.Level.INFO,
                        TelloLogManager.Category.TLM,
                        "Calibração IMU",
                        "Progresso=${cs.progress}%% Passos=${cs.stepsDone}/6 mask=0x%02X".format(cs.stepMask),
                        cmdId = pkt.cmdId
                    )
                    if (cs.isDone) calibrationPolling = false
                }
            }
            TelloCommands.CMD_FILE_SIZE -> handleFileSize(pkt)
            TelloCommands.CMD_FILE_DATA -> handleFileData(pkt)
            else -> if (pending == null) {
                logManager.log(
                    TelloLogManager.Level.DEBUG,
                    TelloLogManager.Category.RX,
                    TelloCommands.cmdName(pkt.cmdId),
                    "pt=0x%02X seq=0x%04X len=%d".format(pkt.pacType, pkt.seqNum, pkt.payload.size),
                    cmdId = pkt.cmdId,
                    hexPayload = TelloPacket.toHex(pkt.payload)
                )
            }
        }

        logManager.collector?.recordCommPacket(
            direction = "RX",
            channel = "CTRL_8889",
            data = pkt.raw,
            srcIp = peerIp,
            srcPort = peerPort,
            dstIp = localCtrlIp,
            dstPort = activeCtrlPort,
            kind = TelloCommands.cmdName(pkt.cmdId),
            cmdId = pkt.cmdId,
            cmdLabel = TelloCommands.cmdName(pkt.cmdId),
            pacType = pkt.pacType,
            seqNum = pkt.seqNum,
            rttMs = rttMs,
            summary = rxSummary
        )
    }

    private fun handleFileSize(pkt: TelloPacket.ParsedPacket) {
        if (pkt.payload.size < 7) return
        val size = (pkt.payload[1].toInt() and 0xFF) or
            ((pkt.payload[2].toInt() and 0xFF) shl 8) or
            ((pkt.payload[3].toInt() and 0xFF) shl 16) or
            ((pkt.payload[4].toInt() and 0xFF) shl 24)
        val fileId = (pkt.payload[5].toInt() and 0xFF) or ((pkt.payload[6].toInt() and 0xFF) shl 8)
        if (size > 0) photoSessions[fileId] = PhotoDownloadSession(fileId, size)
        sendRaw(pkt.raw, label = "ACK FILE_SIZE", summary = "fileId=$fileId")
        logManager.log(TelloLogManager.Level.INFO, TelloLogManager.Category.RX, "Início download foto", "fileId=$fileId tamanho=$size bytes", cmdId = pkt.cmdId)
    }

    private fun handleFileData(pkt: TelloPacket.ParsedPacket) {
        val data = pkt.payload
        if (data.size < 12) return
        val fileId = (data[0].toInt() and 0xFF) or ((data[1].toInt() and 0xFF) shl 8)
        val chunk = (data[2].toLong() and 0xFFL) or ((data[3].toLong() and 0xFFL) shl 8) or ((data[4].toLong() and 0xFFL) shl 16) or ((data[5].toLong() and 0xFFL) shl 24)
        val fragment = (data[6].toInt() and 0xFF) or ((data[7].toInt() and 0xFF) shl 8) or ((data[8].toInt() and 0xFF) shl 16) or ((data[9].toInt() and 0xFF) shl 24)
        val fragSize = (data[10].toInt() and 0xFF) or ((data[11].toInt() and 0xFF) shl 8)

        val session = photoSessions[fileId] ?: return
        val chunkCompleted = session.onFragment(chunk, fragment, fragSize, data, 12)
        if (chunkCompleted) sendRaw(TelloCommands.buildFileDataAck(nextSeq(), false, fileId, chunk), label = "ACK FILE_DATA")
        if (session.isDone()) {
            sendRaw(TelloCommands.buildFileDataAck(nextSeq(), true, fileId, chunk), label = "ACK FILE_DATA DONE")
            sendRaw(TelloCommands.buildFileCompleteAck(nextSeq(), fileId, session.totalSize), label = "ACK FILE_COMPLETE")
            photoSessions.remove(fileId)
            val jpegBytes = session.data()
            logManager.log(TelloLogManager.Level.INFO, TelloLogManager.Category.RX, "Foto recebida", "fileId=$fileId total=${jpegBytes.size} bytes", cmdId = TelloCommands.CMD_FILE_COMPLETE)
            onPhotoReceived?.invoke(jpegBytes)
        }
    }

    private fun videoRxLoop() {
        val buf = ByteArray(4096)
        val dp = DatagramPacket(buf, buf.size)
        var lastStatsSyncMs = 0L

        while (running) {
            val sock = videoSocket ?: break
            try {
                dp.length = buf.size
                sock.receive(dp)
                if (dp.length <= 2) continue

                val col = logManager.collector
                val srcIp = dp.address?.hostAddress ?: activeHost
                val srcPort = dp.port

                if (!firstVideoRxLogged) {
                    firstVideoRxLogged = true
                    val sample = dp.data.copyOf(minOf(dp.length, 64))
                    logManager.log(
                        TelloLogManager.Level.INFO,
                        TelloLogManager.Category.VID,
                        "Primeiro datagrama UDP de vídeo recebido",
                        "Origem=$srcIp:$srcPort len=${dp.length}B portaLocal=:$activeVideoPort"
                    )
                    col?.recordVideoEvent(
                        eventType = "FIRST_UDP_VIDEO",
                        summary = "1º datagrama H.264 len=${dp.length}B",
                        data = sample,
                        srcIp = srcIp,
                        srcPort = srcPort,
                        localPort = activeVideoPort,
                        isRawDatagram = false
                    )
                }

                if (col != null && col.getConfig().captureRawVideoDatagrams) {
                    val rawD = dp.data.copyOf(dp.length)
                    col.recordVideoEvent(
                        eventType = "UDP_6038",
                        summary = "fseq=${rawD[0].toInt() and 0xFF} b1=0x%02X".format(rawD[1].toInt() and 0xFF),
                        data = rawD,
                        srcIp = srcIp,
                        srcPort = srcPort,
                        localPort = activeVideoPort,
                        isRawDatagram = true
                    )
                }

                val res = reassembler.feedDatagram(dp.data, dp.length)
                for (au in res.frames) {
                    onVideoFrame?.invoke(au)
                }

                updateSnapshot {
                    it.copy(
                        videoFps = res.fps,
                        videoKbps = res.kbps,
                        videoPacketLoss = res.packetLoss,
                        videoDatagramsRx = reassembler.datagramsRx
                    )
                }

                if (res.packetLoss > 0 && res.packetLoss != lastVideoLossLogged) {
                    lastVideoLossLogged = res.packetLoss
                    logManager.log(TelloLogManager.Level.WARN, TelloLogManager.Category.VID, "Perda de pacotes de vídeo", "loss=${res.packetLoss} fps=${res.fps}")
                }

                val nowMs = System.currentTimeMillis()
                if (col != null && (res.frames.isNotEmpty() || nowMs - lastStatsSyncMs >= 300L)) {
                    lastStatsSyncMs = nowMs
                    val vd = _snapshot.value.videoDebug
                    col.updateVideoCounters(
                        datagramsRx = reassembler.datagramsRx,
                        bytesRx = reassembler.bytesRxTotal,
                        sps = vd.spsCount,
                        pps = vd.ppsCount,
                        idr = vd.idrCount,
                        decoded = vd.framesDecoded,
                        decodeErrors = vd.decodeErrors,
                        packetLoss = res.packetLoss
                    )
                }

                if (res.needKeyframe && _snapshot.value.connectionState == ConnectionState.CONNECTED) {
                    if (nowMs - lastVideoKfReqMs >= 300L) {
                        lastVideoKfReqMs = nowMs
                        sendRaw(TelloCommands.buildStartVideo(0), label = "VIDEO_START (keyframe)", summary = "loss/orphan")
                    }
                }
            } catch (_: SocketTimeoutException) {
                if (_snapshot.value.connectionState == ConnectionState.CONNECTED) {
                    sendRaw(TelloCommands.buildStartVideo(0), label = "VIDEO_START (timeout)", summary = "retry")
                    updateSnapshot { it.copy(videoFps = 0, videoKbps = 0) }
                }
            } catch (e: Exception) {
                if (running) {
                    logManager.log(TelloLogManager.Level.ERROR, TelloLogManager.Category.ERR, "Erro no socket de vídeo", e.message ?: e.javaClass.simpleName)
                }
            }
        }
    }

    private fun sendBinary(
        cmdId: Int,
        seqNum: Int,
        label: String,
        packet: ByteArray,
        trackAck: Boolean = false,
        quietUi: Boolean = false
    ) {
        if (trackAck) {
            pendingCmds[key(cmdId, seqNum)] = Pair(cmdId, System.nanoTime())
        }
        sendRaw(packet, label = label, summary = "seq=0x%04X".format(seqNum))
        if (!quietUi) {
            updateSnapshot { it.copy(lastCommandLabel = label) }
        }
        logManager.log(
            TelloLogManager.Level.INFO,
            TelloLogManager.Category.TX,
            label,
            "cmd=0x%04X seq=0x%04X len=%dB".format(cmdId, seqNum, packet.size),
            cmdId = cmdId,
            hexPayload = TelloPacket.toHex(packet)
        )
    }

    private fun sendRaw(
        bytes: ByteArray,
        label: String = "",
        summary: String = "",
        stickAxes: FloatArray? = null,
        stickFast: Boolean = false
    ) {
        val sock = controlSocket ?: return
        val addr = droneAddress ?: return
        try {
            sock.send(DatagramPacket(bytes, bytes.size, addr, activeDronePort))
            val col = logManager.collector ?: return
            if (bytes.size >= 11 && String(bytes, 0, 9, Charsets.US_ASCII) == "conn_req:") {
                val vp = (bytes[9].toInt() and 0xFF) or ((bytes[10].toInt() and 0xFF) shl 8)
                col.recordCommPacket("TX", "CTRL_8889", bytes, localCtrlIp, activeCtrlPort, activeHost, activeDronePort, kind = "CONN_REQ", cmdLabel = "CONN_REQ", summary = "videoPort=$vp")
                return
            }
            when (val parsed = TelloPacket.parseIncoming(bytes, bytes.size)) {
                is TelloPacket.ParseResult.Valid -> {
                    val cname = TelloCommands.cmdName(parsed.packet.cmdId)
                    col.recordCommPacket(
                        direction = "TX",
                        channel = "CTRL_8889",
                        data = bytes,
                        srcIp = localCtrlIp,
                        srcPort = activeCtrlPort,
                        dstIp = activeHost,
                        dstPort = activeDronePort,
                        kind = cname,
                        cmdId = parsed.packet.cmdId,
                        cmdLabel = label.ifEmpty { cname },
                        pacType = parsed.packet.pacType,
                        seqNum = parsed.packet.seqNum,
                        summary = summary,
                        isStick50Hz = (parsed.packet.cmdId == TelloCommands.CMD_STICK),
                        stickAxes = stickAxes,
                        stickFast = stickFast
                    )
                }
                else -> col.recordCommPacket("TX", "CTRL_8889", bytes, localCtrlIp, activeCtrlPort, activeHost, activeDronePort, kind = "RAW", cmdLabel = label.ifEmpty { "RAW" }, summary = summary)
            }
        } catch (e: Exception) {
            if (running) {
                logManager.log(TelloLogManager.Level.ERROR, TelloLogManager.Category.ERR, "Falha ao enviar UDP", e.message ?: e.javaClass.simpleName)
            }
        }
    }

    private inline fun updateSnapshot(transform: (TelloSnapshot) -> TelloSnapshot) {
        while (true) {
            val cur = _snapshot.value
            val nxt = transform(cur)
            if (_snapshot.compareAndSet(cur, nxt)) break
        }
    }
}
