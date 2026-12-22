package io.github.happyviet2003.betterairplay.simulator

import io.github.happyviet2003.betterairplay.core.Log
import io.github.happyviet2003.betterairplay.core.airplay.StreamStats
import java.net.Socket
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.random.Random

/** Simulator gegen den Empfänger aus :core, beide im selben Prozess. */
class SelfTest(verbose: Boolean = false) {
    private class Scenario(val name: String, val run: (Problems) -> String)

    init {
        Log.sink = { level, message, error ->
            if (verbose) {
                System.err.println("$level $message")
                error?.printStackTrace()
            }
        }
    }

    /** Läuft allein, weil [StreamStats] für den ganzen Prozess gilt. */
    private val first = Scenario("Bild und Ton") { problems ->
        TestReceiver(problems).use { receiver ->
            val (session, result) = receiver.play(SenderOptions(port = receiver.port, seconds = 6.0, volumeDb = -15.0, streamConnectionId = -2))
            receiver.expectSessions(1)
            problems.check(StreamStats.framesReceived.get() == result.framesSent.toLong()) { "StreamStats.framesReceived ${StreamStats.framesReceived}" }
            problems.check(StreamStats.audioPackets.get() == result.audioPacketsSent.toLong()) {
                "StreamStats.audioPackets ${StreamStats.audioPackets} statt ${result.audioPacketsSent}"
            }
            problems.check(StreamStats.audioLost.get() == 0L) { "StreamStats.audioLost ${StreamStats.audioLost}" }
            problems.check(StreamStats.bytesReceived.get() > 0) { "StreamStats.bytesReceived ist 0" }
            problems.check(session.gain > 0f && session.gain < 1f) { "Lautstärke ${session.gain} bei -15 dB" }
            summary(session, result)
        }
    }

    private val parallel = listOf(
        simple("Ohne Ton") { SenderOptions(port = it, seconds = 4.0, audio = false, streamConnectionId = 7) },
        simple("WLAN-Schwankung, Sync ohne NTP-Epoche") { SenderOptions(port = it, seconds = 6.0, jitterMs = 120, syncWithNtpEpoch = false) },
        simple("Auflösungswechsel") { SenderOptions(port = it, seconds = 6.0, resolutionSwitch = true) },
        simple("Bild-Socket neu verbunden") { SenderOptions(port = it, seconds = 4.0, mirrorReconnect = true) },
        simple("Pause und weiter") { SenderOptions(port = it, seconds = 6.0, pauseSeconds = 2) },
        simple("Stillstand") { SenderOptions(port = it, seconds = 12.0, idleAfterSeconds = 1.5) },
        Scenario("Ton im Empfänger aus") { problems ->
            TestReceiver(problems, audioEnabled = false).use { receiver ->
                val (session, result) = receiver.play(SenderOptions(port = receiver.port, seconds = 3.0))
                receiver.expectSessions(1)
                summary(session, result)
            }
        },
        Scenario("Audioverlust 10 %") { problems ->
            TestReceiver(problems).use { receiver ->
                val (session, result) = receiver.play(SenderOptions(port = receiver.port, seconds = 6.0, audioLossPercent = 10))
                receiver.expectSessions(1)
                problems.check(result.resendRequests > 0) { "Keine Nachforderung trotz ${result.audioPacketsDropped} verlorener Pakete" }
                summary(session, result) + ", ${result.audioPacketsDropped} verloren, ${result.audioPacketsResent} nachgesendet"
            }
        },
        Scenario("Abbruch und sofort neu verbinden") { problems ->
            TestReceiver(problems).use { receiver ->
                receiver.play(SenderOptions(port = receiver.port, seconds = 10.0, dropAfterSeconds = 1.5))
                val (session, result) = receiver.play(SenderOptions(port = receiver.port, seconds = 3.0))
                receiver.expectSessions(2)
                summary(session, result)
            }
        },
        Scenario("Abbruch ohne Rückkehr") { problems ->
            TestReceiver(problems).use { receiver ->
                val (session, result) = receiver.play(SenderOptions(port = receiver.port, seconds = 10.0, dropAfterSeconds = 1.5))
                receiver.expectSessions(1)
                summary(session, result)
            }
        },
        Scenario("PIN") { problems -> pin(problems) },
        Scenario("Müll auf dem RTSP-Port") { problems -> garbage(problems) },
    )

    private fun simple(name: String, options: (port: Int) -> SenderOptions) = Scenario(name) { problems ->
        TestReceiver(problems).use { receiver ->
            val (session, result) = receiver.play(options(receiver.port))
            receiver.expectSessions(1)
            summary(session, result)
        }
    }

    private fun pin(problems: Problems): String = TestReceiver(problems, pinRequired = true).use { receiver ->
        val identity = SenderIdentity()
        fun shownPin() = checkNotNull(receiver.pins.poll(5, TimeUnit.SECONDS)) { "Der Empfänger zeigt keine PIN an" }

        val wrong = MacSender(SenderOptions(port = receiver.port, identity = identity, pin = { if (shownPin() == "0000") "0001" else "0000" })).run()
        problems.check(wrong.errors.any { "PIN abgelehnt" in it }) { "Falsche PIN: ${wrong.errors}" }

        receiver.pins.clear()
        receiver.play(SenderOptions(port = receiver.port, seconds = 2.0, identity = identity, pin = ::shownPin))
        // Beim zweiten Mal ist der Mac bekannt und darf nicht mehr gefragt werden.
        val (session, result) = receiver.play(
            SenderOptions(port = receiver.port, seconds = 2.0, identity = identity, pin = { error("PIN trotz Kopplung noch einmal verlangt") }),
        )
        receiver.expectSessions(2)
        summary(session, result)
    }

    /** Fremde Verbindungen dürfen weder den Server noch die laufende Sitzung stören. */
    private fun garbage(problems: Problems): String = TestReceiver(problems).use { receiver ->
        val random = Random(3)
        val messages = listOf(
            random.nextBytes(4096),
            "\r\n\r\n\r\n".toByteArray(),
            "GET / HTTP/1.1\r\nHost: fernseher\r\n\r\n".toByteArray(),
            "POST /pair-verify RTSP/1.0\r\nCSeq: x\r\nContent-Length: -5\r\n\r\n".toByteArray(),
            "POST /fp-setup RTSP/1.0\r\nCSeq: 1\r\nContent-Length: 2147483647\r\n\r\n".toByteArray(),
            "SETUP rtsp://x/1 RTSP/1.0\r\nCSeq: 1\r\nContent-Length: 8\r\n\r\nbplist00".toByteArray(),
            ByteArray(200_000) { 'A'.code.toByte() }, // Kopfzeile ohne Ende
        )
        val sockets = mutableListOf<Socket>()
        fun send() = messages.forEach { message ->
            runCatching {
                val socket = Socket("127.0.0.1", receiver.port).also { sockets += it }
                socket.getOutputStream().write(message)
            }
        }
        send()
        val disturber = Thread {
            Thread.sleep(1_500)
            send()
        }.apply { start() }
        val (session, result) = receiver.play(SenderOptions(port = receiver.port, seconds = 4.0))
        disturber.join()
        sockets.forEach { it.close() }
        receiver.expectSessions(1)
        summary(session, result)
    }

    private fun summary(session: Session, result: SenderResult) = "%d Bilder, %d Ton, Laufzeit bis %.1f ms, Stau bis %.1f ms, %d NTP".format(
        java.util.Locale.ROOT, session.framesReceived, session.audioReceived, session.maxTransitNs / 1e6, result.maxSendDelayMs, result.ntpRequests,
    )

    /** @return true, wenn alle Szenarien bestanden sind, deren Name [filter] enthält */
    fun run(filter: String?): Boolean {
        fun wanted(scenario: Scenario) = filter == null || scenario.name.contains(filter, ignoreCase = true)
        var passed = wanted(first).let { !it || execute(first) }
        val chosen = parallel.filter(::wanted)
        if (chosen.isNotEmpty()) {
            val pool = Executors.newFixedThreadPool(chosen.size)
            passed = pool.invokeAll(chosen.map { Callable { execute(it) } }).map { it.get() }.all { it } && passed
            pool.shutdown()
        }
        return passed
    }

    private fun execute(scenario: Scenario): Boolean {
        val problems = Problems()
        val start = System.nanoTime()
        val summary = try {
            scenario.run(problems)
        } catch (e: Throwable) { // Auch NotImplementedError und AssertionError zählen als Fehler des Szenarios.
            problems.add(e.toString())
            ""
        }
        val seconds = "%.1f s".format(java.util.Locale.ROOT, (System.nanoTime() - start) / 1e9)
        val failures = problems.all()
        println(
            if (failures.isEmpty()) "OK      ${scenario.name} ($seconds): $summary"
            else "FEHLER  ${scenario.name} ($seconds):" + failures.joinToString("") { "\n          $it" },
        )
        return failures.isEmpty()
    }
}
