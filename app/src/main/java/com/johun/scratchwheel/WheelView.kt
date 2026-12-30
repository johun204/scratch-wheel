package com.johun.scratchwheel

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.SweepGradient
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import kotlin.math.hypot
import kotlin.math.min

/** 돌아가는 디스크. 판을 잡고 돌리면 긁고, 가운데를 누르면 재생/일시정지한다. */
@SuppressLint("ViewConstructor")
class WheelView(context: Context) : View(context) {
    private val service get() = ScratchService.instance
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val shine = Paint(Paint.ANTI_ALIAS_FLAG)
    private val haptics = Haptics(context)
    private var cx = 0f
    private var cy = 0f
    private var radius = 0f

    private var angle = 0.0 // 도
    private var lastFrame = 0L
    private var lastX = 0f
    private var lastY = 0f
    private var turned = 0.0 // 잡은 뒤로 돌린 각도
    private var holding = false

    init {
        contentDescription = "스크래치 휠. 가운데를 누르면 재생 또는 일시정지"
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        cx = w / 2f
        cy = h / 2f
        radius = min(w, h) * 0.47f
        val dark = Color.rgb(38, 38, 38)
        val light = Color.rgb(92, 92, 92)
        shine.shader = SweepGradient(cx, cy, intArrayOf(dark, light, dark, dark, light, dark, dark), null)
    }

    override fun onDraw(canvas: Canvas) {
        val now = System.nanoTime()
        if (service?.spinning == true) angle += (now - lastFrame) / 1e9 * 360 / ScratchService.SEC_PER_TURN
        lastFrame = now

        // 빛 반사는 판이 돌아도 제자리에 있다
        canvas.drawCircle(cx, cy, radius, shine)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = radius * 0.004f
        paint.color = Color.argb(60, 0, 0, 0)
        for (i in 0..12) canvas.drawCircle(cx, cy, radius * (0.42f + i * 0.045f), paint)

        canvas.save()
        canvas.rotate((angle % 360).toFloat(), cx, cy)
        paint.style = Paint.Style.FILL
        paint.color = Color.rgb(255, 90, 31)
        canvas.drawRoundRect(cx - radius * 0.018f, cy - radius * 0.94f, cx + radius * 0.018f, cy - radius * 0.5f, 9f, 9f, paint)
        paint.color = Color.rgb(217, 217, 214)
        canvas.drawCircle(cx, cy, radius * HUB, paint)
        paint.color = Color.rgb(150, 150, 146)
        for (i in 0 until 3) {
            canvas.drawCircle(cx, cy - radius * 0.24f, radius * 0.028f, paint)
            canvas.rotate(120f, cx, cy)
        }
        canvas.restore()
        paint.color = Color.rgb(38, 38, 38)
        canvas.drawCircle(cx, cy, radius * 0.05f, paint)
        postInvalidateOnAnimation()
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        val x = e.x - cx
        val y = e.y - cy
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val s = service ?: return false
                val r = hypot(x, y)
                if (r > radius) return false
                performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                if (r < radius * HUB) {
                    s.togglePlay()
                    return false
                }
                requestUnbufferedDispatch(e) // 화면 주기를 기다리지 않고 바로 받아야 소리가 손을 따라온다
                parent.requestDisallowInterceptTouchEvent(true)
                lastX = x
                lastY = y
                turned = 0.0
                holding = true
                haptics.grab(e.eventTimeNanos / 1e9)
                s.grab()
            }
            MotionEvent.ACTION_MOVE -> if (holding) {
                for (i in 0 until e.historySize) {
                    turn(e.getHistoricalEventTimeNanos(i), e.getHistoricalX(i) - cx, e.getHistoricalY(i) - cy)
                }
                turn(e.eventTimeNanos, x, y)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> if (holding) {
                holding = false
                service?.release()
            }
        }
        return true
    }

    private fun turn(nanos: Long, x: Float, y: Float) {
        // 중심 가까이에서는 손이 조금만 움직여도 각도가 크게 튀므로, 판 절반 안쪽은 절반 지점에 있는 것으로 친다
        val r2 = maxOf(hypot(lastX, lastY) * hypot(x, y), radius * radius / 4)
        val step = Math.toDegrees(((lastX * y - lastY * x) / r2).toDouble())
        lastX = x
        lastY = y
        turned += step
        angle += step
        service?.drag(nanos / 1e9, turned / 360)
        haptics.move(nanos / 1e9, step)
    }

    private companion object {
        const val HUB = 0.34f
    }
}
