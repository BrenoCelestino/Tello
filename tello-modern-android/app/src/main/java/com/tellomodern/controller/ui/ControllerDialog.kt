package com.tellomodern.controller.ui

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import com.google.android.material.button.MaterialButton
import com.tellomodern.controller.R
import com.tellomodern.controller.controller.ControllerProfile
import com.tellomodern.controller.controller.GameSirBleManager
import com.tellomodern.controller.controller.HidGamepadHandler
import com.tellomodern.controller.controller.StickMode
import com.tellomodern.controller.databinding.DialogControllerBinding
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

class ControllerDialog(
    context: Context,
    private val bleManager: GameSirBleManager,
    private val hidHandler: HidGamepadHandler,
    private val onRequestBlePermissions: ((List<String>) -> Unit)? = null
) : Dialog(context) {

    private lateinit var binding: DialogControllerBinding
    private var uiScope: CoroutineScope? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = DialogControllerBinding.inflate(layoutInflater)
        setContentView(binding.root)
        window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)

        binding.btnCloseController.setOnClickListener { dismiss() }

        val p = bleManager.currentProfile()
        val modes = StickMode.entries
        binding.spinnerStickMode.adapter = ArrayAdapter(
            context,
            android.R.layout.simple_spinner_dropdown_item,
            modes.map { it.label }
        )
        binding.spinnerStickMode.setSelection(modes.indexOf(p.stickMode).coerceAtLeast(0))

        binding.switchPilotEnabled.isChecked = p.pilotEnabled
        binding.seekDeadzone.progress = (p.deadzone * 100).toInt().coerceIn(0, 30)
        binding.txtDeadzoneVal.text = "Zona Morta: ${binding.seekDeadzone.progress}%"
        binding.seekDeadzone.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, prog: Int, fromUser: Boolean) {
                binding.txtDeadzoneVal.text = "Zona Morta: $prog%"
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })

        binding.seekExpo.progress = (p.expo * 100).toInt().coerceIn(0, 80)
        binding.txtExpoVal.text = "Curva Exponencial: ${binding.seekExpo.progress}%"
        binding.seekExpo.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, prog: Int, fromUser: Boolean) {
                binding.txtExpoVal.text = "Curva Exponencial: $prog%"
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })

        binding.chkInvRoll.isChecked = p.invertRoll
        binding.chkInvPitch.isChecked = p.invertPitch
        binding.chkInvThrottle.isChecked = p.invertThrottle
        binding.chkInvYaw.isChecked = p.invertYaw

        binding.txtControllerMapSummary.text = ControllerProfile.DEFAULT_BUTTON_MAP.entries
            .joinToString("\n") { (k, v) -> "• $k  →  $v" }

        binding.btnBleScan.setOnClickListener {
            val missing = bleManager.missingPermissions()
            if (missing.isNotEmpty()) {
                onRequestBlePermissions?.invoke(missing)
                Toast.makeText(context, "Autorize Bluetooth e toque novamente em Procurar.", Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }
            bleManager.startScan(showAll = binding.switchBleShowAll.isChecked)
        }

        binding.btnBleDisconnect.setOnClickListener {
            bleManager.disconnect()
        }

        binding.btnSaveControllerProfile.setOnClickListener {
            val cur = bleManager.currentProfile()
            val updated = cur.copy(
                stickMode = modes[binding.spinnerStickMode.selectedItemPosition],
                deadzone = binding.seekDeadzone.progress / 100f,
                expo = binding.seekExpo.progress / 100f,
                pilotEnabled = binding.switchPilotEnabled.isChecked,
                invertRoll = binding.chkInvRoll.isChecked,
                invertPitch = binding.chkInvPitch.isChecked,
                invertThrottle = binding.chkInvThrottle.isChecked,
                invertYaw = binding.chkInvYaw.isChecked
            )
            bleManager.updateProfile(updated)
            Toast.makeText(context, "Perfil do controle salvo!", Toast.LENGTH_SHORT).show()
        }

        uiScope = CoroutineScope(Dispatchers.Main + SupervisorJob()).also { scope ->
            scope.launch {
                bleManager.state.collectLatest { st -> renderBle(st) }
            }
            scope.launch {
                hidHandler.state.collectLatest { hid ->
                    binding.txtHidStatus.text = if (hid.active) {
                        "HID Ativo: ${hid.deviceName}"
                    } else {
                        "HID USB/BT: Nenhum gamepad detectado (pressione qualquer botão)"
                    }
                    if (hid.active && !bleManager.state.value.connected) {
                        binding.diagramControllerLive.updateLiveState(hid.raw)
                        binding.txtRawAxesMonitor.text =
                            "LX:${hid.raw.lxRaw}  LY:${hid.raw.lyRaw}  RX:${hid.raw.rxRaw}  RY:${hid.raw.ryRaw}  L2:${hid.raw.l2Raw}  R2:${hid.raw.r2Raw}"
                    }
                }
            }
        }
    }

    private fun renderBle(st: GameSirBleManager.BleUiState) {
        binding.imgGamesirIcon.setImageResource(
            if (st.connected) R.drawable.gamesir_icon_conn else R.drawable.gamesir_icon_disconn
        )
        binding.btnBleDisconnect.visibility = if (st.connected || st.connecting) View.VISIBLE else View.GONE
        binding.btnBleScan.text = if (st.scanning) "BUSCANDO..." else "PROCURAR T1D"
        binding.btnBleScan.isEnabled = !st.scanning

        binding.txtBleStatus.text = when {
            st.connected -> "Conectado: ${st.deviceName} [${st.deviceAddress}] (${st.packetsRx} pct)"
            st.connecting -> "Conectando GATT em ${st.deviceName}..."
            st.lastError != null -> "Erro BLE: ${st.lastError}"
            st.scanning -> "Procurando controles BLE próximos..."
            else -> "Status BLE: Desconectado"
        }

        if (st.connected) {
            binding.diagramControllerLive.updateLiveState(st.raw)
            binding.txtRawAxesMonitor.text =
                "LX:${st.raw.lxRaw}  LY:${st.raw.lyRaw}  RX:${st.raw.rxRaw}  RY:${st.raw.ryRaw}  L2:${st.raw.l2Raw}  R2:${st.raw.r2Raw}"
        }

        binding.containerBleDevices.removeAllViews()
        if (st.devices.isEmpty()) {
            val emptyTv = TextView(context).apply {
                text = if (st.scanning) "Procurando dispositivos BLE..." else "Nenhum controle listado ainda."
                setTextColor(Color.parseColor("#94A3B8"))
                textSize = 11f
                setPadding(4, 6, 4, 6)
            }
            binding.containerBleDevices.addView(emptyTv)
            return
        }

        for (dev in st.devices) {
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundColor(Color.parseColor("#090D16"))
                setPadding(12, 8, 12, 8)
                val lp = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = 6 }
                layoutParams = lp
            }
            val info = TextView(context).apply {
                text = "${dev.name}${if (dev.isGameSir) " ★ [T1d]" else ""}\n${dev.address} · ${dev.rssi} dBm"
                setTextColor(if (dev.isGameSir) Color.parseColor("#00E5FF") else Color.WHITE)
                textSize = 11.5f
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val btnConn = MaterialButton(context).apply {
                text = "Conectar"
                textSize = 11f
                setOnClickListener { bleManager.connect(dev.address, dev.name) }
            }
            row.addView(info)
            row.addView(btnConn)
            binding.containerBleDevices.addView(row)
        }
    }

    override fun onStop() {
        bleManager.stopScan()
        uiScope?.cancel()
        uiScope = null
        super.onStop()
    }
}
