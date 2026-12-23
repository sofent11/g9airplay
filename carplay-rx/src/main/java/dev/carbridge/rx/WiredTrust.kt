package dev.carbridge.rx

import com.shilapi.xcertplay.transport.BlockingDuplexByteStream
import com.shilapi.xcertplay.transport.LockdownCarKitClient
import com.shilapi.xcertplay.transport.LockdownPairRecord
import com.shilapi.xcertplay.transport.LockdownSessionIdentity

internal enum class WiredTrust(val label: String) {
    CHECKING("正在核验已保存的 iPhone 配对"),
    PAIRING("请解锁 iPhone，按提示点“信任”"),
    RENEWING("iPhone 已不再认可原配对，请解锁并重新确认信任"),
    SAVED("已加密保存 iPhone 配对"),
    RENEWED("已更新 iPhone 配对"),
    REUSED("已复用 iPhone 配对"),
    TEMPORARY("仅本次有效，未能加密保存 iPhone 配对"),
}

/** Never replace a working host on USB, TLS, timeout, cancellation or locked-device errors. */
internal fun openWiredCarKit(
    saved: LockdownSessionIdentity?,
    pair: () -> LockdownPairRecord,
    connect: (LockdownSessionIdentity) -> BlockingDuplexByteStream,
    remember: (LockdownPairRecord) -> Unit,
    status: (WiredTrust) -> Unit,
): BlockingDuplexByteStream {
    if (saved != null) {
        status(WiredTrust.CHECKING)
        val stream = try {
            connect(saved)
        } catch (_: LockdownCarKitClient.PairingRejected) {
            null
        }
        if (stream != null) {
            status(WiredTrust.REUSED)
            return stream
        }
    }

    // A new Pair requires iOS consent. A second refusal propagates without looping.
    status(if (saved == null) WiredTrust.PAIRING else WiredTrust.RENEWING)
    val record = pair()
    val stream = connect(record)
    val result = try {
        remember(record)
        if (saved == null) WiredTrust.SAVED else WiredTrust.RENEWED
    } catch (_: Exception) {
        // Keep the authenticated stream usable, even if storage fails. No plaintext fallback.
        WiredTrust.TEMPORARY
    }
    status(result)
    return stream
}
