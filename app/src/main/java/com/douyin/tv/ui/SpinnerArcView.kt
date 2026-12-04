package com.douyin.tv.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.View

/**
 * 一个轻量的圆环加载动画。
 *
 * 系统 ProgressBar 在电视上默认样式又粗又灰，和深色卡片放一起很突兀；这里直接
 * 画：一条暗色底环 + 一段品牌色圆弧匀速旋转，尺寸由布局决定。
 */
class SpinnerArcView(context: Context, color: Int) : View(context) {

    private val stroke = context.resources.displayMetrics.density * 3.5f

    private val track = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = stroke
        strokeCap = Paint.Cap.ROUND
        this.color = Color.parseColor("#33FFFFFF")
    }

    private val arc = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = stroke
        strokeCap = Paint.Cap.ROUND
        this.color = color
    }

    private val rect = RectF()
    private var angle = -90f
    private var tick: Runnable? = null

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val r = minOf(cx, cy) - stroke
        rect.set(cx - r, cy - r, cx + r, cy + r)
        canvas.drawCircle(cx, cy, r, track)
        canvas.drawArc(rect, angle, 100f, false, arc)
    }

    fun start() {
        if (tick != null) return
        val r = object : Runnable {
            override fun run() {
                angle = (angle + 9f) % 360f
                invalidate()
                postDelayed(this, 16)
            }
        }
        tick = r
        post(r)
    }

    fun stop() {
        tick?.let { removeCallbacks(it) }
        tick = null
    }

    override fun onDetachedFromWindow() {
        stop()
        super.onDetachedFromWindow()
    }
}
