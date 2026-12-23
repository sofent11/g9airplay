package dev.carbridge.rx

import android.os.Build
import app.ft.projection.VideoPlan
import com.shilapi.xcertplay.airplay.AudioCodecKind
import com.shilapi.xcertplay.airplay.AudioFormat
import com.shilapi.xcertplay.airplay.AudioStream
import com.shilapi.xcertplay.airplay.AudioStreamId
import com.shilapi.xcertplay.airplay.ScreenStream
import com.shilapi.xcertplay.airplay.currentScreenListener
import java.io.DataInputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicInteger

/**
 * Only for a disposable Android SDK emulator. A local Swift peer supplies synthetic screen
 * and audio packets with independent test keys. The production DiPlay receivers own parsing,
 * decryption and callbacks. No USB, accessory identity, pairing or vehicle credentials.
 */
class SimulatorPhone(private val plan: VideoPlan, private val events: PhoneSession.Listener, private val port: Int) :
    PhoneSession {
    private val link = Socket()
    private val worker = Thread(::receive, "CarBridge-Simulator")
    private val hid = LocalHid(plan.streamWidth, plan.streamHeight)
    @Volatile private var closed = false
    @Volatile var error: String? = null
        private set
    val invalidPackets = AtomicInteger()
    val requests = AtomicInteger()
    override val source = CarPlaySource { contacts ->
        hid.encode(contacts)
        command(byteArrayOf(72) + checkNotNull(hid.report))
        true
    }

    override fun start() {
        check(Build.HARDWARE == "ranchu" && port in 1024..65535)
        worker.start()
    }

    @Synchronized private fun command(data: ByteArray) = link.getOutputStream().write(data)
    fun finish() = command(byteArrayOf(81))

    override fun close() {
        closed = true
        worker.interrupt()
        link.close()
        source.close()
    }

    private fun audio(stream: AudioStream, prompt: Boolean): Int {
        val id = if (prompt) AudioStreamId(101, "default") else AudioStreamId(100, "media")
        val format = AudioFormat(AudioCodecKind.LPCM, if (prompt) 24000 else 48000, if (prompt) 1 else 2,
            id.type, id.audioType)
        return stream.listen(object : AudioStream.Listener {
            override fun onStarted(firstSample: Int) = source.onAudioStarted(id, format, firstSample)
            override fun onRtp(rtp: ByteArray, sample: Int) = source.onAudioRtp(id, format, rtp, sample)
            override fun onPacket(wire: ByteArray, rtp: ByteArray?, sample: Int?, error: Throwable?) {
                if (error != null) invalidPackets.incrementAndGet()
            }
        }).first
    }

    private fun receive() {
        try {
            link.tcpNoDelay = true
            link.soTimeout = 8000
            link.connect(InetSocketAddress("10.0.2.2", port), 5000)
            events.ready()
            val deadline = System.nanoTime() + 5_000_000_000L
            while (!source.hasVideoOutput(110)) {
                check(System.nanoTime() < deadline) { "Phone output unavailable" }
                Thread.sleep(10)
            }
            command(ByteBuffer.allocate(8).putInt(0x47394c32).putShort(plan.streamWidth.toShort())
                .putShort(plan.streamHeight.toShort()).array())
            val input = DataInputStream(link.getInputStream().buffered())
            fun key(): ByteArray {
                check(input.readUnsignedByte() == 0 && input.readInt() == 32)
                return ByteArray(32).also(input::readFully)
            }
            val loopback = InetAddress.getByName("::1")
            ScreenStream(key(), loopback).use { screen ->
                AudioStream(key(), 100).use { music ->
                    AudioStream(key(), 101).use { prompt ->
                        val musicPort = audio(music, false)
                        val promptPort = audio(prompt, true)
                        val listener = currentScreenListener(110, source) { !closed }
                        val screenPort = screen.listen(object : ScreenStream.Listener by listener {
                            override fun onClosed(cause: Throwable?) {
                                if (!closed && cause != null) error = "Screen: ${cause.javaClass.simpleName}"
                            }
                        })
                        source.setVideoRecoveryHandler(110) {
                            requests.incrementAndGet()
                            command(byteArrayOf(75))
                        }
                        DatagramSocket().use { udp ->
                            Socket(loopback, screenPort).use { video ->
                                video.tcpNoDelay = true
                                val output = video.getOutputStream()
                                // Start the Swift media clock only once all three receivers are listening.
                                command(byteArrayOf(82)) // R
                                while (!closed) {
                                    val kind = input.readUnsignedByte()
                                    val size = input.readInt()
                                    check(size in 0..4_194_304)
                                    val body = ByteArray(size).also(input::readFully)
                                    when (kind) {
                                        1 -> output.write(body)
                                        2, 3 -> udp.send(DatagramPacket(body, size, loopback,
                                            if (kind == 2) musicPort else promptPort))
                                        4 -> source.onAudioDuck(body.single().toInt() != 0)
                                        5 -> break
                                        else -> error("Unexpected simulator channel")
                                    }
                                }
                            }
                        }
                    }
                }
            }
            if (!closed) events.ended("模拟 iPhone 已断开")
        } catch (e: Exception) {
            if (!closed) {
                error = e.toString()
                events.ended("模拟器通信失败 · ${e.javaClass.simpleName}")
            }
        }
    }
}
