package app.ft.iccoa

import android.view.KeyEvent
import app.ft.core.readVarintFields
import dev.carbridge.core.MediaKey
import org.json.JSONObject

internal data class CarKey(val code: Int, val down: Boolean, val repeat: Boolean = false) {
    val media: MediaKey? get() = when (code) {
        KeyEvent.KEYCODE_MEDIA_PREVIOUS -> MediaKey.PREVIOUS
        KeyEvent.KEYCODE_MEDIA_NEXT -> MediaKey.NEXT
        KeyEvent.KEYCODE_MEDIA_PLAY -> MediaKey.PLAY
        KeyEvent.KEYCODE_MEDIA_PAUSE -> MediaKey.PAUSE
        KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> MediaKey.TOGGLE
        else -> null
    }

    companion object {
        const val METHOD = 12

        fun uibc(event: JSONObject): CarKey? {
            if (event.has("type") && event.optString("type") != "2") return null
            val code = event.optString("keycode").toIntOrNull() ?: return null
            val action = event.optString("action").toIntOrNull() ?: return null
            if (code <= 0 || action !in 0..1) return null
            return CarKey(code, action == 0, event.optInt("repeatCount", 0) != 0)
        }

        /** CustomKeyEvent: action, keycode, metaState, timestamp. Proto3 omits DOWN (zero). */
        fun control(body: ByteArray): CarKey? {
            if (body.size !in 2..44) return null
            val fields = readVarintFields(body, 4) ?: return null
            val action = fields[1] ?: 0L
            val code = fields[2] ?: return null
            if (action !in 0L..1L || code !in 1L..Int.MAX_VALUE.toLong()) return null
            return CarKey(code.toInt(), action == 0L)
        }
    }
}

/** One per car connection, serialized on main. Never replay keys on a new projection. */
internal class IccoaMediaKeys {
    enum class Lane { UIBC, CONTROL }
    private val held = mutableMapOf<Pair<Lane, MediaKey>, Long>()
    private var lastLane: Lane? = null
    private var lastKey: MediaKey? = null
    private var lastAt = 0L
    private var uibc = 0
    private var control = 0
    private var ignored = 0
    private var duplicates = 0
    private var notForwarded = 0
    private var accepted = 0
    private val recent = ArrayDeque<String>()

    val summary: String @Synchronized get() = "车机按键 · UIBC $uibc · 方法 12 $control · 转交 $accepted · 重复 $duplicates · " +
        "未转交 $notForwarded · 其他或无效 $ignored · 最近按下 ${recent.joinToString(" ").ifEmpty { "无" }}"

    @Synchronized fun reset() {
        held.clear()
        lastLane = null
        lastKey = null
    }

    @Synchronized fun receive(lane: Lane, event: CarKey?, nowMs: Long, send: (MediaKey) -> Boolean) {
        if (lane == Lane.UIBC) uibc++ else control++
        val key = event?.media
        if (key == null) { ignored++; return }
        val id = lane to key
        if (!event.down) {
            held.remove(id)
            return
        }
        // Repeated DOWN while held is one click. Recover from a lost UP after a quiet period.
        val previous = held.put(id, nowMs)
        if (event.repeat || previous != null && nowMs - previous in 0..1200) {
            duplicates++
            return
        }
        if (recent.size == 6) recent.removeFirst()
        recent.addLast((if (lane == Lane.UIBC) "U" else "C") + event.code)
        // Some receivers mirror one physical key to both channels. Preserve fast double
        // taps on the same lane, and never merge a deliberate PLAY followed by PAUSE.
        val same = key == lastKey || key == MediaKey.TOGGLE && lastKey.isPlayPause() ||
            lastKey == MediaKey.TOGGLE && key.isPlayPause()
        if (lastLane != lane && same && nowMs - lastAt in -180..180) {
            duplicates++
            return
        }
        if (!send(key)) { notForwarded++; return }
        accepted++
        lastKey = key
        lastLane = lane
        lastAt = nowMs
    }

    private fun MediaKey?.isPlayPause() = this == MediaKey.PLAY || this == MediaKey.PAUSE
}
