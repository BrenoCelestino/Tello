package com.tellomodern.controller.protocol

import java.util.Calendar

/**
 * Tabela de Command IDs, PacTypes e construtores de comandos do protocolo binário e SDK do Ryze/DJI Tello.
 */
object TelloCommands {

    const val DRONE_DEFAULT_IP = "192.168.10.1"
    const val DRONE_COMMAND_PORT = 8889
    const val DEFAULT_VIDEO_PORT = 6038

    // Packet types (byte [4])
    const val PT_REQ_48 = 0x48
    const val PT_ACK_50 = 0x50
    const val PT_STREAM_60 = 0x60
    const val PT_SET_68 = 0x68
    const val PT_ACTION_70 = 0x70

    // Command IDs (bytes [5..6] little-endian)
    const val CMD_SSID_MSG = 0x0011
    const val CMD_SSID_SET = 0x0012
    const val CMD_SSID_PASS_MSG = 0x0013
    const val CMD_SSID_PASS_SET = 0x0014
    const val CMD_WIFI_REGION_MSG = 0x0015
    const val CMD_WIFI_REGION_SET = 0x0016
    const val CMD_WIFI_MSG = 0x001A

    const val CMD_VIDEO_ENCODER_RATE = 0x0020
    const val CMD_VIDEO_DYN_ADJ_RATE = 0x0021
    const val CMD_EIS = 0x0024
    const val CMD_VIDEO_START = 0x0025
    const val CMD_VIDEO_RATE_QUERY = 0x0028

    const val CMD_TAKE_PICTURE = 0x0030
    const val CMD_VIDEO_MODE = 0x0031
    const val CMD_VIDEO_RECORD = 0x0032
    const val CMD_EXPOSURE = 0x0034
    const val CMD_LIGHT_MSG = 0x0035
    const val CMD_JPEG_QUALITY = 0x0037

    const val CMD_ERROR_1 = 0x0043
    const val CMD_ERROR_2 = 0x0044
    const val CMD_VERSION = 0x0045
    const val CMD_TIME = 0x0046
    const val CMD_ACTIVATION_TIME = 0x0047
    const val CMD_LOADER_VERSION = 0x0049

    const val CMD_STICK = 0x0050
    const val CMD_TAKEOFF = 0x0054
    const val CMD_LAND = 0x0055
    const val CMD_FLIGHT_DATA = 0x0056
    const val CMD_ALT_LIMIT_SET = 0x0058
    const val CMD_CALIBRATION_START = 0x005A
    const val CMD_CALIBRATION_STATUS = 0x005B
    const val CMD_FLIP = 0x005C
    const val CMD_THROW_AND_GO = 0x005D
    const val CMD_PALM_LAND = 0x005E

    const val CMD_FILE_SIZE = 0x0062
    const val CMD_FILE_DATA = 0x0063
    const val CMD_FILE_COMPLETE = 0x0064

    const val CMD_SMART_VIDEO = 0x0080
    const val CMD_SMART_VIDEO_STATUS = 0x0081

    const val CMD_LOG_HEADER = 0x1050
    const val CMD_LOG_DATA = 0x1051
    const val CMD_LOG_CONFIG = 0x1052
    const val CMD_BOUNCE = 0x1053
    const val CMD_CALIBRATE = 0x1054 // payload 0x00 = IMU, 0x01 = Centro de Gravidade (CoG)
    const val CMD_LOW_BAT_SET = 0x1055
    const val CMD_ALT_LIMIT_QUERY = 0x1056
    const val CMD_LOW_BAT_QUERY = 0x1057
    const val CMD_ATT_LIMIT_SET = 0x1058
    const val CMD_ATT_LIMIT_QUERY = 0x1059

    enum class FlipDirection(val code: Int, val label: String) {
        FRONT(0, "Frente"),
        LEFT(1, "Esquerda"),
        BACK(2, "Trás"),
        RIGHT(3, "Direita"),
        FRONT_LEFT(4, "Diagonal F-E"),
        BACK_LEFT(5, "Diagonal T-E"),
        BACK_RIGHT(6, "Diagonal T-D"),
        FRONT_RIGHT(7, "Diagonal F-D")
    }

    enum class VideoBitrate(val code: Int, val label: String) {
        AUTO(0, "Auto"),
        RATE_1M(1, "1 Mbps"),
        RATE_1_5M(2, "1.5 Mbps"),
        RATE_2M(3, "2 Mbps"),
        RATE_3M(4, "3 Mbps"),
        RATE_4M(5, "4 Mbps")
    }

    fun cmdName(cmdId: Int): String = when (cmdId) {
        CMD_SSID_MSG -> "SSID_MSG"
        CMD_SSID_SET -> "SSID_SET"
        CMD_SSID_PASS_MSG -> "SSID_PASS_MSG"
        CMD_SSID_PASS_SET -> "SSID_PASS_SET"
        CMD_WIFI_REGION_MSG -> "WIFI_REGION_MSG"
        CMD_WIFI_REGION_SET -> "WIFI_REGION_SET"
        CMD_WIFI_MSG -> "WIFI_MSG"
        CMD_VIDEO_ENCODER_RATE -> "VIDEO_BITRATE"
        CMD_VIDEO_DYN_ADJ_RATE -> "VIDEO_DYN_RATE"
        CMD_EIS -> "EIS"
        CMD_VIDEO_START -> "VIDEO_START"
        CMD_VIDEO_RATE_QUERY -> "VIDEO_RATE_QUERY"
        CMD_TAKE_PICTURE -> "TAKE_PICTURE"
        CMD_VIDEO_MODE -> "VIDEO_MODE"
        CMD_VIDEO_RECORD -> "VIDEO_RECORD"
        CMD_EXPOSURE -> "EXPOSURE"
        CMD_LIGHT_MSG -> "LIGHT_MSG"
        CMD_JPEG_QUALITY -> "JPEG_QUALITY"
        CMD_ERROR_1 -> "ERROR_1"
        CMD_ERROR_2 -> "ERROR_2"
        CMD_VERSION -> "VERSION"
        CMD_TIME -> "TIME_SYNC"
        CMD_ACTIVATION_TIME -> "ACTIVATION_TIME"
        CMD_LOADER_VERSION -> "LOADER_VERSION"
        CMD_STICK -> "STICK_CMD"
        CMD_TAKEOFF -> "TAKEOFF"
        CMD_LAND -> "LAND"
        CMD_FLIGHT_DATA -> "FLIGHT_DATA"
        CMD_ALT_LIMIT_SET -> "ALT_LIMIT_SET"
        CMD_CALIBRATION_START -> "CALIBRATION_START"
        CMD_CALIBRATION_STATUS -> "CALIBRATION_STATUS"
        CMD_FLIP -> "FLIP"
        CMD_THROW_AND_GO -> "THROW_AND_GO"
        CMD_PALM_LAND -> "PALM_LAND"
        CMD_FILE_SIZE -> "FILE_SIZE"
        CMD_FILE_DATA -> "FILE_DATA"
        CMD_FILE_COMPLETE -> "FILE_COMPLETE"
        CMD_SMART_VIDEO -> "SMART_VIDEO"
        CMD_SMART_VIDEO_STATUS -> "SMART_VIDEO_STATUS"
        CMD_LOG_HEADER -> "LOG_HEADER"
        CMD_LOG_DATA -> "LOG_DATA"
        CMD_LOG_CONFIG -> "LOG_CONFIG"
        CMD_BOUNCE -> "BOUNCE"
        CMD_CALIBRATE -> "CALIBRATE_CMD"
        CMD_LOW_BAT_SET -> "LOW_BAT_SET"
        CMD_ALT_LIMIT_QUERY -> "ALT_LIMIT_QUERY"
        CMD_LOW_BAT_QUERY -> "LOW_BAT_QUERY"
        CMD_ATT_LIMIT_SET -> "ATT_LIMIT_SET"
        CMD_ATT_LIMIT_QUERY -> "ATT_LIMIT_QUERY"
        else -> "CMD_0x%04X".format(cmdId)
    }

    fun buildConnReq(videoPort: Int = DEFAULT_VIDEO_PORT): ByteArray {
        val prefix = "conn_req:".toByteArray(Charsets.US_ASCII)
        return prefix + byteArrayOf(
            (videoPort and 0xFF).toByte(),
            ((videoPort ushr 8) and 0xFF).toByte()
        )
    }

    /**
     * Empacotamento bit-a-bit do comando `0x0050` (STICK_CMD / Heartbeat).
     *
     * Eixos normalizados em [-1.0f, +1.0f]:
     * - roll (Right X): -1 esquerda, +1 direita -> axis1 [bits 0..10]
     * - pitch (Right Y): -1 trás, +1 frente -> axis2 [bits 11..21]
     * - throttle (Left Y): -1 descer, +1 subir -> axis3 [bits 22..32]
     * - yaw (Left X): -1 girar anti-horário, +1 horário -> axis4 [bits 33..43]
     * - fastMode: false=0 (normal), true=1 (sport/fast) -> axis5 [bit 44]
     */
    fun buildStickPacket(
        roll: Float,
        pitch: Float,
        throttle: Float,
        yaw: Float,
        fastMode: Boolean,
        calendar: Calendar = Calendar.getInstance()
    ): ByteArray {
        val r = roll.coerceIn(-1f, 1f)
        val p = pitch.coerceIn(-1f, 1f)
        val t = throttle.coerceIn(-1f, 1f)
        val y = yaw.coerceIn(-1f, 1f)

        val axis1 = (1024 + Math.round(660f * r)).coerceIn(364, 1684).toLong() and 0x7FFL
        val axis2 = (1024 + Math.round(660f * p)).coerceIn(364, 1684).toLong() and 0x7FFL
        val axis3 = (1024 + Math.round(660f * t)).coerceIn(364, 1684).toLong() and 0x7FFL
        val axis4 = (1024 + Math.round(660f * y)).coerceIn(364, 1684).toLong() and 0x7FFL
        val axis5 = if (fastMode) 1L else 0L

        val packed = axis1 or
            (axis2 shl 11) or
            (axis3 shl 22) or
            (axis4 shl 33) or
            (axis5 shl 44)

        val hour = calendar.get(Calendar.HOUR_OF_DAY) and 0xFF
        val minute = calendar.get(Calendar.MINUTE) and 0xFF
        val second = calendar.get(Calendar.SECOND) and 0xFF
        val ms = calendar.get(Calendar.MILLISECOND) and 0xFFFF

        val payload = byteArrayOf(
            (packed and 0xFFL).toByte(),
            ((packed ushr 8) and 0xFFL).toByte(),
            ((packed ushr 16) and 0xFFL).toByte(),
            ((packed ushr 24) and 0xFFL).toByte(),
            ((packed ushr 32) and 0xFFL).toByte(),
            ((packed ushr 40) and 0xFFL).toByte(),
            hour.toByte(),
            minute.toByte(),
            second.toByte(),
            (ms and 0xFF).toByte(),
            ((ms ushr 8) and 0xFF).toByte()
        )
        return TelloPacket.buildPacket(CMD_STICK, PT_STREAM_60, 0, payload)
    }

    fun buildDateTimePacket(seqNum: Int, calendar: Calendar = Calendar.getInstance()): ByteArray {
        val hour = calendar.get(Calendar.HOUR_OF_DAY)
        val minute = calendar.get(Calendar.MINUTE)
        val second = calendar.get(Calendar.SECOND)
        val ms = calendar.get(Calendar.MILLISECOND)
        val msLo = ms and 0xFF
        val msHi = (ms ushr 8) and 0xFF
        val payload = byteArrayOf(
            0x00,
            (hour and 0xFF).toByte(), ((hour ushr 8) and 0xFF).toByte(),
            (minute and 0xFF).toByte(), ((minute ushr 8) and 0xFF).toByte(),
            (second and 0xFF).toByte(), ((second ushr 8) and 0xFF).toByte(),
            (msLo and 0xFF).toByte(), ((msLo ushr 8) and 0xFF).toByte(),
            (msHi and 0xFF).toByte(), ((msHi ushr 8) and 0xFF).toByte()
        )
        return TelloPacket.buildPacket(CMD_TIME, PT_ACK_50, seqNum, payload)
    }

    fun buildTakeoff(seqNum: Int): ByteArray =
        TelloPacket.buildPacket(CMD_TAKEOFF, PT_SET_68, seqNum)

    fun buildLand(seqNum: Int, cancel: Boolean = false): ByteArray =
        TelloPacket.buildPacket(CMD_LAND, PT_SET_68, seqNum, byteArrayOf(if (cancel) 0x01 else 0x00))

    fun buildThrowAndGo(seqNum: Int): ByteArray =
        TelloPacket.buildPacket(CMD_THROW_AND_GO, PT_REQ_48, seqNum, byteArrayOf(0x00))

    fun buildPalmLand(seqNum: Int): ByteArray =
        TelloPacket.buildPacket(CMD_PALM_LAND, PT_SET_68, seqNum, byteArrayOf(0x00))

    fun buildBounce(seqNum: Int, active: Boolean): ByteArray =
        TelloPacket.buildPacket(CMD_BOUNCE, PT_SET_68, seqNum, byteArrayOf(if (active) 0x30 else 0x31))

    fun buildFlip(seqNum: Int, direction: FlipDirection): ByteArray =
        TelloPacket.buildPacket(CMD_FLIP, PT_ACTION_70, seqNum, byteArrayOf(direction.code.toByte()))

    /** Pacote 0x0025 (pacType=0x60, seqNum=0 por padrão: cc 58 00 7c 60 25 00 00 00 6c 95). */
    fun buildStartVideo(seqNum: Int = 0): ByteArray =
        TelloPacket.buildPacket(CMD_VIDEO_START, PT_STREAM_60, seqNum)

    fun buildSetVideoBitrate(seqNum: Int, bitrate: VideoBitrate): ByteArray =
        TelloPacket.buildPacket(CMD_VIDEO_ENCODER_RATE, PT_SET_68, seqNum, byteArrayOf(bitrate.code.toByte()))

    fun buildSetVideoMode(seqNum: Int, zoom169: Boolean): ByteArray =
        TelloPacket.buildPacket(CMD_VIDEO_MODE, PT_SET_68, seqNum, byteArrayOf(if (zoom169) 0x01 else 0x00))

    fun buildSetExposure(seqNum: Int, level: Int): ByteArray =
        TelloPacket.buildPacket(CMD_EXPOSURE, PT_REQ_48, seqNum, byteArrayOf(level.coerceIn(0, 2).toByte()))

    fun buildTakePicture(seqNum: Int): ByteArray =
        TelloPacket.buildPacket(CMD_TAKE_PICTURE, PT_SET_68, seqNum)

    fun buildAckLogHeader(seqNum: Int, logId: Int): ByteArray =
        TelloPacket.buildPacket(
            CMD_LOG_HEADER,
            PT_ACK_50,
            seqNum,
            byteArrayOf(0x00, (logId and 0xFF).toByte(), ((logId ushr 8) and 0xFF).toByte())
        )

    fun buildSetAltLimit(seqNum: Int, meters: Int): ByteArray {
        val clamped = meters.coerceIn(2, 30)
        return TelloPacket.buildPacket(CMD_ALT_LIMIT_SET, PT_SET_68, seqNum, byteArrayOf(clamped.toByte(), 0x00))
    }

    fun buildQueryAltLimit(seqNum: Int): ByteArray =
        TelloPacket.buildPacket(CMD_ALT_LIMIT_QUERY, PT_SET_68, seqNum)

    fun buildSetLowBatThreshold(seqNum: Int, percent: Int): ByteArray =
        TelloPacket.buildPacket(
            CMD_LOW_BAT_SET,
            PT_SET_68,
            seqNum,
            byteArrayOf(percent.coerceIn(10, 50).toByte())
        )

    fun buildQueryLowBatThreshold(seqNum: Int): ByteArray =
        TelloPacket.buildPacket(CMD_LOW_BAT_QUERY, PT_SET_68, seqNum)

    fun buildQueryVersion(seqNum: Int): ByteArray =
        TelloPacket.buildPacket(CMD_VERSION, PT_REQ_48, seqNum)

    /** Comando `0x1054` payload `0x00`: inicia calibração da IMU de 6 eixos. */
    fun buildCalibrateImu(seqNum: Int): ByteArray =
        TelloPacket.buildPacket(CMD_CALIBRATE, PT_SET_68, seqNum, byteArrayOf(0x00))

    /** Comando `0x1054` payload `0x01`: inicia calibração do Centro de Gravidade (CoG) em pairado. */
    fun buildCalibrateGravity(seqNum: Int): ByteArray =
        TelloPacket.buildPacket(CMD_CALIBRATE, PT_SET_68, seqNum, byteArrayOf(0x01))

    fun buildStartCalibration(seqNum: Int): ByteArray =
        TelloPacket.buildPacket(CMD_CALIBRATION_START, PT_REQ_48, seqNum)

    fun buildQueryCalibrationStatus(seqNum: Int): ByteArray =
        TelloPacket.buildPacket(CMD_CALIBRATION_STATUS, PT_REQ_48, seqNum)

    fun buildFileDataAck(seqNum: Int, complete: Boolean, fileId: Int, chunk: Long): ByteArray {
        val payload = byteArrayOf(
            if (complete) 0x01 else 0x00,
            (fileId and 0xFF).toByte(),
            ((fileId ushr 8) and 0xFF).toByte(),
            (chunk and 0xFFL).toByte(),
            ((chunk ushr 8) and 0xFFL).toByte(),
            ((chunk ushr 16) and 0xFFL).toByte(),
            ((chunk ushr 24) and 0xFFL).toByte()
        )
        return TelloPacket.buildPacket(CMD_FILE_DATA, PT_ACK_50, seqNum, payload)
    }

    fun buildFileCompleteAck(seqNum: Int, fileId: Int, totalSize: Int): ByteArray {
        val payload = byteArrayOf(
            (fileId and 0xFF).toByte(),
            ((fileId ushr 8) and 0xFF).toByte(),
            (totalSize and 0xFF).toByte(),
            ((totalSize ushr 8) and 0xFF).toByte(),
            ((totalSize ushr 16) and 0xFF).toByte(),
            ((totalSize ushr 24) and 0xFF).toByte()
        )
        return TelloPacket.buildPacket(CMD_FILE_COMPLETE, PT_REQ_48, seqNum, payload)
    }

    /** Corte imediato dos motores enviado em texto ASCII puro conforme o protocolo oficial. */
    fun buildEmergency(): ByteArray = "emergency".toByteArray(Charsets.US_ASCII)

    fun buildTextCommand(command: String): ByteArray = command.toByteArray(Charsets.US_ASCII)
}
