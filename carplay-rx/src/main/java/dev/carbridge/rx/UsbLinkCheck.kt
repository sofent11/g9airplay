package dev.carbridge.rx

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import androidx.annotation.WorkerThread
import com.shilapi.xcertplay.transport.IphoneCarPlayConfiguration
import com.shilapi.xcertplay.transport.IphoneUsbException
import com.shilapi.xcertplay.transport.IphoneUsbHost
import com.shilapi.xcertplay.transport.IphoneUsbMatcher
import com.shilapi.xcertplay.transport.NcmFunctionDiscovery
import java.io.Closeable
import java.util.concurrent.TimeoutException

/** Inspect one enumeration only. No mode switch, interface claim, pairing, VPN or signing. */
object UsbLinkCheck {
    private const val NO_HOST = "系统未提供 USB 主机功能，请检查手机是否支持并开启 OTG"
    private const val CHANGED = "授权期间 USB 设备已断开或变化，请重新检测"

    internal fun deviceIssue(count: Int, hostSupported: Boolean): String? = when {
        count > 1 -> "检测到多台 Apple USB 设备，请只连接一台 iPhone"
        count == 1 -> null
        !hostSupported -> NO_HOST
        else -> "未检测到 Apple USB 设备。请解锁 iPhone，检查数据线，并让 Android 手机作为 USB 主机。"
    }

    internal fun connectionIssue(context: Context): String? {
        val manager = context.getSystemService(UsbManager::class.java) ?: return NO_HOST
        val host = IphoneUsbHost(context, manager, IphoneUsbMatcher.appleVendor())
        return deviceIssue(host.discover().size, context.packageManager.hasSystemFeature(PackageManager.FEATURE_USB_HOST))
    }

    // Use the same mux descriptor as the receiver, even before iOS switches on CarPlay/NCM.
    private fun IphoneUsbHost.singlePhone(): UsbDevice? = discover().singleOrNull()?.takeIf { device ->
        (0 until device.configurationCount).any {
            IphoneCarPlayConfiguration.usbMuxInterface(device.getConfiguration(it)) != null
        }
    }

    /** Short-lived enumeration token. Never persist it or include it in diagnostics. */
    fun currentPhone(context: Context): String? {
        val manager = context.getSystemService(UsbManager::class.java) ?: return null
        return try {
            IphoneUsbHost(context, manager, IphoneUsbMatcher.appleVendor()).singlePhone()?.deviceName
        } catch (_: SecurityException) {
            null
        }
    }

    /** An exported USB activity must confirm the actual device and Android grant, not rely on extras. */
    fun authorizedAttachment(context: Context, intent: Intent): Boolean {
        val manager = context.getSystemService(UsbManager::class.java) ?: return false
        val host = IphoneUsbHost(context, manager, IphoneUsbMatcher.appleVendor())
        val attached = host.parseAttachedDevice(intent) ?: return false
        val actual = host.singlePhone() ?: return false
        return actual.deviceName == attached.deviceName && actual.productId == attached.productId &&
            manager.hasPermission(actual)
    }

    /** Events are hints only. Callers resolve the current device from UsbManager after each event. */
    fun watch(context: Context, changed: () -> Unit): Closeable? {
        val manager = context.getSystemService(UsbManager::class.java) ?: return null
        val host = IphoneUsbHost(context, manager, IphoneUsbMatcher.appleVendor())
        val attach = host.registerAttachReceiver { changed() }
        val detach = try {
            host.registerDetachReceiver { changed() }
        } catch (error: RuntimeException) {
            attach.close()
            throw error
        }
        return Closeable { attach.close(); detach.close() }
    }

    @WorkerThread
    fun inspect(context: Context): String {
        val manager = context.getSystemService(UsbManager::class.java) ?: return NO_HOST
        val host = IphoneUsbHost(context, manager, IphoneUsbMatcher.appleVendor())
        val devices = host.discover()
        deviceIssue(devices.size, context.packageManager.hasSystemFeature(PackageManager.FEATURE_USB_HOST))?.let { return it }
        val device = devices.single()
        fun sameDevice() = host.discover().singleOrNull() == device
        try {
            host.awaitPermission(device)
            if (!sameDevice()) return CHANGED
            val opened = manager.openDevice(device) ?: return "已获 USB 授权，但无法打开设备。请关闭其他投屏应用并重新连接。"
            try {
                if (opened.rawDescriptors?.isNotEmpty() != true) return "已打开 USB 设备，但读取描述符失败，请检查数据线"
            } finally {
                opened.close()
            }
            if (!sameDevice()) return CHANGED
        } catch (_: IphoneUsbException.PermissionDenied) {
            return if (sameDevice()) "已识别 Apple USB 设备，未获访问权限，请再次检测并允许访问" else CHANGED
        } catch (_: TimeoutException) {
            return "等待 USB 访问授权超时，请重新检测"
        } catch (_: SecurityException) {
            return "系统未允许 USB 访问，请检查权限后重新检测"
        }
        val config = IphoneCarPlayConfiguration.find(device)
        val mux = config?.let(IphoneCarPlayConfiguration::usbMuxInterface)
            ?.let(IphoneCarPlayConfiguration::usbMuxEndpoints)
        val ncm = config?.let(NcmFunctionDiscovery::find)
        val detail = when {
            config == null -> "当前没有同时提供 USBMUX 与 NCM 的配置，正式连接时可能需要重新枚举。"
            mux == null || ncm == null -> "当前 USBMUX 或 NCM 数据端点不完整，请重新连接并检查其他投屏应用。"
            !IphoneCarPlayConfiguration.isCarPlayMode(config) ->
                "已发现 USBMUX 和 NCM，正式连接时仍可能切换 USB 模式并再次请求授权。"
            else -> "当前配置包含 USBMUX、NCM 和 Apple Ethernet。"
        }
        return "USB 数据连接可用，已获访问权限。\n$detail"
    }
}
