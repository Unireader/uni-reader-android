package com.xvan.unireader.shared

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.os.SystemClock
import android.view.View

/**
 * 笔侧键长按的倒计时环（2026-11-30 用户要「类似落笔长按那样」）：画法同 [PadOverlays.drawPressRing]
 * （轨道 + 从正上方顺时针走的进度），走满 = 长按成立、宿主弹选择窗。
 * 盖在整个阅读界面最上层，**不吃触摸**；位置 = 笔悬停的位置（笔不在悬停范围就画在界面正中）。
 */
class HoldRingView(c: Context) : View(c) {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()
    private var t0 = 0L
    private var delay = 0L
    private var total = 0L
    private var cx = Float.NaN
    private var cy = Float.NaN
    private var running = false

    init {
        isClickable = false
        isFocusable = false
    }

    override fun onTouchEvent(event: android.view.MotionEvent?): Boolean = false

    /** 开始倒计时：[downTime] 按下时刻（uptime），走满 [totalMs]；前 [delayMs] 不显示（短按不闪一下环）。x/y 为本视图坐标，NaN = 正中 */
    fun start(x: Float, y: Float, downTime: Long, delayMs: Long, totalMs: Long) {
        cx = x; cy = y
        t0 = downTime; delay = delayMs; total = totalMs
        running = true
        postInvalidateOnAnimation()
    }

    fun stop() {
        if (!running) return
        running = false
        invalidate()
    }

    override fun onDraw(c: Canvas) {
        if (!running) return
        val el = SystemClock.uptimeMillis() - t0
        val span = (total - delay).coerceAtLeast(1L)
        val prog = ((el - delay).toFloat() / span).coerceIn(0f, 1f)
        if (prog > 0.001f) {
            val d = resources.displayMetrics.density
            val x = if (cx.isNaN()) width / 2f else cx
            val y = if (cy.isNaN()) height / 2f else cy
            val r = PadConst.PR.D * d / 2f
            p.style = Paint.Style.STROKE
            p.strokeWidth = PadConst.PR.LW * d
            p.strokeCap = Paint.Cap.ROUND
            p.color = Color.argb(64, 128, 128, 128)        // 轨道（深浅底上都看得见）
            c.drawCircle(x, y, r, p)
            p.color = Color.argb(255, 88, 166, 255)        // 进度（同落笔长按的环）
            rect.set(x - r, y - r, x + r, y + r)
            c.drawArc(rect, -90f, prog * 360f, false, p)
        }
        if (prog < 1f) postInvalidateOnAnimation()
    }
}
