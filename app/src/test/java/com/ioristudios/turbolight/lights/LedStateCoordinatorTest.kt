package com.ioristudios.turbolight.lights

import com.ioristudios.turbolight.data.LedSettings
import com.ioristudios.turbolight.data.LightingBehavior
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

private class FakeLedHardware : LedHardwareController {
    data class Call(
        val colorArgb: Int,
        val flashMode: Int,
        val onMs: Int,
        val offMs: Int
    )

    val calls = mutableListOf<Call>()
    var turnOffCount = 0

    override fun isServiceAvailable(): Boolean = true

    override fun setCustomLight(
        colorArgb: Int,
        flashMode: Int,
        onMs: Int,
        offMs: Int,
        brightnessMode: Int,
        packageName: String,
        styleType: Int,
        userId: Int
    ): Result<Boolean> {
        calls.add(Call(colorArgb, flashMode, onMs, offMs))
        return Result.success(true)
    }

    override fun turnOff(): Result<Boolean> {
        turnOffCount++
        return Result.success(true)
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class LedStateCoordinatorTest {

    @Test
    fun `only selected packages trigger notification light`() = runTest {
        val hardware = FakeLedHardware()
        val coordinator = LedStateCoordinator(backgroundScope, hardware)
        coordinator.onSettingsChanged(
            LedSettings(
                selectedPackages = setOf("com.whatsapp"),
                lowBatteryEnabled = false
            )
        )

        coordinator.onNotificationPosted("k1", "com.other.app")
        advanceTimeBy(50)
        runCurrent()
        assertEquals(ActiveLedMode.NONE, coordinator.activeMode.value)
        assertTrue(hardware.calls.isEmpty())

        coordinator.onNotificationPosted("k2", "com.whatsapp")
        advanceTimeBy(50)
        runCurrent()
        assertEquals(ActiveLedMode.NOTIFICATION, coordinator.activeMode.value)
        assertTrue(hardware.calls.isNotEmpty())
        coordinator.shutdown()
    }

    @Test
    fun `unlocking device stops notification light and resumes low battery`() = runTest {
        val hardware = FakeLedHardware()
        val coordinator = LedStateCoordinator(backgroundScope, hardware)
        coordinator.onSettingsChanged(
            LedSettings(
                selectedPackages = setOf("com.whatsapp"),
                lowBatteryEnabled = true,
                lowBatteryThreshold = 20,
                screenOnEnabled = true
            )
        )
        coordinator.onBatteryStateChanged(level = 15, charging = false)
        advanceTimeBy(50)
        runCurrent()
        assertEquals(ActiveLedMode.LOW_BATTERY, coordinator.activeMode.value)

        // Notification overrides low battery
        coordinator.onNotificationPosted("k1", "com.whatsapp")
        advanceTimeBy(50)
        runCurrent()
        assertEquals(ActiveLedMode.NOTIFICATION, coordinator.activeMode.value)

        // Unlocking marks notification seen and falls back to low battery
        coordinator.onDeviceUnlocked()
        advanceTimeBy(50)
        runCurrent()
        assertEquals(ActiveLedMode.LOW_BATTERY, coordinator.activeMode.value)
        coordinator.shutdown()
    }

    @Test
    fun `low battery uses blinking breath capped at 45 pct and stops when charging`() = runTest {
        val hardware = FakeLedHardware()
        val coordinator = LedStateCoordinator(backgroundScope, hardware)
        coordinator.onSettingsChanged(
            LedSettings(
                notificationLightEnabled = false,
                masterBrightness = 1.0f,
                lowBatteryEnabled = true,
                lowBatteryThreshold = 20,
                screenOnEnabled = false
            )
        )

        coordinator.onScreenStateChanged(screenOn = false)
        coordinator.onBatteryStateChanged(level = 18, charging = false)
        advanceTimeBy(50)
        runCurrent()
        assertEquals(ActiveLedMode.LOW_BATTERY, coordinator.activeMode.value)
        assertEquals(LedStateCoordinator.FLASH_MODE_BREATH, hardware.calls.last().flashMode)
        val expectedCappedRed = MiuiLightsBinder.scaleColorBrightness(
            LedSettings.LOW_BATTERY_RED_ARGB,
            LedSettings.LOW_BATTERY_MAX_BRIGHTNESS
        )
        assertEquals(expectedCappedRed, hardware.calls.last().colorArgb)

        // Screen turns ON -> low battery pauses
        coordinator.onScreenStateChanged(screenOn = true)
        runCurrent()
        assertEquals(ActiveLedMode.NONE, coordinator.activeMode.value)

        // Screen turns OFF -> low battery resumes
        coordinator.onScreenStateChanged(screenOn = false)
        advanceTimeBy(50)
        runCurrent()
        assertEquals(ActiveLedMode.LOW_BATTERY, coordinator.activeMode.value)

        // Charging starts -> low battery turns off
        coordinator.onBatteryStateChanged(level = 18, charging = true)
        runCurrent()
        assertEquals(ActiveLedMode.NONE, coordinator.activeMode.value)
        coordinator.shutdown()
    }

    @Test
    fun `single shot notification stops after one blinkSpeedMs cycle when repeatUntilSeen is false`() = runTest {
        val hardware = FakeLedHardware()
        val coordinator = LedStateCoordinator(backgroundScope, hardware)
        coordinator.onSettingsChanged(
            LedSettings(
                selectedPackages = setOf("com.whatsapp"),
                lightingBehavior = LightingBehavior.BLINKING,
                blinkSpeedMs = 1000,
                repeatUntilSeen = false,
                lowBatteryEnabled = false
            )
        )

        coordinator.onNotificationPosted("k1", "com.whatsapp")
        advanceTimeBy(50)
        runCurrent()
        assertEquals(ActiveLedMode.NOTIFICATION, coordinator.activeMode.value)
        val (expectedOn, expectedOff) = LedStateCoordinator.packBreathTimings(1000)
        assertEquals(LedStateCoordinator.FLASH_MODE_BREATH, hardware.calls.first().flashMode)
        assertEquals(expectedOn, hardware.calls.first().onMs)
        assertEquals(expectedOff, hardware.calls.first().offMs)

        advanceTimeBy(1050)
        runCurrent()
        assertEquals(ActiveLedMode.NONE, coordinator.activeMode.value)
        coordinator.shutdown()
    }

    @Test
    fun `refresh tick re-dispatches and auto-stop timeout stops alert`() = runTest {
        var unlocked = false
        var refreshScheduled = 0
        var autoStopScheduled = 0
        val hardware = FakeLedHardware()
        val coordinator = LedStateCoordinator(
            scope = backgroundScope,
            hardware = hardware,
            onScheduleRefresh = { refreshScheduled++ },
            onScheduleAutoStop = { autoStopScheduled++ },
            isDeviceUnlocked = { unlocked }
        )
        coordinator.onSettingsChanged(
            LedSettings(
                selectedPackages = setOf("com.whatsapp"),
                lightingBehavior = LightingBehavior.BLINKING,
                blinkSpeedMs = 800,
                autoStopTimeoutMinutes = 30,
                screenOnEnabled = false,
                repeatUntilSeen = true,
                lowBatteryEnabled = false
            )
        )

        coordinator.onNotificationPosted("k2", "com.whatsapp")
        advanceTimeBy(50)
        runCurrent()
        assertEquals(ActiveLedMode.NOTIFICATION, coordinator.activeMode.value)
        assertEquals(1, hardware.calls.size)
        assertEquals(1, refreshScheduled)
        assertEquals(1, autoStopScheduled)

        // Refresh alarm tick re-dispatches and reschedules
        coordinator.onRefreshTick()
        advanceTimeBy(50)
        runCurrent()
        assertEquals(2, hardware.calls.size)
        assertEquals(2, refreshScheduled)

        // Auto-stop timeout clears alert
        coordinator.onAutoStopTimeout()
        runCurrent()
        assertEquals(ActiveLedMode.NONE, coordinator.activeMode.value)
        coordinator.shutdown()
    }

    @Test
    fun `dnd suppresses alerts and low battery then resumes low battery when dnd ends`() = runTest {
        val hardware = FakeLedHardware()
        val coordinator = LedStateCoordinator(backgroundScope, hardware)
        coordinator.onSettingsChanged(
            LedSettings(
                selectedPackages = setOf("com.whatsapp"),
                lowBatteryEnabled = true,
                lowBatteryThreshold = 20,
                screenOnEnabled = true
            )
        )
        coordinator.onBatteryStateChanged(level = 15, charging = false)
        advanceTimeBy(50)
        runCurrent()
        assertEquals(ActiveLedMode.LOW_BATTERY, coordinator.activeMode.value)

        // DND ON -> pauses low battery and ignores notifications
        coordinator.onDndStateChanged(true)
        runCurrent()
        assertEquals(ActiveLedMode.NONE, coordinator.activeMode.value)

        coordinator.onNotificationPosted("k1", "com.whatsapp")
        advanceTimeBy(50)
        runCurrent()
        assertEquals(ActiveLedMode.NONE, coordinator.activeMode.value)

        // DND OFF -> low battery resumes
        coordinator.onDndStateChanged(false)
        advanceTimeBy(50)
        runCurrent()
        assertEquals(ActiveLedMode.LOW_BATTERY, coordinator.activeMode.value)
        coordinator.shutdown()
    }

    @Test
    fun `missed call uses white and takes priority over notification and low battery`() = runTest {
        val hardware = FakeLedHardware()
        val coordinator = LedStateCoordinator(backgroundScope, hardware)
        coordinator.onSettingsChanged(
            LedSettings(
                selectedPackages = setOf("com.whatsapp"),
                masterColorArgb = 0xFF00AAFF.toInt(),
                masterBrightness = 1.0f,
                lowBatteryEnabled = true,
                lowBatteryThreshold = 20,
                screenOnEnabled = true
            )
        )

        coordinator.onBatteryStateChanged(level = 15, charging = false)
        advanceTimeBy(50)
        runCurrent()
        assertEquals(ActiveLedMode.LOW_BATTERY, coordinator.activeMode.value)

        coordinator.onNotificationPosted("n1", "com.whatsapp")
        advanceTimeBy(50)
        runCurrent()
        assertEquals(ActiveLedMode.NOTIFICATION, coordinator.activeMode.value)

        coordinator.onMissedCallPosted("m1")
        advanceTimeBy(50)
        runCurrent()
        assertEquals(ActiveLedMode.MISSED_CALL, coordinator.activeMode.value)
        assertEquals(LedStateCoordinator.MISSED_CALL_WHITE_ARGB, hardware.calls.last().colorArgb)

        coordinator.onNotificationPosted("n2", "com.whatsapp")
        advanceTimeBy(50)
        runCurrent()
        assertEquals(ActiveLedMode.MISSED_CALL, coordinator.activeMode.value)

        coordinator.onNotificationRemoved("m1")
        advanceTimeBy(50)
        runCurrent()
        assertEquals(ActiveLedMode.NOTIFICATION, coordinator.activeMode.value)

        coordinator.onNotificationRemoved("n1")
        coordinator.onNotificationRemoved("n2")
        advanceTimeBy(50)
        runCurrent()
        assertEquals(ActiveLedMode.LOW_BATTERY, coordinator.activeMode.value)
        coordinator.shutdown()
    }
}
