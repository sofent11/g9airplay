package dev.carbridge.rx

import android.app.PendingIntent
import android.content.Intent
import android.hardware.usb.UsbManager
import android.os.Build
import androidx.test.platform.app.InstrumentationRegistry
import com.shilapi.xcertplay.transport.UsbPermissionBroadcast
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** Real Android PendingIntent and receiver delivery. Only UsbManager's device grant is simulated. */
class UsbPermissionTest {
    private val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext

    @Test(timeout = 8000) fun callbackWithoutExtrasRechecksOriginalDevice() {
        var granted = false
        val result = UsbPermissionBroadcast.awaitGrant(app, { granted }) { reply ->
            assertEquals(app.packageName, reply.creatorPackage)
            if (Build.VERSION.SDK_INT >= 31) assertTrue(reply.isImmutable)
            granted = true
            reply.send()
        }
        assertTrue(result)
    }

    @Test(timeout = 8000) fun grantExtraCannotAuthorizeAnUnpermittedDevice() {
        val result = UsbPermissionBroadcast.awaitGrant(app, { false }) { reply ->
            reply.send(app, 0, Intent().putExtra(UsbManager.EXTRA_PERMISSION_GRANTED, true))
        }
        assertFalse(result)
    }

    @Test(timeout = 8000) fun authorizedDeviceIsNotPromptedAgain() {
        assertTrue(UsbPermissionBroadcast.awaitGrant(app, { true }) { fail("Duplicate permission request") })
    }

    @Test(timeout = 10000) fun cancelOnUnplugInvalidatesOnlyTheOldRequest() {
        val first = CompletableFuture<PendingIntent>()
        val stopped = CompletableFuture<Unit>()
        val worker = Thread {
            try {
                UsbPermissionBroadcast.awaitGrant(app, { false }) { first.complete(it) }
                stopped.completeExceptionally(AssertionError("Still waiting on a disconnected device"))
            } catch (_: InterruptedException) {
                stopped.complete(Unit)
            } catch (e: Throwable) {
                stopped.completeExceptionally(e)
            }
        }
        worker.start()
        try {
            val old = first.get(3, TimeUnit.SECONDS)
            var granted = false
            assertTrue(UsbPermissionBroadcast.awaitGrant(app, { granted }) { current ->
                assertNotEquals(old, current)
                worker.interrupt()
                stopped.get(3, TimeUnit.SECONDS)
                assertThrows(PendingIntent.CanceledException::class.java) { old.send() }
                granted = true
                current.send()
            })
        } finally {
            worker.interrupt()
            worker.join(1000)
        }
    }
}
