package com.tellomodern.controller.ui.views

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View

/**
 * Diagrama visual de instalação das hélices CW (com marcação/entalhe) vs CCW (lisas) no DJI/Ryze Tello.
 */
class PropellerDiagramView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val bodyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#1E293B")
        style = Paint.Style.FILL
    }
    private val armPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#475569")
        strokeWidth = 10f
        strokeCap = Paint.Cap.ROUND
    }
    private val cwPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#22D3EE")
        style = Paint.Style.STROKE
        strokeWidth = 5f
    }
    private val ccwPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#818CF8")
        style = Paint.Style.STROKE
        strokeWidth = 5f
    }
    private val nosePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#F59E0B")
        style = Paint.Style.FILL
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 24f
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val cx = w / 2f
        val cy = h / 2f
        val armX = w * 0.25f
        val armY = h * 0.25f
        val rotorR = minOf(w, h) * 0.16f
        textPaint.textSize = (minOf(w, h) * 0.06f).coerceIn(18f, 26f)

        // Braços diagonais
        canvas.drawLine(cx - armX, cy - armY, cx + armX, cy + armY, armPaint)
        canvas.drawLine(cx + armX, cy - armY, cx - armX, cy + armY, armPaint)

        // Fuselagem + Câmera frontal
        val rect = RectF(cx - w * 0.11f, cy - h * 0.18f, cx + w * 0.11f, cy + h * 0.18f)
        canvas.drawRoundRect(rect, 22f, 22f, bodyPaint)
        canvas.drawCircle(cx, rect.top + 14f, 10f, nosePaint)

        // 4 Motores/Hélices: FL(CW), FR(CCW), RL(CCW), RR(CW)
        drawRotor(canvas, cx - armX, cy - armY, rotorR, isCw = true, "FL · CW ★")
        drawRotor(canvas, cx + armX, cy - armY, rotorR, isCw = false, "FR · CCW ○")
        drawRotor(canvas, cx - armX, cy + armY, rotorR, isCw = false, "RL · CCW ○")
        drawRotor(canvas, cx + armX, cy + armY, rotorR, isCw = true, "RR · CW ★")
    }

    private fun drawRotor(canvas: Canvas, rx: Float, ry: Float, r: Float, isCw: Boolean, label: String) {
        val paint = if (isCw) cwPaint else ccwPaint
        canvas.drawCircle(rx, ry, r, paint)
        canvas.drawCircle(rx, ry, 7f, if (isCw) nosePaint else bodyPaint)
        textPaint.color = if (isCw) Color.parseColor("#67E8F9") else Color.parseColor("#C7D2FE")
        canvas.drawText(label, rx, ry + r + textPaint.textSize + 4f, textPaint)
    }
}
