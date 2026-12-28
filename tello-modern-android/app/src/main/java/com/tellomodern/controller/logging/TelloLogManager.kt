package com.tellomodern.controller.logging

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Logger estruturado de alta capacidade para diagnósticos em campo do Tello:
 * - Buffer circular thread-safe (5.000 entradas)
 * - Categorias separadas (SYS, CMD, TX, RX, TLM, VID, BLE, UI, NOTE, ERR)
 * - Opção de ativar/desativar captura verbosa de sticks `0x0050` (50 Hz) e telemetria `0x0056`
 * - Histórico CSV em memória + espelhamento automático para `TelloLogCollector` em disco
 */
class TelloLogManager(
    private val maxEntries: Int = 5000,
    var collector: TelloLogCollector? = null
) {

    enum class Level { DEBUG, INFO, WARN, ERROR }

    enum class Category { SYS, CMD, TX, RX, TLM, VID, BLE, UI, NOTE, ERR }

    data class LogEntry(
        val id: Long,
        val timestampMs: Long,
        val level: Level,
        val category: Category,
        val cmdIdHex: String?,
        val title: String,
        val detail: String,
        val hexPayload: String? = null
    ) {
        fun formatLine(): String {
            val sdf = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
            val ts = sdf.format(Date(timestampMs))
            val cmdPart = if (cmdIdHex != null) " [$cmdIdHex]" else ""
            val hexPart = if (!hexPayload.isNullOrEmpty()) " | HEX: $hexPayload" else ""
            val detPart = if (detail.isNotEmpty()) " — $detail" else ""
            return "$ts [${level.name.first()}][${category.name}]$cmdPart $title$detPart$hexPart"
        }
    }

    data class TelemetryCsvRow(
        val timestampMs: Long,
        val batteryPct: Int,
        val wifiPct: Int,
        val heightM: Float,
        val speedMs: Float,
        val flyMode: Int,
        val rollDeg: Float,
        val pitchDeg: Float,
        val yawDeg: Float,
        val rttMs: Long,
        val videoFps: Int,
        val videoKbps: Int,
        val connState: String = "",
        val mode: String = "",
        val accX: Float = 0f,
        val accY: Float = 0f,
        val accZ: Float = -1f,
        val tofMm: Int = 0,
        val stickR: Float = 0f,
        val stickP: Float = 0f,
        val stickT: Float = 0f,
        val stickY: Float = 0f,
        val videoLoss: Int = 0,
        val framesDecoded: Int = 0,
        val decodeErrors: Int = 0,
        val controllerConnected: Boolean = false
    ) {
        fun toCsv(): String = String.format(
            Locale.US,
            "%d,%d,%d,%.1f,%.2f,%d,%.2f,%.2f,%.2f,%d,%d,%d",
            timestampMs, batteryPct, wifiPct, heightM, speedMs, flyMode,
            rollDeg, pitchDeg, yawDeg, rttMs, videoFps, videoKbps
        )
    }

    private val lock = Any()
    private val buffer = ArrayDeque<LogEntry>(maxEntries)
    private val csvRows = ArrayDeque<TelemetryCsvRow>(3000)
    private var nextId = 1L
    private var errorCount = 0

    @Volatile
    var logVerboseSticks: Boolean = false

    @Volatile
    var logVerboseTelemetry: Boolean = false

    private val _version = MutableStateFlow(0L)
    val version: StateFlow<Long> = _version.asStateFlow()

    private val _errors = MutableStateFlow(0)
    val errors: StateFlow<Int> = _errors.asStateFlow()

    fun log(
        level: Level,
        category: Category,
        title: String,
        detail: String = "",
        cmdId: Int? = null,
        hexPayload: String? = null
    ) {
        val entry = synchronized(lock) {
            if (buffer.size >= maxEntries) {
                buffer.removeFirst()
            }
            if (level == Level.ERROR) {
                errorCount++
                _errors.value = errorCount
            }
            val item = LogEntry(
                id = nextId++,
                timestampMs = System.currentTimeMillis(),
                level = level,
                category = category,
                cmdIdHex = cmdId?.let { "0x%04X".format(it) },
                title = title,
                detail = detail,
                hexPayload = hexPayload
            )
            buffer.addLast(item)
            _version.value = item.id
            item
        }
        collector?.recordAppEvent(entry)
        try {
            when (entry.level) {
                Level.ERROR -> android.util.Log.e("TelloModern", entry.formatLine())
                Level.WARN -> android.util.Log.w("TelloModern", entry.formatLine())
                Level.INFO -> android.util.Log.i("TelloModern", entry.formatLine())
                Level.DEBUG -> android.util.Log.d("TelloModern", entry.formatLine())
            }
        } catch (_: Throwable) {
            // Ambiente JVM unit test sem android.util.Log mockado
        }
    }

    fun recordTelemetryCsv(row: TelemetryCsvRow) {
        synchronized(lock) {
            if (csvRows.size >= 3000) {
                csvRows.removeFirst()
            }
            csvRows.addLast(row)
        }
        collector?.recordTelemetryRow(row)
    }

    fun snapshot(categoryFilter: Category? = null, searchQuery: String = ""): List<LogEntry> {
        val list = synchronized(lock) {
            if (categoryFilter == null) {
                buffer.toList()
            } else {
                buffer.filter { it.category == categoryFilter }
            }
        }
        val q = searchQuery.trim().lowercase(Locale.US)
        if (q.isEmpty()) return list
        return list.filter { e ->
            e.title.lowercase(Locale.US).contains(q) ||
                e.detail.lowercase(Locale.US).contains(q) ||
                (e.cmdIdHex?.lowercase(Locale.US)?.contains(q) == true) ||
                (e.hexPayload?.lowercase(Locale.US)?.contains(q) == true)
        }
    }

    fun clear() {
        synchronized(lock) {
            buffer.clear()
            errorCount = 0
            _errors.value = 0
            _version.value++
        }
    }

    fun exportLogText(): String {
        val list = synchronized(lock) { buffer.toList() }
        val sb = StringBuilder(list.size * 96)
        sb.appendLine("# Tello Modern Diagnostic Log")
        sb.appendLine("# Exported: ${SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date())}")
        sb.appendLine("# Total Entries: ${list.size}")
        sb.appendLine()
        for (entry in list) {
            sb.appendLine(entry.formatLine())
        }
        return sb.toString()
    }

    fun exportTelemetryCsv(): String {
        val rows = synchronized(lock) { csvRows.toList() }
        val sb = StringBuilder(rows.size * 64 + 128)
        sb.appendLine("timestamp_ms,battery_pct,wifi_pct,height_m,speed_ms,fly_mode,roll_deg,pitch_deg,yaw_deg,rtt_ms,video_fps,video_kbps")
        for (row in rows) {
            sb.appendLine(row.toCsv())
        }
        return sb.toString()
    }
}
