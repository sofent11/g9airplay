// Modified for CarBridge: retain only discovery fields needed for manual connection.
package app.ft.iccoa

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import app.ft.core.DiagLog

/** Snapshot of a nearby BLE peer observed during an ICCOA discovery scan. */
data class IccoaPeer(val address: String, val name: String, val rssi: Int, val connectable: Boolean,
                     val hint: Boolean, val lastSeenElapsedMs: Long)

/** Lifecycle states emitted by [IccoaDiscovery] to UI/diagnostics observers. */
enum class IccoaPhase { IDLE, SCANNING, SCAN_COMPLETE, BLUETOOTH_OFF, PERMISSION_REQUIRED, LOCATION_OFF, FAILED }

/** Immutable discovery state published to the [IccoaDiscovery] listener on the main thread. */
data class IccoaDiscoveryState(
    val phase: IccoaPhase = IccoaPhase.IDLE,
    val peers: List<IccoaPeer> = emptyList()
)

/** BLE discovery. Pairing belongs to IccoaSession. State lives on main. */
@SuppressLint("MissingPermission")
class IccoaDiscovery(private val context: Context, private val onState: (IccoaDiscoveryState) -> Unit) {
    private val main = Handler(Looper.getMainLooper())
    private val adapter get() = context.getSystemService(BluetoothManager::class.java)?.adapter
    private var state = IccoaDiscoveryState()
    private var scanner: BluetoothLeScanner? = null
    private var callback: ScanCallback? = null
    private val peers = LinkedHashMap<String, IccoaPeer>()
    // Monotonic token used to discard late BLE callbacks from superseded runs.
    private var generation = 0
    private var lastPublish = 0L
    private val scanTimeout = Runnable { finishScan() }
    /**
     * Resets prior discovery state, validates runtime prerequisites (permissions, Bluetooth, and
     * legacy location setting), and starts a 60-second unfiltered low-latency BLE scan.
     */
    fun start() {
        generation++
        endScan()
        peers.clear()
        state = IccoaDiscoveryState()
        lastPublish = 0L
        val permissions = if (Build.VERSION.SDK_INT >= 31) listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
            else listOf(Manifest.permission.ACCESS_FINE_LOCATION)
        if (permissions.any { context.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }) {
            publish(IccoaPhase.PERMISSION_REQUIRED)
            DiagLog.w(TAG, "Cannot start BLE discovery scan: missing Bluetooth/Nearby devices permission (or Location on Android 10/11) | sdk=${Build.VERSION.SDK_INT}")
            return
        }
        if (runCatching { adapter?.isEnabled }.getOrDefault(false) != true) {
            publish(IccoaPhase.BLUETOOTH_OFF)
            return
        }
        if (Build.VERSION.SDK_INT < 31 && context.getSystemService(LocationManager::class.java)?.isLocationEnabled != true) {
            publish(IccoaPhase.LOCATION_OFF)
            return
        }
        val token = generation
        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) { main.post { if (token == generation && callback === this) record(result) } }
            override fun onBatchScanResults(results: MutableList<ScanResult>) { main.post { if (token == generation && callback === this) results.forEach(::record) } }
            override fun onScanFailed(errorCode: Int) { main.post {
                if (token != generation || callback !== this) return@post
                endScan()
                DiagLog.w(TAG, "BLE discovery scan failed (${scanErrorDesc(errorCode)}); stopping scan | errorCode=$errorCode")
                publish(IccoaPhase.FAILED)
            } }
        }
        callback = cb
        runCatching {
            scanner = adapter?.bluetoothLeScanner ?: error("No BLE scanner")
            val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).setReportDelay(0).build()
            publish(IccoaPhase.SCANNING)
            DiagLog.i(TAG, "Starting 60s unfiltered BLE evidence scan (no ICCOA session established; manifest neverForLocation may filter some beacons) | durationMs=60000 phone=${Build.MODEL} build=${Build.DISPLAY}")
            scanner!!.startScan(null, settings, cb)
            main.postDelayed(scanTimeout, 60_000)
        }.onFailure {
            endScan()
            DiagLog.w(TAG, "Cannot start BLE discovery scan | error=${it.javaClass.simpleName} msg=${it.message}")
            publish(if (it is SecurityException) IccoaPhase.PERMISSION_REQUIRED else IccoaPhase.FAILED)
        }
    }

    private fun record(result: ScanResult) {
        runCatching {
            val address = result.device.address
            val now = SystemClock.elapsedRealtime()
            // Batch delivery can be delayed. Freshness starts at radio observation,
            // not when a queued callback happens to reach the main looper.
            val observedAt = result.timestampNanos / 1_000_000L
            val old = peers[address]
            // Reject invalid timestamps or out-of-order packets older than the latest observation.
            if (observedAt <= 0L || observedAt > now ||
                (old != null && observedAt < old.lastSeenElapsedMs)) return
            if (address !in peers && peers.size >= 128) return
            val record = result.scanRecord
            val name = record?.deviceName ?: result.device.name.orEmpty()
            val services = record?.serviceUuids.orEmpty().map { it.toString() }
            val hint = IccoaEvidence.hint(name, services + record?.serviceData.orEmpty().keys.map { it.toString() })
            peers[address] = IccoaPeer(address, name.ifBlank { old?.name.orEmpty() }, result.rssi,
                result.isConnectable, hint || old?.hint == true, observedAt)
            // Publish new peers immediately; throttle RSSI-only refreshes to once per second.
            if (old == null || now - lastPublish >= 1_000) {
                lastPublish = now
                publish()
            }
        }.onFailure {
            if (it is SecurityException) {
                endScan()
                publish(IccoaPhase.PERMISSION_REQUIRED)
            }
            DiagLog.w(TAG, "Failed to read BLE advertisement | error=${it.javaClass.simpleName} msg=${it.message}")
        }
    }

    private fun finishScan() {
        if (state.phase != IccoaPhase.SCANNING) return
        endScan()
        DiagLog.i(TAG, "BLE discovery scan completed | devices=${peers.size} iccoaHints=${peers.values.count { it.hint }}")
        publish(IccoaPhase.SCAN_COMPLETE)
    }

    private fun publish(phase: IccoaPhase = state.phase) {
        // Rank likely ICCOA candidates first, then sort by strongest signal strength.
        state = state.copy(phase = phase, peers = peers.values.sortedWith(compareByDescending<IccoaPeer> { it.hint }.thenByDescending { it.rssi }))
        onState(state)
    }

    private fun endScan() {
        main.removeCallbacks(scanTimeout)
        val old = callback
        callback = null
        if (old != null) runCatching { scanner?.stopScan(old) }
        scanner = null
    }

    fun stop() {
        generation++
        endScan()
        if (state.phase == IccoaPhase.SCANNING) {
            publish(IccoaPhase.SCAN_COMPLETE)
        }
    }

    companion object {
        private const val TAG = "ICCOA"
        private fun scanErrorDesc(code: Int): String = when (code) {
            ScanCallback.SCAN_FAILED_ALREADY_STARTED -> "already started"
            ScanCallback.SCAN_FAILED_APPLICATION_REGISTRATION_FAILED -> "app registration failed"
            ScanCallback.SCAN_FAILED_INTERNAL_ERROR -> "internal error"
            ScanCallback.SCAN_FAILED_FEATURE_UNSUPPORTED -> "feature unsupported"
            5 -> "out of hardware resources"
            6 -> "scanning too frequently"
            else -> "Android error"
        }
    }
}
