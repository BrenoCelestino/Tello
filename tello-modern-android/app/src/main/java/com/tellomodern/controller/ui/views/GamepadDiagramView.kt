package com.tellomodern.controller.ui.views

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import com.tellomodern.controller.controller.T1dParsedState
import kotlin.math.hypot

/**
 * Diagrama vetorial ao vivo e interativo do controle GameSir T1d:
 * - Anima analógicos LX/LY/RX/RY (0..1023) em tempo real
 * - Ilumina botões pressionados no controle conectado ou tocados na tela (para tutorial)
 */
class GamepadDiagramView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    var onButtonSelected: ((buttonKey: String) -> Unit)? = null

    private var liveState = T1dParsedState()
    private var selectedKey: String? = null
    private val hotspots = LinkedHashMap<String, Triple<Float, Float, Float>>() // key -> (cx, cy, radius)

    private val bodyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#111B2E")
        style = Paint.Style.FILL
    }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#334155")
        style = Paint.Style.STROKE
        strokeWidth = 3f
    }
    private val btnFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#1E293B")
        style = Paint.Style.FILL
    }
    private val btnActivePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#00E5FF")
        style = Paint.Style.FILL
    }
    private val btnSelectedStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#F59E0B")
        style = Paint.Style.STROKE
        strokeWidth = 5f
    }
    private val stickBasePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#090E17")
        style = Paint.Style.FILL
    }
    private val stickKnobPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#38BDF8")
        style = Paint.Style.FILL
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 24f
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }

    fun updateLiveState(state: T1dParsedState) {
        liveState = state
        invalidate()
    }

    fun setSelectedButton(key: String?) {
        selectedKey = key
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        hotspots.clear()

        textPaint.textSize = (minOf(w, h) * 0.055f).coerceIn(18f, 30f)

        // Carcaça estilizada
        val padX = w * 0.06f
        val padY = h * 0.16f
        val bodyRect = RectF(padX, padY, w - padX, h - h * 0.10f)
        canvas.drawRoundRect(bodyRect, 48f, 48f, bodyPaint)
        canvas.drawRoundRect(bodyRect, 48f, 48f, borderPaint)

        val rxBtn = (minOf(w, h) * 0.068f).coerceIn(16f, 34f)
        // Ombros e Gatilhos (topo)
        drawHotBtn(canvas, "L2", w * 0.18f, h * 0.09f, rxBtn * 1.15f, "L2")
        drawHotBtn(canvas, "L1", w * 0.30f, h * 0.15f, rxBtn * 0.95f, "L1")
        drawHotBtn(canvas, "R1", w * 0.70f, h * 0.15f, rxBtn * 0.95f, "R1")
        drawHotBtn(canvas, "R2", w * 0.82f, h * 0.09f, rxBtn * 1.15f, "R2")

        // D-Pad esquerda cima
        val dcx = w * 0.22f
        val dcy = h * 0.42f
        val dStep = rxBtn * 1.35f
        val dR = rxBtn * 0.78f
        drawHotBtn(canvas, "up", dcx, dcy - dStep, dR, "↑")
        drawHotBtn(canvas, "down", dcx, dcy + dStep, dR, "↓")
        drawHotBtn(canvas, "left", dcx - dStep, dcy, dR, "←")
        drawHotBtn(canvas, "right", dcx + dStep, dcy, dR, "→")

        // Botões C1 / C2 centrais + Menu
        drawHotBtn(canvas, "C1", w * 0.41f, h * 0.34f, rxBtn * 0.85f, "C1")
        drawHotBtn(canvas, "Menu", w * 0.50f, h * 0.43f, rxBtn * 0.82f, "PWR")
        drawHotBtn(canvas, "C2", w * 0.59f, h * 0.34f, rxBtn * 0.85f, "C2")

        // ABXY direita cima
        val fcx = w * 0.78f
        val fcy = h * 0.42f
        drawHotBtn(canvas, "Y", fcx, fcy - dStep, dR, "Y")
        drawHotBtn(canvas, "A", fcx, fcy + dStep, dR, "A")
        drawHotBtn(canvas, "X", fcx - dStep, fcy, dR, "X")
        drawHotBtn(canvas, "B", fcx + dStep, fcy, dR, "B")

        // Analógicos (baixo)
        val stickR = (minOf(w, h) * 0.125f).coerceIn(24f, 54f)
        drawStick(canvas, w * 0.34f, h * 0.69f, stickR, liveState.lxRaw, liveState.lyRaw, "L")
        drawStick(canvas, w * 0.66f, h * 0.69f, stickR, liveState.rxRaw, liveState.ryRaw, "R")
    }

    private fun drawHotBtn(canvas: Canvas, key: String, cx: Float, cy: Float, r: Float, label: String) {
        hotspots[key] = Triple(cx, cy, r * 1.25f)
        val pressed = liveState.buttons[key] == true
        val selected = selectedKey == key
        canvas.drawCircle(cx, cy, r, if (pressed) btnActivePaint else btnFillPaint)
        canvas.drawCircle(cx, cy, r, if (selected) btnSelectedStroke else borderPaint)
        textPaint.color = if (pressed) Color.parseColor("#06131F") else Color.WHITE
        val yOff = (textPaint.descent() + textPaint.ascent()) / 2f
        canvas.drawText(label, cx, cy - yOff, textPaint)
    }

    private fun drawStick(canvas: Canvas, cx: Float, cy: Float, radius: Float, rawX: Int, rawY: Int, label: String) {
        canvas.drawCircle(cx, cy, radius, stickBasePaint)
        canvas.drawCircle(cx, cy, radius, borderPaint)
        val nx = ((rawX - 512f) / 511f).coerceIn(-1f, 1f)
        val ny = ((rawY - 512f) / 511f).coerceIn(-1f, 1f)
        val kx = cx + nx * (radius * 0.55f)
        val ky = cy + ny * (radius * 0.55f)
        canvas.drawCircle(kx, ky, radius * 0.42f, stickKnobPaint)
        textPaint.color = Color.parseColor("#06131F")
        val yOff = (textPaint.descent() + textPaint.ascent()) / 2f
        canvas.drawText(label, kx, ky - yOff, textPaint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.action == MotionEvent.ACTION_DOWN) {
            val tx = event.x
            val ty = event.y
            for ((key, triple) in hotspots) {
                if (hypot(tx - triple.first, ty - triple.second) <= triple.third) {
                    selectedKey = key
                    invalidate()
                    onButtonSelected?.invoke(key)
                    return true
                }
            }
        }
        return super.onTouchEvent(event)
    }
}
