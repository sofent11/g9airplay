// CarBridge (2026-12-20): load local offline-mfi PKCS#8 + P-256 certificate pair (WheelPlay/DiPlay) or Android KeyChain handle.
package com.shilapi.xcertplay.mfi

import org.bouncycastle.asn1.ASN1Integer
import org.bouncycastle.asn1.ASN1Sequence
import org.bouncycastle.asn1.DERSequence
import java.io.ByteArrayOutputStream
import java.io.File
import java.math.BigInteger
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.interfaces.ECPublicKey
import java.security.spec.PKCS8EncodedKeySpec

/**
 * Experimental, local P-256 provider. Identity provisioning is owned by the host application.
 * A valid signature here proves key consistency, not that an iPhone trusts the identity.
 */
class LocalMfiAuthenticationClient private constructor(
    private val privateKey: PrivateKey,
    private val certificate: ByteArray,
    private val leaf: X509Certificate,
    private val onSignature: (Int) -> Unit = {},
) : MfiAuthenticator {
    val fingerprintSha256: String by lazy { sha256Hex(leaf.encoded) }

    override fun protocolMajor(): Int = 3

    override fun readCertificate(maximumOutputLength: Int): ByteArray {
        require(maximumOutputLength > 0 && certificate.size <= maximumOutputLength) {
            "Local certificate exceeds the requested output limit"
        }
        return certificate.copyOf()
    }

    override fun signChallenge(challenge: ByteArray): ByteArray {
        val result = derToRaw(signDigest(challenge))
        onSignature(challenge.size)
        return result
    }

    /** Exercises raw 64-byte signing and positive/negative verification without opening USB or VPN. */
    fun verifySelfCheck(trials: Int = 3) {
        require(trials > 0)
        val publicKey = leaf.publicKey
        repeat(trials) {
            val digest = ByteArray(32).also(SecureRandom()::nextBytes)
            val raw = signChallenge(digest)
            check(raw.size == 64) { "Unexpected raw ECDSA signature size" }
            val der = DERSequence(arrayOf(
                ASN1Integer(BigInteger(1, raw.copyOfRange(0, 32))),
                ASN1Integer(BigInteger(1, raw.copyOfRange(32, 64))),
            )).encoded
            val verifier = Signature.getInstance("NONEwithECDSA")
            verifier.initVerify(publicKey)
            verifier.update(digest)
            check(verifier.verify(der)) { "Signature verification failed" }
            digest[0] = (digest[0].toInt() xor 1).toByte()
            verifier.initVerify(publicKey)
            verifier.update(digest)
            check(!verifier.verify(der)) { "Changed challenge was incorrectly accepted" }
        }
    }

    private fun signDigest(challenge: ByteArray): ByteArray {
        require(challenge.size == 32) { "Local MFi v3 expects a 32-byte digest" }
        // The iAP2/AirPlay caller supplies a digest already. Do not hash it a second time.
        val signer = Signature.getInstance("NONEwithECDSA")
        signer.initSign(privateKey)
        signer.update(challenge)
        return signer.sign()
    }

    companion object {
        /** Private app directory under noBackupFilesDir storing imported DiPlay authentication resources. */
        const val DIRECTORY = "offline-mfi"
        const val KEY_FILE = "identity.pk8"
        const val CERTIFICATE_FILE = "certificate.p7b"
        private const val MAX_FILE_BYTES = 16 * 1024
        private const val P256_ORDER_HEX =
            "ffffffff00000000ffffffffffffffffbce6faada7179e84f3b9cac2fc632551"

        fun sha256Hex(encoded: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(encoded)
                .joinToString("") { "%02X".format(it.toInt() and 0xff) }

        fun p256PublicKey(certificate: X509Certificate): ECPublicKey {
            val publicKey = certificate.publicKey as? ECPublicKey
                ?: throw IllegalArgumentException("Expected an EC accessory certificate")
            require(publicKey.params.order.toString(16) == P256_ORDER_HEX) {
                "Expected a P-256 accessory certificate"
            }
            return publicKey
        }

        fun signingKey(leaf: X509Certificate): ECPublicKey {
            leaf.checkValidity()
            require(leaf.basicConstraints < 0 && leaf.keyUsage?.firstOrNull() != false)
            return p256PublicKey(leaf)
        }

        fun load(directory: File, onSignature: (Int) -> Unit = {}): LocalMfiAuthenticationClient {
            require(directory.isDirectory) { "Offline MFi directory is missing or invalid" }
            val encodedKey = readBounded(File(directory, KEY_FILE))
            val privateKey = try {
                KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(encodedKey))
            } finally {
                encodedKey.fill(0)
            }
            val certificate = readBounded(File(directory, CERTIFICATE_FILE))
            val certificates = CertificateFactory.getInstance("X.509")
                .generateCertificates(certificate.inputStream())
            require(certificates.size == 1) { "Expected one accessory certificate" }
            val leaf = certificates.single() as? X509Certificate
                ?: throw IllegalArgumentException("Expected an X.509 accessory certificate")
            val publicKey = p256PublicKey(leaf)
            require(certificate.size in 1..MfiAuthenticationClient.DEFAULT_MAXIMUM_CERTIFICATE_OUTPUT_LENGTH) {
                "Local certificate size is out of range"
            }
            val client = LocalMfiAuthenticationClient(privateKey, certificate, leaf, onSignature)
            verifyKeyPair(client, publicKey)
            return client
        }

        fun fromKeyChain(
            privateKey: PrivateKey,
            leaf: X509Certificate,
            onSignature: (Int) -> Unit = {},
        ): LocalMfiAuthenticationClient {
            val publicKey = signingKey(leaf)
            val certificate = CertificateFactory.getInstance("X.509")
                .generateCertPath(listOf(leaf)).getEncoded("PKCS7")
            require(certificate.size in 1..MfiAuthenticationClient.DEFAULT_MAXIMUM_CERTIFICATE_OUTPUT_LENGTH)
            val client = LocalMfiAuthenticationClient(privateKey, certificate, leaf, onSignature)
            verifyKeyPair(client, publicKey)
            return client
        }

        private fun verifyKeyPair(client: LocalMfiAuthenticationClient, publicKey: ECPublicKey) {
            val challenge = ByteArray(32).also(SecureRandom()::nextBytes)
            val signature = client.signDigest(challenge)
            derToRaw(signature) // Exercise the same output conversion before opening USB or a VPN.
            val verifier = Signature.getInstance("NONEwithECDSA")
            verifier.initVerify(publicKey)
            verifier.update(challenge)
            require(verifier.verify(signature)) { "Local private key does not match certificate" }
        }

        private fun readBounded(file: File): ByteArray = file.inputStream().use { stream ->
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(1024)
            try {
                while (true) {
                    val count = stream.read(buffer)
                    if (count < 0) break
                    require(output.size() + count <= MAX_FILE_BYTES) { "Local identity file is too large" }
                    output.write(buffer, 0, count)
                }
                output.toByteArray().also { require(it.isNotEmpty()) { "Local identity file is empty" } }
            } finally {
                buffer.fill(0)
            }
        }

        internal fun derToRaw(der: ByteArray): ByteArray {
            val sequence = ASN1Sequence.getInstance(der)
            require(sequence.size() == 2) { "Invalid ECDSA signature" }
            val result = ByteArray(64)
            for (index in 0..1) {
                val value = ASN1Integer.getInstance(sequence.getObjectAt(index)).value
                require(value.signum() > 0 && value.bitLength() <= 256) { "Invalid ECDSA integer" }
                val bytes = value.toByteArray()
                val skip = if (bytes.size == 33 && bytes[0] == 0.toByte()) 1 else 0
                val length = bytes.size - skip
                bytes.copyInto(result, index * 32 + 32 - length, skip)
            }
            return result
        }
    }
}
