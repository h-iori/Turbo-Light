package com.ioristudios.turbolight.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

private val PresetColors = listOf(
    0xFFFF0000.toInt(), // Red
    0xFFFF6D00.toInt(), // Orange
    0xFFFFD600.toInt(), // Yellow
    0xFF00E676.toInt(), // Green
    0xFF00E5FF.toInt(), // Cyan
    0xFF00AAFF.toInt(), // Sky Blue
    0xFF2979FF.toInt(), // Royal Blue
    0xFFD500F9.toInt(), // Purple
    0xFFFF4081.toInt(), // Pink
    0xFFFFFFFF.toInt()  // White
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun RgbColorPickerDialog(
    initialColorArgb: Int,
    onDismiss: () -> Unit,
    onConfirm: (Int) -> Unit
) {
    var red by remember { mutableIntStateOf((initialColorArgb ushr 16) and 0xFF) }
    var green by remember { mutableIntStateOf((initialColorArgb ushr 8) and 0xFF) }
    var blue by remember { mutableIntStateOf(initialColorArgb and 0xFF) }

    val previewArgb = (0xFF shl 24) or (red shl 16) or (green shl 8) or blue
    val hexString = String.format("#%02X%02X%02X", red, green, blue)

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Select LED Colour") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Box(
                        modifier = Modifier
                            .size(44.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(Color(previewArgb))
                            .border(1.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(12.dp))
                    )
                    Text(
                        text = hexString,
                        style = MaterialTheme.typography.titleMedium
                    )
                }

                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    PresetColors.forEach { preset ->
                        val isSelected = preset == previewArgb
                        Box(
                            modifier = Modifier
                                .size(32.dp)
                                .clip(CircleShape)
                                .background(Color(preset))
                                .border(
                                    width = if (isSelected) 3.dp else 1.dp,
                                    color = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline,
                                    shape = CircleShape
                                )
                                .clickable {
                                    red = (preset ushr 16) and 0xFF
                                    green = (preset ushr 8) and 0xFF
                                    blue = preset and 0xFF
                                }
                        )
                    }
                }

                Spacer(modifier = Modifier.height(4.dp))

                ChannelSlider("Red", red, Color(0xFFE53935)) { red = it }
                ChannelSlider("Green", green, Color(0xFF43A047)) { green = it }
                ChannelSlider("Blue", blue, Color(0xFF1E88E5)) { blue = it }
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(previewArgb) }) {
                Text("Apply")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        }
    )
}

@Composable
private fun ChannelSlider(
    label: String,
    value: Int,
    tint: Color,
    onChange: (Int) -> Unit
) {
    Column {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(label, style = MaterialTheme.typography.bodySmall)
            Text(value.toString(), style = MaterialTheme.typography.bodySmall)
        }
        Slider(
            value = value.toFloat(),
            onValueChange = { onChange(it.toInt().coerceIn(0, 255)) },
            valueRange = 0f..255f,
            colors = SliderDefaults.colors(thumbColor = tint, activeTrackColor = tint)
        )
    }
}
