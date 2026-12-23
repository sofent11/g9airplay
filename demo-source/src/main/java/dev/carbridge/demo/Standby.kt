package dev.carbridge.demo

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.graphics.Typeface
import kotlin.math.min

/** Identical artwork for the prepared IDRs and negotiated non-standard surfaces. */
internal object Standby {
    fun draw(canvas: Canvas) {
        val unit = min(canvas.width / 1280f, canvas.height / 720f)
        canvas.save()
        canvas.translate(canvas.width * .5f, canvas.height * .5f)
        canvas.scale(unit, unit)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        paint.shader = RadialGradient(0f, -150f, 560f, 0xff14394b.toInt(), 0xff08121c.toInt(), Shader.TileMode.CLAMP)
        canvas.drawPaint(paint)
        paint.shader = null

        // Phone, link and car. Nothing on this screen is a touch target.
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 6f
        paint.strokeCap = Paint.Cap.ROUND
        paint.color = 0xff54e3ca.toInt()
        canvas.drawRoundRect(-118f, -163f, -67f, -77f, 10f, 10f, paint)
        canvas.drawLine(-99f, -88f, -86f, -88f, paint)
        for (x in listOf(-40f, -20f, 0f)) canvas.drawCircle(x, -120f, 1.5f, paint)
        canvas.drawRoundRect(26f, -126f, 120f, -88f, 11f, 11f, paint)
        canvas.drawLine(36f, -126f, 46f, -151f, paint)
        canvas.drawLine(46f, -151f, 100f, -151f, paint)
        canvas.drawLine(100f, -151f, 110f, -126f, paint)
        for (x in listOf(40f, 98f)) {
            canvas.drawLine(x, -110f, x + 8f, -110f, paint)
            canvas.drawLine(x + 4f, -88f, x + 4f, -80f, paint)
        }
        paint.style = Paint.Style.FILL
        paint.textAlign = Paint.Align.CENTER
        paint.color = Color.WHITE
        paint.typeface = Typeface.DEFAULT_BOLD
        paint.textSize = 54f
        canvas.drawText("等待接入 iPhone", 0f, 21f, paint)
        paint.typeface = Typeface.DEFAULT
        paint.color = 0xffb4c7d6.toInt()
        paint.textSize = 30f
        canvas.drawText("用 USB 线连接两部手机，在 CarBridge 中接入 CarPlay", 0f, 88f, paint)
        paint.color = 0xff69dcca.toInt()
        paint.textSize = 24f
        canvas.drawText("CarBridge", 0f, 238f, paint)
        canvas.restore()
    }
}
