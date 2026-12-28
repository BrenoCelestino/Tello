package com.tellomodern.controller.logging

import com.tellomodern.controller.protocol.TelloPacket
import java.io.BufferedOutputStream
import java.io.BufferedWriter
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.OutputStreamWriter
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.math.abs

/**
 * Escritor binário PCAP compatível com Wireshark (`LINKTYPE_RAW = 101`, IPv4 + UDP) em Kotlin puro.
 */
class PcapWriter(file: File) {
    private val out = BufferedOutputStream(FileOutputStream(file), 32 * 1024)
    private var ipId = 1
    private var closed = false

    init {
        val hdr = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(0xA1B2C3D4.toInt())
            putShort(2) // version major
            putShort(4) // version minor
            putInt(0)   // timezone
            putInt(0)   // sigfigs
            putInt(65535) // snaplen
            putInt(LINKTYPE_RAW)
        }
        out.write(hdr.array())
    }

    fun writeUdpPacket(
        tsMs: Long,
        srcIp: String,
        srcPort: Int,
        dstIp: String,
        dstPort: Int,
        payload: ByteArray
    ) {
        if (closed) return
        val maxPayload = 65535 - 28
        val dataLen = minOf(payload.size, maxPayload)
        val udpLen = 8 + dataLen
        val ipTotalLen = 20 + udpLen
        ipId = (ipId + 1) and 0xFFFF

        val srcAddr = parseIpv4Bytes(srcIp, byteArrayOf(127, 0, 0, 1))
        val dstAddr = parseIpv4Bytes(dstIp, byteArrayOf(192.toByte(), 168.toByte(), 10, 1))

        val ipHdr = ByteArray(20)
        ipHdr[0] = 0x45
        ipHdr[1] = 0x00
        ipHdr[2] = ((ipTotalLen ushr 8) and 0xFF).toByte()
        ipHdr[3] = (ipTotalLen and 0xFF).toByte()
        ipHdr[4] = ((ipId ushr 8) and 0xFF).toByte()
        ipHdr[5] = (ipId and 0xFF).toByte()
        ipHdr[6] = 0x40
        ipHdr[7] = 0x00
        ipHdr[8] = 64 // TTL
        ipHdr[9] = 17 // UDP
        System.arraycopy(srcAddr, 0, ipHdr, 12, 4)
        System.arraycopy(dstAddr, 0, ipHdr, 16, 4)
        val csum = ipv4Checksum(ipHdr)
        ipHdr[10] = ((csum ushr 8) and 0xFF).toByte()
        ipHdr[11] = (csum and 0xFF).toByte()

        val udpHdr = byteArrayOf(
            ((srcPort ushr 8) and 0xFF).toByte(),
            (srcPort and 0xFF).toByte(),
            ((dstPort ushr 8) and 0xFF).toByte(),
            (dstPort and 0xFF).toByte(),
            ((udpLen ushr 8) and 0xFF).toByte(),
            (udpLen and 0xFF).toByte(),
            0,
            0
        )

        val frameLen = 28 + dataLen
        val sec = (tsMs / 1000L).toInt()
        val usec = ((tsMs % 1000L) * 1000L).toInt().coerceIn(0, 999999)
        val recHdr = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(sec)
            putInt(usec)
            putInt(frameLen)
            putInt(frameLen)
        }
        out.write(recHdr.array())
        out.write(ipHdr)
        out.write(udpHdr)
        out.write(payload, 0, dataLen)
    }

    fun flush() {
        if (!closed) out.flush()
    }

    fun close() {
        if (!closed) {
            closed = true
            try {
                out.flush()
            } finally {
                out.close()
            }
        }
    }

    companion object {
        const val LINKTYPE_RAW = 101

        private fun ipv4Checksum(hdr: ByteArray): Int {
            var sum = 0
            var i = 0
            while (i < hdr.size) {
                sum += ((hdr[i].toInt() and 0xFF) shl 8) or (hdr[i + 1].toInt() and 0xFF)
                i += 2
            }
            while (sum ushr 16 != 0) {
                sum = (sum and 0xFFFF) + (sum ushr 16)
            }
            return sum.inv() and 0xFFFF
        }

        private fun parseIpv4Bytes(ip: String, fallback: ByteArray): ByteArray {
            val clean = ip.trim().substringBefore(' ')
            if (clean.isEmpty() || clean == "0.0.0.0") return fallback
            val parts = clean.split('.')
            if (parts.size != 4) return fallback
            val out = ByteArray(4)
            for (i in 0 until 4) {
                val n = parts[i].toIntOrNull() ?: return fallback
                if (n !in 0..255) return fallback
                out[i] = n.toByte()
            }
            if (out.all { it == 0.toByte() }) return fallback
            return out
        }
    }
}

/**
 * Serializer e parser JSON em Kotlin puro (independe de `org.json` em testes unitários JVM).
 */
internal object PureJson {
    fun escape(s: String): String {
        val sb = StringBuilder(s.length + 8)
        for (ch in s) {
            when (ch) {
                '\\' -> sb.append("\\\\")
                '"' -> sb.append("\\\"")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                else -> if (ch.code < 0x20) {
                    sb.append("\\u%04x".format(ch.code))
                } else {
                    sb.append(ch)
                }
            }
        }
        return sb.toString()
    }

    fun stringify(value: Any?): String = when (value) {
        null -> "null"
        is Boolean -> value.toString()
        is Int, is Long, is Short, is Byte -> value.toString()
        is Float, is Double -> {
            val d = (value as Number).toDouble()
            if (d.isFinite()) value.toString() else "0"
        }
        is Map<*, *> -> value.entries.joinToString(",", "{", "}") { (k, v) ->
            "\"${escape(k.toString())}\":${stringify(v)}"
        }
        is Iterable<*> -> value.joinToString(",", "[", "]") { stringify(it) }
        else -> "\"${escape(value.toString())}\""
    }

    @Suppress("UNCHECKED_CAST")
    fun parseObject(text: String): Map<String, Any?> {
        val res = Parser(text).parseValue()
        return (res as? Map<String, Any?>) ?: emptyMap()
    }

    private class Parser(private val s: String) {
        private var pos = 0

        private fun skipWs() {
            while (pos < s.length && s[pos].isWhitespace()) pos++
        }

        fun parseValue(): Any? {
            skipWs()
            if (pos >= s.length) return null
            return when (val ch = s[pos]) {
                '{' -> parseObj()
                '[' -> parseArr()
                '"' -> parseStr()
                't' -> { pos += 4; true }
                'f' -> { pos += 5; false }
                'n' -> { pos += 4; null }
                else -> if (ch == '-' || ch.isDigit()) parseNum() else null
            }
        }

        private fun parseObj(): Map<String, Any?> {
            val map = LinkedHashMap<String, Any?>()
            pos++ // {
            skipWs()
            if (pos < s.length && s[pos] == '}') { pos++; return map }
            while (pos < s.length) {
                skipWs()
                val key = parseStr()
                skipWs()
                if (pos < s.length && s[pos] == ':') pos++
                map[key] = parseValue()
                skipWs()
                if (pos < s.length && s[pos] == ',') {
                    pos++
                    continue
                }
                if (pos < s.length && s[pos] == '}') pos++
                break
            }
            return map
        }

        private fun parseArr(): List<Any?> {
            val list = ArrayList<Any?>()
            pos++ // [
            skipWs()
            if (pos < s.length && s[pos] == ']') { pos++; return list }
            while (pos < s.length) {
                list.add(parseValue())
                skipWs()
                if (pos < s.length && s[pos] == ',') {
                    pos++
                    continue
                }
                if (pos < s.length && s[pos] == ']') pos++
                break
            }
            return list
        }

        private fun parseStr(): String {
            pos++ // "
            val sb = StringBuilder()
            while (pos < s.length) {
                val ch = s[pos++]
                if (ch == '"') break
                if (ch == '\\' && pos < s.length) {
                    when (val esc = s[pos++]) {
                        '"', '\\', '/' -> sb.append(esc)
                        'n' -> sb.append('\n')
                        'r' -> sb.append('\r')
                        't' -> sb.append('\t')
                        'b' -> sb.append('\b')
                        'f' -> sb.append('\u000C')
                        'u' -> if (pos + 4 <= s.length) {
                            sb.append(s.substring(pos, pos + 4).toInt(16).toChar())
                            pos += 4
                        }
                        else -> sb.append(esc)
                    }
                } else {
                    sb.append(ch)
                }
            }
            return sb.toString()
        }

        private fun parseNum(): Number {
            val start = pos
            while (pos < s.length) {
                val c = s[pos]
                if (c.isDigit() || c == '-' || c == '+' || c == '.' || c == 'e' || c == 'E') pos++ else break
            }
            val raw = s.substring(start, pos)
            return if (raw.contains('.') || raw.contains('e') || raw.contains('E')) {
                raw.toDoubleOrNull() ?: 0.0
            } else {
                raw.toLongOrNull() ?: 0L
            }
        }
    }
}

/**
 * Coletor persistente por sessão de comunicação (UDP/PCAP/BLE/Vídeo) e funcionamento do app Android.
 */
class TelloLogCollector(
    val logsDir: File,
    autoStart: Boolean = false
) {
    data class CollectorConfig(
        val enabled: Boolean = true,
        val capturePackets: Boolean = true,
        val captureRawSticks50Hz: Boolean = false,
        val captureRawVideoDatagrams: Boolean = false
    )

    data class CollectorStatus(
        val enabled: Boolean,
        val active: Boolean,
        val sessionId: String?,
        val label: String?,
        val durationSec: Double,
        val config: CollectorConfig,
        val appEvents: Int,
        val warnings: Int,
        val errors: Int,
        val txPackets: Int,
        val rxPackets: Int,
        val videoDatagramsRx: Int,
        val videoFramesDecoded: Int,
        val blePackets: Int,
        val userNotes: Int
    )

    data class SessionSummary(
        val sessionId: String,
        val label: String,
        val startedAtMs: Long,
        val startedAtIso: String,
        val endedAtMs: Long?,
        val endedAtIso: String?,
        val durationSec: Double,
        val active: Boolean,
        val sizeBytes: Long,
        val lastMode: String,
        val lastHost: String,
        val firmwareVersion: String,
        val appEvents: Int,
        val warnings: Int,
        val errors: Int,
        val txPackets: Int,
        val rxPackets: Int,
        val videoDatagramsRx: Int,
        val videoFramesDecoded: Int,
        val blePackets: Int,
        val files: List<String>
    )

    data class DiagnosticItem(
        val severity: String,
        val code: String,
        val title: String,
        val detail: String
    )

    data class CommandStatRow(
        val cmdId: String,
        val cmdName: String,
        val tx: Int,
        val rx: Int,
        val ack: Int,
        val rttAvgMs: Double,
        val rttMaxMs: Long
    )

    data class VideoFunnel(
        val datagramsRx: Int,
        val bytesRx: Long,
        val spsCount: Int,
        val ppsCount: Int,
        val idrCount: Int,
        val framesDecoded: Int,
        val decodeErrors: Int,
        val packetLoss: Int
    )

    data class SessionAnalysis(
        val session: SessionSummary,
        val diagnostics: List<DiagnosticItem>,
        val commandStats: List<CommandStatRow>,
        val videoFunnel: VideoFunnel,
        val recentErrors: List<Map<String, Any?>>,
        val timelineHighlights: List<Map<String, Any?>>,
        val reportMarkdown: String,
        val files: List<String>
    )

    private class CmdAcc(val cmdId: String, var cmdName: String) {
        var tx = 0
        var rx = 0
        var ack = 0
        var rttSumMs = 0L
        var rttCount = 0
        var rttMaxMs = 0L
    }

    private class SessionHandle(
        val sessionId: String,
        val dir: File,
        val label: String,
        val startedAtMs: Long,
        val startedAtIso: String,
        val env: MutableMap<String, Any?>
    ) {
        val appLog = BufferedWriter(OutputStreamWriter(FileOutputStream(File(dir, "app_events.log"), true), Charsets.UTF_8))
        val appJsonl = BufferedWriter(OutputStreamWriter(FileOutputStream(File(dir, "app_events.jsonl"), true), Charsets.UTF_8))
        val commJsonl = BufferedWriter(OutputStreamWriter(FileOutputStream(File(dir, "comm_packets.jsonl"), true), Charsets.UTF_8))
        val csvFp: BufferedWriter
        val pcap = PcapWriter(File(dir, "comm_capture.pcap"))

        var active = true
        var endedAtMs: Long? = null
        var endedAtIso: String? = null

        var appEvents = 0
        var warnings = 0
        var errors = 0
        var txPackets = 0
        var rxPackets = 0
        var txBytes = 0L
        var rxBytes = 0L
        var stick50HzTotal = 0
        var videoDatagramsRx = 0
        var videoBytesRx = 0L
        var videoSps = 0
        var videoPps = 0
        var videoIdr = 0
        var videoFramesDecoded = 0
        var videoDecodeErrors = 0
        var videoPacketLoss = 0
        var blePackets = 0
        var telemetryRows = 0
        var userNotes = 0
        val cmdMap = LinkedHashMap<String, CmdAcc>()

        init {
            val csvFile = File(dir, "telemetry.csv")
            val isNew = !csvFile.exists() || csvFile.length() == 0L
            csvFp = BufferedWriter(OutputStreamWriter(FileOutputStream(csvFile, true), Charsets.UTF_8))
            if (isNew) {
                csvFp.write(
                    "timestamp_ms,iso_time,conn_state,mode,battery_pct,wifi_pct,rtt_ms,height_m," +
                        "speed_ms,fly_mode,roll_deg,pitch_deg,yaw_deg,acc_x,acc_y,acc_z,tof_mm," +
                        "stick_r,stick_p,stick_t,stick_y,video_fps,video_kbps,video_loss," +
                        "frames_decoded,decode_errors,ble_connected\n"
                )
            }
            appLog.write("# Tello Modern Android Session $sessionId ($startedAtIso)\n")
            writeManifest()
        }

        fun writeManifest() {
            val nowMs = System.currentTimeMillis()
            val endRef = endedAtMs ?: nowMs
            val dur = ((endRef - startedAtMs).coerceAtLeast(0L) / 1000.0)
            val countsMap = linkedMapOf<String, Any?>(
                "appEvents" to appEvents,
                "warnings" to warnings,
                "errors" to errors,
                "txPackets" to txPackets,
                "rxPackets" to rxPackets,
                "txBytes" to txBytes,
                "rxBytes" to rxBytes,
                "stick50HzTotal" to stick50HzTotal,
                "videoDatagramsRx" to videoDatagramsRx,
                "videoBytesRx" to videoBytesRx,
                "videoSps" to videoSps,
                "videoPps" to videoPps,
                "videoIdr" to videoIdr,
                "videoFramesDecoded" to videoFramesDecoded,
                "videoDecodeErrors" to videoDecodeErrors,
                "videoPacketLoss" to videoPacketLoss,
                "blePackets" to blePackets,
                "telemetryRows" to telemetryRows,
                "userNotes" to userNotes
            )
            val cmdJsonMap = LinkedHashMap<String, Any?>()
            for ((k, v) in cmdMap) {
                cmdJsonMap[k] = linkedMapOf(
                    "cmdId" to v.cmdId,
                    "cmdName" to v.cmdName,
                    "tx" to v.tx,
                    "rx" to v.rx,
                    "ack" to v.ack,
                    "rttSumMs" to v.rttSumMs,
                    "rttCount" to v.rttCount,
                    "rttMaxMs" to v.rttMaxMs
                )
            }
            val manifest = linkedMapOf<String, Any?>(
                "sessionId" to sessionId,
                "label" to label,
                "startedAtMs" to startedAtMs,
                "startedAtIso" to startedAtIso,
                "endedAtMs" to endedAtMs,
                "endedAtIso" to endedAtIso,
                "durationSec" to Math.round(dur * 100.0) / 100.0,
                "active" to active,
                "environment" to env,
                "counts" to countsMap,
                "commandCounts" to cmdJsonMap
            )
            val tmp = File(dir, "manifest.json.tmp")
            tmp.writeText(PureJson.stringify(manifest), Charsets.UTF_8)
            val dest = File(dir, "manifest.json")
            if (dest.exists()) dest.delete()
            tmp.renameTo(dest)
        }

        fun flush() {
            appLog.flush()
            appJsonl.flush()
            commJsonl.flush()
            csvFp.flush()
            pcap.flush()
            writeManifest()
        }

        fun close() {
            active = false
            endedAtMs = System.currentTimeMillis()
            endedAtIso = isoFmt(endedAtMs!!)
            flush()
            appLog.close()
            appJsonl.close()
            commJsonl.close()
            csvFp.close()
            pcap.close()
        }
    }

    private sealed class Op {
        data class Start(val sid: String, val label: String, val env: MutableMap<String, Any?>, val latch: CountDownLatch) : Op()
        data class Stop(val latch: CountDownLatch) : Op()
        data class Flush(val latch: CountDownLatch) : Op()
        data class Shutdown(val latch: CountDownLatch) : Op()
        data class Meta(val patch: Map<String, Any?>) : Op()
        data class VidStats(
            val datagramsRx: Int,
            val bytesRx: Long,
            val sps: Int,
            val pps: Int,
            val idr: Int,
            val decoded: Int,
            val errors: Int,
            val loss: Int
        ) : Op()
        data class Event(val map: Map<String, Any?>) : Op()
        data class Packet(
            val channel: String,
            val direction: String,
            val rawLen: Int,
            val cmdHex: String?,
            val cmdLabel: String,
            val rttMs: Long?,
            val pktMap: Map<String, Any?>?,
            val pcapTsMs: Long,
            val pcapSrcIp: String,
            val pcapSrcPort: Int,
            val pcapDstIp: String,
            val pcapDstPort: Int,
            val pcapBytes: ByteArray?,
            val isStick50Hz: Boolean,
            val isBle: Boolean
        ) : Op()
        data class Csv(val row: TelloLogManager.TelemetryCsvRow) : Op()
    }

    private val stateLock = Any()
    private val queue = LinkedBlockingQueue<Op>(30000)
    @Volatile private var stopRequested = false
    private var writerThread: Thread? = null
    private var activeHandle: SessionHandle? = null

    @Volatile private var config = CollectorConfig()
    @Volatile private var activeSessionId: String? = null
    private var activeLabel: String = ""
    private var activeStartedMs: Long = 0L
    private var activeStartedNano: Long = System.nanoTime()

    private var liveAppEvents = 0
    private var liveWarnings = 0
    private var liveErrors = 0
    private var liveTxPackets = 0
    private var liveRxPackets = 0
    private var liveVidDatagrams = 0
    private var liveVidDecoded = 0
    private var liveBlePackets = 0
    private var liveUserNotes = 0

    private var lastStickSavedMs = 0L
    private var lastStickState: FloatArray? = null
    private var lastStickFast = false

    init {
        logsDir.mkdirs()
        if (autoStart) {
            startNewSession("Sessão Automática")
        }
    }

    fun getConfig(): CollectorConfig = config

    fun updateConfig(
        enabled: Boolean? = null,
        capturePackets: Boolean? = null,
        captureRawSticks50Hz: Boolean? = null,
        captureRawVideoDatagrams: Boolean? = null
    ): CollectorConfig {
        var needStart = false
        var needStop = false
        val newCfg: CollectorConfig
        synchronized(stateLock) {
            val cur = config
            val nxtEnabled = enabled ?: cur.enabled
            if (enabled != null) {
                if (cur.enabled && !nxtEnabled && activeSessionId != null) needStop = true
                if (!cur.enabled && nxtEnabled && activeSessionId == null) needStart = true
            }
            newCfg = cur.copy(
                enabled = nxtEnabled,
                capturePackets = capturePackets ?: cur.capturePackets,
                captureRawSticks50Hz = captureRawSticks50Hz ?: cur.captureRawSticks50Hz,
                captureRawVideoDatagrams = captureRawVideoDatagrams ?: cur.captureRawVideoDatagrams
            )
            config = newCfg
        }
        if (needStop) stopSession()
        else if (needStart) startNewSession("Sessão Retomada")
        return newCfg
    }

    private fun ensureWriter() {
        synchronized(stateLock) {
            if (writerThread == null || writerThread?.isAlive != true) {
                stopRequested = false
                writerThread = Thread(::writerLoop, "TelloAndroidLogWriter").apply {
                    isDaemon = true
                    start()
                }
            }
        }
    }

    fun startNewSession(label: String = "", envExtra: Map<String, Any?> = emptyMap()): CollectorStatus {
        logsDir.mkdirs()
        ensureWriter()
        val nowMs = System.currentTimeMillis()
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date(nowMs))
        var sid = "session_$stamp"
        var idx = 2
        while (File(logsDir, sid).exists()) {
            sid = "session_${stamp}_$idx"
            idx++
        }
        val cleanLabel = label.ifBlank { "Sessão ${SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(nowMs))}" }
        val env = linkedMapOf<String, Any?>(
            "lastMode" to "--",
            "lastHost" to "--",
            "commandPort" to 8889,
            "videoPort" to 6038,
            "firmwareVersion" to "--",
            "wifiBound" to false,
            "wifiStatus" to "--"
        ).apply { putAll(envExtra) }

        synchronized(stateLock) {
            config = config.copy(enabled = true)
            activeSessionId = sid
            activeLabel = cleanLabel
            activeStartedMs = nowMs
            activeStartedNano = System.nanoTime()
            liveAppEvents = 0
            liveWarnings = 0
            liveErrors = 0
            liveTxPackets = 0
            liveRxPackets = 0
            liveVidDatagrams = 0
            liveVidDecoded = 0
            liveBlePackets = 0
            liveUserNotes = 0
            lastStickSavedMs = 0L
            lastStickState = null
        }

        val latch = CountDownLatch(1)
        queue.offer(Op.Start(sid, cleanLabel, env, latch), 1, TimeUnit.SECONDS)
        latch.await(3, TimeUnit.SECONDS)
        return statusSummary()
    }

    fun stopSession(): CollectorStatus {
        val wt: Thread?
        synchronized(stateLock) {
            activeSessionId = null
            config = config.copy(enabled = false)
            wt = writerThread
        }
        if (wt != null && wt.isAlive) {
            val latch = CountDownLatch(1)
            if (queue.offer(Op.Stop(latch), 1, TimeUnit.SECONDS)) {
                latch.await(3, TimeUnit.SECONDS)
            }
        }
        return statusSummary()
    }

    fun updateConnectionMeta(
        mode: String? = null,
        host: String? = null,
        commandPort: Int? = null,
        videoPort: Int? = null,
        firmwareVersion: String? = null,
        wifiBound: Boolean? = null,
        wifiStatus: String? = null
    ) {
        if (activeSessionId == null) return
        val patch = LinkedHashMap<String, Any?>()
        if (mode != null) patch["lastMode"] = mode
        if (host != null) patch["lastHost"] = host
        if (commandPort != null) patch["commandPort"] = commandPort
        if (videoPort != null) patch["videoPort"] = videoPort
        if (firmwareVersion != null) patch["firmwareVersion"] = firmwareVersion
        if (wifiBound != null) patch["wifiBound"] = wifiBound
        if (wifiStatus != null) patch["wifiStatus"] = wifiStatus
        if (patch.isNotEmpty()) queue.offer(Op.Meta(patch))
    }

    fun updateVideoCounters(
        datagramsRx: Int,
        bytesRx: Long,
        sps: Int,
        pps: Int,
        idr: Int,
        decoded: Int,
        decodeErrors: Int,
        packetLoss: Int
    ) {
        if (!config.enabled || activeSessionId == null) return
        synchronized(stateLock) {
            liveVidDatagrams = maxOf(liveVidDatagrams, datagramsRx)
            liveVidDecoded = maxOf(liveVidDecoded, decoded)
        }
        queue.offer(Op.VidStats(datagramsRx, bytesRx, sps, pps, idr, decoded, decodeErrors, packetLoss))
    }

    fun recordAppEvent(entry: TelloLogManager.LogEntry) {
        if (!config.enabled || activeSessionId == null) return
        synchronized(stateLock) {
            liveAppEvents++
            when (entry.level) {
                TelloLogManager.Level.WARN -> liveWarnings++
                TelloLogManager.Level.ERROR -> liveErrors++
                else -> {}
            }
            if (entry.category == TelloLogManager.Category.NOTE) liveUserNotes++
        }
        val tRelMs = ((System.nanoTime() - activeStartedNano) / 1_000_000L).coerceAtLeast(0L)
        val map = linkedMapOf<String, Any?>(
            "id" to entry.id,
            "ts" to entry.timestampMs,
            "isoTime" to isoFmt(entry.timestampMs),
            "time" to timeFmt(entry.timestampMs),
            "tRelMs" to tRelMs,
            "level" to entry.level.name,
            "category" to entry.category.name,
            "cmdId" to entry.cmdIdHex,
            "title" to entry.title,
            "detail" to entry.detail,
            "hex" to (entry.hexPayload ?: "")
        )
        queue.offer(Op.Event(map))
    }

    fun recordCommPacket(
        direction: String,
        channel: String,
        data: ByteArray,
        srcIp: String,
        srcPort: Int,
        dstIp: String,
        dstPort: Int,
        kind: String = "",
        cmdId: Int? = null,
        cmdLabel: String = "",
        pacType: Int? = null,
        seqNum: Int? = null,
        rttMs: Long? = null,
        summary: String = "",
        isStick50Hz: Boolean = false,
        stickAxes: FloatArray? = null,
        stickFast: Boolean = false
    ) {
        val cfg = config
        if (!cfg.enabled || activeSessionId == null) return
        val nowMs = System.currentTimeMillis()
        var writePkt = cfg.capturePackets

        synchronized(stateLock) {
            if (direction == "TX") liveTxPackets++ else liveRxPackets++
            if (channel == "BLE_8651") liveBlePackets++

            if (writePkt && isStick50Hz && !cfg.captureRawSticks50Hz) {
                val changed = if (stickAxes == null) true else {
                    val prev = lastStickState
                    prev == null ||
                        stickFast != lastStickFast ||
                        (0 until 4).any { abs(stickAxes[it] - prev[it]) >= 0.01f }
                }
                if (stickAxes != null) {
                    lastStickState = stickAxes.copyOf()
                    lastStickFast = stickFast
                }
                if (!changed && (nowMs - lastStickSavedMs) < 500L) {
                    writePkt = false
                } else {
                    lastStickSavedMs = nowMs
                }
            }
        }

        val cmdHex = cmdId?.let { "0x%04X".format(it) }
        val pktMap: Map<String, Any?>? = if (writePkt) {
            linkedMapOf(
                "ts" to nowMs,
                "isoTime" to isoFmt(nowMs),
                "tRelMs" to ((System.nanoTime() - activeStartedNano) / 1_000_000L).coerceAtLeast(0L),
                "direction" to direction,
                "channel" to channel,
                "src" to "$srcIp:$srcPort",
                "dst" to "$dstIp:$dstPort",
                "length" to data.size,
                "kind" to kind.ifEmpty { "BIN" },
                "pacType" to pacType?.let { "0x%02X".format(it) },
                "cmdId" to cmdHex,
                "cmdName" to cmdLabel.ifEmpty { cmdHex },
                "seqNum" to seqNum?.let { "0x%04X".format(it) },
                "rttMs" to rttMs,
                "summary" to summary,
                "hex" to TelloPacket.toHex(data, 96)
            )
        } else null

        val copyForPcap = if (writePkt && channel != "BLE_8651") data.copyOf() else null
        queue.offer(
            Op.Packet(
                channel = channel,
                direction = direction,
                rawLen = data.size,
                cmdHex = cmdHex,
                cmdLabel = cmdLabel,
                rttMs = rttMs,
                pktMap = pktMap,
                pcapTsMs = nowMs,
                pcapSrcIp = srcIp,
                pcapSrcPort = srcPort,
                pcapDstIp = dstIp,
                pcapDstPort = dstPort,
                pcapBytes = copyForPcap,
                isStick50Hz = isStick50Hz,
                isBle = (channel == "BLE_8651")
            )
        )
    }

    fun recordVideoEvent(
        eventType: String,
        summary: String,
        data: ByteArray = ByteArray(0),
        srcIp: String = "192.168.10.1",
        srcPort: Int = 6038,
        localPort: Int = 6038,
        isRawDatagram: Boolean = false
    ) {
        val cfg = config
        if (!cfg.enabled || activeSessionId == null || !cfg.capturePackets) return
        if (isRawDatagram && !cfg.captureRawVideoDatagrams) return

        val nowMs = System.currentTimeMillis()
        val pktMap = linkedMapOf<String, Any?>(
            "ts" to nowMs,
            "isoTime" to isoFmt(nowMs),
            "tRelMs" to ((System.nanoTime() - activeStartedNano) / 1_000_000L).coerceAtLeast(0L),
            "direction" to "RX",
            "channel" to "VIDEO_6038",
            "src" to "$srcIp:$srcPort",
            "dst" to "127.0.0.1:$localPort",
            "length" to data.size,
            "kind" to eventType,
            "cmdId" to "VID_6038",
            "cmdName" to eventType,
            "summary" to summary,
            "hex" to if (data.isNotEmpty()) TelloPacket.toHex(data, 48) else ""
        )
        queue.offer(
            Op.Packet(
                channel = "VIDEO_6038",
                direction = "RX",
                rawLen = data.size,
                cmdHex = "VID_6038",
                cmdLabel = eventType,
                rttMs = null,
                pktMap = pktMap,
                pcapTsMs = nowMs,
                pcapSrcIp = srcIp.ifEmpty { "192.168.10.1" },
                pcapSrcPort = if (srcPort > 0) srcPort else 6038,
                pcapDstIp = "127.0.0.1",
                pcapDstPort = localPort,
                pcapBytes = if (data.isNotEmpty()) data.copyOf() else null,
                isStick50Hz = false,
                isBle = false
            )
        )
    }

    fun recordTelemetryRow(row: TelloLogManager.TelemetryCsvRow) {
        if (!config.enabled || activeSessionId == null) return
        queue.offer(Op.Csv(row))
    }

    fun addUserNote(note: String, contextSummary: String = ""): Boolean {
        val clean = note.trim()
        if (clean.isEmpty()) return false
        val nowMs = System.currentTimeMillis()
        val full = if (contextSummary.isNotBlank()) "$clean | $contextSummary" else clean
        recordAppEvent(
            TelloLogManager.LogEntry(
                id = 0L,
                timestampMs = nowMs,
                level = TelloLogManager.Level.INFO,
                category = TelloLogManager.Category.NOTE,
                cmdIdHex = null,
                title = "Anotação do Operador",
                detail = full
            )
        )
        return true
    }

    fun flush(timeoutMs: Long = 2500L) {
        val wt = writerThread ?: return
        if (!wt.isAlive || activeSessionId == null) return
        val latch = CountDownLatch(1)
        if (queue.offer(Op.Flush(latch), 500, TimeUnit.MILLISECONDS)) {
            latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        }
    }

    fun statusSummary(): CollectorStatus = synchronized(stateLock) {
        val sid = activeSessionId
        val dur = if (sid != null) ((System.nanoTime() - activeStartedNano).coerceAtLeast(0L) / 1_000_000_000.0) else 0.0
        CollectorStatus(
            enabled = config.enabled,
            active = sid != null,
            sessionId = sid,
            label = if (sid != null) activeLabel else null,
            durationSec = Math.round(dur * 10.0) / 10.0,
            config = config,
            appEvents = liveAppEvents,
            warnings = liveWarnings,
            errors = liveErrors,
            txPackets = liveTxPackets,
            rxPackets = liveRxPackets,
            videoDatagramsRx = liveVidDatagrams,
            videoFramesDecoded = liveVidDecoded,
            blePackets = liveBlePackets,
            userNotes = liveUserNotes
        )
    }

    fun listSessions(): List<SessionSummary> {
        if (activeSessionId != null) flush(1500L)
        val dirs = logsDir.listFiles { f -> f.isDirectory && f.name.startsWith("session_") } ?: return emptyList()
        val list = ArrayList<SessionSummary>(dirs.size)
        for (d in dirs) {
            val mFile = File(d, "manifest.json")
            if (!mFile.isFile) continue
            parseManifestSummary(d, mFile)?.let { list.add(it) }
        }
        list.sortByDescending { it.startedAtMs }
        return list
    }

    fun analyzeSession(sessionId: String): SessionAnalysis {
        val sDir = validateSessionDir(sessionId)
        if (sessionId == activeSessionId) flush(2000L)
        return buildAnalysis(sDir)
    }

    fun buildSessionZipFile(sessionId: String, outputDir: File): File {
        val sDir = validateSessionDir(sessionId)
        if (sessionId == activeSessionId) flush(2000L)
        buildAnalysis(sDir) // garante RELATORIO_SESSAO.md atualizado
        outputDir.mkdirs()
        val outZip = File(outputDir, "$sessionId.zip")
        val buf = ByteArray(16 * 1024)
        ZipOutputStream(BufferedOutputStream(FileOutputStream(outZip))).use { zos ->
            val files = sDir.listFiles { f -> f.isFile && !f.name.endsWith(".tmp") }?.sortedBy { it.name }.orEmpty()
            for (f in files) {
                zos.putNextEntry(ZipEntry("$sessionId/${f.name}"))
                FileInputStream(f).use { fis ->
                    while (true) {
                        val n = fis.read(buf)
                        if (n <= 0) break
                        zos.write(buf, 0, n)
                    }
                }
                zos.closeEntry()
            }
        }
        return outZip
    }

    fun deleteSession(sessionId: String): Boolean {
        val sDir = validateSessionDir(sessionId)
        if (sessionId == activeSessionId) {
            stopSession()
        }
        return sDir.deleteRecursively()
    }

    fun shutdown() {
        val wt: Thread?
        synchronized(stateLock) {
            activeSessionId = null
            wt = writerThread
        }
        if (wt == null || !wt.isAlive) return
        val latch = CountDownLatch(1)
        if (queue.offer(Op.Shutdown(latch), 1, TimeUnit.SECONDS)) {
            latch.await(2500, TimeUnit.MILLISECONDS)
        } else {
            stopRequested = true
        }
        wt.join(2000)
    }

    private fun validateSessionDir(sessionId: String): File {
        require(sessionId.isNotBlank() && VALID_ID_REGEX.matches(sessionId) && !sessionId.contains("..")) {
            "ID de sessão inválido"
        }
        val dir = File(logsDir, sessionId).canonicalFile
        require(dir.parentFile == logsDir.canonicalFile && dir.isDirectory) {
            "Sessão não encontrada: $sessionId"
        }
        return dir
    }

    private fun writerLoop() {
        var lastFlushMs = System.currentTimeMillis()
        while (true) {
            try {
                val op = queue.poll(350, TimeUnit.MILLISECONDS)
                if (op != null) processOp(op)
            } catch (_: InterruptedException) {
                break
            } catch (_: Exception) {
            }
            val nowMs = System.currentTimeMillis()
            val ah = activeHandle
            if (ah != null && nowMs - lastFlushMs >= 450L) {
                try { ah.flush() } catch (_: Exception) {}
                lastFlushMs = nowMs
            }
            if (stopRequested && queue.isEmpty()) break
        }
    }

    private fun processOp(op: Op) {
        when (op) {
            is Op.Start -> {
                activeHandle?.close()
                activeHandle = null
                val dir = File(logsDir, op.sid).apply { mkdirs() }
                val startedMs = System.currentTimeMillis()
                activeHandle = SessionHandle(op.sid, dir, op.label, startedMs, isoFmt(startedMs), op.env)
                op.latch.countDown()
            }
            is Op.Stop -> {
                activeHandle?.let { h ->
                    h.close()
                    activeHandle = null
                    buildAnalysis(h.dir)
                }
                op.latch.countDown()
            }
            is Op.Flush -> {
                activeHandle?.let { h ->
                    h.flush()
                    buildAnalysis(h.dir)
                }
                op.latch.countDown()
            }
            is Op.Shutdown -> {
                activeHandle?.let { h ->
                    h.close()
                    activeHandle = null
                    buildAnalysis(h.dir)
                }
                stopRequested = true
                op.latch.countDown()
            }
            is Op.Meta -> {
                val h = activeHandle ?: return
                for ((k, v) in op.patch) h.env[k] = v
                h.writeManifest()
            }
            is Op.VidStats -> {
                val h = activeHandle ?: return
                h.videoDatagramsRx = maxOf(h.videoDatagramsRx, op.datagramsRx)
                h.videoBytesRx = maxOf(h.videoBytesRx, op.bytesRx)
                h.videoSps = maxOf(h.videoSps, op.sps)
                h.videoPps = maxOf(h.videoPps, op.pps)
                h.videoIdr = maxOf(h.videoIdr, op.idr)
                h.videoFramesDecoded = maxOf(h.videoFramesDecoded, op.decoded)
                h.videoDecodeErrors = maxOf(h.videoDecodeErrors, op.errors)
                h.videoPacketLoss = maxOf(h.videoPacketLoss, op.loss)
            }
            is Op.Event -> {
                val h = activeHandle ?: return
                h.appEvents++
                when (op.map["level"]?.toString()) {
                    "WARN" -> h.warnings++
                    "ERROR" -> h.errors++
                }
                if (op.map["category"] == "NOTE") h.userNotes++
                val cmdTag = op.map["cmdId"]?.let { " [$it]" } ?: ""
                val det = op.map["detail"]?.toString()?.takeIf { it.isNotEmpty() }?.let { " — $it" } ?: ""
                val hx = op.map["hex"]?.toString()?.takeIf { it.isNotEmpty() }?.let { " | HEX: $it" } ?: ""
                h.appLog.write("${op.map["isoTime"]} [${op.map["level"]}/${op.map["category"]}]$cmdTag ${op.map["title"]}$det$hx\n")
                h.appJsonl.write(PureJson.stringify(op.map) + "\n")
            }
            is Op.Packet -> {
                val h = activeHandle ?: return
                if (op.rawLen > 0 && op.channel != "VIDEO_6038") {
                    if (op.direction == "TX") {
                        h.txPackets++
                        h.txBytes += op.rawLen
                    } else {
                        h.rxPackets++
                        h.rxBytes += op.rawLen
                    }
                }
                if (op.isStick50Hz) h.stick50HzTotal++
                if (op.isBle) h.blePackets++
                if (op.cmdHex != null) {
                    val acc = h.cmdMap.getOrPut(op.cmdHex) {
                        CmdAcc(op.cmdHex, op.cmdLabel.ifEmpty { op.cmdHex })
                    }
                    if (op.cmdLabel.isNotEmpty() && acc.cmdName == op.cmdHex) acc.cmdName = op.cmdLabel
                    if (op.direction == "TX") acc.tx++ else acc.rx++
                    if (op.rttMs != null) {
                        acc.ack++
                        acc.rttSumMs += op.rttMs
                        acc.rttCount++
                        acc.rttMaxMs = maxOf(acc.rttMaxMs, op.rttMs)
                    }
                }
                if (op.pktMap != null) {
                    h.commJsonl.write(PureJson.stringify(op.pktMap) + "\n")
                }
                if (op.pcapBytes != null) {
                    h.pcap.writeUdpPacket(op.pcapTsMs, op.pcapSrcIp, op.pcapSrcPort, op.pcapDstIp, op.pcapDstPort, op.pcapBytes)
                }
            }
            is Op.Csv -> {
                val h = activeHandle ?: return
                val r = op.row
                h.telemetryRows++
                h.csvFp.write(
                    String.format(
                        Locale.US,
                        "%d,%s,%s,%s,%d,%d,%d,%.2f,%.2f,%d,%.2f,%.2f,%.2f,%.3f,%.3f,%.3f,%d,%.3f,%.3f,%.3f,%.3f,%d,%d,%d,%d,%d,%d\n",
                        r.timestampMs, isoFmt(r.timestampMs), r.connState, r.mode,
                        r.batteryPct, r.wifiPct, r.rttMs, r.heightM, r.speedMs, r.flyMode,
                        r.rollDeg, r.pitchDeg, r.yawDeg, r.accX, r.accY, r.accZ, r.tofMm,
                        r.stickR, r.stickP, r.stickT, r.stickY, r.videoFps, r.videoKbps,
                        r.videoLoss, r.framesDecoded, r.decodeErrors, if (r.controllerConnected) 1 else 0
                    )
                )
            }
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun parseManifestSummary(dir: File, mFile: File): SessionSummary? {
        return try {
            val m = PureJson.parseObject(mFile.readText(Charsets.UTF_8))
            val env = (m["environment"] as? Map<String, Any?>) ?: emptyMap()
            val c = (m["counts"] as? Map<String, Any?>) ?: emptyMap()
            val sizeBytes = dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
            val files = dir.listFiles { f -> f.isFile && !f.name.endsWith(".tmp") }?.map { it.name }?.sorted().orEmpty()
            SessionSummary(
                sessionId = m["sessionId"]?.toString() ?: dir.name,
                label = m["label"]?.toString() ?: dir.name,
                startedAtMs = asLong(m["startedAtMs"]),
                startedAtIso = m["startedAtIso"]?.toString() ?: "",
                endedAtMs = m["endedAtMs"]?.let { asLong(it) },
                endedAtIso = m["endedAtIso"]?.toString(),
                durationSec = asDouble(m["durationSec"]),
                active = m["sessionId"]?.toString() == activeSessionId,
                sizeBytes = sizeBytes,
                lastMode = env["lastMode"]?.toString() ?: "--",
                lastHost = env["lastHost"]?.toString() ?: "--",
                firmwareVersion = env["firmwareVersion"]?.toString() ?: "--",
                appEvents = asInt(c["appEvents"]),
                warnings = asInt(c["warnings"]),
                errors = asInt(c["errors"]),
                txPackets = asInt(c["txPackets"]),
                rxPackets = asInt(c["rxPackets"]),
                videoDatagramsRx = asInt(c["videoDatagramsRx"]),
                videoFramesDecoded = asInt(c["videoFramesDecoded"]),
                blePackets = asInt(c["blePackets"]),
                files = files
            )
        } catch (_: Exception) {
            null
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun buildAnalysis(sessionDir: File): SessionAnalysis {
        val mFile = File(sessionDir, "manifest.json")
        val m = PureJson.parseObject(mFile.readText(Charsets.UTF_8))
        val summary = parseManifestSummary(sessionDir, mFile) ?: throw IllegalStateException("Manifest inválido em ${sessionDir.name}")
        val env = (m["environment"] as? Map<String, Any?>) ?: emptyMap()
        val c = (m["counts"] as? Map<String, Any?>) ?: emptyMap()
        val cmdCountsRaw = (m["commandCounts"] as? Map<String, Any?>) ?: emptyMap()

        val events = ArrayList<Map<String, Any?>>()
        val eFile = File(sessionDir, "app_events.jsonl")
        if (eFile.isFile) {
            eFile.forEachLine(Charsets.UTF_8) { line ->
                if (line.isNotBlank()) try { events.add(PureJson.parseObject(line)) } catch (_: Exception) {}
            }
        }
        val packets = ArrayList<Map<String, Any?>>()
        val pFile = File(sessionDir, "comm_packets.jsonl")
        if (pFile.isFile) {
            pFile.forEachLine(Charsets.UTF_8) { line ->
                if (line.isNotBlank()) try { packets.add(PureJson.parseObject(line)) } catch (_: Exception) {}
            }
        }

        val cmdStats = cmdCountsRaw.values.mapNotNull { it as? Map<String, Any?> }.map { cc ->
            val rttCount = asInt(cc["rttCount"])
            val avg = if (rttCount > 0) Math.round((asDouble(cc["rttSumMs"]) / rttCount) * 10.0) / 10.0 else 0.0
            CommandStatRow(
                cmdId = cc["cmdId"]?.toString() ?: "",
                cmdName = cc["cmdName"]?.toString() ?: "",
                tx = asInt(cc["tx"]),
                rx = asInt(cc["rx"]),
                ack = asInt(cc["ack"]),
                rttAvgMs = avg,
                rttMaxMs = asLong(cc["rttMaxMs"])
            )
        }.sortedWith(compareByDescending<CommandStatRow> { it.tx + it.rx }.thenBy { it.cmdId })

        val vf = VideoFunnel(
            datagramsRx = asInt(c["videoDatagramsRx"]),
            bytesRx = asLong(c["videoBytesRx"]),
            spsCount = asInt(c["videoSps"]),
            ppsCount = asInt(c["videoPps"]),
            idrCount = asInt(c["videoIdr"]),
            framesDecoded = asInt(c["videoFramesDecoded"]),
            decodeErrors = asInt(c["videoDecodeErrors"]),
            packetLoss = asInt(c["videoPacketLoss"])
        )

        val diags = computeDiagnostics(env, c, cmdStats, events, packets, vf)
        val recentErrors = events.filter { it["level"] == "WARN" || it["level"] == "ERROR" }.takeLast(50)
        val timeline = events.filter {
            val cat = it["category"]?.toString()
            val title = it["title"]?.toString().orEmpty()
            cat in setOf("SYS", "CMD", "VID", "BLE", "NOTE", "ERR") ||
                title.contains("conn_ack", ignoreCase = true) ||
                title.contains("ACK")
        }.takeLast(60)

        val reportMd = renderReportMarkdown(summary, env, c, vf, diags, cmdStats, recentErrors, timeline)
        File(sessionDir, "RELATORIO_SESSAO.md").writeText(reportMd, Charsets.UTF_8)

        val files = sessionDir.listFiles { f -> f.isFile && !f.name.endsWith(".tmp") }?.map { it.name }?.sorted().orEmpty()
        return SessionAnalysis(summary, diags, cmdStats, vf, recentErrors, timeline, reportMd, files)
    }

    private fun computeDiagnostics(
        env: Map<String, Any?>,
        counts: Map<String, Any?>,
        cmdStats: List<CommandStatRow>,
        events: List<Map<String, Any?>>,
        packets: List<Map<String, Any?>>,
        vf: VideoFunnel
    ): List<DiagnosticItem> {
        val list = ArrayList<DiagnosticItem>()
        val mode = env["lastMode"]?.toString() ?: "--"
        val wifiBound = env["wifiBound"] == true
        val tx = asInt(counts["txPackets"])
        val warnCount = asInt(counts["warnings"])
        val errCount = asInt(counts["errors"])

        val hasConnReq = packets.any { it["kind"] == "CONN_REQ" } || events.any { it["title"].toString().contains("conn_req", ignoreCase = true) }
        val hasConnAck = packets.any { it["kind"] == "CONN_ACK" } || events.any { it["title"].toString().contains("conn_ack", ignoreCase = true) }

        if (mode == "real" && !wifiBound) {
            list.add(DiagnosticItem("WARN", "WIFI_NOT_BOUND", "Rota Wi-Fi não vinculada ao processo Android", "Conecte o celular ao Wi-Fi TELLO-XXXXXX e toque em WI-FI se o pacote UDP escapar pelo 4G/5G."))
        }
        if (hasConnReq && !hasConnAck) {
            list.add(DiagnosticItem("ERROR", "HANDSHAKE_NO_ACK", "Drone não respondeu ao handshake conn_req", "Enviados $tx pacotes sem retorno conn_ack:. Confira a conexão Wi-Fi com o Tello."))
        }
        if (hasConnAck && vf.datagramsRx == 0) {
            list.add(DiagnosticItem("ERROR", "VIDEO_NO_UDP_6038", "Handshake OK, mas 0 datagramas de vídeo na porta UDP 6038", "Nenhum pacote H.264 chegou em :6038 apesar do controle :8889 ativo."))
        } else if (vf.datagramsRx > 0 && vf.framesDecoded == 0) {
            list.add(DiagnosticItem("ERROR", "VIDEO_DECODE_STALLED", "Datagramas chegando em :6038, sem quadro decodificado", "RX=${vf.datagramsRx} | SPS=${vf.spsCount} | PPS=${vf.ppsCount} | IDR=${vf.idrCount} | Erros=${vf.decodeErrors}."))
        } else if (vf.framesDecoded > 0) {
            list.add(DiagnosticItem("OK", "VIDEO_STREAM_OK", "Pipeline de vídeo H.264 operacional", "${vf.framesDecoded} acesso(s) H.264 processados (SPS=${vf.spsCount}, PPS=${vf.ppsCount}, IDR=${vf.idrCount})."))
        }
        if (vf.decodeErrors > 5 || vf.packetLoss > 5) {
            list.add(DiagnosticItem("WARN", "VIDEO_LOSS_OR_ERRORS", "Perda de pacotes ou reinícios do decoder", "Perdas=${vf.packetLoss}, erros decoder=${vf.decodeErrors}."))
        }
        val tlmRow = cmdStats.firstOrNull { it.cmdId == "0x0056" }
        if (tlmRow != null && tlmRow.rx > 0) {
            list.add(DiagnosticItem("OK", "TELEMETRY_ACTIVE", "Telemetria de voo (0x0056) ativa", "${tlmRow.rx} pacotes FLIGHT_DATA recebidos."))
        }
        if (errCount > 0 || warnCount > 0) {
            list.add(DiagnosticItem(if (errCount == 0) "WARN" else "ERROR", "APP_WARNINGS_ERRORS", "Avisos ou erros no aplicativo", "$errCount erro(s) e $warnCount aviso(s) gravados em app_events.jsonl."))
        }
        if (list.isEmpty()) {
            list.add(DiagnosticItem("INFO", "SESSION_IDLE", "Sessão sem tráfego de voo registrado", "Conecte-se ao drone ou simulador para coletar telemetria e pacotes."))
        }
        return list
    }

    private fun renderReportMarkdown(
        s: SessionSummary,
        env: Map<String, Any?>,
        c: Map<String, Any?>,
        vf: VideoFunnel,
        diags: List<DiagnosticItem>,
        cmdStats: List<CommandStatRow>,
        recentErrors: List<Map<String, Any?>>,
        timeline: List<Map<String, Any?>>
    ): String {
        val sb = StringBuilder()
        sb.appendLine("# Relatório Técnico Android — ${s.sessionId}")
        sb.appendLine()
        sb.appendLine("- **Rótulo:** ${s.label}")
        sb.appendLine("- **Início:** ${s.startedAtIso} | **Término:** ${s.endedAtIso ?: "(em andamento)"} | **Duração:** ${s.durationSec}s")
        sb.appendLine("- **Modo / Destino:** `${s.lastMode}` -> `${s.lastHost}:${env["commandPort"] ?: 8889}` (Vídeo `:${env["videoPort"] ?: 6038}`) | **FW:** `${s.firmwareVersion}`")
        sb.appendLine("- **Resumo:** Eventos=${s.appEvents} (Warn=${s.warnings}, Err=${s.errors}) | TX=${s.txPackets} | RX=${s.rxPackets} | BLE=${s.blePackets} | CSV=${asInt(c["telemetryRows"])}")
        sb.appendLine("- **Vídeo H.264:** RX=${vf.datagramsRx} (${vf.bytesRx}B) -> SPS=${vf.spsCount} / PPS=${vf.ppsCount} / IDR=${vf.idrCount} -> Dec=${vf.framesDecoded} (Loss=${vf.packetLoss}, Err=${vf.decodeErrors})")
        sb.appendLine()
        sb.appendLine("## Diagnóstico Automático")
        diags.forEach { d -> sb.appendLine("- **[${d.severity}] ${d.title}** (`${d.code}`): ${d.detail}") }
        sb.appendLine()
        sb.appendLine("## Comandos & Latência")
        if (cmdStats.isEmpty()) {
            sb.appendLine("_Nenhum comando binário registrado._")
        } else {
            sb.appendLine("| Cmd ID | Nome | TX | RX | ACK | RTT Médio / Máx |")
            sb.appendLine("| :--- | :--- | ---: | ---: | ---: | ---: |")
            cmdStats.forEach { r ->
                sb.appendLine("| `${r.cmdId}` | ${r.cmdName} | ${r.tx} | ${r.rx} | ${r.ack} | ${r.rttAvgMs} / ${r.rttMaxMs} ms |")
            }
        }
        sb.appendLine()
        sb.appendLine("## Erros & Avisos Recentes")
        if (recentErrors.isEmpty()) sb.appendLine("_Nenhum erro ou aviso._")
        else recentErrors.forEach { e -> sb.appendLine("- `${e["isoTime"]}` **[${e["level"]}/${e["category"]}]** ${e["title"]} — ${e["detail"]}") }
        sb.appendLine()
        sb.appendLine("## Marcos na Linha do Tempo")
        timeline.forEach { t -> sb.appendLine("- `${t["isoTime"]}` [${t["category"]}] **${t["title"]}** ${if (t["detail"]?.toString()?.isNotEmpty() == true) "— ${t["detail"]}" else ""}") }
        return sb.toString()
    }

    companion object {
        private val VALID_ID_REGEX = Regex("^[A-Za-z0-9._-]+$")

        private fun isoFmt(ms: Long): String =
            SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS", Locale.US).format(Date(ms))

        private fun timeFmt(ms: Long): String =
            SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date(ms))

        private fun asInt(v: Any?): Int = (v as? Number)?.toInt() ?: v?.toString()?.toIntOrNull() ?: 0
        private fun asLong(v: Any?): Long = (v as? Number)?.toLong() ?: v?.toString()?.toLongOrNull() ?: 0L
        private fun asDouble(v: Any?): Double = (v as? Number)?.toDouble() ?: v?.toString()?.toDoubleOrNull() ?: 0.0
    }
}
