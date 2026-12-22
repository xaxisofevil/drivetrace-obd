package com.ericbarone.drivetrace.service

import android.content.Context
import com.ericbarone.drivetrace.obd.Tire
import com.ericbarone.drivetrace.obd.TireLayout
import com.ericbarone.drivetrace.obd.TireReading
import com.ericbarone.drivetrace.obd.TireStatus
import java.io.File

/**
 * Pressure history per physical tire (numbered 1 to 4 by [TireLayout]), so a rotation moves a tire's
 * history with it. One CSV line per tire per sample: atMs,tire,psi,tempC,correctedPsi. Local to the
 * phone; the same readings also reach the server as TPMS events.
 */
object TireHistory {
    private const val FILE = "tire_history.csv"
    private const val MAX_LINES = 30_000
    private const val KEEP_LINES = 20_000

    data class Point(val atMs: Long, val psi: Double, val corrected: Double)

    private fun file(context: Context) = File(context.filesDir, FILE)

    @Synchronized
    fun append(context: Context, layout: TireLayout, reading: TireReading) {
        val corrected = TireStatus.correctedPsi(reading)
        val text = Tire.values().joinToString("") { slot ->
            "${reading.atMs},${layout.tireNumber(slot)},${reading.psi.getValue(slot)},${reading.tempC[slot] ?: ""},${corrected.getValue(slot)}\n"
        }
        val f = file(context)
        runCatching {
            f.appendText(text)
            val lines = f.readLines()
            if (lines.size > MAX_LINES) f.writeText(lines.takeLast(KEEP_LINES).joinToString("\n", postfix = "\n"))
        }
    }

    @Synchronized
    fun points(context: Context, tireNumber: Int, sinceMs: Long): List<Point> {
        val f = file(context)
        if (!f.isFile) return emptyList()
        return f.readLines().mapNotNull { line ->
            val p = line.split(',')
            runCatching {
                if (p[1].toInt() != tireNumber || p[0].toLong() < sinceMs) null
                else Point(p[0].toLong(), p[2].toDouble(), p[4].toDouble())
            }.getOrNull()
        }
    }

    /** Least-squares slope of corrected pressure, in psi per week; null without enough spread. */
    fun slopePsiPerWeek(points: List<Point>): Double? {
        if (points.size < 6) return null
        val spanDays = (points.last().atMs - points.first().atMs) / 86_400_000.0
        if (spanDays < 3.0) return null
        val t0 = points.first().atMs
        val xs = points.map { (it.atMs - t0) / 604_800_000.0 }
        val ys = points.map { it.corrected }
        val mx = xs.average()
        val my = ys.average()
        val denom = xs.sumOf { (it - mx) * (it - mx) }
        if (denom == 0.0) return null
        return xs.indices.sumOf { (xs[it] - mx) * (ys[it] - my) } / denom
    }
}
