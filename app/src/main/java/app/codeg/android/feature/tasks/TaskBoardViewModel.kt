package app.codeg.android.feature.tasks

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.codeg.android.core.data.Capabilities
import app.codeg.android.core.data.CapabilityState
import app.codeg.android.core.data.ServerCapabilities
import app.codeg.android.core.data.ServerFeature
import app.codeg.android.core.data.ServerRepository
import app.codeg.android.core.datastore.TaskBoardFilterStore
import app.codeg.android.core.model.FolderDetail
import app.codeg.android.core.model.WorkTask
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.time.Instant
import javax.inject.Inject

/** What the board shows. */
data class TaskBoardUi(
    val board: BoardState = BoardState(),
    val view: BoardView = BoardView(BoardColumn.entries.associateWith { emptyList() }, null, false),
    val filter: TaskBoardFilter = TaskBoardFilter.DEFAULT,
    val query: String = "",
    /** The folder this board is fixed to (a project's to-do tab), or null. */
    val fixedFolderId: Int? = null,
    val folders: List<FolderDetail> = emptyList(),
    val mergeRanks: Map<Int, Int> = emptyMap(),
    /** Whether the board can be used at all: false on a server known to be too old. */
    val tooOld: Boolean = false,
    /** Whether writes are possible now; UNKNOWN while the version is being confirmed. */
    val writable: CapabilityState = CapabilityState.UNKNOWN,
    /** Every task needing the user (of the fixed folder, or all) — the 待办 segment's count, whatever the filters. */
    val attentionTotal: Int = 0,
) {
    val loaded: Boolean get() = board.tasks != null
    val isEmpty: Boolean get() = board.tasks?.none { fixedFolderId == null || it.folderId == fixedFolderId } == true
    val folderNames: Map<Int, String> get() = folders.associate { it.id to it.displayName }
}

/**
 * One board view — the Activity tab's 待办 segment (all folders, filter kept per server) or a
 * project's 待办 tab ([bind] with its folder). Rows come from the shared [WorkTaskRepository];
 * filtering and grouping run off the main thread; writes go through [TaskWrites].
 */
@HiltViewModel
class TaskBoardViewModel @Inject constructor(
    private val tasks: WorkTaskRepository,
    private val capabilities: ServerCapabilities,
    servers: ServerRepository,
    private val filters: TaskBoardFilterStore,
) : ViewModel() {

    val writes = TaskWrites(viewModelScope, capabilities, servers::client, tasks::refreshNow, rows = { tasks.state.value.tasks.orEmpty() })

    /** The project's (or the global) task settings sheet. */
    val settings = TaskSettingsEditor(viewModelScope, capabilities, servers::client, tasks::refreshNow)

    /** "From an issue or pull request". */
    val forge = ForgeTaskCreator(viewModelScope, capabilities, servers::client, tasks::refreshNow)

    private val fixedFolder = MutableStateFlow<Int?>(null)
    private var bound = false
    private val filter = MutableStateFlow(TaskBoardFilter.DEFAULT)
    private val query = MutableStateFlow("")
    /** The profile whose saved filter [filter] is, or null before it was read. */
    private var filterProfile: String? = null

    private data class Input(
        val board: BoardState,
        val filter: TaskBoardFilter,
        val query: String,
        val fixed: Int?,
        val caps: Capabilities,
    )

    val ui: StateFlow<TaskBoardUi> = combine(tasks.state, filter, query, fixedFolder, capabilities.current) { b, f, q, fx, c ->
        Input(b, f, q, fx, c)
    }.distinctUntilChanged().map { input ->
        val all = input.board.tasks.orEmpty()
        val folders = projectFolders(input.board.folders)
        val names = input.board.folderNames
        TaskBoardUi(
            board = input.board,
            view = buildBoardView(all, input.filter, input.query, names, input.fixed, Instant.now()),
            filter = input.filter,
            query = input.query,
            fixedFolderId = input.fixed,
            folders = folders,
            mergeRanks = mergeQueueRanks(all),
            tooOld = input.caps.isBelowMinimum || input.caps.state(ServerFeature.WORK_TASKS) == CapabilityState.UNSUPPORTED,
            writable = input.caps.state(ServerFeature.WORK_TASKS),
            attentionTotal = attentionCount(all, input.fixed),
        )
    }.flowOn(Dispatchers.Default).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), TaskBoardUi())

    init {
        viewModelScope.launch {
            tasks.state.distinctUntilChangedBy { it.session to it.listedAt }.collect { writes.onListUpdated(it.listedAt, it.session) }
        }
        viewModelScope.launch {
            capabilities.current.map { it.identity?.profileId }.distinctUntilChanged().collect { profile ->
                if (fixedFolder.value != null) return@collect
                filterProfile = null
                val saved = profile?.let { filters.filter(it) } ?: TaskBoardFilter.DEFAULT
                // A project's own board keeps its defaults, even when it was fixed during the read.
                if (fixedFolder.value != null) return@collect
                filter.value = saved
                filterProfile = profile
            }
        }
    }

    /** Fix this board to one project folder (its own tab); call once, before it is shown. */
    fun bind(fixedFolderId: Int?) {
        if (bound) return
        bound = true
        fixedFolder.value = fixedFolderId
        if (fixedFolderId != null) filter.value = TaskBoardFilter.DEFAULT
    }

    fun setVisible(visible: Boolean) = tasks.setVisible(this, visible)

    private val badgeOwner = Any()

    /** Keep the rows fresh for the 待办 segment's count while the Activity tab shows its other segment. */
    fun setBadgeVisible(visible: Boolean) = tasks.setVisible(badgeOwner, visible)

    fun refresh() = tasks.refreshNow()

    fun setQuery(q: String) {
        query.value = q
    }

    fun updateFilter(transform: (TaskBoardFilter) -> TaskBoardFilter) {
        val next = transform(filter.value)
        filter.value = next
        val profile = filterProfile ?: return
        if (fixedFolder.value != null) return
        viewModelScope.launch { filters.save(profile, next) }
    }

    /**
     * Move [task] up or down its folder's to-do column as [shown] when its menu opened — what the
     * re-list is compared with, never the column a refresh brought in since.
     */
    fun move(task: WorkTask, by: Int, shown: List<WorkTask>) {
        if (!ui.value.view.reorderable) return
        writes.move(task, by, shown)
    }

    override fun onCleared() {
        tasks.setVisible(this, false)
        tasks.setVisible(badgeOwner, false)
    }
}
