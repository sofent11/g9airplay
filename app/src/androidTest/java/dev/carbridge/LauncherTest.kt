package dev.carbridge

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.*
import android.os.*
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.EditText
import android.widget.TextView
import androidx.test.platform.app.InstrumentationRegistry
import app.ft.iccoa.IccoaEvidence
import app.ft.iccoa.IccoaVehicleStores
import app.ft.iccoa.rememberEmulatorPeer
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.util.concurrent.CompletableFuture
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

/** Opt-in with GattPeerTest running on a second disposable SDK emulator. */
class LauncherTest {
    private val test = InstrumentationRegistry.getInstrumentation()
    private val context = test.targetContext

    private fun <T> main(block: () -> T): T {
        val task = FutureTask(block)
        test.runOnMainSync(task)
        return task.get()
    }

    @SuppressLint("MissingPermission")
    private fun fixtureAddress(): String {
        val scanner = requireNotNull(context.getSystemService(BluetoothManager::class.java).adapter.bluetoothLeScanner)
        val result = CompletableFuture<String>()
        val uuid = ParcelUuid.fromString(IccoaEvidence.ADVERTISED_SERVICE)
        val scan = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, item: ScanResult) {
                val marker = item.scanRecord?.getServiceData(uuid)
                if (marker != null && marker.contentEquals("G9TEST".toByteArray())) result.complete(item.device.address)
            }
            override fun onScanFailed(errorCode: Int) { result.completeExceptionally(IllegalStateException("BLE scan $errorCode")) }
        }
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        scanner.startScan(null, settings, scan)
        try { return result.get(15, TimeUnit.SECONDS) } finally { scanner.stopScan(scan) }
    }

    private fun launcher() = Intent(context, MainActivity::class.java)
        .setAction(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    @Test fun launcherQuickRejectPinManualSearchAndForget() {
        assumeTrue(Build.HARDWARE == "ranchu" && InstrumentationRegistry.getArguments().getString("peer") == "yes")
        check(!IccoaVehicleStores.hasPairing(context)) { "Use a fresh, unpaired emulator" }
        val peer = fixtureAddress()
        val bound = CompletableFuture<BridgeService>()
        val binding = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                bound.complete((binder as BridgeService.LocalBinder).service)
            }
            override fun onServiceDisconnected(name: ComponentName) = Unit
        }
        check(context.bindService(Intent(context, BridgeService::class.java), binding, Context.BIND_AUTO_CREATE))
        val bridge = bound.get(5, TimeUnit.SECONDS)
        val wasAuto = main { bridge.automatic }
        var activity: MainActivity? = null
        try {
            rememberEmulatorPeer(context, peer)
            main { bridge.automatic = true }
            val ui = test.startActivitySync(launcher().addFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
            activity = ui
            fun click(id: Int) = main {
                val button = ui.findViewById<View>(id)
                check(button.isEnabled && button.isShown)
                button.performClick()
            }
            fun await(timeout: Long = 18_000, condition: () -> Boolean) {
                val until = SystemClock.elapsedRealtime() + timeout
                while (!main(condition)) {
                    if (SystemClock.elapsedRealtime() > until) fail(main { bridge.report() })
                    SystemClock.sleep(40)
                }
            }
            val wifi = InstrumentationRegistry.getArguments().getString("wifi")
            if (wifi != null) {
                await { bridge.active && bridge.status.contains("车机 Wi-Fi") }
                val start = SystemClock.elapsedRealtime()
                if (wifi == "cancel" || wifi == "offline") {
                    // The isolated emulator AP has no ICCOA server. Only its test dialog is eligible.
                    val labels = if (wifi == "offline") listOf("Connect", "连接") else listOf("Cancel", "取消")
                    while (true) {
                        val dialog = test.uiAutomation.rootInActiveWindow
                        if (dialog?.packageName?.toString() == "com.android.settings" &&
                            dialog.findAccessibilityNodeInfosByText("G9_TEST_AP").any { it.text?.toString() == "G9_TEST_AP" }) {
                            val button = labels.flatMap(dialog::findAccessibilityNodeInfosByText)
                                .firstOrNull { node -> node.isEnabled && node.isClickable &&
                                    labels.any { it.equals(node.text?.toString(), ignoreCase = true) } }
                            if (button?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true) break
                        }
                        check(SystemClock.elapsedRealtime() - start < 12_000) { "Wi-Fi prompt missing" }
                        SystemClock.sleep(100)
                    }
                }
                if (wifi == "offline") {
                    await(35_000) { bridge.retrying }
                    val report = main { bridge.report() }
                    assertTrue(report, report.contains("已接入车机 Wi-Fi") && report.contains("tcp-connect"))
                    assertFalse(report.contains("快速认证已确认"))
                    click(R.id.action)
                } else {
                    await(70_000) { !bridge.active && bridge.status.contains("连接已取消") }
                    val elapsed = SystemClock.elapsedRealtime() - start
                    if (wifi == "cancel") assertTrue(elapsed < 25_000) else assertTrue(elapsed >= 55_000)
                }
                SystemClock.sleep(2300)
                val report = main { bridge.report() }
                assertTrue(main { !bridge.active && !bridge.retrying && bridge.paired })
                assertTrue(report.contains("发起 1 次"))
                assertFalse(report.contains("G9_TEST_") || report.contains("fixture-only") || report.contains(peer))
                return
            }
            await { bridge.needsPin && bridge.status.contains("快速连接未确认") }
            assertTrue(main { bridge.paired && bridge.active && !bridge.retrying })
            assertTrue(main { ui.findViewById<TextView>(R.id.hint).text.contains("快速连接未确认") })
            assertTrue(main { ui.findViewById<EditText>(R.id.pin).isShown })
            val code = "123456" // Synthetic UI entry sent once to the rejecting fixture.
            main { ui.findViewById<EditText>(R.id.pin).setText(code) }
            click(R.id.submit)
            await { bridge.needsPin && bridge.status.contains("拒绝了配对码") }
            assertTrue(main { ui.findViewById<EditText>(R.id.pin).text.isEmpty() })
            assertTrue(main { ui.findViewById<TextView>(R.id.hint).text.contains("拒绝了配对码") })
            click(R.id.action)
            val report = main { bridge.report() }
            assertFalse(report.contains(code) || report.contains(peer, ignoreCase = true))
            click(R.id.autoConnect)
            assertFalse(main { bridge.automatic })
            context.startActivity(launcher().addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP))
            test.waitForIdleSync()
            SystemClock.sleep(300)
            assertFalse(main { bridge.active })
            click(R.id.manual)
            await {
                val list = ui.findViewById<android.view.ViewGroup>(R.id.peers)
                (0 until list.childCount).any { (list.getChildAt(it) as TextView).text.contains(peer) }
            }
            click(R.id.action)
            main { bridge.forget() }
            assertTrue(main { !bridge.paired && bridge.remembered == null })
            assertNull(context.getSharedPreferences("field", Context.MODE_PRIVATE).getString("last_report", null))
        } finally {
            main {
                bridge.disconnect()
                bridge.forget()
                bridge.automatic = wasAuto
                activity?.finish()
            }
            context.unbindService(binding)
        }
    }
}
