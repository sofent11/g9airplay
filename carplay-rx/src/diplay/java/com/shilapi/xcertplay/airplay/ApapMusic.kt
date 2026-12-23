// CarBridge — wired CarPlay buffered channel audio. See docs/M6-APAC.md for scope.
package com.shilapi.xcertplay.airplay

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** An authenticated, demultiplexed access unit. APAC configuration is kept with the queued
 * packet because a track change can arrive well ahead of the playhead. */
class BufferedMusicUnit internal constructor(
    val payload: ByteArray,
    val apacConfig: ByteArray?,
    val trimStart: Int,
    val trimEnd: Int
) {
    val format get() = if (apacConfig == null) ApapMusic.stereo else ApapMusic.surround
}

/** One type-103 connection. Config IDs never cross a session boundary. */
internal class ApapMusic private constructor(val initial: AudioFormat) {
    private val cookies = linkedMapOf<Long, ByteArray>()
    private var current = initial
    private var currentConfig: ByteArray? = null

    @Synchronized fun remember(id: Long, cookie: ByteArray) {
        if (cookie.size !in 1..MAX_CONFIG || id in cookies) return
        if (cookies.size == 16) cookies.remove(cookies.keys.first())
        cookies[id] = cookie
    }

    /** The 4-byte inclusive TCP length has already been read. Both record kinds must authenticate. */
    fun open(key: ByteArray, body: ByteArray): BufferedAudioStream.Frame? {
        if (body.size !in (HEADER + 24 + 1)..(MAX_RECORD - 4)) return null
        val end = body.size - 8
        val nonce = ByteArray(12).also { body.copyInto(it, 4, end) }
        val sealed = body.copyOfRange(HEADER, end)
        fun verified(from: Int) = runCatching {
            AirPlayCrypto.chachaOpen(key, nonce, sealed, body.copyOfRange(from, 12))
        }.getOrNull()
        val extended = verified(0)
        val plain = extended ?: verified(4) ?: return null
        val header = ByteBuffer.wrap(body).order(ByteOrder.BIG_ENDIAN)
        val timestamp = samples(header.long, header.int.toLong()) ?: return null
        val seq = ((body[12].toInt() and 255) shl 16) or (header.getShort(13).toInt() and 65535)
        val unit = try { unpack(plain, extended != null) } catch (_: IllegalArgumentException) { return null }
        return BufferedAudioStream.Frame(seq, timestamp, unit.payload, unit)
    }

    @Synchronized private fun unpack(data: ByteArray, extended: Boolean): BufferedMusicUnit {
        var offset = 0
        fun variable(): Int {
            var value = 0
            for (shift in 0..21 step 7) {
                require(offset < data.size)
                val b = data[offset++].toInt() and 255
                value = value or ((b and 127) shl shift)
                if (b < 128) return value
            }
            throw IllegalArgumentException("Oversized buffered field")
        }
        var index: Long? = null
        var cookie: ByteArray? = null
        var cookieId: Long? = null
        var trimStart = 0
        var trimEnd = 0
        var fields = 0
        if (extended) while (true) {
            val id = variable()
            if (id == 0) break
            val n = variable()
            require(++fields <= 128 && n <= data.size - offset)
            fun number(): Long {
                require(n in 1..8)
                var value = 0L
                for (i in offset until offset + n) value = (value shl 8) or (data[i].toLong() and 255)
                return value
            }
            when (id) {
                2 -> index = number()
                4, 5 -> {
                    require(n == 12)
                    val source = ByteBuffer.wrap(data, offset, n)
                    val value = source.long
                    val scale = source.int.toLong()
                    require(value >= 0 && scale > 0)
                    val trim = if (value >= scale) 1024 else (value * 48000 / scale).toInt().coerceAtMost(1024)
                    if (id == 4) trimStart = trim else trimEnd = trim
                }
                8 -> require(number() == 1024L)
                17 -> cookieId = number()
                18 -> {
                    require(n in 1..MAX_CONFIG)
                    cookie = data.copyOfRange(offset, offset + n)
                }
            }
            offset += n
        }
        require(data.size - offset in 0..65536)
        if (cookie == null && cookieId != null) cookie = requireNotNull(cookies[cookieId])
        val inline = cookie
        val config = inline?.let { channelConfig(it) }
        val selected = when {
            config != null -> surround
            inline != null && isAac(inline) -> stereo
            index == 23L -> stereo
            index == 65L -> surround
            index != null -> throw IllegalArgumentException("Unsupported music index")
            else -> current
        }
        if (selected === surround) {
            // A new APAC track must provide its own supported configuration.
            require(inline == null || config != null)
            if (config != null && !config.contentEquals(currentConfig)) currentConfig = config
            require(currentConfig != null)
        } else currentConfig = null
        if (cookieId != null && inline != null) remember(cookieId, inline)
        current = selected
        return BufferedMusicUnit(data.copyOfRange(offset, data.size), currentConfig, trimStart, trimEnd)
    }

    companion object {
        const val MAX_RECORD = 128 * 1024
        const val BUFFER_BYTES = 21_168_000
        private const val HEADER = 15
        private const val MAX_CONFIG = 4096
        val stereo = AudioFormat(AudioCodecKind.AAC_LC, 48_000, 2, 103)
        val surround = AudioFormat(AudioCodecKind.APAC, 48_000, 6, 103)

        fun setup(stream: Map<String, Any?>): ApapMusic? {
            if (stream["packetFormatAPAP"] != true || stream["audioType"] != "media" ||
                stream["isMedia"] == false || (stream["audioMode"] ?: "default") != "default") return null
            fun matches(key: String, value: Long) = key !in stream || (stream[key] as? Number)?.toLong() == value
            if (!matches("spf", 1024)) return null
            val format = when ((stream["audioFormatIndex"] as? Number)?.toLong()) {
                65L -> if (matches("audioFormat", 0) && matches("ct", 0)) surround else return null
                23L -> if (matches("audioFormat", 0x800000) && matches("ct", 4)) stereo else return null
                else -> return null
            }
            return ApapMusic(format)
        }

        /** Preserve the low 32 sample bits even for long-running or negative media clocks. */
        fun samples(value: Long, scale: Long): Long? {
            if (scale !in 1..Int.MAX_VALUE.toLong()) return null
            val seconds = Math.floorDiv(value, scale) and 0xffff_ffffL
            return (seconds * 48_000L + Math.floorMod(value, scale) * 48_000L / scale) and 0xffff_ffffL
        }

        private fun isAac(cookie: ByteArray) =
            (cookie.size >= 8 && String(cookie, 4, 4, Charsets.US_ASCII) == "esds") ||
                (cookie.size == 2 && cookie[0] == 0x11.toByte() && cookie[1] == 0x90.toByte())

        /** Parse the audio sample description atoms, never search arbitrary data for a FourCC. */
        internal fun channelConfig(cookie: ByteArray): ByteArray? {
            val input = ByteBuffer.wrap(cookie)
            while (input.remaining() >= 8) {
                val start = input.position()
                val size = input.int
                if (size < 8 || size > cookie.size - start) return null
                when (input.int) {
                    0x66726d61 -> if (size != 12 || input.int != 0x61706163) return null // frma(apac)
                    0x61706163 -> Unit // apac
                    0x64617061 -> { // dapa
                        if (size !in 22..526 || input.int != 0 || input.short.toInt() != 0x800) return null
                        return cookie.copyOfRange(start + 14, start + size)
                    }
                    else -> return null
                }
                input.position(start + size)
            }
            return null
        }
    }
}
