package com.lgmagic.pointer

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View

/**
 * Interactive pointer test pad inside the TV app.
 * Visualizes live mouse hover trail, webOS-style pink ripple on click, and scroll wheel response.
 */
class PointerTestView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private var cursorX = -1f
    private var cursorY = -1f
    private var clickCount = 0
    private var scrollAccumulator = 0f
    private var rippleRadius = 0f
    private var rippleAlpha = 0

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#141926")
        style = Paint.Style.FILL
    }
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#232C42")
        strokeWidth = 1.5f
    }
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#E91E63")
        style = Paint.Style.STROKE
        strokeWidth = 4f
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FF4081")
        style = Paint.Style.FILL
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#B8C4E0")
        textSize = 26f
        textAlign = Paint.Align.CENTER
    }
    private val pointerPath = Path()

    init {
        isClickable = true
        isFocusable = true
    }

    override fun onHoverEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_HOVER_ENTER,
            MotionEvent.ACTION_HOVER_MOVE -> {
                cursorX = event.x
                cursorY = event.y
                invalidate()
                return true
            }
            MotionEvent.ACTION_HOVER_EXIT -> {
                invalidate()
                return true
            }
        }
        return super.onHoverEvent(event)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            cursorX = event.x
            cursorY = event.y
            clickCount++
            rippleRadius = 14f
            rippleAlpha = 230
            invalidate()
            performClick()
            return true
        } else if (event.actionMasked == MotionEvent.ACTION_MOVE) {
            cursorX = event.x
            cursorY = event.y
            invalidate()
            return true
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean {
        return super.performClick()
    }

    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_SCROLL) {
            val vScroll = event.getAxisValue(MotionEvent.AXIS_VSCROLL)
            scrollAccumulator += vScroll
            invalidate()
            return true
        }
        return super.onGenericMotionEvent(event)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()

        canvas.drawRoundRect(0f, 0f, w, h, 20f, 20f, bgPaint)

        // Subtle grid
        val step = 48f
        var x = step
        while (x < w) {
            canvas.drawLine(x, 0f, x, h, gridPaint)
            x += step
        }
        var y = step
        while (y < h) {
            canvas.drawLine(0f, y, w, y, gridPaint)
            y += step
        }

        // Center target crosshair
        val cx = w / 2f
        val cy = h / 2f
        ringPaint.alpha = 90
        canvas.drawCircle(cx, cy, 42f, ringPaint)
        canvas.drawText(
            "พื้นที่ทดสอบเมาส์ • คลิก: $clickCount  |  ล้อเลื่อน: ${"%.0f".format(scrollAccumulator)}",
            cx,
            h - 24f,
            textPaint
        )

        if (cursorX >= 0f && cursorY >= 0f) {
            if (rippleAlpha > 0) {
                ringPaint.alpha = rippleAlpha
                canvas.drawCircle(cursorX, cursorY, rippleRadius, ringPaint)
                rippleRadius += 4.5f
                rippleAlpha = (rippleAlpha - 18).coerceAtLeast(0)
                postInvalidateOnAnimation()
            }

            // Draw webOS-inspired pink teardrop pointer preview
            pointerPath.reset()
            pointerPath.moveTo(cursorX, cursorY)
            pointerPath.lineTo(cursorX + 10f, cursorY + 26f)
            pointerPath.lineTo(cursorX + 24f, cursorY + 14f)
            pointerPath.close()
            canvas.drawPath(pointerPath, dotPaint)
        }
    }
}
