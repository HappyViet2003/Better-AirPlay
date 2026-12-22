package io.github.happyviet2003.betterairplay.core.update

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import kotlin.concurrent.thread

/**
 * GET nur über https, auch nach jeder Weiterleitung. Einzige Ausnahme: Ist die Basis-URL selbst ein
 * http-Testserver, darf genau dieser Ursprung antworten.
 */
internal class SecureHttp(baseUrl: String, version: ReleaseVersion) {
    private val userAgent = "Better-AirPlay/$version"
    private val testOrigin = URL(baseUrl).takeIf { it.protocol == "http" }?.authority

    fun <T> get(
        url: String,
        headers: Map<String, String> = emptyMap(),
        cancel: CancelToken? = null,
        read: (HttpURLConnection) -> T,
    ): T {
        try {
            var target = URL(url)
            repeat(MAX_REDIRECTS + 1) {
                if (!isAllowed(target)) throw UpdateException(UpdateProblem.INSECURE, target.host)
                val connection = target.openConnection() as HttpURLConnection
                try {
                    connection.instanceFollowRedirects = false
                    connection.useCaches = false
                    connection.connectTimeout = CONNECT_TIMEOUT_MS
                    connection.readTimeout = READ_TIMEOUT_MS
                    connection.setRequestProperty("User-Agent", userAgent)
                    headers.forEach(connection::setRequestProperty)
                    cancel?.onCancel(connection::disconnect)
                    val code = connection.responseCode
                    if (code !in REDIRECTS) return read(connection)
                    val location = connection.getHeaderField("Location")
                        ?: throw UpdateException(UpdateProblem.SERVER, "HTTP $code")
                    target = URL(target, location)
                } finally {
                    connection.disconnect()
                }
            }
            throw UpdateException(UpdateProblem.SERVER, "Redirect")
        } catch (e: IOException) {
            cancel?.check()
            throw UpdateException(if (e is SocketTimeoutException) UpdateProblem.TIMEOUT else UpdateProblem.OFFLINE, cause = e)
        }
    }

    private fun isAllowed(url: URL) =
        url.protocol == "https" || (url.protocol == "http" && url.authority == testOrigin)

    private companion object {
        const val MAX_REDIRECTS = 5
        const val CONNECT_TIMEOUT_MS = 10_000
        const val READ_TIMEOUT_MS = 20_000
        val REDIRECTS = setOf(301, 302, 303, 307, 308)
    }
}

internal fun HttpURLConnection.readText(limit: Int): String {
    val out = ByteArrayOutputStream()
    inputStream.use { input ->
        val buffer = ByteArray(8192)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            out.write(buffer, 0, count)
            if (out.size() > limit) throw UpdateException(UpdateProblem.TOO_LARGE)
        }
    }
    return out.toString("UTF-8")
}

/** Bricht einen laufenden Versuch ab, auch wenn er gerade in einem Netzaufruf wartet. */
class CancelToken {
    private var hook: (() -> Unit)? = null

    @Volatile
    private var cancelled = false

    /** [action] läuft beim Abbruch. Wirft, wenn schon abgebrochen ist. */
    @Synchronized
    fun onCancel(action: () -> Unit) {
        check()
        hook = action
    }

    fun check() {
        if (cancelled) throw UpdateException(UpdateProblem.CANCELLED)
    }

    fun cancel() {
        val action = synchronized(this) {
            cancelled = true
            hook.also { hook = null }
        }
        // Eigener Thread: Eine TLS-Verbindung zu schließen ist auf dem Hauptthread von Android verboten.
        if (action != null) thread(name = "update-cancel", isDaemon = true) { action() }
    }
}
