<p align="center">
  <img src="app/src/main/res/mipmap-xxxhdpi/ic_launcher.png" alt="Turbo Light App Icon" width="104" />
</p>

<h1 align="center">Turbo Light</h1>

<p align="center">
  A lightweight, unprivileged Android utility for Xiaomi HyperOS devices that turns the rear camera ring LED into a customizable notification, missed-call, and low-battery indicator — <strong>without root or Shizuku</strong>.
</p>

---

## Overview

**Turbo Light** (`com.ioristudios.turbolight`) interfaces directly with Xiaomi HyperOS's `miui.lights.ILightsManager` system binder (`setCustomLight`) to drive the hardware camera ring LED. Verified on **Redmi Turbo 5**, it runs cleanly via a system-bound `NotificationListenerService` without needing a persistent foreground notification.

## Features

- **Priority-Based LED Arbitration**
  1. **Missed Calls** *(Highest Priority)* — White LED alert for missed calls.
  2. **App Notifications** — Customizable per-app selection and RGB color.
  3. **Low Battery** *(Lowest Priority)* — Steady red indicator when battery drops at or below a configurable threshold (default `20%`) and the device is not charging.
- **Full Lighting Customization**
  - Custom RGB color picker for notification alerts.
  - Brightness scaling (`5%` – `100%`).
  - **Blinking** or **Steady** lighting modes with adjustable blink speed (`400 ms` – `4000 ms`).
- **Smart Screen & Unlock Awareness**
  - Optionally disable LED alerts while the screen is on or the device is unlocked.
  - **Repeat Until Seen** mode to keep alerting until notifications are dismissed or the device is unlocked.
- **Built-in Diagnostics & Live Test**
  - Displays `miui.lights.ILightsManager` binder availability, Notification Access status, and Battery Optimization status.
  - One-tap **Test LED** button to preview your current color, brightness, and blink pattern.
- **No Root & No Foreground Notification**
  - Uses unprivileged `IBinder` transactions and persists across reboots via `BootReceiver`.

## Requirements

- **OS:** Android 10+ (`minSdk 29`, `targetSdk 35`)
- **Device:** Xiaomi / Redmi / POCO device running HyperOS with `miui.lights.ILightsManager` (verified on **Redmi Turbo 5**)
- **Permissions / Setup:**
  - **Notification Access** (required to detect incoming/cleared notifications and missed calls)
  - **Unrestricted Battery Usage** & **Autostart** (recommended on HyperOS so the listener stays active in the background)

## Project Structure

```text
app/src/main/java/com/ioristudios/turbolight/
├── MainActivity.kt                        # Entry point, permission checks, and Compose host
├── data/
│   ├── LedSettings.kt                     # Settings data model & defaults
│   ├── SettingsRepository.kt              # Jetpack DataStore persistence
│   └── InstalledAppsRepository.kt         # Installed launchable apps loader
├── lights/
│   ├── MiuiLightsBinder.kt                # Unprivileged IBinder client for miui.lights.ILightsManager
│   └── LedStateCoordinator.kt             # Priority arbitration & LED lifecycle state machine
├── service/
│   ├── LedNotificationListenerService.kt  # Notification, screen, unlock, and battery event listener
│   └── BootReceiver.kt                    # Re-binds listener on boot and package update
└── ui/
    ├── DashboardScreen.kt                 # Main Material 3 settings & diagnostics dashboard
    ├── AppPickerScreen.kt                 # Per-app notification filter selector
    ├── ColorPickerDialog.kt               # RGB color picker dialog
    └── Theme.kt                           # Material 3 Compose theme
```

## Tech Stack

- **Language:** Kotlin (`2.0.21`), JVM 17
- **UI:** Jetpack Compose + Material 3
- **Persistence:** Jetpack DataStore Preferences (`1.1.1`)
- **Concurrency:** Kotlin Coroutines & `StateFlow`
- **Build System:** Gradle (`com.android.application` `8.7.3`, `compileSdk 35`)
- **Testing:** JUnit 4 & `kotlinx-coroutines-test`

## Building & Testing

1. Open the project in **Android Studio** (or ensure Android SDK 35 and JDK 17 are configured).
2. Build a debug APK or run unit tests using Gradle:

```bash
# Build debug APK
gradle assembleDebug

# Run unit tests
gradle testDebugUnitTest
```

*(If using the Gradle wrapper, run `./gradlew` on macOS/Linux or `gradlew.bat` on Windows.)*

## Permissions Used

| Permission | Purpose |
| --- | --- |
| `BIND_NOTIFICATION_LISTENER_SERVICE` | Listen for notifications and missed calls to trigger/clear the LED |
| `RECEIVE_BOOT_COMPLETED` | Re-initialize the listener service after device reboot |
| `QUERY_ALL_PACKAGES` | List installed apps in the App Picker so you can choose which apps trigger the LED |
