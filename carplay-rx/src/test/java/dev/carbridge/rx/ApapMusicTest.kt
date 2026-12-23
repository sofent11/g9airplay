package dev.carbridge.rx

import com.shilapi.xcertplay.airplay.*
import org.junit.Assert.*
import org.junit.Test
import java.math.BigInteger
import java.nio.ByteBuffer

class ApapMusicTest {
    private val descriptor = mapOf("type" to 103, "audioType" to "media", "packetFormatAPAP" to true,
        "audioFormat" to 0, "audioFormatIndex" to 65, "spf" to 1024)
    private val apap = requireNotNull(ApapMusic.setup(descriptor))
    private val key = ByteArray(32).also(java.security.SecureRandom()::nextBytes)
    private var sequence = 0xfffffe
    private val core = byteArrayOf(0x7c, 0x41, 0x80.toByte(), 12, 4, 32, 0, 64, 75, 0, 124, 0, 0)
    private val dapa = ByteBuffer.allocate(core.size + 14).putInt(core.size + 14)
        .put("dapa".toByteArray()).putInt(0).putShort(0x800).put(core).array()
    private val asc = byteArrayOf(0x11, 0x90.toByte())
    private val frame = byteArrayOf(0x40, 0x21, 0x31)

    private fun record(plain: ByteArray, state: Boolean = true): ByteArray {
        val seq = sequence++
        val hdr = ByteBuffer.allocate(15).putLong(120L).putInt(1000).put((seq shr 16).toByte())
            .putShort(seq.toShort()).array()
        val nonce = ByteBuffer.allocate(12).putInt(0).putLong(seq.toLong()).array()
        return hdr + AirPlayCrypto.chachaSeal(key, nonce, plain, hdr.copyOfRange(if (state) 0 else 4, 12)) +
            nonce.copyOfRange(4, 12)
    }

    private fun cookie(bytes: ByteArray) = byteArrayOf(18, bytes.size.toByte()) + bytes
    private fun unit(data: ByteArray) = apap.open(key, record(data + 0.toByte() + frame))?.unit

    @Test fun onlyAdvertiseExtendedIndicesForWired48kWithBuffering() {
        val config = AirPlayConfig("Test", "02:00:00:00:00:01", "02:00:00:00:00:01", "950.7.1",
            AirPlayDisplayConfig(1920, 1080, fps = 30), mainBufferedAudio = true, apac51 = true)
        fun find(profile: AirPlayConfig): Map<*, *>? {
            val data = BplistCodec.decode(BplistCodec.encode(AirPlayInfoPlist.build(profile))) as Map<*, *>
            return (data["audioFormats"] as? List<*>)?.filterIsInstance<Map<*, *>>()?.singleOrNull {
                (it["type"] as Number).toInt() == 103
            }
        }
        assertFalse("mainBuffered" in setupEnabledFeatures(config, emptyList<String>()))
        assertTrue("mainBuffered" in setupEnabledFeatures(config, listOf("mainBuffered")))
        val offer = requireNotNull(find(config.forTransport(false)))
        assertEquals(0x400000, (offer["audioOutputFormats"] as Number).toInt())
        assertEquals(listOf(65, 23), (offer["audioOutputFormatsExtended"] as List<*>).map { (it as Number).toInt() })
        for (other in listOf(config.forTransport(true), config.copy(entertainmentSampleRate = 44100),
            config.copy(mainBufferedAudio = false), config.copy(disableAudioOutput = true)))
            assertNull(find(other)?.get("audioOutputFormatsExtended"))
    }

    @Test fun setupDeclinesOtherLayoutsAndUnmatchedTransport() {
        assertEquals(AudioCodecKind.APAC, apap.initial.codec)
        val stereo = descriptor + mapOf("audioFormatIndex" to 23, "audioFormat" to 0x800000, "ct" to 4)
        assertEquals(AudioCodecKind.AAC_LC, ApapMusic.setup(stereo)?.initial?.codec)
        for (wrong in listOf("audioFormatIndex" to 66, "audioFormat" to 0x800000, "isMedia" to false,
            "audioMode" to "telephony", "audioType" to "default", "packetFormatAPAP" to false, "spf" to 512))
            assertNull(ApapMusic.setup(descriptor + wrong))
    }

    @Test fun queuedUnitsKeepTheirConfigurationAcrossRealTimeFormatChanges() {
        val first = requireNotNull(apap.open(key, record(byteArrayOf(2, 1, 65, 8, 2, 4, 0, 17, 1, 7) +
            cookie(dapa) + 0.toByte() + frame)))
        assertEquals(0xfffffe, first.sequence)
        assertEquals(5760L, first.timestamp)
        assertArrayEquals(frame, first.unit?.payload)
        val next = requireNotNull(apap.open(key, record(frame, state = false)))
        assertEquals(0xffffff, next.sequence)
        assertSame(first.unit?.apacConfig, next.unit?.apacConfig)
        val change = requireNotNull(apap.open(key, record(byteArrayOf(2, 1, 23) + cookie(asc) + 0.toByte() + frame)))
        assertEquals(0, change.sequence)
        assertEquals(AudioCodecKind.AAC_LC, change.unit?.format?.codec)
        assertNull(change.unit?.apacConfig)
        assertArrayEquals(core, first.unit?.apacConfig)
        assertNull(unit(byteArrayOf(2, 1, 65)))
        assertArrayEquals(core, unit(byteArrayOf(17, 1, 7))?.apacConfig)
    }

    @Test fun unknownCookieAndDamagedRecordsNeverReachTheDecoder() {
        val packet = record(cookie(dapa) + 0.toByte() + frame)
        packet[20] = (packet[20].toInt() xor 1).toByte()
        assertNull(apap.open(key, packet))
        assertNull(apap.open(key, record(frame, state = false)))
        assertNull(unit(byteArrayOf(17, 1, 99)))
        assertNull(unit(byteArrayOf(8, 2, 2, 0) + cookie(dapa)))
        assertNull(unit(byteArrayOf(18, 95, 0)))
        assertNull(unit(cookie(dapa.copyOf(17))))
        assertNull(unit(byteArrayOf(2, 1, 66)))
        assertNull(apap.open(key, ByteArray(12)))
        assertNull(apap.open(key, ByteArray(ApapMusic.MAX_RECORD)))
        assertNull(ApapMusic.channelConfig(byteArrayOf(1, 2, 3, 4) + dapa))
    }

    @Test fun trimAndClockUseRationalSamplesAndWrap() {
        apap.remember(15, dapa)
        val trim = ByteBuffer.allocate(28).put(4).put(12).putLong(1).putInt(1000)
            .put(5).put(12).putLong(200).putInt(48000).array()
        val item = requireNotNull(unit(trim + byteArrayOf(17, 1, 15)))
        assertEquals(48, item.trimStart)
        assertEquals(200, item.trimEnd)
        assertNull(ApapMusic.samples(1, 0))
        assertEquals(0xffff_ffffL, ApapMusic.samples(-1, 48000))
        assertTrue(BufferedAudioStream.seqBefore(0xffffff, 0, 24))
        assertFalse(BufferedAudioStream.seqBefore(1, 0xffffff, 24))
        assertTrue(BufferedAudioStream.seqBefore(100, 70000, 24))
        assertTrue(BufferedAudioStream.seqBefore(100, 65536, 24))
        assertFalse(BufferedAudioStream.seqBefore(100, 65536, 16))
    }

    @Test fun handlesRateWithNoRtpTimeAndReportsAnchor() {
        val now = BigInteger.valueOf(3_988_000_000).shiftLeft(32)
        BufferedAudioStream(key, apap.initial, object : MediaSink {}, apap = apap).use {
            assertEquals(-6718, it.control("GETANCHOR", emptyMap(), now)?.get("status"))
            val response = requireNotNull(it.control("SETRATE", mapOf("rate" to 1.0,
                "mediaTimeValue" to 123L, "mediaTimeScale" to 1000, "networkTimeTimelineID" to 9L), now))
            assertEquals(5904L, response["rtpTime"])
            assertEquals(0, response["status"])
            assertEquals(9L, response["networkTimeTimelineID"])
            assertEquals(123L, response["mediaTimeValue"])
            assertEquals(1000L, response["mediaTimeScale"])
            assertEquals(response, it.control("GETANCHOR", emptyMap(), now))
            assertNull(it.control("SETRATEANCHORTIME", mapOf("rate" to 0), now))
            assertEquals(0, it.anchor()?.get("rate"))
        }
    }
}
