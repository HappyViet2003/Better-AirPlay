package io.github.happyviet2003.betterairplay.core.airplay

import io.github.happyviet2003.betterairplay.core.Log
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Meldet Ereignisse in fester Reihenfolge von einem eigenen Thread. So darf [post] unter einer Sperre stehen,
 * ohne dass Code der App darin läuft.
 */
internal class EventQueue(private val target: ReceiverEvents) {
    @Volatile
    private var worker: Thread? = null
    private val executor = Executors.newSingleThreadExecutor { task ->
        thread(start = false, isDaemon = true, name = "airplay-events") { task.run() }.also { worker = it }
    }

    fun post(event: ReceiverEvents.() -> Unit) {
        try {
            executor.execute {
                try {
                    target.event()
                } catch (e: Exception) {
                    Log.e("Fehler in einer Rückmeldung an die App", e)
                }
            }
        } catch (e: RejectedExecutionException) {
            Log.d("Ereignis nach dem Ende verworfen")
        }
    }

    /** Liefert ausstehende Ereignisse noch aus. */
    fun close() {
        executor.shutdown()
        if (Thread.currentThread() !== worker) executor.awaitTermination(1, TimeUnit.SECONDS)
    }
}
