package io.github.happyviet2003.betterairplay.service

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.view.Display
import android.widget.Toast
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import io.github.happyviet2003.betterairplay.R
import io.github.happyviet2003.betterairplay.core.Log
import io.github.happyviet2003.betterairplay.core.airplay.AirPlayReceiver
import io.github.happyviet2003.betterairplay.core.airplay.ReceiverConfig
import io.github.happyviet2003.betterairplay.core.airplay.ReceiverEvents
import io.github.happyviet2003.betterairplay.media.AndroidMediaSinkFactory
import io.github.happyviet2003.betterairplay.media.NativeFairPlay
import io.github.happyviet2003.betterairplay.settings.AppSettings
import io.github.happyviet2003.betterairplay.settings.SettingsStore
import io.github.happyviet2003.betterairplay.ui.MainActivity
import io.github.happyviet2003.betterairplay.update.Updates
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Hält den Empfänger am Laufen, auch wenn die App nicht zu sehen ist. */
class ReceiverService : Service() {
    private val scope = MainScope()
    private val advertiser by lazy { Advertiser(this) }
    private val network by lazy {
        NetworkMonitor(this) { state -> ReceiverState.update { it.copy(network = state) } }
    }
    private val notifications by lazy { getSystemService(NotificationManager::class.java) }

    @Volatile private var receiver: AirPlayReceiver? = null

    override fun onCreate() {
        super.onCreate()
        createChannels()
        network.start()
        // Vor superviseScreen, damit beim Nach-vorne-Holen kein Update-Dialog aufblitzt. Nur bei echtem Bild, weil
        // es einen laufenden Download abbricht.
        scope.launch { ReceiverState.status.map { it.videoActive }.distinctUntilChanged().collect(Updates::setStreaming) }
        // Der Update-Dialog läge sonst über der PIN. Danach kurz warten, sonst blitzt er auf, bevor der Mac nach der
        // PIN neu verbindet oder die App wieder nach hinten geht.
        scope.launch {
            ReceiverState.status.map { it.pin != null || it.videoActive }.distinctUntilChanged().collectLatest { busy ->
                if (!busy) delay(DIALOG_PAUSE_MS)
                Updates.setQuiet(busy)
            }
        }
        scope.launch { superviseReceiver() }
        scope.launch { superviseSession() }
        scope.launch { superviseScreen() }
        scope.launch {
            ReceiverState.status.map(::notificationText).distinctUntilChanged()
                .collect { notifications.notify(ONGOING_ID, ongoingNotification(it)) }
        }
        scope.launch {
            ReceiverState.status.map { it.network != null }.distinctUntilChanged()
                .collect { if (it) Updates.onNetworkAvailable() }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        enterForeground()
        if (intent?.action == ACTION_DISCONNECT) {
            scope.launch(Dispatchers.IO) { receiver?.disconnectSender() }
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        network.stop()
        // Die finally-Blöcke melden das Gerät im Netz ab und schließen den Server.
        scope.cancel()
        Updates.setStreaming(false)
        Updates.setQuiet(false)
        super.onDestroy()
    }

    /** Startet den Empfänger, wirbt für ihn und startet ihn mit geänderten Einstellungen neu. */
    private suspend fun superviseReceiver() {
        while (true) {
            val settings = SettingsStore.settings.value
            val config = config(settings)
            // Ist der Port belegt, versucht es der Empfänger selbst weiter. Geworben wird erst, wenn er offen ist.
            val port = CompletableDeferred<Int>()
            val current = AirPlayReceiver(
                config, NativeFairPlay, AndroidMediaSinkFactory(applicationContext), Events(config, port),
                SettingsStore, settings.bufferMode.millis * 1_000_000L,
            )
            receiver = current
            try {
                // Nicht auf dem Haupt-Thread: Der erste Schlüssel braucht auf langsamen Sticks spürbar Zeit.
                withContext(Dispatchers.Default) { current.start() }
                coroutineScope {
                    val advertising = launch(Dispatchers.Default) { advertiseInEveryNetwork(config, port.await()) }
                    awaitRestartNeeded(settings)
                    advertising.cancelAndJoin()
                }
            } finally {
                receiver = null
                withContext(NonCancellable + Dispatchers.IO) { current.stop() }
                ReceiverState.update { ReceiverStatus(network = it.network) }
            }
        }
    }

    /** Kehrt zurück, sobald [running] veraltet ist, aber nie mitten in einer Übertragung oder Kopplung. */
    @OptIn(FlowPreview::class)
    private suspend fun awaitRestartNeeded(running: AppSettings) {
        combine(SettingsStore.settings, ReceiverState.status) { now, status ->
            !now.sameReceiver(running) && !status.connected && status.pin == null
        }.distinctUntilChanged().debounce(SETTLE_MS).first { it }
    }

    private suspend fun advertiseInEveryNetwork(config: ReceiverConfig, port: Int) {
        ReceiverState.status.map { it.network?.ip }.distinctUntilChanged().collectLatest { ip ->
            ReceiverState.update { it.copy(visibleName = null) }
            if (ip == null) return@collectLatest
            advertiser.advertise(
                config, port,
                onVisible = { name -> ReceiverState.update { it.copy(visibleName = name, error = null) } },
                onFailing = { ReceiverState.update { it.copy(error = getString(R.string.error_not_visible)) } },
            )
        }
    }

    /** WLAN und Prozessor bleiben während der Übertragung wach, dazu einmal pro Sekunde die Messwerte. */
    private suspend fun superviseSession() {
        @Suppress("DEPRECATION")
        val wifiMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            WifiManager.WIFI_MODE_FULL_LOW_LATENCY
        } else {
            WifiManager.WIFI_MODE_FULL_HIGH_PERF
        }
        val wifiLock = applicationContext.getSystemService(WifiManager::class.java)
            .createWifiLock(wifiMode, "BetterAirPlay:stream")
        val wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "BetterAirPlay:stream")
        val display = getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)

        ReceiverState.status.map { it.connected }.distinctUntilChanged().collectLatest { connected ->
            if (!connected) return@collectLatest
            try {
                wifiLock.acquire()
                wakeLock.acquire(MAX_SESSION_MS)
                val sampler = StatsSampler(System.nanoTime())
                while (true) {
                    delay(1_000)
                    val snapshot = sampler.sample(System.nanoTime(), display.refreshRate)
                    ReceiverState.stats.value = snapshot
                    Log.i(snapshot.logLine())
                }
            } finally {
                ReceiverState.stats.value = null
                if (wakeLock.isHeld) wakeLock.release()
                wifiLock.release()
            }
        }
    }

    /** Holt die App nach vorne, sobald es etwas zu sehen gibt. */
    private suspend fun superviseScreen() {
        ReceiverState.status.map { it.videoActive || it.pin != null }.distinctUntilChanged().collectLatest { needed ->
            if (!needed) return@collectLatest notifications.cancel(HINT_ID)
            wakeScreen()
            if (ReceiverState.mainVisible.value) return@collectLatest
            startActivity(
                Intent(this, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    .putExtra(MainActivity.EXTRA_FOR_STREAM, ReceiverState.menuScreens == 0),
            )
            // Ohne die Freigabe "Über anderen Apps einblenden" verwirft Android 10+ den Start stillschweigend.
            withTimeoutOrNull(FRONT_TIMEOUT_MS) { ReceiverState.mainVisible.first { it } } ?: run {
                Log.w("App ließ sich nicht nach vorne holen, Hinweis statt Bild")
                notifications.notify(HINT_ID, hintNotification())
                Toast.makeText(this, R.string.hint_open_app, Toast.LENGTH_LONG).show()
                ReceiverState.mainVisible.first { it }
            }
            notifications.cancel(HINT_ID)
        }
    }

    /** Beendet Bildschirmschoner und Ruhezustand, sonst bliebe das Bild dahinter verborgen. */
    @Suppress("DEPRECATION")
    private fun wakeScreen() = getSystemService(PowerManager::class.java)
        .newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP, "BetterAirPlay:wake")
        .acquire(FRONT_TIMEOUT_MS)

    private fun config(settings: AppSettings) = ReceiverConfig(
        name = settings.name,
        deviceId = SettingsStore.identity.deviceId,
        pairingId = SettingsStore.identity.pairingId,
        identitySeed = SettingsStore.identity.seed,
        width = settings.resolution.width,
        height = settings.resolution.height,
        maxFps = settings.maxFps,
        audioEnabled = settings.audioEnabled,
        pinRequired = settings.pinRequired,
    )

    private inner class Events(private val config: ReceiverConfig, private val port: CompletableDeferred<Int>) : ReceiverEvents {
        override fun onListening(port: Int) {
            ReceiverState.update { it.copy(listening = true, error = null) }
            this.port.complete(port)
        }

        override fun onSessionStarted(senderName: String) =
            ReceiverState.update { it.copy(connected = true, senderName = senderName.ifBlank { "Mac" }, error = null) }

        override fun onVideoActive(active: Boolean) = ReceiverState.update { it.copy(videoActive = active) }

        override fun onAudioActive(active: Boolean) = ReceiverState.update { it.copy(audioActive = active) }

        override fun onSessionEnded() = ReceiverState.update {
            it.copy(connected = false, senderName = "", videoActive = false, audioActive = false)
        }

        override fun onPinChanged(pin: String?) =
            ReceiverState.update { it.copy(pin = pin, error = if (pin != null) null else it.error) }

        override fun onPinRejected(locked: Boolean) = ReceiverState.update {
            it.copy(error = getString(if (locked) R.string.error_pin_locked else R.string.error_pin_wrong))
        }

        override fun onError(message: String) {
            Log.w("Empfänger meldet: $message")
            ReceiverState.update {
                // Die Meldung selbst ist fürs Protokoll und nicht übersetzt.
                val text = if (it.listening) R.string.error_stream else R.string.error_port_in_use
                it.copy(error = getString(text, config.controlPort))
            }
        }
    }

    // ---- Benachrichtigungen ----

    private fun enterForeground() {
        try {
            ServiceCompat.startForeground(
                this, ONGOING_ID, ongoingNotification(notificationText(ReceiverState.status.value)),
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE else 0,
            )
        } catch (e: RuntimeException) {
            // Nach einem Neustart durch das System kann Android den Vordergrund verweigern. Der Dienst läuft trotzdem.
            Log.w("Kein Vordergrunddienst möglich", e)
        }
    }

    private fun createChannels() {
        val manager = NotificationManagerCompat.from(this)
        manager.createNotificationChannel(
            NotificationChannelCompat.Builder(ONGOING_CHANNEL, NotificationManagerCompat.IMPORTANCE_LOW)
                .setName(getString(R.string.channel_ongoing)).build(),
        )
        manager.createNotificationChannel(
            NotificationChannelCompat.Builder(HINT_CHANNEL, NotificationManagerCompat.IMPORTANCE_HIGH)
                .setName(getString(R.string.channel_hint)).build(),
        )
    }

    private fun notificationText(status: ReceiverStatus): String = when {
        status.connected -> getString(R.string.status_connected, status.senderName)
        status.network == null -> getString(R.string.status_no_network)
        status.error != null -> status.error
        status.visibleName != null -> getString(R.string.notification_ready, status.visibleName)
        else -> getString(R.string.status_starting)
    }

    private fun ongoingNotification(text: String): Notification = notification(ONGOING_CHANNEL, text)
        .setOngoing(true)
        .build()

    private fun hintNotification(): Notification = notification(HINT_CHANNEL, getString(R.string.hint_open_app))
        .setPriority(NotificationCompat.PRIORITY_HIGH)
        .setAutoCancel(true)
        .build()

    private fun notification(channel: String, text: String) = NotificationCompat.Builder(this, channel)
        .setSmallIcon(R.drawable.ic_notification)
        .setContentTitle(getString(R.string.app_name))
        .setContentText(text)
        .setContentIntent(
            PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE),
        )

    companion object {
        private const val ACTION_DISCONNECT = "disconnect"
        private const val ONGOING_CHANNEL = "receiver"
        private const val HINT_CHANNEL = "hint"
        private const val ONGOING_ID = 1
        private const val HINT_ID = 2
        private const val SETTLE_MS = 700L
        private const val DIALOG_PAUSE_MS = 3_000L
        // Kurz nach der Home-Taste hält Android Starts aus dem Hintergrund fünf Sekunden zurück.
        private const val FRONT_TIMEOUT_MS = 6_000L
        private const val MAX_SESSION_MS = 24 * 60 * 60 * 1_000L

        fun start(context: Context) =
            ContextCompat.startForegroundService(context, Intent(context, ReceiverService::class.java))

        /** Trennt den aktuellen Sender, der Empfänger bleibt bereit. */
        fun disconnectSender(context: Context) {
            context.startService(Intent(context, ReceiverService::class.java).setAction(ACTION_DISCONNECT))
        }
    }
}
