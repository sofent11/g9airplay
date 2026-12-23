package dev.carbridge.rx

import com.shilapi.xcertplay.airplay.*
import org.junit.Assert.*
import org.junit.Test

/** Characterize DiPlay's current music offer, not a limit on CarPlay or the iPhone. */
class WiredAudioCapabilityTest {
    // Same audio settings as WiredReceiver.runSession. The display and IDs are test data.
    private val wired = AirPlayConfig(
        "Test", "02:00:00:00:00:01", "02:00:00:00:00:01", "950.7.1",
        AirPlayDisplayConfig(1920, 1080, fps = 30), entertainmentSampleRate = 48_000,
    ).withWiredAudio(false).forTransport(wireless = false)

    // Cross the same binary plist boundary as the /info response before inspecting formats.
    private fun music(config: AirPlayConfig): Map<Int, Long> {
        val bytes = BplistCodec.encode(AirPlayInfoPlist.build(config))
        val info = BplistCodec.decode(bytes) as Map<*, *>
        assertEquals(config.bufferedAudioOutputEnabled, "mainBufferedInfo" in info)
        if (config.bufferedAudioOutputEnabled) assertEquals(emptyMap<String, Any?>(), info["mainBufferedInfo"])
        val entries = (info["audioFormats"] as List<*>).filterIsInstance<Map<*, *>>()
            .filter { it["audioType"] == "media" }
        val masks = entries.associate { entry ->
            assertFalse("audioOutputFormatsExtended" in entry)
            (entry["type"] as Number).toInt() to (entry["audioOutputFormats"] as Number).toLong()
        }
        assertEquals(entries.size, masks.size)
        for ((type, mask) in masks) {
            val bits = (0..63).map { 1L shl it }.filter { mask and it != 0L }
            val formats = bits.map { AudioStreamCodec.fromFormatBits(it, type) }
            assertTrue(formats.all { it.unrecognizedBits == null })
            assertEquals(if (type == 100) setOf(1, 2) else setOf(2), formats.map { it.channels }.toSet())
            assertEquals(config.entertainmentSampleRate, formats.maxOf { it.sampleRate })
            assertTrue(formats.all { it.codec == if (type == 100) AudioCodecKind.LPCM else AudioCodecKind.AAC_LC })
        }
        return masks
    }

    @Test fun wiredMediaHidAdvertisesFiveControlsAndReportsReleaseFailures() {
        for (apac in listOf(true, false)) {
            val info = BplistCodec.decode(BplistCodec.encode(AirPlayInfoPlist.build(wired.withWiredAudio(apac)))) as Map<*, *>
            val device = (info["hidDevices"] as List<*>).filterIsInstance<Map<*, *>>().single { it["uuid"] == "2a2a2a2c" }
            val descriptor = (device["hidDescriptor"] as ByteArray).map { it.toInt() and 255 }
            val usages = descriptor.windowed(3).filter { it[0] == 10 }.map { it[1] or (it[2] shl 8) }
            assertEquals(listOf(0, 0xb0, 0xb1, 0xcd, 0xb5, 0xb6), usages.take(6))
        }
        val reports = mutableListOf<Byte>()
        assertFalse(AirPlayHid.mediaClick(4) { _, report ->
            reports += report.single()
            reports.size == 1
        })
        assertEquals(listOf<Byte>(4, 0), reports)
    }

    @Test fun bothMusicProfilesIncludePcmVoiceInputAndRetainTheirMusicFormats() {
        for (apac in listOf(true, false)) {
            val config = wired.withWiredAudio(apac).forTransport(false)
            val info = BplistCodec.decode(BplistCodec.encode(AirPlayInfoPlist.build(config))) as Map<*, *>
            val entries = (info["audioFormats"] as List<*>).filterIsInstance<Map<*, *>>()
            val voice = entries.filter { "audioInputFormats" in it }
            assertEquals(setOf("compatibility", "default", "telephony", "speechRecognition"),
                voice.map { it["audioType"] }.toSet())
            assertTrue(voice.all { (it["audioInputFormats"] as Number).toInt() == 0x4154 })
            val music = entries.filter { it["audioType"] == "media" }
            assertTrue(music.none { "audioInputFormats" in it })
            assertEquals(if (apac) listOf(100, 102, 103) else listOf(100, 102),
                music.map { (it["type"] as Number).toInt() })
            if (apac) assertEquals(listOf(65, 23), (music.last()["audioOutputFormatsExtended"] as List<*>)
                .map { (it as Number).toInt() })
        }
    }

    @Test fun wiredMusicOfferIsMonoOrStereo() {
        assertEquals(mapOf(100 to 0xc3fcL, 102 to 0x800000L), music(wired))
        assertFalse("mainBuffered" in setupEnabledFeatures(wired, listOf("mainBuffered")))
    }

    @Test fun changingRateOrEnablingBufferingDoesNotAddChannels() {
        for (rate in listOf(44_100, 48_000)) {
            val config = wired.copy(entertainmentSampleRate = rate)
            val pcm = if (rate == 48_000) 0xc3fcL else 0xffcL
            val aac = if (rate == 48_000) 0x800000L else 0x400000L
            assertEquals(mapOf(100 to pcm, 102 to aac), music(config))
            val buffered = config.copy(mainBufferedAudio = true)
            assertEquals(mapOf(100 to pcm, 102 to aac, 103 to aac), music(buffered))
            assertFalse("mainBuffered" in setupEnabledFeatures(buffered, emptyList<String>()))
            assertTrue("mainBuffered" in setupEnabledFeatures(buffered, listOf("mainBuffered")))
        }
    }
}
