package dev.carbridge.demo

import android.content.res.AssetManager
import app.ft.projection.VideoPlan
import java.util.zip.ZipInputStream

/** Prepared IDR slices for phones whose Surface encoder rejects the test canvas. */
internal class AvcPattern(assets: AssetManager, height: Int, private val standby: Boolean) {
    private val kind = if (standby) "standby" else "grid"
    private val parts = buildMap {
        ZipInputStream(assets.open("patterns/$kind-$height.cbg").buffered()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                put(entry.name, zip.readBytes())
            }
        }
    }
    val config = parts.getValue("config")
    private var parity = 0

    fun frame(report: TouchReport, cue: TestCue, progress: Float): ByteArray {
        // All slices of a picture must have the same idr_pic_id; alternate it between frames.
        val prefix = "${parity}/"
        parity = parity xor 1
        if (standby) return parts.getValue(prefix + "standby")
        val slices = ArrayList<ByteArray>(5)
        slices.add(parts.getValue("${prefix}${cue.name}-${report.completed}"))
        for (row in 0..2) {
            val mask = (report.mask ushr (row * 3)) and 7
            val local = report.pressed - 1 - row * 3
            val key = if (local in 0..2) {
                "press-${report.pressed}-${mask and (1 shl local).inv()}"
            } else "row-$row-$mask"
            slices.add(parts.getValue(prefix + key))
        }
        val bar = (progress * 32).toInt().coerceIn(0, 31)
        slices.add(parts.getValue("${prefix}bar-$bar"))
        val data = ByteArray(slices.sumOf { it.size })
        var pos = 0
        for (part in slices) {
            part.copyInto(data, pos)
            pos += part.size
        }
        return data
    }

    companion object {
        fun supports(plan: VideoPlan) = (plan.streamWidth == 1920 && plan.streamHeight == 1080) ||
            (plan.streamWidth == 1280 && plan.streamHeight == 720)
    }
}
