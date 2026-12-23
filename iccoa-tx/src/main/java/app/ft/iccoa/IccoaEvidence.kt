// Modified for CarBridge: no capture of raw advertisements or receiver tokens.
package app.ft.iccoa

/** Observations only: an advertised UUID or name does not establish protocol compatibility. */
object IccoaEvidence {
    // Receiver APK analysis, unconfirmed on Toyota:
    // https://github.com/PiggyBackBayonet/MiAuto/blob/main/docs/APK_ANALYSIS_ZHL-v1.5.3.md
    /** ICCOA GATT/service UUID reported in third-party receiver APK analyses. */
    const val REPORTED_SERVICE = "2abcc850-9935-4f8a-ba84-123456789100"

    /** 16-bit base-expanded BLE service UUID advertised by ICCOA/Carlink receivers. */
    const val ADVERTISED_SERVICE = "0000fcfb-0000-1000-8000-00805f9b34fb"

    /**
     * Returns `true` if the advertised BLE [services] or device [name] match known ICCOA/Carlink
     * discovery heuristics.
     */
    fun hint(name: String?, services: Collection<String>): Boolean =
        services.any { it.equals(REPORTED_SERVICE, ignoreCase = true) || it.equals(ADVERTISED_SERVICE, ignoreCase = true) } ||
            name?.let { it.contains("iccoa", ignoreCase = true) || it.contains("carlink", ignoreCase = true) } == true
}
