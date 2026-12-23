package dev.carbridge

import android.content.Intent
import dev.carbridge.AuthenticationImportController.ResourceStatus
import dev.carbridge.rx.MfiAssetStore
import org.bouncycastle.asn1.ASN1Encodable
import org.bouncycastle.asn1.ASN1Integer
import org.bouncycastle.asn1.DERBitString
import org.bouncycastle.asn1.DERSequence
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x509.AlgorithmIdentifier
import org.bouncycastle.asn1.x509.SubjectPublicKeyInfo
import org.bouncycastle.asn1.x509.Time
import org.bouncycastle.asn1.x509.V3TBSCertificateGenerator
import org.bouncycastle.asn1.x9.X9ObjectIdentifiers
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.net.URI
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.util.Date
import java.util.concurrent.Executor
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class AuthenticationImportTest {
    @get:Rule val temporary = TemporaryFolder()
    private val store get() = MfiAssetStore(temporary.root)
    private val inlineExecutor = Executor { it.run() }

    private fun syntheticPair(): Pair<ByteArray, ByteArray> {
        val pair = KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec("secp256r1"))
        }.generateKeyPair()
        val algorithm = AlgorithmIdentifier(X9ObjectIdentifiers.ecdsa_with_SHA256)
        val name = X500Name("CN=CarBridge import coordinator test")
        val tbs = V3TBSCertificateGenerator().apply {
            setSerialNumber(ASN1Integer(BigInteger.ONE))
            setSignature(algorithm)
            setIssuer(name)
            setSubject(name)
            setStartDate(Time(Date(0)))
            setEndDate(Time(Date(4102444800000L)))
            setSubjectPublicKeyInfo(SubjectPublicKeyInfo.getInstance(pair.public.encoded))
        }.generateTBSCertificate()
        val signer = Signature.getInstance("SHA256withECDSA").apply {
            initSign(pair.private)
            update(tbs.encoded)
        }
        val derCert = DERSequence(arrayOf<ASN1Encodable>(
            tbs, algorithm, DERBitString(signer.sign()),
        )).encoded
        val cf = CertificateFactory.getInstance("X.509")
        val x509 = cf.generateCertificate(derCert.inputStream()) as X509Certificate
        return pair.private.encoded to cf.generateCertPath(listOf(x509)).getEncoded("PKCS7")
    }

    private fun diplayApk(key: ByteArray, cert: ByteArray): ByteArray = ByteArrayOutputStream().apply {
        ZipOutputStream(this).use { zip ->
            zip.putNextEntry(ZipEntry(MfiAssetStore.APK_KEY_ENTRY))
            zip.write(key)
            zip.closeEntry()
            zip.putNextEntry(ZipEntry(MfiAssetStore.APK_CERTIFICATE_ENTRY))
            zip.write(cert)
            zip.closeEntry()
        }
    }.toByteArray()

    @Test fun externalIntentsAcceptOnlyLocalContentSharedOrViewedDocuments() {
        val contentUri = URI.create("content://documents/downloads/DiPlay.apk")
        assertEquals(
            contentUri,
            AuthenticationImportIntents.resolveContentUri(Intent.ACTION_SEND, null, contentUri, null) { it.scheme },
        )
        assertEquals(
            contentUri,
            AuthenticationImportIntents.resolveContentUri(Intent.ACTION_SEND, null, null, contentUri) { it.scheme },
        )
        assertEquals(
            contentUri,
            AuthenticationImportIntents.resolveContentUri(Intent.ACTION_VIEW, contentUri, null, null) { it.scheme },
        )
        for (rejected in listOf(
            URI.create("https://example.com/DiPlay.apk"),
            URI.create("file:///data/user/0/other/private.apk"),
        )) {
            assertNull(AuthenticationImportIntents.resolveContentUri(Intent.ACTION_SEND, null, rejected, null) { it.scheme })
            assertNull(AuthenticationImportIntents.resolveContentUri(Intent.ACTION_VIEW, rejected, null, null) { it.scheme })
        }
        assertNull(AuthenticationImportIntents.resolveContentUri(Intent.ACTION_MAIN, contentUri, contentUri, contentUri) { it.scheme })
        assertNull(AuthenticationImportIntents.resolveContentUri(Intent.ACTION_SEND, contentUri, null, null) { it.scheme })
    }

    @Test fun apkAndManualImportVerifyResourcesAndPreservePreviousOnFailure() {
        var sessionActive = false
        val controller = AuthenticationImportController(
            hasSession = { sessionActive },
            worker = inlineExecutor,
            mainPoster = { it() },
        )
        assertEquals(ResourceStatus.Missing, controller.inspectStatus(store))

        val (key1, cert1) = syntheticPair()
        val apkBytes = diplayApk(key1, cert1)
        controller.importApk(store, { apkBytes.inputStream() })
        assertTrue(controller.state.succeeded)
        assertEquals(AuthenticationImportController.MSG_IMPORT_SUCCESS, controller.state.result)
        val ready1 = controller.inspectStatus(store) as ResourceStatus.Ready
        assertEquals(64, ready1.fingerprintSha256.length)
        assertArrayEquals(cert1, store.load().readCertificate())

        // Invalid APK preserves ready1
        controller.consumeResult()
        controller.importApk(store, { "not-an-apk".byteInputStream() })
        assertFalse(controller.state.succeeded)
        assertEquals(AuthenticationImportController.MSG_IMPORT_APK_FAILED, controller.state.result)
        assertArrayEquals(cert1, store.load().readCertificate())

        // Active phone session blocks both import and clear
        sessionActive = true
        val (key2, cert2) = syntheticPair()
        controller.importFiles(store, { key2.inputStream() }, { cert2.inputStream() })
        assertFalse(controller.state.succeeded)
        assertEquals(AuthenticationImportController.MSG_DISCONNECT_FIRST, controller.state.result)
        assertEquals(AuthenticationImportController.MSG_DISCONNECT_FIRST, controller.clear(store))
        assertArrayEquals(cert1, store.load().readCertificate())

        // Disconnecting allows manual two-file replacement and clear
        sessionActive = false
        controller.importFiles(store, { key2.inputStream() }, { cert2.inputStream() })
        assertTrue(controller.state.succeeded)
        assertArrayEquals(cert2, store.load().readCertificate())

        assertNull(controller.clear(store))
        assertEquals(ResourceStatus.Missing, controller.inspectStatus(store))
    }
}
