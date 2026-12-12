package app.codeg.android.feature.tasks

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.codeg.android.R
import app.codeg.android.core.designsystem.theme.CodegTheme
import app.codeg.android.core.model.FolderDetail

private fun scenarioLabel(id: String): Int = when (id) {
    "fix" -> R.string.board_forge_scenario_fix
    "plan_first" -> R.string.board_forge_scenario_plan_first
    "review_fix" -> R.string.board_forge_scenario_review_fix
    else -> R.string.board_forge_scenario_review_only
}

private fun scenarioHint(id: String): Int = when (id) {
    "fix" -> R.string.board_forge_scenario_fix_hint
    "plan_first" -> R.string.board_forge_scenario_plan_first_hint
    "review_fix" -> R.string.board_forge_scenario_review_fix_hint
    else -> R.string.board_forge_scenario_review_only_hint
}

private fun usesMr(provider: String?) = provider == "gitlab" || provider == "cnb"

/**
 * A to-do from one of the project's forge issues or pull requests: pick the project, the list
 * and the item, then how to handle it (desktop `ForgeStartDialog`).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ForgeCreateSheet(state: ForgeCreateState, creator: ForgeTaskCreator, folders: List<FolderDetail>, onOpenTask: (Int) -> Unit) {
    val colors = CodegTheme.colors
    val sheet = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(onDismissRequest = creator::dismiss, sheetState = sheet, containerColor = colors.bgElevated) {
        Column(
            Modifier.fillMaxWidth().imePadding().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            val trigger = state.trigger
            if (trigger == null) PickStep(state, creator, folders) else TriggerStep(state, trigger, creator, onOpenTask)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PickStep(state: ForgeCreateState, creator: ForgeTaskCreator, folders: List<FolderDetail>) {
    val colors = CodegTheme.colors
    val context = LocalContext.current
    Text(stringResource(R.string.board_forge_title), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, color = colors.textPrimary)
    var folderOpen by remember { mutableStateOf(false) }
    Box {
        Text(
            folders.firstOrNull { it.id == state.folderId }?.displayName ?: "#${state.folderId}",
            color = colors.textPrimary,
            modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(colors.textTertiary.copy(alpha = 0.10f))
                .clickable { folderOpen = true }.padding(12.dp),
        )
        DropdownMenu(expanded = folderOpen, onDismissRequest = { folderOpen = false }) {
            folders.forEach { f -> DropdownMenuItem(text = { Text(f.displayName) }, onClick = { folderOpen = false; creator.selectFolder(f.id) }) }
        }
    }
    when (val r = state.remote) {
        RemoteRead.Loading, RemoteRead.NotNeeded -> { CircularProgressIndicator(Modifier.padding(8.dp)); return }
        RemoteRead.Failed -> { Text(stringResource(R.string.board_deliver_remote_failed), color = colors.danger, fontSize = 13.sp); return }
        is RemoteRead.Ready -> if (r.remote?.supported != true) {
            Text(stringResource(R.string.board_forge_no_remote), color = colors.textSecondary, fontSize = 13.sp)
            return
        }
    }
    val remote = state.forge ?: return
    Text("${remote.serverHost}/${remote.ownerRepo}", fontSize = 12.sp, color = colors.textTertiary)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilterChip(selected = state.tab == ForgeTab.ISSUES, onClick = { creator.selectTab(ForgeTab.ISSUES) }, label = { Text(stringResource(R.string.board_forge_tab_issues)) })
        FilterChip(
            selected = state.tab == ForgeTab.PRS,
            onClick = { creator.selectTab(ForgeTab.PRS) },
            label = { Text(stringResource(if (usesMr(remote.provider)) R.string.board_forge_tab_mrs else R.string.board_forge_tab_prs)) },
        )
    }
    OutlinedTextField(
        value = state.query,
        onValueChange = creator::setQuery,
        placeholder = { Text(stringResource(R.string.board_forge_search)) },
        leadingIcon = { Icon(Icons.Rounded.Search, null) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        keyboardActions = KeyboardActions(onSearch = { creator.load(reset = true) }),
        modifier = Modifier.fillMaxWidth(),
    )
    state.error?.let { Text(taskErrorText(context, it), color = colors.danger, fontSize = 13.sp) }
    if (state.rows.isEmpty() && !state.loading && state.error == null) {
        Text(stringResource(R.string.board_forge_empty), color = colors.textTertiary, fontSize = 13.sp)
    }
    state.rows.forEach { row ->
        Column(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).clickable { creator.pick(row) }.padding(vertical = 8.dp, horizontal = 4.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text("#${row.number} ${row.title}", color = colors.textPrimary, maxLines = 2, overflow = TextOverflow.Ellipsis)
            val meta = listOfNotNull(row.author, row.labels.takeIf { it.isNotEmpty() }?.joinToString(", ") { it.name }, if (row.draft) stringResource(R.string.board_forge_draft) else null)
            if (meta.isNotEmpty()) Text(meta.joinToString(" · "), color = colors.textTertiary, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
    if (state.loading) CircularProgressIndicator(Modifier.padding(8.dp))
    else if (state.hasNext) OutlinedButton(onClick = { creator.load(reset = false) }) { Text(stringResource(R.string.board_forge_more)) }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TriggerStep(state: ForgeCreateState, t: ForgeTrigger, creator: ForgeTaskCreator, onOpenTask: (Int) -> Unit) {
    val colors = CodegTheme.colors
    val context = LocalContext.current
    val remote = state.forge
    val row = t.row
    Row(verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = creator::unpick, enabled = !t.creating) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, stringResource(R.string.common_back)) }
        Text("#${row.number} ${row.title}", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, color = colors.textPrimary, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
    val repo = remote?.let { "${it.serverHost}/${it.ownerRepo}" }.orEmpty()
    Text(
        stringResource(
            when {
                !row.isPr -> R.string.board_forge_description
                usesMr(remote?.provider) -> R.string.board_forge_description_mr
                else -> R.string.board_forge_description_pr
            },
            repo,
        ),
        fontSize = 13.sp,
        color = colors.textSecondary,
    )
    row.body?.takeIf { it.isNotBlank() }?.let {
        Text(it, fontSize = 12.sp, color = colors.textTertiary, maxLines = 6, overflow = TextOverflow.Ellipsis)
    }
    Text(stringResource(R.string.board_forge_scenario_label), fontSize = 12.sp, color = colors.textTertiary)
    scenariosFor(row.isPr).forEach { id ->
        Column(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp))
                .background(if (t.scenario == id) colors.accent.copy(alpha = 0.10f) else colors.textTertiary.copy(alpha = 0.06f))
                .clickable(enabled = !t.creating) { creator.editTrigger { it.copy(scenario = id) } }.padding(10.dp),
        ) {
            Text(stringResource(scenarioLabel(id)), color = colors.textPrimary, fontWeight = if (t.scenario == id) FontWeight.SemiBold else FontWeight.Normal)
            Text(stringResource(scenarioHint(id)), color = colors.textSecondary, fontSize = 12.sp)
        }
    }
    CheckRow(t.writeback, stringResource(R.string.board_forge_writeback), !t.creating) { v -> creator.editTrigger { it.copy(writeback = v) } }
    Text(stringResource(R.string.board_forge_writeback_hint), fontSize = 12.sp, color = colors.textTertiary)
    OutlinedTextField(
        value = t.instruction,
        onValueChange = { v -> creator.editTrigger { it.copy(instruction = v) } },
        placeholder = { Text(stringResource(R.string.board_forge_instruction)) },
        enabled = !t.creating,
        minLines = 2,
        modifier = Modifier.fillMaxWidth(),
    )
    var agentOpen by remember { mutableStateOf(false) }
    Box {
        Text(
            t.agentType?.let { w -> state.agents?.firstOrNull { it.agentType.wire == w }?.name?.takeIf { it.isNotBlank() } ?: app.codeg.android.core.model.AgentType.fromWire(w).displayName }
                ?: stringResource(R.string.board_editor_agent_inherit),
            color = colors.textPrimary,
            modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(colors.textTertiary.copy(alpha = 0.10f))
                .clickable(enabled = !t.creating) { agentOpen = true }.padding(12.dp),
        )
        DropdownMenu(expanded = agentOpen, onDismissRequest = { agentOpen = false }) {
            DropdownMenuItem(text = { Text(stringResource(R.string.board_editor_agent_inherit)) }, onClick = { agentOpen = false; creator.editTrigger { it.copy(agentType = null) } })
            state.agents.orEmpty().forEach { a ->
                DropdownMenuItem(text = { Text(a.name.ifBlank { a.agentType.displayName }) }, onClick = { agentOpen = false; creator.editTrigger { it.copy(agentType = a.agentType.wire) } })
            }
        }
    }
    t.duplicate?.let { d ->
        Text(stringResource(R.string.board_forge_duplicate, d.title, taskStatusLabel(d)), color = colors.danger, fontSize = 13.sp)
        TextButton(onClick = { onOpenTask(d.id); creator.dismiss() }, enabled = !t.creating) { Text(stringResource(R.string.board_forge_view_existing)) }
    }
    if (t.mismatch != null || t.mismatchNoRemote) {
        Text(
            stringResource(R.string.board_forge_folder_mismatch, t.mismatch?.let { "${it.serverHost}/${it.ownerRepo}" } ?: "—"),
            color = colors.danger,
            fontSize = 13.sp,
        )
    }
    t.error?.let { Text(taskErrorText(context, it), color = colors.danger, fontSize = 13.sp) }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End)) {
        TextButton(onClick = creator::dismiss, enabled = !t.creating) { Text(stringResource(R.string.common_cancel)) }
        Button(
            onClick = { creator.create(force = t.duplicate != null) },
            enabled = !t.creating && remote != null,
            colors = ButtonDefaults.buttonColors(containerColor = colors.accent, contentColor = colors.onAccent),
        ) {
            if (t.creating) CircularProgressIndicator(Modifier.padding(2.dp), strokeWidth = 2.dp, color = colors.onAccent)
            else Text(stringResource(if (t.duplicate != null) R.string.board_forge_create_anyway else R.string.board_forge_create))
        }
    }
}
