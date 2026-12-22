package com.ericbarone.drivetrace

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.ericbarone.drivetrace.update.AppUpdater
import kotlinx.coroutines.launch
import com.ericbarone.drivetrace.obd.VehicleProfile
import com.ericbarone.drivetrace.service.BackfillRetryWorker
import com.ericbarone.drivetrace.service.DriveLoggingService
import com.ericbarone.drivetrace.service.LoggingStatus
import com.ericbarone.drivetrace.service.LoggingUiState
import com.ericbarone.drivetrace.ui.CompareScreen
import com.ericbarone.drivetrace.ui.DashboardScreen
import com.ericbarone.drivetrace.ui.DisplaySettings
import com.ericbarone.drivetrace.ui.LocationSettings
import com.ericbarone.drivetrace.ui.HistoryScreen
import com.ericbarone.drivetrace.ui.LoggingScreen
import com.ericbarone.drivetrace.ui.SettingsScreen
import com.ericbarone.drivetrace.ui.SetupScreen
import com.ericbarone.drivetrace.ui.TripReportScreen
import com.ericbarone.drivetrace.ui.theme.DriveTraceTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Quiet daily check; downloads a newer build and leaves the install to a tap in Settings.
        lifecycleScope.launch { AppUpdater.checkAndDownload(applicationContext, force = false) }
        // Opportunistic: catches anything stranded from a previous run (app killed before a
        // failed backfill could retry, phone rebooted, etc.) every time the app is opened, on
        // top of WorkManager's own network-regained retries. Cheap and safe to call every launch,
        // enqueueUniqueWork + KEEP means this just no-ops if a sweep is already queued/running.
        BackfillRetryWorker.enqueueSweep(applicationContext)
        // Before setContent, so the first frame is already in the right display mode rather than
        // rendering the standard palette and correcting itself a frame later.
        DisplaySettings.load(applicationContext)
        LocationSettings.load(applicationContext)

        setContent {
            val skinId by DisplaySettings.skin.collectAsState()
            val highContrast by DisplaySettings.highContrast.collectAsState()
            DriveTraceTheme(skinId = skinId, highContrast = highContrast) {
                val status by LoggingStatus.state.collectAsState()
                // rememberSaveable, not remember: this screen used to warp back to Setup on
                // rotation (see KNOWN_ISSUES.md) because plain remember state doesn't survive
                // Activity recreation. android:screenOrientation="portrait" in the manifest now
                // stops rotation from causing that recreation at all, but this stays
                // rememberSaveable anyway as defense-in-depth against the same class of loss from
                // process death under memory pressure while the drive-logging foreground service
                // keeps running in the background through a long drive.
                var showHistory by rememberSaveable { mutableStateOf(false) }
                // Same pattern, same reason, for the Settings destination the header's gear opens.
                var showSettings by rememberSaveable { mutableStateOf(false) }
                // And for the server-backed all-drives Dashboard the header's trend glyph opens.
                var showDashboard by rememberSaveable { mutableStateOf(false) }
                // The two drives the logbook handed over, or null for "not comparing anything".
                // Two Longs rather than a route object because rule 10 still holds: five screens
                // do not need a navigation framework, they need one more `when` branch.
                var compareA by rememberSaveable { mutableStateOf<Long?>(null) }
                var compareB by rememberSaveable { mutableStateOf<Long?>(null) }
                val comparing = compareA != null && compareB != null
                // The drive the logbook wants read in full, or null for "not reading one". One
                // Long, same reasoning as the two above: a session ID is the whole route.
                var reportSessionId by rememberSaveable { mutableStateOf<Long?>(null) }
                when {
                    status.sessionId != null -> LoggingScreen(
                        status = status,
                        onStop = { note -> startService(DriveLoggingService.stopIntent(this, note)) },
                        onNewSession = { LoggingStatus.state.value = LoggingUiState() },
                        onSetPerformanceMode = { on ->
                            startService(
                                DriveLoggingService.performanceModeIntent(this, if (on) "on" else "off"),
                            )
                        },
                        onCheckTires = { startService(DriveLoggingService.checkTiresIntent(this, full = true)) },
                        onScanTireModule = { startService(DriveLoggingService.scanTireModuleIntent(this)) },
                    )
                    // Ahead of the logbook branch, and `showHistory` deliberately stays true
                    // underneath, so Back off this screen lands on the list that opened it.
                    comparing -> CompareScreen(
                        sessionIdA = compareA!!,
                        sessionIdB = compareB!!,
                        onBack = { compareA = null; compareB = null },
                    )
                    // Same placement and the same reason as the comparison above: ahead of the
                    // logbook branch with `showHistory` still true underneath, so Back off the
                    // report lands on the list that opened it rather than on Setup.
                    reportSessionId != null -> TripReportScreen(
                        sessionId = reportSessionId!!,
                        onBack = { reportSessionId = null },
                    )
                    showHistory -> HistoryScreen(
                        onBack = { showHistory = false },
                        onCompare = { a, b -> compareA = a; compareB = b },
                        onOpenSession = { reportSessionId = it },
                    )
                    showSettings -> SettingsScreen(onBack = { showSettings = false })
                    showDashboard -> DashboardScreen(onBack = { showDashboard = false })
                    else -> SetupScreen(
                        onStartLogging = { address, vehicleProfile ->
                            ContextCompat.startForegroundService(
                                this, DriveLoggingService.startIntent(this, address, vehicleProfile),
                            )
                        },
                        onShowHistory = { showHistory = true },
                        onShowSettings = { showSettings = true },
                        onShowDashboard = { showDashboard = true },
                    )
                }
            }
        }
    }
}
