package app.ft.iccoa

import app.ft.core.ProtoReader
import app.ft.core.ProtoWriter
import dev.carbridge.core.SpeakerTrial

/** Only updated after a successful socket write. No track metadata or audio is retained. */
data class PlayerWrite(
    val count: Int, val state: Int, val field4: Int, val mime: String,
    val recent: List<Int> = listOf(state)
) {
    internal companion object {
        fun from(body: ByteArray, previous: PlayerWrite?): PlayerWrite {
            val message = ProtoReader(body)
            val state = message.int(2)
            return PlayerWrite((previous?.count ?: 0) + 1, state, message.int(4), message.string(6).orEmpty(),
                previous?.recent.orEmpty().takeLast(7) + state)
        }
    }
}

/** Main-thread state. An unavailable control lane retains only the latest desired state. */
internal class IccoaAudioPlayerState(trial: SpeakerTrial? = null) {
    companion object { const val METHOD = 8 }

    // Fixed for the connection, even before M4 or on a replacement control socket.
    private val suppressed = trial?.wfdOnly == true
    private data class Player(val playing: Boolean, val channels: Int, val mime: String)
    private var desired: Player? = null
    private var queued: Player? = null
    private var connected = false
    var queuedCount = 0
        private set

    val pending: Boolean get() = desired != null && desired != queued

    /** Use the actual M4 result, including stereo fallback, not the phone input or user preference. */
    fun play(path: IccoaAudioPath? = null) {
        if (suppressed) return
        desired = Player(true, path?.outputChannels ?: 2, path?.outputMime ?: "audio/mp4a-latm")
    }

    fun pause() { desired = desired?.copy(playing = false) }

    fun controlReady() {
        // The first socket can already have accepted a start before its main-thread callback.
        if (connected) queued = null
        connected = true
    }

    fun reset() { desired = null; queued = null; connected = false; queuedCount = 0 }

    /** A queued message is not a receiver acknowledgement. */
    fun flush(send: (ByteArray) -> Boolean): Int? {
        val next = desired ?: return null
        if (!pending) return null
        val previous = queued
        val state = when {
            !next.playing -> 2
            previous == null || previous.channels != next.channels || previous.mime != next.mime -> 0
            else -> 3
        }
        // Preserve the existing sender's count in field 4. Some receivers expect a mono/stereo enum.
        val body = ProtoWriter().int32(1, 16).int32(2, state).int32(3, 48000)
            .int32(4, next.channels).int32(5, 2).string(6, next.mime).toByteArray()
        if (!send(body)) return null
        queued = next
        queuedCount++
        return state
    }
}
