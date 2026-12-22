package io.github.happyviet2003.betterairplay.update

import android.app.Application
import android.content.BroadcastReceiver
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.net.Uri
import androidx.core.content.edit
import io.github.happyviet2003.betterairplay.BuildConfig
import io.github.happyviet2003.betterairplay.core.update.GitHubReleaseSource

/** Testwerte für den Updater. Gibt es nur im Debug-Build. */
private class DebugUpdates(private val context: Context) {
    private val prefs = context.getSharedPreferences("updates_debug", Context.MODE_PRIVATE)

    /** Die vorgetäuschte Version gilt nur, bis ein echtes Update die App ersetzt. */
    private val installId = context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime

    fun apply() {
        UpdateConfig.baseUrl = prefs.getString("url", null) ?: GitHubReleaseSource.API_URL
        UpdateConfig.installedVersion =
            prefs.getString("version", null)?.takeIf { prefs.getLong("installId", 0) == installId } ?: BuildConfig.VERSION_NAME
    }

    fun save(url: String?, version: String?) = prefs.edit(commit = true) {
        url?.let { putString("url", it.trimEnd('/')) }
        version?.let { putString("version", it).putLong("installId", installId) }
    }

    fun reset() {
        prefs.edit(commit = true) { clear() }
        context.getSharedPreferences("updates", Context.MODE_PRIVATE).edit(commit = true) { clear() }
    }
}

/** Befehle per adb: `--ez reset true`, `--es url http://10.0.2.2:PORT`, `--es version 0.0.1`, `--ez check true`. */
class DebugUpdateReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val debug = DebugUpdates(context)
        val url = intent.getStringExtra("url")
        val version = intent.getStringExtra("version")
        val reset = intent.getBooleanExtra("reset", false)
        if (reset) debug.reset()
        debug.save(url, version)
        if (reset || url != null || version != null) {
            debug.apply()
            Updates.init(context.applicationContext as Application)
        }
        if (intent.getBooleanExtra("check", false)) Updates.checkNow()
    }
}

/** Setzt die Testwerte beim Start, bevor die App die Updates einrichtet. */
class DebugUpdateProvider : ContentProvider() {
    override fun onCreate(): Boolean {
        context?.let { DebugUpdates(it).apply() }
        return true
    }

    override fun query(uri: Uri, columns: Array<String>?, where: String?, args: Array<String>?, order: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, where: String?, args: Array<String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, where: String?, args: Array<String>?) = 0
}
