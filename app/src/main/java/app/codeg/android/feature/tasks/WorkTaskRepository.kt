package app.codeg.android.feature.tasks

import app.codeg.android.core.data.CapabilitySnapshot
import app.codeg.android.core.data.CapabilityState
import app.codeg.android.core.data.ConnectionIdentity
import app.codeg.android.core.data.HubChannels
import app.codeg.android.core.data.ServerCapabilities
import app.codeg.android.core.data.ServerConnection
import app.codeg.android.core.data.ServerEventHub
import app.codeg.android.core.data.ServerFeature
import app.codeg.android.core.data.ServerRepository
import app.codeg.android.core.data.whileVisible
import app.codeg.android.core.model.FolderDetail
import app.codeg.android.core.model.WorkTask
import app.codeg.android.core.model.WorkTaskChange
import app.codeg.android.core.network.CodegClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonElement
import java.time.Instant
import javax.inject.Inject
import javax.inject.Singleton

/** What the board knows for one server session. */
data class BoardState(
    /** The server session ([app.codeg.android.core.data.Capabilities.session]) these rows are of. */
    val session: Long = 0,
    /** Every task (all folders, archived included); null until the first list of this session. */
    val tasks: List<WorkTask>? = null,
    val folders: List<FolderDetail> = emptyList(),
    val loading: Boolean = false,
    /** The last refresh's failure; the rows from before it stay shown. */
    val error: Throwable? = null,
    val lastUpdated: Instant? = null,
    /** When (the repository's clock, ms) the request behind [tasks] was issued — what settles a write acknowledged before it. */
    val listedAt: Long? = null,
) {
    val folderNames: Map<Int, String> get() = folders.associate { it.id to it.displayName }

    fun task(id: Int): WorkTask? = tasks?.firstOrNull { it.id == id }
}

/**
 * The board's rows, one server session at a time (sync plan §3.3, appendix E §E.3.3), shared by
 * the Activity board, a project's to-do tab and the task detail (which reads the list-only live
 * fields from here).
 *
 * - **Refresh**: the whole list (`work_task_list(null)`) — never patched per event. Triggers are
 *   debounced (300 ms after the last, at most 2 s after the first), and at most one list request
 *   is out at a time: one asked for meanwhile runs once after it, so a burst can neither starve
 *   the board nor let an older answer land after a newer one.
 * - **Live**: while any board view is visible ([setVisible]), every `task://changed` event,
 *   every reconnect, every 30 s while the socket is down and every 60 s while it is up refresh it.
 * - **Deleted elsewhere**: a `deleted` event drops the row at once and is announced on
 *   [deletions]; a list that was already out when it came cannot bring the row back.
 * - **Sessions**: a new server session (another connection, a newly confirmed version) clears
 *   everything; an answer for an older session is dropped. Nothing is fetched on a server known
 *   to be older than the board's minimum.
 */
@Singleton
class WorkTaskRepository internal constructor(
    private val scope: CoroutineScope,
    private val capabilities: ServerCapabilities,
    private val clientFor: (ServerConnection) -> CodegClient,
    /** `task://changed` payloads. */
    changes: Flow<JsonElement>,
    /** The hub's refetch triggers for the board, for the given visibility. */
    triggers: (visible: Flow<Boolean>) -> Flow<Unit>,
    private val now: () -> Long = System::currentTimeMillis,
) {
    @Inject constructor(
        repository: ServerRepository,
        capabilities: ServerCapabilities,
        hub: ServerEventHub,
    ) : this(
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
        capabilities = capabilities,
        clientFor = repository::client,
        changes = hub.channel(HubChannels.TASK_CHANGED),
        triggers = { visible -> boardTriggers(hub, visible) },
    )

    companion object {
        const val DEBOUNCE_MS = 300L
        const val DEBOUNCE_MAX_MS = 2_000L

        /** The board's cadence: events and reconnects, 30 s polls while the socket is down, 60 s while up. */
        fun boardTriggers(hub: ServerEventHub, visible: Flow<Boolean>): Flow<Unit> = whileVisible(
            visible,
            hub.refetchTriggers(setOf(HubChannels.TASK_CHANGED), pollWhileDownMs = 30_000, pollWhileUpMs = 60_000),
        )
    }

    private val lock = Any()
    private val _state = MutableStateFlow(BoardState())
    val state: StateFlow<BoardState> = _state.asStateFlow()

    private val _deletions = MutableSharedFlow<Int>(extraBufferCapacity = 16, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /** Ids of tasks deleted elsewhere (a `deleted` event), as they come. */
    val deletions: SharedFlow<Int> = _deletions.asSharedFlow()

    private val _changes = MutableSharedFlow<WorkTaskChange>(extraBufferCapacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /** Every `task://changed` event, parsed. */
    val taskChanges: SharedFlow<WorkTaskChange> = _changes.asSharedFlow()

    private val viewers = MutableStateFlow<Set<Any>>(emptySet())

    // Refresh coalescing — all under [lock].
    private var job: Job? = null
    private var fetching = false
    private var again = false
    private var lastRequestAt = 0L
    /** The folders should be listed (again) with the next list: never read yet this session, or possibly changed. */
    private var foldersStale = true
    /** List requests issued this session; a tombstone names the last one issued before it. */
    private var issued = 0L
    private val tombstones = HashMap<Int, Long>()

    init {
        scope.launch {
            capabilities.current.distinctUntilChangedBy { it.session }.collect { onSession(it.session, it.identity) }
        }
        scope.launch { changes.collect { onChange(WorkTaskChange.parse(it)) } }
        scope.launch { triggers(viewers.map { it.isNotEmpty() }).collect { request() } }
    }

    /** A board view ([owner]) became visible or hidden. The first becoming visible loads at once. */
    fun setVisible(owner: Any, visible: Boolean) {
        val before = viewers.value
        viewers.update { if (visible) it + owner else it - owner }
        if (visible && owner !in before) {
            // Coming (back) to a board: the project list may have changed since it was read.
            synchronized(lock) { foldersStale = true }
            request(immediate = _state.value.tasks == null)
        }
    }

    /** Refresh now (pull to refresh, after a write), the folders too — still one request at a time. */
    fun refreshNow() {
        synchronized(lock) { foldersStale = true }
        request(immediate = true)
    }

    /** Ask for a refresh; see the class doc for the coalescing. */
    fun request(immediate: Boolean = false) {
        synchronized(lock) {
            lastRequestAt = now()
            if (job?.isActive == true) {
                if (fetching || immediate) again = true
                return
            }
            job = scope.launch { run(immediate) }
        }
    }

    private suspend fun run(immediate: Boolean) {
        var skipDebounce = immediate
        while (true) {
            if (!skipDebounce) debounce()
            skipDebounce = false
            synchronized(lock) { fetching = true }
            try {
                fetchOnce()
            } finally {
                synchronized(lock) { fetching = false }
            }
            synchronized(lock) {
                if (!again) {
                    job = null
                    return
                }
                again = false
            }
        }
    }

    /** Wait until [DEBOUNCE_MS] passed since the last request, but no longer than [DEBOUNCE_MAX_MS] in all. */
    private suspend fun debounce() {
        val start = now()
        while (true) {
            val last = synchronized(lock) { lastRequestAt }
            val wait = minOf(last + DEBOUNCE_MS, start + DEBOUNCE_MAX_MS) - now()
            if (wait <= 0) return
            delay(wait)
        }
    }

    private suspend fun fetchOnce() {
        val snap = capabilities.snapshot() ?: return
        val session = snap.capabilities.session
        if (snap.capabilities.state(ServerFeature.WORK_TASKS) == CapabilityState.UNSUPPORTED) return
        val issuedAt = now()
        val (seq, needFolders) = synchronized(lock) {
            if (_state.value.session != session) return
            issued += 1
            val folders = foldersStale
            foldersStale = false
            issued to folders
        }
        _state.update { if (it.session == session) it.copy(loading = true) else it }
        val client = clientFor(snap.connection)
        val result = try {
            kotlinx.coroutines.coroutineScope {
                val folders = if (needFolders) async { runCatching { client.listFolders() }.getOrNull() } else null
                val tasks = client.workTaskList(null)
                Result.success(tasks to folders?.await())
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
        if (needFolders && result.getOrNull()?.second == null) synchronized(lock) { foldersStale = true }
        apply(snap, seq, issuedAt, result)
    }

    private fun apply(snap: CapabilitySnapshot, seq: Long, issuedAt: Long, result: Result<Pair<List<WorkTask>, List<FolderDetail>?>>) {
        synchronized(lock) {
            val session = snap.capabilities.session
            // An answer for a session that is gone: the rows it lists are another server's.
            if (!isLive(snap) || _state.value.session != session) return
            result.fold(
                onSuccess = { (tasks, folders) ->
                    val kept = tasks.filterNot { t -> tombstones[t.id]?.let { seq <= it } == true }
                    _state.update {
                        it.copy(
                            tasks = kept,
                            folders = folders ?: it.folders,
                            loading = false,
                            error = null,
                            lastUpdated = Instant.ofEpochMilli(now()),
                            listedAt = issuedAt,
                        )
                    }
                },
                onFailure = { e -> _state.update { it.copy(loading = false, error = e) } },
            )
        }
    }

    /** Whether [snap] is still the selected connection and server session. */
    fun isLive(snap: CapabilitySnapshot): Boolean =
        capabilities.isCurrent(snap) && capabilities.isCurrentSession(snap.capabilities.session)

    private var identity: ConnectionIdentity? = null

    /**
     * A new server session. Another connection starts from nothing; the same one with a newly
     * confirmed version keeps showing its rows while they are read again (every write re-reads its
     * task before sending anyway) — but nothing already out for the old session is applied.
     */
    private fun onSession(session: Long, now: ConnectionIdentity?) {
        synchronized(lock) {
            job?.cancel()
            job = null
            fetching = false
            again = false
            issued = 0
            tombstones.clear()
            foldersStale = true
            val sameServer = now != null && now == identity
            identity = now
            _state.value = if (sameServer) _state.value.copy(session = session, loading = false) else BoardState(session = session)
        }
        if (viewers.value.isNotEmpty()) request(immediate = true)
    }

    private fun onChange(change: WorkTaskChange) {
        _changes.tryEmit(change)
        if (change !is WorkTaskChange.Deleted) return
        synchronized(lock) {
            tombstones[change.id] = issued
            _state.update { s -> s.copy(tasks = s.tasks?.filterNot { it.id == change.id }) }
        }
        _deletions.tryEmit(change.id)
    }
}
