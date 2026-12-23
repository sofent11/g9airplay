package dev.carbridge

import android.app.Activity
import android.content.*
import android.os.*
import app.ft.iccoa.openTestVehicle
import dev.carbridge.rx.SimulatorPhone
import java.io.File

/** A shell-only launcher for measuring the foreground service without an instrumentation process. */
class LabSender : Activity(), ServiceConnection {
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        check(Build.HARDWARE == "ranchu")
        check(bindService(Intent(this, BridgeService::class.java), this, BIND_AUTO_CREATE))
    }

    override fun onServiceDisconnected(name: ComponentName) = Unit

    override fun onServiceConnected(name: ComponentName, binder: IBinder) {
        val bridge = (binder as BridgeService.LocalBinder).service
        val peer = requireNotNull(intent.getStringExtra("vehicleIp"))
        val port = intent.getIntExtra("applePort", -1)
        val laps = intent.getIntExtra("appleExtraLaps", -1)
        check(port in 1024..65535 && laps in 0..15 && !bridge.active && !bridge.paired)
        val wifi = emulatorWifi(this, peer)
        bridge.select(SourceMode.GRID)
        bridge.automatic = true
        bridge.toneEnabled = true
        bridge.prepareSender(quick = true) { link, _ -> link.openTestVehicle(wifi, peer) }
        startService(Intent(this, BridgeService::class.java))
        unbindService(this)
        moveTaskToBack(true)
        Session(bridge, port, laps, intent.getBooleanExtra("startupReset", false)).run()
    }

    private class Session(val bridge: BridgeService, val port: Int, laps: Int, startupReset: Boolean) : Runnable {
        private val main = Handler(Looper.getMainLooper())
        private val limit = SystemClock.elapsedRealtime() + 65000L + laps * 8000L
        private val beforeReset = if (startupReset) 0 else 27
        private val finalTouches = if (startupReset) 25 else 29
        private val finalPicture = if (startupReset) 268 else 168 + laps * 240
        private var phone: SimulatorPhone? = null
        private var ready = false
        private var interrupted = false
        private var finished = false
        private fun write(name: String) = File(bridge.cacheDir, "$name.txt").writeText(bridge.report())
        override fun run() {
            if (!bridge.active || SystemClock.elapsedRealtime() > limit) {
                if (bridge.active) bridge.disconnect()
                write("g9-apple-resume")
                return
            }
            if (phone == null && bridge.usbAvailable && bridge.stats.video >= 12) {
                bridge.startPhone { plan, events -> SimulatorPhone(plan, events, port).also { phone = it } }
            }
            if (!ready && bridge.projecting && (bridge.live?.keys ?: 0) > 0) {
                File(bridge.cacheDir, "g9-apple-ready").writeText("IDR")
                ready = true
            }
            if (!interrupted && bridge.retrying && bridge.live?.touches == beforeReset) {
                write("g9-apple")
                interrupted = true
            }
            if (!finished && interrupted && bridge.stats.video >= finalPicture && bridge.live?.touches == finalTouches) {
                val peer = requireNotNull(phone)
                Thread({ runCatching { peer.finish() } }, "Lab-finish").start()
                finished = true
            }
            main.postDelayed(this, 20)
        }
    }
}
