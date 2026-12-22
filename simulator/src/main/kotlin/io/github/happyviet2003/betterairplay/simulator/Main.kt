package io.github.happyviet2003.betterairplay.simulator

import kotlin.system.exitProcess

private const val USAGE = """Simulierter Mac für Better-AirPlay

Aufruf:
  simulator [Optionen]          eine Spiegelsitzung zu einem Empfänger
  simulator selftest [Name]     alle Szenarien (oder nur passende) gegen den Empfänger aus :core im selben Prozess

Optionen:
  --host ADRESSE        Empfänger (Standard 127.0.0.1)
  --port N              RTSP-Port (Standard 7000)
  --port-offset N       wird auf alle vom Empfänger gemeldeten Ports addiert (Emulator-Weiterleitung)
  --seconds S           Dauer (Standard 10)
  --fps N               Bildrate (Standard 60)
  --no-audio            nur Bild
  --jitter-ms N         WLAN-Schwankung: Pakete stauen sich bis zu N ms und kommen dann gebündelt
  --audio-loss PROZENT  so viele Tonpakete gehen verloren und müssen nachgefordert werden
  --volume DB           Lautstärke von -30 bis 0, -144 ist stumm (Standard 0)
  --pin PIN             PIN, sonst wird sie bei Bedarf auf der Konsole abgefragt
  --resolution-switch   nach einem Drittel auf 720p und nach zwei Dritteln zurück
  --mirror-reconnect    zur Hälfte nur den Bild-Socket neu verbinden
  --pause S             nach einem Drittel steht das Bild S Sekunden still und läuft dann ohne Keyframe weiter
  --idle-after S        ab dann weder Bild noch Ton, nur noch feedback
  --drop-after S        dann hart abbrechen, ohne TEARDOWN
  --verbose             (selftest) Log des Empfängers auf stderr

Die letzte Zeile ist das Ergebnis als JSON. Exitcode 1 bei Fehlern, 2 bei falschem Aufruf."""

fun main(args: Array<String>) {
    if (args.firstOrNull() == "selftest") {
        val rest = args.drop(1)
        exitProcess(if (SelfTest(verbose = "--verbose" in rest).run(rest.firstOrNull { !it.startsWith("--") })) 0 else 1)
    }
    if ("--help" in args || "-h" in args) return println(USAGE)
    val options = try {
        parse(args.toList())
    } catch (e: IllegalArgumentException) {
        System.err.println("${e.message}\n\n$USAGE")
        exitProcess(2)
    }
    val result = MacSender(options).run()
    println(result.toJson())
    exitProcess(if (result.errors.isEmpty()) 0 else 1)
}

private fun parse(args: List<String>): SenderOptions {
    val values = mutableMapOf<String, String>()
    val flags = mutableSetOf<String>()
    val rest = args.iterator()
    while (rest.hasNext()) {
        when (val name = rest.next()) {
            "--no-audio", "--resolution-switch", "--mirror-reconnect" -> flags += name
            "--host", "--port", "--port-offset", "--seconds", "--fps", "--jitter-ms", "--audio-loss", "--volume", "--pin",
            "--pause", "--idle-after", "--drop-after" -> {
                require(rest.hasNext()) { "$name braucht einen Wert" }
                values[name] = rest.next()
            }
            else -> throw IllegalArgumentException("Unbekannte Option $name")
        }
    }
    fun int(name: String, default: Int, range: IntRange): Int {
        val value = values[name] ?: return default
        return requireNotNull(value.toIntOrNull()?.takeIf { it in range }) { "$name: $value ist keine Zahl von ${range.first} bis ${range.last}" }
    }
    fun seconds(name: String): Double? = values[name]?.let { value ->
        requireNotNull(value.toDoubleOrNull()?.takeIf { it > 0 }) { "$name: $value ist keine Dauer in Sekunden" }
    }
    return SenderOptions(
        host = values["--host"] ?: "127.0.0.1",
        port = int("--port", 7000, 1..65535),
        portOffset = int("--port-offset", 0, -65535..65535),
        seconds = seconds("--seconds") ?: 10.0,
        audio = "--no-audio" !in flags,
        fps = int("--fps", 60, 1..240),
        jitterMs = int("--jitter-ms", 0, 0..5000),
        audioLossPercent = int("--audio-loss", 0, 0..100),
        pin = { values["--pin"] ?: askForPin() },
        resolutionSwitch = "--resolution-switch" in flags,
        dropAfterSeconds = seconds("--drop-after"),
        idleAfterSeconds = seconds("--idle-after"),
        pauseSeconds = int("--pause", 0, 0..3600),
        mirrorReconnect = "--mirror-reconnect" in flags,
        volumeDb = int("--volume", 0, -144..0).toDouble(),
    )
}

private fun askForPin(): String {
    System.err.print("PIN vom Fernseher: ")
    return readlnOrNull()?.trim() ?: error("Keine PIN eingegeben")
}
