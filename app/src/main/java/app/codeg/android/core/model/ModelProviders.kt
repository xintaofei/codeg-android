package app.codeg.android.core.model

import app.codeg.android.core.model.wire.WireEnumSerializer
import app.codeg.android.core.model.wire.WireValue
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/*
 * Model providers in both of the server's shapes, and how an agent binds one.
 *
 * - V1 (server ≤ 0.50.0): one provider per agent type — `{api_url, agent_type, model}`.
 * - V2 (server ≥ 0.50.1): one base URL per message format the provider serves —
 *   `{endpoints:[{protocol, baseUrl}], models, preset_id, bound_agents}`; the agent picks a
 *   format and keeps its own model value on the binding.
 *
 * A list element is V2 when its `endpoints` key is present (even `[]`); both decode into one
 * [ProviderView] so the screens are written once. Mirrors the desktop's
 * `src/lib/provider-binding.ts` and the server's `acp/provider_binding.rs`.
 */

/** A provider's message format (`ProviderProtocol`); an unknown one keeps its raw string. */
@Serializable(with = ProviderProtocol.Serializer::class)
sealed interface ProviderProtocol : WireValue {
    data object AnthropicMessages : ProviderProtocol { override val wire = "anthropic_messages" }
    data object OpenAiChat : ProviderProtocol { override val wire = "openai_chat" }
    data object OpenAiResponses : ProviderProtocol { override val wire = "openai_responses" }
    data object Gemini : ProviderProtocol { override val wire = "gemini" }
    data class Unknown(override val wire: String) : ProviderProtocol

    /** How this format lists its models (`ProviderProtocol::models_protocol`). */
    val modelsProtocol: ProviderModelsProtocol?
        get() = when (this) {
            AnthropicMessages -> ProviderModelsProtocol.ANTHROPIC
            Gemini -> ProviderModelsProtocol.GEMINI
            OpenAiChat, OpenAiResponses -> ProviderModelsProtocol.OPENAI
            is Unknown -> null
        }

    object Serializer : WireEnumSerializer<ProviderProtocol>("ProviderProtocol", ::of)

    companion object {
        val KNOWN: List<ProviderProtocol> = listOf(AnthropicMessages, OpenAiChat, OpenAiResponses, Gemini)

        fun of(raw: String): ProviderProtocol = KNOWN.firstOrNull { it.wire == raw } ?: Unknown(raw)
    }
}

/** One base URL a V2 provider serves a format at (camelCase). */
@Serializable
data class ProviderEndpoint(val protocol: ProviderProtocol, val baseUrl: String = "")

/** One model a V2 provider serves (camelCase; [name] and [contextWindow] may be absent). */
@Serializable
data class ProviderModelEntry(val id: String, val name: String? = null, val contextWindow: Long? = null)

/** An agent bound to a V2 provider, and the format it talks (camelCase; may be null). */
@Serializable
data class ProviderBoundAgent(val agentType: AgentType, val protocol: ProviderProtocol? = null)

/**
 * A `list_model_providers` element as the wire has it, in either shape. Decoded with the
 * camelCase codec ([app.codeg.android.core.network.CodegJson.camel]) — the V2 element nests
 * camelCase objects, which the snake_case codec's naming strategy would rename — so the
 * top-level snake_case keys are spelled out. [endpoints] is null exactly when the key is
 * absent: a V1 element.
 */
@Serializable
data class ModelProviderInfo(
    val id: Int,
    val name: String = "",
    @SerialName("api_key_masked") val apiKeyMasked: String = "",
    // V2
    val endpoints: List<ProviderEndpoint>? = null,
    val models: List<ProviderModelEntry> = emptyList(),
    @SerialName("preset_id") val presetId: String? = null,
    @SerialName("bound_agents") val boundAgents: List<ProviderBoundAgent> = emptyList(),
    // V1
    @SerialName("api_url") val apiUrl: String? = null,
    @SerialName("agent_type") val agentType: AgentType? = null,
    val model: String? = null,
) {
    fun toView(): ProviderView {
        val v2 = endpoints
        if (v2 != null) {
            return ProviderView(
                id = id, name = name, apiKeyMasked = apiKeyMasked, schema = ProviderSchema.V2,
                endpoints = v2, models = models, presetId = presetId, boundAgents = boundAgents,
            )
        }
        val legacy = agentType?.let(ProviderBinding::legacyProtocol)
        return ProviderView(
            id = id, name = name, apiKeyMasked = apiKeyMasked, schema = ProviderSchema.V1,
            // The server's `legacy::endpoints`: one endpoint, in the format the agent type
            // talks; none for an agent type that takes no provider.
            endpoints = if (legacy != null && apiUrl != null) listOf(ProviderEndpoint(legacy, apiUrl)) else emptyList(),
            legacyAgentType = agentType,
            legacyModel = model,
            legacyApiUrl = apiUrl,
        )
    }
}

/** Which of the server's two provider shapes. */
enum class ProviderSchema { V1, V2 }

/** One provider, whichever shape it came in. */
data class ProviderView(
    val id: Int,
    val name: String,
    val apiKeyMasked: String,
    val schema: ProviderSchema,
    val endpoints: List<ProviderEndpoint>,
    val models: List<ProviderModelEntry> = emptyList(),
    val presetId: String? = null,
    val boundAgents: List<ProviderBoundAgent> = emptyList(),
    /** V1: the one agent type it serves. */
    val legacyAgentType: AgentType? = null,
    /** V1: its model value — what the server binds an agent with (V1 has no model on the
     *  binding). */
    val legacyModel: String? = null,
    val legacyApiUrl: String? = null,
) {
    fun endpointUrl(protocol: ProviderProtocol?): String? =
        protocol?.let { p -> endpoints.firstOrNull { it.protocol == p }?.baseUrl }
}

/** The shape a list showed: its first element's (null for an empty list). */
fun List<ProviderView>.sniffedSchema(): ProviderSchema? = firstOrNull()?.schema

/**
 * An agent's provider binding as `acp_update_agent_env` carries it — sent on EVERY write
 * (toggle, rollback, panel saves), because a V2 server takes a missing model or format as
 * "none" and an older one ignores both. All three are null when unbound.
 */
data class ProviderBindingArgs(val providerId: Int?, val protocol: String?, val model: String?) {
    companion object {
        val NONE = ProviderBindingArgs(null, null, null)

        /** Exactly what [agent]'s row stores, passed back unchanged. */
        fun of(agent: AcpAgentInfo): ProviderBindingArgs =
            if (agent.modelProviderId == null) NONE
            else ProviderBindingArgs(agent.modelProviderId, agent.modelProviderProtocol, agent.modelProviderModel)
    }
}

/** The binding rules — `provider_binding.rs` / `provider-binding.ts`. */
object ProviderBinding {
    private val PROTOCOLS: Map<AgentType, List<ProviderProtocol>> = mapOf(
        AgentType.CLAUDE_CODE to listOf(ProviderProtocol.AnthropicMessages),
        AgentType.CODEX to listOf(ProviderProtocol.OpenAiResponses),
        AgentType.GEMINI to listOf(ProviderProtocol.Gemini),
        // Chat Completions first: agy's Gemini format carries a Vertex-style `labels` object
        // most Gemini-compatible gateways reject.
        AgentType.ANTIGRAVITY to listOf(ProviderProtocol.OpenAiChat, ProviderProtocol.Gemini),
        AgentType.DEEPSEEK to listOf(ProviderProtocol.AnthropicMessages),
    )

    /** The formats [agent] can talk to a provider in, most preferred first. */
    fun bindingProtocols(agent: AgentType): List<ProviderProtocol> = PROTOCOLS[agent].orEmpty()

    fun acceptsProvider(agent: AgentType): Boolean = bindingProtocols(agent).isNotEmpty()

    /** The agents that can bind a provider serving [protocol]. */
    fun agentsTalking(protocol: ProviderProtocol): List<AgentType> =
        PROTOCOLS.filterValues { protocol in it }.keys.toList()

    /** The formats [agent] could bind [provider] in, in the agent's order. A V1 provider
     *  serves only the agent type it was made for. */
    fun sharedProtocols(agent: AgentType, provider: ProviderView): List<ProviderProtocol> {
        if (provider.schema == ProviderSchema.V1 && provider.legacyAgentType != agent) return emptyList()
        return bindingProtocols(agent).filter { provider.endpointUrl(it) != null }
    }

    /** The providers [agent] can bind: by the formats they serve (V1: by agent type). */
    fun compatibleProviders(agent: AgentType, providers: List<ProviderView>): List<ProviderView> =
        providers.filter { sharedProtocols(agent, it).isNotEmpty() }

    /** The format a binding talks: the stored one while the agent talks it and the provider
     *  still serves it, else the agent's first one the provider serves. */
    fun effectiveProtocol(agent: AgentType, provider: ProviderView?, stored: String?): ProviderProtocol? {
        provider ?: return null
        val shared = sharedProtocols(agent, provider)
        stored?.let { s -> shared.firstOrNull { it.wire == s }?.let { return it } }
        return shared.firstOrNull()
    }

    /** V1's one endpoint per agent type (`legacy::endpoints`). */
    fun legacyProtocol(agent: AgentType): ProviderProtocol? = when (agent) {
        AgentType.CLAUDE_CODE -> ProviderProtocol.AnthropicMessages
        AgentType.CODEX -> ProviderProtocol.OpenAiResponses
        AgentType.GEMINI -> ProviderProtocol.Gemini
        else -> null
    }

    /** The V1 agent type a format's provider would be (for writing a V2 form as V1). */
    fun legacyAgentFor(protocol: ProviderProtocol): AgentType? = when (protocol) {
        ProviderProtocol.AnthropicMessages -> AgentType.CLAUDE_CODE
        ProviderProtocol.OpenAiResponses -> AgentType.CODEX
        ProviderProtocol.Gemini -> AgentType.GEMINI
        else -> null
    }
}

/**
 * A bound agent's model keys, from its binding's model value — the server's
 * `parse_provider_model`: one entry per key, the value to write or null to delete. These keys
 * are the binding's; a save writes them from the final binding, never from a stale draft.
 */
object BindingModelKeys {
    /** Claude's model JSON key → env key (`CLAUDE_MODEL_KEY_MAP`). */
    val CLAUDE: List<Pair<String, String>> = listOf(
        "main" to "ANTHROPIC_MODEL",
        "reasoning" to "ANTHROPIC_REASONING_MODEL",
        "haiku" to "ANTHROPIC_DEFAULT_HAIKU_MODEL",
        "sonnet" to "ANTHROPIC_DEFAULT_SONNET_MODEL",
        "opus" to "ANTHROPIC_DEFAULT_OPUS_MODEL",
        "fable" to "ANTHROPIC_DEFAULT_FABLE_MODEL",
        "customOption" to "ANTHROPIC_CUSTOM_MODEL_OPTION",
        "customOptionName" to "ANTHROPIC_CUSTOM_MODEL_OPTION_NAME",
        "customOptionDescription" to "ANTHROPIC_CUSTOM_MODEL_OPTION_DESCRIPTION",
    )

    private val tree = Json { isLenient = true }

    fun of(agent: AgentType, raw: String?): Map<String, String?> {
        val value = raw?.trim()?.takeIf { it.isNotEmpty() }
        return when (agent) {
            AgentType.CLAUDE_CODE -> {
                val obj = value?.let { runCatching { tree.parseToJsonElement(it) }.getOrNull() } as? JsonObject
                CLAUDE.associate { (key, env) -> env to obj?.string(key) }
            }
            AgentType.GEMINI -> mapOf("GEMINI_MODEL" to value)
            AgentType.KIMI_CODE -> mapOf("KIMI_MODEL_NAME" to value)
            AgentType.DEEPSEEK -> mapOf("DEEPSEEK_ACP_MODEL" to value)
            AgentType.ANTIGRAVITY -> mapOf("AGY_ACP_DEFAULT_MODEL" to antigravityDefault(value))
            AgentType.CODEX -> mapOf("OPENAI_MODEL" to codexDefaultSlug(value))
            else -> mapOf("OPENAI_MODEL" to value)
        }
    }

    /** Codex's default slug: a plain slug, or a structured config's `default`, else its first
     *  custom (`default_slug_for_env`). */
    fun codexDefaultSlug(raw: String?): String? {
        val value = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val parsed = runCatching { tree.parseToJsonElement(value) }.getOrNull()
        val obj = parsed as? JsonObject ?: return if (parsed is JsonPrimitive && parsed.isString) parsed.contentOrNull else value
        obj.string("default")?.let { return it }
        val list = (obj["customs"] as? JsonArray) ?: (obj["models"] as? JsonArray)
        return (list?.firstOrNull() as? JsonObject)?.string("slug")
    }

    /** Antigravity's default model: a plain string, or the levels JSON's `default`. */
    private fun antigravityDefault(value: String?): String? {
        value ?: return null
        val parsed = runCatching { tree.parseToJsonElement(value) }.getOrNull()
        return if (parsed is JsonObject) parsed.string("default") else value
    }

    private fun JsonObject.string(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
}

/** The Claude model slots this app edits on a binding. */
data class ClaudeSlots(
    val main: String = "",
    val reasoning: String = "",
    val haiku: String = "",
    val sonnet: String = "",
    val opus: String = "",
    val fable: String = "",
) {
    companion object {
        private val tree = Json { isLenient = true }

        /** The slots in a binding's model JSON (blank for anything absent or unreadable). */
        fun of(raw: String?): ClaudeSlots {
            val obj = raw?.let { runCatching { tree.parseToJsonElement(it) }.getOrNull() } as? JsonObject
                ?: return ClaudeSlots()
            fun s(key: String) = (obj[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull.orEmpty()
            return ClaudeSlots(s("main"), s("reasoning"), s("haiku"), s("sonnet"), s("opus"), s("fable"))
        }

        /**
         * Claude's binding model value: [raw]'s JSON object with the six slots written over it
         * — a blank slot removes its key — and every other key kept as it was
         * (`customOption*`, `pickerModels`, anything newer). Null when nothing is left.
         */
        fun merge(raw: String?, slots: ClaudeSlots): String? {
            val base = (raw?.let { runCatching { tree.parseToJsonElement(it) }.getOrNull() } as? JsonObject)
                ?: JsonObject(emptyMap())
            val out = LinkedHashMap<String, JsonElement>(base)
            for ((key, value) in listOf(
                "main" to slots.main, "reasoning" to slots.reasoning, "haiku" to slots.haiku,
                "sonnet" to slots.sonnet, "opus" to slots.opus, "fable" to slots.fable,
            )) {
                val t = value.trim()
                if (t.isEmpty()) out.remove(key) else out[key] = JsonPrimitive(t)
            }
            return if (out.isEmpty()) null else JsonObject(out).toString()
        }
    }
}

/** A provider create in both shapes: the one [CodegClient] sends first is the shape the list
 *  showed; the other (null when the form cannot be said that way) is the 422 retry. */
data class ProviderCreate(val v2: ModelProviderInputV2?, val v1: CreateModelProviderBody?)

/** A provider update in both shapes (see [ProviderCreate]). */
data class ProviderUpdate(val v2: ModelProviderUpdateV2?, val v1: UpdateModelProviderBody?)

/** A provider write that went through: in which shape, and how many running sessions must
 *  reconnect to pick it up (`affectedRunningSessions`, update only). */
data class ProviderWriteResult(val schema: ProviderSchema, val affectedRunningSessions: Int = 0)

/**
 * When a provider write's 422 means "the other shape" (sync plan §6.1): the request was
 * refused while deserializing — before the handler ran, so nothing happened — because a
 * TOP-LEVEL field of the other shape is missing. A V1 body sent to a V2 server lacks
 * `input`; a V2 body sent to a V1 server lacks `name` (create) or `id` (update).
 *
 * axum's rejection text is `Failed to deserialize the JSON body into the target type: <err>`,
 * and the error is prefixed with its path when it is not at the root
 * (`serde_path_to_error`): `input: missing field \`name\`` is a V2 body missing a field
 * INSIDE `input` — a malformed request, not a version mismatch, and never retried.
 */
object ProviderShapeFlip {
    enum class Op { CREATE, UPDATE }

    private const val REJECTION = "Failed to deserialize the JSON body into the target type: "

    fun shouldFlip(sent: ProviderSchema, op: Op, status: Int, body: String?): Boolean {
        if (status != 422 || body == null) return false
        val err = body.trim().substringAfter(REJECTION, missingDelimiterValue = "")
        if (err.isEmpty()) return false
        val field = when (sent) {
            ProviderSchema.V1 -> "input"
            ProviderSchema.V2 -> if (op == Op.CREATE) "name" else "id"
        }
        return err.startsWith("missing field `$field`")
    }
}

/** A provider write was refused for being in the other shape (the server was upgraded or
 *  rolled back while the editor was open) and this edit has no lossless form in that shape:
 *  nothing was written; the editor must be reopened on the shape the server has now. */
class ProviderShapeChangedException(cause: Throwable, val detected: ProviderSchema) :
    IllegalStateException("The server's model provider format changed; reopen the editor", cause)

/** A delete the provider's own `bound_agents` already refuses: these agents are bound to it, and
 *  the server would answer `PROVIDER_IN_USE` — so nothing is sent (sync plan A §5). */
class ProviderInUseException(val agents: List<AgentType>) :
    IllegalStateException("PROVIDER_IN_USE:" + agents.joinToString(", ") { it.displayName })

/** An edit would leave these bound agents no format they can use on the provider: the server
 *  would refuse it (`PROVIDER_ENDPOINT_IN_USE`), so it is said before anything is sent. */
class ProviderEndpointInUseException(val agents: List<AgentType>) :
    IllegalStateException("PROVIDER_ENDPOINT_IN_USE:" + agents.joinToString(", ") { it.displayName })
