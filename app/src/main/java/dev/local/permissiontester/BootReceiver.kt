package dev.local.permissiontester

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action == Intent.ACTION_BOOT_COMPLETED || action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            // Android 15+ disallows starting dataSync services at boot.
            if (Build.VERSION.SDK_INT >= 35 && action == Intent.ACTION_BOOT_COMPLETED) return
            if (PairingStore.load(context)?.pairing?.permanent == true) {
                try {
                    SyncService.start(context)
                } catch (_: IllegalStateException) {
                    // Background start denied. The owner can resume from MainActivity.
                }
            }
        }
    }
}
