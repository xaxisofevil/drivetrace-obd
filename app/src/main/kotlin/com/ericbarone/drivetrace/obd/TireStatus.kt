package com.ericbarone.drivetrace.obd

import java.util.Locale

/**
 * Scale constants for the 2020 Mazda 6 tire modules. Both are GUESSES taken from one drive's raw
 * bytes (pressure DIDs read 177 to 186, temperature DIDs 71 to 77) and need to be checked against a
 * tire gauge. Everything downstream reads these two values, so correcting them is a one-line change.
 */
object TireScale {
    const val PSI_PER_COUNT = 0.2
    const val TEMP_OFFSET_C = -40.0
}

/** Positions are a guess too: DID order 2A05..2A08 is assumed to be FL, FR, RR, RL. */
enum class Tire(val spoken: String, val pressureDid: String, val tempDid: String) {
    FRONT_LEFT("front left", "2A05", "2A0A"),
    FRONT_RIGHT("front right", "2A06", "2A0B"),
    REAR_RIGHT("rear right", "2A07", "2A0C"),
    REAR_LEFT("rear left", "2A08", "2A0D"),
}

data class TireReading(
    val atMs: Long,
    val psi: Map<Tire, Double>,
    val tempC: Map<Tire, Double>,
)

enum class AlertKind { LOW, LAGGING, FALLING }

data class TireAlert(val tire: Tire, val kind: AlertKind, val detail: String)

/** Why a check produced no reading. */
enum class TireOutcome { OK, ASLEEP, SILENT }

object TireStatus {
    /** Below this a tire is called low outright; the cold placard value is 35 psi. */
    const val LOW_PSI = 30.0
    /** A tire this far under the mean of the other three is called lagging. */
    const val LAGGING_GAP_PSI = 3.0
    /** A tire this far under its own first reading of the drive is called falling. */
    const val FALLING_DROP_PSI = 1.5

    /** One data byte from a positive 22 reply on module 720, or null. [raw] is spaceless ELM text:
     * a 3-digit reply id, then a single ISO-TP frame (length, 62, DID, data). */
    fun dataByte(raw: String, did: String): Int? {
        for (line in raw.uppercase().split('\r', '\n', ' ')) {
            if (line.length < 5 || line.length % 2 == 0 || !line.all { it in '0'..'9' || it in 'A'..'F' }) continue
            val frame = line.substring(3)
            val length = frame.substring(0, 2).toInt(16)
            if (frame[0] != '0' || length != 4 || frame.length < 2 + length * 2) continue
            if (frame.substring(2, 4) != "62" || frame.substring(4, 8) != did) continue
            return frame.substring(8, 10).toInt(16)
        }
        return null
    }

    /** Decodes module 720's eight tire DIDs. All pressures zero means the sensors are asleep. */
    fun decode(replies: List<TpmsReply>, atMs: Long): Pair<TireOutcome, TireReading?> {
        val module = replies.filter { it.header == "720" }
        val counts = Tire.values().associateWith { tire ->
            module.firstNotNullOfOrNull { r -> if (r.request == "22${tire.pressureDid}") dataByte(r.raw, tire.pressureDid) else null }
        }
        if (counts.values.any { it == null }) return TireOutcome.SILENT to null
        if (counts.values.all { it == 0 }) return TireOutcome.ASLEEP to null
        val temps = Tire.values().mapNotNull { tire ->
            module.firstNotNullOfOrNull { r -> if (r.request == "22${tire.tempDid}") dataByte(r.raw, tire.tempDid) else null }
                ?.let { tire to it * 1.0 + TireScale.TEMP_OFFSET_C }
        }.toMap()
        return TireOutcome.OK to TireReading(
            atMs = atMs,
            psi = counts.mapValues { (_, c) -> c!! * TireScale.PSI_PER_COUNT },
            tempC = temps,
        )
    }

    /** [first] is the first reading of this drive, for the falling test. */
    fun alerts(reading: TireReading, first: TireReading?): List<TireAlert> {
        val out = mutableListOf<TireAlert>()
        for ((tire, psi) in reading.psi) {
            val others = reading.psi.filterKeys { it != tire }.values
            val gap = others.average() - psi
            val drop = first?.psi?.get(tire)?.let { it - psi } ?: 0.0
            when {
                psi < LOW_PSI -> out += TireAlert(tire, AlertKind.LOW, "${tire.spoken} is low at ${fmt(psi)} psi")
                gap >= LAGGING_GAP_PSI -> out += TireAlert(tire, AlertKind.LAGGING, "${tire.spoken} is ${fmt(gap)} psi below the other tires")
                first != null && first !== reading && drop >= FALLING_DROP_PSI ->
                    out += TireAlert(tire, AlertKind.FALLING, "${tire.spoken} has dropped ${fmt(drop)} psi this drive")
            }
        }
        return out
    }

    /** A sentence ready to be spoken. */
    fun sentence(outcome: TireOutcome, reading: TireReading?, alerts: List<TireAlert>, ageMs: Long = 0L): String = when {
        reading == null && outcome == TireOutcome.ASLEEP -> "The tire sensors are asleep. They wake once the car is moving."
        reading == null -> "The tire modules did not answer."
        else -> {
            val body = Tire.values().joinToString(", ") { "${it.spoken} ${fmt(reading.psi.getValue(it))}" }
            val age = if (ageMs > 90_000L) " Reading is ${ageMs / 60_000L} minutes old." else ""
            val warn = if (alerts.isEmpty()) "All tires look even." else alerts.joinToString(". ") { it.detail.replaceFirstChar(Char::uppercase) } + "."
            "Tire pressures: $body psi. $warn$age"
        }
    }

    fun fmt(v: Double): String = String.format(Locale.US, "%.1f", v)

    /** Compact form for the last-reading store: atMs;p1,p2,p3,p4;t1,t2,t3,t4 in Tire order. */
    fun encode(r: TireReading): String =
        "${r.atMs};${Tire.values().joinToString(",") { r.psi.getValue(it).toString() }};" +
            Tire.values().joinToString(",") { r.tempC[it]?.toString() ?: "" }

    fun parse(text: String?): TireReading? = runCatching {
        val parts = text!!.split(';')
        val psi = parts[1].split(',').map { it.toDouble() }
        val temps = parts[2].split(',').map { it.toDoubleOrNull() }
        TireReading(
            atMs = parts[0].toLong(),
            psi = Tire.values().withIndex().associate { (i, t) -> t to psi[i] },
            tempC = Tire.values().withIndex().mapNotNull { (i, t) -> temps[i]?.let { t to it } }.toMap(),
        )
    }.getOrNull()
}
