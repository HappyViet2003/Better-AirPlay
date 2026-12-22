package io.github.happyviet2003.betterairplay.core.update

import java.math.BigInteger

/** Versionsnummer nach SemVer. Build-Angaben hinter "+" zählen beim Vergleich nicht und entfallen. */
data class ReleaseVersion(
    val major: Int,
    val minor: Int,
    val patch: Int,
    val preRelease: List<String> = emptyList(),
) : Comparable<ReleaseVersion> {

    override fun compareTo(other: ReleaseVersion): Int {
        compareValuesBy(this, other, { it.major }, { it.minor }, { it.patch }).let { if (it != 0) return it }
        // Eine fertige Version steht über ihren Vorabversionen.
        if (preRelease.isEmpty() || other.preRelease.isEmpty()) {
            return preRelease.isEmpty().compareTo(other.preRelease.isEmpty())
        }
        preRelease.zip(other.preRelease) { a, b -> compareIdentifier(a, b) }.firstOrNull { it != 0 }?.let { return it }
        return preRelease.size.compareTo(other.preRelease.size)
    }

    override fun toString(): String =
        "$major.$minor.$patch" + if (preRelease.isEmpty()) "" else preRelease.joinToString(".", prefix = "-")

    companion object {
        private val PATTERN = Regex("""^[vV]?(\d+)\.(\d+)\.(\d+)(?:-([0-9A-Za-z-]+(?:\.[0-9A-Za-z-]+)*))?(?:\+[0-9A-Za-z.-]+)?$""")

        /** Liest "1.2.3", "v1.2.3" oder "1.2.3-alpha.4", sonst null. */
        fun parse(text: String): ReleaseVersion? {
            val (major, minor, patch, pre) = PATTERN.find(text.trim())?.destructured ?: return null
            return ReleaseVersion(
                major.toIntOrNull() ?: return null,
                minor.toIntOrNull() ?: return null,
                patch.toIntOrNull() ?: return null,
                if (pre.isEmpty()) emptyList() else pre.split('.'),
            )
        }

        private fun compareIdentifier(a: String, b: String): Int {
            val aNumeric = a.all { it in '0'..'9' }
            val bNumeric = b.all { it in '0'..'9' }
            return when {
                aNumeric && bNumeric -> BigInteger(a).compareTo(BigInteger(b))
                aNumeric != bNumeric -> if (aNumeric) -1 else 1
                else -> a.compareTo(b)
            }
        }
    }
}
