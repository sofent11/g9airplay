package dev.carbridge.rx

import com.shilapi.xcertplay.network.CarPlayVpnService

/** Expose the actual VPN builder only to debug instrumentation on a disposable emulator. */
fun CarPlayVpnService.openTestTunnel() = usbTunnel("fe80::2")
