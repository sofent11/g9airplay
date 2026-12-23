package dev.carbridge.demo

import android.content.res.AssetManager
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import dev.carbridge.core.SpeakerTest
import dev.carbridge.core.SpeakerTrial
import java.util.concurrent.atomic.AtomicBoolean

/** One deliberate sweep. Silent frames keep the negotiated format alive before and after the test. */
class SpeakerSweep(val trial: SpeakerTrial) {
    val test get() = trial.test
    private enum class Speaker(val title: String, val x: Float, val y: Float) {
        FL("左前", -.72f, -.74f), FR("右前", .72f, -.74f), C("中置", 0f, -.87f),
        LFE("低频", 0f, .18f), SL("左侧", -.88f, 0f), SR("右侧", .88f, 0f),
        BL("左后", -.72f, .74f), BR("右后", .72f, .74f), BC("正后", 0f, .84f),
        LS("左环绕", -.72f, .74f), RS("右环绕", .72f, .74f),
    }
    private val order = when (test) {
        SpeakerTest.AAC_20 -> listOf(Speaker.FL, Speaker.FR)
        SpeakerTest.AAC_40 -> listOf(Speaker.FL, Speaker.FR, Speaker.C, Speaker.BC)
        SpeakerTest.AC3_40 -> listOf(Speaker.FL, Speaker.FR, Speaker.LS, Speaker.RS)
        SpeakerTest.AAC_51, SpeakerTest.AC3_51 ->
            listOf(Speaker.FL, Speaker.FR, Speaker.C, Speaker.LFE, Speaker.LS, Speaker.RS)
        SpeakerTest.AAC_71 ->
            listOf(Speaker.FL, Speaker.FR, Speaker.C, Speaker.LFE, Speaker.SL, Speaker.SR, Speaker.BL, Speaker.BR)
    }
    private val requested = AtomicBoolean(false)
    @Volatile private var slot = IDLE
    @Volatile var rounds = 0
        private set
    val sequence get() = order.joinToString(" → ") { it.title }
    val running get() = requested.get() || (slot != IDLE && slot != FINISHED)
    val canRate get() = slot == FINISHED && !requested.get()
    val cue: String get() = when (val index = slot) {
        IDLE -> "点手机上的「播放一轮」"
        PREPARE -> "准备试听"
        FINISHED -> "本轮结束，请在手机记录听感"
        else -> "${index + 1} / ${order.size}   ${order[index].title}"
    }

    fun start() { requested.set(true) }
    internal fun stop() {
        requested.set(false)
        slot = IDLE
    }

    internal inner class Track(assets: AssetManager) {
        private val frames = load(assets)
        private var start = -1L
        val period get() = test.samples * 1_000_000_000L / 48_000

        fun frame(block: Long, enabled: Boolean): ByteArray {
            if (!enabled) {
                stop()
                start = -1
            } else if (requested.getAndSet(false)) start = block
            if (start < 0) return frames.first()
            val index = (block - start).toInt()
            val sample = index * test.samples
            val offset = sample - SLOT / 2
            if (offset >= order.size * SLOT) {
                slot = FINISHED
                rounds++
                start = -1
                return frames.first()
            }
            slot = if (offset < 0) PREPARE else offset / SLOT
            return frames[index]
        }
    }

    private fun load(assets: AssetManager): List<ByteArray> {
        val ext = if (test.isAc3) "ac3" else "aac"
        val bytes = assets.open("speakers/${test.name}.$ext").use { it.readBytes() }
        val frames = ArrayList<ByteArray>()
        var at = 0
        while (at < bytes.size) {
            fun octet(i: Int) = bytes[at + i].toInt() and 255
            val size = if (test.isAc3) {
                // Bundled tracks are 448 kbps, 48 kHz, 1536 samples per AC-3 frame.
                require(octet(0) == 11 && octet(1) == 119 && octet(4) in 30..31)
                1792
            } else {
                require(octet(0) == 255 && (octet(1) and 0xf7) == 0xf1 && octet(2) shr 2 == 19)
                require(((octet(2) and 1) shl 2 or (octet(3) shr 6)) == test.adtsConfiguration)
                ((octet(3) and 3) shl 11) or (octet(4) shl 3) or (octet(5) shr 5)
            }
            require(size in 7..8184 && at + size <= bytes.size)
            frames.add(bytes.copyOfRange(at, at + size))
            at += size
        }
        require(frames.size * test.samples >= SLOT * (order.size + 1))
        return frames
    }

    private val brush by lazy { Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.DEFAULT_BOLD } }

    /** Driver's perspective. LFE is an effects channel, not a physical loudspeaker location. */
    internal fun draw(canvas: Canvas, enabled: Boolean) {
        val w = canvas.width.toFloat()
        val h = canvas.height.toFloat()
        val unit = minOf(w / 16, h / 9)
        val cx = w * .70f
        val cy = h * .50f
        val index = slot
        val selected = order.getOrNull(index).takeIf { enabled }
        val ink = 0xff091924.toInt()
        val mint = 0xff60e6c8.toInt()
        val white = 0xfff2f8fc.toInt()
        val dim = 0xffa4bdd0.toInt()
        canvas.drawColor(ink)
        val p = brush
        p.textAlign = Paint.Align.LEFT
        fun title(text: String, baseline: Float, size: Float, color: Int) {
            p.textSize = unit * size
            p.color = color
            canvas.drawText(text, w * .065f, h * baseline, p)
        }
        val heading = if (trial.wfdOnly) "声道试听  ·  不发方法 8" else "声道试听"
        title("G9    /    $heading", .19f, .36f, mint)
        title(test.label + if (test.isAc3) "" else "  ·  ${trial.framing.code}", .34f, .57f, white)
        title(if (!enabled) "静音" else selected?.title ?: when (index) {
            FINISHED -> "本轮结束"
            PREPARE -> "准备试听"
            else -> "等待播放"
        }, .57f, 1.08f, mint)
        title(if (selected != null) "第 ${index + 1} 个，共 ${order.size} 个声道" else "请在手机上操作", .71f, .36f, white)
        title("停车测试   ·   调低音量", .87f, .31f, dim)
        p.color = 0xff132e42.toInt()
        canvas.drawRoundRect(cx - 3.1f * unit, cy - 3.37f * unit, cx + 3.1f * unit,
            cy + 3.37f * unit, 1.7f * unit, 1.7f * unit, p)
        p.textAlign = Paint.Align.CENTER
        p.textSize = .28f * unit
        p.color = dim
        canvas.drawText("车头  ↑", cx, cy - 1.25f * unit, p)
        for (speaker in order) {
            val x = cx + speaker.x * 3.23f * unit
            val y = cy + speaker.y * 3.45f * unit
            val active = selected == speaker
            p.color = if (active) mint else 0xff25485f.toInt()
            canvas.drawRoundRect(x - unit, y - .46f * unit, x + unit, y + .46f * unit, unit, unit, p)
            p.color = if (active) ink else white
            p.textSize = .366f * unit
            canvas.drawText(speaker.title, x, y + .125f * unit, p)
        }
    }

    private companion object {
        const val SLOT = 98304
        const val IDLE = -3
        const val FINISHED = -2
        const val PREPARE = -1
    }
}
