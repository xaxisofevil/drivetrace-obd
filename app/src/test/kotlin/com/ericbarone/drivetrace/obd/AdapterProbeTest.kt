package com.ericbarone.drivetrace.obd

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AdapterProbeTest {
    private fun elmInfo() = AdapterInfo("ELM327 v1.5", "OBDII to RS232 Interpreter", "?", "?", "?")
    private fun stnInfo() = AdapterInfo("ELM327 v2.3", "vLinker FD", "STN1170 v4", "", "?")

    private fun wire(text: String) = String(FastPollStream.withReplyCount(text.toByteArray()))

    @Test
    fun replyCountIsAddedToModeOneOnly() {
        assertEquals("01 0C 1\r", wire("01 0C\r"))
        assertEquals("22 F477\r", wire("22 F477\r"))
        assertEquals("03\r", wire("03\r"))
        assertEquals("ATZ\r", wire("ATZ\r"))
    }

    @Test
    fun plainElmNeverGetsMsCan() = runBlocking {
        val sent = mutableListOf<String>()
        assertNull(AdapterProbe.selectMsCan({ sent += it; "OK" }, elmInfo()))
        assertTrue(sent.isEmpty())
    }

    @Test
    fun msCanPresetMustMatchItsDescription() = runBlocking {
        var preset = ""
        val selection = AdapterProbe.selectMsCan(
            { command ->
                when {
                    command == "STPRS" -> if (preset == "53") "MS CAN (ISO 15765, 11/125)" else "SW CAN"
                    else -> { preset = command.removePrefix("STP"); "OK" }
                }
            },
            stnInfo(),
        )
        assertEquals("53", selection?.preset)
    }

    @Test
    fun fastPollingRevertsWhenTheTestReadFails() = runBlocking {
        val sent = mutableListOf<String>()
        val enabled = AdapterProbe.enableFastPolling { command ->
            sent += command
            when (command) {
                "ATDP" -> "AUTO, ISO 15765-4 (CAN 11/500)"
                "ATSH7E0" -> "OK"
                else -> "?"
            }
        }
        assertFalse(enabled)
        assertEquals("ATSH7DF", sent.last())
    }

    @Test
    fun tireCheckSendsOnlyModeTwentyTwoReads() = runBlocking {
        val sent = mutableListOf<String>()
        TpmsReader.read({ sent += it; "OK" }, elmInfo()) {}
        val requests = sent.filterNot { it.startsWith("AT") }
        assertTrue(requests.isNotEmpty())
        assertTrue(requests.all { it.startsWith("22") && it.length == 6 })
        assertTrue(TpmsReply("HS", "720", "222A05", "728 05 62 2A 05 10 20").positive)
        assertFalse(TpmsReply("HS", "720", "222A05", "728037F2231").positive)
    }
}
