package io.github.happyviet2003.betterairplay.update

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import io.github.happyviet2003.betterairplay.core.update.ReleaseVersion
import io.github.happyviet2003.betterairplay.core.update.SkippedVersion

internal class UpdatePreferences(context: Context) : SkippedVersion {
    class Release(val version: ReleaseVersion, val notes: String)

    private val prefs: SharedPreferences = context.getSharedPreferences("updates", Context.MODE_PRIVATE)

    override var skipped: String?
        get() = prefs.getString("skipped", null)
        set(value) = prefs.edit { putString("skipped", value) }

    /** Dem System übergebenes Update, bis der nächste Start das Ergebnis geprüft hat. */
    var pending: Release?
        get() = read("pending")
        set(value) = write("pending", value)

    /** Notizen der installierten Version für "Was ist neu?". */
    var installed: Release?
        get() = read("installed")
        set(value) = write("installed", value)

    /** Der Nutzer erteilt gerade die Erlaubnis zum Installieren. Android 11 kann die App dabei beenden. */
    var askedPermission: Boolean
        get() = prefs.getBoolean("askedPermission", false)
        set(value) = prefs.edit(commit = true) { putBoolean("askedPermission", value) }

    private fun read(key: String): Release? {
        val version = prefs.getString("${key}Version", null)?.let(ReleaseVersion::parse) ?: return null
        return Release(version, prefs.getString("${key}Notes", null).orEmpty())
    }

    // Sofort schreiben: Bei der Installation beendet Android den Prozess gleich danach.
    private fun write(key: String, release: Release?) = prefs.edit(commit = true) {
        putString("${key}Version", release?.version?.toString())
        putString("${key}Notes", release?.notes)
    }
}
