package app.ft.iccoa

import android.annotation.SuppressLint
import android.bluetooth.*
import android.bluetooth.le.*
import android.os.Build
import android.os.ParcelUuid
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** Two SDK emulators only. No live access point or authentication response. */
@SuppressLint("MissingPermission")
class GattPeerTest {
    @Test fun serveBootstrap() {
        val args = InstrumentationRegistry.getArguments()
        val manual = args.getString("peer") == "manual"
        assumeTrue(Build.HARDWARE == "ranchu" && (manual || args.getString("peer") == "yes"))
        val wifi = args.getString("wifi")
        check(!manual || wifi == null)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val manager = context.getSystemService(BluetoothManager::class.java)
        val advertiser = requireNotNull(manager.adapter.bluetoothLeAdvertiser)
        val service = BluetoothGattService(UUID.fromString(IccoaEvidence.REPORTED_SERVICE),
            BluetoothGattService.SERVICE_TYPE_PRIMARY)
        val client = BluetoothGattCharacteristic(UUID.fromString("2abcc850-9935-4f8a-ba84-123456789101"),
            BluetoothGattCharacteristic.PROPERTY_WRITE, BluetoothGattCharacteristic.PERMISSION_WRITE)
        val server = BluetoothGattCharacteristic(UUID.fromString("2abcc850-9935-4f8a-ba84-123456789102"),
            BluetoothGattCharacteristic.PROPERTY_NOTIFY, BluetoothGattCharacteristic.PERMISSION_READ)
        check(service.addCharacteristic(client) && service.addCharacteristic(server))
        val sent = CompletableFuture<Int>()
        val ready = CompletableFuture<Int>()
        val started = CompletableFuture<Int>()
        val writes = LinkedBlockingQueue<String>()
        lateinit var peer: BluetoothGattServer
        peer = requireNotNull(manager.openGattServer(context, object : BluetoothGattServerCallback() {
            override fun onServiceAdded(status: Int, service: BluetoothGattService) {
                ready.complete(status)
            }

            override fun onCharacteristicWriteRequest(device: BluetoothDevice, requestId: Int,
                characteristic: BluetoothGattCharacteristic, preparedWrite: Boolean, responseNeeded: Boolean,
                offset: Int, value: ByteArray) {
                val mode = runCatching {
                    check(characteristic.uuid == client.uuid && offset == 0 && !preparedWrite)
                    val json = JSONObject(value.toString(Charsets.UTF_8))
                    if (!json.has("pinCodeOrAuthentication")) "quick"
                    else if (json.getString("pinCodeOrAuthentication").matches(Regex("[0-9]{6}"))) "normal"
                    else "malformed"
                }.getOrDefault("malformed")
                val prompt = wifi != null && mode == "quick"
                val status = if (prompt) BluetoothGatt.GATT_SUCCESS else BluetoothGatt.GATT_WRITE_NOT_PERMITTED
                if (responseNeeded) peer.sendResponse(device, requestId, status, 0, null)
                writes.add(mode)
                if (prompt && Build.VERSION.SDK_INT >= 33) {
                    // Test network only. Neither case should proceed to a live connection.
                    val ssid = if (wifi == "timeout") "G9_TEST_NO_AP" else "G9_TEST_AP"
                    val message = JSONObject().put("type", 1002).put("ssid", ssid)
                        .put("psk", "fixture-only").toString().toByteArray()
                    if (peer.notifyCharacteristicChanged(device, server, false, message) != BluetoothStatusCodes.SUCCESS) {
                        sent.complete(BluetoothGatt.GATT_FAILURE)
                    }
                }
            }

            override fun onNotificationSent(device: BluetoothDevice, status: Int) {
                sent.complete(status)
            }
        }))
        val callback = object : AdvertiseCallback() {
            override fun onStartSuccess(settingsInEffect: AdvertiseSettings) { started.complete(0) }
            override fun onStartFailure(errorCode: Int) { started.complete(errorCode) }
        }
        try {
            check(peer.addService(service))
            check(ready.get(10, TimeUnit.SECONDS) == BluetoothGatt.GATT_SUCCESS)
            val uuid = ParcelUuid.fromString(IccoaEvidence.ADVERTISED_SERVICE)
            val settings = AdvertiseSettings.Builder().setConnectable(true)
                .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY).build()
            val data = AdvertiseData.Builder().addServiceUuid(uuid)
                .addServiceData(uuid, "G9TEST".toByteArray()).build()
            advertiser.startAdvertising(settings, data, callback)
            check(started.get(8, TimeUnit.SECONDS) == 0)
            if (!manual) assertEquals("quick", writes.poll(50, TimeUnit.SECONDS))
            if (wifi != null) check(sent.get(8, TimeUnit.SECONDS) == BluetoothGatt.GATT_SUCCESS)
            else assertEquals("normal", writes.poll(if (manual) 90 else 15, TimeUnit.SECONDS))
            SystemClock.sleep(1800)
            check(writes.isEmpty())
        } finally {
            advertiser.stopAdvertising(callback)
            peer.close()
        }
    }
}
