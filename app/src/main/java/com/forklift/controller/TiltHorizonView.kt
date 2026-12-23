package com.forklift.controller

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View
import kotlin.math.min

class TiltHorizonView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private var normPitch = 0f // -1..+1 (forward positive)
    private var normRoll = 0f  // -1..+1 (right positive)
    private var engaged = false

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#05080F")
    }
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.parseColor("#475569")
        strokeWidth = 3f
    }
    private val deadbandPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.parseColor("#334155")
        strokeWidth = 2f
    }
    private val crossPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#253247")
        strokeWidth = 2f
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val dotStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.WHITE
        strokeWidth = 3f
    }

    fun updateTilt(pitchNorm: Float, rollNorm: Float, isEngaged: Boolean) {
        normPitch = pitchNorm.coerceIn(-1f, 1f)
        normRoll = rollNorm.coerceIn(-1f, 1f)
        engaged = isEngaged
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f
        val cy = height / 2f
        val radius = min(width, height) * 0.44f

        canvas.drawCircle(cx, cy, radius, bgPaint)
        canvas.drawCircle(cx, cy, radius, ringPaint)
        canvas.drawCircle(cx, cy, radius * 0.22f, deadbandPaint)
        canvas.drawLine(cx - radius, cy, cx + radius, cy, crossPaint)
        canvas.drawLine(cx, cy - radius, cx, cy + radius, crossPaint)

        val dotR = radius * 0.17f
        val travel = radius - dotR - 4f
        val dx = cx + normRoll * travel
        val dy = cy - normPitch * travel

        dotPaint.color = if (engaged) Color.parseColor("#22C55E") else Color.parseColor("#38BDF8")
        canvas.drawCircle(dx, dy, dotR, dotPaint)
        canvas.drawCircle(dx, dy, dotR, dotStroke)
    }
}
