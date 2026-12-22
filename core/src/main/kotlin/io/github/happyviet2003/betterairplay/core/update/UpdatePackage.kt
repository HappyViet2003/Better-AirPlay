package io.github.happyviet2003.betterairplay.core.update

import java.io.File
import java.io.IOException
import java.security.MessageDigest

/** Lädt die APK eines Releases nach [directory] und prüft ihre SHA256-Summe. */
class UpdatePackage(
    current: ReleaseVersion,
    private val directory: File,
    baseUrl: String = GitHubReleaseSource.API_URL,
) {
    private val http = SecureHttp(baseUrl, current)

    /** Liefert erst nach bestandener Prüfung eine Datei. Bei Fehler oder Abbruch bleibt nichts liegen. */
    fun download(release: ReleaseInfo, cancel: CancelToken, onProgress: (Int) -> Unit): File {
        cleanUp()
        try {
            val expected = http.get(release.sha256Url, cancel = cancel) { connection ->
                requireOk(connection.responseCode)
                parseChecksum(connection.readText(MAX_CHECKSUM_BYTES))
            }
            storing { if (!directory.mkdirs() && !directory.isDirectory) throw IOException("$directory") }
            val part = File(directory, "${GitHubReleaseSource.APK_ASSET}.part")
            if (loadTo(part, release.apkUrl, cancel, onProgress) != expected) {
                throw UpdateException(UpdateProblem.CHECKSUM)
            }
            val apk = File(directory, GitHubReleaseSource.APK_ASSET)
            storing { if (!part.renameTo(apk)) throw IOException("$apk") }
            return apk
        } catch (e: UpdateException) {
            cleanUp()
            throw e
        }
    }

    fun cleanUp() {
        directory.deleteRecursively()
    }

    /** Liefert die SHA256-Summe der geladenen Bytes. */
    private fun loadTo(file: File, url: String, cancel: CancelToken, onProgress: (Int) -> Unit): String =
        // Ohne "identity" packt Android die Antwort um und die Gesamtgröße fehlt.
        http.get(url, mapOf("Accept-Encoding" to "identity"), cancel) { connection ->
            requireOk(connection.responseCode)
            val total = connection.contentLengthLong
            if (total > MAX_APK_BYTES) throw UpdateException(UpdateProblem.TOO_LARGE)
            if (total > directory.usableSpace) throw UpdateException(UpdateProblem.NO_SPACE)
            val digest = MessageDigest.getInstance("SHA-256")
            var done = 0L
            var lastPercent = 0
            storing { file.outputStream() }.use { output ->
                connection.inputStream.use { input ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val count = input.read(buffer)
                        cancel.check()
                        if (count < 0) break
                        done += count
                        if (done > MAX_APK_BYTES) throw UpdateException(UpdateProblem.TOO_LARGE)
                        storing { output.write(buffer, 0, count) }
                        digest.update(buffer, 0, count)
                        val percent = if (total > 0) (done * 100 / total).toInt() else 0
                        if (percent != lastPercent) {
                            lastPercent = percent
                            onProgress(percent)
                        }
                    }
                }
            }
            if (total > 0 && done != total) throw IOException("$done / $total")
            digest.digest().joinToString("") { "%02x".format(it) }
        }

    private fun requireOk(code: Int) {
        if (code != 200) throw UpdateException(UpdateProblem.SERVER, "HTTP $code")
    }

    /** Trennt Schreibfehler von Netzfehlern, beides sind IOExceptions. */
    private fun <T> storing(action: () -> T): T = try {
        action()
    } catch (e: IOException) {
        throw UpdateException(UpdateProblem.NO_SPACE, cause = e)
    }

    companion object {
        private const val MAX_APK_BYTES = 200L * 1024 * 1024
        private const val MAX_CHECKSUM_BYTES = 4096
        private val CHECKSUM = Regex("""^([0-9a-fA-F]{64})(?:\s+\*?(\S+))?\s*$""")

        /** Liest `<hex>  Better-AirPlay.apk` wie von sha256sum. */
        internal fun parseChecksum(text: String): String {
            val (hex, name) = CHECKSUM.find(text.trim())?.destructured ?: throw UpdateException(UpdateProblem.BAD_RELEASE)
            if (name.isNotEmpty() && name != GitHubReleaseSource.APK_ASSET) throw UpdateException(UpdateProblem.BAD_RELEASE)
            return hex.lowercase()
        }
    }
}
