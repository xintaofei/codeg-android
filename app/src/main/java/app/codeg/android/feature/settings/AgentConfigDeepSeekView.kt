package app.codeg.android.feature.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.codeg.android.R
import app.codeg.android.core.data.CapabilityState
import app.codeg.android.core.data.ServerFeature
import app.codeg.android.core.designsystem.component.CodegTextField
import app.codeg.android.core.designsystem.component.PrimaryButton
import app.codeg.android.core.designsystem.component.SecretField
import app.codeg.android.core.designsystem.theme.CodegTheme
import app.codeg.android.core.model.DeepSeekConfig
import app.codeg.android.core.model.DeepSeekProviderRoute
import app.codeg.android.core.model.DeepSeekRouteIssue
import app.codeg.android.core.model.DeepSeekRoutes
import app.codeg.android.core.network.displayMessage

/*
 * The DeepSeek panel (B10): endpoint and key on every supported server; a model provider's
 * Anthropic Messages endpoint instead from 0.50.1; the provider routes from 0.47.0 when the
 * agent reads them (deepseek-acp ≥ 0.10.0) — below either, only what that server has.
 */

@Composable
internal fun AgentConfigDeepSeekView(vm: AgentsViewModel) {
    val colors = CodegTheme.colors
    val st by vm.deepseek.state.collectAsStateWithLifecycle()
    val caps by vm.serverCapabilities.collectAsStateWithLifecycle()
    DisposableEffect(Unit) {
        vm.deepseek.open()
        onDispose { vm.deepseek.close() }
    }
    val row = st.row
    if (row == null) {
        PanelLoading(st.loading, st.loadError, onRetry = vm.deepseek::open)
        return
    }
    val form = st.form
    // Only a binding change is version-gated; the key and endpoint are plain env.
    val paused = st.bindingTouched && caps.state(ServerFeature.MODEL_PROVIDER_V2) != CapabilityState.SUPPORTED

    FormSection(stringResource(R.string.agents_deepseek_title), footer = stringResource(R.string.agents_deepseek_description)) {
        // A new binding needs deepseek-acp ≥ 0.10.0 (Anthropic Messages); an existing one can
        // still be cleared on an older adapter.
        if (st.bindingEditable && (row.modelProviderId != null || (st.providers.isNotEmpty() && st.agentSpeaksAnthropic))) {
            SelectField(
                label = stringResource(R.string.agents_deepseek_source),
                value = form.bound,
                options = listOf(
                    false to stringResource(R.string.agents_auth_custom_endpoint),
                    true to stringResource(R.string.agents_field_model_provider),
                ),
                onSelect = { bound ->
                    vm.deepseek.edit { it.copy(bound = bound, providerId = if (bound) it.providerId ?: st.providers.firstOrNull()?.id else it.providerId) }
                },
            )
        } else if (row.modelProviderId != null) {
            NoteText(stringResource(R.string.agents_panel_provider_bound_desktop))
        }
        if (st.bindingEditable && !st.agentSpeaksAnthropic) {
            NoteText(stringResource(R.string.agents_deepseek_binding_needs_010, DeepSeekConfig.agentVersion(row) ?: "?"), color = CursorActionableAmber)
        }
        if (form.bound) {
            if (st.bindingEditable) DeepSeekProviderFields(st, vm)
        } else {
            CodegTextField(
                form.baseUrl, { v -> vm.deepseek.edit { it.copy(baseUrl = v) } },
                stringResource(R.string.agents_deepseek_base_url),
                placeholder = DeepSeekConfig.defaultBaseUrl(DeepSeekConfig.agentVersion(row)),
                keyboardType = KeyboardType.Uri, mono = true,
            )
            // Through 0.9.x the adapter speaks OpenAI Chat Completions: the endpoint must too.
            val hint = if (st.agentSpeaksAnthropic) R.string.agents_deepseek_base_url_hint else R.string.agents_deepseek_base_url_hint_legacy
            val invalid = if (st.agentSpeaksAnthropic) R.string.agents_deepseek_base_url_invalid else R.string.agents_deepseek_base_url_invalid_legacy
            NoteText(
                stringResource(if (st.baseUrlValid) hint else invalid),
                color = if (st.baseUrlValid) colors.textTertiary else colors.danger,
            )
            SecretField(form.apiKey, { v -> vm.deepseek.edit { it.copy(apiKey = v) } }, stringResource(R.string.agents_deepseek_api_key))
            NoteText(stringResource(R.string.agents_deepseek_api_key_hint))
        }
    }
    PanelSaveFooter(
        canSave = st.canSave && !paused,
        saving = st.saving,
        paused = paused && st.dirty,
        saved = st.saved,
        error = st.saveError?.displayMessage(),
        onSave = { vm.deepseek.save() },
    )

    if (st.routesAvailable) DeepSeekRoutesSection(st, vm, routesPaused = caps.state(ServerFeature.DEEPSEEK_ROUTES) != CapabilityState.SUPPORTED)

    if (st.conflicts.isNotEmpty()) {
        ChangedElsewhereDialog(
            body = conflictsBody(st.conflicts),
            onOverwrite = vm.deepseek::overwriteConflicts,
            onReload = vm.deepseek::discardEdits,
            onDismiss = vm.deepseek::dismissConflict,
        )
    }
}

@Composable
private fun ColumnScope.DeepSeekProviderFields(st: DeepSeekPanelState, vm: AgentsViewModel) {
    val colors = CodegTheme.colors
    st.providersError?.let { NoteText(stringResource(R.string.providers_load_failed, it.displayMessage()), color = colors.danger) }
    if (st.providers.isEmpty()) {
        NoteText(stringResource(R.string.agents_provider_none_v2))
        return
    }
    SelectField(
        label = stringResource(R.string.agents_field_model_provider),
        value = st.provider?.id,
        options = st.providers.map { it.id as Int? to it.name },
        onSelect = { id -> vm.deepseek.edit { it.copy(providerId = id) } },
    )
    st.providerUrl?.let { ReadonlyRow(stringResource(R.string.agents_provider_endpoint), it) }
    if (st.provider != null && !st.baseUrlValid) NoteText(stringResource(R.string.agents_deepseek_base_url_invalid), color = colors.danger)
    NoteText(stringResource(R.string.agents_deepseek_bound_key_hint))
}

@Composable
private fun DeepSeekRoutesSection(st: DeepSeekPanelState, vm: AgentsViewModel, routesPaused: Boolean) {
    val colors = CodegTheme.colors
    val routes = st.routes
    val loaded = routes.loaded
    var confirmClear by remember { mutableStateOf(false) }
    FormSection(stringResource(R.string.agents_deepseek_routes_title), footer = stringResource(R.string.agents_deepseek_routes_description)) {
        when {
            loaded == null -> {
                routes.loadError?.let { NoteText(stringResource(R.string.agents_deepseek_routes_load_failed, it.displayMessage()), color = colors.danger) }
                PanelLoading(routes.loading, routes.loadError, onRetry = vm.deepseek::reloadRoutes)
            }
            loaded.error != null -> {
                // Read-only: saving from an empty list would overwrite a document the user wrote.
                NoteText(stringResource(R.string.agents_deepseek_routes_unreadable), color = CursorActionableAmber)
                NoteText(loaded.error)
                NoteText(loaded.source ?: loaded.path)
            }
            else -> {
                if (loaded.configured) NoteText(stringResource(R.string.agents_deepseek_routes_configured, loaded.routes.size))
                loaded.invalid?.let {
                    NoteText(stringResource(R.string.agents_deepseek_routes_invalid), color = CursorActionableAmber)
                    NoteText(it)
                }
                routes.conflict?.let { newer ->
                    // The newer routes, shown before anything can be saved over them.
                    NoteText(stringResource(R.string.agents_deepseek_routes_changed), color = CursorActionableAmber)
                    NoteText(
                        stringResource(
                            R.string.agents_deepseek_routes_newer,
                            newer.routes.joinToString(", ") { it.id }.ifEmpty { stringResource(R.string.agents_deepseek_routes_none) },
                        ),
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(onClick = vm.deepseek::takeNewerRoutes, enabled = !routes.saving) {
                            Text(stringResource(R.string.agents_deepseek_routes_take_newer), color = colors.accent)
                        }
                        if (routes.pendingClear) {
                            TextButton(onClick = vm.deepseek::clearOverNewer, enabled = !routes.saving && !routesPaused) {
                                Text(stringResource(R.string.agents_deepseek_routes_clear_anyway), color = colors.danger)
                            }
                        } else {
                            TextButton(onClick = vm.deepseek::keepDraftOverNewer, enabled = !routes.saving && !routesPaused) {
                                Text(stringResource(R.string.agents_deepseek_routes_keep_mine), color = colors.danger)
                            }
                        }
                    }
                }
                if (routes.draft.isEmpty()) NoteText(stringResource(R.string.agents_deepseek_routes_empty))
                routes.draft.forEachIndexed { index, route ->
                    DeepSeekRouteRow(index, route, routes.draft, routes.issue, enabled = !routes.saving, vm)
                }
                val addable = DeepSeekRoutes.addable(routes.draft)
                TextButton(
                    onClick = { addable?.let { id -> vm.deepseek.editRoutes { it + DeepSeekProviderRoute(id = id) } } },
                    enabled = addable != null && !routes.saving,
                ) { Text(stringResource(R.string.agents_deepseek_routes_add), color = colors.accent) }
                routes.issue?.let { NoteText(issueText(it), color = colors.danger) }
                NoteText(stringResource(R.string.agents_deepseek_routes_hint_api_key_env))
                if (loaded.source != null && loaded.source != loaded.path) {
                    NoteText(stringResource(R.string.agents_deepseek_routes_imported, loaded.source))
                }
                NoteText(stringResource(R.string.agents_deepseek_routes_stored, loaded.path))
                if (routesPaused && (routes.changed || loaded.invalid != null)) {
                    NoteText(stringResource(R.string.agents_panel_writes_paused), color = CursorActionableAmber)
                }
                routes.saveError?.let { NoteText(it.displayMessage(), color = colors.danger) }
                if (routes.saved) NoteText(stringResource(R.string.agents_deepseek_routes_saved))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (loaded.configured) {
                        TextButton(onClick = { confirmClear = true }, enabled = !routes.saving && !routesPaused && routes.conflict == null) {
                            Text(stringResource(R.string.agents_deepseek_routes_clear), color = colors.danger)
                        }
                    }
                    Box(Modifier.weight(1f)) {
                        PrimaryButton(
                            text = stringResource(R.string.agents_deepseek_routes_save),
                            onClick = { vm.deepseek.saveRoutes() },
                            enabled = routes.canSave && !routesPaused,
                            loading = routes.saving,
                        )
                    }
                }
            }
        }
    }
    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            containerColor = colors.bgElevated,
            text = { Text(stringResource(R.string.agents_deepseek_routes_clear_confirm), color = colors.textSecondary) },
            confirmButton = {
                TextButton(onClick = { confirmClear = false; vm.deepseek.saveRoutes(clear = true) }) {
                    Text(stringResource(R.string.agents_deepseek_routes_clear), color = colors.danger)
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmClear = false }) { Text(stringResource(R.string.common_cancel), color = colors.textSecondary) }
            },
        )
    }
}

@Composable
private fun ColumnScope.DeepSeekRouteRow(
    index: Int,
    route: DeepSeekProviderRoute,
    draft: List<DeepSeekProviderRoute>,
    issue: DeepSeekRouteIssue?,
    enabled: Boolean,
    vm: AgentsViewModel,
) {
    val colors = CodegTheme.colors
    fun patch(next: DeepSeekProviderRoute) = vm.deepseek.editRoutes { list -> list.mapIndexed { i, r -> if (i == index) next else r } }
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(colors.bgElevated).padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f)) {
                SelectField(
                    label = stringResource(R.string.agents_deepseek_routes_provider),
                    value = route.id.trim(),
                    options = DeepSeekRoutes.choices(draft),
                    onSelect = { id -> patch(route.copy(id = id)) },
                )
            }
            IconButton(onClick = { vm.deepseek.editRoutes { list -> list.filterIndexed { i, _ -> i != index } } }, enabled = enabled) {
                Icon(Icons.Rounded.Delete, contentDescription = stringResource(R.string.agents_deepseek_routes_remove), tint = colors.textTertiary)
            }
        }
        CodegTextField(
            route.apiKeyEnv.orEmpty(), { v -> patch(route.copy(apiKeyEnv = v.ifEmpty { null })) },
            stringResource(R.string.agents_deepseek_routes_api_key_env),
            placeholder = DeepSeekRoutes.providerEnvName(route.id) ?: stringResource(R.string.agents_deepseek_routes_placeholder_api_key_env),
            mono = true,
        )
        if (issue is DeepSeekRouteIssue.BadApiKeyEnv && issue.index == index) NoteText(issueText(issue), color = colors.danger)
        ExpandableGroup(stringResource(R.string.agents_deepseek_routes_more)) {
            CodegTextField(
                route.displayName.orEmpty(), { v -> patch(route.copy(displayName = v.ifEmpty { null })) },
                stringResource(R.string.agents_deepseek_routes_display_name),
                placeholder = stringResource(R.string.agents_deepseek_routes_placeholder_display_name),
            )
            SelectField(
                label = stringResource(R.string.agents_deepseek_routes_api),
                value = route.api,
                options = listOf<Pair<String?, String>>(null to stringResource(R.string.agents_deepseek_routes_api_default)) +
                    // A stored protocol this build does not list stays shown as it is.
                    (DeepSeekRoutes.APIS + listOfNotNull(route.api?.takeIf { it.isNotEmpty() && it !in DeepSeekRoutes.APIS })).map { it to it },
                onSelect = { api -> patch(route.copy(api = api)) },
            )
            CodegTextField(
                route.baseUrl.orEmpty(), { v -> patch(route.copy(baseUrl = v.ifEmpty { null })) },
                stringResource(R.string.agents_deepseek_routes_base_url),
                placeholder = stringResource(R.string.agents_deepseek_routes_placeholder_base_url),
                keyboardType = KeyboardType.Uri, mono = true,
            )
        }
    }
}

@Composable
private fun issueText(issue: DeepSeekRouteIssue): String = when (issue) {
    is DeepSeekRouteIssue.MissingId -> stringResource(R.string.agents_deepseek_routes_error_missing_id)
    is DeepSeekRouteIssue.DuplicateId -> stringResource(R.string.agents_deepseek_routes_error_duplicate_id, issue.id)
    is DeepSeekRouteIssue.BadApiKeyEnv -> stringResource(R.string.agents_deepseek_routes_error_bad_api_key_env, issue.id)
    is DeepSeekRouteIssue.BadApi -> stringResource(R.string.agents_deepseek_routes_error_bad_api, issue.id)
    is DeepSeekRouteIssue.BadBaseUrl -> stringResource(R.string.agents_deepseek_routes_error_bad_base_url, issue.id)
}
