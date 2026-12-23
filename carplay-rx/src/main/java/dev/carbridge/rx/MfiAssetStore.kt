package dev.carbridge.rx

import android.content.res.AssetManager
import com.shilapi.xcertplay.mfi.LocalMfiAuthenticationClient
import java.io.File
import java.io.FileNotFoundException
import java.io.InputStream
import java.nio.file.Files
import java.util.zip.ZipFile

/**
 * Local CarPlay authentication asset provisioning modeled after WheelPlay's MfiAssetStore.
 * Extracts only the fixed DiPlay offline-mfi pair, never executes APK code, and commits atomically.
 */
class MfiAssetStore(private val root: File) {
    private val target get() = File(root, LocalMfiAuthenticationClient.DIRECTORY)
    private val previous get() = File(root, "offline-mfi.previous")

    fun load(): LocalMfiAuthenticationClient = synchronized(lock) {
        recover()
        cleanAbandonedImports()
        LocalMfiAuthenticationClient.load(target)
    }

    fun exists(): Boolean = synchronized(lock) {
        recover()
        cleanAbandonedImports()
        target.exists()
    }

    /** Installs optional privately-bundled APK assets on first use without overwriting user imports. */
    fun ensureBundled(assets: AssetManager, canInstall: () -> Boolean = { true }): Boolean = synchronized(lock) {
        recover()
        cleanAbandonedImports()
        if (target.exists()) return true
        try {
            assets.open("$ASSET_DIR/$KEY").close()
            assets.open("$ASSET_DIR/$CERTIFICATE").close()
        } catch (_: FileNotFoundException) {
            return false
        }
        installFiles(
            { assets.open("$ASSET_DIR/$KEY") },
            { assets.open("$ASSET_DIR/$CERTIFICATE") },
            canInstall,
        )
        true
    }

    fun installFiles(
        key: () -> InputStream,
        certificate: () -> InputStream,
        canInstall: () -> Boolean = { true },
    ): LocalMfiAuthenticationClient = synchronized(lock) {
        cleanAbandonedImports()
        install(canInstall) { staging ->
            key().use { copyBounded(it, File(staging, KEY), MAX_RESOURCE_BYTES) }
            certificate().use { copyBounded(it, File(staging, CERTIFICATE), MAX_RESOURCE_BYTES) }
        }
    }

    fun installApk(
        input: () -> InputStream,
        canInstall: () -> Boolean = { true },
    ): LocalMfiAuthenticationClient = synchronized(lock) {
        check(canInstall()) { "Disconnect iPhone before importing" }
        prepareRoot()
        cleanAbandonedImports()
        val apk = File.createTempFile("mfi-import-", ".apk", root)
        try {
            input().use { copyBounded(it, apk, MAX_APK_BYTES) }
            ZipFile(apk).use { zip ->
                val entries = zip.entries().asSequence().filter { it.name in APK_ENTRIES }.toList()
                require(entries.size == 2 && entries.map { it.name }.toSet() == APK_ENTRIES) {
                    "APK must contain exactly one of each authentication resource"
                }
                install(canInstall) { staging ->
                    for (entry in entries) {
                        require(!entry.isDirectory && entry.size <= MAX_RESOURCE_BYTES) {
                            "Invalid resource size"
                        }
                        val name = if (entry.name == APK_KEY_ENTRY) KEY else CERTIFICATE
                        zip.getInputStream(entry).use {
                            copyBounded(it, File(staging, name), MAX_RESOURCE_BYTES)
                        }
                    }
                }
            }
        } finally {
            apk.delete()
        }
    }

    fun clear(canClear: () -> Boolean = { true }) = synchronized(lock) {
        check(canClear()) { "Disconnect iPhone before clearing authentication resources" }
        cleanAbandonedImports()
        check((!previous.exists() || previous.deleteRecursively()) &&
            (!target.exists() || target.deleteRecursively())) {
            "Could not clear authentication resources"
        }
    }

    private fun install(
        canInstall: () -> Boolean,
        write: (File) -> Unit,
    ): LocalMfiAuthenticationClient {
        check(canInstall()) { "Disconnect iPhone before importing" }
        prepareRoot()
        recover()
        val staging = Files.createTempDirectory(root.toPath(), "mfi-import-").toFile()
        try {
            write(staging)
            // Includes P-256 checks and a random challenge signature to prove the pair matches.
            val verified = LocalMfiAuthenticationClient.load(staging)
            check(canInstall()) { "Disconnect iPhone before importing" }
            if (target.exists()) {
                check(target.renameTo(previous)) { "Could not preserve current resources" }
            }
            if (!staging.renameTo(target)) {
                if (previous.exists()) {
                    check(previous.renameTo(target)) { "Could not restore current resources" }
                }
                error("Could not install resources")
            }
            previous.deleteRecursively()
            return verified
        } finally {
            staging.deleteRecursively()
        }
    }

    /** Recover a process death between the two directory renames. */
    private fun recover() {
        if (!previous.exists()) return
        if (target.exists() && runCatching { LocalMfiAuthenticationClient.load(target) }.isSuccess) {
            check(previous.deleteRecursively()) { "Could not clean up previous resources" }
        } else {
            LocalMfiAuthenticationClient.load(previous)
            check((!target.exists() || target.deleteRecursively()) && previous.renameTo(target)) {
                "Could not restore resources"
            }
        }
    }

    private fun cleanAbandonedImports() {
        root.listFiles()?.filter { it.name.startsWith("mfi-import-") }?.forEach {
            check(it.deleteRecursively()) { "Could not clean up interrupted import" }
        }
    }

    private fun prepareRoot() {
        check(root.isDirectory || root.mkdirs()) { "Could not prepare private storage" }
    }

    companion object {
        const val ASSET_DIR = LocalMfiAuthenticationClient.DIRECTORY
        const val KEY = LocalMfiAuthenticationClient.KEY_FILE
        const val CERTIFICATE = LocalMfiAuthenticationClient.CERTIFICATE_FILE
        const val APK_KEY_ENTRY = "assets/$ASSET_DIR/$KEY"
        const val APK_CERTIFICATE_ENTRY = "assets/$ASSET_DIR/$CERTIFICATE"
        const val MAX_RESOURCE_BYTES = 16L * 1024
        const val MAX_APK_BYTES = 256L * 1024 * 1024
        private val APK_ENTRIES = setOf(APK_KEY_ENTRY, APK_CERTIFICATE_ENTRY)
        private val lock = Any()

        private fun copyBounded(input: InputStream, target: File, limit: Long) {
            // All staging files reside under the application's noBackupFilesDir.
            check(target.createNewFile() || target.isFile) { "Could not create resource" }
            check(target.setReadable(false, false) && target.setReadable(true, true) &&
                target.setWritable(false, false) && target.setWritable(true, true)) {
                "Could not protect resource"
            }
            val buffer = ByteArray(8192)
            try {
                target.outputStream().use { output ->
                    var total = 0L
                    while (true) {
                        if (Thread.currentThread().isInterrupted) throw InterruptedException()
                        val count = input.read(buffer)
                        if (count < 0) break
                        total += count
                        require(total <= limit) { "Import file is too large" }
                        output.write(buffer, 0, count)
                    }
                    require(total > 0) { "Import file is empty" }
                    output.fd.sync()
                }
            } finally {
                buffer.fill(0)
            }
        }
    }
}
