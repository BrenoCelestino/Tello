package com.tellomodern.controller.ui

import android.app.Dialog
import android.content.Context
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.SeekBar
import android.widget.Toast
import com.tellomodern.controller.databinding.DialogSettingsBinding
import com.tellomodern.controller.network.TelloControllerClient
import com.tellomodern.controller.protocol.TelloCommands
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

class SettingsDialog(
    context: Context,
    private val client: TelloControllerClient,
    private val onOpenCalibration: (() -> Unit)? = null
) : Dialog(context) {

    private lateinit var binding: DialogSettingsBinding
    private var observerJob: Job? = null
    private val uiScope = CoroutineScope(Dispatchers.Main)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = DialogSettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        window?.setLayout((context.resources.displayMetrics.widthPixels * 0.85).toInt(), ViewGroup.LayoutParams.WRAP_CONTENT)

        val snap = client.snapshot.value
        val bitrates = TelloCommands.VideoBitrate.entries
        binding.spinnerBitrate.adapter = ArrayAdapter(
            context,
            android.R.layout.simple_spinner_dropdown_item,
            bitrates.map { it.label }
        )
        binding.spinnerBitrate.setSelection(bitrates.indexOf(snap.videoBitrate).coerceAtLeast(0))
        binding.switchVideoZoom.isChecked = snap.videoZoom169

        binding.seekExposure.progress = snap.exposureLevel.coerceIn(0, 2)
        binding.txtExposureVal.text = "Exposição (0x0034): nível ${snap.exposureLevel}"
        binding.seekExposure.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                binding.txtExposureVal.text = "Exposição (0x0034): nível $progress"
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        binding.seekAltLimit.progress = (snap.altLimitMeters - 2).coerceIn(0, 28)
        binding.txtAltLimitVal.text = "Limite de Altitude (0x0058): ${snap.altLimitMeters} m"
        binding.seekAltLimit.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                binding.txtAltLimitVal.text = "Limite de Altitude (0x0058): ${progress + 2} m"
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        binding.seekLowBat.progress = (snap.lowBatThresholdPct - 10).coerceIn(0, 40)
        binding.txtLowBatVal.text = "Alerta Bateria Baixa (0x1055): ${snap.lowBatThresholdPct}%"
        binding.seekLowBat.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                binding.txtLowBatVal.text = "Alerta Bateria Baixa (0x1055): ${progress + 10}%"
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        binding.btnBounceToggle.setOnClickListener {
            val active = client.toggleBounce()
            Toast.makeText(context, if (active) "Modo Bounce ATIVADO" else "Modo Bounce DESATIVADO", Toast.LENGTH_SHORT).show()
        }

        binding.btnCalibrateImu.setOnClickListener {
            val open = onOpenCalibration
            if (open != null) {
                dismiss()
                open.invoke()
            } else {
                client.startImuCalibration()
                Toast.makeText(context, "Calibração IMU iniciada — gire o drone nas 6 orientações", Toast.LENGTH_LONG).show()
            }
        }

        binding.btnSendSdkCmd.setOnClickListener {
            val text = binding.editSdkCmd.text?.toString()?.trim().orEmpty()
            if (text.isNotEmpty()) {
                client.sendRawSdkCommand(text)
                binding.editSdkCmd.setText("")
            }
        }

        binding.btnApplySettings.setOnClickListener {
            val selectedRate = bitrates[binding.spinnerBitrate.selectedItemPosition]
            client.setVideoBitrate(selectedRate)
            client.setVideoMode(binding.switchVideoZoom.isChecked)
            client.setExposure(binding.seekExposure.progress)
            client.setAltLimit(binding.seekAltLimit.progress + 2)
            client.setLowBatteryThreshold(binding.seekLowBat.progress + 10)
            Toast.makeText(context, "Parâmetros enviados ao drone", Toast.LENGTH_SHORT).show()
            dismiss()
        }

        binding.btnCloseSettings.setOnClickListener { dismiss() }

        observerJob = uiScope.launch {
            client.snapshot.collectLatest { state ->
                binding.txtFirmwareVal.text = "Firmware: ${state.firmwareVersion} | Alt Limite: ${state.altLimitMeters}m | Bat Min: ${state.lowBatThresholdPct}%"
                val cal = state.calibrationStatus
                if (cal != null) {
                    binding.txtCalibrationProgress.visibility = View.VISIBLE
                    binding.txtCalibrationProgress.text = if (cal.isDone) {
                        "Calibração IMU concluída (100% — 6/6 passos)"
                    } else {
                        "Calibração IMU: ${cal.progress}% (${cal.stepsDone}/6 posições)"
                    }
                }
            }
        }
    }

    override fun onStop() {
        observerJob?.cancel()
        observerJob = null
        super.onStop()
    }
}
