package app.codeg.android.core.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

/** A reusable message template (`quick_messages_*`). */
@Serializable
data class QuickMessage(
    val id: Int,
    val title: String,
    val content: String,
    val sortOrder: Int = 0,
)

/** `{ "enabled": Bool }` — feedback / ask-question toggle settings. */
@Serializable
data class EnabledFlag(val enabled: Boolean)

/** `{ "settings": { "enabled": Bool } }` — request wrapper for the toggle setters. */
@Serializable
data class EnabledSettingsBody(val settings: EnabledFlag)

/** Server proxy settings (`get_system_proxy_settings`; decoded snake_case → camelCase). */
@Serializable
data class SystemProxySettings(
    val enabled: Boolean = false,
    val proxyUrl: String? = null,
)

/** A pending app update (`check_app_update`; camelCase wire). */
@Serializable
data class AppUpdateInfo(
    val version: String,
    val body: String = "",
    val date: String? = null,
)

/** `check_app_update` result (camelCase wire — decode with the camelCase codec). */
@Serializable
data class AppUpdateCheckResult(
    val currentVersion: String = "",
    val update: AppUpdateInfo? = null,
    val selfUpdateSupported: Boolean = false,
)

/** One agent skill (`acp_list_agent_skills`). */
@Serializable
data class AgentSkillItem(
    val id: String,
    val name: String = "",
    val scope: String = "global",
    val layout: String = "markdown_file",
    val path: String = "",
    val description: String? = null,
    /** A skill of the agent CLI itself; also what an older server's only read-only mark is. */
    val readOnly: Boolean = false,
    /** Where the entry's link points, when it is a link (server ≥ 0.46). */
    val linkTarget: String? = null,
    /** Whose skill this is (server ≥ 0.46): `agent` | `linked_elsewhere` | `custom` | `pack` |
     *  `harness` | `broken`. A string so a newer value reads as read-only, not as a failure;
     *  null on an older server, where [readOnly] alone decides. */
    val owner: String? = null,
    /** The pack, when [owner] is `pack`. */
    val pack: String? = null,
    /** A copy Codeg made where no link could be made (Windows). */
    val codegCopy: Boolean = false,
    /** A Harness plugin's member skill: the plugin's install name (server ≥ 0.48). */
    val plugin: String? = null,
) {
    /**
     * Whether this page may edit it — by [owner] when the server sends one (the desktop's
     * `agent-view.tsx`): Codeg's own links (`custom`, `pack`, `harness`) are edited in Codeg
     * on the desktop, and the server does not mark them [readOnly], so a write would hit
     * `store_link_read_only`. Without an owner (an older server) [readOnly] decides.
     */
    val editable: Boolean
        get() = when {
            plugin != null -> false
            owner == null -> !readOnly
            owner == SkillOwner.AGENT || owner == SkillOwner.LINKED_ELSEWHERE -> !readOnly
            else -> false
        }

    /**
     * Whether this page offers to delete it. A link elsewhere loses only the link; a link to
     * Codeg's store can be removed from a project, not from the agent's global folder.
     */
    val deletable: Boolean
        get() = when {
            plugin != null -> false
            owner == null -> !readOnly
            owner == SkillOwner.AGENT -> !readOnly
            owner == SkillOwner.LINKED_ELSEWHERE -> true
            owner == SkillOwner.CUSTOM || owner == SkillOwner.PACK || owner == SkillOwner.HARNESS -> scope == "project"
            else -> false
        }

    /** Managed by Codeg (a link into its store): edited on the desktop's Harness page. */
    val managedInCodeg: Boolean
        get() = plugin != null || owner == SkillOwner.CUSTOM || owner == SkillOwner.PACK || owner == SkillOwner.HARNESS
}

/** [AgentSkillItem.owner] values (`AgentSkillOwner`, snake_case). */
object SkillOwner {
    const val PACK = "pack"
    const val HARNESS = "harness"
    const val CUSTOM = "custom"
    const val AGENT = "agent"
    const val LINKED_ELSEWHERE = "linked_elsewhere"
    const val BROKEN = "broken"
}

/**
 * What deleting a skill does — or, for a preflight, would do (`SkillPageDeleteResult`,
 * snake_case; server ≥ 0.46). [sharedWith] are the OTHER agents that read the same folder
 * and lose it too; [ack] is present iff they are not empty and must go back with the real
 * delete.
 */
@Serializable
data class SkillDeletePlan(
    val deleted: Boolean = false,
    val path: String = "",
    /** `folder` | `file` | `link` | `broken_link`. */
    val kind: String = "",
    val sharedWith: List<AgentType> = emptyList(),
    val ack: String? = null,
) {
    val isLink: Boolean get() = kind == "link" || kind == "broken_link"
}

/** `acp_list_agent_skills` result. */
@Serializable
data class AgentSkillsListResult(
    val supported: Boolean = true,
    val message: String? = null,
    val skills: List<AgentSkillItem> = emptyList(),
)

/** `acp_read_agent_skill` result. */
@Serializable
data class AgentSkillContent(
    val skill: AgentSkillItem,
    val content: String = "",
)

/** One catalog expert (`experts_list`, snake_case). */
@Serializable
data class ExpertListItem(
    val metadata: ExpertMetadata,
    /** The store holds a skill of the user's own under this id (server ≥ 0.46), so this
     *  expert is neither installed nor linkable. False on an older server. */
    val nameTaken: Boolean = false,
    val userModified: Boolean = false,
) {
    val id: String get() = metadata.id
}

@Serializable
data class ExpertMetadata(
    val id: String,
    val category: String = "",
    val icon: String? = null,
    val sortOrder: Int = 0,
    val displayName: Map<String, String> = emptyMap(),
    val description: Map<String, String> = emptyMap(),
) {
    /** English (or first) display name. */
    fun title(): String = displayName["en"] ?: displayName.values.firstOrNull() ?: id
    fun desc(): String = description["en"] ?: description.values.firstOrNull() ?: ""
}

/** Per-agent link state of a built-in expert (`ExpertInstallStatus.state`). A state this
 *  build does not know reads as [UNKNOWN] — its switch is disabled — instead of failing the
 *  whole list or passing for "not linked". */
@Serializable(with = ExpertLinkState.Serializer::class)
enum class ExpertLinkState(val wire: String) {
    NOT_LINKED("not_linked"),
    LINKED_TO_CODEG("linked_to_codeg"),
    LINKED_ELSEWHERE("linked_elsewhere"),
    BLOCKED_BY_REAL_DIRECTORY("blocked_by_real_directory"),
    BROKEN("broken"),
    UNKNOWN("unknown");

    /** Whether the expert is currently linked to this agent (toggle "on" state). */
    val isLinked: Boolean get() = this == LINKED_TO_CODEG

    object Serializer : kotlinx.serialization.KSerializer<ExpertLinkState> {
        override val descriptor = kotlinx.serialization.descriptors.PrimitiveSerialDescriptor(
            "ExpertLinkState", kotlinx.serialization.descriptors.PrimitiveKind.STRING,
        )
        override fun serialize(encoder: kotlinx.serialization.encoding.Encoder, value: ExpertLinkState) =
            encoder.encodeString(value.wire)
        override fun deserialize(decoder: kotlinx.serialization.encoding.Decoder): ExpertLinkState {
            val raw = decoder.decodeString()
            return entries.firstOrNull { it.wire == raw && it != UNKNOWN } ?: UNKNOWN
        }
    }
}

/** One (expert, agent) cell of `experts_list_all_install_statuses` — only agents with a
 *  skills folder appear. The server emits these fields in camelCase — decode with the
 *  camelCase codec. */
@Serializable
data class ExpertInstallStatus(
    val expertId: String = "",
    val agentType: AgentType,
    val state: ExpertLinkState = ExpertLinkState.NOT_LINKED,
    val linkPath: String = "",
    val targetPath: String? = null,
    val expectedTargetPath: String = "",
    val copyMode: Boolean = false,
)

/** One op's outcome in `experts_apply_links` (camelCase). A failed op never aborts the
 *  batch; [code] is the failure's stable code (server ≥ 0.46), [error] its English text. */
@Serializable
data class ExpertLinkOpResult(
    val expertId: String = "",
    val agentType: AgentType? = null,
    val ok: Boolean = false,
    /** Present on a successful enable only. */
    val status: ExpertInstallStatus? = null,
    val error: String? = null,
    val code: String? = null,
)

/** `detect_git` / `test_git_path` result. */
@Serializable
data class GitDetectResult(
    val installed: Boolean = false,
    val version: String? = null,
    val path: String? = null,
)

/** `get_git_settings`. */
@Serializable
data class GitSettings(val customPath: String? = null)

/**
 * A linked GitHub account (`get_github_accounts` → `{accounts:[…]}`).
 *
 * [scopes]/[avatarUrl]/[createdAt] carry no meaning to the phone UI, but the
 * credential-retry flow appends a new account and sends the **whole** list back via
 * `update_github_accounts`; keeping these fields makes that round-trip lossless for
 * the accounts the user already had (they'd otherwise be stripped on re-serialize).
 */
@Serializable
data class GitHubAccount(
    val id: String,
    val serverUrl: String = "github.com",
    val username: String = "",
    val isDefault: Boolean = false,
    val scopes: List<String> = emptyList(),
    val avatarUrl: String? = null,
    val createdAt: String? = null,
)

@Serializable
data class GitHubAccountList(val accounts: List<GitHubAccount> = emptyList())

/**
 * Result of `validate_github_token`. Note the flag is `success` (not `valid`), and
 * [message] carries the error text on failure.
 */
@Serializable
data class GitHubTokenValidation(
    val success: Boolean = false,
    val username: String? = null,
    val scopes: List<String> = emptyList(),
    val avatarUrl: String? = null,
    val message: String? = null,
)

/**
 * A registered agent (`acp_list_agents`). Carries both the list-row fields and the
 * per-agent config payloads the detail/config screen edits — the server sends all
 * of these and [CodegJson] ignores unknown keys, so adding them is non-breaking.
 *
 * The config payloads round-trip CLEARTEXT secrets (unlike model providers, the
 * server returns agent keys unmasked); they are held in-memory only.
 */
@Serializable
data class AcpAgentInfo(
    val agentType: AgentType,
    val name: String = "",
    val description: String = "",
    val available: Boolean = true,
    val enabled: Boolean = false,
    val sortOrder: Int = 0,
    val installedVersion: String? = null,
    val env: Map<String, String> = emptyMap(),
    val modelProviderId: Int? = null,
    /** The bound provider's format (server ≥ 0.50.1; null on an older one), as stored —
     *  passed back verbatim on every env write. */
    val modelProviderProtocol: String? = null,
    /** The binding's model value in this agent's own format (server ≥ 0.50.1), as stored. */
    val modelProviderModel: String? = null,
    /** Latest version from the npm/GitHub registry, when known. */
    val registryVersion: String? = null,
    /** `"binary" | "npx" | "uvx" | "system"` — how the agent is distributed. */
    val distributionType: String? = null,
    /** A `system` agent's vendor install page (codeg does not install it). Absent otherwise. */
    val installUrl: String? = null,
    /** Whether a `system` agent's install upgrades through its own updater
     *  (`acp_update_system_agent`). Always false for agents codeg installs. */
    val supportsSelfUpdate: Boolean = false,
    /** Display-only path of the on-disk config file (e.g. `~/.claude/settings.json`). */
    val configFilePath: String? = null,
    /** Raw `config.json` (or, for Hermes, a read-only projection). */
    val configJson: String? = null,
    /** `~/.config/opencode/auth.json` (OpenCode only). */
    val opencodeAuthJson: String? = null,
    /** `~/.codex/auth.json` (Codex only; OAuth tokens are read-only). */
    val codexAuthJson: String? = null,
    /** `~/.codex/config.toml` (Codex only). */
    val codexConfigToml: String? = null,
    /** `~/.hermes/config.yaml` (Hermes only). */
    val hermesConfigYaml: String? = null,
    /** Raw `~/.grok/config.toml` (Grok only; the Advanced escape-hatch editor source). */
    val grokConfigToml: String? = null,
    /** `grok` parsed scalar settings backing the structured controls — derived
     * server-side from [grokConfigToml] (`null` fields ⇒ the key is absent). */
    val grokSettings: GrokSettings? = null,
    /** Raw `~/.cursor/cli-config.json` (Cursor only; the Advanced escape-hatch editor
     * source, shared with the Cursor CLI's own `/config` UI). */
    val cursorCliConfigJson: String? = null,
    /** `cursor` parsed scalar settings backing the structured controls — derived
     * server-side from [cursorCliConfigJson]. */
    val cursorSettings: CursorSettings? = null,
    /**
     * A custom agent's own display icon, inlined as a `data:` URL. Always null for
     * built-ins, which ship hand-drawn marks in `AgentVisuals`.
     *
     * NOT rendered here: ACP-registry marks are SVGs, which Android cannot rasterize
     * without an image library this app deliberately does not carry (its only images
     * are compile-time vector drawables). A custom agent shows the neutral plug mark
     * tinted by a colour derived from its id instead. Kept on the model because it is
     * part of the wire contract and is what a future SVG-capable loader would read.
     */
    val iconUrl: String? = null,
    /**
     * For a custom agent, where its definition came from (`registry` | `manual`); null
     * for built-ins. A manual definition's [registryVersion] is user-typed, so only the
     * installed version is worth showing for those.
     */
    val customSource: String? = null,
    /**
     * Whether this agent has a codeg-known skill store — every built-in, plus custom
     * agents that declared the shared `.agents/skills` directory. Gates the Skills
     * screen's per-agent rows.
     */
    val skillsCapable: Boolean = true,
    /**
     * Whether codeg's entry for this agent is a third-party ACP *adapter* wrapping a vendor CLI
     * of a different name (Claude Code → claude-agent-acp, Codex → codex-acp).
     *
     * Answers only "is this an adapter agent", which is what it can know from the list call —
     * it says nothing about whether that adapter is installed. So it gates asking for the
     * preflight probe, and [AdapterInfo] (one call, all the facts) says everything else.
     */
    val isAcpAdapter: Boolean = false,
)

/**
 * The adapter-vs-vendor-CLI split for an agent whose codeg entry is an ACP *adapter*
 * (`PreflightResult.adapter`; null for every other agent).
 *
 * Ten of the twelve built-ins install the vendor CLI itself, so an existing global install is
 * simply detected. Claude Code and Codex are the exception: neither `claude` nor `codex`
 * speaks ACP, so codeg installs `claude-agent-acp` / `codex-acp` and the launch gate looks for
 * THAT command. Without this the user sees "Not installed" beside an agent they demonstrably
 * have — by far the most-reported confusion.
 *
 * Deliberately structured, not prose: the server ships the facts and the client owns the
 * wording, so it can be localized (and, here, phrased for a phone that cannot install
 * anything — every string points at the desktop rather than offering an action).
 */
@Serializable
data class AdapterInfo(
    /** npm spec codeg installs, e.g. `@zed-industries/claude-code-acp@0.65.0`. */
    val adapterPackage: String = "",
    /** Command the launch gate resolves, e.g. `claude-agent-acp`. */
    val adapterCmd: String = "",
    /** Whether that command currently resolves on the server. */
    val adapterInstalled: Boolean = false,
    /** The vendor CLI, e.g. `claude`. */
    val nativeCmd: String = "",
    /** Display name for the vendor CLI, e.g. `Claude Code CLI`. */
    val nativeLabel: String = "",
    /** Where the user's own vendor CLI was found, if at all. codeg never launches it — it is
     *  named so the user can see we did look. */
    val nativePath: String? = null,
    /** Config dir both read, so no second sign-in is needed. */
    val sharedConfigDir: String = "",
    val docsUrl: String = "",
)

/**
 * `acp_preflight` result, narrowed to what this client renders.
 *
 * The `checks` array is deliberately NOT modelled: its rows are backend-authored English
 * prose about the server's own toolchain (node/npm/uv), and every fix they offer runs on the
 * desktop. [adapter] is the one part that explains something the phone actually shows.
 */
@Serializable
data class AgentPreflight(
    val agentType: AgentType,
    val passed: Boolean = false,
    val checks: List<PreflightCheck> = emptyList(),
    val adapter: AdapterInfo? = null,
) {
    /** A `system` agent's install check: whether the binary a launch would run resolves. */
    val systemCli: PreflightCheck? get() = checks.firstOrNull { it.checkId == "system_cli" }
}

/** One preflight check (`CheckItem`). [status] is `pass` / `fail` / `warn`, kept raw. */
@Serializable
data class PreflightCheck(
    val checkId: String = "",
    val label: String = "",
    val status: String = "",
    val message: String = "",
    val fixes: List<PreflightFix> = emptyList(),
) {
    val passed: Boolean get() = status == "pass"
}

/** A check's fix: `open_url` (with the URL as [payload]), `install_uv`, … kept raw. */
@Serializable
data class PreflightFix(val label: String = "", val kind: String = "", val payload: String = "")

/**
 * One entry of an agent picker: the wire identity plus the label to show for it.
 *
 * A built-in names itself from its [AgentType]; a custom agent cannot, because its type
 * carries only the registry id (`goose`) and the display name lives on the server's
 * [AcpAgentInfo] row. So the label is carried rather than re-derived. The mark is not: every
 * agent draws from [AgentType] alone (see `AgentVisuals.icon`), so there is nothing else here.
 */
data class AgentChoice(
    val type: AgentType,
    val label: String,
) {
    companion object {
        fun of(agent: AcpAgentInfo): AgentChoice = AgentChoice(
            type = agent.agentType,
            // Built-ins keep their curated short label; a custom agent prefers the name
            // it registered under, falling back to its id.
            label = agent.agentType.builtin?.shortName
                ?: agent.name.ifBlank { agent.agentType.shortName },
        )

        /** For the offline fallback list, where no server row is available. */
        fun of(type: AgentType): AgentChoice = AgentChoice(type, type.shortName)
    }
}

/**
 * Parsed scalar keys from `~/.grok/config.toml` backing the Grok panel's structured
 * controls (`null` = the key is absent). The server serializes these snake_case
 * (`permission_mode` / `default_reasoning_effort`); [CodegJson]'s response
 * SnakeCase strategy maps them to these camelCase properties.
 */
@Serializable
data class GrokSettings(
    val permissionMode: String? = null,
    val defaultReasoningEffort: String? = null,
)

/**
 * The subset of `~/.cursor/cli-config.json` codeg manages, projected by the backend
 * (`sandbox_mode` / `permissions_allow` / `permissions_deny` → these camelCase
 * properties via [CodegJson]'s response SnakeCase strategy). Everything else in the
 * file is preserved verbatim on write, so this is a view, not the whole document.
 * The rule lists default to empty rather than failing when the key is absent.
 */
@Serializable
data class CursorSettings(
    val sandboxMode: String? = null,
    val permissionsAllow: List<String> = emptyList(),
    val permissionsDeny: List<String> = emptyList(),
)

/**
 * `acp_cursor_auth_status` — the result of probing `cursor-agent status`. Parsed
 * defensively server-side, so an unknown shape still yields something showable via
 * [rawStatus] / [error].
 */
@Serializable
data class CursorAuthStatus(
    /** A launchable cursor-agent binary was found (cache or system install). */
    val installed: Boolean = false,
    val isAuthenticated: Boolean = false,
    /** The CLI's own status string (e.g. `"unauthenticated"`). */
    val rawStatus: String? = null,
    /** Account email when signed in. */
    val email: String? = null,
    /** Membership/plan label when the CLI reports one (usually absent). */
    val membership: String? = null,
    /** Probe failure detail (spawn error / timeout / non-JSON output). */
    val error: String? = null,
    /** Absolute path of the binary codeg would launch — the source for
     * [CursorConfig.loginCommand]. Null when nothing is installed. */
    val binaryPath: String? = null,
)

/** One entry from `cursor-agent models`. [label] is the human name (empty when the
 *  CLI emitted a bare id); [id] is what goes to `--model`. */
@Serializable
data class CursorModelInfo(
    val id: String = "",
    val label: String = "",
    val isDefault: Boolean = false,
) {
    /** What the picker shows — the CLI's label, falling back to the raw id. */
    val displayLabel: String get() = label.ifEmpty { id }
}

/** `acp_cursor_list_models` — best-effort parsed CLI output. [error] carries the reason
 *  the probe couldn't run (e.g. not signed in) while [models] stays empty. */
@Serializable
data class CursorModelsResult(
    val models: List<CursorModelInfo> = emptyList(),
    val defaultModel: String? = null,
    val error: String? = null,
)
