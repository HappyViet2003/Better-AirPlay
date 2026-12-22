package io.github.happyviet2003.betterairplay.update

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Nimmt Rückfragen und Ergebnisse des PackageInstallers entgegen. */
class InstallResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) = Updates.onInstallResult(intent)
}
