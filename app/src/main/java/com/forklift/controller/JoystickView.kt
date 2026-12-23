package com.forklift.controller

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import kotlin.math.hypot
import kotlin.math.min

class JoystickView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    var onMoveListener: ((throttle: Float, steer: Float) -> Unit)? = null

    private var centerX = 0f
    private var centerY = 0f
    private var baseRadius = 100f
    private var knobRadius = 36f
    private var knobX = 0f
    private var knobY = 0f
    private var activePointerId = MotionEvent.INVALID_POINTER_ID

    private val baseFillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.parseColor("#334155")
        strokeWidth = 3f
    }
    private val innerRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.parseColor("#1E293B")
        strokeWidth = 2f
    }
    private val crossPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#334155")
        strokeWidth = 2f
    }
    private val vectorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#38BDF8")
        strokeWidth = 6f
        strokeCap = Paint.Cap.ROUND
    }
    private val knobPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val knobBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.parseColor("#E0F2FE")
        strokeWidth = 4f
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#64748B")
        textSize = 22f
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        centerX = w / 2f
        centerY = h / 2f
        val minDim = min(w, h).toFloat()
        baseRadius = minDim * 0.43f
        knobRadius = baseRadius * 0.30f
        knobX = centerX
        knobY = centerY

        baseFillPaint.shader = RadialGradient(
            centerX, centerY, baseRadius,
            Color.parseColor("#1E293B"),
            Color.parseColor("#05080F"),
            Shader.TileMode.CLAMP
        )
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        // Outer base
        canvas.drawCircle(centerX, centerY, baseRadius, baseFillPaint)
        canvas.drawCircle(centerX, centerY, baseRadius, ringPaint)
        canvas.drawCircle(centerX, centerY, baseRadius * 0.55f, innerRingPaint)

        // Crosshairs
        canvas.drawLine(centerX - baseRadius * 0.85f, centerY, centerX + baseRadius * 0.85f, centerY, crossPaint)
        canvas.drawLine(centerX, centerY - baseRadius * 0.85f, centerX, centerY + baseRadius * 0.85f, crossPaint)

        // Direction markers
        canvas.drawText("FWD", centerX, centerY - baseRadius * 0.68f, labelPaint)
        canvas.drawText("REV", centerX, centerY + baseRadius * 0.80f, labelPaint)
        canvas.drawText("L", centerX - baseRadius * 0.76f, centerY + 8f, labelPaint)
        canvas.drawText("R", centerX + baseRadius * 0.76f, centerY + 8f, labelPaint)

        // Vector line from center to knob
        if (hypot((knobX - centerX).toDouble(), (knobY - centerY).toDouble()) > 4.0) {
            canvas.drawLine(centerX, centerY, knobX, knobY, vectorPaint)
        }

        // Glowing knob
        knobPaint.shader = RadialGradient(
            knobX - knobRadius * 0.25f, knobY - knobRadius * 0.25f, knobRadius * 1.2f,
            Color.parseColor("#7DD3FC"),
            Color.parseColor("#0284C7"),
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(knobX, knobY, knobRadius, knobPaint)
        canvas.drawCircle(knobX, knobY, knobRadius, knobBorderPaint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                activePointerId = event.getPointerId(0)
                parent?.requestDisallowInterceptTouchEvent(true)
                updateKnob(event.x, event.y)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val idx = event.findPointerIndex(activePointerId)
                if (idx != -1) {
                    updateKnob(event.getX(idx), event.getY(idx))
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                resetCenter()
                return true
            }
            MotionEvent.ACTION_POINTER_UP -> {
                val ptrIndex = event.actionIndex
                if (event.getPointerId(ptrIndex) == activePointerId) {
                    resetCenter()
                }
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun updateKnob(touchX: Float, touchY: Float) {
        val maxDist = (baseRadius - knobRadius * 0.7f).coerceAtLeast(1f)
        var dx = touchX - centerX
        var dy = touchY - centerY
        val dist = hypot(dx.toDouble(), dy.toDouble()).toFloat()
        if (dist > maxDist) {
            dx = (dx / dist) * maxDist
            dy = (dy / dist) * maxDist
        }
        knobX = centerX + dx
        knobY = centerY + dy
        invalidate()

        val steer = (dx / maxDist).coerceIn(-1f, 1f)
        val throttle = (-dy / maxDist).coerceIn(-1f, 1f)
        onMoveListener?.invoke(throttle, steer)
    }

    fun resetCenter() {
        activePointerId = MotionEvent.INVALID_POINTER_ID
        knobX = centerX
        knobY = centerY
        invalidate()
        onMoveListener?.invoke(0f, 0f)
    }
}
