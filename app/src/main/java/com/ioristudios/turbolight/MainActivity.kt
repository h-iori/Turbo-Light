package com.ioristudios.turbolight

import android.app.AlarmManager
import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.ioristudios.turbolight.data.InstalledAppInfo
import com.ioristudios.turbolight.data.InstalledAppsRepository
import com.ioristudios.turbolight.data.LedSettings
import com.ioristudios.turbolight.data.LightingBehavior
import com.ioristudios.turbolight.data.SettingsRepository
import com.ioristudios.turbolight.lights.LedStateCoordinator
import com.ioristudios.turbolight.lights.MiuiLightsBinder
import com.ioristudios.turbolight.service.LedNotificationListenerService
import com.ioristudios.turbolight.ui.AppPickerScreen
import com.ioristudios.turbolight.ui.DashboardScreen
import com.ioristudios.turbolight.ui.Turbo5LedTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {

    private lateinit var settingsRepository: SettingsRepository
    private lateinit var appsRepository: InstalledAppsRepository

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        settingsRepository = SettingsRepository(applicationContext)
        appsRepository = InstalledAppsRepository(applicationContext)

        setContent {
            Turbo5LedTheme {
                val scope = rememberCoroutineScope()
                val savedSettings by settingsRepository.settingsFlow.collectAsState(initial = null)
                var draftSettings by remember { mutableStateOf(LedSettings()) }
                var draftInitialized by remember { mutableStateOf(false) }

                LaunchedEffect(savedSettings) {
                    val loaded = savedSettings ?: return@LaunchedEffect
                    if (!draftInitialized) {
                        draftSettings = loaded
                        draftInitialized = true
                    }
                }

                val hasUnsavedChanges = savedSettings != null && draftSettings != savedSettings

                var showAppPicker by remember { mutableStateOf(false) }
                var installedApps by remember { mutableStateOf<List<InstalledAppInfo>>(emptyList()) }
                var isLoadingApps by remember { mutableStateOf(false) }
                var isTestingLed by remember { mutableStateOf(false) }

                var isBinderAvailable by remember { mutableStateOf(MiuiLightsBinder.isServiceAvailable()) }
                var isNotifAccessGranted by remember { mutableStateOf(hasNotificationAccess()) }
                var isBatteryIgnored by remember { mutableStateOf(isIgnoringBatteryOptimizations()) }
                var isExactAlarmsGranted by remember { mutableStateOf(canScheduleExactAlarms()) }

                // Refresh permission status on resume and when returning from App Picker
                val lifecycleOwner = LocalLifecycleOwner.current
                val refreshPermissions = {
                    isBinderAvailable = MiuiLightsBinder.isServiceAvailable()
                    isNotifAccessGranted = hasNotificationAccess()
                    isBatteryIgnored = isIgnoringBatteryOptimizations()
                    isExactAlarmsGranted = canScheduleExactAlarms()
                    if (isNotifAccessGranted) {
                        LedNotificationListenerService.ensureBound(this@MainActivity)
                    }
                }
                DisposableEffect(lifecycleOwner) {
                    val observer = LifecycleEventObserver { _, event ->
                        if (event == Lifecycle.Event.ON_RESUME) {
                            refreshPermissions()
                        }
                    }
                    lifecycleOwner.lifecycle.addObserver(observer)
                    onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
                }
                LaunchedEffect(showAppPicker) {
                    refreshPermissions()
                }

                if (showAppPicker) {
                    BackHandler { showAppPicker = false }
                    LaunchedEffect(Unit) {
                        if (installedApps.isEmpty()) {
                            isLoadingApps = true
                            try {
                                installedApps = appsRepository.loadLaunchableApps()
                            } finally {
                                isLoadingApps = false
                            }
                        }
                    }
                    AppPickerScreen(
                        apps = installedApps,
                        isLoading = isLoadingApps,
                        selectedPackages = draftSettings.selectedPackages,
                        onTogglePackage = { pkg ->
                            val updated = draftSettings.selectedPackages.toMutableSet().apply {
                                if (!add(pkg)) remove(pkg)
                            }
                            draftSettings = draftSettings.copy(selectedPackages = updated)
                        },
                        onClearAll = {
                            draftSettings = draftSettings.copy(selectedPackages = emptySet())
                        },
                        onBack = { showAppPicker = false }
                    )
                } else {
                    DashboardScreen(
                        settings = draftSettings,
                        hasUnsavedChanges = hasUnsavedChanges,
                        isBinderAvailable = isBinderAvailable,
                        isNotificationAccessGranted = isNotifAccessGranted,
                        isBatteryOptimizationIgnored = isBatteryIgnored,
                        isExactAlarmsGranted = isExactAlarmsGranted,
                        isTestingLed = isTestingLed,
                        onSaveChanges = {
                            if (savedSettings == null) return@DashboardScreen
                            scope.launch {
                                settingsRepository.saveSettings(draftSettings)
                                Toast.makeText(this@MainActivity, "Settings saved", Toast.LENGTH_SHORT).show()
                            }
                        },
                        onDiscardChanges = {
                            savedSettings?.let { draftSettings = it }
                        },
                        onTestLed = {
                            scope.launch {
                                isTestingLed = true
                                try {
                                    val result = withContext(Dispatchers.IO) {
                                        val scaled = MiuiLightsBinder.scaleColorBrightness(
                                            draftSettings.masterColorArgb,
                                            draftSettings.masterBrightness
                                        )
                                        MiuiLightsBinder.turnOff()
                                        delay(LedStateCoordinator.HYPER_LIGHTS_SETTLE_MS)
                                        if (draftSettings.lightingBehavior == LightingBehavior.BLINKING) {
                                            val (packedOn, packedOff) = LedStateCoordinator.packBreathTimings(
                                                draftSettings.blinkSpeedMs
                                            )
                                            val res = MiuiLightsBinder.setCustomLight(
                                                colorArgb = scaled,
                                                flashMode = LedStateCoordinator.FLASH_MODE_BREATH,
                                                onMs = packedOn,
                                                offMs = packedOff
                                            )
                                            if (res.isSuccess && res.getOrNull() == true) {
                                                delay(4000)
                                            }
                                            res
                                        } else {
                                            val res = MiuiLightsBinder.setCustomLight(
                                                colorArgb = scaled,
                                                flashMode = LedStateCoordinator.FLASH_MODE_STEADY,
                                                onMs = 3000,
                                                offMs = 0
                                            )
                                            if (res.isSuccess && res.getOrNull() == true) {
                                                delay(3000)
                                            }
                                            res
                                        }
                                    }
                                    if (result.isFailure || result.getOrNull() != true) {
                                        Toast.makeText(
                                            this@MainActivity,
                                            "LED test failed: ${result.exceptionOrNull()?.message ?: "Binder rejected"}",
                                            Toast.LENGTH_SHORT
                                        ).show()
                                    }
                                } finally {
                                    withContext(NonCancellable + Dispatchers.IO) {
                                        MiuiLightsBinder.turnOff()
                                    }
                                    isTestingLed = false
                                }
                            }
                        },
                        onOpenNotificationAccess = {
                            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
                        },
                        onRequestBatteryUnrestricted = {
                            val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                                data = Uri.parse("package:$packageName")
                            }
                            runCatching { startActivity(intent) }.onFailure {
                                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                            }
                        },
                        onRequestExactAlarms = {
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                                val intent = Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM).apply {
                                    data = Uri.parse("package:$packageName")
                                }
                                runCatching { startActivity(intent) }
                            }
                        },
                        onOpenAutostartSettings = {
                            val miuiAutoStart = Intent("miui.intent.action.OP_AUTO_START").apply {
                                addCategory(Intent.CATEGORY_DEFAULT)
                            }
                            runCatching { startActivity(miuiAutoStart) }.onFailure {
                                val appInfo = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                                    data = Uri.parse("package:$packageName")
                                }
                                startActivity(appInfo)
                            }
                        },
                        onOpenAppPicker = { showAppPicker = true },
                        onNotificationLightToggle = { draftSettings = draftSettings.copy(notificationLightEnabled = it) },
                        onRepeatUntilSeenToggle = { draftSettings = draftSettings.copy(repeatUntilSeen = it) },
                        onAutoStopTimeoutChange = { draftSettings = draftSettings.copy(autoStopTimeoutMinutes = it) },
                        onMasterColorChange = { draftSettings = draftSettings.copy(masterColorArgb = it) },
                        onMasterBrightnessChange = { draftSettings = draftSettings.copy(masterBrightness = it) },
                        onLightingBehaviorChange = { draftSettings = draftSettings.copy(lightingBehavior = it) },
                        onBlinkSpeedChange = { draftSettings = draftSettings.copy(blinkSpeedMs = it) },
                        onScreenOnToggle = { draftSettings = draftSettings.copy(screenOnEnabled = it) },
                        onLowBatteryToggle = { draftSettings = draftSettings.copy(lowBatteryEnabled = it) },
                        onLowBatteryThresholdChange = { draftSettings = draftSettings.copy(lowBatteryThreshold = it) }
                    )
                }
            }
        }
    }

    private fun hasNotificationAccess(): Boolean {
        val enabledListeners = Settings.Secure.getString(
            contentResolver,
            "enabled_notification_listeners"
        ) ?: return false
        val expected = ComponentName(this, LedNotificationListenerService::class.java)
        return enabledListeners.split(':').any { entry ->
            ComponentName.unflattenFromString(entry) == expected
        }
    }

    private fun isIgnoringBatteryOptimizations(): Boolean {
        val pm = getSystemService(PowerManager::class.java) ?: return false
        return pm.isIgnoringBatteryOptimizations(packageName)
    }

    private fun canScheduleExactAlarms(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
        val am = getSystemService(AlarmManager::class.java) ?: return false
        return am.canScheduleExactAlarms()
    }
}
