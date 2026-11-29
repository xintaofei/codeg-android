package app.codeg.android.feature.settings

import app.codeg.android.core.model.AgentType
import app.codeg.android.core.model.CreateModelProviderBody
import app.codeg.android.core.model.ModelProviderInputV2
import app.codeg.android.core.model.ModelProviderUpdateV2
import app.codeg.android.core.model.ProviderBinding
import app.codeg.android.core.model.ProviderCreate
import app.codeg.android.core.model.ProviderEndpoint
import app.codeg.android.core.model.ProviderModelEntry
import app.codeg.android.core.model.ProviderProtocol
import app.codeg.android.core.model.ProviderUpdate
import app.codeg.android.core.model.ProviderView
import app.codeg.android.core.model.UpdateModelProviderBody

/** A display name for a message format (not translated, as on the desktop). */
fun providerProtocolLabel(protocol: ProviderProtocol): String = when (protocol) {
    ProviderProtocol.AnthropicMessages -> "Anthropic Messages"
    ProviderProtocol.OpenAiChat -> "OpenAI Chat Completions"
    ProviderProtocol.OpenAiResponses -> "OpenAI Responses"
    ProviderProtocol.Gemini -> "Gemini"
    is ProviderProtocol.Unknown -> protocol.wire
}

/** The V1 editor's form (one agent type, one URL, its model). */
data class ProviderFormV1(
    val name: String,
    val apiUrl: String,
    /** Blank on an edit keeps the stored key. */
    val apiKey: String,
    val agentType: AgentType,
    val model: String?,
)

/** The V2 editor's form. [endpoints] may hold a format this build does not know: it is
 *  carried as it came, never edited. */
data class ProviderFormV2(
    val name: String,
    /** Blank on an edit keeps the stored key. */
    val apiKey: String,
    val endpoints: List<ProviderEndpoint>,
    val modelIds: List<String>,
)

/** Why a V2 form cannot be saved yet (the server's rules, checked first to spare a 400). */
enum class ProviderFormProblem { NAME_REQUIRED, API_KEY_REQUIRED, ENDPOINT_REQUIRED, ENDPOINT_URL_INVALID }

/**
 * Builds the bodies a provider save sends, in both shapes (the V1 bodies exactly as before),
 * and checks a V2 form against the server's rules (`commands/model_provider.rs`).
 */
object ProviderForms {
    /** The rows that count: a known or unknown format with a URL typed. */
    fun cleanEndpoints(endpoints: List<ProviderEndpoint>): List<ProviderEndpoint> =
        endpoints.map { it.copy(baseUrl = it.baseUrl.trim()) }.filter { it.baseUrl.isNotEmpty() }

    /** Model ids trimmed, blank ones dropped, duplicates removed (first kept). */
    fun cleanModels(ids: List<String>): List<String> = ids.map { it.trim() }.filter { it.isNotEmpty() }.distinct()

    /** `http(s)://` with a host, and no query, fragment or credentials. */
    fun isValidBaseUrl(url: String): Boolean {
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

    fun problem(form: ProviderFormV2, creating: Boolean): ProviderFormProblem? {
        if (form.name.isBlank()) return ProviderFormProblem.NAME_REQUIRED
        if (creating && form.apiKey.isBlank()) return ProviderFormProblem.API_KEY_REQUIRED
        val endpoints = cleanEndpoints(form.endpoints)
        if (endpoints.isEmpty()) return ProviderFormProblem.ENDPOINT_REQUIRED
        if (endpoints.any { !isValidBaseUrl(it.baseUrl) }) return ProviderFormProblem.ENDPOINT_URL_INVALID
        return null
    }

    // --- create ----------------------------------------------------------------------

    fun create(form: ProviderFormV2): ProviderCreate {
        val endpoints = cleanEndpoints(form.endpoints)
        val v2 = ModelProviderInputV2(
            name = form.name.trim(),
            apiKey = form.apiKey,
            endpoints = endpoints,
            models = cleanModels(form.modelIds).map { ProviderModelEntry(it) },
        )
        // The same provider as a V1 server would have it, for a 422 retry: only when one of
        // its formats is one a V1 agent type talks.
        val legacy = endpoints.firstNotNullOfOrNull { e -> ProviderBinding.legacyAgentFor(e.protocol)?.let { it to e.baseUrl } }
        val v1 = legacy?.let { (agent, url) -> CreateModelProviderBody(form.name.trim(), url, form.apiKey, agent, null) }
        return ProviderCreate(v2, v1)
    }

    fun create(form: ProviderFormV1): ProviderCreate {
        val v1 = CreateModelProviderBody(form.name.trim(), form.apiUrl.trim(), form.apiKey, form.agentType, form.model?.trim()?.ifEmpty { null })
        val v2 = ProviderBinding.legacyProtocol(form.agentType)?.let { protocol ->
            ModelProviderInputV2(form.name.trim(), form.apiKey, listOf(ProviderEndpoint(protocol, form.apiUrl.trim())))
        }
        return ProviderCreate(v2, v1)
    }

    // --- update ----------------------------------------------------------------------

    /**
     * An edit of [existing] as V2: only what changed. A blank key is not sent (kept) — never
     * the masked key or `""`, which would really clear it and cascade to bound agents. An
     * unchanged `endpoints`/`models` is not sent, so the server keeps what it knows about
     * them (a format this build cannot name, a model's context window).
     */
    fun update(existing: ProviderView, form: ProviderFormV2): ProviderUpdate {
        val endpoints = cleanEndpoints(form.endpoints)
        val models = cleanModels(form.modelIds)
        val name = form.name.trim()
        val v2 = ModelProviderUpdateV2(
            id = existing.id,
            name = name.takeIf { it != existing.name },
            apiKey = form.apiKey.ifEmpty { null },
            endpoints = endpoints.takeIf { it != existing.endpoints },
            models = models.takeIf { it != existing.models.map { m -> m.id } }?.map { id ->
                // A kept model keeps the metadata the server holds for it.
                existing.models.firstOrNull { it.id == id } ?: ProviderModelEntry(id)
            },
        )
        val legacy = endpoints.firstNotNullOfOrNull { e -> e.baseUrl.takeIf { ProviderBinding.legacyAgentFor(e.protocol) != null } }
        val v1 = UpdateModelProviderBody(existing.id, name = name, apiUrl = legacy, apiKey = form.apiKey.ifEmpty { null })
        return ProviderUpdate(v2, v1)
    }

    /** An edit as V1, the body exactly as the V1 editor always sent it. */
    fun update(existing: ProviderView, form: ProviderFormV1): ProviderUpdate {
        val v1 = UpdateModelProviderBody(
            existing.id,
            name = form.name.trim(),
            apiUrl = form.apiUrl.trim(),
            apiKey = form.apiKey.ifEmpty { null },
            agentType = form.agentType,
            model = form.model?.trim(),
        )
        val v2 = ModelProviderUpdateV2(
            id = existing.id,
            name = form.name.trim(),
            apiKey = form.apiKey.ifEmpty { null },
            endpoints = ProviderBinding.legacyProtocol(form.agentType)?.let { listOf(ProviderEndpoint(it, form.apiUrl.trim())) },
        )
        return ProviderUpdate(v2, v1)
    }
}
