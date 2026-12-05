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

    private val _activeMode = MutableStateFlow(ActiveLedMode.NONE)
    val activeMode: StateFlow<ActiveLedMode> = _activeMode.asStateFlow()

    suspend fun onSettingsChanged(newSettings: LedSettings) = mutex.withLock {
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

        evaluateStateLocked()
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

        Log.i(TAG, "Triggering white missed-call LED key=$key")
        activeUnseenMissedCallKeys.add(key)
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

        Log.i(TAG, "Triggering notification LED for $packageName key=$key")
        startAlertLocked(mode = ActiveLedMode.NOTIFICATION, baseColorArgb = settings.masterColorArgb)
    }

    suspend fun onNotificationRemoved(key: String) = mutex.withLock {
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
            evaluateStateLocked()
        }
    }

    suspend fun onDeviceUnlocked() = mutex.withLock {
        if (activeUnseenMissedCallKeys.isNotEmpty() || activeUnseenNotificationKeys.isNotEmpty() || alertJob?.isActive == true) {
            activeUnseenMissedCallKeys.clear()
            activeUnseenNotificationKeys.clear()
            cancelAlertLocked()
            evaluateStateLocked()
        } else if (!settings.screenOnEnabled && lowBatteryJob?.isActive == true) {
            evaluateStateLocked()
        }
    }

    suspend fun onScreenStateChanged(screenOn: Boolean) = mutex.withLock {
        isScreenOn = screenOn
        if (screenOn && !settings.screenOnEnabled) {
            activeUnseenMissedCallKeys.clear()
            activeUnseenNotificationKeys.clear()
            cancelAlertLocked()
        }
        evaluateStateLocked()
    }

    suspend fun onBatteryStateChanged(level: Int, charging: Boolean) = mutex.withLock {
        batteryLevel = level
        isCharging = charging
        evaluateStateLocked()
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
                when (snapshot.lightingBehavior) {
                    LightingBehavior.BLINKING -> {
                        val (packedOnMs, packedOffMs) = packBreathTimings(snapshot.blinkSpeedMs)
                        applyHardwareLight(
                            colorArgb = scaledColor,
                            flashMode = FLASH_MODE_BREATH,
                            onMs = packedOnMs,
                            offMs = packedOffMs
                        )
                        delayWithUnlockCheck(snapshot.blinkSpeedMs.toLong(), snapshot.screenOnEnabled)
                    }
                    LightingBehavior.STEADY -> {
                        applyHardwareLight(
                            colorArgb = scaledColor,
                            flashMode = FLASH_MODE_STEADY,
                            onMs = SINGLE_SHOT_STEADY_MS,
                            offMs = 0
                        )
                        delayWithUnlockCheck(SINGLE_SHOT_STEADY_MS.toLong(), snapshot.screenOnEnabled)
                    }
                }
                hardwareMutex.withLock {
                    if (isActive) {
                        hardware.turnOff()
                    }
                }
                mutex.withLock {
                    if (mode == ActiveLedMode.MISSED_CALL) {
                        activeUnseenMissedCallKeys.clear()
                    } else {
                        activeUnseenNotificationKeys.clear()
                    }
                    alertJob = null
                    activeAlertType = ActiveLedMode.NONE
                    restartTopAlertIfNeededLocked()
                    evaluateStateLocked()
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
            hardware.setCustomLight(
                colorArgb = colorArgb,
                flashMode = flashMode,
                onMs = onMs,
                offMs = offMs
            )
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

    private fun evaluateStateLocked() {
        if (alertJob?.isActive == true) {
            _activeMode.value = activeAlertType
            return
        }

        val screenBlocked = !settings.screenOnEnabled && (isScreenOn || isDeviceUnlocked())
        val shouldRunLowBattery = settings.lowBatteryEnabled &&
            batteryLevel in 0..settings.lowBatteryThreshold &&
            !isCharging &&
            !screenBlocked

        if (shouldRunLowBattery) {
            val needsRestart = lowBatteryJob?.isActive != true ||
                lowBatteryAppliedBrightness != settings.masterBrightness
            if (needsRestart) {
                startOrRefreshLowBatteryLocked()
            } else {
                _activeMode.value = ActiveLedMode.LOW_BATTERY
            }
        } else {
            val hadLowBattery = lowBatteryJob?.isActive == true
            cancelLowBatteryLocked()
            if (hadLowBattery || _activeMode.value != ActiveLedMode.NONE) {
                scope.launch {
                    hardwareMutex.withLock {
                        hardware.turnOff()
                    }
                }
            }
            _activeMode.value = ActiveLedMode.NONE
        }
    }

    private fun startOrRefreshLowBatteryLocked() {
        lowBatteryJob?.cancel()
        val brightness = settings.masterBrightness
        val screenOnAllowed = settings.screenOnEnabled
        lowBatteryAppliedBrightness = brightness
        val scaledRed = MiuiLightsBinder.scaleColorBrightness(
            LedSettings.LOW_BATTERY_RED_ARGB,
            brightness
        )
        _activeMode.value = ActiveLedMode.LOW_BATTERY

        lowBatteryJob = scope.launch {
            while (isActive) {
                if (!screenOnAllowed && isDeviceUnlocked()) {
                    mutex.withLock {
                        cancelLowBatteryLocked()
                        _activeMode.value = ActiveLedMode.NONE
                    }
                    hardwareMutex.withLock { hardware.turnOff() }
                    return@launch
                }
                applyHardwareLight(
                    colorArgb = scaledRed,
                    flashMode = FLASH_MODE_STEADY,
                    onMs = HARDWARE_WINDOW_MS,
                    offMs = 0
                )
                if (delayWithUnlockCheck(HARDWARE_REFRESH_MS, screenOnAllowed)) {
                    mutex.withLock {
                        cancelLowBatteryLocked()
                        _activeMode.value = ActiveLedMode.NONE
                    }
                    hardwareMutex.withLock { hardware.turnOff() }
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
