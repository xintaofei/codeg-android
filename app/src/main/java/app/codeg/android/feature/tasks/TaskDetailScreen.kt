package app.codeg.android.feature.tasks

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Inbox
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.codeg.android.R
import app.codeg.android.core.data.CapabilityState
import app.codeg.android.core.designsystem.component.AgentIcon
import app.codeg.android.core.designsystem.component.EmptyState
import app.codeg.android.core.designsystem.component.InlineError
import app.codeg.android.core.designsystem.component.LoadingView
import app.codeg.android.core.designsystem.diff.DiffView
import app.codeg.android.core.designsystem.diff.UnifiedDiff
import app.codeg.android.core.designsystem.theme.CodegTheme
import app.codeg.android.core.model.AgentType
import app.codeg.android.core.model.WorkTask
import app.codeg.android.core.model.WorkTaskChangedFile
import app.codeg.android.core.model.WorkTaskEvent
import app.codeg.android.core.model.WorkTaskStatus
import app.codeg.android.core.network.userMessage

/**
 * A to-do's page (`task/{id}`, `codeg://task/<id>`): header, actions, live line, problem,
 * result, changed files and their diff, conversation, description, timeline, details.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TaskDetailScreen(
    onBack: () -> Unit,
    onOpenConversation: (conversationId: Int, taskId: Int) -> Unit,
    viewModel: TaskDetailViewModel = hiltViewModel(),
) {
    val ui by viewModel.ui.collectAsStateWithLifecycle()
    val pending by viewModel.writes.pending.collectAsStateWithLifecycle()
    val colors = CodegTheme.colors
    val context = LocalContext.current
    val openUrl = rememberOpenUrl()
    LifecycleStartEffect(viewModel) {
        viewModel.setVisible(true)
        onStopOrDispose { viewModel.setVisible(false) }
    }
    TaskWritesHost(viewModel.writes, ui.folders) { nav ->
        when (nav) {
            is TaskNavigation.OpenConversation -> onOpenConversation(nav.conversationId, nav.taskId)
            is TaskNavigation.Deleted -> if (nav.taskId == viewModel.taskId) onBack()
            is TaskNavigation.Created -> Unit
        }
    }
    val task = ui.task
    Scaffold(
        containerColor = Color.Transparent,
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        topBar = {
            TopAppBar(
                title = { Text(task?.title ?: "#${viewModel.taskId}", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = {
                    IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, stringResource(R.string.common_back), tint = colors.textPrimary) }
                },
                actions = { if (task != null && !ui.deleted) MoreMenu(task, ui, viewModel.writes, openUrl) },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.Transparent, titleContentColor = colors.textPrimary),
            )
        },
    ) { padding ->
        Box(Modifier.padding(padding).fillMaxSize()) {
            when {
                ui.deleted -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    EmptyState(Icons.Rounded.DeleteOutline, stringResource(R.string.error_work_task_not_found), "", actionLabel = stringResource(R.string.common_back), onAction = onBack)
                }
                task == null && ui.error != null -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    InlineError(Icons.Rounded.Inbox, stringResource(R.string.board_detail_load_failed), ui.error!!.userMessage(context), viewModel::reload, retryLabel = stringResource(R.string.common_retry))
                }
                task == null -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { LoadingView(stringResource(R.string.common_loading)) }
                else -> PullToRefreshBox(isRefreshing = false, onRefresh = viewModel::refresh, modifier = Modifier.fillMaxSize()) {
                    DetailBody(task, ui, task.id in pending, viewModel, onAction = { a -> dispatchTaskAction(viewModel.writes, task, a, openUrl) })
                }
            }
        }
    }
    ui.diff?.let { DiffDialog(it, viewModel::closeDiff) }
}

@Composable
private fun MoreMenu(task: WorkTask, ui: TaskDetailUi, writes: TaskWrites, openUrl: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    val menu = taskActions(task).limitedTo(IMPLEMENTED_TASK_ACTIONS).menu
    if (menu.isEmpty()) return
    Box {
        IconButton(onClick = { open = true }) { Icon(Icons.Rounded.MoreVert, stringResource(R.string.board_action_more)) }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            menu.forEach { a ->
                DropdownMenuItem(
                    text = { Text(stringResource(actionLabelRes(a, task, ui.folderRemote?.provider))) },
                    leadingIcon = { Icon(actionIcon(a), null) },
                    enabled = ui.writable == CapabilityState.SUPPORTED,
                    onClick = { open = false; dispatchTaskAction(writes, task, a, openUrl) },
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DetailBody(task: WorkTask, ui: TaskDetailUi, pending: Boolean, viewModel: TaskDetailViewModel, onAction: (TaskAction) -> Unit) {
    val colors = CodegTheme.colors
    val live = liveNote(task)
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        // 1. Header.
        item("header") {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TaskStatusChip(task)
                    Text("#${task.id}", color = colors.textTertiary, fontSize = 12.sp)
                    ui.folderName?.let { Text(it, color = colors.textSecondary, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                }
                Text(task.title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, color = colors.textPrimary)
                task.agent?.let { a ->
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        AgentIcon(a, size = 14.dp)
                        Text(a.displayName, fontSize = 12.sp, color = colors.textSecondary)
                    }
                }
                val branch = listOfNotNull(task.baseBranch, task.workBranch).joinToString(" → ")
                if (branch.isNotEmpty()) Text(branch, fontFamily = FontFamily.Monospace, fontSize = 12.sp, color = colors.textSecondary)
                task.sourceLabel()?.let { label ->
                    val url = task.sourceMeta?.let { sourceItems(it).firstOrNull()?.url }
                    LinkText(label, url)
                }
                task.pullRequestUrl()?.let { LinkText(stringResource(R.string.board_detail_pull_request), it) }
            }
        }
        // 2. Actions.
        item("actions") { ActionBar(task, ui, pending, onAction) }
        // 3. Live line.
        live?.let { note ->
            item("live") {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(note, color = colors.textSecondary, fontSize = 13.sp)
                    task.backgroundWait?.tasks?.takeIf { it.isNotEmpty() }?.let { list ->
                        Text(stringResource(R.string.board_detail_background_tasks), fontSize = 12.sp, color = colors.textTertiary)
                        list.forEach { Text("• $it", fontSize = 12.sp, color = colors.textSecondary) }
                    }
                }
            }
        }
        // 4. Problem.
        if (task.lastError != null || task.failureReason != null) {
            item("problem") {
                Section(stringResource(R.string.board_detail_problem)) {
                    task.failureReason?.let { Text(it, fontSize = 12.sp, color = colors.textTertiary) }
                    task.lastError?.let { SelectionContainer { Text(it, color = colors.danger, fontSize = 13.sp) } }
                }
            }
        }
        // 5. Result.
        if (task.resultSummary != null || task.verdict != null || task.preflight != null) {
            item("result") {
                Section(stringResource(R.string.board_detail_result)) {
                    task.verdict?.let { Text("${stringResource(R.string.board_detail_verdict)}: $it", fontSize = 12.sp, color = colors.textSecondary) }
                    task.resultSummary?.let { SelectionContainer { Text(it, color = colors.textPrimary, fontSize = 13.sp) } }
                    preflightLine(task)?.let { (line, _) ->
                        Text("${stringResource(R.string.board_detail_preflight)}: $line", fontSize = 12.sp, color = colors.textSecondary)
                        task.preflight?.string("output_tail")?.takeIf { task.preflight.string("status") == "failed" }?.let {
                            Text(it, fontFamily = FontFamily.Monospace, fontSize = 11.sp, color = colors.textSecondary, maxLines = 20)
                        }
                    }
                }
            }
        }
        // 6. Changed files (only while there is a worktree).
        if (!task.isWorktreeGone()) {
            item("files") { FilesSection(ui.files, onOpen = viewModel::openDiff) }
        }
        // 7. Conversation selection (0.48+, read-only).
        task.conversationSelection?.let { sel ->
            item("selection") {
                Section(stringResource(R.string.board_detail_selection_title)) {
                    sel.agentType?.let { Text(AgentType.fromWire(it).displayName, fontSize = 13.sp, color = colors.textPrimary) }
                    if (sel.configValues.isEmpty()) Text(stringResource(R.string.board_detail_selection_empty), fontSize = 12.sp, color = colors.textSecondary)
                    sel.configValues.forEach { (k, v) -> Text("$k: $v", fontSize = 12.sp, color = colors.textSecondary) }
                    if (sel.legacy) Text(stringResource(R.string.board_detail_selection_legacy), fontSize = 12.sp, color = colors.textTertiary)
                    Text(stringResource(R.string.board_detail_selection_hint), fontSize = 12.sp, color = colors.textTertiary)
                }
            }
        }
        // 8. Description.
        if (task.displayText.isNotBlank()) {
            item("description") {
                Section(stringResource(R.string.board_detail_description)) {
                    SelectionContainer { Text(task.displayText, color = colors.textPrimary, fontSize = 13.sp) }
                }
            }
        }
        // 9. Timeline.
        item("timeline") { Timeline(ui.events) }
        // 10. Details.
        item("info") { InfoSection(task) }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ActionBar(task: WorkTask, ui: TaskDetailUi, pending: Boolean, onAction: (TaskAction) -> Unit) {
    val colors = CodegTheme.colors
    val set = taskActions(task, ui.folderRemote?.supported == true).limitedTo(IMPLEMENTED_TASK_ACTIONS)
    if (set.primary == null && set.secondaries.isEmpty()) return
    val canWrite = ui.writable == CapabilityState.SUPPORTED && !pending
    // Opening the conversation or the pull request is a read: never paused.
    fun enabled(a: TaskAction) = canWrite || a.isRead
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        set.primary?.let { a ->
            Button(
                onClick = { onAction(a) },
                enabled = enabled(a),
                colors = ButtonDefaults.buttonColors(containerColor = colors.accent, contentColor = colors.onAccent),
            ) {
                Icon(actionIcon(a), null, Modifier.size(16.dp))
                Text(stringResource(actionLabelRes(a, task, ui.folderRemote?.provider)), Modifier.padding(start = 6.dp))
            }
        }
        set.secondaries.forEach { a ->
            OutlinedButton(onClick = { onAction(a) }, enabled = enabled(a)) {
                Icon(actionIcon(a), null, Modifier.size(16.dp))
                Text(stringResource(actionLabelRes(a, task, ui.folderRemote?.provider)), Modifier.padding(start = 6.dp))
            }
        }
    }
}

@Composable
private fun Section(title: String, content: @Composable () -> Unit) {
    val colors = CodegTheme.colors
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(colors.bgElevated.copy(alpha = 0.6f)).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(title, fontWeight = FontWeight.SemiBold, color = colors.textPrimary, fontSize = 14.sp)
        content()
    }
}

@Composable
private fun LinkText(label: String, url: String?) {
    val openUrl = rememberOpenUrl()
    Text(
        label,
        fontSize = 12.sp,
        color = if (url != null) CodegTheme.colors.accent else CodegTheme.colors.textSecondary,
        modifier = if (url != null) Modifier.clickable { openUrl(url) } else Modifier,
    )
}

@Composable
private fun FilesSection(files: List<WorkTaskChangedFile>?, onOpen: (String?) -> Unit) {
    val colors = CodegTheme.colors
    Section(stringResource(R.string.board_detail_changed_files)) {
        when {
            files == null -> Text(stringResource(R.string.common_loading), fontSize = 12.sp, color = colors.textTertiary)
            files.isEmpty() -> Text(stringResource(R.string.board_detail_no_changes), fontSize = 12.sp, color = colors.textTertiary)
            else -> {
                files.forEach { f ->
                    Row(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(6.dp)).clickable { onOpen(f.file) }.padding(vertical = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(f.file, fontFamily = FontFamily.Monospace, fontSize = 12.sp, color = colors.textPrimary, modifier = Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Text("+${f.additions}", fontSize = 12.sp, color = Color(0xFF85D18F))
                        Text("−${f.deletions}", fontSize = 12.sp, color = colors.danger)
                    }
                }
                OutlinedButton(onClick = { onOpen(null) }) { Text(stringResource(R.string.board_detail_view_full_diff)) }
            }
        }
    }
}

@Composable
private fun Timeline(events: List<WorkTaskEvent>) {
    val colors = CodegTheme.colors
    Section(stringResource(R.string.board_detail_progress)) {
        if (events.isEmpty()) {
            Text(stringResource(R.string.board_detail_no_activity), fontSize = 12.sp, color = colors.textTertiary)
            return@Section
        }
        timelineGroups(events).forEach { group ->
            group.header?.let { h ->
                val to = statusChangedTo(h)
                Text(
                    listOfNotNull(
                        when (to) {
                            null -> stringResource(R.string.board_event_status_changed)
                            is WorkTaskStatus.Unknown -> to.wire
                            else -> stringResource(statusLabelRes(to))
                        },
                        h.createdAt?.let(::formatInstant),
                    ).joinToString(" · "),
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 13.sp,
                    color = colors.textPrimary,
                    modifier = Modifier.padding(top = 6.dp),
                )
                timelineDetail(h)?.let { Text(it, fontSize = 12.sp, color = colors.textSecondary) }
            }
            group.entries.forEach { e ->
                Column(Modifier.padding(start = 8.dp)) {
                    Text(
                        listOfNotNull(eventKindRes(e.kind)?.let { stringResource(it) } ?: e.kind, e.createdAt?.let(::formatInstant)).joinToString(" · "),
                        fontSize = 12.sp,
                        color = colors.textSecondary,
                    )
                    timelineDetail(e)?.let { Text(it, fontSize = 12.sp, color = colors.textTertiary, maxLines = 6, overflow = TextOverflow.Ellipsis) }
                }
            }
        }
    }
}

@Composable
private fun InfoSection(task: WorkTask) {
    val colors = CodegTheme.colors
    Section(stringResource(R.string.board_detail_details)) {
        @Composable
        fun row(label: Int, value: String?) {
            if (value.isNullOrBlank()) return
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(label), fontSize = 12.sp, color = colors.textTertiary, modifier = Modifier.weight(0.4f))
                Text(value, fontSize = 12.sp, color = colors.textPrimary, modifier = Modifier.weight(0.6f))
            }
        }
        row(R.string.board_detail_created, task.createdAt?.let(::formatInstant))
        row(R.string.board_detail_started, task.startedAt?.let(::formatInstant))
        row(R.string.board_detail_finished, task.finishedAt?.let(::formatInstant))
        row(R.string.board_detail_scheduled, task.scheduledAt?.let(::formatInstant))
        row(R.string.board_detail_merge_commit, task.mergeCommit)
        row(R.string.board_detail_completion, task.completionKind?.let { k -> completionKindRes(k)?.let { stringResource(it) } ?: k })
        row(R.string.board_detail_branch, task.workBranch)
    }
}

@Composable
private fun DiffDialog(state: TaskDiffState, onClose: () -> Unit) {
    val colors = CodegTheme.colors
    val context = LocalContext.current
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Column(Modifier.fillMaxSize().background(colors.bg)) {
            Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onClose) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, stringResource(R.string.common_back), tint = colors.textPrimary) }
                Text(state.file ?: stringResource(R.string.board_detail_diff_title), color = colors.textPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.SemiBold)
            }
            Box(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(8.dp)) {
                when {
                    state.loading -> LoadingView(stringResource(R.string.board_detail_loading_diff))
                    state.error != null -> Text(state.error.userMessage(context), color = colors.danger)
                    else -> {
                        val files = state.text?.let(UnifiedDiff::parse)
                        if (files != null) DiffView(files)
                        else Text(stringResource(R.string.board_detail_no_changes), color = colors.textTertiary)
                    }
                }
            }
        }
    }
}
