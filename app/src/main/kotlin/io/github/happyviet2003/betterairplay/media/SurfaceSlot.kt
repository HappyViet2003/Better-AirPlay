package io.github.happyviet2003.betterairplay.media

import android.view.Surface

/**
 * Verbindet die SurfaceView der Oberfläche mit dem Decoder. Die Oberfläche ruft [attach] in surfaceCreated und
 * [detach] in surfaceDestroyed. [detach] kehrt erst zurück, wenn der Decoder die Surface nicht mehr benutzt.
 */
object SurfaceSlot {
    interface Listener {
        fun onSurfaceAttached(surface: Surface)
        /** Muss synchron alle Zugriffe auf die alte Surface beenden. */
        fun onSurfaceDetached()
    }

    private val lock = Any()
    private var listener: Listener? = null

    @Volatile
    var surface: Surface? = null
        private set

    fun attach(newSurface: Surface) = synchronized(lock) {
        surface = newSurface
        listener?.onSurfaceAttached(newSurface)
    }

    fun detach() = synchronized(lock) {
        surface = null
        listener?.onSurfaceDetached()
    }

    /** Setzt den Decoder. Liegt schon eine Surface an, wird sie sofort gemeldet. */
    fun setListener(newListener: Listener?) = synchronized(lock) {
        listener = newListener
        val current = surface
        if (newListener != null && current != null) newListener.onSurfaceAttached(current)
    }

    /** Meldet [oldListener] ab, aber nur, wenn ihn nicht schon ein neuer Strom abgelöst hat. */
    fun removeListener(oldListener: Listener) = synchronized(lock) {
        if (listener === oldListener) listener = null
    }
}
