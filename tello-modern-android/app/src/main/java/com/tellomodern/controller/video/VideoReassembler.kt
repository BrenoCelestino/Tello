package com.tellomodern.controller.video

import java.io.ByteArrayOutputStream

/**
 * Remontador de datagramas UDP da porta 6038 do Tello (`[frameSeq, fragSeq | (last ? 0x80 : 0), payload...]`).
 *
 * Corrige casos do hardware físico em que SPS (NAL 7), PPS (NAL 8) e IDR (NAL 5)
 * vêm em `frameSeq` distintos, preservando buffers anteriores em lista e mascarando `fragSeq` com `& 0x7F`.
 */
class VideoReassembler {

    data class ReassembleResult(
        val frames: List<ByteArray>,
        val needKeyframe: Boolean,
        val fps: Int,
        val kbps: Int,
        val packetLoss: Int,
        val statsUpdated: Boolean
    )

    private val accumulator = ByteArrayOutputStream(65536)
    private var currentFrameSeq = -1
    private var expectedFragSeq = 0
    private var frameCorrupted = false

    private var statsStartMs = System.currentTimeMillis()
    private var framesInWindow = 0
    private var bytesInWindow = 0L
    private var lossInWindow = 0

    var fps: Int = 0
        private set
    var kbps: Int = 0
        private set
    var packetLoss: Int = 0
        private set
    var datagramsRx: Int = 0
        private set
    var bytesRxTotal: Long = 0L
        private set

    fun reset() {
        accumulator.reset()
        currentFrameSeq = -1
        expectedFragSeq = 0
        frameCorrupted = false
        statsStartMs = System.currentTimeMillis()
        framesInWindow = 0
        bytesInWindow = 0L
        lossInWindow = 0
        fps = 0
        kbps = 0
        packetLoss = 0
        datagramsRx = 0
        bytesRxTotal = 0L
    }

    fun feedDatagram(data: ByteArray, length: Int = data.size, nowMs: Long = System.currentTimeMillis()): ReassembleResult {
        if (length <= 2) {
            return ReassembleResult(emptyList(), false, fps, kbps, packetLoss, false)
        }

        datagramsRx++
        bytesRxTotal += length.toLong()
        bytesInWindow += length.toLong()

        val frameSeq = data[0].toInt() and 0xFF
        val b1 = data[1].toInt() and 0xFF
        val fragSeq = b1 and 0x7F
        val isLastFrag = (b1 and 0x80) != 0

        val completed = ArrayList<ByteArray>(2)

        if (frameSeq != currentFrameSeq) {
            if (accumulator.size() > 4 && !frameCorrupted) {
                completed.add(accumulator.toByteArray())
                framesInWindow++
            }
            accumulator.reset()
            currentFrameSeq = frameSeq
            expectedFragSeq = 0
            frameCorrupted = false
        }

        if (fragSeq != (expectedFragSeq and 0x7F)) {
            lossInWindow++
            frameCorrupted = true
            accumulator.reset()
        } else if (!frameCorrupted) {
            accumulator.write(data, 2, length - 2)
            expectedFragSeq++
            if (isLastFrag && accumulator.size() > 0) {
                completed.add(accumulator.toByteArray())
                accumulator.reset()
                currentFrameSeq = -1
                framesInWindow++
            }
        }

        var needKeyframe = false
        var statsUpdated = false
        val elapsed = nowMs - statsStartMs
        if (elapsed >= 1000L) {
            fps = ((framesInWindow * 1000.0) / elapsed).toInt()
            kbps = ((bytesInWindow * 8.0) / elapsed).toInt()
            packetLoss = lossInWindow
            if (packetLoss > 0) {
                needKeyframe = true
            }
            statsStartMs = nowMs
            framesInWindow = 0
            bytesInWindow = 0L
            lossInWindow = 0
            statsUpdated = true
        }

        return ReassembleResult(completed, needKeyframe, fps, kbps, packetLoss, statsUpdated)
    }
}
