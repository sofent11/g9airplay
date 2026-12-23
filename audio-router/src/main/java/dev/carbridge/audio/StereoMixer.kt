package dev.carbridge.audio

import dev.carbridge.core.Surround51
import kotlin.math.abs

/** PCM16LE on the video clock. Prompts remain stereo and duck every active music channel. */
class StereoMixer {
    enum class Input { MEDIA, PROMPT }
    data class Output(val pcm: ByteArray, val ptsUs: Long, val channels: Int = 2)
    private data class Chunk(val data: ByteArray, val first: Long, val receivedUs: Long, val channels: Int) {
        val end = first + data.size / (channels * 2)
        fun sample(at: Long, channel: Int) = data.sample(((at - first).toInt() * channels + channel) * 2)
    }

    private class Lane {
        val chunks = ArrayDeque<Chunk>()
        var converter: Stereo48? = null
        var end: Long? = null
        fun reset() {
            chunks.clear()
            converter = null
            end = null
        }
        fun next(at: Long): Chunk? {
            while (chunks.isNotEmpty() && chunks.first().end <= at) chunks.removeFirst()
            return chunks.firstOrNull()
        }
    }

    private val music = Lane()
    private val prompt = Lane()
    private var cursor = Long.MIN_VALUE
    private var duckUntil = Long.MIN_VALUE
    private var holdUntil = Long.MIN_VALUE
    private var gain = FULL
    var drops = 0L
        private set
    var clipped = 0L
        private set
    var mixedFrames = 0L
        private set
    var duckCount = 0
        private set
    val ducking get() = gain < FULL
    val pending get() = (music.end ?: Long.MIN_VALUE) > cursor || (prompt.end ?: Long.MIN_VALUE) > cursor

    private fun lane(input: Input) = if (input == Input.MEDIA) music else prompt

    fun clear(input: Input) {
        lane(input).reset()
        if (input == Input.PROMPT) {
            duckUntil = Long.MIN_VALUE
            holdUntil = Long.MIN_VALUE
        }
    }

    /** A missing unduck cannot leave the next song attenuated indefinitely. */
    fun duck(enabled: Boolean, atUs: Long) {
        duckUntil = if (enabled) ticks(atUs) + 5 * RATE else Long.MIN_VALUE
    }

    fun push(input: Input, pcm: ByteArray, rate: Int, channels: Int, ptsUs: Long, receivedUs: Long = ptsUs) {
        val discrete = channels == Surround51.CHANNELS && rate == RATE && input == Input.MEDIA
        if ((!discrete && channels !in 1..2) || rate !in 8_000..RATE || pcm.isEmpty() ||
            pcm.size % (2 * channels) != 0 || pcm.size > rate * channels * 2) {
            drops++
            return
        }
        val lane = lane(input)
        var start = ticks(ptsUs)
        val expected = lane.end
        val previous = lane.converter
        // Decoded AAC always contributes 1024 samples, even when a capture timestamps
        // those units on a 20 ms grid. Preserve the samples and re-anchor only at real gaps.
        if (expected != null && abs(start - expected) < RATE / 50) start = expected
        val block = if (discrete) {
            lane.converter = null
            Chunk(pcm, start, receivedUs, channels)
        } else {
            if (expected != start || previous?.rate != rate || previous.channels != channels) {
                lane.converter = Stereo48(rate, channels)
            }
            Chunk(requireNotNull(lane.converter).convert(pcm), start, receivedUs, 2)
        }
        if (block.end <= cursor || (expected != null && block.end <= expected)) {
            drops++
            return
        }
        lane.end = block.end
        // Keep an upper bound even for a stalled consumer or a discontinuous sender clock.
        while (lane.chunks.isNotEmpty() && (lane.chunks.size >= 64 || block.end - lane.chunks.first().first > RATE)) {
            lane.chunks.removeFirst()
            drops++
        }
        lane.chunks.addLast(block)
    }

    /**
     * Solo playback normally needs only a short arrival-time guard. At the exact end of
     * the other track, give its next packet time to catch up before committing this span.
     */
    fun read(
        throughUs: Long = Long.MAX_VALUE,
        soloThroughUs: Long = Long.MAX_VALUE,
        continuationThroughUs: Long = Long.MAX_VALUE,
    ): Output? {
        val media = music.next(cursor)
        val cue = prompt.next(cursor)
        val first = minOf(media?.first ?: Long.MAX_VALUE, cue?.first ?: Long.MAX_VALUE)
        if (first == Long.MAX_VALUE) return null
        val start = maxOf(first, cursor)
        if (throughUs != Long.MAX_VALUE && start > ticks(throughUs)) return null
        fun readyAlone(chunk: Chunk, missing: Lane): Boolean {
            if (chunk.receivedUs > soloThroughUs) return false
            if (missing.end != start || continuationThroughUs == Long.MAX_VALUE) return true
            // After a scheduler stall both tracks may arrive past their PTS.
            // Allow the other decoder to catch up from the first arrival too.
            return start <= ticks(continuationThroughUs) && chunk.receivedUs <= continuationThroughUs
        }
        if (media == null && cue != null && !readyAlone(cue, music)) return null
        if (cue == null && media != null && !readyAlone(media, prompt)) return null
        if (cursor < start - RATE / 2) gain = FULL
        // Stop at every track boundary, including the beginning of an overlapping prompt.
        fun boundary(chunk: Chunk?) = when {
            chunk == null -> Long.MAX_VALUE
            chunk.first > start -> chunk.first
            else -> chunk.end
        }
        val end = minOf(boundary(media), boundary(cue), start + 2048)
        val frames = (end - start).toInt()
        val m = media?.takeIf { it.first <= start }
        val p = cue?.takeIf { it.first <= start }
        val channels = m?.channels ?: 2
        val data = if (p == null && m != null && start == m.first && end == m.end &&
            gain == FULL && start >= duckUntil && start >= holdUntil) m.data
        else ByteArray(frames * channels * 2).also { bytes ->
            for (i in 0 until frames) {
                val now = start + i
                val left = p?.sample(now, 0) ?: 0
                val right = p?.sample(now, 1) ?: 0
                // Ignore a permanently open, silent prompt stream. Hold through short speech gaps.
                if (abs(left) > 32 || abs(right) > 32) holdUntil = now + 120 * 48
                if (now < duckUntil || now < holdUntil) {
                    if (gain == FULL) duckCount++
                    gain = maxOf(FULL / 4, gain - 15)
                } else gain = minOf(FULL, gain + 1)
                val front = if (channels == 2) 0 else Surround51.LEFT
                for (channel in 0 until channels) {
                    val prompt = when (channel - front) { 0 -> left; 1 -> right; else -> 0 }
                    bytes.write((i * channels + channel) * 2, mix(m?.sample(now, channel) ?: 0, prompt))
                }
            }
        }
        cursor = end
        mixedFrames += frames
        return Output(data, start * 1000 / 48, channels)
    }

    private fun mix(music: Int, cue: Int): Int {
        val sample = music * gain / FULL + cue
        if (sample !in -32768..32767) clipped++
        return sample.coerceIn(-32768, 32767)
    }

    private companion object {
        const val RATE = 48_000
        // 8 ms attack, 120 ms release, 1/4 gain for music under a prompt.
        const val FULL = 7680
        fun ticks(us: Long) = (us * 48 + 500) / 1000
    }
}

/** Integer phase persists across packets, including fractional 44.1 kHz boundaries. */
internal class Stereo48(val rate: Int, val channels: Int) {
    private var phase = 0
    private var left = 0
    private var right = 0
    private var started = false

    fun convert(pcm: ByteArray): ByteArray {
        if (rate == 48_000 && channels == 2) return pcm
        val frames = pcm.size / (channels * 2)
        val result = ByteArray(((phase + frames * 48_000L) / rate).toInt() * 4)
        var at = 0
        for (index in pcm.indices step channels * 2) {
            val l = pcm.sample(index)
            val r = if (channels == 1) l else pcm.sample(index + 2)
            if (!started) { left = l; right = r; started = true }
            phase += 48_000
            while (phase >= rate) {
                phase -= rate
                result.write(at, l + ((left - l).toLong() * phase / 48_000).toInt())
                result.write(at + 2, r + ((right - r).toLong() * phase / 48_000).toInt())
                at += 4
            }
            left = l
            right = r
        }
        return result
    }
}

private fun ByteArray.sample(i: Int): Int = (this[i].toInt() and 255) or (this[i + 1].toInt() shl 8)
private fun ByteArray.write(i: Int, sample: Int) {
    this[i] = sample.toByte()
    this[i + 1] = (sample shr 8).toByte()
}
