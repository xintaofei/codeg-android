package app.codeg.android.feature.settings

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MenuAnchorType
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.toMutableStateList
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.codeg.android.R
import app.codeg.android.core.designsystem.component.CodegTextField
import app.codeg.android.core.designsystem.component.EmptyState
import app.codeg.android.core.designsystem.component.LoadingView
import app.codeg.android.core.designsystem.component.SecretField
import app.codeg.android.core.designsystem.theme.CodegTheme
import app.codeg.android.core.model.AgentType
import app.codeg.android.core.model.ProviderBinding
import app.codeg.android.core.model.ProviderEndpoint
import app.codeg.android.core.model.ProviderProtocol
import app.codeg.android.core.model.ProviderSchema
import app.codeg.android.core.model.ProviderView
import androidx.compose.foundation.horizontalScroll
import androidx.compose.material3.Checkbox
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalUriHandler
import app.codeg.android.core.designsystem.component.AgentIcon
import app.codeg.android.core.designsystem.component.CodegFilterChip
import app.codeg.android.core.model.ListedProviderModel
import app.codeg.android.core.model.ProviderModelEntry
import app.codeg.android.core.model.ProviderModelList
import app.codeg.android.core.model.ProviderPreset
import app.codeg.android.core.model.ProviderPresetRegion
import app.codeg.android.core.model.ProviderPresets
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun ModelProvidersContent(viewModel: ModelProvidersViewModel = hiltViewModel()) {
    val ui by viewModel.ui.collectAsStateWithLifecycle()
    val colors = CodegTheme.colors
    val context = androidx.compose.ui.platform.LocalContext.current
    // Rows, editor and messages are one server session's: switching servers clears them.
    val generation = ui.generation
    val notice = ui.affectedSessions.takeIf { it > 0 }?.let {
        context.resources.getQuantityString(R.plurals.providers_affected_sessions, it, it)
    }
    // The format filter and a delete's confirmation are this session's: another server's
    // rows never answer them.
    var filter by remember(generation) { mutableStateOf<ProviderProtocol?>(null) }
    var confirmDelete by remember(generation) { mutableStateOf<ProviderView?>(null) }
    val allV2 = ui.providers.filter { it.schema == ProviderSchema.V2 }.sortedBy { it.name.lowercase() }
    val v2 = allV2.filter { p -> filter == null || p.endpoints.any { it.protocol == filter } }
    val v1 = ui.providers.filter { it.schema == ProviderSchema.V1 }
    // A provider agents are bound to is refused at once (its own `bound_agents` says so);
    // any other asks first, as the desktop does.
    val requestDelete: (ProviderView) -> Unit = { p ->
        if (p.boundAgents.isNotEmpty()) viewModel.delete(generation, p) else confirmDelete = p
    }

    Box(Modifier.fillMaxSize()) {
        when {
            ui.loading && ui.providers.isEmpty() -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { LoadingView(stringResource(R.string.common_loading)) }
            else -> LazyColumn(Modifier.fillMaxSize(), contentPadding = androidx.compose.foundation.layout.PaddingValues(start = 12.dp, end = 12.dp, top = 8.dp, bottom = 88.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                (ui.error?.let(viewModel::messageOf) ?: notice)?.let { message ->
                    item("banner") {
                        val isError = ui.error != null
                        Row(
                            Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
                                .background((if (isError) colors.danger else colors.accent).copy(alpha = 0.12f))
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(message, fontSize = 12.sp, color = if (isError) colors.danger else colors.textSecondary, modifier = Modifier.weight(1f))
                            if (isError) {
                                Text(stringResource(R.string.common_retry), fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = colors.accent, modifier = Modifier.clickable { viewModel.load() })
                            }
                            Icon(Icons.Rounded.Close, stringResource(R.string.common_dismiss), tint = colors.textTertiary, modifier = Modifier.padding(start = 2.dp).clickable { viewModel.dismissNotice() })
                        }
                    }
                }
                if (ui.providers.isEmpty() && !ui.loading && ui.error == null) {
                    item("empty") { Box(Modifier.fillMaxWidth().padding(40.dp), contentAlignment = Alignment.Center) { EmptyState(Icons.Rounded.Memory, stringResource(R.string.providers_empty_title), stringResource(R.string.providers_empty_subtitle)) } }
                }
                // V2: one flat list — a provider is for whichever agents talk its formats —
                // which can be narrowed to the providers serving one format.
                if (allV2.isNotEmpty()) {
                    item("filter") {
                        Row(
                            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(vertical = 2.dp),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            CodegFilterChip(label = stringResource(R.string.providers_filter_all), selected = filter == null, onClick = { filter = null })
                            for (protocol in ProviderProtocol.KNOWN) {
                                CodegFilterChip(label = providerProtocolLabel(protocol), selected = filter == protocol, onClick = { filter = protocol })
                            }
                        }
                    }
                }
                items(v2, key = { "v2-${it.id}" }) { p -> ProviderRow(p, pending = p.id in ui.deleting, onEdit = { viewModel.openEditor(generation, p) }, onDelete = { requestDelete(p) }) }
                // V1: one provider per agent type, grouped by it.
                for (agent in viewModel.supportedAgents) {
                    val group = v1.filter { it.legacyAgentType == agent }
                    if (group.isNotEmpty()) {
                        item("h-${agent.wire}") {
                            Text(agent.displayName, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = colors.textTertiary, modifier = Modifier.padding(start = 8.dp, top = 8.dp))
                        }
                        items(group, key = { "v1-${it.id}" }) { p -> ProviderRow(p, pending = p.id in ui.deleting, onEdit = { viewModel.openEditor(generation, p) }, onDelete = { requestDelete(p) }) }
                    }
                }
            }
        }
        if (!(ui.loading && ui.providers.isEmpty())) {
            FloatingActionButton(
                onClick = { viewModel.openEditor(generation, null) },
                modifier = Modifier.align(Alignment.BottomEnd).padding(16.dp),
                containerColor = colors.accent,
                contentColor = colors.onAccent,
            ) { Icon(Icons.Rounded.Add, contentDescription = stringResource(R.string.providers_new_cd)) }
        }
    }

    confirmDelete?.let { target ->
        AlertDialog(
            onDismissRequest = { confirmDelete = null },
            title = { Text(stringResource(R.string.providers_delete_confirm_title)) },
            text = { Text(stringResource(R.string.providers_delete_confirm_message, target.name)) },
            confirmButton = {
                TextButton(onClick = { confirmDelete = null; viewModel.delete(generation, target) }) {
                    Text(stringResource(R.string.common_delete), color = colors.danger)
                }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = null }) { Text(stringResource(R.string.common_cancel)) } },
            containerColor = colors.bgElevated,
        )
    }

    // The editor's shape is the one it opened in: a shape learned while it is open (a 422)
    // keeps it as it is — draft and error shown — and applies to the next one opened.
    // The editor closes with its session (another server, a new version) and on success.
    ui.editor?.let { target ->
        // One draft per editor opened: a new one never inherits another's typed fields.
        androidx.compose.runtime.key(target) { when (target.schema) {
            ProviderSchema.V2 -> ProviderEditorV2(
                existing = target.provider,
                onDismiss = { viewModel.closeEditor() },
                onSave = { form, onErr -> viewModel.saveV2(target, form) { err -> if (err != null) onErr(err) } },
                onFetchModels = { endpoint, key -> viewModel.fetchModels(target, endpoint, key) },
                messageOf = viewModel::messageOf,
            )
            ProviderSchema.V1 -> ProviderEditorV1(
                existing = target.provider,
                supportedAgents = viewModel.supportedAgents,
                onDismiss = { viewModel.closeEditor() },
                onSave = { form, onErr -> viewModel.saveV1(target, form) { err -> if (err != null) onErr(err) } },
                // The V1 editor lists models as its agent type sends the key: Claude's
                // `ANTHROPIC_AUTH_TOKEN` is a bearer token (the desktop's V1 editor asks so).
                onFetchModels = { endpoint, key, agent ->
                    viewModel.fetchModels(target, endpoint, key, keyHeader = if (agent == AgentType.CLAUDE_CODE) "bearer" else null)
                },
                messageOf = viewModel::messageOf,
            )
        } }
    }
}


@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ProviderRow(p: ProviderView, pending: Boolean, onEdit: () -> Unit, onDelete: () -> Unit) {
    val colors = CodegTheme.colors
    var menu by remember { mutableStateOf(false) }
    Box {
        Column(
            // A row whose delete is in flight stays listed, dimmed and inert.
            Modifier.fillMaxWidth().alpha(if (pending) 0.45f else 1f).clip(RoundedCornerShape(12.dp)).background(colors.bgElevated.copy(alpha = 0.5f))
                .combinedClickable(enabled = !pending, onClick = onEdit, onLongClick = { menu = true }).padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(p.name, fontSize = 15.sp, color = colors.textPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                // The template it was made from, when that says more than its name.
                ProviderPresets.find(p.presetId)?.let { presetLabel(it) }?.takeIf { it != p.name }?.let {
                    Text(it, fontSize = 12.sp, color = colors.textTertiary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            when (p.schema) {
                ProviderSchema.V1 -> p.legacyApiUrl?.let {
                    Text(it, fontFamily = FontFamily.Monospace, fontSize = 11.sp, color = colors.textTertiary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                ProviderSchema.V2 -> for (e in p.endpoints) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            providerProtocolLabel(e.protocol), fontSize = 10.sp, fontWeight = FontWeight.SemiBold, color = colors.accent, maxLines = 1,
                            modifier = Modifier.clip(RoundedCornerShape(50)).background(colors.accent.copy(alpha = 0.14f)).padding(horizontal = 6.dp, vertical = 1.dp),
                        )
                        Text(e.baseUrl, fontFamily = FontFamily.Monospace, fontSize = 11.sp, color = colors.textTertiary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
            if (p.apiKeyMasked.isNotEmpty()) Text(p.apiKeyMasked, fontFamily = FontFamily.Monospace, fontSize = 11.sp, color = colors.textTertiary)
            // "Used by" and the agents bound to it (V2's `bound_agents`).
            val bound = p.boundAgents.map { it.agentType }.distinct()
            if (bound.isNotEmpty()) {
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 2.dp)) {
                    Text(stringResource(R.string.providers_used_by), fontSize = 11.sp, color = colors.textTertiary)
                    for (agent in bound) AgentIcon(agent, size = 14.dp)
                    Text(bound.joinToString(", ") { it.displayName }, fontSize = 11.sp, color = colors.textTertiary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
            DropdownMenuItem(text = { Text(stringResource(R.string.common_delete)) }, onClick = { menu = false; onDelete() })
        }
    }
}

/** The V1 editor (server ≤ 0.50.0): one agent type, its URL and model — as it always was. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ProviderEditorV1(
    existing: ProviderView?,
    supportedAgents: List<AgentType>,
    onDismiss: () -> Unit,
    onSave: (ProviderFormV1, (String) -> Unit) -> Unit,
    onFetchModels: suspend (ProviderEndpoint, String, AgentType) -> ProviderModelList,
    messageOf: (Throwable) -> String,
) {
    val colors = CodegTheme.colors
    val scope = rememberCoroutineScope()
    var fetched by remember { mutableStateOf<List<ListedProviderModel>>(emptyList()) }
    var fetchNote by remember { mutableStateOf<String?>(null) }
    var fetching by remember { mutableStateOf(false) }
    val needUrl = stringResource(R.string.providers_fetch_need_url)
    val needKey = stringResource(R.string.providers_fetch_need_key)
    val res = androidx.compose.ui.platform.LocalContext.current.resources
    var name by remember { mutableStateOf(existing?.name ?: "") }
    var url by remember { mutableStateOf(existing?.legacyApiUrl ?: "") }
    var key by remember { mutableStateOf("") }
    var agent by remember { mutableStateOf(existing?.legacyAgentType ?: supportedAgents.first()) }
    var model by remember { mutableStateOf(existing?.legacyModel ?: "") }
    var agentMenu by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (existing == null) stringResource(R.string.providers_new_title) else stringResource(R.string.providers_edit_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                CodegTextField(name, { name = it }, label = stringResource(R.string.server_name))
                CodegTextField(url, { url = it }, label = stringResource(R.string.providers_api_url), mono = true)
                SecretField(key, { key = it }, label = if (existing == null) stringResource(R.string.providers_api_key) else stringResource(R.string.providers_api_key_keep))
                ExposedDropdownMenuBox(expanded = agentMenu, onExpandedChange = { agentMenu = it }) {
                    OutlinedTextField(
                        value = agent.displayName,
                        onValueChange = {},
                        readOnly = true,
                        label = { Text(stringResource(R.string.providers_agent)) },
                        trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = agentMenu) },
                        colors = dropdownColors(),
                        modifier = Modifier.menuAnchor(MenuAnchorType.PrimaryNotEditable).fillMaxWidth(),
                    )
                    ExposedDropdownMenu(expanded = agentMenu, onDismissRequest = { agentMenu = false }) {
                        supportedAgents.forEach { a ->
                            DropdownMenuItem(text = { Text(a.displayName) }, onClick = { agent = a; agentMenu = false })
                        }
                    }
                }
                CodegTextField(model, { model = it }, label = stringResource(R.string.providers_model_optional), mono = true)
                // The agent type's format at this URL: an edit lists it by the saved key, at the
                // saved URL only; anywhere else (or a new provider) by the key typed here.
                TextButton(
                    enabled = !fetching,
                    onClick = {
                        val protocol = ProviderBinding.legacyProtocol(agent)
                        when {
                            protocol == null || url.isBlank() -> fetchNote = needUrl
                            key.isBlank() && (existing == null || !ProviderForms.savedKeyFits(existing, url)) -> fetchNote = needKey
                            else -> {
                                fetching = true
                                fetchNote = null
                                scope.launch {
                                    try {
                                        val list = onFetchModels(ProviderEndpoint(protocol, url.trim()), key, agent)
                                        fetched = list.models
                                        fetchNote = res.getQuantityString(R.plurals.providers_fetched_models, list.models.size, list.models.size)
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (e: Exception) {
                                        fetchNote = messageOf(e)
                                    } finally {
                                        fetching = false
                                    }
                                }
                            }
                        }
                    },
                ) { Text(stringResource(if (fetching) R.string.providers_fetching_models else R.string.providers_fetch_models), color = colors.accent) }
                fetchNote?.let { Text(it, fontSize = 11.sp, color = colors.textTertiary) }
                // One model, picked: V1 keeps a single model value (Claude's as its main slot).
                // A structured Codex model list stays the desktop's (U2): shown, not picked into.
                val structured = ProviderForms.legacyModelIsStructured(agent, model)
                if (structured && fetched.isNotEmpty()) {
                    Text(stringResource(R.string.agents_codex_models_desktop_only), fontSize = 11.sp, color = colors.textTertiary)
                }
                if (!structured) fetched.filter { it.id.isNotBlank() }.forEach { m ->
                    Text(
                        m.id, fontFamily = FontFamily.Monospace, fontSize = 13.sp, color = colors.textPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.fillMaxWidth().clickable { model = ProviderForms.legacyModelPicking(agent, model, m.id) }.padding(vertical = 6.dp),
                    )
                }
                error?.let { Text(it, fontSize = 13.sp, color = colors.danger) }
            }
        },
        confirmButton = {
            TextButton(
                onClick = { error = null; onSave(ProviderFormV1(name, url, key, agent, model.ifBlank { null })) { error = it } },
                enabled = name.isNotBlank() && url.isNotBlank(),
            ) { Text(stringResource(R.string.common_save)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) } },
        containerColor = colors.bgElevated,
    )
}

/** A template's name as the desktop shows it: `{name} ({region})` when the vendor has two. */
@Composable
internal fun presetLabel(preset: ProviderPreset): String = when (preset.region) {
    null -> preset.name
    ProviderPresetRegion.CN -> stringResource(R.string.providers_preset_with_region, preset.name, stringResource(R.string.providers_region_cn))
    ProviderPresetRegion.GLOBAL -> stringResource(R.string.providers_preset_with_region, preset.name, stringResource(R.string.providers_region_global))
}

/**
 * The V2 editor (server ≥ 0.50.1): a template (one of the desktop's 15 presets, or custom),
 * name, key (required to create, kept when left blank on an edit), one base URL per message
 * format, and the model ids — typed, or picked from the list the first endpoint with a URL
 * gives (an edit lists it with the saved key, a new one with the key typed here).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ProviderEditorV2(
    existing: ProviderView?,
    onDismiss: () -> Unit,
    onSave: (ProviderFormV2, (String) -> Unit) -> Unit,
    onFetchModels: suspend (ProviderEndpoint, String) -> ProviderModelList,
    messageOf: (Throwable) -> String,
) {
    val colors = CodegTheme.colors
    val scope = rememberCoroutineScope()
    val uriHandler = LocalUriHandler.current
    var presetId by remember { mutableStateOf(existing?.presetId) }
    var name by remember { mutableStateOf(existing?.name ?: "") }
    var key by remember { mutableStateOf("") }
    val endpoints = remember {
        (existing?.endpoints ?: listOf(ProviderEndpoint(ProviderProtocol.AnthropicMessages, ""))).toMutableStateList()
    }
    val models = remember { existing?.models.orEmpty().map { it.id }.toMutableStateList() }
    var newModel by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }
    var presetMenu by remember { mutableStateOf(false) }
    // The last model list fetched, and what it said.
    var fetched by remember { mutableStateOf<List<ListedProviderModel>>(emptyList()) }
    var fetchNote by remember { mutableStateOf<String?>(null) }
    var fetching by remember { mutableStateOf(false) }
    val preset = ProviderPresets.find(presetId)
    val presetLabels = ProviderPresets.ALL.associate { it.id to presetLabel(it) }
    val needUrl = stringResource(R.string.providers_fetch_need_url)
    val needKey = stringResource(R.string.providers_fetch_need_key)
    val res = androidx.compose.ui.platform.LocalContext.current.resources

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (existing == null) stringResource(R.string.providers_new_title) else stringResource(R.string.providers_edit_title)) },
        text = {
            Column(Modifier.heightIn(max = 560.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                ExposedDropdownMenuBox(expanded = presetMenu, onExpandedChange = { presetMenu = it }) {
                    OutlinedTextField(
                        value = preset?.let { presetLabels[it.id] } ?: stringResource(R.string.providers_preset_custom),
                        onValueChange = {},
                        readOnly = true,
                        label = { Text(stringResource(R.string.providers_preset)) },
                        trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = presetMenu) },
                        colors = dropdownColors(),
                        modifier = Modifier.menuAnchor(MenuAnchorType.PrimaryNotEditable).fillMaxWidth(),
                    )
                    ExposedDropdownMenu(expanded = presetMenu, onDismissRequest = { presetMenu = false }) {
                        DropdownMenuItem(text = { Text(stringResource(R.string.providers_preset_custom)) }, onClick = { presetId = null; presetMenu = false })
                        ProviderPresets.ALL.forEach { p ->
                            DropdownMenuItem(
                                text = { Text(presetLabels.getValue(p.id)) },
                                onClick = {
                                    presetMenu = false
                                    // The name follows the template until the user types their own.
                                    val shownLabel = preset?.let { presetLabels[it.id] }.orEmpty()
                                    if (name.isBlank() || name == shownLabel) name = presetLabels.getValue(p.id)
                                    presetId = p.id
                                    endpoints.clear()
                                    endpoints.addAll(p.endpoints)
                                },
                            )
                        }
                    }
                }
                preset?.let { p ->
                    Text(
                        stringResource(R.string.providers_get_api_key), fontSize = 12.sp, color = colors.accent,
                        modifier = Modifier.clickable { runCatching { uriHandler.openUri(p.keysUrl) } },
                    )
                }
                CodegTextField(name, { name = it }, label = stringResource(R.string.server_name))
                SecretField(key, { key = it }, label = if (existing == null) stringResource(R.string.providers_api_key) else stringResource(R.string.providers_api_key_keep))

                Text(stringResource(R.string.providers_endpoints), fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = colors.textSecondary)
                Text(stringResource(R.string.providers_endpoints_hint), fontSize = 11.sp, color = colors.textTertiary)
                endpoints.forEachIndexed { index, endpoint ->
                    EndpointRow(
                        endpoint = endpoint,
                        // A format already used by another row is not offered again.
                        available = ProviderProtocol.KNOWN.filter { p -> p == endpoint.protocol || endpoints.none { it.protocol == p } },
                        onChange = { endpoints[index] = it },
                        onRemove = { endpoints.removeAt(index) },
                    )
                }
                val unused = ProviderProtocol.KNOWN.filter { p -> endpoints.none { it.protocol == p } }
                if (unused.isNotEmpty()) {
                    TextButton(onClick = { endpoints.add(ProviderEndpoint(unused.first(), "")) }) {
                        Text(stringResource(R.string.providers_add_endpoint), color = colors.accent)
                    }
                }

                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.providers_models), fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = colors.textSecondary, modifier = Modifier.weight(1f))
                    TextButton(
                        enabled = !fetching,
                        onClick = {
                            // Listed through the first endpoint with a URL, as on the desktop.
                            val listing = ProviderForms.cleanEndpoints(endpoints).firstOrNull { it.protocol.modelsProtocol != null }
                            when {
                                listing == null -> fetchNote = needUrl
                                // The saved key lists only a URL the provider is saved with.
                                key.isBlank() && (existing == null || !ProviderForms.savedKeyFits(existing, listing.baseUrl)) -> fetchNote = needKey
                                else -> {
                                    fetching = true
                                    fetchNote = null
                                    scope.launch {
                                        try {
                                            val list = onFetchModels(listing, key)
                                            fetched = list.models
                                            fetchNote = res.getQuantityString(R.plurals.providers_fetched_models, list.models.size, list.models.size)
                                        } catch (e: CancellationException) {
                                            throw e
                                        } catch (e: Exception) {
                                            fetchNote = messageOf(e)
                                        } finally {
                                            fetching = false
                                        }
                                    }
                                }
                            }
                        },
                    ) { Text(stringResource(if (fetching) R.string.providers_fetching_models else R.string.providers_fetch_models), color = colors.accent) }
                }
                Text(stringResource(R.string.providers_models_hint), fontSize = 11.sp, color = colors.textTertiary)
                fetchNote?.let { Text(it, fontSize = 11.sp, color = colors.textTertiary) }
                models.forEachIndexed { index, id ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(id, fontFamily = FontFamily.Monospace, fontSize = 13.sp, color = colors.textPrimary, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        IconButton(onClick = { models.removeAt(index) }) {
                            Icon(Icons.Rounded.Close, stringResource(R.string.providers_remove_model), tint = colors.textTertiary)
                        }
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    CodegTextField(newModel, { newModel = it }, label = stringResource(R.string.providers_add_model_id), mono = true, modifier = Modifier.weight(1f))
                    TextButton(
                        onClick = {
                            val id = newModel.trim()
                            if (id.isNotEmpty() && id !in models) models.add(id)
                            newModel = ""
                        },
                        enabled = newModel.isNotBlank(),
                    ) { Text(stringResource(R.string.common_add)) }
                }
                // The fetched list, to pick from: ticked = in the provider's models.
                val offered = fetched.filter { it.id.isNotBlank() }
                if (offered.isNotEmpty()) {
                    Text(stringResource(R.string.providers_choose_models), fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = colors.textSecondary)
                    offered.forEach { m ->
                        val ticked = m.id in models
                        Row(
                            Modifier.fillMaxWidth().clickable { if (ticked) models.remove(m.id) else models.add(m.id) },
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Checkbox(checked = ticked, onCheckedChange = { on -> if (on) models.add(m.id) else models.remove(m.id) })
                            Column(Modifier.weight(1f)) {
                                Text(m.id, fontFamily = FontFamily.Monospace, fontSize = 13.sp, color = colors.textPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                m.displayName?.takeIf { it.isNotBlank() && it != m.id }?.let {
                                    Text(it, fontSize = 11.sp, color = colors.textTertiary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                            }
                        }
                    }
                }
                error?.let { Text(it, fontSize = 13.sp, color = colors.danger) }
            }
        },
        confirmButton = {
            TextButton(
                enabled = !saving,
                onClick = {
                    error = null
                    saving = true
                    // A model id typed but not yet added still counts.
                    val ids = models.toList() + listOfNotNull(newModel.trim().takeIf { it.isNotEmpty() })
                    val known = fetched.map { ProviderModelEntry(it.id, it.displayName, it.contextWindow) }
                    onSave(ProviderFormV2(name, key, endpoints.toList(), ids, PresetChoice(presetId), known)) { error = it; saving = false }
                },
            ) { Text(stringResource(R.string.common_save)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) } },
        containerColor = colors.bgElevated,
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun EndpointRow(
    endpoint: ProviderEndpoint,
    available: List<ProviderProtocol>,
    onChange: (ProviderEndpoint) -> Unit,
    onRemove: () -> Unit,
) {
    val colors = CodegTheme.colors
    var menu by remember { mutableStateOf(false) }
    val known = endpoint.protocol !is ProviderProtocol.Unknown
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(colors.textPrimary.copy(alpha = 0.04f)).padding(8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (known) {
                ExposedDropdownMenuBox(expanded = menu, onExpandedChange = { menu = it }, modifier = Modifier.weight(1f)) {
                    OutlinedTextField(
                        value = providerProtocolLabel(endpoint.protocol),
                        onValueChange = {},
                        readOnly = true,
                        label = { Text(stringResource(R.string.providers_protocol)) },
                        trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = menu) },
                        colors = dropdownColors(),
                        modifier = Modifier.menuAnchor(MenuAnchorType.PrimaryNotEditable).fillMaxWidth(),
                    )
                    ExposedDropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                        available.forEach { p ->
                            DropdownMenuItem(text = { Text(providerProtocolLabel(p)) }, onClick = { onChange(endpoint.copy(protocol = p)); menu = false })
                        }
                    }
                }
            } else {
                // A format this build does not know: kept as it is, not edited here.
                Text(providerProtocolLabel(endpoint.protocol), fontFamily = FontFamily.Monospace, fontSize = 13.sp, color = colors.textSecondary, modifier = Modifier.weight(1f))
            }
            IconButton(onClick = onRemove) {
                Icon(Icons.Rounded.Close, stringResource(R.string.providers_remove_endpoint), tint = colors.textTertiary)
            }
        }
        if (known) {
            CodegTextField(endpoint.baseUrl, { onChange(endpoint.copy(baseUrl = it)) }, label = stringResource(R.string.providers_base_url), mono = true)
            val agents = ProviderBinding.agentsTalking(endpoint.protocol)
            Text(
                if (agents.isEmpty()) stringResource(R.string.providers_usable_by_none)
                else stringResource(R.string.providers_usable_by, agents.joinToString(", ") { it.displayName }),
                fontSize = 11.sp, color = colors.textTertiary,
            )
        } else {
            Text(endpoint.baseUrl, fontFamily = FontFamily.Monospace, fontSize = 11.sp, color = colors.textTertiary)
        }
    }
}

@Composable
private fun dropdownColors() = with(CodegTheme.colors) {
    OutlinedTextFieldDefaults.colors(
        focusedBorderColor = accent,
        unfocusedBorderColor = surfaceStroke,
        focusedLabelColor = accent,
        unfocusedLabelColor = textTertiary,
        focusedTextColor = textPrimary,
        unfocusedTextColor = textPrimary,
        focusedTrailingIconColor = textTertiary,
        unfocusedTrailingIconColor = textTertiary,
    )
}
