package dev.carbridge.rx

import com.shilapi.xcertplay.mfi.LocalMfiAuthenticationClient
import java.io.InputStream
import java.security.MessageDigest
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.zip.ZipInputStream

/**
 * Public certificate inspection and fingerprint comparison helper.
 * Full DiPlay offline-mfi credential pair provisioning is handled by [MfiAssetStore].
 */
object AccessoryCertificate {
    class Rejected(message: String) : IllegalArgumentException(message)

    private const val MAX_PUBLIC_BYTES = 65_536
    private const val MAX_EXPANDED_BYTES = 512L * 1024 * 1024

    private fun fingerprint(leaf: X509Certificate): String =
        MessageDigest.getInstance("SHA-256").digest(leaf.encoded)
            .joinToString("") { "%02X".format(it.toInt() and 255) }

    internal fun checkMatch(leaf: X509Certificate, expected: String?) {
        if (expected != null && expected != fingerprint(leaf))
            throw Rejected("所选系统凭据与导入的证书指纹不匹配，未使用该凭据")
    }

    fun readFingerprint(input: InputStream): String {
        var manifest = false
        var candidate: ByteArray? = null
        var remaining = MAX_EXPANDED_BYTES
        var entries = 0
        ZipInputStream(input.buffered()).use { zip ->
            while (true) {
                if (Thread.currentThread().isInterrupted) throw InterruptedException()
                val entry = zip.nextEntry ?: break
                if (++entries > 32_768 || entry.size > remaining) throw Rejected("安装包过大，请检查文件")
                val name = entry.name
                when {
                    name == "AndroidManifest.xml" -> {
                        if (manifest || zip.read() != 3 || zip.read() != 0 || zip.read() != 8 || zip.read() != 0)
                            throw Rejected("无法识别 APK 清单")
                        manifest = true
                        remaining -= 4
                    }
                    name.startsWith("assets/") && name.endsWith("/certificate.p7b") &&
                        ".." !in name && '\\' !in name -> {
                        if (candidate != null) throw Rejected("包含多个公开证书包，不能确定配件证书")
                        if (entry.size > MAX_PUBLIC_BYTES) throw Rejected("公开证书过大")
                        val buffer = ByteArray(MAX_PUBLIC_BYTES + 1)
                        var length = 0
                        while (length < buffer.size) {
                            val count = zip.read(buffer, length, buffer.size - length)
                            if (count < 0) break
                            length += count
                        }
                        if (length !in 1..MAX_PUBLIC_BYTES) throw Rejected("公开证书为空或超过大小限制")
                        candidate = buffer.copyOf(length)
                        remaining -= length
                    }
                }
                // Stream past unrelated entries, including when ZIP sizes are absent or inaccurate.
                while (remaining >= 0) {
                    val count = zip.skip(minOf(remaining + 1, 1_048_576L))
                    if (count == 0L) break
                    remaining -= count
                    if (Thread.currentThread().isInterrupted) throw InterruptedException()
                }
                if (remaining < 0) throw Rejected("安装包展开后过大")
            }
        }
        if (!manifest) throw Rejected("请选择有效的 Android APK 文件")
        val bytes = candidate ?: throw Rejected("未发现可用的公开配件证书，原设置已保留")
        return try {
            val certs = CertificateFactory.getInstance("X.509")
                .generateCertPath(bytes.inputStream(), "PKCS7").certificates
            val leaf = certs.filterIsInstance<X509Certificate>().single { it.basicConstraints < 0 }
            LocalMfiAuthenticationClient.signingKey(leaf)
            fingerprint(leaf)
        } catch (_: Exception) {
            throw Rejected("需包含一张有效的 P-256 签名用配件证书，请检查证书格式和有效期")
        }
    }
}
