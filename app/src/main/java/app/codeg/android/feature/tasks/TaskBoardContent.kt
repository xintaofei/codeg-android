package app.codeg.android.feature.tasks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.FilterList
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.Inbox
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.Update
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Tab
import androidx.compose.material3.PrimaryScrollableTabRow
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.codeg.android.R
import app.codeg.android.core.data.CapabilityState
import app.codeg.android.core.data.ServerVersion
import app.codeg.android.core.designsystem.component.EmptyState
import app.codeg.android.core.designsystem.component.InlineError
import app.codeg.android.core.designsystem.component.LoadingView
import app.codeg.android.core.designsystem.theme.CodegTheme
import app.codeg.android.core.model.WorkTask
import app.codeg.android.core.network.userMessage
import kotlinx.coroutines.launch

/**
 * The to-do board: filters, the four columns (paged on a phone, side by side from 720 dp), the
 * cards and their confirmations. Hosted by the Activity tab's 待办 segment and a project's 待办
 * tab ([TaskBoardViewModel.bind] fixes the folder there).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TaskBoardContent(
    viewModel: TaskBoardViewModel,
    onOpenTask: (Int) -> Unit,
    onOpenConversation: (conversationId: Int, taskId: Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val ui by viewModel.ui.collectAsStateWithLifecycle()
    val pending by viewModel.writes.pending.collectAsStateWithLifecycle()
    val context = androidx.compose.ui.platform.LocalContext.current
    val openUrl = rememberOpenUrl()
    LifecycleStartEffect(viewModel) {
        viewModel.setVisible(true)
        onStopOrDispose { viewModel.setVisible(false) }
    }
    TaskWritesHost(viewModel.writes, ui.folders) { nav ->
        when (nav) {
            is TaskNavigation.OpenConversation -> onOpenConversation(nav.conversationId, nav.taskId)
            is TaskNavigation.Created, is TaskNavigation.Deleted -> Unit
        }
    }
    val settingsState by viewModel.settings.state.collectAsStateWithLifecycle()
    settingsState?.let { s -> TaskSettingsSheet(s, viewModel.settings, ui.folderNames[s.folderId]) }
    val forgeState by viewModel.forge.state.collectAsStateWithLifecycle()
    forgeState?.let { s -> ForgeCreateSheet(s, viewModel.forge, ui.folders, onOpenTask) }
    LaunchedEffect(viewModel) { viewModel.forge.created.collect(onOpenTask) }
    val colors = CodegTheme.colors
    Column(modifier.fillMaxSize()) {
        if (ui.tooOld) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                EmptyState(Icons.Rounded.Update, stringResource(R.string.board_title), stringResource(R.string.board_server_too_old, ServerVersion.MINIMUM.toString()))
            }
            return@Column
        }
        Toolbar(ui, viewModel)
        if (ui.writable == CapabilityState.UNKNOWN) {
            Text(
                stringResource(R.string.board_version_unconfirmed),
                fontSize = 12.sp,
                color = colors.textSecondary,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp),
            )
        }
        val error = ui.board.error
        when {
            !ui.loaded && error == null -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { LoadingView(stringResource(R.string.common_loading)) }
            !ui.loaded && error != null -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                InlineError(Icons.Rounded.Inbox, stringResource(R.string.board_load_failed), error.userMessage(context), viewModel::refresh, retryLabel = stringResource(R.string.common_retry))
            }
            ui.isEmpty -> PullToRefreshBox(isRefreshing = ui.board.loading, onRefresh = viewModel::refresh, modifier = Modifier.fillMaxSize()) {
                LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.Center) {
                    item {
                        EmptyState(
                            Icons.Rounded.Inbox,
                            stringResource(R.string.board_empty),
                            stringResource(R.string.board_empty_hint),
                            actionLabel = stringResource(R.string.board_new).takeIf { ui.writable == CapabilityState.SUPPORTED },
                            onAction = { viewModel.writes.openNew(ui.fixedFolderId ?: ui.view.effectiveFolder) },
                        )
                    }
                }
            }
            else -> {
                if (error != null) {
                    Text(
                        listOfNotNull(
                            ui.board.lastUpdated?.let { stringResource(R.string.board_last_updated, formatInstant(it)) },
                            error.userMessage(context),
                        ).joinToString(" · "),
                        fontSize = 12.sp,
                        color = colors.danger,
                        maxLines = 2,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp),
                    )
                }
                PullToRefreshBox(isRefreshing = ui.board.loading, onRefresh = viewModel::refresh, modifier = Modifier.fillMaxSize()) {
                    Columns(
                        ui, pending, onOpenTask,
                        onAction = { task, action -> dispatchTaskAction(viewModel.writes, task, action, openUrl) },
                        onMove = viewModel::move,
                        onBulk = { col, rows ->
                            if (col == BoardColumn.TODO) viewModel.writes.requestStartAll(ui.fixedFolderId ?: ui.view.effectiveFolder, rows)
                            else viewModel.writes.requestArchiveAll(rows)
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun Toolbar(ui: TaskBoardUi, viewModel: TaskBoardViewModel) {
    var filterOpen by remember { mutableStateOf(false) }
    var folderOpen by remember { mutableStateOf(false) }
    val colors = CodegTheme.colors
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        OutlinedTextField(
            value = ui.query,
            onValueChange = viewModel::setQuery,
            placeholder = { Text(stringResource(R.string.board_search_hint), fontSize = 14.sp) },
            leadingIcon = { Icon(Icons.Rounded.Search, null) },
            trailingIcon = if (ui.query.isNotEmpty()) { { IconButton(onClick = { viewModel.setQuery("") }) { Icon(Icons.Rounded.Close, null) } } } else null,
            singleLine = true,
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier.weight(1f),
        )
        if (ui.fixedFolderId == null) {
            Box {
                IconButton(onClick = { folderOpen = true }) {
                    Icon(Icons.Rounded.Folder, stringResource(R.string.board_filter_all_folders), tint = if (ui.view.effectiveFolder != null) colors.accent else colors.textSecondary)
                }
                DropdownMenu(expanded = folderOpen, onDismissRequest = { folderOpen = false }) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.board_filter_all_folders)) },
                        leadingIcon = { RadioButton(selected = ui.view.effectiveFolder == null, onClick = null) },
                        onClick = { folderOpen = false; viewModel.updateFilter { it.copy(folderId = null) } },
                    )
                    ui.folders.forEach { f ->
                        DropdownMenuItem(
                            text = { Text(f.displayName, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                            leadingIcon = { RadioButton(selected = ui.view.effectiveFolder == f.id, onClick = null) },
                            onClick = { folderOpen = false; viewModel.updateFilter { it.copy(folderId = f.id) } },
                        )
                    }
                }
            }
        }
        Box {
            val active = ui.filter.time != TaskTimeRange.ALL || ui.filter.showCanceled || ui.filter.showArchived
            IconButton(onClick = { filterOpen = true }) {
                Icon(Icons.Rounded.FilterList, stringResource(R.string.board_filter), tint = if (active) colors.accent else colors.textSecondary)
            }
            DropdownMenu(expanded = filterOpen, onDismissRequest = { filterOpen = false }) {
                Text(stringResource(R.string.board_filter_time), fontSize = 12.sp, color = colors.textTertiary, modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
                TaskTimeRange.entries.forEach { r ->
                    DropdownMenuItem(
                        text = { Text(stringResource(timeRangeRes(r))) },
                        leadingIcon = { RadioButton(selected = ui.filter.time == r, onClick = null) },
                        onClick = { viewModel.updateFilter { it.copy(time = r) } },
                    )
                }
                HorizontalDivider()
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.board_show_canceled)) },
                    leadingIcon = { Checkbox(checked = ui.filter.showCanceled, onCheckedChange = null) },
                    onClick = { viewModel.updateFilter { it.copy(showCanceled = !it.showCanceled) } },
                )
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.board_show_archived)) },
                    leadingIcon = { Checkbox(checked = ui.filter.showArchived, onCheckedChange = null) },
                    onClick = { viewModel.updateFilter { it.copy(showArchived = !it.showArchived) } },
                )
            }
        }
        IconButton(
            onClick = {
                val scope = ui.fixedFolderId ?: ui.view.effectiveFolder ?: GLOBAL_TASK_SETTINGS
                viewModel.settings.open(scope, ui.folders.firstOrNull { it.id == scope }?.defaultAgentType?.wire)
            },
            enabled = ui.writable == CapabilityState.SUPPORTED,
        ) { Icon(Icons.Rounded.Tune, stringResource(R.string.board_settings_title), tint = colors.textSecondary) }
        Box {
            var addOpen by remember { mutableStateOf(false) }
            val target = ui.fixedFolderId ?: ui.view.effectiveFolder ?: ui.folders.firstOrNull()?.id
            IconButton(onClick = { addOpen = true }, enabled = ui.writable == CapabilityState.SUPPORTED) {
                Icon(Icons.Rounded.Add, stringResource(R.string.board_new), tint = if (ui.writable == CapabilityState.SUPPORTED) colors.accent else colors.textTertiary)
            }
            DropdownMenu(expanded = addOpen, onDismissRequest = { addOpen = false }) {
                DropdownMenuItem(text = { Text(stringResource(R.string.board_new)) }, onClick = { addOpen = false; viewModel.writes.openNew(target) })
                if (target != null) {
                    DropdownMenuItem(text = { Text(stringResource(R.string.board_forge_title)) }, onClick = { addOpen = false; viewModel.forge.open(target) })
                }
            }
        }
    }
}

private fun timeRangeRes(r: TaskTimeRange): Int = when (r) {
    TaskTimeRange.DAY -> R.string.board_time_24h
    TaskTimeRange.WEEK -> R.string.board_time_7d
    TaskTimeRange.MONTH -> R.string.board_time_30d
    TaskTimeRange.ALL -> R.string.board_time_all
}

private fun columnTitleRes(c: BoardColumn): Int = when (c) {
    BoardColumn.TODO -> R.string.board_col_todo
    BoardColumn.IN_PROGRESS -> R.string.board_col_in_progress
    BoardColumn.ATTENTION -> R.string.board_col_attention
    BoardColumn.DONE -> R.string.board_col_done
}

private fun columnEmptyRes(c: BoardColumn): Int = when (c) {
    BoardColumn.TODO -> R.string.board_empty_col_todo
    BoardColumn.IN_PROGRESS -> R.string.board_empty_col_in_progress
    BoardColumn.ATTENTION -> R.string.board_empty_col_attention
    BoardColumn.DONE -> R.string.board_empty_col_done
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun Columns(
    ui: TaskBoardUi,
    pending: Set<Int>,
    onOpenTask: (Int) -> Unit,
    onAction: (WorkTask, TaskAction) -> Unit,
    onMove: (WorkTask, Int, List<WorkTask>) -> Unit,
    onBulk: (BoardColumn, List<WorkTask>) -> Unit,
) {
    val colors = CodegTheme.colors
    val wide = LocalConfiguration.current.screenWidthDp >= 720
    val columns = BoardColumn.entries
    if (wide) {
        Row(Modifier.fillMaxSize().padding(horizontal = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            columns.forEach { c ->
                Column(Modifier.weight(1f).fillMaxHeight()) {
                    ColumnHeader(c, ui)
                    ColumnList(c, ui, pending, onOpenTask, onAction, onMove, onBulk)
                }
            }
        }
        return
    }
    // Opens on "needs you" when it holds anything, else "in progress" — once per board.
    var initial by rememberSaveable { mutableStateOf<Int?>(null) }
    val start = initial ?: columns.indexOf(defaultColumn(ui.view)).also { initial = it }
    val pager = rememberPagerState(initialPage = start) { columns.size }
    val scope = rememberCoroutineScope()
    LaunchedEffect(pager.currentPage) { initial = pager.currentPage }
    Column(Modifier.fillMaxSize()) {
        PrimaryScrollableTabRow(selectedTabIndex = pager.currentPage, edgePadding = 8.dp, containerColor = androidx.compose.ui.graphics.Color.Transparent) {
            columns.forEachIndexed { i, c ->
                Tab(selected = pager.currentPage == i, onClick = { scope.launch { pager.animateScrollToPage(i) } }, text = {
                    val count = ui.view.columns[c].orEmpty().size
                    val accent = c == BoardColumn.ATTENTION && ui.view.attentionCount > 0
                    Text(
                        "${stringResource(columnTitleRes(c))} $count",
                        color = if (accent) colors.accent else if (pager.currentPage == i) colors.textPrimary else colors.textSecondary,
                        fontWeight = if (accent) FontWeight.SemiBold else FontWeight.Normal,
                    )
                })
            }
        }
        HorizontalPager(pager, Modifier.fillMaxSize()) { page ->
            ColumnList(columns[page], ui, pending, onOpenTask, onAction, onMove, onBulk)
        }
    }
}

@Composable
private fun ColumnHeader(c: BoardColumn, ui: TaskBoardUi) {
    val colors = CodegTheme.colors
    val count = ui.view.columns[c].orEmpty().size
    val accent = c == BoardColumn.ATTENTION && ui.view.attentionCount > 0
    Text(
        "${stringResource(columnTitleRes(c))} · $count",
        fontWeight = FontWeight.SemiBold,
        color = if (accent) colors.accent else colors.textPrimary,
        modifier = Modifier.padding(horizontal = 4.dp, vertical = 8.dp),
    )
}

@Composable
private fun ColumnList(
    c: BoardColumn,
    ui: TaskBoardUi,
    pending: Set<Int>,
    onOpenTask: (Int) -> Unit,
    onAction: (WorkTask, TaskAction) -> Unit,
    onMove: (WorkTask, Int, List<WorkTask>) -> Unit,
    onBulk: (BoardColumn, List<WorkTask>) -> Unit,
) {
    val colors = CodegTheme.colors
    val rows = ui.view.columns[c].orEmpty()
    // "Start all" only over the whole to-do column of the scope (no search, any time): it claims
    // every unplanned to-do there. "Archive all" takes the finished rows shown.
    val bulk = when {
        ui.writable != CapabilityState.SUPPORTED -> null
        c == BoardColumn.TODO && ui.query.isBlank() && ui.filter.time == TaskTimeRange.ALL && startAllTargets(rows).isNotEmpty() ->
            R.string.board_action_start_all
        c == BoardColumn.DONE && archiveAllTargets(rows).isNotEmpty() -> R.string.board_action_archive_all
        else -> null
    }
    val names = ui.folderNames
    val showFolder = ui.fixedFolderId == null && ui.view.effectiveFolder == null
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (bulk != null) {
            item("bulk") {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    androidx.compose.material3.TextButton(onClick = { onBulk(c, rows) }) { Text(stringResource(bulk)) }
                }
            }
        }
        if (rows.isEmpty()) {
            item("empty") {
                Text(
                    stringResource(if (ui.query.isBlank()) columnEmptyRes(c) else R.string.board_search_empty_column),
                    color = colors.textTertiary,
                    modifier = Modifier.fillMaxWidth().padding(24.dp),
                )
            }
        }
        items(rows, key = { it.id }) { task ->
            val reorder = c == BoardColumn.TODO && ui.view.reorderable && ui.writable == CapabilityState.SUPPORTED
            val folderRows = if (reorder) rows.filter { it.folderId == task.folderId } else emptyList()
            val index = folderRows.indexOfFirst { it.id == task.id }
            val set = taskActions(task).limitedTo(IMPLEMENTED_TASK_ACTIONS)
            // Writes pause while the version is unconfirmed or a write of this task is out; opening
            // the conversation never does.
            val canWrite = ui.writable == CapabilityState.SUPPORTED && task.id !in pending
            fun usable(a: TaskAction?) = a?.takeIf { canWrite || it.isRead }
            TaskCard(
                task = task,
                folderName = if (showFolder) names[task.folderId] else null,
                mergeRank = ui.mergeRanks[task.id],
                pending = task.id in pending,
                actions = set.all,
                swipe = swipeActions(set).let { SwipeActions(usable(it.start), usable(it.end)) },
                onOpen = { onOpenTask(task.id) },
                onAction = { a -> onAction(task, a) },
                moves = if (reorder) CardMoves(index > 0, index in 0 until folderRows.size - 1, rows) { by, column -> onMove(task, by, column) } else null,
                modifier = Modifier.animateItem(),
            )
        }
    }
}
