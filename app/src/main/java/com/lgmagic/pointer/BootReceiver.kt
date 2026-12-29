package com.lgmagic.pointer

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action == Intent.ACTION_BOOT_COMPLETED ||
            action == Intent.ACTION_MY_PACKAGE_REPLACED ||
            action == "android.intent.action.QUICKBOOT_POWERON" ||
            action == "com.htc.intent.action.QUICKBOOT_POWERON"
        ) {
            val settings = PreferencesManager(context).load()
            if (settings.autoStartOnBoot) {
                Log.i(TAG, "Starting MagicPointerService on $action")
                try {
                    MagicPointerService.start(context)
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to start MagicPointerService on $action", e)
                }
            }
        }
    }

    companion object {
        private const val TAG = "BootReceiver"
    }
}
