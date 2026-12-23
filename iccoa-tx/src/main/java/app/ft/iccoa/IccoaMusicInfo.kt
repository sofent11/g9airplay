package app.ft.iccoa

import app.ft.core.ProtoWriter
import dev.carbridge.core.NowPlaying

/** Main thread. Method 10 carries a complete snapshot, independently of method 8 audio focus. */
internal class IccoaMusicInfo {
    private var current: NowPlaying? = null
    private var queued: NowPlaying? = null

    fun update(next: NowPlaying?) { current = next }
    fun pause() { current = current?.copy(playing = false) }

    fun controlReady() {
        // A new socket needs its own snapshot, even if nothing changed during the outage.
        if (current != null) queued = null
    }

    val pending: Boolean get() {
        val next = current ?: return queued != null
        val sent = queued ?: return true
        // Do not retransmit the artwork for every half-second iPhone clock tick.
        val advance = next.positionMs - sent.positionMs
        return advance < 0 || advance >= 5000 || (!next.playing && advance != 0L) ||
            next.copy(positionMs = sent.positionMs) != sent
    }

    fun flush(send: (Int, ByteArray) -> Boolean) {
        if (!pending) return
        val item = current ?: NowPlaying("")
        val body = ProtoWriter()
            .string(1, label(item.artist)).string(2, label(item.album))
            .uint64(5, item.durationMs.coerceAtLeast(0)).string(6, label(item.title))
            .int32(10, item.positionMs.coerceIn(0, Int.MAX_VALUE.toLong()).toInt())
            .bool(12, item.playing)
        item.cover?.let { body.bytes(13, it) }
        if (send(METHOD, body.toByteArray())) queued = current
    }

    // Some receivers use 128-byte C strings. Never split a UTF-8 code point.
    private fun label(text: String): String {
        val bytes = text.toByteArray()
        if (bytes.size <= 127) return text
        var end = 127
        while (bytes[end].toInt() and 0xc0 == 0x80) end--
        return String(bytes, 0, end, Charsets.UTF_8)
    }

    companion object { const val METHOD = 10 }
}
