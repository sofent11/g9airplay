package app.ft.iccoa

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Reproduce a delayed encoder worker while the two-track mixer catches up in small blocks. */
class AacBurstTest {
    @Test fun delayedWorkerPreserves240msOfFragmentedMusicAndPrompts() {
        val blocked = CountDownLatch(1)
        val release = CountDownLatch(1)
        val restored = CountDownLatch(11)
        val failure = AtomicReference<String>()
        val stamps = CopyOnWriteArrayList<Long>()
        IccoaAacEncoder({ _, pts, epoch ->
            if (epoch != 7L) failure.set("wrong epoch")
            stamps.add(pts)
            blocked.countDown()
            if (!release.await(4, TimeUnit.SECONDS)) failure.set("producer stalled")
            restored.countDown()
        }, failure::set).use { encoder ->
            var frame = 0L
            fun submit(count: Int) {
                encoder.pcm(ByteArray(count * 4) { (frame + it).toByte() },
                    1_000_000 + frame * 1_000_000 / 48000, 7)
                frame += count
            }
            try {
                repeat(6) { submit(1024) }
                assertTrue("No AAC from Android", blocked.await(4, TimeUnit.SECONDS))
                // Two 150 Hz tracks whose packet boundaries are 11 samples apart.
                repeat(36) {
                    submit(11)
                    submit(309)
                }
            } finally {
                release.countDown()
            }
            assertEquals("PCM lost during 240 ms burst", 0L, encoder.droppedFrames)
            assertTrue("No AAC after burst", restored.await(4, TimeUnit.SECONDS))
            assertNull(failure.get())
            assertTrue(stamps.zipWithNext().all { (a, b) -> b - a in 21332L..21335L })
        }
    }
}
