package com.douyin.tv.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.View
import kotlin.math.cos
import kotlin.math.sin

/**
 * 轻量线性图标：全部用 Canvas 路径绘制，不引入任何图片资源。
 * 24 单位网格，尺寸由 View 大小决定，描边粗细随尺寸缩放。
 */
class GlyphView(context: Context, glyph: String) : View(context) {

    var glyph: String = glyph
        set(value) {
            field = value
            invalidate()
        }

    var tint: Int = Color.WHITE
        set(value) {
            field = value
            invalidate()
        }

    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

    init {
        setWillNotDraw(false)
    }

    override fun onDraw(canvas: Canvas) {
        val size = minOf(width, height).toFloat()
        if (size <= 0f) return
        val u = size / 24f
        stroke.strokeWidth = 1.9f * u
        stroke.color = tint
        fill.color = tint
        canvas.save()
        canvas.translate((width - size) / 2f, (height - size) / 2f)

        fun line(x1: Float, y1: Float, x2: Float, y2: Float) =
            canvas.drawLine(x1 * u, y1 * u, x2 * u, y2 * u, stroke)

        fun circle(cx: Float, cy: Float, r: Float, filled: Boolean = false) {
            val p = if (filled) fill else stroke
            canvas.drawCircle(cx * u, cy * u, r * u, p)
        }

        fun arc(l: Float, t: Float, r: Float, b: Float, start: Float, sweep: Float) =
            canvas.drawArc(RectF(l * u, t * u, r * u, b * u), start, sweep, false, stroke)

        fun roundRect(l: Float, t: Float, r: Float, b: Float, rad: Float, filled: Boolean = false) {
            val p = if (filled) fill else stroke
            canvas.drawRoundRect(RectF(l * u, t * u, r * u, b * u), rad * u, rad * u, p)
        }

        fun triangle(x1: Float, y1: Float, x2: Float, y2: Float, x3: Float, y3: Float) {
            val path = Path().apply {
                moveTo(x1 * u, y1 * u)
                lineTo(x2 * u, y2 * u)
                lineTo(x3 * u, y3 * u)
                close()
            }
            canvas.drawPath(path, fill)
        }

        when (glyph) {
            "play" -> triangle(8f, 5f, 19f, 12f, 8f, 19f)
            "pause" -> {
                roundRect(7f, 5f, 10.4f, 19f, 1.4f, true)
                roundRect(13.6f, 5f, 17f, 19f, 1.4f, true)
            }
            "star" -> {
                val path = Path()
                for (i in 0 until 10) {
                    val radius = if (i % 2 == 0) 8.6f else 3.9f
                    val angle = Math.toRadians((-90 + i * 36).toDouble())
                    val x = (12 + radius * cos(angle)).toFloat()
                    val y = (12 + radius * sin(angle)).toFloat()
                    if (i == 0) path.moveTo(x * u, y * u) else path.lineTo(x * u, y * u)
                }
                path.close()
                canvas.drawPath(path, fill)
            }
            "compass" -> {
                circle(12f, 12f, 9f)
                triangle(12f, 6.5f, 15.5f, 14.5f, 12f, 17.5f)
                triangle(12f, 17.5f, 8.5f, 9.5f, 12f, 6.5f)
            }
            "film" -> {
                roundRect(3f, 5f, 21f, 19f, 2f)
                line(8.2f, 5f, 8.2f, 19f)
                line(15.8f, 5f, 15.8f, 19f)
                line(3f, 9f, 8.2f, 9f)
                line(15.8f, 15f, 21f, 15f)
            }
            "playbox" -> {
                roundRect(3f, 5f, 21f, 19f, 2.5f)
                triangle(10f, 8.6f, 16.4f, 12f, 10f, 15.4f)
            }
            "plus" -> {
                circle(12f, 12f, 8.7f)
                line(12f, 7.8f, 12f, 16.2f)
                line(7.8f, 12f, 16.2f, 12f)
            }
            "friends" -> {
                circle(9f, 9f, 3.1f)
                circle(16.6f, 10.2f, 2.5f)
                arc(3.6f, 13.2f, 14.4f, 21.4f, 200f, 140f)
                arc(13.2f, 14f, 21.4f, 21f, 205f, 130f)
            }
            "person" -> {
                circle(12f, 8.2f, 3.4f)
                arc(5f, 12.5f, 19f, 22.5f, 195f, 150f)
            }
            "search" -> {
                circle(10.6f, 10.6f, 6.4f)
                line(15.3f, 15.3f, 20.2f, 20.2f)
            }
            "settings" -> {
                circle(12f, 12f, 3.4f)
                for (i in 0 until 8) {
                    val a = Math.toRadians((i * 45).toDouble())
                    line(
                        (12 + 6.4f * cos(a)).toFloat(),
                        (12 + 6.4f * sin(a)).toFloat(),
                        (12 + 9.2f * cos(a)).toFloat(),
                        (12 + 9.2f * sin(a)).toFloat()
                    )
                }
            }
            "prev" -> {
                line(5.8f, 6f, 5.8f, 18f)
                triangle(18f, 6f, 9f, 12f, 18f, 18f)
            }
            "next" -> {
                triangle(6f, 6f, 15f, 12f, 6f, 18f)
                line(18.2f, 6f, 18.2f, 18f)
            }
            "list" -> {
                line(8.5f, 7f, 19.5f, 7f)
                line(8.5f, 12f, 19.5f, 12f)
                line(8.5f, 17f, 19.5f, 17f)
                circle(5.2f, 7f, 1.1f, true)
                circle(5.2f, 12f, 1.1f, true)
                circle(5.2f, 17f, 1.1f, true)
            }
            "speed" -> {
                circle(12f, 12f, 8.5f)
                line(12f, 12f, 12f, 6.8f)
                line(12f, 12f, 16.2f, 14.4f)
            }
            "hd" -> {
                roundRect(3f, 5.8f, 21f, 18.2f, 2.2f)
                fill.textAlign = Paint.Align.CENTER
                fill.textSize = 7.2f * u
                fill.isFakeBoldText = true
                canvas.drawText("HD", 12f * u, 14.6f * u, fill)
            }
            "aspect" -> {
                roundRect(4f, 6f, 20f, 18f, 2f)
                line(7.4f, 12f, 16.6f, 12f)
                line(7.4f, 12f, 9.6f, 9.8f)
                line(7.4f, 12f, 9.6f, 14.2f)
                line(16.6f, 12f, 14.4f, 9.8f)
                line(16.6f, 12f, 14.4f, 14.2f)
            }
            "loop" -> {
                arc(4.5f, 4.5f, 19.5f, 19.5f, 40f, 285f)
                line(17.6f, 3.6f, 20.9f, 4.4f)
                line(20.9f, 4.4f, 20.1f, 7.7f)
            }
            "mode" -> {
                roundRect(7f, 3.4f, 17f, 20.6f, 2.2f)
                line(10.6f, 17.6f, 13.4f, 17.6f)
            }
            else -> circle(12f, 12f, 8.5f)
        }
        canvas.restore()
    }
}
