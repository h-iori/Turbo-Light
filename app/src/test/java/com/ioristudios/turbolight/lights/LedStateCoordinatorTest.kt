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
        runCurrent()
        assertEquals(ActiveLedMode.LOW_BATTERY, coordinator.activeMode.value)

        // Notification overrides low battery
        coordinator.onNotificationPosted("k1", "com.whatsapp")
        runCurrent()
        assertEquals(ActiveLedMode.NOTIFICATION, coordinator.activeMode.value)

        // Unlocking marks notification seen and falls back to low battery
        coordinator.onDeviceUnlocked()
        runCurrent()
        assertEquals(ActiveLedMode.LOW_BATTERY, coordinator.activeMode.value)
        coordinator.shutdown()
    }

    @Test
    fun `low battery respects screenOnEnabled and stops when charging`() = runTest {
        val hardware = FakeLedHardware()
        val coordinator = LedStateCoordinator(backgroundScope, hardware)
        coordinator.onSettingsChanged(
            LedSettings(
                notificationLightEnabled = false,
                lowBatteryEnabled = true,
                lowBatteryThreshold = 20,
                screenOnEnabled = false
            )
        )

        coordinator.onScreenStateChanged(screenOn = false)
        coordinator.onBatteryStateChanged(level = 18, charging = false)
        runCurrent()
        assertEquals(ActiveLedMode.LOW_BATTERY, coordinator.activeMode.value)

        // Screen turns ON -> low battery pauses
        coordinator.onScreenStateChanged(screenOn = true)
        runCurrent()
        assertEquals(ActiveLedMode.NONE, coordinator.activeMode.value)

        // Screen turns OFF -> low battery resumes
        coordinator.onScreenStateChanged(screenOn = false)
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
    fun `unlocked device suppresses notification and hardware breathing stops on unlock`() = runTest {
        var unlocked = true
        val hardware = FakeLedHardware()
        val coordinator = LedStateCoordinator(backgroundScope, hardware) { unlocked }
        coordinator.onSettingsChanged(
            LedSettings(
                selectedPackages = setOf("com.whatsapp"),
                lightingBehavior = LightingBehavior.BLINKING,
                blinkSpeedMs = 800,
                screenOnEnabled = false,
                repeatUntilSeen = true,
                lowBatteryEnabled = false
            )
        )

        // While unlocked with screenOnEnabled=false, notification is ignored
        coordinator.onNotificationPosted("k1", "com.whatsapp")
        runCurrent()
        assertEquals(ActiveLedMode.NONE, coordinator.activeMode.value)
        assertTrue(hardware.calls.isEmpty())

        // Lock device -> hardware breathing starts with a single packed call
        unlocked = false
        coordinator.onNotificationPosted("k2", "com.whatsapp")
        advanceTimeBy(50)
        runCurrent()
        assertEquals(ActiveLedMode.NOTIFICATION, coordinator.activeMode.value)
        assertEquals(1, hardware.calls.size)
        assertEquals(LedStateCoordinator.FLASH_MODE_BREATH, hardware.calls.first().flashMode)

        // Unlock stops notification within 150ms slice and calls turnOff
        unlocked = true
        advanceTimeBy(200)
        runCurrent()
        assertEquals(ActiveLedMode.NONE, coordinator.activeMode.value)
        assertTrue(hardware.turnOffCount >= 2)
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

        // Low battery active
        coordinator.onBatteryStateChanged(level = 15, charging = false)
        runCurrent()
        assertEquals(ActiveLedMode.LOW_BATTERY, coordinator.activeMode.value)

        // Notification overrides low battery
        coordinator.onNotificationPosted("n1", "com.whatsapp")
        runCurrent()
        assertEquals(ActiveLedMode.NOTIFICATION, coordinator.activeMode.value)

        // Missed call overrides notification with white color
        coordinator.onMissedCallPosted("m1")
        advanceTimeBy(50)
        runCurrent()
        assertEquals(ActiveLedMode.MISSED_CALL, coordinator.activeMode.value)
        assertEquals(LedStateCoordinator.MISSED_CALL_WHITE_ARGB, hardware.calls.last().colorArgb)

        // Another notification arriving does not override active missed call
        coordinator.onNotificationPosted("n2", "com.whatsapp")
        runCurrent()
        assertEquals(ActiveLedMode.MISSED_CALL, coordinator.activeMode.value)

        // Removing missed call falls back to unseen notification
        coordinator.onNotificationRemoved("m1")
        runCurrent()
        assertEquals(ActiveLedMode.NOTIFICATION, coordinator.activeMode.value)

        // Removing notifications falls back to low battery
        coordinator.onNotificationRemoved("n1")
        coordinator.onNotificationRemoved("n2")
        runCurrent()
        assertEquals(ActiveLedMode.LOW_BATTERY, coordinator.activeMode.value)
        coordinator.shutdown()
    }
}
