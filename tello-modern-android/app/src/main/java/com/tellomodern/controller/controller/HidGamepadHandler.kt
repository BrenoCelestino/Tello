package com.tellomodern.controller.controller

import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import com.tellomodern.controller.logging.TelloLogManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.abs

/**
 * Handler nativo de gamepads Android USB/OTG/Bluetooth HID (Xbox, DualSense, DualShock, 8BitDo).
 */
class HidGamepadHandler(
    private val logManager: TelloLogManager,
    private val profileProvider: () -> ControllerProfile
) {
    data class HidState(
        val active: Boolean = false,
        val deviceName: String = "Nenhum gamepad USB/BT ativo",
        val raw: T1dParsedState = T1dParsedState(),
        val axes: NormalizedAxes = NormalizedAxes()
    )

    var onSticks: ((roll: Float, pitch: Float, throttle: Float, yaw: Float, fastHold: Boolean) -> Unit)? = null
    var onAction: ((action: String) -> Unit)? = null

    private val _state = MutableStateFlow(HidState())
    val state: StateFlow<HidState> = _state.asStateFlow()

    private val pressedKeys = HashMap<String, Boolean>(T1dParsedState.EMPTY_BUTTONS)
    private val dispatcher = ButtonEdgeDispatcher()

    private var normLx = 0f
    private var normLy = 0f
    private var normRx = 0f
    private var normRy = 0f
    private var l2Val = 0f
    private var r2Val = 0f

    fun handleMotionEvent(event: MotionEvent): Boolean {
        val src = event.source
        if ((src and InputDevice.SOURCE_JOYSTICK) == 0 && (src and InputDevice.SOURCE_GAMEPAD) == 0) return false
        if (event.action != MotionEvent.ACTION_MOVE) return false

        val devName = event.device?.name ?: "Gamepad HID"
        normLx = event.getAxisValue(MotionEvent.AXIS_X)
        normLy = -event.getAxisValue(MotionEvent.AXIS_Y) // Android Y+ é para baixo; +1 = cima
        normRx = event.getAxisValue(MotionEvent.AXIS_Z)
        normRy = -event.getAxisValue(MotionEvent.AXIS_RZ)
        l2Val = maxOf(event.getAxisValue(MotionEvent.AXIS_LTRIGGER), event.getAxisValue(MotionEvent.AXIS_BRAKE))
        r2Val = maxOf(event.getAxisValue(MotionEvent.AXIS_RTRIGGER), event.getAxisValue(MotionEvent.AXIS_GAS))

        val hatX = event.getAxisValue(MotionEvent.AXIS_HAT_X)
        val hatY = event.getAxisValue(MotionEvent.AXIS_HAT_Y)
        pressedKeys["left"] = hatX < -0.5f
        pressedKeys["right"] = hatX > 0.5f
        pressedKeys["up"] = hatY < -0.5f
        pressedKeys["down"] = hatY > 0.5f
        pressedKeys["L2"] = l2Val > 0.55f
        pressedKeys["R2"] = r2Val > 0.55f

        publishState(devName)
        return true
    }

    fun handleKeyEvent(keyCode: Int, event: KeyEvent): Boolean {
        val src = event.source
        if ((src and InputDevice.SOURCE_GAMEPAD) == 0 && (src and InputDevice.SOURCE_JOYSTICK) == 0) return false
        val down = event.action == KeyEvent.ACTION_DOWN
        if (!down && event.action != KeyEvent.ACTION_UP) return false
        if (down && event.repeatCount > 0) return true

        val mapped = when (keyCode) {
            KeyEvent.KEYCODE_BUTTON_A -> "A"
            KeyEvent.KEYCODE_BUTTON_B -> "B"
            KeyEvent.KEYCODE_BUTTON_X -> "X"
            KeyEvent.KEYCODE_BUTTON_Y -> "Y"
            KeyEvent.KEYCODE_BUTTON_L1 -> "L1"
            KeyEvent.KEYCODE_BUTTON_R1 -> "R1"
            KeyEvent.KEYCODE_BUTTON_L2 -> "L2"
            KeyEvent.KEYCODE_BUTTON_R2 -> "R2"
            KeyEvent.KEYCODE_BUTTON_SELECT, KeyEvent.KEYCODE_BUTTON_C -> "C1"
            KeyEvent.KEYCODE_BUTTON_START, KeyEvent.KEYCODE_BUTTON_Z -> "C2"
            KeyEvent.KEYCODE_BUTTON_THUMBL -> "L3"
            KeyEvent.KEYCODE_BUTTON_THUMBR -> "R3"
            KeyEvent.KEYCODE_DPAD_UP -> "up"
            KeyEvent.KEYCODE_DPAD_DOWN -> "down"
            KeyEvent.KEYCODE_DPAD_LEFT -> "left"
            KeyEvent.KEYCODE_DPAD_RIGHT -> "right"
            else -> return false
        }
        pressedKeys[mapped] = down
        val devName = event.device?.name ?: "Gamepad HID"
        publishState(devName)
        return true
    }

    private fun publishState(devName: String) {
        val profile = profileProvider()
        val lx = GameSirProtocol.shapeNormalized(normLx, profile.deadzone, profile.expo)
        val ly = GameSirProtocol.shapeNormalized(normLy, profile.deadzone, profile.expo)
        val rx = GameSirProtocol.shapeNormalized(normRx, profile.deadzone, profile.expo)
        val ry = GameSirProtocol.shapeNormalized(normRy, profile.deadzone, profile.expo)
        val axes = GameSirProtocol.applyInversions(
            GameSirProtocol.mapSticksByMode(lx, ly, rx, ry, profile.stickMode),
            profile
        )

        val l2Down = pressedKeys["L2"] == true
        val fastHold = l2Down && listOf("up", "down", "left", "right").none { pressedKeys[it] == true }

        if (profile.pilotEnabled) {
            onSticks?.invoke(axes.roll, axes.pitch, axes.throttle, axes.yaw, fastHold)
        }

        dispatcher.processButtons(pressedKeys, profile.buttonMap) { combo, action ->
            logManager.log(TelloLogManager.Level.INFO, TelloLogManager.Category.BLE, "Botão/Combo HID ($devName)", "$combo -> $action")
            onAction?.invoke(action)
        }

        fun to10Bit(v: Float) = (512 + (v.coerceIn(-1f, 1f) * 511f).toInt()).coerceIn(0, 1023)
        val rawSim = T1dParsedState(
            lxRaw = to10Bit(normLx),
            lyRaw = to10Bit(-normLy),
            rxRaw = to10Bit(normRx),
            ryRaw = to10Bit(-normRy),
            l2Raw = (abs(l2Val) * 255).toInt(),
            r2Raw = (abs(r2Val) * 255).toInt(),
            dpadRaw = 0,
            buttons = pressedKeys.toMap()
        )
        _state.value = HidState(active = true, deviceName = devName, raw = rawSim, axes = axes)
    }
}
