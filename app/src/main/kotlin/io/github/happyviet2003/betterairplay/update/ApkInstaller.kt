package io.github.happyviet2003.betterairplay.update

import android.app.Application
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.os.Build
import androidx.core.content.pm.PackageInfoCompat
import io.github.happyviet2003.betterairplay.core.update.CancelToken
import io.github.happyviet2003.betterairplay.core.update.ReleaseInfo
import io.github.happyviet2003.betterairplay.core.update.ReleaseVersion
import io.github.happyviet2003.betterairplay.core.update.UpdateException
import io.github.happyviet2003.betterairplay.core.update.UpdateInstaller
import io.github.happyviet2003.betterairplay.core.update.UpdatePackage
import io.github.happyviet2003.betterairplay.core.update.UpdateProblem
import java.io.File
import java.io.IOException

/** Prüft die geladene APK und übergibt sie dem PackageInstaller. Das Ergebnis meldet der [InstallResultReceiver]. */
internal class ApkInstaller(
    private val app: Application,
    private val prefs: UpdatePreferences,
    current: ReleaseVersion,
    baseUrl: String,
) : UpdateInstaller {
    private val packageManager = app.packageManager
    private val installer = packageManager.packageInstaller
    private val downloads = UpdatePackage(current, File(app.cacheDir, "update"), baseUrl)

    @Volatile
    private var sessionId = NO_SESSION

    /** Vor Android 8 gibt es keine Freigabe je App, dort fragt das System selbst nach. */
    fun isAllowed() = Build.VERSION.SDK_INT < 26 || packageManager.canRequestPackageInstalls()

    fun isCurrent(session: Int) = session == sessionId

    /** true, wenn das System den Vorgang verworfen hat, ohne ein Ergebnis zu melden. */
    fun isSessionLost() = sessionId != NO_SESSION && installer.getSessionInfo(sessionId) == null

    fun cleanUp() = downloads.cleanUp()

    override fun download(release: ReleaseInfo, cancel: CancelToken, onProgress: (Int) -> Unit): File {
        sessionId = NO_SESSION
        return downloads.download(release, cancel, onProgress)
    }

    override fun install(apk: File, release: ReleaseInfo, cancel: CancelToken) {
        try {
            verify(apk)
            commit(apk, release, cancel)
        } finally {
            cleanUp()
        }
    }

    private fun verify(apk: File) {
        val archive = packageManager.getPackageArchiveInfo(apk.path, SIGNATURE_FLAGS)
            ?: throw UpdateException(UpdateProblem.BAD_APK)
        val installed = packageManager.getPackageInfo(app.packageName, SIGNATURE_FLAGS)
        if (archive.packageName != app.packageName) throw UpdateException(UpdateProblem.WRONG_PACKAGE)
        if (PackageInfoCompat.getLongVersionCode(archive) <= PackageInfoCompat.getLongVersionCode(installed)) {
            throw UpdateException(UpdateProblem.NOT_NEWER)
        }
        val expected = signatures(installed)
        if (expected.isEmpty() || signatures(archive) != expected) throw UpdateException(UpdateProblem.WRONG_SIGNATURE)
    }

    @Suppress("DEPRECATION")
    private fun signatures(info: PackageInfo): Set<Signature> {
        val signers = if (Build.VERSION.SDK_INT >= 28) info.signingInfo?.apkContentsSigners else null
        return (signers ?: info.signatures).orEmpty().toSet()
    }

    private fun commit(apk: File, release: ReleaseInfo, cancel: CancelToken) {
        installer.mySessions.forEach { abandon(it.sessionId) }
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        params.setAppPackageName(app.packageName)
        params.setSize(apk.length())
        if (Build.VERSION.SDK_INT >= 31) {
            params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        }
        var committed = false
        try {
            val id = installer.createSession(params)
            sessionId = id
            cancel.onCancel {
                abandon(id)
                prefs.pending = null
            }
            installer.openSession(id).use { session ->
                session.openWrite("base.apk", 0, apk.length()).use { output ->
                    apk.inputStream().use { it.copyTo(output, 64 * 1024) }
                    session.fsync(output)
                }
                cancel.check()
                prefs.pending = UpdatePreferences.Release(release.version, release.notes)
                session.commit(resultSender(id))
                committed = true
            }
        } catch (e: IOException) {
            throw UpdateException(UpdateProblem.NO_SPACE, cause = e)
        } catch (e: SecurityException) {
            throw UpdateException(UpdateProblem.BLOCKED, cause = e)
        } finally {
            if (!committed) {
                prefs.pending = null
                abandon(sessionId)
            }
        }
    }

    private fun resultSender(id: Int) = PendingIntent.getBroadcast(
        app,
        id,
        Intent(app, InstallResultReceiver::class.java),
        // Das System trägt das Ergebnis in den Intent ein, deshalb muss er veränderbar sein.
        PendingIntent.FLAG_UPDATE_CURRENT or if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0,
    ).intentSender

    private fun abandon(id: Int) {
        try {
            installer.abandonSession(id)
        } catch (_: SecurityException) {
            // Gibt es schon nicht mehr.
        }
    }

    companion object {
        private const val NO_SESSION = -1

        // GET_SIGNATURES auch ab API 28: Android 9 (Fire OS 7) liest die Signatur einer APK-Datei nur damit ein.
        @Suppress("DEPRECATION")
        private val SIGNATURE_FLAGS =
            PackageManager.GET_SIGNATURES or if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else 0

        fun problem(status: Int): UpdateProblem = when (status) {
            PackageInstaller.STATUS_FAILURE_ABORTED -> UpdateProblem.CANCELLED
            PackageInstaller.STATUS_FAILURE_BLOCKED -> UpdateProblem.BLOCKED
            PackageInstaller.STATUS_FAILURE_CONFLICT -> UpdateProblem.CONFLICT
            PackageInstaller.STATUS_FAILURE_INCOMPATIBLE -> UpdateProblem.INCOMPATIBLE
            PackageInstaller.STATUS_FAILURE_INVALID -> UpdateProblem.BAD_APK
            PackageInstaller.STATUS_FAILURE_STORAGE -> UpdateProblem.NO_SPACE
            else -> UpdateProblem.INSTALL
        }
    }
}
