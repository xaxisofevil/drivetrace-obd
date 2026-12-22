package com.ericbarone.drivetrace.update

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller

/** Receives the system installer's progress for an update started by [AppUpdater.install]. */
class UpdateInstallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != AppUpdater.ACTION_INSTALL_RESULT) return
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val detail = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE).orEmpty()
        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION")
                val confirm = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT) ?: return
                confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                // Android may refuse a background launch, so the same screen is also a notification.
                runCatching { context.startActivity(confirm) }
                AppUpdater.notify(context, "Confirm the DriveTrace update", "Tap to finish installing.", confirm)
            }
            PackageInstaller.STATUS_SUCCESS -> Unit // the process is replaced; nothing left to report
            else -> AppUpdater.state.value = AppUpdater.state.value.copy(message = "Install failed: $detail ($status)")
        }
    }
}
