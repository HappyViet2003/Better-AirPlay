package io.github.happyviet2003.betterairplay.simulator

import com.dd.plist.BinaryPropertyListWriter
import com.dd.plist.NSObject
import com.dd.plist.PropertyListParser
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket

internal const val PLIST = "application/x-apple-binary-plist"

internal fun plist(vararg entries: Pair<String, Any>): ByteArray = BinaryPropertyListWriter.writeToArray(NSObject.fromJavaObject(mapOf(*entries)))

internal class Response(val status: Int, val headers: Map<String, String>, val body: ByteArray) {
    @Suppress("UNCHECKED_CAST")
    fun plist() = PropertyListParser.parse(body).toJavaObject() as Map<String, Any?>
}

/** Steuerverbindung zum Empfänger. Nur für einen Thread. */
internal class RtspConnection(host: String, port: Int) {
    private val socket = Socket().apply {
        tcpNoDelay = true
        soTimeout = 10_000
        try {
            connect(InetSocketAddress(host, port), 5_000)
        } catch (e: IOException) {
            throw IOException("Empfänger $host:$port nicht erreichbar: ${e.message}", e)
        }
    }
    private val input = socket.getInputStream().buffered()
    private var sequence = 0

    /** Adresse, unter der uns der Empfänger sieht. */
    val localAddress: String get() = socket.localAddress.hostAddress

    /** Schickt eine Anfrage und prüft, dass die Antwort dazu passt. */
    fun request(method: String, uri: String, body: ByteArray = ByteArray(0), contentType: String? = null): Response {
        val cseq = sequence++
        val head = buildString {
            append("$method $uri RTSP/1.0\r\n")
            append("CSeq: $cseq\r\n")
            append("User-Agent: AirPlay/870.14.1\r\n")
            append("X-Apple-ProtocolVersion: 1\r\n")
            if (contentType != null) append("Content-Type: $contentType\r\n")
            if (body.isNotEmpty()) append("Content-Length: ${body.size}\r\n")
            append("\r\n")
        }
        socket.getOutputStream().write(head.toByteArray() + body)

        val status = readLine().split(" ", limit = 3)
        check(status.size >= 2 && status[0] == "RTSP/1.0") { "$method $uri: unerwartete Statuszeile $status" }
        val headers = generateSequence { readLine().ifEmpty { null } }
            .associate { it.substringBefore(':').trim().lowercase() to it.substringAfter(':').trim() }
        check(headers["cseq"] == cseq.toString()) { "$method $uri: CSeq ${headers["cseq"]} statt $cseq" }
        val length = headers["content-length"]?.toInt() ?: 0
        val content = input.readNBytes(length)
        if (content.size < length) throw EOFException("$method $uri: Antwort abgeschnitten")
        return Response(status[1].toInt(), headers, content)
    }

    fun requireOk(method: String, uri: String, body: ByteArray = ByteArray(0), contentType: String? = null): Response =
        request(method, uri, body, contentType).also { check(it.status == 200) { "$method $uri: Status ${it.status}" } }

    /** @param hard bricht mit RST ab, so wie eine abgerissene Verbindung */
    fun close(hard: Boolean) = socket.closeQuietly(hard)

    private fun readLine(): String {
        val line = ByteArrayOutputStream()
        while (true) {
            when (val byte = input.read()) {
                -1 -> throw EOFException("Empfänger hat die Steuerverbindung geschlossen")
                '\n'.code -> return line.toString(Charsets.UTF_8).trimEnd('\r')
                else -> line.write(byte)
            }
        }
    }
}

internal fun Socket.closeQuietly(hard: Boolean) {
    runCatching { if (hard) setSoLinger(true, 0) }
    runCatching { close() }
}
