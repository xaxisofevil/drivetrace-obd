package com.ericbarone.drivetrace.update

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.app.NotificationCompat
import com.ericbarone.drivetrace.BuildConfig
import com.ericbarone.drivetrace.service.ConnectionState
import com.ericbarone.drivetrace.service.LoggingStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

data class UpdateRelease(val versionCode: Long, val versionName: String, val sha256: String, val size: Long)

data class UpdateUiState(
    val message: String = "",
    val available: UpdateRelease? = null,
    /** The downloaded APK has been verified and is ready to install. */
    val ready: Boolean = false,
    val busy: Boolean = false,
)

/**
 * Self-update from the ingest server (see server/ingest_server.py, scripts/publish_apk.py).
 * Checks at most every [CHECK_EVERY_MS], downloads a newer build and verifies its SHA-256, and
 * installs it only when the user taps Install and no logging session is running: replacing the app
 * kills its process, which would end a drive's log.
 */
object AppUpdater {
    const val CHANNEL_ID = "app_updates"
    const val ACTION_INSTALL_RESULT = "com.ericbarone.drivetrace.action.INSTALL_RESULT"
    private const val PREFS = "app_update"
    private const val KEY_LAST_CHECK = "last_check_ms"
    private const val KEY_NOTIFIED = "notified_version"
    private const val CHECK_EVERY_MS = 6 * 60 * 60_000L
    private const val NOTIFICATION_ID = 7001

    val state = MutableStateFlow(UpdateUiState())

    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    fun installedVersion(context: Context): Long =
        context.packageManager.getPackageInfo(context.packageName, 0).longVersionCode

    private fun apkFile(context: Context) = File(File(context.cacheDir, "updates").apply { mkdirs() }, "update.apk")

    private fun get(path: String): Request =
        Request.Builder().url(BuildConfig.INGEST_BASE_URL.trimEnd('/') + path)
            .addHeader("Authorization", "Bearer ${BuildConfig.INGEST_TOKEN}").build()

    /** Asks the server for the newest build and downloads it if it is newer than this one. */
    suspend fun checkAndDownload(context: Context, force: Boolean) = withContext(Dispatchers.IO) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        if (!force && now - prefs.getLong(KEY_LAST_CHECK, 0L) < CHECK_EVERY_MS) return@withContext
        if (BuildConfig.INGEST_BASE_URL.isBlank()) {
            state.value = UpdateUiState(message = "No update server configured")
            return@withContext
        }
        state.value = state.value.copy(busy = true, message = "Checking for updates...")
        try {
            val release = client.newCall(get("/app/update")).execute().use { r ->
                if (r.code == 404) return@use null
                check(r.isSuccessful) { "server answered ${r.code}" }
                val j = JSONObject(r.body!!.string())
                UpdateRelease(j.getLong("versionCode"), j.getString("versionName"), j.getString("sha256"), j.getLong("size"))
            }
            prefs.edit().putLong(KEY_LAST_CHECK, now).apply()
            val installed = installedVersion(context)
            when {
                release == null -> state.value = UpdateUiState(message = "No update published")
                release.versionCode <= installed -> state.value = UpdateUiState(message = "Up to date (build $installed)")
                else -> download(context, release, prefs)
            }
        } catch (e: Exception) {
            state.value = UpdateUiState(message = "Update check failed: ${e.message}")
        }
    }

    private fun download(context: Context, release: UpdateRelease, prefs: android.content.SharedPreferences) {
        state.value = UpdateUiState(available = release, busy = true, message = "Downloading build ${release.versionCode}...")
        val target = apkFile(context)
        client.newCall(get("/app/update/apk")).execute().use { r ->
            check(r.isSuccessful) { "download answered ${r.code}" }
            target.outputStream().use { out -> r.body!!.byteStream().copyTo(out) }
        }
        val digest = MessageDigest.getInstance("SHA-256").digest(target.readBytes())
            .joinToString("") { "%02x".format(it) }
        if (digest != release.sha256 || target.length() != release.size) {
            target.delete()
            state.value = UpdateUiState(message = "Downloaded file failed its checksum; not installing")
            return
        }
        state.value = UpdateUiState(available = release, ready = true, message = "Build ${release.versionCode} is ready to install")
        if (prefs.getLong(KEY_NOTIFIED, 0L) != release.versionCode) {
            prefs.edit().putLong(KEY_NOTIFIED, release.versionCode).apply()
            notify(context, "DriveTrace update ready", "Build ${release.versionCode}. Open Settings > Updates to install when the car is off.", null)
        }
    }

    fun sessionRunning(): Boolean =
        LoggingStatus.state.value.connectionState.let { it != ConnectionState.DISCONNECTED && it != ConnectionState.FAILED }

    /** Hands the verified APK to the system installer. Refuses while a logging session runs. */
    fun install(context: Context) {
        val release = state.value.available
        val file = apkFile(context)
        if (!state.value.ready || release == null || !file.isFile) {
            state.value = state.value.copy(message = "No update is ready")
            return
        }
        if (sessionRunning()) {
            state.value = state.value.copy(message = "A logging session is running; stop it before installing")
            return
        }
        if (!context.packageManager.canRequestPackageInstalls()) {
            state.value = state.value.copy(message = "Allow \"Install unknown apps\" for DriveTrace, then press Install again")
            context.startActivity(
                Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
            return
        }
        try {
            val installer = context.packageManager.packageInstaller
            val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
            if (Build.VERSION.SDK_INT >= 31) params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
            val id = installer.createSession(params)
            installer.openSession(id).use { session ->
                file.inputStream().use { input ->
                    session.openWrite("drivetrace.apk", 0, file.length()).use { out ->
                        input.copyTo(out)
                        session.fsync(out)
                    }
                }
                val callback = PendingIntent.getBroadcast(
                    context, id,
                    Intent(context, UpdateInstallReceiver::class.java).setAction(ACTION_INSTALL_RESULT).setPackage(context.packageName),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
                )
                session.commit(callback.intentSender)
            }
            state.value = state.value.copy(message = "Installing build ${release.versionCode}...")
        } catch (e: Exception) {
            state.value = state.value.copy(message = "Install failed: ${e.message}")
        }
    }

    fun notify(context: Context, title: String, text: String, action: Intent?) {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.createNotificationChannel(NotificationChannel(CHANNEL_ID, "App updates", NotificationManager.IMPORTANCE_DEFAULT))
        val intent = action ?: context.packageManager.getLaunchIntentForPackage(context.packageName)
        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle(title)
            .setContentText(text)
            .setAutoCancel(true)
        if (intent != null) {
            builder.setContentIntent(PendingIntent.getActivity(context, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
        }
        runCatching { manager.notify(NOTIFICATION_ID, builder.build()) }
    }
}
