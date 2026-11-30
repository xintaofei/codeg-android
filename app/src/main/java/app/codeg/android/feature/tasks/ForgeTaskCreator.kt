package app.codeg.android.feature.tasks

import app.codeg.android.core.data.CapabilitySnapshot
import app.codeg.android.core.data.CapabilityState
import app.codeg.android.core.data.ConnectionChangedException
import app.codeg.android.core.data.FeatureUnavailableException
import app.codeg.android.core.data.ServerCapabilities
import app.codeg.android.core.data.ServerConnection
import app.codeg.android.core.data.ServerFeature
import app.codeg.android.core.model.AcpAgentInfo
import app.codeg.android.core.model.ForgeCreateResult
import app.codeg.android.core.model.ForgeIssueRow
import app.codeg.android.core.model.ForgeListQuery
import app.codeg.android.core.model.ForgeRemote
import app.codeg.android.core.model.ForgeSnapshotBody
import app.codeg.android.core.model.ForgeTaskDraftBody
import app.codeg.android.core.model.ForgeTaskSourceBody
import app.codeg.android.core.model.WorkTask
import app.codeg.android.core.network.CodegClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** Which list of the project's forge a picker shows. */
enum class ForgeTab(val wire: String) { ISSUES("issues"), PRS("prs") }

/** What the user wants done with an item (`ForgeScenario`); the first of a kind is its default. */
fun scenariosFor(isPr: Boolean): List<String> = if (isPr) listOf("review_fix", "review_only") else listOf("fix", "plan_first")

/** The trigger form for one picked item (desktop `ForgeStartDialog`). */
data class ForgeTrigger(
    val row: ForgeIssueRow,
    val scenario: String = scenariosFor(row.isPr).first(),
    val instruction: String = "",
    /** Comment the outcome back on the item: the dialog's box ships checked, and is always sent. */
    val writeback: Boolean = true,
    /** The task's own agent; null inherits the project's settings. */
    val agentType: String? = null,
    val creating: Boolean = false,
    /** A live task already handles the item: "create anyway" sends `force`. */
    val duplicate: WorkTask? = null,
    /** The project's origin is another repository than the item's. */
    val mismatch: ForgeRemote? = null,
    val mismatchNoRemote: Boolean = false,
    val error: Throwable? = null,
)

/** The "from an issue or pull request" sheet. */
data class ForgeCreateState(
    val folderId: Int,
    val remote: RemoteRead = RemoteRead.Loading,
    val tab: ForgeTab = ForgeTab.ISSUES,
    val query: String = "",
    val rows: List<ForgeIssueRow> = emptyList(),
    val page: Int = 0,
    val hasNext: Boolean = false,
    val loading: Boolean = false,
    val error: Throwable? = null,
    val trigger: ForgeTrigger? = null,
    val agents: List<AcpAgentInfo>? = null,
) {
    val forge: ForgeRemote? get() = (remote as? RemoteRead.Ready)?.remote?.takeIf { it.supported }
}

/**
 * `work_task_create_from_forge`'s draft for [trigger] in [folderId] on [remote]: the item's
 * coordinates and its list row's display snapshot only — the server derives everything trusted.
 */
fun forgeTaskDraft(folderId: Int, remote: ForgeRemote, trigger: ForgeTrigger, force: Boolean): ForgeTaskDraftBody {
    val row = trigger.row
    return ForgeTaskDraftBody(
        folderId = folderId,
        source = ForgeTaskSourceBody(
            kind = if (row.isPr) "pr" else "issue",
            provider = remote.provider,
            serverHost = remote.serverHost,
            ownerRepo = remote.ownerRepo,
            number = row.number,
        ),
        snapshot = ForgeSnapshotBody(title = row.title, body = row.body, labels = row.labels.map { it.name }, author = row.author),
        scenario = trigger.scenario.takeIf { it in scenariosFor(row.isPr) } ?: scenariosFor(row.isPr).first(),
        instruction = trigger.instruction.trim().takeIf { it.isNotEmpty() },
        writeback = trigger.writeback,
        agentType = trigger.agentType,
        force = force,
    )
}

/**
 * Lists a project's forge issues and pull requests (from its `origin`, as the server reads it) and
 * makes a to-do of one. Bound to the connection it was opened on; the create goes through the
 * board's gate. A created task is announced on [created].
 */
class ForgeTaskCreator(
    private val scope: CoroutineScope,
    private val capabilities: ServerCapabilities,
    private val clientFor: (ServerConnection) -> CodegClient,
    private val onCreated: () -> Unit = {},
) {
    private val _state = MutableStateFlow<ForgeCreateState?>(null)
    val state: StateFlow<ForgeCreateState?> = _state.asStateFlow()

    private val _created = MutableSharedFlow<Int>(extraBufferCapacity = 2, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val created: SharedFlow<Int> = _created.asSharedFlow()

    private var opened: CapabilitySnapshot? = null
    private var seq = 0L
    private var listJob: Job? = null

    init {
        scope.launch {
            capabilities.current.collect { now -> if (opened != null && opened?.identity != now.identity) close() }
        }
    }

    fun open(folderId: Int) {
        val snap = capabilities.snapshot() ?: return
        opened = snap
        seq += 1
        val id = seq
        _state.value = ForgeCreateState(folderId)
        scope.launch {
            val agents = runCatching { clientFor(snap.connection).acpListAgents() }.getOrNull() ?: return@launch
            update(id) { it.copy(agents = agents.filter { a -> a.enabled }) }
        }
        readRemote(id, folderId)
    }

    /** Another project: its own origin, its own list. */
    fun selectFolder(folderId: Int) {
        val s = _state.value ?: return
        if (s.trigger?.creating == true || s.folderId == folderId) return
        listJob?.cancel()
        _state.value = s.copy(folderId = folderId, remote = RemoteRead.Loading, rows = emptyList(), page = 0, hasNext = false, error = null, trigger = null)
        readRemote(seq, folderId)
    }

    private fun readRemote(id: Long, folderId: Int) {
        val snap = opened ?: return
        scope.launch {
            val read = try {
                RemoteRead.Ready(clientFor(snap.connection).folderForgeRemote(folderId))
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                RemoteRead.Failed
            }
            update(id) { if (it.folderId == folderId) it.copy(remote = read) else it }
            if ((read as? RemoteRead.Ready)?.remote?.supported == true) load(reset = true)
        }
    }

    fun selectTab(tab: ForgeTab) {
        val s = _state.value ?: return
        if (s.tab == tab) return
        _state.value = s.copy(tab = tab, rows = emptyList(), page = 0, hasNext = false)
        load(reset = true)
    }

    fun setQuery(q: String) {
        _state.value = _state.value?.copy(query = q)
    }

    /** Read the first page again (a new tab, a search), or the next one. */
    fun load(reset: Boolean) {
        val s = _state.value ?: return
        val snap = opened ?: return
        if (s.forge == null) return
        if (!reset && (s.loading || !s.hasNext)) return
        listJob?.cancel()
        val id = seq
        val page = if (reset) 1 else s.page + 1
        val folderId = s.folderId
        _state.value = s.copy(loading = true, error = null)
        listJob = scope.launch {
            val query = ForgeListQuery(tab = s.tab.wire, search = s.query.trim().takeIf { it.isNotEmpty() }, page = page)
            val result = try {
                Result.success(clientFor(snap.connection).forgeListIssues(folderId, query))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            }
            update(id) { now ->
                if (now.folderId != folderId || now.tab.wire != query.tab) return@update now
                result.fold(
                    onSuccess = { list ->
                        now.copy(
                            rows = if (reset) list.rows else now.rows + list.rows.filter { r -> now.rows.none { it.number == r.number } },
                            page = list.page,
                            hasNext = list.hasNext,
                            loading = false,
                        )
                    },
                    onFailure = { e -> now.copy(loading = false, error = e) },
                )
            }
        }
    }

    fun pick(row: ForgeIssueRow) {
        val s = _state.value ?: return
        _state.value = s.copy(trigger = ForgeTrigger(row))
    }

    /** Change the trigger form — not while it is creating. */
    fun editTrigger(transform: (ForgeTrigger) -> ForgeTrigger) {
        val s = _state.value ?: return
        val t = s.trigger ?: return
        if (t.creating) return
        _state.value = s.copy(trigger = transform(t))
    }

    /** Back from the form to the list. */
    fun unpick() {
        val s = _state.value ?: return
        if (s.trigger?.creating == true) return
        _state.value = s.copy(trigger = null)
    }

    fun dismiss() {
        if (_state.value?.trigger?.creating == true) return
        close()
    }

    private fun close() {
        seq += 1
        listJob?.cancel()
        opened = null
        _state.value = null
    }

    private fun update(id: Long, transform: (ForgeCreateState) -> ForgeCreateState) {
        if (id != seq) return
        _state.value = _state.value?.let(transform)
    }

    /** Create the to-do — [force] after a duplicate answer ("create anyway"). */
    fun create(force: Boolean = false) {
        val s = _state.value ?: return
        val trigger = s.trigger ?: return
        val remote = s.forge ?: return
        if (trigger.creating) return
        val first = opened ?: return
        val id = seq
        val draft = forgeTaskDraft(s.folderId, remote, trigger, force)
        _state.value = s.copy(trigger = trigger.copy(creating = true, error = null, duplicate = null, mismatch = null, mismatchNoRemote = false))
        scope.launch {
            try {
                val snap = capabilities.snapshot()?.takeIf { it.identity == first.identity } ?: throw ConnectionChangedException()
                val st = capabilities.state(ServerFeature.WORK_TASKS)
                if (st != CapabilityState.SUPPORTED) throw FeatureUnavailableException(ServerFeature.WORK_TASKS, st)
                val client = clientFor(snap.connection)
                val result = capabilities.gatedWrite(ServerFeature.WORK_TASKS, snap) { client.workTaskCreateFromForge(draft) }
                when (result) {
                    is ForgeCreateResult.Created -> {
                        if (id == seq) close()
                        onCreated()
                        _created.tryEmit(result.task.id)
                    }
                    is ForgeCreateResult.Duplicate -> updateTrigger(id) { it.copy(creating = false, duplicate = result.existing) }
                    is ForgeCreateResult.FolderMismatch -> updateTrigger(id) {
                        it.copy(creating = false, mismatch = result.folderRemote, mismatchNoRemote = result.folderRemote == null)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                updateTrigger(id) { it.copy(creating = false, error = e) }
            }
        }
    }

    private fun updateTrigger(id: Long, transform: (ForgeTrigger) -> ForgeTrigger) =
        update(id) { s -> s.trigger?.let { s.copy(trigger = transform(it)) } ?: s }
}
