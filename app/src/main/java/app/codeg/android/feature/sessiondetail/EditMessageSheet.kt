package app.codeg.android.feature.sessiondetail

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.codeg.android.R
import app.codeg.android.core.designsystem.theme.CodegTheme
import app.codeg.android.core.model.MessageTurn
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.launch

/**
 * Edit a sent message and send it again in its place (desktop's inline editor; a sheet here, for
 * the phone's keyboard). Only the text is edited: the message's images go again with it. The
 * sheet stays open, with what was typed, until the edit goes through — a refusal, a busy agent
 * or a failure is said here and nothing is lost.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EditMessageSheet(
    turn: MessageTurn,
    onSubmit: (String) -> Deferred<EditOutcome>,
    onDismiss: () -> Unit,
) {
    val colors = CodegTheme.colors
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var text by rememberSaveable(turn.id) { mutableStateOf(EditResend.editableText(turn)) }
    var sending by remember { mutableStateOf(false) }
    var error by remember(turn.id) { mutableStateOf<String?>(null) }
    // While the edit is out the sheet can't be swiped away: its answer decides whether it closes.
    val sheetState = rememberModalBottomSheetState(
        skipPartiallyExpanded = true,
        confirmValueChange = { it != SheetValue.Hidden || !sending },
    )
    val images = EditResend.imageCount(turn)
    ModalBottomSheet(
        onDismissRequest = { if (!sending) onDismiss() },
        sheetState = sheetState,
        containerColor = colors.bgElevated,
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .imePadding()
                .padding(horizontal = 20.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(stringResource(R.string.edit_message), fontSize = 17.sp, fontWeight = FontWeight.SemiBold, color = colors.textPrimary)
            Text(stringResource(R.string.edit_message_hint), fontSize = 13.sp, color = colors.textSecondary)
            OutlinedTextField(
                value = text,
                onValueChange = { text = it; error = null },
                enabled = !sending,
                minLines = 3,
                maxLines = 10,
                modifier = Modifier.fillMaxWidth(),
            )
            if (images > 0) {
                Text(pluralStringResource(R.plurals.edit_message_images_resent, images, images), fontSize = 12.sp, color = colors.textTertiary)
            }
            error?.let { Text(it, fontSize = 13.sp, color = colors.danger) }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Spacer(Modifier.weight(1f))
                TextButton(onClick = onDismiss, enabled = !sending) {
                    Text(stringResource(R.string.common_cancel), color = colors.textSecondary)
                }
                Button(
                    enabled = text.isNotBlank() && !sending,
                    colors = ButtonDefaults.buttonColors(containerColor = colors.accent),
                    onClick = {
                        sending = true
                        error = null
                        scope.launch {
                            val outcome = onSubmit(text).await()
                            sending = false
                            if (outcome is EditOutcome.Sent) onDismiss() else error = editOutcomeText(context, outcome)
                        }
                    },
                ) {
                    if (sending) {
                        CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = colors.textPrimary)
                    } else {
                        Text(stringResource(R.string.edit_message_send))
                    }
                }
            }
        }
    }
}

/** The line an edit that didn't go through leaves in the sheet. */
internal fun editOutcomeText(context: Context, outcome: EditOutcome): String? = when (outcome) {
    EditOutcome.Sent -> null
    EditOutcome.Busy -> context.getString(R.string.edit_message_busy)
    is EditOutcome.Failed -> context.getString(R.string.edit_message_failed, outcome.message)
    is EditOutcome.Declined -> context.getString(editDeclinedText(outcome.reason))
    is EditOutcome.Refused -> context.getString(
        when (outcome.reason) {
            EditRefusal.UNSUPPORTED -> R.string.edit_message_unsupported
            EditRefusal.BUSY -> R.string.edit_message_busy
            EditRefusal.QUEUED -> R.string.edit_message_queued
            EditRefusal.NOT_EDITABLE, EditRefusal.EMPTY -> R.string.edit_message_not_editable
            EditRefusal.IMAGES_NOT_STORED -> R.string.edit_message_images_not_stored
        },
    )
}

/** The agent's word for a declined rewind, as the desktop's `editMessageRefused` select says it;
 *  any other word is "the agent declined". */
internal fun editDeclinedText(reason: String): Int = when (reason) {
    "busy" -> R.string.edit_message_refused_busy
    "backgroundWork" -> R.string.edit_message_refused_background_work
    "beforeCompaction" -> R.string.edit_message_refused_before_compaction
    "clearedContext" -> R.string.edit_message_refused_cleared_context
    "unavailable" -> R.string.edit_message_refused_unavailable
    else -> R.string.edit_message_refused_other
}
