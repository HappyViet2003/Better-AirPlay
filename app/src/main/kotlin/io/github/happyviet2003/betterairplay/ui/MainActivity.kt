package io.github.happyviet2003.betterairplay.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.isVisible
import io.github.happyviet2003.betterairplay.BuildConfig
import io.github.happyviet2003.betterairplay.R
import io.github.happyviet2003.betterairplay.core.Log
import io.github.happyviet2003.betterairplay.media.VideoDisplay
import io.github.happyviet2003.betterairplay.service.ReceiverService
import io.github.happyviet2003.betterairplay.service.ReceiverState
import io.github.happyviet2003.betterairplay.service.ReceiverStatus
import io.github.happyviet2003.betterairplay.service.StatsSnapshot
import io.github.happyviet2003.betterairplay.settings.SettingsStore
import io.github.happyviet2003.betterairplay.update.UpdateStatus
import io.github.happyviet2003.betterairplay.update.Updates
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlin.math.abs

/**
 * Startseite und Übertragung in einer Activity. Die SurfaceView liegt immer unter der Startseite, dadurch ist die
 * Surface schon da, wenn der Mac verbindet, und das erste Bild geht nicht verloren.
 */
class MainActivity : AppCompatActivity() {
    private val video by lazy { findViewById<VideoSurfaceView>(R.id.video) }
    private val stillPicture by lazy { StillPicture(video, findViewById(R.id.still_picture)) }
    private val home by lazy { findViewById<View>(R.id.home) }
    private val homeDisconnect by lazy { findViewById<Button>(R.id.home_disconnect) }
    private val settingsButton by lazy { findViewById<Button>(R.id.settings) }
    private val updateButton by lazy { findViewById<Button>(R.id.update) }
    private val pinPanel by lazy { findViewById<View>(R.id.pin_panel) }
    private val statsText by lazy { findViewById<TextView>(R.id.stats) }
    private val controls by lazy { findViewById<View>(R.id.controls) }
    private val controlsHint by lazy { findViewById<View>(R.id.controls_hint) }
    private val statsButton by lazy { findViewById<Button>(R.id.toggle_stats) }

    private var visibleScope: CoroutineScope? = null
    private var streaming = false
    private var pinShown = false

    /** Der Dienst hat die App nur für diese Übertragung geholt, danach geht sie wieder nach hinten. */
    private var cameForStream = false

    private val backCallback = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            if (pinShown) ReceiverService.disconnectSender(this@MainActivity) else showControls(!controls.isVisible)
        }
    }

    private val hideControls = Runnable { showControls(false) }
    private val hideHint = Runnable { controlsHint.isVisible = false }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        onBackPressedDispatcher.addCallback(this, backCallback)
        cameForStream = savedInstanceState == null && intent.getBooleanExtra(EXTRA_FOR_STREAM, false)

        findViewById<TextView>(R.id.version).text = getString(R.string.version, BuildConfig.VERSION_NAME)
        settingsButton.setOnClickListener { startActivity(Intent(this, SettingsActivity::class.java)) }
        findViewById<View>(R.id.help).setOnClickListener { startActivity(Intent(this, HelpActivity::class.java)) }
        updateButton.setOnClickListener { Updates.openDialog(this) }
        homeDisconnect.setOnClickListener { ReceiverService.disconnectSender(this) }
        findViewById<View>(R.id.disconnect).setOnClickListener {
            showControls(false)
            ReceiverService.disconnectSender(this)
        }
        statsButton.setOnClickListener { SettingsStore.update { it.copy(showStats = !it.showStats) } }
        settingsButton.requestFocus()
        if (savedInstanceState == null && !cameForStream) askForNotifications()
    }

    /** Sonst verwirft Android 13+ den Hinweis, die App zu öffnen, wenn sie nicht nach vorne kommen darf. */
    private fun askForNotifications() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val permission = Manifest.permission.POST_NOTIFICATIONS
        if (ContextCompat.checkSelfPermission(this, permission) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(permission), 0)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        cameForStream = intent.getBooleanExtra(EXTRA_FOR_STREAM, false)
    }

    override fun onStart() {
        super.onStart()
        ReceiverService.start(this)
        ReceiverState.mainVisible.value = true
        Updates.attach(this)
        visibleScope = MainScope().apply {
            launch { combine(ReceiverState.status, Updates.status, ::Pair).collect { (status, update) -> render(status, update) } }
            launch { VideoDisplay.size.collect { video.videoSize = it } }
            launch {
                combine(ReceiverState.stats, SettingsStore.settings, ReceiverState.status) { stats, settings, status ->
                    // Ohne Bild lägen die Messwerte über der Startseite.
                    renderStats(stats.takeIf { status.videoActive }, settings.showStats)
                }.collect()
            }
            launch { returnToPreviousApp() }
            launch { showStillPicture() }
        }
    }

    override fun onPause() {
        if (streaming) stillPicture.capture()
        super.onPause()
    }

    override fun onStop() {
        visibleScope?.cancel()
        Updates.detach(this)
        ReceiverState.mainVisible.value = false
        super.onStop()
    }

    /** Während der Übertragung öffnet auch OK die Leiste, nicht nur die Zurück-Taste. */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (streaming && !pinShown) {
            if (controls.isVisible) {
                hideControlsLater()
            } else if (event.keyCode in CONTROL_KEYS) {
                // Erst beim Loslassen, sonst träfe derselbe Tastendruck schon den Knopf "Trennen".
                if (event.action == KeyEvent.ACTION_UP && !event.isCanceled) showControls(true)
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }

    private suspend fun showStillPicture() {
        ReceiverState.status.map { it.videoActive }.distinctUntilChanged().collectLatest { active ->
            if (active) stillPicture.showUntilNextFrame() else stillPicture.forget()
        }
    }

    private suspend fun returnToPreviousApp() {
        var streamed = false
        ReceiverState.status.map { it.connected || it.pin != null }.distinctUntilChanged().collectLatest { busy ->
            if (busy) {
                ReceiverState.status.collect { streamed = streamed || it.videoActive }
            } else if (cameForStream) {
                // Nach der PIN verbindet der Mac noch einmal neu, das dauert länger als ein Wechsel der Auflösung.
                delay(if (streamed) AFTER_STREAM_MS else AFTER_PIN_MS)
                cameForStream = false
                moveTaskToBack(true)
            }
        }
    }

    private fun render(status: ReceiverStatus, update: UpdateStatus) {
        findViewById<TextView>(R.id.device_name).text = SettingsStore.settings.value.name
        findViewById<TextView>(R.id.status).text = statusText(status)
        findViewById<View>(R.id.status_dot).setBackgroundResource(
            when {
                status.connected || status.visibleName != null -> R.drawable.dot_ready
                status.network == null || status.error != null -> R.drawable.dot_error
                else -> R.drawable.dot_waiting
            },
        )
        findViewById<View>(R.id.steps).isVisible = !status.connected && status.network != null && status.visibleName != null
        findViewById<TextView>(R.id.step_name).text = getString(R.string.step_name, status.visibleName.orEmpty())
        findViewById<TextView>(R.id.error).apply {
            text = status.error
            isVisible = status.error != null
        }
        findViewById<TextView>(R.id.network).text =
            status.network?.let { getString(R.string.network, it.label, it.ip) } ?: getString(R.string.network_none)
        homeDisconnect.isVisible = status.connected
        updateButton.isVisible = update.available
        updateButton.text = getString(R.string.update_available, update.version.orEmpty())

        // Mit Abstand zwischen den Ziffern lässt sich die PIN vom Sofa aus ablesen.
        findViewById<TextView>(R.id.pin).text = status.pin?.toList()?.joinToString(" ")

        setStreaming(status.videoActive)
        showPin(status.pin != null)
    }

    /** Die Startseite verschwindet dahinter ganz, sonst öffnete OK dort unsichtbar die Einstellungen. */
    private fun showPin(shown: Boolean) {
        backCallback.isEnabled = streaming || shown
        home.isVisible = !streaming && !shown
        if (pinShown == shown) return
        pinShown = shown
        pinPanel.isVisible = shown
        if (shown) showControls(false) else if (home.isVisible) settingsButton.requestFocus()
    }

    private fun statusText(status: ReceiverStatus): String = when {
        status.connected && status.audioActive && !status.videoActive -> getString(R.string.status_audio, status.senderName)
        status.connected -> getString(R.string.status_connected, status.senderName)
        status.network == null -> getString(R.string.status_no_network)
        status.visibleName != null -> getString(R.string.status_ready)
        status.error != null -> getString(R.string.status_not_ready)
        else -> getString(R.string.status_starting)
    }

    private fun setStreaming(active: Boolean) {
        if (streaming == active) return
        streaming = active
        home.isVisible = !active
        showControls(false)
        if (active) {
            showControlsHint()
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            video.clear()
            settingsButton.requestFocus()
        }
        requestSmoothRefreshRate(active)
        hideSystemBars()
    }

    private fun showControls(visible: Boolean) {
        controls.isVisible = visible
        controls.removeCallbacks(hideControls)
        hideHint.run()
        if (!visible) return
        findViewById<View>(R.id.disconnect).requestFocus()
        hideControlsLater()
        getPreferences(MODE_PRIVATE).edit { putInt(HINTS_SHOWN, MAX_HINTS) }
    }

    /** Die Leiste verdeckt das Bild und verschwindet deshalb, wenn niemand mehr eine Taste drückt. */
    private fun hideControlsLater() {
        controls.removeCallbacks(hideControls)
        controls.postDelayed(hideControls, CONTROLS_MS)
    }

    /** Nur bei den ersten Übertragungen und nur, bis jemand die Leiste selbst geöffnet hat. */
    private fun showControlsHint() {
        val preferences = getPreferences(MODE_PRIVATE)
        val shown = preferences.getInt(HINTS_SHOWN, 0)
        if (shown >= MAX_HINTS) return
        preferences.edit { putInt(HINTS_SHOWN, shown + 1) }
        controlsHint.isVisible = true
        controlsHint.removeCallbacks(hideHint)
        controlsHint.postDelayed(hideHint, HINT_MS)
    }

    /** Bei 50 oder 24 Hz würde ein Bild mit 60 fps zwangsläufig ruckeln, also schaltet der Fernseher auf 60 Hz. */
    private fun requestSmoothRefreshRate(active: Boolean) {
        val display = ContextCompat.getDisplayOrDefault(this)
        val current = display.mode
        val target = if (active && current.refreshRate < STREAM_HZ - 1) {
            display.supportedModes
                .filter { it.physicalWidth == current.physicalWidth && it.physicalHeight == current.physicalHeight }
                .minByOrNull { abs(it.refreshRate - STREAM_HZ) }
                ?.takeIf { abs(it.refreshRate - STREAM_HZ) < 1 }
        } else {
            null
        }
        if (target != null) Log.i("Bildschirm fährt ${current.refreshRate} Hz, wechsle auf ${target.refreshRate} Hz")
        window.attributes = window.attributes.apply { preferredDisplayModeId = target?.modeId ?: 0 }
        video.frameRate = if (active) STREAM_HZ else 0f
    }

    private fun renderStats(stats: StatsSnapshot?, enabled: Boolean) {
        statsButton.setText(if (enabled) R.string.stats_hide else R.string.stats_show)
        statsText.isVisible = enabled && stats != null
        if (!enabled || stats == null) return
        statsText.text = getString(
            R.string.stats_overlay,
            stats.fpsReceived, stats.fpsRendered, stats.width, stats.height, stats.megabitsPerSecond, stats.displayHz,
            stats.decodeMs, stats.latencyMs, stats.audioOffsetMs,
            stats.dropped, stats.skipped, stats.audioLost,
            stats.codec,
        )
    }

    private fun hideSystemBars() = WindowInsetsControllerCompat(window, window.decorView).run {
        systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        hide(WindowInsetsCompat.Type.systemBars())
    }

    companion object {
        const val EXTRA_FOR_STREAM = "forStream"
        private const val STREAM_HZ = 60f
        private const val AFTER_STREAM_MS = 1_500L
        private const val AFTER_PIN_MS = 10_000L
        private const val CONTROLS_MS = 10_000L
        private const val HINT_MS = 6_000L
        private const val HINTS_SHOWN = "controlsHintsShown"
        private const val MAX_HINTS = 3
        private val CONTROL_KEYS = setOf(
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER, KeyEvent.KEYCODE_MENU,
        )
    }
}
