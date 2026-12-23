package dev.carbridge

/** One launch per physical attachment. All calls run on the bridge's main thread. */
internal class UsbAutoConnect {
    private var node: String? = null
    private var attempted = false
    val detected get() = node != null
    val handled get() = detected && attempted

    // Re-enumeration during USB mode changes belongs to the current attempt. A fresh
    // plug after projection or a manual stop can be used as soon as the old session ends.
    fun observe(current: String?, negotiating: Boolean): Boolean {
        val changed = node != current
        if (changed) {
            node = current
            attempted = false
        }
        if (negotiating) attempted = true
        return changed
    }

    fun candidate(enabled: Boolean, playing: Boolean, standby: Boolean, busy: Boolean): String? =
        node?.takeIf { enabled && playing && standby && !busy && !attempted }

    fun reset() {
        node = null
        attempted = false
    }
}
