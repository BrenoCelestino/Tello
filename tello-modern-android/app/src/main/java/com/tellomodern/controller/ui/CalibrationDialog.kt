package com.tellomodern.controller.ui

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.Toast
import com.google.android.material.button.MaterialButton
import com.google.android.material.tabs.TabLayout
import com.tellomodern.controller.R
import com.tellomodern.controller.controller.GameSirBleManager
import com.tellomodern.controller.controller.HidGamepadHandler
import com.tellomodern.controller.databinding.DialogCalibrationBinding
import com.tellomodern.controller.network.TelloControllerClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.abs

class CalibrationDialog(
    context: Context,
    private val client: TelloControllerClient,
    private val bleManager: GameSirBleManager,
    private val hidHandler: HidGamepadHandler
) : Dialog(context) {

    data class ImuStepSpec(
        val step: Int,
        val photoRes: Int,
        val bpRes: Int,
        val badge: String,
        val title: String,
        val desc: String,
        val bullets: List<String>,
        val expectedAxis: FloatArray? // [x, y, z] em g ou null para preparação
    )

    private lateinit var binding: DialogCalibrationBinding
    private var uiScope: CoroutineScope? = null
    private var currentStepIdx = 0
    private val chipButtons = ArrayList<MaterialButton>()

    // Captura temporária de limites dos analógicos
    private var capturingExtents = false
    private var capLxMin = 512; private var capLxMax = 512
    private var capLyMin = 512; private var capLyMax = 512
    private var capRxMin = 512; private var capRxMax = 512
    private var capRyMin = 512; private var capRyMax = 512
    private var workingCal = bleManager.currentProfile().calibration

    private val imuSteps = listOf(
        ImuStepSpec(
            0, R.drawable.imu_icon_step_01, R.drawable.imu_state1,
            "PREPARAÇÃO OBRIGATÓRIA",
            "Prepare o drone antes da calibração da IMU",
            "Remova as 4 hélices e coloque o Tello sobre uma superfície rígida e perfeitamente nivelada.",
            listOf(
                "• Retire todas as hélices e protetores antes de começar.",
                "• Conecte ao drone (ou use o Simulador para praticar) e certifique-se de bateria > 30%.",
                "• Toque em INICIAR IMU e posicione o drone nas 6 orientações conforme o avanço."
            ),
            null
        ),
        ImuStepSpec(
            1, R.drawable.imu_icon_step_01, R.drawable.imu_state1,
            "POSIÇÃO 1 DE 6 — HORIZONTAL NORMAL",
            "Pés apoiados na mesa, câmera na horizontal",
            "Deixe o drone em sua posição normal de decolagem, completamente imóvel.",
            listOf("• Barriga e pés tocando a mesa.", "• Acelerômetro esperado: Z ≈ -1.00 g."),
            floatArrayOf(0f, 0f, -1f)
        ),
        ImuStepSpec(
            2, R.drawable.imu_icon_step_02, R.drawable.imu_state2,
            "POSIÇÃO 2 DE 6 — DE LADO (ESQUERDA)",
            "Apoie o Tello sobre a lateral esquerda",
            "Incline 90° apoiando os dois braços do lado esquerdo na mesa.",
            listOf("• Segure firme sem vibrar até o passo completar.", "• Acelerômetro esperado: Y ≈ -1.00 g."),
            floatArrayOf(0f, -1f, 0f)
        ),
        ImuStepSpec(
            3, R.drawable.imu_icon_step_03, R.drawable.imu_state3,
            "POSIÇÃO 3 DE 6 — DE LADO (DIREITA)",
            "Apoie o Tello sobre a lateral direita",
            "Incline 90° apoiando os braços do lado direito na superfície.",
            listOf("• Mantenha o corpo na vertical de lado.", "• Acelerômetro esperado: Y ≈ +1.00 g."),
            floatArrayOf(0f, 1f, 0f)
        ),
        ImuStepSpec(
            4, R.drawable.imu_icon_step_04, R.drawable.imu_state4,
            "POSIÇÃO 4 DE 6 — CÂMERA PARA BAIXO",
            "Aponte o nariz/câmera diretamente para baixo",
            "Apoie a frente do drone suavemente sobre a mesa sem pressionar a lente.",
            listOf("• Câmera virada para baixo, traseira para cima.", "• Acelerômetro esperado: X ≈ -1.00 g."),
            floatArrayOf(-1f, 0f, 0f)
        ),
        ImuStepSpec(
            5, R.drawable.imu_icon_step_05, R.drawable.imu_state5,
            "POSIÇÃO 5 DE 6 — CÂMERA PARA CIMA",
            "Aponte a câmera diretamente para o teto",
            "Apoie a traseira (bateria) na mesa com a lente da câmera apontada para cima.",
            listOf("• Nariz do drone apontado verticalmente para cima.", "• Acelerômetro esperado: X ≈ +1.00 g."),
            floatArrayOf(1f, 0f, 0f)
        ),
        ImuStepSpec(
            6, R.drawable.imu_icon_step_06, R.drawable.imu_state6,
            "POSIÇÃO 6 DE 6 — DE CABEÇA PARA BAIXO",
            "Apoie o topo do drone virado para a mesa",
            "Vire o drone de ponta-cabeça sobre uma superfície limpa (sem hélices instaladas).",
            listOf("• Parte superior apoiada, sensor ToF apontando para cima.", "• Acelerômetro esperado: Z ≈ +1.00 g."),
            floatArrayOf(0f, 0f, 1f)
        )
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = DialogCalibrationBinding.inflate(layoutInflater)
        setContentView(binding.root)
        window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)

        binding.btnCloseCalibration.setOnClickListener { dismiss() }

        val tabTitles = listOf("IMU (6 Posições)", "Centro Gravidade (CoG)", "Sticks do Controle", "Hélices & Sensores")
        val panels = listOf(binding.panelCalImu, binding.panelCalCog, binding.panelCalSticks, binding.panelCalProps)
        tabTitles.forEach { t -> binding.tabLayoutCal.addTab(binding.tabLayoutCal.newTab().setText(t)) }
        binding.tabLayoutCal.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: TabLayout.Tab) {
                panels.forEachIndexed { idx, v -> v.visibility = if (idx == tab.position) View.VISIBLE else View.GONE }
            }
            override fun onTabUnselected(tab: TabLayout.Tab) {}
            override fun onTabReselected(tab: TabLayout.Tab) {}
        })

        // Chips 1..6 IMU
        chipButtons.clear()
        for (i in 1..6) {
            val b = MaterialButton(context).apply {
                text = "P$i"
                textSize = 11f
                insetTop = 0; insetBottom = 0
                minimumWidth = 0; minWidth = 0
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (i > 1) marginStart = 4
                }
                setOnClickListener { currentStepIdx = i; renderImuStep() }
            }
            chipButtons.add(b)
            binding.containerImuChips.addView(b)
        }

        binding.btnCalPrev.setOnClickListener {
            currentStepIdx = (currentStepIdx - 1).coerceAtLeast(0)
            renderImuStep()
        }
        binding.btnCalNext.setOnClickListener {
            currentStepIdx = (currentStepIdx + 1).coerceAtMost(6)
            renderImuStep()
        }
        binding.btnCalStartImu.setOnClickListener {
            client.startImuCalibration()
            currentStepIdx = 1
            renderImuStep()
            Toast.makeText(context, "Calibração IMU iniciada (0x1054 + 0x005A)", Toast.LENGTH_SHORT).show()
        }

        binding.btnCalGravity.setOnClickListener {
            client.startGravityCalibration()
            Toast.makeText(context, "Calibração CoG iniciada — não toque nos sticks por 15s!", Toast.LENGTH_LONG).show()
        }

        setupStickCalibration()
        renderImuStep()

        uiScope = CoroutineScope(Dispatchers.Main + SupervisorJob()).also { scope ->
            scope.launch {
                client.snapshot.collectLatest { snap -> renderLiveTelemetry(snap) }
            }
            scope.launch {
                bleManager.state.collectLatest { ble ->
                    if (ble.connected) onControllerRawTick(ble.raw.lxRaw, ble.raw.lyRaw, ble.raw.rxRaw, ble.raw.ryRaw)
                }
            }
            scope.launch {
                hidHandler.state.collectLatest { hid ->
                    if (hid.active && !bleManager.state.value.connected) {
                        onControllerRawTick(hid.raw.lxRaw, hid.raw.lyRaw, hid.raw.rxRaw, hid.raw.ryRaw)
                    }
                }
            }
        }
    }

    private fun setupStickCalibration() {
        binding.btnScCenter.setOnClickListener {
            val raw = if (bleManager.state.value.connected) bleManager.state.value.raw else hidHandler.state.value.raw
            workingCal = workingCal.copy(
                lxCenter = raw.lxRaw, lyCenter = raw.lyRaw,
                rxCenter = raw.rxRaw, ryCenter = raw.ryRaw
            )
            Toast.makeText(context, "Centro neutro capturado!", Toast.LENGTH_SHORT).show()
        }
        binding.btnScExtents.setOnClickListener {
            capturingExtents = true
            capLxMin = 512; capLxMax = 512; capLyMin = 512; capLyMax = 512
            capRxMin = 512; capRxMax = 512; capRyMin = 512; capRyMax = 512
            binding.btnScExtents.isEnabled = false
            binding.btnScExtents.text = "GIRANDO (5s)..."
            uiScope?.launch {
                delay(5000L)
                capturingExtents = false
                workingCal = workingCal.copy(
                    lxMin = capLxMin, lxMax = capLxMax,
                    lyMin = capLyMin, lyMax = capLyMax,
                    rxMin = capRxMin, rxMax = capRxMax,
                    ryMin = capRyMin, ryMax = capRyMax
                )
                binding.btnScExtents.isEnabled = true
                binding.btnScExtents.text = "2. LIMITES (5S)"
                Toast.makeText(context, "Limites máximos capturados! Toque em SALVAR.", Toast.LENGTH_SHORT).show()
            }
        }
        binding.btnScSave.setOnClickListener {
            val cur = bleManager.currentProfile()
            bleManager.updateProfile(cur.copy(calibration = workingCal))
            Toast.makeText(context, "Calibração dos sticks salva!", Toast.LENGTH_SHORT).show()
        }
        binding.btnScReset.setOnClickListener {
            val cur = bleManager.currentProfile()
            workingCal = com.tellomodern.controller.controller.StickCalibration()
            bleManager.updateProfile(cur.copy(calibration = workingCal))
            Toast.makeText(context, "Calibração restaurada para 0..512..1023", Toast.LENGTH_SHORT).show()
        }
    }

    private fun onControllerRawTick(lx: Int, ly: Int, rx: Int, ry: Int) {
        if (capturingExtents) {
            capLxMin = minOf(capLxMin, lx); capLxMax = maxOf(capLxMax, lx)
            capLyMin = minOf(capLyMin, ly); capLyMax = maxOf(capLyMax, ly)
            capRxMin = minOf(capRxMin, rx); capRxMax = maxOf(capRxMax, rx)
            capRyMin = minOf(capRyMin, ry); capRyMax = maxOf(capRyMax, ry)
        }
        val cal = if (capturingExtents) {
            workingCal.copy(lxMin = capLxMin, lxMax = capLxMax, lyMin = capLyMin, lyMax = capLyMax, rxMin = capRxMin, rxMax = capRxMax, ryMin = capRyMin, ryMax = capRyMax)
        } else workingCal
        binding.txtStickCalMonitor.text = String.format(
            Locale.US,
            "LX:%d [%d..%d..%d]  LY:%d [%d..%d..%d]\nRX:%d [%d..%d..%d]  RY:%d [%d..%d..%d]",
            lx, cal.lxMin, cal.lxCenter, cal.lxMax,
            ly, cal.lyMin, cal.lyCenter, cal.lyMax,
            rx, cal.rxMin, cal.rxCenter, cal.rxMax,
            ry, cal.ryMin, cal.ryCenter, cal.ryMax
        )
    }

    private fun renderImuStep() {
        val spec = imuSteps[currentStepIdx]
        binding.imgImuPhoto.setImageResource(spec.photoRes)
        binding.imgImuBlueprint.setImageResource(spec.bpRes)
        binding.txtImuStepBadge.text = spec.badge
        binding.txtImuStepTitle.text = spec.title
        binding.txtImuStepDesc.text = spec.desc
        binding.txtImuStepBullets.text = spec.bullets.joinToString("\n")
        for (i in 0 until 6) {
            val active = (i + 1) == currentStepIdx
            chipButtons[i].setTextColor(if (active) Color.parseColor("#00E5FF") else Color.WHITE)
        }
    }

    private fun renderLiveTelemetry(snap: TelloControllerClient.TelloSnapshot) {
        val imu = snap.imu
        binding.txtCalAccelLive.text = String.format(Locale.US, "X: %.2fg · Y: %.2fg · Z: %.2fg", imu.accX, imu.accY, imu.accZ)

        val exp = imuSteps[currentStepIdx].expectedAxis
        if (exp == null) {
            binding.txtCalOrientMatch.text = "Preparação"
            binding.txtCalOrientMatch.setTextColor(Color.parseColor("#94A3B8"))
        } else {
            val aligned = abs(imu.accX - exp[0]) < 0.35f && abs(imu.accY - exp[1]) < 0.35f && abs(imu.accZ - exp[2]) < 0.35f
            binding.txtCalOrientMatch.text = if (aligned) "Alinhado ✓" else "Gire o drone"
            binding.txtCalOrientMatch.setTextColor(Color.parseColor(if (aligned) "#22C55E" else "#F59E0B"))
        }

        val cs = snap.calibrationStatus
        if (cs != null) {
            binding.progressImuBar.progress = cs.progress.coerceIn(0, 100)
            binding.txtImuProgressLabel.text = "Passos concluídos: ${cs.stepsDone}/6 (${cs.progress}%)"
            for (i in 0 until 6) {
                val done = (cs.stepMask and (1 shl i)) != 0
                if (done) chipButtons[i].setBackgroundColor(Color.parseColor("#14532D"))
            }
            if (cs.isDone) {
                binding.imgImuPhoto.setImageResource(R.drawable.calibrate_ok)
                binding.txtImuStepTitle.text = "Calibração da IMU concluída com sucesso (100%)"
            }
        } else {
            val pct = (currentStepIdx * 100) / 6
            binding.progressImuBar.progress = pct
            binding.txtImuProgressLabel.text = "Etapa $currentStepIdx de 6 ($pct%)"
        }

        binding.txtCogStatusLive.text = if (snap.gravityCalibrationRemainingSec > 0.0) {
            String.format(Locale.US, "CALIBRANDO EM PAIRADO — não toque nos sticks (%.1fs restantes)", snap.gravityCalibrationRemainingSec)
        } else {
            "Aguardando início da calibração em hover (15.0s)"
        }

        val fd = snap.flightData
        binding.txtSensorDiagLive.text =
            "IMU: ${if (fd.imuOk) "OK" else "ATENÇÃO"}  |  Barômetro: ${if (fd.pressureOk) "OK" else "ERRO"}\n" +
            "Visão Inferior: ${if (fd.downVisualOk) "OK" else "FRACA"}  |  Gravidade: ${if (fd.gravityOk) "OK" else "DESAL."}\n" +
            "ToF: ${imu.tofRawDistance} mm  |  Temp Alta: ${if (fd.temperatureHigh) "SIM" else "Não"}  |  Vento: ${if (fd.windWarning) "FORTE!" else "Normal"}"
    }

    override fun onStop() {
        uiScope?.cancel()
        uiScope = null
        super.onStop()
    }
}
