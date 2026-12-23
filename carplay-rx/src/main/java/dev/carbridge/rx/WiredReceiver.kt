package dev.carbridge.rx

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.IBinder
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.security.KeyChain
import app.ft.projection.VideoPlan
import com.shilapi.xcertplay.airplay.*
import com.shilapi.xcertplay.iap2.session.Iap2Session
import com.shilapi.xcertplay.mfi.Iap2MfiAuthenticationClient
import com.shilapi.xcertplay.mfi.LocalMfiAuthenticationClient
import com.shilapi.xcertplay.network.CarPlayVpnService
import com.shilapi.xcertplay.orchestration.WiredConfigurationAction
import com.shilapi.xcertplay.orchestration.WiredSessionMemory
import com.shilapi.xcertplay.orchestration.WiredStartAgain
import com.shilapi.xcertplay.orchestration.WiredStartWatchdog
import com.shilapi.xcertplay.transport.*
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicReference

/** Wraps a verified local MFi identity (from MfiAssetStore or an optional Android KeyChain alias). */
class Accessory internal constructor(internal val auth: LocalMfiAuthenticationClient) {
    val fingerprintSha256: String get() = auth.fingerprintSha256

    fun verifySelfCheck(trials: Int = 3) = auth.verifySelfCheck(trials)

    companion object {
        fun store(context: Context): MfiAssetStore =
            MfiAssetStore(context.applicationContext.noBackupFilesDir)

        /** Loads user-imported DiPlay authentication resources (or privately bundled fallback). */
        fun loadLocal(context: Context, canInstallBundled: () -> Boolean = { true }): Accessory {
            val app = context.applicationContext
            val assets = store(app)
            assets.ensureBundled(app.assets, canInstallBundled)
            if (!assets.exists()) {
                throw AccessoryCertificate.Rejected("尚未导入 CarPlay 认证资源，请先从 DiPlay APK 导入")
            }
            return try {
                Accessory(assets.load())
            } catch (_: Exception) {
                throw AccessoryCertificate.Rejected("本机认证资源不可用或校验未通过，请重新从 DiPlay APK 导入")
            }
        }

        /** Called off the main thread after the user selects an optional Android KeyChain credential. */
        fun selected(context: Context, alias: String, expected: String? = null): Accessory {
            val app = context.applicationContext
            val leaf = KeyChain.getCertificateChain(app, alias)?.firstOrNull()
                ?: throw AccessoryCertificate.Rejected("系统未提供配件证书，请确认凭据安装完整")
            AccessoryCertificate.checkMatch(leaf, expected)
            val key = KeyChain.getPrivateKey(app, alias)
                ?: throw AccessoryCertificate.Rejected("系统未提供签名权限，请重新选择已授权凭据")
            return try {
                Accessory(LocalMfiAuthenticationClient.fromKeyChain(key, leaf))
            } catch (_: java.security.cert.CertificateExpiredException) {
                throw AccessoryCertificate.Rejected("配件证书已过期，请核对系统时间和授权有效期")
            } catch (_: java.security.cert.CertificateNotYetValidException) {
                throw AccessoryCertificate.Rejected("配件证书尚未生效，请核对系统时间和授权有效期")
            } catch (_: IllegalArgumentException) {
                throw AccessoryCertificate.Rejected("需要有效的 P-256 签名用配件证书及其匹配的系统凭据")
            } catch (_: java.security.GeneralSecurityException) {
                throw AccessoryCertificate.Rejected("本地签名自检失败，请检查凭据的签名权限和兼容性")
            }
        }
    }
}

// Offer PCM input even in music-only mode. The uplink then supplies timed silence.
internal fun AirPlayConfig.withWiredAudio(apac: Boolean) = copy(
    microphone = true, microphoneOpus = false, mainBufferedAudio = apac, apac51 = apac
)

/** A wired session owns both its transport and the decoded media callbacks. */
interface PhoneSession : AutoCloseable {
    val source: CarPlaySource
    fun start()

    interface Listener {
        fun progress(message: String)
        fun ready()
        fun ended(message: String)
        fun retryStereo(reason: String) {}
    }

    companion object {
        val apacAvailable get() = ApacDecoder.available

        fun forgetPairings(context: Context): Boolean = WiredPairings(context.applicationContext).forgetAll()

        fun usb(context: Context, accessory: Accessory, plan: VideoPlan, listener: Listener,
                preferApac: Boolean = false, useMicrophone: Boolean = false): PhoneSession =
            WiredReceiver(context, accessory, plan, listener::progress, listener::ended, listener::ready,
                preferApac && apacAvailable, listener::retryStereo, useMicrophone)
    }
}

/**
 * Wired-only host for DiPlay's protocol classes. No head-unit control, ADB, wireless bootstrap,
 * or system audio routing. Only the approved USB host identity persists across sessions.
 */
internal class WiredReceiver(
    context: Context,
    private val accessory: Accessory,
    private val plan: VideoPlan,
    private val status: (String) -> Unit,
    private val ended: (String) -> Unit,
    private val ready: () -> Unit = {},
    private val apac: Boolean = false,
    retryStereo: (String) -> Unit = {},
    useMicrophone: Boolean = false,
) : AirPlaySessionListener, PhoneSession {
    private val app = context.applicationContext
    private val manager = requireNotNull(app.getSystemService(UsbManager::class.java))
    private val host = IphoneUsbHost(app, manager, IphoneUsbMatcher.appleVendor())
    private val phone = AtomicReference<AirPlaySession?>()
    override val source = CarPlaySource(
        retryStereo, { phone.get()?.sendTouch(it) == true }, WiredUplink(useMicrophone),
        sendMedia = { phone.get()?.sendMedia(it) == true }
    ).also {
        if (apac) it.onBufferedStatus("等待 iPhone 提出 mainBuffered")
    }
    override val wantsTrace = false
    private val worker = Thread(::connect, "CarBridge-USB")
    private val inline = Executor { it.run() } // already on the session worker
    private val service = CompletableFuture<CarPlayVpnService>()
    @Volatile private var closed = false
    @Volatile private var stage = "等待 USB"
    @Volatile private var pipe: Iap2UsbSession? = null
    @Volatile private var watchdog: WiredStartWatchdog? = null
    private val binding = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            service.complete((binder as CarPlayVpnService.LocalBinder).service)
        }
        override fun onServiceDisconnected(name: ComponentName) = fail("USB 网络服务已断开")
    }

    override fun start() = worker.start()

    private fun progress(message: String) {
        stage = message
        if (!closed) status(message)
    }

    private fun fail(message: String) {
        synchronized(this) {
            if (closed) return
            close()
        }
        ended(message)
    }

    override fun onAuthSetup(step: AirPlayAuthStep) {
        if (phone.get() == null) progress(step.label())
    }

    override fun onBufferedOffer(enabled: Boolean) {
        if (apac) source.onBufferedStatus(if (enabled) "mainBuffered 已协商 · 提供 APAC 65 / AAC 23"
            else "iPhone 未提出 mainBuffered · 使用常规音频")
    }

    override fun onSessionActive(session: AirPlaySession) {
        if (!closed) {
            phone.set(session)
            watchdog?.sessionActive()
            progress("iPhone 已建立 CarPlay 会话")
            ready()
        }
    }

    override fun onSessionEnded(session: AirPlaySession) {
        if (phone.compareAndSet(session, null)) fail("iPhone 已结束会话")
    }

    override fun onTransportError(message: String) = fail("USB 网络连接中断，请检查数据线与 VPN 授权")

    private fun connect() {
        var bound = false
        var vpn: CarPlayVpnService? = null
        try {
            val device = preparePhone()
            check(!closed)
            progress("连接本地 USB 网络服务")
            bound = app.bindService(Intent(app, CarPlayVpnService::class.java), binding, Context.BIND_AUTO_CREATE)
            check(bound)
            vpn = service.get(10, TimeUnit.SECONDS)
            progress("打开 USBMUX 与 NCM")
            host.openIap2UsbSessionAsync(device, inline) { result ->
                when (result) {
                    is IphoneUsbHost.Iap2SessionResult.Failed -> throw result.error
                    is IphoneUsbHost.Iap2SessionResult.Connected -> result.session.use { usb ->
                        pipe = usb
                        check(!closed)
                        val cfg = requireNotNull(IphoneCarPlayConfiguration.find(device))
                        val function = requireNotNull(NcmFunctionDiscovery.find(cfg))
                        val link = NcmUsbBridge.open(requireNotNull(manager.openDevice(device)), function)
                        link.use { runSession(device, usb, link, vpn) }
                    }
                }
            }
            fail("iPhone 控制通道已关闭")
        } catch (e: Exception) {
            fail(wiredFailure(stage, e))
        } finally {
            watchdog?.terminate()
            pipe = null
            phone.set(null)
            runCatching { vpn?.detachWired(this) }
            if (bound) runCatching { app.unbindService(binding) }
        }
    }

    private fun preparePhone(): UsbDevice {
        var previousNode: String? = null
        var transitions = 0
        while (!closed) {
            progress(if (previousNode == null) "等待 iPhone USB 设备" else "等待 iPhone 重新枚举")
            val deadline = SystemClock.elapsedRealtime() + 10_000
            var device: UsbDevice
            while (true) {
                check(!closed)
                val devices = host.discover()
                require(devices.size <= 1) { "Multiple USB devices" }
                val current = devices.singleOrNull()
                if (current != null && current.deviceName != previousNode) {
                    device = current
                    break
                }
                if (SystemClock.elapsedRealtime() > deadline) {
                    device = current ?: throw TimeoutException()
                    break
                }
                Thread.sleep(250)
            }
            if (!manager.hasPermission(device)) progress("请允许访问 iPhone USB 设备")
            host.awaitPermission(device)
            val cfg = IphoneCarPlayConfiguration.find(device)
            val mode = cfg != null && IphoneCarPlayConfiguration.isCarPlayMode(cfg)
            val used = WiredSessionMemory.startedOn(device.deviceName)
            when (WiredConfigurationAction.choose(cfg != null, mode, transitions, 2, used)) {
                WiredConfigurationAction.USE, WiredConfigurationAction.USE_WITHOUT_APPLE_ETHERNET -> return device
                WiredConfigurationAction.REJECT -> error("No CarPlay USB configuration")
                WiredConfigurationAction.REQUEST_TRANSITION -> {
                    progress("请求切换到 CarPlay USB 模式")
                    var fallback = false
                    host.requestCarPlayReenumerationAsync(device, inline) { result ->
                        if (result is IphoneUsbHost.TransitionResult.Failed) {
                            if (!WiredConfigurationAction.fallbackAfterRejection(cfg != null, mode, used)) throw result.error
                            fallback = true
                        }
                    }
                    if (fallback) return device
                    previousNode = device.deviceName
                    transitions++
                }
            }
        }
        throw InterruptedException()
    }

    private fun openCarKit(mux: Iap2UsbMuxHost): BlockingDuplexByteStream {
        val records = WiredPairings(app)
        val pairing = LockdownPairingClient(mux)
        val carKit = LockdownCarKitClient(mux)
        progress("检查 iPhone 有线配对")
        val deviceKey = if (records.hasRecords()) pairing.devicePublicKey(NAME, 10_000L) { closed } else null
        return openWiredCarKit(
            saved = deviceKey?.let(records::load),
            pair = {
                val record = pairing.pair(
                    NAME, UUID.randomUUID().toString().uppercase(), UUID.randomUUID().toString().uppercase(),
                    300_000L, isCancelled = { closed },
                ).pairRecord
                if (deviceKey != null && !deviceKey.contentEquals(record.devicePublicKeyPem)) {
                    throw IphoneUsbException.DeviceUnavailable("USB peer changed during pairing")
                }
                record
            },
            connect = {
                check(!closed)
                carKit.open(it, NAME)
            },
            remember = { if (!closed) records.save(it) },
            status = {
                source.onWiredTrust(it)
                progress(it.label)
            },
        )
    }

    private fun runSession(device: UsbDevice, usb: Iap2UsbSession, link: NcmUsbBridge, vpn: CarPlayVpnService) {
        val identity = AirPlayIdentity.generate()
        val mac = link.hostMac ?: byteArrayOf(2, 0, 0, 0, 0, 2)
        val deviceId = mac.joinToString(":") { "%02X".format(it.toInt() and 255) }
        val config = AirPlayConfig(
            deviceName = NAME, deviceId = deviceId, btMac = deviceId, sourceVersion = "950.7.1",
            main = AirPlayDisplayConfig(plan.streamWidth, plan.streamHeight, fps = plan.fps),
            hevc = false, entertainmentSampleRate = 48_000,
            manufacturer = NAME, model = "CarBridge-G9", oemLabel = NAME,
        ).withWiredAudio(apac)
        Iap2UsbMuxHost.open(usb).use { mux ->
            openCarKit(mux).use { stream ->
                check(!closed)
                progress("建立 iAP2 控制通道")
                Iap2Session.open(stream, onArtwork = source::onArtwork).use { session ->
                    progress("建立仅限本应用的 USB 网络")
                    check(!closed)
                    val attach = synchronized(vpn) {
                        check(!closed)
                        vpn.attach(link, LOCAL, mac, config, identity, PairingStore(), accessory.auth, this, source.engine)
                    }
                    when (attach) {
                        CarPlayVpnService.AttachResult.Started -> Unit
                        CarPlayVpnService.AttachResult.AlreadyStarted -> return fail("USB 网络已被占用，请先结束已有连接")
                        is CarPlayVpnService.AttachResult.Failed -> return fail("USB 网络启动失败，请检查 VPN 权限或其他 VPN 占用")
                    }
                    val endpoint = Iap2WiredCarPlayEndpoint(listOf(LOCAL), requireNotNull(vpn.boundPort()),
                        identity.publicKeyHex, config.sourceVersion, deviceId)
                    val identification = Iap2IdentificationConfig(
                        NAME, config.model, NAME, "CB-" + deviceId.replace(":", ""), app.packageManager.getPackageInfo(app.packageName, 0).versionName.orEmpty().substringBefore("-"), "1.0", 3,
                        externalAccessoryProtocol = app.packageName
                    )
                    progress("提交 iAP2 配件描述")
                    var sent: Long? = null
                    fun retry(): Iap2WiredControlClient.StartAgain {
                        val opened = link.linkOpenedAtNanos
                        return WiredStartAgain.decide(System.nanoTime(), sent ?: System.nanoTime(), opened,
                            phone.get() != null, opened != null && link.connectionAttemptSince(endpoint.airPlayPort, opened))
                    }
                    val timer = Handler(Looper.getMainLooper())
                    val startup = WiredStartWatchdog(
                        schedule = { delay, action ->
                            val task = Runnable(action)
                            timer.postDelayed(task, delay)
                            val cancel: () -> Unit = { timer.removeCallbacks(task) }
                            cancel
                        },
                        onTimeout = { if (phone.get() == null) fail("$stage · 等待 AirPlay 会话启动超时") },
                        secondRequestCanStillGoOut = { retry() != Iap2WiredControlClient.StartAgain.DONE },
                        onHold = { progress("正在等待 iPhone 的 USB 网络就绪") }
                    )
                    watchdog = startup
                    if (phone.get() != null) startup.sessionActive()
                    check(!closed)
                    val auth = Iap2MfiAuthenticationClient(accessory.auth, onStep = { progress(it.label()) })
                    val result = Iap2WiredControlClient(session, auth).run(
                        identification, endpoint, availableCurrentMilliAmps = 500,
                        timeoutMillis = Iap2WiredControlClient.NO_TIMEOUT_MILLIS,
                        onStage = { step ->
                            if (step == Iap2WiredControlStage.CARPLAY_START_SENT) {
                                sent = System.nanoTime()
                                WiredSessionMemory.started(device.deviceName)
                                startup.startSessionSent()
                            }
                            if (phone.get() == null) progress(step.label())
                        },
                        onIncoming = source::onIap2Frame,
                        onRetried = startup::startSessionSentAgain,
                        startSessionAgain = ::retry,
                    )
                    fail(result.endReason(stage))
                }
            }
        }
    }

    @Synchronized override fun close() {
        if (closed) return
        closed = true
        watchdog?.terminate()
        source.close()
        if (Thread.currentThread() !== worker) {
            worker.interrupt()
            pipe?.let { usb -> Thread({ runCatching { usb.close() } }, "CarBridge-USB-stop").start() }
        }
    }

    private companion object {
        const val NAME = "CarBridge"
        const val LOCAL = "fe80::2"
    }
}
