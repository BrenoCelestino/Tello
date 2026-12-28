package com.tellomodern.controller.ui

import android.Manifest
import android.content.ContentValues
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.provider.MediaStore
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.PixelCopy
import android.view.SurfaceHolder
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.tellomodern.controller.controller.ControllerProfileStore
import com.tellomodern.controller.controller.GameSirBleManager
import com.tellomodern.controller.controller.HidGamepadHandler
import com.tellomodern.controller.controller.StickMode
import com.tellomodern.controller.databinding.ActivityMainBinding
import com.tellomodern.controller.logging.TelloLogCollector
import com.tellomodern.controller.logging.TelloLogManager
import com.tellomodern.controller.network.LocalTelloSimulator
import com.tellomodern.controller.network.TelloControllerClient
import com.tellomodern.controller.network.TelloWifiBinder
import com.tellomodern.controller.protocol.TelloCommands
import com.tellomodern.controller.video.TelloVideoDecoder
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Tela principal v2.0 — paridade com o controlador Web (`tello-web/`):
 * Drone real / simulador local, vídeo H.264 + gravação MP4/JPG, controles físicos
 * (GameSir T1d BLE + gamepads HID), calibração guiada, tutorial e coletor de logs persistente.
 */
class MainActivity : AppCompatActivity(), SurfaceHolder.Callback {

    private lateinit var binding: ActivityMainBinding
    private lateinit var logCollector: TelloLogCollector
    private lateinit var logManager: TelloLogManager
    private lateinit var wifiBinder: TelloWifiBinder
    private lateinit var videoDecoder: TelloVideoDecoder
    private lateinit var client: TelloControllerClient
    private lateinit var profileStore: ControllerProfileStore
    private lateinit var bleManager: GameSirBleManager
    private lateinit var hidHandler: HidGamepadHandler

    private var simulator: LocalTelloSimulator? = null
    private var simulatorMode = false
    private var surfaceReady = false

    private lateinit var videosDir: File
    private lateinit var photosDir: File

    // Eixos crus dos joysticks virtuais (x/y de cada lado), remapeados pelo StickMode.
    @Volatile private var leftX = 0f
    @Volatile private var leftY = 0f
    @Volatile private var rightX = 0f
    @Volatile private var rightY = 0f
    @Volatile private var lastPhysicalSticksMs = 0L

    private var flipIndex = 0
    private var exposureLevel = 0

    private val photoThread = HandlerThread("tello-photo").apply { start() }
    private val photoHandler by lazy { Handler(photoThread.looper) }

    private val permLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        logManager.log(
            TelloLogManager.Level.INFO,
            TelloLogManager.Category.SYS,
            "Permissões atualizadas",
            results.entries.joinToString { "${it.key.substringAfterLast('.')}=${it.value}" }
        )
        wifiBinder.refreshNow()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        enableImmersiveFullscreen()

        val mediaRoot = File(filesDir, "media")
        videosDir = File(mediaRoot, "videos").apply { mkdirs() }
        photosDir = File(mediaRoot, "photos").apply { mkdirs() }

        logCollector = TelloLogCollector(File(mediaRoot, "logs"), autoStart = true)
        logManager = TelloLogManager(collector = logCollector)
        installCrashHandler()

        wifiBinder = TelloWifiBinder(this, logManager)
        videoDecoder = TelloVideoDecoder(logManager)
        client = TelloControllerClient(
            logManager = logManager,
            socketBinder = { sock -> if (!simulatorMode) wifiBinder.bindSocket(sock) }
        )

        profileStore = ControllerProfileStore(this)
        bleManager = GameSirBleManager(this, logManager, profileStore)
        hidHandler = HidGamepadHandler(logManager) { bleManager.currentProfile() }

        wireVideo()
        wireControllers()
        binding.videoSurface.holder.addCallback(this)
        setupControls()
        observeStates()
        requestModernPermissionsIfNeeded()
        wifiBinder.start()

        logManager.log(
            TelloLogManager.Level.INFO,
            TelloLogManager.Category.SYS,
            "Tello Modern v2.0 inicializado",
            "Android API=${Build.VERSION.SDK_INT} (${Build.MODEL}) | coletor=${logCollector.statusSummary().sessionId}"
        )
    }

    // ------------------------------------------------------------------ setup

    private fun installCrashHandler() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            try {
                logManager.log(
                    TelloLogManager.Level.ERROR,
                    TelloLogManager.Category.ERR,
                    "Crash não tratado em ${thread.name}",
                    error.stackTraceToString().take(4000)
                )
                logCollector.flush(1500L)
            } catch (_: Throwable) {
            }
            previous?.uncaughtException(thread, error)
        }
    }

    private fun enableImmersiveFullscreen() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val controller = WindowInsetsControllerCompat(window, binding.root)
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.systemBars())
    }

    private fun requestModernPermissionsIfNeeded() {
        val needed = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (!granted(Manifest.permission.NEARBY_WIFI_DEVICES)) needed.add(Manifest.permission.NEARBY_WIFI_DEVICES)
        } else if (!granted(Manifest.permission.ACCESS_FINE_LOCATION)) {
            needed.add(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        if (needed.isNotEmpty()) permLauncher.launch(needed.toTypedArray())
    }

    private fun granted(p: String) =
        ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED

    private fun wireVideo() {
        videoDecoder.onNeedKeyframe = { client.requestVideoKeyframe() }
        videoDecoder.onPipelineEvent = { type, summary, payload ->
            client.onDecoderPipelineEvent(type, summary, payload)
        }
        videoDecoder.onStatsChanged = { stats -> client.updateVideoDecoderStats(stats) }
        client.onVideoFrame = { frame -> videoDecoder.submitFrame(frame) }
        client.onPhotoReceived = { jpeg -> saveDronePhoto(jpeg) }
    }

    private fun wireControllers() {
        val stickSink: (Float, Float, Float, Float, Boolean) -> Unit = { r, p, t, y, fast ->
            lastPhysicalSticksMs = System.currentTimeMillis()
            client.setSticks(r, p, t, y, fastHold = fast)
        }
        val actionSink: (String) -> Unit = { action -> runOnUiThread { executeAction(action, "controle") } }
        bleManager.onSticks = stickSink
        bleManager.onAction = actionSink
        hidHandler.onSticks = stickSink
        hidHandler.onAction = actionSink
        client.controllerConnectedProvider = {
            bleManager.state.value.connected || hidHandler.state.value.active
        }
    }

    private fun setupControls() {
        applyStickModeLabels()
        binding.joystickLeft.onMoveListener = { x, y ->
            leftX = x; leftY = y
            pushVirtualSticks()
        }
        binding.joystickRight.onMoveListener = { x, y ->
            rightX = x; rightY = y
            pushVirtualSticks()
        }

        binding.btnQuickReal.setOnClickListener { startConnection(simulator = false) }
        binding.btnQuickSim.setOnClickListener { startConnection(simulator = true) }
        binding.btnModeToggle.setOnClickListener {
            if (isConnectedOrConnecting()) {
                toast("Desconecte antes de trocar o modo")
            } else {
                simulatorMode = !simulatorMode
                updateModeButton()
            }
        }
        binding.btnConnect.setOnClickListener {
            if (isConnectedOrConnecting()) disconnectAll() else startConnection(simulatorMode)
        }
        binding.btnWifiBind.setOnClickListener {
            wifiBinder.refreshNow()
            toast(wifiBinder.state.value.statusText)
        }

        binding.btnController.setOnClickListener { openControllerDialog() }
        binding.btnCalibration.setOnClickListener { openCalibrationDialog() }
        binding.btnTutorial.setOnClickListener { TutorialDialog(this, bleManager, hidHandler).show() }
        binding.btnMediaLogs.setOnClickListener { openMediaLogs(1) }
        binding.btnSettings.setOnClickListener {
            SettingsDialog(this, client) { openCalibrationDialog() }.show()
        }

        binding.btnTakeoffLand.setOnClickListener { executeAction("takeoff_or_land", "toque") }
        binding.btnCancelLand.setOnClickListener { executeAction("cancel_land", "toque") }
        binding.btnRecordMp4.setOnClickListener { executeAction("toggle_recording", "toque") }
        binding.btnPhoto.setOnClickListener { executeAction("photo", "toque") }
        binding.btnAspect.setOnClickListener { executeAction("toggle_video_aspect", "toque") }
        binding.btnExposure.setOnClickListener { executeAction("exposure_up", "toque") }
        binding.btnKeyframe.setOnClickListener { executeAction("video_keyframe", "toque") }
        binding.btnThrowGo.setOnClickListener { executeAction("throw_and_go", "toque") }
        binding.btnPalmLand.setOnClickListener { executeAction("palm_land", "toque") }
        binding.btnBounce.setOnClickListener { executeAction("bounce", "toque") }
        binding.btnFlip.setOnClickListener {
            val actions = listOf("flip_front", "flip_right", "flip_back", "flip_left")
            executeAction(actions[flipIndex % actions.size], "toque")
            flipIndex++
        }
        binding.btnFastMode.setOnClickListener { executeAction("fast_mode", "toque") }
        binding.btnEmergency.setOnLongClickListener {
            executeAction("emergency", "toque longo"); true
        }
        binding.btnEmergency.setOnClickListener {
            toast("Segure o botão para PARADA DE EMERGÊNCIA (motores desligam)")
        }
        updateModeButton()
    }

    private fun applyStickModeLabels() {
        when (bleManager.currentProfile().stickMode) {
            StickMode.MODE1 -> {
                binding.joystickLeft.labelX = "YAW"; binding.joystickLeft.labelY = "PITCH"
                binding.joystickRight.labelX = "ROLL"; binding.joystickRight.labelY = "ALT"
            }
            StickMode.MODE3 -> {
                binding.joystickLeft.labelX = "ROLL"; binding.joystickLeft.labelY = "PITCH"
                binding.joystickRight.labelX = "YAW"; binding.joystickRight.labelY = "ALT"
            }
            else -> {
                binding.joystickLeft.labelX = "YAW"; binding.joystickLeft.labelY = "ALT"
                binding.joystickRight.labelX = "ROLL"; binding.joystickRight.labelY = "PITCH"
            }
        }
        binding.joystickLeft.invalidate(); binding.joystickRight.invalidate()
    }

    private fun pushVirtualSticks() {
        // Controle físico tem prioridade enquanto estiver enviando eixos.
        if (System.currentTimeMillis() - lastPhysicalSticksMs < 400L) return
        val roll: Float; val pitch: Float; val throttle: Float; val yaw: Float
        when (bleManager.currentProfile().stickMode) {
            StickMode.MODE1 -> { yaw = leftX; pitch = leftY; roll = rightX; throttle = rightY }
            StickMode.MODE3 -> { roll = leftX; pitch = leftY; yaw = rightX; throttle = rightY }
            else -> { yaw = leftX; throttle = leftY; roll = rightX; pitch = rightY }
        }
        client.setSticks(roll, pitch, throttle, yaw)
    }

    // ------------------------------------------------------------ connection

    private fun isConnectedOrConnecting() =
        client.snapshot.value.connectionState != TelloControllerClient.ConnectionState.DISCONNECTED

    private fun startConnection(simulator: Boolean) {
        if (isConnectedOrConnecting()) disconnectAll()
        simulatorMode = simulator
        updateModeButton()
        videoDecoder.resetStreamState()
        if (simulator) {
            val sim = LocalTelloSimulator()
            val port = try {
                sim.start()
            } catch (e: Exception) {
                logManager.log(TelloLogManager.Level.ERROR, TelloLogManager.Category.ERR,
                    "Falha ao iniciar simulador", e.message ?: e.javaClass.simpleName)
                toast("Simulador falhou: ${e.message}")
                return
            }
            this.simulator = sim
            logCollector.updateConnectionMeta(mode = "simulator", host = "127.0.0.1", commandPort = port, videoPort = 0)
            client.connect(host = "127.0.0.1", commandPort = port, videoPort = 0, mode = "simulator")
            toast("Simulador local iniciado (porta $port)")
        } else {
            val w = wifiBinder.state.value
            logCollector.updateConnectionMeta(
                mode = "real", host = TelloCommands.DRONE_DEFAULT_IP,
                commandPort = TelloCommands.DRONE_COMMAND_PORT,
                videoPort = TelloCommands.DEFAULT_VIDEO_PORT,
                wifiBound = w.isProcessBound, wifiStatus = w.statusText
            )
            client.connect()
            if (!w.isWifiConnected) toast("Conecte o Wi-Fi do celular à rede TELLO-XXXXXX")
        }
    }

    private fun disconnectAll() {
        if (videoDecoder.recordingStatus().active) stopRecording()
        client.disconnect()
        simulator?.stop()
        simulator = null
        videoDecoder.resetStreamState()
    }

    private fun updateModeButton() {
        binding.btnModeToggle.text = if (simulatorMode) "Modo: Simulador" else "Modo: Drone real"
    }

    // --------------------------------------------------------------- actions

    private fun executeAction(action: String, source: String) {
        val connected = client.snapshot.value.connectionState == TelloControllerClient.ConnectionState.CONNECTED
        val localOnly = action in setOf("toggle_recording", "photo")
        if (!connected && !localOnly) {
            toast("Não conectado ao drone")
            return
        }
        logManager.log(TelloLogManager.Level.INFO, TelloLogManager.Category.UI, "Ação: $action", "origem=$source")
        when (action) {
            "takeoff" -> client.takeoff()
            "land" -> client.land()
            "cancel_land" -> client.cancelLand()
            "takeoff_or_land" -> client.takeoffOrLand()
            "emergency" -> client.emergencyStop()
            "throw_and_go" -> client.throwAndGo()
            "palm_land" -> client.palmLand()
            "bounce" -> toast(if (client.toggleBounce()) "Bounce ATIVADO" else "Bounce DESATIVADO")
            "photo" -> takePhoto()
            "toggle_recording" -> if (videoDecoder.recordingStatus().active) stopRecording() else startRecording()
            "fast_mode" -> toast(if (client.toggleFastMode()) "Modo rápido ATIVADO" else "Modo rápido DESATIVADO")
            "toggle_video_aspect" -> {
                val zoom = !client.snapshot.value.videoZoom169
                client.setVideoMode(zoom)
                videoDecoder.resetStreamState()
                toast(if (zoom) "Vídeo 16:9 (960x720 recortado)" else "Vídeo 4:3")
            }
            "video_keyframe" -> client.requestVideoKeyframe()
            "exposure_up" -> {
                exposureLevel = if (exposureLevel >= 2) -2 else exposureLevel + 1
                client.setExposure(exposureLevel); toast("Exposição: $exposureLevel")
            }
            "exposure_down" -> {
                exposureLevel = if (exposureLevel <= -2) 2 else exposureLevel - 1
                client.setExposure(exposureLevel); toast("Exposição: $exposureLevel")
            }
            "flip_front" -> client.flip(TelloCommands.FlipDirection.FRONT)
            "flip_left" -> client.flip(TelloCommands.FlipDirection.LEFT)
            "flip_back" -> client.flip(TelloCommands.FlipDirection.BACK)
            "flip_right" -> client.flip(TelloCommands.FlipDirection.RIGHT)
            else -> logManager.log(TelloLogManager.Level.WARN, TelloLogManager.Category.UI, "Ação desconhecida", action)
        }
    }

    // ---------------------------------------------------------- media (MP4/JPG)

    private fun startRecording() {
        val st = videoDecoder.startRecording(videosDir)
        client.updateRecordingStatus(st)
        if (st.active) toast("Gravando MP4: ${st.filename}") else toast("Falha ao iniciar gravação")
    }

    private fun stopRecording() {
        val st = videoDecoder.stopRecording()
        client.updateRecordingStatus(st)
        val path = st.filePath ?: return
        val file = File(path)
        if (file.exists() && file.length() > 0) {
            toast("Vídeo salvo: ${file.name} (${file.length() / 1024} KB)")
            Thread { publishToMediaStore(file, "video/mp4", isVideo = true) }.start()
        }
    }

    /** Snapshot imediato do frame decodificado (PixelCopy) + pedido de foto nativa ao drone. */
    private fun takePhoto() {
        val connected = client.snapshot.value.connectionState == TelloControllerClient.ConnectionState.CONNECTED
        if (connected && !simulatorMode) client.takePicture()
        if (!surfaceReady || client.snapshot.value.videoDebug.framesDecoded == 0) {
            if (!connected) toast("Sem vídeo para capturar")
            return
        }
        val w = binding.videoSurface.width.coerceAtLeast(1)
        val h = binding.videoSurface.height.coerceAtLeast(1)
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        try {
            PixelCopy.request(binding.videoSurface, bmp, { result ->
                if (result == PixelCopy.SUCCESS) {
                    photoHandler.post {
                        val file = File(photosDir, "Tello_${stamp()}_snap.jpg")
                        FileOutputStream(file).use { bmp.compress(Bitmap.CompressFormat.JPEG, 92, it) }
                        bmp.recycle()
                        logManager.log(TelloLogManager.Level.INFO, TelloLogManager.Category.VID,
                            "Snapshot salvo", "${file.name} ${file.length()}B")
                        publishToMediaStore(file, "image/jpeg", isVideo = false)
                        runOnUiThread { toast("Foto salva: ${file.name}") }
                    }
                } else {
                    logManager.log(TelloLogManager.Level.WARN, TelloLogManager.Category.VID,
                        "PixelCopy falhou", "código=$result")
                }
            }, Handler(Looper.getMainLooper()))
        } catch (e: Exception) {
            logManager.log(TelloLogManager.Level.ERROR, TelloLogManager.Category.ERR,
                "Falha no snapshot", e.message ?: e.javaClass.simpleName)
        }
    }

    private fun saveDronePhoto(jpegBytes: ByteArray) {
        photoHandler.post {
            try {
                val file = File(photosDir, "Tello_${stamp()}_drone.jpg")
                file.writeBytes(jpegBytes)
                publishToMediaStore(file, "image/jpeg", isVideo = false)
                runOnUiThread { toast("Foto do drone salva: ${file.name}") }
            } catch (e: Exception) {
                logManager.log(TelloLogManager.Level.ERROR, TelloLogManager.Category.ERR,
                    "Falha ao salvar foto do drone", e.message ?: e.javaClass.simpleName)
            }
        }
    }

    private fun publishToMediaStore(file: File, mime: String, isVideo: Boolean) {
        try {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, file.name)
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val dir = if (isVideo) Environment.DIRECTORY_MOVIES else Environment.DIRECTORY_PICTURES
                    put(MediaStore.MediaColumns.RELATIVE_PATH, "$dir/TelloModern")
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
            }
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return // cópia interna permanece na galeria do app
            val collection = if (isVideo) MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            else MediaStore.Images.Media.EXTERNAL_CONTENT_URI
            val uri = contentResolver.insert(collection, values) ?: return
            contentResolver.openOutputStream(uri)?.use { out -> file.inputStream().use { it.copyTo(out) } }
            values.clear()
            values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            contentResolver.update(uri, values, null, null)
        } catch (e: Exception) {
            logManager.log(TelloLogManager.Level.WARN, TelloLogManager.Category.ERR,
                "Exportação MediaStore falhou", "${file.name}: ${e.message}")
        }
    }

    private fun stamp(): String = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())

    // --------------------------------------------------------------- dialogs

    private fun openControllerDialog() {
        val dlg = ControllerDialog(this, bleManager, hidHandler) { perms ->
            permLauncher.launch(perms.toTypedArray())
        }
        dlg.setOnDismissListener { applyStickModeLabels() }
        dlg.show()
    }

    private fun openCalibrationDialog() {
        val dlg = CalibrationDialog(this, client, bleManager, hidHandler)
        dlg.setOnDismissListener { applyStickModeLabels() }
        dlg.show()
    }

    private fun openMediaLogs(tab: Int) {
        MediaLogsDialog(this, logManager, logCollector, videosDir, photosDir, initialTab = tab) {
            val s = client.snapshot.value
            "modo=${s.mode} estado=${s.connectionState} bat=${s.flightData.batteryPercentage}% " +
                "alt=${"%.1f".format(s.flightData.heightMeters)}m fps=${s.videoFps}"
        }.show()
    }

    // --------------------------------------------------------- state → HUD

    private fun observeStates() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { client.snapshot.collect { renderSnapshot(it) } }
                launch {
                    wifiBinder.state.collect { w ->
                        binding.txtWifiBadge.text = if (w.isProcessBound) "Wi-Fi ✓ ${w.ssid ?: ""}" else "Wi-Fi ✗"
                        logCollector.updateConnectionMeta(wifiBound = w.isProcessBound, wifiStatus = w.statusText)
                    }
                }
                launch {
                    bleManager.state.collect { b ->
                        binding.btnController.text = if (b.connected) "🎮 ${b.deviceName ?: "T1d"}" else "🎮 Controle"
                    }
                }
                launch {
                    hidHandler.state.collect { h ->
                        if (h.active && !bleManager.state.value.connected) binding.btnController.text = "🎮 HID"
                    }
                }
            }
        }
    }

    private fun renderSnapshot(s: TelloControllerClient.TelloSnapshot) {
        val fd = s.flightData
        val connected = s.connectionState == TelloControllerClient.ConnectionState.CONNECTED
        binding.txtConnBadge.text = when (s.connectionState) {
            TelloControllerClient.ConnectionState.CONNECTED -> if (s.mode == "simulator") "● SIMULADOR" else "● CONECTADO"
            TelloControllerClient.ConnectionState.CONNECTING -> "◌ CONECTANDO…"
            TelloControllerClient.ConnectionState.DISCONNECTED -> "○ DESCONECTADO"
        }
        binding.txtConnBadge.setTextColor(ContextCompat.getColor(this,
            if (connected) android.R.color.holo_green_light else android.R.color.holo_orange_light))
        binding.btnConnect.text = if (s.connectionState == TelloControllerClient.ConnectionState.DISCONNECTED)
            "Conectar" else "Desconectar"

        binding.progressBattery.progress = fd.batteryPercentage
        binding.txtBattery.text = "${fd.batteryPercentage}%"
        binding.txtSignal.text = "Sinal ${s.wifiSignal}%"
        binding.txtHeight.text = "Alt ${"%.1f".format(fd.heightMeters)} m"
        binding.txtSpeed.text = "Vel ${"%.1f".format(fd.speedMetersPerSec)} m/s"
        binding.txtFlightTime.text = "Voo ${fd.flyTimeSeconds}s"
        binding.txtAttitude.text = "R ${"%.0f".format(s.imu.rollDeg)}° P ${"%.0f".format(s.imu.pitchDeg)}° Y ${"%.0f".format(s.imu.yawDeg)}°"
        binding.txtVideoStats.text = "${s.videoFps} fps • ${s.videoKbps} kbps"
        binding.txtRtt.text = "RTT ${s.lastRttMs} ms"
        binding.txtSensorsSummary.text = listOf(
            "IMU" to fd.imuOk, "BARO" to fd.pressureOk, "VPS" to fd.downVisualOk, "GRAV" to fd.gravityOk
        ).joinToString(" ") { (n, ok) -> if (ok) "$n✓" else "$n✗" }
        binding.horizonOverlay.setAttitude(s.imu.rollDeg, s.imu.pitchDeg)

        val vd = s.videoDebug
        val hasVideo = vd.framesDecoded > 0
        binding.layoutVideoOverlay.visibility = if (hasVideo) View.GONE else View.VISIBLE
        binding.txtVideoPlaceholder.text = when {
            !connected -> "Sem conexão — escolha Drone real ou Simulador"
            s.videoDatagramsRx == 0 -> "Aguardando vídeo UDP :${s.videoPort}…"
            else -> "Aguardando SPS/PPS/IDR…"
        }
        binding.txtVideoDiag.text = "UDP=${s.videoDatagramsRx} SPS=${vd.spsCount} PPS=${vd.ppsCount} " +
            "IDR=${vd.idrCount} dec=${vd.framesDecoded} err=${vd.decodeErrors} perda=${s.videoPacketLoss}"

        val rec = s.recording
        binding.txtRecBadge.visibility = if (rec.active) View.VISIBLE else View.GONE
        if (rec.active) binding.txtRecBadge.text = "● REC ${"%.0f".format(rec.durationSec)}s ${rec.sizeBytes / 1024}KB"
        binding.btnRecordMp4.text = if (rec.active) "■ Parar" else "● Gravar"
        binding.btnTakeoffLand.text = if (fd.isFlying) "Pousar" else "Decolar"
        binding.btnFastMode.text = if (s.fastMode) "Rápido ✓" else "Rápido"
        binding.btnBounce.text = if (s.bounceActive) "Bounce ✓" else "Bounce"
        binding.btnAspect.text = if (s.videoZoom169) "16:9" else "4:3"
        binding.txtLastCmd.text = s.lastCommandLabel

        val warnings = mutableListOf<String>()
        if (fd.batteryLower) warnings.add("BATERIA CRÍTICA") else if (fd.batteryLow) warnings.add("BATERIA BAIXA")
        if (fd.windWarning) warnings.add("VENTO FORTE")
        if (fd.temperatureHigh) warnings.add("TEMPERATURA ALTA")
        if (connected && !fd.imuOk && fd.flyMode != 0) warnings.add("VERIFICAR IMU")
        if (s.gravityCalibrationRemainingSec > 0) warnings.add("CALIBRANDO CG ${"%.0f".format(s.gravityCalibrationRemainingSec)}s")
        binding.txtWarningBanner.visibility = if (warnings.isEmpty()) View.GONE else View.VISIBLE
        binding.txtWarningBanner.text = warnings.joinToString(" • ")
    }

    // ------------------------------------------------------ HID gamepads

    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        if (hidHandler.handleMotionEvent(event)) return true
        return super.onGenericMotionEvent(event)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (hidHandler.handleKeyEvent(event.keyCode, event)) return true
        return super.dispatchKeyEvent(event)
    }

    // ---------------------------------------------------------- surface

    override fun surfaceCreated(holder: SurfaceHolder) {
        surfaceReady = true
        videoDecoder.attachSurface(holder.surface)
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        surfaceReady = false
        videoDecoder.detachSurface()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) enableImmersiveFullscreen()
    }

    override fun onPause() {
        super.onPause()
        logCollector.flush(1000L)
    }

    override fun onDestroy() {
        try {
            disconnectAll()
            bleManager.disconnect()
            wifiBinder.stop()
            videoDecoder.detachSurface()
            logCollector.shutdown()
        } finally {
            photoThread.quitSafely()
            super.onDestroy()
        }
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
}
