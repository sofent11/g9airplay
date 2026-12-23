package com.shilapi.xcertplay.mfi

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
import java.io.File
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.util.Date

class LocalMfiAuthenticationClientTest {
    @get:Rule val temporary = TemporaryFolder()

    private fun syntheticIdentity(curve: String = "secp256r1", pkcs7: Boolean = false): Pair<ByteArray, ByteArray> {
        val generator = KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec(curve))
        }
        val pair = generator.generateKeyPair()
        val algorithm = AlgorithmIdentifier(X9ObjectIdentifiers.ecdsa_with_SHA256)
        val name = X500Name("CN=CarBridge synthetic test only")
        val tbs = V3TBSCertificateGenerator().apply {
            setSerialNumber(ASN1Integer(BigInteger.ONE))
            setSignature(algorithm)
            setIssuer(name)
            setSubject(name)
            setStartDate(Time(Date(0)))
            setEndDate(Time(Date(4102444800000L)))
            setSubjectPublicKeyInfo(SubjectPublicKeyInfo.getInstance(pair.public.encoded))
        }.generateTBSCertificate()
        val signer = Signature.getInstance("SHA256withECDSA")
        signer.initSign(pair.private)
        signer.update(tbs.encoded)
        val derCert = DERSequence(arrayOf<ASN1Encodable>(
            tbs, algorithm, DERBitString(signer.sign()),
        )).encoded
        val certBytes = if (!pkcs7) derCert else {
            val cf = CertificateFactory.getInstance("X.509")
            val x509 = cf.generateCertificate(derCert.inputStream()) as X509Certificate
            cf.generateCertPath(listOf(x509)).getEncoded("PKCS7")
        }
        return pair.private.encoded to certBytes
    }

    private fun writeIdentity(pkcs7: Boolean = false, curve: String = "secp256r1"): Pair<File, ByteArray> {
        val dir = temporary.newFolder()
        val (key, cert) = syntheticIdentity(curve = curve, pkcs7 = pkcs7)
        File(dir, "identity.pk8").writeBytes(key)
        File(dir, "certificate.p7b").writeBytes(cert)
        return dir to cert
    }

    @Test fun freshDigestsVerifyWithoutDoubleHashingAndSupportBothDerAndPkcs7() {
        for (pkcs7 in listOf(false, true)) {
            val (directory, rawCert) = writeIdentity(pkcs7 = pkcs7)
            var count = 0
            val client = LocalMfiAuthenticationClient.load(directory) { count++ }
            assertArrayEquals(rawCert, client.readCertificate())
            val leaf = CertificateFactory.getInstance("X.509")
                .generateCertificates(client.readCertificate().inputStream()).single() as X509Certificate
            val expectedPin = MessageDigest.getInstance("SHA-256").digest(leaf.encoded)
                .joinToString("") { "%02X".format(it.toInt() and 0xff) }
            assertEquals(expectedPin, client.fingerprintSha256)
            repeat(6) { index ->
                val digest = MessageDigest.getInstance("SHA-256").digest("challenge-$index".toByteArray())
                val signature = client.signChallenge(digest)
                assertEquals(64, signature.size)
                val der = DERSequence(arrayOf(
                    ASN1Integer(BigInteger(1, signature.copyOfRange(0, 32))),
                    ASN1Integer(BigInteger(1, signature.copyOfRange(32, 64))),
                )).encoded
                val verifier = Signature.getInstance("NONEwithECDSA")
                verifier.initVerify(leaf.publicKey)
                verifier.update(digest)
                assertTrue(verifier.verify(der))
                digest[0] = (digest[0].toInt() xor 1).toByte()
                verifier.initVerify(leaf.publicKey)
                verifier.update(digest)
                assertFalse(verifier.verify(der))
            }
            assertEquals(6, count)
            client.verifySelfCheck(trials = 3)
            assertEquals(9, count)
            assertEquals(3, client.protocolMajor())
            assertEquals(MfiCertificateType.MFI, client.certificateType)
        }
    }

    @Test fun rejectsDifferentPrivateKeyAndNonP256Curve() {
        val (directory, _) = writeIdentity()
        val other = KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec("secp256r1"))
        }.generateKeyPair()
        File(directory, "identity.pk8").writeBytes(other.private.encoded)
        assertThrows(IllegalArgumentException::class.java) { LocalMfiAuthenticationClient.load(directory) }

        val (p384Dir, _) = writeIdentity(curve = "secp384r1")
        assertThrows(IllegalArgumentException::class.java) { LocalMfiAuthenticationClient.load(p384Dir) }
    }

    @Test fun rejectsIncompleteIdentityAndWrongChallengeLength() {
        assertThrows(Exception::class.java) { LocalMfiAuthenticationClient.load(temporary.newFolder()) }
        val (directory, _) = writeIdentity()
        val client = LocalMfiAuthenticationClient.load(directory)
        for (length in listOf(0, 20, 31, 33, 64)) {
            assertThrows(IllegalArgumentException::class.java) { client.signChallenge(ByteArray(length)) }
        }
        assertThrows(IllegalArgumentException::class.java) { client.readCertificate(1) }
    }

    @Test fun certificateIsReturnedAsIndependentCopyAndSurvivesReload() {
        val (directory, _) = writeIdentity(pkcs7 = true)
        val first = LocalMfiAuthenticationClient.load(directory)
        val certificate = first.readCertificate()
        val second = LocalMfiAuthenticationClient.load(directory)
        assertArrayEquals(certificate, second.readCertificate())
        certificate.fill(0)
        assertFalse(first.readCertificate().all { it == 0.toByte() })
        assertEquals(64, second.signChallenge(ByteArray(32) { it.toByte() }).size)
    }
}
