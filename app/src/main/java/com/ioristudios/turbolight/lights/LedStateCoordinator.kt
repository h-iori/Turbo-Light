package com.ioristudios.turbolight.lights

import android.util.Log
import com.ioristudios.turbolight.data.LedSettings
import com.ioristudios.turbolight.data.LightingBehavior
import kotlin.coroutines.coroutineContext
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

enum class ActiveLedMode {
    NONE,
    MISSED_CALL,
    NOTIFICATION,
    LOW_BATTERY
}

/**
 * Coordinates priority arbitration and lifecycle across:
 * 1. Missed Call (White, highest priority)
 * 2. Notification (User-selected apps & color)
 * 3. Low-Battery (Steady Red, lowest priority)
 */
class LedStateCoordinator(
    private val scope: CoroutineScope,
    private val hardware: LedHardwareController,
    private val isDeviceUnlocked: () -> Boolean = { false }
) {
    private val mutex = Mutex()
    private val hardwareMutex = Mutex()

    private var settings = LedSettings()
    private var isScreenOn = false
    private var batteryLevel = -1
    private var isCharging = false

    private val activeUnseenMissedCallKeys = mutableSetOf<String>()
    private val activeUnseenNotificationKeys = mutableSetOf<String>()

    private var alertJob: Job? = null
    private var activeAlertType: ActiveLedMode = ActiveLedMode.NONE
    private var lowBatteryJob: Job? = null
    private var lowBatteryAppliedBrightness: Float = -1f
    private var lowBatteryAppliedScreenOn: Boolean = false

    private val _activeMode = MutableStateFlow(ActiveLedMode.NONE)
    val activeMode: StateFlow<ActiveLedMode> = _activeMode.asStateFlow()

    suspend fun onSettingsChanged(newSettings: LedSettings) {
        var shouldTurnOff = false
        mutex.withLock {
            val oldSettings = settings
            settings = newSettings

            if (!settings.notificationLightEnabled) {
                activeUnseenMissedCallKeys.clear()
                activeUnseenNotificationKeys.clear()
                cancelAlertLocked()
            } else if (alertJob?.isActive == true) {
                val alertSettingsChanged =
                    oldSettings.masterColorArgb != newSettings.masterColorArgb ||
                    oldSettings.masterBrightness != newSettings.masterBrightness ||
                    oldSettings.lightingBehavior != newSettings.lightingBehavior ||
                    oldSettings.blinkSpeedMs != newSettings.blinkSpeedMs ||
                    oldSettings.screenOnEnabled != newSettings.screenOnEnabled ||
                    oldSettings.repeatUntilSeen != newSettings.repeatUntilSeen
                if (alertSettingsChanged) {
                    if (!newSettings.screenOnEnabled && (isScreenOn || isDeviceUnlocked())) {
                        activeUnseenMissedCallKeys.clear()
                        activeUnseenNotificationKeys.clear()
                        cancelAlertLocked()
                    } else {
                        restartTopAlertIfNeededLocked()
                    }
                }
            }

            if (!settings.lowBatteryEnabled) {
                cancelLowBatteryLocked()
            }

            shouldTurnOff = evaluateStateLocked()
        }
        if (shouldTurnOff) {
            safeHardwareTurnOff()
        }
    }

    suspend fun onMissedCallPosted(key: String) = mutex.withLock {
        if (!settings.notificationLightEnabled) {
            Log.d(TAG, "Ignored missed call: notificationLightEnabled=false")
            return@withLock
        }
        val screenActive = isScreenOn || isDeviceUnlocked()
        if (screenActive && !settings.screenOnEnabled) {
            Log.d(TAG, "Ignored missed call: screen is actively ON/unlocked and screenOnEnabled=false")
            return@withLock
        }

        val added = activeUnseenMissedCallKeys.add(key)
        if (activeAlertType == ActiveLedMode.MISSED_CALL && alertJob?.isActive == true) {
            Log.d(TAG, "Missed call LED already active (added=$added key=$key)")
            return@withLock
        }

        Log.i(TAG, "Triggering white missed-call LED key=$key")
        startAlertLocked(mode = ActiveLedMode.MISSED_CALL, baseColorArgb = MISSED_CALL_WHITE_ARGB)
    }

    suspend fun onNotificationPosted(key: String, packageName: String) = mutex.withLock {
        if (!settings.notificationLightEnabled) {
            Log.d(TAG, "Ignored $packageName: notificationLightEnabled=false")
            return@withLock
        }
        if (packageName !in settings.selectedPackages) {
            Log.d(TAG, "Ignored $packageName: not in selectedPackages (${settings.selectedPackages.size})")
            return@withLock
        }
        val screenActive = isScreenOn || isDeviceUnlocked()
        if (screenActive && !settings.screenOnEnabled) {
            Log.d(TAG, "Ignored $packageName: screen is actively ON/unlocked and screenOnEnabled=false")
            return@withLock
        }

        activeUnseenNotificationKeys.add(key)
        if (activeUnseenMissedCallKeys.isNotEmpty() && activeAlertType == ActiveLedMode.MISSED_CALL && alertJob?.isActive == true) {
            Log.d(TAG, "Queued notification $packageName behind active missed call")
            return@withLock
        }
        if (activeAlertType == ActiveLedMode.NOTIFICATION && alertJob?.isActive == true) {
            Log.d(TAG, "Notification LED already active for $packageName key=$key")
            return@withLock
        }

        Log.i(TAG, "Triggering notification LED for $packageName key=$key")
        startAlertLocked(mode = ActiveLedMode.NOTIFICATION, baseColorArgb = settings.masterColorArgb)
    }

    suspend fun onNotificationRemoved(key: String) {
        var shouldTurnOff = false
        mutex.withLock {
            val removedMissed = activeUnseenMissedCallKeys.remove(key)
            val removedNotif = activeUnseenNotificationKeys.remove(key)
            if (!removedMissed && !removedNotif) return@withLock

            if (activeUnseenMissedCallKeys.isNotEmpty()) {
                if (activeAlertType != ActiveLedMode.MISSED_CALL || alertJob?.isActive != true) {
                    startAlertLocked(ActiveLedMode.MISSED_CALL, MISSED_CALL_WHITE_ARGB)
                }
            } else if (activeUnseenNotificationKeys.isNotEmpty()) {
                if (activeAlertType != ActiveLedMode.NOTIFICATION || alertJob?.isActive != true) {
                    startAlertLocked(ActiveLedMode.NOTIFICATION, settings.masterColorArgb)
                }
            } else {
                cancelAlertLocked()
                shouldTurnOff = evaluateStateLocked()
            }
        }
        if (shouldTurnOff) {
            safeHardwareTurnOff()
        }
    }

    suspend fun onDeviceUnlocked() {
        var shouldTurnOff = false
        mutex.withLock {
            if (activeUnseenMissedCallKeys.isNotEmpty() || activeUnseenNotificationKeys.isNotEmpty() || alertJob?.isActive == true) {
                activeUnseenMissedCallKeys.clear()
                activeUnseenNotificationKeys.clear()
                cancelAlertLocked()
                shouldTurnOff = evaluateStateLocked()
            } else if (!settings.screenOnEnabled && lowBatteryJob?.isActive == true) {
                shouldTurnOff = evaluateStateLocked()
            }
        }
        if (shouldTurnOff) {
            safeHardwareTurnOff()
        }
    }

    suspend fun onScreenStateChanged(screenOn: Boolean) {
        var shouldTurnOff = false
        mutex.withLock {
            isScreenOn = screenOn
            if (screenOn && !settings.screenOnEnabled) {
                activeUnseenMissedCallKeys.clear()
                activeUnseenNotificationKeys.clear()
                cancelAlertLocked()
            }
            shouldTurnOff = evaluateStateLocked()
        }
        if (shouldTurnOff) {
            safeHardwareTurnOff()
        }
    }

    suspend fun onBatteryStateChanged(level: Int, charging: Boolean) {
        var shouldTurnOff = false
        mutex.withLock {
            batteryLevel = level
            isCharging = charging
            shouldTurnOff = evaluateStateLocked()
        }
        if (shouldTurnOff) {
            safeHardwareTurnOff()
        }
    }

    suspend fun shutdown() = mutex.withLock {
        activeUnseenMissedCallKeys.clear()
        activeUnseenNotificationKeys.clear()
        cancelAlertLocked()
        cancelLowBatteryLocked()
        hardwareMutex.withLock {
            hardware.turnOff()
        }
        _activeMode.value = ActiveLedMode.NONE
    }

    private fun restartTopAlertIfNeededLocked() {
        when {
            activeUnseenMissedCallKeys.isNotEmpty() ->
                startAlertLocked(ActiveLedMode.MISSED_CALL, MISSED_CALL_WHITE_ARGB)
            activeUnseenNotificationKeys.isNotEmpty() ->
                startAlertLocked(ActiveLedMode.NOTIFICATION, settings.masterColorArgb)
        }
    }

    private fun startAlertLocked(mode: ActiveLedMode, baseColorArgb: Int) {
        cancelLowBatteryLocked()
        alertJob?.cancel()
        activeAlertType = mode

        val snapshot = settings
        val scaledColor = MiuiLightsBinder.scaleColorBrightness(
            baseColorArgb,
            snapshot.masterBrightness
        )
        _activeMode.value = mode

        alertJob = scope.launch {
            val myJob = coroutineContext[Job]
            if (snapshot.repeatUntilSeen) {
                when (snapshot.lightingBehavior) {
                    LightingBehavior.BLINKING -> {
                        val (packedOnMs, packedOffMs) = packBreathTimings(snapshot.blinkSpeedMs)
                        while (isActive) {
                            if (!snapshot.screenOnEnabled && isDeviceUnlocked()) {
                                onDeviceUnlocked()
                                return@launch
                            }
                            applyHardwareLight(
                                colorArgb = scaledColor,
                                flashMode = FLASH_MODE_BREATH,
                                onMs = packedOnMs,
                                offMs = packedOffMs
                            )
                            if (delayWithUnlockCheck(HARDWARE_REFRESH_MS, snapshot.screenOnEnabled)) {
                                onDeviceUnlocked()
                                return@launch
                            }
                        }
                    }
                    LightingBehavior.STEADY -> {
                        while (isActive) {
                            if (!snapshot.screenOnEnabled && isDeviceUnlocked()) {
                                onDeviceUnlocked()
                                return@launch
                            }
                            applyHardwareLight(
                                colorArgb = scaledColor,
                                flashMode = FLASH_MODE_STEADY,
                                onMs = HARDWARE_WINDOW_MS,
                                offMs = 0
                            )
                            if (delayWithUnlockCheck(HARDWARE_REFRESH_MS, snapshot.screenOnEnabled)) {
                                onDeviceUnlocked()
                                return@launch
                            }
                        }
                    }
                }
            } else {
                var unlockedEarly = false
                when (snapshot.lightingBehavior) {
                    LightingBehavior.BLINKING -> {
                        val clampedMs = snapshot.blinkSpeedMs.coerceIn(
                            LedSettings.MIN_BLINK_SPEED_MS,
                            LedSettings.MAX_BLINK_SPEED_MS
                        )
                        val (packedOnMs, packedOffMs) = packBreathTimings(clampedMs)
                        applyHardwareLight(
                            colorArgb = scaledColor,
                            flashMode = FLASH_MODE_BREATH,
                            onMs = packedOnMs,
                            offMs = packedOffMs
                        )
                        unlockedEarly = delayWithUnlockCheck(clampedMs.toLong(), snapshot.screenOnEnabled)
                    }
                    LightingBehavior.STEADY -> {
                        applyHardwareLight(
                            colorArgb = scaledColor,
                            flashMode = FLASH_MODE_STEADY,
                            onMs = SINGLE_SHOT_STEADY_MS,
                            offMs = 0
                        )
                        unlockedEarly = delayWithUnlockCheck(SINGLE_SHOT_STEADY_MS.toLong(), snapshot.screenOnEnabled)
                    }
                }
                var shouldTurnOff = false
                mutex.withLock {
                    if (alertJob !== myJob) return@withLock
                    if (unlockedEarly) {
                        activeUnseenMissedCallKeys.clear()
                        activeUnseenNotificationKeys.clear()
                    } else if (mode == ActiveLedMode.MISSED_CALL) {
                        activeUnseenMissedCallKeys.clear()
                    } else {
                        activeUnseenNotificationKeys.clear()
                    }
                    alertJob = null
                    activeAlertType = ActiveLedMode.NONE
                    if (!unlockedEarly) {
                        restartTopAlertIfNeededLocked()
                    }
                    shouldTurnOff = evaluateStateLocked()
                }
                if (shouldTurnOff) {
                    safeHardwareTurnOff()
                }
            }
        }
    }

    private suspend fun applyHardwareLight(
        colorArgb: Int,
        flashMode: Int,
        onMs: Int,
        offMs: Int
    ) {
        hardwareMutex.withLock {
            if (!coroutineContext.isActive) return
            hardware.turnOff()
            delay(HYPER_LIGHTS_SETTLE_MS)
            if (!coroutineContext.isActive) return
            hardware.setCustomLight(
                colorArgb = colorArgb,
                flashMode = flashMode,
                onMs = onMs,
                offMs = offMs
            )
        }
    }

    private suspend fun safeHardwareTurnOff() {
        hardwareMutex.withLock {
            hardware.turnOff()
        }
    }

    private suspend fun delayWithUnlockCheck(totalMs: Long, screenOnEnabled: Boolean): Boolean {
        var remaining = totalMs.coerceAtLeast(0L)
        while (remaining > 0L) {
            val slice = remaining.coerceAtMost(UNLOCK_CHECK_SLICE_MS)
            delay(slice)
            remaining -= slice
            if (!screenOnEnabled && isDeviceUnlocked()) {
                return true
            }
        }
        return false
    }

    /**
     * Evaluates non-alert state (LOW_BATTERY vs NONE).
     * Returns true if hardware should be turned OFF (caller must invoke [safeHardwareTurnOff] outside [mutex]).
     */
    private fun evaluateStateLocked(): Boolean {
        if (alertJob?.isActive == true) {
            _activeMode.value = activeAlertType
            return false
        }

        val screenBlocked = !settings.screenOnEnabled && (isScreenOn || isDeviceUnlocked())
        val shouldRunLowBattery = settings.lowBatteryEnabled &&
            batteryLevel in 0..settings.lowBatteryThreshold &&
            !isCharging &&
            !screenBlocked

        if (shouldRunLowBattery) {
            val needsRestart = lowBatteryJob?.isActive != true ||
                lowBatteryAppliedBrightness != settings.masterBrightness ||
                lowBatteryAppliedScreenOn != settings.screenOnEnabled
            if (needsRestart) {
                startOrRefreshLowBatteryLocked()
            } else {
                _activeMode.value = ActiveLedMode.LOW_BATTERY
            }
            return false
        } else {
            val hadLowBattery = lowBatteryJob?.isActive == true
            cancelLowBatteryLocked()
            val wasActive = _activeMode.value != ActiveLedMode.NONE
            _activeMode.value = ActiveLedMode.NONE
            return hadLowBattery || wasActive
        }
    }

    private fun startOrRefreshLowBatteryLocked() {
        lowBatteryJob?.cancel()
        val brightness = settings.masterBrightness
        val screenOnAllowed = settings.screenOnEnabled
        lowBatteryAppliedBrightness = brightness
        lowBatteryAppliedScreenOn = screenOnAllowed
        val scaledRed = MiuiLightsBinder.scaleColorBrightness(
            LedSettings.LOW_BATTERY_RED_ARGB,
            brightness
        )
        _activeMode.value = ActiveLedMode.LOW_BATTERY

        lowBatteryJob = scope.launch {
            val myJob = coroutineContext[Job]
            while (isActive) {
                if (!screenOnAllowed && isDeviceUnlocked()) {
                    var shouldTurnOff = false
                    mutex.withLock {
                        if (lowBatteryJob === myJob) {
                            cancelLowBatteryLocked()
                            _activeMode.value = ActiveLedMode.NONE
                            shouldTurnOff = true
                        }
                    }
                    if (shouldTurnOff) safeHardwareTurnOff()
                    return@launch
                }
                applyHardwareLight(
                    colorArgb = scaledRed,
                    flashMode = FLASH_MODE_STEADY,
                    onMs = HARDWARE_WINDOW_MS,
                    offMs = 0
                )
                if (delayWithUnlockCheck(HARDWARE_REFRESH_MS, screenOnAllowed)) {
                    var shouldTurnOff = false
                    mutex.withLock {
                        if (lowBatteryJob === myJob) {
                            cancelLowBatteryLocked()
                            _activeMode.value = ActiveLedMode.NONE
                            shouldTurnOff = true
                        }
                    }
                    if (shouldTurnOff) safeHardwareTurnOff()
                    return@launch
                }
            }
        }
    }

    private fun cancelAlertLocked() {
        alertJob?.cancel()
        alertJob = null
        activeAlertType = ActiveLedMode.NONE
    }

    private fun cancelLowBatteryLocked() {
        lowBatteryJob?.cancel()
        lowBatteryJob = null
        lowBatteryAppliedBrightness = -1f
        lowBatteryAppliedScreenOn = false
    }

    companion object {
        private const val TAG = "LedStateCoordinator"
        const val MISSED_CALL_WHITE_ARGB = 0xFFFFFFFF.toInt()
        const val FLASH_MODE_BREATH = 0
        const val FLASH_MODE_STEADY = 1

        const val HARDWARE_WINDOW_MS = 30_000
        const val HARDWARE_REFRESH_MS = 25_000L
        const val SINGLE_SHOT_STEADY_MS = 3_000
        const val UNLOCK_CHECK_SLICE_MS = 150L
        const val HYPER_LIGHTS_SETTLE_MS = 35L

        fun packBreathTimings(blinkSpeedMs: Int): Pair<Int, Int> {
            val cycle = blinkSpeedMs.coerceIn(
                LedSettings.MIN_BLINK_SPEED_MS,
                LedSettings.MAX_BLINK_SPEED_MS
            )
            val riseMs = (cycle * 0.40f).roundToInt()
            val steadyOnMs = (cycle * 0.10f).roundToInt()
            val fallMs = (cycle * 0.40f).roundToInt()
            val steadyOffMs = (cycle - riseMs - steadyOnMs - fallMs).coerceAtLeast(0)

            val packedOnMs = (riseMs shl 16) or (steadyOnMs and 0xFFFF)
            val packedOffMs = (fallMs shl 16) or (steadyOffMs and 0xFFFF)
            return packedOnMs to packedOffMs
        }

        fun computeBreathingEnvelope(progress: Float): Float {
            val p = progress.coerceIn(0f, 1f)
            return when {
                p < 0.40f -> {
                    val t = p / 0.40f
                    ((1.0 - cos(PI * t)) * 0.5).toFloat()
                }
                p < 0.50f -> 1f
                p < 0.90f -> {
                    val t = (p - 0.50f) / 0.40f
                    ((1.0 + cos(PI * t)) * 0.5).toFloat()
                }
                else -> 0f
            }.coerceIn(0f, 1f)
        }
    }
}
