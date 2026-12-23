package dev.carbridge

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaFormat
import android.net.ConnectivityManager
import android.os.Build
import android.os.SystemClock
import android.view.Gravity
import android.view.Surface
import android.view.TextureView
import android.view.WindowManager
import android.widget.FrameLayout
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** Optional independent display. There is no USB or phone fixture on this device. */
class VehicleTest {
    private val test = InstrumentationRegistry.getInstrumentation()
    private val context = test.targetContext
    private lateinit var view: TextureView

    @Test fun receiveOverWifi() {
        val args = InstrumentationRegistry.getArguments()
        val sender = args.getString("senderIp")
        assumeTrue(Build.HARDWARE == "ranchu" && sender != null)
        val network = emulatorWifi(context, requireNotNull(sender))
        val peer = InetAddress.getByName(sender)
        val local = requireNotNull(context.getSystemService(ConnectivityManager::class.java)
            .getLinkProperties(network)).linkAddresses.map { it.address }.filterIsInstance<Inet4Address>().single()
        check(local != peer)
        val height = if (args.getString("appleHeight") == "720") 720 else 1080
        val display = if (height == 720) "1280:720" else "2764:1426"
        val activity = test.startActivitySync(Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
        val ready = CompletableFuture<Surface>()
        test.runOnMainSync {
            activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            view = TextureView(activity)
            view.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(texture: SurfaceTexture, w: Int, h: Int) {
                    ready.complete(Surface(texture))
                }
                override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, w: Int, h: Int) = Unit
                override fun onSurfaceTextureUpdated(texture: SurfaceTexture) = Unit
                override fun onSurfaceTextureDestroyed(texture: SurfaceTexture) = true
            }
            val width = activity.resources.displayMetrics.widthPixels
            val frame = FrameLayout(activity)
            frame.setBackgroundColor(Color.BLACK)
            frame.addView(view, FrameLayout.LayoutParams(width, width * 9 / 16, Gravity.CENTER))
            activity.setContentView(frame)
        }
        val surface = ready.get(5, TimeUnit.SECONDS)
        try {
            fun connect(port: Int): Socket {
                val deadline = SystemClock.elapsedRealtime() + 12000
                while (true) {
                    val socket = network.socketFactory.createSocket()
                    try {
                        socket.tcpNoDelay = true
                        socket.connect(InetSocketAddress(peer, port), 500)
                        check(socket.localAddress == local)
                        return socket
                    } catch (e: IOException) {
                        socket.close()
                        if (SystemClock.elapsedRealtime() > deadline) throw e
                        SystemClock.sleep(80)
                    }
                }
            }

            fun drive(name: String, actions: Car.() -> Unit) {
                VehicleDecoder(height, surface).use { decoder ->
                    val capture = File(context.cacheDir, "$name.ts")
                    capture.outputStream().buffered().use { file ->
                        withVehicle(local, display, file, connect = ::connect) {
                            onPacket = decoder::packet
                            actions()
                            decoder.finish()
                            check(decoder.rendered == pictures) {
                                "Decoded ${decoder.rendered} of $pictures"
                            }
                            File(context.cacheDir, "$name-car.txt").writeText(
                                "Wi-Fi $peer → $local, ${height}p, decoded ${decoder.rendered} of $pictures live frames, " +
                                    "$heartbeats RTSP heartbeats\n")
                        }
                    }
                }
            }

            if (args.getString("startupReset") == "true") {
                drive("g9-apple") {
                    receive(12)
                    SystemClock.sleep(480) // Grid switched, Swift still waiting to send its first IDR.
                    resetTouch()
                    SystemClock.sleep(240) // Keep RTSP open until the reset reaches the sender.
                }
                drive("g9-apple-resume") {
                    receive(42)
                    appleGestures()
                    receive(239)
                    snapshot("g9-apple-resume")
                    receive(305)
                    tap(7)
                    receive(330)
                    command("TEARDOWN")
                }
                return
            }

            drive("g9-apple") {
                receive(52)
                appleGestures()
                receive(235)
                snapshot("g9-apple")
                receive(303)
                input(4, 0)
                receive(310)
                rtsp.close() // drop without TEARDOWN while a finger is still down
                SystemClock.sleep(300)
            }
            drive("g9-apple-resume") {
                receive(35)
                tap(5)
                receive(125)
                snapshot("g9-apple-resume")
                val extra = 240 * appleExtraLaps
                receiveWithHeartbeats(205 + extra)
                tap(7)
                receive(225 + extra)
                command("TEARDOWN")
            }
        } finally {
            surface.release()
            test.runOnMainSync { activity.finish() }
        }
    }

    private fun snapshot(name: String) {
        var picture: Bitmap? = null
        test.runOnMainSync { picture = view.bitmap }
        val image = requireNotNull(picture)
        try {
            // Inspect pixels from the real decoder surface on the receiving Android device.
            for (i in 0..8) {
                val pixel = image.getPixel((10 + i % 3 * 51) * image.width / 160,
                    (15 + i / 3 * 23) * image.height / 90)
                check(Color.green(pixel) > 160 && Color.red(pixel) < 145 && Color.blue(pixel) > 110) {
                    "Tile ${i + 1} not lit in $name: ${Integer.toHexString(pixel)}"
                }
            }
            File(context.cacheDir, "$name.png").outputStream().use {
                check(image.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally {
            image.recycle()
        }
    }
}

/** The muxer sends one Annex B access unit per video PES, marked on its last RTP packet. */
private class VehicleDecoder(height: Int, surface: Surface) : Closeable {
    private val codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
    private val access = ByteArrayOutputStream()
    private val info = MediaCodec.BufferInfo()
    private var submitted = 0
    var rendered = 0
        private set

    init {
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, height * 16 / 9, height)
        codec.configure(format, surface, null, 0)
        codec.start()
    }

    fun packet(rtp: ByteArray) {
        for (i in 12 until rtp.size step 188) {
            val flags = rtp[i + 1].toInt()
            if (flags and 31 != 1 || rtp[i + 2].toInt() != 0) continue // video PID 256
            val control = rtp[i + 3].toInt()
            if (control and 16 == 0) continue
            var pos = i + 4
            if (control and 32 != 0) pos += 1 + (rtp[pos].toInt() and 255)
            if (flags and 64 != 0) pos += 9 + (rtp[pos + 8].toInt() and 255)
            access.write(rtp, pos, i + 188 - pos)
        }
        if (rtp[1].toInt() and 128 == 0 || access.size() == 0) return
        drain()
        val idx = codec.dequeueInputBuffer(300000)
        check(idx >= 0) { "Decoder backpressure at frame $submitted" }
        requireNotNull(codec.getInputBuffer(idx)).put(access.toByteArray())
        codec.queueInputBuffer(idx, 0, access.size(), submitted++ * 1000000L / 30, 0)
        access.reset()
        drain()
    }

    fun finish() {
        drain()
        val idx = codec.dequeueInputBuffer(500000)
        check(idx >= 0)
        codec.queueInputBuffer(idx, 0, 0, submitted * 1000000L / 30, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
        drain(end = true)
    }

    private fun drain(end: Boolean = false) {
        while (true) {
            val index = codec.dequeueOutputBuffer(info, if (end) 1500000 else 0)
            if (index == MediaCodec.INFO_TRY_AGAIN_LATER) {
                check(!end) { "No decoder EOS at $rendered of $submitted" }
                return
            }
            if (index >= 0) {
                val eos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                val picture = !eos || info.size > 0
                codec.releaseOutputBuffer(index, picture)
                if (picture) rendered++
                if (eos) return
            }
        }
    }

    override fun close() = codec.release()
}
