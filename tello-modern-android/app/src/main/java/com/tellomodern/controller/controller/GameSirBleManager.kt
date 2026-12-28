package com.tellomodern.controller.controller

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import com.tellomodern.controller.logging.TelloLogManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.UUID
import kotlin.math.abs

/**
 * Scanner e cliente GATT BLE nativo do Android para o controle oficial GameSir T1d
 * (`service = 00008650`, `notify = 00008651`) — conecta sem pareamento prévio nas Configurações.
 */
class GameSirBleManager(
    private val context: Context,
    private val logManager: TelloLogManager,
    private val profileStore: ControllerProfileStore
) {

    data class BleDeviceItem(
        val address: String,
        val name: String,
        val rssi: Int,
        val isGameSir: Boolean
    )

    data class BleUiState(
        val scanning: Boolean = false,
        val connecting: Boolean = false,
        val connected: Boolean = false,
        val deviceName: String? = null,
        val deviceAddress: String? = null,
        val packetsRx: Int = 0,
        val lastError: String? = null,
        val devices: List<BleDeviceItem> = emptyList(),
        val raw: T1dParsedState = T1dParsedState(),
        val axes: NormalizedAxes = NormalizedAxes(),
        val profile: ControllerProfile = ControllerProfile()
    )

    var onSticks: ((roll: Float, pitch: Float, throttle: Float, yaw: Float, fastHold: Boolean) -> Unit)? = null
    var onAction: ((action: String) -> Unit)? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private val btManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    private val adapter: BluetoothAdapter? = btManager?.adapter

    private val _state = MutableStateFlow(BleUiState(profile = profileStore.load()))
    val state: StateFlow<BleUiState> = _state.asStateFlow()

    private val dispatcher = ButtonEdgeDispatcher()
    private val foundMap = LinkedHashMap<String, BleDeviceItem>()
    private var scanShowAll = false
    private var activeGatt: BluetoothGatt? = null
    private var lastLoggedAxes = floatArrayOf(0f, 0f, 0f, 0f)
    private var packetsRxCount = 0

    fun currentProfile(): ControllerProfile = _state.value.profile

    fun updateProfile(newProfile: ControllerProfile) {
        profileStore.save(newProfile)
        _state.value = _state.value.copy(profile = newProfile)
        logManager.log(
            TelloLogManager.Level.INFO,
            TelloLogManager.Category.BLE,
            "Perfil do controle atualizado",
            "Modo=${newProfile.stickMode.code} Deadzone=${(newProfile.deadzone * 100).toInt()}% Expo=${(newProfile.expo * 100).toInt()}%"
        )
    }

    fun missingPermissions(): List<String> {
        val list = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_SCAN) != PackageManager.PERMISSION_GRANTED) {
                list.add(Manifest.permission.BLUETOOTH_SCAN)
            }
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
                list.add(Manifest.permission.BLUETOOTH_CONNECT)
            }
        } else {
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
                list.add(Manifest.permission.ACCESS_FINE_LOCATION)
            }
        }
        return list
    }

    private val scanCallback = object : ScanCallback() {
        @SuppressLint("MissingPermission")
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val dev = result.device ?: return
            val name = (dev.name ?: result.scanRecord?.deviceName ?: "").trim()
            val uuids = result.scanRecord?.serviceUuids?.map { it.uuid }.orEmpty()
            val isGs = name.contains("gamesir", ignoreCase = true) ||
                name.contains("t1d", ignoreCase = true) ||
                SERVICE_UUID in uuids
            if (!scanShowAll && !isGs) return
            if (name.isEmpty() && !scanShowAll && !isGs) return

            val item = BleDeviceItem(
                address = dev.address,
                name = name.ifEmpty { "BLE (${dev.address})" },
                rssi = result.rssi,
                isGameSir = isGs
            )
            synchronized(foundMap) {
                foundMap[dev.address] = item
                val sorted = foundMap.values.sortedWith(
                    compareByDescending<BleDeviceItem> { it.isGameSir }.thenByDescending { it.rssi }
                )
                _state.value = _state.value.copy(devices = sorted)
            }
        }

        override fun onScanFailed(errorCode: Int) {
            _state.value = _state.value.copy(scanning = false, lastError = "Scan BLE erro=$errorCode")
            logManager.log(TelloLogManager.Level.ERROR, TelloLogManager.Category.BLE, "Falha no scan BLE", "errorCode=$errorCode")
        }
    }

    @SuppressLint("MissingPermission")
    fun startScan(showAll: Boolean = false, durationMs: Long = 5000L): Boolean {
        val bt = adapter
        if (bt == null || !bt.isEnabled) {
            _state.value = _state.value.copy(lastError = "Ligue o Bluetooth do celular para buscar o GameSir T1d.")
            return false
        }
        if (missingPermissions().isNotEmpty()) {
            _state.value = _state.value.copy(lastError = "Conceda permissão Bluetooth para localizar o controle.")
            return false
        }
        stopScan()
        scanShowAll = showAll
        synchronized(foundMap) { foundMap.clear() }
        _state.value = _state.value.copy(scanning = true, lastError = null, devices = emptyList())
        logManager.log(TelloLogManager.Level.INFO, TelloLogManager.Category.BLE, "Varredura BLE iniciada", "showAll=$showAll")

        val scanner = bt.bluetoothLeScanner
        if (scanner == null) {
            _state.value = _state.value.copy(scanning = false, lastError = "Scanner BLE indisponível")
            return false
        }
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        scanner.startScan(null, settings, scanCallback)
        mainHandler.postDelayed({ stopScan() }, durationMs)
        return true
    }

    @SuppressLint("MissingPermission")
    fun stopScan() {
        if (!_state.value.scanning) return
        try {
            adapter?.bluetoothLeScanner?.stopScan(scanCallback)
        } catch (_: Exception) {
        }
        _state.value = _state.value.copy(scanning = false)
    }

    @SuppressLint("MissingPermission")
    fun connect(address: String, displayName: String? = null) {
        stopScan()
        disconnect()
        val dev = adapter?.getRemoteDevice(address)
        if (dev == null) {
            _state.value = _state.value.copy(lastError = "Dispositivo BLE não encontrado: $address")
            return
        }
        _state.value = _state.value.copy(connecting = true, connected = false, deviceAddress = address, deviceName = displayName ?: dev.name ?: address, lastError = null)
        logManager.log(TelloLogManager.Level.INFO, TelloLogManager.Category.BLE, "Conectando GameSir T1d BLE", "${displayName ?: dev.name} [$address]")

        val cb = object : BluetoothGattCallback() {
            override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
                if (status != BluetoothGatt.GATT_SUCCESS && newState == BluetoothProfile.STATE_DISCONNECTED) {
                    _state.value = _state.value.copy(connecting = false, connected = false, lastError = "GATT desconectado (status=$status)")
                    logManager.log(TelloLogManager.Level.WARN, TelloLogManager.Category.BLE, "GameSir BLE desconectado", "status=$status")
                    if (_state.value.profile.pilotEnabled) onSticks?.invoke(0f, 0f, 0f, 0f, false)
                    gatt.close()
                    if (activeGatt == gatt) activeGatt = null
                    return
                }
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    logManager.log(TelloLogManager.Level.INFO, TelloLogManager.Category.BLE, "GATT conectado — descobrindo serviços", address)
                    gatt.discoverServices()
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    _state.value = _state.value.copy(connecting = false, connected = false)
                    if (_state.value.profile.pilotEnabled) onSticks?.invoke(0f, 0f, 0f, 0f, false)
                    gatt.close()
                    if (activeGatt == gatt) activeGatt = null
                }
            }

            override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
                val svc = gatt.getService(SERVICE_UUID)
                val ch = svc?.getCharacteristic(NOTIFY_UUID)
                if (status != BluetoothGatt.GATT_SUCCESS || ch == null) {
                    _state.value = _state.value.copy(connecting = false, connected = false, lastError = "Característica GameSir 0x8651 não encontrada")
                    logManager.log(TelloLogManager.Level.ERROR, TelloLogManager.Category.BLE, "Serviço 8650/8651 ausente", "status=$status")
                    gatt.disconnect()
                    return
                }
                gatt.setCharacteristicNotification(ch, true)
                val desc = ch.getDescriptor(CCC_UUID)
                if (desc != null) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        gatt.writeDescriptor(desc, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
                    } else {
                        @Suppress("DEPRECATION")
                        desc.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                        @Suppress("DEPRECATION")
                        gatt.writeDescriptor(desc)
                    }
                }
                packetsRxCount = 0
                dispatcher.reset()
                _state.value = _state.value.copy(connecting = false, connected = true, lastError = null)
                logManager.log(TelloLogManager.Level.INFO, TelloLogManager.Category.BLE, "GameSir T1d pronto!", "$address (notificações 0x8651 ativas)")
            }

            override fun onCharacteristicChanged(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                value: ByteArray
            ) {
                if (characteristic.uuid == NOTIFY_UUID) injectPacket(value)
            }

            @Deprecated("Deprecated in Android 13")
            override fun onCharacteristicChanged(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic
            ) {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU && characteristic.uuid == NOTIFY_UUID) {
                    @Suppress("DEPRECATION")
                    val bytes = characteristic.value ?: return
                    injectPacket(bytes)
                }
            }
        }

        activeGatt = dev.connectGatt(context, false, cb, BluetoothDevice.TRANSPORT_LE)
    }

    @SuppressLint("MissingPermission")
    fun disconnect() {
        stopScan()
        dispatcher.reset()
        val g = activeGatt
        activeGatt = null
        if (g != null) {
            try { g.disconnect() } catch (_: Exception) {}
            try { g.close() } catch (_: Exception) {}
            logManager.log(TelloLogManager.Level.INFO, TelloLogManager.Category.BLE, "Controle BLE encerrado", _state.value.deviceName ?: "")
        }
        _state.value = _state.value.copy(connecting = false, connected = false)
    }

    fun injectPacket(data: ByteArray): Boolean {
        val parsed = GameSirProtocol.parseT1dPacket(data) ?: return false
        packetsRxCount++
        val profile = _state.value.profile
        val axes = GameSirProtocol.applyProfileToRaw(parsed, profile)
        val btn = parsed.buttons
        val l2Down = btn["L2"] == true
        val fastHold = l2Down && listOf("up", "down", "left", "right").none { btn[it] == true }

        if (profile.pilotEnabled) {
            onSticks?.invoke(axes.roll, axes.pitch, axes.throttle, axes.yaw, fastHold)
        }

        val edge = dispatcher.processButtons(btn, profile.buttonMap) { combo, action ->
            logManager.log(TelloLogManager.Level.INFO, TelloLogManager.Category.BLE, "Combo/Botão BLE acionado", "$combo -> $action")
            onAction?.invoke(action)
        }

        val moved = abs(axes.roll - lastLoggedAxes[0]) >= 0.02f ||
            abs(axes.pitch - lastLoggedAxes[1]) >= 0.02f ||
            abs(axes.throttle - lastLoggedAxes[2]) >= 0.02f ||
            abs(axes.yaw - lastLoggedAxes[3]) >= 0.02f
        if (edge || moved) {
            lastLoggedAxes = floatArrayOf(axes.roll, axes.pitch, axes.throttle, axes.yaw)
            val pressed = btn.entries.filter { it.value }.joinToString(",") { it.key }.ifEmpty { "axes" }
            logManager.collector?.recordCommPacket(
                direction = "RX",
                channel = "BLE_8651",
                data = data,
                srcIp = "127.0.0.2",
                srcPort = 8651,
                dstIp = "127.0.0.1",
                dstPort = 8651,
                kind = "BLE_REPORT",
                cmdLabel = "BLE_T1D",
                summary = "btn=[$pressed] R=%.2f P=%.2f T=%.2f Y=%.2f".format(axes.roll, axes.pitch, axes.throttle, axes.yaw)
            )
        }

        _state.value = _state.value.copy(packetsRx = packetsRxCount, raw = parsed, axes = axes)
        return true
    }

    companion object {
        val SERVICE_UUID: UUID = UUID.fromString("00008650-0000-1000-8000-00805f9b34fb")
        val NOTIFY_UUID: UUID = UUID.fromString("00008651-0000-1000-8000-00805f9b34fb")
        val CCC_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    }
}
