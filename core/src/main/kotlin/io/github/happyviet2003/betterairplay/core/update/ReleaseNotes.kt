package io.github.happyviet2003.betterairplay.core.update

data class NoteLine(val kind: Kind, val text: String) {
    enum class Kind { HEADING, BULLET, TEXT }
}

/** Zerlegt das Markdown eines Releases in schlichte Zeilen. Links, Fettdruck und HTML werden zu reinem Text. */
object ReleaseNotes {
    private val COMMENT = Regex("<!--.*?-->", RegexOption.DOT_MATCHES_ALL)
    private val HEADING = Regex("""^#{1,6}\s+""")
    private val BULLET = Regex("""^[-*+]\s+""")
    private val IMAGE = Regex("""!\[[^\]]*]\([^)]*\)""")
    private val LINK = Regex("""\[([^\]]+)]\([^)]*\)""")
    private val TAG = Regex("""</?[a-zA-Z][^>]*>""")
    private val EMPHASIS = Regex("""\*\*|__|`|(?<!\w)\*(?=\S)|(?<=\S)\*(?!\w)""")
    private val RULE = Regex("""^([-*_])\1{2,}$""")

    fun parse(markdown: String): List<NoteLine> = markdown.replace(COMMENT, "").lines().mapNotNull { raw ->
        val line = raw.trim()
        val kind = when {
            line.startsWith("```") || RULE.matches(line) -> return@mapNotNull null
            HEADING.containsMatchIn(line) -> NoteLine.Kind.HEADING
            BULLET.containsMatchIn(line) -> NoteLine.Kind.BULLET
            else -> NoteLine.Kind.TEXT
        }
        val text = line.replace(HEADING, "").replace(BULLET, "")
            .replace(IMAGE, "").replace(LINK, "$1").replace(TAG, "").replace(EMPHASIS, "").trim()
        if (text.isEmpty()) null else NoteLine(kind, text)
    }
}
