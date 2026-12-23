package dev.carbridge

import app.ft.iccoa.IccoaCloseReason

/** One user-initiated trip. Only a verified car, or its saved QUICK target, may reconnect. */
internal class ReconnectPolicy {
    data class Next(val quick: Boolean, val delaySeconds: Int)
    private enum class Phase { PIN, QUICK, VERIFIED }
    private var phase = Phase.PIN
    var retries = 0
        private set
    val limit get() = delays.size
    val exhausted get() = retries == limit && phase != Phase.PIN

    fun begin(quick: Boolean) { phase = if (quick) Phase.QUICK else Phase.PIN }
    fun pinRequired() { phase = Phase.PIN }
    fun verified(remembered: Boolean) { phase = if (remembered) Phase.VERIFIED else Phase.PIN }

    fun next(cause: IccoaCloseReason, enabled: Boolean, playingMillis: Long): Next? {
        if (cause == IccoaCloseReason.NORMAL_REQUIRED && phase == Phase.QUICK) {
            // A fresh NORMAL attempt asks the driver for the current code. Never repeat a PIN.
            phase = Phase.PIN
            return Next(quick = false, delaySeconds = 1)
        }
        if (!enabled || phase == Phase.PIN || cause != IccoaCloseReason.TRANSPORT_FAILURE) return null
        // Briefly flapping links must not reset the budget on each PLAY.
        if (phase == Phase.VERIFIED && playingMillis >= 60_000) retries = 0
        val seconds = delays.getOrNull(retries) ?: return null
        retries++
        return Next(quick = true, delaySeconds = seconds)
    }

    private companion object {
        val delays = intArrayOf(2, 5, 10, 20, 30)
    }
}
