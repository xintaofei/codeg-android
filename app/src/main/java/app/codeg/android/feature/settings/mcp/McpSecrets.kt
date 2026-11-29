package app.codeg.android.feature.settings.mcp

import java.net.URLDecoder

/**
 * Which values of an MCP server are secrets, and how a read-only view masks them — the
 * desktop's `src/lib/mcp/secrets.ts`. The engine returns env and headers in clear text (they are
 * in clear text in the agents' files), so hiding them is the page's job (sync plan U6: masked
 * where shown, a tap reveals; the JSON editor is plain, as on the desktop).
 *
 * Secret by NAME: a variable or header whose name contains key, token, secret, password /
 * passwd, credential, auth or cookie, in any case. Or by LOOK: a token whose prefix gives it
 * away (`ghp_`, `sk-`, `xoxb-`, `AKIA…`). In arguments: the value of `--token=…`, the argument
 * after a `--token` flag, the rest of `Authorization: …` / `Bearer …`. In an address: a
 * password before the host, and a query parameter with a secret name.
 */
object McpSecrets {
    /** Every masked value looks the same, so the mask says nothing about the secret. */
    const val MASK = "••••••••"

    private val SECRET_NAME = Regex("key|token|secret|passw(or)?d|credential|auth|cookie", RegexOption.IGNORE_CASE)
    private val TOKEN_VALUE = Regex("^(?:gh[pousr]_|github_pat_|glpat-|sk-|xox[abprs]-|AKIA[0-9A-Z]{12,})")
    private val SECRET_FLAG = Regex("^--?[\\w.-]+$")
    private val NAMED_ARG = Regex("^(--?)?([\\w.-]+)(=|:\\s*)(.*)$", RegexOption.DOT_MATCHES_ALL)
    private val BEARER = Regex("^(bearer|basic|token)\\s+", RegexOption.IGNORE_CASE)

    fun isSecretName(name: String): Boolean = SECRET_NAME.containsMatchIn(name)

    fun looksLikeToken(value: String): Boolean = TOKEN_VALUE.containsMatchIn(value.trim())

    /** A named value (an env variable, a header) shown masked. */
    fun isSecretEntry(name: String, value: String): Boolean = isSecretName(name) || looksLikeToken(value)

    /** The secret part of `args[index]` as `[start, end)`, or null. */
    fun secretArgSpan(args: List<String>, index: Int): IntRange? {
        val arg = args.getOrNull(index)?.takeIf { it.isNotEmpty() } ?: return null
        val previous = if (index > 0) args[index - 1] else null
        if (previous != null && SECRET_FLAG.matches(previous) && isSecretName(previous.trimStart('-'))) return arg.indices
        NAMED_ARG.matchEntire(arg)?.let { m ->
            val value = m.groupValues[4]
            if (isSecretName(m.groupValues[2]) && value.isNotEmpty()) return (arg.length - value.length) until arg.length
        }
        BEARER.find(arg)?.let { m -> if (arg.length > m.value.length) return m.value.length until arg.length }
        if (looksLikeToken(arg)) return arg.indices
        return null
    }

    fun maskArg(args: List<String>, index: Int): String {
        val arg = args.getOrNull(index).orEmpty()
        val span = secretArgSpan(args, index) ?: return arg
        return arg.substring(0, span.first) + MASK
    }

    /** [url] with a password before the host and secret query values masked, otherwise as
     *  written (rebuilt by hand, so nothing it did not touch is re-encoded). */
    fun maskUrl(url: String): String {
        var out = url.replace(Regex("^([a-z][\\w+.-]*://[^:/@]*:)[^@/]*@", RegexOption.IGNORE_CASE), "$1$MASK@")
        if (out == url && !url.contains("://") && looksLikeToken(url)) return MASK
        val query = out.indexOf('?')
        if (query < 0) return out
        val hash = out.indexOf('#', query).let { if (it < 0) out.length else it }
        val pairs = out.substring(query + 1, hash).split("&").joinToString("&") { pair ->
            val eq = pair.indexOf('=')
            if (eq < 0) return@joinToString pair
            val name = decode(pair.substring(0, eq))
            val value = decode(pair.substring(eq + 1))
            if (value.isNotEmpty() && isSecretEntry(name, value)) "${pair.substring(0, eq)}=$MASK" else pair
        }
        out = out.substring(0, query + 1) + pairs + out.substring(hash)
        return out
    }

    fun urlHasSecret(url: String): Boolean = maskUrl(url) != url

    private fun decode(text: String): String =
        runCatching { URLDecoder.decode(text, "UTF-8") }.getOrDefault(text)
}
