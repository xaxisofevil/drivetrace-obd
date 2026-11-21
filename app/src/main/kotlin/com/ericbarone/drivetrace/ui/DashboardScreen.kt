package com.ericbarone.drivetrace.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ericbarone.drivetrace.BuildConfig
import com.ericbarone.drivetrace.data.vehicleDisplayName
import com.ericbarone.drivetrace.streaming.DashboardClient
import com.ericbarone.drivetrace.streaming.DashboardDrive
import com.ericbarone.drivetrace.streaming.DashboardFetch
import com.ericbarone.drivetrace.streaming.DashboardSummary
import com.ericbarone.drivetrace.ui.components.Caption
import com.ericbarone.drivetrace.ui.components.ChoiceChip
import com.ericbarone.drivetrace.ui.components.DataRow
import com.ericbarone.drivetrace.ui.components.EmptyState
import com.ericbarone.drivetrace.ui.components.HeaderBar
import com.ericbarone.drivetrace.ui.components.HeroReadout
import com.ericbarone.drivetrace.ui.components.InstrumentPanel
import com.ericbarone.drivetrace.ui.components.MetricTile
import com.ericbarone.drivetrace.ui.components.SecondaryAction
import com.ericbarone.drivetrace.ui.components.SectionLabel
import com.ericbarone.drivetrace.ui.components.StatusBand
import com.ericbarone.drivetrace.ui.components.StatusDot
import com.ericbarone.drivetrace.ui.components.Tone
import com.ericbarone.drivetrace.ui.theme.AccentMixture
import com.ericbarone.drivetrace.ui.theme.AccentMotion
import com.ericbarone.drivetrace.ui.theme.Ash
import com.ericbarone.drivetrace.ui.theme.Chalk
import com.ericbarone.drivetrace.ui.theme.Hairline
import com.ericbarone.drivetrace.ui.theme.HairlineBright
import com.ericbarone.drivetrace.ui.theme.Ink
import com.ericbarone.drivetrace.ui.theme.LocalReadoutType
import com.ericbarone.drivetrace.ui.theme.Mist
import com.ericbarone.drivetrace.ui.theme.Slate
import com.ericbarone.drivetrace.ui.theme.Space
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max

/** The bands analyze_drive.py's PHASE_BINS_KMH splits a drive into, in display order. */
private val PHASES = listOf(
    "city" to "City  <30 km/h",
    "backroad" to "Backroad  30-90",
    "highway" to "Highway  >90",
)

/**
 * Every drive on the server at once: the multi-drive trend the per-drive Logbook can't show, and
 * the one view the fuel-economy question actually needs (a +4% combined trim on one drive is
 * noise; the same +4% on thirty drives is the MAF calibration signature).
 *
 * Reads GET /dashboard/summary over the same URL and token the app streams to, so it works from
 * anywhere the phone has signal. The last good payload is cached on disk: opening this in a dead
 * zone shows the saved numbers under a caution band instead of an empty screen.
 *
 * Read-only by design. Nothing here writes to the server or to Room.
 */
@Composable
fun DashboardScreen(onBack: () -> Unit) {
    BackHandler(onBack = onBack)

    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val client = remember {
        DashboardClient(context.applicationContext, BuildConfig.INGEST_BASE_URL, BuildConfig.INGEST_TOKEN)
    }

    var summary by remember { mutableStateOf<DashboardSummary?>(null) }
    var loading by remember { mutableStateOf(true) }
    var refreshing by remember { mutableStateOf(false) }
    var notConfigured by remember { mutableStateOf(false) }
    // App-written sentence for the last failed fetch, or null when the last fetch succeeded.
    var failure by remember { mutableStateOf<String?>(null) }
    var vehicleFilter by rememberSaveable { mutableStateOf<String?>(null) }

    suspend fun refresh(force: Boolean) {
        refreshing = true
        when (val r = client.fetch(force)) {
            is DashboardFetch.Ok -> { summary = r.summary; failure = null }
            DashboardFetch.NotConfigured -> notConfigured = true
            is DashboardFetch.Failed -> failure = r.message
        }
        refreshing = false
        loading = false
    }

    LaunchedEffect(Unit) {
        client.cached()?.let { summary = it; loading = false }
        refresh(force = false)
    }

    val current = summary
    val vehicles = current?.drives?.mapNotNull { it.vehicle }?.distinct()?.sorted().orEmpty()
    // A filter the user picked can outlive the vehicle it named (that car's drives were deleted
    // server-side); fall back to All rather than an empty screen nobody can explain.
    val effectiveFilter = vehicleFilter?.takeIf { it in vehicles }
    val drives = current?.drives?.filter { effectiveFilter == null || it.vehicle == effectiveFilter }.orEmpty()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Ink)
            .systemBarsPadding(),
    ) {
        HeaderBar(
            title = "Dashboard",
            subtitle = when {
                current == null -> null
                else -> "${drives.size} drives in trend, ${current.sessionCount} logged"
            },
            onBack = onBack,
            modifier = Modifier.padding(horizontal = Space.gutter),
            trailing = if (!notConfigured) {
                {
                    SecondaryAction(
                        text = "Refresh",
                        onClick = { scope.launch { refresh(force = true) } },
                        busy = refreshing,
                        minHeight = Space.compactTarget,
                    )
                }
            } else null,
        )

        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = Space.gutter, vertical = Space.lg),
            verticalArrangement = Arrangement.spacedBy(Space.md),
        ) {
            when {
                notConfigured && current == null -> StatusBand(
                    tone = Tone.CAUTION,
                    title = "No server configured",
                    body = "This build has no ingest server URL or token in local.properties, so " +
                        "there is nowhere to read the dashboard from. Add ingest.baseUrl and " +
                        "ingest.token, then rebuild.",
                )
                loading && current == null -> EmptyState(
                    title = "Loading",
                    body = "Asking the DriveTrace server for every drive's numbers.",
                )
                current == null -> StatusBand(
                    tone = Tone.FAULT,
                    title = "Dashboard unavailable",
                    body = (failure ?: "Couldn't reach the DriveTrace server.") +
                        " Nothing has been saved on this phone yet. Tap Refresh to try again.",
                )
                else -> {
                    FreshnessLine(current.computedAtMs, stale = failure != null, refreshing = refreshing)
                    failure?.let {
                        StatusBand(
                            tone = Tone.CAUTION,
                            title = "Showing saved data",
                            body = "$it These are the numbers from the last successful refresh.",
                        )
                    }
                    if (vehicles.size > 1) {
                        Row(
                            modifier = Modifier.horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(Space.sm),
                        ) {
                            ChoiceChip("All", selected = effectiveFilter == null, onSelect = { vehicleFilter = null })
                            for (v in vehicles) {
                                ChoiceChip(vehicleDisplayName(v), selected = effectiveFilter == v, onSelect = { vehicleFilter = v })
                            }
                        }
                    }
                    if (drives.isEmpty()) {
                        EmptyState(
                            title = "No drives in trend yet",
                            body = "A drive joins once it has fuel-trim data, a confirmed vehicle, and more than 1 km of travel.",
                        )
                    } else {
                        DashboardBody(drives)
                    }
                }
            }
        }
    }
}

@Composable
private fun FreshnessLine(computedAtMs: Long, stale: Boolean, refreshing: Boolean) {
    val fmt = remember { SimpleDateFormat("MMM d, h:mm a", Locale.US) }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.sm)) {
        StatusDot(tone = if (stale) Tone.CAUTION else Tone.LIVE, pulsing = refreshing)
        Text(
            (if (stale) "Saved " else "Server computed ") + fmt.format(Date(computedAtMs)),
            style = LocalReadoutType.current.mono,
            color = Ash,
        )
    }
}

@Composable
private fun ColumnScope.DashboardBody(drives: List<DashboardDrive>) {
    val withMpg = drives.mapNotNull { it.mpg }
    val withTrim = drives.mapNotNull { it.trimPct }
    val gaps = drives.mapNotNull { it.dashGapMpg }
    val totalKm = drives.mapNotNull { it.distKm }.sum()

    // Rule 13: the hero never says "--". No MPG on any drive in view falls back to the drive
    // count, which always exists here since an empty list never reaches this body.
    if (withMpg.isNotEmpty()) {
        HeroReadout(
            label = "Average trip MPG",
            value = "%.1f".format(withMpg.average()),
            unit = "mpg",
            accent = AccentMotion,
            caption = "range %.1f-%.1f across %d drives".format(withMpg.min(), withMpg.max(), withMpg.size),
        )
    } else {
        HeroReadout(
            label = "Drives in trend",
            value = drives.size.toString(),
            caption = "no drive in view has an MPG figure yet",
        )
    }

    Row(horizontalArrangement = Arrangement.spacedBy(Space.tileGap)) {
        MetricTile(
            label = "Combined trim",
            value = if (withTrim.isEmpty()) "n/a" else signed(withTrim.average(), 1),
            unit = if (withTrim.isEmpty()) null else "%",
            accent = AccentMixture,
            modifier = Modifier.weight(1f),
        )
        MetricTile(
            label = "Distance",
            value = "%.0f".format(totalKm),
            unit = "km",
            modifier = Modifier.weight(1f),
        )
    }
    Row(horizontalArrangement = Arrangement.spacedBy(Space.tileGap)) {
        MetricTile(
            label = "Trim > 0",
            value = "${withTrim.count { it > 0 }}/${withTrim.size}",
            unit = "drives",
            accent = AccentMixture,
            modifier = Modifier.weight(1f),
        )
        MetricTile(
            label = "vs dash",
            value = if (gaps.isEmpty()) "n/a" else signed(gaps.average(), 1),
            unit = if (gaps.isEmpty()) null else "mpg",
            modifier = Modifier.weight(1f),
        )
    }

    Spacer(Modifier.height(Space.sm))
    SectionLabel("Economy, MPG per drive")
    TrendPanel(
        drives = drives,
        value = { it.mpg },
        color = AccentMotion,
        format = { "%.0f".format(it) },
        zeroLine = false,
        caption = "Distance over fuel burned, oldest left, newest right.",
    )

    SectionLabel("Mixture, combined trim per drive")
    TrendPanel(
        drives = drives,
        value = { it.trimPct },
        color = AccentMixture,
        format = { signed(it, 0) },
        zeroLine = true,
        caption = "STFT + LTFT bank 1, session mean. Dashed line is 0%: a sensor with no learned " +
            "correction. Consistently above it at every speed is the MAF under-reporting signature.",
    )

    SectionLabel("Trim by speed band")
    PhasePanel(drives)

    SectionLabel("Other signals")
    InstrumentPanel(modifier = Modifier.fillMaxWidth()) {
        avgOf(drives) { it.trimIdlePct }?.let { DataRow("Trim at idle", signed(it, 1) + " %") }
        avgOf(drives) { it.trimMovingPct }?.let { DataRow("Trim moving", signed(it, 1) + " %") }
        avgOf(drives) { it.ltftPct }?.let { DataRow("Long-term trim (LTFT)", signed(it, 1) + " %") }
        avgOf(drives) { it.idlePct }?.let { DataRow("Time idling", "%.0f %%".format(it)) }
        avgOf(drives) { it.warmupMin }?.let { DataRow("Warm-up", "%.1f min".format(it)) }
        avgOf(drives) { it.knockDeg }?.let { DataRow("Knock retard", "%.2f deg".format(it)) }
    }

    SectionLabel("Drives")
    InstrumentPanel(
        modifier = Modifier.fillMaxWidth(),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(0.dp),
    ) {
        val newestFirst = drives.sortedByDescending { it.sessionId }
        newestFirst.forEachIndexed { i, d ->
            if (i > 0) HorizontalDivider(thickness = Space.hairline, color = Hairline)
            DriveLine(d)
        }
    }
    Caption(
        "Only drives with fuel-trim data, a confirmed vehicle and over 1 km of travel. " +
            "Short test and idle sessions are left out.",
        color = Slate,
    )
}

@Composable
private fun DriveLine(d: DashboardDrive) {
    val type = LocalReadoutType.current
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = Space.panelPadding, vertical = Space.md),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Space.md),
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(d.datetime ?: d.date ?: "#${d.sessionId}", style = type.small, color = Chalk, maxLines = 1)
            val detail = listOfNotNull(
                d.vehicle?.let(::vehicleDisplayName),
                d.distKm?.let { "%.1f km".format(it) },
                d.notes?.takeIf { it.isNotBlank() },
            ).joinToString("  ·  ")
            if (detail.isNotEmpty()) {
                Text(detail, style = type.mono, color = Ash, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        Column(horizontalAlignment = Alignment.End) {
            Row(verticalAlignment = Alignment.Bottom) {
                Text(d.mpg?.let { "%.1f".format(it) } ?: "n/a", style = type.small, color = AccentMotion)
                Spacer(Modifier.width(3.dp))
                Text("mpg", style = type.unit, color = Ash)
            }
            d.trimPct?.let {
                Row(verticalAlignment = Alignment.Bottom) {
                    Text(signed(it, 1), style = type.mono, color = AccentMixture)
                    Spacer(Modifier.width(3.dp))
                    Text("% trim", style = type.mono, color = Ash)
                }
            }
        }
    }
}

/**
 * A per-drive series as a line, drives in session order. Drawn on a bare Canvas: one line and a
 * handful of gridlines aren't worth a charting dependency, and the same reasoning already keeps
 * the glyph set hand-drawn.
 */
@Composable
private fun TrendPanel(
    drives: List<DashboardDrive>,
    value: (DashboardDrive) -> Double?,
    color: Color,
    format: (Double) -> String,
    zeroLine: Boolean,
    caption: String,
) {
    val type = LocalReadoutType.current
    val ordered = drives.sortedBy { it.sessionId }
    val points = ordered.mapNotNull { d -> value(d)?.let { d to it } }
    InstrumentPanel(modifier = Modifier.fillMaxWidth()) {
        if (points.size < 2) {
            Text("Needs at least two drives with this figure.", style = type.mono, color = Slate)
            return@InstrumentPanel
        }
        val ys = points.map { it.second }
        var lo = ys.min()
        var hi = ys.max()
        if (zeroLine) { lo = minOf(lo, 0.0); hi = maxOf(hi, 0.0) }
        val pad = max((hi - lo) * 0.12, 0.5)
        lo -= pad; hi += pad
        // Tokens resolve through LocalSkin and so can only be read in composition (rule 15),
        // never inside the Canvas draw lambda below.
        val grid = Hairline
        val zero = HairlineBright
        val ground = Ink

        Row {
            Column(
                modifier = Modifier.height(140.dp).padding(end = Space.sm),
                verticalArrangement = Arrangement.SpaceBetween,
                horizontalAlignment = Alignment.End,
            ) {
                Text(format(hi), style = type.mono, color = Ash)
                Text(format((hi + lo) / 2), style = type.mono, color = Ash)
                Text(format(lo), style = type.mono, color = Ash)
            }
            Canvas(modifier = Modifier.weight(1f).height(140.dp)) {
                val w = size.width
                val h = size.height
                fun yAt(v: Double) = (h - ((v - lo) / (hi - lo)) * h).toFloat()
                fun xAt(i: Int) = if (points.size == 1) w / 2 else w * i / (points.size - 1)
                for (k in 0..2) {
                    val y = h * k / 2f
                    drawLine(grid, Offset(0f, y), Offset(w, y), 1.dp.toPx())
                }
                if (zeroLine) {
                    drawLine(
                        zero, Offset(0f, yAt(0.0)), Offset(w, yAt(0.0)), 1.dp.toPx(),
                        pathEffect = PathEffect.dashPathEffect(floatArrayOf(6.dp.toPx(), 5.dp.toPx())),
                    )
                }
                val path = Path()
                points.forEachIndexed { i, (_, v) ->
                    if (i == 0) path.moveTo(xAt(i), yAt(v)) else path.lineTo(xAt(i), yAt(v))
                }
                drawPath(path, color, style = Stroke(2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
                val r = if (points.size > 40) 1.8.dp.toPx() else 3.dp.toPx()
                points.forEachIndexed { i, (_, v) ->
                    drawCircle(ground, r, Offset(xAt(i), yAt(v)))
                    drawCircle(color, r, Offset(xAt(i), yAt(v)), style = Stroke(1.6.dp.toPx()))
                }
            }
        }
        Spacer(Modifier.height(Space.xs))
        Row(modifier = Modifier.fillMaxWidth()) {
            Text(points.first().first.date ?: "", style = type.mono, color = Ash)
            Spacer(Modifier.weight(1f))
            Text(points.last().first.date ?: "", style = type.mono, color = Ash)
        }
        Spacer(Modifier.height(Space.sm))
        Text(caption, style = type.mono, color = Slate)
    }
}

/** Mean combined trim per speed band, as bars growing either side of a 0% centre line. */
@Composable
private fun PhasePanel(drives: List<DashboardDrive>) {
    val type = LocalReadoutType.current
    val means = PHASES.map { (key, label) ->
        val vals = drives.mapNotNull { d -> d.phases.firstOrNull { it.phase == key }?.combinedTrimPct }
        Triple(label, vals.takeIf { it.isNotEmpty() }?.average(), vals.size)
    }
    val span = max(means.mapNotNull { it.second }.maxOfOrNull { abs(it) } ?: 1.0, 1.0)
    InstrumentPanel(modifier = Modifier.fillMaxWidth()) {
        for ((label, mean, n) in means) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(vertical = Space.xs),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Space.sm),
            ) {
                Text(label, style = type.mono, color = Mist, modifier = Modifier.width(118.dp), maxLines = 1)
                val centre = HairlineBright
                val bar = AccentMixture
                Box(modifier = Modifier.weight(1f).height(14.dp)) {
                    Canvas(modifier = Modifier.fillMaxSize()) {
                        val mid = size.width / 2
                        drawLine(centre, Offset(mid, 0f), Offset(mid, size.height), 1.dp.toPx())
                        if (mean != null) {
                            val len = (mean / span * mid).toFloat()
                            val left = if (len >= 0) mid else mid + len
                            drawRect(
                                bar,
                                topLeft = Offset(left, size.height * 0.2f),
                                size = androidx.compose.ui.geometry.Size(abs(len), size.height * 0.6f),
                            )
                        }
                    }
                }
                Text(
                    mean?.let { signed(it, 1) } ?: "n/a",
                    style = type.small,
                    color = if (mean != null) Chalk else Slate,
                    modifier = Modifier.width(52.dp),
                    maxLines = 1,
                )
            }
            if (n > 0) {
                Text("$n drives", style = type.mono, color = Slate, modifier = Modifier.padding(start = 126.dp))
            }
        }
        Spacer(Modifier.height(Space.sm))
        Text(
            "Same sign and similar size in every band points at MAF calibration. A spike at city " +
                "speeds only would point at a vacuum or PCV leak instead.",
            style = type.mono,
            color = Slate,
        )
    }
}

private fun avgOf(drives: List<DashboardDrive>, f: (DashboardDrive) -> Double?): Double? =
    drives.mapNotNull(f).takeIf { it.isNotEmpty() }?.average()

private fun signed(value: Double, decimals: Int): String = "%+.${decimals}f".format(value)
