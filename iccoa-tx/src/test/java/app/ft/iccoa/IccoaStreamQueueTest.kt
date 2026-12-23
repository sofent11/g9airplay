package app.ft.iccoa

import org.junit.Assert.*
import org.junit.Test

class IccoaStreamQueueTest {
    private val bytes = byteArrayOf(1, 2, 3)

    @Test fun retiredProducerCannotPushVideoOrPcmIntoItsSuccessor() {
        val queue = IccoaStreamQueue()
        val encoded = mutableListOf<Long>()
        fun feed() = IccoaMediaFeed(queue, { _, pts, epoch -> assertEquals(123456L, pts); encoded.add(epoch) }, { fail("overflow") })
        val old = feed()
        old.configure(byteArrayOf(7))
        old.frame(bytes, true, Long.MAX_VALUE)
        old.audio(bytes, 123456L)
        val previous = queue.poll()!!
        old.close()
        val next = feed()
        assertFalse(queue.current(previous))
        old.configure(byteArrayOf(8))
        old.frame(bytes, true, Long.MAX_VALUE)
        old.audio(bytes, 123456L)
        old.close()
        next.frame(bytes, false, Long.MAX_VALUE)
        assertNull(queue.poll())
        assertEquals(1, encoded.size)
        next.configure(byteArrayOf(9))
        next.frame(bytes, true, Long.MAX_VALUE)
        next.audio(bytes, 123456L)
        assertEquals(2, encoded.size)
        assertNotEquals(encoded.first(), encoded.last())
        queue.audio(bytes, Long.MAX_VALUE, encoded.first())
        queue.audio(bytes, Long.MAX_VALUE, encoded.last())
        assertArrayEquals(byteArrayOf(9), queue.poll()!!.config)
        assertEquals(encoded.last(), queue.poll()!!.epoch)
        assertNull(queue.poll())
        next.close()
    }

    @Test fun queuedKeyframesRetainTheirOwnParameterSets() {
        val queue = IccoaStreamQueue()
        IccoaMediaFeed(queue, { _, _, _ -> }, { fail("overflow") }).use { feed ->
            val config = byteArrayOf(7)
            feed.configure(config)
            feed.frame(bytes, true, Long.MAX_VALUE)
            config[0] = 8
            feed.configure(config)
            feed.frame(bytes, true, Long.MAX_VALUE)
            assertArrayEquals(byteArrayOf(7), queue.poll()!!.config)
            assertArrayEquals(byteArrayOf(8), queue.poll()!!.config)
        }
    }

    @Test fun waitingWriterWakesForNewMediaAndCanBeInterruptedOnClose() {
        val queue = IccoaStreamQueue()
        queue.resume(0)
        val executor = java.util.concurrent.Executors.newSingleThreadExecutor()
        try {
            val waiting = java.util.concurrent.CountDownLatch(1)
            val result = executor.submit<IccoaStreamQueue.Frame?> {
                waiting.countDown()
                queue.poll(10_000)
            }
            assertTrue(waiting.await(1, java.util.concurrent.TimeUnit.SECONDS))
            queue.video(bytes, true, 1)
            assertEquals(1L, result.get(1, java.util.concurrent.TimeUnit.SECONDS)!!.pts)
            assertNull(queue.poll(1))
            val blocking = java.util.concurrent.CountDownLatch(1)
            val blocked = executor.submit<IccoaStreamQueue.Frame?> {
                blocking.countDown()
                queue.poll(10_000)
            }
            assertTrue(blocking.await(1, java.util.concurrent.TimeUnit.SECONDS))
            executor.shutdownNow()
            assertTrue(executor.awaitTermination(1, java.util.concurrent.TimeUnit.SECONDS))
            assertTrue(blocked.isDone)
        } finally { executor.shutdownNow() }
    }

    @Test fun resumeDropsStaleMediaAndWaitsForNewKeyframe() {
        val queue = IccoaStreamQueue()
        queue.video(bytes, true, 1)
        assertNull(queue.poll())
        queue.resume(100)
        queue.video(bytes, true, 99)
        queue.video(bytes, false, 100)
        queue.audio(bytes, 100, queue.audioEpoch()!!)
        assertNull(queue.poll())
        queue.video(bytes, true, 101)
        val epoch = queue.audioEpoch()!!
        queue.audio(bytes, 102, epoch)
        val previous = queue.poll()!!
        assertTrue(previous.video)
        queue.pause()
        assertFalse(queue.current(previous))
        assertNull(queue.audioEpoch())
        queue.resume(200)
        queue.video(bytes, true, 201)
        // Even an encoder frame with a future timestamp belongs to the old paused epoch.
        queue.audio(bytes, 999, epoch)
        queue.audio(bytes, 202, queue.audioEpoch()!!)
        assertTrue(queue.poll()!!.video)
        assertEquals(202L, queue.poll()!!.pts)
        assertNull(queue.poll())
    }

    @Test fun videoOverflowDropsBrokenGopAndRequestsIdr() {
        val queue = IccoaStreamQueue()
        queue.resume(0)
        repeat(8) { assertFalse(queue.video(bytes, it == 0, it.toLong())) }
        queue.audio(bytes, 8, queue.audioEpoch()!!)
        assertTrue(queue.video(bytes, false, 9))
        assertEquals(1L, queue.videoOverflows)
        assertEquals(1L, queue.audioEvictions)
        queue.audio(bytes, 10, queue.audioEpoch()!!)
        assertNull(queue.poll())
        assertFalse(queue.video(bytes, true, 11))
        assertTrue(queue.poll()!!.key)
    }

    @Test fun boundedAudioKeepsVideoAndMostRecentSound() {
        val queue = IccoaStreamQueue()
        queue.resume(0)
        queue.video(bytes, true, 0)
        repeat(40) { queue.audio(bytes, it + 1L, queue.audioEpoch()!!) }
        assertTrue(queue.poll()!!.video)
        val sound = generateSequence { queue.poll() }.toList()
        assertEquals(32, sound.size)
        assertEquals(8L, queue.audioEvictions)
        assertEquals(0L, queue.videoOverflows)
        assertEquals(9L, sound.first().pts)
        assertEquals(40L, sound.last().pts)
    }

    @Test fun drainedAndPausedQueuesCanBeRefilledToTheirOriginalLimits() {
        val queue = IccoaStreamQueue()
        queue.resume(0)
        repeat(3) { round ->
            repeat(8) { assertFalse(queue.video(bytes, it == 0, it.toLong())) }
            repeat(32) { queue.audio(bytes, it.toLong(), queue.audioEpoch()!!) }
            if (round == 1) {
                queue.pause()
                queue.resume(0)
            } else {
                repeat(40) { index ->
                    val frame = if (round == 0) queue.poll() else queue.poll(10)
                    assertNotNull(frame)
                    assertEquals(index < 8, frame!!.video)
                }
                assertNull(queue.poll())
            }
        }
    }

    @Test fun duplicatePlayDoesNotDiscardQueuedMedia() {
        val queue = IccoaStreamQueue()
        queue.resume(100)
        queue.video(bytes, true, 101)
        queue.resume(200)
        assertEquals(101L, queue.poll()!!.pts)
    }

    @Test fun aacTimelineFollows1024SampleUnitsInsteadOf20msPackets() {
        val timeline = AacTimeline()
        // Two oddly sized blocks per 20 ms, as when a cue overlaps the music mid-block.
        repeat(16) { i ->
            val pts = 500_000 + i * 20_000L
            timeline.input(96, pts, 5)
            timeline.input(864, pts + 2000, 5)
        }
        repeat(15) { i ->
            val unit = requireNotNull(timeline.output(2048))
            assertEquals(500_000L + i * 1024L * 1_000_000 / 48000, unit.ptsUs)
            assertEquals(5L, unit.epoch)
        }
        timeline.input(3072, 3_000_000, 6)
        assertNull(timeline.output(2048))
        assertNull(timeline.output(2048))
        val next = requireNotNull(timeline.output(2048))
        assertEquals(6L, next.epoch)
        assertEquals(3_042_666L, next.ptsUs)
    }

    @Test fun aacUnitSpanningAPauseStillBelongsToPreviousSource() {
        val timeline = AacTimeline()
        timeline.input(64, 100_000, 1)
        timeline.input(1984, 500_000, 2)
        assertEquals(1L, timeline.output(0)!!.epoch)
        assertEquals(520_000L, timeline.output(0)!!.ptsUs)
    }

    @Test fun pcmClockDoesNotRewindForBurstOrOldCaptureTimes() {
        val clock = IccoaPcmClock()
        repeat(8) { chunk ->
            val expected = 1_000_000L + chunk * 2048L * 1_000_000L / 48000
            assertEquals(expected, clock.take(8192, 1_000_000))
        }
        assertEquals(1_000_000L + 16384L * 1_000_000L / 48000, clock.take(8192, 0))
    }

    @Test fun pcmClockPreservesSamplePrecisionAndRebasesAfterPause() {
        val clock = IccoaPcmClock()
        repeat(48000) { sample ->
            val expected = 1_000_000L + sample * 1_000_000L / 48000
            assertEquals(expected, clock.take(4, expected))
        }
        assertEquals(3_000_000L, clock.take(4096, 3_000_000))
        assertThrows(IllegalArgumentException::class.java) { clock.take(3, 0) }
    }
}
