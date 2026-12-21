package com.magicraft.tvshell

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.view.View

/** Transparent overlay that draws a mouse-style pointer. Purely visual: input is handled by MainActivity. */
class CursorView(context: Context) : View(context) {

    var cursorX = 0f
        private set
    var cursorY = 0f
        private set
    var dragging = false
        set(value) {
            if (field != value) { field = value; invalidate() }
        }

    private val density = resources.displayMetrics.density
    private val size = 22f * density

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFFFFFF.toInt(); style = Paint.Style.FILL }
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF000000.toInt(); style = Paint.Style.STROKE; strokeWidth = 2f * density
    }
    private val shadow = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x55000000; style = Paint.Style.FILL }
    private val dragRing = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFE50914.toInt(); style = Paint.Style.STROKE; strokeWidth = 2.5f * density
    }
    private val arrow = Path()

    init {
        isFocusable = false
        isClickable = false
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (oldw == 0 && oldh == 0) {
            cursorX = w / 2f
            cursorY = h / 2f
        } else {
            clamp()
        }
    }

    fun moveTo(x: Float, y: Float) {
        cursorX = x; cursorY = y
        clamp()
        invalidate()
    }

    /** Moves the pointer; returns the overflow beyond the screen edge (used for scrolling). */
    fun moveBy(dx: Float, dy: Float): Pair<Float, Float> {
        val nx = cursorX + dx
        val ny = cursorY + dy
        cursorX = nx
        cursorY = ny
        clamp()
        invalidate()
        return Pair(nx - cursorX, ny - cursorY)
    }

    private fun clamp() {
        cursorX = cursorX.coerceIn(0f, (width - 1).coerceAtLeast(0).toFloat())
        cursorY = cursorY.coerceIn(0f, (height - 1).coerceAtLeast(0).toFloat())
    }

    override fun onDraw(canvas: Canvas) {
        val x = cursorX
        val y = cursorY
        arrow.reset()
        arrow.moveTo(x, y)
        arrow.lineTo(x, y + size)
        arrow.lineTo(x + size * 0.28f, y + size * 0.75f)
        arrow.lineTo(x + size * 0.5f, y + size * 1.15f)
        arrow.lineTo(x + size * 0.66f, y + size * 1.07f)
        arrow.lineTo(x + size * 0.44f, y + size * 0.68f)
        arrow.lineTo(x + size * 0.78f, y + size * 0.68f)
        arrow.close()
        canvas.save()
        canvas.translate(2f * density, 2f * density)
        canvas.drawPath(arrow, shadow)
        canvas.restore()
        canvas.drawPath(arrow, fill)
        canvas.drawPath(arrow, stroke)
        if (dragging) canvas.drawCircle(x, y, 7f * density, dragRing)
    }
}
