package dev.carbridge.rx

import com.shilapi.xcertplay.airplay.AirPlayAuthStep
import com.shilapi.xcertplay.mfi.Iap2MfiAuthenticationClient.Step
import com.shilapi.xcertplay.mfi.Iap2MfiAuthenticationException
import com.shilapi.xcertplay.mfi.Iap2MfiAuthenticationException.Reason
import com.shilapi.xcertplay.transport.*
import java.util.concurrent.TimeoutException

/** Only fixed labels reach the UI or a copied report. Never forward peer data or exception messages. */
internal fun Step.label() = when (this) {
    Step.CERTIFICATE_SENT -> "已发送配件证书，等待 iPhone 响应"
    Step.SIGNING -> "收到 iPhone 认证请求，正在本机签名"
    Step.RESPONSE_SENT -> "已发送签名，等待 iPhone 确认"
}

internal fun Iap2WiredControlStage.label() = when (this) {
    Iap2WiredControlStage.IDENTIFIED -> "iPhone 已接受配件描述，等待 iAP2 认证请求"
    Iap2WiredControlStage.AUTHENTICATED -> "iPhone 已接受 iAP2 配件认证"
    Iap2WiredControlStage.SUBSCRIBED -> "等待 iPhone 通知 CarPlay 可用"
    Iap2WiredControlStage.CARPLAY_START_SENT -> "已请求启动 CarPlay，等待 iPhone 连接"
}

internal fun AirPlayAuthStep.label() = when (this) {
    AirPlayAuthStep.REQUESTED -> "收到 AirPlay 配件认证请求"
    AirPlayAuthStep.RESPONSE_READY -> "AirPlay 认证应答已生成，等待会话启动"
    AirPlayAuthStep.UNAVAILABLE -> "无法处理 AirPlay 认证请求"
    AirPlayAuthStep.FAILED -> "生成 AirPlay 认证应答失败，请检查认证资源"
}

internal fun Iap2WiredControlResult.endReason(last: String): String = when (terminal) {
    Iap2WiredControlTerminal.CHANNEL_CLOSED -> "$last · iPhone 控制通道已关闭"
    Iap2WiredControlTerminal.TIMED_OUT -> if (stage == Iap2WiredControlStage.SUBSCRIBED)
        "iAP2 认证已通过，等待 CarPlay 可用通知超时。请检查 iPhone 的 CarPlay 设置。"
    else "$last · iAP2 控制通道超时"
}

internal fun wiredFailure(last: String, error: Exception): String = when (error) {
    is WiredPairings.Unavailable -> "无法读取 iPhone 配对。请解锁本机重试，仍失败可在调试页忘记 iPhone 配对"
    is LockdownCarKitClient.PairingRejected -> "iPhone 未接受新配对，请解锁 iPhone 后重新连接"
    is IphoneUsbException.PermissionDenied -> "未获 iPhone USB 访问授权，请重连后允许访问"
    is IphoneUsbException.DeviceUnavailable -> "$last · USB 设备不可用，请重新连接"
    is IphoneUsbException.Protocol -> "$last · USB 协议错误，请检查连接"
    is LockdownPairingException.UserDeniedPairing -> "iPhone 已拒绝配对，请重新连接并确认信任"
    is LockdownPairingException.PasswordProtected -> "iPhone 已锁定，请解锁后重新连接"
    is LockdownPairingException.TimedOut -> "$last · USB 配对超时，请解锁 iPhone 后重试"
    is LockdownPairingException.RemoteError -> when (error.code) {
        "PasswordProtected", "DeviceLocked" -> "iPhone 已锁定，请解锁后重新连接"
        else -> "$last · iPhone 拒绝了配对请求，请解锁后重试"
    }
    is LockdownPairingException.Cancelled -> "已取消 iPhone 配对"
    is LockdownPairingException -> "iPhone 配对失败，请检查信任提示后重连"
    is Iap2IdentificationException.Rejected -> "iPhone 拒绝了 iAP2 配件描述，尚未开始配件认证"
    is Iap2IdentificationException -> "iAP2 配件描述响应异常，尚未开始配件认证"
    is Iap2MfiAuthenticationException -> when (error.reason) {
        Reason.REJECTED -> "iPhone 明确拒绝了 iAP2 配件认证，请核对已导入的认证资源"
        Reason.SIGNING -> "本机认证签名失败，请重新导入认证资源并运行自检"
        Reason.CLOSED -> "$last · 配件认证期间控制通道关闭"
        Reason.TIMEOUT -> "$last · 配件认证超时，未收到确认"
        Reason.PROTOCOL -> "$last · 配件认证消息不兼容"
    }
    is IphoneUsbException.TimedOut, is TimeoutException -> "$last · 超时"
    is SecurityException -> "$last · 系统未授予访问权限"
    else -> "$last · ${error.javaClass.simpleName}"
}
