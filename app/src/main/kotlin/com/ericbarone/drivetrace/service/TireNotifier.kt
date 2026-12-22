package com.ericbarone.drivetrace.service

import android.content.Context
import android.content.Intent
import android.util.Log
import com.ericbarone.drivetrace.obd.Tire
import com.ericbarone.drivetrace.obd.TireLayout
import com.ericbarone.drivetrace.obd.TireScale
import com.ericbarone.drivetrace.obd.TireAlert
import com.ericbarone.drivetrace.obd.TireOutcome
import com.ericbarone.drivetrace.obd.TireReading
import com.ericbarone.drivetrace.obd.TireStatus

/**
 * Keeps the last tire reading and the caller to answer, and sends the answer as an explicit
 * broadcast. A caller (Pollux) names itself by adding `reply_package` and `reply_action` to any
 * authenticated automation command; those are remembered, so alerts raised later in the drive go
 * to the same place. Every extra in the reply is a String.
 */
object TireNotifier {
    private const val TAG = "DriveTraceTires"
    private const val PREFS = "tire_status"
    private const val KEY_LAST = "last_reading"
    private const val KEY_PACKAGE = "reply_package"
    private const val KEY_ACTION = "reply_action"
    private const val KEY_LAYOUT = "layout"
    private const val KEY_PSI_PER_COUNT = "psi_per_count"

    /** The caller truncates near 600 characters; stay under it. */
    private const val MAX_MESSAGE_CHARS = 600

    const val EXTRA_REPLY_PACKAGE = "reply_package"
    const val EXTRA_REPLY_ACTION = "reply_action"

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun rememberCaller(context: Context, intent: Intent) {
        val pkg = intent.getStringExtra(EXTRA_REPLY_PACKAGE)?.trim().orEmpty()
        val action = intent.getStringExtra(EXTRA_REPLY_ACTION)?.trim().orEmpty()
        if (pkg.isEmpty() || action.isEmpty()) return
        prefs(context).edit().putString(KEY_PACKAGE, pkg).putString(KEY_ACTION, action).apply()
    }

    fun layout(context: Context): TireLayout = TireLayout.parse(prefs(context).getString(KEY_LAYOUT, null))

    fun saveLayout(context: Context, layout: TireLayout) {
        prefs(context).edit().putString(KEY_LAYOUT, layout.encode()).apply()
    }

    /** Puts a gauge-calibrated scale into [TireScale]; the defaults apply until one is saved. */
    fun loadScale(context: Context) {
        val saved = prefs(context).getFloat(KEY_PSI_PER_COUNT, 0f).toDouble()
        TireScale.psiPerCount = if (saved > 0.0) saved else TireScale.DEFAULT_PSI_PER_COUNT
    }

    fun saveScale(context: Context, psiPerCount: Double) {
        prefs(context).edit().putFloat(KEY_PSI_PER_COUNT, psiPerCount.toFloat()).apply()
        TireScale.psiPerCount = psiPerCount
    }

    fun lastReading(context: Context): TireReading? = TireStatus.parse(prefs(context).getString(KEY_LAST, null))

    fun saveReading(context: Context, reading: TireReading) {
        prefs(context).edit().putString(KEY_LAST, TireStatus.encode(reading)).apply()
    }

    /**
     * Sends [status] ("ok", "asleep", "silent", "alert", "no_session") with the reading, if any.
     * [reason] is "query" for an answer to `tires` and "alert" for an unprompted warning. Nothing is
     * sent when no caller has identified itself.
     */
    fun send(
        context: Context,
        status: String,
        reason: String,
        reading: TireReading?,
        alerts: List<TireAlert>,
        message: String,
    ) {
        val pkg = prefs(context).getString(KEY_PACKAGE, null) ?: return
        val action = prefs(context).getString(KEY_ACTION, null) ?: return
        val layout = layout(context)
        val intent = Intent(action).setPackage(pkg)
            .putExtra("status", status)
            .putExtra("reason", reason)
            .putExtra("message", message.take(MAX_MESSAGE_CHARS))
            .putExtra("alerts", alerts.joinToString("; ") { "${layout.positionOf(it.tire).name}:${it.kind.name}" })
        if (reading != null) {
            intent.putExtra("age_s", ((System.currentTimeMillis() - reading.atMs) / 1000L).toString())
            for (tire in Tire.values()) {
                val key = layout.positionOf(tire).key
                intent.putExtra("psi_$key", TireStatus.fmt(reading.psi.getValue(tire)))
                reading.tempC[tire]?.let { intent.putExtra("temp_c_$key", TireStatus.fmt(it)) }
            }
        }
        runCatching { context.sendBroadcast(intent) }
            .onFailure { Log.w(TAG, "Reply to $pkg failed: ${it.message}") }
    }

    /** Answer for a `tires` command that cannot run a check: the last stored reading, with its age. */
    fun answerFromStore(context: Context, note: String) {
        val last = lastReading(context)
        val message = if (last == null) note else {
            val layout = layout(context)
            note + " " + TireStatus.sentence(TireOutcome.OK, last, TireStatus.alerts(last, null, layout), System.currentTimeMillis() - last.atMs, layout)
        }
        send(context, "no_session", "query", last, emptyList(), message)
    }
}
