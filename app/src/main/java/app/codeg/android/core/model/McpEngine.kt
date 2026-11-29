package app.codeg.android.core.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/*
 * The MCP engine's wire (server ≥ 0.46.0): `mcp_inventory`, `mcp_apply`, `mcp_parse_snippet`
 * (`src-tauri/src/commands/mcp_engine/model.rs`, handlers in `web/handlers/mcp.rs`).
 *
 * Every field is snake_case, in the answers and in the arguments alike, and no object nests a
 * camelCase one — so the answers go through the ordinary response codec
 * ([app.codeg.android.core.network.CodegJson.response]), whose naming strategy maps
 * `can_disable` onto `canDisable`. What the agents themselves wrote — a definition's `env` and
 * `headers`, an entry's `extra` — is held as raw JSON, whose keys no naming strategy touches
 * (`GITHUB_PERSONAL_ACCESS_TOKEN`, `X-Api-Key` and `alwaysAllow` come back as written).
 *
 * The answers are read as a NEWER server may send them: an agent, status, outcome, effect or
 * code is a plain string, and one this build does not know is shown as it is — never mistaken
 * for a known one, never for success. What is SENT names only agents read off the inventory.
 */

@Serializable
data class McpInventory(
    val agents: List<McpAgentInventory> = emptyList(),
    val reservedKeys: List<String> = emptyList(),
    val keyPattern: String = "",
)

@Serializable
data class McpAgentInventory(
    /** The engine's agent id (`McpAppType`: `claude_code`, `deepseek`, `minimax_code`, …). */
    val agent: String,
    /** Null when the server could not tell. */
    val installed: Boolean? = null,
    val config: McpConfigFile = McpConfigFile(),
    /** Whether `mcp_apply` takes operations for this agent right now. */
    val writable: Boolean = false,
    /** The transports its config can hold (`stdio`, `http`, `sse`). */
    val transports: List<String> = emptyList(),
    /** `agent_file` or `codeg_session`. */
    val delivery: String = "",
    /** It has an on/off flag of its own (`set_enabled`); without one "off" means removing. */
    val canDisable: Boolean = false,
    val codegMcp: Boolean = false,
    /** `codeg_session` agents only; null until a session has started. */
    val sessionCapabilities: McpSessionCapabilities? = null,
    val entries: List<McpEntry> = emptyList(),
)

@Serializable
data class McpConfigFile(
    val path: String = "",
    /** `json` | `jsonc` | `toml` | `yaml`. */
    val format: String = "",
    /** `ok` | `missing` | `unreadable` | `read_only`. */
    val status: String = "",
    val reason: McpIssue? = null,
    /** SHA-256 of the file's bytes, `"missing"` for no file, null when it could not be read.
     *  Handed back to `mcp_apply` as it came. */
    val basis: String? = null,
    val symlink: Boolean = false,
    /** Saving drops the comments it has (YAML). */
    val commentsLostOnWrite: Boolean = false,
    val related: List<McpRelatedFile> = emptyList(),
)

@Serializable
data class McpRelatedFile(
    /** `plugin_gate`. */
    val role: String = "",
    val path: String = "",
    /** Why codeg cannot edit it: the agent's servers can then be switched, not added, removed
     *  or renamed. */
    val reason: McpIssue? = null,
)

/** A coded remark (`McpIssue`); [detail] is technical and untranslated. */
@Serializable
data class McpIssue(val code: String, val field: String? = null, val detail: String? = null)

@Serializable
data class McpSessionCapabilities(val http: Boolean = false, val sse: Boolean = false, val recordedAt: String = "")

@Serializable
data class McpEntry(
    val key: String,
    /** `{type: stdio, command, args?, env?}` or `{type: http|sse, url, headers?}`; null when the
     *  entry is no server codeg can describe ([problems] says why). */
    val definition: JsonObject? = null,
    /** The agent's own fields on the entry: shown, kept by every write, never copied. */
    val extra: JsonObject = JsonObject(emptyMap()),
    val enabled: Boolean = true,
    val fingerprint: String? = null,
    val readOnly: Boolean = false,
    val reserved: Boolean = false,
    val legacy: Boolean = false,
    val problems: List<McpIssue> = emptyList(),
)

@Serializable
data class McpApplyResult(
    /** `preflight` | `applied` | `changed_elsewhere` | `invalid` | `write_failed` | `busy`. */
    val outcome: String,
    val ok: Boolean = false,
    val agents: List<McpAgentResult> = emptyList(),
)

@Serializable
data class McpAgentResult(
    val agent: String,
    val path: String = "",
    /** `ready` | `unchanged` | `written` | `invalid` | `changed_elsewhere` | `unreadable` |
     *  `read_only` | `not_written` | `write_failed` | `restored` | `restore_skipped` |
     *  `restore_failed`. */
    val status: String,
    /** The file's basis as this call left (or, in a preflight, found) it. */
    val basis: String? = null,
    val issues: List<McpOpIssue> = emptyList(),
    val warnings: List<McpOpIssue> = emptyList(),
    val ops: List<McpOpResult> = emptyList(),
    val writes: List<McpFileWrite> = emptyList(),
    /** The copies taken before writing — what `restore_skipped` / `restore_failed` leave. */
    val backupPaths: List<String> = emptyList(),
)

@Serializable
data class McpOpIssue(
    val code: String,
    val opIndex: Int? = null,
    val key: String? = null,
    val field: String? = null,
    val detail: String? = null,
)

@Serializable
data class McpOpResult(val index: Int, val key: String, val effect: String)

@Serializable
data class McpFileWrite(val path: String, val role: String = "", val creates: Boolean = false)

@Serializable
data class McpSnippet(
    /** `json_servers` | `json_server` | `toml_servers` | `toml_server` | `unknown`. */
    val format: String = "",
    val servers: List<McpSnippetServer> = emptyList(),
    val problems: List<McpIssue> = emptyList(),
)

@Serializable
data class McpSnippetServer(
    val key: String? = null,
    val definition: JsonObject? = null,
    /** Never written anywhere. */
    val extra: JsonObject = JsonObject(emptyMap()),
    val problems: List<McpIssue> = emptyList(),
)

/** One thing to do to one agent's entry (`McpOp`: `action` flattened beside `agent`/`key`). */
sealed interface McpOp {
    val agent: String
    val key: String

    /** A new entry, or this definition over the one there (whose other fields stay). */
    data class Set(override val agent: String, override val key: String, val definition: JsonObject) : McpOp
    data class Remove(override val agent: String, override val key: String) : McpOp
    data class SetEnabled(override val agent: String, override val key: String, val enabled: Boolean) : McpOp
    data class Rename(override val agent: String, override val key: String, val newKey: String) : McpOp

    fun toJson(): JsonObject = buildJsonObject {
        put("agent", agent)
        put("key", key)
        when (val op = this@McpOp) {
            is Set -> {
                put("action", "set")
                put("definition", op.definition)
            }
            is Remove -> put("action", "remove")
            is SetEnabled -> {
                put("action", "set_enabled")
                put("enabled", op.enabled)
            }
            is Rename -> {
                put("action", "rename")
                put("new_key", op.newKey)
            }
        }
    }
}

/** `mcp_apply`'s body: `{basis: {agent: basis}, ops: [...], preflight}` — snake_case keys. */
fun mcpApplyBody(basis: Map<String, String>, ops: List<McpOp>, preflight: Boolean): String = buildJsonObject {
    putJsonObject("basis") { basis.forEach { (agent, b) -> put(agent, b) } }
    putJsonArray("ops") { ops.forEach { add(it.toJson()) } }
    put("preflight", preflight)
}.toString()

/** A definition, read for showing. The raw object stays what is sent back. */
sealed interface McpDefinitionView {
    data class Stdio(val command: String, val args: List<String>, val env: Map<String, String>) : McpDefinitionView

    /** `http` or `sse`. */
    data class Remote(val transport: String, val url: String, val headers: Map<String, String>) : McpDefinitionView

    /** A type this build does not know. */
    data class Unknown(val type: String) : McpDefinitionView

    companion object {
        fun of(definition: JsonObject): McpDefinitionView {
            fun str(el: JsonElement?) = (el as? JsonPrimitive)?.contentOrNull.orEmpty()
            fun map(el: JsonElement?) = (el as? JsonObject)?.mapValues { (_, v) -> str(v) }.orEmpty()
            return when (val type = str(definition["type"])) {
                "stdio" -> Stdio(
                    command = str(definition["command"]),
                    args = (definition["args"] as? JsonArray)?.map { str(it) }.orEmpty(),
                    env = map(definition["env"]),
                )
                "http", "sse" -> Remote(type, str(definition["url"]), map(definition["headers"]))
                else -> Unknown(type)
            }
        }
    }
}

/** A definition's transport (its `type`), or "" when it has none. */
val JsonObject.mcpTransport: String get() = (this["type"] as? JsonPrimitive)?.contentOrNull.orEmpty()
