package app.codeg.android.feature.tasks

import android.content.Context
import android.widget.Toast
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.automirrored.rounded.Reply
import androidx.compose.material.icons.automirrored.rounded.Undo
import androidx.compose.material.icons.rounded.Archive
import androidx.compose.material.icons.rounded.Block
import androidx.compose.material.icons.rounded.CalendarMonth
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Forum
import androidx.compose.material.icons.rounded.Inbox
import androidx.compose.material.icons.automirrored.rounded.MergeType
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.TimerOff
import androidx.compose.material.icons.rounded.Unarchive
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.codeg.android.R
import app.codeg.android.core.designsystem.theme.CodegTheme
import app.codeg.android.core.model.WorkTask
import app.codeg.android.core.model.WorkTaskStatus
import app.codeg.android.core.network.userMessage

@StringRes
fun statusLabelRes(status: WorkTaskStatus): Int = when (status) {
    WorkTaskStatus.Todo -> R.string.board_status_todo
    WorkTaskStatus.Queued -> R.string.board_status_queued
    WorkTaskStatus.Preparing -> R.string.board_status_preparing
    WorkTaskStatus.Running -> R.string.board_status_running
    WorkTaskStatus.AwaitingInput -> R.string.board_status_awaiting_input
    WorkTaskStatus.Review -> R.string.board_status_review
    WorkTaskStatus.Merging -> R.string.board_status_merging
    WorkTaskStatus.Done -> R.string.board_status_done
    WorkTaskStatus.Failed -> R.string.board_status_failed
    WorkTaskStatus.Canceled -> R.string.board_status_canceled
    is WorkTaskStatus.Unknown -> R.string.board_status_unknown
}

/** The chip's words: "deferred" over the status, "interrupted" for a restart's failure, an unknown status by its raw name. */
@Composable
fun taskStatusLabel(task: WorkTask): String = when {
    task.isDeferred() -> stringResource(R.string.board_status_deferred)
    task.status == WorkTaskStatus.Failed && task.failureReason == "interrupted" -> stringResource(R.string.board_status_interrupted)
    task.status is WorkTaskStatus.Unknown -> stringResource(R.string.board_status_unknown, task.status.wire)
    else -> stringResource(statusLabelRes(task.status))
}

private val Amber = Color(0xFFF5BD5C)
private val Green = Color(0xFF85D18F)

/** Status chip (desktop `StatusChip`): live statuses spin, attention ones amber, done green, failed red. */
@Composable
fun TaskStatusChip(task: WorkTask, modifier: Modifier = Modifier) {
    val colors = CodegTheme.colors
    val label = taskStatusLabel(task)
    val live = !task.isDeferred() && (task.status == WorkTaskStatus.Queued || task.status == WorkTaskStatus.Preparing ||
        task.status == WorkTaskStatus.Running || task.status == WorkTaskStatus.Merging)
    val tint = when {
        task.isDeferred() -> colors.textTertiary
        live -> colors.accent
        task.status == WorkTaskStatus.AwaitingInput || task.status == WorkTaskStatus.Review -> Amber
        task.status == WorkTaskStatus.Done -> Green
        task.status == WorkTaskStatus.Failed -> colors.danger
        else -> colors.textTertiary
    }
    Row(
        modifier.clip(RoundedCornerShape(50)).background(tint.copy(alpha = 0.14f)).padding(horizontal = 8.dp, vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        when {
            live -> CircularProgressIndicator(Modifier.size(9.dp), color = tint, strokeWidth = 1.5.dp)
            task.isDeferred() -> Icon(Icons.Rounded.Schedule, null, tint = tint, modifier = Modifier.size(10.dp))
            task.status == WorkTaskStatus.Done -> Icon(Icons.Rounded.Check, null, tint = tint, modifier = Modifier.size(10.dp))
        }
        Text(label, color = tint, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
    }
}

@StringRes
fun actionLabelRes(action: TaskAction): Int = when (action) {
    TaskAction.UNARCHIVE -> R.string.board_action_unarchive
    TaskAction.START -> R.string.board_action_start
    TaskAction.EDIT -> R.string.board_action_edit
    TaskAction.SCHEDULE -> R.string.board_action_schedule
    TaskAction.CANCEL -> R.string.board_action_cancel
    TaskAction.CANCEL_TASK -> R.string.board_action_cancel_task
    TaskAction.RESPOND -> R.string.board_action_respond
    TaskAction.STOP_WAITING -> R.string.board_action_stop_waiting
    TaskAction.VIEW_SESSION -> R.string.board_action_view_session
    TaskAction.UNQUEUE_MERGE -> R.string.board_action_unqueue_merge
    TaskAction.FOLLOW_UP -> R.string.board_action_follow_up
    TaskAction.DEFER -> R.string.board_action_defer
    TaskAction.UNDEFER -> R.string.board_action_undefer
    TaskAction.COMPLETE -> R.string.board_action_complete
    TaskAction.DELIVER_PR -> R.string.board_action_deliver_pr
    TaskAction.MERGE -> R.string.board_action_merge
    TaskAction.RETRY -> R.string.board_action_retry
    TaskAction.ARCHIVE -> R.string.board_action_archive
    TaskAction.REQUEUE -> R.string.board_action_requeue
    TaskAction.OPEN_PR -> R.string.board_action_open_pr
    TaskAction.RETRY_CLEANUP -> R.string.board_action_retry_cleanup
    TaskAction.REMOVE_WORKTREE -> R.string.board_action_remove_worktree
    TaskAction.DELETE -> R.string.board_action_delete
}

/** [action]'s words for [task]: a delivery says what it does there (open, update or push back; PR or MR). */
@StringRes
fun actionLabelRes(action: TaskAction, task: WorkTask, folderProvider: String? = null): Int {
    if (action != TaskAction.DELIVER_PR) return actionLabelRes(action)
    val mr = task.usesMergeRequests(folderProvider)
    return when {
        task.mustDeliverToPr() -> if (mr) R.string.board_action_deliver_pr_back_mr else R.string.board_action_deliver_pr
        task.deliversIntoOpenPr() -> if (mr) R.string.board_action_deliver_pr_update_mr else R.string.board_action_deliver_pr_update
        else -> if (mr) R.string.board_action_deliver_pr_open_mr else R.string.board_action_deliver_pr_open
    }
}

fun actionIcon(action: TaskAction): ImageVector = when (action) {
    TaskAction.UNARCHIVE -> Icons.Rounded.Unarchive
    TaskAction.START -> Icons.Rounded.PlayArrow
    TaskAction.EDIT -> Icons.Rounded.Edit
    TaskAction.SCHEDULE -> Icons.Rounded.CalendarMonth
    TaskAction.CANCEL, TaskAction.CANCEL_TASK -> Icons.Rounded.Block
    TaskAction.RESPOND -> Icons.AutoMirrored.Rounded.Reply
    TaskAction.STOP_WAITING -> Icons.Rounded.TimerOff
    TaskAction.VIEW_SESSION -> Icons.Rounded.Forum
    TaskAction.UNQUEUE_MERGE -> Icons.AutoMirrored.Rounded.Undo
    TaskAction.FOLLOW_UP -> Icons.AutoMirrored.Rounded.Undo
    TaskAction.DEFER -> Icons.Rounded.Schedule
    TaskAction.UNDEFER -> Icons.Rounded.Inbox
    TaskAction.COMPLETE -> Icons.Rounded.CheckCircle
    TaskAction.DELIVER_PR, TaskAction.OPEN_PR -> Icons.AutoMirrored.Rounded.OpenInNew
    TaskAction.MERGE -> Icons.AutoMirrored.Rounded.MergeType
    TaskAction.RETRY, TaskAction.REQUEUE, TaskAction.RETRY_CLEANUP -> Icons.Rounded.Refresh
    TaskAction.ARCHIVE -> Icons.Rounded.Archive
    TaskAction.REMOVE_WORKTREE, TaskAction.DELETE -> Icons.Rounded.Delete
}

/** The words for a timeline entry's kind; an unknown kind is shown by its raw name. */
@StringRes
fun eventKindRes(kind: String): Int? = when (kind) {
    "created" -> R.string.board_event_created
    "status_changed" -> R.string.board_event_status_changed
    "config_effective" -> R.string.board_event_config_effective
    "init_command" -> R.string.board_event_init_command
    "agent_progress" -> R.string.board_event_agent_progress
    "agent_verdict" -> R.string.board_event_agent_verdict
    "merge_attempt" -> R.string.board_event_merge_attempt
    "merge_queued" -> R.string.board_event_merge_queued
    "deliver_attempt" -> R.string.board_event_deliver_attempt
    "delivered_pr" -> R.string.board_event_delivered_pr
    "merge_conflict" -> R.string.board_event_merge_conflict
    "preflight_result" -> R.string.board_event_preflight
    "cleanup_failed" -> R.string.board_event_cleanup_failed
    "resume_fallback" -> R.string.board_event_resume_fallback
    "context_compact" -> R.string.board_event_context_compact
    "background_wait" -> R.string.board_event_background_wait
    "background_wait_end" -> R.string.board_event_background_wait_end
    "user_action" -> R.string.board_event_user_action
    "diff_stat" -> R.string.board_event_diff_stat
    "forge_writeback" -> R.string.board_event_forge_writeback
    "forge_writeback_failed" -> R.string.board_event_forge_writeback_failed
    else -> null
}

@StringRes
fun completionKindRes(kind: String): Int? = when (kind) {
    "merged" -> R.string.board_completion_merged
    "delivered_pr" -> R.string.board_completion_delivered_pr
    "accepted_without_merge" -> R.string.board_completion_accepted_without_merge
    else -> null
}

/** Show a [TaskNotice] once. */
fun showTaskNotice(context: Context, notice: TaskNotice) {
    val text = when (notice) {
        TaskNotice.ChangedElsewhere -> context.getString(R.string.board_changed_elsewhere)
        TaskNotice.ConversationStarting -> context.getString(R.string.board_conversation_starting)
        TaskNotice.NoConversation -> context.getString(R.string.board_conversation_none)
        is TaskNotice.Failed -> taskErrorText(context, notice.error)
        TaskNotice.MergeQueued -> context.getString(R.string.board_merge_queued_toast)
        is TaskNotice.StartedAll -> context.resources.getQuantityString(R.plurals.board_started_all, notice.count, notice.count)
        is TaskNotice.ArchivedAll -> listOfNotNull(
            context.resources.getQuantityString(R.plurals.board_archived_all, notice.count, notice.count),
            notice.skipped.takeIf { it > 0 }?.let { context.resources.getQuantityString(R.plurals.board_bulk_skipped, it, it) },
        ).joinToString(" ")
        is TaskNotice.Delivered -> context.getString(
            when {
                notice.pushBack -> if (notice.mergeRequests) R.string.board_deliver_back_done_mr else R.string.board_deliver_back_done
                notice.intoOpen -> if (notice.mergeRequests) R.string.board_deliver_update_done_mr else R.string.board_deliver_update_done
                else -> if (notice.mergeRequests) R.string.board_deliver_done_mr else R.string.board_deliver_done
            },
        )
    }
    Toast.makeText(context, text, Toast.LENGTH_LONG).show()
}

/** A board error in the app's words where it has them. */
fun taskErrorText(context: Context, error: Throwable): String = when (error) {
    is TaskChangedElsewhereException -> context.getString(R.string.board_changed_elsewhere)
    is WritebackChangedException -> context.getString(R.string.board_thread_comment_changed)
    is DeliveryChangedException -> context.getString(R.string.board_deliver_changed)
    is RequestTooLargeException -> context.getString(R.string.board_request_too_large)
    is DeliveryRoundAdvancedException ->
        context.getString(R.string.board_deliver_round_advanced, taskErrorText(context, error.cause))
    else -> error.userMessage(context)
}
