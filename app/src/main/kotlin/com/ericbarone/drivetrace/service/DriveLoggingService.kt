package com.ericbarone.drivetrace.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import com.ericbarone.drivetrace.BuildConfig
import com.ericbarone.drivetrace.MainActivity
import com.ericbarone.drivetrace.R
import com.ericbarone.drivetrace.streaming.StreamingClient
import com.ericbarone.drivetrace.data.AppDatabase
import com.ericbarone.drivetrace.data.EventEntity
import com.ericbarone.drivetrace.data.LocationEntity
import com.ericbarone.drivetrace.data.MeasurementEntity
import com.ericbarone.drivetrace.data.SessionEntity
import com.ericbarone.drivetrace.location.LocationCollector
import com.ericbarone.drivetrace.obd.AdapterInfo
import com.ericbarone.drivetrace.obd.AdapterProbe
import com.ericbarone.drivetrace.obd.FastPollStream
import com.ericbarone.drivetrace.obd.RawElm
import com.ericbarone.drivetrace.obd.AlertKind
import com.ericbarone.drivetrace.obd.MeasurementSample
import com.ericbarone.drivetrace.obd.Tire
import com.ericbarone.drivetrace.obd.TireAlert
import com.ericbarone.drivetrace.obd.TireLayout
import com.ericbarone.drivetrace.obd.TireScale
import com.ericbarone.drivetrace.obd.TireOutcome
import com.ericbarone.drivetrace.obd.TireReading
import com.ericbarone.drivetrace.obd.TireStatus
import com.ericbarone.drivetrace.obd.TpmsReader
import com.ericbarone.drivetrace.obd.TpmsReply
import com.ericbarone.drivetrace.obd.BluetoothTransport
import com.ericbarone.drivetrace.obd.ElmSession
import com.ericbarone.drivetrace.ui.LocationSettings
import com.ericbarone.drivetrace.obd.PidScheduler
import com.ericbarone.drivetrace.obd.VehicleProfile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicLong

private const val CHANNEL_ID = "drive_logging"
private const val NOTIFICATION_ID = 1
private const val INITIAL_BACKOFF_MS = 1_000L
private const val MAX_BACKOFF_MS = 15_000L
private const val SETUP_TIMEOUT_MS = 30_000L
private const val NO_OBD_TIMEOUT_NS = 180_000_000_000L
// How often the foreground notification (shade + lock screen) is refreshed with live sample/GPS
// counts. Matches Tier B's own "every 2-5s" cadence reasoning elsewhere in this project: fast
// enough that a glance at the lock screen mid-drive looks alive, far below the rate that would
// make repeated NotificationManager.notify() calls wasteful or get throttled by the system.
private const val NOTIFICATION_UPDATE_INTERVAL_MS = 3_000L

// Some cheap ELM327 clones fabricate plausible-looking zero data instead of a clean error when
// the ECU is asleep, so "a response arrived" isn't proof of a live vehicle. RPM > this is a cheap
// plausibility floor (real idle is normally 600-1000); this many samples without one is enough
// to conclude the engine genuinely isn't running rather than just not sampled yet.
private const val PLAUSIBLE_RPM_FLOOR = 100.0
private const val RPM_SAMPLES_BEFORE_CONCLUDING_ENGINE_OFF = 5

class DriveLoggingService : Service() {

    companion object {
        const val ACTION_START = "com.ericbarone.drivetrace.action.START"
        const val ACTION_STOP = "com.ericbarone.drivetrace.action.STOP"
        const val ACTION_SET_PERFORMANCE_MODE = "com.ericbarone.drivetrace.action.SET_PERFORMANCE_MODE"
        const val EXTRA_DEVICE_ADDRESS = "device_address"
        const val EXTRA_VEHICLE_PROFILE = "vehicle_profile"
        const val EXTRA_NOTES = "notes"
        const val EXTRA_START_PERFORMANCE = "start_performance"
        const val EXTRA_PERFORMANCE_MODE = "performance_mode"
        const val EXTRA_FULL_TIRE_CHECK = "full_tire_check"
        const val ACTION_SCAN_TIRE_MODULE = "com.ericbarone.drivetrace.action.SCAN_TIRE_MODULE"
        const val EXTRA_START_DETAILS = "start_details"
        const val EXTRA_STOP_DETAILS = "stop_details"
        const val ACTION_RECORD_EVENT = "com.ericbarone.drivetrace.action.RECORD_EVENT"
        // Automatic quick tire reads: only above 40 km/h (about 25 mph, where the sensors are
        // awake), 20 s after moving starts, then every 30 s.
        private const val AUTO_TIRE_MIN_KMH = 40.0
        private const val AUTO_TIRE_SETTLE_MS = 20_000L
        private const val AUTO_TIRE_INTERVAL_MS = 30_000L
        private const val AUTO_TIRE_REALERT_MS = 30 * 60_000L

        const val ACTION_CHECK_TIRES = "com.ericbarone.drivetrace.action.CHECK_TIRES"
        const val EXTRA_EVENT_TYPE = "event_type"
        const val EXTRA_EVENT_SEVERITY = "event_severity"
        const val EXTRA_EVENT_MESSAGE = "event_message"
        const val EXTRA_EXPECTED_PROFILE = "expected_profile"

        /** [performanceMode] starts the session on the car's performance catalog; ignored for a
         * car with none. Without it every session starts in normal mode. [startDetails] is the
         * free text recorded as the session's SESSION_START event (what triggered it, which car
         * the head unit named). */
        fun startIntent(
            context: Context,
            deviceAddress: String,
            vehicleProfile: VehicleProfile,
            performanceMode: Boolean = false,
            startDetails: String = "trigger=manual",
        ): Intent =
            Intent(context, DriveLoggingService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_DEVICE_ADDRESS, deviceAddress)
                putExtra(EXTRA_VEHICLE_PROFILE, vehicleProfile.name)
                putExtra(EXTRA_START_PERFORMANCE, performanceMode)
                putExtra(EXTRA_START_DETAILS, startDetails)
            }

        /** An event to log on the running session. [expectedProfile], when set, is the profile the
         * caller resolved for the car; a session polling a different one gets a WARNING instead. */
        fun recordEventIntent(
            context: Context,
            eventType: String,
            message: String,
            severity: String = "INFO",
            expectedProfile: VehicleProfile? = null,
        ): Intent =
            Intent(context, DriveLoggingService::class.java).apply {
                action = ACTION_RECORD_EVENT
                putExtra(EXTRA_EVENT_TYPE, eventType)
                putExtra(EXTRA_EVENT_SEVERITY, severity)
                putExtra(EXTRA_EVENT_MESSAGE, message)
                expectedProfile?.let { putExtra(EXTRA_EXPECTED_PROFILE, it.name) }
            }

        /** [mode] is "on", "off" or "toggle". */
        fun performanceModeIntent(context: Context, mode: String): Intent =
            Intent(context, DriveLoggingService::class.java).apply {
                action = ACTION_SET_PERFORMANCE_MODE
                putExtra(EXTRA_PERFORMANCE_MODE, mode)
            }

        /** [full] runs the slower diagnostic that also tries MS-CAN; without it a quick HS-CAN read. */
        fun scanTireModuleIntent(context: Context): Intent =
            Intent(context, DriveLoggingService::class.java).apply { action = ACTION_SCAN_TIRE_MODULE }

        fun checkTiresIntent(context: Context, full: Boolean = false): Intent =
            Intent(context, DriveLoggingService::class.java).apply {
                action = ACTION_CHECK_TIRES
                putExtra(EXTRA_FULL_TIRE_CHECK, full)
            }

        /** [notes] is the optional free-text note typed into the Stop dialog. Null from the
         * notification's own Stop action, which has no way to collect one; a null note leaves
         * whatever is already on the session row alone rather than blanking it. */
        fun stopIntent(context: Context, notes: String? = null, stopDetails: String? = null): Intent =
            Intent(context, DriveLoggingService::class.java).apply {
                action = ACTION_STOP
                if (!notes.isNullOrBlank()) putExtra(EXTRA_NOTES, notes)
                stopDetails?.let { putExtra(EXTRA_STOP_DETAILS, it) }
            }
    }

    private val serviceJob = SupervisorJob()
    private val serviceScope = CoroutineScope(Dispatchers.IO + serviceJob)
    private var sessionJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var currentSessionId: Long? = null
    private var sessionStartElapsedNs: Long = 0L

    // Both are set on the main thread in onStartCommand before the session coroutine launches, so a
    // mode command arriving right behind a start finds them. @Volatile because the scheduler's
    // catalog selector reads performanceMode from the session coroutine.
    @Volatile private var activeProfile: VehicleProfile? = null
    @Volatile private var performanceMode = false
    @Volatile private var tireCheckRequested = false
    // A check asked for by a caller gets an answer broadcast; the automatic ones only alert.
    @Volatile private var tireReplyWanted = false
    @Volatile private var tireLightRequested = false
    @Volatile private var tireScanRequested = false
    private var lastTireEventMs = 0L
    private var lastTireHistoryMs = 0L
    private var slowLeakChecked = false
    // Tire state for this drive. Touched only from the session coroutine.
    private var firstTireReading: TireReading? = null

    /** The running session's measurement sequence, shared with the PID scheduler so tire rows
     * take part in the same ordering. Null between sessions. */
    private var measurementSequence: AtomicLong? = null
    private var lastTireCheckMs = 0L
    private var lastTireOutcome = TireOutcome.OK
    private var movingSinceMs = 0L
    private val tireAlertedAt = mutableMapOf<Pair<Tire, AlertKind>, Long>()
    // Best-effort live stream (see server/), never the authoritative path; Room/CSV are.
    private val streamingClient = StreamingClient(BuildConfig.INGEST_BASE_URL, BuildConfig.INGEST_TOKEN)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                val deviceAddress = intent.getStringExtra(EXTRA_DEVICE_ADDRESS)
                // Falls back to the first enum entry rather than crashing if the extra is ever
                // missing/stale (e.g. a queued intent from before an app update changed the enum).
                val vehicleProfile = intent.getStringExtra(EXTRA_VEHICLE_PROFILE)
                    ?.let { name -> VehicleProfile.entries.find { it.name == name } }
                    ?: VehicleProfile.entries.first()
                if (deviceAddress != null && sessionJob == null) {
                    // CONFIRMED REAL CRASH, fixed here: this manifest declares
                    // foregroundServiceType="connectedDevice|location", and Android 14+
                    // enforces an eligibility check on the "location" half specifically, on top
                    // of (and stricter than) the generic background-FGS-start check
                    // AutomationReceiver.dispatch() already anticipates: a foreground service
                    // with a location type, started while this app is not itself in an eligible
                    // foreground/while-in-use state, throws SecurityException from
                    // startForeground() outright, killing the whole process, not just skipping
                    // GPS the way this file's own comments (see AutomationReceiver.kt's
                    // ACCESS_BACKGROUND_LOCATION warning) predicted. Confirmed live via
                    // MacroDroid and reproduced directly with `adb shell am broadcast`: a
                    // background-triggered start crashed with exactly this exception every
                    // time the device lacked "Allow all the time" location, and stopped
                    // crashing the moment that permission was granted. A manual Start Logging
                    // tap never hit this, the app is already in an eligible foreground state
                    // at that exact moment.
                    //
                    // Granting ACCESS_BACKGROUND_LOCATION is the real fix and was applied to
                    // the test device directly; this catch is the defense-in-depth this
                    // project's reliability rule (section 9: detect the impossible, don't
                    // crash) already asks for everywhere else, for the next phone that reaches
                    // this without that permission granted yet.
                    try {
                        startForeground(NOTIFICATION_ID, buildNotification("Starting..."))
                    } catch (e: SecurityException) {
                        android.util.Log.e(
                            "DriveLoggingService",
                            "Could not start the foreground service: ${e.message}. This almost " +
                                "always means Location is not set to \"Allow all the time\" for " +
                                "DriveTrace, which Android requires for a GPS-capable foreground " +
                                "service started while the app is in the background (an " +
                                "automation trigger, not the in-app Start button). Settings > " +
                                "Apps > DriveTrace > Permissions > Location > Allow all the time.",
                        )
                        return START_NOT_STICKY
                    }
                    activeProfile = vehicleProfile
                    performanceMode = vehicleProfile.performanceCatalog != null &&
                        intent.getBooleanExtra(EXTRA_START_PERFORMANCE, false)
                    val startDetails = intent.getStringExtra(EXTRA_START_DETAILS) ?: "trigger=manual"
                    sessionJob = serviceScope.launch { runSession(deviceAddress, vehicleProfile, startDetails) }
                }
            }
            ACTION_STOP -> stopSession(
                notes = intent.getStringExtra(EXTRA_NOTES),
                stopDetails = intent.getStringExtra(EXTRA_STOP_DETAILS),
            )
            ACTION_SET_PERFORMANCE_MODE -> setPerformanceMode(intent.getStringExtra(EXTRA_PERFORMANCE_MODE))
            ACTION_RECORD_EVENT -> recordExternalEvent(intent)
            ACTION_SCAN_TIRE_MODULE -> {
                if (sessionJob != null && activeProfile == VehicleProfile.MAZDA_6_2020) {
                    tireScanRequested = true
                    LoggingStatus.state.value = LoggingStatus.state.value.copy(tireCheckMessage = "Tire module scan queued")
                }
            }
            ACTION_CHECK_TIRES -> requestTireCheck(intent.getBooleanExtra(EXTRA_FULL_TIRE_CHECK, false))
        }
        return START_NOT_STICKY
    }

    /**
     * Flips the live session between the car's normal and performance catalogs. The scheduler
     * notices on its next loop pass (its catalog selector), so the connection, session row and
     * sequence numbers all carry straight through. Every outcome is logged as a session event,
     * refusals included, because a voice command that silently did nothing is the failure a
     * driver cannot see.
     */
    private fun setPerformanceMode(request: String?) {
        val profile = activeProfile
        if (profile == null || sessionJob == null) {
            android.util.Log.i("DriveLoggingService", "performance mode \"$request\" ignored: no session is running")
            return
        }
        if (profile.performanceCatalog == null) {
            logSessionEvent(
                "PERFORMANCE_MODE", "INFO",
                "\"$request\" ignored: ${profile.displayName} has no performance catalog",
            )
            return
        }
        val target = when (request?.trim()?.lowercase()) {
            "on", "true", "1", "performance" -> true
            "off", "false", "0", "normal" -> false
            "toggle" -> !performanceMode
            else -> {
                logSessionEvent("PERFORMANCE_MODE", "WARNING", "ignored unknown mode \"$request\"")
                return
            }
        }
        if (target == performanceMode) {
            logSessionEvent("PERFORMANCE_MODE", "INFO", "already ${if (target) "on" else "off"}")
            return
        }
        performanceMode = target
        LoggingStatus.state.value = LoggingStatus.state.value.copy(performanceMode = target)
        logSessionEvent("PERFORMANCE_MODE", "INFO", "performance mode ${if (target) "on" else "off"}")
        updateNotification()
    }

    /** Queues a tire check; the session coroutine runs it between two polls. */
    private fun requestTireCheck(full: Boolean) {
        if (sessionJob == null) return
        if (activeProfile != VehicleProfile.MAZDA_6_2020) {
            logSessionEvent("TPMS", "INFO", "tire check ignored: no candidate requests for this car")
            return
        }
        if (full) tireCheckRequested = true else tireLightRequested = true
        tireReplyWanted = true
        LoggingStatus.state.value = LoggingStatus.state.value.copy(tireCheckMessage = "Tire check queued")
    }

    /**
     * Pauses polling, tries the tire pressure candidates, and always resets the adapter to its
     * normal setup, including when the session is stopped part way. Replies are logged verbatim:
     * no request or scaling is confirmed for this car, so no pressure is shown.
     */
    private suspend fun checkTires(raw: RawElm, info: AdapterInfo, restore: suspend () -> Unit) {
        LoggingStatus.state.value = LoggingStatus.state.value.copy(tireCheckMessage = "Reading tire modules...")
        try {
            insertSessionEvent("TPMS", "INFO", "tire check started")
            val replies = TpmsReader.read({ raw.ask(it) }, info) { insertSessionEvent("TPMS", "INFO", it) }
            // Silent requests are logged too, so an empty bus shows up as a result and not a gap.
            for (reply in replies) {
                val silent = reply.raw.isBlank() || "NO DATA" in reply.raw.uppercase()
                val text = if (silent) "silent" else "raw=${reply.raw}"
                insertSessionEvent("TPMS", "INFO", "${reply.bus} ${reply.header} ${reply.request} $text")
            }
            val summary = "${replies.count { it.positive }} of ${replies.size} tire requests answered with data"
            insertSessionEvent("TPMS", "INFO", summary)
            handleTireResult(replies)
            LoggingStatus.state.value = LoggingStatus.state.value.copy(
                tireCheckMessage = "$summary. Raw replies are in the session events.",
            )
        } finally {
            withContext(NonCancellable) { restore() }
        }
    }

    /** Asks for a tire check while driving, once the car has been moving long enough for the sensors
     * to be awake. Skipped in performance mode so fast logging is not interrupted. */
    private fun scheduleAutomaticTireCheck() {
        if (activeProfile != VehicleProfile.MAZDA_6_2020 || performanceMode || tireCheckRequested || tireLightRequested) return
        val now = SystemClock.elapsedRealtime()
        val kmh = LoggingStatus.state.value.latestValues["Vehicle Speed"]?.valueNumeric ?: 0.0
        if (kmh < AUTO_TIRE_MIN_KMH) {
            movingSinceMs = 0L
            return
        }
        if (movingSinceMs == 0L) movingSinceMs = now
        val interval = AUTO_TIRE_INTERVAL_MS
        if (now - movingSinceMs >= AUTO_TIRE_SETTLE_MS && (lastTireCheckMs == 0L || now - lastTireCheckMs >= interval)) {
            tireLightRequested = true
        }
    }

    /** Quick HS-CAN read of the tire module between two polls; resets the adapter if it goes wrong. */
    private suspend fun lightTireRead(raw: RawElm, restoreHeader: String, restore: suspend () -> Unit) {
        try {
            handleTireResult(TpmsReader.readModule720({ raw.ask(it) }, restoreHeader))
        } catch (e: Exception) {
            insertSessionEvent("TPMS", "WARNING", "quick tire read failed: ${e.message}")
            withContext(NonCancellable) { restore() }
        }
    }

    /** Sweeps module 720 for DIDs beyond the known tire block and logs each positive reply. */
    private suspend fun scanTireModule(raw: RawElm, restoreHeader: String, restore: suspend () -> Unit) {
        LoggingStatus.state.value = LoggingStatus.state.value.copy(tireCheckMessage = "Scanning tire module...")
        try {
            insertSessionEvent("TPMS_SCAN", "INFO", "scan started (${TpmsReader.SCAN_DIDS.size} DIDs on 720)")
            val positives = TpmsReader.scanModule720({ raw.ask(it) }, restoreHeader, 45_000L)
            for (reply in positives) insertSessionEvent("TPMS_SCAN", "INFO", "${reply.request} raw=${reply.raw.trim()}")
            val summary = "scan finished: ${positives.size} DIDs answered"
            insertSessionEvent("TPMS_SCAN", "INFO", summary)
            LoggingStatus.state.value = LoggingStatus.state.value.copy(tireCheckMessage = "$summary. Raw replies are in the session events.")
        } catch (e: Exception) {
            insertSessionEvent("TPMS_SCAN", "WARNING", "scan failed: ${e.message}")
            withContext(NonCancellable) { restore() }
        }
    }

    /** Once per drive: tires whose corrected pressure has been sinking over the last weeks. */
    private fun slowLeakAlerts(layout: com.ericbarone.drivetrace.obd.TireLayout): List<TireAlert> {
        if (slowLeakChecked) return emptyList()
        slowLeakChecked = true
        val since = System.currentTimeMillis() - 21 * 86_400_000L
        return Tire.values().mapNotNull { slot ->
            val number = layout.tireNumber(slot)
            val slope = TireHistory.slopePsiPerWeek(TireHistory.points(applicationContext, number, since)) ?: return@mapNotNull null
            if (slope > -TireStatus.SLOW_LEAK_PSI_PER_WEEK) null
            else TireAlert(slot, AlertKind.SLOW_LEAK, "tire $number, now ${layout.positionOf(slot).spoken}, is losing about ${TireStatus.fmt(-slope)} psi a week")
        }
    }

    /**
     * Writes one reading as measurement rows next to the PID samples: a pressure row and, when the
     * module sent one, a temperature row per slot. Every row goes to Room and to the ingest server
     * like any other sample. The pid tag names the slot (`TPMS_2A05`), the canonical name carries
     * the corner as labelled at the time, and the raw response keeps the module's count and the
     * scale used, so the values can be rescaled once the scale is calibrated.
     */
    private suspend fun recordTireMeasurements(reading: TireReading, layout: TireLayout) {
        val sessionId = currentSessionId ?: return
        val sequence = measurementSequence ?: return
        val dao = AppDatabase.getInstance(applicationContext).sessionDao()
        val elapsedNs = System.nanoTime() - sessionStartElapsedNs
        for (slot in Tire.values()) {
            val position = layout.positionOf(slot).spoken
            val psi = reading.psi[slot] ?: continue
            val rows = buildList {
                add(Triple("TPMS_${slot.pressureDid}", "Tire pressure $position", psi to "psi"))
                reading.tempC[slot]?.let { add(Triple("TPMS_${slot.tempDid}", "Tire temperature $position", it to "C")) }
            }
            for ((tag, name, valueUnit) in rows) {
                val (value, unit) = valueUnit
                val counts = if (unit == "psi") value / TireScale.psiPerCount else value - TireScale.tempOffsetC
                val sample = MeasurementSample(
                    sequence = sequence.incrementAndGet(),
                    wallTimeUtc = reading.atMs,
                    elapsedNs = elapsedNs,
                    pidTag = tag,
                    canonicalName = name,
                    valueNumeric = value,
                    valueText = null,
                    unit = unit,
                    latencyMs = 0L,
                    qualityFlag = "OK",
                    rawResponse = "count=${Math.round(counts)} scale=${if (unit == "psi") TireScale.psiPerCount else TireScale.tempOffsetC}",
                )
                dao.insertMeasurement(
                    MeasurementEntity(
                        sessionId = sessionId,
                        sequence = sample.sequence,
                        wallTimeUtc = sample.wallTimeUtc,
                        elapsedNs = sample.elapsedNs,
                        pidTag = sample.pidTag,
                        canonicalName = sample.canonicalName,
                        valueNumeric = sample.valueNumeric,
                        valueText = sample.valueText,
                        unit = sample.unit,
                        latencyMs = sample.latencyMs,
                        qualityFlag = sample.qualityFlag,
                        rawResponse = sample.rawResponse,
                    ),
                )
                streamingClient.postMeasurement(sessionId, sample)
            }
        }
    }

    /** Decodes a finished check, stores it, answers the caller and raises alerts. */
    private suspend fun handleTireResult(replies: List<TpmsReply>) {
        val now = System.currentTimeMillis()
        val (outcome, reading) = TireStatus.decode(replies, now)
        val layout = TireNotifier.layout(applicationContext)
        lastTireCheckMs = SystemClock.elapsedRealtime()
        lastTireOutcome = outcome
        var alerts = emptyList<TireAlert>()
        if (reading != null) {
            TireNotifier.saveReading(applicationContext, reading)
            recordTireMeasurements(reading, layout)
            if (firstTireReading == null) firstTireReading = reading
            alerts = TireStatus.alerts(reading, firstTireReading, layout)
            alerts = alerts + slowLeakAlerts(layout)
        }
        val sentence = TireStatus.sentence(outcome, reading, alerts, 0L, layout)
        // Quick reads run every 30 s, so a result line is logged only on a caller's request, an
        // alert, or every 5 minutes.
        if (tireReplyWanted || alerts.isNotEmpty() || now - lastTireEventMs >= 5 * 60_000L) {
            lastTireEventMs = now
            insertSessionEvent("TPMS", "INFO", "result=$outcome | $sentence")
        }
        LoggingStatus.state.value = LoggingStatus.state.value.copy(
            tireReading = reading ?: LoggingStatus.state.value.tireReading,
            tireOutcome = outcome,
            tireAlerts = alerts,
            tireCheckMessage = "",
        )
        if (reading != null && now - lastTireHistoryMs >= 5 * 60_000L) {
            lastTireHistoryMs = now
            TireHistory.append(applicationContext, layout, reading)
        }
        if (tireReplyWanted) {
            tireReplyWanted = false
            TireNotifier.send(applicationContext, outcome.name.lowercase(), "query", reading, alerts, sentence)
        }
        val due = alerts.filter {
            val last = tireAlertedAt[it.tire to it.kind]
            last == null || now - last >= AUTO_TIRE_REALERT_MS
        }
        if (due.isNotEmpty() && reading != null) {
            due.forEach { tireAlertedAt[it.tire to it.kind] = now }
            val text = "Tire alert. " + due.joinToString(". ") { it.detail.replaceFirstChar(Char::uppercase) } + "."
            insertSessionEvent("TIRE_ALERT", "WARNING", text)
            TireNotifier.send(applicationContext, "alert", "alert", reading, due, text)
        }
    }

    /** Event from the automation receiver (vehicle state, late car identity). Dropped when no
     * session is running. */
    private fun recordExternalEvent(intent: Intent) {
        if (sessionJob == null) return
        val eventType = intent.getStringExtra(EXTRA_EVENT_TYPE) ?: return
        var severity = intent.getStringExtra(EXTRA_EVENT_SEVERITY) ?: "INFO"
        var message = intent.getStringExtra(EXTRA_EVENT_MESSAGE) ?: ""
        val expected = intent.getStringExtra(EXTRA_EXPECTED_PROFILE)
        val running = activeProfile
        if (expected != null && running != null && expected != running.name) {
            severity = "WARNING"
            message += " | session is polling ${running.displayName}, identity resolves to $expected"
        }
        logSessionEvent(eventType, severity, message)
    }

    /** Event on the running session for callers outside runSession; dropped quietly if the
     * session row does not exist yet. */
    private fun logSessionEvent(eventType: String, severity: String, message: String) {
        serviceScope.launch { insertSessionEvent(eventType, severity, message) }
    }

    private suspend fun insertSessionEvent(eventType: String, severity: String, message: String) {
        val sessionId = currentSessionId ?: return
        val elapsedNs = System.nanoTime() - sessionStartElapsedNs
        val wallTimeUtc = System.currentTimeMillis()
        AppDatabase.getInstance(applicationContext).sessionDao().insertEvent(
            EventEntity(
                sessionId = sessionId,
                elapsedNs = elapsedNs,
                wallTimeUtc = wallTimeUtc,
                eventType = eventType,
                severity = severity,
                message = message,
            ),
        )
        streamingClient.postEvent(sessionId, elapsedNs, wallTimeUtc, eventType, severity, message)
    }

    private suspend fun runSession(deviceAddress: String, vehicleProfile: VehicleProfile, startDetails: String) {
        val dao = AppDatabase.getInstance(applicationContext).sessionDao()
        acquireWakeLock()

        val startWallTimeUtc = System.currentTimeMillis()
        val session = SessionEntity(
            // See Entities.kt: must be wall-clock-derived, not a local autoincrement, so a Room
            // wipe can never make a new session collide with (and overwrite) old server history.
            sessionId = startWallTimeUtc,
            startWallTimeUtc = startWallTimeUtc,
            startElapsedNs = System.nanoTime(),
            vehicleProfile = vehicleProfile.displayName,
            adapterAddress = deviceAddress,
            appVersion = packageManager.getPackageInfo(packageName, 0).versionName ?: "unknown",
            phoneModel = "${Build.MANUFACTURER} ${Build.MODEL}",
        )
        dao.insertSession(session)
        val sessionId = session.sessionId
        currentSessionId = sessionId
        val startElapsedNs = session.startElapsedNs
        sessionStartElapsedNs = startElapsedNs
        val sharedSequence = AtomicLong(0)
        measurementSequence = sharedSequence
        // Persist across reconnects within the same session, not reset per attempt.
        var rpmSamplesSeen = 0
        var plausibleRpmSeen = false

        suspend fun recordEvent(elapsedNs: Long, eventType: String, severity: String, message: String) {
            val wallTimeUtc = System.currentTimeMillis()
            dao.insertEvent(
                EventEntity(
                    sessionId = sessionId,
                    elapsedNs = elapsedNs,
                    wallTimeUtc = wallTimeUtc,
                    eventType = eventType,
                    severity = severity,
                    message = message,
                ),
            )
            streamingClient.postEvent(sessionId, elapsedNs, wallTimeUtc, eventType, severity, message)
        }

        streamingClient.startSession(
            sessionId = sessionId,
            startWallTimeUtc = session.startWallTimeUtc,
            vehicleProfile = session.vehicleProfile,
            adapterName = session.adapterName,
            adapterAddress = session.adapterAddress,
            appVersion = session.appVersion,
            phoneModel = session.phoneModel,
        )

        LoggingStatus.state.value = LoggingUiState(
            connectionState = ConnectionState.CONNECTING,
            sessionId = sessionId,
            startedAtMs = System.currentTimeMillis(),
            performanceMode = performanceMode,
            performanceModeAvailable = vehicleProfile.performanceCatalog != null,
            tireCheckAvailable = vehicleProfile == VehicleProfile.MAZDA_6_2020,
            tireReading = TireNotifier.lastReading(applicationContext),
        )
        tireCheckRequested = false
        tireReplyWanted = false
        tireLightRequested = false
        tireScanRequested = false
        lastTireEventMs = 0L
        lastTireHistoryMs = 0L
        slowLeakChecked = false
        TireNotifier.loadScale(applicationContext)
        firstTireReading = null
        lastTireCheckMs = 0L
        lastTireOutcome = TireOutcome.OK
        movingSinceMs = 0L
        tireAlertedAt.clear()
        recordEvent(0L, "SESSION_START", "INFO", "$startDetails profile=${vehicleProfile.name}")
        if (vehicleProfile == VehicleProfile.GENERIC) {
            recordEvent(
                0L, "UNASSIGNED_CAR", "WARNING",
                "no dedicated profile for this car; polling standard Mode 01 PIDs only",
            )
        }
        if (performanceMode) {
            recordEvent(0L, "PERFORMANCE_MODE", "INFO", "performance mode on (session start)")
        }

        // GPS runs for the whole session regardless of Bluetooth reconnects - but only if the
        // Settings toggle has it on (see LocationSettings; off by default). When off, no
        // FusedLocationProviderClient request is ever made, not just an ignored result: the
        // point is avoiding the GPS chip's own battery cost, not merely discarding fixes after
        // the fact. OBD's own Vehicle Speed PID keeps working either way (see LocationSettings'
        // doc comment for why that's an acceptable trade, not just a cheaper one).
        val locationJob = if (LocationSettings.enabled.value) {
            serviceScope.launch {
                LocationCollector(applicationContext).samples(startElapsedNs).collect { sample ->
                    dao.insertLocation(
                        LocationEntity(
                            sessionId = sessionId,
                            elapsedNs = sample.elapsedNs,
                            wallTimeUtc = sample.wallTimeUtc,
                            latitude = sample.latitude,
                            longitude = sample.longitude,
                            altitudeM = sample.altitudeM,
                            speedMps = sample.speedMps,
                            bearingDeg = sample.bearingDeg,
                            horizontalAccuracyM = sample.horizontalAccuracyM,
                            provider = sample.provider,
                        ),
                    )
                    streamingClient.postLocation(sessionId, sample)
                    val current = LoggingStatus.state.value
                    LoggingStatus.state.value = current.copy(locationCount = current.locationCount + 1)
                }
            }
        } else {
            null
        }

        // CONFIRMED REAL BUG, fixed here: updateNotification() used to only ever be called once,
        // right after the initial connect finished, before the polling loop had produced any real
        // samples yet. LoggingStatus.state itself updates live on every measurement (the in-app UI
        // reads it directly and looks fine), but nothing was pushing those updates back into the
        // notification shown in the shade and on the lock screen, so it froze at whatever it said
        // in that first split second (often still "Initializing...") for the rest of the drive,
        // reported live: "the lock screen notification never updates, it stays at Initializing
        // always". A ticker on the session's own timescale, not tied to any one PID or reconnect
        // attempt, is what a display meant to be glanced at without unlocking the phone needs.
        val notificationTickerJob = serviceScope.launch {
            while (isActive) {
                delay(NOTIFICATION_UPDATE_INTERVAL_MS)
                updateNotification()
            }
        }

        var backoffMs = INITIAL_BACKOFF_MS
        var everConnected = false
        val transport = BluetoothTransport(applicationContext)

        try {
            while (currentCoroutineIsActive()) {
                try {
                    // Connect through the one-time reads, guarded by a watchdog rather than
                    // withTimeout. First attempt used withTimeout(SETUP_TIMEOUT_MS) alone and a
                    // review caught that it doesn't actually work here: every step in this chain
                    // (BluetoothSocket.connect(), then raw InputStream/OutputStream reads for the
                    // AT handshake and one-time PID reads, inside the third-party
                    // ObdDeviceConnection this session's ElmSession wraps) is a plain blocking
                    // call with no suspension point of its own. Coroutine cancellation is
                    // cooperative: it can only throw at a suspension point, and a thread parked
                    // inside a blocking read has none to be caught at, so withTimeout's deadline
                    // would not actually fire until the blocked call already returned on its own,
                    // i.e. never, for the exact hang it was meant to catch. Confirmed for real
                    // before either fix: a session sat at connectionState=INITIALIZING,
                    // measurementCount=0 for 34 minutes with no recovery, see KNOWN_ISSUES.md.
                    //
                    // A watchdog on the side fixes this for real: closing a Java socket from a
                    // different thread makes any read already blocked on it throw IOException
                    // immediately, a genuine interrupt rather than a cancellation request the
                    // blocked thread has no chance to notice. That exception unwinds normally
                    // into the catch block below, the same recovery path an ordinary connection
                    // failure already takes: log a RECONNECT event, back off, try again.
                    val setupWatchdog = serviceScope.launch {
                        delay(SETUP_TIMEOUT_MS)
                        transport.close()
                    }
                    val scheduler = try {
                        LoggingStatus.state.value = LoggingStatus.state.value.copy(
                            connectionState = ConnectionState.CONNECTING,
                            statusMessage = "Connecting to adapter...",
                        )
                        transport.connect(deviceAddress)

                        LoggingStatus.state.value = LoggingStatus.state.value.copy(
                            connectionState = ConnectionState.INITIALIZING,
                            statusMessage = "Initializing OBD adapter...",
                        )
                        val input = transport.inputStream ?: error("No input stream")
                        val output = transport.outputStream ?: error("No output stream")
                        val fastOutput = FastPollStream(output)
                        val elmSession = ElmSession(input, fastOutput)
                        val initResult = elmSession.initialize()
                        val raw = RawElm(input, output)
                        val adapterInfo = AdapterProbe.identify { raw.ask(it) }
                        recordEvent(System.nanoTime() - startElapsedNs, "ADAPTER", "INFO", adapterInfo.describe())
                        // A plain ELM327 stays as before: no extra setup, no request suffix.
                        suspend fun applyFastPolling() {
                            if (!adapterInfo.isStn) return
                            fastOutput.enabled = AdapterProbe.enableFastPolling { raw.ask(it, 6_000L) }
                            recordEvent(
                                System.nanoTime() - startElapsedNs, "ADAPTER", "INFO",
                                "fast polling ${if (fastOutput.enabled) "on (engine ECU, reply count 1)" else "off"}",
                            )
                        }
                        dao.updateSession(session.copy(sessionId = sessionId, protocol = initResult.protocol))

                        val scheduler = PidScheduler(
                            betweenPasses = {
                                scheduleAutomaticTireCheck()
                                if (tireLightRequested && !tireCheckRequested) {
                                    tireLightRequested = false
                                    lightTireRead(raw, if (fastOutput.enabled) "7E0" else "7DF") {
                                        fastOutput.enabled = false
                                        elmSession.initialize()
                                        applyFastPolling()
                                    }
                                }
                                if (tireScanRequested) {
                                    tireScanRequested = false
                                    scanTireModule(raw, if (fastOutput.enabled) "7E0" else "7DF") {
                                        fastOutput.enabled = false
                                        elmSession.initialize()
                                        applyFastPolling()
                                    }
                                }
                                if (tireCheckRequested) {
                                    tireCheckRequested = false
                                    checkTires(raw, adapterInfo) {
                                        fastOutput.enabled = false
                                        elmSession.initialize()
                                        applyFastPolling()
                                    }
                                }
                            },
                            elmSession = elmSession,
                            startElapsedNs = startElapsedNs,
                            catalog = vehicleProfile.catalog,
                            onMeasurement = { sample ->
                                dao.insertMeasurement(
                                    MeasurementEntity(
                                        sessionId = sessionId,
                                        sequence = sample.sequence,
                                        wallTimeUtc = sample.wallTimeUtc,
                                        elapsedNs = sample.elapsedNs,
                                        pidTag = sample.pidTag,
                                        canonicalName = sample.canonicalName,
                                        valueNumeric = sample.valueNumeric,
                                        valueText = sample.valueText,
                                        unit = sample.unit,
                                        latencyMs = sample.latencyMs,
                                        qualityFlag = sample.qualityFlag,
                                        rawResponse = sample.rawResponse,
                                    ),
                                )
                                streamingClient.postMeasurement(sessionId, sample)

                                var engineDetected = LoggingStatus.state.value.engineDetected
                                if (sample.canonicalName == "Engine RPM") {
                                    rpmSamplesSeen++
                                    if ((sample.valueNumeric ?: 0.0) > PLAUSIBLE_RPM_FLOOR) {
                                        plausibleRpmSeen = true
                                    }
                                    engineDetected = when {
                                        plausibleRpmSeen -> TriState.YES
                                        rpmSamplesSeen >= RPM_SAMPLES_BEFORE_CONCLUDING_ENGINE_OFF -> TriState.NO
                                        else -> TriState.PENDING
                                    }
                                }

                                val current = LoggingStatus.state.value
                                LoggingStatus.state.value = current.copy(
                                    connectionState = ConnectionState.LOGGING,
                                    measurementCount = current.measurementCount + 1,
                                    lastSampleAtMs = System.currentTimeMillis(),
                                    engineDetected = engineDetected,
                                    // The live gauge cluster's whole data source, updated at
                                    // exactly the point this same sample is committed to Room, so
                                    // the screen can never show a value that was never recorded.
                                    // Last write wins per canonicalName; the map holds one entry
                                    // per PID in the catalog, roughly thirty, so copying it per
                                    // poll costs far less than the Room insert immediately above
                                    // it, and a StateFlow needs a fresh instance to emit at all.
                                    latestValues = current.latestValues +
                                        (sample.canonicalName to sample),
                                )
                            },
                            onEvent = { event ->
                                recordEvent(event.elapsedNs, event.eventType, event.severity, event.message)
                            },
                            sequence = sharedSequence,
                            catalogSelector = {
                                if (performanceMode) {
                                    vehicleProfile.performanceCatalog ?: vehicleProfile.catalog
                                } else {
                                    vehicleProfile.catalog
                                }
                            },
                        )

                        val oneTimeResults = scheduler.runOneTimeReads()
                        for ((key, result) in oneTimeResults) {
                            recordEvent(
                                System.nanoTime() - startElapsedNs, "ONE_TIME_READ", "INFO",
                                "$key=${result.value} | raw=${result.rawResponse}",
                            )
                        }
                        // After the one-time reads, so trouble codes still come from every module.
                        applyFastPolling()
                        scheduler
                    } finally {
                        // Disarm on any exit, success or failure: a watchdog left armed after
                        // setup genuinely finished would close the transport out from under a
                        // healthy, actively-polling connection SETUP_TIMEOUT_MS later.
                        setupWatchdog.cancel()
                    }

                    backoffMs = INITIAL_BACKOFF_MS // reset after a successful (re)connect
                    everConnected = true
                    updateNotification()
                    scheduler.run { currentCoroutineIsActive() }
                } catch (e: Exception) {
                    if (!currentCoroutineIsActive()) break
                    transport.close()
                    val current = LoggingStatus.state.value
                    LoggingStatus.state.value = current.copy(
                        connectionState = ConnectionState.RECONNECTING,
                        reconnectCount = current.reconnectCount + 1,
                        statusMessage = "Reconnecting: ${e.message ?: e::class.simpleName}",
                    )
                    recordEvent(
                        System.nanoTime() - startElapsedNs, "RECONNECT", "WARNING",
                        e.message ?: e::class.simpleName ?: "unknown error",
                    )
                    // An automation start fires every time the car links up, including the days
                    // the adapter is not in this car or is unplugged. Without a limit that session
                    // retries until someone notices the notification.
                    if (!everConnected && System.nanoTime() - startElapsedNs > NO_OBD_TIMEOUT_NS) {
                        recordEvent(
                            System.nanoTime() - startElapsedNs, "NO_OBD", "WARNING",
                            "no OBD connection after ${NO_OBD_TIMEOUT_NS / 1_000_000_000L}s; ending the session",
                        )
                        stopSession(notes = null, stopDetails = null, status = "NO_OBD")
                        break
                    }
                    delay(backoffMs)
                    backoffMs = (backoffMs * 2).coerceAtMost(MAX_BACKOFF_MS)
                }
            }
        } finally {
            locationJob?.cancel()
            notificationTickerJob.cancel()
            transport.close()
        }
    }

    private fun currentCoroutineIsActive(): Boolean = sessionJob?.isActive == true

    private fun stopSession(notes: String? = null, stopDetails: String? = null, status: String = "COMPLETED") {
        val sessionId = currentSessionId
        activeProfile = null
        serviceScope.launch {
            // Inserted before anything else so the event is in Room by the time backfill reads it.
            if (stopDetails != null) insertSessionEvent("SESSION_STOP", "INFO", stopDetails)
            sessionJob?.cancel()
            sessionJob = null
            if (sessionId != null) {
                val dao = AppDatabase.getInstance(applicationContext).sessionDao()
                val endWallTimeUtc = System.currentTimeMillis()
                dao.getSession(sessionId)?.let { s ->
                    dao.updateSession(
                        s.copy(
                            endWallTimeUtc = endWallTimeUtc,
                            completionStatus = status,
                            // Written here, before backfill runs, so the note is already on the
                            // row when CsvExporter's metadata.json is written. A blank/absent
                            // note keeps whatever was there rather than clearing it.
                            notes = notes?.takeIf { it.isNotBlank() } ?: s.notes,
                        ),
                    )
                }
                streamingClient.endSession(sessionId, endWallTimeUtc, status)
                // The note typed into the Stop dialog. /start fired before it existed and /end
                // carries no note field, so without this the server's copy stays null for a note
                // the driver typed thirty seconds ago. Fire-and-forget, after the local write:
                // Room already has it, and a note failing to reach the server is not a reason to
                // interrupt anyone. Skipped entirely when the stop carried no note (the
                // notification's Stop action), so nothing blanks a note already on the server.
                notes?.takeIf { it.isNotBlank() }?.let { streamingClient.updateSessionNotes(sessionId, it) }

                LoggingStatus.state.value = LoggingStatus.state.value.copy(
                    statusMessage = "Verifying complete upload...",
                )
                // Shared with BackfillRetryWorker (see BackfillCoordinator.kt) so there's exactly
                // one place that knows how to take a session from "logged locally" to "confirmed
                // uploaded and analyzed", and so the persisted SessionEntity fields it writes stay
                // in sync with what the live UI below shows.
                val outcome = runBackfillAndAnalysis(dao, streamingClient, sessionId)
                LoggingStatus.state.value = LoggingStatus.state.value.copy(
                    backfillStatus = if (outcome.backfillSucceeded) TriState.YES else TriState.NO,
                    backfillMessage = outcome.backfillMessage,
                )

                if (!outcome.backfillSucceeded) {
                    // Room already has this session marked FAILED (persisted inside
                    // runBackfillAndAnalysis); queue a background retry so it isn't stranded if
                    // the user closes the app right now instead of waiting on this screen.
                    // Confirmed real need: exactly this happened on a real driveway test.
                    BackfillRetryWorker.enqueueSweep(applicationContext)
                } else {
                    LoggingStatus.state.value = LoggingStatus.state.value.copy(statusMessage = "Analyzing drive...")
                    LoggingStatus.state.value = LoggingStatus.state.value.copy(
                        analysisStatus = when (outcome.analysisStatus) {
                            "DONE" -> TriState.YES
                            "FAILED" -> TriState.NO
                            else -> TriState.PENDING
                        },
                        analysisSummary = outcome.analysisSummary,
                        analysisMessage = outcome.analysisMessage ?: "",
                    )
                }
            }
            releaseWakeLock()
            LoggingStatus.state.value = LoggingStatus.state.value.copy(
                connectionState = ConnectionState.DISCONNECTED,
                statusMessage = "Session complete",
            )
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    override fun onDestroy() {
        releaseWakeLock()
        serviceJob.cancel()
        super.onDestroy()
    }

    private fun acquireWakeLock() {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "DriveTrace::LoggingWakeLock").apply {
            acquire(2 * 60 * 60 * 1000L /* 2h safety cap */)
        }
    }

    private fun releaseWakeLock() {
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Drive logging",
            NotificationManager.IMPORTANCE_LOW,
        ).apply { description = "Ongoing OBD + GPS drive logging session" }
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    private fun buildNotification(text: String): Notification {
        val openAppIntent = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE,
        )
        // getForegroundService(), not getService(): confirmed for real, twice, with logcat
        // open both times, that a plain getService() PendingIntent tapped from this
        // notification's action never reached onStartCommand at all (ACTION_START logs a
        // clear ActivityManager line every time; ACTION_STOP left zero trace anywhere,
        // system-level or app-level, on this OEM's ColorOS build). getForegroundService()
        // is the platform's own recommended replacement for exactly this case, a notification
        // action targeting an already-foreground service, and is the pattern media-session
        // pause/stop actions use for the same reason. Safe to call again on an
        // already-foreground service: the "must call startForeground() promptly" requirement
        // is tracked per-service, not per start call, so this doesn't need a matching
        // startForeground() in the ACTION_STOP branch. See KNOWN_ISSUES.md.
        val stopPendingIntent = PendingIntent.getForegroundService(
            this, 0, stopIntent(this),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("DriveTrace logging")
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentIntent(openAppIntent)
            .addAction(R.drawable.ic_notification, "Stop", stopPendingIntent)
            .setOngoing(true)
            // Unset defaults to VISIBILITY_PRIVATE, which redacts this notification's content
            // (and, on a locked device, can drop its action buttons entirely, the Stop action
            // included) down to a generic "content hidden" line on a secured lock screen. Nothing
            // here is sensitive, sample counts and connection state, so there is no reason to ask
            // for that redaction; PUBLIC is what makes Stop reachable without unlocking the phone.
            // Still subject to the device's own "hide sensitive notifications" lock screen
            // setting if the user has that on, which this can't and shouldn't override.
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .build()
    }

    private fun updateNotification() {
        val state = LoggingStatus.state.value
        val warning = if (state.engineDetected == TriState.NO) {
            " | No real vehicle data - check ignition"
        } else {
            ""
        }
        val mode = if (state.performanceMode) " | PERF" else ""
        val text = "Samples: ${state.measurementCount} | GPS: ${state.locationCount} | ${state.connectionState}$mode$warning"
        val manager = getSystemService(NotificationManager::class.java)
        manager.notify(NOTIFICATION_ID, buildNotification(text))
    }
}
