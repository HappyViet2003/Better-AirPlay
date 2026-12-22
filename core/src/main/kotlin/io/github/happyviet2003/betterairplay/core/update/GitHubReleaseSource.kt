package io.github.happyviet2003.betterairplay.core.update

import org.json.JSONException
import org.json.JSONObject
import java.net.HttpURLConnection

interface ReleaseSource {
    /** Das neueste Release, wenn es neuer als die installierte Version ist, sonst null. */
    fun findUpdate(): ReleaseInfo?

    /** Notizen (Markdown) zu einer Version, null ohne Release. */
    fun notes(version: ReleaseVersion): String?
}

/** Liest Releases aus der öffentlichen GitHub-API, ohne Konto. Fehler kommen als [UpdateException]. */
class GitHubReleaseSource(
    private val current: ReleaseVersion,
    private val baseUrl: String = API_URL,
) : ReleaseSource {
    private val http = SecureHttp(baseUrl, current)
    private var etag: String? = null
    private var body: String? = null

    override fun findUpdate(): ReleaseInfo? {
        val headers = etag?.let { ACCEPT + ("If-None-Match" to it) } ?: ACCEPT
        val json = http.get("$baseUrl/repos/$REPOSITORY/releases/latest", headers) { connection ->
            when (connection.responseCode) {
                304 -> body
                404 -> null // Noch kein Release veröffentlicht.
                else -> readBody(connection).also {
                    body = it
                    etag = connection.getHeaderField("ETag")
                }
            }
        } ?: return null
        return parse(json)
    }

    override fun notes(version: ReleaseVersion): String? =
        http.get("$baseUrl/repos/$REPOSITORY/releases/tags/v$version", ACCEPT) { connection ->
            if (connection.responseCode == 404) null else readBody(connection)
        }?.let { readJson(it) { release -> release.text("body") } }

    private fun parse(json: String): ReleaseInfo? = readJson(json) { release ->
        val version = ReleaseVersion.parse(release.text("tag_name"))
            ?: throw UpdateException(UpdateProblem.BAD_RELEASE)
        if (version <= current) return@readJson null
        val assets = release.optJSONArray("assets")
        val urls = (0 until (assets?.length() ?: 0)).mapNotNull { assets?.optJSONObject(it) }
            .associate { it.text("name") to it.text("browser_download_url") }
        ReleaseInfo(
            version = version,
            notes = release.text("body"),
            apkUrl = urls[APK_ASSET] ?: throw UpdateException(UpdateProblem.BAD_RELEASE),
            sha256Url = urls[SHA256_ASSET] ?: throw UpdateException(UpdateProblem.BAD_RELEASE),
        )
    }

    private fun readBody(connection: HttpURLConnection): String {
        val code = connection.responseCode
        if (code == 403 || code == 429) {
            throw UpdateException(UpdateProblem.RATE_LIMITED, "HTTP $code", retryAfterMs = retryAfterMs(connection))
        }
        if (code != 200) throw UpdateException(UpdateProblem.SERVER, "HTTP $code")
        return connection.readText(MAX_JSON_BYTES)
    }

    /** Rechnet mit der Uhr des Servers, weil die des Fernsehers falsch gehen kann. */
    private fun retryAfterMs(connection: HttpURLConnection): Long {
        connection.getHeaderField("Retry-After")?.toLongOrNull()?.let { return it * 1000 }
        val reset = connection.getHeaderField("X-RateLimit-Reset")?.toLongOrNull() ?: return 0
        return reset * 1000 - connection.getHeaderFieldDate("Date", System.currentTimeMillis())
    }

    private fun <T> readJson(json: String, read: (JSONObject) -> T): T = try {
        read(JSONObject(json))
    } catch (e: JSONException) {
        throw UpdateException(UpdateProblem.BAD_RELEASE, cause = e)
    }

    /** optString liefert auf Android für JSON-null den Text "null". */
    private fun JSONObject.text(name: String) = if (isNull(name)) "" else optString(name)

    companion object {
        const val API_URL = "https://api.github.com"
        const val REPOSITORY = "HappyViet2003/Better-AirPlay"
        const val APK_ASSET = "Better-AirPlay.apk"
        const val SHA256_ASSET = "$APK_ASSET.sha256"
        private const val MAX_JSON_BYTES = 2 * 1024 * 1024
        private val ACCEPT = mapOf("Accept" to "application/vnd.github+json")
    }
}
