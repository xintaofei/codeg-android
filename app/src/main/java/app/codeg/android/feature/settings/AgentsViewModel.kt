package app.codeg.android.feature.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.codeg.android.core.data.Capabilities
import app.codeg.android.core.data.ServerCapabilities
import app.codeg.android.core.data.ServerEventHub
import app.codeg.android.core.data.ServerFeature
import app.codeg.android.core.data.ServerRepository
import app.codeg.android.core.model.AcpAgentInfo
import app.codeg.android.core.model.AdapterInfo
import app.codeg.android.core.model.AgentConfig
import app.codeg.android.core.model.AgentDraft
import app.codeg.android.core.model.AgentToml
import app.codeg.android.core.model.AgentType
import app.codeg.android.core.model.ClaudeAuthMode
import app.codeg.android.core.model.CodexAuthMode
import app.codeg.android.core.model.CursorAuthStatus
import app.codeg.android.core.model.CursorModelsResult
import app.codeg.android.core.model.CursorStructuredConfig
import app.codeg.android.core.model.EnvText
import app.codeg.android.core.model.FieldEdit
import app.codeg.android.core.model.GeminiAuthMode
import app.codeg.android.core.model.HermesProviderKind
import app.codeg.android.core.model.JsonConfig
import app.codeg.android.core.model.KimiAuthMode
import app.codeg.android.core.model.KimiManagedConfig
import app.codeg.android.core.model.ProviderModelsProtocol
import app.codeg.android.core.model.ProviderBinding
import app.codeg.android.core.model.ProviderBindingArgs
import app.codeg.android.core.model.ProviderSchema
import app.codeg.android.core.model.ProviderView
import app.codeg.android.core.model.PiCommandValidation
import app.codeg.android.core.model.PiConfigProjection
import app.codeg.android.core.model.TomlUnterminatedException
import app.codeg.android.core.model.UpdateKimiCodeConfigBody
import app.codeg.android.core.model.UpdatePiConfigBody
import app.codeg.android.core.model.hermesProvider
import app.codeg.android.core.network.CodegClient
import app.codeg.android.core.network.displayMessage
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject

/**
 * Drives both the agent list (enable toggle) and the per-agent detail/config
 * editor. The list screen and the detail screen obtain this same instance (it is
 * scoped to the Settings nav-route), so a save made in the detail is reflected in
 * the list without any cross-screen plumbing.
 */
@HiltViewModel
class AgentsViewModel @Inject constructor(
    private val repository: ServerRepository,
    private val capabilities: ServerCapabilities,
    hub: ServerEventHub,
) : ViewModel() {

    private val _ui = MutableStateFlow(AgentsUiState())
    val ui: StateFlow<AgentsUiState> = _ui.asStateFlow()

    /** What is known about the selected server (panels decide what to show from it). */
    val serverCapabilities: StateFlow<Capabilities> = capabilities.current

    /** Ask `/health` again (the "retry" of an unconfirmed version). */
    fun retryServerVersion() = capabilities.retry()

    /**
     * Serializes every agent *write* (enable toggle + config save) so they cannot
     * interleave — `acp_update_agent_env` replaces the whole env/provider payload,
     * so an overlapping toggle and save must not clobber each other. Mirrors the
     * iOS `opTail` serial chain.
     */
    private val opMutex = Mutex()

    /** The Antigravity panel (server ≥ 0.50.0), bound to one server session at a time. */
    val antigravity = AntigravityPanel(viewModelScope, capabilities, repository::client, onSaved = { load() }, writeLock = opMutex)

    /** Antigravity's browser-free sign-in and sign-out. */
    val antigravitySignIn = AntigravitySignIn(viewModelScope, capabilities, repository::client)

    /** The DeepSeek panel: endpoint and key, a provider binding, the provider routes. */
    val deepseek = DeepSeekPanel(viewModelScope, capabilities, repository::client, onSaved = { load() }, writeLock = opMutex)

    /** A `system` agent's install status and upgrade (its output from the global channel). */
    val systemAgent = SystemAgentStatus(
        viewModelScope, capabilities, repository::client, hub.channel(AgentInstallEvent.CHANNEL),
        onUpgraded = { load() },
    )

    /**
     * Edit the Antigravity form. A pending sign-in is abandoned (cancelled on its server) when
     * the auth method or the model source changes — the desktop's rule: the link was for the
     * method shown when it was asked for.
     */
    fun editAntigravity(transform: (AgyForm) -> AgyForm) {
        val before = antigravity.state.value.form
        antigravity.edit(transform)
        val after = antigravity.state.value.form
        if (after.values.method != before.values.method || after.bound != before.bound) antigravitySignIn.close()
    }

    /**
     * Whether the selected server takes Codex's under-development warning switch (≥ 0.49.0).
     * Below it — or while the version is unknown — the switch is not shown; the key itself
     * still round-trips in the raw config as it is. Not a gated write: the save that carries it
     * is the ordinary config save.
     */
    val codexSuppressWarningShown: StateFlow<Boolean> = capabilities.current
        .map { it.isSupported(ServerFeature.CODEX_SUPPRESS_WARNING) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, capabilities.current.value.isSupported(ServerFeature.CODEX_SUPPRESS_WARNING))

    private var client: CodegClient? = null


    /**
     * Bumped on every [openDetail]. Each async fill that targets the detail carries the
     * generation it was issued for, so a slow answer to a question the user has moved on from
     * is dropped rather than written onto whatever panel happens to be open by then.
     *
     * Only [openDetail] bumps it, because only it changes what the detail IS. Closing is the
     * screen's own local state (`SettingsScreen` drops back to the agent list), which the
     * generation does not need to model: whatever is still in flight can at worst re-fill a
     * detail nothing is rendering, and the next open supersedes it.
     */
    private var detailGeneration = 0L

    /** The in-flight adapter preflight, cancelled on the next open so a stack of panel opens
     *  can't leave a stack of `node`/`npm` probes running on the server. Correctness rides on
     *  [detailGeneration], not on this — a cancel can always lose the race. */
    private var adapterJob: Job? = null

    init { load() }

    // region List

    fun load() {
        viewModelScope.launch { reload() }
    }

    private suspend fun reload() {
        _ui.update { it.copy(loading = true, error = null) }
        try {
            val profile = repository.selectedProfile.first() ?: throw IllegalStateException("No server selected")
            val c = repository.client(profile) ?: throw IllegalStateException("Missing token")
            client = c
            val agents = c.acpListAgents().sortedBy { a -> a.sortOrder }
            _ui.update { st ->
                st.copy(
                    loading = false,
                    agents = agents,
                    error = null,
                    // Keep the open detail's agent in sync with the fresh list so a
                    // self-contained panel's gate banner (Kimi/Pi) reflects the just-saved
                    // backend state. The draft/original are untouched (no surprise reset).
                    detail = st.detail?.let { d ->
                        agents.firstOrNull { it.agentType == d.agentType }?.let { d.copy(agent = it) } ?: d
                    },
                )
            }
        } catch (e: Exception) {
            _ui.update { it.copy(loading = false, error = e.displayMessage()) }
        }
    }

    /** Instant enable/disable toggle (from the list row or the detail header). */
    fun setEnabled(agent: AcpAgentInfo, enabled: Boolean) {
        val c = client ?: return
        val wasEnabled = agent.enabled
        applyEnabled(agent.agentType, enabled) // optimistic, covers list + detail
        viewModelScope.launch {
            opMutex.withLock {
                // The env and binding go back as the server has them NOW, re-read right before
                // the write: the list may be minutes old, and a V2 server takes whatever binding
                // the write carries — a stale one would put back a model or provider changed
                // on the desktop since. Not version-gated: an older server ignores the fields.
                runCatching {
                    c.writeToggle(agent.agentType, enabled)
                }.onSuccess {
                    // Re-assert in case a concurrent reload landed the pre-toggle value.
                    applyEnabled(agent.agentType, enabled)
                }.onFailure { e ->
                    applyEnabled(agent.agentType, wasEnabled)
                    _ui.update { it.copy(error = e.displayMessage(), toggleFailure = ToggleFailure.of(agent.agentType, e.displayMessage())) }
                }
            }
        }
    }

    fun dismissToggleFailure() = _ui.update { it.copy(toggleFailure = null) }

    private fun applyEnabled(type: AgentType, enabled: Boolean) = _ui.update { state ->
        state.copy(
            agents = state.agents.map { if (it.agentType == type) it.copy(enabled = enabled) else it },
            detail = state.detail?.takeIf { it.agentType == type }?.let {
                it.copy(
                    agent = it.agent.copy(enabled = enabled),
                    draft = it.draft.copy(enabled = enabled),
                    original = it.original.copy(enabled = enabled),
                )
            } ?: state.detail,
        )
    }

    // endregion

    // region Detail

    /**
     * Open the config editor for [agentType], building a fresh draft + provider list.
     *
     * Gated on [detailGeneration], because both fetches suspend and the user can open another
     * agent meanwhile: a slow open of A would otherwise land A's row and providers on B's
     * panel.
     *
     * The publish is then WHOLESALE, deliberately. Reopening the same agent renders the cached
     * panel while this load is in flight, so anything typed in that window is lost — a real
     * (narrow) bug, filed rather than patched here. Splicing the loaded half onto the retained
     * draft was tried and reverted: [AgentDetailState] is three things at once — the editor's
     * baseline, the server snapshot that `save()` diffs raw config against, and async
     * operation state — so a spliced value mixes revisions and turns a lost keystroke into
     * wrong bytes on the wire (a raw Cursor/Grok config classified as user-edited and written
     * back wholesale, merge keys deleted because the baseline predates them, a real difference
     * reading as clean and disabling Save). One revision at a time is the only consistent
     * thing this type can hold; fixing it properly means splitting those three roles apart.
     */
    fun openDetail(agentType: AgentType) {
        val generation = ++detailGeneration
        // Whatever the previous panel was still probing is now nobody's answer.
        adapterJob?.cancel()
        adapterJob = null
        viewModelScope.launch {
            try {
                val profile = repository.selectedProfile.first() ?: throw IllegalStateException("No server selected")
                val c = client ?: repository.client(profile)?.also { client = it }
                    ?: throw IllegalStateException("Missing token")
                val listed = _ui.value.agents.firstOrNull { it.agentType == agentType }
                    ?: c.acpListAgents().firstOrNull { it.agentType == agentType }
                    ?: throw IllegalStateException("Agent not found")
                // A failed provider list is shown, not taken for "no providers": a decode failure
                // passing as an empty picker is how the V2 shape first went unnoticed.
                val providersResult = if (agentSupportsProviders(agentType)) {
                    runCatching { c.listModelProviders() }
                } else {
                    Result.success(emptyList())
                }
                if (generation != detailGeneration) return@launch
                // Re-read the row at publish time: the provider fetch above suspends, and an
                // enable toggle in that window writes the new value into the list. Publishing
                // the pre-suspend copy would visibly flip the header switch back.
                val agent = _ui.value.agents.firstOrNull { it.agentType == agentType } ?: listed
                val draft = AgentDraft.fromAgent(agent)
                val all = providersResult.getOrDefault(emptyList())
                _ui.update {
                    it.copy(
                        detail = AgentDetailState(
                            agentType, agent, draft = draft, original = draft,
                            allProviders = all,
                            providersError = providersResult.exceptionOrNull()?.displayMessage(),
                            providerSchema = detailSchema(all, agent),
                        ),
                    )
                }
                if (agent.isAcpAdapter) loadAdapterInfo(c, agentType, generation)
            } catch (e: Exception) {
                _ui.update { it.copy(error = e.displayMessage()) }
            }
        }
    }

    /**
     * Fill in the adapter explainer after the detail is already on screen. Caller checks the
     * agent is an adapter — that flag comes from the same backend table
     * `PreflightResult.adapter` is derived from, so the skipped calls are exactly the ones
     * that would have answered null.
     *
     * Deliberately not awaited by [openDetail]: preflight can spawn `node`/`npm` on the
     * server, and an explainer card is never worth holding the config editor closed for. A
     * failure is silent for the same reason — the card is context, not a control, and an error
     * banner over a panel the user opened to edit their API key would be noise.
     */
    private fun loadAdapterInfo(c: CodegClient, agentType: AgentType, generation: Long) {
        adapterJob = viewModelScope.launch {
            val adapter = try {
                c.acpPreflight(agentType).adapter
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            } ?: return@launch
            if (generation != detailGeneration) return@launch
            _ui.update { st -> st.copy(detail = st.detail?.copy(adapter = adapter) ?: st.detail) }
        }
    }

    /** Edit a structured field, then re-bake the raw config/env so they stay in lockstep. */
    fun editDraft(transform: (AgentDraft) -> AgentDraft) = updateDetail { d ->
        d.copy(draft = transform(d.draft).reapplied(d.agentType), saveError = null)
    }

    /**
     * Re-bake the current draft without changing a field. A panel whose UI shows a
     * default the saved env doesn't carry yet (Cursor's Run Everything, ON for a fresh
     * agent) calls this on open, so a save that touched nothing else still persists
     * what's displayed. `reapplied` is idempotent — a no-op for an already-baked agent.
     */
    fun rebakeDraft() = editDraft { it }

    /**
     * Flip Codex's under-development warning switch. No re-bake: the draft's config.toml is
     * not rebuilt (a rebuild re-derives the root `model` from the whole file, which a profile's
     * `model` can leak into); the save writes just that root line over the latest file.
     * Flipping back to what the file says clears the edit.
     */
    fun setCodexSuppressWarning(on: Boolean) = updateDetail { d ->
        val inFile = AgentToml.codexSuppressUnstableWarning(d.original.codexConfigTomlText)
        d.copy(draft = d.draft.copy(codexSuppressWarning = on.takeIf { it != inFile }), saveError = null)
    }

    /** Edit the raw config text (Advanced editor) verbatim — no re-bake, so it overrides the fields above. */
    fun editRawConfig(text: String) = updateDetail { d ->
        val draft = when (d.agentType) {
            AgentType.CODEX -> d.draft.copy(codexConfigTomlText = text)
            AgentType.GROK -> d.draft.copy(grokConfigTomlText = text)
            AgentType.CURSOR -> d.draft.copy(cursorCliConfigText = text)
            else -> d.draft.copy(configText = text)
        }
        d.copy(draft = draft, saveError = null)
    }

    /** Re-read the provider list after it failed to load on open. */
    fun retryProviders() {
        val c = client ?: return
        val agentType = _ui.value.detail?.agentType ?: return
        val generation = detailGeneration
        viewModelScope.launch {
            val result = runCatching { c.listModelProviders() }
            if (generation != detailGeneration) return@launch
            updateDetail { d ->
                val all = result.getOrDefault(d.allProviders)
                d.copy(
                    allProviders = all,
                    providersError = result.exceptionOrNull()?.displayMessage(),
                    providerSchema = detailSchema(all, d.agent),
                ).takeIf { d.agentType == agentType } ?: d
            }
        }
    }

    /** Pick a provider: the id and the format it would talk change; the model fields stay, so
     *  the model carries over to the new provider (the desktop's `handleModelProviderSelect`). */
    fun setModelProvider(id: Int?) = updateDetail { d ->
        val provider = d.allProviders.firstOrNull { it.id == id }
        val protocol = ProviderBinding.effectiveProtocol(d.agentType, provider, d.draft.modelProviderProtocol)?.wire
        d.copy(
            draft = d.draft.copy(modelProviderId = id, modelProviderProtocol = protocol ?: d.draft.modelProviderProtocol)
                .reapplied(d.agentType),
            saveError = null,
        )
    }

    /** The user kept their binding over the one changed elsewhere ([AgentDetailState.bindingConflict]). */
    fun overwriteBinding() {
        val onSuccess = pendingSaveSuccess ?: {}
        pendingSaveSuccess = null
        updateDetail { it.copy(bindingConflict = false) }
        save(onSuccess, overwriteBinding = true)
    }

    /** The user dropped the save rather than overwrite a binding changed elsewhere. */
    fun dismissBindingConflict() {
        pendingSaveSuccess = null
        updateDetail { it.copy(bindingConflict = false) }
    }

    /** The save waiting on [overwriteBinding]. */
    private var pendingSaveSuccess: (() -> Unit)? = null

    fun setClaudeAuthMode(mode: ClaudeAuthMode) = updateDetail { d ->
        var draft = d.draft.copy(claudeAuthMode = mode)
        draft = when (mode) {
            ClaudeAuthMode.OFFICIAL_SUBSCRIPTION -> {
                val (cfg, env) = AgentConfig.clearClaudeCredentialAliases(draft.configText, draft.envText)
                draft.copy(modelProviderId = null, apiBaseUrl = "", apiKey = "", configText = cfg, envText = env)
            }
            ClaudeAuthMode.CUSTOM -> draft.copy(modelProviderId = null)
            ClaudeAuthMode.MODEL_PROVIDER -> draft.copy(apiBaseUrl = "", apiKey = "")
        }
        d.copy(draft = draft.reapplied(AgentType.CLAUDE_CODE), saveError = null)
    }

    fun setCodexAuthMode(mode: CodexAuthMode) = updateDetail { d ->
        val draft = when (mode) {
            CodexAuthMode.MODEL_PROVIDER -> d.draft.copy(codexAuthMode = mode)
            else -> d.draft.copy(codexAuthMode = mode, modelProviderId = null)
        }
        d.copy(draft = draft.reapplied(AgentType.CODEX), saveError = null)
    }

    fun setGeminiAuthMode(mode: GeminiAuthMode) = updateDetail { d ->
        // Preserve the fields the target mode still uses; clear only the incompatible ones.
        d.copy(draft = AgentConfig.applyGeminiAuthMode(d.draft, mode).reapplied(AgentType.GEMINI), saveError = null)
    }

    fun setHermesProvider(id: String) = updateDetail { d ->
        // Restore key/url only when returning to the configured provider; else clear.
        val projected = AgentConfig.parseHermes(d.draft.configText)
        val same = id == projected.provider
        val draft = d.draft.copy(
            hermesProvider = id,
            apiKey = if (same) projected.apiKey else "",
            apiBaseUrl = if (same) projected.baseUrl else "",
        )
        d.copy(draft = draft, saveError = null)
    }

    fun save(onSuccess: () -> Unit, overwriteBinding: Boolean = false) {
        val state = _ui.value.detail ?: return
        val c = client ?: return
        if (state.missingProvider) {
            updateDetail { it.copy(saveError = state.providersError ?: "Select a model provider first.") }
            return
        }
        // Reject an unparseable config.json BEFORE any write (a merge agent would otherwise
        // diff against {} and emit a destructive delete-all). config.json applies to every
        // non-Hermes agent — Codex included (its TOML is validated separately on save).
        val parseError = JsonConfig.parse(state.draft.configText).error
        if (state.agentType != AgentType.HERMES && parseError != null) {
            updateDetail { it.copy(saveError = parseError) }
            return
        }
        updateDetail { it.copy(saving = true, saveError = null) }
        viewModelScope.launch {
            try {
                opMutex.withLock {
                    if (state.agentType == AgentType.HERMES) {
                        val body = hermesBody(state.draft)
                        c.acpUpdateHermesConfig(body.provider, body.model, body.apiKey, body.baseUrl)
                    } else {
                        when (saveDetail(c, state, overwriteBinding, ::makeConfigBody)) {
                            DetailSaveOutcome.SAVED -> Unit
                            DetailSaveOutcome.BINDING_CONFLICT -> {
                                pendingSaveSuccess = onSuccess
                                updateDetail { it.copy(saving = false, bindingConflict = true) }
                                return@withLock
                            }
                        }
                    }
                    reload()
                }
                if (_ui.value.detail?.bindingConflict == true) return@launch
                updateDetail { it.copy(saving = false) }
                onSuccess()
            } catch (e: Exception) {
                updateDetail { it.copy(saving = false, saveError = e.displayMessage()) }
            }
        }
    }

    // region Kimi Code (self-contained panel — dedicated backend + own save)

    /**
     * Kimi Code's dedicated save (apikey/login/raw). Serialized on [opMutex] like the
     * other agent writes, then reloads so the gate-status banner + `configJson`
     * projection reflect the fresh backend state. Suspends on the caller's scope
     * (the panel) and throws on failure — the panel surfaces the banner.
     */
    suspend fun saveKimiCodeConfig(body: UpdateKimiCodeConfigBody) {
        val c = client ?: throw IllegalStateException("Not connected")
        opMutex.withLock {
            // An `apikey` save rebuilds the managed model block, so it has to carry the
            // reasoning declaration this panel cannot edit (see [kimiBodyForSave]). Re-read
            // it from the LIVE projection here rather than from the panel's snapshot: the
            // window in which a change made elsewhere gets reverted shrinks from "however
            // long this screen has been open" to one round-trip. Read BEFORE any write, so
            // a read failure aborts with nothing persisted instead of wiping the
            // declaration — same rule as the Grok save above.
            val payload = if (body.mode == KimiAuthMode.APIKEY.wire) {
                val fresh = c.acpListAgents().firstOrNull { it.agentType == AgentType.KIMI_CODE }
                kimiBodyForSave(body, fresh?.configJson)
            } else {
                body
            }
            c.acpUpdateKimiCodeConfig(payload)
            reload()
        }
    }

    /** List a Kimi interface's provider models (also validates the key). Not serialized — a read. */
    suspend fun fetchKimiModels(protocol: ProviderModelsProtocol, baseUrl: String, apiKey: String): List<String> {
        val c = client ?: throw IllegalStateException("Not connected")
        return c.listProviderModels(protocol, baseUrl, apiKey).models.map { it.id }
    }

    // endregion

    // region Pi (self-contained panel — native config + runtime env + trust)

    /**
     * Persist Pi's runtime / workspace-trust env (via `acp_update_agent_env`, like the
     * enable toggle). Serialized on [opMutex] and reloads so the open detail's agent
     * (which the panel re-reads) reflects the fresh env.
     */
    suspend fun updatePiEnv(agent: AcpAgentInfo, env: Map<String, String>) {
        val c = client ?: throw IllegalStateException("Not connected")
        opMutex.withLock {
            // The enabled flag and binding as they are now, not as this panel last saw them.
            val latest = c.latestRow(agent.agentType)
            c.acpUpdateAgentEnv(agent.agentType, latest.enabled, env, ProviderBindingArgs.of(latest))
            reload()
        }
    }

    /** Read pi's native config projection (defaults + linked/custom providers). */
    suspend fun loadPiConfig(): PiConfigProjection {
        val c = client ?: throw IllegalStateException("Not connected")
        return c.acpLoadPiConfig()
    }

    /**
     * Save pi's native credentials/model (~/.pi/agent/{settings,auth,models}.json).
     * Not serialized on [opMutex] — it touches pi's own files, not the agent env/config.
     */
    suspend fun savePiConfig(body: UpdatePiConfigBody) {
        val c = client ?: throw IllegalStateException("Not connected")
        c.acpUpdatePiConfig(body)
    }

    /** Validate a BYO-pi command/binary path (also used to detect the global `pi`). */
    suspend fun validatePiCommand(command: String): PiCommandValidation {
        val c = client ?: throw IllegalStateException("Not connected")
        return c.acpValidatePiCommand(command)
    }

    /** Install / uninstall the global `pi` binary pi-acp spawns (long-running). */
    suspend fun installPiBinary() {
        val c = client ?: throw IllegalStateException("Not connected")
        c.acpInstallPiBinary(java.util.UUID.randomUUID().toString())
    }

    suspend fun uninstallPiBinary() {
        val c = client ?: throw IllegalStateException("Not connected")
        c.acpUninstallPiBinary(java.util.UUID.randomUUID().toString())
    }

    // endregion

    // region Cursor probes (reads — NOT serialized on [opMutex])

    /**
     * Probe `cursor-agent status` for the panel's account card. [apiKey] is the key
     * currently on screen (empty ⇒ test the browser login), so the card reflects what
     * the user is editing rather than what was last saved.
     */
    suspend fun cursorAuthStatus(apiKey: String): CursorAuthStatus {
        val c = client ?: throw IllegalStateException("Not connected")
        return c.acpCursorAuthStatus(apiKey)
    }

    /** Probe `cursor-agent models` for the panel's model picker. */
    suspend fun cursorListModels(apiKey: String): CursorModelsResult {
        val c = client ?: throw IllegalStateException("Not connected")
        return c.acpCursorListModels(apiKey)
    }

    // endregion

    private fun updateDetail(block: (AgentDetailState) -> AgentDetailState) =
        _ui.update { it.copy(detail = it.detail?.let(block)) }

    private fun agentSupportsProviders(agent: AgentType): Boolean =
        agent == AgentType.CLAUDE_CODE || agent == AgentType.CODEX || agent == AgentType.GEMINI


    private data class HermesBody(val provider: String, val model: String?, val apiKey: FieldEdit, val baseUrl: FieldEdit)

    private fun hermesBody(d: AgentDraft): HermesBody {
        val opt = hermesProvider(d.hermesProvider)
        val apiKey = if (opt?.kind == HermesProviderKind.API_KEY && d.apiKey.trim().isNotEmpty()) {
            FieldEdit.Set(d.apiKey)
        } else {
            // Explicit clear → the backend keeps the stored ~/.hermes/.env secret.
            FieldEdit.Clear
        }
        val baseUrl = if (opt?.needsBaseUrl == true) FieldEdit.Set(d.apiBaseUrl) else FieldEdit.Clear
        return HermesBody(d.hermesProvider, d.model, apiKey, baseUrl)
    }

    // endregion
}

/** Port of iOS `makeConfigBody` — per-agent native-file payload for `acp_update_agent_config`. */
internal fun makeConfigBody(agentType: AgentType, draft: AgentDraft, original: AcpAgentInfo): ConfigPayload =
    when (agentType) {
        AgentType.CODEX -> ConfigPayload(
            configJson = JsonConfig.normalize(draft.configText).takeIf { it.isNotEmpty() },
            opencodeAuthJson = null,
            codexAuthJson = draft.codexAuthJsonText,
            // As the panel has it: `disable_response_storage` is neither added nor overwritten
            // (codex removed it; the desktop keeps its absence or value).
            codexConfigToml = draft.codexConfigTomlText,
        )
        AgentType.OPEN_CODE -> {
            val normalized = JsonConfig.normalize(AgentConfig.ensureOpenCodeProviderNpm(draft.configText))
            ConfigPayload(
                configJson = normalized.ifEmpty { "{}" },
                // Empty auth → "{}" so cleared provider secrets are actually removed.
                opencodeAuthJson = draft.openCodeAuthJsonText.ifEmpty { "{}" },
                codexAuthJson = null,
                codexConfigToml = null,
            )
        }
        // Cursor has no config.json. Normally only the structured patch goes and the
        // backend merges it onto the FRESH on-disk cli-config.json, so a concurrent
        // edit from the Cursor CLI's own `/config` UI survives. Once the user edited
        // the raw file under Advanced, that text is sent instead and the patch is
        // suppressed — see [cursorStructuredForSave].
        AgentType.CURSOR -> ConfigPayload(
            configJson = null,
            opencodeAuthJson = null,
            codexAuthJson = null,
            codexConfigToml = null,
            cursorCliConfigJson = cursorCliConfigForSave(draft, original),
            cursorStructured = cursorStructuredForSave(draft, original),
        )
        // Grok is handled separately in save() via grokConfigTomlForSave() (it needs a
        // fresh re-read of the live config.toml as the patch base), so it never
        // reaches makeConfigBody. The else-branch below would mis-handle it.
        else -> {
            var configForPersist = JsonConfig.normalize(draft.configText)
            if (AgentConfig.usesMerge(agentType)) {
                val originalConfig = original.configJson?.let { JsonConfig.parse(it).config } ?: emptyMap()
                if (originalConfig.isNotEmpty()) {
                    val current = JsonConfig.parse(draft.configText).config
                    configForPersist = JsonConfig.serialize(JsonConfig.markRemovedKeysNull(originalConfig, current))
                }
            }
            ConfigPayload(configForPersist.takeIf { it.isNotEmpty() }, null, null, null)
        }
    }

/**
 * Codex's config.toml for a detail save, with the warning switch ([AgentDraft.codexSuppressWarning]).
 *
 * A save that changes nothing but the switch patches that one root line over the server's
 * LATEST file ([latest]) — every other line as it is now, a desktop edit since the panel opened
 * included. Any other edit sends the panel's rebuilt text as before ([built]), with the
 * switch's line patched over it.
 */
internal fun codexTomlForSave(state: AgentDetailState, latest: AcpAgentInfo, built: String?): String? {
    val warning = state.draft.codexSuppressWarning
    val warningOnly = warning != null && state.draft.copy(codexSuppressWarning = null) == state.original
    // The switch is a structured edit: on a file with a value left open at its end it would run
    // through to the end of the file, so it is refused until the raw editor closes the value.
    if (warning != null && AgentToml.hasUnterminatedValue(if (warningOnly) latest.codexConfigToml ?: "" else built ?: "")) {
        throw TomlUnterminatedException()
    }
    if (warningOnly) {
        // Only the switch's line: nothing else is added or changed — not even
        // `disable_response_storage`, which codex no longer has and whose absence or value the
        // desktop keeps as it is.
        return AgentToml.patchRootBoolLine(latest.codexConfigToml ?: "", AgentToml.CODEX_SUPPRESS_UNSTABLE_WARNING_KEY, if (warning == true) true else null)
    }
    if (warning == null || built == null) return built
    return AgentToml.patchRootBoolLine(built, AgentToml.CODEX_SUPPRESS_UNSTABLE_WARNING_KEY, if (warning) true else null)
}

/** The native-file payload of `acp_update_agent_config` for a detail save. */
internal data class ConfigPayload(
    val configJson: String?,
    val opencodeAuthJson: String?,
    val codexAuthJson: String?,
    val codexConfigToml: String?,
    val grokConfigToml: String? = null,
    val cursorCliConfigJson: String? = null,
    val cursorStructured: CursorStructuredConfig? = null,
)

internal enum class DetailSaveOutcome { SAVED, BINDING_CONFLICT }

/** A bound save could not tell which model the server will bind with (its provider is gone
 *  or the list did not say): nothing was written. */
class BindingUnresolvedException(message: String) : IllegalStateException(message)

/**
 * A detail save's writes for every agent but Hermes: `acp_update_agent_env`, then
 * `acp_update_agent_config`, both from ONE final binding (sync plan §3.6).
 *
 * Everything that decides them is read BEFORE either write, so a read failure aborts with
 * nothing persisted: the row as it is now (its binding may have changed on the desktop since
 * the panel opened, its enabled flag, Grok's live config.toml) and — whenever a binding is
 * involved — the provider list, fresh. The final binding is resolved against its provider
 * row there: its shape says where the model the server binds with comes from (V2: the
 * binding; V1: that row's `model`), and when the row is not there the save stops rather than
 * write model keys from nothing.
 */
internal suspend fun saveDetail(
    c: CodegClient,
    state: AgentDetailState,
    overwriteBinding: Boolean,
    configFor: (AgentType, AgentDraft, AcpAgentInfo) -> ConfigPayload,
): DetailSaveOutcome {
    val type = state.agentType
    val latest = c.latestRow(type)
    val involvesBinding = latest.modelProviderId != null || state.agent.modelProviderId != null ||
        state.draft.modelProviderId != null
    val providers = if (involvesBinding) c.listModelProviders() else state.allProviders
    val schema = detailSchema(providers, latest) ?: state.providerSchema
    val decision = decideBinding(
        opened = ProviderBindingArgs.of(state.agent),
        latest = ProviderBindingArgs.of(latest),
        original = draftBinding(type, state.original, providers, schema),
        draft = draftBinding(type, state.draft, providers, schema),
        overwrite = overwriteBinding,
    )
    val binding = when (decision) {
        is BindingDecision.Write -> decision.binding
        BindingDecision.Conflict -> return DetailSaveOutcome.BINDING_CONFLICT
    }
    // The model the server binds with, and so the model keys both writes carry — never the
    // draft's, which holds what was there when the panel opened.
    val modelValue = binding.providerId?.let { id ->
        val row = providers.firstOrNull { it.id == id }
            ?: throw BindingUnresolvedException("Model provider $id is not on the server's list; reopen this agent and try again.")
        boundModelValue(binding, row.schema, providers)
    }
    // Enforce the linked-provider scrub at SAVE time too — for the binding actually written,
    // which may be the desktop's rather than the draft's.
    val payload = if (binding.providerId != null) {
        state.draft.copy(modelProviderId = binding.providerId).reapplied(type)
    } else {
        state.draft
    }
    // A structured Grok save patches the LIVE config.toml (never the possibly-stale panel
    // snapshot). `""` (no config file yet) is a valid empty base, distinct from `null` = "not Grok".
    val grokFreshToml = if (type == AgentType.GROK) latest.grokConfigToml ?: "" else null
    val envMap = EnvText.parse(payload.envText).let {
        if (binding.providerId != null) envWithBindingModel(it, type, modelValue) else it
    }
    // Every payload is built — and so checked (an unterminated config.toml refuses here) — BEFORE
    // the first write: a refusal after the env write would leave half a save behind.
    val cfg = if (grokFreshToml != null) {
        ConfigPayload(null, null, null, null, grokConfigTomlForSave(payload, state.agent, grokFreshToml))
    } else {
        configFor(type, payload, state.agent).let {
            if (binding.providerId == null) it
            else it.copy(configJson = configWithBindingModel(it.configJson, type, modelValue))
        }.let { if (type == AgentType.CODEX) it.copy(codexConfigToml = codexTomlForSave(state, latest, it.codexConfigToml)) else it }
    }
    c.acpUpdateAgentEnv(type, latest.enabled, envMap, binding)
    try {
        c.acpUpdateAgentConfig(
            type, cfg.configJson, cfg.opencodeAuthJson, cfg.codexAuthJson,
            cfg.codexConfigToml, cfg.grokConfigToml,
            cfg.cursorCliConfigJson, cfg.cursorStructured,
        )
    } catch (e: Exception) {
        // The two writes are not one transaction. For an agent whose env and native config
        // are two halves of ONE permission decision, a half-applied save is worse than a
        // failed one: Cursor's "Run Everything" rides the env while its deny rules live in
        // cli-config.json, so a rejected config write would otherwise leave commands
        // auto-approved with the new rules never applied. Put the env back exactly as it was
        // (with the binding as it is now, the row re-read again), then report the failure.
        if (type == AgentType.CURSOR) {
            runCatching {
                val now = c.latestRow(type)
                c.acpUpdateAgentEnv(type, now.enabled, state.agent.env, ProviderBindingArgs.of(now))
            }
        }
        throw e
    }
    return DetailSaveOutcome.SAVED
}

/**
 * The Kimi save body to actually send, with the reasoning declaration carried over
 * from [freshConfigJson] (the live `acp_list_agents` projection re-read at save time).
 *
 * An `apikey` save makes the backend REBUILD the whole managed model block, and it
 * reads an absent `reasoningEnabled` as "off" — so a body without these four fields
 * deletes `capabilities` / `support_efforts` / `default_effort` from config.toml,
 * silently taking the composer's Thinking picker away. This panel has no reasoning
 * editor, so it must hand back exactly what is already there.
 *
 * What survives is the declaration *as the backend models it*: the backend re-derives
 * the base capabilities (`image_in` / `video_in` / `tool_use`) that ride alongside a
 * thinking capability, so a hand-written `capabilities` array with a different set is
 * normalized rather than preserved. That is the same contract the desktop panel has —
 * there is no wire field for an arbitrary capability list.
 *
 * `login` (clears the block) and `raw` (writes verbatim toml) never rebuild from a
 * spec, so they are passed through untouched. Extracted for unit testing.
 */
internal fun kimiBodyForSave(
    body: UpdateKimiCodeConfigBody,
    freshConfigJson: String?,
): UpdateKimiCodeConfigBody {
    if (body.mode != KimiAuthMode.APIKEY.wire) return body
    val onDisk = KimiManagedConfig.parse(freshConfigJson)
    return body.copy(
        reasoningEnabled = onDisk.reasoningEnabled,
        alwaysThinking = onDisk.alwaysThinking,
        supportEfforts = onDisk.supportEfforts,
        defaultEffort = onDisk.defaultEffort,
    )
}

/**
 * The `grok_config_toml` to persist for a Grok save (null ⇒ leave config.toml
 * untouched). We patch the two controls into the FULL toml and send it verbatim —
 * never `grokStructured` — so the server preserves the web-only custom-model /
 * `[session]` keys it would otherwise treat as "delete". [snapshot] is the
 * panel-open agent (detects whether the USER changed a control); [freshToml] is the
 * live on-disk config re-read at save time (the patch base, so edits made elsewhere
 * since the panel opened survive). An Advanced raw edit wins verbatim; an API-key-only
 * save returns null (no config write). Extracted for unit testing.
 */
internal fun grokConfigTomlForSave(draft: AgentDraft, snapshot: AcpAgentInfo, freshToml: String): String? {
    if (draft.grokConfigTomlText != (snapshot.grokConfigToml ?: "")) return draft.grokConfigTomlText
    val pmChanged = draft.grokPermissionMode != (snapshot.grokSettings?.permissionMode ?: "")
    val reChanged = draft.grokReasoningEffort != (snapshot.grokSettings?.defaultReasoningEffort ?: "")
    return if (pmChanged || reChanged) {
        // A structured edit over a file with a value left open at its end would run through to
        // its end (the writers refuse it): say so rather than report a save that wrote nothing.
        if (AgentToml.hasUnterminatedValue(freshToml)) throw TomlUnterminatedException()
        AgentToml.patchGrok(freshToml, draft.grokPermissionMode, draft.grokReasoningEffort)
    } else {
        null
    }
}

/**
 * Agents whose Advanced editor holds a NATIVE config file (TOML / cli-config.json)
 * rather than the shared `config.json`, so a `configText` JSON parse must not gate
 * their save — those drafts keep `configText` untouched.
 */
private val nativeRawConfigAgents = setOf(AgentType.CODEX, AgentType.GROK, AgentType.CURSOR)

/**
 * The `cursor_cli_config_json` to persist (null ⇒ don't touch the raw file). Sent ONLY
 * when the user edited it under Advanced — otherwise the backend merges
 * [cursorStructuredForSave] onto the FRESH on-disk cli-config.json instead of a panel
 * snapshot the Cursor CLI's own `/config` UI may have moved past. Extracted for testing.
 */
internal fun cursorCliConfigForSave(draft: AgentDraft, original: AcpAgentInfo): String? =
    draft.cursorCliConfigText.takeIf { it != (original.cursorCliConfigJson ?: "") }

/**
 * Cursor's structured controls (null ⇒ send no patch). Unlike Grok's payload an absent
 * field here means "leave that key alone" server-side, so this is a safe patch: `""`
 * sandbox means "leave sandbox.mode alone", while the rule lists are replaced
 * wholesale, so an emptied list is sent as `[]` — a real "no rules", not an omission.
 * Blank rows (an "add rule" the user never filled in) are dropped.
 *
 * Suppressed entirely once the user edited the raw cli-config.json: the server applies
 * the patch ON TOP of the raw text it was sent, so the form's values — seeded from the
 * file BEFORE the edit — would overwrite hand-edited sandbox/rule keys. An Advanced
 * edit wins verbatim, the same precedence [grokConfigTomlForSave] gives Grok's raw
 * TOML. (The web avoids the conflict by having two separate save buttons; this panel,
 * like iOS, has one.) Extracted for testing.
 */
internal fun cursorStructuredForSave(draft: AgentDraft, original: AcpAgentInfo): CursorStructuredConfig? {
    if (cursorCliConfigForSave(draft, original) != null) return null
    return CursorStructuredConfig(
        sandboxMode = draft.cursorSandboxMode.ifEmpty { null },
        permissionsAllow = draft.cursorAllowRules.map { it.trim() }.filter { it.isNotEmpty() },
        permissionsDeny = draft.cursorDenyRules.map { it.trim() }.filter { it.isNotEmpty() },
    )
}

data class AgentsUiState(
    val agents: List<AcpAgentInfo> = emptyList(),
    val loading: Boolean = false,
    val error: String? = null,
    val detail: AgentDetailState? = null,
    /** The last enable toggle that failed, shown over the list. */
    val toggleFailure: ToggleFailure? = null,
)

/**
 * An enable toggle the server refused. [staleBinding]: it refused the binding the row stores — a
 * format its provider no longer serves (U4). The toggle does not retry with another format
 * (that could switch Antigravity's silently); the user re-saves from the agent's page, which
 * shows the format the binding would talk now.
 */
data class ToggleFailure(val agent: AgentType, val message: String, val staleBinding: Boolean) {
    companion object {
        /** The server's words for a stored format it cannot use (`acp_update_agent_env`). */
        private val STALE = Regex("""model provider \d+ has no \S+ endpoint|cannot talk \S+ to model provider \d+""")

        fun of(agent: AgentType, message: String) = ToggleFailure(agent, message, STALE.containsMatchIn(message))
    }
}

data class AgentDetailState(
    val agentType: AgentType,
    val agent: AcpAgentInfo,
    val draft: AgentDraft,
    val original: AgentDraft,
    /** Every provider the server listed (both shapes as [ProviderView]); the picker offers
     *  [providers]. */
    val allProviders: List<ProviderView> = emptyList(),
    /** The provider list could not be read: shown with a retry, never taken for "none". */
    val providersError: String? = null,
    /** The shape [allProviders] came in (or the row's), null when unknown. */
    val providerSchema: ProviderSchema? = null,
    /** A save found the binding changed both here and elsewhere: ask before overwriting. */
    val bindingConflict: Boolean = false,
    /** The adapter-vs-vendor-CLI split, for the two agents codeg launches through an ACP
     *  adapter. Null for every other agent, and until the preflight behind it resolves. */
    val adapter: AdapterInfo? = null,
    val saving: Boolean = false,
    val saveError: String? = null,
) {
    val dirty: Boolean get() = draft != original
    /** The providers this agent can bind: by the formats they serve (V1: its agent type). */
    val providers: List<ProviderView> get() = ProviderBinding.compatibleProviders(agentType, allProviders)
    /** Bound to a provider that (no longer) serves a format this agent talks. */
    val providerUnusable: Boolean
        get() = draft.modelProviderId != null && providersError == null && provider == null
    val missingProvider: Boolean
        get() = AgentConfig.missingModelProvider(agentType, draft) || providerUnusable ||
            // A binding is written from the provider list; one that did not load cannot say it.
            (draft.modelProviderId != null && providersError != null)
    /** A self-hosted CodeBuddy whose Base URL isn't a valid http(s) URL blocks save. */
    val missingCodeBuddyBaseUrl: Boolean get() = AgentConfig.missingCodeBuddyBaseUrl(agentType, draft)
    /** Cursor in API-key mode with no key blocks save (it would write a credential-less mode). */
    val missingCursorApiKey: Boolean get() = AgentConfig.missingCursorApiKey(agentType, draft)
    val canSave: Boolean
        get() = dirty && !saving && !missingProvider && !missingCodeBuddyBaseUrl && !missingCursorApiKey
    val configError: String?
        get() = if (agentType in nativeRawConfigAgents) null
        else JsonConfig.parse(draft.configText).error
    val provider: ProviderView? get() = providers.firstOrNull { it.id == draft.modelProviderId }
    /** The bound V2 provider's model ids, offered under the binding's model fields (the
     *  desktop's "the models this provider serves, offered as suggestions"). */
    val modelSuggestions: List<String>
        get() = provider?.takeIf { it.schema == ProviderSchema.V2 }?.models?.map { it.id }?.filter { it.isNotBlank() }.orEmpty()
}
