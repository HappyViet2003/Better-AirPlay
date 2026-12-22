package io.github.happyviet2003.betterairplay

import android.app.Application
import io.github.happyviet2003.betterairplay.core.Log
import io.github.happyviet2003.betterairplay.settings.SettingsStore
import io.github.happyviet2003.betterairplay.update.Updates

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        Log.sink = { level, message, error ->
            when (level) {
                Log.Level.DEBUG -> android.util.Log.d(TAG, message, error)
                Log.Level.INFO -> android.util.Log.i(TAG, message, error)
                Log.Level.WARN -> android.util.Log.w(TAG, message, error)
                Log.Level.ERROR -> android.util.Log.e(TAG, message, error)
            }
        }
        SettingsStore.init(this)
        Updates.init(this)
    }

    private companion object {
        const val TAG = "BetterAirPlay"
    }
}
