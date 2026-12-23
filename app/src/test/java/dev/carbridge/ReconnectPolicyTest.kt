package dev.carbridge

import app.ft.iccoa.IccoaCloseReason.*
import org.junit.Assert.*
import org.junit.Test

class ReconnectPolicyTest {
    private val policy = ReconnectPolicy()
    private fun loss(ms: Long = 0) = policy.next(TRANSPORT_FAILURE, true, ms)

    @Test fun anUnverifiedSelectionAndPinPromptCannotReplayPairing() {
        policy.begin(false)
        assertNull(loss())
        policy.begin(true)
        policy.pinRequired()
        assertNull(loss())
        assertNull(policy.next(NORMAL_REQUIRED, true, 0))
        policy.verified(false)
        assertNull(loss(100_000))
        policy.verified(true)
        assertEquals(ReconnectPolicy.Next(true, 2), loss())
    }

    @Test fun quickRejectionRequiresOneFreshPinAttemptEvenIfAutoIsOff() {
        policy.begin(true)
        assertEquals(ReconnectPolicy.Next(false, 1), policy.next(NORMAL_REQUIRED, false, 0))
        assertNull(policy.next(NORMAL_REQUIRED, true, 0))
        assertNull(loss())
        assertEquals(0, policy.retries)
    }

    @Test fun intentionalStopAuthenticationAndDisabledSwitchAreTerminal() {
        for (quick in listOf(false, true)) {
            policy.begin(quick)
            if (!quick) policy.verified(true)
            assertNull(policy.next(CAR_ENDED, true, 120_000))
            assertNull(policy.next(FAILED, true, 0))
            assertNull(policy.next(TRANSPORT_FAILURE, false, 0))
        }
        assertEquals(0, policy.retries)
    }

    @Test fun shortConnectionsAndConsecutiveGattFailuresHaveOneSharedLimit() {
        policy.begin(true)
        for ((index, delay) in listOf(2, 5, 10, 20, 30).withIndex()) {
            if (index % 2 == 0) policy.verified(true)
            assertEquals(ReconnectPolicy.Next(true, delay), loss(59_999))
            policy.begin(true)
        }
        assertTrue(policy.exhausted)
        assertNull(loss())
        assertNull(loss(90_000))
        assertEquals(5, policy.retries)
    }

    @Test fun onlyStableVerifiedPlaybackReplenishesTheBudget() {
        policy.begin(true)
        repeat(5) { assertNotNull(loss()) }
        policy.verified(true)
        assertEquals(ReconnectPolicy.Next(true, 2), loss(60_000))
        assertEquals(1, policy.retries)
    }
}
