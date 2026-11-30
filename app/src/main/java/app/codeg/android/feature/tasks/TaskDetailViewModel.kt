package app.codeg.android.feature.tasks

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.codeg.android.core.data.CapabilitySnapshot
import app.codeg.android.core.data.CapabilityState
import app.codeg.android.core.data.HubChannels
import app.codeg.android.core.data.ServerCapabilities
import app.codeg.android.core.data.ServerEventHub
import app.codeg.android.core.data.ServerConnection
import app.codeg.android.core.data.ServerFeature
import app.codeg.android.core.data.ServerRepository
import app.codeg.android.core.data.whileVisible
import app.codeg.android.core.model.ForgeRemote
import app.codeg.android.core.model.WorkTask
import app.codeg.android.core.model.WorkTaskStatus
import app.codeg.android.core.model.WorkTaskChange
import app.codeg.android.core.model.WorkTaskChangedFile
import app.codeg.android.core.model.WorkTaskEvent
import app.codeg.android.core.network.ApiError
import app.codeg.android.core.network.CodegClient
import app.codeg.android.core.network.isWorkTaskNotFound
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

/** One diff being shown: a file's, or the whole task's ([file] null). */
data class TaskDiffState(val file: String?, val loading: Boolean = true, val text: String? = null, val error: Throwable? = null)

/** What the detail screen shows. */
data class TaskDetailUi(
    /** The task as `work_task_get` has it, with the list-only live fields taken from the board's rows. */
    val task: WorkTask? = null,
    val events: List<WorkTaskEvent> = emptyList(),
    val files: List<WorkTaskChangedFile>? = null,
    val loading: Boolean = true,
    val error: Throwable? = null,
    /** Deleted elsewhere (an event, or the server no longer knows it). */
    val deleted: Boolean = false,
    val diff: TaskDiffState? = null,
    val folderName: String? = null,
    /** Project folders (the editor's choices). */
    val folders: List<app.codeg.android.core.model.FolderDetail> = emptyList(),
    val writable: CapabilityState = CapabilityState.UNKNOWN,
    val tooOld: Boolean = false,
    /** The project's forge repository, read for an ordinary reviewed task (whether it can open a pull request). */
    val folderRemote: ForgeRemote? = null,
)

/**
 * The task detail page (`task/{id}`): the task, its timeline and its changed files, read again
 * on every `task://changed` that concerns it (and on reconnects and the board's polls), bound to
 * one server session at a time.
 */
@HiltViewModel
class TaskDetailViewModel internal constructor(
    savedStateHandle: SavedStateHandle,
    private val tasks: WorkTaskRepository,
    private val capabilities: ServerCapabilities,
    private val clientFor: (ServerConnection) -> CodegClient,
    hub: ServerEventHub,
) : ViewModel() {

    @Inject constructor(
        savedStateHandle: SavedStateHandle,
        tasks: WorkTaskRepository,
        capabilities: ServerCapabilities,
        servers: ServerRepository,
        hub: ServerEventHub,
    ) : this(savedStateHandle, tasks, capabilities, servers::client, hub)

    val taskId: Int = savedStateHandle.get<Int>("id") ?: -1

    val writes = TaskWrites(viewModelScope, capabilities, clientFor, {
        tasks.refreshNow()
        reload()
    }, rows = { tasks.state.value.tasks.orEmpty() })

    private val detail = MutableStateFlow(TaskDetailUi())
    private val visible = MutableStateFlow(false)
    /** The session [detail] was read under. */
    private var session: CapabilitySnapshot? = null
    private var loadJob: Job? = null
    private var diffJob: Job? = null

    val ui: StateFlow<TaskDetailUi> = combine(detail, tasks.state, capabilities.current) { d, board, caps ->
        val listed = board.task(taskId)
        d.copy(
            task = d.task?.let { t ->
                t.copy(latestProgress = listed?.latestProgress, compacting = listed?.compacting == true, backgroundWait = listed?.backgroundWait ?: t.backgroundWait)
            },
            folderName = d.task?.let { board.folderNames[it.folderId] },
            folders = projectFolders(board.folders),
            writable = caps.state(ServerFeature.WORK_TASKS),
            tooOld = caps.isBelowMinimum,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), TaskDetailUi())

    init {
        viewModelScope.launch {
            capabilities.current.distinctUntilChangedBy { it.session }.collect {
                session = capabilities.snapshot()
                detail.value = TaskDetailUi()
                reload()
            }
        }
        viewModelScope.launch {
            tasks.state.distinctUntilChangedBy { it.session to it.listedAt }.collect { writes.onListUpdated(it.listedAt, it.session) }
        }
        viewModelScope.launch {
            tasks.deletions.filter { it == taskId }.collect { detail.update { it.copy(deleted = true) } }
        }
        viewModelScope.launch {
            val concerns = hub.refetchTriggers(setOf(HubChannels.TASK_CHANGED), pollWhileDownMs = 30_000, pollWhileUpMs = 60_000) { m ->
                when (val c = WorkTaskChange.parse(m.payload)) {
                    is WorkTaskChange.Upsert -> c.id == taskId
                    is WorkTaskChange.Deleted -> false
                    else -> true
                }
            }
            whileVisible(visible, concerns).conflate().collect {
                reload()
                // At most one read a second: a running task emits an event per step.
                delay(EVENT_DEBOUNCE_MS)
            }
        }
    }

    fun setVisible(v: Boolean) {
        visible.value = v
        tasks.setVisible(this, v)
    }

    /**
     * Pull to refresh: the task, and the board's rows with the project list — the Edit sheet's
     * project picker reads that list, so a project added elsewhere shows up there too.
     */
    fun refresh() {
        tasks.refreshNow()
        reload()
    }

    /** Read the task, its timeline and its files again. One read at a time; a newer one replaces it. */
    fun reload() {
        val snap = session ?: capabilities.snapshot() ?: return
        if (detail.value.deleted) return
        loadJob?.cancel()
        // Stamped before it goes out: a write acknowledged before this read is settled by its answer.
        val issuedAt = writes.now()
        loadJob = viewModelScope.launch {
            val client = clientFor(snap.connection)
            try {
                val (task, events, files) = coroutineScope {
                    val t = async { client.workTaskGet(taskId) }
                    val e = async { runCatching { client.workTaskEvents(taskId) }.getOrNull() }
                    val f = async { runCatching { client.workTaskChangedFiles(taskId) }.getOrNull() }
                    Triple(t.await(), e.await(), f.await())
                }
                if (!isLive(snap)) return@launch
                detail.update { it.copy(task = task, events = events ?: it.events, files = files ?: it.files, loading = false, error = null) }
                writes.onListUpdated(issuedAt, snap.capabilities.session)
                if (task.status == WorkTaskStatus.Review && task.deliversToFolderRemote()) loadRemote(snap, task.folderId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!isLive(snap)) return@launch
                val gone = (e as? ApiError.Server)?.isWorkTaskNotFound == true
                detail.update { it.copy(loading = false, error = e.takeUnless { gone }, deleted = it.deleted || gone) }
            }
        }
    }

    /** The (session, folder) whose `origin` was read, once each. */
    private var remoteRead: Pair<Long, Int>? = null

    private fun loadRemote(snap: CapabilitySnapshot, folderId: Int) {
        val key = snap.capabilities.session to folderId
        if (remoteRead == key) return
        remoteRead = key
        viewModelScope.launch {
            val remote = runCatching { clientFor(snap.connection).folderForgeRemote(folderId) }.getOrNull()
            if (!isLive(snap)) return@launch
            detail.update { it.copy(folderRemote = remote) }
        }
    }

    /** Show [file]'s diff, or the whole task's with null. */
    fun openDiff(file: String?) {
        val snap = session ?: return
        diffJob?.cancel()
        detail.update { it.copy(diff = TaskDiffState(file)) }
        diffJob = viewModelScope.launch {
            val result = runCatching { clientFor(snap.connection).workTaskDiff(taskId, file) }
            if (!isLive(snap)) return@launch
            detail.update { d ->
                if (d.diff?.file != file) d
                else d.copy(diff = TaskDiffState(file, loading = false, text = result.getOrNull(), error = result.exceptionOrNull()))
            }
        }
    }

    fun closeDiff() {
        diffJob?.cancel()
        detail.update { it.copy(diff = null) }
    }

    private fun isLive(snap: CapabilitySnapshot): Boolean =
        capabilities.isCurrent(snap) && capabilities.isCurrentSession(snap.capabilities.session)

    override fun onCleared() {
        tasks.setVisible(this, false)
    }

    companion object {
        const val EVENT_DEBOUNCE_MS = 1_000L
    }
}
