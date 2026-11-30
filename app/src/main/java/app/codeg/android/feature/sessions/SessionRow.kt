package app.codeg.android.feature.sessions

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.DriveFileMove
import androidx.compose.material.icons.automirrored.rounded.Label
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.PushPin
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.codeg.android.R
import app.codeg.android.core.common.RelativeTime
import app.codeg.android.core.data.BlockingKind
import app.codeg.android.core.designsystem.component.AgentAvatar
import app.codeg.android.core.designsystem.component.AwaitingColor
import app.codeg.android.core.designsystem.component.LivePulse
import app.codeg.android.core.designsystem.component.statusColor
import app.codeg.android.core.designsystem.theme.CodegTheme
import app.codeg.android.core.model.BranchTagSetting
import app.codeg.android.core.model.ConversationSummary
import app.codeg.android.core.model.ConversationTag
import app.codeg.android.feature.tags.RowTagChips
import androidx.compose.ui.res.stringResource

/**
 * "Waiting for you" by conversation, on the selected server: what the open session screens'
 * connections are parked on ([app.codeg.android.core.data.AttentionRegistry]). Only sessions
 * this app is connected to are known — nothing is polled (U11).
 */
val LocalAttention = compositionLocalOf<Map<Int, BlockingKind>> { emptyMap() }

/** The line a session waiting on the user shows (desktop `statusAwaiting`). */
fun awaitingLabel(kind: BlockingKind): Int = when (kind) {
    BlockingKind.PERMISSION -> R.string.awaiting_permission
    BlockingKind.QUESTION -> R.string.awaiting_question
    BlockingKind.PLAN -> R.string.awaiting_plan
}

/**
 * One conversation row in the Chats / Activity / Search lists: a single
 * borderless line. The agent's brand avatar (with a status-tinted dot) anchors
 * the left, the title fills the middle, and the trailing edge shows a live pulse
 * while running or a compact relative time otherwise. Long-press opens a Pin/
 * Unpin menu (the Compose analogue of the iOS row context menu).
 *
 * Faithful port of the iOS `SessionRow`.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun SessionRow(
    conversation: ConversationSummary,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    folderName: String? = null,
    selected: Boolean = false,
    onTogglePin: (() -> Unit)? = null,
    onMove: (() -> Unit)? = null,
    onEditTags: (() -> Unit)? = null,
    /** Its tags, in display order, and its branch when the branch tag is on. */
    tags: List<ConversationTag> = emptyList(),
    branchChip: String? = null,
    branchColor: String = BranchTagSetting.DEFAULT_COLOR,
) {
    val hasMenu = onTogglePin != null || onMove != null || onEditTags != null
    val colors = CodegTheme.colors
    // Only a running session can be parked on the user.
    val awaiting = LocalAttention.current[conversation.id]?.takeIf { conversation.status.isLive }
    var menuOpen by remember { mutableStateOf(false) }

    Box {
        Row(
            modifier = modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .then(
                    if (selected) Modifier.background(colors.accent.copy(alpha = 0.18f)) else Modifier,
                )
                .combinedClickable(
                    onClick = onClick,
                    onLongClick = if (hasMenu) {
                        { menuOpen = true }
                    } else {
                        null
                    },
                )
                .padding(horizontal = 8.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(11.dp),
        ) {
            Box {
                AgentAvatar(conversation.agentType, size = 26.dp)
                Box(
                    Modifier
                        .align(Alignment.BottomEnd)
                        .offset(x = 2.dp, y = 2.dp)
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(if (awaiting != null) AwaitingColor else statusColor(conversation.status))
                        .border(1.5.dp, colors.bg, CircleShape),
                )
            }

            // The chips follow the title, which gives way first when the row runs short.
            Row(
                Modifier.weight(1f),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = conversation.trimmedTitle ?: stringResource(R.string.session_untitled),
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.textPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                RowTagChips(tags, branchChip, branchColor)
            }

            if (folderName != null) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(3.dp),
                    modifier = Modifier.widthIn(max = 108.dp),
                ) {
                    Icon(
                        Icons.Rounded.Folder,
                        contentDescription = null,
                        tint = colors.textTertiary,
                        modifier = Modifier.size(11.dp),
                    )
                    Text(
                        text = folderName,
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.textTertiary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            if (awaiting != null) {
                Text(
                    text = stringResource(awaitingLabel(awaiting)),
                    style = MaterialTheme.typography.labelSmall,
                    color = AwaitingColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.widthIn(max = 120.dp),
                )
            } else if (conversation.status.isLive) {
                LivePulse()
            } else {
                Text(
                    text = RelativeTime.compact(conversation.updatedAt),
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.textTertiary,
                )
            }
        }

        if (hasMenu) {
            DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                if (onTogglePin != null) DropdownMenuItem(
                    text = {
                        Text(
                            if (conversation.isPinned) {
                                stringResource(R.string.session_unpin)
                            } else {
                                stringResource(R.string.session_pin)
                            },
                        )
                    },
                    leadingIcon = { Icon(Icons.Rounded.PushPin, contentDescription = null) },
                    onClick = {
                        menuOpen = false
                        onTogglePin()
                    },
                )
                if (onEditTags != null) DropdownMenuItem(
                    text = { Text(stringResource(R.string.tags_menu)) },
                    leadingIcon = { Icon(Icons.AutoMirrored.Rounded.Label, contentDescription = null) },
                    onClick = {
                        menuOpen = false
                        onEditTags()
                    },
                )
                if (onMove != null) DropdownMenuItem(
                    text = { Text(stringResource(R.string.move_conversation_menu)) },
                    leadingIcon = { Icon(Icons.AutoMirrored.Rounded.DriveFileMove, contentDescription = null) },
                    onClick = {
                        menuOpen = false
                        onMove()
                    },
                )
            }
        }
    }
}
