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
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.codeg.android.R
import app.codeg.android.core.designsystem.theme.CodegTheme
import app.codeg.android.core.model.AgentType

private fun stageLabel(stage: String): Int = when (stage) {
    "all" -> R.string.board_settings_stage_all
    "work" -> R.string.board_settings_stage_work
    "retry" -> R.string.board_settings_stage_retry
    "return" -> R.string.board_settings_stage_return
    else -> R.string.board_settings_stage_merge
}

/**
 * A project's (or the global) task settings (desktop `TaskSettingsDialog`): where the defaults
 * come from, the default agent, auto-processing and its concurrency, merging, the worktree and
 * its commands, compaction, and per-stage instructions. Saved by [TaskSettingsEditor], which
 * changes only the keys edited here.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun TaskSettingsSheet(state: TaskSettingsState, editor: TaskSettingsEditor, folderName: String?) {
    val colors = CodegTheme.colors
    val context = LocalContext.current
    val sheet = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(onDismissRequest = editor::dismiss, sheetState = sheet, containerColor = colors.bgElevated) {
        Column(
            Modifier.fillMaxWidth().imePadding().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(stringResource(R.string.board_settings_title), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, color = colors.textPrimary)
            Text(
                if (state.folderId == GLOBAL_TASK_SETTINGS) stringResource(R.string.board_settings_scope_global_hint)
                else stringResource(R.string.board_settings_description, folderName ?: "#${state.folderId}"),
                fontSize = 13.sp,
                color = colors.textSecondary,
            )
            if (state.conflict) {
                Column(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(colors.danger.copy(alpha = 0.10f)).padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(stringResource(R.string.board_settings_conflict), color = colors.textPrimary, fontSize = 13.sp)
                    OutlinedButton(onClick = editor::reload, enabled = !state.saving) { Text(stringResource(R.string.board_editor_reload)) }
                }
            }
            val draft = state.draft
            if (draft == null) {
                if (state.loading) CircularProgressIndicator(Modifier.padding(8.dp))
                state.error?.let { Text(taskErrorText(context, it), color = colors.danger, fontSize = 13.sp) }
                return@Column
            }
            val enabled = !state.saving && !state.loading
            if (!draft.isGlobal) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(selected = !draft.custom, onClick = { editor.edit { it.withCustom(false) } }, label = { Text(stringResource(R.string.board_settings_source_global)) }, enabled = enabled)
                    FilterChip(selected = draft.custom, onClick = { editor.edit { it.withCustom(true) } }, label = { Text(stringResource(R.string.board_settings_source_custom)) }, enabled = enabled)
                }
                Text(
                    stringResource(if (draft.custom) R.string.board_settings_source_custom_hint else R.string.board_settings_source_global_follow),
                    fontSize = 12.sp,
                    color = colors.textTertiary,
                )
            }
            if (draft.custom) SettingsForm(state, draft, editor, enabled)
            state.error?.takeUnless { state.conflict }?.let { Text(taskErrorText(context, it), color = colors.danger, fontSize = 13.sp) }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End)) {
                TextButton(onClick = editor::dismiss, enabled = !state.saving) { Text(stringResource(R.string.common_cancel)) }
                Button(
                    onClick = editor::save,
                    enabled = enabled && !state.conflict,
                    colors = ButtonDefaults.buttonColors(containerColor = colors.accent, contentColor = colors.onAccent),
                ) {
                    if (state.saving) CircularProgressIndicator(Modifier.padding(2.dp), strokeWidth = 2.dp, color = colors.onAccent)
                    else Text(stringResource(R.string.board_editor_save))
                }
            }
        }
    }
}

@Composable
private fun Section(title: String) {
    HorizontalDivider()
    Text(title, fontWeight = FontWeight.SemiBold, color = CodegTheme.colors.textPrimary, fontSize = 14.sp)
}

@Composable
private fun Hint(text: String) = Text(text, fontSize = 12.sp, color = CodegTheme.colors.textTertiary)

@Composable
private fun SwitchRow(label: String, hint: String?, checked: Boolean, enabled: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(label, color = CodegTheme.colors.textPrimary)
            hint?.let { Hint(it) }
        }
        Switch(checked = checked, onCheckedChange = onChange, enabled = enabled)
    }
}

/** A text field seeded from the draft (re-seeded on a reload) that writes through [onChange]. */
@Composable
private fun SettingField(
    revision: Int,
    initial: String,
    label: String,
    placeholder: String? = null,
    hint: String? = null,
    enabled: Boolean,
    number: Boolean = false,
    minLines: Int = 1,
    onChange: (String) -> Boolean,
) {
    var text by rememberSaveable(revision) { mutableStateOf(initial) }
    OutlinedTextField(
        value = text,
        onValueChange = { v -> if (onChange(v)) text = v },
        label = { Text(label) },
        placeholder = placeholder?.let { { Text(it) } },
        supportingText = hint?.let { { Text(it) } },
        enabled = enabled,
        singleLine = minLines == 1,
        minLines = minLines,
        keyboardOptions = if (number) KeyboardOptions(keyboardType = KeyboardType.Number) else KeyboardOptions.Default,
        modifier = Modifier.fillMaxWidth(),
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SettingsForm(state: TaskSettingsState, draft: TaskSettingsDraft, editor: TaskSettingsEditor, enabled: Boolean) {
    val colors = CodegTheme.colors
    val rev = state.revision
    // General.
    Section(stringResource(R.string.board_settings_tab_general))
    var agentOpen by remember { mutableStateOf(false) }
    val agentWire = draft.string(SettingKey.DEFAULT_AGENT).takeIf { it.isNotEmpty() }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(stringResource(R.string.board_settings_agent), fontSize = 12.sp, color = colors.textTertiary)
        Box {
            Text(
                agentWire?.let { w -> state.agents?.firstOrNull { it.agentType.wire == w }?.name?.takeIf { it.isNotBlank() } ?: AgentType.fromWire(w).displayName }
                    ?: stringResource(R.string.board_settings_agent_folder_default),
                color = if (enabled) colors.textPrimary else colors.textSecondary,
                modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(colors.textTertiary.copy(alpha = 0.10f))
                    .clickable(enabled = enabled) { agentOpen = true }.padding(12.dp),
            )
            DropdownMenu(expanded = agentOpen, onDismissRequest = { agentOpen = false }) {
                DropdownMenuItem(text = { Text(stringResource(R.string.board_settings_agent_folder_default)) }, onClick = { agentOpen = false; editor.edit { it.withAgent(null) } })
                state.agents.orEmpty().forEach { a ->
                    DropdownMenuItem(text = { Text(a.name.ifBlank { a.agentType.displayName }) }, onClick = { agentOpen = false; editor.edit { it.withAgent(a.agentType.wire) } })
                }
            }
        }
        if (draft.resetsAgentOptions && draft.hasAgentOptions) {
            Text(stringResource(R.string.board_settings_agent_reset), fontSize = 12.sp, color = colors.danger)
        }
        Hint(stringResource(R.string.board_settings_agent_frozen_hint))
    }
    SwitchRow(stringResource(R.string.board_settings_auto_process), stringResource(R.string.board_settings_auto_process_hint), draft.bool(SettingKey.AUTO_PROCESS), enabled) { v ->
        editor.edit { it.withBool(SettingKey.AUTO_PROCESS, v) }
    }
    SettingField(rev, draft.int(SettingKey.MAX_CONCURRENT).toString(), stringResource(R.string.board_settings_max_concurrent), hint = stringResource(R.string.board_settings_max_concurrent_hint), enabled = enabled, number = true) { v ->
        val n = v.trim().toIntOrNull()
        if (v.isNotBlank() && (n == null || n < 0)) false else editor.edit { it.withInt(SettingKey.MAX_CONCURRENT, n ?: 2) }
    }
    SettingField(rev, draft.int(SettingKey.AUTO_COMPACT_PERCENT).toString(), stringResource(R.string.board_settings_auto_compact), hint = stringResource(R.string.board_settings_auto_compact_hint), enabled = enabled, number = true) { v ->
        val n = v.trim().toIntOrNull()
        if (v.isNotBlank() && (n == null || n !in 0..100)) false else editor.edit { it.withInt(SettingKey.AUTO_COMPACT_PERCENT, n ?: 0) }
    }
    SettingField(rev, draft.string(SettingKey.COMPACT_COMMAND), stringResource(R.string.board_settings_compact_command), placeholder = "/compact", hint = stringResource(R.string.board_settings_compact_command_hint), enabled = enabled) { v ->
        editor.edit { it.withText(SettingKey.COMPACT_COMMAND, v) }
    }
    // Merge.
    Section(stringResource(R.string.board_settings_tab_merge))
    Text(stringResource(R.string.board_settings_merge_strategy), color = colors.textPrimary)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        listOf("squash" to R.string.board_settings_strategy_squash, "merge" to R.string.board_settings_strategy_merge).forEach { (wire, res) ->
            FilterChip(
                selected = draft.string(SettingKey.MERGE_STRATEGY).ifEmpty { "squash" } == wire,
                onClick = { editor.edit { it.with(SettingKey.MERGE_STRATEGY, kotlinx.serialization.json.JsonPrimitive(wire)) } },
                label = { Text(stringResource(res)) },
                enabled = enabled,
            )
        }
    }
    Hint(stringResource(if (draft.string(SettingKey.MERGE_STRATEGY) == "merge") R.string.board_settings_strategy_merge_hint else R.string.board_settings_strategy_squash_hint))
    SwitchRow(stringResource(R.string.board_settings_auto_merge), stringResource(R.string.board_settings_auto_merge_hint), draft.bool(SettingKey.AUTO_MERGE), enabled) { v ->
        editor.edit { it.withBool(SettingKey.AUTO_MERGE, v) }
    }
    SwitchRow(stringResource(R.string.board_settings_delete_worktree), stringResource(R.string.board_settings_delete_worktree_hint), draft.bool(SettingKey.DELETE_WORKTREE_DEFAULT), enabled) { v ->
        editor.edit { it.withBool(SettingKey.DELETE_WORKTREE_DEFAULT, v) }
    }
    // Worktree.
    Section(stringResource(R.string.board_settings_tab_worktree))
    SettingField(rev, draft.string(SettingKey.WORKTREE_ROOT), stringResource(R.string.board_settings_worktree_root), placeholder = "~/codeg-worktrees", hint = stringResource(R.string.board_settings_worktree_root_hint), enabled = enabled) { v ->
        editor.edit { it.withText(SettingKey.WORKTREE_ROOT, v) }
    }
    SettingField(rev, draft.string(SettingKey.INIT_COMMAND), stringResource(R.string.board_settings_init_command), placeholder = "pnpm install", hint = stringResource(R.string.board_settings_init_command_hint), enabled = enabled) { v ->
        editor.edit { it.withText(SettingKey.INIT_COMMAND, v) }
    }
    SettingField(rev, draft.string(SettingKey.PREFLIGHT_COMMAND), stringResource(R.string.board_settings_preflight), placeholder = "pnpm test", hint = stringResource(R.string.board_settings_preflight_hint), enabled = enabled) { v ->
        editor.edit { it.withText(SettingKey.PREFLIGHT_COMMAND, v) }
    }
    // Prompts.
    Section(stringResource(R.string.board_settings_tab_prompts))
    Hint(stringResource(R.string.board_settings_prompts_intro))
    PROMPT_STAGES.forEach { stage ->
        SettingField(rev, draft.stagePrompt(stage), stringResource(stageLabel(stage)), enabled = enabled, minLines = 2) { v ->
            editor.edit { it.withStagePrompt(stage, v) }
        }
    }
}
