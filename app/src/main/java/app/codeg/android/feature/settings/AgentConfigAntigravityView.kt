package app.codeg.android.feature.settings

import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.codeg.android.R
import app.codeg.android.core.data.CapabilityState
import app.codeg.android.core.data.ServerFeature
import app.codeg.android.core.designsystem.component.CodegTextField
import app.codeg.android.core.designsystem.component.CopyButton
import app.codeg.android.core.designsystem.component.PrimaryButton
import app.codeg.android.core.designsystem.component.SecretField
import app.codeg.android.core.designsystem.theme.CodegTheme
import app.codeg.android.core.model.AcpAgentInfo
import app.codeg.android.core.model.AntigravityAuthMethod
import app.codeg.android.core.model.AntigravityIncomplete
import app.codeg.android.core.model.AntigravityLevel
import app.codeg.android.core.model.AntigravityLevels
import app.codeg.android.core.model.AntigravityPermissionMode
import app.codeg.android.core.model.ProviderProtocol
import app.codeg.android.core.network.displayMessage

/*
 * The Antigravity panel (B5–B7, B11): shown from server 0.50.0 ("managed on the desktop"
 * below it), with the provider binding and its reasoning levels from 0.50.1. Writes pause while
 * the version is being re-confirmed; the panel itself stays, so a reconnect never tears down a
 * form or a sign-in waiting for its code.
 */

/** The Antigravity section of the agent detail: the panel, or why it is not here. */
@Composable
internal fun AntigravitySection(vm: AgentsViewModel) {
    val caps by vm.serverCapabilities.collectAsStateWithLifecycle()
    when {
        caps.shownAtLeast(ServerFeature.ANTIGRAVITY_PANEL) -> AntigravityPanelView(vm)
        caps.version != null -> CustomAgentNote(R.string.agents_desktop_managed_note)
        else -> NoteText(stringResource(R.string.server_version_checking))
    }
}

@Composable
private fun AntigravityPanelView(vm: AgentsViewModel) {
    val colors = CodegTheme.colors
    val st by vm.antigravity.state.collectAsStateWithLifecycle()
    val signIn by vm.antigravitySignIn.state.collectAsStateWithLifecycle()
    val caps by vm.serverCapabilities.collectAsStateWithLifecycle()
    DisposableEffect(Unit) {
        vm.antigravity.open()
        onDispose {
            vm.antigravity.close()
            // Leaving the panel abandons a sign-in waiting for its code (cancelled on its server).
            vm.antigravitySignIn.close()
        }
    }
    val row = st.row
    if (row == null) {
        PanelLoading(st.loading, st.loadError, onRetry = vm.antigravity::reload)
        return
    }
    val paused = caps.state(ServerFeature.ANTIGRAVITY_PANEL) != CapabilityState.SUPPORTED
    val busy = st.saving
    val form = st.form

    FormSection(stringResource(R.string.agents_section_configuration), footer = stringResource(R.string.agents_agy_config_description)) {
        if (st.bindingEditable && (st.providers.isNotEmpty() || row.modelProviderId != null)) {
            SelectField(
                label = stringResource(R.string.agents_agy_source),
                value = form.bound,
                options = listOf(
                    false to stringResource(R.string.agents_agy_source_google),
                    true to stringResource(R.string.agents_field_model_provider),
                ),
                onSelect = { bound ->
                    // Picking the source names its provider, so the form says what is bound.
                    vm.editAntigravity { it.copy(bound = bound, providerId = if (bound) it.providerId ?: st.providers.firstOrNull()?.id else it.providerId) }
                },
            )
        } else if (row.modelProviderId != null) {
            NoteText(stringResource(R.string.agents_panel_provider_bound_desktop))
        }
        if (form.bound) {
            if (st.bindingEditable) AntigravityProviderFields(st, vm)
        } else {
            AntigravityGoogleFields(st, vm)
            if (form.values.method == AntigravityAuthMethod.OAUTH_PERSONAL) {
                AntigravitySignInCard(st, signIn, vm, paused)
            } else if (form.values.method == AntigravityAuthMethod.OAUTH_BUSINESS) {
                NoteText(stringResource(R.string.agents_agy_login_enterprise_note))
            }
            if (form.values.method.usesBrowserSignIn) AntigravitySignOutCard(signIn, vm, paused)
        }
    }

    if (form.bound && st.bindingEditable && st.provider != null) {
        FormSection(stringResource(R.string.agents_agy_levels_title), footer = stringResource(R.string.agents_agy_levels_description)) {
            AntigravityLevelsEditor(st, vm, enabled = !busy)
        }
    }

    FormSection(stringResource(R.string.agents_agy_permissions_title)) {
        SelectField(
            label = stringResource(R.string.agents_agy_permission_mode),
            value = form.values.permissionMode,
            options = listOf(
                AntigravityPermissionMode.DEFAULT to stringResource(R.string.agents_agy_permission_default),
                AntigravityPermissionMode.TURBO to stringResource(R.string.agents_agy_permission_turbo),
            ),
            onSelect = { mode -> vm.antigravity.editValues { it.copy(permissionMode = mode) } },
        )
        NoteText(
            stringResource(
                if (form.values.permissionMode == AntigravityPermissionMode.TURBO) R.string.agents_agy_permission_turbo_hint
                else R.string.agents_agy_permission_default_hint,
            ),
            color = if (form.values.permissionMode == AntigravityPermissionMode.TURBO) CursorActionableAmber else colors.textTertiary,
        )
        ToggleRow(stringResource(R.string.agents_agy_sandbox), form.values.sandbox, enabled = !busy) { on ->
            vm.antigravity.editValues { it.copy(sandbox = on) }
        }
        NoteText(stringResource(R.string.agents_agy_sandbox_hint))
        ToggleRow(stringResource(R.string.agents_agy_telemetry), form.values.disableTelemetry, enabled = !busy) { on ->
            vm.antigravity.editValues { it.copy(disableTelemetry = on) }
        }
        NoteText(stringResource(R.string.agents_agy_telemetry_hint))
    }

    PanelSaveFooter(
        canSave = st.canSave && !paused,
        saving = st.saving,
        paused = paused && st.dirty,
        saved = st.saved,
        error = st.saveError?.displayMessage(),
        onSave = { vm.antigravity.save() },
    )

    if (st.bindingConflict) {
        BindingConflictDialog(
            onOverwrite = { vm.antigravity.save(overwrite = true) },
            onDiscard = vm.antigravity::dismissConflict,
        )
    }
    if (st.googleConflict) {
        ChangedElsewhereDialog(
            body = stringResource(R.string.agents_agy_google_changed_body),
            onOverwrite = { vm.antigravity.save(overwrite = true) },
            onReload = vm.antigravity::discardEdits,
            onDismiss = vm.antigravity::dismissConflict,
        )
    }
}

@Composable
private fun ColumnScope.AntigravityProviderFields(st: AgyPanelState, vm: AgentsViewModel) {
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
        onSelect = { id -> vm.editAntigravity { it.copy(providerId = id) } },
    )
    // The format is a choice only when the provider serves both.
    if (st.protocols.size > 1) {
        SelectField(
            label = stringResource(R.string.providers_protocol),
            value = st.protocol,
            options = st.protocols.map { (it as ProviderProtocol?) to providerProtocolLabel(it) },
            onSelect = { p -> vm.editAntigravity { it.copy(protocolChoice = p?.wire) } },
        )
    }
    st.providerUrl?.let { ReadonlyRow(stringResource(R.string.agents_provider_endpoint), it) }
    NoteText(stringResource(R.string.agents_agy_provider_hint))
    if (st.protocol == ProviderProtocol.Gemini) NoteText(stringResource(R.string.agents_agy_gemini_format_hint), color = CursorActionableAmber)
}

@Composable
private fun ColumnScope.AntigravityGoogleFields(st: AgyPanelState, vm: AgentsViewModel) {
    val v = st.form.values
    SelectField(
        label = stringResource(R.string.agents_agy_method),
        value = v.method,
        options = AntigravityAuthMethod.entries.map { it to stringResource(methodLabel(it)) },
        onSelect = { m -> vm.editAntigravity { it.copy(values = it.values.copy(method = m)) } },
    )
    NoteText(stringResource(methodHint(v.method)))
    when (v.method) {
        AntigravityAuthMethod.GEMINI_API_KEY ->
            SecretField(v.geminiApiKey, { t -> vm.antigravity.editValues { it.copy(geminiApiKey = t) } }, stringResource(R.string.agents_agy_gemini_api_key))
        AntigravityAuthMethod.AGENT_PLATFORM -> {
            SecretField(v.googleApiKey, { t -> vm.antigravity.editValues { it.copy(googleApiKey = t) } }, stringResource(R.string.agents_agy_google_api_key))
            NoteText(stringResource(R.string.agents_agy_google_api_key_hint))
        }
        else -> Unit
    }
    if (v.method == AntigravityAuthMethod.OAUTH_BUSINESS || (v.method == AntigravityAuthMethod.AGENT_PLATFORM && v.googleApiKey.isBlank())) {
        CodegTextField(v.gcpProject, { t -> vm.antigravity.editValues { it.copy(gcpProject = t) } }, stringResource(R.string.agents_agy_gcp_project), placeholder = "my-project", mono = true)
        CodegTextField(v.gcpLocation, { t -> vm.antigravity.editValues { it.copy(gcpLocation = t) } }, stringResource(R.string.agents_agy_gcp_location), placeholder = "global", mono = true)
    }
    st.incomplete?.let { NoteText(stringResource(incompleteText(it)), color = CursorActionableAmber) }
}

/** The browser-free personal sign-in: get a link, open it here, paste the code back. */
@Composable
private fun AntigravitySignInCard(st: AgyPanelState, signIn: AgySignInState, vm: AgentsViewModel, paused: Boolean) {
    val colors = CodegTheme.colors
    val uriHandler = LocalUriHandler.current
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(stringResource(R.string.agents_agy_login_title), fontSize = 14.sp, fontWeight = FontWeight.Medium, color = colors.textPrimary)
        NoteText(stringResource(R.string.agents_agy_login_description))
        val pending = signIn.pending
        if (pending != null) {
            var code by remember(pending) { mutableStateOf("") }
            var nowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
            LaunchedEffect(pending) {
                while (true) {
                    nowMs = System.currentTimeMillis()
                    kotlinx.coroutines.delay(1_000)
                }
            }
            NoteText(stringResource(R.string.agents_agy_login_step1))
            SelectionContainer {
                Text(
                    pending.authUrl, fontFamily = FontFamily.Monospace, fontSize = 11.sp, color = colors.textSecondary, maxLines = 4,
                    modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(colors.bgElevated).padding(8.dp),
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                TonalAction(stringResource(R.string.agents_agy_login_open_link)) { runCatching { uriHandler.openUri(pending.authUrl) } }
                CopyButton(pending.authUrl)
                Text(stringResource(R.string.agents_agy_login_copy_link), fontSize = 12.sp, color = colors.textTertiary)
            }
            NoteText(stringResource(R.string.agents_agy_login_step2, pending.redirectUri))
            CodegTextField(code, { code = it }, stringResource(R.string.agents_agy_login_paste_hint), keyboardType = KeyboardType.Uri, mono = true)
            val remaining = ((pending.expiresAtMillis - nowMs) / 1000).coerceAtLeast(0)
            NoteText(stringResource(R.string.agents_agy_login_expires, remaining.toInt()))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = vm.antigravitySignIn::cancel, enabled = !signIn.finishing) {
                    Text(stringResource(R.string.common_cancel), color = colors.textSecondary)
                }
                Box(Modifier.weight(1f)) {
                    PrimaryButton(
                        text = stringResource(R.string.agents_agy_login_complete),
                        onClick = { vm.antigravitySignIn.finish(code) },
                        enabled = code.isNotBlank() && !paused,
                        loading = signIn.finishing,
                    )
                }
            }
        } else {
            // The sign-in runs on the STORED env: the method shown must be the saved one.
            val needsSave = st.signInNeedsSave
            if (needsSave) NoteText(stringResource(R.string.agents_agy_login_save_first), color = CursorActionableAmber)
            PrimaryButton(
                text = stringResource(if (signIn.expired || signIn.outcome?.signedIn == false) R.string.agents_agy_login_retry_link else R.string.agents_agy_login_get_link),
                onClick = vm.antigravitySignIn::start,
                enabled = !needsSave && !paused && !st.saving,
                loading = signIn.starting,
            )
        }
        if (signIn.expired) NoteText(stringResource(R.string.agents_agy_login_expired), color = CursorActionableAmber)
        signIn.startError?.let { NoteText(stringResource(R.string.agents_agy_login_start_failed, it.displayMessage()), color = colors.danger) }
        signIn.outcome?.let { outcome ->
            if (outcome.signedIn) {
                NoteText(stringResource(R.string.agents_agy_login_signed_in), color = SuccessGreen)
            } else {
                NoteText(stringResource(R.string.agents_agy_login_failed), color = CursorActionableAmber)
                outcome.message?.takeIf { it.isNotBlank() }?.let { NoteText(it) }
            }
        }
    }
}

@Composable
private fun AntigravitySignOutCard(signIn: AgySignInState, vm: AgentsViewModel, paused: Boolean) {
    val colors = CodegTheme.colors
    var confirming by remember { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(stringResource(R.string.agents_agy_sign_out_title), fontSize = 14.sp, fontWeight = FontWeight.Medium, color = colors.textPrimary)
        NoteText(stringResource(R.string.agents_agy_sign_out_desc))
        TonalAction(stringResource(R.string.agents_agy_sign_out)) { if (!signIn.signingOut && !paused) confirming = true }
        if (signIn.signingOut) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = colors.accent)
        when (signIn.signedOut) {
            true -> NoteText(stringResource(R.string.agents_agy_signed_out), color = SuccessGreen)
            false -> NoteText(stringResource(R.string.agents_agy_sign_out_failed, signIn.signOutError?.displayMessage().orEmpty()), color = colors.danger)
            null -> Unit
        }
    }
    if (confirming) {
        AlertDialog(
            onDismissRequest = { confirming = false },
            containerColor = colors.bgElevated,
            title = { Text(stringResource(R.string.agents_agy_sign_out_confirm_title), color = colors.textPrimary) },
            text = { Text(stringResource(R.string.agents_agy_sign_out_confirm), color = colors.textSecondary) },
            confirmButton = {
                TextButton(onClick = { confirming = false; vm.antigravitySignIn.signOut() }) {
                    Text(stringResource(R.string.agents_agy_sign_out), color = colors.danger)
                }
            },
            dismissButton = {
                TextButton(onClick = { confirming = false }) { Text(stringResource(R.string.common_cancel), color = colors.textSecondary) }
            },
        )
    }
}

/** Per model: the levels it takes and the one it starts on (B11). */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ColumnScope.AntigravityLevelsEditor(st: AgyPanelState, vm: AgentsViewModel, enabled: Boolean) {
    val colors = CodegTheme.colors
    val rows = st.levelRows.rows
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(R.string.agents_agy_levels_models), fontSize = 13.sp, color = colors.textSecondary, modifier = Modifier.weight(1f))
        if (st.protocol?.modelsProtocol != null) {
            if (st.fetchingModels) {
                CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = colors.accent)
            } else {
                TextButton(onClick = vm.antigravity::fetchModels, enabled = enabled) {
                    Text(stringResource(R.string.agents_agy_levels_fetch), color = colors.accent)
                }
            }
        }
    }
    st.fetchError?.let { NoteText(stringResource(R.string.agents_agy_levels_fetch_failed, it.displayMessage()), color = colors.danger) }
    if (rows.isEmpty()) NoteText(stringResource(R.string.agents_agy_levels_empty))
    for (row in rows) {
        Column(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(colors.bgElevated).padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(row.id, fontFamily = FontFamily.Monospace, fontSize = 12.sp, color = colors.textPrimary, modifier = Modifier.weight(1f))
                IconButton(onClick = { vm.antigravity.editLevels { list -> list.filterNot { it.id == row.id } } }, enabled = enabled) {
                    Icon(Icons.Rounded.Close, contentDescription = stringResource(R.string.common_remove), tint = colors.textTertiary)
                }
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                for (level in AntigravityLevel.entries) {
                    FilterChip(
                        selected = level in row.levels,
                        onClick = { vm.antigravity.editLevels { list -> list.map { if (it.id == row.id) AntigravityLevels.toggle(it, level) else it } } },
                        label = { Text(stringResource(levelLabel(level)), fontSize = 12.sp) },
                        enabled = enabled,
                    )
                }
            }
            if (row.levels.size > 1) {
                SelectField(
                    label = stringResource(R.string.agents_agy_levels_default),
                    value = row.defaultLevel ?: AntigravityLevels.defaultLevelOf(row.levels),
                    options = row.levels.map { (it as AntigravityLevel?) to stringResource(levelLabel(it)) },
                    onSelect = { level -> vm.antigravity.editLevels { list -> list.map { if (it.id == row.id) it.copy(defaultLevel = level) else it } } },
                )
            }
            if (row.levels.isNotEmpty() && !AntigravityLevels.splitVerified(row.id)) {
                NoteText(stringResource(R.string.agents_agy_levels_unverified, row.id), color = CursorActionableAmber)
            }
        }
    }
    var typed by remember { mutableStateOf("") }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(Modifier.weight(1f)) {
            CodegTextField(typed, { typed = it }, stringResource(R.string.agents_agy_levels_add_placeholder), mono = true)
        }
        TextButton(
            onClick = {
                val ids = AntigravityLevels.splitTyped(typed)
                if (ids.isNotEmpty()) vm.antigravity.editLevels { list -> AntigravityLevels.rowsFor(list.map { it.id } + ids, list) }
                typed = ""
            },
            enabled = enabled && typed.isNotBlank(),
        ) { Text(stringResource(R.string.common_add), color = colors.accent) }
    }

    st.fetchedModels?.let { fetched ->
        ModelPickDialog(
            fetched = fetched,
            configured = rows.map { it.id },
            onConfirm = { picked ->
                vm.antigravity.editLevels { list -> AntigravityLevels.rowsFor(picked, list) }
                vm.antigravity.dismissFetched()
            },
            onDismiss = vm.antigravity::dismissFetched,
        )
    }
}

/** Pick from a provider's listed models; the ones configured start ticked (and stay listed). */
@Composable
private fun ModelPickDialog(fetched: List<String>, configured: List<String>, onConfirm: (List<String>) -> Unit, onDismiss: () -> Unit) {
    val colors = CodegTheme.colors
    val all = remember(fetched, configured) { (configured + fetched).distinct() }
    var picked by remember(fetched, configured) { mutableStateOf(configured.toSet()) }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = colors.bgElevated,
        title = { Text(stringResource(R.string.agents_agy_levels_pick_title), color = colors.textPrimary) },
        text = {
            if (fetched.isEmpty()) {
                Text(stringResource(R.string.agents_agy_levels_pick_empty), color = colors.textSecondary)
            } else {
                Column(Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState())) {
                    for (id in all) {
                        Row(
                            Modifier.fillMaxWidth().clickable { picked = if (id in picked) picked - id else picked + id },
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Checkbox(checked = id in picked, onCheckedChange = { picked = if (it) picked + id else picked - id })
                            Text(id, fontFamily = FontFamily.Monospace, fontSize = 12.sp, color = colors.textPrimary)
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(all.filter { it in picked }) }) { Text(stringResource(R.string.common_done), color = colors.accent) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel), color = colors.textSecondary) }
        },
    )
}

// region The system CLI card (B7)

/** A `system` agent's install: found on the server or not, and its own updater. */
@Composable
internal fun SystemAgentCard(agent: AcpAgentInfo, vm: AgentsViewModel) {
    val colors = CodegTheme.colors
    val st by vm.systemAgent.state.collectAsStateWithLifecycle()
    LaunchedEffect(agent.agentType) { vm.systemAgent.open(agent) }
    // The preflight's call when it has answered; until then a known version is the evidence.
    val found = st.systemCli?.takeIf { st.agentType == agent.agentType }?.passed ?: !agent.installedVersion.isNullOrBlank()
    FormSection(stringResource(R.string.agents_system_cli_title)) {
        if (found) {
            val version = agent.installedVersion?.takeIf { it.isNotBlank() }
            NoteText(
                if (version != null) stringResource(R.string.agents_system_cli_found, version) else stringResource(R.string.agents_system_cli_found_unknown),
                color = colors.textSecondary,
            )
            if (agent.supportsSelfUpdate) NoteText(stringResource(R.string.agents_system_cli_updatable))
        } else {
            val url = agent.installUrl?.takeIf { it.isNotBlank() }
                ?: st.systemCli?.fixes?.firstOrNull { it.kind == "open_url" }?.payload?.takeIf { it.isNotBlank() }
            if (url != null) {
                NoteText(stringResource(R.string.agents_system_cli_missing), color = CursorActionableAmber)
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    SelectionContainer(Modifier.weight(1f)) {
                        Text(url, fontFamily = FontFamily.Monospace, fontSize = 12.sp, color = colors.textSecondary)
                    }
                    CopyButton(url)
                }
            } else {
                NoteText(stringResource(R.string.agents_system_cli_missing_plain), color = CursorActionableAmber)
            }
        }
        val upgrade = st.upgrade
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            if (found && agent.supportsSelfUpdate) {
                TonalAction(stringResource(R.string.agents_system_cli_upgrade)) {
                    if (upgrade !is SystemUpgrade.Running) vm.systemAgent.upgrade(agent)
                }
            }
            TextButton(onClick = vm.systemAgent::refresh, enabled = !st.checking) {
                Text(stringResource(R.string.agents_system_cli_refresh), color = colors.accent)
            }
            if (st.checking) CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = colors.accent)
        }
        when (upgrade) {
            is SystemUpgrade.Running -> {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = colors.accent)
                    NoteText(stringResource(R.string.agents_system_cli_upgrading))
                }
                UpgradeLog(upgrade.log)
            }
            is SystemUpgrade.Done -> {
                NoteText(
                    when {
                        upgrade.alreadyLatest -> stringResource(R.string.agents_system_cli_already_latest, upgrade.version.orEmpty())
                        upgrade.version != null -> stringResource(R.string.agents_system_cli_upgraded, upgrade.version)
                        else -> stringResource(R.string.agents_system_cli_upgraded_later)
                    },
                    color = SuccessGreen,
                )
                UpgradeLog(upgrade.log)
            }
            is SystemUpgrade.Failed -> {
                NoteText(stringResource(R.string.agents_system_cli_upgrade_failed, upgrade.text()), color = colors.danger)
                UpgradeLog(upgrade.log)
            }
            null -> Unit
        }
    }
}

@Composable
private fun UpgradeLog(lines: List<String>) {
    if (lines.isEmpty()) return
    val colors = CodegTheme.colors
    Text(
        lines.takeLast(12).joinToString("\n"),
        fontFamily = FontFamily.Monospace, fontSize = 10.sp, color = colors.textTertiary,
        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(colors.bgElevated).padding(8.dp),
    )
}

// endregion

// region Shared bits of the self-contained panels

private val SuccessGreen = Color(0xFF2E9E5B)

@Composable
internal fun NoteText(text: String, color: Color = CodegTheme.colors.textTertiary) {
    Text(text, fontSize = 12.sp, color = color, lineHeight = 17.sp)
}

/** A panel whose row has not loaded: a spinner, or why it failed with a retry. */
@Composable
internal fun PanelLoading(loading: Boolean, error: Throwable?, onRetry: () -> Unit) {
    val colors = CodegTheme.colors
    if (error != null && !loading) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            NoteText(error.displayMessage(), color = colors.danger)
            TextButton(onClick = onRetry) { Text(stringResource(R.string.common_retry), color = colors.accent) }
        }
    } else {
        Box(Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) {
            CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp, color = colors.accent)
        }
    }
}

/** A self-contained panel's own save: why it waits, what went wrong, that it went through. */
@Composable
internal fun PanelSaveFooter(canSave: Boolean, saving: Boolean, paused: Boolean, saved: Boolean, error: String?, onSave: () -> Unit) {
    val colors = CodegTheme.colors
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (paused) NoteText(stringResource(R.string.agents_panel_writes_paused), color = CursorActionableAmber)
        error?.let { NoteText(it, color = colors.danger) }
        if (saved && error == null) NoteText(stringResource(R.string.agents_panel_saved), color = SuccessGreen)
        PrimaryButton(text = stringResource(R.string.common_save), onClick = onSave, enabled = canSave, loading = saving)
    }
}

@Composable
internal fun BindingConflictDialog(onOverwrite: () -> Unit, onDiscard: () -> Unit) {
    val colors = CodegTheme.colors
    AlertDialog(
        onDismissRequest = onDiscard,
        containerColor = colors.bgElevated,
        title = { Text(stringResource(R.string.agents_binding_changed_title), color = colors.textPrimary) },
        text = { Text(stringResource(R.string.agents_binding_changed_body), color = colors.textSecondary) },
        confirmButton = { TextButton(onClick = onOverwrite) { Text(stringResource(R.string.agents_binding_overwrite), color = colors.danger) } },
        dismissButton = { TextButton(onClick = onDiscard) { Text(stringResource(R.string.agents_binding_discard), color = colors.textSecondary) } },
    )
}

/** Something edited here also changed elsewhere: overwrite with what is shown, or reload. */
@Composable
internal fun ChangedElsewhereDialog(body: String, onOverwrite: () -> Unit, onReload: () -> Unit, onDismiss: () -> Unit) {
    val colors = CodegTheme.colors
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = colors.bgElevated,
        title = { Text(stringResource(R.string.agents_changed_elsewhere_title), color = colors.textPrimary) },
        text = { Text(body, color = colors.textSecondary) },
        confirmButton = { TextButton(onClick = onOverwrite) { Text(stringResource(R.string.agents_binding_overwrite), color = colors.danger) } },
        dismissButton = { TextButton(onClick = onReload) { Text(stringResource(R.string.agents_changed_elsewhere_reload), color = colors.textSecondary) } },
    )
}

@StringRes
private fun methodLabel(m: AntigravityAuthMethod): Int = when (m) {
    AntigravityAuthMethod.OAUTH_PERSONAL -> R.string.agents_agy_method_oauth_personal
    AntigravityAuthMethod.OAUTH_BUSINESS -> R.string.agents_agy_method_oauth_business
    AntigravityAuthMethod.GEMINI_API_KEY -> R.string.agents_agy_method_gemini_key
    AntigravityAuthMethod.AGENT_PLATFORM -> R.string.agents_agy_method_agent_platform
}

@StringRes
private fun methodHint(m: AntigravityAuthMethod): Int = when (m) {
    AntigravityAuthMethod.OAUTH_PERSONAL -> R.string.agents_agy_hint_oauth_personal
    AntigravityAuthMethod.OAUTH_BUSINESS -> R.string.agents_agy_hint_oauth_business
    AntigravityAuthMethod.GEMINI_API_KEY -> R.string.agents_agy_hint_gemini_key
    AntigravityAuthMethod.AGENT_PLATFORM -> R.string.agents_agy_hint_agent_platform
}

@StringRes
private fun incompleteText(i: AntigravityIncomplete): Int = when (i) {
    AntigravityIncomplete.MISSING_GEMINI_API_KEY -> R.string.agents_agy_missing_gemini_key
    AntigravityIncomplete.MISSING_AGENT_PLATFORM_CONFIG -> R.string.agents_agy_missing_platform
    AntigravityIncomplete.MISSING_ENTERPRISE_CONFIG -> R.string.agents_agy_missing_enterprise
}

@StringRes
private fun levelLabel(l: AntigravityLevel): Int = when (l) {
    AntigravityLevel.LOW -> R.string.agents_agy_level_low
    AntigravityLevel.MEDIUM -> R.string.agents_agy_level_medium
    AntigravityLevel.HIGH -> R.string.agents_agy_level_high
    AntigravityLevel.XHIGH -> R.string.agents_agy_level_xhigh
    AntigravityLevel.MAX -> R.string.agents_agy_level_max
}

// endregion
