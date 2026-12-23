package app.ft.iccoa

import org.junit.Assert.*
import org.junit.Test

class IccoaPcmQueueTest {
    private val queue = IccoaPcmQueue()
    private fun at(frame: Int) = 5_000_000L + frame * 1_000_000L / 48000

    @Test fun partialInputIsAvailableImmediatelyAndDoesNotAliasTheCaller() {
        val data = byteArrayOf(1, 2, 3, 4)
        queue.offer(data, 19L, 3)
        data.fill(0)
        val chunk = requireNotNull(queue.poll())
        assertEquals(4, chunk.size)
        assertArrayEquals(byteArrayOf(1, 2, 3, 4), chunk.data)
        assertEquals(19L, chunk.atUs)
        assertNull(queue.poll())
    }

    @Test fun halfSecondOfInterleavedTrackBoundariesIsSampleExact() {
        val samples = ByteArray(24_000 * 4) { (it % 253).toByte() }
        var from = 0
        repeat(75) {
            for (length in listOf(11, 309)) {
                queue.offer(samples.copyOfRange(from * 4, (from + length) * 4), at(from), 5)
                from += length
            }
        }
        assertEquals(0L, queue.droppedFrames)
        var pos = 0
        while (true) {
            val chunk = queue.poll() ?: break
            assertTrue(chunk.size in 4..8192)
            assertEquals(5L, chunk.epoch)
            assertEquals(at(pos / 4).toDouble(), chunk.atUs.toDouble(), 1.0)
            assertArrayEquals(samples.copyOfRange(pos, pos + chunk.size), chunk.data.copyOf(chunk.size))
            pos += chunk.size
        }
        assertEquals(samples.size, pos)
    }

    @Test fun separateCaptureTimesStaySeparateAndAReplacementCannotInheritPcm() {
        queue.offer(ByteArray(128), at(0), 1)
        queue.offer(ByteArray(128), at(33), 1)
        assertEquals(128, queue.poll()!!.size)
        assertEquals(at(33), queue.poll()!!.atUs)
        queue.offer(ByteArray(128), at(65), 1)
        queue.offer(ByteArray(64) { 42 }, at(97), 2)
        val fresh = queue.poll()!!
        assertEquals(2L, fresh.epoch)
        assertEquals(at(97), fresh.atUs)
        assertArrayEquals(ByteArray(64) { 42 }, fresh.data)
        assertEquals(0L, queue.droppedFrames)
        assertNull(queue.poll())
    }

    @Test fun overflowEvictsOnlyTheOldestSamplesAndKeepsAnAccurateTimestamp() {
        repeat(36) { n -> queue.offer(ByteArray(1024 * 4) { n.toByte() }, at(n * 1024), 1) }
        assertEquals(4096L, queue.droppedFrames)
        repeat(16) {
            val chunk = queue.poll()!!
            assertEquals(8192, chunk.size)
            assertEquals(at(4096 + it * 2048), chunk.atUs)
            assertEquals((4 + it * 2).toByte(), chunk.data.first())
            assertEquals((5 + it * 2).toByte(), chunk.data.last())
        }
        assertNull(queue.poll())
    }

    @Test fun rejectedInputAndLateCallsAfterCloseCannotReachEncoder() {
        for (size in intArrayOf(0, 3, 7, 192004)) queue.offer(ByteArray(size), at(0), 1)
        assertNull(queue.poll())
        queue.offer(ByteArray(100), at(0), 1)
        queue.close()
        queue.offer(ByteArray(12), at(0), 2)
        assertNull(queue.poll(10))
    }
}
