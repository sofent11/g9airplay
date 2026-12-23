package dev.carbridge

import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import app.ft.iccoa.rtspHeader
import org.junit.Assert.assertEquals
import java.io.DataInputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer

internal val appleExtraLaps: Int
    get() = (InstrumentationRegistry.getArguments().getString("appleExtraLaps")?.toInt() ?: 0)
        .also { require(it in 0..15) }

internal fun withVehicle(local: InetAddress, display: String, output: OutputStream?,
                         smallWindow: Boolean = false, connect: (Int) -> Socket = { Socket(local, it) },
                         audioModes: String? = null,
                         scenario: Car.() -> Unit) {
    ServerSocket(0, 1, local).use { listener ->
        listener.soTimeout = 6000
        if (smallWindow) listener.receiveBufferSize = 8192
        connect(7236).use { rtsp ->
            connect(4321).use { uibc ->
                val car = Car(rtsp, uibc, output)
                car.setup(listener.localPort, display, audioModes)
                listener.accept().use { stream ->
                    check(stream.inetAddress == rtsp.inetAddress)
                    stream.soTimeout = 5000
                    car.input = DataInputStream(stream.getInputStream().buffered())
                    car.scenario()
                }
            }
        }
    }
}

/** One simulated RTSP/UIBC vehicle, used both locally and over emulator Wi-Fi. */
internal class Car(val rtsp: Socket, var touch: Socket, var file: OutputStream?) {
    var onPacket: ((ByteArray) -> Unit)? = null
    private val control = DataInputStream(rtsp.getInputStream())
    lateinit var input: DataInputStream
    private var sequence = 20
    private var previous: Int? = null
    private var videoTime: Int? = null
    private var firstTime: Int? = null
    private var sourceId: List<Byte>? = null
    var pictures = 0
    var heartbeats = 0
    var maxVideoGap = 0
    private var audioTime: Int? = null
    var maxAudioGap = 0

    fun answerHeartbeats() {
        while (control.available() > 0) {
            val (line, id) = control.rtspHeader()
            check(line.startsWith("GET_PARAMETER"))
            respond(id)
            heartbeats++
        }
    }

    /** Respond while receiving actual media. A null reply deliberately simulates a silent sink. */
    fun answerPlayback(value: String?): Boolean {
        if (control.available() == 0) return false
        val (line, id, body) = control.rtspHeader()
        check(line.startsWith("GET_PARAMETER"))
        // A long sweep can cross the 20 s M16 keepalive. It never requests a playback reading.
        if (body.isEmpty()) {
            respond(id)
            heartbeats++
            return false
        }
        check(body == "wfd2_audio_playback_status\r\n")
        if (value != null) respond(id, "wfd2_audio_playback_status: $value\r\n")
        return true
    }

    private fun send(data: String) = rtsp.getOutputStream().write(data.toByteArray())
    private fun respond(id: String, body: String = "") =
        send("RTSP/1.0 200 OK\r\nCSeq: $id\r\nContent-Length: ${body.length}\r\n\r\n$body")

    fun command(method: String, extra: String = "") {
        val request = sequence++
        send("$method * RTSP/1.0\r\nCSeq: $request\r\n$extra\r\n")
        while (true) {
            val (line, id) = control.rtspHeader()
            if (line.startsWith("GET_PARAMETER")) {
                respond(id)
                continue
            }
            check(line.contains("200") && id == request.toString())
            return
        }
    }

    fun setup(port: Int, display: String, audioModes: String? = null) {
        rtsp.soTimeout = 5000
        respond(control.rtspHeader().second)
        command("OPTIONS")
        respond(control.rtspHeader().second, "wfd_car_display_mode: display=$display;dpi=200;fps=30\r\n" +
            (audioModes?.let { "wfd_audio_codecs: $it\r\n" } ?: ""))
        repeat(2) { respond(control.rtspHeader().second) }
        command("SETUP", "Transport: RTP/AVP/TCP;unicast;client_port=$port\r\n")
        command("PLAY")
    }

    /** A TCP reset, distinct from the normal UIBC EOF that leaves video running. */
    fun resetTouch() {
        touch.setSoLinger(true, 0)
        touch.close()
    }

    fun input(cell: Int, action: Int) {
        val x = 180 + (cell - 1) % 3 * 360
        val y = 255 + (cell - 1) / 3 * 240
        val event = """{"type":1,"action":$action,"width":1080,"height":900,"x0":$x,"y0":$y}"""
        touch.getOutputStream().write(event.toByteArray())
    }

    fun tap(cell: Int) {
        input(cell, 0)
        input(cell, 1)
    }

    fun appleGestures() {
        for (cell in listOf(1, 9, 3, 7, 2, 8, 4, 6, 5)) {
            tap(cell)
            receive(pictures + 10)
        }
        input(1, 0)
        input(2, 2)
        input(2, 1)
        input(1, 0)
        for (action in listOf(261, 262)) {
            touch.getOutputStream().write("""{"type":1,"count":2,"action":$action,"width":1080,"height":900,"x0":180,"y0":200,"x1":900,"y1":750}""".toByteArray())
        }
        input(1, 1)
    }

    fun receiveWithHeartbeats(target: Int) {
        while (pictures < target) {
            receive(minOf(target, pictures + 12))
            answerHeartbeats()
        }
        check(heartbeats >= appleExtraLaps * 8 / 22) { "Missing RTSP heartbeat" }
    }

    fun receiveUntil(ms: Int) {
        while (videoTime == null || videoTime!! - firstTime!! < ms * 90) receive(pictures + 1)
    }

    fun receiveAudioFor(ms: Int) {
        val start = requireNotNull(audioTime)
        val deadline = SystemClock.elapsedRealtime() + ms + 5_000
        while (requireNotNull(audioTime) - start < ms * 90) {
            check(SystemClock.elapsedRealtime() < deadline) { "Audio stopped before the end of the sweep" }
            receive(pictures + 1)
        }
    }

    fun receive(target: Int) {
        val end = SystemClock.elapsedRealtime() + 5000 + (target - pictures) * 55
        do {
            val rtp = ByteArray(input.readUnsignedShort())
            input.readFully(rtp)
            assertEquals(33, rtp[1].toInt() and 127)
            assertEquals(0, (rtp.size - 12) % 188)
            val seq = (rtp[2].toInt() and 255) * 256 + (rtp[3].toInt() and 255)
            previous?.let { assertEquals((it + 1) and 65535, seq) }
            previous = seq
            val id = rtp.slice(8..11)
            sourceId?.let { assertEquals(it, id) }
            sourceId = id
            for (i in 12 until rtp.size step 188) {
                assertEquals(0x47, rtp[i].toInt())
                val pid = ((rtp[i+1].toInt() and 31) shl 8) or (rtp[i+2].toInt() and 255)
                if (rtp[i+1].toInt() and 64 == 0) continue
                val ticks = ByteBuffer.wrap(rtp).getInt(4)
                if (pid == 257) {
                    audioTime?.let {
                        check(ticks - it > 0) { "RTP audio clock reversed at picture $pictures" }
                        maxAudioGap = maxOf(maxAudioGap, ticks - it)
                    }
                    audioTime = ticks
                } else if (pid == 256) {
                    videoTime?.let {
                        check(ticks - it > 0) { "RTP video clock reversed at picture $pictures" }
                        maxVideoGap = maxOf(maxVideoGap, ticks - it)
                    }
                    if (firstTime == null) firstTime = ticks
                    videoTime = ticks
                    pictures++
                }
            }
            onPacket?.invoke(rtp)
            file?.write(rtp, 12, rtp.size - 12)
            check(SystemClock.elapsedRealtime() < end) { "Pictures stalled at $pictures" }
            if (pictures >= target && rtp[1].toInt() and 128 != 0) return
        } while (true)
    }
}
