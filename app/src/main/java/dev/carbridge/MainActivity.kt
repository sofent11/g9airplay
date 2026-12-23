package dev.carbridge

import android.Manifest.permission.*
import android.app.Activity
import android.app.AlertDialog
import android.content.*
import android.content.pm.PackageManager.PERMISSION_GRANTED
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.*
import android.provider.Settings
import android.text.SpannableString
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.view.Gravity
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.*
import app.ft.iccoa.*
import app.ft.projection.CarTouch
import dev.carbridge.core.AacFraming
import dev.carbridge.core.SpeakerTest
import dev.carbridge.core.SpeakerTrial
import dev.carbridge.databinding.DashboardBinding
import dev.carbridge.databinding.DebugPanelBinding
import dev.carbridge.demo.TouchReport
import dev.carbridge.rx.PhoneSession
import dev.carbridge.rx.ReceiverStats

class MainActivity : Activity() {
    private lateinit var ui: DashboardBinding
    private var bridge: BridgeService? = null
    private lateinit var lab: DebugPanelBinding
    private var debugging = false
    private var statusText = ""
    private val backToHome by lazy { android.window.OnBackInvokedCallback { showDebug(false) } }
    private val access = AccessoryAccess(this)
    private val discovery by lazy { IccoaDiscovery(this, ::onScan) }
    private var discoveryState = IccoaDiscoveryState()
    private var showAll = false
    private val peerButtons = linkedMapOf<String, Button>()
    private var pendingReport: String? = null
    private var carUsbWorker: Thread? = null
    private var carUsbResult: String? = null
    private var resumed = false
    private var launchPending = false
    private var pendingExternalApk: Intent? = null
    private var lastTouch: TouchReport? = null
    private var lastStats: StreamStats? = null
    private val handler = Handler(Looper.getMainLooper())
    private val refresh = Runnable { renderMetrics() }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            val service = (binder as BridgeService.LocalBinder).service
            bridge = service
            service.onChange = ::render
            if (resumed) service.usbPrompts = access
            ui.tone.isChecked = service.toneEnabled
            ui.autoConnect.isChecked = service.automatic
            ui.autoUsb.isChecked = service.automaticUsb
            service.refreshUsb()
            render()
            pendingExternalApk?.let { incoming ->
                pendingExternalApk = null
                dispatchExternalApkIntent(incoming)
            }
            connectOnLaunch()
        }
        override fun onServiceDisconnected(name: ComponentName) {
            access.cancel()
            bridge = null
            statusText = "连接服务已退出"
            ui.hint.text = statusText
            badge(getString(R.string.idle))
            ui.action.isEnabled = false
            enableControls(false)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        launchPending = savedInstanceState == null && isLauncher(intent)
        if (savedInstanceState == null && AuthenticationImportIntents.isExternalApkIntent(intent)) {
            pendingExternalApk = Intent(intent)
            intent.action = null
        }
        ui = DashboardBinding.inflate(layoutInflater)
        setContentView(ui.root)
        ui.vehicle.clipToOutline = true
        ui.preferences.clipToOutline = true
        val config = resources.configuration
        ui.artwork.show(config.screenHeightDp >= 500)
        ui.phoneIcon.show(config.screenWidthDp >= 390 && config.fontScale <= 1.15f)
        ui.usbPanel.stackIfNarrow()
        ui.pair.stackIfNarrow()
        if (config.screenHeightDp >= 500 && (config.screenWidthDp < 360 || config.fontScale > 1.15f)) {
            ui.hero.setBackgroundColor(Color.rgb(6, 18, 29))
            ui.artwork.setPadding(0, dp(18), 0, 0)
        }
        ui.root.setOnApplyWindowInsetsListener { view, insets ->
            @Suppress("DEPRECATION")
            val safe = insets.systemWindowInsets
            val margin = ((dp(config.screenWidthDp) - safe.left - safe.right - dp(540)) / 2).coerceAtLeast(0)
            view.setPadding(safe.left + margin, safe.top, safe.right + margin, safe.bottom)
            insets
        }
        ui.debug.setOnClickListener { showDebug(true) }
        ui.activeDebug.setOnClickListener { showDebug(true) }
        ui.back.setOnClickListener { showDebug(false) }
        carUsbResult = savedInstanceState?.getString(CAR_USB_RESULT)
        if (savedInstanceState?.getBoolean(DEBUG_PAGE) == true) showDebug(true)
        ui.action.isEnabled = false
        enableControls(false)
        ui.usbCarplay.setOnClickListener {
            val service = bridge ?: return@setOnClickListener
            if (service.usbOpen) service.stopUsb()
            else if (service.usbAvailable) service.connectUsb()
        }
        ui.autoUsb.setOnClickListener { bridge?.setUsbAuto(ui.autoUsb.isChecked) }
        ui.action.setOnClickListener {
            when {
                bridge?.active == true -> bridge?.disconnect()
                discoveryState.phase == IccoaPhase.SCANNING -> discovery.stop()
                else -> requestConnection(quick = bridge?.remembered != null)
            }
        }
        ui.autoConnect.setOnCheckedChangeListener { _, checked ->
            val service = bridge ?: return@setOnCheckedChangeListener
            service.automatic = checked
            if (!service.active && discoveryState.phase == IccoaPhase.IDLE) render()
        }
        ui.retryNow.setOnClickListener { bridge?.retryNow() }
        ui.manual.setOnClickListener { requestConnection(quick = false) }
        ui.forget.setOnClickListener {
            AlertDialog.Builder(this, R.style.DashboardDialog).setTitle(R.string.forget_title).setMessage(R.string.forget_help)
                .setNegativeButton(R.string.cancel, null)
                .setPositiveButton(R.string.forget) { _, _ ->
                    discovery.stop()
                    discoveryState = IccoaDiscoveryState()
                    showPeers()
                    bridge?.forget()
                }.show()
        }
        ui.settings.setOnClickListener {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
        }
        ui.more.setOnClickListener { showAll = !showAll; showPeers() }
        ui.submit.setOnClickListener { submitPin() }
        ui.pin.setOnEditorActionListener { _, _, _ -> submitPin(); true }
        ui.tone.setOnCheckedChangeListener { _, checked ->
            bridge?.toneEnabled = checked
            renderMetrics()
        }
        ui.musicMode.setOnClickListener {
            val service = bridge ?: return@setOnClickListener
            val modes = MusicMode.entries
            val choices = modes.map { mode ->
                SpannableString("${mode.label}\n${mode.detail}").apply {
                    setSpan(RelativeSizeSpan(0.81f), mode.label.length + 1, length, 0)
                    setSpan(ForegroundColorSpan(getColor(R.color.secondary)), mode.label.length + 1, length, 0)
                }
            }
            val dialog = AlertDialog.Builder(this, R.style.DashboardDialog)
            dialog.setTitle(R.string.music_choice)
                .setSingleChoiceItems(ArrayAdapter(dialog.context, R.layout.music_option, choices), modes.indexOf(service.musicMode)) { dialog, index ->
                    service.chooseMusicMode(modes[index])
                    dialog.dismiss()
                }.setNegativeButton("取消", null).show()
        }
        bindService(Intent(this, BridgeService::class.java), connection, BIND_AUTO_CREATE)
    }

    private fun prepareDebug() {
        lab = DebugPanelBinding.bind(ui.debugStub.inflate())
        lab.modes.stackIfNarrow()
        lab.carUsb.setOnClickListener {
            if (carUsbWorker == null) startCarUsbProbe() else stopCarUsbProbe()
        }
        renderCarUsb()
        lab.microphone.setOnClickListener {
            val service = bridge ?: return@setOnClickListener
            if (lab.microphone.isChecked && checkSelfPermission(RECORD_AUDIO) != PERMISSION_GRANTED) {
                lab.microphone.isChecked = false
                requestPermissions(arrayOf(RECORD_AUDIO), MIC_PERMISSION)
            } else service.requestMicrophone = lab.microphone.isChecked
        }
        lab.standby.setOnClickListener { select(SourceMode.STANDBY) }
        lab.inputMode.setOnClickListener { bridge?.testInput(lab.inputMode.isChecked) }
        lab.version.text = getString(R.string.version_label, BuildConfig.VERSION_NAME)
        lab.calibrationMode.setOnClickListener { select(SourceMode.CALIBRATION) }
        lab.gridMode.setOnClickListener { select(SourceMode.GRID) }
        lab.replayMode.setOnClickListener { select(SourceMode.REPLAY) }
        lab.receiver.setOnClickListener {
            if (bridge?.active != false) return@setOnClickListener
            discovery.stop()
            startActivity(Intent(this, ReceiverActivity::class.java))
        }
        lab.forgetPhone.setOnClickListener {
            AlertDialog.Builder(this, R.style.DashboardDialog)
                .setTitle(R.string.forget_phone).setMessage(R.string.forget_phone_help)
                .setNegativeButton(R.string.cancel, null)
                .setPositiveButton(R.string.forget_phone_confirm) { _, _ ->
                    if (bridge?.usbOpen != false) return@setPositiveButton
                    Thread {
                        val cleared = PhoneSession.forgetPairings(applicationContext)
                        runOnUiThread {
                            toast(if (cleared) "已清除本机 iPhone 配对" else "清除失败，请解锁本机后重试")
                        }
                    }.start()
                }.show()
        }
        lab.reset.setOnClickListener { bridge?.resetGrid() }
        lab.audioDetails.setOnClickListener {
            val service = bridge ?: return@setOnClickListener
            val info = listOf(service.stats.audioReport(service.live), service.audioNote)
                .filter { it.isNotBlank() }.joinToString("\n")
            AlertDialog.Builder(this, R.style.DashboardDialog).setTitle("音频协商详情")
                .setMessage("$info\n\nM3 是车机回复，M4 是手机选择。车机内置音响和投屏输入的声道能力可能不同。\n\n可在调试页顶部保存完整诊断。")
                .setPositiveButton("知道了", null).show()
        }
        lab.chooseSweep.setOnClickListener { chooseSweep() }
        lab.endSweep.setOnClickListener { bridge?.cancelSweep() }
        lab.playSweep.setOnClickListener { bridge?.playSweep() }
        lab.trialControl.setOnClickListener { bridge?.toggleTrialPlayer() }
        lab.queryPlayback.setOnClickListener { queryPlayback() }
        lab.rateSweep.setOnClickListener {
            val service = bridge ?: return@setOnClickListener
            val sweep = service.sweep ?: return@setOnClickListener
            val options = ListeningResult.entries
            AlertDialog.Builder(this, R.style.DashboardDialog).setTitle("${sweep.trial.label} · 听感")
                .setItems(options.map { it.label }.toTypedArray()) { _, which ->
                    if (service.sweep === sweep) service.recordListening(options[which])
                }.setNegativeButton(R.string.cancel, null).show()
        }
        lab.copy.setOnClickListener {
            getSystemService(ClipboardManager::class.java)
                .setPrimaryClip(ClipData.newPlainText("CarBridge", diagnostic()))
            if (Build.VERSION.SDK_INT < 33) toast("已复制诊断")
        }
        ui.export.setOnClickListener {
            pendingReport = diagnostic()
            val save = Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType("text/plain").putExtra(Intent.EXTRA_TITLE, "CarBridge-G9-${System.currentTimeMillis()}.txt")
            try { startActivityForResult(save, SAVE) }
            catch (_: ActivityNotFoundException) { toast("系统没有文件选择器，请复制诊断") }
        }
        for (cell in 1..9) {
            lab.grid.addView(TextView(this).apply {
                text = getString(R.string.cell_number, cell)
                gravity = Gravity.CENTER
                textSize = 17f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                layoutParams = GridLayout.LayoutParams().apply {
                    width = 0
                    height = dp(36)
                    columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f)
                    setMargins(dp(3), dp(3), dp(3), dp(3))
                }
            })
        }
    }

    private fun startCarUsbProbe() {
        carUsbResult = null
        carUsbWorker = Thread({
            val worker = Thread.currentThread()
            CarUsbProbe(applicationContext).watch { report, done ->
                runOnUiThread {
                    if (carUsbWorker !== worker) return@runOnUiThread
                    carUsbResult = report
                    if (done) carUsbWorker = null
                    renderCarUsb()
                }
            }
        }, "car-usb-probe")
        renderCarUsb()
        carUsbWorker?.start()
    }

    private fun stopCarUsbProbe() {
        val worker = carUsbWorker ?: return
        carUsbWorker = null
        worker.interrupt()
        renderCarUsb()
    }

    private fun renderCarUsb() {
        lab.carUsb.setText(if (carUsbWorker == null) R.string.car_usb_start else R.string.car_usb_stop)
        lab.carUsbResult.text = carUsbResult
        lab.carUsbResult.show(carUsbResult != null)
    }

    private fun showDebug(show: Boolean) {
        if (show == debugging) return
        if (!show) stopCarUsbProbe()
        debugging = show
        if (show && ui.pin.hasFocus()) {
            ui.pin.clearFocus()
            getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(ui.pin.windowToken, 0)
        }
        ui.homePanel.show(!show)
        ui.mark.show(!show)
        ui.debug.show(!show)
        if (!::lab.isInitialized) prepareDebug()
        lab.root.show(show)
        if (show) {
            enableDebugControls(bridge != null)
            bridge?.let(::renderSource)
        }
        ui.back.show(show)
        ui.export.show(show)
        ui.header.setText(if (show) R.string.debug else R.string.brand)
        if (Build.VERSION.SDK_INT >= 33) {
            if (show) onBackInvokedDispatcher.registerOnBackInvokedCallback(
                android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT, backToHome)
            else onBackInvokedDispatcher.unregisterOnBackInvokedCallback(backToHome)
        }
        if (show) lab.root.scrollTo(0, 0)
        renderMetrics()
    }

    // Android 10–12 send legacy back events. Android 13+ registers the dispatcher above.
    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION", "GestureBackNavigation")
    override fun onBackPressed() {
        if (debugging) showDebug(false) else super.onBackPressed()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean(DEBUG_PAGE, debugging)
        outState.putString(CAR_USB_RESULT, carUsbResult)
        super.onSaveInstanceState(outState)
    }

    private fun queryPlayback() {
        val service = bridge ?: return
        val sweep = service.sweep
        val connection = service.stats.audioPath ?: return
        fun request(withRound: Boolean) {
            if (bridge !== service || service.sweep !== sweep || service.stats.audioPath !== connection ||
                !service.queryPlayback(withRound)) {
                toast("播放状态已变化，请重新查询")
            }
        }
        val dialog = AlertDialog.Builder(this, R.style.DashboardDialog).setTitle(R.string.query_playback)
            .setNegativeButton(R.string.cancel, null)
        val info = getString(R.string.query_explanation)
        if (sweep != null && !sweep.running && service.toneEnabled && !service.trialPlayerPaused) {
            dialog.setMessage("请停车并调低音量。本轮将按已选的试听方式播放，期间尝试读取两次播放状态。\n\n$info")
                .setPositiveButton(R.string.query_with_sweep) { _, _ -> request(true) }
                .setNeutralButton(R.string.query_only) { _, _ -> request(false) }
        } else {
            dialog.setMessage(info).setPositiveButton(R.string.query_only) { _, _ -> request(false) }
        }
        dialog.show()
    }

    private fun chooseSweep() {
        val service = bridge ?: return
        val choices = service.stats.audioPath?.availableTests.orEmpty()
        if (choices.isEmpty()) return
        val names = choices.map {
            if (it == SpeakerTest.AAC_20) "${it.label}  ·  双声道基准" else "${it.label}  ·  ${it.channels} 声道"
        }
        AlertDialog.Builder(this, R.style.DashboardDialog).setTitle("选择车机声明的格式")
            .setItems(names.toTypedArray()) { _, index ->
                val test = choices[index]
                if (test.isAc3) {
                    confirmSweep(service, SpeakerTrial(test))
                } else {
                    val trials = AacFraming.entries.map { SpeakerTrial(test, it) }.toMutableList()
                    if (test.supportsWfdOnly) trials += SpeakerTrial(test, wfdOnly = true)
                    AlertDialog.Builder(this, R.style.DashboardDialog).setTitle("${test.label} · 试听对照")
                        .setItems(trials.map { it.optionLabel }.toTypedArray()) { _, i ->
                            confirmSweep(service, trials[i])
                        }.setNegativeButton(R.string.cancel, null).show()
                }
            }.setNegativeButton(R.string.cancel, null).show()
    }

    private fun confirmSweep(service: BridgeService, trial: SpeakerTrial) {
        val instructions = buildString {
            if (!trial.test.isAc3) appendLine("${trial.framing.headers}\n")
            if (trial.wfdOnly) append("沿用 A 原封装，手机不发播放器启动、暂停或恢复命令。观察车机能否随投屏自行出声。\n\n")
            append("请停车并调低音量。每组单独连接，测试音不含杜比全景声。")
            if (trial.test == SpeakerTest.AAC_71) append("7.1 的方向可能因车机解码方式而变化。")
            append("\n\n请先保存当前诊断。确认后回首页连接车机，再到调试页")
            if (trial.wfdOnly) append("点「查询车机播放状态 → 播放一轮并查询」。")
            else append("点「播放一轮」。")
        }
        AlertDialog.Builder(this, R.style.DashboardDialog).setTitle(trial.label)
            .setMessage(instructions)
            .setPositiveButton(if (service.active) "断开并准备" else "准备试听") { _, _ ->
                if (bridge !== service || !service.prepareSweep(trial)) toast("连接状态已变化，请重新检查车机声明")
            }
            .setNegativeButton(R.string.cancel, null).show()
    }

    private fun enableControls(enabled: Boolean) {
        ui.autoConnect.isEnabled = enabled
        ui.autoUsb.isEnabled = enabled
        ui.usbCarplay.isEnabled = enabled && (bridge?.usbAvailable == true || bridge?.usbOpen == true)
        ui.tone.isEnabled = enabled
        ui.musicMode.isEnabled = enabled && bridge?.active == false
        if (debugging) enableDebugControls(enabled)
    }

    private fun enableDebugControls(enabled: Boolean) {
        lab.receiver.isEnabled = enabled
        lab.forgetPhone.isEnabled = enabled && bridge?.usbOpen == false
        lab.replayMode.isEnabled = enabled
        lab.gridMode.isEnabled = enabled
        lab.calibrationMode.isEnabled = enabled
        lab.inputMode.isEnabled = enabled
        lab.microphone.isEnabled = enabled
    }

    private fun select(mode: SourceMode) {
        val service = bridge ?: return
        fun applySelection() {
            if (service !== bridge) return
            service.select(mode)
            renderSource(service)
            renderMetrics()
        }
        if (!service.usbOpen) return applySelection()
        // A radio button checks itself before its click listener runs.
        renderSource(service)
        AlertDialog.Builder(this, R.style.DashboardDialog).setTitle(R.string.change_source)
            .setMessage(R.string.change_warning)
            .setPositiveButton(R.string.confirm_change) { _, _ -> applySelection() }
            .setNegativeButton(R.string.cancel, null).show()
    }

    private fun renderSource(service: BridgeService) {
        val sweep = service.sweep
        val demo = service.mode != SourceMode.STANDBY && !service.usbOpen
        val input = service.musicMode == MusicMode.INPUT
        val canChangeMusic = !service.active && sweep == null
        ui.autoConnect.show(sweep == null)
        ui.autoDivider.show(sweep == null)
        ui.autoUsb.show(sweep == null)
        ui.usbDivider.show(sweep == null)
        ui.autoUsb.isChecked = service.automaticUsb
        ui.usbPanel.show(sweep == null)
        val tests = listOfNotNull(sweep?.trial?.label, getString(service.mode.label).takeIf { demo && sweep == null },
            getString(R.string.input_only).takeIf { service.testingInput && sweep == null })
        ui.activeDebug.show(tests.isNotEmpty())
        ui.activeDebug.text = getString(R.string.debug_active, tests.joinToString("  ·  "))
        ui.musicMode.show(sweep == null)
        ui.musicDivider.show(sweep == null)
        ui.musicMode.isEnabled = canChangeMusic
        ui.musicLocked.show(service.active && sweep == null)
        ui.musicValue.text = service.musicMode.label
        ui.musicValue.setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0, if (canChangeMusic) R.drawable.ic_next else 0, 0)
        ui.usbCarplay.setText(when {
            service.projecting -> R.string.end_usb
            service.usbOpen -> R.string.cancel_usb
            service.usbAvailable -> R.string.connect_phone
            else -> R.string.connect_usb
        })
        ui.usbCarplay.isEnabled = service.usbAvailable || service.usbOpen
        ui.usbCarplay.emphasize(service.usbAvailable && !service.usbOpen)
        ui.usbDescription.setText(when {
            service.usbOpen -> R.string.usb_opening
            service.usbAvailable && service.usbHandled -> R.string.usb_manual_retry
            service.automaticUsb && service.mode == SourceMode.STANDBY && service.streaming -> R.string.usb_auto_ready
            service.usbAvailable -> R.string.usb_ready
            service.automaticUsb && service.mode == SourceMode.STANDBY -> R.string.usb_auto_wait
            else -> R.string.usb_wait
        })
        if (debugging) {
            lab.receiver.isEnabled = !service.active && service.sweep == null
            lab.receiver.alpha = if (lab.receiver.isEnabled) 1f else .4f
            lab.modes.show(sweep == null)
            lab.standby.show(demo && sweep == null)
            if (!demo || sweep != null) lab.modes.clearCheck() else lab.modes.check(when (service.mode) {
                SourceMode.REPLAY -> R.id.replayMode
                SourceMode.GRID -> R.id.gridMode
                SourceMode.CALIBRATION -> R.id.calibrationMode
                SourceMode.STANDBY -> View.NO_ID
            })
            lab.explanation.setText(when {
                sweep != null -> R.string.test_explanation
                service.usbOpen -> R.string.phone_explanation
                else -> service.mode.description
            })
            lab.forgetPhone.isEnabled = !service.usbOpen
            lab.microphone.isEnabled = !service.usbOpen && sweep == null
            lab.microphone.isChecked = service.requestMicrophone && checkSelfPermission(RECORD_AUDIO) == PERMISSION_GRANTED
            lab.microphone.alpha = if (lab.microphone.isEnabled) 1f else .6f
            val preset = input && !service.testingInput
            lab.inputMode.isEnabled = canChangeMusic && !preset
            lab.inputMode.isChecked = input
            lab.inputMode.alpha = if (lab.inputMode.isEnabled) 1f else .6f
            lab.inputHelp.setText(if (preset) R.string.input_preset else R.string.input_note)
            lab.phoneAudio.show(sweep == null)
            lab.gridHint.setText(if (service.mode == SourceMode.REPLAY) R.string.replay_grid_hint else R.string.grid_hint)
            lab.debugNotice.text = service.notice
            lab.debugNotice.show(service.notice.isNotEmpty())
        }
        ui.notice.text = service.notice
        ui.notice.show(service.notice.isNotEmpty() && service.notice != PhoneProjection.LIVE)
    }

    private fun Button.emphasize(primary: Boolean) {
        backgroundTintList = android.content.res.ColorStateList.valueOf(
            if (primary) getColor(R.color.accent) else getColor(R.color.divider))
        setTextColor(getColor(when {
            primary -> R.color.canvas
            !isEnabled -> R.color.secondary
            else -> R.color.primary
        }))
    }

    private fun badge(text: String, ready: Boolean = false) {
        ui.vehicleStatus.text = text
        val color = getColor(if (ready) R.color.accent else R.color.secondary)
        ui.vehicleStatus.setTextColor(color)
        ui.vehicleStatus.compoundDrawableTintList = android.content.res.ColorStateList.valueOf(color)
    }

    private fun submitPin() {
        val pin = ui.pin.text.toString()
        if (!pin.matches(Regex("[0-9]{6}"))) { ui.pin.error = "请输入 6 位数字"; return }
        ui.pin.text.clear()
        getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(ui.pin.windowToken, 0)
        bridge?.submitPin(pin)
    }

    private fun requiredPermissions() = buildList {
        if (Build.VERSION.SDK_INT < 33) {
            add(ACCESS_COARSE_LOCATION)
            add(ACCESS_FINE_LOCATION)
        } else add(NEARBY_WIFI_DEVICES)
        if (Build.VERSION.SDK_INT >= 31) {
            add(BLUETOOTH_SCAN)
            add(BLUETOOTH_CONNECT)
        }
    }

    private fun isLauncher(request: Intent) = request.action == Intent.ACTION_MAIN &&
        request.hasCategory(Intent.CATEGORY_LAUNCHER) &&
        request.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY == 0

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (AuthenticationImportIntents.isExternalApkIntent(intent)) {
            val incoming = Intent(intent)
            intent.action = null
            if (bridge == null) pendingExternalApk = incoming
            else dispatchExternalApkIntent(incoming)
            return
        }
        launchPending = isLauncher(intent)
        bridge?.refreshUsb()
        connectOnLaunch()
    }

    private fun dispatchExternalApkIntent(incoming: Intent) {
        val uri = AuthenticationImportIntents.apk(incoming)
        if (uri == null) {
            val msg = "无法读取 APK，请通过文件选择器导入 DiPlay APK"
            if (bridge?.active == true) bridge?.sourceNotice(msg) else toast(msg)
            return
        }
        val service = bridge
        if (service?.active == true) {
            access.confirmExternalApkImport(uri) { msg ->
                if (service.active) service.sourceNotice(msg) else toast(msg)
            }
        } else {
            discovery.stop()
            startActivity(AuthenticationImportIntents.forwardToReceiver(this, uri))
        }
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        bridge?.let { it.usbPrompts = access; it.refreshUsb() }
        connectOnLaunch()
        renderMetrics()
    }

    override fun onPause() {
        resumed = false
        if (bridge?.usbPrompts === access) bridge?.usbPrompts = null
        handler.removeCallbacks(refresh)
        super.onPause()
    }

    // Do not reconnect when rotating, returning from a permission dialog, or viewing a notification.
    private fun connectOnLaunch() {
        val service = bridge ?: return
        if (!resumed || !launchPending) return
        launchPending = false
        if (service.active || service.sweep != null || !service.automatic || service.remembered == null ||
            discoveryState.phase == IccoaPhase.SCANNING) return
        if (requiredPermissions().all { checkSelfPermission(it) == PERMISSION_GRANTED }) connect(null)
        else onScan(IccoaDiscoveryState(IccoaPhase.PERMISSION_REQUIRED))
    }

    private fun requestConnection(quick: Boolean) {
        if (bridge?.active != false) return
        ui.settings.visibility = View.GONE
        val required = requiredPermissions()
        if (required.any { checkSelfPermission(it) != PERMISSION_GRANTED }) {
            val prompt = if (Build.VERSION.SDK_INT >= 33) required + POST_NOTIFICATIONS else required
            requestPermissions(prompt.toTypedArray(), if (quick) QUICK_PERMISSIONS else PERMISSIONS)
        } else if (quick) connect(null) else startScan()
    }

    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, permissions, results)
        if (code == MIC_PERMISSION) {
            val allowed = results.firstOrNull() == PERMISSION_GRANTED
            bridge?.let {
                it.requestMicrophone = allowed
                renderSource(it)
            }
            if (!allowed) toast("将使用静音输入，仍可听音乐")
            return
        }
        if ((code != PERMISSIONS && code != QUICK_PERMISSIONS) || bridge?.active == true) return
        if (requiredPermissions().any { checkSelfPermission(it) != PERMISSION_GRANTED })
            onScan(IccoaDiscoveryState(IccoaPhase.PERMISSION_REQUIRED))
        else if (code == QUICK_PERMISSIONS && bridge?.remembered != null) connect(null)
        else startScan()
    }

    private fun startScan() {
        showAll = false
        discovery.start()
    }

    private fun onScan(scan: IccoaDiscoveryState) {
        discoveryState = scan
        val count = scan.peers.count { it.connectable }
        val scanning = scan.phase == IccoaPhase.SCANNING
        val quick = !scanning && bridge?.remembered != null
        ui.remembered.show(!scanning && bridge?.paired == true)
        badge(if (scanning) "搜索中" else getString(R.string.idle))
        ui.action.emphasize(!scanning)
        ui.action.setText(when {
            scanning -> R.string.stop_scan
            quick -> R.string.quick
            else -> R.string.retry_scan
        })
        statusText = when (scan.phase) {
            IccoaPhase.SCANNING -> "搜索中 · $count 台可连接设备"
            IccoaPhase.SCAN_COMPLETE -> "搜索结束 · $count 台可连接设备"
            IccoaPhase.LOCATION_OFF -> "请打开手机定位后重试"
            IccoaPhase.BLUETOOTH_OFF -> "请打开手机蓝牙后重试"
            IccoaPhase.PERMISSION_REQUIRED -> "连接权限未开启"
            else -> "搜索失败，请稍后重试"
        }
        ui.settings.show(scan.phase == IccoaPhase.PERMISSION_REQUIRED)
        ui.hint.text = when {
            scan.phase == IccoaPhase.PERMISSION_REQUIRED ->
                if (Build.VERSION.SDK_INT >= 33) "请允许附近设备权限。通知权限可选。"
                else "请允许精确位置权限，以便搜索和连接车机。"
            scan.phase !in setOf(IccoaPhase.SCANNING, IccoaPhase.SCAN_COMPLETE) -> statusText
            count == 0 -> if (scanning) "正在查找附近的车机，请保持车机互联开启" else "未找到车机，请确认车机互联、蓝牙和 Wi-Fi 已开启"
            else -> "请选择自己的车机。没有名称时请核对蓝牙地址。"
        }
        showPeers()
    }

    private fun showPeers() {
        val available = discoveryState.peers.filter { it.connectable }
        val likely = available.filter { it.hint }
        ui.more.show(likely.size < available.size)
        ui.more.text = if (showAll) "仅显示 ICCOA 候选" else "显示其他蓝牙设备（${available.size - likely.size}）"
        val visible = if (showAll) available else likely
        // RSSI changes every second. Keep each target under the same finger while scanning.
        val addresses = visible.mapTo(mutableSetOf()) { it.address }
        for (address in peerButtons.keys - addresses) ui.peers.removeView(peerButtons.remove(address))
        for (peer in visible) {
            val button = peerButtons.getOrPut(peer.address) {
                Button(this, null, android.R.attr.borderlessButtonStyle).apply {
                    isAllCaps = false
                    gravity = Gravity.START or Gravity.CENTER_VERTICAL
                    setPadding(dp(4), dp(8), dp(4), dp(8))
                    setTextColor(Color.parseColor("#54E3C5"))
                    setOnClickListener { connect(peer.address) }
                    ui.peers.addView(this)
                }
            }
            button.text = getString(R.string.peer, peer.name.ifBlank { "未命名设备" }, peer.rssi, peer.address)
        }
    }

    private fun connect(address: String?) {
        if (bridge?.active != false) return
        discovery.stop()
        discoveryState = IccoaDiscoveryState()
        showPeers()
        ui.action.isEnabled = false
        if (debugging) lab.receiver.isEnabled = false
        try {
            val request = Intent(this, BridgeService::class.java)
            if (address == null) request.action = BridgeService.QUICK
            else request.putExtra(BridgeService.EXTRA_PEER, address)
            startForegroundService(request)
        } catch (e: RuntimeException) {
            if (debugging) lab.receiver.isEnabled = true
            statusText = getString(R.string.start_failed, e.javaClass.simpleName)
            ui.hint.text = statusText
            badge(getString(R.string.idle))
            ui.action.isEnabled = true
        }
    }

    private fun render() {
        val service = bridge ?: return
        if (!service.usbAvailable) access.cancel()
        enableControls(true)
        renderSource(service)
        ui.action.isEnabled = true
        if (!service.active && discoveryState.phase != IccoaPhase.IDLE) {
            onScan(discoveryState)
            renderMetrics()
            return
        }
        statusText = service.status.ifEmpty { getString(R.string.idle) }
        ui.settings.show(false)
        ui.remembered.show(!service.active && service.paired)
        ui.retryNow.show(service.retrying)
        if (service.needsPin && ui.pair.visibility != View.VISIBLE) {
            showDebug(false)
            ui.homePanel.scrollTo(0, 0)
        }
        ui.pair.show(service.needsPin)
        if (!service.needsPin) ui.pin.text.clear()
        val paused = service.usbAvailable && !service.streaming
        badge(when {
            service.needsPin -> "待配对"
            service.retrying -> "重连中"
            service.streaming -> "已连接"
            paused -> "已暂停"
            service.active -> "连接中"
            else -> getString(R.string.idle)
        }, service.streaming)
        ui.hint.text = when {
            service.needsPin -> service.status.ifEmpty { getString(R.string.pin_help) }
            service.retrying -> getString(R.string.retry_hint, service.retrySeconds)
            service.phoneDisplaying -> "iPhone 投屏中"
            service.streaming && service.sweep != null -> "请在调试页播放逐声道试听"
            service.streaming && service.usbOpen -> "正在等待 iPhone 画面"
            service.streaming && service.mode != SourceMode.STANDBY -> "正在发送${getString(service.mode.label)}画面"
            service.streaming -> getString(R.string.connected_help)
            service.active -> service.status.ifEmpty { getString(R.string.wifi_help) }
            service.status.isNotEmpty() && service.status != "已停止连接" -> service.status
            service.remembered != null -> getString(if (service.automatic) R.string.saved_help else R.string.known_help)
            else -> getString(R.string.setup)
        }
        ui.action.setText(when {
            service.active -> R.string.stop_link
            service.remembered != null -> R.string.quick
            else -> R.string.search
        })
        setConnectedLayout(service.streaming || paused)
        ui.action.emphasize(!service.active)
        renderMetrics()
    }

    private fun LinearLayout.stackIfNarrow() {
        val config = resources.configuration
        if (config.screenWidthDp >= 295 * config.fontScale) return
        orientation = LinearLayout.VERTICAL
        var first = true
        for (index in 0 until childCount) {
            val child = getChildAt(index)
            if (child.visibility == View.GONE) continue
            val params = child.layoutParams as LinearLayout.LayoutParams
            params.width = LinearLayout.LayoutParams.MATCH_PARENT
            params.weight = 0f
            params.marginStart = 0
            params.marginEnd = 0
            params.topMargin = if (first) 0 else dp(8)
            first = false
        }
    }

    private fun setConnectedLayout(ready: Boolean) {
        val orientation = if (ready) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
        if (ui.linkFooter.orientation == orientation) return
        ui.linkFooter.orientation = orientation
        ui.linkDetails.layoutParams = LinearLayout.LayoutParams(
            if (ready) 0 else LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT, if (ready) 1f else 0f
        ).apply { marginEnd = if (ready) dp(10) else 0 }
        ui.hint.gravity = if (ready) Gravity.START else Gravity.CENTER
        ui.action.layoutParams = LinearLayout.LayoutParams(
            if (ready) LinearLayout.LayoutParams.WRAP_CONTENT else LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = if (ready) 0 else dp(12) }
        ui.action.textSize = if (ready) 14f else 16f
        ui.action.setPadding(dp(15), 0, dp(15), 0)
    }

    private fun renderAudio(service: BridgeService, stats: StreamStats, live: ReceiverStats?) {
        val sweep = service.sweep
        val path = stats.audioPath
        val canTest = !path?.availableTests.isNullOrEmpty()
        val ready = service.sweepReady(stats)
        val summary = when {
            sweep != null && !service.active -> "已选 ${sweep.trial.label} · 请回首页重新连接"
            !service.active && path == null -> getString(R.string.audio_empty)
            else -> (if (!service.active || service.retrying) "上次连接\n" else "") + stats.audioSummary(live)
        }
        if (lab.audioSummary.text != summary) lab.audioSummary.text = summary
        val note = when {
            sweep != null -> sweep.sequence + (service.listening?.let { "\n已记听感 · ${it.label}" } ?: "")
            service.active && service.audioNote.isNotBlank() -> service.audioNote
            !service.active -> if (service.musicMode == MusicMode.AUTO) "G9 接受 AAC 5.1 时尝试 APAC，否则使用双声道。" else service.musicMode.detail + "。"
            service.musicMode == MusicMode.INPUT -> "向 G9 发送双声道。播放时请查看上方的 iPhone 输入和音频路径。"
            path == null -> "查看 G9 的投屏音频能力无需连接 iPhone。"
            !canTest -> "未发现可试听的格式。断开投屏后可选「单测 iPhone 输入」。"
            path?.surround == true && service.usbOpen -> "播放标有杜比全景声的曲目。请核对 APAC 帧数及六声道送编码块数。"
            service.usbOpen -> "先保存诊断，再断开 USB 会话即可试听。"
            SpeakerTest.AAC_20 in path.availableTests -> "先听双声道基准 A，再用相同封装对照多声道。"
            else -> "可逐声道测试实际出声方向。多声道声明不能证明支持全景声。"
        }
        if (lab.audioNote.text != note) lab.audioNote.text = note
        lab.audioDetails.isEnabled = path != null && (service.active || sweep == null)
        lab.audioDetails.alpha = if (lab.audioDetails.isEnabled) 1f else .48f
        lab.chooseSweep.show(sweep == null && canTest && !service.usbOpen && !service.retrying)
        lab.endSweep.show(sweep != null)
        lab.speakerCue.show(ready)
        lab.playSweep.show(ready)
        lab.playbackPanel.show(path?.playReceived == true && (sweep == null || service.active))
        val playback = stats.playbackStatus()
        if (lab.playbackStatus.text != playback) lab.playbackStatus.text = playback
        val result = stats.playbackReport
        val busy = result?.busy == true
        lab.queryPlayback.show(service.streaming && stats.audio > 0 && (sweep == null || ready))
        lab.queryPlayback.isEnabled = !busy
        val queryLabel = getString(if (busy) R.string.querying_playback else R.string.query_playback)
        if (lab.queryPlayback.text != queryLabel) lab.queryPlayback.text = queryLabel
        lab.queryStatus.show(result != null)
        val detail = result?.summary().orEmpty()
        if (lab.queryStatus.text != detail) lab.queryStatus.text = detail
        val canPlay = ready && service.toneEnabled && sweep?.running == false
        val canControl = canPlay && !busy && sweep?.trial?.wfdOnly == false
        lab.trialControl.show(canControl)
        lab.controlTip.show(canControl)
        lab.rateSweep.show(ready && sweep?.canRate == true)
        if (sweep != null && ready) {
            val paused = service.trialPlayerPaused
            val request = getString(if (paused) R.string.request_resume else R.string.request_pause)
            if (lab.trialControl.text != request) lab.trialControl.text = request
            val text = when {
                !service.toneEnabled -> "已静音，请先打开「车机声音」"
                paused -> "已请求暂停，请先点「请求恢复」"
                sweep.trial.wfdOnly && !sweep.running && !sweep.canRate -> "可点下方「查询车机播放状态」同步试听"
                else -> sweep.cue
            }
            if (lab.speakerCue.text != text) lab.speakerCue.text = text
            lab.playSweep.isEnabled = canPlay && !paused && !busy
            lab.playSweep.alpha = if (lab.playSweep.isEnabled) 1f else .55f
            val label = getString(if (sweep.running) R.string.sweep_playing else R.string.play_sweep)
            if (lab.playSweep.text != label) lab.playSweep.text = label
        }
    }

    private fun renderMetrics() {
        handler.removeCallbacks(refresh)
        val service = bridge ?: return
        // Idle screens are event-driven. Only live indicators and countdowns need polling.
        if (resumed && ((debugging && service.active) || service.retrying || service.phoneDisplaying)) {
            handler.postDelayed(refresh, if (debugging) 250L else 750L)
        }
        if (service.retrying) {
            val message = getString(R.string.retry_hint, service.retrySeconds)
            if (message != ui.hint.text) ui.hint.text = message
        }
        if (!debugging) {
            if (service.phoneDisplaying) {
                val live = service.live
                val output = service.stats
                val text = when {
                    !service.toneEnabled -> "正在投屏 · 已静音"
                    else -> output.audioRoute(live) ?: getString(R.string.streaming)
                }
                if (ui.usbDescription.text != text) ui.usbDescription.text = text
            }
            return
        }
        if (lab.status.text != statusText) lab.status.text = statusText
        val s = service.stats
        val live = service.live
        renderAudio(service, s, live)
        if (s != lastStats) {
            lastStats = s
            lab.counters.text = getString(R.string.counters, s.video, s.audio)
        }
        val playback = service.replay
        lab.replayStats.show(playback != null)
        lab.hidStats.show(playback != null)
        if (playback != null) {
            val m = playback.media
            lab.replayStats.text = getString(R.string.replay_stats, playback.lap, m.frames, m.keys,
                m.blocks, m.videoDrops, m.audioDrops)
            lab.hidStats.text = getString(R.string.hid_stats, m.touches, m.touchFailures)
        }
        lab.touchPanel.show(service.mode != SourceMode.STANDBY && live == null && service.sweep == null)
        lab.liveStats.show(live != null)
        if (live != null) lab.liveStats.text = buildString {
            if (live.wiredTrust.isNotEmpty()) appendLine("有线信任 · ${live.wiredTrust}")
            append(getString(R.string.live_stats, live.frames, live.keys, live.touches, live.touchFailures))
        }
        val mix = live ?: service.calibration
        lab.mixStats.show(mix != null)
        if (mix != null) lab.mixStats.text = buildString {
            append(getString(R.string.mix_stats, mix.blocks, mix.promptBlocks, mix.duckCount, mix.audioDrops))
            if (mix.videoIssue.isNotBlank()) append("\n" + mix.videoIssue)
            if (mix.audioIssue.isNotBlank()) append("\n" + mix.audioIssue)
        }
        val t = service.touch
        lab.reset.show(service.active && t.events > 0)
        if (lastTouch == t) return
        if (lastTouch?.mask != t.mask || lastTouch?.pressed != t.pressed) {
            for (cell in 1..9) {
                val view = lab.grid.getChildAt(cell - 1) as TextView
                val color = when {
                    cell == t.pressed -> "#FFCB63"
                    t.passed(cell) -> "#3BE0BA"
                    else -> "#203F57"
                }
                view.background = GradientDrawable().apply {
                    cornerRadius = dp(9).toFloat()
                    setColor(Color.parseColor(color))
                }
                view.setTextColor(if (t.passed(cell) || cell == t.pressed) Color.BLACK else Color.WHITE)
                view.contentDescription = "$cell 号格，" + if (t.passed(cell)) "已收到点击" else "待测"
            }
        }
        lastTouch = t
        lab.score.text = getString(R.string.score, t.completed)
        lab.last.text = t.last?.let {
            val action = when (it.action) {
                CarTouch.DOWN -> "按下"
                CarTouch.UP -> "抬起"
                CarTouch.MOVE -> "移动"
                CarTouch.CANCEL -> "取消"
                else -> "多指"
            }
            "$action  (${it.x}, ${it.y})　共 ${t.events} 个事件\n最近点击  ${t.sequence.ifEmpty { "—" }}"
        } ?: getString(R.string.waiting_touch)
    }

    private fun diagnostic() = buildString {
        appendLine(bridge?.report().orEmpty())
        carUsbResult?.let { appendLine("车机 USB 检测（最近一次）\n$it") }
        appendLine("当前状态  ${statusText}")
        appendLine("搜索阶段  ${discoveryState.phase} · 候选 ${discoveryState.peers.count { it.hint }}")
    }

    override fun onActivityResult(code: Int, result: Int, data: Intent?) {
        super.onActivityResult(code, result, data)
        if (code != SAVE) {
            access.result(code, result, data)
            return
        }
        val report = pendingReport ?: diagnostic()
        pendingReport = null
        val uri = data?.data ?: return
        if (result == RESULT_OK) Thread {
            val saved = runCatching {
                requireNotNull(contentResolver.openOutputStream(uri)).bufferedWriter().use { it.write(report) }
            }.isSuccess
            runOnUiThread { toast(if (saved) "已保存诊断" else "保存失败，请复制诊断") }
        }.start()
    }

    override fun onStop() {
        discovery.stop()
        super.onStop()
    }

    override fun onDestroy() {
        stopCarUsbProbe()
        access.cancel()
        bridge?.onChange = null
        unbindService(connection)
        super.onDestroy()
    }

    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_SHORT).show()
    private fun dp(value: Int) = (resources.displayMetrics.density * value + .5f).toInt()
    private fun View.show(yes: Boolean) { visibility = if (yes) View.VISIBLE else View.GONE }

    companion object {
        private const val DEBUG_PAGE = "debug_page"
        private const val CAR_USB_RESULT = "car_usb_result"
        private const val PERMISSIONS = 1
        private const val SAVE = 2
        private const val QUICK_PERMISSIONS = 3
        private const val MIC_PERMISSION = 4
    }
}
