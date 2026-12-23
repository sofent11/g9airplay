package dev.carbridge

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.View
import android.widget.FrameLayout
import android.widget.Toast
import dev.carbridge.AuthenticationImportController.ResourceStatus
import dev.carbridge.databinding.ReceiverBinding
import dev.carbridge.rx.Accessory
import dev.carbridge.rx.ReceiverProbe
import dev.carbridge.rx.UsbLinkCheck

class PreviewWindow(context: Context, attrs: AttributeSet) : FrameLayout(context, attrs) {
    var contact: ((MotionEvent) -> Boolean)? = null

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (contact?.invoke(event) != true) return false
        val done = event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL
        parent.requestDisallowInterceptTouchEvent(!done)
        if (event.actionMasked == MotionEvent.ACTION_UP) performClick()
        return true
    }

    override fun performClick(): Boolean = super.performClick()

    override fun onMeasure(width: Int, height: Int) {
        super.onMeasure(width, MeasureSpec.makeMeasureSpec(MeasureSpec.getSize(width) * 9 / 16, MeasureSpec.EXACTLY))
    }
}

class ReceiverActivity : Activity(), SurfaceHolder.Callback {
    private lateinit var ui: ReceiverBinding
    private val main = Handler(Looper.getMainLooper())
    private var probe: ReceiverProbe? = null
    private var credential: Accessory? = null
    private var opening = false
    private var checking = false
    private var run = 0
    private var statusSeq = 0
    private var lastReport = ""
    private var feedbackMessage = ""
    private var pendingKeyUri: Uri? = null

    private enum class Check(val title: String) {
        USB("USB 数据连接检测"), CREDENTIAL("CarPlay 认证资源自检"), PREVIEW("预览未开始")
    }

    private var lastCheck: Check? = null
    private val access = AccessoryAccess(this)
    private var reader: Thread? = null

    private val importObserver: (AuthenticationImportController.State) -> Unit = { state ->
        main.post {
            if (isFinishing || isDestroyed) return@post
            if (state.busy) {
                updateControlsEnabled()
                ui.pinStatus.setText(R.string.accessory_importing)
                showFeedback(AuthenticationImportController.MSG_IMPORTING)
            } else {
                val message = state.result
                if (message != null) {
                    AuthenticationImport.controller.consumeResult()
                    clearCredentialReport()
                    refreshCertificateStatus(message)
                } else {
                    updateControlsEnabled()
                }
            }
        }
    }

    private val refresh = object : Runnable {
        override fun run() {
            val current = probe ?: return
            ui.status.text = current.status
            ui.stats.text = current.report()
            main.postDelayed(this, 300)
        }
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        @Suppress("DEPRECATION")
        pendingKeyUri = state?.getParcelable(STATE_PENDING_KEY)
        feedbackMessage = state?.getString(STATE_FEEDBACK).orEmpty()
        ui = ReceiverBinding.inflate(layoutInflater)
        setContentView(ui.root)
        ui.root.setOnApplyWindowInsetsListener { view, insets ->
            @Suppress("DEPRECATION")
            view.setPadding(
                insets.systemWindowInsetLeft, insets.systemWindowInsetTop,
                insets.systemWindowInsetRight, insets.systemWindowInsetBottom,
            )
            insets
        }
        ui.screen.holder.addCallback(this)
        ui.back.setOnClickListener { finish() }
        ui.audio.setOnCheckedChangeListener { _, enabled -> probe?.audible = enabled }
        ui.replay.setOnClickListener {
            if (probe != null || opening) stop("已停止") else openPreview(null)
        }
        ui.usb.setOnClickListener {
            access.connect(
                starting = {
                    checking = true
                    updateControlsEnabled()
                    ui.status.text = "正在校验认证资源与 USB 网络授权"
                },
                error = { reason ->
                    checking = false
                    stop(reason)
                },
                ready = { selected ->
                    checking = false
                    openPreview(selected)
                },
                offerImportOnMissing = true,
            )
        }
        ui.checkUsb.setOnClickListener { checkUsb() }
        ui.importApk.setOnClickListener { selectApk() }
        ui.importFiles.setOnClickListener { confirmManualFilesImport() }
        ui.downloadDiplay.setOnClickListener { access.openDiplayDownload(::showFeedback) }
        ui.checkCredential.setOnClickListener {
            access.check({
                checking = true
                updateControlsEnabled()
                showFeedback("正在执行本机 P-256 挑战签名自检…")
            }) { outcome ->
                checking = false
                refreshCertificateStatus(outcome)
                saveCheck(Check.CREDENTIAL, outcome)
            }
        }
        ui.clearPin.setOnClickListener { confirmClearResources() }
        ui.window.contact = { event ->
            val screen = ui.window
            val accepted = probe?.touch(event, screen.width, screen.height) == true
            if (accepted) {
                val done = event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL
                ui.point.x = event.x - ui.point.width / 2f
                ui.point.y = event.y - ui.point.height / 2f
                ui.point.visibility = if (done) View.INVISIBLE else View.VISIBLE
            }
            accepted
        }
        ui.copy.isEnabled = false
        ui.copy.setOnClickListener {
            val text = probe?.let(::report) ?: lastReport
            getSystemService(ClipboardManager::class.java)
                .setPrimaryClip(ClipData.newPlainText(getString(R.string.app_name), text))
            if (Build.VERSION.SDK_INT < 33) Toast.makeText(this, "已复制报告", Toast.LENGTH_SHORT).show()
        }

        ui.pinStatus.setText(R.string.accessory_default)
        ui.clearPin.visibility = View.GONE
        showFeedback(feedbackMessage)
        AuthenticationImport.controller.observe(importObserver)
        refreshCertificateStatus(feedbackMessage)

        if (state == null) {
            handleExternalApkIntent(intent)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleExternalApkIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        if (!AuthenticationImport.importing && !checking && probe == null && !opening) {
            refreshCertificateStatus(feedbackMessage)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putParcelable(STATE_PENDING_KEY, pendingKeyUri)
        outState.putString(STATE_FEEDBACK, feedbackMessage)
    }

    private fun handleExternalApkIntent(incoming: Intent?) {
        if (!AuthenticationImportIntents.isExternalApkIntent(incoming)) return
        val uri = AuthenticationImportIntents.apk(incoming)
        incoming?.action = null
        if (uri == null) {
            showFeedback("无法读取 APK，请使用下方“从 DiPlay APK 导入”选择文件")
            return
        }
        access.confirmExternalApkImport(uri) { message ->
            refreshCertificateStatus(message)
        }
    }

    private fun showFeedback(message: String) {
        feedbackMessage = message
        ui.pinFeedback.visibility = if (message.isBlank()) View.GONE else View.VISIBLE
        ui.pinFeedback.text = message
    }

    private fun refreshCertificateStatus(message: String = feedbackMessage) {
        showFeedback(message)
        updateControlsEnabled()
        if (AuthenticationImport.importing) {
            ui.pinStatus.setText(R.string.accessory_importing)
            ui.clearPin.visibility = View.GONE
            return
        }
        val seq = ++statusSeq
        val app = applicationContext
        Thread({
            val currentStatus = AuthenticationImport.status(app)
            val hasStoredDir = Accessory.store(app).exists()
            main.post {
                if (seq != statusSeq || isFinishing || isDestroyed) return@post
                when (currentStatus) {
                    is ResourceStatus.Importing -> {
                        ui.pinStatus.setText(R.string.accessory_importing)
                        ui.clearPin.visibility = View.GONE
                    }
                    is ResourceStatus.Ready -> {
                        val formatted = currentStatus.fingerprintSha256.chunked(16).joinToString("\n")
                        ui.pinStatus.text = getString(R.string.accessory_ready, formatted)
                        ui.clearPin.visibility = View.VISIBLE
                    }
                    is ResourceStatus.Missing -> {
                        ui.pinStatus.setText(R.string.accessory_default)
                        ui.clearPin.visibility = View.GONE
                    }
                    is ResourceStatus.Invalid -> {
                        ui.pinStatus.setText(R.string.accessory_invalid)
                        ui.clearPin.visibility = if (hasStoredDir) View.VISIBLE else View.GONE
                    }
                }
                updateControlsEnabled()
            }
        }, "CarBridge-auth-status").start()
    }

    private fun updateControlsEnabled() {
        val locked = checking || opening || probe != null || AuthenticationImport.importing
        ui.usb.isEnabled = !locked
        ui.replay.isEnabled = (probe != null || opening) || !locked
        ui.checkUsb.isEnabled = !locked
        ui.importApk.isEnabled = !locked
        ui.importFiles.isEnabled = !locked
        ui.downloadDiplay.isEnabled = !checking && !opening && probe == null
        ui.checkCredential.isEnabled = !locked
        ui.clearPin.isEnabled = !locked
    }

    private fun clearCredentialReport() {
        if (lastCheck != Check.CREDENTIAL) return
        lastCheck = null
        lastReport = ""
        ui.copy.isEnabled = false
        ui.stats.setText(R.string.rx_waiting)
    }

    private fun saveCheck(check: Check, outcome: String) {
        lastCheck = check
        lastReport = "CarBridge ${BuildConfig.VERSION_NAME} · Android ${Build.VERSION.SDK_INT}\n${check.title}\n$outcome"
        ui.stats.text = lastReport
        ui.copy.isEnabled = true
    }

    private fun checkUsb() {
        val generation = ++run
        checking = true
        updateControlsEnabled()
        ui.usbFeedback.text = "正在检测 USB，如有提示请确认连接的是自己的 iPhone 并允许访问。"
        reader = Thread({
            val result = try {
                UsbLinkCheck.inspect(applicationContext)
            } catch (_: InterruptedException) {
                return@Thread
            } catch (_: Exception) {
                "USB 检测中断，请检查连接后重试"
            }
            main.post {
                if (generation != run || isFinishing || isDestroyed) return@post
                reader = null
                checking = false
                updateControlsEnabled()
                val outcome = "$result\n本次未进行配件认证，未启动 VPN。"
                ui.usbFeedback.text = "上次检测 · $outcome"
                saveCheck(Check.USB, outcome)
            }
        }, "CarBridge-USB-check").apply { start() }
    }

    private fun canModifyResources(): Boolean {
        if (AuthenticationImport.importing) {
            showFeedback(AuthenticationImportController.MSG_IMPORTING)
            return false
        }
        if (AuthenticationImport.hasPhoneSession()) {
            showFeedback(AuthenticationImportController.MSG_DISCONNECT_FIRST)
            return false
        }
        return true
    }

    private fun selectApk() {
        if (!canModifyResources()) return
        launchPicker(AuthenticationImportIntents.pickApkIntent(), PICK_APK)
    }

    private fun confirmManualFilesImport() {
        if (!canModifyResources()) return
        AlertDialog.Builder(this)
            .setTitle(R.string.import_files_title)
            .setMessage(R.string.import_files_message)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.pick_key_button) { _, _ ->
                if (!canModifyResources()) return@setPositiveButton
                pendingKeyUri = null
                launchPicker(AuthenticationImportIntents.pickResourceIntent(), PICK_KEY)
            }
            .show()
    }

    private fun confirmClearResources() {
        if (!canModifyResources()) return
        AlertDialog.Builder(this)
            .setTitle(R.string.clear_auth_title)
            .setMessage(R.string.clear_auth_message)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.clear_auth_action) { _, _ ->
                val error = AuthenticationImport.clear(this)
                clearCredentialReport()
                refreshCertificateStatus(error ?: "已清除本机导入的 CarPlay 认证资源")
            }
            .show()
    }

    private fun launchPicker(intent: Intent, requestCode: Int) {
        try {
            startActivityForResult(intent, requestCode)
        } catch (_: RuntimeException) {
            pendingKeyUri = null
            showFeedback("无法打开系统文件选择器，请启用系统文件管理器；APK 也可通过文件管理器分享给 CarBridge")
        }
    }

    private fun report(current: ReceiverProbe): String =
        "CarBridge ${BuildConfig.VERSION_NAME} · Android ${Build.VERSION.SDK_INT}\n" +
            (if (current.offline) "本地录像回放，无 iPhone 和车机" else "USB 本机预览") +
            "\n${current.status}\n${current.report()}"

    override fun onActivityResult(request: Int, result: Int, data: Intent?) {
        super.onActivityResult(request, result, data)
        when (request) {
            PICK_APK -> {
                val uri = if (result == RESULT_OK) data?.data else null
                if (uri != null) {
                    if (uri.scheme != "content") showFeedback("请从系统文件选择器打开本地 DiPlay APK")
                    else AuthenticationImport.importApk(this, uri)
                }
            }
            PICK_KEY -> {
                val uri = if (result == RESULT_OK) data?.data else null
                if (uri == null) {
                    pendingKeyUri = null
                    return
                }
                if (uri.scheme != "content") {
                    pendingKeyUri = null
                    showFeedback("请从系统文件选择器打开本地 identity.pk8")
                    return
                }
                pendingKeyUri = uri
                showFeedback("已选择 identity.pk8，请继续选择匹配的 certificate.p7b…")
                launchPicker(AuthenticationImportIntents.pickResourceIntent(), PICK_CERT)
            }
            PICK_CERT -> {
                val keyUri = pendingKeyUri
                pendingKeyUri = null
                val certUri = if (result == RESULT_OK) data?.data else null
                if (keyUri == null || certUri == null) {
                    showFeedback("已取消选择，原有认证资源已保留")
                    return
                }
                if (certUri.scheme != "content") {
                    showFeedback("请从系统文件选择器打开本地 certificate.p7b")
                    return
                }
                AuthenticationImport.importFiles(this, keyUri, certUri)
            }
            else -> access.result(request, result, data)
        }
    }

    private fun openPreview(identity: Accessory?) {
        opening = true
        checking = false
        if (identity != null) AuthenticationImport.registerPhoneSession(this)
        updateControlsEnabled()
        ui.copy.isEnabled = false
        credential = identity
        ui.certificatePanel.visibility = View.GONE
        ui.usb.visibility = View.GONE
        ui.replay.isEnabled = true
        ui.replay.setText(R.string.rx_stop)
        ui.hint.setText(if (identity == null) R.string.rx_offline else R.string.rx_live)
        ui.blank.visibility = View.GONE
        ui.screen.visibility = View.VISIBLE
        ui.status.text = "正在准备预览"
        ui.stats.setText(R.string.rx_waiting)
        if (ui.screen.holder.surface.isValid) surfaceCreated(ui.screen.holder)
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        if (!opening) return
        opening = false
        val generation = ++run
        try {
            val current = ReceiverProbe(applicationContext, holder.surface, credential) { reason ->
                main.post { if (generation == run) stop(reason) }
            }
            credential = null
            probe = current
            current.audible = ui.audio.isChecked
            current.start()
            ui.window.keepScreenOn = true
            ui.copy.isEnabled = true
            main.post(refresh)
        } catch (e: Exception) {
            stop("预览初始化失败 · ${e.javaClass.simpleName}")
        }
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit
    override fun surfaceDestroyed(holder: SurfaceHolder) {
        if (probe != null) stop("已停止预览")
    }

    private fun stop(reason: String) {
        run++
        opening = false
        checking = false
        credential = null
        AuthenticationImport.unregisterPhoneSession(this)
        main.removeCallbacks(refresh)
        val current = probe
        probe = null
        if (current != null) {
            current.close()
            ui.stats.text = current.report()
            lastCheck = null
            lastReport = report(current) + "\n" + reason
        } else {
            saveCheck(Check.PREVIEW, reason)
        }
        ui.status.text = reason
        ui.window.keepScreenOn = false
        ui.copy.isEnabled = lastReport.isNotEmpty()
        ui.replay.setText(R.string.rx_replay)
        ui.certificatePanel.visibility = View.VISIBLE
        ui.usb.visibility = View.VISIBLE
        ui.point.visibility = View.INVISIBLE
        ui.blank.visibility = View.VISIBLE
        ui.screen.visibility = View.INVISIBLE
        ui.hint.setText(R.string.rx_info)
        refreshCertificateStatus(feedbackMessage)
    }

    override fun onStop() {
        if (probe != null || opening) stop("已停止预览")
        super.onStop()
    }

    override fun onDestroy() {
        run++
        statusSeq++
        AuthenticationImport.controller.unobserve(importObserver)
        AuthenticationImport.unregisterPhoneSession(this)
        access.cancel()
        reader?.interrupt()
        credential = null
        super.onDestroy()
    }

    companion object {
        private const val PICK_APK = 214
        private const val PICK_KEY = 217
        private const val PICK_CERT = 218
        private const val STATE_PENDING_KEY = "pending_key_uri"
        private const val STATE_FEEDBACK = "feedback_message"
    }
}
