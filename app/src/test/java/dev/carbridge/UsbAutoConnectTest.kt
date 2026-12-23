package dev.carbridge

import org.junit.Assert.*
import org.junit.Test

class UsbAutoConnectTest {
    private val auto = UsbAutoConnect()
    private fun next(enabled: Boolean = true, playing: Boolean = true, standby: Boolean = true,
                     busy: Boolean = false) = auto.candidate(enabled, playing, standby, busy)
    private fun attach(node: String? = "A") = auto.observe(node, negotiating = false)
    private fun starting(node: String? = "A") = auto.observe(node, negotiating = true)

    @Test fun iphoneFirstWaitsForPlay() {
        attach()
        assertNull(next(playing = false))
        assertEquals("A", next())
    }

    @Test fun carFirstWaitsForASinglePhone() {
        assertNull(next())
        attach()
        assertEquals("A", next())
        attach(null)
        assertNull(next())
    }

    @Test fun testsOrBusySessionAreNeverInterrupted() {
        attach()
        assertNull(next(standby = false))
        assertNull(next(busy = true))
        assertNull(next(enabled = false))
        assertEquals("A", next())
    }

    @Test fun stopsDenialsAndCarReconnectCannotLaunchAgain() {
        starting()
        repeat(5) {
            attach()
            assertNull(next(playing = false))
            assertNull(next())
        }
    }

    @Test fun usbModeTransitionsAndStereoRetryBelongToSameAttempt() {
        starting()
        starting(null)
        starting("B")
        starting(null)
        starting("C")
        attach("C")
        assertNull(next())
    }

    @Test fun realReplugEvenWithReusedNodeArmsExactlyOneAttempt() {
        starting()
        attach(null)
        attach()
        assertEquals("A", next())
        starting()
        assertNull(next())
    }

    @Test fun newDeviceAfterOldSessionWaitsForTeardown() {
        starting()
        attach("B")
        assertNull(next(busy = true))
        assertEquals("B", next())
    }

    @Test fun newTripOrManualEnableCanUseAlreadyAttachedPhone() {
        starting()
        auto.reset()
        assertNull(next())
        attach()
        assertEquals("A", next())
    }
}
