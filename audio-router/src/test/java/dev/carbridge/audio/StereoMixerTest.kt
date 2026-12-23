package dev.carbridge.audio

import dev.carbridge.audio.StereoMixer.Input.*
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

class StereoMixerTest {
    private val mix = StereoMixer()
    private fun pcm(samples: Int, vararg levels: Int): ByteArray =
        ByteBuffer.allocate(samples * levels.size * 2).order(ByteOrder.LITTLE_ENDIAN).apply {
            repeat(samples) { levels.forEach { putShort(it.toShort()) } }
        }.array()
    private fun samples(): ShortArray {
        val out = ByteArrayOutputStream()
        while (true) out.write((mix.read(10_000_000) ?: break).pcm)
        val buffer = ByteBuffer.wrap(out.toByteArray()).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        return ShortArray(buffer.remaining()).also { buffer.get(it) }
    }

    @Test fun discreteMusicPreservesEverySampleAndChannel() {
        val music = pcm(1024, -100, 200, -300, 400, -500, 600)
        mix.push(MEDIA, music, 48000, 6, 0)
        val out = requireNotNull(mix.read())
        assertEquals(6, out.channels)
        assertArrayEquals(music, out.pcm)
        assertEquals(0L, mix.drops)
        assertFalse(mix.pending)
    }

    @Test fun navigationMixesOnlyIntoFrontPairAndDucksAllMusicChannels() {
        mix.push(MEDIA, pcm(1024, 2000, 2000, 2000, 2000, 2000, 2000), 48000, 6, 0)
        mix.push(PROMPT, pcm(1024, 800, -800), 48000, 2, 0)
        val mixed = samples()
        assertEquals(1024 * 6, mixed.size)
        val tail = mixed.takeLast(6).map { it.toInt() }
        assertEquals(listOf(500, 1300, -300, 500, 500, 500), tail)
        assertEquals(1L, mix.duckCount.toLong())
    }

    @Test fun stereoAfterDiscreteDoesNotReuseChannelStride() {
        val music = pcm(1024, 1000, 2, 3, 4, 5, 6)
        val stereo = pcm(1024, 6, 7)
        mix.push(MEDIA, music, 48000, 6, 0)
        mix.push(MEDIA, stereo, 48000, 2, 21333)
        assertArrayEquals(music, mix.read()!!.pcm)
        assertArrayEquals(stereo, mix.read()!!.pcm)
        assertFalse(mix.pending)
    }

    @Test fun resamplingNeverRoundsARepeatedPacketIndependently() {
        for (rate in listOf(8000, 16000, 24000, 32000, 44100, 48000)) {
            val convert = Stereo48(rate, 1)
            val raw = ByteArray(rate * 2) { (it * 37).toByte() }
            val out = ByteArrayOutputStream()
            for (i in raw.indices step 734) out.write(convert.convert(raw.copyOfRange(i, minOf(raw.size, i + 734))))
            val actual = out.toByteArray()
            assertEquals(48_000 * 4, actual.size)
            assertArrayEquals(Stereo48(rate, 1).convert(raw), actual)
            for (i in actual.indices step 4) {
                assertEquals(actual[i], actual[i+2])
                assertEquals(actual[i+1], actual[i+3])
            }
        }
    }

    @Test fun oneHourAt44100DoesNotAccumulatePacketRounding() {
        val converter = Stereo48(44_100, 2)
        val raw = pcm(997, 1000, -1000)
        val total = 44_100 * 3600
        var frames = 0L
        repeat(total / 997) { frames += converter.convert(raw).size / 4 }
        frames += converter.convert(pcm(total % 997, 1000, -1000)).size / 4
        assertEquals(48_000L * 3600, frames)
    }

    @Test fun mediaIsDuckedOnlyDuringPromptAndRecoversSmoothly() {
        mix.push(MEDIA, pcm(24000, 4000, -4000), 48000, 2, 0)
        mix.push(PROMPT, pcm(2400, 900), 24000, 1, 50_000)
        val out = samples()
        assertEquals(48000, out.size)
        assertEquals(4000, out[0].toInt())
        val mid = 2 * 4800
        assertEquals(1900, out[mid].toInt())
        assertEquals(-100, out[mid+1].toInt())
        assertEquals(1000, out[2*8000].toInt())
        assertEquals(4000, out[out.size-2].toInt())
        assertEquals(-4000, out.last().toInt())
        assertEquals(1, mix.duckCount)
        assertFalse(mix.ducking)
        assertFalse(mix.pending)
    }

    @Test fun explicitDuckAndMissingUnduckBothRecover() {
        mix.duck(true, 0)
        mix.push(MEDIA, pcm(2400, 4000, 4000), 48000, 2, 0)
        assertEquals(1000, samples().last().toInt())
        mix.push(MEDIA, pcm(2400, 4000, 4000), 48000, 2, 5_100_000)
        assertEquals(4000, samples().last().toInt())
        mix.duck(true, 5_200_000)
        mix.duck(false, 5_201_000)
        mix.push(MEDIA, pcm(2400, 4000, 4000), 48000, 2, 5_300_000)
        assertEquals(4000, samples().last().toInt())
    }

    @Test fun silentCueNeverAttenuatesAndPromptCanPlayAlone() {
        mix.push(PROMPT, pcm(240, 0), 24000, 1, 0)
        mix.push(MEDIA, pcm(441, -900, 46), 44100, 2, 0)
        assertArrayEquals(ShortArray(960) { if (it % 2 == 0) -900 else 46 }, samples())
        mix.push(PROMPT, pcm(160, 2500), 16000, 1, 200_000)
        assertNull(mix.read(199_000))
        assertArrayEquals(ShortArray(960) { 2500 }, samples())
    }

    @Test fun clippingSaturatesInsteadOfWrapping() {
        mix.push(MEDIA, pcm(480, 32767, -32768), 48000, 2, 0)
        mix.push(PROMPT, pcm(480, 32767, -32768), 48000, 2, 0)
        assertArrayEquals(ShortArray(960) { if (it % 2 == 0) 32767 else -32768 }, samples())
        assertEquals(960L, mix.clipped)
    }

    @Test fun quantizedAacPtsNeverDiscardSamplesOrCollapseRealGap() {
        repeat(300) { i ->
            val raw = pcm(1024, 1900, 500)
            val pts = i * 1024L * 1000 / 48 / 20_000 * 20_000
            mix.push(MEDIA, raw, 48000, 2, pts)
            val block = mix.read(10_000_000)!!
            assertArrayEquals(raw, block.pcm)
            assertEquals(i * 1024L * 1000 / 48, block.ptsUs)
        }
        mix.push(MEDIA, pcm(1024, 0, 1), 48000, 2, 7_000_000)
        assertEquals(7_000_000L, mix.read(7_000_000)!!.ptsUs)
        assertEquals(0L, mix.drops)
    }

    @Test fun latePacketsAfterWakeStillMeetBeforeEitherCanAdvanceTheClock() {
        // Both samples are older than the ordinary 40 ms cutoff but were decoded just now.
        mix.push(PROMPT, pcm(480, 900), 24000, 1, 20_000, 140_000)
        assertNull(mix.read(100_000, 120_000))
        mix.push(MEDIA, pcm(960, 4000, -4000), 48000, 2, 20_000, 142_000)
        val pair = requireNotNull(mix.read(102_000, 122_000))
        val samples = ByteBuffer.wrap(pair.pcm).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        assertEquals(20_000L, pair.ptsUs)
        assertEquals(1900, samples[1918].toInt())
        assertEquals(-100, samples[1919].toInt())
        assertEquals(0L, mix.drops)
    }

    @Test fun waitingForAnIdleTrackIsBoundedAndDoesNotMovePts() {
        mix.push(MEDIA, pcm(960, 4000, -4000), 48000, 2, 20_000, 140_000)
        assertNull(mix.read(119_000, 139_000))
        assertEquals(20_000L, requireNotNull(mix.read(120_000, 140_000)).ptsUs)
        mix.push(PROMPT, pcm(480, 1000), 24000, 1, 40_000, 160_000)
        assertNull(mix.read(120_000, 140_000))
        assertEquals(40_000L, requireNotNull(mix.read()).ptsUs)
        assertFalse(mix.pending)
    }

    @Test fun lateMusicStillMeetsTheTailOfAnOlderSilentPrompt() {
        mix.push(MEDIA, pcm(960, 1800, -1800), 48000, 2, 100_000)
        mix.push(PROMPT, pcm(720, 0), 24000, 1, 100_000)
        val pair = requireNotNull(mix.read(120_000, 80_000, 80_000))
        assertEquals(960 * 4, pair.pcm.size)
        // The remaining 10 ms of the same prompt chunk starts at 120 ms, even
        // though it arrived at 100 ms. Advancing here would erase the delayed music.
        assertNull(mix.read(160_000, 180_000, 100_000))
        mix.push(MEDIA, pcm(480, 1700, -1700), 48000, 2, 120_000, 201_000)
        val tail = requireNotNull(mix.read(161_000, 181_000, 101_000))
        assertEquals(120_000L, tail.ptsUs)
        assertArrayEquals(pcm(480, 1700, -1700), tail.pcm)
        assertEquals(0L, mix.drops)
        assertFalse(mix.pending)
    }

    @Test fun waitOnlyAtTheMissingPromptBoundaryThenContinueNormally() {
        mix.push(MEDIA, pcm(960, 1800, -1800), 48000, 2, 200_000)
        mix.push(PROMPT, pcm(240, 0), 24000, 1, 200_000)
        assertEquals(200_000L, requireNotNull(mix.read(230_000, 250_000, 170_000)).ptsUs)
        // A continuation is expected at 210 ms. Hold only up to the 100 ms deadline.
        assertNull(mix.read(269_000, 289_000, 209_000))
        assertEquals(210_000L, requireNotNull(mix.read(270_000, 290_000, 210_000)).ptsUs)
        mix.push(MEDIA, pcm(480, 1200, -1400), 48000, 2, 220_000)
        assertEquals(220_000L, requireNotNull(mix.read(270_000, 290_000, 210_000)).ptsUs)
        assertFalse(mix.pending)
    }

    @Test fun aDelayedPairGetsTimeToMeetEvenWhenPresentationTimeIsAlreadyOld() {
        mix.push(MEDIA, pcm(960, 0, 0), 48000, 2, 0)
        mix.push(PROMPT, pcm(480, 0), 24000, 1, 0)
        assertNotNull(mix.read())
        // Music is 75 ms late. At 110 ms past its PTS, the matching prompt has
        // had only 35 ms to reach the mixer. Do not commit silence over it.
        mix.push(MEDIA, pcm(960, 0, 0), 48000, 2, 20_000, 95_000)
        assertNull(mix.read(90_000, 110_000, 30_000))
        mix.push(PROMPT, pcm(480, 1800), 24000, 1, 20_000, 155_000)
        val output = requireNotNull(mix.read(115_000, 135_000, 55_000))
        assertEquals(20_000L, output.ptsUs)
        // The first 48 kHz sample interpolates from the previous 24 kHz silence.
        assertArrayEquals(pcm(1, 900, 900) + pcm(959, 1800, 1800), output.pcm)
        assertEquals(0L, mix.drops)
    }

    @Test fun anExpiredTimestampCannotMakeAnAbsentTrackBlockIndefinitely() {
        mix.push(MEDIA, pcm(960, 0, 0), 48000, 2, 0)
        mix.push(PROMPT, pcm(480, 0), 24000, 1, 0)
        assertNotNull(mix.read())
        mix.push(PROMPT, pcm(480, 1800), 24000, 1, 20_000, 280_000)
        assertNull(mix.read(339_999, 359_999, 279_999))
        assertEquals(20_000L, requireNotNull(mix.read(340_000, 360_000, 280_000)).ptsUs)
        // An idle track must not make every following packet wait another 100 ms.
        mix.push(PROMPT, pcm(480, 1800), 24000, 1, 40_000, 380_000)
        assertEquals(40_000L, requireNotNull(mix.read(360_000, 380_000, 300_000)).ptsUs)
    }

    @Test fun unusedOrClosedLaneNeverAddsAContinuationWait() {
        mix.push(MEDIA, pcm(480, 1700, -1700), 48000, 2, 100_000)
        assertNotNull(mix.read(100_000, 120_000, 40_000))
        mix.clear(MEDIA)
        mix.push(PROMPT, pcm(240, 2500), 24000, 1, 110_000)
        val prompt = requireNotNull(mix.read(110_000, 130_000, 50_000))
        assertEquals(110_000L, prompt.ptsUs)
        assertArrayEquals(pcm(480, 2500, 2500), prompt.pcm)
    }

    @Test fun invalidAndLateBlocksAreDroppedAndQueueIsBounded() {
        mix.push(MEDIA, ByteArray(3), 48000, 2, 0)
        mix.push(PROMPT, ByteArray(0), 48000, 1, 0)
        mix.push(PROMPT, ByteArray(12), 48000, 3, 0)
        repeat(200) { mix.push(MEDIA, pcm(480, 1, 2), 48000, 2, it * 10_000L) }
        assertEquals(200 - 64 + 3L, mix.drops)
        mix.clear(MEDIA)
        assertTrue(samples().isEmpty())
        mix.push(PROMPT, pcm(480, 50), 48000, 1, 3_000_000)
        samples()
        mix.push(PROMPT, pcm(480, 50), 48000, 1, 0)
        assertTrue(samples().isEmpty())
    }
}
