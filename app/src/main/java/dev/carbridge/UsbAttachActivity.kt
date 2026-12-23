package dev.carbridge

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import dev.carbridge.rx.UsbLinkCheck

/** Android routes a user-approved USB attach to an activity, even with no running process. */
class UsbAttachActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            if (savedInstanceState != null || !enabled(this) || AuthenticationImport.hasPhoneSession() ||
                AuthenticationImport.importing || !UsbLinkCheck.authorizedAttachment(this, intent)) return
            // Reuse the dashboard's saved-car, permission and launch checks. Never forward caller extras.
            startActivity(Intent.makeMainActivity(ComponentName(this, MainActivity::class.java))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP))
        } finally {
            finish()
        }
    }

    companion object {
        // The component setting also removes CarBridge from Android's USB chooser when switched off.
        fun enabled(context: Context): Boolean =
            context.packageManager.getComponentEnabledSetting(ComponentName(context, UsbAttachActivity::class.java)) !=
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED

        fun setEnabled(context: Context, enabled: Boolean) {
            val state = if (enabled) PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
                else PackageManager.COMPONENT_ENABLED_STATE_DISABLED
            context.packageManager.setComponentEnabledSetting(ComponentName(context, UsbAttachActivity::class.java),
                state, PackageManager.DONT_KILL_APP)
        }
    }
}
