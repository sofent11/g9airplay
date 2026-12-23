package dev.carbridge

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.TextView
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import dev.carbridge.rx.Accessory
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
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.util.Date
import java.util.concurrent.FutureTask
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** End-to-end Android UI & cross-process ContentResolver verification of DiPlay APK certificate import. */
class CertificateImportTest {
    private val test = InstrumentationRegistry.getInstrumentation()
    private val context = test.targetContext

    private fun putDocument(name: String, bytes: ByteArray): Uri {
        val uri = Uri.parse("content://dev.carbridge.test.documents/$name")
        context.contentResolver.insert(uri, ContentValues().apply { put("bytes", bytes) })
        return uri
    }

    private fun clearDocuments() {
        context.contentResolver.delete(Uri.parse("content://dev.carbridge.test.documents/all"), null, null)
    }

    private data class SyntheticBundle(
        val key: ByteArray,
        val pkcs7: ByteArray,
        val apk: ByteArray,
        val sha256: String,
    )

    private fun <T> main(block: () -> T): T {
        val task = FutureTask(block)
        test.runOnMainSync(task)
        return task.get()
    }

    private fun await(timeoutMs: Long = 10_000, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (!condition()) {
            if (SystemClock.elapsedRealtime() > deadline) {
                fail("Timed out waiting for condition")
            }
            SystemClock.sleep(30)
        }
    }

    private fun currentReceiver(): ReceiverActivity? = main {
        ActivityLifecycleMonitorRegistry.getInstance()
            .getActivitiesInStage(Stage.RESUMED)
            .filterIsInstance<ReceiverActivity>()
            .firstOrNull()
    }

    private fun clickDialogButton(label: String) {
        val deadline = SystemClock.elapsedRealtime() + 8_000
        var seen = emptyList<String>()
        while (SystemClock.elapsedRealtime() < deadline) {
            val roots = buildList {
                test.uiAutomation.rootInActiveWindow?.let(::add)
                test.uiAutomation.windows.forEach { window -> window.root?.let(::add) }
            }
            val texts = mutableListOf<String>()
            fun collect(node: AccessibilityNodeInfo?) {
                if (node == null) return
                node.text?.toString()?.takeIf { it.isNotBlank() }?.let(texts::add)
                for (i in 0 until node.childCount) collect(node.getChild(i))
            }
            roots.forEach(::collect)
            seen = texts
            for (root in roots) {
                val matches = root.findAccessibilityNodeInfosByText(label).orEmpty()
                for (node in matches) {
                    if (node.text?.toString() != label) continue
                    var clickable: AccessibilityNodeInfo? = node
                    while (clickable != null && !clickable.isClickable) {
                        clickable = clickable.parent
                    }
                    if (clickable?.isEnabled == true &&
                        clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                        return
                    }
                }
            }
            SystemClock.sleep(50)
        }
        fail("Dialog button not found: $label; visible=$seen")
    }

    private fun generateSyntheticDiplayApk(commonName: String): SyntheticBundle {
        val pair = KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec("secp256r1"))
        }.generateKeyPair()
        val algorithm = AlgorithmIdentifier(X9ObjectIdentifiers.ecdsa_with_SHA256)
        val subject = X500Name("CN=$commonName")
        val tbs = V3TBSCertificateGenerator().apply {
            setSerialNumber(ASN1Integer(BigInteger.ONE))
            setSignature(algorithm)
            setIssuer(subject)
            setSubject(subject)
            setStartDate(Time(Date(0)))
            setEndDate(Time(Date(4102444800000L)))
            setSubjectPublicKeyInfo(SubjectPublicKeyInfo.getInstance(pair.public.encoded))
        }.generateTBSCertificate()
        val signer = Signature.getInstance("SHA256withECDSA").apply {
            initSign(pair.private)
            update(tbs.encoded)
        }
        val der = DERSequence(arrayOf<ASN1Encodable>(
            tbs, algorithm, DERBitString(signer.sign()),
        )).encoded
        val cf = CertificateFactory.getInstance("X.509")
        val leaf = cf.generateCertificate(der.inputStream()) as X509Certificate
        val pkcs7 = cf.generateCertPath(listOf(leaf)).getEncoded("PKCS7")
        val sha256 = MessageDigest.getInstance("SHA-256").digest(leaf.encoded)
            .joinToString("") { "%02X".format(it.toInt() and 0xff) }
        val apk = ByteArrayOutputStream().apply {
            ZipOutputStream(this).use { zip ->
                zip.putNextEntry(ZipEntry("AndroidManifest.xml"))
                zip.write(byteArrayOf(3, 0, 8, 0))
                zip.closeEntry()
                zip.putNextEntry(ZipEntry(MfiAssetStore.APK_KEY_ENTRY))
                zip.write(pair.private.encoded)
                zip.closeEntry()
                zip.putNextEntry(ZipEntry(MfiAssetStore.APK_CERTIFICATE_ENTRY))
                zip.write(pkcs7)
                zip.closeEntry()
            }
        }.toByteArray()
        return SyntheticBundle(pair.private.encoded, pkcs7, apk, sha256)
    }

    @Before fun setUp() {
        clearDocuments()
        AuthenticationImport.controller.consumeResult()
        Accessory.store(context).clear { true }
    }

    @After fun tearDown() {
        clearDocuments()
        main {
            ActivityLifecycleMonitorRegistry.getInstance()
                .getActivitiesInStage(Stage.RESUMED)
                .forEach { it.finish() }
        }
        Accessory.store(context).clear { true }
    }

    @Test fun shareDiplayApkConfirmSelfCheckManualReplaceSessionGuardAndClear() {
        val first = generateSyntheticDiplayApk("DiPlay Synthetic 1")
        val second = generateSyntheticDiplayApk("DiPlay Synthetic 2")
        val apkUri = putDocument("DiPlay-1.apk", first.apk)
        val badApkUri = putDocument("Broken.apk", "invalid-apk-content".toByteArray())
        val key2Uri = putDocument("identity.pk8", second.key)
        val cert2Uri = putDocument("certificate.p7b", second.pkcs7)

        // 1. External ACTION_SEND share to MainActivity forwards to ReceiverActivity & awaits confirmation
        val shareIntent = Intent(context, MainActivity::class.java)
            .setAction(Intent.ACTION_SEND)
            .setType(AuthenticationImportIntents.APK_MIME)
            .putExtra(Intent.EXTRA_STREAM, apkUri)
            .apply { clipData = ClipData.newRawUri("DiPlay APK", apkUri) }
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        context.startActivity(shareIntent)

        await { currentReceiver() != null }
        val receiver = requireNotNull(currentReceiver())
        assertFalse("Must wait for explicit user confirmation before importing", Accessory.store(context).exists())

        clickDialogButton("导入")
        val expectedFirstChunk = first.sha256.take(16)
        await {
            main {
                val status = receiver.findViewById<TextView>(R.id.pinStatus).text.toString()
                status.contains("资源已就绪") && status.contains(expectedFirstChunk) &&
                    receiver.findViewById<View>(R.id.clearPin).visibility == View.VISIBLE
            }
        }
        assertArrayEquals(first.pkcs7, Accessory.store(context).load().readCertificate())

        // 2. Local 3-round ECDSA self-check & redacted clipboard report
        main { receiver.findViewById<View>(R.id.checkCredential).performClick() }
        await {
            main {
                receiver.findViewById<TextView>(R.id.stats).text.toString().contains("3 轮本机 ECDSA 挑战签名自检通过") &&
                    receiver.findViewById<View>(R.id.copy).isEnabled
            }
        }
        main { receiver.findViewById<View>(R.id.copy).performClick() }
        val copied = main {
            context.getSystemService(ClipboardManager::class.java).primaryClip?.getItemAt(0)?.text?.toString().orEmpty()
        }
        assertTrue(copied.contains("CarPlay 认证资源自检"))
        assertFalse("Copied diagnostic must never leak certificate fingerprint", copied.contains(expectedFirstChunk))

        // 3. Invalid APK preserves currently verified resources
        main { AuthenticationImport.importApk(context, badApkUri) }
        await {
            main {
                receiver.findViewById<TextView>(R.id.pinFeedback).text.toString().contains("导入失败") &&
                    receiver.findViewById<TextView>(R.id.pinStatus).text.toString().contains(expectedFirstChunk)
            }
        }

        // 4. Manual two-file dialog & ContentResolver (identity.pk8 + certificate.p7b) atomic replacement
        main { receiver.findViewById<View>(R.id.importFiles).performClick() }
        clickDialogButton("取消")
        main { AuthenticationImport.importFiles(context, key2Uri, cert2Uri) }
        val expectedSecondChunk = second.sha256.take(16)
        await {
            main {
                val status = receiver.findViewById<TextView>(R.id.pinStatus).text.toString()
                status.contains("资源已就绪") && status.contains(expectedSecondChunk)
            }
        }
        assertArrayEquals(second.pkcs7, Accessory.store(context).load().readCertificate())

        // 5. Active iPhone USB session blocks import and clear
        val fakePhoneToken = Any()
        AuthenticationImport.registerPhoneSession(fakePhoneToken)
        try {
            main { AuthenticationImport.importApk(context, apkUri) }
            await {
                main {
                    receiver.findViewById<TextView>(R.id.pinFeedback).text.toString().contains("请先断开 iPhone")
                }
            }
            assertEquals(AuthenticationImportController.MSG_DISCONNECT_FIRST, AuthenticationImport.clear(context))
            assertArrayEquals(second.pkcs7, Accessory.store(context).load().readCertificate())
        } finally {
            AuthenticationImport.unregisterPhoneSession(fakePhoneToken)
        }

        // 6. Clear resources dialog removes offline-mfi cleanly
        main { receiver.findViewById<View>(R.id.clearPin).performClick() }
        clickDialogButton("清除")
        await {
            main {
                !Accessory.store(context).exists() &&
                    receiver.findViewById<View>(R.id.clearPin).visibility == View.GONE &&
                    receiver.findViewById<TextView>(R.id.pinStatus).text.toString().contains("尚未配置有效资源")
            }
        }
    }
}
