package app.orcamobile.net

import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Signing in with a user name and a password the way PrusaLink asks for it (HTTP Digest, RFC 7616 and the older 2617
 * and 2069): the server hands out a number, and gets back a sum over it, the request and the password. The password
 * itself never travels, so a server that wants it in the clear gets nothing.
 */
internal class Digest(private val user: String, private val password: String) {
    private class Asked(val realm: String, val nonce: String, val opaque: String?, val algorithm: String?, val hash: String, val session: Boolean, val auth: Boolean)
    private var asked: Asked? = null
    private var count = 0

    /** Whether the server has said what it wants to be answered with. */
    val ready: Boolean @Synchronized get() = asked != null

    @Synchronized fun forget() { asked = null }

    /** Takes what a server that refused a request wants from its [headers] ("WWW-Authenticate"). False when it isn't this. */
    @Synchronized fun learn(headers: List<String>): Boolean {
        for (h in headers) for (at in SCHEME.findAll(h)) {
            val set = HashMap<String, String>()
            // a header may go on with another way of signing in: what is said first belongs to this one
            for (m in SET.findAll(h, at.range.last)) m.groupValues.let { g -> set.putIfAbsent(g[1].lowercase(), if (g[2].startsWith("\"")) g[2].substring(1, g[2].length - 1).replace(ESCAPED, "$1") else g[2]) }
            val nonce = set["nonce"] ?: continue
            val algorithm = set["algorithm"]
            val hash = when (algorithm?.uppercase()?.removeSuffix("-SESS")) { null, "MD5" -> "MD5"; "SHA-256" -> "SHA-256"; else -> continue }
            val qop = set["qop"]?.split(',')?.map { it.trim().lowercase() }
            if (qop != null && "auth" !in qop) continue
            asked = Asked(set["realm"].orEmpty(), nonce, set["opaque"], algorithm, hash, algorithm?.endsWith("-sess", true) == true, qop != null)
            count = 0
            return true
        }
        return false
    }

    /** The "Authorization" header for a request, or null as long as nothing was asked. [path] as it is sent, with what follows the "?". */
    @Synchronized fun answer(method: String, path: String): String? = asked?.let { a ->
        fun sum(text: String) = MessageDigest.getInstance(a.hash).digest(text.toByteArray()).joinToString("") { "%02x".format(it) }
        fun quoted(text: String) = "\"" + text.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
        val own = ByteArray(8).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
        val nc = "%08x".format(++count)
        val who = sum("$user:${a.realm}:$password").let { if (a.session) sum("$it:${a.nonce}:$own") else it }
        val what = sum("$method:$path")
        buildString {
            append("Digest username=").append(quoted(user)).append(", realm=").append(quoted(a.realm)).append(", nonce=").append(quoted(a.nonce)).append(", uri=").append(quoted(path))
            append(", response=\"").append(sum(if (a.auth) "$who:${a.nonce}:$nc:$own:auth:$what" else "$who:${a.nonce}:$what")).append('"')
            if (a.algorithm != null) append(", algorithm=").append(a.algorithm)
            if (a.opaque != null) append(", opaque=").append(quoted(a.opaque))
            if (a.auth) append(", qop=auth, nc=").append(nc)
            if (a.auth || a.session) append(", cnonce=\"").append(own).append('"')
        }
    }

    private companion object {
        val SCHEME = Regex("(?:^|,)\\s*Digest\\s", RegexOption.IGNORE_CASE)
        val SET = Regex("(\\w+)\\s*=\\s*(\"(?:[^\"\\\\]|\\\\.)*\"|[^\\s,\"]+)")
        val ESCAPED = Regex("\\\\(.)")
    }
}
