package app.codeg.android.core.model

import app.codeg.android.core.data.ServerVersion
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/*
 * DeepSeek Harness (through `deepseek-acp`): its endpoint and key (per-agent env), a
 * model-provider binding in Anthropic Messages, and the pi-ai provider routes the bridge reads
 * from its own `$DSH_HOME/deepseek-acp/settings.yaml` (server ≥ 0.47.0, deepseek-acp ≥ 0.10.0).
 * Ported from the desktop's `deepseek-config-panel.tsx` and `deepseek-provider-routes-editor.tsx`.
 */
object DeepSeekConfig {
    const val API_KEY = "DEEPSEEK_API_KEY"
    /** The endpoint override; empty is the adapter's own default. */
    const val BASE_URL = "DEEPSEEK_BASE_URL"
    /** The provider ROUTE id. An older panel bound its base-URL field here, so a row may hold a
     *  URL in it — never a valid route id, and one that breaks every session. */
    const val PROVIDER = "DEEPSEEK_ACP_PROVIDER"
    /** The launch default model: the raw env's. A binding carries it as its model. */
    const val MODEL = "DEEPSEEK_ACP_MODEL"

    /** The format deepseek-acp talks a bound provider in. */
    val PROTOCOL: ProviderProtocol = ProviderProtocol.AnthropicMessages

    /** deepseek-acp ≥ 0.10.0's default endpoint (Anthropic Messages). */
    const val DEFAULT_BASE_URL = "https://api.deepseek.com/anthropic"

    /** deepseek-acp ≤ 0.9.x's (OpenAI Chat Completions). */
    const val LEGACY_BASE_URL = "https://api.deepseek.com"

    /** The release that moved to Anthropic Messages and reads `llm-pi-ai` provider routes. */
    val ROUTES_SINCE = ServerVersion(0, 10, 0)

    /** The agent's version as the desktop judges it: installed, else the registry's. */
    fun agentVersion(agent: AcpAgentInfo): String? = agent.installedVersion ?: agent.registryVersion

    /** Whether the deepseek-acp [version] reads provider routes: 0.10.0 on, or a version that
     *  cannot be read (taken for the pinned release). */
    fun readsProviderRoutes(version: String?): Boolean {
        val v = ServerVersion.parse(version) ?: return true
        return v >= ROUTES_SINCE
    }

    /** For a write that must not reach an adapter that ignores it: [version] is known and is
     *  0.10.0 or later (an unreadable or missing one does not count). */
    fun positivelyReadsRoutes(version: String?): Boolean = ServerVersion.parse(version)?.let { it >= ROUTES_SINCE } == true

    /** The endpoint placeholder for [version]: its default endpoint. */
    fun defaultBaseUrl(version: String?): String =
        if (readsProviderRoutes(version)) DEFAULT_BASE_URL else LEGACY_BASE_URL

    /**
     * The env to persist from a typed key and endpoint (`buildDeepSeekEnv`): an empty field
     * DELETES its key; the endpoint loses its trailing slashes; a `DEEPSEEK_ACP_PROVIDER`
     * holding a URL is dropped; everything else — `DEEPSEEK_ACP_MODEL` included — is kept.
     */
    fun buildEnv(prev: Map<String, String>, apiKey: String, baseUrl: String): Map<String, String> {
        val env = dropLegacyProvider(prev)
        fun setOrDelete(key: String, value: String) {
            val t = value.trim()
            if (t.isNotEmpty()) env[key] = t else env.remove(key)
        }
        setOrDelete(API_KEY, apiKey)
        setOrDelete(BASE_URL, baseUrl.trim().trimEnd('/'))
        return env
    }

    /**
     * The phone's save of a typed key and endpoint over the row as it is NOW ([latest]): a field
     * left as it opened ([baselineKey] / [baselineUrl]) keeps the latest row's value as it is,
     * unless [replaceBoth] — an unbind, whose stored key and endpoint are the provider's copies
     * and must never stay as the agent's own (a provider key sent to the default endpoint).
     */
    fun envForSave(
        latest: Map<String, String>,
        baselineKey: String,
        baselineUrl: String,
        apiKey: String,
        baseUrl: String,
        replaceBoth: Boolean,
    ): Map<String, String> {
        val out = LinkedHashMap(buildEnv(latest, apiKey, baseUrl))
        fun restore(key: String) {
            val stored = latest[key]
            if (stored == null) out.remove(key) else out[key] = stored
        }
        if (!replaceBoth && apiKey == baselineKey) restore(API_KEY)
        if (!replaceBoth && baseUrl == baselineUrl) restore(BASE_URL)
        return out
    }

    /**
     * The phone's bound save. The phone never holds the provider's key, and the launch writes
     * the bound provider's endpoint and key over these two (`apply_model_provider_env`), so they
     * are kept while the binding names the same provider ([keepStored]) and deleted when it
     * moved — including the agent's own key on a first bind: the launch leaves it in place for
     * a keyless provider, and it would go to that provider's endpoint.
     */
    fun boundEnv(prev: Map<String, String>, keepStored: Boolean): Map<String, String> {
        val env = dropLegacyProvider(prev)
        if (!keepStored) {
            env.remove(API_KEY)
            env.remove(BASE_URL)
        }
        return env
    }

    private fun dropLegacyProvider(prev: Map<String, String>): LinkedHashMap<String, String> {
        val env = LinkedHashMap(prev)
        val legacy = env[PROVIDER]?.trim().orEmpty()
        if (legacy.startsWith("http://", ignoreCase = true) || legacy.startsWith("https://", ignoreCase = true)) env.remove(PROVIDER)
        return env
    }

    /** An endpoint the adapter can build a request from: empty (the default), or a full
     *  http(s) URL with a host and no query, fragment or credentials — it appends its path to
     *  the text, so `?` or `#` would not travel as one. */
    fun isValidBaseUrl(value: String): Boolean {
        val t = value.trim()
        return t.isEmpty() || isHttpUrl(t)
    }

    /** `http(s)://` with a host, and no query, fragment or credentials (the same reading as the
     *  provider editor's `ProviderForms.isValidBaseUrl`). */
    internal fun isHttpUrl(url: String): Boolean {
        val u = url.trim()
        val rest = when {
            u.startsWith("https://", ignoreCase = true) -> u.substring(8)
            u.startsWith("http://", ignoreCase = true) -> u.substring(7)
            else -> return false
        }
        if ('?' in u || '#' in u) return false
        val authority = rest.substringBefore('/')
        return authority.isNotEmpty() && '@' !in authority && !authority.startsWith(':')
    }
}

// region Provider routes (`commands/deepseek_settings.rs`; camelCase, `baseURL`)

/** One `llm-pi-ai` provider route. Only the fields the panel edits; the server keeps everything
 *  else a route carries (`models`, `compat`, …) from the document it writes over. */
@Serializable
data class DeepSeekProviderRoute(
    val id: String,
    val displayName: String? = null,
    val apiKeyEnv: String? = null,
    /** One of [DeepSeekRoutes.APIS]; absent takes the catalog's. Kept raw. */
    val api: String? = null,
    @SerialName("baseURL") val baseUrl: String? = null,
)

/** `acp_load_deepseek_provider_routes`. [error]: the document cannot be edited from here (the
 *  block is read-only); [invalid]: the agent refuses the stored routes (editable, warned). */
@Serializable
data class DeepSeekProviderRoutes(
    val path: String = "",
    val exists: Boolean = false,
    val configured: Boolean = false,
    /** The document the routes came from — the bridge's own, or a legacy one it imports. */
    val source: String? = null,
    val routes: List<DeepSeekProviderRoute> = emptyList(),
    val error: String? = null,
    val invalid: String? = null,
)

/** Why a routes draft cannot be saved: the first problem, with its row. */
sealed interface DeepSeekRouteIssue {
    val index: Int

    data class MissingId(override val index: Int) : DeepSeekRouteIssue
    data class DuplicateId(override val index: Int, val id: String) : DeepSeekRouteIssue
    data class BadApiKeyEnv(override val index: Int, val id: String) : DeepSeekRouteIssue
    data class BadApi(override val index: Int, val id: String) : DeepSeekRouteIssue
    data class BadBaseUrl(override val index: Int, val id: String) : DeepSeekRouteIssue
}

object DeepSeekRoutes {
    /** The protocols `@deepseek-ai/dsh-llm-pi-ai` accepts, in its order. */
    val APIS = listOf("openai-completions", "openai-responses", "anthropic-messages", "google-generative-ai")

    private val CREDENTIAL_REF = Regex("^[A-Za-z_][A-Za-z0-9_]*$")

    /** pi-ai's own rules (the server checks again): a non-empty unique id, an env-var-name key
     *  reference, a known protocol, a usable endpoint. */
    fun validate(routes: List<DeepSeekProviderRoute>): DeepSeekRouteIssue? {
        val seen = HashSet<String>()
        for ((index, route) in routes.withIndex()) {
            val id = route.id.trim()
            if (id.isEmpty()) return DeepSeekRouteIssue.MissingId(index)
            if (!seen.add(id)) return DeepSeekRouteIssue.DuplicateId(index, id)
            val env = route.apiKeyEnv?.trim()
            if (!env.isNullOrEmpty() && !CREDENTIAL_REF.matches(env)) return DeepSeekRouteIssue.BadApiKeyEnv(index, id)
            if (!route.api.isNullOrEmpty() && route.api !in APIS) return DeepSeekRouteIssue.BadApi(index, id)
            val url = route.baseUrl?.trim()
            if (!url.isNullOrEmpty() && !DeepSeekConfig.isHttpUrl(url)) return DeepSeekRouteIssue.BadBaseUrl(index, id)
        }
        return null
    }

    /** Blank optional fields dropped, so the document carries only what was chosen. */
    fun prune(route: DeepSeekProviderRoute): DeepSeekProviderRoute = DeepSeekProviderRoute(
        id = route.id.trim(),
        displayName = route.displayName?.trim()?.ifEmpty { null },
        apiKeyEnv = route.apiKeyEnv?.trim()?.ifEmpty { null },
        api = route.api?.ifEmpty { null },
        baseUrl = route.baseUrl?.trim()?.ifEmpty { null },
    )

    /** Whether two reads of the routes document say the same (where it is, and its routes). */
    fun sameDocument(a: DeepSeekProviderRoutes, b: DeepSeekProviderRoutes): Boolean =
        a.error == null && b.error == null && a.path == b.path && a.source == b.source && same(a.routes, b.routes)

    /** Whether [draft] says what [stored] does (pruned). */
    fun same(draft: List<DeepSeekProviderRoute>, stored: List<DeepSeekProviderRoute>): Boolean =
        draft.size == stored.size && draft.zip(stored).all { (d, s) -> prune(d) == prune(s) }

    /** pi-ai's fallback env var for a curated provider (`piProviderEnvName`), the key
     *  reference's placeholder. */
    fun providerEnvName(id: String): String? = PROVIDER_ENV[id.trim()]

    /** The provider choices: the curated ones, then any id a route already has (a hand-declared
     *  gateway stays selectable rather than being rewritten). */
    fun choices(draft: List<DeepSeekProviderRoute>): List<Pair<String, String>> {
        val extra = draft.map { it.id.trim() }.filter { id -> id.isNotEmpty() && piBuiltinProviders.none { it.first == id } }.distinct()
        return piBuiltinProviders + extra.map { it to it }
    }

    /** The provider "Add" appends: the first curated one no route uses yet. */
    fun addable(draft: List<DeepSeekProviderRoute>): String? {
        val used = draft.map { it.id.trim() }.toSet()
        return piBuiltinProviders.firstOrNull { it.first !in used }?.first
    }

    private val PROVIDER_ENV: Map<String, String> = mapOf(
        "anthropic" to "ANTHROPIC_API_KEY", "openai" to "OPENAI_API_KEY", "google" to "GEMINI_API_KEY",
        "openrouter" to "OPENROUTER_API_KEY", "vercel-ai-gateway" to "AI_GATEWAY_API_KEY", "xai" to "XAI_API_KEY",
        "deepseek" to "DEEPSEEK_API_KEY", "groq" to "GROQ_API_KEY", "cerebras" to "CEREBRAS_API_KEY",
        "mistral" to "MISTRAL_API_KEY", "nvidia" to "NVIDIA_API_KEY", "together" to "TOGETHER_API_KEY",
        "fireworks" to "FIREWORKS_API_KEY", "huggingface" to "HF_TOKEN", "kimi-coding" to "KIMI_API_KEY",
        "moonshotai" to "MOONSHOT_API_KEY", "moonshotai-cn" to "MOONSHOT_API_KEY", "zai" to "ZAI_API_KEY",
        "zai-coding-cn" to "ZAI_CODING_CN_API_KEY", "minimax" to "MINIMAX_API_KEY", "minimax-cn" to "MINIMAX_CN_API_KEY",
        "ant-ling" to "ANT_LING_API_KEY", "xiaomi" to "XIAOMI_API_KEY", "xiaomi-token-plan-cn" to "XIAOMI_TOKEN_PLAN_CN_API_KEY",
        "xiaomi-token-plan-ams" to "XIAOMI_TOKEN_PLAN_AMS_API_KEY", "xiaomi-token-plan-sgp" to "XIAOMI_TOKEN_PLAN_SGP_API_KEY",
        "opencode" to "OPENCODE_API_KEY", "opencode-go" to "OPENCODE_API_KEY",
    )
}

// endregion
