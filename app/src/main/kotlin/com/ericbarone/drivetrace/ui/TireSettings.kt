package com.ericbarone.drivetrace.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import com.ericbarone.drivetrace.obd.Position
import com.ericbarone.drivetrace.obd.RotationPattern
import com.ericbarone.drivetrace.obd.Tire
import com.ericbarone.drivetrace.obd.TireCalibration
import com.ericbarone.drivetrace.obd.TireLayout
import com.ericbarone.drivetrace.obd.TireScale
import com.ericbarone.drivetrace.obd.TireStatus
import com.ericbarone.drivetrace.service.TireHistory
import com.ericbarone.drivetrace.service.TireNotifier
import com.ericbarone.drivetrace.ui.components.Caption
import com.ericbarone.drivetrace.ui.components.InstrumentPanel
import com.ericbarone.drivetrace.ui.components.NoteField
import com.ericbarone.drivetrace.ui.components.SecondaryAction
import com.ericbarone.drivetrace.ui.theme.Chalk
import com.ericbarone.drivetrace.ui.theme.LocalReadoutType
import com.ericbarone.drivetrace.ui.theme.Mist
import com.ericbarone.drivetrace.ui.theme.Slate
import com.ericbarone.drivetrace.ui.theme.Space

/**
 * Settings > Tires: which corner each module slot is, which physical tire (1 to 4) sits where, the
 * rotation helper (forward cross by default), the pressure trend per tire, and a calibration from a
 * gauge that fixes both the slot order and the pressure scale. See [TireLayout] for the two ways a
 * module can behave after a rotation.
 */
@Composable
internal fun TiresSection() {
    val context = LocalContext.current
    val type = LocalReadoutType.current
    var version by remember { mutableStateOf(0) }
    val layout = remember(version) { TireNotifier.layout(context) }
    val last = remember(version) { TireNotifier.lastReading(context) }
    var showPatterns by remember { mutableStateOf(false) }
    var showCalibration by remember { mutableStateOf(false) }

    InstrumentPanel(
        modifier = Modifier.fillMaxWidth(),
        contentPadding = PaddingValues(horizontal = Space.lg, vertical = Space.md),
    ) {
        Text(
            if (layout.verified) "Slot order checked against a gauge" else "Slot order is a guess until calibrated",
            style = type.small, color = Mist,
        )
        Spacer(Modifier.height(Space.xs))
        val since = System.currentTimeMillis() - 21 * 86_400_000L
        for (position in Position.values()) {
            val slot = Tire.values().first { layout.positionOf(it) == position }
            val number = layout.tireNumber(slot)
            val slope = TireHistory.slopePsiPerWeek(TireHistory.points(context, number, since))
            val trend = slope?.let { " | ${if (it >= 0) "+" else ""}${TireStatus.fmt(it)} psi/week" } ?: ""
            val now = last?.psi?.get(slot)?.let { " | ${TireStatus.fmt(it)} psi" } ?: ""
            Text("${position.spoken}: tire $number$now$trend", style = type.unit, color = Chalk, maxLines = 2)
        }
        Spacer(Modifier.height(Space.sm))
        Caption(
            "Tire numbers follow each tire through rotations, so a slow leak is tracked on the tire, " +
                "not the corner. The trend needs about three days of driving.",
        )
    }

    SecondaryAction(
        text = "Rotated my tires (forward cross)",
        onClick = {
            TireNotifier.saveLayout(context, layout.rotated(RotationPattern.FORWARD_CROSS))
            version++
        },
        modifier = Modifier.fillMaxWidth(),
    )
    SecondaryAction(
        text = if (showPatterns) "Hide other patterns" else "Other rotation pattern",
        onClick = { showPatterns = !showPatterns },
        modifier = Modifier.fillMaxWidth(),
    )
    if (showPatterns) {
        for (pattern in RotationPattern.values().filter { it != RotationPattern.FORWARD_CROSS }) {
            SecondaryAction(
                text = pattern.label,
                onClick = {
                    TireNotifier.saveLayout(context, layout.rotated(pattern))
                    showPatterns = false
                    version++
                },
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }

    ToggleRow(
        checked = layout.followsSensor,
        onToggle = { TireNotifier.saveLayout(context, layout.copy(followsSensor = it)); version++ },
        title = "Module follows the sensor",
        detail = "Off: the module relearns positions after a rotation. On: it keeps reporting by sensor, " +
            "so a rotation moves the labels. Check a gauge against the card after a rotation to see which.",
    )

    SecondaryAction(
        text = if (showCalibration) "Close calibration" else "Calibrate from a gauge",
        onClick = { showCalibration = !showCalibration },
        modifier = Modifier.fillMaxWidth(),
    )
    if (showCalibration) {
        CalibrationPanel(layout, last) { version++; showCalibration = false }
    }
}

@Composable
private fun CalibrationPanel(layout: TireLayout, last: com.ericbarone.drivetrace.obd.TireReading?, onDone: () -> Unit) {
    val context = LocalContext.current
    val type = LocalReadoutType.current
    val entries = remember { Position.values().associateWith { mutableStateOf("") } }
    var message by remember { mutableStateOf("") }
    InstrumentPanel(
        modifier = Modifier.fillMaxWidth(),
        contentPadding = PaddingValues(horizontal = Space.lg, vertical = Space.md),
    ) {
        Caption(
            "Right after a drive (before stopping the engine matters less than doing it soon), gauge each tire " +
                "and enter the psi. The tires should differ by 2 psi or more so they can be told apart: set them " +
                "to, say, 33, 34, 36 and 37 first. This uses the reading from the end of that drive.",
        )
        Spacer(Modifier.height(Space.sm))
        for (position in Position.values()) {
            Text(position.spoken, style = type.unit, color = Slate)
            NoteField(
                value = entries.getValue(position).value,
                onValueChange = { entries.getValue(position).value = it },
                placeholder = "psi",
                maxLength = 5,
            )
        }
        Spacer(Modifier.height(Space.sm))
        Row(horizontalArrangement = Arrangement.spacedBy(Space.md)) {
            SecondaryAction(
                text = "Match and save",
                onClick = {
                    val gauge = entries.mapValues { it.value.value.trim().toDoubleOrNull() }
                    val counts = last?.psi?.mapValues { (_, psi) -> Math.round(psi / TireScale.psiPerCount).toInt() }
                    when {
                        last == null || counts == null -> message = "No stored reading yet. Drive first."
                        gauge.values.any { it == null || it <= 0.0 } -> message = "Enter all four pressures."
                        else -> {
                            val fit = TireCalibration.fit(counts, gauge.mapValues { it.value!! })
                            when {
                                fit == null -> message = "Could not match those numbers."
                                fit.ambiguous -> message = "Two orderings fit about equally. Set the tires further apart and try again."
                                else -> {
                                    TireNotifier.saveLayout(
                                        context,
                                        layout.copy(slotPosition = fit.slotPosition, followsSensor = false, verified = true),
                                    )
                                    TireNotifier.saveScale(context, fit.psiPerCount)
                                    message = "Saved: ${TireStatus.fmt(fit.psiPerCount)} psi per count."
                                    onDone()
                                }
                            }
                        }
                    }
                },
                minHeight = Space.compactTarget,
            )
        }
        if (message.isNotBlank()) Caption(message)
    }
}
