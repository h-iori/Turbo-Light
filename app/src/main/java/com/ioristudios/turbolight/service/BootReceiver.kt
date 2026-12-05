package com.ioristudios.turbolight.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Triggers NotificationListenerService rebind after device reboot or app update.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_LOCKED_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED -> {
                LedNotificationListenerService.ensureBound(context.applicationContext)
            }
        }
    }
}
