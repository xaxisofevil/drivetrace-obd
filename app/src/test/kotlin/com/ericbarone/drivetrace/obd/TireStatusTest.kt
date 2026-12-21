package com.ericbarone.drivetrace.obd

import org.junit.Assert.assertEquals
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
        assertEquals(183 * TireScale.PSI_PER_COUNT, reading!!.psi.getValue(Tire.FRONT_LEFT), 1e-9)
        assertEquals(0x47 + TireScale.TEMP_OFFSET_C, reading.tempC.getValue(Tire.FRONT_LEFT), 1e-9)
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

    @Test fun lowAndLaggingAreCalled() {
        val base = TireStatus.decode(moving, 1L).second!!
        val low = base.copy(psi = base.psi + (Tire.REAR_LEFT to 28.0))
        assertEquals(AlertKind.LOW, TireStatus.alerts(low, null).single().kind)
        val lag = base.copy(psi = base.psi + (Tire.REAR_LEFT to base.psi.getValue(Tire.REAR_LEFT) - 3.5))
        assertEquals(AlertKind.LAGGING, TireStatus.alerts(lag, null).single().kind)
    }

    @Test fun fallingNeedsAnEarlierReading() {
        val first = TireStatus.decode(moving, 1L).second!!
        val later = first.copy(psi = first.psi + (Tire.FRONT_RIGHT to first.psi.getValue(Tire.FRONT_RIGHT) - 1.6))
        assertTrue(TireStatus.alerts(later, later).isEmpty())
        val alert = TireStatus.alerts(later, first).single()
        assertEquals(Tire.FRONT_RIGHT, alert.tire)
        assertEquals(AlertKind.FALLING, alert.kind)
    }

    @Test fun storeRoundTrips() {
        val reading = TireStatus.decode(moving, 42L).second!!
        assertEquals(reading, TireStatus.parse(TireStatus.encode(reading)))
        assertNull(TireStatus.parse("garbage"))
        assertNotNull(TireStatus.sentence(TireOutcome.OK, reading, emptyList()))
    }

    @Test fun sentenceMentionsAlertsAndAge() {
        val reading = TireStatus.decode(moving, 1L).second!!
        val alert = TireAlert(Tire.REAR_LEFT, AlertKind.LOW, "rear left is low at 28.0 psi")
        val text = TireStatus.sentence(TireOutcome.OK, reading, listOf(alert), 5 * 60_000L)
        assertTrue("Rear left is low at 28.0 psi." in text)
        assertTrue("5 minutes old" in text)
    }
}
