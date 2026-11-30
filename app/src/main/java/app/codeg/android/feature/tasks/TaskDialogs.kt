package app.codeg.android.feature.tasks

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TimePicker
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.codeg.android.R
import app.codeg.android.core.designsystem.theme.CodegTheme
import app.codeg.android.core.model.WorkTask
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit

/** What a tap on one of a task's actions does (the actions this build implements). */
fun dispatchTaskAction(writes: TaskWrites, task: WorkTask, action: TaskAction, openUrl: (String) -> Unit) {
    when (action) {
        TaskAction.START -> writes.start(task)
        TaskAction.CANCEL, TaskAction.CANCEL_TASK -> writes.requestCancel(task)
        TaskAction.DELETE -> writes.requestDelete(task)
        TaskAction.SCHEDULE -> writes.requestSchedule(task)
        TaskAction.EDIT -> writes.openEdit(task)
        TaskAction.RESPOND, TaskAction.VIEW_SESSION -> writes.openConversation(task)
        TaskAction.OPEN_PR -> task.pullRequestUrl()?.let(openUrl)
        TaskAction.RETRY -> writes.requestRestart(task, RestartKind.RETRY)
        TaskAction.REQUEUE -> writes.requestRestart(task, RestartKind.REQUEUE)
        TaskAction.FOLLOW_UP -> writes.requestFollowUp(task)
        TaskAction.STOP_WAITING -> writes.requestStopWaiting(task)
        TaskAction.MERGE -> writes.requestMerge(task)
        TaskAction.COMPLETE -> writes.requestComplete(task)
        TaskAction.REMOVE_WORKTREE -> writes.requestRemoveWorktree(task)
        TaskAction.ARCHIVE, TaskAction.UNARCHIVE, TaskAction.DEFER, TaskAction.UNDEFER,
        TaskAction.UNQUEUE_MERGE, TaskAction.RETRY_CLEANUP -> writes.act(task, action)
        TaskAction.DELIVER_PR -> writes.requestDeliver(task)
    }
}

/** The open confirmation of [writes], if any, plus its one-shot notices and navigation. */
@Composable
fun TaskWritesHost(
    writes: TaskWrites,
    folders: List<app.codeg.android.core.model.FolderDetail>,
    onNavigate: (TaskNavigation) -> Unit,
) {
    val context = LocalContext.current
    LaunchedEffect(writes) { writes.notices.collect { showTaskNotice(context, it) } }
    LaunchedEffect(writes) { writes.navigation.collect(onNavigate) }
    val dialog by writes.dialog.collectAsStateWithLifecycle()
    when (val d = dialog) {
        is TaskDialog.Cancel -> CancelDialog(d, writes)
        is TaskDialog.Delete -> DeleteDialog(d, writes)
        is TaskDialog.Schedule -> ScheduleDialog(d, writes)
        is TaskDialog.Restart -> RestartDialog(d, writes)
        is TaskDialog.FollowUp -> FollowUpDialog(d, writes)
        is TaskDialog.StopWaiting -> StopWaitingDialog(d, writes)
        is TaskDialog.Merge -> MergeDialog(d, writes)
        is TaskDialog.Complete -> CompleteDialog(d, writes)
        is TaskDialog.RemoveWorktree -> RemoveWorktreeDialog(d, writes)
        is TaskDialog.DeliverPr -> DeliverPrDialog(d, writes)
        null -> Unit
    }
    val bulk by writes.bulk.collectAsStateWithLifecycle()
    bulk?.let { BulkDialog(it, writes) }
    val editor by writes.editor.collectAsStateWithLifecycle()
    editor?.let { TaskEditorSheet(it, writes, folders) }
}

@Composable
internal fun ConfirmButtons(sending: Boolean, confirm: String, enabled: Boolean = true, onConfirm: () -> Unit) {
    TextButton(onClick = onConfirm, enabled = !sending && enabled) {
        if (sending) CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp) else Text(confirm)
    }
}

@Composable
internal fun CheckRow(checked: Boolean, label: String, enabled: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(enabled = enabled) { onChange(!checked) },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(checked = checked, onCheckedChange = onChange, enabled = enabled)
        Text(label, color = CodegTheme.colors.textPrimary)
    }
}

@Composable
private fun CancelDialog(d: TaskDialog.Cancel, writes: TaskWrites) {
    val colors = CodegTheme.colors
    AlertDialog(
        onDismissRequest = writes::dismissDialog,
        containerColor = colors.bgElevated,
        title = { Text(stringResource(R.string.board_cancel_title), color = colors.textPrimary) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(stringResource(R.string.board_cancel_description), color = colors.textSecondary)
                OutlinedTextField(
                    value = d.reason,
                    onValueChange = { v -> writes.editDialog { (it as? TaskDialog.Cancel)?.copy(reason = v) ?: it } },
                    label = { Text(stringResource(R.string.board_cancel_reason_label)) },
                    placeholder = { Text(stringResource(R.string.board_cancel_reason_placeholder)) },
                    enabled = !d.sending,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (!d.task.isWorktreeGone()) {
                    CheckRow(d.deleteWorktree, stringResource(R.string.board_cancel_delete_worktree), !d.sending) { v ->
                        writes.editDialog { (it as? TaskDialog.Cancel)?.copy(deleteWorktree = v) ?: it }
                    }
                }
            }
        },
        confirmButton = { ConfirmButtons(d.sending, stringResource(R.string.board_cancel_submit), onConfirm = writes::confirmDialog) },
        dismissButton = { TextButton(onClick = writes::dismissDialog, enabled = !d.sending) { Text(stringResource(R.string.board_cancel_keep)) } },
    )
}

@Composable
private fun DeleteDialog(d: TaskDialog.Delete, writes: TaskWrites) {
    val colors = CodegTheme.colors
    AlertDialog(
        onDismissRequest = writes::dismissDialog,
        containerColor = colors.bgElevated,
        title = { Text(stringResource(R.string.board_delete_title), color = colors.textPrimary) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(stringResource(R.string.board_delete_body, d.task.title), color = colors.textSecondary)
                if (!d.task.isWorktreeGone()) {
                    CheckRow(d.deleteWorktree, stringResource(R.string.board_delete_with_worktree), !d.sending) { v ->
                        writes.editDialog { (it as? TaskDialog.Delete)?.copy(deleteWorktree = v) ?: it }
                    }
                }
            }
        },
        confirmButton = { ConfirmButtons(d.sending, stringResource(R.string.board_action_delete), onConfirm = writes::confirmDialog) },
        dismissButton = { TextButton(onClick = writes::dismissDialog, enabled = !d.sending) { Text(stringResource(R.string.common_cancel)) } },
    )
}

/** The presets the desktop offers: in an hour, in three hours, tomorrow at nine (local time). */
fun schedulePresets(now: Instant, zone: ZoneId): List<Instant> {
    val local = LocalDateTime.ofInstant(now, zone).truncatedTo(ChronoUnit.MINUTES)
    return listOf(
        local.plusHours(1).atZone(zone).toInstant(),
        local.plusHours(3).atZone(zone).toInstant(),
        local.toLocalDate().plusDays(1).atTime(9, 0).atZone(zone).toInstant(),
    )
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun ScheduleDialog(d: TaskDialog.Schedule, writes: TaskWrites) {
    val colors = CodegTheme.colors
    val zone = ZoneId.systemDefault()
    var pickDate by rememberSaveable { mutableStateOf(false) }
    var pickTime by rememberSaveable { mutableStateOf(false) }
    val set: (Instant?) -> Unit = { at -> writes.editDialog { (it as? TaskDialog.Schedule)?.copy(at = at) ?: it } }
    val current = d.at?.let { LocalDateTime.ofInstant(it, zone) }
    AlertDialog(
        onDismissRequest = writes::dismissDialog,
        containerColor = colors.bgElevated,
        title = { Text(stringResource(R.string.board_schedule_title), color = colors.textPrimary) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(stringResource(R.string.board_schedule_description), color = colors.textSecondary)
                val presets = schedulePresets(Instant.now(), zone)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(R.string.board_schedule_in_1h, R.string.board_schedule_in_3h, R.string.board_schedule_tomorrow).forEachIndexed { i, res ->
                        AssistChip(onClick = { set(presets[i]) }, label = { Text(stringResource(res)) }, enabled = !d.sending)
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { pickDate = true }, enabled = !d.sending) {
                        Text(current?.toLocalDate()?.toString() ?: stringResource(R.string.board_schedule_pick_date))
                    }
                    OutlinedButton(onClick = { pickTime = true }, enabled = !d.sending) {
                        Text(current?.toLocalTime()?.let { "%02d:%02d".format(it.hour, it.minute) } ?: stringResource(R.string.board_schedule_pick_time))
                    }
                }
                Text(d.at?.let(::formatInstant) ?: stringResource(R.string.board_schedule_none), color = colors.textPrimary)
                if (d.at != null && d.at.isBefore(Instant.now())) {
                    Text(stringResource(R.string.board_schedule_past_hint), color = colors.danger)
                }
                if (d.task.scheduledAt != null || d.at != null) {
                    TextButton(onClick = { set(null) }, enabled = !d.sending) { Text(stringResource(R.string.board_schedule_clear)) }
                }
            }
        },
        confirmButton = {
            // Saving the plan the task already has, or clearing none, changes nothing.
            val changes = d.at != d.task.scheduledAt
            TextButton(onClick = writes::confirmDialog, enabled = !d.sending && changes) {
                if (d.sending) CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp) else Text(stringResource(R.string.common_save))
            }
        },
        dismissButton = { TextButton(onClick = writes::dismissDialog, enabled = !d.sending) { Text(stringResource(R.string.common_cancel)) } },
    )
    if (pickDate) {
        val initial = (current?.toLocalDate() ?: LocalDate.now(zone)).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
        val state = rememberDatePickerState(initialSelectedDateMillis = initial)
        DatePickerDialog(
            onDismissRequest = { pickDate = false },
            confirmButton = {
                TextButton(onClick = {
                    pickDate = false
                    state.selectedDateMillis?.let { ms ->
                        val date = Instant.ofEpochMilli(ms).atZone(ZoneOffset.UTC).toLocalDate()
                        val time = current?.toLocalTime() ?: defaultTimeFor(date, zone)
                        set(date.atTime(time).atZone(zone).toInstant())
                    }
                }) { Text(stringResource(R.string.common_ok)) }
            },
            dismissButton = { TextButton(onClick = { pickDate = false }) { Text(stringResource(R.string.common_cancel)) } },
        ) { DatePicker(state) }
    }
    if (pickTime) {
        val start = current?.toLocalTime() ?: LocalTime.now(zone).plusHours(1).withMinute(0)
        val state = rememberTimePickerState(initialHour = start.hour, initialMinute = start.minute)
        AlertDialog(
            onDismissRequest = { pickTime = false },
            containerColor = colors.bgElevated,
            text = { TimePicker(state) },
            confirmButton = {
                TextButton(onClick = {
                    pickTime = false
                    val date = current?.toLocalDate() ?: LocalDate.now(zone)
                    set(date.atTime(state.hour, state.minute).atZone(zone).toInstant())
                }) { Text(stringResource(R.string.common_ok)) }
            },
            dismissButton = { TextButton(onClick = { pickTime = false }) { Text(stringResource(R.string.common_cancel)) } },
        )
    }
}

/** The time a freshly picked date gets: the next full hour today, 09:00 another day (the desktop's rule). */
fun defaultTimeFor(date: LocalDate, zone: ZoneId, now: LocalDateTime = LocalDateTime.now(zone)): LocalTime =
    if (date == now.toLocalDate()) now.toLocalTime().truncatedTo(ChronoUnit.HOURS).plusHours(1) else LocalTime.of(9, 0)

/** Open a URL with the platform handler, ignoring a device that has none. */
@Composable
fun rememberOpenUrl(): (String) -> Unit {
    val handler = LocalUriHandler.current
    return { url -> runCatching { handler.openUri(url) } }
}
