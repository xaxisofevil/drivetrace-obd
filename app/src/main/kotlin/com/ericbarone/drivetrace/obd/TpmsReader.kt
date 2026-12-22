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

    /**
     * Quick read of module 720's four pressures and four temperatures on the bus the adapter is
     * already on (HS-CAN): headers on, one reply filter, eight single-frame requests, then headers
     * off, the filter cleared and the request header put back to [restoreHeader]. Takes well under
     * a second, so it can run between polls. The caller resets the adapter if this throws.
     */
    suspend fun readModule720(ask: Ask, restoreHeader: String): List<TpmsReply> {
        val replies = mutableListOf<TpmsReply>()
        try {
            for (command in listOf("ATH1", "ATSH720", "ATCRA728")) ask(command)
            for (tire in Tire.values()) for (did in listOf(tire.pressureDid, tire.tempDid)) {
                replies += TpmsReply("HS", "720", request(did), ask(request(did)))
            }
        } finally {
            for (command in listOf("ATH0", "ATCRA", "ATSH$restoreHeader")) ask(command)
        }
        return replies
    }

    /** Every DID the scan tries on module 720: the tire block and the standard identification range. */
    val SCAN_DIDS: List<String> =
        (0x2A00..0x2AFF).map { "%04X".format(it) } + (0xF180..0xF1A0).map { "%04X".format(it) }

    /**
     * Read-only sweep of module 720 for anything beyond the eight known tire DIDs (sensor battery,
     * status flags, sensor IDs). Returns only the requests that got a positive reply. Gives up after
     * [budgetMs] so it can never stall polling for long. The caller resets the adapter on failure.
     */
    suspend fun scanModule720(ask: Ask, restoreHeader: String, budgetMs: Long): List<TpmsReply> {
        val positives = mutableListOf<TpmsReply>()
        val deadline = System.currentTimeMillis() + budgetMs
        try {
            for (command in listOf("ATH1", "ATSH720", "ATCRA728")) ask(command)
            for (did in SCAN_DIDS) {
                if (System.currentTimeMillis() > deadline) break
                val reply = TpmsReply("HS", "720", request(did), ask(request(did)))
                if (reply.positive) positives += reply
            }
        } finally {
            for (command in listOf("ATH0", "ATCRA", "ATSH$restoreHeader")) ask(command)
        }
        return positives
    }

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
