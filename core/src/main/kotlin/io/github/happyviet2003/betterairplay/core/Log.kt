package io.github.happyviet2003.betterairplay.core

/** Kleine Log-Fassade, damit der Kern ohne Android läuft. Die App leitet auf Logcat um. */
object Log {
    enum class Level { DEBUG, INFO, WARN, ERROR }

    @Volatile
    var sink: (level: Level, message: String, error: Throwable?) -> Unit = { level, message, error ->
        println("$level $message")
        error?.printStackTrace()
    }

    fun d(message: String) = sink(Level.DEBUG, message, null)
    fun i(message: String) = sink(Level.INFO, message, null)
    fun w(message: String, error: Throwable? = null) = sink(Level.WARN, message, error)
    fun e(message: String, error: Throwable? = null) = sink(Level.ERROR, message, error)
}
