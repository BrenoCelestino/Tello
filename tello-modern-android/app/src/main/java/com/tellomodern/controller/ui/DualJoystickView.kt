package com.tellomodern.controller.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.AttributeSet
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.pow
import kotlin.math.sin

/**
 * Joystick virtual analógico de baixa latência com:
 * - Suporte multi-touch independente por ponteiro
 * - Deadzone configurável e curva exponencial suave para precisão em voo
 * - Retorno automático ao centro (0, 0) ao soltar
 */
class DualJoystickView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    var labelX: String = "X"
    var labelY: String = "Y"
    var deadzone: Float = 0.06f
    var useExpo: Boolean = true
    var onMoveListener: ((x: Float, y: Float) -> Unit)? = null

    private var centerX = 0f
    private var centerY = 0f
    private var outerRadius = 1f
    private var knobRadius = 24f

    private var rawNormX = 0f
    private var rawNormY = 0f
    private var outX = 0f
    private var outY = 0f
    private var activePointerId = MotionEvent.INVALID_POINTER_ID
    private var wasInsideDeadzone = true

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(140, 16, 24, 39)
        style = Paint.Style.FILL
    }
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(170, 0, 229, 255)
        style = Paint.Style.STROKE
        strokeWidth = 3f
    }
    private val crossPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(70, 148, 163, 184)
        style = Paint.Style.STROKE
        strokeWidth = 2f
    }
    private val knobPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(225, 0, 229, 255)
        style = Paint.Style.FILL
    }
    private val knobCorePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(200, 226, 232, 240)
        textSize = 24f
        textAlign = Paint.Align.CENTER
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        centerX = w / 2f
        centerY = h / 2f
        val minDim = minOf(w, h).toFloat()
        knobRadius = minDim * 0.16f
        outerRadius = (minDim / 2f - knobRadius - 8f).coerceAtLeast(20f)
        textPaint.textSize = (minDim * 0.065f).coerceIn(18f, 28f)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawCircle(centerX, centerY, outerRadius, bgPaint)
        canvas.drawCircle(centerX, centerY, outerRadius, ringPaint)
        canvas.drawCircle(centerX, centerY, outerRadius * deadzone, crossPaint)

        canvas.drawLine(centerX - outerRadius, centerY, centerX + outerRadius, centerY, crossPaint)
        canvas.drawLine(centerX, centerY - outerRadius, centerX, centerY + outerRadius, crossPaint)

        val knobX = centerX + rawNormX * outerRadius
        val knobY = centerY - rawNormY * outerRadius
        canvas.drawCircle(knobX, knobY, knobRadius, knobPaint)
        canvas.drawCircle(knobX, knobY, knobRadius * 0.35f, knobCorePaint)

        canvas.drawText(
            "$labelY ${(outY * 100).toInt()}%  $labelX ${(outX * 100).toInt()}%",
            centerX,
            height - 10f,
            textPaint
        )
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                if (activePointerId == MotionEvent.INVALID_POINTER_ID) {
                    val idx = event.actionIndex
                    activePointerId = event.getPointerId(idx)
                    parent?.requestDisallowInterceptTouchEvent(true)
                    updateFromTouch(event.getX(idx), event.getY(idx))
                }
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                if (activePointerId != MotionEvent.INVALID_POINTER_ID) {
                    val idx = event.findPointerIndex(activePointerId)
                    if (idx >= 0) {
                        updateFromTouch(event.getX(idx), event.getY(idx))
                    }
                }
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                val idx = event.actionIndex
                if (event.getPointerId(idx) == activePointerId) {
                    resetToCenter()
                }
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                resetToCenter()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun updateFromTouch(touchX: Float, touchY: Float) {
        val dx = touchX - centerX
        val dy = centerY - touchY // +Y para cima
        val dist = hypot(dx, dy)
        val clampedDist = minOf(dist, outerRadius)
        val angle = atan2(dy, dx)

        rawNormX = if (dist > 0f) (clampedDist * cos(angle)) / outerRadius else 0f
        rawNormY = if (dist > 0f) (clampedDist * sin(angle)) / outerRadius else 0f

        val insideDz = abs(rawNormX) < deadzone && abs(rawNormY) < deadzone
        if (wasInsideDeadzone && !insideDz) {
            performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
        }
        wasInsideDeadzone = insideDz

        outX = shapeAxis(rawNormX)
        outY = shapeAxis(rawNormY)
        onMoveListener?.invoke(outX, outY)
        invalidate()
    }

    private fun shapeAxis(v: Float): Float {
        val av = abs(v)
        if (av <= deadzone) return 0f
        val rescaled = ((av - deadzone) / (1f - deadzone)).coerceIn(0f, 1f)
        val shaped = if (useExpo) {
            // 70% curva cúbica + 30% linear para ajuste fino perto do centro
            0.7f * rescaled.pow(2.2f) + 0.3f * rescaled
        } else {
            rescaled
        }
        return if (v >= 0f) shaped else -shaped
    }

    fun resetToCenter() {
        activePointerId = MotionEvent.INVALID_POINTER_ID
        rawNormX = 0f
        rawNormY = 0f
        outX = 0f
        outY = 0f
        wasInsideDeadzone = true
        parent?.requestDisallowInterceptTouchEvent(false)
        onMoveListener?.invoke(0f, 0f)
        invalidate()
    }
}
