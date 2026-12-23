package dev.carbridge

import android.content.ClipboardManager
import android.os.Build
import android.os.SystemClock
import android.view.View
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** No car or USB permission needed. Use a disposable emulator because we exercise the clipboard. */
class CarUsbProbeTest {
    private fun MainActivity.tap(id: Int) {
        val button = findViewById<View>(id)
        assertTrue(button.isShown && button.isEnabled && button.performClick())
    }

    private fun MainActivity.result() = findViewById<TextView>(R.id.carUsbResult).text.toString()

    private fun ActivityScenario<MainActivity>.waitForSample() {
        val deadline = SystemClock.elapsedRealtime() + 5000
        while (SystemClock.elapsedRealtime() < deadline) {
            var ready = false
            onActivity { ready = it.result().contains("Wi-Fi 与热点并发") }
            if (ready) return
            SystemClock.sleep(40)
        }
        fail("No USB report")
    }

    @Test fun disconnectedProbeStopsAndExportsLastSample() {
        assumeTrue(Build.HARDWARE == "ranchu")
        ActivityScenario.launch(MainActivity::class.java).use { scene ->
            scene.onActivity {
                assertNull(it.findViewById<View>(R.id.carUsb))
                it.tap(R.id.debug)
                assertFalse(it.findViewById<View>(R.id.carUsbResult).isShown)
                it.tap(R.id.carUsb)
                assertEquals(it.getString(R.string.car_usb_stop), it.findViewById<TextView>(R.id.carUsb).text)
            }
            scene.waitForSample()
            var saved = ""
            scene.onActivity {
                it.tap(R.id.carUsb)
                saved = it.result()
                assertTrue(saved.contains("手机能力"))
                if (Build.VERSION.SDK_INT < 30) assertTrue(saved.contains("Wi-Fi 与热点并发未知"))
                it.tap(R.id.copy)
                val clip = it.getSystemService(ClipboardManager::class.java).primaryClip
                assertTrue(clip!!.getItemAt(0).text.toString().contains("车机 USB 检测（最近一次）\n$saved"))
            }
            scene.recreate()
            scene.onActivity {
                assertEquals(saved, it.result())
                assertEquals(it.getString(R.string.car_usb_start), it.findViewById<TextView>(R.id.carUsb).text)
            }
        }
    }

    @Test fun leavingDebugCancelsProbeAndAllowsAnotherRun() {
        assumeTrue(Build.HARDWARE == "ranchu")
        ActivityScenario.launch(MainActivity::class.java).use { scene ->
            scene.onActivity { it.tap(R.id.debug); it.tap(R.id.carUsb) }
            scene.waitForSample()
            var saved = ""
            scene.onActivity {
                saved = it.result()
                it.tap(R.id.back)
                it.tap(R.id.debug)
                assertEquals(it.getString(R.string.car_usb_start), it.findViewById<TextView>(R.id.carUsb).text)
            }
            SystemClock.sleep(1200)
            scene.onActivity {
                assertEquals(saved, it.result())
                it.tap(R.id.carUsb)
                assertEquals("", it.result())
            }
            scene.waitForSample()
            scene.onActivity { it.tap(R.id.carUsb) }
        }
    }
}
