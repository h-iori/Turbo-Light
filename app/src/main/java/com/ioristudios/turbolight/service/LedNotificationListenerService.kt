package com.ioristudios.turbolight.service

import android.app.AlarmManager
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import com.ioristudios.turbolight.data.SettingsRepository
import com.ioristudios.turbolight.lights.LedStateCoordinator
import com.ioristudios.turbolight.lights.MiuiLightsBinder
import java.util.concurrent.Executors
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
 * single-threaded FIFO dispatcher, uses AlarmManager duty-cycling + burst wake-locks,
 * respects Do Not Disturb (DND), and drives the camera ring LED without a permanent notification.
 */
class LedNotificationListenerService : NotificationListenerService() {

    @Volatile
    private var isStarting = false
    private var eventDispatcher: ExecutorCoroutineDispatcher? = null
    private var listenerScope: CoroutineScope? = null
    private var coordinator: LedStateCoordinator? = null
    private var delayedUnlockJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    @Volatile
    private var receiverRegistered = false

    private val actionRefresh: String by lazy { "$packageName.ACTION_LED_REFRESH" }
    private val actionAutoStop: String by lazy { "$packageName.ACTION_LED_AUTO_STOP" }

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
                NotificationManager.ACTION_INTERRUPTION_FILTER_CHANGED -> {
                    val dndActive = isDndCurrentlyActive()
                    Log.d(TAG, "DND changed dndActive=$dndActive")
                    scope.launch {
                        activeCoordinator.onDndStateChanged(dndActive)
                    }
                }
                actionRefresh -> {
                    scope.launch {
                        activeCoordinator.onRefreshTick()
                    }
                }
                actionAutoStop -> {
                    scope.launch {
                        activeCoordinator.onAutoStopTimeout()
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

    override fun onInterruptionFilterChanged(interruptionFilter: Int) {
        super.onInterruptionFilterChanged(interruptionFilter)
        val dndActive = interruptionFilter != INTERRUPTION_FILTER_ALL
        val activeCoordinator = coordinator ?: return
        val scope = listenerScope ?: return
        scope.launch {
            activeCoordinator.onDndStateChanged(dndActive)
        }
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
        if (coordinator != null || isStarting) return
        isStarting = true
        val dispatcher = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "TurboLight-Events").apply { isDaemon = true }
        }.asCoroutineDispatcher()
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val settingsRepo = SettingsRepository(applicationContext)
        val newCoordinator = LedStateCoordinator(
            scope = scope,
            hardware = MiuiLightsBinder,
            onAcquireBurstWakeLock = { durationMs -> acquireBurstWakeLock(durationMs) },
            onReleaseBurstWakeLock = { releaseBurstWakeLock() },
            onScheduleRefresh = { delayMs -> scheduleAlarm(actionRefresh, REQ_REFRESH, delayMs) },
            onCancelRefresh = { cancelAlarm(actionRefresh, REQ_REFRESH) },
            onScheduleAutoStop = { delayMs -> scheduleAlarm(actionAutoStop, REQ_AUTO_STOP, delayMs) },
            onCancelAutoStop = { cancelAlarm(actionAutoStop, REQ_AUTO_STOP) },
            isDeviceUnlocked = { isScreenActivelyOn() }
        )

        eventDispatcher = dispatcher
        listenerScope = scope
        registerSystemReceivers()

        scope.launch {
            try {
                val initial = settingsRepo.settingsFlow.first()
                newCoordinator.onSettingsChanged(initial)
                seedInitialDeviceStateSync(newCoordinator)
                coordinator = newCoordinator
                isStarting = false

                settingsRepo.settingsFlow.collect { updated ->
                    newCoordinator.onSettingsChanged(updated)
                }
            } catch (t: Throwable) {
                isStarting = false
                Log.e(TAG, "startCoordinatorIfNeeded failed", t)
            }
        }
    }

    private fun stopCoordinator() {
        isStarting = false
        delayedUnlockJob?.cancel()
        delayedUnlockJob = null
        cancelAlarm(actionRefresh, REQ_REFRESH)
        cancelAlarm(actionAutoStop, REQ_AUTO_STOP)
        if (receiverRegistered) {
            runCatching { unregisterReceiver(systemEventReceiver) }
            receiverRegistered = false
        }
        val activeCoordinator = coordinator
        val oldDispatcher = eventDispatcher
        coordinator = null
        eventDispatcher = null
        listenerScope?.cancel()
        listenerScope = null
        releaseBurstWakeLock()
        if (activeCoordinator != null) {
            Thread {
                kotlinx.coroutines.runBlocking {
                    runCatching { activeCoordinator.shutdown() }
                }
                oldDispatcher?.close()
            }.start()
        } else {
            oldDispatcher?.close()
        }
    }

    private fun registerSystemReceivers() {
        if (receiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_USER_PRESENT)
            addAction(Intent.ACTION_BATTERY_CHANGED)
            addAction(NotificationManager.ACTION_INTERRUPTION_FILTER_CHANGED)
            addAction(actionRefresh)
            addAction(actionAutoStop)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(systemEventReceiver, filter, RECEIVER_EXPORTED)
        } else {
            registerReceiver(systemEventReceiver, filter)
        }
        receiverRegistered = true
    }

    private suspend fun seedInitialDeviceStateSync(target: LedStateCoordinator) {
        val screenOn = isScreenActivelyOn()
        val dndActive = isDndCurrentlyActive()
        val stickyBattery = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = stickyBattery?.let { extractBatteryPercent(it) } ?: -1
        val charging = stickyBattery?.let { isBatteryCharging(it) } ?: false

        target.onDndStateChanged(dndActive)
        target.onScreenStateChanged(screenOn)
        if (level >= 0) {
            target.onBatteryStateChanged(level, charging)
        }
    }

    private fun scheduleAlarm(action: String, requestCode: Int, delayMs: Long) {
        val alarmManager = getSystemService(AlarmManager::class.java) ?: return
        val pending = buildAlarmPendingIntent(action, requestCode)
        val triggerAt = SystemClock.elapsedRealtime() + delayMs.coerceAtLeast(1000L)
        val canExact = Build.VERSION.SDK_INT < Build.VERSION_CODES.S || alarmManager.canScheduleExactAlarms()
        if (canExact) {
            alarmManager.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pending)
        } else {
            alarmManager.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pending)
        }
    }

    private fun cancelAlarm(action: String, requestCode: Int) {
        val alarmManager = getSystemService(AlarmManager::class.java) ?: return
        val pending = buildAlarmPendingIntent(action, requestCode)
        alarmManager.cancel(pending)
    }

    private fun buildAlarmPendingIntent(action: String, requestCode: Int): PendingIntent {
        val intent = Intent(action).setPackage(packageName)
        return PendingIntent.getBroadcast(
            this,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    @Synchronized
    private fun acquireBurstWakeLock(durationMs: Long) {
        if (wakeLock == null) {
            val pm = getSystemService(PowerManager::class.java) ?: return
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "TurboLight::BurstLock").apply {
                setReferenceCounted(false)
            }
        }
        wakeLock?.acquire(durationMs.coerceIn(100L, 2000L))
    }

    @Synchronized
    private fun releaseBurstWakeLock() {
        if (wakeLock?.isHeld == true) {
            runCatching { wakeLock?.release() }
        }
    }

    private fun isDndCurrentlyActive(): Boolean {
        val nm = getSystemService(NotificationManager::class.java) ?: return false
        return nm.currentInterruptionFilter != NotificationManager.INTERRUPTION_FILTER_ALL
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
        private const val REQ_REFRESH = 2001
        private const val REQ_AUTO_STOP = 2002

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
