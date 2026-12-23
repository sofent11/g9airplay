package dev.carbridge.rx

import androidx.test.platform.app.InstrumentationRegistry
import com.shilapi.xcertplay.transport.BlockingDuplexByteStream
import com.shilapi.xcertplay.transport.LockdownPairRecord
import com.shilapi.xcertplay.transport.LockdownSessionIdentity
import com.shilapi.xcertplay.transport.TlsDuplexChannel
import com.shilapi.xcertplay.transport.LockdownPairRecordGenerator
import com.shilapi.xcertplay.transport.LockdownTlsEngineFactory
import org.bouncycastle.asn1.x509.SubjectPublicKeyInfo
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.Base64
import java.util.UUID
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/** Runs in the isolated library-test APK, never in an installed CarBridge profile. */
class WiredPairingsTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext.also {
        check(it.packageName == "dev.carbridge.rx.test")
    }
    private val records = WiredPairings(context)
    private val directory = File(context.noBackupFilesDir, "wired-pairings-v1")

    private fun fixture(tag: String): LockdownPairRecord {
        fun bytes(field: String) = "synthetic-$field-$tag".toByteArray()
        return LockdownPairRecord.restore("host-id-$tag", "buid-$tag", "wifi-$tag", bytes("phone"),
            bytes("cert"), bytes("unused"), bytes("host"), bytes("private"), bytes("root"))
    }

    private fun isolated(test: () -> Unit) {
        assertTrue(records.forgetAll())
        try { test() } finally { assertTrue(records.forgetAll()) }
    }

    @Test fun authenticatedRecordIsBoundToOnePhone() = isolated {
        val first = fixture("one")
        val second = fixture("two")
        assertFalse(records.hasRecords())
        records.save(first)
        assertTrue(records.hasRecords())
        val path = directory.listFiles()!!.single()
        val blob = path.readBytes()
        for (marker in listOf("host-id-", "buid-", "wifi-", "synthetic-")) {
            assertFalse(String(blob, Charsets.ISO_8859_1).contains(marker))
            assertFalse(path.name.contains(marker))
        }
        assertNull(records.load(second.devicePublicKeyPem))
        records.save(first)
        assertFalse(blob.contentEquals(path.readBytes()))
        records.save(second)
        assertEquals(second.hostId, records.load(second.devicePublicKeyPem)!!.hostId)
        assertEquals(first.hostId, records.load(first.devicePublicKeyPem)!!.hostId)
        val other = directory.listFiles()!!.single { it != path }
        other.writeBytes(path.readBytes())
        assertThrows(WiredPairings.Unavailable::class.java) { records.load(second.devicePublicKeyPem) }
        assertEquals(first.systemBuid, records.load(first.devicePublicKeyPem)!!.systemBuid)
        assertTrue(PhoneSession.forgetPairings(context))
        assertNull(records.load(first.devicePublicKeyPem))
        assertNull(records.load(second.devicePublicKeyPem))
    }

    @Test fun corruptOrTruncatedRecordsRequireExplicitRecovery() = isolated {
        val record = fixture("damage")
        records.save(record)
        val file = directory.listFiles()!!.single()
        val blob = file.readBytes()
        blob[blob.lastIndex] = (blob.last().toInt() xor 1).toByte()
        for (bad in listOf(blob, blob.copyOf(6), byteArrayOf())) {
            file.writeBytes(bad)
            assertThrows(WiredPairings.Unavailable::class.java) { records.load(record.devicePublicKeyPem) }
            assertTrue(file.exists())
        }
        assertTrue(records.forgetAll())
        records.save(record)
        assertEquals(record.hostId, records.load(record.devicePublicKeyPem)!!.hostId)
    }

    @Test fun restoredIdentityWorksForBothTlsChannelsAndKeepsPeerPinning() = isolated {
        val device = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val bytes = SubjectPublicKeyInfo.getInstance(device.public.encoded).parsePublicKey().toASN1Primitive().encoded
        val body = Base64.getMimeEncoder().encodeToString(bytes)
        val pem = "-----BEGIN RSA PUBLIC KEY-----\n$body\n-----END RSA PUBLIC KEY-----\n"
        val record = LockdownPairRecordGenerator.generate(pem.toByteArray(), "02:00:00:00:00:01",
            UUID.randomUUID().toString(), UUID.randomUUID().toString())
        records.save(record)
        val saved = WiredPairings(context).load(record.devicePublicKeyPem)!!
        assertEquals(record.hostId, saved.hostId)
        assertEquals(record.systemBuid, saved.systemBuid)
        val trust = LockdownTlsEngineFactory.peerTrust(saved).trustManagers.single() as X509TrustManager
        fun cert(data: ByteArray) = CertificateFactory.getInstance("X.509")
            .generateCertificate(data.inputStream()) as X509Certificate
        val peer = cert(record.deviceCertificatePem)
        trust.checkServerTrusted(arrayOf(peer), "RSA")
        exerciseTlsChannels(device.private, peer, cert(record.rootCertificatePem), saved)
        assertThrows(CertificateException::class.java) {
            trust.checkServerTrusted(arrayOf(cert(record.hostCertificatePem)), "RSA")
        }
    }

    // A synthetic peer verifies the restored client certificate on two independent TLS connections.
    private fun exerciseTlsChannels(deviceKey: PrivateKey, peer: X509Certificate, root: X509Certificate,
                                    saved: LockdownSessionIdentity) {
        val password = charArrayOf('t')
        val keys = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, password)
            setKeyEntry("phone", deviceKey, password, arrayOf(peer))
        }
        val trusted = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, null)
            setCertificateEntry("client", root)
        }
        val km = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(keys, password) }
        val tm = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(trusted) }
        val tls = SSLContext.getInstance("TLS").apply { init(km.keyManagers, tm.trustManagers, null) }
        val host = InetAddress.getLoopbackAddress()
        val server = tls.serverSocketFactory.createServerSocket(0, 2, host) as SSLServerSocket
        server.use {
            server.soTimeout = 5000
            server.needClientAuth = true
            repeat(2) { channel ->
                val expected = channel + 40
                val reply = FutureTask {
                    (server.accept() as SSLSocket).use { phone ->
                        phone.soTimeout = 5000
                        phone.startHandshake()
                        assertEquals(root, phone.session.peerCertificates.first())
                        assertEquals(expected, phone.inputStream.read())
                        phone.outputStream.write(expected + 1)
                    }
                }
                Thread(reply, "paired-phone-test").start()
                Socket(host, server.localPort).use { socket ->
                    val raw = object : BlockingDuplexByteStream {
                        override fun send(data: ByteArray) = socket.getOutputStream().write(data)
                        override fun recv(maxBytes: Int, timeoutMillis: Long): ByteArray? {
                            socket.soTimeout = timeoutMillis.toInt()
                            val bytes = ByteArray(maxBytes)
                            return try {
                                bytes.copyOf(socket.getInputStream().read(bytes).coerceAtLeast(0))
                            } catch (_: SocketTimeoutException) { null }
                        }
                        override fun close() = socket.close()
                    }
                    TlsDuplexChannel.open(raw, saved).use { stream ->
                        stream.send(byteArrayOf(expected.toByte()))
                        assertArrayEquals(byteArrayOf((expected + 1).toByte()), stream.recv(1, 5000))
                    }
                }
                reply.get(6, TimeUnit.SECONDS)
            }
        }
    }

    // Invoke first with -e wiredPhase save, then with -e wiredPhase restore in a new process.
    @Test fun processRestart() {
        val record = fixture("process")
        val phase = InstrumentationRegistry.getArguments().getString("wiredPhase")
        if (phase != "restore") {
            assertTrue(records.forgetAll())
            records.save(record)
            if (phase == "save") return
        }
        try {
            val saved = WiredPairings(context).load(record.devicePublicKeyPem)!!
            assertEquals(record.hostId, saved.hostId)
            assertEquals(record.systemBuid, saved.systemBuid)
            assertArrayEquals(record.rootPrivateKeyPem, saved.rootPrivateKeyPem)
            assertArrayEquals(record.rootCertificatePem, saved.rootCertificatePem)
            assertArrayEquals(record.deviceCertificatePem, saved.deviceCertificatePem)
        } finally {
            assertTrue(records.forgetAll())
        }
    }
}
