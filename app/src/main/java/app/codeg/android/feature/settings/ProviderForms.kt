package app.codeg.android.feature.settings

import app.codeg.android.core.model.AgentType
import app.codeg.android.core.model.ClaudeSlots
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
    /** The template picked in the editor ([app.codeg.android.core.model.ProviderPresets]); null
     *  when the form says nothing about it — a create then has none and an edit keeps it. */
    val preset: PresetChoice? = null,
    /** What a model list fetched in the editor said about each model (name, context window),
     *  carried onto the ids the save adds. */
    val knownModels: List<ProviderModelEntry> = emptyList(),
)

/** A template choice: [presetId] null is "Custom" (none). */
data class PresetChoice(val presetId: String?)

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

    /**
     * The bound agents an edit of [existing] to [endpoints] would leave without any format they
     * can talk on it (`ab8582659`): only agents left with NONE — moving to another format the
     * agent talks is allowed, and the server migrates the binding. An agent whose formats this
     * build does not know is not judged here (the server still is).
     */
    fun agentsLosingEveryFormat(existing: ProviderView, endpoints: List<ProviderEndpoint>): List<AgentType> {
        val served = cleanEndpoints(endpoints).map { it.protocol }.toSet()
        return existing.boundAgents.map { it.agentType }.distinct().filter { agent ->
            val talks = ProviderBinding.bindingProtocols(agent)
            talks.isNotEmpty() && talks.none { it in served }
        }
    }

    /**
     * A base URL's parts as compared for [savedKeyFits], read by hand (no `URI`, no IDN): the
     * scheme in any case; the host in any case when ASCII, else exactly as written — no IDN
     * folding, which would make `faß.example` equal `fass.example`, two hosts to the server;
     * the user info and port as written; the path with trailing slashes dropped from the PATH
     * only; the path, query and fragment otherwise compared code unit by code unit, with no
     * normalization. Null when it is no `scheme://host` URL.
     */
    private fun comparableUrl(url: String): List<String?>? {
        val u = url.trim()
        val schemeEnd = u.indexOf("://").takeIf { it > 0 } ?: return null
        val scheme = u.substring(0, schemeEnd).lowercase()
        val start = schemeEnd + 3
        // As the server's URL parser (WHATWG) reads http(s): a backslash ends the host too, so
        // `https://gw.example\TeamA/v1` is host `gw.example`, never `gw.example\TeamA`.
        val authorityEnd = u.indexOfAny(charArrayOf('/', '\\', '?', '#'), start).let { if (it < 0) u.length else it }
        val authority = u.substring(start, authorityEnd)
        val at = authority.lastIndexOf('@')
        val userInfo = if (at >= 0) authority.substring(0, at) else null
        val hostPort = authority.substring(at + 1)
        val (host, port) = when {
            hostPort.startsWith("[") -> {
                val close = hostPort.indexOf(']').takeIf { it > 0 } ?: return null
                hostPort.substring(0, close + 1) to hostPort.substring(close + 1).removePrefix(":").ifEmpty { null }
            }
            else -> {
                val colon = hostPort.lastIndexOf(':')
                if (colon >= 0) hostPort.substring(0, colon) to hostPort.substring(colon + 1).ifEmpty { null }
                else hostPort to null
            }
        }
        if (host.isEmpty()) return null
        val comparableHost = if (host.all { it.code < 128 }) host.lowercase() else host
        val rest = u.substring(authorityEnd)
        val hash = rest.indexOf('#')
        val beforeHash = if (hash >= 0) rest.substring(0, hash) else rest
        val fragment = if (hash >= 0) rest.substring(hash + 1) else null
        val q = beforeHash.indexOf('?')
        val path = (if (q >= 0) beforeHash.substring(0, q) else beforeHash).trimEnd('/')
        val query = if (q >= 0) beforeHash.substring(q + 1) else null
        return listOf(scheme, userInfo, comparableHost, port, path, query, fragment)
    }

    /**
     * Whether [existing]'s SAVED key may list models at [baseUrl]: only at a URL the provider is
     * saved with. Anywhere else (a template picked over it, a URL typed in) the stored key would
     * be sent to whoever serves that URL — the server resolves `kind: provider` to the saved key
     * whatever the URL — so a key has to be typed for it.
     */
    fun savedKeyFits(existing: ProviderView, baseUrl: String): Boolean {
        val saved = existing.endpoints.map { it.baseUrl } + listOfNotNull(existing.legacyApiUrl)
        val typed = baseUrl.trim()
        if (typed.isEmpty()) return false
        // The saved URL itself, unchanged, always fits — whatever a parser makes of it.
        if (saved.any { it.trim() == typed }) return true
        val wanted = comparableUrl(typed) ?: return false
        return saved.any { comparableUrl(it) == wanted }
    }

    /** A V1 provider's model value with [id] picked from a fetched list: Claude's slot JSON
     *  gets it as its main model (its other slots kept), every other agent type just the id. */
    fun legacyModelPicking(agent: AgentType, current: String, id: String): String = when {
        agent == AgentType.CLAUDE_CODE -> ClaudeSlots.merge(current.ifBlank { null }, ClaudeSlots.of(current).copy(main = id)) ?: id
        // A structured Codex model list (`customs` / `catalog`) is the desktop's to edit (U2):
        // a pick never replaces it with a slug, which would drop the list and cascade.
        agent == AgentType.CODEX && legacyModelIsStructured(agent, current) -> current
        else -> id
    }

    /** Whether a V1 provider's model value is one the mobile picker leaves alone. */
    fun legacyModelIsStructured(agent: AgentType, current: String): Boolean =
        agent == AgentType.CODEX && isStructuredCodexModel(current)

    /** A model id with what is known of it: the provider's stored entry first, else what a
     *  fetch in the editor said, else the bare id. */
    private fun entryOf(id: String, stored: List<ProviderModelEntry>, fetched: List<ProviderModelEntry>): ProviderModelEntry =
        stored.firstOrNull { it.id == id } ?: fetched.firstOrNull { it.id == id } ?: ProviderModelEntry(id)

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
            models = cleanModels(form.modelIds).map { entryOf(it, emptyList(), form.knownModels) },
            presetId = form.preset?.presetId?.takeIf { it.isNotEmpty() },
        )
        // The same provider as a V1 server would have it, for a 422 retry — only when nothing
        // is lost saying it that way: one endpoint, in a format a V1 agent type talks, no model
        // list and no template (V1 has neither).
        val only = endpoints.singleOrNull()
        val agent = only?.let { ProviderBinding.legacyAgentFor(it.protocol) }
        val v1 = if (only != null && agent != null && v2.models.isEmpty() && v2.presetId == null) {
            CreateModelProviderBody(form.name.trim(), only.baseUrl, form.apiKey, agent, null)
        } else {
            null
        }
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
                // A kept model keeps the metadata the server holds for it; an added one takes
                // what a fetch said about it.
                entryOf(id, existing.models, form.knownModels)
            },
            // Only a changed template is sent; `""` clears it.
            presetId = form.preset?.presetId.orEmpty().takeIf { form.preset != null && it != existing.presetId.orEmpty() },
        )
        // The other shape only for an edit it can say without loss — what did not change is
        // left out, never restated from this form. An edit of the endpoints, the models or the
        // template has no lossless V1 form: no retry (the user reopens the editor on the shape
        // the server now has).
        val v1 = if (v2.endpoints == null && v2.models == null && v2.presetId == null) {
            UpdateModelProviderBody(existing.id, name = v2.name, apiKey = v2.apiKey)
        } else {
            null
        }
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
        // The V2 retry (the server was upgraded while the editor was open) says only what
        // changed: a V2 update replaces `endpoints` wholesale, so restating this form's one URL
        // would drop every endpoint the provider has gained since. An edit of the URL, the agent
        // type or the model has no lossless V2 form: no retry — the user reopens the editor.
        val urlChanged = form.apiUrl.trim() != existing.legacyApiUrl.orEmpty()
        val agentChanged = form.agentType != existing.legacyAgentType
        val modelChanged = form.model?.trim().orEmpty() != existing.legacyModel.orEmpty()
        val v2 = if (urlChanged || agentChanged || modelChanged) {
            null
        } else {
            ModelProviderUpdateV2(
                id = existing.id,
                name = form.name.trim().takeIf { it != existing.name },
                apiKey = form.apiKey.ifEmpty { null },
            )
        }
        return ProviderUpdate(v2, v1)
    }
}
