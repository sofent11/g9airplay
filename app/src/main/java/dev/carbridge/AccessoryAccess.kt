package dev.carbridge

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import dev.carbridge.rx.Accessory
import dev.carbridge.rx.AccessoryCertificate
import dev.carbridge.rx.ReceiverProbe

/**
 * Shared by phone preview and car projection. Uses locally imported DiPlay authentication
 * resources from MfiAssetStore without requiring Android System KeyChain prompts on each session.
 */
internal class AccessoryAccess(private val host: Activity) {
    private var vpnResult: ((Boolean) -> Unit)? = null
    private var apkImportFeedback: ((String) -> Unit)? = null
    private var request = 0L

    fun cancel() {
        request++
        val pending = vpnResult
        vpnResult = null
        pending?.invoke(false)
    }

    fun connect(
        starting: () -> Unit,
        error: (String) -> Unit,
        ready: (Accessory) -> Unit,
        offerImportOnMissing: Boolean = true,
    ) {
        val current = ++request
        prepareUsb(host.applicationContext, { this },
            current = { current == request && !host.isFinishing && !host.isDestroyed },
            starting, error, ready, offerImportOnMissing)
    }

    fun check(starting: () -> Unit, finish: (String) -> Unit) {
        if (AuthenticationImport.importing) {
            finish(AuthenticationImportController.MSG_IMPORTING)
            return
        }
        val current = ++request
        starting()
        Thread({
            val outcome = runCatching {
                val accessory = Accessory.loadLocal(host.applicationContext) {
                    !AuthenticationImport.hasPhoneSession()
                }
                accessory.verifySelfCheck(trials = 3)
            }.fold(
                onSuccess = {
                    "资源已就绪 · 私钥与 P-256 证书匹配，3 轮本机 ECDSA 挑战签名自检通过。尚未向 iPhone 验证身份。"
                },
                onFailure = { failure ->
                    (failure as? AccessoryCertificate.Rejected)?.message
                        ?: "本机认证资源校验未通过，请重新从 DiPlay APK 导入"
                },
            )
            host.runOnUiThread {
                if (current != request || host.isFinishing || host.isDestroyed) return@runOnUiThread
                finish(outcome)
            }
        }, "CarBridge-self-check").start()
    }

    fun confirmExternalApkImport(uri: Uri, onFeedback: (String) -> Unit) {
        if (AuthenticationImport.importing) {
            onFeedback(AuthenticationImportController.MSG_IMPORTING)
            return
        }
        if (AuthenticationImport.hasPhoneSession()) {
            onFeedback(AuthenticationImportController.MSG_DISCONNECT_FIRST)
            return
        }
        AlertDialog.Builder(host)
            .setTitle(R.string.confirm_apk_import_title)
            .setMessage(R.string.confirm_apk_import_message)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.confirm_import_action) { _, _ ->
                if (host.isFinishing || host.isDestroyed) return@setPositiveButton
                onFeedback("正在本机导入认证资源，请稍候…")
                AuthenticationImport.importApk(host, uri) { _, message ->
                    if (!host.isFinishing && !host.isDestroyed) onFeedback(message)
                }
            }
            .show()
    }

    fun launchQuickApkPicker(onFeedback: (String) -> Unit) {
        if (AuthenticationImport.importing) {
            onFeedback(AuthenticationImportController.MSG_IMPORTING)
            return
        }
        if (AuthenticationImport.hasPhoneSession()) {
            onFeedback(AuthenticationImportController.MSG_DISCONNECT_FIRST)
            return
        }
        apkImportFeedback = onFeedback
        try {
            host.startActivityForResult(AuthenticationImportIntents.pickApkIntent(), PICK_APK_QUICK)
        } catch (_: RuntimeException) {
            apkImportFeedback = null
            onFeedback("无法打开系统文件选择器，也可以通过文件管理器将 DiPlay APK 分享给 CarBridge")
        }
    }

    fun openDiplayDownload(onFeedback: (String) -> Unit) {
        try {
            host.startActivity(AuthenticationImportIntents.downloadDiplayIntent())
        } catch (_: RuntimeException) {
            onFeedback("无法打开浏览器，请访问 ${AuthenticationImportIntents.DIPLAY_DOWNLOAD_URL} 下载 DiPlay APK")
        }
    }

    internal fun promptMissingResources(onFeedback: (String) -> Unit) {
        if (host.isFinishing || host.isDestroyed) return
        AlertDialog.Builder(host)
            .setTitle(R.string.missing_auth_title)
            .setMessage(R.string.missing_auth_message)
            .setNegativeButton(R.string.cancel, null)
            .setNeutralButton(R.string.download_diplay) { _, _ -> openDiplayDownload(onFeedback) }
            .setPositiveButton(R.string.import_apk) { _, _ -> launchQuickApkPicker(onFeedback) }
            .show()
    }

    internal fun requestVpn(consent: Intent, result: (Boolean) -> Unit) {
        if (vpnResult != null || host.isFinishing || host.isDestroyed) {
            result(false)
            return
        }
        vpnResult = result
        try {
            host.startActivityForResult(consent, VPN)
        } catch (error: RuntimeException) {
            vpnResult = null
            throw error
        }
    }

    fun result(code: Int, result: Int, data: Intent? = null): Boolean {
        when (code) {
            VPN -> {
                val pending = vpnResult
                vpnResult = null
                pending?.invoke(result == Activity.RESULT_OK)
                return true
            }
            PICK_APK_QUICK -> {
                val feedback = apkImportFeedback
                apkImportFeedback = null
                val uri = if (result == Activity.RESULT_OK) data?.data else null
                if (uri != null) {
                    if (uri.scheme != "content") {
                        feedback?.invoke("请从系统文件选择器打开本地 DiPlay APK")
                    } else {
                        feedback?.invoke("正在本机导入认证资源，请稍候…")
                        AuthenticationImport.importApk(host, uri) { ok, message ->
                            if (!host.isFinishing && !host.isDestroyed) {
                                feedback?.invoke(
                                    if (ok) "认证资源已导入并通过校验，请再次点击接入 USB CarPlay"
                                    else message
                                )
                            }
                        }
                    }
                }
                return true
            }
            else -> return false
        }
    }

    private companion object {
        const val VPN = 213
        const val PICK_APK_QUICK = 216
    }
}

/** Shared gate for manual projection, automatic projection and local preview.
 * A running foreground service can reuse existing grants without retaining a dashboard.
 */
internal fun prepareUsb(
    context: Context,
    prompts: () -> AccessoryAccess?,
    current: () -> Boolean,
    starting: () -> Unit,
    error: (String) -> Unit,
    ready: (Accessory) -> Unit,
    offerImportOnMissing: Boolean,
) {
    ReceiverProbe.usbCheck(context)?.let { error(it); return }
    if (AuthenticationImport.importing) {
        error("认证资源正在导入，请完成后再连接 USB CarPlay")
        return
    }
    starting()
    Thread({
        val loaded = runCatching {
            Accessory.loadLocal(context) { !AuthenticationImport.hasPhoneSession() }
        }
        Handler(Looper.getMainLooper()).post {
            if (!current()) return@post
            val credential = loaded.getOrElse { failure ->
                val message = (failure as? AccessoryCertificate.Rejected)?.message
                    ?: "尚未配置有效的 CarPlay 认证资源，请先从 DiPlay APK 导入"
                error(message)
                if (offerImportOnMissing) prompts()?.promptMissingResources(error)
                return@post
            }
            val consent = try {
                ReceiverProbe.vpnConsent(context)
            } catch (_: RuntimeException) {
                error("系统无法请求 USB 网络授权")
                return@post
            }
            if (consent == null) {
                ready(credential)
                return@post
            }
            val ui = prompts()
            if (ui == null) {
                error("需要 VPN 授权，请打开 CarBridge 并点接入")
                return@post
            }
            try {
                ui.requestVpn(consent) { allowed ->
                    if (current()) {
                        if (allowed) ready(credential) else error("未允许 USB 网络连接")
                    }
                }
            } catch (_: RuntimeException) {
                error("系统无法请求 USB 网络授权")
            }
        }
    }, "CarBridge-credential").start()
}
