package dev.carbridge

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build

@Suppress("DEPRECATION")
internal fun emulatorWifi(context: Context, peer: String): Network {
    check(Build.HARDWARE == "ranchu" && peer.matches(Regex("10[.]0[.]2[.][0-9]{2,3}")) &&
        peer.substringAfterLast('.').toInt() in 16..254)
    val manager = context.getSystemService(ConnectivityManager::class.java)
    return manager.allNetworks.first {
        manager.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true &&
            manager.getLinkProperties(it)?.interfaceName == "wlan0"
    }
}
