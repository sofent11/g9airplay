package dev.carbridge.rx

import com.shilapi.xcertplay.transport.*
import com.shilapi.xcertplay.transport.LockdownPlistValue.*
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import javax.net.ssl.SSLHandshakeException

class WiredTrustTest {
    private fun record(tag: String): LockdownPairRecord {
        val bytes = tag.toByteArray()
        return LockdownPairRecord.restore("host-$tag", "system-$tag", "wifi-$tag",
            bytes, bytes, bytes, bytes, bytes, bytes)
    }

    private val old = record("old")
    private val fresh = record("new")
    private val states = mutableListOf<WiredTrust>()
    private val actions = mutableListOf<String>()
    private val stream = object : BlockingDuplexByteStream {
        override fun recv(maxBytes: Int, timeoutMillis: Long): ByteArray? = null
        override fun send(data: ByteArray) = Unit
        override fun close() = Unit
    }

    private fun start(
        saved: LockdownSessionIdentity? = old,
        onPair: () -> Unit = {},
        onConnect: (LockdownSessionIdentity) -> Unit = {},
        onSave: () -> Unit = {},
    ) = openWiredCarKit(
        saved,
        pair = { actions += "pair"; onPair(); fresh },
        connect = { actions += "open-${it.hostId}"; onConnect(it); stream },
        remember = { actions += "save-${it.hostId}"; onSave() },
        status = { states += it }
    )

    @Test fun firstApprovalIsSavedAfterOpeningTheAuthenticatedService() {
        assertSame(stream, start(null))
        assertEquals(listOf("pair", "open-host-new", "save-host-new"), actions)
        assertEquals(listOf(WiredTrust.PAIRING, WiredTrust.SAVED), states)
    }

    @Test fun reconnectNeverSendsPairOrRewritesKeys() {
        repeat(3) { assertSame(stream, start()) }
        assertEquals(List(3) { "open-host-old" }, actions)
        assertEquals(WiredTrust.REUSED, states.last())
    }

    @Test fun explicitInvalidHostRenewsExactlyOnce() {
        assertSame(stream, start(onConnect = {
            if (it === old) throw LockdownCarKitClient.PairingRejected()
        }))
        assertEquals(listOf("open-host-old", "pair", "open-host-new", "save-host-new"), actions)
        assertEquals(listOf(WiredTrust.CHECKING, WiredTrust.RENEWING, WiredTrust.RENEWED), states)
    }

    @Test fun secondInvalidHostStopsWithoutStoringOrLooping() {
        assertThrows(LockdownCarKitClient.PairingRejected::class.java) {
            start(onConnect = { throw LockdownCarKitClient.PairingRejected() })
        }
        assertEquals(listOf("open-host-old", "pair", "open-host-new"), actions)
    }

    @Test fun denialAndCancellationAreFinalForThisConnection() {
        for (reason in listOf(LockdownPairingException.UserDeniedPairing, LockdownPairingException.Cancelled)) {
            actions.clear()
            assertSame(reason, assertThrows(IOException::class.java) { start(null, onPair = { throw reason }) })
            assertEquals(listOf("pair"), actions)
        }
    }

    @Test fun revokedAndDeclinedDoesNotOverwriteTheSavedHost() {
        assertThrows(LockdownPairingException.UserDeniedPairing::class.java) {
            start(onPair = { throw LockdownPairingException.UserDeniedPairing },
                onConnect = { throw LockdownCarKitClient.PairingRejected() })
        }
        assertEquals(listOf("open-host-old", "pair"), actions)
    }

    @Test fun transientFailuresDoNotRestartPairing() {
        for (reason in listOf(IphoneUsbException.TimedOut("timeout"), IphoneUsbException.DeviceUnavailable("usb"),
            LockdownPairingException.PasswordProtected, LockdownPairingException.Cancelled,
            SSLHandshakeException("tls"), IphoneUsbException.Protocol("StartService InvalidHostID"))) {
            actions.clear()
            assertSame(reason, assertThrows(IOException::class.java) { start(onConnect = { throw reason }) })
            assertEquals(listOf("open-host-old"), actions)
        }
    }

    @Test fun unverifiedSessionIsNeverPersisted() {
        assertThrows(SSLHandshakeException::class.java) {
            start(null, onConnect = { throw SSLHandshakeException("untrusted") })
        }
        assertEquals(listOf("pair", "open-host-new"), actions)
    }

    @Test fun storageFailureIsVisibleAndKeepsCurrentSession() {
        assertSame(stream, start(null, onSave = { throw IOException("disk") }))
        assertEquals(WiredTrust.TEMPORARY, states.last())
        assertEquals(1, actions.count { it == "pair" })
    }

    @Test fun onlyExplicitRejectionDuringStartSessionMayRenew() {
        val invalid = Dictionary(mapOf("Error" to Text("InvalidHostID")))
        val number = Dictionary(mapOf("Error" to Integer(1L), "ErrorString" to Text("InvalidHostID")))
        val invalidRecord = Dictionary(mapOf("Error" to Text("InvalidPairRecord")))
        for (response in listOf(invalid, number, invalidRecord)) {
            assertThrows(LockdownCarKitClient.PairingRejected::class.java) {
                LockdownCarKitClient.rejectError(response, "StartSession")
            }
            assertThrows(IphoneUsbException.Protocol::class.java) {
                LockdownCarKitClient.rejectError(response, "StartService")
            }
        }
        assertThrows(LockdownPairingException.PasswordProtected::class.java) {
            LockdownCarKitClient.rejectError(Dictionary(mapOf("Error" to Text("PasswordProtected"))), "StartSession")
        }
        LockdownCarKitClient.rejectError(Dictionary(emptyMap()), "StartSession")
    }
}
