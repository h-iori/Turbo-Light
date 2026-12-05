package com.ioristudios.turbolight.data

/**
 * Lighting pattern behavior for notification alerts.
 */
enum class LightingBehavior {
    BLINKING,
    STEADY
}

/**
 * Master LED, notification, and low-battery configuration persisted in DataStore.
 */
data class LedSettings(
    val notificationLightEnabled: Boolean = true,
    val selectedPackages: Set<String> = emptySet(),
    val masterColorArgb: Int = 0xFF00AAFF.toInt(),
    val masterBrightness: Float = 0.8f,
    val lightingBehavior: LightingBehavior = LightingBehavior.BLINKING,
    val blinkSpeedMs: Int = DEFAULT_BLINK_SPEED_MS,
    val autoStopTimeoutMinutes: Int = DEFAULT_AUTO_STOP_MINUTES,
    val screenOnEnabled: Boolean = false,
    val repeatUntilSeen: Boolean = true,
    val lowBatteryEnabled: Boolean = true,
    val lowBatteryThreshold: Int = 20
) {
    /** True when either notification lighting or low-battery indicator is active. */
    val isAnyFeatureEnabled: Boolean
        get() = notificationLightEnabled || lowBatteryEnabled

    companion object {
        const val LOW_BATTERY_RED_ARGB: Int = 0xFFFF0000.toInt()
        const val LOW_BATTERY_MAX_BRIGHTNESS: Float = 0.45f
        const val MIN_BRIGHTNESS: Float = 0.20f
        const val MAX_BRIGHTNESS: Float = 1.0f
        const val MIN_BLINK_SPEED_MS: Int = 400
        const val MAX_BLINK_SPEED_MS: Int = 4000
        const val DEFAULT_BLINK_SPEED_MS: Int = 1600
        const val DEFAULT_AUTO_STOP_MINUTES: Int = 30
        val AUTO_STOP_OPTIONS_MINUTES: List<Int> = listOf(0, 5, 15, 30, 60)
    }
}
