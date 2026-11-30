package app.codeg.android.feature.tasks

import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import kotlinx.coroutines.launch
import kotlin.math.roundToInt
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.codeg.android.R
import app.codeg.android.core.common.RelativeTime
import app.codeg.android.core.designsystem.component.AgentIcon
import app.codeg.android.core.designsystem.theme.CodegTheme
import app.codeg.android.core.model.WorkTask
import app.codeg.android.core.model.WorkTaskStatus
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

/**
 * What a card's long-press menu can do besides the task's own actions: move it within [column]
 * — the to-do column as shown — whose snapshot the menu keeps from the moment it opens, so a
 * refresh while it is open cannot change what a move is checked against.
 */
data class CardMoves(val canMoveUp: Boolean, val canMoveDown: Boolean, val column: List<WorkTask>, val onMove: (by: Int, column: List<WorkTask>) -> Unit)

/**
 * A board card (appendix E §E.2.2): agent + title + status; `#id · folder · updated · +a −d`;
 * one extra line by priority (error → merge queue → live progress → plan → preflight); badges.
 * Tap opens the detail; long press lists its actions.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun TaskCard(
    task: WorkTask,
    folderName: String?,
    mergeRank: Int?,
    pending: Boolean,
    actions: List<TaskAction>,
    onOpen: () -> Unit,
    onAction: (TaskAction) -> Unit,
    modifier: Modifier = Modifier,
    moves: CardMoves? = null,
    swipe: SwipeActions = SwipeActions(null, null),
) {
    val colors = CodegTheme.colors
    var menu by remember { mutableStateOf(false) }
    // The moves (and the column they are checked against) as they were when the menu opened.
    var menuMoves by remember { mutableStateOf<CardMoves?>(null) }
    Box(modifier) {
      SwipeReveal(swipe, task, onAction) {
        Column(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .background(colors.bgElevated.copy(alpha = 0.6f))
                .combinedClickable(onClick = onOpen, onLongClick = { if (actions.isNotEmpty() || moves != null) { menuMoves = moves; menu = true } })
                .padding(horizontal = 12.dp, vertical = 10.dp)
                .alpha(if (pending) 0.55f else 1f),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                task.agent?.let { AgentIcon(it, size = 16.dp) }
                Text(
                    task.title,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = colors.textPrimary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (pending) CircularProgressIndicator(Modifier.size(12.dp), color = colors.accent, strokeWidth = 1.5.dp)
                TaskStatusChip(task)
            }
            Text(
                metaLine(task, folderName),
                fontSize = 11.sp,
                color = colors.textTertiary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            ExtraLine(task, mergeRank)
            Badges(task)
        }
      }
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
            actions.forEach { a ->
                DropdownMenuItem(
                    text = { Text(stringResource(actionLabelRes(a, task))) },
                    leadingIcon = { Icon(actionIcon(a), null) },
                    enabled = !pending,
                    onClick = {
                        menu = false
                        onAction(a)
                    },
                )
            }
            val shownMoves = menuMoves
            if (shownMoves != null) {
                if (actions.isNotEmpty()) HorizontalDivider()
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.board_action_move_up)) },
                    leadingIcon = { Icon(Icons.Rounded.ArrowUpward, null) },
                    enabled = shownMoves.canMoveUp && !pending,
                    onClick = { menu = false; shownMoves.onMove(-1, shownMoves.column) },
                )
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.board_action_move_down)) },
                    leadingIcon = { Icon(Icons.Rounded.ArrowDownward, null) },
                    enabled = shownMoves.canMoveDown && !pending,
                    onClick = { menu = false; shownMoves.onMove(1, shownMoves.column) },
                )
            }
        }
    }
}

private val REVEAL_WIDTH = 96.dp

/**
 * Swipe the card aside to reveal [swipe]'s buttons (left: [SwipeActions.end], right:
 * [SwipeActions.start]); a tap on one runs it and closes the card again. The swipe itself never
 * runs anything.
 */
@Composable
private fun SwipeReveal(swipe: SwipeActions, task: WorkTask, onAction: (TaskAction) -> Unit, content: @Composable () -> Unit) {
    if (swipe.start == null && swipe.end == null) return content()
    val width = with(LocalDensity.current) { REVEAL_WIDTH.toPx() }
    val offset = remember { Animatable(0f) }
    val scope = rememberCoroutineScope()
    val min = if (swipe.end != null) -width else 0f
    val max = if (swipe.start != null) width else 0f
    val drag = rememberDraggableState { delta -> scope.launch { offset.snapTo((offset.value + delta).coerceIn(min, max)) } }
    Box(Modifier.fillMaxWidth().height(IntrinsicSize.Min)) {
        val shown = when {
            offset.value > 1f -> swipe.start
            offset.value < -1f -> swipe.end
            else -> null
        }
        if (shown != null) {
            Row(Modifier.matchParentSize(), horizontalArrangement = if (offset.value > 0) Arrangement.Start else Arrangement.End) {
                RevealButton(shown, actionLabelRes(shown, task), Modifier.width(REVEAL_WIDTH).fillMaxHeight().alpha((kotlin.math.abs(offset.value) / width).coerceIn(0f, 1f))) {
                    scope.launch { offset.animateTo(0f) }
                    onAction(shown)
                }
            }
        }
        Box(
            Modifier
                .offset { IntOffset(offset.value.roundToInt(), 0) }
                .draggable(
                    state = drag,
                    orientation = Orientation.Horizontal,
                    onDragStopped = {
                        val target = when {
                            offset.value <= min / 2 && min < 0f -> min
                            offset.value >= max / 2 && max > 0f -> max
                            else -> 0f
                        }
                        offset.animateTo(target)
                    },
                ),
        ) { content() }
    }
}

@Composable
private fun RevealButton(action: TaskAction, label: Int, modifier: Modifier, onClick: () -> Unit) {
    val colors = CodegTheme.colors
    val tint = if (action == TaskAction.CANCEL || action == TaskAction.CANCEL_TASK) colors.danger else colors.accent
    Column(
        modifier.padding(horizontal = 4.dp).clip(RoundedCornerShape(14.dp)).background(tint.copy(alpha = 0.16f)).clickable(onClick = onClick).padding(6.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(actionIcon(action), null, tint = tint, modifier = Modifier.size(20.dp))
        Text(stringResource(label), color = tint, fontSize = 11.sp, maxLines = 2, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center)
    }
}

private fun metaLine(task: WorkTask, folderName: String?): String = buildList {
    add("#${task.id}")
    folderName?.let(::add)
    task.updatedAt?.let { add(RelativeTime.compact(it)) }
    if ((task.filesChanged ?: 0) > 0) add("+${task.additions ?: 0} −${task.deletions ?: 0}")
}.joinToString(" · ")

/** The live progress line (`liveNote`): compaction, then a background wait, then the latest milestone. */
@Composable
fun liveNote(task: WorkTask): String? {
    if (!task.isLive()) return null
    if (task.compacting) return stringResource(R.string.board_progress_compacting)
    task.backgroundWait?.let { return pluralStringResource(R.plurals.board_progress_background_wait, it.tasks.size, it.tasks.size) }
    return task.latestProgress
}

@Composable
private fun ExtraLine(task: WorkTask, mergeRank: Int?) {
    val colors = CodegTheme.colors
    val error = task.lastError?.lineSequence()?.firstOrNull()?.takeIf { task.status == WorkTaskStatus.Failed && it.isNotBlank() }
    val live = liveNote(task)
    val (text, color, italic) = when {
        error != null -> Triple(error, colors.danger, false)
        task.isMergeQueued() -> Triple(
            mergeRank?.let { stringResource(R.string.board_badge_merge_queued_rank, it) } ?: stringResource(R.string.board_badge_merge_queued),
            Color(0xFFF5BD5C),
            false,
        )
        live != null -> Triple(live, colors.textSecondary, true)
        task.scheduledAt != null && task.status == WorkTaskStatus.Todo ->
            Triple(stringResource(R.string.board_badge_scheduled, formatInstant(task.scheduledAt)), colors.accent, false)
        else -> preflightLine(task)?.let { (t, ok) -> Triple(t, if (ok == true) Color(0xFF85D18F) else if (ok == false) colors.danger else colors.textSecondary, false) }
            ?: return
    }
    Text(
        text,
        fontSize = 12.sp,
        color = color,
        fontStyle = if (italic) FontStyle.Italic else FontStyle.Normal,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}

/** "pnpm test passed" and whether it passed (null while running). */
fun preflightLine(task: WorkTask): Pair<String, Boolean?>? {
    val p = task.preflight ?: return null
    val status = p.string("status") ?: return null
    val command = p.string("command").orEmpty()
    return when (status) {
        "passed" -> "✓ $command" to true
        "failed" -> "✗ $command" to false
        else -> "… $command" to null
    }
}

@Composable
private fun Badges(task: WorkTask) {
    val labels = buildList {
        task.sourceLabel()?.let(::add)
        if (task.cleanupState == "failed") add(stringResource(R.string.board_badge_cleanup_failed))
        if (task.worktreeWasRemoved()) add(stringResource(R.string.board_badge_worktree_removed))
    }
    if (labels.isEmpty()) return
    val colors = CodegTheme.colors
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        labels.forEach {
            Text(
                it,
                fontSize = 10.sp,
                color = colors.textSecondary,
                maxLines = 1,
                modifier = Modifier.clip(RoundedCornerShape(6.dp)).background(colors.textTertiary.copy(alpha = 0.12f)).padding(horizontal = 6.dp, vertical = 1.dp),
            )
        }
    }
}

private val shortDateTime: DateTimeFormatter = DateTimeFormatter.ofLocalizedDateTime(FormatStyle.SHORT)

fun formatInstant(at: Instant): String = shortDateTime.withZone(ZoneId.systemDefault()).format(at)
