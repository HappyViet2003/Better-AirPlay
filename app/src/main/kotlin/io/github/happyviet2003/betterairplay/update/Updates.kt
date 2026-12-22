package io.github.happyviet2003.betterairplay.update

import android.annotation.SuppressLint
import android.app.Application
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import androidx.annotation.StringRes
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.IntentCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import io.github.happyviet2003.betterairplay.BuildConfig
import io.github.happyviet2003.betterairplay.R
import io.github.happyviet2003.betterairplay.core.update.GitHubReleaseSource
import io.github.happyviet2003.betterairplay.core.update.ReleaseSource
import io.github.happyviet2003.betterairplay.core.update.ReleaseVersion
import io.github.happyviet2003.betterairplay.core.update.UpdateException
import io.github.happyviet2003.betterairplay.core.update.UpdateMonitor
import io.github.happyviet2003.betterairplay.core.update.UpdateProblem
import io.github.happyviet2003.betterairplay.core.update.UpdateState
import io.github.happyviet2003.betterairplay.core.update.WorkerTimer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** Kurzer Stand für Startseite und Einstellungen. */
data class UpdateStatus(val message: String = "", val available: Boolean = false, val version: String? = null)

/** Verbindet Prüfung, Installation und Dialoge. Alles unterhalb der öffentlichen API läuft auf dem Hauptthread. */
object Updates {
    private sealed interface Screen {
        /** Angebot, danach Fortschritt oder Fehler desselben Updates. */
        data object Update : Screen
        data object Permission : Screen
        data object Manual : Screen
        class WhatsNew(val version: ReleaseVersion, val text: CharSequence) : Screen
        class NotApplied(val version: ReleaseVersion) : Screen
    }

    private const val RESUME_MS = 5 * 60_000L
    private const val MANUAL_ADDRESS = "github.com/${GitHubReleaseSource.REPOSITORY}/releases/latest"

    private val mutableStatus = MutableStateFlow(UpdateStatus())
    val status: StateFlow<UpdateStatus> = mutableStatus

    private val main = Handler(Looper.getMainLooper())
    private val timer = WorkerTimer(SystemClock::elapsedRealtime)
    private lateinit var app: Application
    private lateinit var prefs: UpdatePreferences
    private lateinit var installed: ReleaseVersion
    private lateinit var source: ReleaseSource
    private lateinit var installer: ApkInstaller
    private lateinit var monitor: UpdateMonitor

    private var activity: AppCompatActivity? = null
    @SuppressLint("StaticFieldLeak") // detach() gibt beide frei.
    private var dialog: UpdateDialog? = null
    private var streaming = false
    private var quiet = false

    /** Offene Seiten, die vorderste ist sichtbar. Während einer Übertragung warten alle. */
    private val screens = ArrayDeque<Screen>()

    /** Update aus dem vorigen Lauf der App, dessen Ergebnis noch niemand gesehen hat. */
    private var unconfirmed: UpdatePreferences.Release? = null

    /** Rückfrage des Systems, die auf eine sichtbare Activity wartet. */
    private var confirmation: Intent? = null

    /** Der vorige Lauf der App endete, während der Nutzer die Erlaubnis zum Installieren erteilte. 0 = nein. */
    private var resumeUntilMs = 0L

    /** Die Systemseiten liegen oft nur über der App, dann gibt es bei der Rückkehr kein onStart, nur onResume. */
    private val returnObserver = object : DefaultLifecycleObserver {
        override fun onResume(owner: LifecycleOwner) = onReturn()
    }

    /** Aus Application.onCreate. Ein weiterer Aufruf übernimmt eine geänderte [UpdateConfig]. */
    fun init(app: Application) {
        if (::monitor.isInitialized) monitor.stop()
        this.app = app
        prefs = UpdatePreferences(app)
        installed = ReleaseVersion.parse(UpdateConfig.installedVersion) ?: ReleaseVersion(0, 0, 0)
        source = GitHubReleaseSource(installed, UpdateConfig.baseUrl)
        installer = ApkInstaller(app, prefs, installed, UpdateConfig.baseUrl)
        monitor = UpdateMonitor(
            source, installer, installed, prefs, timer,
            onChange = { main.post(::refresh) },
            onAnnounce = { main.post(::announce) },
        )
        unconfirmed = prefs.pending
        resumeUntilMs = if (prefs.askedPermission) SystemClock.elapsedRealtime() + RESUME_MS else 0
        if (prefs.askedPermission) prefs.askedPermission = false
        screens.clear()
        timer.schedule(0, installer::cleanUp)
        monitor.start()
        refresh()
    }

    /** Aus Activity.onStart / onStop: Dialoge nur, solange eine Activity sichtbar ist. */
    fun attach(activity: AppCompatActivity) = onMain {
        closeDialog()
        this.activity = activity
        activity.lifecycle.addObserver(returnObserver)
        reportLastUpdate()
        askForConfirmation()
        resumeInterrupted()
        monitor.onForeground()
        refresh()
    }

    fun detach(activity: AppCompatActivity) = onMain {
        activity.lifecycle.removeObserver(returnObserver)
        // Beim Wechsel meldet sich die neue Activity an, bevor sich die alte abmeldet.
        if (this.activity === activity) {
            closeDialog()
            this.activity = null
        }
    }

    /** Während einer Übertragung erscheint kein Dialog. */
    fun setStreaming(active: Boolean) = onMain {
        streaming = active
        // Ein Download nähme dem Bild Bandbreite, und die Installation beendet die App. Das Angebot kommt danach wieder.
        if (active) cancelInstall()
        render()
    }

    /** Kein Dialog über der PIN und kurz nach der Übertragung. Ein Download läuft dabei weiter. */
    fun setQuiet(active: Boolean) = onMain {
        quiet = active
        continueAfterPermission()
        render()
    }

    fun onNetworkAvailable() = onMain { monitor.onNetworkAvailable() }

    /** Knopf "Nach Updates suchen". */
    fun checkNow() = onMain { monitor.check(manual = true) }

    /** Öffnet den Update-Dialog, wenn eines bereitsteht. */
    fun openDialog(activity: AppCompatActivity) = onMain {
        if (monitor.snapshot.release != null) open(activity, Screen.Update)
    }

    fun openWhatsNew(activity: AppCompatActivity) = onMain {
        val stored = prefs.installed?.takeIf { it.version == installed }
        if (stored != null) {
            open(activity, Screen.WhatsNew(installed, notesText(app, stored.notes)))
        } else {
            val loading = Screen.WhatsNew(installed, app.getString(R.string.update_whats_new_loading))
            open(activity, loading)
            loadNotes(loading)
        }
    }

    internal fun onInstallResult(intent: Intent) {
        val result = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        // Kommt erst im neuen Prozess an, der die Sitzung nicht mehr kennt.
        if (result == PackageInstaller.STATUS_SUCCESS) return reopenApp()
        if (!installer.isCurrent(intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, 0))) return
        when (result) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                confirmation = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_INTENT, Intent::class.java)
                askForConfirmation()
            }
            else -> {
                prefs.pending = null
                monitor.installFailed(ApkInstaller.problem(result), intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE))
            }
        }
    }

    /** Neuere Android-Versionen verhindern das still. Dann zeigt das nächste Öffnen das Ergebnis. */
    private fun reopenApp() {
        app.packageManager.getLaunchIntentForPackage(app.packageName)?.let(app::startActivity)
    }

    private fun announce() {
        if (Screen.Update !in screens) screens.addLast(Screen.Update)
        resumeInterrupted()
        render()
    }

    /** Der Nutzer hatte das Update schon gestartet, also ohne weiteren Klick fortfahren, sobald die App wieder offen ist. */
    private fun resumeInterrupted() {
        if (SystemClock.elapsedRealtime() > resumeUntilMs || activity == null || streaming || quiet) return
        if (monitor.snapshot.state != UpdateState.AVAILABLE) return
        resumeUntilMs = 0
        if (installer.isAllowed()) monitor.install()
    }

    private fun onReturn() {
        if (prefs.askedPermission) prefs.askedPermission = false
        if (monitor.snapshot.state == UpdateState.INSTALLING && installer.isSessionLost()) {
            monitor.installFailed(UpdateProblem.CANCELLED)
        }
        continueAfterPermission()
    }

    /** Zurück aus den Einstellungen mit erteilter Erlaubnis: ohne weiteren Klick fortfahren, aber nie während einer Übertragung. */
    private fun continueAfterPermission() {
        if (activity == null || streaming || quiet) return
        if (screens.firstOrNull() != Screen.Permission || !installer.isAllowed()) return
        screens.removeFirst()
        monitor.install()
    }

    private fun askForConfirmation() {
        val intent = confirmation ?: return
        val activity = activity ?: return
        confirmation = null
        if (monitor.snapshot.state != UpdateState.INSTALLING) return
        try {
            activity.startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            monitor.installFailed(UpdateProblem.BLOCKED)
        }
    }

    private fun reportLastUpdate() {
        val update = unconfirmed ?: return
        unconfirmed = null
        prefs.pending = null
        val actual = ReleaseVersion.parse(BuildConfig.VERSION_NAME) ?: return
        if (actual == update.version) {
            prefs.installed = update
            screens.addFirst(Screen.WhatsNew(actual, notesText(app, update.notes)))
        } else if (actual < update.version) {
            screens.addFirst(Screen.NotApplied(update.version))
        }
    }

    private fun loadNotes(loading: Screen.WhatsNew) {
        timer.schedule(0) {
            val text = try {
                notesText(app, source.notes(loading.version).orEmpty())
            } catch (e: UpdateException) {
                app.getString(R.string.update_whats_new_failed, problemText(app, e.problem, e.detail))
            }
            main.post {
                val index = screens.indexOf(loading)
                if (index >= 0) screens[index] = Screen.WhatsNew(loading.version, text)
                render()
            }
        }
    }

    private fun startInstall() {
        if (installer.isAllowed()) monitor.install() else push(Screen.Permission)
    }

    private fun cancelInstall() {
        confirmation = null
        monitor.cancel()
    }

    private fun openInstallSettings() {
        if (Build.VERSION.SDK_INT < 26) return
        prefs.askedPermission = true
        try {
            activity?.startActivity(
                Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${app.packageName}")),
            )
        } catch (_: ActivityNotFoundException) {
            push(Screen.Manual)
        }
    }

    private fun open(activity: AppCompatActivity, screen: Screen) {
        if (this.activity == null) this.activity = activity
        screens.removeAll { it::class == screen::class }
        push(screen)
    }

    private fun push(screen: Screen) {
        screens.addFirst(screen)
        render()
    }

    private fun close() {
        screens.removeFirstOrNull()
        render()
    }

    private fun refresh() {
        mutableStatus.value = statusOf(app, monitor.snapshot)
        render()
    }

    private fun render() {
        // Zurückgezogenes Release oder inzwischen aktuell: Es gibt nichts mehr anzubieten.
        if (monitor.snapshot.release == null) screens.remove(Screen.Update)
        val activity = activity?.takeUnless { it.isFinishing }
        val screen = screens.firstOrNull()
        if (activity == null || screen == null || streaming || quiet) return closeDialog()
        val dialog = dialog ?: UpdateDialog(activity).also { dialog = it }
        dialog.show(pageOf(screen))
    }

    private fun closeDialog() {
        dialog?.dismiss()
        dialog = null
    }

    private fun pageOf(screen: Screen): Page = when (screen) {
        Screen.Update -> updatePage()
        Screen.Permission -> Page(
            title = text(R.string.update_title_permission),
            text = text(R.string.update_permission),
            buttons = listOf(
                R.string.update_button_settings to ::openInstallSettings,
                R.string.update_button_manual to { push(Screen.Manual) },
                R.string.update_button_later to ::close,
            ),
            onBack = ::close,
        )
        Screen.Manual -> message(R.string.update_title_manual, text(R.string.update_manual, MANUAL_ADDRESS))
        is Screen.WhatsNew -> Page(
            title = text(R.string.update_title_whats_new, screen.version),
            text = screen.text,
            buttons = listOf(R.string.update_button_ok to ::close),
            onBack = ::close,
        )
        is Screen.NotApplied ->
            message(R.string.update_title_not_applied, text(R.string.update_not_applied, screen.version, BuildConfig.VERSION_NAME))
    }

    private fun updatePage(): Page {
        val snapshot = monitor.snapshot
        val release = checkNotNull(snapshot.release)
        return when (snapshot.state) {
            UpdateState.DOWNLOADING -> Page(
                title = text(R.string.update_title_downloading, release.version),
                subtitle = text(R.string.update_status_downloading, snapshot.progress),
                progress = snapshot.progress,
                buttons = listOf(R.string.update_button_cancel to ::cancelInstall),
                onBack = ::cancelInstall,
            )
            UpdateState.INSTALLING -> Page(
                title = text(R.string.update_title_installing, release.version),
                text = text(R.string.update_installing_hint),
                progress = Page.UNKNOWN_PROGRESS,
                buttons = listOf(R.string.update_button_cancel to ::cancelInstall),
                onBack = null,
            )
            UpdateState.INSTALL_FAILED -> Page(
                title = text(R.string.update_title_failed),
                text = problemText(app, snapshot.problem, snapshot.detail),
                buttons = listOf(
                    R.string.update_button_retry to ::startInstall,
                    R.string.update_button_manual to { push(Screen.Manual) },
                    R.string.update_button_later to ::close,
                ),
                onBack = ::close,
            )
            else -> Page(
                title = text(R.string.update_title_available),
                subtitle = text(R.string.update_versions, release.version, UpdateConfig.installedVersion),
                text = notesText(app, release.notes),
                buttons = listOf(
                    R.string.update_button_install to ::startInstall,
                    R.string.update_button_later to ::close,
                    R.string.update_button_skip to {
                        monitor.skip()
                        close()
                    },
                ),
                onBack = ::close,
            )
        }
    }

    private fun message(@StringRes title: Int, text: String) =
        Page(title = text(title), text = text, buttons = listOf(R.string.update_button_ok to ::close), onBack = ::close)

    private fun text(@StringRes id: Int, vararg args: Any) = app.getString(id, *args)

    private fun onMain(action: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) action() else main.post(action)
    }
}
