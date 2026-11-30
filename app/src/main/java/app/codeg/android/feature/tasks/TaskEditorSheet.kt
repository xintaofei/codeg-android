package app.codeg.android.feature.tasks

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.codeg.android.R
import app.codeg.android.core.designsystem.theme.CodegTheme
import app.codeg.android.core.model.AgentType
import app.codeg.android.core.model.FolderDetail
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * The new / edit to-do sheet (appendix E §E.2.2): title, description with its images (read-only
 * when it holds references or embedded files), project, base branch, agent (inherit or one agent
 * with its defaults), templates (apply, save, delete). Its draft and its save live in [TaskWrites], so a rotation or a failed save
 * keeps everything typed, and a second tap while saving does nothing.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TaskEditorSheet(state: TaskEditorState, writes: TaskWrites, folders: List<FolderDetail>) {
    val colors = CodegTheme.colors
    val context = LocalContext.current
    val draft = state.draft
    val sheet = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(onDismissRequest = writes::dismissEditor, sheetState = sheet, containerColor = colors.bgElevated) {
        Column(
            Modifier.fillMaxWidth().imePadding().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                stringResource(if (draft.isEdit) R.string.board_editor_edit_title else R.string.board_editor_new_title),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = colors.textPrimary,
            )
            if (state.conflict) {
                Column(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(colors.danger.copy(alpha = 0.10f)).padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(stringResource(R.string.board_editor_conflict), color = colors.textPrimary, fontSize = 13.sp)
                    OutlinedButton(onClick = writes::rebaseEditor, enabled = !state.saving) { Text(stringResource(R.string.board_editor_reload)) }
                }
            }
            // Typed text is held here too (seeded from the draft, re-seeded whenever the draft changes other
            // than by typing — a template, a reload), so the field never waits on a round trip through
            // the view model. A keystroke shows only once the draft took it, and the fields are locked
            // while a save or a reload is out, so what they show is always the draft a save sends.
            var title by rememberSaveable(state.revision) { mutableStateOf(draft.title) }
            var description by rememberSaveable(state.revision) { mutableStateOf(draft.description) }
            var baseBranch by rememberSaveable(state.revision) { mutableStateOf(draft.baseBranch) }
            OutlinedTextField(
                value = title,
                onValueChange = { v -> if (writes.updateDraft { it.withTitle(v) }) title = v },
                enabled = !state.saving,
                label = { Text(stringResource(R.string.board_editor_title)) },
                placeholder = { Text(stringResource(R.string.board_editor_title_placeholder)) },
                isError = state.problem == DraftProblem.TITLE,
                supportingText = if (state.problem == DraftProblem.TITLE) { { Text(stringResource(R.string.board_editor_title_required)) } } else null,
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            if (draft.descriptionEditable) {
                OutlinedTextField(
                    value = description,
                    onValueChange = { v -> if (writes.updateDraft { it.withDescription(v) }) description = v },
                    enabled = !state.saving,
                    label = { Text(stringResource(R.string.board_editor_description)) },
                    placeholder = { Text(stringResource(R.string.board_editor_description_placeholder)) },
                    isError = state.problem == DraftProblem.DESCRIPTION,
                    supportingText = if (state.problem == DraftProblem.DESCRIPTION) { { Text(stringResource(R.string.board_editor_description_required)) } } else null,
                    minLines = 4,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 120.dp),
                )
                Attachments(draft, enabled = !state.saving, writes)
            } else {
                Labeled(stringResource(R.string.board_editor_description)) {
                    Text(draft.description.ifBlank { "—" }, color = colors.textPrimary, maxLines = 8)
                    Note(stringResource(R.string.board_editor_description_locked))
                }
            }
            FolderField(draft, folders, state.problem, enabled = !state.saving) { id -> writes.updateDraft { it.withFolder(id) } }
            if (draft.baseBranchEditable) {
                OutlinedTextField(
                    value = baseBranch,
                    onValueChange = { v -> if (writes.updateDraft { it.withBaseBranch(v) }) baseBranch = v },
                    enabled = !state.saving,
                    label = { Text(stringResource(R.string.board_editor_base_branch)) },
                    placeholder = { Text(stringResource(R.string.board_editor_base_branch_hint)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            } else if (draft.original?.sourceKind != "forge_pr") {
                Labeled(stringResource(R.string.board_editor_base_branch)) {
                    Text(draft.original?.baseBranch ?: draft.baseBranch.ifEmpty { "—" }, color = colors.textPrimary)
                    Note(stringResource(R.string.board_editor_base_branch_locked))
                }
            }
            AgentField(state, onPick = { choice -> writes.updateDraft { it.withAgent(choice) } })
            Templates(state, writes)
            state.error?.takeUnless { state.conflict }?.let { Text(taskErrorText(context, it), color = colors.danger, fontSize = 13.sp) }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp, androidx.compose.ui.Alignment.End)) {
                TextButton(onClick = writes::dismissEditor, enabled = !state.saving) { Text(stringResource(R.string.common_cancel)) }
                Button(
                    onClick = writes::saveEditor,
                    enabled = !state.saving && !state.conflict && writes.writable() == app.codeg.android.core.data.CapabilityState.SUPPORTED,
                    colors = ButtonDefaults.buttonColors(containerColor = colors.accent, contentColor = colors.onAccent),
                ) {
                    if (state.saving) CircularProgressIndicator(Modifier.padding(2.dp).heightIn(max = 16.dp), strokeWidth = 2.dp, color = colors.onAccent)
                    else Text(stringResource(R.string.board_editor_save))
                }
            }
        }
    }
}

@Composable
private fun Labeled(label: String, content: @Composable () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(label, fontSize = 12.sp, color = CodegTheme.colors.textTertiary)
        content()
    }
}

@Composable
private fun Note(text: String) {
    Text(text, fontSize = 12.sp, color = CodegTheme.colors.textSecondary)
}

/** A tap target that opens a dropdown of choices. */
@Composable
private fun Picker(label: String, value: String, enabled: Boolean, isError: Boolean = false, items: @Composable (close: () -> Unit) -> Unit) {
    val colors = CodegTheme.colors
    var open by remember { mutableStateOf(false) }
    Labeled(label) {
        Box {
            Text(
                value,
                color = if (isError) colors.danger else if (enabled) colors.textPrimary else colors.textSecondary,
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .background(colors.textTertiary.copy(alpha = 0.10f))
                    .clickable(enabled = enabled) { open = true }
                    .padding(horizontal = 12.dp, vertical = 12.dp),
            )
            DropdownMenu(expanded = open, onDismissRequest = { open = false }) { items { open = false } }
        }
    }
}

@Composable
private fun FolderField(draft: TaskDraft, folders: List<FolderDetail>, problem: DraftProblem?, enabled: Boolean, onPick: (Int) -> Unit) {
    val missing = problem == DraftProblem.FOLDER || problem == DraftProblem.FOLDER_GONE
    val name = folders.firstOrNull { it.id == draft.folderId }?.name
        ?: draft.folderId?.let { "#$it" }
        ?: stringResource(R.string.board_editor_folder_required)
    Picker(stringResource(R.string.board_editor_project), name, enabled = draft.folderEditable && enabled, isError = missing) { close ->
        folders.forEach { f ->
            DropdownMenuItem(text = { Text(f.name) }, onClick = { close(); onPick(f.id) })
        }
    }
    if (problem == DraftProblem.FOLDER_GONE) Text(stringResource(R.string.board_editor_folder_gone), color = CodegTheme.colors.danger, fontSize = 12.sp)
    if (!draft.folderEditable) Note(stringResource(R.string.board_editor_folder_locked))
}

@Composable
private fun AgentField(state: TaskEditorState, onPick: (AgentChoice) -> Unit) {
    val draft = state.draft
    val locked = draft.agentLocked(state.replacesConversation)
    val agents = state.agents.orEmpty()
    val label = when (val a = draft.agent) {
        AgentChoice.Untouched -> draft.original?.configAgentType?.let { agentName(it, state) }
            ?: stringResource(R.string.board_editor_agent_unchanged)
        AgentChoice.Inherit -> stringResource(R.string.board_editor_agent_inherit)
        is AgentChoice.Agent -> agentName(a.wire, state)
    }
    Picker(stringResource(R.string.board_editor_agent), label, enabled = !locked && !state.saving) { close ->
        DropdownMenuItem(text = { Text(stringResource(R.string.board_editor_agent_inherit)) }, onClick = { close(); onPick(AgentChoice.Inherit) })
        agents.forEach { a ->
            DropdownMenuItem(
                text = { Text(a.name.ifBlank { a.agentType.displayName }) },
                onClick = { close(); onPick(AgentChoice.Agent(a.agentType.wire)) },
            )
        }
    }
    Note(stringResource(if (locked) R.string.board_editor_agent_locked else R.string.board_editor_agent_defaults_hint))
}

private fun agentName(wire: String, state: TaskEditorState): String =
    state.agents?.firstOrNull { it.agentType.wire == wire }?.name?.takeIf { it.isNotBlank() } ?: AgentType.fromWire(wire).displayName

@Composable
private fun Templates(state: TaskEditorState, writes: TaskWrites) {
    val colors = CodegTheme.colors
    val context = LocalContext.current
    var shown by rememberSaveable { mutableStateOf(false) }
    val busy = state.saving || state.templateBusy
    Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
        TextButton(onClick = { shown = !shown; if (shown && state.templates == null) writes.loadTemplates() }, enabled = !state.saving) {
            Text(stringResource(R.string.board_editor_templates))
        }
        TextButton(onClick = { writes.saveTemplate() }, enabled = !busy && writes.writable() == app.codeg.android.core.data.CapabilityState.SUPPORTED) {
            Text(stringResource(R.string.board_editor_template_save))
        }
        if (state.templateBusy) CircularProgressIndicator(Modifier.heightIn(max = 16.dp), strokeWidth = 2.dp)
    }
    state.templateError?.let { Text(taskErrorText(context, it), color = colors.danger, fontSize = 12.sp) }
    state.templateConfirm?.let { c ->
        AlertDialog(
            onDismissRequest = writes::dismissTemplateConfirm,
            containerColor = colors.bgElevated,
            title = {
                Text(
                    stringResource(if (c is TemplateConfirm.Delete) R.string.board_editor_template_delete_title else R.string.board_editor_template_overwrite_title),
                    color = colors.textPrimary,
                )
            },
            text = {
                Text(
                    stringResource(
                        if (c is TemplateConfirm.Delete) R.string.board_editor_template_delete_body else R.string.board_editor_template_overwrite_body,
                        c.template.name,
                    ),
                    color = colors.textSecondary,
                )
            },
            confirmButton = {
                TextButton(onClick = writes::confirmTemplate, enabled = !state.templateBusy) {
                    Text(stringResource(if (c is TemplateConfirm.Delete) R.string.board_action_delete else R.string.board_editor_template_replace))
                }
            },
            dismissButton = { TextButton(onClick = writes::dismissTemplateConfirm) { Text(stringResource(R.string.common_cancel)) } },
        )
    }
    if (!shown) return
    when {
        state.templatesLoading && state.templates == null -> CircularProgressIndicator(Modifier.heightIn(max = 20.dp), strokeWidth = 2.dp)
        state.templates.isNullOrEmpty() -> Note(stringResource(R.string.board_editor_templates_empty))
        else -> Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            state.templates.forEach { t ->
                Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                    Column(
                        Modifier.weight(1f).clip(RoundedCornerShape(8.dp)).clickable(enabled = !busy) { writes.applyTemplate(t); shown = false }.padding(8.dp),
                    ) {
                        Text(t.name.ifBlank { t.title }, color = colors.textPrimary, fontWeight = FontWeight.Medium)
                        if (t.displayText.isNotBlank()) Text(t.displayText, color = colors.textSecondary, fontSize = 12.sp, maxLines = 2)
                    }
                    IconButton(onClick = { writes.requestDeleteTemplate(t) }, enabled = !busy) {
                        Icon(Icons.Rounded.DeleteOutline, stringResource(R.string.board_editor_template_delete), tint = colors.textTertiary)
                    }
                }
            }
        }
    }
}

/**
 * The description's images: the stored ones and any picked here, each removable, plus "attach".
 * Picked images are downscaled and encoded like a chat's (`AttachmentPrep`), within the same caps.
 */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun Attachments(draft: TaskDraft, enabled: Boolean, writes: TaskWrites) {
    val colors = CodegTheme.colors
    val context = LocalContext.current
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    var tooMuch by remember { mutableStateOf(false) }
    val pick = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.PickMultipleVisualMedia(app.codeg.android.feature.sessiondetail.AttachmentPrep.MAX_COUNT),
    ) { uris ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        scope.launch {
            val prepared = uris.mapNotNull { app.codeg.android.feature.sessiondetail.AttachmentPrep.fromUri(it, context.contentResolver) }
            val added = prepared.map { DescriptionBlocks.image(it.base64, it.mimeType) }
            // Over the caps: keep what fits, and say so.
            var trimmed = prepared.size < uris.size
            writes.updateDraft { d ->
                val all = d.images + added
                val fit = fitImages(all)
                trimmed = trimmed || fit.size < all.size
                d.withImages(fit)
            }
            tooMuch = trimmed
        }
    }
    androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        draft.images.forEachIndexed { i, _ ->
            androidx.compose.material3.InputChip(
                selected = false,
                onClick = {},
                enabled = enabled,
                label = { Text(stringResource(R.string.board_editor_image, i + 1)) },
                trailingIcon = {
                    IconButton(onClick = { writes.updateDraft { d -> d.withImages(d.images.filterIndexed { j, _ -> j != i }) } }, enabled = enabled) {
                        Icon(androidx.compose.material.icons.Icons.Rounded.Close, stringResource(R.string.board_editor_image_remove), tint = colors.textTertiary)
                    }
                },
            )
        }
        TextButton(
            onClick = { pick.launch(androidx.activity.result.PickVisualMediaRequest(androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia.ImageOnly)) },
            enabled = enabled && draft.images.size < app.codeg.android.feature.sessiondetail.AttachmentPrep.MAX_COUNT,
        ) { Text(stringResource(R.string.board_editor_attach_image)) }
    }
    if (tooMuch) Text(stringResource(R.string.board_editor_images_too_large), color = colors.danger, fontSize = 12.sp)
}

/** The leading images that fit the caps of one request: the count, and the bytes picked here. */
internal fun fitImages(images: List<JsonObject>): List<JsonObject> {
    val prep = app.codeg.android.feature.sessiondetail.AttachmentPrep
    var bytes = 0L
    val out = ArrayList<JsonObject>()
    for (img in images) {
        if (out.size >= prep.MAX_COUNT) break
        val data = (img["data"] as? JsonPrimitive)?.contentOrNull
        val size = data?.let { it.length.toLong() * 3 / 4 } ?: 0L
        if (bytes + size > prep.MAX_TOTAL_BYTES) break
        bytes += size
        out += img
    }
    return out
}
