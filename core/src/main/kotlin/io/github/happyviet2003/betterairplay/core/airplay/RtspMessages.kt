// Teilweise aus PhairPlay (https://github.com/mazer666/PhairPlay), Apache-2.0, stark angepasst.
package io.github.happyviet2003.betterairplay.core.airplay

import java.io.IOException
import java.io.InputStream

internal class RtspRequest(
    val method: String,
    uri: String,
    val protocol: String,
    private val headers: Map<String, String>,
    val body: ByteArray,
) {
    val path: String = uri.substringBefore('?')

    fun header(name: String): String? = headers[name.lowercase()]
}

internal class RtspResponse(
    val status: Int,
    val reason: String,
    val body: ByteArray = ByteArray(0),
    val contentType: String? = null,
    val headers: Map<String, String> = emptyMap(),
) {
    /** Kopf und Inhalt in einem Stück, damit sie in einem Paket hinausgehen. */
    fun encodeFor(request: RtspRequest): ByteArray {
        val http = request.protocol.startsWith("HTTP/")
        val head = buildString {
            append(if (http) request.protocol else "RTSP/1.0").append(" $status $reason\r\n")
            request.header("CSeq")?.let { append("CSeq: $it\r\n") }
            append("Server: AirTunes/$SOURCE_VERSION\r\n")
            headers.forEach { (name, value) -> append("$name: $value\r\n") }
            contentType?.let { append("Content-Type: $it\r\n") }
            if (http || body.isNotEmpty()) append("Content-Length: ${body.size}\r\n")
            append("\r\n")
        }
        return head.toByteArray() + body
    }

    companion object {
        val OK = RtspResponse(200, "OK")
        val BAD_REQUEST = RtspResponse(400, "Bad Request")
        val NOT_FOUND = RtspResponse(404, "Not Found")
        val BUSY = RtspResponse(453, "Not Enough Bandwidth")
        val WRONG_STATE = RtspResponse(455, "Method Not Valid in This State")
        val PAIRING_REQUIRED = RtspResponse(470, "Connection Authorization Required")
        val NOT_IMPLEMENTED = RtspResponse(501, "Not Implemented")

        fun binary(body: ByteArray) = RtspResponse(200, "OK", body, "application/octet-stream")

        fun plist(values: Map<String, Any>) =
            RtspResponse(200, "OK", PlistCodec.encode(values), "application/x-apple-binary-plist")
    }
}

internal object RtspReader {
    private const val MAX_HEAD_BYTES = 64 * 1024
    // Das SETUP eines iPhones ist rund 80 KB groß.
    private const val MAX_BODY_BYTES = 1024 * 1024

    /** Liest eine Anfrage. Null am Ende der Verbindung, [IOException] bei unbrauchbaren Daten. */
    fun read(input: InputStream): RtspRequest? {
        val budget = intArrayOf(MAX_HEAD_BYTES)
        var requestLine: String
        do requestLine = readLine(input, budget) ?: return null while (requestLine.isEmpty())
        val parts = requestLine.split(' ')
        if (parts.size != 3) throw IOException("Ungültige Anfragezeile")

        val headers = HashMap<String, String>()
        while (true) {
            val line = readLine(input, budget) ?: return null
            if (line.isEmpty()) break
            val colon = line.indexOf(':')
            if (colon > 0) headers[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
        }

        val length = headers["content-length"]?.let { it.toIntOrNull() ?: -1 } ?: 0
        if (length !in 0..MAX_BODY_BYTES) throw IOException("Ungültige Content-Length")
        val body = ByteArray(length)
        if (!input.readFully(body, length)) return null
        return RtspRequest(parts[0], parts[1], parts[2], headers, body)
    }

    private fun readLine(input: InputStream, budget: IntArray): String? {
        val line = StringBuilder()
        while (true) {
            val byte = input.read()
            if (byte < 0) return null
            if (--budget[0] < 0) throw IOException("Anfragekopf zu groß")
            when (byte) {
                '\n'.code -> return line.toString()
                '\r'.code -> Unit
                else -> line.append(byte.toChar())
            }
        }
    }
}

/** Liest genau [length] Bytes, false am Ende der Verbindung. */
internal fun InputStream.readFully(target: ByteArray, length: Int): Boolean {
    var offset = 0
    while (offset < length) {
        val count = read(target, offset, length - offset)
        if (count < 0) return false
        offset += count
    }
    return true
}
