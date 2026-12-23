package app.ft.iccoa

import android.net.Network
import java.io.DataInputStream

// Debug builds only. The app's instrumentation uses the same media listener as the module tests.
fun CarLinkSender.openLoopback(network: Network) = openMedia(network, "127.0.0.1")
fun DataInputStream.rtspHeader(): Triple<String, String, String> =
    IccoaRtsp.read(this).let { Triple(it.first, requireNotNull(it.headers["cseq"]), it.body) }

/** Instrumentation only. Seed an empty SDK emulator with an inert marker. No matching signing key exists. */
fun rememberEmulatorPeer(context: android.content.Context, address: String) {
    check(android.os.Build.HARDWARE == "ranchu" && !IccoaVehicleStores.hasPairing(context))
    val id = IccoaClientProfile.load(context).id
    check(IccoaTrustedCarKey(context).saveIfAbsent(id, IccoaQuickTrustPolicy.PRIMARY_TRUST_SCOPE,
        ByteArray(64) { it.toByte() }))
    check(IccoaVehicleStores.remember(context, "legacy", address))
}

/** Two SDK emulators connected to the emulator's virtual access point. */
fun CarLinkSender.openTestVehicle(network: Network, peer: String) {
    check(android.os.Build.HARDWARE == "ranchu" && peer.startsWith("10.0.2.") &&
        peer.substringAfterLast('.').toInt() in 16..254)
    openMedia(network, peer)
}
