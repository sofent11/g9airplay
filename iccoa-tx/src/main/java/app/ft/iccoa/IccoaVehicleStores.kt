// Modified for CarBridge: standalone single-profile Android sender.
package app.ft.iccoa

import android.bluetooth.BluetoothAdapter
import android.content.Context

/** Pairing and touch calibration belong to vehicles; the phone's ICCOA client identity stays global. */
object IccoaVehicleStores {
    /**
     * Resolves the SharedPreferences store name for [base] scoped to [vehicleProfileId].
     * Legacy profiles keep the unprefixed [base] name; UUID profiles append `-$vehicleProfileId`.
     */
    internal fun name(base: String, vehicleProfileId: String): String {
        require(vehicleProfileId == "legacy" || runCatching {
            java.util.UUID.fromString(vehicleProfileId).toString() == vehicleProfileId
        }.getOrDefault(false))
        return if (vehicleProfileId == "legacy") base else "$base-$vehicleProfileId"
    }

    private fun remembered(context: Context, profile: String) =
        context.getSharedPreferences(name("iccoa-remembered-car", profile), Context.MODE_PRIVATE)

    /** A connection hint only. A match never replaces the verified OEM key. */
    fun rememberedAddress(context: Context, profile: String = "legacy"): String? =
        remembered(context, profile).getString("address", null)?.takeIf(BluetoothAdapter::checkBluetoothAddress)

    internal fun remember(context: Context, profile: String, address: String): Boolean =
        BluetoothAdapter.checkBluetoothAddress(address) && (rememberedAddress(context, profile) == address ||
            remembered(context, profile).edit().putString("address", address).commit())

    /** A damaged key must remain visible for explicit owner reset even if the address is lost. */
    fun hasPairing(context: Context): Boolean =
        rememberedAddress(context) != null || IccoaTrustedCarKey(context).hasEntry

    /** Clears all vehicle-scoped pairing, reconnect, and touch calibration preferences for [vehicleProfileId]. */
    fun clear(context: Context, vehicleProfileId: String) {
        listOf("iccoa-remembered-car", "iccoa-trusted-quick-v1", "iccoa-trusted-reconnect-v1", "ft-iccoa-touch")
            .forEach { base -> context.getSharedPreferences(name(base, vehicleProfileId), Context.MODE_PRIVATE)
                .edit().clear().apply() }
    }
}
