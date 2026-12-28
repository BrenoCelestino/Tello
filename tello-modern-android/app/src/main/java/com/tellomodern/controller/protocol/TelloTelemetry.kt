package com.tellomodern.controller.protocol

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.atan2
import kotlin.math.asin

/**
 * Decodificadores de telemetria (`0x0056`), logs internos XOR (`0x1051`), calibração IMU (`0x005B`)
 * e montagem de fotos (`0x0062` / `0x0063` / `0x0064`).
 */
data class FlightData(
    val heightDm: Int = 0,          // decímetros (1 = 0.1 m)
    val northSpeedDmS: Int = 0,     // dm/s
    val eastSpeedDmS: Int = 0,      // dm/s
    val groundSpeedDmS: Int = 0,    // dm/s (velocidade vertical/composta reportada pelo FC)
    val flyTimeDs: Int = 0,         // décimos de segundo
    val imuOk: Boolean = false,
    val pressureOk: Boolean = false,
    val downVisualOk: Boolean = false,
    val powerOk: Boolean = false,
    val batteryStateOk: Boolean = false,
    val gravityOk: Boolean = false,
    val windWarning: Boolean = false,
    val imuCalibrationState: Int = 0,
    val batteryPercentage: Int = 0,
    val droneBatteryLeft: Int = 0,
    val droneFlyTimeLeftSec: Int = 0,
    val emSky: Boolean = false,
    val emGround: Boolean = false,
    val emOpen: Boolean = false,
    val droneHover: Boolean = false,
    val outageRecording: Boolean = false,
    val batteryLow: Boolean = false,
    val batteryLower: Boolean = false,
    val factoryMode: Boolean = false,
    val flyMode: Int = 0,
    val throwFlyTimer: Int = 0,
    val cameraState: Int = 0,
    val electricalMachineryState: Int = 0,
    val frontIn: Boolean = false,
    val frontOut: Boolean = false,
    val frontLsc: Boolean = false,
    val temperatureHigh: Boolean = false
) {
    val heightMeters: Float get() = heightDm / 10f
    val speedMetersPerSec: Float
        get() = kotlin.math.hypot(northSpeedDmS / 10f, eastSpeedDmS / 10f)
    val flyTimeSeconds: Int get() = flyTimeDs / 10
    val isFlying: Boolean get() = emSky || heightDm > 0 || flyMode == 6 || flyMode == 11 || flyMode == 12

    fun flyModeLabel(): String = when (flyMode) {
        1 -> "SOLO"
        6 -> "PAIRANDO"
        10 -> "POUSANDO"
        11 -> "DECOLANDO"
        12 -> "POUSANDO"
        24 -> "THROW & GO"
        32 -> "PALM LAND"
        34 -> "BOUNCE"
        else -> "MODO $flyMode"
    }

    companion object {
        private fun s16(data: ByteArray, idx: Int): Int {
            val lo = data[idx].toInt() and 0xFF
            val hi = data[idx + 1].toInt()
            return (hi shl 8) or lo
        }

        private fun u8(data: ByteArray, idx: Int): Int = data[idx].toInt() and 0xFF

        fun decode(data: ByteArray): FlightData? {
            if (data.size < 24) return null
            val b10 = u8(data, 10)
            val b17 = u8(data, 17)
            val b22 = u8(data, 22)
            val b23 = u8(data, 23)
            return FlightData(
                heightDm = s16(data, 0),
                northSpeedDmS = s16(data, 2),
                eastSpeedDmS = s16(data, 4),
                groundSpeedDmS = s16(data, 6),
                flyTimeDs = s16(data, 8),
                imuOk = (b10 and 0x01) != 0,
                pressureOk = ((b10 ushr 1) and 0x01) != 0,
                downVisualOk = ((b10 ushr 2) and 0x01) != 0,
                powerOk = ((b10 ushr 3) and 0x01) != 0,
                batteryStateOk = ((b10 ushr 4) and 0x01) != 0,
                gravityOk = ((b10 ushr 5) and 0x01) != 0,
                windWarning = ((b10 ushr 7) and 0x01) != 0,
                imuCalibrationState = u8(data, 11),
                batteryPercentage = u8(data, 12),
                droneBatteryLeft = s16(data, 13),
                droneFlyTimeLeftSec = s16(data, 15),
                emSky = (b17 and 0x01) != 0,
                emGround = ((b17 ushr 1) and 0x01) != 0,
                emOpen = ((b17 ushr 2) and 0x01) != 0,
                droneHover = ((b17 ushr 3) and 0x01) != 0,
                outageRecording = ((b17 ushr 4) and 0x01) != 0,
                batteryLow = ((b17 ushr 5) and 0x01) != 0,
                batteryLower = ((b17 ushr 6) and 0x01) != 0,
                factoryMode = ((b17 ushr 7) and 0x01) != 0,
                flyMode = u8(data, 18),
                throwFlyTimer = u8(data, 19),
                cameraState = u8(data, 20),
                electricalMachineryState = u8(data, 21),
                frontIn = (b22 and 0x01) != 0,
                frontOut = ((b22 ushr 1) and 0x01) != 0,
                frontLsc = ((b22 ushr 2) and 0x01) != 0,
                temperatureHigh = (b23 and 0x01) != 0
            )
        }
    }
}

data class ImuTelemetry(
    val tick: Long = 0,
    val accX: Float = 0f,
    val accY: Float = 0f,
    val accZ: Float = 0f,
    val gyroX: Float = 0f,
    val gyroY: Float = 0f,
    val gyroZ: Float = 0f,
    val rollDeg: Float = 0f,
    val pitchDeg: Float = 0f,
    val yawDeg: Float = 0f,
    val mvoVelX: Float = 0f,
    val mvoVelY: Float = 0f,
    val mvoVelZ: Float = 0f,
    val mvoPosX: Float = 0f,
    val mvoPosY: Float = 0f,
    val mvoPosZ: Float = 0f,
    val tofRawDistance: Int = 0,
    val hasImu: Boolean = false,
    val hasMvo: Boolean = false
)

data class CalibrationStatus(
    val stepMask: Int,
    val progress: Int
) {
    val stepsDone: Int get() = Integer.bitCount(stepMask and 0x3F)
    val isDone: Boolean get() = progress >= 100

    companion object {
        fun decode(payload: ByteArray): CalibrationStatus? {
            if (payload.size < 4) return null
            return CalibrationStatus(
                stepMask = payload[1].toInt() and 0xFF,
                progress = payload[3].toInt() and 0xFF
            )
        }
    }
}

object LogDataParser {

    const val RECORD_TOF = 16
    const val RECORD_MVO = 29
    const val RECORD_GYRO = 1305
    const val RECORD_CONTROL = 1306
    const val RECORD_IMU_ATTI = 2048

    /**
     * Decodifica um payload `0x1051` (`LOG_DATA_MSG`), pulando o byte inicial de sequência
     * quando presente (`payload[1..end]`). Cada sub-registro inicia com `0x55`, tem comprimento
     * little-endian de 2 bytes e payload XORado com `tick[0]` (offset +6).
     */
    fun parseLogData(payload: ByteArray, current: ImuTelemetry): ImuTelemetry {
        if (payload.size < 13) return current
        // O primeiro byte do payload de 0x1051 é um contador antes dos blocos 0x55
        var pos = if ((payload[0].toInt() and 0xFF) != 0x55 && (payload[1].toInt() and 0xFF) == 0x55) 1 else 0
        var updated = current

        while (pos + 12 <= payload.size) {
            if ((payload[pos].toInt() and 0xFF) != 0x55) break
            val len = (payload[pos + 1].toInt() and 0xFF) or ((payload[pos + 2].toInt() and 0xFF) shl 8)
            if (len < 12 || pos + len > payload.size) break

            val recId = (payload[pos + 4].toInt() and 0xFF) or ((payload[pos + 5].toInt() and 0xFF) shl 8)
            val tick = (payload[pos + 6].toLong() and 0xFFL) or
                ((payload[pos + 7].toLong() and 0xFFL) shl 8) or
                ((payload[pos + 8].toLong() and 0xFFL) shl 16) or
                ((payload[pos + 9].toLong() and 0xFFL) shl 24)
            val xorKey = payload[pos + 6].toInt() and 0xFF

            val recLen = len - 12
            if (recLen > 0) {
                val dec = ByteArray(recLen)
                for (i in 0 until recLen) {
                    dec[i] = ((payload[pos + 10 + i].toInt() and 0xFF) xor xorKey).toByte()
                }
                val bb = ByteBuffer.wrap(dec).order(ByteOrder.LITTLE_ENDIAN)
                when (recId) {
                    RECORD_IMU_ATTI -> if (dec.size >= 88) {
                        val accX = bb.getFloat(20)
                        val accY = bb.getFloat(24)
                        val accZ = bb.getFloat(28)
                        val gyroX = bb.getFloat(32)
                        val gyroY = bb.getFloat(36)
                        val gyroZ = bb.getFloat(40)
                        val q0 = bb.getFloat(48)
                        val q1 = bb.getFloat(52)
                        val q2 = bb.getFloat(56)
                        val q3 = bb.getFloat(60)
                        val (roll, pitch, yaw) = quaternionToEulerDeg(q0, q1, q2, q3)
                        updated = updated.copy(
                            tick = tick,
                            accX = accX,
                            accY = accY,
                            accZ = accZ,
                            gyroX = gyroX,
                            gyroY = gyroY,
                            gyroZ = gyroZ,
                            rollDeg = roll,
                            pitchDeg = pitch,
                            yawDeg = yaw,
                            hasImu = true
                        )
                    }
                    RECORD_MVO -> if (dec.size >= 20) {
                        val vx = bb.getShort(2) / 100f
                        val vy = bb.getShort(4) / 100f
                        val vz = bb.getShort(6) / 100f
                        val px = bb.getFloat(8)
                        val py = bb.getFloat(12)
                        val pz = bb.getFloat(16)
                        updated = updated.copy(
                            mvoVelX = vx,
                            mvoVelY = vy,
                            mvoVelZ = vz,
                            mvoPosX = px,
                            mvoPosY = py,
                            mvoPosZ = pz,
                            hasMvo = true
                        )
                    }
                    RECORD_TOF -> if (dec.size >= 2) {
                        val dist = bb.getShort(0).toInt()
                        updated = updated.copy(tofRawDistance = dist)
                    }
                }
            }
            pos += len
        }
        return updated
    }

    private fun quaternionToEulerDeg(q0: Float, q1: Float, q2: Float, q3: Float): Triple<Float, Float, Float> {
        val sinrCosp = 2.0 * (q0 * q1 + q2 * q3)
        val cosrCosp = 1.0 - 2.0 * (q1 * q1 + q2 * q2)
        val roll = Math.toDegrees(atan2(sinrCosp, cosrCosp)).toFloat()

        val sinp = (2.0 * (q0 * q2 - q3 * q1)).coerceIn(-1.0, 1.0)
        val pitch = Math.toDegrees(asin(sinp)).toFloat()

        val sinyCosp = 2.0 * (q0 * q3 + q1 * q2)
        val cosyCosp = 1.0 - 2.0 * (q2 * q2 + q3 * q3)
        val yaw = Math.toDegrees(atan2(sinyCosp, cosyCosp)).toFloat()

        return Triple(roll, pitch, yaw)
    }
}

class PhotoDownloadSession(
    val fileId: Int,
    val totalSize: Int
) {
    private val buffer = ByteArray(totalSize.coerceAtLeast(0))
    private val receivedFragments = HashSet<Int>()
    private val chunkMasks = HashMap<Long, Int>()
    var bytesReceived: Int = 0
        private set

    fun isDone(): Boolean = totalSize > 0 && bytesReceived >= totalSize

    fun data(): ByteArray = buffer

    /**
     * Registra um fragmento (`0x0063`). Retorna `true` se o chunk de 8 fragmentos acabou de completar.
     */
    fun onFragment(chunk: Long, fragment: Int, size: Int, payload: ByteArray, payloadOffset: Int): Boolean {
        if (size <= 0 || payloadOffset + size > payload.size) return false
        if (!receivedFragments.add(fragment)) return false

        val destOffset = fragment * 1024
        if (destOffset < buffer.size) {
            val copyLen = minOf(size, buffer.size - destOffset)
            System.arraycopy(payload, payloadOffset, buffer, destOffset, copyLen)
        }
        bytesReceived += size

        val oldMask = chunkMasks[chunk] ?: 0
        val newMask = oldMask or (1 shl (fragment % 8))
        chunkMasks[chunk] = newMask
        return newMask == 0xFF && oldMask != 0xFF
    }
}
