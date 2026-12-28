package com.tellomodern.controller.video

import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Build
import android.view.Surface
import com.tellomodern.controller.logging.TelloLogManager
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Decodificador H.264 Annex-B por hardware (`MediaCodec`) + gravador MP4 nativo (`MediaMuxer`).
 *
 * - Extrai e armazena em cache SPS (NAL 7) e PPS (NAL 8) enviados separadamente pelo drone
 * - Descarta P-frames órfãos antes do primeiro IDR sem corromper o codec e dispara pedido de keyframe
 * - Pré-anexa SPS+PPS ao IDR inicial e em mudanças de parâmetro
 * - Grava diretamente em `.mp4` sem re-codificação (compatível com Android 8–16)
 */
class TelloVideoDecoder(private val logManager: TelloLogManager) {

    data class VideoDebugStats(
        val spsCount: Int = 0,
        val ppsCount: Int = 0,
        val idrCount: Int = 0,
        val framesDecoded: Int = 0,
        val decodeErrors: Int = 0,
        val width: Int = 0,
        val height: Int = 0
    )

    data class RecordingStatus(
        val active: Boolean = false,
        val filename: String? = null,
        val filePath: String? = null,
        val frames: Int = 0,
        val sizeBytes: Long = 0L,
        val durationSec: Double = 0.0
    )

    var onNeedKeyframe: (() -> Unit)? = null
    var onPipelineEvent: ((eventType: String, summary: String, payload: ByteArray) -> Unit)? = null
    var onStatsChanged: ((VideoDebugStats) -> Unit)? = null

    private val queue = ArrayBlockingQueue<ByteArray>(16)
    private val codecLock = Any()
    private val recordLock = Any()

    @Volatile private var running = false
    @Volatile private var surface: Surface? = null

    private var codec: MediaCodec? = null
    private var decoderThread: Thread? = null

    private var lastSps: ByteArray? = null
    private var lastPps: ByteArray? = null
    private var spsPpsDirty = false
    private var codecConfigured = false
    private var syncedIdr = false

    @Volatile private var stats = VideoDebugStats()

    // Estado de gravação MP4 (MediaMuxer)
    @Volatile private var isRecording = false
    private var recordFile: File? = null
    private var muxer: MediaMuxer? = null
    private var muxerTrackIndex = -1
    private var muxerStarted = false
    private var recStartMs = 0L
    private var recFrames = 0
    private var recLastPtsUs = -1L

    fun currentStats(): VideoDebugStats = stats

    fun resetStreamState() {
        synchronized(codecLock) {
            queue.clear()
            releaseCodecLocked()
            lastSps = null
            lastPps = null
            spsPpsDirty = false
            codecConfigured = false
            syncedIdr = false
            stats = VideoDebugStats()
        }
        onStatsChanged?.invoke(stats)
    }

    fun attachSurface(newSurface: Surface) {
        synchronized(codecLock) {
            surface = newSurface
            startWorkerLocked()
        }
        logManager.log(
            TelloLogManager.Level.INFO,
            TelloLogManager.Category.VID,
            "Surface de vídeo pronta",
            "Aguardando SPS/PPS/IDR do stream H.264"
        )
    }

    fun detachSurface() {
        synchronized(codecLock) {
            running = false
            decoderThread?.interrupt()
            decoderThread = null
            releaseCodecLocked()
            surface = null
            queue.clear()
            codecConfigured = false
            syncedIdr = false
        }
    }

    fun submitFrame(frame: ByteArray) {
        if (frame.isEmpty()) return
        if (!running && !isRecording) return
        if (running) {
            if (!queue.offer(frame)) {
                queue.poll()
                queue.offer(frame)
            }
        } else if (isRecording) {
            // Permite gravar H.264 diretamente mesmo se a Surface estiver em segundo plano
            processAccessUnit(frame, decodeVideo = false)
        }
    }

    fun startRecording(videosDir: File): RecordingStatus {
        synchronized(recordLock) {
            if (isRecording && recordFile != null) {
                return recordingStatus()
            }
            videosDir.mkdirs()
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val outFile = File(videosDir, "tello_video_$stamp.mp4")
            recordFile = outFile
            muxer = null
            muxerTrackIndex = -1
            muxerStarted = false
            recStartMs = System.currentTimeMillis()
            recFrames = 0
            recLastPtsUs = -1L
            isRecording = true
        }
        logManager.log(
            TelloLogManager.Level.INFO,
            TelloLogManager.Category.VID,
            "Gravação MP4 iniciada",
            recordFile?.name ?: ""
        )
        onNeedKeyframe?.invoke()
        return recordingStatus()
    }

    fun stopRecording(): RecordingStatus {
        val status: RecordingStatus
        synchronized(recordLock) {
            if (!isRecording) return RecordingStatus()
            val file = recordFile
            val frames = recFrames
            val durSec = ((System.currentTimeMillis() - recStartMs).coerceAtLeast(0L)) / 1000.0
            isRecording = false
            try {
                if (muxerStarted) {
                    muxer?.stop()
                }
            } catch (e: Exception) {
                logManager.log(
                    TelloLogManager.Level.WARN,
                    TelloLogManager.Category.VID,
                    "Aviso ao finalizar MediaMuxer",
                    e.message ?: "erro"
                )
            } finally {
                try {
                    muxer?.release()
                } catch (_: Exception) {
                }
                muxer = null
                muxerTrackIndex = -1
                muxerStarted = false
            }
            val sizeBytes = if (file != null && file.exists()) file.length() else 0L
            // Remove MP4 vazio se não recebeu nenhum IDR/frame durante a gravação
            val valid = sizeBytes > 0L && frames > 0
            if (!valid && file != null && file.exists()) {
                file.delete()
            }
            recordFile = null
            status = RecordingStatus(
                active = false,
                filename = if (valid) file?.name else null,
                filePath = if (valid) file?.absolutePath else null,
                frames = frames,
                sizeBytes = if (valid) sizeBytes else 0L,
                durationSec = Math.round(durSec * 100.0) / 100.0
            )
        }
        logManager.log(
            TelloLogManager.Level.INFO,
            TelloLogManager.Category.VID,
            "Gravação MP4 encerrada",
            "${status.filename ?: "sem quadros"} | ${status.frames} quadros | ${status.sizeBytes} bytes"
        )
        return status
    }

    fun recordingStatus(): RecordingStatus = synchronized(recordLock) {
        val file = recordFile
        if (!isRecording || file == null) {
            RecordingStatus(active = false)
        } else {
            val durSec = ((System.currentTimeMillis() - recStartMs).coerceAtLeast(0L)) / 1000.0
            RecordingStatus(
                active = true,
                filename = file.name,
                filePath = file.absolutePath,
                frames = recFrames,
                sizeBytes = if (file.exists()) file.length() else 0L,
                durationSec = Math.round(durSec * 10.0) / 10.0
            )
        }
    }

    private fun startWorkerLocked() {
        if (running) return
        running = true
        decoderThread = Thread(::decodeLoop, "TelloH264Decoder").apply {
            isDaemon = true
            start()
        }
    }

    private fun decodeLoop() {
        while (running) {
            val frame = try {
                queue.poll(100, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                break
            } ?: continue
            processAccessUnit(frame, decodeVideo = true)
        }
    }

    private fun processAccessUnit(auBytes: ByteArray, decodeVideo: Boolean) {
        val nals = splitAnnexBNals(auBytes)
        if (nals.isEmpty()) return

        val vclOut = ByteArrayOutputStream(auBytes.size)
        val auxOut = ByteArrayOutputStream(256)
        var hasIdr = false

        var curStats = stats
        for (nal in nals) {
            when (extractNalType(nal)) {
                7 -> {
                    val c = curStats.spsCount + 1
                    curStats = curStats.copy(spsCount = c)
                    if (lastSps == null || !lastSps!!.contentEquals(nal)) {
                        lastSps = nal
                        spsPpsDirty = true
                        onPipelineEvent?.invoke("SPS", "SPS atualizado (#$c, ${nal.size}B)", nal)
                    }
                }
                8 -> {
                    val c = curStats.ppsCount + 1
                    curStats = curStats.copy(ppsCount = c)
                    if (lastPps == null || !lastPps!!.contentEquals(nal)) {
                        lastPps = nal
                        spsPpsDirty = true
                        onPipelineEvent?.invoke("PPS", "PPS atualizado (#$c, ${nal.size}B)", nal)
                    }
                }
                5 -> {
                    val c = curStats.idrCount + 1
                    curStats = curStats.copy(idrCount = c)
                    hasIdr = true
                    vclOut.write(nal)
                    if (c <= 3 || c % 10 == 0) {
                        onPipelineEvent?.invoke("IDR", "IDR Keyframe #$c (${nal.size}B)", ByteArray(0))
                    }
                }
                1, 2, 3, 4 -> vclOut.write(nal)
                else -> auxOut.write(nal)
            }
        }
        stats = curStats

        // Pacotes apenas de parâmetros (SPS/PPS/SEI): não enviar direto ao MediaCodec
        if (vclOut.size() == 0) {
            onStatsChanged?.invoke(stats)
            return
        }

        val sps = lastSps
        val pps = lastPps
        if (sps == null || pps == null) {
            onNeedKeyframe?.invoke()
            onStatsChanged?.invoke(stats)
            return
        }

        if (!syncedIdr && !hasIdr) {
            // P-frame órfão antes do primeiro keyframe válido
            onNeedKeyframe?.invoke()
            onStatsChanged?.invoke(stats)
            return
        }

        val payloadOut = ByteArrayOutputStream(sps.size + pps.size + auxOut.size() + vclOut.size())
        if (hasIdr || !syncedIdr || spsPpsDirty) {
            payloadOut.write(sps)
            payloadOut.write(pps)
            spsPpsDirty = false
        }
        if (auxOut.size() > 0) payloadOut.write(auxOut.toByteArray())
        val vclBytes = vclOut.toByteArray()
        payloadOut.write(vclBytes)
        val finalPayload = payloadOut.toByteArray()

        if (hasIdr) syncedIdr = true

        if (isRecording) {
            writeSampleToMuxer(finalPayload, sps, pps, hasIdr)
        }

        if (!decodeVideo) {
            onStatsChanged?.invoke(stats)
            return
        }

        if (codec == null || !codecConfigured) {
            configureCodec(sps, pps)
        }

        val activeCodec = codec ?: return
        val bufferInfo = MediaCodec.BufferInfo()
        try {
            val inIdx = activeCodec.dequeueInputBuffer(10_000)
            if (inIdx >= 0) {
                val inBuf = activeCodec.getInputBuffer(inIdx)
                if (inBuf != null) {
                    inBuf.clear()
                    val writeLen = minOf(finalPayload.size, inBuf.remaining())
                    inBuf.put(finalPayload, 0, writeLen)
                    val ptsUs = (System.nanoTime() / 1000L).coerceAtLeast(0L)
                    val flags = if (hasIdr) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                    activeCodec.queueInputBuffer(inIdx, 0, writeLen, ptsUs, flags)
                }
            }
            var outIdx = activeCodec.dequeueOutputBuffer(bufferInfo, 0)
            while (outIdx >= 0 || outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val of = activeCodec.outputFormat
                    val w = if (of.containsKey(MediaFormat.KEY_WIDTH)) of.getInteger(MediaFormat.KEY_WIDTH) else stats.width
                    val h = if (of.containsKey(MediaFormat.KEY_HEIGHT)) of.getInteger(MediaFormat.KEY_HEIGHT) else stats.height
                    stats = stats.copy(width = w, height = h)
                } else {
                    val wasZero = stats.framesDecoded == 0
                    val nextDec = stats.framesDecoded + 1
                    stats = stats.copy(framesDecoded = nextDec)
                    if (wasZero) {
                        logManager.log(
                            TelloLogManager.Level.INFO,
                            TelloLogManager.Category.VID,
                            "Stream H.264 sincronizado",
                            "Primeiro quadro renderizado (${stats.width}x${stats.height})"
                        )
                    }
                    activeCodec.releaseOutputBuffer(outIdx, true)
                }
                outIdx = activeCodec.dequeueOutputBuffer(bufferInfo, 0)
            }
        } catch (e: Exception) {
            val errCnt = stats.decodeErrors + 1
            stats = stats.copy(decodeErrors = errCnt)
            syncedIdr = false
            spsPpsDirty = true
            onPipelineEvent?.invoke("VID_DEC_ERR", e.message ?: e.javaClass.simpleName, ByteArray(0))
            logManager.log(
                TelloLogManager.Level.WARN,
                TelloLogManager.Category.VID,
                "Reiniciando MediaCodec após erro",
                e.message ?: e.javaClass.simpleName
            )
            synchronized(codecLock) {
                releaseCodecLocked()
            }
            onNeedKeyframe?.invoke()
        }
        onStatsChanged?.invoke(stats)
    }

    private fun writeSampleToMuxer(sample: ByteArray, sps: ByteArray, pps: ByteArray, isKeyFrame: Boolean) {
        synchronized(recordLock) {
            if (!isRecording || recordFile == null) return
            try {
                if (muxer == null) {
                    if (!isKeyFrame) return // inicia o MP4 exatamente num Keyframe (IDR)
                    val w = if (stats.width > 0) stats.width else 960
                    val h = if (stats.height > 0) stats.height else 720
                    val fmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h).apply {
                        setByteBuffer("csd-0", ByteBuffer.wrap(sps))
                        setByteBuffer("csd-1", ByteBuffer.wrap(pps))
                    }
                    val m = MediaMuxer(recordFile!!.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                    muxerTrackIndex = m.addTrack(fmt)
                    m.start()
                    muxer = m
                    muxerStarted = true
                }
                val m = muxer ?: return
                if (!muxerStarted || muxerTrackIndex < 0) return

                val elapsedUs = ((System.currentTimeMillis() - recStartMs).coerceAtLeast(0L)) * 1000L
                val ptsUs = maxOf(recLastPtsUs + 33_333L, elapsedUs)
                recLastPtsUs = ptsUs

                val info = MediaCodec.BufferInfo().apply {
                    offset = 0
                    size = sample.size
                    presentationTimeUs = ptsUs
                    flags = if (isKeyFrame) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                }
                m.writeSampleData(muxerTrackIndex, ByteBuffer.wrap(sample), info)
                recFrames++
            } catch (e: Exception) {
                logManager.log(
                    TelloLogManager.Level.WARN,
                    TelloLogManager.Category.VID,
                    "Falha ao gravar amostra MP4",
                    e.message ?: e.javaClass.simpleName
                )
            }
        }
    }

    private fun configureCodec(sps: ByteArray, pps: ByteArray) {
        synchronized(codecLock) {
            val targetSurface = surface ?: return
            if (codec != null) return
            try {
                val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, 960, 720)
                format.setByteBuffer("csd-0", ByteBuffer.wrap(sps))
                format.setByteBuffer("csd-1", ByteBuffer.wrap(pps))
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                }
                val mc = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
                mc.configure(format, targetSurface, null, 0)
                mc.start()
                codec = mc
                codecConfigured = true
                stats = stats.copy(width = 960, height = 720)
                logManager.log(
                    TelloLogManager.Level.INFO,
                    TelloLogManager.Category.VID,
                    "MediaCodec H.264 iniciado",
                    "Decoder de hardware ativo (SPS=${sps.size}B, PPS=${pps.size}B)"
                )
            } catch (e: Exception) {
                logManager.log(
                    TelloLogManager.Level.ERROR,
                    TelloLogManager.Category.ERR,
                    "Falha ao configurar MediaCodec",
                    e.message ?: e.javaClass.simpleName
                )
                releaseCodecLocked()
            }
        }
    }

    private fun releaseCodecLocked() {
        try {
            codec?.stop()
        } catch (_: Exception) {
        }
        try {
            codec?.release()
        } catch (_: Exception) {
        }
        codec = null
        codecConfigured = false
    }

    companion object {
        fun extractNalType(nalWithStartCode: ByteArray): Int {
            val headerOffset = when {
                nalWithStartCode.size > 4 &&
                    nalWithStartCode[0] == 0.toByte() &&
                    nalWithStartCode[1] == 0.toByte() &&
                    nalWithStartCode[2] == 0.toByte() &&
                    nalWithStartCode[3] == 1.toByte() -> 4
                nalWithStartCode.size > 3 &&
                    nalWithStartCode[0] == 0.toByte() &&
                    nalWithStartCode[1] == 0.toByte() &&
                    nalWithStartCode[2] == 1.toByte() -> 3
                else -> 0
            }
            return if (headerOffset < nalWithStartCode.size) {
                nalWithStartCode[headerOffset].toInt() and 0x1F
            } else {
                0
            }
        }

        fun splitAnnexBNals(data: ByteArray): List<ByteArray> {
            val starts = ArrayList<Int>(4)
            var i = 0
            while (i + 3 < data.size) {
                if (data[i] == 0.toByte() && data[i + 1] == 0.toByte()) {
                    if (i + 3 < data.size && data[i + 2] == 0.toByte() && data[i + 3] == 1.toByte()) {
                        starts.add(i)
                        i += 4
                        continue
                    } else if (data[i + 2] == 1.toByte()) {
                        starts.add(i)
                        i += 3
                        continue
                    }
                }
                i++
            }
            if (starts.isEmpty()) return emptyList()
            val result = ArrayList<ByteArray>(starts.size)
            for (idx in starts.indices) {
                val from = starts[idx]
                val to = if (idx + 1 < starts.size) starts[idx + 1] else data.size
                if (to > from) {
                    result.add(data.copyOfRange(from, to))
                }
            }
            return result
        }
    }
}
