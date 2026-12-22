package io.github.happyviet2003.betterairplay.core.update

import io.github.happyviet2003.betterairplay.core.Log
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

enum class UpdateState { NOT_CHECKED, CHECKING, UP_TO_DATE, AVAILABLE, FAILED, DOWNLOADING, INSTALLING, INSTALL_FAILED }

data class UpdateSnapshot(
    val state: UpdateState,
    /** Neueres Release, sobald eines gefunden ist. */
    val release: ReleaseInfo?,
    val problem: UpdateProblem?,
    val detail: String?,
    val progress: Int,
    /** false, wenn der Nutzer diese Version übersprungen hat. */
    val offered: Boolean,
)

/** Uhr und Arbeitsthread. Aufgaben laufen nacheinander, nie gleichzeitig. */
interface UpdateTimer {
    fun now(): Long
    /** Liefert eine Funktion, die die Aufgabe absagt, solange sie noch nicht läuft. */
    fun schedule(delayMs: Long, task: () -> Unit): () -> Unit
}

class WorkerTimer(private val clock: () -> Long) : UpdateTimer {
    private val executor = Executors.newSingleThreadScheduledExecutor { Thread(it, "updates").apply { isDaemon = true } }

    override fun now() = clock()
    override fun schedule(delayMs: Long, task: () -> Unit): () -> Unit {
        val future = executor.schedule(task, delayMs, TimeUnit.MILLISECONDS)
        return { future.cancel(false) }
    }
}

/** Laden und Installieren. Beides blockiert und meldet Fehler als [UpdateException]. */
interface UpdateInstaller {
    fun download(release: ReleaseInfo, cancel: CancelToken, onProgress: (Int) -> Unit): File
    /** Übergibt an das System. Scheitert es erst danach, folgt [UpdateMonitor.installFailed]. */
    fun install(apk: File, release: ReleaseInfo, cancel: CancelToken)
}

interface SkippedVersion {
    var skipped: String?
}

/**
 * Sucht kurz nach dem Start und danach regelmäßig nach Releases und installiert auf Wunsch eines.
 * [onChange] und [onAnnounce] kommen von beliebigen Threads. [onAnnounce] heißt "jetzt anbieten":
 * je Version einmal pro App-Start, nie für übersprungene, nach einer Suche von Hand immer.
 */
class UpdateMonitor(
    private val source: ReleaseSource,
    private val installer: UpdateInstaller,
    private val current: ReleaseVersion,
    private val store: SkippedVersion,
    private val timer: UpdateTimer,
    private val onChange: () -> Unit,
    private val onAnnounce: () -> Unit,
) {
    private val lock = Any()
    private var state = UpdateState.NOT_CHECKED
    private var release: ReleaseInfo? = null
    private var problem: UpdateProblem? = null
    private var detail: String? = null
    private var progress = 0
    private var stopped = false

    private var checking = false
    private var manualRequested = false
    private var lastCheck: Long? = null
    private var lastCheckFailed = false
    private var cancelScheduled: () -> Unit = {}

    /** Von Hand gesucht: Dann gilt das Überspringen nicht mehr. */
    private var shownManually = false
    private val announced = mutableSetOf<ReleaseVersion>()

    /** Kennung des laufenden Versuchs. Meldungen eines abgebrochenen Versuchs laufen damit ins Leere. */
    private var attempt: CancelToken? = null

    val snapshot: UpdateSnapshot
        get() = synchronized(lock) { UpdateSnapshot(state, release, problem, detail, progress, isOffered()) }

    fun start() = synchronized(lock) { scheduleCheck(START_DELAY_MS) }

    fun stop() {
        cancel()
        synchronized(lock) {
            stopped = true
            cancelScheduled()
        }
    }

    fun onNetworkAvailable() = synchronized(lock) {
        // Kurz warten: Direkt nach der Rückkehr des Netzes klappt die Namensauflösung oft noch nicht.
        if (isCheckDue() || lastCheckFailed) scheduleCheck(START_DELAY_MS)
    }

    fun onForeground() = synchronized(lock) {
        if (isCheckDue()) scheduleCheck(0)
    }

    fun check(manual: Boolean = false) {
        synchronized(lock) {
            if (stopped || isInstalling()) return
            manualRequested = manualRequested || manual
            if (checking) return
            checking = true
            state = UpdateState.CHECKING
            cancelScheduled()
            timer.schedule(0, ::runCheck)
        }
        onChange()
    }

    fun skip() {
        synchronized(lock) {
            store.skipped = release?.version?.toString() ?: return
            shownManually = false
        }
        onChange()
    }

    fun install() {
        synchronized(lock) {
            val target = release ?: return
            if (stopped || isInstalling()) return
            val token = CancelToken()
            attempt = token
            state = UpdateState.DOWNLOADING
            progress = 0
            setProblem(null)
            cancelScheduled()
            timer.schedule(0) { runInstall(target, token) }
        }
        onChange()
    }

    fun cancel() {
        synchronized(lock) {
            if (!isInstalling()) return
            attempt?.cancel()
            finishAttempt(UpdateState.AVAILABLE)
        }
        onChange()
    }

    /** Das System hat die übergebene APK doch nicht installiert. */
    fun installFailed(problem: UpdateProblem, detail: String? = null) {
        synchronized(lock) {
            if (state != UpdateState.INSTALLING) return
            finishAttempt(UpdateState.INSTALL_FAILED)
            setProblem(problem, detail)
        }
        onChange()
    }

    private fun runCheck() {
        var found: ReleaseInfo? = null
        var error: UpdateException? = null
        try {
            found = source.findUpdate()
        } catch (e: UpdateException) {
            Log.w("Update-Prüfung fehlgeschlagen: ${e.message}")
            error = e
        } catch (e: RuntimeException) {
            Log.w("Update-Prüfung fehlgeschlagen", e)
            error = UpdateException(UpdateProblem.SERVER, cause = e)
        }

        val announce = synchronized(lock) {
            checking = false
            lastCheck = timer.now()
            lastCheckFailed = error != null
            val manual = manualRequested
            manualRequested = false
            // Der Nutzer hat während der Prüfung das schon bekannte Update gestartet.
            if (isInstalling()) return
            setProblem(error?.problem, error?.detail)
            if (error == null) {
                release = found
                shownManually = found != null && (shownManually || manual)
            }
            state = when {
                release != null -> UpdateState.AVAILABLE
                error != null -> UpdateState.FAILED
                else -> UpdateState.UP_TO_DATE
            }
            scheduleCheck(if (error == null) CHECK_INTERVAL_MS else maxOf(RETRY_DELAY_MS, minOf(error.retryAfterMs, MAX_RETRY_DELAY_MS)))
            found != null && isOffered() && (announced.add(found.version) || manual)
        }
        onChange()
        if (announce) onAnnounce()
    }

    private fun runInstall(target: ReleaseInfo, token: CancelToken) {
        try {
            val apk = installer.download(target, token) { percent ->
                synchronized(lock) { if (attempt === token) progress = percent }
                onChange()
            }
            synchronized(lock) {
                token.check()
                state = UpdateState.INSTALLING
            }
            onChange()
            installer.install(apk, target, token)
        } catch (e: UpdateException) {
            Log.w("Update auf ${target.version} fehlgeschlagen: ${e.message}")
            fail(token, e)
        } catch (e: RuntimeException) {
            Log.w("Update auf ${target.version} fehlgeschlagen", e)
            fail(token, UpdateException(UpdateProblem.INSTALL, e.message))
        }
    }

    private fun fail(token: CancelToken, error: UpdateException) {
        synchronized(lock) {
            if (attempt !== token) return
            finishAttempt(UpdateState.INSTALL_FAILED)
            setProblem(error.problem, error.detail)
        }
        onChange()
    }

    private fun finishAttempt(next: UpdateState) {
        attempt = null
        state = next
        scheduleCheck(CHECK_INTERVAL_MS)
    }

    private fun setProblem(problem: UpdateProblem?, detail: String? = null) {
        this.problem = problem
        this.detail = detail
    }

    private fun scheduleCheck(delayMs: Long) {
        cancelScheduled()
        if (!stopped) cancelScheduled = timer.schedule(delayMs) { check() }
    }

    /** Vor der ersten Prüfung nie fällig, die steht ohnehin gleich an. */
    private fun isCheckDue() = lastCheck?.let { timer.now() - it > RETRY_DELAY_MS } ?: false

    private fun isInstalling() = state == UpdateState.DOWNLOADING || state == UpdateState.INSTALLING

    private fun isOffered() = release?.let { shownManually || store.skipped != it.version.toString() } ?: false

    companion object {
        const val START_DELAY_MS = 1_200L
        const val CHECK_INTERVAL_MS = 10 * 60_000L
        const val RETRY_DELAY_MS = 5 * 60_000L
        private const val MAX_RETRY_DELAY_MS = 60 * 60_000L
    }
}
