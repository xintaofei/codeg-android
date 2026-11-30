package app.codeg.android.feature.settings

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.toMutableStateList
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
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
import app.codeg.android.core.designsystem.component.AgentIcon
import app.codeg.android.core.designsystem.component.CodegTextField
import app.codeg.android.core.designsystem.component.EmptyState
import app.codeg.android.core.designsystem.component.LoadingView
import app.codeg.android.core.designsystem.theme.CodegTheme
import app.codeg.android.core.model.AgentType
import app.codeg.android.core.model.McpAgentResult
import app.codeg.android.core.model.McpApplyResult
import app.codeg.android.core.model.McpDefinitionView
import app.codeg.android.core.model.mcpTransport
import app.codeg.android.feature.settings.mcp.McpAgentServerState
import app.codeg.android.feature.settings.mcp.McpDefinitionGroup
import app.codeg.android.feature.settings.mcp.McpDialog
import app.codeg.android.feature.settings.mcp.McpDialogInput
import app.codeg.android.feature.settings.mcp.McpDrift
import app.codeg.android.feature.settings.mcp.McpFlowStep
import app.codeg.android.feature.settings.mcp.McpInputProblem
import app.codeg.android.feature.settings.mcp.McpModel
import app.codeg.android.feature.settings.mcp.McpPageState
import app.codeg.android.feature.settings.mcp.McpPasteChoice
import app.codeg.android.feature.settings.mcp.McpRowKey
import app.codeg.android.feature.settings.mcp.McpRowQuestion
import app.codeg.android.feature.settings.mcp.McpSecrets
import app.codeg.android.feature.settings.mcp.McpServer
import app.codeg.android.feature.settings.mcp.McpTexts
import app.codeg.android.feature.settings.mcp.agentServerState
import app.codeg.android.feature.settings.mcp.defaultPasteTargets
import app.codeg.android.feature.settings.mcp.editableHolders
import app.codeg.android.feature.settings.mcp.editorTargetBlock
import app.codeg.android.feature.settings.mcp.headlineOf
import app.codeg.android.feature.settings.mcp.isFolded
import app.codeg.android.feature.settings.mcp.isNotableProblem
import app.codeg.android.feature.settings.mcp.isSaved
import app.codeg.android.feature.settings.mcp.isSkippedInSessions
import app.codeg.android.feature.settings.mcp.pasteChoicesOf
import app.codeg.android.feature.settings.mcp.pasteIssue
import app.codeg.android.feature.settings.mcp.pasteTargetsFor
import app.codeg.android.feature.settings.mcp.showsBackups
import app.codeg.android.feature.settings.mcp.switchOf
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/** The MCP page: servers by key across every agent, a server's detail, and its dialogs. */
@Composable
fun McpContent(viewModel: McpViewModel = hiltViewModel()) {
    val ui by viewModel.ui.collectAsStateWithLifecycle()
    // Server-side changes refetch the page only while it is on screen.
    LifecycleStartEffect(viewModel) {
        viewModel.setVisible(true)
        onStopOrDispose { viewModel.setVisible(false) }
    }
    val generation = ui.generation
    val model = ui.model
    val selected = ui.selected?.let { model?.server(it) }

    // A switch that did not save cleanly stays here, list or detail, until dismissed — a refresh
    // may remove the server it was about, and its result (restore states, backups) must stay
    // reachable (plan §6.1).
    var rowDetails by remember(generation) { mutableStateOf<McpRowKey?>(null) }
    val failed = ui.rows.filterValues { !it.saving && !it.saved }
    Column(Modifier.fillMaxSize()) {
        if (failed.isNotEmpty()) {
            Column(Modifier.padding(start = 12.dp, end = 12.dp, top = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                failed.keys.forEach { row ->
                    Banner(
                        stringResource(R.string.mcp_row_not_saved, row.key, McpTexts.agentName(row.agent)),
                        danger = true,
                        action = stringResource(R.string.mcp_row_details) to { rowDetails = row },
                    )
                }
            }
        }
        Box(Modifier.weight(1f)) {
            if (selected != null && model != null) {
                BackHandler { viewModel.select(generation, null) }
                McpDetail(ui, model, selected, viewModel)
            } else {
                McpList(ui, viewModel)
            }
        }
    }
    rowDetails?.let { row ->
        // Gone (dismissed, or another server selected): nothing to show.
        val write = failed[row]
        if (write != null) {
            val colors = CodegTheme.colors
            AlertDialog(
                onDismissRequest = { rowDetails = null },
                title = { Text(stringResource(R.string.mcp_row_not_saved, row.key, McpTexts.agentName(row.agent))) },
                text = {
                    Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        write.result?.let { ResultView(it, reread = false) }
                        write.failure?.let { Text(viewModel.messageOf(it), fontSize = 13.sp, color = colors.danger) }
                    }
                },
                confirmButton = { TextButton(onClick = { rowDetails = null; viewModel.dismissRow(row) }) { Text(stringResource(R.string.mcp_row_dismiss)) } },
                dismissButton = { TextButton(onClick = { rowDetails = null }) { Text(stringResource(R.string.mcp_dialog_close)) } },
                containerColor = colors.bgElevated,
            )
        }
    }

    ui.question?.let { q -> McpQuestionDialog(q, model, onAnswer = { ok, choice -> viewModel.answer(generation, ok, choice) }) }
    ui.dialog?.let { d -> androidx.compose.runtime.key(d.id) { McpFlowDialog(d, ui, viewModel) } }
}

// ─── The list ─────────────────────────────────────────────────────────

@Composable
private fun McpList(ui: McpPageState, viewModel: McpViewModel) {
    val colors = CodegTheme.colors
    val context = LocalContext.current
    val model = ui.model
    var addMenu by remember { mutableStateOf(false) }
    Box(Modifier.fillMaxSize()) {
        if (ui.loading && model == null) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { LoadingView(stringResource(R.string.common_loading)) }
        } else {
            LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = 8.dp, bottom = 88.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                ui.error?.let { e ->
                    item("error") {
                        Banner(
                            (if (model != null) stringResource(R.string.mcp_errors_refresh_failed) + " " else "") + viewModel.messageOf(e),
                            danger = true,
                            action = stringResource(R.string.common_retry) to { viewModel.reload() },
                        )
                    }
                }
                // Agents whose file cannot be used: the other agents' servers are still edited.
                model?.troubledAgents?.let { troubled ->
                    items(troubled, key = { "warn-${it.id}" }) { info ->
                        val why = info.inventory.config.reason?.let { McpTexts.issue(context, it) }
                            ?: info.editBlock?.let { McpTexts.block(context, it) }
                            ?: stringResource(R.string.mcp_agents_unreadable)
                        Banner(stringResource(R.string.mcp_agent_warning, McpTexts.agentName(info.id), why), danger = true)
                    }
                }
                if (model != null && model.servers.isEmpty()) {
                    item("empty") {
                        Box(Modifier.fillMaxWidth().padding(40.dp), contentAlignment = Alignment.Center) {
                            EmptyState(Icons.Rounded.Memory, stringResource(R.string.mcp_list_none), stringResource(R.string.mcp_list_none_hint))
                        }
                    }
                }
                items(model?.servers.orEmpty(), key = { "s-${it.key}" }) { server -> McpServerRow(server) { viewModel.select(ui.generation, server.key) } }
            }
        }
        if (model != null) {
            Box(Modifier.align(Alignment.BottomEnd).padding(16.dp)) {
                FloatingActionButton(onClick = { addMenu = true }, containerColor = colors.accent, contentColor = colors.onAccent) {
                    Icon(Icons.Rounded.Add, contentDescription = stringResource(R.string.mcp_add_cd))
                }
                DropdownMenu(expanded = addMenu, onDismissRequest = { addMenu = false }) {
                    DropdownMenuItem(
                        text = { Column { Text(stringResource(R.string.mcp_add_manual)); Text(stringResource(R.string.mcp_add_manual_hint), fontSize = 11.sp, color = colors.textTertiary) } },
                        onClick = { addMenu = false; viewModel.openCreate(ui.generation) },
                    )
                    DropdownMenuItem(
                        text = { Column { Text(stringResource(R.string.mcp_add_paste)); Text(stringResource(R.string.mcp_add_paste_hint), fontSize = 11.sp, color = colors.textTertiary) } },
                        onClick = { addMenu = false; viewModel.openPaste(ui.generation) },
                    )
                }
            }
        }
    }
}

@Composable
private fun Banner(text: String, danger: Boolean, action: Pair<String, () -> Unit>? = null) {
    val colors = CodegTheme.colors
    val tint = if (danger) colors.danger else colors.accent
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(tint.copy(alpha = 0.10f)).padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(text, fontSize = 12.sp, color = if (danger) colors.danger else colors.textSecondary, modifier = Modifier.weight(1f))
        action?.let { (label, run) -> Text(label, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = colors.accent, modifier = Modifier.clickable { run() }) }
    }
}

@Composable
private fun Chip(text: String, color: Color) {
    Text(
        text, fontSize = 10.sp, fontWeight = FontWeight.SemiBold, color = color, maxLines = 1,
        modifier = Modifier.clip(RoundedCornerShape(50)).background(color.copy(alpha = 0.14f)).padding(horizontal = 6.dp, vertical = 1.dp),
    )
}

private fun transportLabel(t: String) = when (t) {
    "stdio" -> "stdio"
    "http" -> "HTTP"
    "sse" -> "SSE"
    else -> t
}

@Composable
private fun McpServerRow(server: McpServer, onOpen: () -> Unit) {
    val colors = CodegTheme.colors
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(colors.bgElevated.copy(alpha = 0.5f)).clickable(onClick = onOpen).padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            if (server.reserved) Icon(Icons.Rounded.Lock, stringResource(R.string.mcp_row_reserved), tint = colors.textTertiary, modifier = Modifier.size(14.dp))
            Text(server.key, fontFamily = FontFamily.Monospace, fontSize = 15.sp, color = colors.textPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
        }
        Row(Modifier.horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            server.transports.forEach { Chip(transportLabel(it), colors.accent) }
            if (server.groups.size > 1) Chip(stringResource(R.string.mcp_detail_definitions_count, server.groups.size), colors.textSecondary)
            if (server.groups.isEmpty()) Chip(stringResource(R.string.mcp_row_unreadable), colors.textSecondary)
            if (server.hasProblems) Chip(stringResource(R.string.mcp_row_problem), colors.danger)
            if (server.holders.none { it.entry.enabled }) Chip(stringResource(R.string.mcp_row_off), colors.textTertiary)
            // The agents holding it: an off entry dimmed.
            for (agent in server.holderAgentIds) {
                val on = server.holders.any { it.info.id == agent && it.entry.enabled }
                AgentIcon(AgentType.fromWire(agent), size = 16.dp, modifier = Modifier.alpha(if (on) 1f else 0.35f))
            }
        }
    }
}

// ─── A server's detail ────────────────────────────────────────────────

@Composable
private fun McpDetail(ui: McpPageState, model: McpModel, server: McpServer, viewModel: McpViewModel) {
    val colors = CodegTheme.colors
    val context = LocalContext.current
    val generation = ui.generation
    var showAll by remember(generation, server.key) { mutableStateOf(false) }
    val editable = editableHolders(model, server.key)
    val agents = model.agents.filter { info -> showAll || !isFolded(info) || server.holders.any { it.info.id == info.id } }
    val folded = model.agents.size - model.agents.count { info -> !isFolded(info) || server.holders.any { it.info.id == info.id } }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item("head") {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = { viewModel.select(generation, null) }) {
                    Icon(Icons.AutoMirrored.Rounded.ArrowBack, stringResource(R.string.mcp_detail_back), tint = colors.textPrimary)
                }
                Text(server.key, fontFamily = FontFamily.Monospace, fontSize = 17.sp, fontWeight = FontWeight.SemiBold, color = colors.textPrimary, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                TextButton(enabled = editable.isNotEmpty() && !server.reserved, onClick = { viewModel.openRename(generation, server.key) }) { Text(stringResource(R.string.mcp_detail_rename)) }
                TextButton(enabled = editable.isNotEmpty(), onClick = { viewModel.openRemove(generation, server.key) }) { Text(stringResource(R.string.mcp_detail_remove), color = if (editable.isNotEmpty()) colors.danger else colors.textTertiary) }
            }
        }
        ui.error?.let { e -> item("error") { Banner(viewModel.messageOf(e), danger = true, action = stringResource(R.string.common_retry) to { viewModel.reload() }) } }
        if (server.groups.isEmpty()) item("nodef") { Text(stringResource(R.string.mcp_detail_no_definition), fontSize = 12.sp, color = colors.textTertiary) }
        items(server.groups, key = { "g-${it.fingerprint}" }) { group ->
            val canEdit = group.holders.any { it.info.id in editable } && !server.reserved
            DefinitionCard(server, group, canEdit) { viewModel.openEdit(generation, server.key, group.fingerprint) }
        }
        items(server.undescribed, key = { "u-${it.info.id}-${it.entry.key}" }) { h ->
            Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(colors.danger.copy(alpha = 0.06f)).padding(12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text("${McpTexts.agentName(h.info.id)} · ${stringResource(R.string.mcp_state_entry_unreadable)}", fontSize = 13.sp, color = colors.textPrimary)
                h.entry.problems.forEach { Text(McpTexts.issue(context, it), fontSize = 12.sp, color = colors.textTertiary) }
            }
        }
        item("agents-h") { Text(stringResource(R.string.mcp_detail_agents).uppercase(), fontSize = 11.sp, fontWeight = FontWeight.SemiBold, color = colors.textTertiary, modifier = Modifier.padding(top = 8.dp, start = 4.dp)) }
        items(agents, key = { "a-${it.id}" }) { info ->
            val state = agentServerState(server, info, model.rules)
            val row = McpRowKey(info.id, server.key)
            AgentServerRow(server, state, ui.rows[row], onFlip = { viewModel.flip(generation, info.id, server.key) }, onDismiss = { viewModel.dismissRow(row) }, messageOf = viewModel::messageOf)
        }
        if (folded > 0 || showAll) {
            item("fold") {
                TextButton(onClick = { showAll = !showAll }) {
                    Text(if (showAll) stringResource(R.string.mcp_agents_hide) else stringResource(R.string.mcp_agents_show_all, folded), color = colors.accent)
                }
            }
        }
    }
}

@Composable
private fun DefinitionCard(server: McpServer, group: McpDefinitionGroup, canEdit: Boolean, onEdit: () -> Unit) {
    val colors = CodegTheme.colors
    var revealed by remember(group.fingerprint) { mutableStateOf(false) }
    val title = if (server.groups.size > 1) stringResource(R.string.mcp_detail_definition_letter, group.letter) else stringResource(R.string.mcp_detail_definition)
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(colors.bgElevated.copy(alpha = 0.5f)).padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                "$title · " + group.holders.map { it.info.id }.distinct().joinToString(", ") { McpTexts.agentName(it) },
                fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = colors.textPrimary, modifier = Modifier.weight(1f),
            )
            TextButton(enabled = canEdit, onClick = onEdit) { Text(stringResource(R.string.mcp_detail_edit)) }
        }
        DefinitionLines(group.definition, revealed)
        // Secrets are masked where shown; a tap shows them (sync plan U6).
        Text(
            stringResource(if (revealed) R.string.mcp_json_hide else R.string.mcp_reveal), fontSize = 12.sp, color = colors.accent,
            modifier = Modifier.clickable { revealed = !revealed },
        )
    }
}

@Composable
private fun DefinitionLines(definition: JsonObject, revealed: Boolean) {
    val colors = CodegTheme.colors
    @Composable
    fun line(label: String, value: String) {
        Column {
            Text(label, fontSize = 11.sp, color = colors.textTertiary)
            Text(value, fontFamily = FontFamily.Monospace, fontSize = 12.sp, color = colors.textSecondary)
        }
    }
    when (val view = McpDefinitionView.of(definition)) {
        is McpDefinitionView.Stdio -> {
            val args = view.args.indices.map { i -> if (revealed) view.args[i] else McpSecrets.maskArg(view.args, i) }
            line(stringResource(R.string.mcp_def_command), (listOf(view.command) + args).joinToString(" "))
            if (view.env.isNotEmpty()) {
                line(stringResource(R.string.mcp_def_env), view.env.entries.joinToString("\n") { (k, v) -> "$k=" + if (revealed || !McpSecrets.isSecretEntry(k, v)) v else McpSecrets.MASK })
            }
        }
        is McpDefinitionView.Remote -> {
            line(stringResource(R.string.mcp_def_url) + " · " + transportLabel(view.transport), if (revealed) view.url else McpSecrets.maskUrl(view.url))
            if (view.headers.isNotEmpty()) {
                line(stringResource(R.string.mcp_def_headers), view.headers.entries.joinToString("\n") { (k, v) -> "$k: " + if (revealed || !McpSecrets.isSecretEntry(k, v)) v else McpSecrets.MASK })
            }
        }
        is McpDefinitionView.Unknown -> line("type", view.type)
    }
}

@Composable
private fun AgentServerRow(
    server: McpServer,
    state: McpAgentServerState,
    write: app.codeg.android.feature.settings.mcp.McpRowWrite?,
    onFlip: () -> Unit,
    onDismiss: () -> Unit,
    messageOf: (Throwable) -> String,
) {
    val colors = CodegTheme.colors
    val context = LocalContext.current
    val info = state.info
    val switch = switchOf(state)
    val lines = buildList {
        when (state) {
            is McpAgentServerState.Unreadable -> add(context.getString(R.string.mcp_state_unreadable))
            is McpAgentServerState.Absent -> add(
                when (val block = state.block) {
                    null -> context.getString(R.string.mcp_state_not_configured)
                    is app.codeg.android.feature.settings.mcp.McpAddBlock.Agent -> McpTexts.block(context, block.block)
                    is app.codeg.android.feature.settings.mcp.McpAddBlock.Transport -> context.getString(R.string.mcp_state_cannot_hold, block.transports.joinToString(", ") { transportLabel(it) })
                    is app.codeg.android.feature.settings.mcp.McpAddBlock.Key -> context.getString(R.string.mcp_state_key_not_new)
                    app.codeg.android.feature.settings.mcp.McpAddBlock.NoDefinition -> context.getString(R.string.mcp_state_no_definition)
                },
            )
            is McpAgentServerState.Present -> {
                val entry = state.holder.entry
                add(context.getString(if (entry.enabled) R.string.mcp_state_on else R.string.mcp_state_off) +
                    (state.holder.group?.takeIf { server.groups.size > 1 }?.let { " · " + context.getString(R.string.mcp_detail_definition_letter, server.groups[it].letter) } ?: ""))
                state.readOnly?.let { add(McpTexts.readOnly(context, it)) }
                if (entry.enabled && isSkippedInSessions(info, entry)) add(context.getString(R.string.mcp_state_skipped))
                entry.problems.filter(::isNotableProblem).forEach { add(McpTexts.issue(context, it)) }
                if (entry.extra.isNotEmpty()) add(context.getString(R.string.mcp_detail_extra) + " " + entry.extra.keys.joinToString(", "))
            }
        }
        if (info.inventory.config.commentsLostOnWrite) add(context.getString(R.string.mcp_agent_comments_lost))
    }
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(colors.bgElevated.copy(alpha = 0.5f)).padding(horizontal = 12.dp, vertical = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            AgentIcon(AgentType.fromWire(info.id), size = 20.dp)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                Text(McpTexts.agentName(info.id) + if (info.installed == false) " · " + stringResource(R.string.mcp_agents_not_installed) else "", fontSize = 14.sp, color = colors.textPrimary)
                lines.forEach { Text(it, fontSize = 11.sp, color = colors.textTertiary) }
            }
            if (write?.saving == true) CircularProgressIndicator(color = colors.accent, modifier = Modifier.size(18.dp))
            else Switch(
                checked = switch.checked, onCheckedChange = { onFlip() }, enabled = switch.action != null,
                colors = SwitchDefaults.colors(checkedTrackColor = colors.accent, checkedThumbColor = colors.onAccent),
            )
        }
        if (write != null && !write.saving) {
            val result = write.result
            val text = when {
                write.failure != null -> context.getString(R.string.mcp_row_failed) + " " + messageOf(write.failure)
                result?.outcome == "changed_elsewhere" -> context.getString(R.string.mcp_row_changed_elsewhere)
                result?.outcome == "busy" -> context.getString(R.string.mcp_row_busy)
                else -> (listOf(context.getString(R.string.mcp_row_failed)) +
                    result?.agents.orEmpty().flatMap { a -> a.issues.map { McpTexts.issue(context, it, a.path) } }).joinToString(" ")
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(text, fontSize = 12.sp, color = colors.danger, modifier = Modifier.weight(1f))
                TextButton(onClick = onDismiss) { Text(stringResource(R.string.mcp_row_dismiss)) }
            }
        }
    }
}

// ─── A switch's questions ─────────────────────────────────────────────

@Composable
private fun McpQuestionDialog(q: McpRowQuestion, model: McpModel?, onAnswer: (Boolean, Int?) -> Unit) {
    val colors = CodegTheme.colors
    val agent = McpTexts.agentName(q.row.agent)
    var choice by remember(q) { mutableStateOf((q as? McpRowQuestion.PickDefinition)?.choices?.firstOrNull()) }
    val (title, body, action) = when (q) {
        is McpRowQuestion.RemoveToDisable -> Triple(
            stringResource(R.string.mcp_confirm_remove_title, q.row.key, agent),
            stringResource(R.string.mcp_confirm_remove_body, agent),
            stringResource(R.string.mcp_confirm_remove_action, agent),
        )
        is McpRowQuestion.PickDefinition -> Triple(
            stringResource(R.string.mcp_confirm_add_title, q.row.key, agent),
            stringResource(R.string.mcp_confirm_choose_body, agent),
            stringResource(R.string.mcp_confirm_add_action),
        )
        is McpRowQuestion.CommentsLost -> Triple(
            "${q.row.key} · $agent",
            stringResource(R.string.mcp_confirm_comments_lost),
            stringResource(R.string.mcp_dialog_save),
        )
    }
    AlertDialog(
        onDismissRequest = { onAnswer(false, null) },
        title = { Text(title) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(body, fontSize = 14.sp)
                if (q is McpRowQuestion.PickDefinition) {
                    val groups = model?.server(q.row.key)?.groups.orEmpty()
                    q.choices.forEachIndexed { i, index ->
                        Column(Modifier.fillMaxWidth().selectable(selected = choice == index, onClick = { choice = index })) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                RadioButton(selected = choice == index, onClick = { choice = index })
                                Text(stringResource(R.string.mcp_detail_definition_letter, groups.getOrNull(index)?.letter ?: "${i + 1}"), fontSize = 14.sp)
                            }
                            DefinitionLines(q.definitions[i], revealed = false)
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { onAnswer(true, choice) }) { Text(action, color = colors.accent) } },
        dismissButton = { TextButton(onClick = { onAnswer(false, null) }) { Text(stringResource(R.string.common_cancel)) } },
        containerColor = colors.bgElevated,
    )
}

// ─── Dialogs: edit, paste, rename, remove ─────────────────────────────

private val lenientJson = Json { isLenient = true }

/** The transport the editor's JSON names, for the "Apply to" list ("" while unreadable). */
private fun typedTransport(json: String): String =
    (runCatching { lenientJson.parseToJsonElement(json) }.getOrNull() as? JsonObject)?.mcpTransport.orEmpty()

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun McpFlowDialog(dialog: McpDialog, ui: McpPageState, viewModel: McpViewModel) {
    val colors = CodegTheme.colors
    val model = ui.model ?: return
    val flow = dialog.flow
    // The drafts: the screen's, kept across a review and a failed save until the dialog closes.
    val editor = dialog as? McpDialog.Editor
    var key by remember { mutableStateOf(editor?.key.orEmpty()) }
    var json by remember { mutableStateOf(editor?.initialJson.orEmpty()) }
    val targets = remember { (editor?.initialTargets ?: (dialog as? McpDialog.Remove)?.holders ?: defaultPasteTargets(model)).toMutableStateList() }
    var newKey by remember { mutableStateOf((dialog as? McpDialog.Rename)?.key.orEmpty()) }
    var pasteText by remember { mutableStateOf("") }
    val paste = dialog as? McpDialog.Paste
    val choices = remember(paste?.snippet) { paste?.snippet?.let(::pasteChoicesOf).orEmpty().toMutableStateList() }

    fun input(): McpDialogInput = when (dialog) {
        is McpDialog.Editor -> McpDialogInput.Editor(key, json, targets.toList())
        is McpDialog.Paste -> McpDialogInput.Paste(choices.toList(), targets.toList())
        is McpDialog.Rename -> McpDialogInput.Rename(newKey)
        is McpDialog.Remove -> McpDialogInput.Remove(targets.toList())
    }

    val title = when (dialog) {
        is McpDialog.Editor -> when {
            dialog.create -> stringResource(R.string.mcp_editor_create_title)
            dialog.letter != null -> stringResource(R.string.mcp_editor_edit_letter_title, dialog.key, dialog.letter)
            else -> stringResource(R.string.mcp_editor_edit_title, dialog.key)
        }
        is McpDialog.Paste -> stringResource(R.string.mcp_paste_title)
        is McpDialog.Rename -> stringResource(R.string.mcp_rename_title, dialog.key)
        is McpDialog.Remove -> stringResource(R.string.mcp_remove_title, dialog.key)
    }

    Dialog(onDismissRequest = { if (flow.step != McpFlowStep.SAVING) viewModel.closeDialog() }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Column(Modifier.fillMaxSize().background(colors.bg).windowInsetsPadding(WindowInsets.safeDrawing)) {
            TopAppBar(
                title = { Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = {
                    IconButton(enabled = flow.step != McpFlowStep.SAVING, onClick = { viewModel.closeDialog() }) {
                        Icon(Icons.Rounded.Close, contentDescription = stringResource(R.string.mcp_dialog_close), tint = colors.textPrimary)
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.Transparent, titleContentColor = colors.textPrimary),
            )
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                when (flow.step) {
                    McpFlowStep.INPUT, McpFlowStep.CHECKING -> {
                        when (dialog) {
                            is McpDialog.Editor -> EditorInput(dialog, model, key, { key = it }, json, { json = it }, targets)
                            is McpDialog.Paste -> PasteInput(dialog, model, pasteText, { pasteText = it }, choices, targets, viewModel)
                            is McpDialog.Rename -> {
                                Text(stringResource(R.string.mcp_rename_description), fontSize = 13.sp, color = colors.textSecondary)
                                CodegTextField(newKey, { newKey = it }, label = stringResource(R.string.mcp_rename_new_name), mono = true)
                                Text(stringResource(R.string.mcp_editor_key_rule), fontSize = 11.sp, color = colors.textTertiary)
                            }
                            is McpDialog.Remove -> {
                                Text(stringResource(R.string.mcp_remove_intro), fontSize = 13.sp, color = colors.textSecondary)
                                Text(stringResource(R.string.mcp_remove_from), fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = colors.textSecondary)
                                dialog.holders.forEach { agent -> AgentCheck(agent, agent in targets, null) { on -> if (on) targets.add(agent) else targets.remove(agent) } }
                                Text(stringResource(R.string.mcp_remove_others), fontSize = 11.sp, color = colors.textTertiary)
                            }
                        }
                        // A reading shown for other text than the draft now holds is stale: it is
                        // hidden, and the next review reads the new text.
                        flow.problem?.takeUnless { it is McpInputProblem.Lossy && it.json != json }?.let { problem ->
                            ProblemText(problem, dialog, viewModel) {
                                // "Use it as read": approves exactly the text that was read and shown.
                                val shown = (problem as? McpInputProblem.Lossy)?.json
                                (input() as? McpDialogInput.Editor)?.takeIf { shown != null }?.let {
                                    viewModel.review(dialog.id, it.copy(acceptedLossyJson = shown))
                                }
                            }
                        }
                        flow.failure?.let { Text(viewModel.messageOf(it), fontSize = 13.sp, color = colors.danger) }
                        if (flow.step == McpFlowStep.CHECKING) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                CircularProgressIndicator(color = colors.accent, modifier = Modifier.size(16.dp))
                                Text(stringResource(R.string.mcp_plan_checking), fontSize = 13.sp, color = colors.textSecondary)
                            }
                        }
                    }
                    McpFlowStep.REVIEW -> flow.preflight?.let { ResultView(it, flow.changedElsewhere) }
                    McpFlowStep.SAVING -> Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        CircularProgressIndicator(color = colors.accent, modifier = Modifier.size(16.dp))
                        Text(stringResource(R.string.mcp_dialog_saving), fontSize = 13.sp, color = colors.textSecondary)
                    }
                    McpFlowStep.RESULT -> {
                        flow.result?.let { ResultView(it, false) }
                        flow.failure?.let { Text(stringResource(R.string.mcp_plan_failed) + " " + viewModel.messageOf(it), fontSize = 13.sp, color = colors.danger) }
                    }
                }
            }
            Row(Modifier.fillMaxWidth().padding(16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
                when (flow.step) {
                    McpFlowStep.INPUT, McpFlowStep.CHECKING -> TextButton(
                        enabled = flow.step == McpFlowStep.INPUT && (dialog !is McpDialog.Paste || dialog.snippet != null),
                        onClick = { viewModel.review(dialog.id, input()) },
                    ) { Text(stringResource(R.string.mcp_dialog_review), fontWeight = FontWeight.SemiBold) }
                    McpFlowStep.REVIEW -> {
                        TextButton(onClick = { viewModel.backToInput(dialog.id) }) { Text(stringResource(R.string.mcp_dialog_back)) }
                        if (flow.preflight?.outcome == "changed_elsewhere" || flow.preflight?.outcome == "busy") {
                            TextButton(onClick = { viewModel.review(dialog.id, flow.input ?: input()) }) { Text(stringResource(R.string.mcp_dialog_check_again)) }
                        }
                        TextButton(enabled = flow.canCommit, onClick = { viewModel.commit(dialog.id) }) { Text(stringResource(R.string.mcp_dialog_save), fontWeight = FontWeight.SemiBold) }
                    }
                    McpFlowStep.SAVING -> Unit
                    McpFlowStep.RESULT -> {
                        val saved = flow.result?.let(::isSaved) == true
                        if (!saved) TextButton(onClick = { viewModel.backToInput(dialog.id) }) { Text(stringResource(R.string.mcp_dialog_back_to_edit)) }
                        if (flow.canCommit) TextButton(onClick = { viewModel.commit(dialog.id) }) { Text(stringResource(R.string.mcp_dialog_retry)) }
                        TextButton(onClick = { viewModel.closeDialog() }) { Text(stringResource(if (saved) R.string.mcp_dialog_done else R.string.mcp_dialog_close), fontWeight = FontWeight.SemiBold) }
                    }
                }
            }
        }
    }
}

@Composable
private fun AgentCheck(agent: String, checked: Boolean, blocked: String?, onChange: (Boolean) -> Unit) {
    val colors = CodegTheme.colors
    Row(
        Modifier.fillMaxWidth().clickable(enabled = blocked == null) { onChange(!checked) },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(checked = checked && blocked == null, onCheckedChange = onChange, enabled = blocked == null)
        AgentIcon(AgentType.fromWire(agent), size = 18.dp)
        Column(Modifier.padding(start = 8.dp)) {
            Text(McpTexts.agentName(agent), fontSize = 14.sp, color = if (blocked == null) colors.textPrimary else colors.textTertiary)
            blocked?.let { Text(it, fontSize = 11.sp, color = colors.textTertiary) }
        }
    }
}

@Composable
private fun ColumnScope.EditorInput(
    dialog: McpDialog.Editor,
    model: McpModel,
    key: String,
    onKey: (String) -> Unit,
    json: String,
    onJson: (String) -> Unit,
    targets: MutableList<String>,
) {
    val colors = CodegTheme.colors
    val context = LocalContext.current
    Text(stringResource(if (dialog.create) R.string.mcp_editor_create_description else R.string.mcp_editor_edit_description), fontSize = 13.sp, color = colors.textSecondary)
    if (dialog.create) {
        CodegTextField(key, onKey, label = stringResource(R.string.mcp_editor_name), mono = true)
        Text(stringResource(R.string.mcp_editor_key_rule), fontSize = 11.sp, color = colors.textTertiary)
    }
    // JSON only (sync plan U7), in plain text as on the desktop (U6); the engine reads it
    // (`mcp_parse_snippet`) before anything is planned.
    CodegTextField(json, onJson, label = stringResource(R.string.mcp_json_label), mono = true, singleLine = false)
    Text(stringResource(R.string.mcp_editor_apply_to), fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = colors.textSecondary)
    Text(stringResource(if (dialog.create) R.string.mcp_editor_apply_to_create else R.string.mcp_editor_apply_to_edit), fontSize = 11.sp, color = colors.textTertiary)
    val transport = typedTransport(json)
    val effectiveKey = if (dialog.create) key.trim() else dialog.key
    model.agents.filter { it.known && (!isFolded(it) || it.id in targets) }.forEach { info ->
        val block = transport.takeIf { it.isNotEmpty() }?.let { editorTargetBlock(model, info.id, it, effectiveKey, editing = !dialog.create) }
        AgentCheck(info.id, info.id in targets, block?.let { McpTexts.target(context, it) }) { on -> if (on) targets.add(info.id) else targets.remove(info.id) }
    }
}

@Composable
private fun ColumnScope.PasteInput(
    dialog: McpDialog.Paste,
    model: McpModel,
    text: String,
    onText: (String) -> Unit,
    choices: MutableList<McpPasteChoice>,
    targets: MutableList<String>,
    viewModel: McpViewModel,
) {
    val colors = CodegTheme.colors
    val context = LocalContext.current
    Text(stringResource(R.string.mcp_paste_description), fontSize = 13.sp, color = colors.textSecondary)
    val snippet = dialog.snippet
    if (snippet == null) {
        CodegTextField(text, onText, label = stringResource(R.string.mcp_paste_text_label), mono = true, singleLine = false)
        Text(stringResource(R.string.mcp_paste_text_hint), fontSize = 11.sp, color = colors.textTertiary)
        TextButton(enabled = text.isNotBlank() && !dialog.parsing, onClick = { viewModel.parsePaste(dialog.id, text) }) { Text(stringResource(R.string.mcp_paste_read)) }
        dialog.parseFailure?.let { Text(stringResource(R.string.mcp_paste_failed) + " " + viewModel.messageOf(it), fontSize = 12.sp, color = colors.danger) }
        return
    }
    Text(context.resources.getQuantityString(R.plurals.mcp_paste_found, snippet.servers.size, snippet.servers.size), fontSize = 13.sp, color = colors.textSecondary)
    snippet.problems.forEach { Text(McpTexts.issue(context, it), fontSize = 12.sp, color = colors.danger) }
    TextButton(onClick = { viewModel.editPasteText(dialog.id) }) { Text(stringResource(R.string.mcp_paste_edit_text)) }
    snippet.servers.forEachIndexed { index, server ->
        val choice = choices.getOrNull(index) ?: return@forEachIndexed
        Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(colors.bgElevated.copy(alpha = 0.5f)).padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (server.definition == null) {
                Text((server.key ?: stringResource(R.string.mcp_paste_unnamed)) + " · " + stringResource(R.string.mcp_paste_not_a_server), fontSize = 13.sp, color = colors.textTertiary)
            } else {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = choice.chosen, onCheckedChange = { choices[index] = choice.copy(chosen = it) })
                    CodegTextField(choice.name, { choices[index] = choice.copy(name = it) }, label = stringResource(R.string.mcp_paste_name), mono = true, modifier = Modifier.weight(1f))
                }
                DefinitionLines(server.definition, revealed = false)
                when (val issue = pasteIssue(snippet, choices, index, model)) {
                    null -> Unit
                    is app.codeg.android.feature.settings.mcp.McpPasteIssue.Key -> Text(
                        if (issue.problem == app.codeg.android.feature.settings.mcp.McpKeyProblem.EMPTY) stringResource(R.string.mcp_paste_name_needed) else McpTexts.keyProblem(context, issue.problem),
                        fontSize = 12.sp, color = colors.danger,
                    )
                    app.codeg.android.feature.settings.mcp.McpPasteIssue.Repeated -> Text(stringResource(R.string.mcp_paste_repeated), fontSize = 12.sp, color = colors.danger)
                }
                if (server.extra.isNotEmpty()) Text(stringResource(R.string.mcp_paste_extra_not_written) + " " + server.extra.keys.joinToString(", "), fontSize = 11.sp, color = colors.textTertiary)
                if (choice.chosen) {
                    val skipped = pasteTargetsFor(snippet, index, choice.name, targets.toList(), model).second
                    if (skipped.isNotEmpty()) {
                        Text(stringResource(R.string.mcp_paste_skipped, skipped.joinToString(", ") { McpTexts.agentName(it.first) }), fontSize = 11.sp, color = colors.textTertiary)
                    }
                }
            }
            server.problems.forEach { Text(McpTexts.issue(context, it), fontSize = 11.sp, color = colors.textTertiary) }
        }
    }
    Text(stringResource(R.string.mcp_paste_add_to), fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = colors.textSecondary)
    model.agents.filter { it.known && (!isFolded(it) || it.id in targets) }.forEach { info ->
        AgentCheck(info.id, info.id in targets, info.editBlock?.let { McpTexts.block(context, it) }) { on -> if (on) targets.add(info.id) else targets.remove(info.id) }
    }
    Text(stringResource(R.string.mcp_paste_secrets_plain), fontSize = 11.sp, color = colors.textTertiary)
}

@Composable
private fun ProblemText(problem: McpInputProblem, dialog: McpDialog, viewModel: McpViewModel, onAcceptNormalized: () -> Unit) {
    val colors = CodegTheme.colors
    val context = LocalContext.current
    when (problem) {
        is McpInputProblem.Drift -> Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(stringResource(if (problem.drift == McpDrift.CHANGED) R.string.mcp_editor_drift_changed else R.string.mcp_editor_drift_removed), fontSize = 13.sp, color = colors.danger)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = { viewModel.reloadEditor(dialog.id) }) { Text(stringResource(R.string.mcp_editor_drift_reload)) }
                TextButton(onClick = { viewModel.keepMine(dialog.id) }) { Text(stringResource(R.string.mcp_editor_drift_keep)) }
            }
        }
        is McpInputProblem.Conflict -> Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            val agents = problem.agents.joinToString(", ") { McpTexts.agentName(it) }
            val keys = problem.observed.keys.map { it.key }.distinct().joinToString(", ")
            Text(
                if (problem.hidden) stringResource(R.string.mcp_conflict_hidden, agents, keys) else stringResource(R.string.mcp_conflict, agents),
                fontSize = 13.sp, color = colors.danger,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (dialog is McpDialog.Editor && !dialog.create) {
                    TextButton(onClick = { viewModel.reloadEditor(dialog.id) }) { Text(stringResource(R.string.mcp_editor_drift_reload)) }
                }
                TextButton(onClick = { viewModel.keepMine(dialog.id) }) { Text(stringResource(R.string.mcp_editor_drift_keep)) }
            }
        }
        is McpInputProblem.Lossy -> Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(stringResource(R.string.mcp_editor_lossy), fontSize = 13.sp, color = colors.danger)
            problem.issues.forEach { Text(McpTexts.issue(context, it), fontSize = 12.sp, color = colors.danger) }
            DefinitionLines(problem.definition, revealed = false)
            TextButton(onClick = onAcceptNormalized) { Text(stringResource(R.string.mcp_editor_lossy_accept)) }
        }
        else -> {
            val text = when (problem) {
                is McpInputProblem.Key -> McpTexts.keyProblem(context, problem.problem)
                is McpInputProblem.Definition -> problem.issues.joinToString("\n") { McpTexts.issue(context, it) }
                    .ifEmpty { context.getString(R.string.mcp_issue_snippet_unrecognized) }
                McpInputProblem.OneServer -> context.getString(R.string.mcp_editor_one_server)
                McpInputProblem.NoTargets -> context.getString(R.string.mcp_editor_no_targets)
                McpInputProblem.NothingToDo -> context.getString(R.string.mcp_nothing_to_do)
                is McpInputProblem.Drift, is McpInputProblem.Conflict, is McpInputProblem.Lossy -> ""
            }
            Text(text, fontSize = 13.sp, color = colors.danger)
        }
    }
}

/** A preflight or a save, agent by agent: what each would write (or wrote), what stops it,
 *  what to know — and, where a part-way failure left a file written, the copy from before. */
@Composable
private fun ResultView(result: McpApplyResult, reread: Boolean) {
    val colors = CodegTheme.colors
    val headline = headlineOf(result)
    val fine = headline == app.codeg.android.feature.settings.mcp.McpHeadline.READY || headline == app.codeg.android.feature.settings.mcp.McpHeadline.SAVED
    Text(stringResource(McpTexts.headline(headline, reread)), fontSize = 14.sp, color = if (fine) colors.textPrimary else colors.danger)
    result.agents.forEach { AgentResultCard(it) }
}

@Composable
private fun AgentResultCard(agent: McpAgentResult) {
    val colors = CodegTheme.colors
    val context = LocalContext.current
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(colors.bgElevated.copy(alpha = 0.5f)).padding(10.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            AgentIcon(AgentType.fromWire(agent.agent), size = 18.dp)
            Text(McpTexts.agentName(agent.agent), fontSize = 14.sp, color = colors.textPrimary, modifier = Modifier.weight(1f))
            Text(McpTexts.status(context, agent.status), fontSize = 12.sp, color = if (app.codeg.android.feature.settings.mcp.isAgentFine(agent)) colors.textSecondary else colors.danger)
        }
        agent.ops.forEach { Text("${it.key}: ${McpTexts.effect(context, it.effect)}", fontFamily = FontFamily.Monospace, fontSize = 12.sp, color = colors.textSecondary) }
        agent.writes.forEach { w ->
            Text(
                w.path + (if (w.creates) " · " + stringResource(R.string.mcp_plan_creates_file) else "") + (if (w.role == "plugin_gate") " · " + stringResource(R.string.mcp_plan_plugin_gate) else ""),
                fontFamily = FontFamily.Monospace, fontSize = 11.sp, color = colors.textTertiary,
            )
        }
        agent.issues.forEach { Text(McpTexts.issue(context, it, agent.path), fontSize = 12.sp, color = colors.danger) }
        agent.warnings.forEach { Text(McpTexts.issue(context, it, agent.path), fontSize = 12.sp, color = colors.textSecondary) }
        if (showsBackups(agent) && agent.backupPaths.isNotEmpty()) {
            Text(stringResource(R.string.mcp_plan_backup_copy), fontSize = 12.sp, color = colors.danger)
            agent.backupPaths.forEach { Text(it, fontFamily = FontFamily.Monospace, fontSize = 11.sp, color = colors.textSecondary) }
        }
    }
}
