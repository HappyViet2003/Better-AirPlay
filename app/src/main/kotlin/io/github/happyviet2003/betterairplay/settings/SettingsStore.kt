package io.github.happyviet2003.betterairplay.settings

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.provider.Settings
import android.util.Base64
import androidx.core.content.edit
import io.github.happyviet2003.betterairplay.core.airplay.TrustedSenders
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.security.SecureRandom
import java.util.UUID

/** Woran der Mac dieses Gerät wiedererkennt. Wird beim ersten Start erzeugt und bleibt dann gleich. */
class Identity(val deviceId: String, val pairingId: String, val seed: ByteArray)

object SettingsStore : TrustedSenders {
    private lateinit var prefs: SharedPreferences
    private lateinit var defaultName: String
    private lateinit var mutableSettings: MutableStateFlow<AppSettings>
    private lateinit var mutableTrustedCount: MutableStateFlow<Int>

    lateinit var identity: Identity
        private set

    val settings: StateFlow<AppSettings> get() = mutableSettings.asStateFlow()
    val trustedCount: StateFlow<Int> get() = mutableTrustedCount.asStateFlow()

    /** Aus Application.onCreate, vor allem anderen. */
    fun init(context: Context) {
        prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
        defaultName = systemName(context)
        identity = loadIdentity()
        mutableSettings = MutableStateFlow(load())
        mutableTrustedCount = MutableStateFlow(trustedKeys().size)
    }

    fun update(change: (AppSettings) -> AppSettings) {
        val changed = change(mutableSettings.value).let { it.copy(name = cleanName(it.name)) }
        prefs.edit {
            // Der Vorgabename wird nicht gespeichert, damit er dem Namen des Fernsehers weiter folgt.
            if (changed.name == defaultName) remove(NAME) else putString(NAME, changed.name)
            putBoolean(START_ON_BOOT, changed.startOnBoot)
            putString(RESOLUTION, changed.resolution.name)
            putInt(MAX_FPS, changed.maxFps)
            putBoolean(AUDIO, changed.audioEnabled)
            putBoolean(PIN, changed.pinRequired)
            putString(BUFFER, changed.bufferMode.name)
            putBoolean(STATS, changed.showStats)
        }
        mutableSettings.value = changed
    }

    override fun contains(publicKey: ByteArray): Boolean = encode(publicKey) in trustedKeys()

    @Synchronized
    override fun add(publicKey: ByteArray) = saveTrusted(trustedKeys() + encode(publicKey))

    @Synchronized
    fun forgetTrusted() = saveTrusted(emptySet())

    private fun saveTrusted(keys: Set<String>) {
        prefs.edit { putStringSet(TRUSTED, keys) }
        mutableTrustedCount.value = keys.size
    }

    private fun trustedKeys(): Set<String> = prefs.getStringSet(TRUSTED, null).orEmpty()

    private fun load(): AppSettings {
        val defaults = AppSettings(defaultName)
        return AppSettings(
            name = prefs.getString(NAME, null) ?: defaults.name,
            startOnBoot = prefs.getBoolean(START_ON_BOOT, defaults.startOnBoot),
            resolution = enumPref(RESOLUTION, defaults.resolution),
            maxFps = prefs.getInt(MAX_FPS, defaults.maxFps),
            audioEnabled = prefs.getBoolean(AUDIO, defaults.audioEnabled),
            pinRequired = prefs.getBoolean(PIN, defaults.pinRequired),
            bufferMode = enumPref(BUFFER, defaults.bufferMode),
            showStats = prefs.getBoolean(STATS, defaults.showStats),
        )
    }

    private inline fun <reified T : Enum<T>> enumPref(key: String, default: T): T =
        enumValues<T>().find { it.name == prefs.getString(key, null) } ?: default

    private fun loadIdentity(): Identity {
        val storedSeed = prefs.getString(SEED, null)
        val deviceId = prefs.getString(DEVICE_ID, null)
        val pairingId = prefs.getString(PAIRING_ID, null)
        if (storedSeed != null && deviceId != null && pairingId != null) {
            return Identity(deviceId, pairingId, Base64.decode(storedSeed, Base64.NO_WRAP))
        }
        val random = SecureRandom()
        val fresh = Identity(
            deviceId = "02" + ByteArray(5).also(random::nextBytes).joinToString("") { ":%02x".format(it) },
            pairingId = UUID.randomUUID().toString(),
            seed = ByteArray(32).also(random::nextBytes),
        )
        prefs.edit {
            putString(DEVICE_ID, fresh.deviceId)
            putString(PAIRING_ID, fresh.pairingId)
            putString(SEED, encode(fresh.seed))
        }
        return fresh
    }

    private fun systemName(context: Context): String {
        val deviceName = Settings.Global.getString(context.contentResolver, "device_name")
        // Fire-TV-Modelle heißen "AFTKA" und ähnlich, das sagt niemandem etwas.
        val model = Build.MODEL.orEmpty().takeUnless { it.startsWith("AFT") }
        return printable(deviceName).ifEmpty { printable(model).ifEmpty { "Fire TV" } }
    }

    private fun cleanName(name: String) = printable(name).ifEmpty { defaultName }

    private fun printable(name: String?) =
        name.orEmpty().filterNot { it.isISOControl() }.trim().take(MAX_NAME_LENGTH).trim()

    private fun encode(bytes: ByteArray) = Base64.encodeToString(bytes, Base64.NO_WRAP)

    const val MAX_NAME_LENGTH = 40

    private const val NAME = "name"
    private const val START_ON_BOOT = "startOnBoot"
    private const val RESOLUTION = "resolution"
    private const val MAX_FPS = "maxFps"
    private const val AUDIO = "audio"
    private const val PIN = "pin"
    private const val BUFFER = "buffer"
    private const val STATS = "stats"
    private const val TRUSTED = "trustedSenders"
    private const val DEVICE_ID = "deviceId"
    private const val PAIRING_ID = "pairingId"
    private const val SEED = "identitySeed"
}
