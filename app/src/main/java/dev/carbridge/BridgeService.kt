package dev.carbridge

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import app.ft.core.DiagLog
import app.ft.iccoa.CarLinkSender
import app.ft.iccoa.IccoaCloseReason
import app.ft.iccoa.IccoaVehicleStores
import app.ft.iccoa.StreamStats
import dev.carbridge.demo.DemoSource
import dev.carbridge.demo.ReplaySource
import dev.carbridge.demo.ReplayStats
import dev.carbridge.demo.TestSource
import dev.carbridge.demo.TouchReport
import dev.carbridge.demo.SpeakerSweep
import dev.carbridge.core.SpeakerTrial
import app.ft.projection.VideoPlan
import dev.carbridge.rx.Accessory
import dev.carbridge.rx.PhoneSession
import dev.carbridge.rx.ReceiverStats
import dev.carbridge.rx.UsbLinkCheck

enum class SourceMode(val label: Int, val description: Int) {
    STANDBY(R.string.standby, R.string.standby_description),
    REPLAY(R.string.replay_mode, R.string.replay_explanation),
    GRID(R.string.grid_mode, R.string.grid_explanation),
    CALIBRATION(R.string.calibration_mode, R.string.calibration_explanation)
}

/** Bound for the dashboard; becomes a started foreground service only while connecting/streaming. */
class BridgeService : Service() {
    inner class LocalBinder : Binder() { val service get() = this@BridgeService }
    override fun onBind(intent: Intent) = LocalBinder()

    private val main = Handler(Looper.getMainLooper())
    private var sender: CarLinkSender? = null
    private var openTransport: ((CarLinkSender, Boolean) -> Unit)? = null
    private var recovery = ReconnectPolicy()
    private var pending: ReconnectPolicy.Next? = null
    private var retryAt = 0L
    private val retry = Runnable { retryNow() }
    private var attempts = 0
    private var restored = 0
    private var interruptedAt: Long? = null
    private var notified = ""
    private var reachedPlay = false
    val retrySeconds get() = ((retryAt - SystemClock.elapsedRealtime() + 999) / 1000).coerceAtLeast(0)
    val retrying get() = pending != null
    val remembered get() = IccoaVehicleStores.rememberedAddress(this)
    val paired get() = IccoaVehicleStores.hasPairing(this)
    var automatic: Boolean = true
        set(value) {
            if (field == value) return
            field = value
            settings.edit().putBoolean("automatic", value).apply()
            if (!value && pending?.quick == true) disconnect("已取消自动重连")
            else if (active) record(if (value) "开启自动连接" else "关闭自动连接")
        }

    private var source: TestSource? = null
    var sweep: SpeakerSweep? = null
        private set
    internal var listening: ListeningResult? = null
        private set
    private var precedingAudio: String? = null
    private val trialHistory = linkedMapOf<SpeakerTrial, String>()
    private var compatiblePattern = false
    private val settings by lazy { getSharedPreferences("field", MODE_PRIVATE) }
    private var preferredMusic = MusicMode.AUTO
    internal var testingInput = false
        private set
    internal val musicMode get() = if (testingInput) MusicMode.INPUT else preferredMusic
    private var carFallback = ""
    private var usbFallback = ""
    private var retryUsb: Runnable? = null
    internal val audioNote get() = listOf(carFallback, usbFallback).filter { it.isNotBlank() }.joinToString("\n")

    // The debug switch temporarily uses the same downmix path without replacing the home preference.
    internal fun testInput(enabled: Boolean) {
        if (active || sweep != null) return
        testingInput = enabled
        onChange?.invoke()
    }

    internal fun chooseMusicMode(next: MusicMode) {
        if (active || sweep != null) return
        testingInput = false
        preferredMusic = next
        settings.edit().putString("musicMode", next.name).apply()
        onChange?.invoke()
    }

    internal var usbPrompts: AccessoryAccess? = null
    private class UsbRequest(val node: String?, val automatic: Boolean)
    private var preparingUsb: UsbRequest? = null
    private val usbAttach = UsbAutoConnect()
    private var usbWatch: java.io.Closeable? = null
    private var usbStarts = 0
    internal val usbHandled get() = automaticUsb && usbAttach.handled
    // Discovery is only a trigger. The shared USB gate always rechecks the real device and grants.
    internal var attachedPhone: () -> String? = { UsbLinkCheck.currentPhone(this) }
    var automaticUsb = true
        private set

    fun setUsbAuto(enabled: Boolean) {
        if (enabled == automaticUsb) return
        UsbAttachActivity.setEnabled(this, enabled)
        automaticUsb = enabled
        record(if (enabled) "已开启 iPhone 自动接入" else "已关闭 iPhone 自动接入")
        if (!enabled && preparingUsb?.automatic == true) stopUsb("已取消 iPhone 自动接入")
        usbAttach.reset()
        refreshUsb()
        onChange?.invoke()
    }

    private fun autoCandidate() = usbAttach.candidate(
        enabled = automaticUsb && active,
        playing = streaming && usbAvailable,
        standby = mode == SourceMode.STANDBY,
        busy = usbOpen || AuthenticationImport.hasPhoneSession() || AuthenticationImport.importing,
    )

    private val startAttached = Runnable {
        val node = autoCandidate() ?: return@Runnable
        if (node != attachedPhone()) {
            refreshUsb()
            return@Runnable
        }
        connectUsb(node)
    }

    /** Reconcile on USB events, dashboard resume and actual car PLAY, in either order. */
    internal fun refreshUsb() {
        if (!active) return
        val node = attachedPhone()
        val pending = preparingUsb
        if (pending?.node != null && pending.node != node) {
            preparingUsb = null
            sourceNotice("接入前 iPhone 已断开或更换")
        }
        val changed = usbAttach.observe(node, negotiating = phone?.selected == false || retryUsb != null)
        if (changed) {
            main.removeCallbacks(startAttached)
            record(if (node != null) "USB · 已识别单台有线 iPhone" else "USB · 未匹配到单台有线 iPhone")
            onChange?.invoke()
        }
        if (autoCandidate() == null) main.removeCallbacks(startAttached)
        else if (!main.hasCallbacks(startAttached)) main.postDelayed(startAttached, 400L)
    }

    /** Manual taps remain available after any failed automatic attempt. */
    internal fun connectUsb(autoNode: String? = null) {
        if (usbOpen || !usbAvailable) return
        main.removeCallbacks(startAttached)
        val request = UsbRequest(autoNode ?: attachedPhone(), autoNode != null)
        preparingUsb = request
        usbAttach.observe(request.node, negotiating = true)
        if (request.automatic) usbStarts++
        record(if (request.automatic) "iPhone · 请求自动接入" else "iPhone · 手动接入")
        prepareUsb(applicationContext, prompts = { usbPrompts },
            current = { preparingUsb === request && active && usbAvailable },
            starting = { sourceNotice(if (request.automatic) "正在自动接入 iPhone" else "正在准备认证资源与本地 VPN 授权") },
            error = { reason ->
                if (preparingUsb === request) preparingUsb = null
                if (request.automatic) {
                    record("iPhone 自动接入未完成，可点接入重试")
                    if (usbPrompts == null) notifyStatus("请打开 CarBridge 检查 iPhone 授权")
                }
                if (active) sourceNotice(reason)
            },
            ready = { accessory ->
                preparingUsb = null
                if (request.node != null && request.node != attachedPhone()) {
                    sourceNotice("iPhone 已断开或更换，请检查数据线")
                    refreshUsb()
                } else if (request.automatic && (!automaticUsb || !streaming || mode != SourceMode.STANDBY)) {
                    usbAttach.reset()
                    refreshUsb()
                } else {
                    if (request.automatic) record("已自动启动 USB 接收")
                    startUsb(accessory)
                }
            },
            offerImportOnMissing = !request.automatic,
        )
    }

    private var phone: PhoneProjection? = null
    private var phoneAudioBase = 0L
    private var lastPhone: ReceiverStats? = null
    private var lastCalibration: ReceiverStats? = null
    // Keep explicit test choices through link retries, but never auto-play them on a fresh launch.
    var mode = SourceMode.STANDBY
        private set
    var notice = ""
        private set
    private var wake: PowerManager.WakeLock? = null
    private var lastStats = StreamStats()
    private var lastTouch = TouchReport()
    private var lastReplay: ReplayStats? = null
    private var completedReport: String? = null
    private var startedAt = 0L
    private var initialWarnings = 0
    private val events = ArrayDeque<String>()
    var onChange: (() -> Unit)? = null
    var status = ""
        private set
    var needsPin = false
        private set
    @Volatile var toneEnabled = true
        set(value) {
            if (field == value) return
            field = value
            settings.edit().putBoolean("sound", value).apply()
            source?.toneEnabled = value
            sender?.audioEnabled = value
            if (active) record(if (value) "打开声音" else "静音")
        }
    val streaming get() = sender?.streaming == true
    val phoneDisplaying get() = streaming && phone?.displaying == true
    val usbAvailable get() = sweep == null && sender?.plan != null
    val usbOpen get() = preparingUsb != null || phone != null || retryUsb != null
    val projecting get() = phone?.selected == true && source == null
    val live get() = if (projecting) phone?.stats else lastPhone
    val calibration get() = (source as? DemoSource)?.calibrationStats ?: lastCalibration
    val active get() = openTransport != null
    val stats get() = sender?.stats() ?: lastStats
    val touch get() = source?.report ?: lastTouch
    val replay get() = (source as? ReplaySource)?.snapshot() ?: lastReplay

    override fun onCreate() {
        super.onCreate()
        completedReport = settings.getString("last_report", null)?.let { "上次结束的连接记录\n$it" }
        val saved = settings.getString("musicMode", null)
        preferredMusic = MusicMode.entries.firstOrNull { it.name == saved } ?: MusicMode.AUTO
        toneEnabled = settings.getBoolean("sound", true)
        automatic = settings.getBoolean("automatic", true)
        automaticUsb = UsbAttachActivity.enabled(this)
    }

    private fun newSource(): TestSource = when {
        sweep == null && mode == SourceMode.REPLAY -> ReplaySource(assets) { reason -> select(SourceMode.GRID, reason) }
        else -> DemoSource(
            assets, sweep == null && mode == SourceMode.CALIBRATION,
            sweep = sweep,
            standby = sweep == null && mode == SourceMode.STANDBY,
            preferCompatibility = { compatiblePattern },
            onCompatibility = {
                compatiblePattern = true
                val hint = if (sweep == null) "手机编码器不可用，已启用 H.264 兼容画面"
                    else "车屏为兼容画面，请按手机上的声道提示试听"
                if (!notice.contains(hint)) sourceNotice(if (notice.isEmpty()) hint else "$notice · $hint")
            }
        ) { disconnect(it) }
    }.also { it.toneEnabled = toneEnabled }

    // Explicit opt-in for this service lifetime only. Never infer consent from an OS grant alone.
    internal var requestMicrophone = false
    private var micForeground = false

    private fun setMicrophoneService(enabled: Boolean): Boolean {
        if (enabled == micForeground) return enabled
        if (Build.VERSION.SDK_INT >= 30) {
            val flags = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or
                (if (enabled) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0)
            try {
                startForeground(1, notification(notified), flags)
            } catch (e: RuntimeException) {
                record("麦克风前台服务切换失败 · ${e.javaClass.simpleName}")
                return false
            }
        }
        micForeground = enabled
        return enabled
    }

    private fun startUsb(accessory: Accessory) {
        if (!usbAvailable || usbOpen) return
        val carSurround = stats.audioPath?.let { it.surround && it.playReceived } == true
        val apac = musicMode.requestApac(carSurround) && PhoneSession.apacAvailable
        usbFallback = if (musicMode != MusicMode.STEREO && !PhoneSession.apacAvailable)
            "APAC 库不可用，USB 使用双声道" else ""
        fun useMic(): Boolean {
            val granted = checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED
            val live = setMicrophoneService(requestMicrophone && granted)
            record(if (live) "允许按需使用麦克风" else if (requestMicrophone) "麦克风不可用，回退静音输入" else "仅听音乐 · 静音输入")
            return live
        }
        val stereo = { plan: VideoPlan, listener: PhoneSession.Listener ->
            PhoneSession.usb(this, accessory, plan, listener, useMicrophone = useMic())
        }
        if (apac) startPhone(stereo) { plan, listener ->
            PhoneSession.usb(this, accessory, plan, listener, preferApac = true, useMicrophone = useMic())
        } else startPhone(open = stereo)
    }

    private fun cancelUsbRetry() {
        retryUsb?.let { main.removeCallbacks(it) }
        retryUsb = null
    }

    internal fun startPhone(
        stereoRetry: ((VideoPlan, PhoneSession.Listener) -> PhoneSession)? = null,
        open: (VideoPlan, PhoneSession.Listener) -> PhoneSession,
    ) {
        if (sweep != null) return
        val connection = sender ?: return
        val plan = connection.plan ?: return
        if (usbOpen) return
        val attempt = PhoneProjection(plan, { toneEnabled }, ::sourceNotice, { live ->
            usbAttach.observe(attachedPhone(), negotiating = true)
            record("切换前 " + metrics())
            source = null
            lastTouch = TouchReport()
            lastReplay = null
            lastCalibration = null
            // RECORD may arrive while reconnecting. Attach only to the current car sender.
            phoneAudioBase = stats.audio
            sender?.switchSource(live.vehicleOutput)
            onChange?.invoke()
        }, ::stopUsb, { reason ->
            stopUsb(reason)
            if (stereoRetry != null && active) {
                // Only the original APAC attempt has a retry factory. Release the old USB
                // worker and VPN first. Manual stops and source changes cancel this retry.
                usbFallback = "USB 回退双声道 · $reason"
                retryUsb = Runnable {
                    retryUsb = null
                    if (active && usbAvailable) startPhone(open = stereoRetry)
                    else sourceNotice("车机尚未就绪，请恢复连接后重新接入 USB")
                }.also { main.postDelayed(it, 1500) }
                sourceNotice("$usbFallback，正在重连 iPhone")
            }
        })
        phone = attempt
        AuthenticationImport.registerPhoneSession(attempt)
        sourceNotice("正在准备 USB 连接")
        attempt.start(open)
    }

    fun sourceNotice(text: String) {
        notice = text
        record(text)
        onChange?.invoke()
    }

    fun stopUsb(reason: String = "已断开 USB CarPlay") {
        if (preparingUsb != null) {
            preparingUsb = null
            sourceNotice(reason)
            return
        }
        if (retryUsb != null) {
            cancelUsbRetry()
            sourceNotice(reason)
        }
        val current = phone ?: return
        if (current.selected) select(mode, reason)
        else {
            AuthenticationImport.unregisterPhoneSession(current)
            current.close()
            setMicrophoneService(false)
            phone = null
            sourceNotice("$reason，继续发送${getString(mode.label)}")
            refreshUsb()
        }
    }

    /** No Wi-Fi reconnection or new pairing. Rejected choices keep the working source running. */
    fun select(next: SourceMode, fallback: String? = null) {
        if (sweep != null) return
        cancelUsbRetry()
        if (mode == next && !projecting && lastPhone == null) {
            if (usbOpen) stopUsb()
            else notice = ""
            return
        }
        val connection = sender
        val problem = if (next == SourceMode.REPLAY) connection?.plan?.let(ReplaySource::incompatibility) else null
        if (problem != null && fallback == null) {
            val current = if (projecting) "USB CarPlay" else getString(mode.label)
            sourceNotice("$problem，继续使用$current")
            return
        }
        if (connection != null) record("切换前 " + metrics())
        preparingUsb = null
        phone?.let(AuthenticationImport::unregisterPhoneSession)
        phone?.close()
        phone = null
        setMicrophoneService(false)
        mode = if (problem == null) next else SourceMode.GRID
        notice = if (fallback != null) "$fallback，已切回${getString(mode.label)}" else ""
        lastReplay = null
        lastPhone = null
        lastCalibration = null
        lastTouch = TouchReport()
        if (connection != null) {
            val nextSource = newSource()
            connection.switchSource(nextSource)
            source = nextSource
        }
        if (active) {
            // Switching or unplugging during backoff also updates the dashboard immediately.
            refreshUsb()
            record(notice.ifEmpty { "手动切换到 ${getString(mode.label)}" })
            onChange?.invoke()
        } else {
            lastStats = StreamStats()
        }
    }

    /** A different channel count requires a new WFD M3/M4. Never alter an active USB session. */
    internal fun prepareSweep(trial: SpeakerTrial): Boolean {
        if (sweep != null || usbOpen || retrying || trial.test !in stats.audioPath?.availableTests.orEmpty()) return false
        if (active) disconnect("已结束普通投屏，准备声道试听")
        if (lastStats.audioPath?.test == null) precedingAudio = lastStats.audioReport(lastPhone)
        sweep = SpeakerSweep(trial)
        listening = null
        update("已选 ${trial.label}，请重新连接车机")
        return true
    }

    internal fun cancelSweep() {
        if (sweep == null) return
        if (active) disconnect("已结束试听，下次连接恢复普通投屏")
        else {
            sweep = null
            update("已取消试听")
        }
    }

    internal fun sweepReady(current: StreamStats = stats): Boolean {
        val trial = sweep?.trial ?: return false
        return sender?.streaming == true && current.audioPath?.trial == trial && current.audio > 0
    }

    // Between rounds the same silent frames keep flowing. Only change the method 8 request.
    internal val trialPlayerPaused get() = sweep?.trial?.wfdOnly == false && toneEnabled && sender?.audioEnabled == false

    internal fun toggleTrialPlayer() {
        val check = sweep ?: return
        val current = sender ?: return
        if (check.trial.wfdOnly || !toneEnabled || check.running || !sweepReady()) return
        current.audioEnabled = !current.audioEnabled
        record("试听播放控制 · " + if (current.audioEnabled) "请求恢复" else "请求暂停")
        onChange?.invoke()
    }

    internal fun queryPlayback(withRound: Boolean): Boolean {
        val current = sender ?: return false
        val snapshot = stats
        if (!current.streaming || snapshot.audioPath?.playReceived != true || snapshot.audio == 0L ||
            snapshot.playbackReport?.busy == true) return false
        if (withRound && !canPlayRound()) return false
        val round = if (withRound) (sweep ?: return false).rounds + 1 else null
        if (!current.queryPlayback(round)) return false
        record("手动查询车机播放状态 · " + if (round != null) "第 $round 轮" else "当前播放")
        if (withRound) playSweep()
        onChange?.invoke()
        return true
    }

    private fun canPlayRound() = toneEnabled && !trialPlayerPaused && sweep?.running == false && sweepReady()

    internal fun playSweep() {
        val check = sweep ?: return
        if (!canPlayRound()) return
        listening = null
        record("${check.trial.label} · 播放第 ${check.rounds + 1} 轮")
        check.start()
    }

    internal fun recordListening(result: ListeningResult) {
        val check = sweep ?: return
        if (!check.canRate || !sweepReady()) return
        listening = result
        record("${check.trial.label} 第 ${check.rounds} 轮个人听感 · ${result.label}")
        onChange?.invoke()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val address = intent?.getStringExtra(EXTRA_PEER)
        when {
            intent?.action == STOP -> if (active) disconnect() else stopSelf()
            active -> Unit
            intent?.action == QUICK -> {
                val saved = remembered
                if (saved == null) {
                    update("请先手动搜索并配对车机")
                    stopSelf()
                } else prepareSender(quick = true) { connection, quick -> connection.start(saved, quick) }
            }
            address != null -> prepareSender { connection, quick -> connection.start(address, quick) }
            else -> stopSelf()
        }
        return START_NOT_STICKY
    }

    fun forget() {
        if (active) return
        sweep = null
        precedingAudio = null
        trialHistory.clear()
        IccoaVehicleStores.clear(this, "legacy")
        settings.edit().remove("last_report").apply()
        resetTrip()
        update("已忘记车机，请重新搜索配对")
    }

    private fun resetTrip() {
        recovery = ReconnectPolicy()
        carFallback = ""
        usbFallback = ""
        attempts = 0
        usbStarts = 0
        usbAttach.reset()
        restored = 0
        interruptedAt = null
        events.clear()
        startedAt = SystemClock.elapsedRealtime()
        initialWarnings = DiagLog.warningCount
        compatiblePattern = false
        notice = ""
        completedReport = null
        lastPhone = null
        lastCalibration = null
        lastReplay = null
        lastStats = StreamStats()
        lastTouch = TouchReport()
    }

    /** The foreground service and USB receiver span successive vehicle transports. */
    @android.annotation.SuppressLint("WakelockTimeout") // one acquisition per trip, released on every final stop
    internal fun prepareSender(quick: Boolean = false, open: (CarLinkSender, Boolean) -> Unit) {
        check(!active)
        openTransport = open
        resetTrip()
        record("初始投送源 " + (sweep?.trial?.label ?: getString(mode.label)))
        try {
            notified = "正在连接车机"
            startForeground(1, notification(notified), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
            wake = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "CarBridge:Session")
            wake?.acquire()
            if (sweep == null) {
                usbWatch = try {
                    UsbLinkCheck.watch(this, ::refreshUsb)
                } catch (_: RuntimeException) {
                    record("未能监听 USB 插拔，仍可从首页接入")
                    null
                }
            }
            startAttempt(quick)
        } catch (e: Exception) {
            disconnect("无法启动连接 · ${e.javaClass.simpleName}")
        }
    }

    private fun startAttempt(quick: Boolean) {
        val open = openTransport ?: return
        check(sender == null)
        recovery.begin(quick)
        attempts++
        reachedPlay = false
        lastTouch = TouchReport()
        lastReplay = null
        lastCalibration = null
        phoneAudioBase = 0L
        val initial = if (projecting) requireNotNull(phone).vehicleOutput else newSource().also { source = it }
        val connection = CarLinkSender(this, initial, ::update,
            askPin = {
                recovery.pinRequired()
                needsPin = true
                notifyStatus("请在手机输入车机显示的新配对码")
                onChange?.invoke()
            },
            verified = { usedQuick, saved ->
                recovery.verified(saved)
                if (!saved) sourceNotice("未保存车机身份，本次断线后请手动配对")
                else {
                    record(if (usedQuick) "车机快速认证已确认" else "已通过配对码验证并记住车机")
                    onChange?.invoke()
                }
            },
            ended = ::transportEnded, speakerTrial = sweep?.trial,
            prefer51 = musicMode == MusicMode.AUTO && sweep == null && carFallback.isEmpty() && PhoneSession.apacAvailable)
        connection.audioEnabled = toneEnabled
        sender = connection
        val action = if (quick) "正在快连已配对车机" else "正在连接车机"
        notifyStatus(action)
        update(action)
        try {
            open(connection, quick)
        } catch (e: Exception) {
            disconnect("无法打开连接 · ${e.javaClass.simpleName}")
        }
    }

    private fun transportEnded(reason: String, cause: IccoaCloseReason) {
        val previous = sender ?: return
        previous.endPlaybackQuery()
        val prior = previous.stats()
        if (cause == IccoaCloseReason.TRANSPORT_FAILURE && prior.audioPath?.surround == true &&
            (prior.surroundFailure || prior.audio == 0L)) {
            carFallback = if (prior.surroundFailure) "六声道编码失败，重连使用双声道"
                else "5.1 首帧前连接中断，重连使用双声道"
            record(carFallback)
        }
        val next = recovery.next(cause, automatic && sweep == null, previous.playingMillis)
        if (next == null) {
            val exhausted = automatic && sweep == null && cause == IccoaCloseReason.TRANSPORT_FAILURE && recovery.exhausted
            disconnect(if (exhausted) "重连已达上限，请手动搜索 · $reason" else reason)
            return
        }
        if (reachedPlay) interruptedAt = SystemClock.elapsedRealtime()
        record("连接中断 · $reason")
        displayInfo()?.let(::record)
        record(metrics())
        lastStats = stats
        lastTouch = touch
        lastReplay = replay
        lastCalibration = calibration
        if (preparingUsb?.automatic == true) usbAttach.reset()
        preparingUsb = null
        main.removeCallbacks(startAttached)
        sender = null
        source = null
        needsPin = false
        previous.close()
        pending = next
        val delay = next.delaySeconds * 1000L
        retryAt = SystemClock.elapsedRealtime() + delay
        main.postDelayed(retry, delay)
        notice = if (projecting) "USB 会话已保留，车机恢复后重新等待关键帧" else ""
        val message = if (next.quick) "连接中断 · 等待重连 ${recovery.retries}/${recovery.limit}"
            else "车机要求重新输入配对码"
        notifyStatus(message)
        update(message)
    }

    fun retryNow() {
        val next = pending ?: return
        main.removeCallbacks(retry)
        pending = null
        startAttempt(next.quick)
    }

    fun submitPin(pin: String) {
        if (!needsPin) return
        needsPin = false
        notifyStatus("正在核对车机配对码")
        sender?.submitPin(pin)
        onChange?.invoke()
    }

    fun resetGrid() {
        if (active) record("重测前 ${touch.completed}/9 · 最近点击 ${touch.sequence}")
        source?.reset()
        lastTouch = TouchReport()
        record("清空九宫格")
        onChange?.invoke()
    }

    private fun update(message: String) {
        if (!reachedPlay && sender?.plan != null) {
            reachedPlay = true
            interruptedAt?.let { lost ->
                restored++
                record("车机恢复 PLAY · 第 $attempts 次连接 · 中断 ${SystemClock.elapsedRealtime() - lost} ms")
                interruptedAt = null
            }
            notifyStatus("投送已连接，点按查看状态")
        }
        if (streaming && !usbOpen) refreshUsb()
        status = message
        record(message)
        onChange?.invoke()
    }

    private fun record(message: String) {
        if (events.size >= 80) events.removeFirst()
        val elapsed = if (attempts > 0) SystemClock.elapsedRealtime() - startedAt else 0L
        events.addLast("+$elapsed ms  $message")
    }

    private fun displayInfo() = sender?.plan?.let {
        "显示区 ${it.contentWidth}×${it.contentHeight} · 视频 ${it.streamWidth}×${it.streamHeight} / ${it.fps} fps"
    }

    fun disconnect(reason: String = "已停止连接") {
        if (!active) return
        openTransport = null
        main.removeCallbacks(startAttached)
        preparingUsb = null
        usbWatch?.close()
        usbWatch = null
        cancelUsbRetry()
        main.removeCallbacks(retry)
        pending = null
        notified = ""
        sender?.endPlaybackQuery()
        lastStats = stats
        displayInfo()?.let(::record)
        lastPhone = live
        lastCalibration = calibration
        phone?.let(AuthenticationImport::unregisterPhoneSession)
        phone?.close()
        phone = null
        micForeground = false
        sender?.close()
        lastTouch = touch
        lastReplay = replay
        sender = null
        source = null
        needsPin = false
        wake?.let { if (it.isHeld) it.release() }
        wake = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
        notice = ""
        sweep?.let { check ->
            val session = lastStats.audioPath
            if (check.rounds > 0) {
                trialHistory[check.trial] = "${check.trial.label} · M4 ${session?.status ?: "未确认"} · " +
                    "已写出 ${lastStats.audio} 帧 · 完成 ${check.rounds} 轮 · 个人听感 ${listening?.label ?: "未记录"}\n" +
                    lastStats.playerSummary() + lastStats.playbackReport?.let { "\n" + it.details() }.orEmpty()
            }
        }
        completedReport = null
        val finished = sweep
        sweep = null
        update(reason)
        completedReport = buildReport(finished)
        settings.edit().putString("last_report", completedReport).apply()
    }

    override fun onDestroy() {
        onChange = null
        if (active) disconnect()
        super.onDestroy()
    }

    /** Only stage messages and aggregate metrics. No peer address, PIN, Wi-Fi settings or raw log. */
    fun report(): String = completedReport ?: buildReport()

    private fun buildReport(check: SpeakerSweep? = sweep): String = buildString {
        appendLine("CarBridge G9  ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
        appendLine("Android ${Build.VERSION.SDK_INT} · ${Build.MODEL}")
        appendLine("手机发送端记录，车机画面和声音需人工确认")
        if (attempts > 0) {
            appendLine("自动连接 ${if (automatic) "开启" else "关闭"} · 发起 $attempts 次 · 恢复投送 $restored 次")
            val detection = if (usbAttach.detected) "已匹配单台 iPhone" else "未匹配到单台 iPhone"
            appendLine("iPhone 自动接入 ${if (automaticUsb) "开启" else "关闭"} · 发起 $usbStarts 次 · $detection")
            appendLine("运行 ${(SystemClock.elapsedRealtime() - startedAt) / 1000} 秒 · 每次重连后媒体计数重新开始")
        }
        events.forEach { appendLine(it) }
        displayInfo()?.let { appendLine(it) }
        appendLine(metrics(check))
        if (check != null) {
            precedingAudio?.let { appendLine("试听前普通投屏记录\n$it") }
        }
        val previous = trialHistory.filterKeys { it != check?.trial }
        if (previous.isNotEmpty()) {
            appendLine("同次服务内其他已完成的试听（按格式、封装和播放控制分别保留最近一次）")
            previous.values.forEach { appendLine(it) }
        }
        appendLine("传输与编码警告 ${DiagLog.warningCount - initialWarnings}")
    }

    private fun metrics(check: SpeakerSweep? = sweep): String = buildString {
        val usb = live
        appendLine("投送源 " + (check?.trial?.label ?: if (usb != null) "USB CarPlay" else getString(mode.label)))
        val s = stats
        if (check == null) {
            appendLine("有线音乐模式 · ${musicMode.label} · APAC 解码库${if (PhoneSession.apacAvailable) "可用" else "不可用"}")
            if (audioNote.isNotBlank()) appendLine(audioNote)
        }
        appendLine(s.audioReport(usb))
        if (s.keySummary.isNotEmpty()) appendLine(s.keySummary)
        if (usb != null) {
            if (usb.wiredTrust.isNotEmpty()) appendLine("有线信任 · ${usb.wiredTrust}")
            appendLine("CarPlay 媒体键 HID · 完整写出 ${usb.mediaKeys} 次 · 失败或过期 ${usb.mediaKeyFailures} 次")
            appendLine("正在播放 · ${usb.musicInfo}")
            appendLine("ICCOA 曲目信息（方法 10）本次连接写出 ${s.musicWrites} 次 · " +
                if (s.musicPending) "待发送" else "无待发更新（写出不代表车机已显示）")
        }
        val codec = check?.test?.codec ?: "AAC"
        if (usb != null) appendLine("切入 iPhone 后 AAC 写出计数增量 ${(s.audio - phoneAudioBase).coerceAtLeast(0)} 帧")
        appendLine("连接累计 RTP 包 ${s.packets} · H.264 帧 ${s.video} · 关键帧 ${s.keyframes} · $codec 帧 ${s.audio}")
        appendLine("RTP 写入最长 ${s.longestWriteMs} ms · ≥100 ms 共 ${s.slowWrites} 次")
        appendLine("拥塞导致视频队列重置 ${s.videoOverflows} 次 · 清退 $codec ${s.audioEvictions} 帧")
        if (check != null) {
            appendLine("车机声音开关 · ${if (toneEnabled) "开启" else "静音"}")
            appendLine("声道顺序 ${check.sequence}")
            appendLine("完成 ${check.rounds} 轮 · 个人听感 ${listening?.label ?: "未记录"}")
            return@buildString
        }
        appendLine("声音 ${if (toneEnabled) "开启" else "静音"} · 混音 48 kHz")
        appendLine("AAC 编码延迟补偿 ${s.aacDelayUs} μs · 编码队列丢弃 ${s.droppedPcmFrames} 采样帧")
        val recording = replay
        val m = usb ?: calibration ?: recording?.media
        if (m != null) {
            if (recording != null) appendLine("回放第 ${recording.lap} 轮")
            if (recording != null || usb != null) {
                appendLine(m.video)
                appendLine("直通输入 ${m.frames} 帧 · IDR ${m.keys} · 丢弃 ${m.videoDrops} 帧")
                appendLine("HID ${if (usb != null) "会话发送" else "本地编码"} ${m.touches} 次 · 失败 ${m.touchFailures} 次")
            }
            appendLine(m.audio)
            if (m.prompt.isNotBlank()) appendLine("${m.prompt} · ${m.promptBlocks} 块")
            if (m.pcmRate > 0) appendLine("媒体 PCM16LE ${m.pcmBytes} B · ${m.pcmRate} Hz · ${m.pcmChannels} 声道")
            appendLine("音频接收与混音丢弃 ${m.audioDrops} 块")
            appendLine("混音输出 ${m.mixedFrames} 采样帧 · 压低 ${m.duckCount} 次 · 限幅 ${m.clipped} 采样")
            if (m.videoIssue.isNotBlank()) appendLine(m.videoIssue)
            if (m.audioIssue.isNotBlank()) appendLine(m.audioIssue)
            if (usb == null && m.otherAudio.isNotBlank()) appendLine(m.otherAudio)
        }
        // Do not record iPhone touch coordinates or content in a diagnostic report.
        if (usb != null || mode == SourceMode.STANDBY) return@buildString
        val t = touch
        appendLine("触控 ${t.completed}/9 · 事件 ${t.events} · 按下 ${t.presses} · 抬起 ${t.releases}")
        appendLine("最近点击 ${t.sequence.ifEmpty { "无" }}")
        t.last?.let { appendLine("最后触点 ${it.x},${it.y} · action=${it.action}") }
    }.trimEnd()

    private fun notifyStatus(text: String) {
        if (!active || text == notified) return
        notified = text
        getSystemService(NotificationManager::class.java).notify(1, notification(text))
    }

    private fun notification(text: String): Notification {
        val channel = "projection"
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(channel, "车机连接", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1, Intent(this, BridgeService::class.java).setAction(STOP),
            PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, channel)
            .setSmallIcon(R.drawable.ic_status)
            .setContentTitle("CarBridge · 小鹏 G9")
            .setContentText(text)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, "停止连接", stop).build())
            .build()
    }

    companion object {
        const val EXTRA_PEER = "peer"
        const val QUICK = "dev.carbridge.QUICK"
        private const val STOP = "dev.carbridge.STOP"
    }
}
