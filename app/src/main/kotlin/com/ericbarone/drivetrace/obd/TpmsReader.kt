package com.ericbarone.drivetrace.obd

/** One request and what came back, verbatim. Nothing is decoded into a pressure. */
data class TpmsReply(val bus: String, val header: String, val request: String, val raw: String) {
    val positive: Boolean
        get() = request.length >= 2 && Regex("62${request.drop(2)}", RegexOption.IGNORE_CASE)
            .containsMatchIn(raw.replace(" ", ""))
}

/**
 * Tries the community-reported tire pressure requests on HS-CAN and then MS-CAN. Read only: every
 * request goes through [request], which accepts Mode 22 reads and nothing else. The caller must
 * reset the adapter afterwards (ElmSession.initialize), whatever happens here.
 *
 * Same candidate list as TPMS_CANDIDATES in pc_logger/probe.py. None is confirmed for this car.
 */
object TpmsReader {
    val CANDIDATES: List<Pair<String, List<String>>> = listOf(
        "720" to listOf("2A05", "2A06", "2A07", "2A08", "2A0A", "2A0B", "2A0C", "2A0D"),
        "726" to listOf("280F", "2810", "2811", "2812"),
        "751" to listOf("C901"),
    )

    fun request(did: String): String {
        require(Regex("[0-9A-F]{4}").matches(did)) { "not a data identifier: $did" }
        return "22$did"
    }

    fun replyId(header: String): String = "%03X".format(header.toInt(16) + 8)

    suspend fun read(ask: Ask, info: AdapterInfo, note: suspend (String) -> Unit): List<TpmsReply> {
        val replies = mutableListOf<TpmsReply>()
        if ("OK" in ask("ATSP6").uppercase()) {
            replies += readBus("HS", ask)
        } else {
            note("HS-CAN: adapter refused protocol 6")
        }
        val selection = AdapterProbe.selectMsCan(ask, info)
        if (selection == null) {
            note("MS-CAN: not available on this adapter (stn=${info.isStn}); only HS-CAN was tried")
        } else {
            note("MS-CAN: STP${selection.preset} \"${selection.description}\" verified=${selection.verified}")
            replies += readBus("MS", ask)
        }
        return replies
    }

    private suspend fun readBus(bus: String, ask: Ask): List<TpmsReply> {
        for (command in listOf("ATH1", "ATCAF1", "ATST40")) ask(command)
        return CANDIDATES.flatMap { (header, dids) ->
            val setup = listOf("ATSH$header", "ATCRA${replyId(header)}", "ATFCSH$header", "ATFCSD300000", "ATFCSM1")
            for (command in setup) ask(command)
            dids.map { did -> TpmsReply(bus, header, request(did), ask(request(did))) }
        }
    }
}
