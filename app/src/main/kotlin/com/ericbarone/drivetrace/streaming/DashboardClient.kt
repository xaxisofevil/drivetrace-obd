package com.ericbarone.drivetrace.streaming

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

private const val TAG = "DashboardClient"
private const val CACHE_FILE = "dashboard_summary.json"

/** One phase row from server/dashboard_stats.py: mean combined trim in a speed band. */
data class DashboardPhase(val phase: String, val combinedTrimPct: Double?)

/** One drive in the server's trend, mirroring `drives[]` in GET /dashboard/summary. */
data class DashboardDrive(
    val sessionId: Long,
    val date: String?,
    val datetime: String?,
    val vehicle: String?,
    val mpg: Double?,
    val trimPct: Double?,
    val ltftPct: Double?,
    val stftPct: Double?,
    val trimIdlePct: Double?,
    val trimMovingPct: Double?,
    val idlePct: Double?,
    val warmupMin: Double?,
    val knockDeg: Double?,
    val distKm: Double?,
    val notes: String?,
    val dashMpg: Double?,
    val dashGapMpg: Double?,
    val phases: List<DashboardPhase>,
)

data class DashboardSummary(
    val sessionCount: Int,
    val vehicleProfiles: Map<String, Int>,
    val completionStatuses: Map<String, Int>,
    val dateMinMs: Long?,
    val dateMaxMs: Long?,
    val drives: List<DashboardDrive>,
    val computedAtMs: Long,
)

sealed class DashboardFetch {
    data class Ok(val summary: DashboardSummary) : DashboardFetch()

    /** Build has no server URL/token in local.properties, so there is nothing to ask. */
    data object NotConfigured : DashboardFetch()

    /**
     * [message] is written by this app, never an exception's text (DESIGN_SYSTEM rule 12: the raw
     * string names the home server's host and port). The raw goes to logcat.
     */
    data class Failed(val message: String) : DashboardFetch()
}

private fun JSONObject.dbl(key: String): Double? = if (has(key) && !isNull(key)) optDouble(key).takeIf { !it.isNaN() } else null
private fun JSONObject.lng(key: String): Long? = if (has(key) && !isNull(key)) optLong(key) else null
private fun JSONObject.str(key: String): String? = if (has(key) && !isNull(key)) optString(key) else null

private fun JSONObject.intMap(key: String): Map<String, Int> {
    val obj = optJSONObject(key) ?: return emptyMap()
    return obj.keys().asSequence().associateWith { obj.optInt(it) }
}

/** Pure parse of the /dashboard/summary payload. Null when the JSON isn't shaped like one. */
fun parseDashboardSummary(json: String): DashboardSummary? =
    try {
        val root = JSONObject(json)
        val overview = root.getJSONObject("overview")
        val arr = root.optJSONArray("drives")
        val drives = buildList {
            if (arr != null) for (i in 0 until arr.length()) {
                val d = arr.getJSONObject(i)
                val phasesArr = d.optJSONArray("phases")
                val phases = buildList {
                    if (phasesArr != null) for (j in 0 until phasesArr.length()) {
                        val p = phasesArr.getJSONObject(j)
                        add(DashboardPhase(p.optString("phase"), p.dbl("combined_trim_pct")))
                    }
                }
                add(
                    DashboardDrive(
                        sessionId = d.getLong("session_id"),
                        date = d.str("date"),
                        datetime = d.str("datetime"),
                        vehicle = d.str("vehicle"),
                        mpg = d.dbl("mpg"),
                        trimPct = d.dbl("trim"),
                        ltftPct = d.dbl("ltft"),
                        stftPct = d.dbl("stft"),
                        trimIdlePct = d.dbl("trim_idle"),
                        trimMovingPct = d.dbl("trim_moving"),
                        idlePct = d.dbl("idle_pct"),
                        warmupMin = d.dbl("warmup_min"),
                        knockDeg = d.dbl("knock_deg"),
                        distKm = d.dbl("dist_km"),
                        notes = d.str("notes"),
                        dashMpg = d.dbl("dash_mpg"),
                        dashGapMpg = d.dbl("dash_gap_mpg"),
                        phases = phases,
                    ),
                )
            }
        }
        DashboardSummary(
            sessionCount = overview.optInt("session_count"),
            vehicleProfiles = overview.intMap("vehicle_profiles"),
            completionStatuses = overview.intMap("completion_statuses"),
            dateMinMs = overview.lng("date_min_ms"),
            dateMaxMs = overview.lng("date_max_ms"),
            drives = drives,
            computedAtMs = root.optLong("computed_at_ms"),
        )
    } catch (e: Exception) {
        Log.w(TAG, "Unparseable dashboard payload: ${e.message}")
        null
    }

/**
 * Reads the server's read-only multi-drive aggregate (GET /dashboard/summary, see
 * server/dashboard_stats.py) for the in-app Dashboard. Same base URL and bearer token the app
 * already streams to, so it works anywhere the phone can reach the server, not just at home.
 *
 * The last good payload is kept on disk so the screen opens with real numbers in a dead zone,
 * marked stale, rather than opening on nothing.
 */
class DashboardClient(
    private val context: Context,
    private val baseUrl: String,
    private val token: String,
) {
    private val enabled = baseUrl.isNotBlank() && token.isNotBlank()

    // The server rebuilds every session's 1 s snapshot on a cache miss, which takes over a minute once
    // there are hundreds of drives (66 s measured); the default 10 s read timeout would fail it.
    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(180, TimeUnit.SECONDS)
        .callTimeout(180, TimeUnit.SECONDS)
        .build()

    private val cacheFile get() = File(context.filesDir, CACHE_FILE)

    suspend fun cached(): DashboardSummary? = withContext(Dispatchers.IO) {
        try {
            cacheFile.takeIf { it.exists() }?.readText()?.let(::parseDashboardSummary)
        } catch (e: Exception) {
            Log.w(TAG, "Dashboard cache read failed: ${e.message}")
            null
        }
    }

    suspend fun fetch(force: Boolean): DashboardFetch = withContext(Dispatchers.IO) {
        if (!enabled) return@withContext DashboardFetch.NotConfigured
        try {
            val request = Request.Builder()
                .url("$baseUrl/dashboard/summary" + if (force) "?refresh=true" else "")
                .addHeader("Authorization", "Bearer $token")
                .get()
                .build()
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    Log.w(TAG, "Dashboard fetch HTTP ${response.code}")
                    return@withContext DashboardFetch.Failed(
                        when (response.code) {
                            401, 403 -> "The server rejected this phone's token."
                            404 -> "The server is running an older version without the dashboard."
                            else -> "The server answered with an error (HTTP ${response.code})."
                        },
                    )
                }
                val body = response.body?.string().orEmpty()
                val summary = parseDashboardSummary(body)
                    ?: return@withContext DashboardFetch.Failed("The server's reply wasn't a dashboard summary.")
                try {
                    cacheFile.writeText(body)
                } catch (e: Exception) {
                    Log.w(TAG, "Dashboard cache write failed: ${e.message}")
                }
                DashboardFetch.Ok(summary)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Dashboard fetch failed: ${e.message}")
            DashboardFetch.Failed("Couldn't reach the DriveTrace server.")
        }
    }
}
