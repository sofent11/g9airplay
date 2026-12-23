package dev.carbridge

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.usb.UsbManager
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.os.SystemClock

/** The car is the USB host in this direction. Never open or claim an accessory. */
internal enum class CarUsbMode(val label: String) {
    NONE("未见 USB 配件"),
    HOST("手机作为 USB 主机发现外设"),
    AOA("通用 AOA 配件"),
    CARLIFE("AOA · CarLife"),
    ANDROID_AUTO("AOA · Android Auto"),
    CARLINK("AOA · CarLink 字样"),
    ICCOA("AOA · ICCOA 字样"),
    ERROR("无法读取 USB 配件状态");

    companion object {
        private val carLink = Regex("""(?i)(?<![a-z0-9])car[ _-]?link(?![a-z0-9])""")
        private val iccoa = Regex("""(?i)(?<![a-z0-9])iccoa(?![a-z0-9])""")

        // Only retain a category. Accessory strings are supplied by the USB host.
        fun classify(manufacturer: String?, model: String?, description: String?): CarUsbMode {
            val fields = listOfNotNull(manufacturer, model, description)
            return when {
                fields.any(iccoa::containsMatchIn) -> ICCOA
                fields.any { it.contains("CarLife", ignoreCase = true) } -> CARLIFE
                fields.any { it.contains("Android Auto", ignoreCase = true) } -> ANDROID_AUTO
                fields.any(carLink::containsMatchIn) -> CARLINK
                else -> AOA
            }
        }
    }
}

/** Keep first sightings even if the OS exits accessory mode before the report is saved. */
internal class CarUsbTrace {
    private val firstSeen = linkedMapOf<CarUsbMode, Int>()
    private var powerAt: Int? = null

    fun sample(second: Int, mode: CarUsbMode, wiredPower: Boolean?): String {
        firstSeen.putIfAbsent(mode, second)
        if (wiredPower == true && powerAt == null) powerAt = second
        val hint = when {
            CarUsbMode.ICCOA in firstSeen || CarUsbMode.CARLINK in firstSeen ->
                "发现有线 CarLink 线索，仍需验证握手和投屏。"
            CarUsbMode.AOA in firstSeen || CarUsbMode.CARLIFE in firstSeen || CarUsbMode.ANDROID_AUTO in firstSeen ->
                "见到 USB 配件，尚未识别出 ICCOA。"
            mode == CarUsbMode.ERROR -> "系统读取失败，无法判断。"
            mode == CarUsbMode.HOST -> "请让车机作为 USB 主机。"
            else -> "暂未见配件模式。请核对数据口、线材和车机入口。"
        }
        val power = powerAt?.let { "${it}s 见有线供电" } ?: if (wiredPower == null) "供电未知" else "未见有线供电"
        val history = firstSeen.entries.filterNot { it.key == CarUsbMode.NONE }
            .joinToString(" · ") { (state, at) -> "${at}s ${state.label}" }
        return buildString {
            append("${second}s  ${mode.label}  ·  $power\n$hint")
            if (history.isNotEmpty()) append("\n首次出现  $history")
        }
    }
}

internal class CarUsbProbe(private val app: Context) {
    private val usb = app.getSystemService(UsbManager::class.java)
    private val powerFilter = IntentFilter(Intent.ACTION_BATTERY_CHANGED)

    private fun mode(): CarUsbMode {
        val manager = usb ?: return CarUsbMode.ERROR
        return try {
            val accessory = manager.accessoryList?.firstOrNull()
            when {
                accessory != null -> CarUsbMode.classify(accessory.manufacturer, accessory.model, accessory.description)
                app.packageManager.hasSystemFeature(PackageManager.FEATURE_USB_HOST) && manager.deviceList.isNotEmpty() ->
                    CarUsbMode.HOST
                else -> CarUsbMode.NONE
            }
        } catch (_: RuntimeException) {
            CarUsbMode.ERROR
        }
    }

    private fun hasWiredPower(): Boolean? = runCatching {
        val source = app.registerReceiver(null, powerFilter)?.getIntExtra(BatteryManager.EXTRA_PLUGGED, -1)
        when (source) {
            null, -1 -> null
            else -> source and (BatteryManager.BATTERY_PLUGGED_USB or BatteryManager.BATTERY_PLUGGED_AC) != 0
        }
    }.getOrNull()

    private fun capabilities(): String {
        fun Boolean?.label() = when (this) { true -> "支持"; false -> "未声明"; null -> "未知" }
        val aoa = app.packageManager.hasSystemFeature(PackageManager.FEATURE_USB_ACCESSORY)
        val direct = app.packageManager.hasSystemFeature(PackageManager.FEATURE_WIFI_DIRECT)
        val concurrent = if (Build.VERSION.SDK_INT >= 30) runCatching {
            app.getSystemService(WifiManager::class.java)?.isStaApConcurrencySupported
        }.getOrNull() else null
        return "手机能力  AOA ${aoa.label()} · Wi-Fi 直连${direct.label()}\nWi-Fi 与热点并发${concurrent.label()}"
    }

    /** Called only by the debug page worker. No USB permission request, background service or network change. */
    fun watch(publish: (String, Boolean) -> Unit) {
        val capabilities = capabilities()
        val trace = CarUsbTrace()
        val start = SystemClock.elapsedRealtime()
        var previous = ""
        while (!Thread.currentThread().isInterrupted) {
            val elapsed = SystemClock.elapsedRealtime() - start
            val done = elapsed >= 60_000L
            val result = trace.sample((elapsed / 1000).toInt(), mode(), hasWiredPower())
            if (result != previous) publish("$result\n$capabilities", done)
            if (done) break
            previous = result
            SystemClock.sleep(350)
        }
    }
}
