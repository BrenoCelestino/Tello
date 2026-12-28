package com.tellomodern.controller.controller

import android.content.Context
import com.tellomodern.controller.logging.PureJson

enum class StickMode(val code: String, val label: String) {
    MODE2("mode2", "Modo 2 (DJI Padrão: Esq=Alt/Giro, Dir=Frente/Lados)"),
    MODE1("mode1", "Modo 1 (Japonês: Esq=Frente/Giro, Dir=Alt/Lados)"),
    MODE3("mode3", "Modo 3 (Esq=Frente/Lados, Dir=Alt/Giro)");

    companion object {
        fun fromCode(code: String?): StickMode =
            entries.firstOrNull { it.code == code } ?: MODE2
    }
}

data class StickCalibration(
    val lxMin: Int = 0,
    val lxCenter: Int = 512,
    val lxMax: Int = 1023,
    val lyMin: Int = 0,
    val lyCenter: Int = 512,
    val lyMax: Int = 1023,
    val rxMin: Int = 0,
    val rxCenter: Int = 512,
    val rxMax: Int = 1023,
    val ryMin: Int = 0,
    val ryCenter: Int = 512,
    val ryMax: Int = 1023
)

data class ControllerProfile(
    val stickMode: StickMode = StickMode.MODE2,
    val deadzone: Float = 0.08f,
    val expo: Float = 0.25f,
    val invertRoll: Boolean = false,
    val invertPitch: Boolean = false,
    val invertThrottle: Boolean = false,
    val invertYaw: Boolean = false,
    val pilotEnabled: Boolean = true,
    val calibration: StickCalibration = StickCalibration(),
    val buttonMap: Map<String, String> = DEFAULT_BUTTON_MAP
) {
    companion object {
        val DEFAULT_BUTTON_MAP: Map<String, String> = linkedMapOf(
            "R2+Y" to "takeoff_or_land",
            "R2+B" to "cancel_land",
            "R1" to "photo",
            "L1" to "toggle_recording",
            "L2_HOLD" to "fast_mode_hold",
            "L2+up" to "flip_front",
            "L2+down" to "flip_back",
            "L2+left" to "flip_left",
            "L2+right" to "flip_right",
            "A" to "bounce",
            "X" to "toggle_video_aspect",
            "Y" to "video_keyframe",
            "up" to "exposure_up",
            "down" to "exposure_down",
            "C1" to "throw_and_go",
            "C2" to "palm_land",
            "C1+C2+L1+R1" to "emergency"
        )
    }
}

data class T1dParsedState(
    val lxRaw: Int = 512,
    val lyRaw: Int = 512,
    val rxRaw: Int = 512,
    val ryRaw: Int = 512,
    val l2Raw: Int = 0,
    val r2Raw: Int = 0,
    val dpadRaw: Int = 0,
    val buttons: Map<String, Boolean> = EMPTY_BUTTONS
) {
    companion object {
        val ALL_BUTTON_KEYS = listOf(
            "A", "B", "Menu", "X", "Y", "L1", "R1", "L2", "R2", "C1", "C2", "L3", "R3",
            "up", "down", "left", "right"
        )
        val EMPTY_BUTTONS: Map<String, Boolean> = ALL_BUTTON_KEYS.associateWith { false }
    }
}

data class NormalizedAxes(
    val roll: Float = 0f,
    val pitch: Float = 0f,
    val throttle: Float = 0f,
    val yaw: Float = 0f,
    val lx: Float = 0f,
    val ly: Float = 0f,
    val rx: Float = 0f,
    val ry: Float = 0f
)

object GameSirProtocol {
    private val DPAD_MAP: Map<Int, Set<String>> = mapOf(
        1 to setOf("up"),
        2 to setOf("up", "right"),
        3 to setOf("right"),
        4 to setOf("down", "right"),
        5 to setOf("down"),
        6 to setOf("down", "left"),
        7 to setOf("left"),
        8 to setOf("up", "left")
    )

    /**
     * Decodifica pacote BLE de 20 bytes do GameSir T1d (0x8651).
     * Descarta broadcasts periódicos `0xC9 0xC6` e aceita relatórios iniciados com `0xA1`.
     */
    fun parseT1dPacket(data: ByteArray): T1dParsedState? {
        if (data.size < 12) return null
        val b0 = data[0].toInt() and 0xFF
        val b1 = data[1].toInt() and 0xFF
        if (b0 == 0xC9 && b1 == 0xC6) return null
        if (b0 != 0xA1) return null

        val d2 = data[2].toInt() and 0xFF
        val d3 = data[3].toInt() and 0xFF
        val d4 = data[4].toInt() and 0xFF
        val d5 = data[5].toInt() and 0xFF
        val d6 = data[6].toInt() and 0xFF

        val lx = (d2 shl 2) or (d3 ushr 6)
        val ly = ((d3 and 0x3F) shl 4) or (d4 ushr 4)
        val rx = ((d4 and 0x0F) shl 6) or (d5 ushr 2)
        val ry = ((d5 and 0x03) shl 8) or d6

        val l2Raw = data[7].toInt() and 0xFF
        val r2Raw = data[8].toInt() and 0xFF
        val b9 = data[9].toInt() and 0xFF
        val b10 = data[10].toInt() and 0xFF
        val dpad = data[11].toInt() and 0x0F
        val dpadDirs = DPAD_MAP[dpad].orEmpty()

        val buttons = linkedMapOf(
            "A" to ((b9 and 0x01) != 0),
            "B" to ((b9 and 0x02) != 0),
            "Menu" to ((b9 and 0x04) != 0),
            "X" to ((b9 and 0x08) != 0),
            "Y" to ((b9 and 0x10) != 0),
            "L1" to ((b9 and 0x40) != 0),
            "R1" to ((b9 and 0x80) != 0),
            "L2" to (((b10 and 0x01) != 0) || l2Raw > 140),
            "R2" to (((b10 and 0x02) != 0) || r2Raw > 140),
            "C1" to ((b10 and 0x04) != 0),
            "C2" to ((b10 and 0x08) != 0),
            "L3" to ((b10 and 0x20) != 0),
            "R3" to ((b10 and 0x40) != 0),
            "up" to ("up" in dpadDirs),
            "down" to ("down" in dpadDirs),
            "left" to ("left" in dpadDirs),
            "right" to ("right" in dpadDirs)
        )
        return T1dParsedState(lx, ly, rx, ry, l2Raw, r2Raw, dpad, buttons)
    }

    fun normalizeAxis(
        raw: Int,
        minV: Int,
        centerV: Int,
        maxV: Int,
        deadzone: Float,
        expo: Float,
        invert: Boolean = false
    ): Float {
        var v = if (raw >= centerV) {
            val span = maxOf(1, maxV - centerV)
            (raw - centerV).toFloat() / span.toFloat()
        } else {
            val span = maxOf(1, centerV - minV)
            (raw - centerV).toFloat() / span.toFloat()
        }
        v = v.coerceIn(-1f, 1f)
        if (invert) v = -v
        return shapeNormalized(v, deadzone, expo)
    }

    fun shapeNormalized(rawNorm: Float, deadzone: Float, expo: Float): Float {
        val v = rawNorm.coerceIn(-1f, 1f)
        val dz = deadzone.coerceIn(0f, 0.45f)
        if (kotlin.math.abs(v) <= dz) return 0f
        val sign = if (v > 0f) 1f else -1f
        val scaled = ((kotlin.math.abs(v) - dz) / (1f - dz)).coerceIn(0f, 1f)
        val ex = expo.coerceIn(0f, 0.95f)
        val curved = scaled * ((1f - ex) + ex * scaled * scaled)
        return (sign * curved).coerceIn(-1f, 1f)
    }

    fun mapSticksByMode(
        lx: Float,
        ly: Float,
        rx: Float,
        ry: Float,
        mode: StickMode
    ): NormalizedAxes {
        val (r, p, t, y) = when (mode) {
            StickMode.MODE1 -> floatArrayOf(rx, ly, ry, lx)
            StickMode.MODE3 -> floatArrayOf(lx, ly, ry, rx)
            StickMode.MODE2 -> floatArrayOf(rx, ry, ly, lx)
        }
        return NormalizedAxes(r, p, t, y, lx, ly, rx, ry)
    }

    fun applyProfileToRaw(state: T1dParsedState, profile: ControllerProfile): NormalizedAxes {
        val cal = profile.calibration
        val lx = normalizeAxis(state.lxRaw, cal.lxMin, cal.lxCenter, cal.lxMax, profile.deadzone, profile.expo, invert = false)
        val ly = normalizeAxis(state.lyRaw, cal.lyMin, cal.lyCenter, cal.lyMax, profile.deadzone, profile.expo, invert = true)
        val rx = normalizeAxis(state.rxRaw, cal.rxMin, cal.rxCenter, cal.rxMax, profile.deadzone, profile.expo, invert = false)
        val ry = normalizeAxis(state.ryRaw, cal.ryMin, cal.ryCenter, cal.ryMax, profile.deadzone, profile.expo, invert = true)
        return applyInversions(mapSticksByMode(lx, ly, rx, ry, profile.stickMode), profile)
    }

    fun applyInversions(axes: NormalizedAxes, profile: ControllerProfile): NormalizedAxes = axes.copy(
        roll = if (profile.invertRoll) -axes.roll else axes.roll,
        pitch = if (profile.invertPitch) -axes.pitch else axes.pitch,
        throttle = if (profile.invertThrottle) -axes.throttle else axes.throttle,
        yaw = if (profile.invertYaw) -axes.yaw else axes.yaw
    )
}

/**
 * Detecta bordas de subida de botões e combos (GameSir T1d BLE ou HID USB/BT).
 */
class ButtonEdgeDispatcher {
    private var prevButtons: Map<String, Boolean> = T1dParsedState.EMPTY_BUTTONS

    fun processButtons(
        btn: Map<String, Boolean>,
        buttonMap: Map<String, String> = ControllerProfile.DEFAULT_BUTTON_MAP,
        onAction: (comboKey: String, action: String) -> Unit
    ): Boolean {
        val r2 = btn["R2"] == true
        val l2 = btn["L2"] == true
        fun rising(k: String): Boolean = (btn[k] == true) && (prevButtons[k] != true)
        val anyEdge = btn.keys.any { k -> (btn[k] == true) != (prevButtons[k] == true) }

        if (listOf("C1", "C2", "L1", "R1").all { btn[it] == true } &&
            !listOf("C1", "C2", "L1", "R1").all { prevButtons[it] == true }
        ) {
            val act = buttonMap["C1+C2+L1+R1"] ?: "emergency"
            onAction("C1+C2+L1+R1", act)
            prevButtons = btn.toMap()
            return true
        }

        var dispatched = false
        if (r2) {
            for (face in listOf("Y", "B", "A", "X")) {
                val combo = "R2+$face"
                val act = buttonMap[combo]
                if (rising(face) && act != null) {
                    onAction(combo, act)
                    dispatched = true
                    break
                }
            }
        }
        if (!dispatched && l2) {
            for (d in listOf("up", "down", "left", "right")) {
                val combo = "L2+$d"
                val act = buttonMap[combo]
                if (rising(d) && act != null) {
                    onAction(combo, act)
                    dispatched = true
                    break
                }
            }
        }
        if (!dispatched) {
            for (single in listOf("R1", "L1", "A", "X", "Y", "B", "C1", "C2", "up", "down", "left", "right")) {
                if (single == "Y" && r2) continue
                if (single in setOf("up", "down", "left", "right") && l2) continue
                val act = buttonMap[single]
                if (rising(single) && act != null) {
                    onAction(single, act)
                }
            }
        }

        prevButtons = btn.toMap()
        return anyEdge
    }

    fun reset() {
        prevButtons = T1dParsedState.EMPTY_BUTTONS
    }
}

class ControllerProfileStore(context: Context) {
    private val prefs = context.getSharedPreferences("tello_controller_profile", Context.MODE_PRIVATE)

    @Suppress("UNCHECKED_CAST")
    fun load(): ControllerProfile {
        val raw = prefs.getString("profile_json", null) ?: return ControllerProfile()
        return try {
            val m = PureJson.parseObject(raw)
            val calM = (m["calibration"] as? Map<String, Any?>) ?: emptyMap()
            val invM = (m["invert"] as? Map<String, Any?>) ?: emptyMap()
            fun i(k: String, d: Int) = (calM[k] as? Number)?.toInt() ?: d
            ControllerProfile(
                stickMode = StickMode.fromCode(m["stickMode"]?.toString()),
                deadzone = ((m["deadzone"] as? Number)?.toFloat() ?: 0.08f).coerceIn(0f, 0.4f),
                expo = ((m["expo"] as? Number)?.toFloat() ?: 0.25f).coerceIn(0f, 0.9f),
                invertRoll = invM["roll"] == true,
                invertPitch = invM["pitch"] == true,
                invertThrottle = invM["throttle"] == true,
                invertYaw = invM["yaw"] == true,
                pilotEnabled = m["pilotEnabled"] != false,
                calibration = StickCalibration(
                    lxMin = i("lxMin", 0), lxCenter = i("lxCenter", 512), lxMax = i("lxMax", 1023),
                    lyMin = i("lyMin", 0), lyCenter = i("lyCenter", 512), lyMax = i("lyMax", 1023),
                    rxMin = i("rxMin", 0), rxCenter = i("rxCenter", 512), rxMax = i("rxMax", 1023),
                    ryMin = i("ryMin", 0), ryCenter = i("ryCenter", 512), ryMax = i("ryMax", 1023)
                )
            )
        } catch (_: Exception) {
            ControllerProfile()
        }
    }

    fun save(p: ControllerProfile) {
        val m = linkedMapOf<String, Any?>(
            "stickMode" to p.stickMode.code,
            "deadzone" to p.deadzone,
            "expo" to p.expo,
            "pilotEnabled" to p.pilotEnabled,
            "invert" to linkedMapOf(
                "roll" to p.invertRoll,
                "pitch" to p.invertPitch,
                "throttle" to p.invertThrottle,
                "yaw" to p.invertYaw
            ),
            "calibration" to linkedMapOf(
                "lxMin" to p.calibration.lxMin, "lxCenter" to p.calibration.lxCenter, "lxMax" to p.calibration.lxMax,
                "lyMin" to p.calibration.lyMin, "lyCenter" to p.calibration.lyCenter, "lyMax" to p.calibration.lyMax,
                "rxMin" to p.calibration.rxMin, "rxCenter" to p.calibration.rxCenter, "rxMax" to p.calibration.rxMax,
                "ryMin" to p.calibration.ryMin, "ryCenter" to p.calibration.ryCenter, "ryMax" to p.calibration.ryMax
            )
        )
        prefs.edit().putString("profile_json", PureJson.stringify(m)).apply()
    }
}
