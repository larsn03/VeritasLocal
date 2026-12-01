package android.net

import java.io.File
import java.net.URI

/** Desktop-Ersatz fuer android.net.Uri mit den genutzten Teilen, auf Basis von java.net.URI. */
class Uri private constructor(private val raw: String, private val uri: URI?) {
    val scheme: String? get() = uri?.scheme
    val host: String? get() = uri?.host
    val path: String? get() = uri?.path
    val encodedPath: String? get() = uri?.rawPath
    val encodedQuery: String? get() = uri?.rawQuery
    val query: String? get() = uri?.query
    val port: Int get() = uri?.port ?: -1
    val lastPathSegment: String? get() = path?.trimEnd('/')?.substringAfterLast('/')?.takeIf { it.isNotEmpty() }
    override fun toString() = raw
    override fun equals(other: Any?) = other is Uri && other.raw == raw
    override fun hashCode() = raw.hashCode()

    companion object {
        private val BARE_PERCENT = Regex("%(?![0-9A-Fa-f]{2})")

        private fun sanitizeForUri(s: String): String = s
            .replace(BARE_PERCENT, "%25")
            .replace(" ", "%20")
            .replace("|", "%7C")
            .replace("{", "%7B")
            .replace("}", "%7D")
            .replace("^", "%5E")
            .replace("`", "%60")
            .replace("\\", "%5C")
            .replace("\"", "%22")
            .replace("<", "%3C")
            .replace(">", "%3E")

        @JvmStatic fun parse(s: String): Uri = Uri(s, runCatching { URI(s) }.getOrElse {
            runCatching { URI(sanitizeForUri(s)) }.getOrNull()
        })

        @JvmStatic fun fromFile(f: File): Uri { val u = f.absoluteFile.toURI(); return Uri(u.toString(), u) }
    }
}
