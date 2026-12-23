package dev.carbridge.rx

import android.content.res.AssetManager
import android.media.MediaExtractor
import android.media.MediaFormat
import com.shilapi.xcertplay.airplay.*
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.security.SecureRandom

/** Local media peer for the existing projection test. Synthetic tones and a fresh test session only. */
class BufferedMusicPeer(source: CarPlaySource) : AutoCloseable {
    private val loop = InetAddress.getByName("127.0.0.1")
    private val engine = CarPlayMediaEngine(source, microphoneEnabled = false)
    private val config = AirPlayConfig("Test", "02:00:00:00:00:01", "02:00:00:00:00:01", "950.7.1",
        AirPlayDisplayConfig(1920, 1080, fps = 30), mainBufferedAudio = true, apac51 = true)
    private val session = ServerSocket(0, 1, loop).use { server ->
        Socket(loop, server.localPort).use {
            AirPlaySession(server.accept(), config, AirPlayIdentity.generate(), PairingStore(), null,
                object : AirPlaySessionListener {}, engine)
        }
    }
    private var data: Socket? = null

    fun start(assets: AssetManager) {
        check("mainBuffered" in session.negotiateFeatures(listOf("mainBuffered")))
        val key = ByteArray(32).also(SecureRandom()::nextBytes)
        val setup = requireNotNull(engine.onBufferedAudio(session, mapOf(
            "type" to 103, "audioType" to "media", "audioMode" to "default", "spf" to 1024, "shk" to key,
            "audioFormat" to 0L, "packetFormatAPAP" to true, "audioFormatIndex" to 65)))
        check(setup["audioBufferSize"] == 21_168_000)
        val socket = Socket(loop, setup["dataPort"] as Int).also { data = it }
        val stream = DataOutputStream(socket.getOutputStream().buffered())
        var seq = 0
        fun send(index: Int, cookie: ByteArray, frame: ByteArray) {
            val clock = ByteBuffer.allocate(15).putLong(seq * 1024L).putInt(48_000).put(0).putShort(seq.toShort()).array()
            val nonce = ByteBuffer.allocate(12).putInt(0).putLong(seq++.toLong()).array()
            val tlv = byteArrayOf(2, 1, index.toByte(), 8, 2, 4, 0, 18, cookie.size.toByte()) + cookie + 0.toByte()
            val body = AirPlayCrypto.chachaSeal(key, nonce, tlv + frame, clock.copyOf(12))
            stream.writeInt(4 + clock.size + body.size + 8)
            stream.write(clock)
            stream.write(body)
            stream.write(nonce, 4, 8)
        }

        DataInputStream(assets.open("apac51.tones")).use { reader ->
            fun field() = ByteArray(reader.readUnsignedShort()).also { reader.readFully(it) }
            val count = reader.readUnsignedShort()
            val cookie = field()
            check(count == 226)
            repeat(count) { send(65, cookie, field()) }
            check(reader.read() == -1)
        }
        // Follow the 5.1 track with ordinary AAC-LC on the SAME type-103 connection.
        val file = MediaExtractor()
        try {
            assets.openFd("receiver/g9-m2.mp4").use { file.setDataSource(it.fileDescriptor, it.startOffset, it.length) }
            val audio = (0 until file.trackCount).first {
                file.getTrackFormat(it).getString(MediaFormat.KEY_MIME) == MediaFormat.MIMETYPE_AUDIO_AAC
            }
            file.selectTrack(audio)
            val buffer = ByteBuffer.allocate(8192)
            repeat(22) {
                buffer.clear()
                val n = file.readSampleData(buffer, 0)
                send(23, byteArrayOf(0x11, 0x90.toByte()), buffer.array().copyOf(n))
                check(file.advance())
            }
        } finally { file.release() }
        stream.flush()
        val reply = engine.onBufferedAudioControl(session, "SETRATE",
            mapOf("rate" to 1, "mediaTimeValue" to 0L, "mediaTimeScale" to 48_000L))
        check(reply?.get("status") == 0 && reply["rtpTime"] == 0L)
    }

    override fun close() {
        session.close()
        data?.close()
    }
}
