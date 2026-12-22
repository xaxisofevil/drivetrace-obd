package com.ericbarone.drivetrace.obd

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TireStatusTest {
    private fun replies(vararg raw: Pair<String, String>) =
        raw.map { (did, r) -> TpmsReply("HS", "720", "22$did", r) }

    // Raw replies from the 2026-12-21 drive.
    private val moving = replies(
        "2A05" to "72804622A05B7", "2A06" to "72804622A06B6", "2A07" to "72804622A07B1", "2A08" to "72804622A08B8",
        "2A0A" to "72804622A0A47", "2A0B" to "72804622A0B4A", "2A0C" to "72804622A0C48", "2A0D" to "72804622A0D4D",
    )
    private val parked = replies(
        "2A05" to "72804622A0500", "2A06" to "72804622A0600", "2A07" to "72804622A0700", "2A08" to "72804622A0800",
    )

    @Test fun readsOneDataByte() {
        assertEquals(0xB7, TireStatus.dataByte("72804622A05B7", "2A05"))
        assertEquals(0xB7, TireStatus.dataByte("72804622A05B7\r", "2A05"))
        assertNull(TireStatus.dataByte("72E037F2231", "2A05"))
        assertNull(TireStatus.dataByte("72804622A05B7", "2A06"))
        assertNull(TireStatus.dataByte("", "2A05"))
    }

    @Test fun decodesMovingReading() {
        val (outcome, reading) = TireStatus.decode(moving, 1L)
        assertEquals(TireOutcome.OK, outcome)
        assertEquals(183 * TireScale.DEFAULT_PSI_PER_COUNT, reading!!.psi.getValue(Tire.SLOT_1), 1e-9)
        assertEquals(0x47 + TireScale.DEFAULT_TEMP_OFFSET_C, reading.tempC.getValue(Tire.SLOT_1), 1e-9)
    }

    @Test fun allZeroMeansAsleep() {
        assertEquals(TireOutcome.ASLEEP to null, TireStatus.decode(parked, 1L))
    }

    @Test fun missingRepliesAreSilent() {
        assertEquals(TireOutcome.SILENT to null, TireStatus.decode(emptyList(), 1L))
    }

    @Test fun evenTiresRaiseNothing() {
        val reading = TireStatus.decode(moving, 1L).second!!
        assertTrue(TireStatus.alerts(reading, null).isEmpty())
    }

    @Test fun correctionMovesWarmTiresDownAndColdOnesUp() {
        assertTrue(TireStatus.corrected(36.0, 35.0) < 36.0)
        assertTrue(TireStatus.corrected(36.0, 5.0) > 36.0)
        assertEquals(36.0, TireStatus.corrected(36.0, 20.0), 1e-9)
        assertEquals(36.0, TireStatus.corrected(36.0, null), 1e-9)
    }

    @Test fun lowAndLaggingAreCalled() {
        val base = TireStatus.decode(moving, 1L).second!!
        val low = base.copy(psi = base.psi + (Tire.SLOT_4 to 24.0))
        assertEquals(AlertKind.LOW, TireStatus.alerts(low, null).single().kind)
        val lag = base.copy(psi = base.psi + (Tire.SLOT_4 to base.psi.getValue(Tire.SLOT_4) - 4.0))
        assertEquals(AlertKind.LAGGING, TireStatus.alerts(lag, null).single().kind)
    }

    @Test fun fallingNeedsAnEarlierReading() {
        val first = TireStatus.decode(moving, 1L).second!!
        val later = first.copy(psi = first.psi + (Tire.SLOT_2 to first.psi.getValue(Tire.SLOT_2) - 1.6))
        assertTrue(TireStatus.alerts(later, later).isEmpty())
        val alert = TireStatus.alerts(later, first).single()
        assertEquals(Tire.SLOT_2, alert.tire)
        assertEquals(AlertKind.FALLING, alert.kind)
    }

    @Test fun warmingUpIsNotAFall() {
        val first = TireStatus.decode(moving, 1L).second!!
        // Same gas, 10 C warmer: pressure rises about 1 psi and must not read as a gain or a loss.
        val warmer = first.copy(
            psi = first.psi.mapValues { (t, p) -> (p + 14.7) * (first.tempC.getValue(t) + 10 + 273.15) / (first.tempC.getValue(t) + 273.15) - 14.7 },
            tempC = first.tempC.mapValues { it.value + 10 },
        )
        assertTrue(TireStatus.alerts(warmer, first).isEmpty())
    }

    @Test fun hotTireIsCalled() {
        val base = TireStatus.decode(moving, 1L).second!!
        val hot = base.copy(tempC = base.tempC + (Tire.SLOT_3 to base.tempC.getValue(Tire.SLOT_3) + 15.0))
        // The hot tire also reads low once corrected to 20 C, so more than one alert is right.
        val alerts = TireStatus.alerts(hot, null)
        assertTrue(alerts.any { it.kind == AlertKind.HOT && it.tire == Tire.SLOT_3 })
        assertTrue(alerts.all { it.tire == Tire.SLOT_3 })
    }

    @Test fun storeRoundTrips() {
        val reading = TireStatus.decode(moving, 42L).second!!
        assertEquals(reading, TireStatus.parse(TireStatus.encode(reading)))
        assertNull(TireStatus.parse("garbage"))
        assertNotNull(TireStatus.sentence(TireOutcome.OK, reading, emptyList()))
    }

    @Test fun sentenceMentionsAlertsAndAge() {
        val reading = TireStatus.decode(moving, 1L).second!!
        val alert = TireAlert(Tire.SLOT_4, AlertKind.LOW, "rear left is low at 28.0 psi")
        val text = TireStatus.sentence(TireOutcome.OK, reading, listOf(alert), 5 * 60_000L)
        assertTrue("Rear left is low at 28.0 psi." in text)
        assertTrue("5 minutes old" in text)
    }

    @Test fun forwardCrossMovesFrontsBackAndRearsAcross() {
        val rotated = TireLayout.DEFAULT.rotated(RotationPattern.FORWARD_CROSS)
        // Defaults: RR=1 FR=2 RL=3 FL=4.
        assertEquals(4, rotated.tireAt.getValue(Position.REAR_LEFT))
        assertEquals(2, rotated.tireAt.getValue(Position.REAR_RIGHT))
        assertEquals(3, rotated.tireAt.getValue(Position.FRONT_RIGHT))
        assertEquals(1, rotated.tireAt.getValue(Position.FRONT_LEFT))
        // The module relearns by default, so the slot keeps its corner and the tire under it changes.
        assertEquals(Position.REAR_RIGHT, rotated.positionOf(Tire.SLOT_1))
        assertEquals(2, rotated.tireNumber(Tire.SLOT_1))
    }

    @Test fun sensorFollowingModuleMovesTheLabel() {
        val rotated = TireLayout.DEFAULT.copy(followsSensor = true).rotated(RotationPattern.FORWARD_CROSS)
        assertEquals(Position.FRONT_LEFT, rotated.positionOf(Tire.SLOT_1))
        assertEquals(1, rotated.tireNumber(Tire.SLOT_1))
    }

    @Test fun everyPatternIsAPermutation() {
        for (pattern in RotationPattern.values()) {
            assertEquals(pattern.name, Position.values().toSet(), Position.values().map { pattern.destination(it) }.toSet())
        }
    }

    @Test fun fourRotationsOfSidePatternReturnHome() {
        var layout = TireLayout.DEFAULT
        repeat(2) { layout = layout.rotated(RotationPattern.SIDE_TO_SIDE) }
        assertEquals(TireLayout.DEFAULT.tireAt, layout.tireAt)
    }

    @Test fun layoutRoundTrips() {
        val layout = TireLayout.DEFAULT.rotated(RotationPattern.X_PATTERN).copy(verified = true, followsSensor = true)
        assertEquals(layout, TireLayout.parse(layout.encode()))
        assertEquals(TireLayout.DEFAULT, TireLayout.parse("nonsense"))
    }

    @Test fun gaugeFitFindsSlotOrderAndScale() {
        // Truth: slot 1 = RR 33, slot 2 = FL 35, slot 3 = RL 31, slot 4 = FR 37 at 0.19 psi per count.
        val k = 0.19
        val counts = mapOf(Tire.SLOT_1 to (33 / k).toInt(), Tire.SLOT_2 to (35 / k).toInt(), Tire.SLOT_3 to (31 / k).toInt(), Tire.SLOT_4 to (37 / k).toInt())
        val gauge = mapOf(Position.REAR_RIGHT to 33.0, Position.FRONT_LEFT to 35.0, Position.REAR_LEFT to 31.0, Position.FRONT_RIGHT to 37.0)
        val fit = TireCalibration.fit(counts, gauge)!!
        assertEquals(listOf(Position.REAR_RIGHT, Position.FRONT_LEFT, Position.REAR_LEFT, Position.FRONT_RIGHT), fit.slotPosition)
        assertEquals(k, fit.psiPerCount, 0.01)
        assertFalse(fit.ambiguous)
    }

    @Test fun nearlyEqualPressuresAreAmbiguous() {
        val counts = mapOf(Tire.SLOT_1 to 180, Tire.SLOT_2 to 181, Tire.SLOT_3 to 180, Tire.SLOT_4 to 181)
        val gauge = mapOf(Position.FRONT_LEFT to 35.0, Position.FRONT_RIGHT to 35.2, Position.REAR_RIGHT to 35.0, Position.REAR_LEFT to 35.2)
        assertTrue(TireCalibration.fit(counts, gauge)!!.ambiguous)
    }
}
