package dev.carbridge.demo

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface

internal enum class TestCue(val title: String, val lit: Boolean = false) {
    LEFT("左声道"), RIGHT("右声道"), STEREO("双声道媒体"), GUIDANCE("导航 · 压低媒体"),
    RESTORE("媒体恢复"), SYNC("闪光同步"), FLASH("闪光同步", true),
    MUTED("静音"), MUTED_FLASH("静音", true), TONE("660 Hz"), PULSE("660 Hz", true), QUIET("静音")
}

/** The Surface and the prepared AVC fallback share the same clock and artwork. */
internal class TestPattern(private val calibrate: Boolean) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.DEFAULT_BOLD }

    fun cue(ms: Long, tone: Boolean) = when {
        calibrate -> Calibration.cue(ms, tone)
        !tone -> TestCue.QUIET
        ms % TestSignal.PERIOD_MS < TestSignal.PULSE_MS -> TestCue.PULSE
        else -> TestCue.TONE
    }

    fun progress(ms: Long): Float {
        val period = if (calibrate) Calibration.PERIOD else TestSignal.PERIOD_MS
        return ms % period / period.toFloat()
    }

    fun draw(c: Canvas, grid: Grid, report: TouchReport, frame: Long, cue: TestCue, progress: Float) {
        val h = grid.height.toFloat()
        val w = grid.width.toFloat()
        c.save()
        c.scale(c.width / w, c.height / h)
        c.drawColor(0xff071522.toInt())
        val size = minOf(h * .052f, w * .029f)
        val middle = grid.top / 2f
        paint.textAlign = Paint.Align.LEFT
        paint.textSize = size
        paint.color = 0xfff2f7fd.toInt()
        c.drawText(if (grid.compatible) "G9   /   兼容" else "G9   /   #$frame", grid.left.toFloat(), middle + size * .35f, paint)
        paint.textAlign = Paint.Align.RIGHT
        c.drawText("触控  ${report.completed} / 9", w - grid.left, middle + size * .35f, paint)
        paint.textAlign = Paint.Align.CENTER
        paint.textSize = size * .8f
        if (calibrate) {
            val flash = cue.lit
            paint.color = if (flash) 0xffffcb63.toInt() else 0xff193449.toInt()
            c.drawRoundRect(w * .30f, h * .025f, w * .70f, h * .125f, size * .33f, size * .33f, paint)
            paint.color = if (flash) 0xff071522.toInt() else 0xff5becca.toInt()
            c.drawText(cue.title, w / 2, middle + size * .3f, paint)
        } else {
            val pulse = cue.lit
            paint.color = if (pulse) 0xffffcb63.toInt() else 0xff8caac1.toInt()
            c.drawCircle(w / 2 - size * 2.1f, middle, if (pulse) size * .45f else size * .19f, paint)
            c.drawText(cue.title, w / 2 + size * .25f, middle + size * .3f, paint)
        }
        val gap = grid.inset.toFloat()
        val r = h * .021f
        val digit = minOf(grid.cellHeight * .52f, grid.cellWidth * .44f)
        for (cell in 1..9) {
            val x = grid.x(cell).toFloat()
            val y = grid.y(cell).toFloat()
            val active = report.pressed == cell
            paint.color = when {
                active -> 0xffffcb63
                report.passed(cell) -> 0xff1ed6ae
                else -> 0xff193449
            }.toInt()
            c.drawRoundRect(x + gap, y + gap, x + grid.cellWidth - gap, y + grid.cellHeight - gap, r, r, paint)
            paint.color = if (active || report.passed(cell)) 0xff071522.toInt() else 0xfff2f7fd.toInt()
            paint.textSize = digit
            c.drawText(cell.toString(), x + grid.cellWidth / 2f, y + grid.cellHeight / 2f + digit * .35f, paint)
        }
        // A moving indicator remains visible even if the counter is hard to read.
        paint.color = 0xff1ed6ae.toInt()
        c.drawRect(0f, h - r * .5f, w * progress, h, paint)
        c.restore()
    }
}
