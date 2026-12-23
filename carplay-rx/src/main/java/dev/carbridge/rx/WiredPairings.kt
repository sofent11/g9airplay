package dev.carbridge.rx

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import com.shilapi.xcertplay.transport.LockdownPairRecord
import com.shilapi.xcertplay.transport.LockdownSessionIdentity
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.security.KeyStore
import java.security.MessageDigest
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** One local, non-backed-up record per iPhone. The USB public key selects a file, never grants trust. */
internal class WiredPairings(context: Context) {
    private val directory = File(context.noBackupFilesDir, "wired-pairings-v1")

    class Unavailable : IOException("Cannot read local USB pairing")

    fun hasRecords() = synchronized(lock) { directory.exists() && directory.list()?.isNotEmpty() != false }

    fun load(deviceKey: ByteArray): LockdownSessionIdentity? = synchronized(lock) {
        try {
            val id = deviceId(deviceKey)
            val file = AtomicFile(File(directory, id))
            if (!file.baseFile.exists()) return null
            val blob = file.readFully()
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key(create = false), GCMParameterSpec(128, blob, 0, IV_SIZE))
            cipher.updateAAD(id.toByteArray())
            val clear = cipher.doFinal(blob, IV_SIZE, blob.size - IV_SIZE)
            try {
                StoredIdentity(ByteBuffer.wrap(clear))
            } finally {
                clear.fill(0)
            }
        } catch (_: Exception) {
            // Never treat a locked keystore, damaged file or swapped record as new consent.
            throw Unavailable()
        }
    }

    fun save(record: LockdownPairRecord) = synchronized(lock) {
        val id = deviceId(record.devicePublicKeyPem)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key(create = true))
        check(cipher.iv.size == IV_SIZE)
        cipher.updateAAD(id.toByteArray())
        val clear = encode(record)
        val blob = try {
            cipher.iv + cipher.doFinal(clear)
        } finally {
            clear.fill(0)
        }
        val file = AtomicFile(File(directory, id))
        val out = file.startWrite()
        try {
            out.write(blob)
            file.finishWrite(out)
        } catch (e: Exception) {
            file.failWrite(out)
            throw e
        }
        // AtomicFile can report a rename failure only to logcat.
        check(file.readFully().contentEquals(blob))
    }

    fun forgetAll(): Boolean = synchronized(lock) {
        try {
            val store = KeyStore.getInstance(KEYSTORE).apply { load(null) }
            store.deleteEntry(ALIAS)
            directory.deleteRecursively() && !store.containsAlias(ALIAS)
        } catch (_: Exception) {
            false
        }
    }

    private fun deviceId(key: ByteArray): String {
        require(key.isNotEmpty())
        return Base64.getUrlEncoder().withoutPadding().encodeToString(
            MessageDigest.getInstance("SHA-256").digest(key)
        )
    }

    private fun key(create: Boolean): SecretKey {
        val store = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        (store.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        check(create)
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
        generator.init(KeyGenParameterSpec.Builder(ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256).build())
        return generator.generateKey()
    }

    // The local root is the TLS client identity. No escrow bag, Wi-Fi address or unused host key.
    private fun encode(identity: LockdownSessionIdentity): ByteArray {
        val fields = listOf(identity.hostId.toByteArray(), identity.systemBuid.toByteArray(),
            identity.deviceCertificatePem, identity.rootCertificatePem, identity.rootPrivateKeyPem)
        return try {
            val buffer = ByteBuffer.allocate(fields.sumOf { 4 + it.size })
            for (field in fields) buffer.putInt(field.size).put(field)
            buffer.array()
        } finally {
            fields.last().fill(0)
        }
    }

    private class StoredIdentity(buffer: ByteBuffer) : LockdownSessionIdentity {
        override val hostId = buffer.field().decodeToString()
        override val systemBuid = buffer.field().decodeToString()
        private val deviceCertificate = buffer.field()
        private val rootCertificate = buffer.field()
        private val privateKey = buffer.field()

        // The TLS factory wipes its inputs after each of the session and service handshakes.
        override val deviceCertificatePem get() = deviceCertificate.copyOf()
        override val rootCertificatePem get() = rootCertificate.copyOf()
        override val rootPrivateKeyPem get() = privateKey.copyOf()

        init {
            require(!buffer.hasRemaining() && hostId.isNotBlank() && systemBuid.isNotBlank())
        }

        private fun ByteBuffer.field(): ByteArray {
            val length = int
            require(length in 1..remaining())
            return ByteArray(length).also { get(it) }
        }
    }

    private companion object {
        val lock = Any()
        const val KEYSTORE = "AndroidKeyStore"
        const val ALIAS = "carbridge_usb_pairings_v1"
        const val IV_SIZE = 12
    }
}
