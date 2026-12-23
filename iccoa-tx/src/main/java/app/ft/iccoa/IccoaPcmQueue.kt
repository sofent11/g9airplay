package app.ft.iccoa

import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * The mixer splits at every music and prompt boundary, sometimes a few samples apart.
 * Pack only adjacent, still-queued samples. Never wait to fill an AAC input buffer.
 * Keep the original limit of 16 × 2048 PCM frames (683 ms at 48 kHz) for either layout.
 */
internal class IccoaPcmQueue(private val stride: Int = 4) {
    private val capacity = 2048 * stride
    class Chunk(var data: ByteArray, val atUs: Long, val epoch: Long) {
        var size = data.size
    }

    private val lock = ReentrantLock()
    private val available = lock.newCondition()
    private val chunks = ArrayDeque<Chunk>()
    private var closed = false
    @Volatile var droppedFrames = 0L
        private set

    fun offer(data: ByteArray, ptsUs: Long, epoch: Long) {
        if (data.size !in stride..(48000 * stride) || data.size % stride != 0) return
        lock.withLock {
            if (closed) return
            // A switch or a broken GOP retires the previous epoch. Its audio cannot be played.
            val tail = chunks.lastOrNull()
            var offset = 0
            if (tail != null && tail.epoch != epoch) {
                chunks.clear()
            } else if (tail != null && tail.size < capacity) {
                val endUs = tail.atUs + duration(tail.size)
                // The mixer rounds two absolute sample positions to whole microseconds.
                if (ptsUs in endUs - 1..endUs + 1) {
                    offset = minOf(capacity - tail.size, data.size)
                    if (tail.data.size < tail.size + offset) tail.data = tail.data.copyOf(capacity)
                    data.copyInto(tail.data, tail.size, 0, offset)
                    tail.size += offset
                }
            }
            while (offset < data.size) {
                if (chunks.size == 16) droppedFrames += chunks.removeFirst().size / stride
                val end = minOf(offset + capacity, data.size)
                chunks.addLast(Chunk(data.copyOfRange(offset, end), ptsUs + duration(offset), epoch))
                offset = end
            }
            available.signal()
        }
    }

    fun poll(timeoutMs: Long = 0): Chunk? = lock.withLock {
        if (chunks.isEmpty() && !closed && timeoutMs > 0) available.await(timeoutMs, TimeUnit.MILLISECONDS)
        chunks.removeFirstOrNull()
    }

    fun close() = lock.withLock {
        closed = true
        chunks.clear()
        available.signal()
    }

    private fun duration(bytes: Int) = bytes / stride * 1_000_000L / 48000
}
