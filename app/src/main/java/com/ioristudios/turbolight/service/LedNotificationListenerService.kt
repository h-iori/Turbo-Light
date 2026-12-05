package com.ioristudios.turbolight.service

import android.app.KeyguardManager
import android.app.Notification
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import com.ioristudios.turbolight.data.SettingsRepository
import com.ioristudios.turbolight.lights.LedStateCoordinator
import com.ioristudios.turbolight.lights.MiuiLightsBinder
import java.util.concurrent.Executors
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * System-bound NotificationListenerService that hosts [LedStateCoordinator] on a
 * single-threaded FIFO dispatcher, monitors screen/unlock/battery broadcasts,
 * and drives the camera ring LED without any foreground service notification.
 */
class LedNotificationListenerService : NotificationListenerService() {

    private var eventDispatcher: ExecutorCoroutineDispatcher? = null
    private var listenerScope: CoroutineScope? = null
    private var coordinator: LedStateCoordinator? = null
    private var delayedUnlockJob: Job? = null
    private var receiverRegistered = false

    private val systemEventReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val activeCoordinator = coordinator ?: return
            val scope = listenerScope ?: return
            when (intent.action) {
                Intent.ACTION_SCREEN_ON -> {
                    val activeScreenOn = isScreenActivelyOn()
                    Log.d(TAG, "ACTION_SCREEN_ON activeScreenOn=$activeScreenOn")
                    delayedUnlockJob?.cancel()
                    delayedUnlockJob = scope.launch {
                        activeCoordinator.onScreenStateChanged(activeScreenOn)
                        delay(400)
                        if (isScreenActivelyOn()) {
                            activeCoordinator.onDeviceUnlocked()
                            activeCoordinator.onScreenStateChanged(true)
                        }
                    }
                }
                Intent.ACTION_SCREEN_OFF -> {
                    Log.d(TAG, "ACTION_SCREEN_OFF")
                    delayedUnlockJob?.cancel()
                    scope.launch {
                        activeCoordinator.onScreenStateChanged(false)
                    }
                }
                Intent.ACTION_USER_PRESENT -> {
                    Log.d(TAG, "ACTION_USER_PRESENT")
                    delayedUnlockJob?.cancel()
                    scope.launch {
                        activeCoordinator.onDeviceUnlocked()
                        activeCoordinator.onScreenStateChanged(true)
                    }
                }
                Intent.ACTION_BATTERY_CHANGED -> {
                    val level = extractBatteryPercent(intent)
                    val charging = isBatteryCharging(intent)
                    if (level >= 0) {
                        scope.launch {
                            activeCoordinator.onBatteryStateChanged(level, charging)
                        }
                    }
                }
            }
        }
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        isConnected = true
        Log.i(TAG, "NotificationListenerService connected")
        startCoordinatorIfNeeded()
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        isConnected = false
        Log.w(TAG, "NotificationListenerService disconnected")
        stopCoordinator()
    }

    override fun onDestroy() {
        isConnected = false
        stopCoordinator()
        super.onDestroy()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        val item = sbn ?: return
        if (item.packageName == packageName) return
        val flags = item.notification.flags
        if ((flags and Notification.FLAG_GROUP_SUMMARY) != 0) return
        if ((flags and Notification.FLAG_ONGOING_EVENT) != 0) return

        val activeCoordinator = coordinator ?: return
        val scope = listenerScope ?: return
        Log.d(TAG, "onNotificationPosted pkg=${item.packageName} key=${item.key} cat=${item.notification.category}")
        val missedCall = isMissedCallNotification(item)
        scope.launch {
            if (missedCall) {
                activeCoordinator.onMissedCallPosted(item.key)
            } else {
                activeCoordinator.onNotificationPosted(item.key, item.packageName)
            }
        }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        val item = sbn ?: return
        val activeCoordinator = coordinator ?: return
        val scope = listenerScope ?: return
        Log.d(TAG, "onNotificationRemoved pkg=${item.packageName} key=${item.key}")
        scope.launch {
            activeCoordinator.onNotificationRemoved(item.key)
        }
    }

    private fun isMissedCallNotification(sbn: StatusBarNotification): Boolean {
        val notification = sbn.notification
        if (notification.category == Notification.CATEGORY_MISSED_CALL) {
            return true
        }
        if (sbn.packageName in DIALER_PACKAGES) {
            val channel = notification.channelId?.lowercase().orEmpty()
            val title = notification.extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.lowercase().orEmpty()
            if (channel.contains("missed") || title.contains("missed")) {
                return true
            }
        }
        return false
    }

    private fun startCoordinatorIfNeeded() {
        if (coordinator != null) return
        val dispatcher = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "TurboLight-Events").apply { isDaemon = true }
        }.asCoroutineDispatcher()
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val settingsRepo = SettingsRepository(applicationContext)
        val newCoordinator = LedStateCoordinator(
            scope = scope,
            hardware = MiuiLightsBinder,
            isDeviceUnlocked = { isScreenActivelyOn() }
        )

        eventDispatcher = dispatcher
        listenerScope = scope

        scope.launch {
            val initial = settingsRepo.settingsFlow.first()
            newCoordinator.onSettingsChanged(initial)
            seedInitialDeviceStateSync(newCoordinator)
            coordinator = newCoordinator
            registerSystemReceivers()

            settingsRepo.settingsFlow.collect { updated ->
                newCoordinator.onSettingsChanged(updated)
            }
        }
    }

    private fun stopCoordinator() {
        delayedUnlockJob?.cancel()
        delayedUnlockJob = null
        if (receiverRegistered) {
            runCatching { unregisterReceiver(systemEventReceiver) }
            receiverRegistered = false
        }
        val activeCoordinator = coordinator
        coordinator = null
        listenerScope?.cancel()
        listenerScope = null
        if (activeCoordinator != null) {
            Thread {
                kotlinx.coroutines.runBlocking {
                    runCatching { activeCoordinator.shutdown() }
                }
                eventDispatcher?.close()
                eventDispatcher = null
            }.start()
        } else {
            eventDispatcher?.close()
            eventDispatcher = null
        }
    }

    private fun registerSystemReceivers() {
        if (receiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_USER_PRESENT)
            addAction(Intent.ACTION_BATTERY_CHANGED)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(systemEventReceiver, filter, RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(systemEventReceiver, filter)
        }
        receiverRegistered = true
    }

    private suspend fun seedInitialDeviceStateSync(target: LedStateCoordinator) {
        val screenOn = isScreenActivelyOn()
        val stickyBattery = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = stickyBattery?.let { extractBatteryPercent(it) } ?: -1
        val charging = stickyBattery?.let { isBatteryCharging(it) } ?: false

        target.onScreenStateChanged(screenOn)
        if (level >= 0) {
            target.onBatteryStateChanged(level, charging)
        }
    }

    private fun isScreenActivelyOn(): Boolean {
        val pm = getSystemService(PowerManager::class.java)
        val km = getSystemService(KeyguardManager::class.java)
        val interactive = pm?.isInteractive ?: false
        val locked = km?.isKeyguardLocked ?: false
        return interactive && !locked
    }

    private fun extractBatteryPercent(intent: Intent): Int {
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
        if (level < 0 || scale <= 0) return -1
        return ((level * 100f) / scale).toInt().coerceIn(0, 100)
    }

    private fun isBatteryCharging(intent: Intent): Boolean {
        val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        val plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
        return plugged != 0 ||
            status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL
    }

    companion object {
        private const val TAG = "LedNotifListener"
        private val DIALER_PACKAGES = setOf(
            "com.google.android.dialer",
            "com.android.dialer",
            "com.android.contacts",
            "com.android.incallui",
            "com.miui.contacts",
            "com.android.server.telecom"
        )

        @Volatile
        var isConnected: Boolean = false
            private set

        fun ensureBound(context: Context) {
            if (isConnected) return
            val component = ComponentName(context, LedNotificationListenerService::class.java)
            runCatching {
                val pm = context.packageManager
                pm.setComponentEnabledSetting(
                    component,
                    PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                    PackageManager.DONT_KILL_APP
                )
                pm.setComponentEnabledSetting(
                    component,
                    PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                    PackageManager.DONT_KILL_APP
                )
                requestRebind(component)
                Log.i(TAG, "Requested NotificationListenerService component toggle + rebind")
            }.onFailure {
                Log.w(TAG, "ensureBound failed", it)
            }
        }
    }
}
