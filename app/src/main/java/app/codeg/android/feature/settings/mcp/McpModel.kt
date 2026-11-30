package app.codeg.android.feature.settings.mcp

import app.codeg.android.core.model.McpAgentInventory
import app.codeg.android.core.model.McpApplyResult
import app.codeg.android.core.model.McpAgentResult
import app.codeg.android.core.model.McpEntry
import app.codeg.android.core.model.McpInventory
import app.codeg.android.core.model.McpIssue
import app.codeg.android.core.model.McpOp
import app.codeg.android.core.model.McpSnippet
import app.codeg.android.core.model.mcpTransport
import kotlinx.serialization.json.JsonObject

/*
 * The MCP inventory arranged the ways the page shows it, and what each action on it would do —
 * pure ports of the desktop's `src/lib/mcp/{model,keys,targets,ops,results,paste,editor}.ts`
 * (codeg 0.50.1). Nothing is merged: a key held by three agents is three entries; the server
 * row groups them and, when their definitions differ (by fingerprint), keeps each definition
 * apart — "Definition A: Claude Code, Gemini", "Definition B: Codex" — so each is edited for its
 * own agents only. Every write is a list of explicit ops for the agents the user chose; nothing
 * is implied for the others.
 */

/** Every agent the engine knows (`McpAppType`), in the order `mcp_inventory` lists them — the
 *  only ids an op may name. */
val MCP_APP_TYPES: List<String> = listOf(
    "claude_code", "codex", "gemini", "open_claw", "open_code", "cline", "hermes", "code_buddy",
    "kimi_code", "grok", "cursor", "deepseek", "qoder", "antigravity", "kiro", "pi", "zcode", "trae",
    "command_code", "minimax_code",
)

val MCP_TRANSPORTS: List<String> = listOf("stdio", "http", "sse")

fun isMcpAppType(id: String): Boolean = id in MCP_APP_TYPES

// ─── Keys ─────────────────────────────────────────────────────────────

/** What a NEW server name may be. The rule and the reserved names come from the inventory;
 *  these are what the server sends, for an inventory that names none. */
data class McpKeyRules(val pattern: Regex, val reserved: List<String>) {
    companion object {
        const val DEFAULT_KEY_PATTERN = "^[A-Za-z0-9_-]{1,64}$"
        val DEFAULT_RESERVED = listOf("codeg-mcp")

        fun of(inventory: McpInventory?): McpKeyRules {
            val pattern = inventory?.keyPattern?.takeIf { it.isNotEmpty() }
                ?.let { runCatching { Regex(it) }.getOrNull() }
                ?: Regex(DEFAULT_KEY_PATTERN)
            val reserved = inventory?.reservedKeys?.takeIf { it.isNotEmpty() } ?: DEFAULT_RESERVED
            return McpKeyRules(pattern, reserved)
        }
    }
}

enum class McpKeyProblem { EMPTY, RESERVED, INVALID }

/** Why [key] cannot be a new server's name, or null. Names already on disk are not judged. */
fun newKeyProblem(key: String, rules: McpKeyRules): McpKeyProblem? = when {
    key.isEmpty() -> McpKeyProblem.EMPTY
    key in rules.reserved -> McpKeyProblem.RESERVED
    !rules.pattern.containsMatchIn(key) -> McpKeyProblem.INVALID
    else -> null
}

// ─── Agents ───────────────────────────────────────────────────────────

/** Why codeg will not change an agent's file. */
sealed interface McpAgentBlock {
    /** An agent this build does not know. */
    data object UnknownAgent : McpAgentBlock

    /** The file itself: unreadable, read-only, or an agent codeg only lists. */
    data class File(val status: String, val reason: McpIssue?) : McpAgentBlock

    /** A second file that has to change with it (Claude Code's / CodeBuddy's settings.json). */
    data class Related(val path: String, val reason: McpIssue) : McpAgentBlock
}

data class McpAgentInfo(
    val inventory: McpAgentInventory,
    /** As the server spells it. */
    val id: String,
    /** A known agent — the only kind an op may name. */
    val known: Boolean,
    val installed: Boolean?,
    val transports: Set<String>,
    /** Why `set` / `remove` / `rename` are refused for it. */
    val editBlock: McpAgentBlock?,
    /** Why `set_enabled` is refused for it (removing-to-disable goes by [editBlock]). */
    val toggleBlock: McpAgentBlock?,
    /** Its file could not be read: its entries are not known at all. */
    val unreadable: Boolean,
)

fun agentInfoOf(inventory: McpAgentInventory): McpAgentInfo {
    val known = isMcpAppType(inventory.agent)
    val unknown = if (known) null else McpAgentBlock.UnknownAgent
    val file = if (inventory.writable) null else McpAgentBlock.File(inventory.config.status, inventory.config.reason)
    val gate = inventory.config.related.firstOrNull { it.reason != null }
    val related = gate?.reason?.let { McpAgentBlock.Related(gate.path, it) }
    return McpAgentInfo(
        inventory = inventory,
        id = inventory.agent,
        known = known,
        installed = inventory.installed,
        transports = inventory.transports.filter { it in MCP_TRANSPORTS }.toSet(),
        editBlock = unknown ?: file ?: related,
        toggleBlock = unknown ?: file,
        unreadable = inventory.config.status == "unreadable",
    )
}

/** A problem worth a mark — an entry in an older place of its file is only a remark. */
fun isNotableProblem(issue: McpIssue): Boolean = issue.code != "legacy_location"

/** Whether an agent's file is in a state worth marking — not the ordinary "listed only". */
fun isProblemBlock(block: McpAgentBlock?): Boolean = when (block) {
    null, McpAgentBlock.UnknownAgent -> false
    is McpAgentBlock.Related -> true
    is McpAgentBlock.File -> block.reason != null && block.reason.code != "managed_by_agent"
}

/** An agent folded away under "Show all agents": not installed, and nothing to show. */
fun isFolded(info: McpAgentInfo): Boolean =
    info.installed == false && info.inventory.entries.isEmpty() && !isProblemBlock(info.editBlock)

// ─── Servers ──────────────────────────────────────────────────────────

data class McpHolder(val info: McpAgentInfo, val entry: McpEntry, /** Index into the server's groups; null for an undescribed entry. */ val group: Int?)

data class McpDefinitionGroup(
    /** "A", "B", …: what the page calls it when there is more than one. */
    val letter: String,
    val fingerprint: String,
    val definition: JsonObject,
    val holders: List<McpHolder>,
)

data class McpServer(
    val key: String,
    /** Every agent's entry with this key, in inventory order. */
    val holders: List<McpHolder>,
    /** The distinct definitions, most widely held first. */
    val groups: List<McpDefinitionGroup>,
    /** Entries that are not a server codeg can describe. */
    val undescribed: List<McpHolder>,
    /** Every transport its definitions use, in the usual order. */
    val transports: List<String>,
    val reserved: Boolean,
    /** A problem on an entry, or a holder's file that cannot be edited. */
    val hasProblems: Boolean,
) {
    /** The agents holding it, each once, in order (YAML can list one name twice). */
    val holderAgentIds: List<String> get() = holders.map { it.info.id }.distinct()
}

private fun letterOf(index: Int): String {
    val letters = "ABCDEFGHIJKLMNOPQRSTUVWXYZ"
    return if (index < letters.length) letters[index].toString()
    else "${letters[index / letters.length - 1]}${letters[index % letters.length]}"
}

private fun serverOf(key: String, held: List<Pair<McpAgentInfo, McpEntry>>, rules: McpKeyRules): McpServer {
    class Group(val definition: JsonObject, val first: Int) { var count = 0 }
    val byFingerprint = LinkedHashMap<String, Group>()
    held.forEachIndexed { index, (_, entry) ->
        val definition = entry.definition ?: return@forEachIndexed
        val fingerprint = entry.fingerprint ?: return@forEachIndexed
        byFingerprint.getOrPut(fingerprint) { Group(definition, index) }.count += 1
    }
    val ordered = byFingerprint.entries.sortedWith(compareByDescending<Map.Entry<String, Group>> { it.value.count }.thenBy { it.value.first })
    val groupOf = ordered.withIndex().associate { (i, e) -> e.key to i }
    val holders = held.map { (info, entry) ->
        McpHolder(info, entry, if (entry.definition != null && entry.fingerprint != null) groupOf[entry.fingerprint] else null)
    }
    val groups = ordered.mapIndexed { i, (fingerprint, group) ->
        McpDefinitionGroup(letterOf(i), fingerprint, group.definition, holders.filter { it.group == i })
    }
    val used = groups.map { it.definition.mcpTransport }.toSet()
    return McpServer(
        key = key,
        holders = holders,
        groups = groups,
        undescribed = holders.filter { it.group == null },
        transports = MCP_TRANSPORTS.filter { it in used },
        reserved = key in rules.reserved || holders.any { it.entry.reserved },
        hasProblems = holders.any { h -> h.entry.problems.any(::isNotableProblem) || isProblemBlock(h.info.editBlock) },
    )
}

/** One inventory, arranged by server and by agent. */
data class McpModel(
    val inventory: McpInventory,
    val rules: McpKeyRules,
    /** Every agent, in inventory order. */
    val agents: List<McpAgentInfo>,
    /** Every key, by name (case aside). */
    val servers: List<McpServer>,
) {
    fun server(key: String): McpServer? = servers.firstOrNull { it.key == key }
    fun agent(id: String): McpAgentInfo? = agents.firstOrNull { it.id == id }

    /** Agents whose file is in trouble — the warnings at the top of the list. */
    val troubledAgents: List<McpAgentInfo> get() = agents.filter { it.unreadable || isProblemBlock(it.editBlock) }

    companion object {
        fun of(inventory: McpInventory): McpModel {
            val rules = McpKeyRules.of(inventory)
            val agents = inventory.agents.map(::agentInfoOf)
            val held = LinkedHashMap<String, MutableList<Pair<McpAgentInfo, McpEntry>>>()
            for (info in agents) for (entry in info.inventory.entries) held.getOrPut(entry.key) { mutableListOf() } += info to entry
            // By name, case aside; two keys differing only in case keep a fixed order.
            val servers = held.map { (key, list) -> serverOf(key, list, rules) }
                .sortedWith(compareBy<McpServer, String>(String.CASE_INSENSITIVE_ORDER) { it.key }.thenBy { it.key })
            return McpModel(inventory, rules, agents, servers)
        }
    }
}

// ─── One agent, one server ────────────────────────────────────────────

sealed interface McpReadOnlyReason {
    data class Agent(val block: McpAgentBlock) : McpReadOnlyReason
    data object Reserved : McpReadOnlyReason

    /** A key twice in the file: the entry's name ([field] null) or a key inside it. */
    data class Duplicate(val field: String?) : McpReadOnlyReason

    /** Read-only for a reason this build does not know. */
    data object Entry : McpReadOnlyReason
}

/** Why an entry takes no op at all. An uneditable settings.json stops edits, not the switch. */
fun readOnlyReasonOf(info: McpAgentInfo, entry: McpEntry): McpReadOnlyReason? {
    info.toggleBlock?.let { return McpReadOnlyReason.Agent(it) }
    if (entry.reserved) return McpReadOnlyReason.Reserved
    entry.problems.firstOrNull { it.code == "duplicate_key" }?.let { return McpReadOnlyReason.Duplicate(it.field) }
    if (entry.readOnly) return McpReadOnlyReason.Entry
    return null
}

/** Why a server cannot be added to an agent that lacks it. */
sealed interface McpAddBlock {
    data class Agent(val block: McpAgentBlock) : McpAddBlock

    /** None of its definitions uses a transport the agent can hold. */
    data class Transport(val transports: List<String>) : McpAddBlock

    /** The key could only be created there, and a new entry must match the rule. */
    data class Key(val problem: McpKeyProblem) : McpAddBlock
    data object NoDefinition : McpAddBlock
}

sealed interface McpAgentServerState {
    val info: McpAgentInfo

    data class Unreadable(override val info: McpAgentInfo) : McpAgentServerState
    data class Present(override val info: McpAgentInfo, val holder: McpHolder, val readOnly: McpReadOnlyReason?) : McpAgentServerState

    /** [choices]: the group indexes it could take. */
    data class Absent(override val info: McpAgentInfo, val choices: List<Int>, val block: McpAddBlock?) : McpAgentServerState
}

fun agentServerState(server: McpServer, info: McpAgentInfo, rules: McpKeyRules): McpAgentServerState {
    server.holders.firstOrNull { it.info.id == info.id }?.let { holder ->
        return McpAgentServerState.Present(info, holder, readOnlyReasonOf(info, holder.entry))
    }
    if (info.unreadable) return McpAgentServerState.Unreadable(info)
    val choices = server.groups.indices.filter { server.groups[it].definition.mcpTransport in info.transports }
    val block = when {
        info.editBlock != null -> McpAddBlock.Agent(info.editBlock)
        server.groups.isEmpty() -> McpAddBlock.NoDefinition
        choices.isEmpty() -> McpAddBlock.Transport(server.transports)
        else -> newKeyProblem(server.key, rules)?.let { McpAddBlock.Key(it) }
    }
    return McpAgentServerState.Absent(info, choices, block)
}

/** What flipping an agent's switch for a server does. */
sealed interface McpSwitchAction {
    data object Enable : McpSwitchAction
    data object Disable : McpSwitchAction

    /** No off flag: off means the entry goes, once confirmed. */
    data object RemoveToDisable : McpSwitchAction

    /** Write one of these definitions (group indexes); with more than one, the user picks. */
    data class Add(val choices: List<Int>) : McpSwitchAction
}

/** [action] null: the switch cannot be flipped. */
data class McpSwitch(val checked: Boolean, val action: McpSwitchAction?)

fun switchOf(state: McpAgentServerState): McpSwitch = when (state) {
    is McpAgentServerState.Unreadable -> McpSwitch(false, null)
    is McpAgentServerState.Absent -> McpSwitch(false, if (state.block != null) null else McpSwitchAction.Add(state.choices))
    is McpAgentServerState.Present -> {
        val entry = state.holder.entry
        val info = state.info
        when {
            state.readOnly != null -> McpSwitch(entry.enabled, null)
            entry.enabled && info.inventory.canDisable -> McpSwitch(true, if (info.toggleBlock != null) null else McpSwitchAction.Disable)
            entry.enabled -> McpSwitch(true, if (info.editBlock != null) null else McpSwitchAction.RemoveToDisable)
            // Off, which only an agent with an off flag can be.
            else -> McpSwitch(false, if (info.inventory.canDisable && info.toggleBlock == null) McpSwitchAction.Enable else null)
        }
    }
}

/** Whether the agent's sessions leave this entry out although it is on: codeg hands a
 *  `codeg_session` agent its servers at session start, minus the remote ones whose transport
 *  its last session did not declare. No session yet is not "skipped". */
fun isSkippedInSessions(info: McpAgentInfo, entry: McpEntry): Boolean {
    val caps = info.inventory.sessionCapabilities ?: return false
    if (info.inventory.delivery != "codeg_session") return false
    val type = entry.definition?.mcpTransport
    return (type == "http" && !caps.http) || (type == "sse" && !caps.sse)
}

// ─── Targets ──────────────────────────────────────────────────────────

sealed interface McpTargetBlock {
    data class Agent(val block: McpAgentBlock) : McpTargetBlock
    data class Transport(val transport: String) : McpTargetBlock
    data class Key(val problem: McpKeyProblem) : McpTargetBlock

    /** It already has an entry of this name that takes no edits. */
    data class Entry(val reason: McpReadOnlyReason) : McpTargetBlock
}

/**
 * Why [info] cannot be written [key] with a definition over [transport], or null. [newKey]
 * applies the rule for new names to an agent that does not have the key yet.
 */
fun setTargetBlock(info: McpAgentInfo, transport: String, key: String?, rules: McpKeyRules, newKey: Boolean = false): McpTargetBlock? {
    info.editBlock?.let { return McpTargetBlock.Agent(it) }
    if (transport !in info.transports) return McpTargetBlock.Transport(transport)
    if (key.isNullOrEmpty()) return null
    val held = info.inventory.entries.filter { it.key == key }
    for (entry in held) readOnlyReasonOf(info, entry)?.let { return McpTargetBlock.Entry(it) }
    if (held.isEmpty() && newKey) newKeyProblem(key, rules)?.let { return McpTargetBlock.Key(it) }
    return null
}

/** A new server's default targets: installed agents that can hold its transport — not every
 *  agent: a server, and its secrets, go only where they are asked for. */
fun defaultCreateTargets(model: McpModel, transport: String): List<String> =
    model.agents.filter { it.known && it.installed == true && setTargetBlock(it, transport, null, model.rules) == null }.map { it.id }

/** The agents a server can be removed from or renamed in: those whose entry takes ops. */
fun editableHolders(model: McpModel, key: String): List<String> {
    val server = model.server(key) ?: return emptyList()
    return server.holders.filter { h ->
        val state = agentServerState(server, h.info, model.rules)
        h.info.known && state is McpAgentServerState.Present && state.readOnly == null && h.info.editBlock == null
    }.map { it.info.id }.distinct()
}

// ─── Ops and basis ────────────────────────────────────────────────────

/** Ops and the basis they are sent with: each named agent's, as the page last read it. */
data class McpPlan(val ops: List<McpOp>, val basis: Map<String, String>) {
    /** The agents [ops] name, in first-appearance order — the order the engine reports. */
    val agents: List<String> get() = ops.map { it.agent }.distinct()
}

/** `config.basis` for each agent; an agent whose file could not be read has none, and the
 *  engine says so for it. */
fun basisOf(inventory: McpInventory, agents: List<String>): Map<String, String> =
    agents.mapNotNull { agent -> inventory.agents.firstOrNull { it.agent == agent }?.config?.basis?.let { agent to it } }.toMap()

fun planOf(ops: List<McpOp>, inventory: McpInventory): McpPlan = McpPlan(ops, basisOf(inventory, ops.map { it.agent }.distinct()))

/** The basis a preflight found, to commit with: the files as they were when the user was
 *  shown what would be written. */
fun basisFromResult(result: McpApplyResult): Map<String, String> =
    result.agents.mapNotNull { a -> a.basis?.takeIf { isMcpAppType(a.agent) }?.let { a.agent to it } }.toMap()

/** The commit's basis: the plan's, with the preflight's over it. */
fun commitBasis(plan: McpPlan, preflight: McpApplyResult?): Map<String, String> =
    if (preflight == null) plan.basis else plan.basis + basisFromResult(preflight)

fun setOps(key: String, definition: JsonObject, agents: List<String>): List<McpOp> = agents.map { McpOp.Set(it, key, definition) }
fun removeOps(key: String, agents: List<String>): List<McpOp> = agents.map { McpOp.Remove(it, key) }
fun renameOps(key: String, newKey: String, agents: List<String>): List<McpOp> = agents.map { McpOp.Rename(it, key, newKey) }

// ─── Results ──────────────────────────────────────────────────────────

/** The sentence a result opens with. */
enum class McpHeadline { READY, BLOCKED, SAVED, CHANGED_ELSEWHERE, BUSY, INVALID, WRITE_FAILED, UNKNOWN }

/** Saved only when `ok` AND `applied`; anything else is told as what it was. An outcome this
 *  build does not know is [McpHeadline.UNKNOWN] — never success. */
fun headlineOf(result: McpApplyResult): McpHeadline = when (result.outcome) {
    "preflight" -> if (result.ok) McpHeadline.READY else McpHeadline.BLOCKED
    "applied" -> if (result.ok) McpHeadline.SAVED else McpHeadline.UNKNOWN
    "changed_elsewhere" -> McpHeadline.CHANGED_ELSEWHERE
    "busy" -> McpHeadline.BUSY
    "invalid" -> McpHeadline.INVALID
    "write_failed" -> McpHeadline.WRITE_FAILED
    else -> McpHeadline.UNKNOWN
}

fun isSaved(result: McpApplyResult): Boolean = result.ok && result.outcome == "applied"

/** Whether this agent's part went well. */
fun isAgentFine(agent: McpAgentResult): Boolean = agent.status in setOf("ready", "unchanged", "written")

/** Agents whose file this call left changed (meant to stay or not): written, or written and
 *  not put back — `restore_skipped` (another program changed it since) / `restore_failed`. */
fun changedFiles(result: McpApplyResult): Boolean =
    result.agents.any { it.status in setOf("written", "restore_skipped", "restore_failed") }

/** Statuses whose backup copies the result must point at: what was written stayed. */
fun showsBackups(agent: McpAgentResult): Boolean = agent.status == "restore_skipped" || agent.status == "restore_failed"

// ─── The editor ───────────────────────────────────────────────────────

/** Per holder agent, the fingerprint of the definition an editor opened on. */
fun snapshotOf(group: McpDefinitionGroup): Map<String, String> =
    group.holders.filter { it.info.known }.associate { it.info.id to it.entry.fingerprint.orEmpty() }

enum class McpDrift { CHANGED, REMOVED }

/** Whether the definition being edited changed in some agent since the editor opened: another
 *  definition is there now ([McpDrift.CHANGED]), or the server is gone from it
 *  ([McpDrift.REMOVED]). Other entries of the same files are not the editor's business. */
fun editorDrift(snapshot: Map<String, String>, server: McpServer?): McpDrift? {
    var removed = false
    for ((agent, fingerprint) in snapshot) {
        val holder = server?.holders?.firstOrNull { it.info.id == agent }
        if (holder == null) {
            removed = true
            continue
        }
        if (holder.entry.fingerprint != fingerprint) return McpDrift.CHANGED
    }
    return if (removed) McpDrift.REMOVED else null
}

/** Why an agent cannot be ticked in the editor for [transport]: an existing server's name is
 *  final, so the rule for new names applies to agents that lack it. */
fun editorTargetBlock(model: McpModel, agent: String, transport: String, key: String, editing: Boolean): McpTargetBlock? {
    val info = model.agent(agent) ?: return McpTargetBlock.Agent(McpAgentBlock.UnknownAgent)
    return setTargetBlock(info, transport, key.ifEmpty { null }, model.rules, newKey = editing)
}

// ─── Paste ────────────────────────────────────────────────────────────

/** One pasted server: the name it is added under, and whether it is ticked. */
data class McpPasteChoice(val name: String, val chosen: Boolean)

/** A server comes ticked when it is one — unless the engine read it with changes (`invalid_headers`
 *  and the like, its own name aside): then ticking it is the user's explicit "use it as read". */
fun pasteChoicesOf(snippet: McpSnippet): List<McpPasteChoice> =
    snippet.servers.map { s ->
        McpPasteChoice(s.key.orEmpty(), s.definition != null && s.problems.all { it.code in setOf("key_invalid", "key_reserved") })
    }

sealed interface McpPasteIssue {
    data class Key(val problem: McpKeyProblem) : McpPasteIssue
    data object Repeated : McpPasteIssue
}

/** What stops a ticked server from being added. */
fun pasteIssue(snippet: McpSnippet, choices: List<McpPasteChoice>, index: Int, model: McpModel): McpPasteIssue? {
    val choice = choices.getOrNull(index) ?: return null
    if (!choice.chosen || snippet.servers.getOrNull(index)?.definition == null) return null
    val name = choice.name.trim()
    newKeyProblem(name, model.rules)?.let { return McpPasteIssue.Key(it) }
    val repeated = choices.withIndex().any { (i, other) ->
        i != index && other.chosen && snippet.servers.getOrNull(i)?.definition != null && other.name.trim() == name
    }
    return if (repeated) McpPasteIssue.Repeated else null
}

/** The agents a paste goes to by default: the installed ones codeg can write. */
fun defaultPasteTargets(model: McpModel): List<String> =
    model.agents.filter { it.known && it.installed == true && it.editBlock == null }.map { it.id }

/** Where one pasted server goes among [targets], and where not, and why. */
fun pasteTargetsFor(snippet: McpSnippet, index: Int, name: String, targets: List<String>, model: McpModel): Pair<List<String>, List<Pair<String, McpTargetBlock>>> {
    val definition = snippet.servers.getOrNull(index)?.definition ?: return emptyList<String>() to emptyList()
    val agents = mutableListOf<String>()
    val skipped = mutableListOf<Pair<String, McpTargetBlock>>()
    for (agent in targets) {
        val info = model.agent(agent)
        val block = if (info == null) McpTargetBlock.Agent(McpAgentBlock.UnknownAgent)
        else setTargetBlock(info, definition.mcpTransport, name.trim().ifEmpty { null }, model.rules)
        if (block != null) skipped += agent to block else agents += agent
    }
    return agents to skipped
}

/** Something ticked, nothing that stops it, and somewhere for each ticked server to go. */
fun pasteReady(snippet: McpSnippet, choices: List<McpPasteChoice>, targets: List<String>, model: McpModel): Boolean {
    var any = false
    for (index in snippet.servers.indices) {
        val choice = choices.getOrNull(index) ?: continue
        if (!choice.chosen || snippet.servers[index].definition == null) continue
        if (pasteIssue(snippet, choices, index, model) != null) return false
        if (pasteTargetsFor(snippet, index, choice.name, targets, model).first.isEmpty()) return false
        any = true
    }
    return any
}

/** A paste's ops: each ticked server's DEFINITION (never its other fields) to the chosen agents
 *  that can hold it. */
fun pasteOps(snippet: McpSnippet, choices: List<McpPasteChoice>, targets: List<String>, model: McpModel): List<McpOp> =
    snippet.servers.flatMapIndexed { index, server ->
        val choice = choices.getOrNull(index) ?: return@flatMapIndexed emptyList()
        val definition = server.definition ?: return@flatMapIndexed emptyList()
        if (!choice.chosen || pasteIssue(snippet, choices, index, model) != null) return@flatMapIndexed emptyList()
        setOps(choice.name.trim(), definition, pasteTargetsFor(snippet, index, choice.name, targets, model).first)
    }
