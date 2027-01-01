package com.glass.recorder

import android.content.Context
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.widget.TextView

fun Context.dp(v: Int) = (v * resources.displayMetrics.density).toInt()

fun Context.glass(radius: Int = 24, fill: Int = 0x14FFFFFF) = GradientDrawable().apply {
    setColor(fill)
    cornerRadius = dp(radius).toFloat()
    setStroke(dp(1), 0x40FFFFFF)
}

fun Context.label(s: String, size: Float = 14f, color: Int = Color.WHITE) = TextView(this).apply {
    text = s; textSize = size; setTextColor(color); gravity = Gravity.CENTER
}

fun Context.chip(s: String, click: (TextView) -> Unit) = label(s, 13f).apply {
    background = glass(18)
    setPadding(dp(14), dp(10), dp(14), dp(10))
    setOnClickListener { click(this) }
}

/** خلفية داكنة مع هالات ضوئية ناعمة تُظهر شفافية الزجاج */
class Glow(c: Context) : View(c) {
    private val p = Paint()
    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(0xFF070B14.toInt())
        spot(canvas, .1f, .15f, 0x665B6CFF)
        spot(canvas, .95f, .4f, 0x55B14DFF)
        spot(canvas, .2f, .85f, 0x4419D3C5)
    }
    private fun spot(c: Canvas, x: Float, y: Float, color: Int) {
        val r = width * .8f
        p.shader = RadialGradient(width * x, height * y, r, color, 0, Shader.TileMode.CLAMP)
        c.drawCircle(width * x, height * y, r, p)
    }
}
