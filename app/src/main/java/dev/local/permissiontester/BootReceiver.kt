package dev.local.permissiontester

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action == Intent.ACTION_BOOT_COMPLETED ||
            action == Intent.ACTION_MY_PACKAGE_REPLACED ||
            action == ACTION_RESTART_SYNC
        ) {
            if (PairingStore.load(context) != null) {
                SyncJobService.schedule(context)
                SyncService.start(context)
            }
        }
    }

    companion object {
        const val ACTION_RESTART_SYNC = "dev.local.permissiontester.action.RESTART_SYNC"
    }
}
