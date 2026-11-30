package app.codeg.android.feature.settings.mcp

import app.codeg.android.core.data.CapabilitySnapshot
import app.codeg.android.core.data.CapabilityState
import app.codeg.android.core.data.ConnectionChangedException
import app.codeg.android.core.data.FeatureUnavailableException
import app.codeg.android.core.data.ServerCapabilities
import app.codeg.android.core.data.ServerConnection
import app.codeg.android.core.data.ServerFeature
import app.codeg.android.core.model.McpApplyResult
import app.codeg.android.core.model.McpEntry
import app.codeg.android.core.model.McpIssue
import app.codeg.android.core.model.McpOp
import app.codeg.android.core.model.McpSnippet
import app.codeg.android.core.model.mcpTransport
import app.codeg.android.core.network.CodegClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/** One agent's switch for one server. */
data class McpRowKey(val agent: String, val key: String)

/** A switch's save: in flight, or how it ended (kept until dismissed or the next flip). */
data class McpRowWrite(val saving: Boolean, val result: McpApplyResult? = null, val failure: Throwable? = null) {
    val saved: Boolean get() = result != null && isSaved(result)
}

/** A question a switch asks before it saves; [basis] is the agent's file as it was when the
 *  question was asked — what the user decided on. */
sealed interface McpRowQuestion {
    val row: McpRowKey
    val basis: String?

    /** No off flag: switching off removes the entry. */
    data class RemoveToDisable(override val row: McpRowKey, override val basis: String?) : McpRowQuestion

    /** The holders disagree: which definition the agent gets ([choices] are group indexes). */
    data class PickDefinition(override val row: McpRowKey, override val basis: String?, val choices: List<Int>, val definitions: List<JsonObject>) : McpRowQuestion

    /** A YAML file whose comments a save drops; [op] is what the switch would send. */
    data class CommentsLost(override val row: McpRowKey, override val basis: String?, val op: McpOp) : McpRowQuestion
}

enum class McpFlowStep { INPUT, CHECKING, REVIEW, SAVING, RESULT }

/** What stops a dialog's review before anything is sent. */
sealed interface McpInputProblem {
    data class Key(val problem: McpKeyProblem) : McpInputProblem

    /** The JSON (or pasted text) is no server definition; the engine's own codes. */
    data class Definition(val issues: List<McpIssue>) : McpInputProblem

    /** The editor's text names more than one server. */
    data object OneServer : McpInputProblem

    /** No ticked agent can take it. */
    data object NoTargets : McpInputProblem

    /** Nothing would change (an empty rename, nothing ticked). */
    data object NothingToDo : McpInputProblem

    /** The definition being edited changed elsewhere since the editor opened. */
    /** [observed]: the entries the warning was raised on — what "Keep my version" accepts. */
    data class Drift(
        val drift: McpDrift,
        val observed: Map<McpRowKey, List<McpEntry>> = emptyMap(),
        val observedPins: Map<String, McpPin> = emptyMap(),
    ) : McpInputProblem

    /** The entries these agents hold under the key changed since the dialog opened — one
     *  added, removed or redefined elsewhere: writing over them needs the user's say-so. */
    data class Conflict(
        val agents: List<String>,
        val observed: Map<McpRowKey, List<McpEntry>> = emptyMap(),
        /** These agents' files as the warning saw them (basis and every entry). */
        val observedPins: Map<String, McpPin> = emptyMap(),
        /** The file's hash moved since the dialog decided on it — maybe in a way the inventory
         *  does not show (a shadowed `[mcp.servers.<key>]` beside `[mcp_servers.<key>]`, say,
         *  which a remove would delete too). */
        val hidden: Boolean = false,
    ) : McpInputProblem

    /** The engine read the JSON, but not as written ([issues], e.g. `invalid_headers`):
     *  [definition] is what would be written. Needs fixing, or an explicit "use it as read". */
    data class Lossy(val issues: List<McpIssue>, val definition: JsonObject, val json: String) : McpInputProblem
}

/** One agent's config file as a dialog decided on it: its basis (hash) and every entry the
 *  inventory listed in it. A destructive op is pinned to it ([McpInputProblem.Conflict.hidden]). */
data class McpPin(val basis: String?, val entries: List<McpEntry>)

/** What the user put into a dialog — kept by the screen as a draft, handed over to review. */
sealed interface McpDialogInput {
    /** [acceptedLossyJson]: the exact text whose reading the user approved after seeing it
     *  ([McpInputProblem.Lossy]); an approval of other text counts for nothing.
     *  The reading is used only while [json] is still that text. */
    data class Editor(val key: String, val json: String, val targets: List<String>, val acceptedLossyJson: String? = null) : McpDialogInput
    data class Paste(val choices: List<McpPasteChoice>, val targets: List<String>) : McpDialogInput
    data class Rename(val newKey: String) : McpDialogInput
    data class Remove(val agents: List<String>) : McpDialogInput
}

/** A dialog's way to a save: the preflight, then the commit and its result. */
data class McpFlow(
    val step: McpFlowStep = McpFlowStep.INPUT,
    val input: McpDialogInput? = null,
    val plan: McpPlan? = null,
    val preflight: McpApplyResult? = null,
    val result: McpApplyResult? = null,
    val failure: Throwable? = null,
    val problem: McpInputProblem? = null,
    /** A file changed after it was read and the review was done again. */
    val changedElsewhere: Boolean = false,
    val request: Long = 0,
) {
    /** A preflight saying everything would be written — or a save the lock turned away. */
    val canCommit: Boolean
        get() = plan != null && when (step) {
            McpFlowStep.REVIEW -> preflight?.ok == true
            McpFlowStep.RESULT -> result?.outcome == "busy"
            else -> false
        }
}

sealed interface McpDialog {
    val id: Long
    val flow: McpFlow

    /** The inventory as the dialog opened on it (or as last accepted): what its writes were
     *  decided against. Every entry a set or remove would touch is compared with it before a
     *  newer basis is used ([McpInputProblem.Conflict]). */
    val baseline: McpModel?

    /** Entries the user said to write over, each as it was when they were warned: compared in
     *  place of the [baseline]'s. Everything else is still compared with the baseline. */
    val accepted: Map<McpRowKey, List<McpEntry>>

    /** Per agent, the file the user accepted at a warning — in place of the [baseline]'s. */
    val pinned: Map<String, McpPin>

    /** Add ([create]) or edit one definition of [key]. An edit applies by default to the agents
     *  holding that definition ([snapshot]: agent → fingerprint, what it opened on). */
    data class Editor(
        override val id: Long,
        val create: Boolean,
        val key: String,
        val initialJson: String,
        val initialTargets: List<String>,
        val letter: String?,
        val snapshot: Map<String, String>,
        override val baseline: McpModel? = null,
        override val accepted: Map<McpRowKey, List<McpEntry>> = emptyMap(),
        override val pinned: Map<String, McpPin> = emptyMap(),
        override val flow: McpFlow = McpFlow(),
    ) : McpDialog

    data class Paste(
        override val id: Long,
        val snippet: McpSnippet? = null,
        val parsing: Boolean = false,
        val parseFailure: Throwable? = null,
        override val baseline: McpModel? = null,
        override val accepted: Map<McpRowKey, List<McpEntry>> = emptyMap(),
        override val pinned: Map<String, McpPin> = emptyMap(),
        override val flow: McpFlow = McpFlow(),
    ) : McpDialog

    /** A rename keeps every definition as it is — but it is pinned to the files it was decided
     *  on like a remove: the engine renames a shadowed copy of the key too (and can delete
     *  one), so a file whose hash moved needs its own acknowledgement. */
    data class Rename(
        override val id: Long,
        val key: String,
        override val baseline: McpModel? = null,
        override val accepted: Map<McpRowKey, List<McpEntry>> = emptyMap(),
        override val pinned: Map<String, McpPin> = emptyMap(),
        override val flow: McpFlow = McpFlow(),
    ) : McpDialog

    /** [holders]: the agents it can be removed from now (all ticked at first). */
    data class Remove(
        override val id: Long,
        val key: String,
        val holders: List<String>,
        override val baseline: McpModel? = null,
        override val accepted: Map<McpRowKey, List<McpEntry>> = emptyMap(),
        override val pinned: Map<String, McpPin> = emptyMap(),
        override val flow: McpFlow = McpFlow(),
    ) : McpDialog
}

/** Everything the MCP page shows, for one server session ([generation]). */
data class McpPageState(
    val generation: Long = 0,
    val model: McpModel? = null,
    val loading: Boolean = false,
    /** The last read failed; an older [model] may still be shown. */
    val error: Throwable? = null,
    /** The server whose detail is open. */
    val selected: String? = null,
    val rows: Map<McpRowKey, McpRowWrite> = emptyMap(),
    val question: McpRowQuestion? = null,
    val dialog: McpDialog? = null,
)

/**
 * The MCP page on the engine (`mcp_inventory` / `mcp_apply` / `mcp_parse_snippet`, server ≥
 * 0.46.0), owned by one server session at a time like the provider page: the session is a
 * [CapabilitySnapshot] named by [app.codeg.android.core.data.Capabilities.session]; a new one
 * clears the inventory, the open detail, every question and dialog, and reads again. Every
 * request uses its session's own client, its answer is taken only while that session is the
 * server's, and a write is sent only for the session its rows were shown under
 * ([ServerCapabilities.gatedWrite]).
 *
 * The engine itself guards the files: every write carries each agent's `basis` (the file's
 * hash as it was read) and changes nothing when one differs (`changed_elsewhere`). So a switch
 * saves at once with the basis on show; a dialog first preflights, re-reading and asking again
 * once if a file changed; the commit sends the preflight's basis, and a file changed in between
 * sends the dialog back to review. Ops name only the agents the user chose and the key at hand;
 * an editor whose definition changed elsewhere since it opened stops and says so instead.
 * All-or-nothing holds for the checks before writing only: a write failing part-way may leave
 * files written, and the result shows `restore_skipped` / `restore_failed` with their backups.
 */
class McpPage(
    private val scope: CoroutineScope,
    private val capabilities: ServerCapabilities,
    private val clientFor: (ServerConnection) -> CodegClient,
) {
    private class Session(val snapshot: CapabilitySnapshot, val client: CodegClient) {
        val generation: Long get() = snapshot.capabilities.session

        /** Inventory reads requested; only the newest one's answer is shown. */
        var reads = 0L
    }

    private val lock = Any()
    private var session: Session? = null
    private var nextId = 0L

    private val _state = MutableStateFlow(McpPageState())
    val state: StateFlow<McpPageState> = _state.asStateFlow()

    init {
        scope.launch { capabilities.current.collect { transition() } }
    }

    private fun transition() {
        val started = synchronized(lock) {
            val snapshot = capabilities.snapshot()
            val generation = snapshot?.capabilities?.session ?: capabilities.current.value.session
            if (session?.generation == generation && (snapshot == null) == (session == null)) return
            session = snapshot?.let { Session(it, clientFor(it.connection)) }
            _state.value = McpPageState(generation = generation)
            session
        }
        started?.let { s -> scope.launch { read(s) } }
    }

    private fun isLive(s: Session): Boolean =
        synchronized(lock) { session === s } && capabilities.isCurrentSession(s.generation) && capabilities.isCurrent(s.snapshot)

    private fun apply(s: Session, block: (McpPageState) -> McpPageState): Boolean = synchronized(lock) {
        if (!isLive(s)) return false
        _state.update { if (it.generation == s.generation) block(it) else it }
        true
    }

    /** The session [generation] names, while it is the page's and the server's. */
    private fun sessionFor(generation: Long): Session {
        val s = synchronized(lock) { session }
        if (s == null || s.generation != generation || !isLive(s)) throw ConnectionChangedException()
        return s
    }

    private fun currentSession(): Session? = synchronized(lock) { session }?.takeIf(::isLive)

    // ─── Reading ──────────────────────────────────────────────────────

    /** Read the inventory again (a retry, `mcp://changed`, a reconnect). */
    fun reload() {
        currentSession()?.let { s -> scope.launch { read(s) } }
    }

    /**
     * Read the inventory for [s]. Shown only while it is the newest read of a live session;
     * returned either way (null on failure), so a flow that needs the files as they are after
     * a write can decide on what it read.
     */
    private suspend fun read(s: Session): McpModel? {
        if (capabilities.state(ServerFeature.MCP_ENGINE) == CapabilityState.UNSUPPORTED) {
            apply(s) { it.copy(loading = false, error = FeatureUnavailableException(ServerFeature.MCP_ENGINE, CapabilityState.UNSUPPORTED)) }
            return null
        }
        val n = synchronized(lock) { ++s.reads }
        apply(s) { it.copy(loading = true) }
        return try {
            val model = McpModel.of(s.client.mcpInventory())
            apply(s) { st ->
                if (synchronized(lock) { n != s.reads }) st
                else st.copy(model = model, loading = false, error = null, selected = st.selected?.takeIf { model.server(it) != null })
            }
            model
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Only codeg's own 501 says the route is missing; a proxy's bare 501 is an error.
            capabilities.markUnsupported("mcp_inventory", e, s.snapshot)
            apply(s) { st -> if (synchronized(lock) { n != s.reads }) st else st.copy(loading = false, error = e) }
            null
        }
    }

    // ─── The detail ───────────────────────────────────────────────────

    /** Open the detail of [key], a row shown under [generation]. */
    fun select(generation: Long, key: String?) {
        val s = runCatching { sessionFor(generation) }.getOrNull() ?: return
        apply(s) { it.copy(selected = key?.takeIf { k -> it.model?.server(k) != null }) }
    }

    fun dismissRow(row: McpRowKey) = _state.update { st -> st.copy(rows = st.rows.filterKeys { it != row || st.rows[it]?.saving == true }) }

    // ─── A switch ─────────────────────────────────────────────────────

    /**
     * Flip [agent]'s switch for [key], as the page rendered under [generation] showed it: an
     * on/off flag saves at once; switching off where there is no flag, choosing between
     * disagreeing definitions and a file whose comments a save drops ask first. Nothing for a
     * session that is gone, a row it does not list, or an agent with a save in flight.
     */
    fun flip(generation: Long, agent: String, key: String) {
        val s = runCatching { sessionFor(generation) }.getOrNull() ?: return
        val st = _state.value
        if (st.generation != generation) return
        val model = st.model ?: return
        val server = model.server(key) ?: return
        val info = model.agent(agent) ?: return
        if (st.rows.any { (row, w) -> row.agent == agent && w.saving }) return
        val row = McpRowKey(agent, key)
        val basis = model.inventory.agents.firstOrNull { it.agent == agent }?.config?.basis
        val action = switchOf(agentServerState(server, info, model.rules)).action ?: return
        val op: McpOp = when (action) {
            McpSwitchAction.Enable -> McpOp.SetEnabled(agent, key, true)
            McpSwitchAction.Disable -> McpOp.SetEnabled(agent, key, false)
            McpSwitchAction.RemoveToDisable -> {
                apply(s) { it.copy(question = McpRowQuestion.RemoveToDisable(row, basis)) }
                return
            }
            is McpSwitchAction.Add -> {
                if (action.choices.size > 1) {
                    apply(s) { it.copy(question = McpRowQuestion.PickDefinition(row, basis, action.choices, action.choices.map { i -> server.groups[i].definition })) }
                    return
                }
                // Only the definition is copied, never another agent's own fields.
                McpOp.Set(agent, key, server.groups[action.choices.single()].definition)
            }
        }
        if (info.inventory.config.commentsLostOnWrite) {
            apply(s) { it.copy(question = McpRowQuestion.CommentsLost(row, basis, op)) }
            return
        }
        writeRow(s, row, op, basis)
    }

    /** Answer the open question: [choice] is the group picked (PickDefinition only). */
    fun answer(generation: Long, confirmed: Boolean, choice: Int? = null) {
        val s = runCatching { sessionFor(generation) }.getOrNull() ?: return
        val q = _state.value.question ?: return
        apply(s) { it.copy(question = null) }
        if (!confirmed) return
        val op = when (q) {
            is McpRowQuestion.RemoveToDisable -> McpOp.Remove(q.row.agent, q.row.key)
            is McpRowQuestion.PickDefinition -> {
                val i = q.choices.indexOf(choice ?: return).takeIf { it >= 0 } ?: return
                McpOp.Set(q.row.agent, q.row.key, q.definitions[i])
            }
            is McpRowQuestion.CommentsLost -> q.op
        }
        writeRow(s, q.row, op, q.basis)
    }

    /** One op, to one agent, with the basis decided on: no preflight — the engine refuses it
     *  if the file changed — and the inventory read again whatever came of it. */
    private fun writeRow(s: Session, row: McpRowKey, op: McpOp, basis: String?) {
        if (!apply(s) { it.copy(rows = it.rows + (row to McpRowWrite(saving = true))) }) return
        scope.launch {
            val outcome = try {
                val result = capabilities.gatedWrite(ServerFeature.MCP_ENGINE, s.snapshot) {
                    s.client.mcpApply(basis?.let { mapOf(row.agent to it) }.orEmpty(), listOf(op), preflight = false)
                }
                McpRowWrite(saving = false, result = result)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                McpRowWrite(saving = false, failure = e)
            }
            apply(s) { it.copy(rows = if (outcome.saved) it.rows - row else it.rows + (row to outcome)) }
            read(s)
        }
    }

    // ─── Dialogs ──────────────────────────────────────────────────────

    private fun open(generation: Long, build: (McpModel, Long) -> McpDialog?): McpDialog? {
        val s = runCatching { sessionFor(generation) }.getOrNull() ?: return null
        val st = _state.value
        if (st.generation != generation) return null
        val model = st.model ?: return null
        val dialog = build(model, synchronized(lock) { ++nextId }) ?: return null
        return dialog.takeIf { apply(s) { it.copy(dialog = dialog) } }
    }

    /** A new server: a JSON template, ticked for the installed agents that can hold stdio. */
    fun openCreate(generation: Long): McpDialog? = open(generation) { model, id ->
        McpDialog.Editor(id, true, "", NEW_SERVER_TEMPLATE, defaultCreateTargets(model, "stdio"), null, emptyMap(), baseline = model)
    }

    /** One definition ([fingerprint]) of [key], for the agents holding it now. */
    fun openEdit(generation: Long, key: String, fingerprint: String): McpDialog? = open(generation) { model, id ->
        val server = model.server(key) ?: return@open null
        val group = server.groups.firstOrNull { it.fingerprint == fingerprint } ?: return@open null
        McpDialog.Editor(
            id, false, key, prettyJson(group.definition),
            group.holders.filter { it.info.known }.map { it.info.id }.distinct(),
            if (server.groups.size > 1) group.letter else null,
            snapshotOf(group),
            baseline = model,
        )
    }

    fun openPaste(generation: Long): McpDialog? = open(generation) { model, id -> McpDialog.Paste(id, baseline = model) }

    fun openRename(generation: Long, key: String): McpDialog? = open(generation) { model, id ->
        model.server(key)?.let { McpDialog.Rename(id, key, baseline = model) }
    }

    fun openRemove(generation: Long, key: String): McpDialog? = open(generation) { model, id ->
        editableHolders(model, key).takeIf { it.isNotEmpty() }?.let { McpDialog.Remove(id, key, it, baseline = model) }
    }

    fun closeDialog() = _state.update { it.copy(dialog = null) }

    /** Back from a review or result to what the user put in (their draft is the screen's). */
    fun backToInput(id: Long) = updateDialog(id) { d -> d.withFlow(McpFlow(input = d.flow.input)) }

    /**
     * The definition changed elsewhere and the user wants the new one: the editor starts over on
     * what the first of its agents now holds. False when none of them holds it any more.
     */
    fun reloadEditor(id: Long): Boolean {
        val st = _state.value
        val editor = st.dialog as? McpDialog.Editor ?: return false
        if (editor.id != id) return false
        val server = st.model?.server(editor.key) ?: return false
        val holder = server.holders.firstOrNull { it.info.id in editor.snapshot && it.group != null } ?: return false
        val group = server.groups[holder.group!!]
        val next = editor.copy(
            id = synchronized(lock) { ++nextId },
            initialJson = prettyJson(group.definition),
            initialTargets = group.holders.filter { it.info.known }.map { it.info.id }.distinct(),
            letter = if (server.groups.size > 1) group.letter else null,
            snapshot = snapshotOf(group),
            baseline = st.model,
            // A fresh start: no overwrite approval given for the discarded draft carries over.
            accepted = emptyMap(),
            pinned = emptyMap(),
            flow = McpFlow(),
        )
        _state.update { if (it.dialog?.id == id) it.copy(dialog = next) else it }
        return true
    }

    /**
     * The files changed elsewhere since the dialog opened and the user keeps their version: the
     * entries the warning named, as they were when it was raised, become what the dialog is
     * measured against for those entries alone (the save writes over them, as the user was
     * told). An editor's definition snapshot is rebased for the same entries.
     */
    fun keepMine(id: Long) = updateDialog(id) { d ->
        // Only what the warning showed: a further change since, or one to another agent, is
        // still compared at the next review.
        val (observed, pins) = when (val p = d.flow.problem) {
            is McpInputProblem.Conflict -> p.observed to p.observedPins
            is McpInputProblem.Drift -> p.observed to p.observedPins
            else -> return@updateDialog d
        }
        val cleared = d.flow.copy(problem = null)
        when (d) {
            is McpDialog.Editor -> {
                // The editor's definition snapshot follows the entries accepted, and only them.
                val rebased = d.snapshot.mapValues { (agent, fingerprint) ->
                    observed[McpRowKey(agent, d.key)]?.let { it.firstOrNull()?.fingerprint ?: "" } ?: fingerprint
                }.filterValues { it.isNotEmpty() }
                d.copy(snapshot = rebased, accepted = d.accepted + observed, pinned = d.pinned + pins, flow = cleared)
            }
            is McpDialog.Paste -> d.copy(accepted = d.accepted + observed, pinned = d.pinned + pins, flow = cleared)
            is McpDialog.Remove -> d.copy(accepted = d.accepted + observed, pinned = d.pinned + pins, flow = cleared)
            is McpDialog.Rename -> d.copy(accepted = d.accepted + observed, pinned = d.pinned + pins, flow = cleared)
        }
    }

    /** Read pasted text (`mcp_parse_snippet`, which writes nothing). */
    fun parsePaste(id: Long, text: String) {
        val s = currentSession() ?: return
        updateDialog(id) { (it as? McpDialog.Paste)?.copy(parsing = true, parseFailure = null) ?: it }
        scope.launch {
            val parsed = runCatchingNonCancel { s.client.mcpParseSnippet(text) }
            if (!isLive(s)) return@launch
            updateDialog(id) { d ->
                (d as? McpDialog.Paste)?.copy(parsing = false, snippet = parsed.getOrNull(), parseFailure = parsed.exceptionOrNull(), flow = McpFlow()) ?: d
            }
        }
    }

    /** Back from the servers a paste found to its text (the screen keeps the text). */
    fun editPasteText(id: Long) = updateDialog(id) { (it as? McpDialog.Paste)?.copy(snippet = null, parseFailure = null, flow = McpFlow()) ?: it }

    /**
     * Show what dialog [id] would write: plan its ops against the inventory on show and
     * preflight them. A file changed since it was read: read again and ask once more, saying so.
     */
    fun review(id: Long, input: McpDialogInput) {
        val s = currentSession() ?: return
        scope.launch { reviewIn(s, id, input, retry = true, changedElsewhere = false) }
    }

    private suspend fun reviewIn(s: Session, id: Long, input: McpDialogInput, retry: Boolean, changedElsewhere: Boolean) {
        val dialog = _state.value.dialog?.takeIf { it.id == id } ?: return
        val model = _state.value.model ?: return
        val request = synchronized(lock) { ++nextId }
        setFlow(s, id) { McpFlow(step = McpFlowStep.CHECKING, input = input, request = request, changedElsewhere = changedElsewhere) }
        fun current() = isLive(s) && _state.value.dialog?.let { it.id == id && it.flow.request == request } == true
        val plan = try {
            planFor(s, dialog, input, model)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (current()) setFlow(s, id) { it.copy(step = McpFlowStep.INPUT, failure = e) }
            return
        }
        if (!current()) return
        if (plan is Planned.Problem) {
            setFlow(s, id) { it.copy(step = McpFlowStep.INPUT, problem = plan.problem) }
            return
        }
        plan as Planned.Ops
        setFlow(s, id) { it.copy(plan = plan.plan) }
        val preflight = runCatchingNonCancel {
            capabilities.gatedWrite(ServerFeature.MCP_ENGINE, s.snapshot) {
                s.client.mcpApply(plan.plan.basis, plan.plan.ops, preflight = true)
            }
        }
        if (!current()) return
        val result = preflight.getOrElse { e ->
            setFlow(s, id) { it.copy(step = McpFlowStep.INPUT, failure = e) }
            return
        }
        if (result.outcome == "changed_elsewhere" && retry) {
            read(s)
            if (!current()) return
            reviewIn(s, id, input, retry = false, changedElsewhere = true)
            return
        }
        setFlow(s, id) { it.copy(step = McpFlowStep.REVIEW, preflight = result) }
    }

    private sealed interface Planned {
        data class Ops(val plan: McpPlan) : Planned
        data class Problem(val problem: McpInputProblem) : Planned
    }

    private suspend fun planFor(s: Session, dialog: McpDialog, input: McpDialogInput, model: McpModel): Planned {
        fun problem(p: McpInputProblem) = Planned.Problem(p)
        val ops: List<McpOp> = when {
            dialog is McpDialog.Editor && input is McpDialogInput.Editor -> {
                val key = if (dialog.create) input.key.trim() else dialog.key
                if (dialog.create) newKeyProblem(key, model.rules)?.let { return problem(McpInputProblem.Key(it)) }
                // The JSON as the engine reads it (a bare object, `{"mcpServers": …}`, TOML):
                // the first server's definition; its other fields are never written.
                val snippet = s.client.mcpParseSnippet(input.json)
                val described = snippet.servers.filter { it.definition != null }
                if (snippet.servers.size > 1) return problem(McpInputProblem.OneServer)
                val server = described.singleOrNull()
                val definition = server?.definition
                    ?: return problem(McpInputProblem.Definition(snippet.problems + snippet.servers.flatMap { it.problems }))
                // Read, but not as written (headers given as an array, …): never saved silently.
                val lossy = (snippet.problems + server.problems).filter { it.code !in NAME_CODES }
                if (lossy.isNotEmpty() && input.acceptedLossyJson != input.json) {
                    return problem(McpInputProblem.Lossy(lossy, definition, input.json))
                }
                if (!dialog.create) editorDrift(dialog.snapshot, model.server(key))?.let { drift ->
                    val observed = dialog.snapshot.keys.associate { agent -> McpRowKey(agent, key) to entriesAt(model, agent, key) }
                    // Accepting the redefinition accepts the entries only — never the file's hash,
                    // whose change (a shadowed definition alongside) is its own question below.
                    return problem(McpInputProblem.Drift(drift, observed))
                }
                val targets = input.targets.distinct().filter { editorTargetBlock(model, it, definition.mcpTransport, key, editing = !dialog.create) == null }
                if (targets.isEmpty()) return problem(McpInputProblem.NoTargets)
                setOps(key, definition, targets)
            }
            dialog is McpDialog.Paste && input is McpDialogInput.Paste -> {
                val snippet = dialog.snippet ?: return problem(McpInputProblem.NothingToDo)
                if (!pasteReady(snippet, input.choices, input.targets, model)) return problem(McpInputProblem.NothingToDo)
                pasteOps(snippet, input.choices, input.targets, model)
            }
            dialog is McpDialog.Rename && input is McpDialogInput.Rename -> {
                val newKey = input.newKey.trim()
                if (newKey.isEmpty() || newKey == dialog.key) return problem(McpInputProblem.NothingToDo)
                newKeyProblem(newKey, model.rules)?.let { return problem(McpInputProblem.Key(it)) }
                renameOps(dialog.key, newKey, editableHolders(model, dialog.key))
            }
            dialog is McpDialog.Remove && input is McpDialogInput.Remove -> {
                val removable = editableHolders(model, dialog.key)
                removeOps(dialog.key, input.agents.filter { it in removable }.distinct())
            }
            else -> emptyList()
        }
        if (ops.isEmpty()) return problem(McpInputProblem.NothingToDo)
        // Every entry a set or remove reaches must be as the dialog saw it: one added, removed
        // or redefined elsewhere since (even under an agent the user ticked that lacked it) is
        // not written over on the strength of a newer hash.
        // A remove compares the WHOLE entry (a desktop edit of a field beside the definition,
        // `tool_timeout_sec` say, leaves the fingerprint alone but would still be deleted); a set
        // keeps the agent's own fields, so its definition and presence are what count.
        dialog.baseline?.let { base ->
            val changed = ops.filter { it is McpOp.Set || it is McpOp.Remove }.filter { op ->
                val row = McpRowKey(op.agent, op.key)
                val was = dialog.accepted[row] ?: entriesAt(base, op.agent, op.key)
                val now = entriesAt(model, op.agent, op.key)
                if (op is McpOp.Remove) was != now else was.map { it.fingerprint } != now.map { it.fingerprint }
            }
            if (changed.isNotEmpty()) {
                val observed = changed.associate { McpRowKey(it.agent, it.key) to entriesAt(model, it.agent, it.key) }
                // A visible change only: keeping my version accepts these entries, not the files'
                // new hashes — a hidden change that came with them is asked about on its own.
                return problem(McpInputProblem.Conflict(changed.map { it.agent }.distinct(), observed))
            }
            // A destructive op (a remove, a rename, a set replacing an entry) is pinned to the file the
            // dialog decided on: ANY move of the target agent's file hash since then needs the
            // user's say-so for that agent and key — whatever else visibly changed in the same
            // file, a change the inventory does not show (a shadowed definition of the key, which
            // the engine would delete or rewrite too) may have come with it.
            val destructive = ops.filter {
                it is McpOp.Remove || it is McpOp.Rename || (it is McpOp.Set && entriesAt(model, it.agent, it.key).isNotEmpty())
            }
            val hidden = destructive.map { it.agent }.distinct().filter { agent ->
                val was = dialog.pinned[agent] ?: pinOf(base, agent)
                val now = pinOf(model, agent)
                now.basis != was.basis
            }
            if (hidden.isNotEmpty()) {
                val observed = destructive.filter { it.agent in hidden }.associate { McpRowKey(it.agent, it.key) to entriesAt(model, it.agent, it.key) }
                return problem(McpInputProblem.Conflict(hidden, observed, hidden.associateWith { pinOf(model, it) }, hidden = true))
            }
        }
        return Planned.Ops(planOf(ops, model.inventory))
    }

    /**
     * Save what the review showed, with the basis the preflight found. A file changed in
     * between writes nothing: the inventory is read again and the review done once more (an
     * editor whose definition changed stops instead). A busy lock can be retried from here.
     */
    fun commit(id: Long) {
        val s = currentSession() ?: return
        val dialog = _state.value.dialog?.takeIf { it.id == id } ?: return
        val flow = dialog.flow
        if (!flow.canCommit) return
        val plan = flow.plan ?: return
        val agents = plan.agents
        if (_state.value.rows.any { (row, w) -> w.saving && row.agent in agents }) return
        val basis = commitBasis(plan, flow.preflight)
        val request = synchronized(lock) { ++nextId }
        setFlow(s, id) { it.copy(step = McpFlowStep.SAVING, failure = null, request = request) }
        scope.launch {
            val outcome = runCatchingNonCancel {
                capabilities.gatedWrite(ServerFeature.MCP_ENGINE, s.snapshot) { s.client.mcpApply(basis, plan.ops, preflight = false) }
            }
            val fresh = read(s)
            if (!isLive(s) || _state.value.dialog?.let { it.id == id && it.flow.request == request } != true) return@launch
            val result = outcome.getOrElse { e ->
                setFlow(s, id) { it.copy(step = McpFlowStep.RESULT, result = null, failure = e) }
                return@launch
            }
            if (result.outcome == "changed_elsewhere") {
                val editor = dialog as? McpDialog.Editor
                val drift = if (editor != null && !editor.create) editorDrift(editor.snapshot, fresh?.server(editor.key)) else null
                if (drift != null) {
                    val observed = fresh?.let { m -> editor!!.snapshot.keys.associate { agent -> McpRowKey(agent, editor.key) to entriesAt(m, agent, editor.key) } }.orEmpty()
                    setFlow(s, id) { it.copy(step = McpFlowStep.INPUT, problem = McpInputProblem.Drift(drift, observed)) }
                    return@launch
                }
                val input = flow.input ?: return@launch
                reviewIn(s, id, input, retry = true, changedElsewhere = true)
                return@launch
            }
            setFlow(s, id) { it.copy(step = McpFlowStep.RESULT, result = result) }
            if (isSaved(result)) followSave(s, dialog, flow.input, fresh)
        }
    }

    /** After a save the detail follows what was saved: the new server, the new name — or
     *  nothing once the server is gone from every agent. */
    private fun followSave(s: Session, dialog: McpDialog, input: McpDialogInput?, fresh: McpModel?) {
        val target = when {
            dialog is McpDialog.Editor && dialog.create && input is McpDialogInput.Editor -> input.key.trim()
            dialog is McpDialog.Rename && input is McpDialogInput.Rename -> input.newKey.trim()
            dialog is McpDialog.Remove -> dialog.key
            else -> return
        }
        apply(s) { it.copy(selected = target.takeIf { k -> (fresh ?: it.model)?.server(k) != null }) }
    }

    private fun setFlow(s: Session, id: Long, block: (McpFlow) -> McpFlow) {
        apply(s) { st -> st.dialog?.takeIf { it.id == id }?.let { st.copy(dialog = it.withFlow(block(it.flow))) } ?: st }
    }

    private fun updateDialog(id: Long, block: (McpDialog) -> McpDialog) =
        _state.update { st -> st.dialog?.takeIf { it.id == id }?.let { st.copy(dialog = block(it)) } ?: st }

    companion object {
        /** A pasted entry's own name problems: no concern of the editor, whose key is its own. */
        private val NAME_CODES = setOf("key_invalid", "key_reserved")

        /** What [agent] holds under [key] in [model], whole, for comparing two reads; empty when
         *  it holds none. */
        private fun entriesAt(model: McpModel, agent: String, key: String): List<McpEntry> =
            model.agent(agent)?.inventory?.entries.orEmpty().filter { it.key == key }

        /** [agent]'s file in [model]: its basis and every entry listed in it. */
        private fun pinOf(model: McpModel, agent: String): McpPin {
            val inv = model.agent(agent)?.inventory
            return McpPin(inv?.config?.basis, inv?.entries.orEmpty())
        }

        const val NEW_SERVER_TEMPLATE = "{\n  \"type\": \"stdio\",\n  \"command\": \"\",\n  \"args\": []\n}"

        private val pretty = Json { prettyPrint = true; prettyPrintIndent = "  " }

        /** A definition as the editor shows it: plain text, secrets and all (U6). */
        fun prettyJson(definition: JsonObject): String = pretty.encodeToString(JsonObject.serializer(), definition)

        private inline fun <T> runCatchingNonCancel(block: () -> T): Result<T> = try {
            Result.success(block())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }
}

private fun McpDialog.withFlow(flow: McpFlow): McpDialog = when (this) {
    is McpDialog.Editor -> copy(flow = flow)
    is McpDialog.Paste -> copy(flow = flow)
    is McpDialog.Rename -> copy(flow = flow)
    is McpDialog.Remove -> copy(flow = flow)
}
