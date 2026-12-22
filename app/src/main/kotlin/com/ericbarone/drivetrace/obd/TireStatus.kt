package com.ericbarone.drivetrace.obd

import java.util.Locale

/**
 * Scale constants for the 2020 Mazda 6 tire modules. Both are GUESSES taken from one drive's raw
 * bytes (pressure DIDs read 177 to 186, temperature DIDs 71 to 77) until a gauge calibration
 * replaces them (Settings > Tires). Everything downstream reads these, so a correction is one value.
 */
object TireScale {
    const val DEFAULT_PSI_PER_COUNT = 0.2
    const val DEFAULT_TEMP_OFFSET_C = -40.0

    @Volatile var psiPerCount = DEFAULT_PSI_PER_COUNT
    @Volatile var tempOffsetC = DEFAULT_TEMP_OFFSET_C

    /** Pressures are compared at this temperature (20 C, 68 F). */
    const val REFERENCE_C = 20.0

    fun cToF(c: Double) = c * 9.0 / 5.0 + 32.0
}

/** The module's four data slots (DID pairs). Which corner a slot is depends on [TireLayout]. */
enum class Tire(val spoken: String, val pressureDid: String, val tempDid: String) {
    SLOT_1("slot 1", "2A05", "2A0A"),
    SLOT_2("slot 2", "2A06", "2A0B"),
    SLOT_3("slot 3", "2A07", "2A0C"),
    SLOT_4("slot 4", "2A08", "2A0D"),
}

data class TireReading(
    val atMs: Long,
    val psi: Map<Tire, Double>,
    val tempC: Map<Tire, Double>,
)

enum class AlertKind { LOW, LAGGING, FALLING, HOT, SLOW_LEAK }

data class TireAlert(val tire: Tire, val kind: AlertKind, val detail: String)

/** Why a check produced no reading. */
enum class TireOutcome { OK, ASLEEP, SILENT }

object TireStatus {
    /** Below this (at the reference temperature) a tire is called low; the cold placard is 35 psi. */
    const val LOW_PSI = 30.0
    /** A tire this far under the mean of the other three is called lagging. */
    const val LAGGING_GAP_PSI = 3.0
    /** A tire this far under its own first reading of the drive is called falling. */
    const val FALLING_DROP_PSI = 1.5
    /** A tire this much hotter than the mean of the other three is called hot (differences only, so
     * the temperature offset guess cancels). */
    const val HOT_GAP_C = 12.0
    /** Slow leak: this many psi per week lost at the reference temperature. */
    const val SLOW_LEAK_PSI_PER_WEEK = 1.0

    /** Pressure the tire would read at [TireScale.REFERENCE_C]: gauge pressure from the ideal gas
     * law at constant volume. Unchanged when no temperature is known. */
    fun corrected(psi: Double, tempC: Double?): Double {
        if (tempC == null) return psi
        val absolute = psi + 14.7
        return absolute * (TireScale.REFERENCE_C + 273.15) / (tempC + 273.15) - 14.7
    }

    fun correctedPsi(reading: TireReading): Map<Tire, Double> =
        reading.psi.mapValues { (tire, psi) -> corrected(psi, reading.tempC[tire]) }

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

    /** Raw counts per slot as reported, or null when a pressure reply is missing. */
    fun rawCounts(replies: List<TpmsReply>): Map<Tire, Int>? {
        val module = replies.filter { it.header == "720" }
        val counts = Tire.values().associateWith { tire ->
            module.firstNotNullOfOrNull { r -> if (r.request == "22${tire.pressureDid}") dataByte(r.raw, tire.pressureDid) else null }
        }
        return if (counts.values.any { it == null }) null else counts.mapValues { it.value!! }
    }

    /** Decodes module 720's eight tire DIDs. All pressures zero means the sensors are asleep. */
    fun decode(replies: List<TpmsReply>, atMs: Long): Pair<TireOutcome, TireReading?> {
        val counts = rawCounts(replies) ?: return TireOutcome.SILENT to null
        if (counts.values.all { it == 0 }) return TireOutcome.ASLEEP to null
        val module = replies.filter { it.header == "720" }
        val temps = Tire.values().mapNotNull { tire ->
            module.firstNotNullOfOrNull { r -> if (r.request == "22${tire.tempDid}") dataByte(r.raw, tire.tempDid) else null }
                ?.let { tire to it * 1.0 + TireScale.tempOffsetC }
        }.toMap()
        return TireOutcome.OK to TireReading(
            atMs = atMs,
            psi = counts.mapValues { (_, c) -> c * TireScale.psiPerCount },
            tempC = temps,
        )
    }

    /** [first] is the first reading of this drive, for the falling test. Pressures are compared at
     * the reference temperature, so warming up does not look like a leak. */
    fun alerts(reading: TireReading, first: TireReading?, layout: TireLayout = TireLayout.DEFAULT): List<TireAlert> {
        val now = correctedPsi(reading)
        val before = first?.let { correctedPsi(it) }
        val out = mutableListOf<TireAlert>()
        for ((tire, psi) in now) {
            val name = layout.positionOf(tire).spoken
            val gap = now.filterKeys { it != tire }.values.average() - psi
            val drop = before?.get(tire)?.let { it - psi } ?: 0.0
            val hotGap = reading.tempC[tire]?.let { t ->
                val others = reading.tempC.filterKeys { it != tire }.values
                if (others.isEmpty()) 0.0 else t - others.average()
            } ?: 0.0
            when {
                psi < LOW_PSI -> out += TireAlert(tire, AlertKind.LOW, "$name is low at ${fmt(psi)} psi")
                gap >= LAGGING_GAP_PSI -> out += TireAlert(tire, AlertKind.LAGGING, "$name is ${fmt(gap)} psi below the other tires")
                first != null && first !== reading && drop >= FALLING_DROP_PSI ->
                    out += TireAlert(tire, AlertKind.FALLING, "$name has dropped ${fmt(drop)} psi this drive")
            }
            if (hotGap >= HOT_GAP_C) {
                out += TireAlert(tire, AlertKind.HOT, "$name is running ${fmt(hotGap * 9.0 / 5.0)} degrees hotter than the others")
            }
        }
        return out
    }

    /** A sentence ready to be spoken. */
    fun sentence(
        outcome: TireOutcome,
        reading: TireReading?,
        alerts: List<TireAlert>,
        ageMs: Long = 0L,
        layout: TireLayout = TireLayout.DEFAULT,
    ): String = when {
        reading == null && outcome == TireOutcome.ASLEEP -> "The tire sensors are asleep. They wake once the car is moving."
        reading == null -> "The tire modules did not answer."
        else -> {
            val body = Tire.values().sortedBy { layout.positionOf(it).ordinal }
                .joinToString(", ") { "${layout.positionOf(it).spoken} ${fmt(reading.psi.getValue(it))}" }
            val age = if (ageMs > 90_000L) " Reading is ${ageMs / 60_000L} minutes old." else ""
            val warn = if (alerts.isEmpty()) "All tires look even." else alerts.joinToString(". ") { it.detail.replaceFirstChar(Char::uppercase) } + "."
            "Tire pressures: $body psi. $warn$age"
        }
    }

    fun fmt(v: Double): String = String.format(Locale.US, "%.1f", v)

    /** Compact form for the last-reading store: atMs;p1,p2,p3,p4;t1,t2,t3,t4 in slot order. */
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
