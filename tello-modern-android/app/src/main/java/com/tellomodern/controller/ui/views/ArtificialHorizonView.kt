package com.tellomodern.controller.ui.views

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View

/**
 * Horizonte artificial aeronáutico leve desenhado sobre o vídeo FPV.
 */
class ArtificialHorizonView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private var rollDeg = 0f
    private var pitchDeg = 0f

    private val horizonPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(175, 56, 189, 248)
        strokeWidth = 4f
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val reticlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(220, 34, 211, 238)
        strokeWidth = 4f
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }

    fun setAttitude(roll: Float, pitch: Float) {
        rollDeg = roll
        pitchDeg = pitch.coerceIn(-45f, 45f)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f
        val cy = height / 2f
        val span = minOf(width, height) * 0.18f
        val gap = span * 0.34f

        canvas.save()
        canvas.translate(cx, cy + pitchDeg * 1.4f)
        canvas.rotate(-rollDeg)
        canvas.drawLine(-span, 0f, -gap, 0f, horizonPaint)
        canvas.drawLine(gap, 0f, span, 0f, horizonPaint)
        canvas.restore()

        // Mira central fixa de referência
        canvas.drawLine(cx - 18f, cy, cx - 5f, cy, reticlePaint)
        canvas.drawLine(cx + 5f, cy, cx + 18f, cy, reticlePaint)
        canvas.drawLine(cx, cy, cx, cy + 12f, reticlePaint)
    }
}
