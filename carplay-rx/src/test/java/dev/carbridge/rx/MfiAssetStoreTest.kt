package dev.carbridge.rx

import com.shilapi.xcertplay.mfi.LocalMfiAuthenticationClient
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
import java.io.File
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.util.Date
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class MfiAssetStoreTest {
    @get:Rule val temporary = TemporaryFolder()
    private val root get() = temporary.root
    private val store get() = MfiAssetStore(root)
    private val keyPath = MfiAssetStore.APK_KEY_ENTRY
    private val certificatePath = MfiAssetStore.APK_CERTIFICATE_ENTRY

    data class SyntheticIdentity(val key: ByteArray, val certificate: ByteArray)

    private fun identity(pkcs7: Boolean = true): SyntheticIdentity {
        val pair = KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec("secp256r1"))
        }.generateKeyPair()
        val algorithm = AlgorithmIdentifier(X9ObjectIdentifiers.ecdsa_with_SHA256)
        val name = X500Name("CN=CarBridge MfiAssetStore synthetic test")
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
        val certBytes = if (!pkcs7) derCert else {
            val cf = CertificateFactory.getInstance("X.509")
            val x509 = cf.generateCertificate(derCert.inputStream()) as X509Certificate
            cf.generateCertPath(listOf(x509)).getEncoded("PKCS7")
        }
        return SyntheticIdentity(pair.private.encoded, certBytes)
    }

    private fun install(value: SyntheticIdentity) =
        store.installFiles({ value.key.inputStream() }, { value.certificate.inputStream() })

    private fun apk(entries: Map<String, ByteArray>): ByteArray = ByteArrayOutputStream().apply {
        ZipOutputStream(this).use { zip ->
            entries.forEach { (path, bytes) ->
                zip.putNextEntry(ZipEntry(path))
                zip.write(bytes)
                zip.closeEntry()
            }
        }
    }.toByteArray()

    private fun assertOnlyInstalledResources() {
        assertEquals(listOf(LocalMfiAuthenticationClient.DIRECTORY), root.list()!!.toList())
        assertEquals(
            setOf(MfiAssetStore.KEY, MfiAssetStore.CERTIFICATE),
            File(root, LocalMfiAuthenticationClient.DIRECTORY).list()!!.toSet(),
        )
    }

    @Test fun manualImportWorksAndReloadsAfterReplacement() {
        val first = identity()
        install(first)
        val previous = store.load()
        val replacement = identity(pkcs7 = false)
        install(replacement)
        assertArrayEquals(replacement.certificate, store.load().readCertificate())
        assertArrayEquals(first.certificate, previous.readCertificate())
        assertEquals(64, store.load().signChallenge(ByteArray(32)).size)
        assertOnlyInstalledResources()
    }

    @Test fun mismatchedPairPreservesCurrentResources() {
        val current = identity()
        install(current)
        assertThrows(Exception::class.java) {
            store.installFiles({ identity().key.inputStream() }, { identity().certificate.inputStream() })
        }
        assertArrayEquals(current.certificate, store.load().readCertificate())
        assertOnlyInstalledResources()
    }

    @Test fun emptyAndOversizedResourcesLeaveNoPartialInstallation() {
        for (bytes in listOf(byteArrayOf(), ByteArray(MfiAssetStore.MAX_RESOURCE_BYTES.toInt() + 1))) {
            assertThrows(Exception::class.java) {
                store.installFiles({ bytes.inputStream() }, { identity().certificate.inputStream() })
            }
            assertFalse(store.exists())
            assertTrue(root.list()!!.isEmpty())
        }
    }

    @Test fun apkImportExtractsOnlyExactPathsAndDeletesTemporaryApk() {
        val value = identity(pkcs7 = true)
        val bytes = apk(mapOf(
            keyPath to value.key,
            certificatePath to value.certificate,
            "../escaped.txt" to "never extracted".toByteArray(),
            "classes.dex" to byteArrayOf(1, 2, 3, 4),
            "AndroidManifest.xml" to byteArrayOf(3, 0, 8, 0),
        ))
        val client = store.installApk({ bytes.inputStream() })
        assertArrayEquals(value.certificate, client.readCertificate())
        assertArrayEquals(value.certificate, store.load().readCertificate())
        client.verifySelfCheck(trials = 2)
        assertOnlyInstalledResources()
    }

    @Test fun incompleteAndInvalidApksPreserveCurrentResources() {
        val current = identity()
        install(current)
        val invalid = listOf(
            apk(mapOf(keyPath to current.key)),
            "not an APK".toByteArray(),
            apk(mapOf("../$keyPath" to current.key, certificatePath to current.certificate)),
            apk(mapOf(keyPath to ByteArray(MfiAssetStore.MAX_RESOURCE_BYTES.toInt() + 1), certificatePath to current.certificate)),
            apk(mapOf(keyPath to current.key, certificatePath to identity().certificate)),
        )
        for (bytes in invalid) {
            assertThrows(Exception::class.java) { store.installApk({ bytes.inputStream() }) }
            assertArrayEquals(current.certificate, store.load().readCertificate())
            assertOnlyInstalledResources()
        }
    }

    @Test fun duplicateResourceEntriesAreRejected() {
        val value = identity()
        val bytes = apk(mapOf(
            keyPath to value.key,
            certificatePath to value.certificate,
            "assets/offline-mfi/identity.pk9" to value.key,
        )).toString(Charsets.ISO_8859_1)
            .replace("identity.pk9", "identity.pk8")
            .toByteArray(Charsets.ISO_8859_1)
        assertThrows(Exception::class.java) { store.installApk({ bytes.inputStream() }) }
        assertTrue(root.list()!!.isEmpty())
    }

    @Test fun connectionStartingDuringImportPreventsCommit() {
        val current = identity()
        install(current)
        val replacement = identity()
        var checks = 0
        assertThrows(Exception::class.java) {
            store.installFiles(
                { replacement.key.inputStream() },
                { replacement.certificate.inputStream() },
            ) { ++checks == 1 }
        }
        assertEquals(2, checks)
        assertArrayEquals(current.certificate, store.load().readCertificate())
        assertOnlyInstalledResources()
    }

    @Test fun interruptedDirectorySwapRestoresPreviousResources() {
        val current = identity()
        install(current)
        assertTrue(File(root, LocalMfiAuthenticationClient.DIRECTORY).renameTo(File(root, "offline-mfi.previous")))
        assertArrayEquals(current.certificate, store.load().readCertificate())
        assertOnlyInstalledResources()
    }

    @Test fun completedDirectorySwapKeepsNewResourcesAndRemovesBackup() {
        val current = identity()
        install(current)
        File(root, "offline-mfi").copyRecursively(File(root, "offline-mfi.previous"))
        assertArrayEquals(current.certificate, store.load().readCertificate())
        assertOnlyInstalledResources()
    }

    @Test fun corruptReplacementAfterInterruptedSwapRestoresPreviousResources() {
        val current = identity()
        install(current)
        File(root, "offline-mfi").copyRecursively(File(root, "offline-mfi.previous"))
        File(root, "offline-mfi/identity.pk8").writeBytes(byteArrayOf(1))
        assertArrayEquals(current.certificate, store.load().readCertificate())
        assertOnlyInstalledResources()
    }

    @Test fun loadingAfterProcessDeathDeletesAbandonedImportFiles() {
        val current = identity()
        install(current)
        File(root, "mfi-import-abandoned.apk").writeBytes(byteArrayOf(1))
        File(root, "mfi-import-abandoned-staging").mkdir()
        assertArrayEquals(current.certificate, store.load().readCertificate())
        assertOnlyInstalledResources()
    }

    @Test fun clearRemovesResourcesOnlyWhenDisconnected() {
        val current = identity()
        install(current)
        assertThrows(IllegalStateException::class.java) { store.clear { false } }
        assertTrue(store.exists())
        store.clear { true }
        assertFalse(store.exists())
        assertTrue(root.list()!!.isEmpty())
    }
}
