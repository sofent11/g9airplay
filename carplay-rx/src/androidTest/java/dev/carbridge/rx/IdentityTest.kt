package dev.carbridge.rx

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import androidx.test.platform.app.InstrumentationRegistry
import com.shilapi.xcertplay.mfi.LocalMfiAuthenticationClient
import com.shilapi.xcertplay.transport.LockdownPairRecordGenerator
import com.shilapi.xcertplay.transport.LockdownTlsEngineFactory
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
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import java.util.Date
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import javax.net.ssl.X509TrustManager

class IdentityTest {
    /** A local test package contains only the instrumentation manifest and public test data. */
    private fun archive(vararg profiles: ByteArray, manifest: Boolean = true): ByteArray {
        val result = ByteArrayOutputStream()
        ZipOutputStream(result).use { zip ->
            if (manifest) {
                zip.putNextEntry(ZipEntry("AndroidManifest.xml"))
                ZipFile(InstrumentationRegistry.getInstrumentation().context.applicationInfo.sourceDir).use { apk ->
                    apk.getInputStream(apk.getEntry("AndroidManifest.xml")).use { it.copyTo(zip) }
                }
            }
            zip.putNextEntry(ZipEntry("res/raw/unrelated"))
            zip.write(ByteArray(48_000))
            profiles.forEachIndexed { i, data ->
                zip.putNextEntry(ZipEntry("assets/test-$i/certificate.p7b"))
                zip.write(data)
            }
        }
        return result.toByteArray()
    }

    @Test fun rejectsMissingOversizedDuplicateAndMalformedPublicCertificates() {
        val bad = byteArrayOf(1, 2, 3)
        for (data in listOf(bad, archive(), archive(bad, manifest = false), archive(bad),
                archive(ByteArray(0)), archive(bad, bad), archive(ByteArray(65537)))) {
            assertThrows(AccessoryCertificate.Rejected::class.java) {
                AccessoryCertificate.readFingerprint(data.inputStream())
            }
        }
    }

    @Test fun usbTlsAcceptsOnlyItsPairedCertificate() {
        val device = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val bytes = SubjectPublicKeyInfo.getInstance(device.public.encoded).parsePublicKey().toASN1Primitive().encoded
        val body = Base64.getMimeEncoder().encodeToString(bytes)
        val pem = "-----BEGIN RSA PUBLIC KEY-----\n$body\n-----END RSA PUBLIC KEY-----\n"
        val record = LockdownPairRecordGenerator.generate(pem.toByteArray(), "02:00:00:00:00:01",
            UUID.randomUUID().toString(), UUID.randomUUID().toString())
        assertTrue(LockdownTlsEngineFactory.create(record).useClientMode)
        val trust = LockdownTlsEngineFactory.peerTrust(record).trustManagers.single() as X509TrustManager
        fun cert(data: ByteArray) = CertificateFactory.getInstance("X.509")
            .generateCertificate(data.inputStream()) as X509Certificate
        trust.checkServerTrusted(arrayOf(cert(record.deviceCertificatePem)), "RSA")
        try {
            trust.checkServerTrusted(arrayOf(cert(record.hostCertificatePem)), "RSA")
            fail("Unexpected peer certificate accepted")
        } catch (_: CertificateException) {
            // Expected for any different leaf, even one signed by the same pair-record root.
        }
    }

    @Test fun nonExportableAndroidKeyHandleWorksAndMismatchedLeafFailsLocally() {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val aliases = List(2) { "test-" + UUID.randomUUID() }
        try {
            val keys = aliases.map { alias ->
                KeyPairGenerator.getInstance("EC", "AndroidKeyStore").apply {
                    initialize(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN)
                        .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                        .setDigests(KeyProperties.DIGEST_NONE, KeyProperties.DIGEST_SHA256).build())
                }.generateKeyPair()
            }
            val leaf = store.getCertificate(aliases[0]) as X509Certificate
            assertNull(keys[0].private.encoded)
            // Local Android API compatibility only. No network or iPhone is involved.
            val local = LocalMfiAuthenticationClient.fromKeyChain(keys[0].private, leaf)
            val publicChain = local.readCertificate(65525)
            val pin = AccessoryCertificate.readFingerprint(archive(publicChain).inputStream())
            val expected = MessageDigest.getInstance("SHA-256").digest(leaf.encoded)
                .joinToString("") { "%02X".format(it.toInt() and 255) }
            assertEquals(expected, pin)
            AccessoryCertificate.checkMatch(leaf, pin)
            val other = store.getCertificate(aliases[1]) as X509Certificate
            assertThrows(AccessoryCertificate.Rejected::class.java) {
                AccessoryCertificate.checkMatch(other, pin)
            }
            AccessoryCertificate.checkMatch(other, null)
            val multiple = CertificateFactory.getInstance("X.509")
                .generateCertPath(listOf(leaf, other)).getEncoded("PKCS7")
            assertThrows(AccessoryCertificate.Rejected::class.java) {
                AccessoryCertificate.readFingerprint(archive(multiple).inputStream())
            }
            try {
                LocalMfiAuthenticationClient.fromKeyChain(keys[1].private, leaf)
                fail("Unrelated private key accepted")
            } catch (_: IllegalArgumentException) {
                // Key does not correspond to leaf.
            }
        } finally { aliases.forEach { store.deleteEntry(it) } }
    }

    @Test fun diplayApkProvisioningInstallsAndPassesSelfCheck() {
        val root = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "mfi-test-" + UUID.randomUUID())
        try {
            val pair = KeyPairGenerator.getInstance("EC").apply {
                initialize(ECGenParameterSpec("secp256r1"))
            }.generateKeyPair()
            val algorithm = AlgorithmIdentifier(X9ObjectIdentifiers.ecdsa_with_SHA256)
            val name = X500Name("CN=CarBridge Android instrumentation test")
            val tbs = V3TBSCertificateGenerator().apply {
                setSerialNumber(ASN1Integer(BigInteger.ONE))
                setSignature(algorithm)
                setIssuer(name)
                setSubject(name)
                setStartDate(Time(Date(0)))
                setEndDate(Time(Date(4102444800000L)))
                setSubjectPublicKeyInfo(SubjectPublicKeyInfo.getInstance(pair.public.encoded))
            }.generateTBSCertificate()
            val signer = java.security.Signature.getInstance("SHA256withECDSA").apply {
                initSign(pair.private)
                update(tbs.encoded)
            }
            val derCert = DERSequence(arrayOf<ASN1Encodable>(
                tbs, algorithm, DERBitString(signer.sign()),
            )).encoded
            val cf = CertificateFactory.getInstance("X.509")
            val leaf = cf.generateCertificate(derCert.inputStream()) as X509Certificate
            val pkcs7 = cf.generateCertPath(listOf(leaf)).getEncoded("PKCS7")

            val apkBytes = ByteArrayOutputStream().apply {
                ZipOutputStream(this).use { zip ->
                    zip.putNextEntry(ZipEntry(MfiAssetStore.APK_KEY_ENTRY))
                    zip.write(pair.private.encoded)
                    zip.closeEntry()
                    zip.putNextEntry(ZipEntry(MfiAssetStore.APK_CERTIFICATE_ENTRY))
                    zip.write(pkcs7)
                    zip.closeEntry()
                }
            }.toByteArray()

            val assetStore = MfiAssetStore(root)
            val client = assetStore.installApk({ apkBytes.inputStream() })
            client.verifySelfCheck(trials = 3)
            assertArrayEquals(pkcs7, assetStore.load().readCertificate())
        } finally {
            root.deleteRecursively()
        }
    }
}
