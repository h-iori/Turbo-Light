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
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

enum class ActiveLedMode {
    NONE,
    MISSED_CALL,
    NOTIFICATION,
    LOW_BATTERY
}

/**
 * Coordinates priority arbitration and power-efficient duty-cycling across:
 * 1. Missed Call (White, highest priority)
 * 2. Notification (User-selected apps & color)
 * 3. Low-Battery (Blinking Red capped at 45% brightness, lowest priority)
 *
 * Uses short burst wake-locks + AlarmManager 25s refresh ticks so the CPU can
 * enter deep sleep while the AW21024 controller runs hardware breathing autonomously.
 */
class LedStateCoordinator(
    private val scope: CoroutineScope,
    private val hardware: LedHardwareController,
    private val onAcquireBurstWakeLock: (Long) -> Unit = {},
    private val onReleaseBurstWakeLock: () -> Unit = {},
    private val onScheduleRefresh: (Long) -> Unit = {},
    private val onCancelRefresh: () -> Unit = {},
    private val onScheduleAutoStop: (Long) -> Unit = {},
    private val onCancelAutoStop: () -> Unit = {},
    private val isDeviceUnlocked: () -> Boolean = { false }
) {
    private val mutex = Mutex()
    private val hardwareMutex = Mutex()

    private var settings = LedSettings()
    private var isScreenOn = false
    private var isDndActive = false
    private var batteryLevel = -1
    private var isCharging = false

    private val activeUnseenMissedCallKeys = mutableSetOf<String>()
    private val activeUnseenNotificationKeys = mutableSetOf<String>()

    private var singleShotJob: Job? = null
    private var lowBatteryAppliedBrightness: Float = -1f
    private var lowBatteryAppliedBlinkSpeed: Int = -1
    private var lowBatteryAppliedScreenOn: Boolean = false

    private val _activeMode = MutableStateFlow(ActiveLedMode.NONE)
    val activeMode: StateFlow<ActiveLedMode> = _activeMode.asStateFlow()

    suspend fun onSettingsChanged(newSettings: LedSettings) {
        var dispatchRequest: HardwareDispatch? = null
        var shouldTurnOff = false
        mutex.withLock {
            val oldSettings = settings
            settings = newSettings

            if (!settings.notificationLightEnabled) {
                activeUnseenMissedCallKeys.clear()
                activeUnseenNotificationKeys.clear()
                cancelSingleShotLocked()
                onCancelAutoStop()
            } else if (hasActiveAlertLocked()) {
                val alertSettingsChanged =
                    oldSettings.masterColorArgb != newSettings.masterColorArgb ||
                    oldSettings.masterBrightness != newSettings.masterBrightness ||
                    oldSettings.lightingBehavior != newSettings.lightingBehavior ||
                    oldSettings.blinkSpeedMs != newSettings.blinkSpeedMs ||
                    oldSettings.autoStopTimeoutMinutes != newSettings.autoStopTimeoutMinutes ||
                    oldSettings.screenOnEnabled != newSettings.screenOnEnabled ||
                    oldSettings.repeatUntilSeen != newSettings.repeatUntilSeen
                if (alertSettingsChanged) {
                    if (!newSettings.screenOnEnabled && (isScreenOn || isDeviceUnlocked())) {
                        activeUnseenMissedCallKeys.clear()
                        activeUnseenNotificationKeys.clear()
                        cancelSingleShotLocked()
                        onCancelAutoStop()
                    } else {
                        rescheduleAutoStopLocked()
                        val outcome = evaluateLocked(forceAlertDispatch = true)
                        dispatchRequest = outcome.dispatch
                        shouldTurnOff = outcome.turnOff
                        return@withLock
                    }
                }
            }

            if (!settings.lowBatteryEnabled) {
                resetLowBatteryTrackingLocked()
            }

            val outcome = evaluateLocked(forceAlertDispatch = false)
            dispatchRequest = outcome.dispatch
            shouldTurnOff = outcome.turnOff
        }
        executeOutcome(dispatchRequest, shouldTurnOff)
    }

    suspend fun onMissedCallPosted(key: String) {
        var dispatchRequest: HardwareDispatch? = null
        mutex.withLock {
            if (!settings.notificationLightEnabled) {
                Log.d(TAG, "Ignored missed call: notificationLightEnabled=false")
                return@withLock
            }
            if (isDndActive) {
                Log.d(TAG, "Ignored missed call: DND active")
                return@withLock
            }
            val screenActive = isScreenOn || isDeviceUnlocked()
            if (screenActive && !settings.screenOnEnabled) {
                Log.d(TAG, "Ignored missed call: screen is actively ON/unlocked and screenOnEnabled=false")
                return@withLock
            }

            val wasAlreadyMissedCall = _activeMode.value == ActiveLedMode.MISSED_CALL
            activeUnseenMissedCallKeys.add(key)
            if (wasAlreadyMissedCall) {
                Log.d(TAG, "Missed call LED already active (key=$key)")
                return@withLock
            }

            Log.i(TAG, "Triggering white missed-call LED key=$key")
            rescheduleAutoStopLocked()
            dispatchRequest = evaluateLocked(forceAlertDispatch = true).dispatch
        }
        executeOutcome(dispatchRequest, turnOff = false)
    }

    suspend fun onNotificationPosted(key: String, packageName: String) {
        var dispatchRequest: HardwareDispatch? = null
        mutex.withLock {
            if (!settings.notificationLightEnabled) {
                Log.d(TAG, "Ignored $packageName: notificationLightEnabled=false")
                return@withLock
            }
            if (isDndActive) {
                Log.d(TAG, "Ignored $packageName: DND active")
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
            if (activeUnseenMissedCallKeys.isNotEmpty() && _activeMode.value == ActiveLedMode.MISSED_CALL) {
                Log.d(TAG, "Queued notification $packageName behind active missed call")
                return@withLock
            }
            if (_activeMode.value == ActiveLedMode.NOTIFICATION) {
                Log.d(TAG, "Notification LED already active for $packageName key=$key")
                return@withLock
            }

            Log.i(TAG, "Triggering notification LED for $packageName key=$key")
            rescheduleAutoStopLocked()
            dispatchRequest = evaluateLocked(forceAlertDispatch = true).dispatch
        }
        executeOutcome(dispatchRequest, turnOff = false)
    }

    suspend fun onNotificationRemoved(key: String) {
        var dispatchRequest: HardwareDispatch? = null
        var shouldTurnOff = false
        mutex.withLock {
            val removedMissed = activeUnseenMissedCallKeys.remove(key)
            val removedNotif = activeUnseenNotificationKeys.remove(key)
            if (!removedMissed && !removedNotif) return@withLock

            if (!hasActiveAlertLocked()) {
                cancelSingleShotLocked()
                onCancelAutoStop()
            }
            val outcome = evaluateLocked(forceAlertDispatch = removedMissed)
            dispatchRequest = outcome.dispatch
            shouldTurnOff = outcome.turnOff
        }
        executeOutcome(dispatchRequest, shouldTurnOff)
    }

    suspend fun onAutoStopTimeout() {
        var dispatchRequest: HardwareDispatch? = null
        var shouldTurnOff = false
        mutex.withLock {
            if (!hasActiveAlertLocked() && singleShotJob?.isActive != true) return@withLock
            Log.i(TAG, "Auto-stop timeout reached; stopping unseen alert")
            activeUnseenMissedCallKeys.clear()
            activeUnseenNotificationKeys.clear()
            cancelSingleShotLocked()
            onCancelAutoStop()
            val outcome = evaluateLocked(forceAlertDispatch = false)
            dispatchRequest = outcome.dispatch
            shouldTurnOff = outcome.turnOff
        }
        executeOutcome(dispatchRequest, shouldTurnOff)
    }

    suspend fun onRefreshTick() {
        var dispatchRequest: HardwareDispatch? = null
        var shouldTurnOff = false
        mutex.withLock {
            if (!settings.screenOnEnabled && isDeviceUnlocked()) {
                activeUnseenMissedCallKeys.clear()
                activeUnseenNotificationKeys.clear()
                cancelSingleShotLocked()
                onCancelAutoStop()
                shouldTurnOff = evaluateLocked(forceAlertDispatch = false).turnOff
                return@withLock
            }
            val mode = _activeMode.value
            if (mode == ActiveLedMode.NONE) {
                onCancelRefresh()
                return@withLock
            }
            val outcome = evaluateLocked(
                forceAlertDispatch = (mode == ActiveLedMode.MISSED_CALL || mode == ActiveLedMode.NOTIFICATION),
                forceLowBatteryDispatch = (mode == ActiveLedMode.LOW_BATTERY)
            )
            dispatchRequest = outcome.dispatch
            shouldTurnOff = outcome.turnOff
        }
        executeOutcome(dispatchRequest, shouldTurnOff)
    }

    suspend fun onDeviceUnlocked() {
        var dispatchRequest: HardwareDispatch? = null
        var shouldTurnOff = false
        mutex.withLock {
            if (hasActiveAlertLocked() || singleShotJob?.isActive == true) {
                activeUnseenMissedCallKeys.clear()
                activeUnseenNotificationKeys.clear()
                cancelSingleShotLocked()
                onCancelAutoStop()
                val outcome = evaluateLocked(forceAlertDispatch = false)
                dispatchRequest = outcome.dispatch
                shouldTurnOff = outcome.turnOff
            } else if (!settings.screenOnEnabled && _activeMode.value == ActiveLedMode.LOW_BATTERY) {
                shouldTurnOff = evaluateLocked(forceAlertDispatch = false).turnOff
            }
        }
        executeOutcome(dispatchRequest, shouldTurnOff)
    }

    suspend fun onScreenStateChanged(screenOn: Boolean) {
        var dispatchRequest: HardwareDispatch? = null
        var shouldTurnOff = false
        mutex.withLock {
            isScreenOn = screenOn
            if (screenOn && !settings.screenOnEnabled) {
                activeUnseenMissedCallKeys.clear()
                activeUnseenNotificationKeys.clear()
                cancelSingleShotLocked()
                onCancelAutoStop()
            }
            val outcome = evaluateLocked(forceAlertDispatch = false)
            dispatchRequest = outcome.dispatch
            shouldTurnOff = outcome.turnOff
        }
        executeOutcome(dispatchRequest, shouldTurnOff)
    }

    suspend fun onDndStateChanged(dndActive: Boolean) {
        var dispatchRequest: HardwareDispatch? = null
        var shouldTurnOff = false
        mutex.withLock {
            if (isDndActive == dndActive) return@withLock
            isDndActive = dndActive
            if (dndActive) {
                cancelSingleShotLocked()
            }
            val outcome = evaluateLocked(forceAlertDispatch = !dndActive && hasActiveAlertLocked())
            dispatchRequest = outcome.dispatch
            shouldTurnOff = outcome.turnOff
        }
        executeOutcome(dispatchRequest, shouldTurnOff)
    }

    suspend fun onBatteryStateChanged(level: Int, charging: Boolean) {
        var dispatchRequest: HardwareDispatch? = null
        var shouldTurnOff = false
        mutex.withLock {
            batteryLevel = level
            isCharging = charging
            val outcome = evaluateLocked(forceAlertDispatch = false)
            dispatchRequest = outcome.dispatch
            shouldTurnOff = outcome.turnOff
        }
        executeOutcome(dispatchRequest, shouldTurnOff)
    }

    suspend fun shutdown() {
        mutex.withLock {
            activeUnseenMissedCallKeys.clear()
            activeUnseenNotificationKeys.clear()
            cancelSingleShotLocked()
            resetLowBatteryTrackingLocked()
            onCancelRefresh()
            onCancelAutoStop()
            _activeMode.value = ActiveLedMode.NONE
        }
        safeHardwareTurnOff()
    }

    private fun hasActiveAlertLocked(): Boolean =
        activeUnseenMissedCallKeys.isNotEmpty() || activeUnseenNotificationKeys.isNotEmpty()

    private fun rescheduleAutoStopLocked() {
        onCancelAutoStop()
        val mins = settings.autoStopTimeoutMinutes
        if (mins > 0 && settings.repeatUntilSeen) {
            onScheduleAutoStop(mins * 60_000L)
        }
    }

    private data class EvalOutcome(
        val dispatch: HardwareDispatch? = null,
        val turnOff: Boolean = false
    )

    private data class HardwareDispatch(
        val mode: ActiveLedMode,
        val colorArgb: Int,
        val flashMode: Int,
        val onMs: Int,
        val offMs: Int,
        val singleShotDurationMs: Long? = null
    )

    private fun evaluateLocked(
        forceAlertDispatch: Boolean,
        forceLowBatteryDispatch: Boolean = false
    ): EvalOutcome {
        val screenBlocked = !settings.screenOnEnabled && (isScreenOn || isDeviceUnlocked())

        // 1 & 2: Missed Call > Notification
        val topAlertMode = when {
            activeUnseenMissedCallKeys.isNotEmpty() -> ActiveLedMode.MISSED_CALL
            activeUnseenNotificationKeys.isNotEmpty() -> ActiveLedMode.NOTIFICATION
            else -> null
        }

        if (topAlertMode != null && !isDndActive && !screenBlocked && settings.notificationLightEnabled) {
            resetLowBatteryTrackingLocked()
            val modeChanged = _activeMode.value != topAlertMode
            _activeMode.value = topAlertMode

            if (!modeChanged && !forceAlertDispatch) {
                return EvalOutcome()
            }

            val baseColor = if (topAlertMode == ActiveLedMode.MISSED_CALL) {
                MISSED_CALL_WHITE_ARGB
            } else {
                settings.masterColorArgb
            }
            val scaledColor = MiuiLightsBinder.scaleColorBrightness(baseColor, settings.masterBrightness)

            return if (settings.repeatUntilSeen) {
                cancelSingleShotLocked()
                onScheduleRefresh(HARDWARE_REFRESH_MS)
                when (settings.lightingBehavior) {
                    LightingBehavior.BLINKING -> {
                        val (packedOn, packedOff) = packBreathTimings(settings.blinkSpeedMs)
                        EvalOutcome(
                            dispatch = HardwareDispatch(topAlertMode, scaledColor, FLASH_MODE_BREATH, packedOn, packedOff)
                        )
                    }
                    LightingBehavior.STEADY -> {
                        EvalOutcome(
                            dispatch = HardwareDispatch(topAlertMode, scaledColor, FLASH_MODE_STEADY, HARDWARE_WINDOW_MS, 0)
                        )
                    }
                }
            } else {
                onCancelRefresh()
                when (settings.lightingBehavior) {
                    LightingBehavior.BLINKING -> {
                        val clampedMs = settings.blinkSpeedMs.coerceIn(
                            LedSettings.MIN_BLINK_SPEED_MS,
                            LedSettings.MAX_BLINK_SPEED_MS
                        )
                        val (packedOn, packedOff) = packBreathTimings(clampedMs)
                        EvalOutcome(
                            dispatch = HardwareDispatch(
                                topAlertMode,
                                scaledColor,
                                FLASH_MODE_BREATH,
                                packedOn,
                                packedOff,
                                singleShotDurationMs = clampedMs.toLong()
                            )
                        )
                    }
                    LightingBehavior.STEADY -> {
                        EvalOutcome(
                            dispatch = HardwareDispatch(
                                topAlertMode,
                                scaledColor,
                                FLASH_MODE_STEADY,
                                SINGLE_SHOT_STEADY_MS,
                                0,
                                singleShotDurationMs = SINGLE_SHOT_STEADY_MS.toLong()
                            )
                        )
                    }
                }
            }
        }

        // 3: Low-Battery (blinking red, capped at 45% brightness)
        val shouldRunLowBattery = settings.lowBatteryEnabled &&
            !isDndActive &&
            batteryLevel in 0..settings.lowBatteryThreshold &&
            !isCharging &&
            !screenBlocked

        if (shouldRunLowBattery) {
            val cappedBrightness = minOf(settings.masterBrightness, LedSettings.LOW_BATTERY_MAX_BRIGHTNESS)
            val needsDispatch = forceLowBatteryDispatch ||
                _activeMode.value != ActiveLedMode.LOW_BATTERY ||
                lowBatteryAppliedBrightness != cappedBrightness ||
                lowBatteryAppliedBlinkSpeed != settings.blinkSpeedMs ||
                lowBatteryAppliedScreenOn != settings.screenOnEnabled

            _activeMode.value = ActiveLedMode.LOW_BATTERY
            if (!needsDispatch) {
                return EvalOutcome()
            }

            lowBatteryAppliedBrightness = cappedBrightness
            lowBatteryAppliedBlinkSpeed = settings.blinkSpeedMs
            lowBatteryAppliedScreenOn = settings.screenOnEnabled

            val scaledRed = MiuiLightsBinder.scaleColorBrightness(
                LedSettings.LOW_BATTERY_RED_ARGB,
                cappedBrightness
            )
            val (packedOn, packedOff) = packBreathTimings(settings.blinkSpeedMs)
            onScheduleRefresh(HARDWARE_REFRESH_MS)
            return EvalOutcome(
                dispatch = HardwareDispatch(ActiveLedMode.LOW_BATTERY, scaledRed, FLASH_MODE_BREATH, packedOn, packedOff)
            )
        }

        // 4: Idle / NONE
        val wasActive = _activeMode.value != ActiveLedMode.NONE
        resetLowBatteryTrackingLocked()
        onCancelRefresh()
        _activeMode.value = ActiveLedMode.NONE
        return EvalOutcome(turnOff = wasActive)
    }

    private suspend fun executeOutcome(dispatch: HardwareDispatch?, turnOff: Boolean) {
        if (dispatch == null && !turnOff) return

        if (dispatch != null) {
            if (dispatch.singleShotDurationMs != null) {
                launchSingleShot(dispatch)
            } else {
                applyHardwareLightWithBurstLock(
                    colorArgb = dispatch.colorArgb,
                    flashMode = dispatch.flashMode,
                    onMs = dispatch.onMs,
                    offMs = dispatch.offMs
                )
            }
        } else if (turnOff) {
            safeHardwareTurnOff()
        }
    }

    private fun launchSingleShot(dispatch: HardwareDispatch) {
        singleShotJob?.cancel()
        val durationMs = dispatch.singleShotDurationMs ?: return
        singleShotJob = scope.launch {
            val myJob = coroutineContext[Job]
            applyHardwareLightWithBurstLock(
                colorArgb = dispatch.colorArgb,
                flashMode = dispatch.flashMode,
                onMs = dispatch.onMs,
                offMs = dispatch.offMs
            )
            delay(durationMs)
            safeHardwareTurnOff()

            var nextDispatch: HardwareDispatch? = null
            var nextTurnOff = false
            mutex.withLock {
                if (singleShotJob !== myJob) return@withLock
                if (dispatch.mode == ActiveLedMode.MISSED_CALL) {
                    activeUnseenMissedCallKeys.clear()
                } else {
                    activeUnseenNotificationKeys.clear()
                }
                singleShotJob = null
                onCancelAutoStop()
                val outcome = evaluateLocked(forceAlertDispatch = true)
                nextDispatch = outcome.dispatch
                nextTurnOff = outcome.turnOff
            }
            executeOutcome(nextDispatch, nextTurnOff)
        }
    }

    private suspend fun applyHardwareLightWithBurstLock(
        colorArgb: Int,
        flashMode: Int,
        onMs: Int,
        offMs: Int
    ) {
        onAcquireBurstWakeLock(BURST_WAKELOCK_MS)
        try {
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
        } finally {
            onReleaseBurstWakeLock()
        }
    }

    private suspend fun safeHardwareTurnOff() {
        withContext(NonCancellable) {
            hardwareMutex.withLock {
                hardware.turnOff()
            }
        }
    }

    private fun cancelSingleShotLocked() {
        singleShotJob?.cancel()
        singleShotJob = null
    }

    private fun resetLowBatteryTrackingLocked() {
        lowBatteryAppliedBrightness = -1f
        lowBatteryAppliedBlinkSpeed = -1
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
        const val HYPER_LIGHTS_SETTLE_MS = 35L
        const val BURST_WAKELOCK_MS = 500L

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
