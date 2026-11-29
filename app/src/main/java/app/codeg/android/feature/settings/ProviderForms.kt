package app.codeg.android.feature.settings

import app.codeg.android.core.data.CapabilityState
import app.codeg.android.core.data.Capabilities
import app.codeg.android.core.data.ConnectionIdentity
import app.codeg.android.core.data.ServerFeature
import app.codeg.android.core.data.ServerVersion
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
import app.codeg.android.core.model.ProviderSchema
import app.codeg.android.core.model.ProviderShapeChangedException
import app.codeg.android.core.model.ProviderWriteResult
import app.codeg.android.core.model.sniffedSchema
import app.codeg.android.core.network.CodegClient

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
        // The same provider as a V1 server would have it, for a 422 retry — only when nothing
        // is lost saying it that way: one endpoint, in a format a V1 agent type talks, and no
        // model list (V1 has none).
        val only = endpoints.singleOrNull()
        val agent = only?.let { ProviderBinding.legacyAgentFor(it.protocol) }
        val v1 = if (only != null && agent != null && v2.models.isEmpty()) {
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
                // A kept model keeps the metadata the server holds for it.
                existing.models.firstOrNull { it.id == id } ?: ProviderModelEntry(id)
            },
        )
        // The other shape only for an edit it can say without loss — what did not change is
        // left out, never restated from this form. An edit of the endpoints or the models has
        // no lossless V1 form: no retry (the user reopens the editor on the shape the server
        // now has).
        val v1 = if (v2.endpoints == null && v2.models == null) {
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

/**
 * The shape provider writes go in, and the writes themselves: the list's shape when it shows
 * one, else what the last write learned (a write that went through, or a 422 showing the
 * server has the other shape), else the version's — so after a rollback to an empty V1
 * server the next editor opens as V1 instead of failing the same way again.
 *
 * Every list and write takes a [Ticket] — the connection and the confirmed version — when it
 * starts, and its result teaches a shape only while both are still the same: a slow answer
 * from the server selected before, or from before a same-address upgrade, says nothing about
 * the server there now. What was learned is forgotten when either changes.
 */
class ProviderWrites(private val capabilities: () -> Capabilities) {
    /** What a provider read or write was started against. */
    data class Ticket(val identity: ConnectionIdentity?, val version: ServerVersion?)

    private var learnedFor: Ticket? = null
    private var learned: ProviderSchema? = null

    /** The ticket for a read or write starting now. */
    fun ticket(): Ticket = capabilities().let { Ticket(it.identity, it.version) }

    /** Whether a result started on [ticket] is about the server there now. */
    fun isCurrent(ticket: Ticket): Boolean = ticket == ticket()

    /** The shape learned for the server there now (null: nothing yet). */
    val schema: ProviderSchema?
        get() = learned.takeIf { learnedFor == ticket() }

    private fun learn(ticket: Ticket, shape: ProviderSchema?) {
        if (!isCurrent(ticket)) return
        if (learnedFor != ticket) learned = null
        learnedFor = ticket
        if (shape != null) learned = shape
    }

    /** A list read on [ticket]: its shape, when it shows one (an empty list says nothing). */
    fun adopt(list: List<ProviderView>, ticket: Ticket) = learn(ticket, list.sniffedSchema())

    fun writeSchema(): ProviderSchema = schema
        ?: if (capabilities().state(ServerFeature.MODEL_PROVIDER_V2) == CapabilityState.SUPPORTED) ProviderSchema.V2
        else ProviderSchema.V1

    suspend fun create(c: CodegClient, write: ProviderCreate): ProviderWriteResult =
        learning { c.createModelProvider(write, writeSchema()) }

    suspend fun update(c: CodegClient, write: ProviderUpdate): ProviderWriteResult =
        learning { c.updateModelProvider(write, writeSchema()) }

    private suspend fun learning(send: suspend () -> ProviderWriteResult): ProviderWriteResult {
        val ticket = ticket()
        return try {
            send().also { learn(ticket, it.schema) }
        } catch (e: ProviderShapeChangedException) {
            learn(ticket, e.detected)
            throw e
        }
    }
}

/**
 * One open provider editor: the provider (null for a new one) and the shape it edits in,
 * fixed when it opened. Whatever the page learns meanwhile — a 422 showing the server has the
 * other shape — the open editor keeps its draft and shows why the save failed; the learned
 * shape is for the next editor opened.
 */
data class ProviderEditorSession(val provider: ProviderView?, val schema: ProviderSchema) {
    companion object {
        fun open(existing: ProviderView?, writes: ProviderWrites): ProviderEditorSession =
            ProviderEditorSession(existing, existing?.schema ?: writes.writeSchema())
    }
}
