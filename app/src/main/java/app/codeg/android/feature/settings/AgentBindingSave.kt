package app.codeg.android.feature.settings

import app.codeg.android.core.model.AcpAgentInfo
import app.codeg.android.core.model.AgentDraft
import app.codeg.android.core.model.AgentType
import app.codeg.android.core.model.BindingModelKeys
import app.codeg.android.core.model.ClaudeSlots
import app.codeg.android.core.model.JsonConfig
import app.codeg.android.core.model.ProviderBinding
import app.codeg.android.core.model.ProviderBindingArgs
import app.codeg.android.core.model.ProviderSchema
import app.codeg.android.core.model.ProviderView
import app.codeg.android.core.network.CodegClient
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/*
 * The provider binding on agent writes (sync plan §3.6, appendix A §3.3).
 *
 * A V2 server (≥ 0.50.1) overwrites the binding's three columns on every
 * `acp_update_agent_env`, so every write carries the full binding — and the binding of the
 * row as it is NOW: the phone's copy may be minutes old and the desktop may just have bound
 * another model. A toggle, a rollback and a self-contained panel send the freshly re-read
 * row's binding verbatim; a detail save keeps it unless the user changed the binding there,
 * and asks before overwriting one that changed elsewhere meanwhile.
 */

/** The agent's row as it is now, re-read right before a write. */
internal suspend fun CodegClient.latestRow(agentType: AgentType): AcpAgentInfo =
    acpListAgents().firstOrNull { it.agentType == agentType }
        ?: throw IllegalStateException("Agent not found")

/**
 * An enable toggle: re-read the row, then write its env and binding back exactly as they are
 * now, with only [enabled] changed. Returns the row it wrote from.
 */
internal suspend fun CodegClient.writeToggle(agentType: AgentType, enabled: Boolean): AcpAgentInfo {
    val latest = latestRow(agentType)
    acpUpdateAgentEnv(agentType, enabled, latest.env, ProviderBindingArgs.of(latest))
    return latest
}

/** The schema the providers of a detail panel are in: what the list showed, else what the
 *  row says (a V2 row stores a format), else unknown. */
internal fun detailSchema(providers: List<ProviderView>, row: AcpAgentInfo): ProviderSchema? =
    providers.firstOrNull()?.schema
        ?: if (row.modelProviderProtocol != null || row.modelProviderModel != null) ProviderSchema.V2 else null

/**
 * The binding's model value the draft asks for (appendix A §4.3). V1 has none (the server
 * takes the provider row's model); on V2:
 * - Claude: the stored JSON with the edited slots written over it, other keys kept;
 * - Gemini: the model field;
 * - Codex: a structured list as stored; an empty or plain-slug one, the slug typed here;
 * - everyone else (Antigravity's levels, DeepSeek): as stored.
 */
internal fun bindingModel(agentType: AgentType, draft: AgentDraft, schema: ProviderSchema?): String? {
    if (schema != ProviderSchema.V2) return null
    return when (agentType) {
        AgentType.CLAUDE_CODE -> ClaudeSlots.merge(
            draft.bindingModelRaw,
            ClaudeSlots(
                main = draft.claudeMainModel,
                reasoning = draft.claudeReasoningModel,
                haiku = draft.claudeDefaultHaikuModel,
                sonnet = draft.claudeDefaultSonnetModel,
                opus = draft.claudeDefaultOpusModel,
                fable = draft.claudeDefaultFableModel,
            ),
        )
        AgentType.GEMINI -> draft.model.trim().ifEmpty { null }
        // A structured model list (customs / catalog) is edited on the desktop and passed back
        // verbatim; an empty or plain-slug binding takes the slug typed here.
        AgentType.CODEX ->
            if (isStructuredCodexModel(draft.bindingModelRaw)) draft.bindingModelRaw
            else draft.model.trim().ifEmpty { null }
        else -> draft.bindingModelRaw
    }
}

/** A Codex binding model that is a JSON object (`customs` / `catalog` / `default`), as
 *  opposed to a plain slug (which `validate_model` accepts too). */
internal fun isStructuredCodexModel(raw: String?): Boolean {
    val t = raw?.trim() ?: return false
    if (!t.startsWith("{")) return false
    return runCatching { kotlinx.serialization.json.Json.parseToJsonElement(t) is JsonObject }.getOrDefault(false)
}

/** The binding [draft] asks for: unbound without a provider; else the provider, the format
 *  it would talk now ([ProviderBinding.effectiveProtocol]), and [bindingModel]. */
internal fun draftBinding(
    agentType: AgentType,
    draft: AgentDraft,
    providers: List<ProviderView>,
    schema: ProviderSchema?,
): ProviderBindingArgs {
    val id = draft.modelProviderId ?: return ProviderBindingArgs.NONE
    val provider = providers.firstOrNull { it.id == id }
    val protocol = when (schema) {
        ProviderSchema.V2 -> ProviderBinding.effectiveProtocol(agentType, provider, draft.modelProviderProtocol)?.wire
            ?: draft.modelProviderProtocol
        // A V1 server has no format on the binding (and ignores one).
        else -> draft.modelProviderProtocol
    }
    return ProviderBindingArgs(id, protocol, bindingModel(agentType, draft, schema))
}

/** What a detail save does with the binding. */
internal sealed interface BindingDecision {
    data class Write(val binding: ProviderBindingArgs) : BindingDecision

    /** The user changed the binding here and it also changed elsewhere since the panel
     *  opened: ask whether to overwrite. */
    data object Conflict : BindingDecision
}

/**
 * The one binding a detail save writes — both its env write and its config patch use it.
 *
 * - Not changed here ([draft] == [original]): the row's [latest] binding, as it is now.
 * - Changed here, and not elsewhere ([latest] == [opened]): [draft].
 * - Changed in both places: [BindingDecision.Conflict], unless [overwrite].
 */
internal fun decideBinding(
    opened: ProviderBindingArgs,
    latest: ProviderBindingArgs,
    original: ProviderBindingArgs,
    draft: ProviderBindingArgs,
    overwrite: Boolean,
): BindingDecision = when {
    draft == original -> BindingDecision.Write(latest)
    latest == opened || overwrite -> BindingDecision.Write(draft)
    else -> BindingDecision.Conflict
}

/**
 * The model value the server binds [binding] with: V2 the binding's own; V1 the bound
 * provider row's `model` ([ProviderView.legacyModel]) — a V1 binding has no model field, and
 * reading that as "no model" would delete what the server just wrote.
 */
internal fun boundModelValue(binding: ProviderBindingArgs, schema: ProviderSchema?, providers: List<ProviderView>): String? {
    val id = binding.providerId ?: return null
    return when (schema) {
        ProviderSchema.V1 -> providers.firstOrNull { it.id == id }?.legacyModel
        else -> binding.model
    }
}

/** The agents whose local `config.json` env overlays the launch env and is MERGED on save,
 *  so a binding-managed model key left there would win over the binding (Codex's files go
 *  through the server's commit coordinator; Antigravity's local config is agy's own). */
private fun overlaysConfigEnv(agentType: AgentType): Boolean =
    ProviderBinding.acceptsProvider(agentType) && agentType != AgentType.CODEX && agentType != AgentType.ANTIGRAVITY

/** [env] with the binding-managed model keys written from [modelValue]: set, or removed. */
internal fun envWithBindingModel(env: Map<String, String>, agentType: AgentType, modelValue: String?): Map<String, String> {
    val out = LinkedHashMap(env)
    for ((key, value) in BindingModelKeys.of(agentType, modelValue)) {
        if (value == null) out.remove(key) else out[key] = value
    }
    return out
}

/**
 * The config patch with the binding-managed model keys under `env` written from the final
 * binding's [modelValue] — set when there is a value, deleted (JSON null: the patch is
 * merged) when not — never from the draft, which may hold what was there when the panel
 * opened (the server rewrites only Claude's local config; Gemini's would keep a stale model
 * that overrides the new binding at launch). Null passes through for an agent without such
 * an env.
 */
internal fun configWithBindingModel(configJson: String?, agentType: AgentType, modelValue: String?): String? {
    if (!overlaysConfigEnv(agentType)) return configJson
    val config = LinkedHashMap(JsonConfig.parse(configJson ?: "").config)
    val env = LinkedHashMap<String, JsonElement>((config["env"] as? JsonObject) ?: emptyMap())
    for ((key, value) in BindingModelKeys.of(agentType, modelValue)) {
        env[key] = value?.let(::JsonPrimitive) ?: JsonNull
    }
    config["env"] = JsonObject(env)
    return JsonConfig.serialize(config)
}
