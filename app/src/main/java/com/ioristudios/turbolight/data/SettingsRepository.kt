package com.ioristudios.turbolight.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(
    name = "turbo5_led_prefs",
    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() }
)

/**
 * Persists and streams [LedSettings] via Jetpack DataStore.
 */
class SettingsRepository(private val context: Context) {

    private object Keys {
        val NOTIFICATION_LIGHT_ENABLED = booleanPreferencesKey("notification_light_enabled")
        val SELECTED_PACKAGES = stringSetPreferencesKey("selected_packages")
        val MASTER_COLOR_ARGB = intPreferencesKey("master_color_argb")
        val MASTER_BRIGHTNESS = floatPreferencesKey("master_brightness")
        val LIGHTING_BEHAVIOR = stringPreferencesKey("lighting_behavior")
        val BLINK_SPEED_MS = intPreferencesKey("blink_speed_ms")
        val LEGACY_ON_DURATION_MS = intPreferencesKey("on_duration_ms")
        val LEGACY_OFF_INTERVAL_MS = intPreferencesKey("off_interval_ms")
        val AUTO_STOP_TIMEOUT_MINUTES = intPreferencesKey("auto_stop_timeout_minutes")
        val SCREEN_ON_ENABLED = booleanPreferencesKey("screen_on_enabled")
        val REPEAT_UNTIL_SEEN = booleanPreferencesKey("repeat_until_seen")
        val LOW_BATTERY_ENABLED = booleanPreferencesKey("low_battery_enabled")
        val LOW_BATTERY_THRESHOLD = intPreferencesKey("low_battery_threshold")
    }

    val settingsFlow: Flow<LedSettings> = context.dataStore.data.map { prefs ->
        val behaviorName = prefs[Keys.LIGHTING_BEHAVIOR] ?: LightingBehavior.BLINKING.name
        val behavior = runCatching { LightingBehavior.valueOf(behaviorName) }
            .getOrDefault(LightingBehavior.BLINKING)

        val migratedBlinkSpeed = prefs[Keys.BLINK_SPEED_MS]
            ?: run {
                val oldOn = prefs[Keys.LEGACY_ON_DURATION_MS]
                val oldOff = prefs[Keys.LEGACY_OFF_INTERVAL_MS]
                if (oldOn != null && oldOff != null) oldOn + oldOff else LedSettings.DEFAULT_BLINK_SPEED_MS
            }

        val safeBrightness = (prefs[Keys.MASTER_BRIGHTNESS] ?: 0.8f).let {
            if (it.isNaN()) 0.8f else it
        }
        LedSettings(
            notificationLightEnabled = prefs[Keys.NOTIFICATION_LIGHT_ENABLED] ?: true,
            selectedPackages = prefs[Keys.SELECTED_PACKAGES] ?: emptySet(),
            masterColorArgb = prefs[Keys.MASTER_COLOR_ARGB] ?: 0xFF00AAFF.toInt(),
            masterBrightness = safeBrightness.coerceIn(
                LedSettings.MIN_BRIGHTNESS,
                LedSettings.MAX_BRIGHTNESS
            ),
            lightingBehavior = behavior,
            blinkSpeedMs = migratedBlinkSpeed.coerceIn(
                LedSettings.MIN_BLINK_SPEED_MS,
                LedSettings.MAX_BLINK_SPEED_MS
            ),
            autoStopTimeoutMinutes = (prefs[Keys.AUTO_STOP_TIMEOUT_MINUTES]
                ?: LedSettings.DEFAULT_AUTO_STOP_MINUTES).coerceAtLeast(0),
            screenOnEnabled = prefs[Keys.SCREEN_ON_ENABLED] ?: false,
            repeatUntilSeen = prefs[Keys.REPEAT_UNTIL_SEEN] ?: true,
            lowBatteryEnabled = prefs[Keys.LOW_BATTERY_ENABLED] ?: true,
            lowBatteryThreshold = (prefs[Keys.LOW_BATTERY_THRESHOLD] ?: 20).coerceIn(5, 50)
        )
    }

    suspend fun saveSettings(settings: LedSettings) {
        context.dataStore.edit { prefs ->
            prefs[Keys.NOTIFICATION_LIGHT_ENABLED] = settings.notificationLightEnabled
            prefs[Keys.SELECTED_PACKAGES] = settings.selectedPackages
            prefs[Keys.MASTER_COLOR_ARGB] = settings.masterColorArgb
            prefs[Keys.MASTER_BRIGHTNESS] = settings.masterBrightness.coerceIn(
                LedSettings.MIN_BRIGHTNESS,
                LedSettings.MAX_BRIGHTNESS
            )
            prefs[Keys.LIGHTING_BEHAVIOR] = settings.lightingBehavior.name
            prefs[Keys.BLINK_SPEED_MS] = settings.blinkSpeedMs.coerceIn(
                LedSettings.MIN_BLINK_SPEED_MS,
                LedSettings.MAX_BLINK_SPEED_MS
            )
            prefs.remove(Keys.LEGACY_ON_DURATION_MS)
            prefs.remove(Keys.LEGACY_OFF_INTERVAL_MS)
            prefs[Keys.AUTO_STOP_TIMEOUT_MINUTES] = settings.autoStopTimeoutMinutes.coerceAtLeast(0)
            prefs[Keys.SCREEN_ON_ENABLED] = settings.screenOnEnabled
            prefs[Keys.REPEAT_UNTIL_SEEN] = settings.repeatUntilSeen
            prefs[Keys.LOW_BATTERY_ENABLED] = settings.lowBatteryEnabled
            prefs[Keys.LOW_BATTERY_THRESHOLD] = settings.lowBatteryThreshold.coerceIn(5, 50)
        }
    }

    suspend fun setNotificationLightEnabled(enabled: Boolean) =
        update { it[Keys.NOTIFICATION_LIGHT_ENABLED] = enabled }

    suspend fun setSelectedPackages(packages: Set<String>) =
        update { it[Keys.SELECTED_PACKAGES] = packages }

    suspend fun setBlinkSpeedMs(speedMs: Int) =
        update {
            it[Keys.BLINK_SPEED_MS] = speedMs.coerceIn(
                LedSettings.MIN_BLINK_SPEED_MS,
                LedSettings.MAX_BLINK_SPEED_MS
            )
        }

    private suspend inline fun update(crossinline transform: (MutablePreferences) -> Unit) {
        context.dataStore.edit { prefs -> transform(prefs) }
    }
}
