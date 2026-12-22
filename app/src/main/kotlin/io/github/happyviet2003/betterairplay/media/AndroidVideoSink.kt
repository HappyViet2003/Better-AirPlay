package io.github.happyviet2003.betterairplay.media

import android.content.Context
import android.graphics.SurfaceTexture
import android.hardware.display.DisplayManager
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.view.Choreographer
import android.view.Display
import android.view.Surface
import io.github.happyviet2003.betterairplay.core.Log
import io.github.happyviet2003.betterairplay.core.airplay.PlayoutClock
import io.github.happyviet2003.betterairplay.core.airplay.StreamStats
import io.github.happyviet2003.betterairplay.core.airplay.VideoFrame
import io.github.happyviet2003.betterairplay.core.airplay.VideoSink
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Dekodiert H.264 mit MediaCodec und zeigt die Bilder im Takt des Fernsehers.
 *
 * MediaCodec läuft asynchron auf einem eigenen Thread mit hoher Priorität. Dort liegt der gesamte Zustand, deshalb
 * braucht nur die Warteschlange zum Netzwerk-Thread ein Schloss. Der Decoder bekommt Bilder so früh wie möglich, erst
 * die fertigen warten auf ihre Anzeigezeit. Sind alle Ausgabepuffer belegt, stauen sich kodierte Bilder in [queue].
 */
internal class AndroidVideoSink(context: Context, private val clock: PlayoutClock) : VideoSink, SurfaceSlot.Listener {
    private class InFlight(val ptsUs: Long, val senderTimeNs: Long, val arrivalNs: Long, val size: VideoSize)
    private class Decoded(val index: Int, val senderTimeNs: Long, val arrivalNs: Long)

    private val thread = HandlerThread("Video", Process.THREAD_PRIORITY_URGENT_DISPLAY).apply { start() }
    private val handler = Handler(thread.looper)
    private val display = context.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)

    // Zwischen Netzwerk- und Video-Thread, geschützt durch queueLock. Einträge: VideoFrame oder VideoConfig.
    private val queueLock = Any()
    private val queue = ArrayDeque<Any>()
    private var queuedBytes = 0L
    private var overflowed = false
    private var closed = false

    // Ab hier alles nur auf dem Video-Thread.
    private var codec: MediaCodec? = null
    private var config: VideoConfig? = null
    private var surface: Surface? = null
    private var setupIndex = 0
    private var hardwareRetries = 0
    private var maxInputSize = 0
    private var maxWidth = 0
    private var maxHeight = 0
    private val freeInputs = ArrayDeque<Int>()
    private val inFlight = ArrayDeque<InFlight>()
    private val decoded = ArrayDeque<Decoded>()

    /** Neue SPS/PPS, die vor dem nächsten Bild in den laufenden Decoder gehen. */
    private var pendingConfig: VideoConfig? = null

    /** Eingespeiste Bilder bis zur ersten Ausgabe. Versagt der Decoder vorher, bekommt sie der nächste noch einmal. */
    private val unconfirmed = ArrayDeque<VideoFrame>()
    private var hasOutput = false

    /** Der laufende Decoder hat ein Schlüsselbild bekommen. Ohne darf er schweigen, das ist dann nicht sein Fehler. */
    private var fedKeyframe = false
    private var startedNs = 0L

    private var needKeyframe = true
    private var keyframeDeadlineNs = 0L
    private var firstSenderTimeNs = 0L
    private var lastPtsUs = 0L

    // Stillstand: siehe flushIdle.
    private var lastInputNs = 0L
    private var nudges = 0
    private var idleCheckPosted = false

    private var openNotBeforeNs = 0L
    private var surfaceDeadlineNs = 0L
    private var failures = 0
    private var lastFailureNs = 0L

    private val pacer = FramePacer()
    private val adaptiveBuffer = AdaptiveBuffer(clock)
    private val feedTask = Runnable { guarded(::feed) }
    private val presentTask = Runnable { guarded(::present) }
    private val idleTask = Runnable { guarded(::flushIdle) }

    private val vsyncTask = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            pacer.onVsync(frameTimeNanos, (1e9 / display.refreshRate).toLong())
            Choreographer.getInstance().postFrameCallbackDelayed(this, VSYNC_SAMPLE_MS)
        }
    }

    /** Ersatzziel, solange die Oberfläche weg ist. Dort landet nie ein Bild, der Decoder braucht nur eine Surface. */
    private val placeholderTexture = SurfaceTexture(0)
    private val placeholder = Surface(placeholderTexture)

    // ---- Netzwerk-Thread ----

    override fun onConfig(sps: ByteArray, pps: ByteArray, width: Int, height: Int) {
        synchronized(queueLock) {
            if (closed) return
            queue.addLast(VideoConfig(sps, pps, width, height))
        }
        handler.post(feedTask)
    }

    override fun onFrame(frame: VideoFrame) {
        synchronized(queueLock) {
            if (closed) return frame.release()
            val oldest = queue.firstOrNull { it is VideoFrame } as VideoFrame?
            if (oldest != null &&
                (queuedBytes + frame.data.size > MAX_QUEUED_BYTES || frame.arrivalNs - oldest.arrivalNs > MAX_QUEUED_NS)
            ) {
                StreamStats.framesDropped.addAndGet(clearQueuedFrames())
                overflowed = true
            }
            queue.addLast(frame)
            queuedBytes += frame.data.size
        }
        handler.post(feedTask)
    }

    override fun close() {
        synchronized(queueLock) {
            if (closed) return
            closed = true
        }
        SurfaceSlot.removeListener(this)
        val done = CountDownLatch(1)
        handler.post {
            closeCodec(replay = false)
            adaptiveBuffer.release()
            synchronized(queueLock) { clearQueuedFrames() }
            Choreographer.getInstance().removeFrameCallback(vsyncTask)
            handler.removeCallbacksAndMessages(null)
            placeholder.release()
            placeholderTexture.release()
            VideoDisplay.size.value = null
            done.countDown()
        }
        thread.quitSafely()
        // Manche Geräte haben nur einen Hardware-Decoder, der nächste Strom braucht ihn sofort.
        if (!done.await(1, TimeUnit.SECONDS)) Log.w("Video-Decoder schließt nicht rechtzeitig")
    }

    /** Entfernt alle Bilder, Konfigurationen bleiben. Aufrufer hält [queueLock]. */
    private fun clearQueuedFrames(): Long {
        val frames = queue.filterIsInstance<VideoFrame>()
        queue.removeAll { it is VideoFrame }
        frames.forEach { it.release() }
        queuedBytes = 0
        return frames.size.toLong()
    }

    // ---- Oberfläche ----

    override fun onSurfaceAttached(surface: Surface) {
        handler.post { guarded { switchSurface(surface) } }
    }

    override fun onSurfaceDetached() {
        val done = CountDownLatch(1)
        val posted = handler.post {
            guarded { switchSurface(null) }
            done.countDown()
        }
        if (posted && !done.await(1, TimeUnit.SECONDS)) Log.w("Video-Decoder gibt die Surface nicht rechtzeitig frei")
    }

    private fun switchSurface(newSurface: Surface?) {
        surface = newSurface
        pacer.reset()
        val mc = codec ?: return feed()
        if (newSurface == null && !CAN_SWITCH_SURFACE) return closeCodec(replay = true)
        try {
            mc.setOutputSurface(newSurface ?: placeholder)
        } catch (e: RuntimeException) {
            Log.w("Surface-Wechsel fehlgeschlagen, Decoder startet neu", e)
            closeCodec(replay = true)
            return feed()
        }
        present()
    }

    // ---- Eingabe ----

    private fun feed() {
        if (synchronized(queueLock) { overflowed.also { overflowed = false } }) {
            if (codec != null) return restart("Decoder kommt nicht nach")
            requireKeyframe()
        }
        while (true) {
            when (val item = nextItem() ?: break) {
                is VideoConfig -> applyConfig(item)
                is VideoFrame -> submit(item)
            }
        }
        val waiting = synchronized(queueLock) { queue.size }
        StreamStats.decoderQueue = waiting + inFlight.size
        if (codec == null) return open()
        if (!hasOutput && unconfirmed.size + waiting >= SILENT_FRAMES && System.nanoTime() - startedNs > SILENT_NS) {
            restart("Decoder liefert keine Bilder")
        }
    }

    /** Konfigurationen gelten sofort, Bilder warten auf einen freien Eingabepuffer. */
    private fun nextItem(): Any? = synchronized(queueLock) {
        val item = queue.firstOrNull()
        if (item is VideoFrame) {
            if (freeInputs.isEmpty()) return null
            queuedBytes -= item.data.size
        }
        queue.removeFirstOrNull()
    }

    private fun applyConfig(new: VideoConfig) {
        val old = config
        // macOS wiederholt die Konfiguration gern unverändert.
        if (old != null && old.sameAs(new)) return
        config = new
        Log.i("Videoformat ${new.size}")
        // Bei einem Wechsel gilt die neue Größe erst ab dem ersten Bild, siehe onDecoded.
        if (VideoDisplay.size.value == null) publishSize(new.size)
        if (surfaceDeadlineNs == 0L) surfaceDeadlineNs = System.nanoTime() + SURFACE_WAIT_NS
        if (codec == null) return
        if (old?.size == new.size || (new.size.width <= maxWidth && new.size.height <= maxHeight)) {
            pendingConfig = new
        } else {
            closeCodec(replay = false)
        }
    }

    private fun submit(frame: VideoFrame) {
        val mc = codec ?: return frame.release()
        if (needKeyframe) {
            // Bleibt das Schlüsselbild aus, ist ein fehlerhaftes Bild besser als ein eingefrorenes.
            if (!frame.keyframe && System.nanoTime() < keyframeDeadlineNs) {
                frame.release()
                StreamStats.framesDropped.incrementAndGet()
                return
            }
            needKeyframe = false
        }
        val prefix = pendingConfig
        val size = frame.size + if (prefix == null) 0 else prefix.sps.size + prefix.pps.size
        val index = freeInputs.removeFirst()
        val buffer = checkNotNull(mc.getInputBuffer(index))
        if (size > buffer.capacity()) {
            maxInputSize = size * 2
            requeue(frame)
            return restart("Bild mit $size Bytes passt nicht in den Eingabepuffer")
        }
        buffer.clear()
        if (prefix != null) buffer.put(prefix.sps).put(prefix.pps)
        buffer.put(frame.data, 0, frame.size)
        pendingConfig = null
        if (firstSenderTimeNs == 0L) firstSenderTimeNs = frame.senderTimeNs
        val ptsUs = maxOf((frame.senderTimeNs - firstSenderTimeNs) / 1000, lastPtsUs + MIN_PTS_STEP_US)
        lastPtsUs = ptsUs
        inFlight.addLast(InFlight(ptsUs, frame.senderTimeNs, frame.arrivalNs, checkNotNull(config).size))
        if (inFlight.size > MAX_IN_FLIGHT) inFlight.removeFirst() // Ohne Schlüsselbild kommt womöglich lange nichts heraus.
        if (frame.keyframe) fedKeyframe = true
        // Erst nach dem Kopieren zurückgeben, danach gehört der Puffer dem nächsten Bild. Bilder ohne vorheriges
        // Schlüsselbild nützen auch dem nächsten Decoder nichts.
        if (hasOutput || !fedKeyframe) frame.release() else unconfirmed.addLast(frame)
        mc.queueInputBuffer(index, 0, size, ptsUs, 0)
        lastInputNs = System.nanoTime()
        nudges = 0
        checkIdleIn(IDLE_NS)
    }

    private fun checkIdleIn(ns: Long) {
        if (idleCheckPosted) return
        idleCheckPosted = true
        handler.postDelayed(idleTask, ns / 1_000_000 + 1)
    }

    /**
     * Manche Decoder geben ein Bild erst aus, wenn weitere Daten kommen. Steht der Bildschirm des Macs still, kommt aber
     * nichts mehr, und die letzte Änderung bliebe stecken. Eine Trennmarke ohne Bildinhalt stößt sie an.
     */
    private fun flushIdle() {
        idleCheckPosted = false
        val mc = codec ?: return
        if (inFlight.isEmpty() || nudges == MAX_NUDGES) return
        val waitNs = lastInputNs + IDLE_NS - System.nanoTime()
        if (waitNs > 0) return checkIdleIn(waitNs)
        val index = freeInputs.removeFirstOrNull() ?: return
        checkNotNull(mc.getInputBuffer(index)).apply { clear() }.put(SEPARATOR)
        lastPtsUs += MIN_PTS_STEP_US
        mc.queueInputBuffer(index, 0, SEPARATOR.size, lastPtsUs, 0)
        nudges++
        checkIdleIn(NUDGE_NS)
    }

    private fun requeue(frame: VideoFrame) = synchronized(queueLock) {
        queue.addFirst(frame)
        queuedBytes += frame.data.size
    }

    // ---- Decoder ----

    private fun open() {
        val config = config ?: return
        val target = surface ?: if (CAN_SWITCH_SURFACE) placeholder else return
        // Kurz auf die echte Surface warten spart beim Start den Wechsel. Die Bilder liegen solange in der Warteschlange.
        val notBeforeNs = if (surface == null) maxOf(openNotBeforeNs, surfaceDeadlineNs) else openNotBeforeNs
        val waitNs = notBeforeNs - System.nanoTime()
        if (waitNs > 0) {
            handler.removeCallbacks(feedTask)
            handler.postDelayed(feedTask, waitNs / 1_000_000 + 1)
            return
        }
        val firstIndex = setupIndex
        while (setupIndex < DecoderSetup.all.size) {
            val setup = DecoderSetup.all[setupIndex]
            try {
                return start(setup, config, target)
            } catch (e: Exception) { // configure wirft je nach Hersteller sehr Verschiedenes, createByCodecName IOException
                Log.w("Decoder $setup startet nicht", e)
                setupIndex++
                // Eine andere App gibt den einzigen Hardware-Decoder oft erst kurz nach dem Wechsel frei. Deshalb vor dem
                // Ausweichen auf Software noch ein paar Mal warten. Die Bilder liegen solange in der Warteschlange.
                val nextIsHardware = DecoderSetup.all.getOrNull(setupIndex)?.hardware == true
                if (setup.hardware && !nextIsHardware && hardwareRetries < MAX_HARDWARE_RETRIES) {
                    hardwareRetries++
                    setupIndex = firstIndex
                    openNotBeforeNs = System.nanoTime() + HARDWARE_RETRY_NS
                    return open()
                }
            }
        }
        setupIndex = 0
        restart("Kein H.264-Decoder verfügbar")
    }

    private fun start(setup: DecoderSetup, config: VideoConfig, target: Surface) {
        maxInputSize = maxOf(maxInputSize, MIN_INPUT_SIZE, config.size.width * config.size.height * 3 / 4)
        val mc = MediaCodec.createByCodecName(setup.codecName)
        try {
            mc.setCallback(callback, handler)
            mc.configure(setup.format(config, maxInputSize), target, null, 0)
            mc.start()
        } catch (e: Exception) {
            mc.release()
            throw e
        }
        codec = mc
        startedNs = System.nanoTime()
        maxWidth = if (setup.adaptive) maxOf(config.size.width, DecoderSetup.MAX_WIDTH) else 0
        maxHeight = if (setup.adaptive) maxOf(config.size.height, DecoderSetup.MAX_HEIGHT) else 0
        requireKeyframe()
        StreamStats.codecName = setup.codecName
        StreamStats.lowLatency = setup.lowLatency
        Log.i("Decoder $setup gestartet, ${config.size}")
    }

    private fun requireKeyframe() {
        needKeyframe = true
        keyframeDeadlineNs = System.nanoTime() + KEYFRAME_WAIT_NS
    }

    /** @param replay Bilder, die der Decoder ohne Ausgabe geschluckt hat, zurück in die Warteschlange legen. */
    private fun closeCodec(replay: Boolean) {
        codec?.let { mc ->
            codec = null
            runCatching { mc.stop() }
            runCatching { mc.release() }
        }
        while (unconfirmed.isNotEmpty()) {
            val frame = unconfirmed.removeLast()
            if (replay) requeue(frame) else frame.release()
        }
        hasOutput = false
        fedKeyframe = false
        pendingConfig = null
        freeInputs.clear()
        inFlight.clear()
        decoded.clear()
        requireKeyframe()
    }

    /** Setzt den Decoder nach einem Fehler neu auf, bei Wiederholung mit wachsendem Abstand. */
    private fun restart(reason: String, cause: Throwable? = null) {
        val now = System.nanoTime()
        failures = if (now - lastFailureNs > FAILURE_MEMORY_NS) 1 else failures + 1
        lastFailureNs = now
        openNotBeforeNs = now + (50_000_000L shl minOf(failures, 7))
        Log.w("$reason, Neustart Nummer $failures", cause)
        if (hasOutput) StreamStats.framesDropped.addAndGet(inFlight.size.toLong()) else if (codec != null && fedKeyframe) setupIndex++
        closeCodec(replay = true)
        handler.post(feedTask)
    }

    /** Nach einem Codec-Fehler werfen alle weiteren Aufrufe, das darf den Prozess nicht beenden. */
    private inline fun guarded(block: () -> Unit) {
        try {
            block()
        } catch (e: RuntimeException) {
            restart("Fehler im Decoder", e)
        }
    }

    private val callback = object : MediaCodec.Callback() {
        // Nach einem Neustart können noch Meldungen des alten Decoders in der Nachrichtenschlange liegen.
        override fun onInputBufferAvailable(mc: MediaCodec, index: Int) {
            if (mc !== codec) return
            freeInputs.addLast(index)
            guarded(::feed)
        }

        override fun onOutputBufferAvailable(mc: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
            if (mc === codec) guarded { onDecoded(mc, index, info) }
        }

        override fun onOutputFormatChanged(mc: MediaCodec, format: MediaFormat) {
            if (mc === codec) guarded { onFormat(format) }
        }

        override fun onError(mc: MediaCodec, e: MediaCodec.CodecException) {
            if (mc === codec) restart("Codec-Fehler ${e.diagnosticInfo}", e)
        }
    }

    // ---- Ausgabe ----

    private fun onFormat(format: MediaFormat) {
        val config = config ?: return
        val reported = if (format.containsKey("crop-right") && format.containsKey("crop-bottom")) {
            VideoSize(
                format.getInteger("crop-right") - format.getInteger("crop-left") + 1,
                format.getInteger("crop-bottom") - format.getInteger("crop-top") + 1,
            )
        } else {
            VideoSize(format.getInteger(MediaFormat.KEY_WIDTH), format.getInteger(MediaFormat.KEY_HEIGHT))
        }
        publishSize(visibleSize(config.size, reported))
    }

    private fun publishSize(size: VideoSize) {
        VideoDisplay.size.value = size
        StreamStats.width = size.width
        StreamStats.height = size.height
    }

    private fun onDecoded(mc: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
        if (!hasOutput) {
            hasOutput = true
            hardwareRetries = 0
            unconfirmed.forEach { it.release() }
            unconfirmed.clear()
        }
        // Manche Decoder runden den Zeitstempel, deshalb kein exakter Vergleich.
        while (inFlight.size > 1 && inFlight.first().ptsUs < info.presentationTimeUs - MIN_PTS_STEP_US / 2) {
            inFlight.removeFirst()
        }
        val source = inFlight.removeFirstOrNull() ?: return mc.releaseOutputBuffer(index, false)
        publishSize(visibleSize(source.size, VideoDisplay.size.value ?: source.size))
        StreamStats.framesDecoded.incrementAndGet()
        StreamStats.decoderQueue = synchronized(queueLock) { queue.size } + inFlight.size
        StreamStats.decodeMs = smooth(StreamStats.decodeMs, System.nanoTime() - source.arrivalNs)
        decoded.addLast(Decoded(index, source.senderTimeNs, source.arrivalNs))
        checkSlack(source.senderTimeNs)
        present()
    }

    /** Beim Anlauf ist jeder Decoder langsam, das sagt nichts über das WLAN. */
    private fun checkSlack(senderTimeNs: Long) {
        val now = System.nanoTime()
        if (surface == null || clock.bufferNs == 0L || now - startedNs < WARM_UP_NS) return
        val targetNs = clock.localTimeNs(senderTimeNs) ?: return
        adaptiveBuffer.onFrame(targetNs - pacer.periodNs - now, now)
    }

    private fun present() {
        val mc = codec ?: return
        if (surface == null) {
            // Das neueste Bild zurückhalten, damit es nach der Rückkehr sofort da ist.
            while (decoded.size > 1) mc.releaseOutputBuffer(decoded.removeFirst().index, false)
            return
        }
        while (true) {
            val frame = decoded.firstOrNull() ?: return
            val now = System.nanoTime()
            if (clock.bufferNs == 0L) {
                decoded.removeFirst()
                show(mc, frame, now, now)
                continue
            }
            val targetNs = clock.localTimeNs(frame.senderTimeNs) ?: now
            val showNs = pacer.plan(targetNs, now)
            val waitNs = showNs - pacer.leadNs - now
            if (waitNs > 0) {
                handler.removeCallbacks(presentTask)
                handler.postDelayed(presentTask, waitNs / 1_000_000 + 1)
                return
            }
            decoded.removeFirst()
            val nextTargetNs = decoded.firstOrNull()?.let { clock.localTimeNs(it.senderTimeNs) }
            if (nextTargetNs != null && pacer.crowdsOut(showNs, nextTargetNs)) {
                mc.releaseOutputBuffer(frame.index, false)
                StreamStats.framesSkipped.incrementAndGet()
            } else {
                show(mc, frame, showNs, pacer.releaseTimeNs(showNs))
                pacer.commit(targetNs, showNs)
            }
        }
    }

    private fun show(mc: MediaCodec, frame: Decoded, showNs: Long, releaseTimeNs: Long) {
        mc.releaseOutputBuffer(frame.index, releaseTimeNs)
        StreamStats.framesRendered.incrementAndGet()
        StreamStats.latencyMs = smooth(StreamStats.latencyMs, showNs - frame.arrivalNs)
    }

    private fun smooth(oldMs: Float, newNs: Long): Float {
        val newMs = newNs / 1e6f
        return if (oldMs == 0f) newMs else oldMs + (newMs - oldMs) * 0.05f
    }

    // Steht am Ende, weil der Video-Thread sofort auf die Felder oben zugreift.
    init {
        handler.post { Choreographer.getInstance().postFrameCallback(vsyncTask) }
        SurfaceSlot.setListener(this)
    }

    private companion object {
        const val MAX_IN_FLIGHT = 256
        const val MAX_HARDWARE_RETRIES = 5
        const val HARDWARE_RETRY_NS = 200_000_000L
        val MAX_QUEUED_BYTES = minOf(64L * 1024 * 1024, Runtime.getRuntime().maxMemory() / 3)
        const val MAX_QUEUED_NS = 4_000_000_000L
        const val MIN_INPUT_SIZE = DecoderSetup.MAX_WIDTH * DecoderSetup.MAX_HEIGHT * 3 / 4
        const val MIN_PTS_STEP_US = 1000L
        const val VSYNC_SAMPLE_MS = 500L
        const val SURFACE_WAIT_NS = 1_500_000_000L
        const val KEYFRAME_WAIT_NS = 3_000_000_000L
        const val FAILURE_MEMORY_NS = 30_000_000_000L

        // Bei 24 Bildern pro Sekunde liegen 42 ms zwischen zwei Bildern, das ist noch kein Stillstand.
        const val IDLE_NS = 60_000_000L
        const val WARM_UP_NS = 1_500_000_000L
        const val NUDGE_NS = 15_000_000L
        const val MAX_NUDGES = 2
        /** Access Unit Delimiter und eine Füll-NAL, beides muss jeder Decoder überlesen. */
        val SEPARATOR = byteArrayOf(0, 0, 0, 1, 9, 0x30, 0, 0, 0, 1, 12, -1, -1, 0x80.toByte())

        /** So viele Bilder und so viel Zeit ohne jede Ausgabe gelten als stiller Ausfall. */
        const val SILENT_FRAMES = 30
        const val SILENT_NS = 1_500_000_000L

        /**
         * Auf diesen Fire-TV-Modellen meldet setOutputSurface Erfolg, danach bleibt das Bild aber schwarz
         * (Liste aus ExoPlayer). Dort muss der Decoder beim Wechsel neu starten.
         */
        val CAN_SWITCH_SURFACE = Build.MODEL !in setOf(
            "AFTA", "AFTN", "AFTR", "AFTEU011", "AFTEU014", "AFTEUFF014", "AFTJMST12", "AFTKMST12", "AFTSO001",
        )
    }
}
