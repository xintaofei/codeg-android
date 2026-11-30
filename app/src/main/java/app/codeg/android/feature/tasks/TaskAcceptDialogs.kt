package app.codeg.android.feature.tasks

import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Clear
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.codeg.android.R
import app.codeg.android.core.designsystem.theme.CodegTheme

/*
 * The P3 confirmations (appendix E §E.4): retry / requeue with a note, follow-up with an intent,
 * stop waiting, merge, complete and delete-worktree. Every field lives in the dialog state held by
 * [TaskWrites] (a rotation keeps it), and every confirm re-reads the task before sending.
 */

@Composable
private fun DialogError(error: Throwable?) {
    val e = error ?: return
    Text(taskErrorText(LocalContext.current, e), color = CodegTheme.colors.danger, fontSize = 13.sp)
}

@Composable
private fun Hint(text: String, color: Color = CodegTheme.colors.textSecondary) {
    Text(text, color = color, fontSize = 13.sp)
}

@Composable
private fun DismissButton(sending: Boolean, writes: TaskWrites) {
    TextButton(onClick = writes::dismissDialog, enabled = !sending) { Text(stringResource(R.string.common_cancel)) }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun RestartDialog(d: TaskDialog.Restart, writes: TaskWrites) {
    val colors = CodegTheme.colors
    val retry = d.kind == RestartKind.RETRY
    AlertDialog(
        onDismissRequest = writes::dismissDialog,
        containerColor = colors.bgElevated,
        title = { Text(stringResource(if (retry) R.string.board_restart_title_retry else R.string.board_restart_title_requeue), color = colors.textPrimary) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Hint(stringResource(R.string.board_restart_description))
                OutlinedTextField(
                    value = d.note,
                    onValueChange = { v -> writes.editDialog { (it as? TaskDialog.Restart)?.copy(note = v) ?: it } },
                    placeholder = { Text(stringResource(if (retry) R.string.board_restart_placeholder_retry else R.string.board_restart_placeholder_requeue)) },
                    enabled = !d.sending,
                    minLines = 3,
                    modifier = Modifier.fillMaxWidth(),
                )
                ImageAttachRow(d.images, d.preparing, d.imagesTrimmed, !d.sending, writes::removeDialogImage, writes::attachDialogImages)
                if (d.offerSession) {
                    Text(stringResource(R.string.board_requeue_session_label), color = colors.textTertiary, fontSize = 12.sp)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(true to R.string.board_requeue_session_continue, false to R.string.board_requeue_session_fresh).forEach { (value, res) ->
                            FilterChip(
                                selected = d.continueSession == value,
                                onClick = { writes.editDialog { (it as? TaskDialog.Restart)?.copy(continueSession = value) ?: it } },
                                label = { Text(stringResource(res)) },
                                enabled = !d.sending,
                            )
                        }
                    }
                }
                d.duplicate?.let { dup ->
                    val who = dup.id?.let { id -> dup.title?.let { "#$id ($it)" } ?: "#$id" } ?: stringResource(R.string.board_restart_duplicate_anon)
                    Hint(stringResource(R.string.board_restart_duplicate, who), colors.danger)
                }
                DialogError(d.error)
            }
        },
        confirmButton = {
            ConfirmButtons(
                d.sending,
                enabled = d.canConfirm,
                confirm = stringResource(
                    when {
                        d.duplicate != null -> R.string.board_restart_anyway
                        retry -> R.string.board_action_retry
                        else -> R.string.board_action_requeue
                    },
                ),
                onConfirm = writes::confirmDialog,
            )
        },
        dismissButton = { DismissButton(d.sending, writes) },
    )
}

@StringRes
private fun intentLabel(i: FollowUpIntent): Int = when (i) {
    FollowUpIntent.REVISE -> R.string.board_follow_up_intent_revise
    FollowUpIntent.CONTINUE -> R.string.board_follow_up_intent_continue
    FollowUpIntent.QUESTION -> R.string.board_follow_up_intent_question
    FollowUpIntent.VERIFY -> R.string.board_follow_up_intent_verify
}

@StringRes
private fun intentPlaceholder(i: FollowUpIntent): Int = when (i) {
    FollowUpIntent.REVISE -> R.string.board_follow_up_placeholder_revise
    FollowUpIntent.CONTINUE -> R.string.board_follow_up_placeholder_continue
    FollowUpIntent.QUESTION -> R.string.board_follow_up_placeholder_question
    FollowUpIntent.VERIFY -> R.string.board_follow_up_placeholder_verify
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun FollowUpDialog(d: TaskDialog.FollowUp, writes: TaskWrites) {
    val colors = CodegTheme.colors
    AlertDialog(
        onDismissRequest = writes::dismissDialog,
        containerColor = colors.bgElevated,
        title = { Text(stringResource(R.string.board_action_follow_up), color = colors.textPrimary) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Hint(stringResource(R.string.board_follow_up_description))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FollowUpIntent.entries.forEach { i ->
                        FilterChip(
                            selected = d.intent == i,
                            onClick = { writes.editDialog { (it as? TaskDialog.FollowUp)?.copy(intent = i) ?: it } },
                            label = { Text(stringResource(intentLabel(i))) },
                            enabled = !d.sending,
                        )
                    }
                }
                OutlinedTextField(
                    value = d.text,
                    onValueChange = { v -> writes.editDialog { (it as? TaskDialog.FollowUp)?.copy(text = v) ?: it } },
                    placeholder = { Text(stringResource(intentPlaceholder(d.intent))) },
                    enabled = !d.sending,
                    minLines = 3,
                    modifier = Modifier.fillMaxWidth(),
                )
                ImageAttachRow(d.images, d.preparing, d.imagesTrimmed, !d.sending, writes::removeDialogImage, writes::attachDialogImages)
                DialogError(d.error)
            }
        },
        confirmButton = { ConfirmButtons(d.sending, stringResource(R.string.board_follow_up_send), enabled = d.canConfirm, onConfirm = writes::confirmDialog) },
        dismissButton = { DismissButton(d.sending, writes) },
    )
}

@Composable
internal fun StopWaitingDialog(d: TaskDialog.StopWaiting, writes: TaskWrites) {
    val colors = CodegTheme.colors
    AlertDialog(
        onDismissRequest = writes::dismissDialog,
        containerColor = colors.bgElevated,
        title = { Text(stringResource(R.string.board_stop_waiting_title), color = colors.textPrimary) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Hint(stringResource(R.string.board_stop_waiting_confirm))
                d.task.backgroundWait?.tasks?.forEach { Text("• $it", fontSize = 12.sp, color = colors.textSecondary) }
            }
        },
        confirmButton = { ConfirmButtons(d.sending, stringResource(R.string.board_action_stop_waiting), onConfirm = writes::confirmDialog) },
        dismissButton = { DismissButton(d.sending, writes) },
    )
}

@Composable
internal fun MergeDialog(d: TaskDialog.Merge, writes: TaskWrites) {
    val colors = CodegTheme.colors
    AlertDialog(
        onDismissRequest = writes::dismissDialog,
        containerColor = colors.bgElevated,
        title = { Text(stringResource(R.string.board_merge_title), color = colors.textPrimary) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Hint(stringResource(R.string.board_merge_description, d.task.workBranch ?: "?", d.task.baseBranch ?: "?"))
                if (d.anotherMerging) {
                    Text(
                        stringResource(R.string.board_merge_queue_hint),
                        color = Color(0xFFF5BD5C),
                        fontSize = 13.sp,
                        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(Color(0x1AF5BD5C)).padding(8.dp),
                    )
                }
                OutlinedTextField(
                    value = d.instructions,
                    onValueChange = { v -> writes.editDialog { (it as? TaskDialog.Merge)?.copy(instructions = v) ?: it } },
                    label = { Text(stringResource(R.string.board_merge_instructions)) },
                    placeholder = { Text(stringResource(R.string.board_merge_instructions_placeholder)) },
                    enabled = !d.sending,
                    minLines = 2,
                    modifier = Modifier.fillMaxWidth(),
                )
                CheckRow(d.autoMessage, stringResource(R.string.board_merge_auto_message), !d.sending) { v ->
                    writes.editDialog { (it as? TaskDialog.Merge)?.copy(autoMessage = v) ?: it }
                }
                if (!d.autoMessage) {
                    OutlinedTextField(
                        value = d.message,
                        onValueChange = { v -> writes.editDialog { (it as? TaskDialog.Merge)?.copy(message = v) ?: it } },
                        label = { Text(stringResource(R.string.board_merge_message)) },
                        placeholder = { Text(stringResource(R.string.board_merge_message_placeholder)) },
                        isError = d.message.isBlank(),
                        enabled = !d.sending,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                CheckRow(d.deleteWorktree, stringResource(R.string.board_merge_delete_worktree), !d.sending && d.seeded) { v ->
                    writes.editDialog { (it as? TaskDialog.Merge)?.copy(deleteWorktree = v, worktreeAnswered = true) ?: it }
                }
                WritebackSection(d.writeback, d.sending) { w -> writes.editDialog { (it as? TaskDialog.Merge)?.let { m -> m.copy(writeback = w(m.writeback)) } ?: it } }
                DialogError(d.error)
            }
        },
        confirmButton = {
            ConfirmButtons(
                d.sending,
                stringResource(if (d.anotherMerging) R.string.board_merge_submit_queue else R.string.board_merge_submit),
                enabled = d.canConfirm,
                onConfirm = writes::confirmDialog,
            )
        },
        dismissButton = { DismissButton(d.sending, writes) },
    )
}

@Composable
internal fun CompleteDialog(d: TaskDialog.Complete, writes: TaskWrites) {
    val colors = CodegTheme.colors
    val gone = d.task.isWorktreeGone()
    AlertDialog(
        onDismissRequest = writes::dismissDialog,
        containerColor = colors.bgElevated,
        title = { Text(stringResource(R.string.board_complete_title), color = colors.textPrimary) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Hint(stringResource(if (gone) R.string.board_complete_description_no_worktree else R.string.board_complete_description))
                if (!gone) {
                    CheckRow(d.deleteWorktree, stringResource(R.string.board_complete_delete_worktree), !d.sending && d.seeded) { v ->
                        writes.editDialog { (it as? TaskDialog.Complete)?.copy(deleteWorktree = v, worktreeAnswered = true) ?: it }
                    }
                }
                WritebackSection(d.writeback, d.sending) { w -> writes.editDialog { (it as? TaskDialog.Complete)?.let { c -> c.copy(writeback = w(c.writeback)) } ?: it } }
                DialogError(d.error)
            }
        },
        confirmButton = { ConfirmButtons(d.sending, stringResource(R.string.board_complete_submit), enabled = d.canConfirm, onConfirm = writes::confirmDialog) },
        dismissButton = { DismissButton(d.sending, writes) },
    )
}

@Composable
internal fun RemoveWorktreeDialog(d: TaskDialog.RemoveWorktree, writes: TaskWrites) {
    val colors = CodegTheme.colors
    AlertDialog(
        onDismissRequest = writes::dismissDialog,
        containerColor = colors.bgElevated,
        title = { Text(stringResource(R.string.board_remove_worktree_title), color = colors.textPrimary) },
        text = { Hint(stringResource(R.string.board_remove_worktree_body)) },
        confirmButton = { ConfirmButtons(d.sending, stringResource(R.string.board_action_remove_worktree), onConfirm = writes::confirmDialog) },
        dismissButton = { DismissButton(d.sending, writes) },
    )
}

/**
 * A forge-sourced task's thread comment (`ThreadCommentSection`): whether one is posted when the
 * task finishes, and the agent's draft reply per item, which the user reads and may rewrite.
 * [edit] applies a change to the dialog's current draft.
 */
@Composable
private fun WritebackSection(draft: WritebackDraft?, sending: Boolean, edit: ((WritebackDraft?) -> WritebackDraft?) -> Unit) {
    val w = draft ?: return
    val colors = CodegTheme.colors
    val several = w.items.size > 1
    CheckRow(w.enabled, stringResource(if (several) R.string.board_thread_comment_label_several else R.string.board_thread_comment_label), !sending) { v ->
        edit { it?.withEnabled(v) }
    }
    if (!w.enabled) return
    w.items.forEach { item ->
        val n = item.number ?: return@forEach
        OutlinedTextField(
            value = w.drafts[n].orEmpty(),
            onValueChange = { v -> edit { it?.withDraft(n, v) } },
            label = { Text(stringResource(R.string.board_thread_comment_reply_label, n.toString())) },
            placeholder = { Text(stringResource(R.string.board_thread_comment_placeholder)) },
            enabled = !sending,
            minLines = if (several) 3 else 4,
            modifier = Modifier.fillMaxWidth(),
        )
    }
    Text(stringResource(R.string.board_thread_comment_hint), color = colors.textTertiary, fontSize = 12.sp)
}

@Composable
internal fun DeliverPrDialog(d: TaskDialog.DeliverPr, writes: TaskWrites) {
    val colors = CodegTheme.colors
    val mr = d.mergeRequests
    val remote = (d.remote as? RemoteRead.Ready)?.remote
    // A first delivery of an ordinary task goes to the project's origin: named in full (the
    // instance's web root with its port and path, and the repository), as it was just read.
    val repo = d.task.sourceMeta?.string("owner_repo") ?: d.task.delivery?.string("owner_repo") ?: remote?.let(::destinationLabel).orEmpty()
    val base = d.task.baseBranch.orEmpty()
    fun edit(transform: (TaskDialog.DeliverPr) -> TaskDialog.DeliverPr) = writes.editDialog { (it as? TaskDialog.DeliverPr)?.let(transform) ?: it }
    val title = when {
        d.pushBack -> if (mr) R.string.board_deliver_back_title_mr else R.string.board_deliver_back_title
        d.intoOpen -> if (mr) R.string.board_deliver_update_title_mr else R.string.board_deliver_update_title
        else -> if (mr) R.string.board_deliver_title_mr else R.string.board_deliver_title
    }
    val description = when {
        d.pushBack -> stringResource(
            if (mr) R.string.board_deliver_back_description_mr else R.string.board_deliver_back_description,
            repo,
            d.task.sourceMeta?.int("number")?.toString().orEmpty(),
            d.task.sourceMeta?.string("head_ref").orEmpty(),
        )
        d.intoOpen -> stringResource(if (mr) R.string.board_deliver_update_description_mr else R.string.board_deliver_update_description, d.task.workBranch.orEmpty(), repo)
        d.task.sourceKind == "forge_issue" && d.several ->
            stringResource(if (mr) R.string.board_deliver_description_issues_mr else R.string.board_deliver_description_issues, repo, base)
        d.task.sourceKind == "forge_issue" -> stringResource(if (mr) R.string.board_deliver_description_mr else R.string.board_deliver_description, repo, base)
        d.remoteBlocked -> stringResource(
            when (d.remote) {
                RemoteRead.Failed -> R.string.board_deliver_remote_failed
                is RemoteRead.Ready -> R.string.board_deliver_remote_unsupported
                else -> R.string.board_deliver_remote_loading
            },
        )
        else -> stringResource(if (mr) R.string.board_deliver_description_local_mr else R.string.board_deliver_description_local, repo, base)
    }
    AlertDialog(
        onDismissRequest = writes::dismissDialog,
        containerColor = colors.bgElevated,
        title = { Text(stringResource(title), color = colors.textPrimary) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Hint(description)
                if (!d.opensOne) d.task.recordedPullRequest()?.let { Text(it, color = colors.accent, fontSize = 12.sp) }
                if (d.opensOne) {
                    OutlinedTextField(
                        value = d.title,
                        onValueChange = { v -> edit { it.copy(title = v) } },
                        label = { Text(stringResource(if (mr) R.string.board_deliver_title_label_mr else R.string.board_deliver_title_label)) },
                        enabled = !d.sending,
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    CheckRow(d.draft, stringResource(R.string.board_deliver_draft), !d.sending) { v -> edit { it.copy(draft = v) } }
                }
                if (d.several) {
                    Text(stringResource(R.string.board_deliver_closes_label), color = colors.textTertiary, fontSize = 12.sp)
                    d.task.numberedSourceItems().forEach { item ->
                        val n = item.number ?: return@forEach
                        CheckRow(n in d.closes, "#$n ${item.title.orEmpty()}", !d.sending && d.closesEditable) { v ->
                            edit { it.copy(closes = if (v) it.closes + n else it.closes - n) }
                        }
                    }
                    Text(
                        stringResource(
                            when {
                                d.closesEditable -> R.string.board_deliver_closes_hint
                                mr -> R.string.board_deliver_closes_fixed_mr
                                else -> R.string.board_deliver_closes_fixed
                            },
                        ),
                        color = colors.textTertiary,
                        fontSize = 12.sp,
                    )
                }
                CheckRow(d.markDone, stringResource(if (d.pushBack) R.string.board_deliver_back_mark_done else R.string.board_deliver_mark_done), !d.sending) { v ->
                    edit { it.copy(markDone = v) }
                }
                if (!d.task.isWorktreeGone()) {
                    CheckRow(
                        d.markDone && d.deleteWorktree,
                        stringResource(if (d.pushBack) R.string.board_deliver_back_delete_worktree else R.string.board_deliver_delete_worktree),
                        !d.sending && d.markDone && d.seeded,
                    ) { v -> edit { it.copy(deleteWorktree = v, worktreeAnswered = true) } }
                }
                if (!d.markDone) {
                    Text(stringResource(if (mr) R.string.board_deliver_keep_open_hint_mr else R.string.board_deliver_keep_open_hint), color = colors.textTertiary, fontSize = 12.sp)
                }
                when (val f = d.files) {
                    FilesRead.Loading -> Hint(stringResource(R.string.board_deliver_files_loading))
                    is FilesRead.Failed -> {
                        Text(stringResource(R.string.board_deliver_files_failed, taskErrorText(LocalContext.current, f.error)), color = colors.danger, fontSize = 13.sp)
                        TextButton(onClick = writes::retryUncommittedFiles, enabled = !d.sending) { Text(stringResource(R.string.common_retry)) }
                    }
                    else -> Unit
                }
                val leftovers = d.leftovers
                if (!leftovers.isNullOrEmpty()) {
                    Column(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(colors.textTertiary.copy(alpha = 0.08f)).padding(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            pluralStringResource(R.plurals.board_deliver_uncommitted, leftovers.size, leftovers.size, d.task.workBranch.orEmpty()),
                            color = colors.textPrimary,
                            fontSize = 13.sp,
                        )
                        // Every file the commit takes, scrollable — Confirm publishes all of them.
                        Column(Modifier.fillMaxWidth().heightIn(max = 180.dp).verticalScroll(rememberScrollState())) {
                            leftovers.forEach { f ->
                                Text("${f.status}  ${f.file}", fontFamily = FontFamily.Monospace, fontSize = 11.sp, color = colors.textSecondary)
                            }
                        }
                        OutlinedTextField(
                            value = d.commitMessage,
                            onValueChange = { v -> edit { it.copy(commitMessage = v) } },
                            label = { Text(stringResource(R.string.board_deliver_commit_message)) },
                            isError = d.commitMessage.isBlank(),
                            enabled = !d.sending,
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Text(stringResource(R.string.board_deliver_uncommitted_hint), color = colors.textTertiary, fontSize = 12.sp)
                    }
                }
                WritebackSection(d.writeback, d.sending) { w -> edit { it.copy(writeback = w(it.writeback)) } }
                DialogError(d.error)
            }
        },
        confirmButton = {
            ConfirmButtons(
                d.sending,
                stringResource(
                    when {
                        d.commits -> if (d.opensOne) R.string.board_deliver_commit_submit else R.string.board_deliver_commit_push_submit
                        d.opensOne -> R.string.board_deliver_submit
                        else -> R.string.board_deliver_push_submit
                    },
                ),
                enabled = d.canConfirm,
                onConfirm = writes::confirmDialog,
            )
        },
        dismissButton = { DismissButton(d.sending, writes) },
    )
}

/**
 * Images on a note or a description: a chip per image (removable), "attach", a spinner while
 * picked ones are prepared and a line when some were left out. [onPrepare] gets how many were
 * picked and the work that turns them into blocks — run by the view model, off the UI, so a
 * rotation keeps them; downscaled like a chat's attachments, within the same caps.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ImageAttachRow(
    images: List<kotlinx.serialization.json.JsonObject>,
    preparing: Int,
    trimmed: Boolean,
    enabled: Boolean,
    onRemove: (Int) -> Unit,
    onPrepare: (Int, suspend () -> List<kotlinx.serialization.json.JsonObject>) -> Unit,
) {
    val colors = CodegTheme.colors
    val resolver = LocalContext.current.applicationContext.contentResolver
    val prep = app.codeg.android.feature.sessiondetail.AttachmentPrep
    val pick = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.PickMultipleVisualMedia(app.codeg.android.feature.sessiondetail.AttachmentPrep.MAX_COUNT),
    ) { uris ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        onPrepare(uris.size) { uris.mapNotNull { prep.fromUri(it, resolver) }.map { DescriptionBlocks.image(it.base64, it.mimeType) } }
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        images.forEachIndexed { i, img ->
            ImageThumb(img, i, onRemove = if (enabled) ({ onRemove(i) }) else null)
        }
        if (preparing > 0) androidx.compose.material3.CircularProgressIndicator(Modifier.padding(4.dp), strokeWidth = 2.dp)
        TextButton(
            onClick = { pick.launch(androidx.activity.result.PickVisualMediaRequest(androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia.ImageOnly)) },
            enabled = enabled && images.size < app.codeg.android.feature.sessiondetail.AttachmentPrep.MAX_COUNT,
        ) { Text(stringResource(R.string.board_editor_attach_image)) }
    }
    if (preparing > 0) Text(stringResource(R.string.board_editor_images_preparing), color = colors.textTertiary, fontSize = 12.sp)
    if (trimmed) Text(stringResource(R.string.board_editor_images_too_large), color = colors.danger, fontSize = 12.sp)
}

/** A bulk confirmation: start all / archive all, with the count. */
@Composable
internal fun BulkDialog(b: BulkConfirm, writes: TaskWrites) {
    val colors = CodegTheme.colors
    val n = b.tasks.size
    val start = b is BulkConfirm.StartAll
    AlertDialog(
        onDismissRequest = writes::dismissBulk,
        containerColor = colors.bgElevated,
        title = {
            Text(
                androidx.compose.ui.res.pluralStringResource(if (start) R.plurals.board_start_all_confirm else R.plurals.board_archive_all_confirm, n, n),
                color = colors.textPrimary,
            )
        },
        text = { Hint(stringResource(if (start) R.string.board_start_all_body else R.string.board_archive_all_body)) },
        confirmButton = {
            ConfirmButtons(b.sending, stringResource(if (start) R.string.board_action_start_all else R.string.board_action_archive_all), onConfirm = writes::confirmBulk)
        },
        dismissButton = { TextButton(onClick = writes::dismissBulk, enabled = !b.sending) { Text(stringResource(R.string.common_cancel)) } },
    )
}

/**
 * One image block as a recognizable preview: its picture when it carries its bytes (`data`),
 * otherwise the name its `uri` ends in; [onRemove] adds a remove badge.
 */
@Composable
internal fun ImageThumb(img: kotlinx.serialization.json.JsonObject, index: Int, onRemove: (() -> Unit)?) {
    val colors = CodegTheme.colors
    val data = (img["data"] as? kotlinx.serialization.json.JsonPrimitive)?.takeIf { it.isString }?.content
    val bitmap = androidx.compose.runtime.remember(data) {
        data?.let {
            runCatching {
                val bytes = android.util.Base64.decode(it, android.util.Base64.DEFAULT)
                val opts = android.graphics.BitmapFactory.Options().apply { inSampleSize = 4 }
                android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)?.asImageBitmap()
            }.getOrNull()
        }
    }
    val label = stringResource(R.string.board_editor_image, index + 1)
    androidx.compose.foundation.layout.Box(Modifier.size(64.dp).clip(RoundedCornerShape(8.dp)).background(colors.textTertiary.copy(alpha = 0.12f))) {
        if (bitmap != null) {
            androidx.compose.foundation.Image(bitmap, label, contentScale = androidx.compose.ui.layout.ContentScale.Crop, modifier = Modifier.matchParentSize())
        } else {
            val name = (img["uri"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.substringAfterLast('/')?.takeIf { it.isNotBlank() } ?: label
            Text(name, fontSize = 10.sp, color = colors.textSecondary, maxLines = 3, modifier = Modifier.align(androidx.compose.ui.Alignment.Center).padding(4.dp))
        }
        if (onRemove != null) {
            androidx.compose.foundation.layout.Box(
                Modifier.align(androidx.compose.ui.Alignment.TopEnd).padding(2.dp).size(20.dp).clip(RoundedCornerShape(10.dp))
                    .background(colors.bg.copy(alpha = 0.8f)).clickable(onClick = onRemove),
                contentAlignment = androidx.compose.ui.Alignment.Center,
            ) {
                androidx.compose.material3.Icon(Icons.Rounded.Clear, stringResource(R.string.board_editor_image_remove), tint = colors.textPrimary, modifier = Modifier.size(14.dp))
            }
        }
    }
}
