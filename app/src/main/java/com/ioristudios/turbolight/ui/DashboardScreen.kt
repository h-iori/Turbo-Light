package com.ioristudios.turbolight.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.BatteryAlert
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.ioristudios.turbolight.data.LedSettings
import com.ioristudios.turbolight.data.LightingBehavior
import com.ioristudios.turbolight.lights.LedStateCoordinator
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DashboardScreen(
    settings: LedSettings,
    hasUnsavedChanges: Boolean,
    isBinderAvailable: Boolean,
    isNotificationAccessGranted: Boolean,
    isBatteryOptimizationIgnored: Boolean,
    isExactAlarmsGranted: Boolean,
    isTestingLed: Boolean,
    onSaveChanges: () -> Unit,
    onDiscardChanges: () -> Unit,
    onTestLed: () -> Unit,
    onOpenNotificationAccess: () -> Unit,
    onRequestBatteryUnrestricted: () -> Unit,
    onRequestExactAlarms: () -> Unit,
    onOpenAutostartSettings: () -> Unit,
    onOpenAppPicker: () -> Unit,
    onNotificationLightToggle: (Boolean) -> Unit,
    onRepeatUntilSeenToggle: (Boolean) -> Unit,
    onAutoStopTimeoutChange: (Int) -> Unit,
    onMasterColorChange: (Int) -> Unit,
    onMasterBrightnessChange: (Float) -> Unit,
    onLightingBehaviorChange: (LightingBehavior) -> Unit,
    onBlinkSpeedChange: (Int) -> Unit,
    onScreenOnToggle: (Boolean) -> Unit,
    onLowBatteryToggle: (Boolean) -> Unit,
    onLowBatteryThresholdChange: (Int) -> Unit
) {
    var showColorPicker by remember { mutableStateOf(false) }

    if (showColorPicker) {
        RgbColorPickerDialog(
            initialColorArgb = settings.masterColorArgb,
            onDismiss = { showColorPicker = false },
            onConfirm = { newColor ->
                onMasterColorChange(newColor)
                showColorPicker = false
            }
        )
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Turbo Light") },
                actions = {
                    if (hasUnsavedChanges) {
                        TextButton(onClick = onSaveChanges) {
                            Text("Save", fontWeight = FontWeight.Bold)
                        }
                    }
                }
            )
        },
        bottomBar = {
            Surface(
                tonalElevation = 3.dp,
                shadowElevation = 6.dp
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .navigationBarsPadding()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (hasUnsavedChanges) {
                        OutlinedButton(
                            onClick = onDiscardChanges,
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Discard")
                        }
                    }
                    Button(
                        onClick = onSaveChanges,
                        enabled = hasUnsavedChanges,
                        modifier = Modifier.weight(2f)
                    ) {
                        Text(if (hasUnsavedChanges) "Save Changes" else "Saved")
                    }
                }
            }
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            // 1. System Status & Quick Test
            SectionCard(title = "System & Diagnostics", icon = Icons.Default.Settings) {
                StatusRow(
                    label = "HyperOS Ring Binder",
                    ok = isBinderAvailable,
                    okText = "Connected",
                    failText = "Unavailable"
                )
                StatusRow(
                    label = "Notification Access",
                    ok = isNotificationAccessGranted,
                    okText = "Granted",
                    failText = "Required",
                    actionLabel = if (!isNotificationAccessGranted) "Grant" else null,
                    onAction = onOpenNotificationAccess
                )
                StatusRow(
                    label = "Battery Unrestricted",
                    ok = isBatteryOptimizationIgnored,
                    okText = "Unrestricted",
                    failText = "Optimize Off",
                    actionLabel = if (!isBatteryOptimizationIgnored) "Allow" else null,
                    onAction = onRequestBatteryUnrestricted
                )
                StatusRow(
                    label = "Exact Alarms (Duty Cycle)",
                    ok = isExactAlarmsGranted,
                    okText = "Granted",
                    failText = "Recommended",
                    actionLabel = if (!isExactAlarmsGranted) "Grant" else null,
                    onAction = onRequestExactAlarms
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text("HyperOS Autostart", style = MaterialTheme.typography.bodyMedium)
                    OutlinedButton(onClick = onOpenAutostartSettings) {
                        Text("Configure")
                    }
                }
                Spacer(modifier = Modifier.height(4.dp))
                Button(
                    onClick = onTestLed,
                    enabled = isBinderAvailable && !isTestingLed,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Icon(Icons.Default.PlayArrow, contentDescription = null)
                    Spacer(modifier = Modifier.size(8.dp))
                    Text(if (isTestingLed) "Testing Ring LED..." else "Test Ring LED (3s)")
                }
            }

            // 2. Master LED Controls
            SectionCard(title = "Master LED Controls", icon = Icons.Default.Settings) {
                LiveRingPreview(
                    colorArgb = settings.masterColorArgb,
                    brightness = settings.masterBrightness,
                    behavior = settings.lightingBehavior,
                    blinkSpeedMs = settings.blinkSpeedMs
                )

                HorizontalDivider()

                // Brightness
                val brightnessPct = (settings.masterBrightness * 100).roundToInt()
                LabeledSlider(
                    label = "LED Brightness",
                    valueText = "$brightnessPct%",
                    value = settings.masterBrightness,
                    valueRange = LedSettings.MIN_BRIGHTNESS..LedSettings.MAX_BRIGHTNESS,
                    onValueChange = onMasterBrightnessChange
                )

                HorizontalDivider()

                // Colour Picker Row
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { showColorPicker = true }
                        .padding(vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column {
                        Text("LED Colour", style = MaterialTheme.typography.bodyLarge)
                        Text(
                            text = String.format("#%06X", settings.masterColorArgb and 0xFFFFFF),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Box(
                        modifier = Modifier
                            .size(34.dp)
                            .clip(CircleShape)
                            .background(Color(settings.masterColorArgb))
                            .border(1.dp, MaterialTheme.colorScheme.outline, CircleShape)
                    )
                }

                HorizontalDivider()

                // Lighting Behaviour
                Text("Lighting Behaviour", style = MaterialTheme.typography.bodyLarge)
                SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                    LightingBehavior.entries.forEachIndexed { index, behavior ->
                        SegmentedButton(
                            selected = settings.lightingBehavior == behavior,
                            onClick = { onLightingBehaviorChange(behavior) },
                            shape = SegmentedButtonDefaults.itemShape(
                                index = index,
                                count = LightingBehavior.entries.size
                            )
                        ) {
                            Text(if (behavior == LightingBehavior.BLINKING) "Blinking" else "Steady")
                        }
                    }
                }

                // Blink Speed (single control: lower = faster, higher = slower, fade-in/fade-out)
                if (settings.lightingBehavior == LightingBehavior.BLINKING) {
                    val speedLabel = when {
                        settings.blinkSpeedMs <= 800 -> "Fast (${settings.blinkSpeedMs} ms)"
                        settings.blinkSpeedMs <= 1800 -> "Medium (${settings.blinkSpeedMs} ms)"
                        else -> "Slow (${settings.blinkSpeedMs} ms)"
                    }
                    LabeledSlider(
                        label = "Blink Speed",
                        valueText = speedLabel,
                        value = settings.blinkSpeedMs.toFloat(),
                        valueRange = LedSettings.MIN_BLINK_SPEED_MS.toFloat()..LedSettings.MAX_BLINK_SPEED_MS.toFloat(),
                        steps = ((LedSettings.MAX_BLINK_SPEED_MS - LedSettings.MIN_BLINK_SPEED_MS) / 100) - 1,
                        onValueChange = { onBlinkSpeedChange((it / 100f).roundToInt() * 100) }
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = "Faster",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text(
                            text = "Slower (Fade-in / Fade-out)",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                HorizontalDivider()

                // Screen ON Behaviour
                SwitchRow(
                    title = "Screen ON Behaviour",
                    subtitle = "Allow LED lighting while the screen is ON",
                    checked = settings.screenOnEnabled,
                    onCheckedChange = onScreenOnToggle
                )
            }

            // 3. Notification Light
            SectionCard(title = "Notification Light", icon = Icons.Default.Notifications) {
                SwitchRow(
                    title = "Enable Notification Light",
                    subtitle = "Light up ring for selected apps",
                    checked = settings.notificationLightEnabled,
                    onCheckedChange = onNotificationLightToggle
                )

                SwitchRow(
                    title = "Repeat Until Seen",
                    subtitle = "Stops when phone is unlocked, dismissed, or screen turns ON (if disabled)",
                    checked = settings.repeatUntilSeen,
                    enabled = settings.notificationLightEnabled,
                    onCheckedChange = onRepeatUntilSeenToggle
                )

                if (settings.repeatUntilSeen) {
                    Text("Auto-Stop Timeout", style = MaterialTheme.typography.bodyLarge)
                    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                        LedSettings.AUTO_STOP_OPTIONS_MINUTES.forEachIndexed { index, mins ->
                            SegmentedButton(
                                selected = settings.autoStopTimeoutMinutes == mins,
                                enabled = settings.notificationLightEnabled,
                                onClick = { onAutoStopTimeoutChange(mins) },
                                shape = SegmentedButtonDefaults.itemShape(
                                    index = index,
                                    count = LedSettings.AUTO_STOP_OPTIONS_MINUTES.size
                                )
                            ) {
                                Text(if (mins == 0) "Off" else "${mins}m")
                            }
                        }
                    }
                }

                HorizontalDivider()

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(enabled = settings.notificationLightEnabled) { onOpenAppPicker() }
                        .padding(vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Selected Apps", style = MaterialTheme.typography.bodyLarge)
                        Text(
                            text = if (settings.selectedPackages.isEmpty()) {
                                "No apps selected — tap to choose"
                            } else {
                                "${settings.selectedPackages.size} app(s) selected"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null)
                }

                Text(
                    text = "Missed calls automatically flash White (no app selection needed). Pauses automatically during Do Not Disturb. Priority: Missed Call > Notification > Low Battery.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            // 4. Low-Battery Indicator
            SectionCard(title = "Low-Battery Indicator", icon = Icons.Default.BatteryAlert) {
                SwitchRow(
                    title = "Enable Low-Battery Light",
                    subtitle = "Blinking red ring when battery drops to threshold",
                    checked = settings.lowBatteryEnabled,
                    onCheckedChange = onLowBatteryToggle
                )

                LabeledSlider(
                    label = "Battery Threshold",
                    valueText = "${settings.lowBatteryThreshold}%",
                    value = settings.lowBatteryThreshold.toFloat(),
                    valueRange = 5f..50f,
                    steps = 44,
                    enabled = settings.lowBatteryEnabled,
                    onValueChange = { onLowBatteryThresholdChange(it.roundToInt()) }
                )

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(14.dp)
                            .clip(CircleShape)
                            .background(Color.Red)
                    )
                    Text(
                        text = "Blinking red (capped at 45% brightness to save power). Respects Screen ON & Do Not Disturb. Stops when charging starts or battery rises above ${settings.lowBatteryThreshold}%. Native HyperOS charging LED is left untouched.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            Spacer(modifier = Modifier.height(16.dp))
        }
    }
}

@Composable
private fun LiveRingPreview(
    colorArgb: Int,
    brightness: Float,
    behavior: LightingBehavior,
    blinkSpeedMs: Int
) {
    var intensity by remember { mutableFloatStateOf(brightness) }

    val currentBehavior by rememberUpdatedState(behavior)
    val currentBlinkSpeedMs by rememberUpdatedState(blinkSpeedMs)
    val currentBrightness by rememberUpdatedState(brightness)

    LaunchedEffect(Unit) {
        val startNanos = System.nanoTime()
        while (true) {
            withFrameNanos { frameNanos ->
                if (currentBehavior == LightingBehavior.STEADY) {
                    intensity = currentBrightness
                } else {
                    val cycleMs = currentBlinkSpeedMs.coerceIn(
                        LedSettings.MIN_BLINK_SPEED_MS,
                        LedSettings.MAX_BLINK_SPEED_MS
                    ).toLong()
                    val elapsedMs = ((frameNanos - startNanos) / 1_000_000L) % cycleMs
                    val progress = elapsedMs.toFloat() / cycleMs.toFloat()
                    intensity = currentBrightness * LedStateCoordinator.computeBreathingEnvelope(progress)
                }
            }
        }
    }

    val baseColor = Color(colorArgb)
    val glowColor = baseColor.copy(alpha = intensity.coerceIn(0f, 1f))
    val modeLabel = if (behavior == LightingBehavior.BLINKING) {
        "Live Simulation • Fade Cycle ${blinkSpeedMs} ms"
    } else {
        "Live Simulation • Steady"
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(Color(0xFF101216))
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Box(
            modifier = Modifier.size(64.dp),
            contentAlignment = Alignment.Center
        ) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                if (intensity > 0.01f) {
                    drawCircle(
                        brush = Brush.radialGradient(
                            colors = listOf(glowColor.copy(alpha = (intensity * 0.55f).coerceIn(0f, 1f)), Color.Transparent)
                        ),
                        radius = size.minDimension * 0.52f
                    )
                }
                // Dark camera module bezel
                drawCircle(
                    color = Color(0xFF1E2229),
                    radius = size.minDimension * 0.36f
                )
                // Base unlit ring track
                drawCircle(
                    color = Color(0xFF2C313A),
                    radius = size.minDimension * 0.38f,
                    style = Stroke(width = 5.dp.toPx())
                )
                // Active glowing ring
                drawCircle(
                    color = glowColor,
                    radius = size.minDimension * 0.38f,
                    style = Stroke(width = 5.dp.toPx())
                )
            }
        }

        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                text = modeLabel,
                style = MaterialTheme.typography.labelLarge,
                color = Color.White
            )
            Text(
                text = "Brightness ${(brightness * 100).roundToInt()}% • ${String.format("#%06X", colorArgb and 0xFFFFFF)}",
                style = MaterialTheme.typography.bodySmall,
                color = Color(0xFFB0B8C4)
            )
        }
    }
}

@Composable
private fun SectionCard(
    title: String,
    icon: ImageVector,
    content: @Composable () -> Unit
) {
    Card(
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold
                )
            }
            content()
        }
    }
}

@Composable
private fun StatusRow(
    label: String,
    ok: Boolean,
    okText: String,
    failText: String,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Icon(
                imageVector = if (ok) Icons.Default.CheckCircle else Icons.Default.Warning,
                contentDescription = null,
                tint = if (ok) Color(0xFF2E7D32) else MaterialTheme.colorScheme.error,
                modifier = Modifier.size(18.dp)
            )
            Text(label, style = MaterialTheme.typography.bodyMedium)
        }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = if (ok) okText else failText,
                style = MaterialTheme.typography.bodySmall,
                color = if (ok) Color(0xFF2E7D32) else MaterialTheme.colorScheme.error
            )
            if (actionLabel != null && onAction != null) {
                OutlinedButton(onClick = onAction) {
                    Text(actionLabel)
                }
            }
        }
    }
}

@Composable
private fun LabeledSlider(
    label: String,
    valueText: String,
    value: Float,
    valueRange: ClosedFloatingPointRange<Float>,
    steps: Int = 0,
    enabled: Boolean = true,
    onValueChange: (Float) -> Unit
) {
    Column {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(label, style = MaterialTheme.typography.bodyLarge)
            Text(
                text = valueText,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.primary
            )
        }
        Slider(
            value = value,
            onValueChange = onValueChange,
            valueRange = valueRange,
            steps = steps,
            enabled = enabled
        )
    }
}

@Composable
private fun SwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    enabled: Boolean = true,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled) { onCheckedChange(!checked) }
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            enabled = enabled
        )
    }
}
