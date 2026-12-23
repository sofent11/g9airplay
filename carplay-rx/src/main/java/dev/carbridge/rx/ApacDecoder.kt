package dev.carbridge.rx

/** 48 kHz, interleaved PCM16LE, MPEG 5.1 D. Owned and closed on the audio pump worker. */
internal class ApacDecoder(config: ByteArray) : AutoCloseable {
    private var handle = if (available) create(config) else 0L

    init { require(handle != 0L) { "Unsupported APAC channel configuration" } }

    fun decode(packet: ByteArray): ByteArray? = decodeFrame(handle, packet)

    override fun close() {
        if (handle != 0L) dispose(handle)
        handle = 0
    }

    private external fun create(config: ByteArray): Long
    private external fun decodeFrame(handle: Long, packet: ByteArray): ByteArray?
    private external fun dispose(handle: Long)

    companion object {
        val available = try {
            System.loadLibrary("carbridge_apac")
            true
        } catch (_: UnsatisfiedLinkError) { false }
    }
}
