package com.ericbarone.drivetrace.obd

import java.io.FilterOutputStream
import java.io.OutputStream

/** Sends one command, returns the reply text, "" on timeout. */
typealias Ask = suspend (String) -> String

data class AdapterInfo(
    val ati: String,
    val device: String,
    val sti: String,
    val stdi: String,
    val vtvers: String,
) {
    /** Answers the STN "ST" command set. A plain ELM327 replies "?". */
    val isStn: Boolean get() = AdapterProbe.supported(sti)
    val isVgate: Boolean
        get() = AdapterProbe.supported(vtvers) ||
            "$device $stdi".lowercase().let { "vgate" in it || "vlinker" in it }

    fun describe(): String = "ATI=$ati | AT@1=$device | STI=$sti | STDI=$stdi | VTVERS=$vtvers | stn=$isStn"
}

data class MsCanSelection(val preset: String, val description: String, val verified: Boolean)

/** Mirrors pc_logger/stn.py; see there for why the MS-CAN preset is confirmed before use. */
object AdapterProbe {
    fun supported(reply: String): Boolean = reply.isNotBlank() && "?" !in reply

    suspend fun identify(ask: Ask) = AdapterInfo(
        ati = ask("ATI"),
        device = ask("AT@1"),
        sti = ask("STI"),
        stdi = ask("STDI"),
        vtvers = ask("VTVERS"),
    )

    fun msCanCandidates(info: AdapterInfo): List<String> =
        if (info.isVgate) listOf("61", "53") else listOf("53", "61")

    fun isMsCanDescription(description: String): Boolean {
        val d = description.uppercase()
        if ("SW" in d || "SINGLE" in d || "11898" in d) return false
        return Regex("MS[- _]?CAN").containsMatchIn(d) || ("15765" in d && "125" in d)
    }

    /** Leaves the adapter on MS-CAN when it returns non-null. Selecting sends nothing on the bus. */
    suspend fun selectMsCan(ask: Ask, info: AdapterInfo): MsCanSelection? {
        if (!info.isStn) return null
        val candidates = msCanCandidates(info)
        for (preset in candidates) {
            if ("OK" !in ask("STP$preset").uppercase()) continue
            val description = ask("STPRS")
            if (supported(description)) {
                if (isMsCanDescription(description)) return MsCanSelection(preset, description, true)
            } else if (preset == candidates.first()) {
                return MsCanSelection(preset, "", false)
            }
        }
        return null
    }

    /**
     * On an STN adapter with an 11-bit 500k car, addresses the engine ECU alone and confirms that a
     * request carrying an expected reply count of 1 works. With one responder the adapter can
     * return on the first frame instead of waiting out its timeout. Reverts and returns false on
     * any doubt.
     */
    suspend fun enableFastPolling(ask: Ask): Boolean {
        ask("0100")
        val protocol = ask("ATDP")
        if ("11/500" !in protocol.replace(" ", "")) return false
        if ("OK" in ask("ATSH7E0").uppercase() && "410C" in ask("010C1").replace(" ", "")) return true
        ask("ATSH7DF")
        return false
    }
}

/**
 * Appends the expected reply count to Mode 01 requests while [enabled]. Done on the wire because
 * kotlin-obd-api builds the request text itself. Other modes, which can span frames, pass untouched.
 */
class FastPollStream(target: OutputStream) : FilterOutputStream(target) {
    @Volatile var enabled = false

    override fun write(b: ByteArray) = write(b, 0, b.size)

    override fun write(b: ByteArray, off: Int, len: Int) {
        val chunk = b.copyOfRange(off, off + len)
        out.write(if (enabled) withReplyCount(chunk) else chunk)
    }

    companion object {
        private val MODE_01 = Regex("01 ?[0-9A-Fa-f]{2}\r")

        fun withReplyCount(chunk: ByteArray): ByteArray {
            val text = String(chunk, Charsets.US_ASCII)
            if (!MODE_01.matches(text)) return chunk
            return (text.dropLast(1) + " 1\r").toByteArray(Charsets.US_ASCII)
        }
    }
}
