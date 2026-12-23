package dev.carbridge

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import dev.carbridge.rx.Accessory
import dev.carbridge.rx.MfiAssetStore
import java.io.InputStream
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Retains CarPlay authentication import state across Activity recreation without holding Activity
 * references or credential bytes. Modeled after WheelPlay's AuthenticationImportModel & Bootstrap.
 */
internal class AuthenticationImportController(
    private val hasSession: () -> Boolean,
    private val worker: Executor = Executor { runnable -> Thread(runnable, "CarBridge-auth-import").start() },
    private val mainPoster: (() -> Unit) -> Unit = { block ->
        if (Looper.myLooper() == Looper.getMainLooper()) block()
        else Handler(Looper.getMainLooper()).post(block)
    },
) {
    data class State(
        val busy: Boolean = false,
        val result: String? = null,
        val succeeded: Boolean = false,
    )

    sealed class ResourceStatus {
        data object Importing : ResourceStatus()
        data class Ready(val fingerprintSha256: String) : ResourceStatus()
        data object Missing : ResourceStatus()
        data object Invalid : ResourceStatus()
    }

    private val importInProgress = AtomicBoolean(false)
    private val listeners = CopyOnWriteListeners()

    @Volatile
    var state: State = State()
        private set

    val importing: Boolean get() = importInProgress.get()

    fun observe(listener: (State) -> Unit) {
        listeners.add(listener)
        listener(state)
    }

    fun unobserve(listener: (State) -> Unit) {
        listeners.remove(listener)
    }

    fun consumeResult() {
        if (!state.busy && state.result != null) {
            updateState(State())
        }
    }

    fun inspectStatus(store: MfiAssetStore, ensureBundled: () -> Unit = {}): ResourceStatus {
        if (importing) return ResourceStatus.Importing
        runCatching { ensureBundled() }
        if (!store.exists()) return ResourceStatus.Missing
        return runCatching { store.load() }.fold(
            onSuccess = { ResourceStatus.Ready(it.fingerprintSha256) },
            onFailure = { ResourceStatus.Invalid },
        )
    }

    fun importApk(
        store: MfiAssetStore,
        openApk: () -> InputStream,
        onComplete: ((Boolean, String) -> Unit)? = null,
    ) = runImport(isApk = true, onComplete = onComplete) { disconnected ->
        store.installApk(openApk, disconnected)
    }

    fun importFiles(
        store: MfiAssetStore,
        openKey: () -> InputStream,
        openCertificate: () -> InputStream,
        onComplete: ((Boolean, String) -> Unit)? = null,
    ) = runImport(isApk = false, onComplete = onComplete) { disconnected ->
        store.installFiles(openKey, openCertificate, disconnected)
    }

    fun clear(store: MfiAssetStore): String? {
        if (importing) return MSG_IMPORTING
        if (hasSession()) return MSG_DISCONNECT_FIRST
        return runCatching {
            store.clear { !hasSession() }
        }.exceptionOrNull()?.let {
            if (hasSession()) MSG_DISCONNECT_FIRST else "清除认证资源失败，请稍后重试"
        }?.also { failure ->
            updateState(State(result = failure, succeeded = false))
        } ?: run {
            updateState(State(result = "已清除本机导入的 CarPlay 认证资源", succeeded = true))
            null
        }
    }

    private fun runImport(
        isApk: Boolean,
        onComplete: ((Boolean, String) -> Unit)?,
        block: (() -> Boolean) -> Unit,
    ) {
        if (state.busy) return
        if (hasSession()) {
            val message = MSG_DISCONNECT_FIRST
            updateState(State(result = message, succeeded = false))
            onComplete?.invoke(false, message)
            return
        }
        if (!importInProgress.compareAndSet(false, true)) return
        updateState(State(busy = true))
        worker.execute {
            var ok = false
            val message = try {
                val disconnected = { !hasSession() }
                block(disconnected)
                ok = true
                MSG_IMPORT_SUCCESS
            } catch (_: Exception) {
                if (hasSession()) MSG_DISCONNECT_FIRST
                else if (isApk) MSG_IMPORT_APK_FAILED
                else MSG_IMPORT_FILES_FAILED
            } finally {
                importInProgress.set(false)
            }
            mainPoster {
                updateState(State(busy = false, result = message, succeeded = ok))
                onComplete?.invoke(ok, message)
            }
        }
    }

    private fun updateState(next: State) {
        state = next
        listeners.notifyAll(next)
    }

    private class CopyOnWriteListeners {
        private val items = Collections.newSetFromMap(ConcurrentHashMap<(State) -> Unit, Boolean>())
        fun add(listener: (State) -> Unit) { items.add(listener) }
        fun remove(listener: (State) -> Unit) { items.remove(listener) }
        fun notifyAll(state: State) { items.toList().forEach { it(state) } }
    }

    companion object {
        const val MSG_IMPORTING = "正在本机导入认证资源，请稍候"
        const val MSG_DISCONNECT_FIRST = "请先断开 iPhone，再导入或清除认证资源"
        const val MSG_IMPORT_SUCCESS = "认证资源已导入并通过校验，现在可以连接 iPhone"
        const val MSG_IMPORT_APK_FAILED =
            "导入失败：请使用包含 identity.pk8 和 certificate.p7b 的 DiPlay APK（不超过 256 MB）。原有资源已保留。"
        const val MSG_IMPORT_FILES_FAILED =
            "导入失败：请选择有效且匹配的 PKCS#8 私钥和 P-256 证书（各不超过 16 KB）。原有资源已保留。"
    }
}

/** Process-wide CarPlay authentication import & active iPhone USB session registry. */
internal object AuthenticationImport {
    private val activePhoneSessions = Collections.newSetFromMap(ConcurrentHashMap<Any, Boolean>())

    fun registerPhoneSession(token: Any) {
        activePhoneSessions.add(token)
    }

    fun unregisterPhoneSession(token: Any) {
        activePhoneSessions.remove(token)
    }

    fun hasPhoneSession(): Boolean = activePhoneSessions.isNotEmpty()

    val controller = AuthenticationImportController(hasSession = ::hasPhoneSession)

    val importing: Boolean get() = controller.importing

    fun status(context: Context): AuthenticationImportController.ResourceStatus {
        val app = context.applicationContext
        val store = Accessory.store(app)
        return controller.inspectStatus(store) {
            store.ensureBundled(app.assets) { !hasPhoneSession() }
        }
    }

    fun openContentStream(context: Context, uri: Uri): InputStream {
        require(uri.scheme == "content") { "Expected a selected local document" }
        return requireNotNull(context.applicationContext.contentResolver.openInputStream(uri))
    }

    fun importApk(context: Context, apk: Uri, onComplete: ((Boolean, String) -> Unit)? = null) {
        val app = context.applicationContext
        controller.importApk(Accessory.store(app), { openContentStream(app, apk) }, onComplete)
    }

    fun importFiles(
        context: Context,
        key: Uri,
        certificate: Uri,
        onComplete: ((Boolean, String) -> Unit)? = null,
    ) {
        val app = context.applicationContext
        controller.importFiles(
            Accessory.store(app),
            { openContentStream(app, key) },
            { openContentStream(app, certificate) },
            onComplete,
        )
    }

    fun clear(context: Context): String? = controller.clear(Accessory.store(context.applicationContext))
}

/** Restricts external APK share/open entry points to explicit local content:// documents. */
internal object AuthenticationImportIntents {
    const val DIPLAY_DOWNLOAD_URL = "https://shihabal3amri.github.io/DiPlay/"
    const val APK_MIME = "application/vnd.android.package-archive"

    fun isExternalApkIntent(intent: Intent?): Boolean =
        intent?.action == Intent.ACTION_SEND || intent?.action == Intent.ACTION_VIEW

    fun apk(intent: Intent?): Uri? {
        if (intent == null) return null
        return resolveContentUri(
            action = intent.action,
            data = intent.data,
            stream = try {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(Intent.EXTRA_STREAM)
            } catch (_: RuntimeException) {
                null
            },
            clipUri = try {
                intent.clipData?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.uri
            } catch (_: RuntimeException) {
                null
            },
            schemeOf = { it.scheme },
        )
    }

    internal fun <T : Any> resolveContentUri(
        action: String?,
        data: T?,
        stream: T?,
        clipUri: T?,
        schemeOf: (T) -> String?,
    ): T? {
        val candidate = when (action) {
            Intent.ACTION_SEND -> stream ?: clipUri
            Intent.ACTION_VIEW -> data
            else -> null
        }
        return candidate?.takeIf { schemeOf(it) == "content" }
    }

    fun forwardToReceiver(context: Context, uri: Uri): Intent =
        Intent(context, ReceiverActivity::class.java)
            .setAction(Intent.ACTION_VIEW)
            .setDataAndType(uri, APK_MIME)
            .apply {
                clipData = ClipData.newRawUri("DiPlay APK", uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }

    fun pickApkIntent(): Intent =
        Intent(Intent.ACTION_OPEN_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE)
            .setType("*/*")
            .putExtra(Intent.EXTRA_LOCAL_ONLY, true)

    fun pickResourceIntent(): Intent =
        Intent(Intent.ACTION_OPEN_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE)
            .setType("*/*")
            .putExtra(Intent.EXTRA_LOCAL_ONLY, true)

    fun downloadDiplayIntent(): Intent =
        Intent(Intent.ACTION_VIEW, Uri.parse(DIPLAY_DOWNLOAD_URL))
}
