package io.github.happyviet2003.betterairplay.core.update

/** Ein veröffentlichtes Release mit APK und Prüfsumme. [notes] ist das Markdown von GitHub. */
data class ReleaseInfo(
    val version: ReleaseVersion,
    val notes: String,
    val apkUrl: String,
    val sha256Url: String,
)

/** Warum eine Prüfung oder ein Update scheiterte. Die Texte dazu stehen in der App. */
enum class UpdateProblem {
    OFFLINE, TIMEOUT, RATE_LIMITED, SERVER, BAD_RELEASE, INSECURE,
    TOO_LARGE, NO_SPACE, CHECKSUM, CANCELLED,
    BAD_APK, WRONG_PACKAGE, NOT_NEWER, WRONG_SIGNATURE,
    BLOCKED, CONFLICT, INCOMPATIBLE, INSTALL,
}

class UpdateException(
    val problem: UpdateProblem,
    /** Technischer Zusatz, z. B. der HTTP-Status. */
    val detail: String? = null,
    cause: Throwable? = null,
    /** Frühester sinnvoller neuer Versuch, wenn der Server einen nennt. */
    val retryAfterMs: Long = 0,
) : Exception("$problem${detail?.let { ": $it" }.orEmpty()}", cause)
