// CarBridge (2026-12-19): wait on the session worker and check Android's actual USB permission.
package com.shilapi.xcertplay.transport

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import androidx.annotation.WorkerThread
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

internal object UsbPermissionBroadcast {
    /** An immutable PendingIntent ignores fill-in extras. Treat delivery only as a prompt
     * to recheck the permission on the original USB device. A fresh action isolates late
     * replies from a cancelled request or a device that has since re-enumerated. */
    @WorkerThread
    fun awaitGrant(context: Context, hasPermission: () -> Boolean, request: (PendingIntent) -> Unit): Boolean {
        if (hasPermission()) return true
        val action = "${context.packageName}.IPHONE_USB_PERMISSION.${UUID.randomUUID()}"
        val response = CompletableFuture<Unit>()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action == action) response.complete(Unit)
            }
        }
        val filter = IntentFilter(action)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            context.registerReceiver(receiver, filter, "${context.packageName}.USB_PERMISSION_RESULT", null)
        }
        try {
            val reply = PendingIntent.getBroadcast(context, 0, Intent(action).setPackage(context.packageName),
                PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_IMMUTABLE)
            try {
                request(reply)
                response.get(120, TimeUnit.SECONDS)
                return hasPermission()
            } finally {
                reply.cancel()
            }
        } finally {
            context.unregisterReceiver(receiver)
        }
    }
}
