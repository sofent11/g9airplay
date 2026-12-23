package dev.carbridge.demo

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Test
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Developer asset generator used by scripts/build-patterns.py. No phone or vehicle data. */
class PatternArtwork {
    @Test fun exportStandby() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        ZipOutputStream(File(context.cacheDir, "standby.zip").outputStream().buffered()).use { out ->
            for (height in listOf(720, 1080)) {
                val page = Bitmap.createBitmap(height * 16 / 9, height, Bitmap.Config.ARGB_8888)
                Standby.draw(Canvas(page))
                out.putNextEntry(ZipEntry("$height/standby.png"))
                check(page.compress(Bitmap.CompressFormat.PNG, 100, out))
                out.closeEntry()
            }
        }
    }

    @Test fun export() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        ZipOutputStream(File(context.cacheDir, "patterns.zip").outputStream().buffered()).use { out ->
            out.setLevel(0)
            for (height in listOf(720, 1080)) {
                val grid = Grid(height * 16 / 9, height, compatible = true)
                val page = Bitmap.createBitmap(grid.width, height, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(page)
                fun write(name: String, cue: TestCue, state: TouchReport, progress: Float = 0f) {
                    val calibration = cue !in setOf(TestCue.TONE, TestCue.PULSE, TestCue.QUIET)
                    TestPattern(calibration).draw(canvas, grid, state, 0L, cue, progress)
                    out.putNextEntry(ZipEntry("$height/$name.png"))
                    check(page.compress(Bitmap.CompressFormat.PNG, 100, out))
                    out.closeEntry()
                }
                for (cue in TestCue.entries) for (count in 0..9) {
                    write("${cue.name}-$count", cue, TouchReport(mask = (1 shl count) - 1))
                }
                for (mask in 0..7) {
                    // All three rows can share an artwork page if no cell is pressed.
                    val state = mask or (mask shl 3) or (mask shl 6)
                    write("rows-$mask", TestCue.STEREO, TouchReport(mask = state))
                    for (cell in 1..9) {
                        val bit = (cell - 1) % 3
                        if (mask and (1 shl bit) == 0) {
                            write("press-$cell-$mask", TestCue.STEREO, TouchReport(mask = state, pressed = cell))
                        }
                    }
                }
                for (step in 0..31) write("bar-$step", TestCue.STEREO, TouchReport(), step / 32f)
                page.recycle()
            }
        }
    }
}
