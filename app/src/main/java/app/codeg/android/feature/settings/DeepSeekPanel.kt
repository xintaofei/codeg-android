package app.codeg.android.feature.settings

import app.codeg.android.core.data.ServerCapabilities
import app.codeg.android.core.data.ServerConnection
import app.codeg.android.core.data.ServerFeature
import app.codeg.android.core.model.AcpAgentInfo
import app.codeg.android.core.model.AgentType
import app.codeg.android.core.model.DeepSeekConfig
import app.codeg.android.core.model.DeepSeekProviderRoute
import app.codeg.android.core.model.DeepSeekProviderRoutes
import app.codeg.android.core.model.DeepSeekRouteIssue
import app.codeg.android.core.model.DeepSeekRoutes
import app.codeg.android.core.model.ProviderBinding
import app.codeg.android.core.model.ProviderBindingArgs
import app.codeg.android.core.model.ProviderSchema
import app.codeg.android.core.model.ProviderView
import app.codeg.android.core.network.CodegClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** The DeepSeek panel's form. */
data class DeepSeekForm(
    /** The endpoint and key come from a model provider's Anthropic Messages endpoint. */
    val bound: Boolean = false,
    val providerId: Int? = null,
    val apiKey: String = "",
    val baseUrl: String = "",
) {
    /** What the form says in its active mode: bound, the provider; custom, the key and endpoint. */
    fun active(): DeepSeekForm = if (bound) copy(apiKey = "", baseUrl = "") else copy(providerId = null)

    /** The key stays out of logs. */
    override fun toString(): String = "DeepSeekForm(bound=$bound, providerId=$providerId, baseUrl=$baseUrl, apiKey=<redacted>)"

    companion object {
        /**
         * What [row] says. A bound row's stored key and endpoint are the provider's copies, so
         * the typed fields start empty: they are never shown, and never carried to another
         * endpoint on an unbind — a key typed for it is.
         */
        fun of(row: AcpAgentInfo): DeepSeekForm {
            val bound = row.modelProviderId != null
            return DeepSeekForm(
                bound = bound,
                providerId = row.modelProviderId,
                apiKey = if (bound) "" else row.env[DeepSeekConfig.API_KEY].orEmpty(),
                baseUrl = if (bound) "" else row.env[DeepSeekConfig.BASE_URL].orEmpty(),
            )
        }
    }
}

/** The provider routes editor (server ≥ 0.47.0, deepseek-acp ≥ 0.10.0). */
data class DeepSeekRoutesState(
    val loading: Boolean = false,
    val loadError: Throwable? = null,
    /** What the server read; the draft's baseline. */
    val loaded: DeepSeekProviderRoutes? = null,
    val draft: List<DeepSeekProviderRoute> = emptyList(),
    val saving: Boolean = false,
    val saveError: Throwable? = null,
    /** The last save (or clear) went through. */
    val saved: Boolean = false,
    /**
     * A save found the stored routes changed since they were read: these are the newer ones,
     * shown beside the draft. Nothing is saved while it is set — the user takes the newer
     * routes ([DeepSeekPanel.takeNewerRoutes]) or, having seen them, keeps the draft over them
     * ([DeepSeekPanel.keepDraftOverNewer]); [loaded] stays the baseline the draft was made on.
     */
    val conflict: DeepSeekProviderRoutes? = null,
    /** The conflicting save was "Remove all": resolved by [DeepSeekPanel.clearOverNewer], never by
     *  saving the draft. */
    val pendingClear: Boolean = false,
) {
    val changedElsewhere: Boolean get() = conflict != null

    val issue: DeepSeekRouteIssue? get() = DeepSeekRoutes.validate(draft)

    /** The document cannot be edited from here without risking what it holds. */
    val readOnly: Boolean get() = loaded?.error != null

    val changed: Boolean get() = loaded != null && !DeepSeekRoutes.same(draft, loaded.routes)

    /** Saving is offered for unchanged routes the agent refuses too: the repair may be invisible. */
    val canSave: Boolean
        get() = loaded != null && !readOnly && conflict == null && issue == null && !saving && (changed || loaded.invalid != null)
}

data class DeepSeekPanelState(
    val session: Long = 0,
    val loading: Boolean = false,
    val loadError: Throwable? = null,
    val row: AcpAgentInfo? = null,
    val allProviders: List<ProviderView> = emptyList(),
    val providersError: Throwable? = null,
    /** Binding a provider can be edited here: server ≥ 0.50.1, providers in the endpoints shape. */
    val bindingEditable: Boolean = false,
    /** The routes editor applies: server ≥ 0.47.0 and the agent reads routes (≥ 0.10.0). */
    val routesAvailable: Boolean = false,
    val form: DeepSeekForm = DeepSeekForm(),
    val baseline: DeepSeekForm = DeepSeekForm(),
    val saving: Boolean = false,
    val saveError: Throwable? = null,
    val saved: Boolean = false,
    /** What the last save would have overwritten that changed elsewhere, asked about together:
     *  the binding, and the key and endpoint — one pair (a key is for its endpoint), written
     *  together as shown here, a blank key as blank. */
    val conflicts: Set<SaveConflict> = emptySet(),
    val routes: DeepSeekRoutesState = DeepSeekRoutesState(),
) {
    /** The agent speaks Anthropic Messages (deepseek-acp ≥ 0.10.0; through 0.9.x it sends
     *  OpenAI Chat Completions — `commands/acp.rs` `agent_env_keys`), so a provider's Anthropic
     *  Messages endpoint can be bound. An existing binding can always be cleared. */
    val agentSpeaksAnthropic: Boolean get() = DeepSeekConfig.readsProviderRoutes(row?.let(DeepSeekConfig::agentVersion))

    val bindingConflict: Boolean get() = SaveConflict.BINDING in conflicts
    val endpointConflict: Boolean get() = SaveConflict.ENDPOINT in conflicts

    val providers: List<ProviderView> get() = ProviderBinding.compatibleProviders(AgentType.DEEPSEEK, allProviders)

    val provider: ProviderView?
        get() = providers.firstOrNull { it.id == form.providerId } ?: if (form.bound) providers.firstOrNull() else null

    val providerUrl: String? get() = provider?.endpointUrl(DeepSeekConfig.PROTOCOL)

    /** The endpoint the adapter would append its path to: the provider's, or the typed one. */
    val baseUrlValid: Boolean get() = DeepSeekConfig.isValidBaseUrl(if (form.bound) providerUrl.orEmpty() else form.baseUrl)

    /** Only the active mode's fields count: a URL typed in custom mode and then left by
     *  switching back to the provider is no edit (it is not on screen, and is never saved). */
    val dirty: Boolean get() = form.active() != baseline.active()

    val bindingTouched: Boolean
        get() = form.bound != baseline.bound || (form.bound && form.providerId != baseline.providerId)

    val canSave: Boolean
        get() = row != null && !saving && dirty && baseUrlValid && when {
            form.bound && bindingTouched -> bindingEditable && provider != null && agentSpeaksAnthropic
            else -> true
        }
}

/**
 * The DeepSeek panel: its endpoint and key (env), a model provider's Anthropic Messages
 * endpoint instead (server ≥ 0.50.1), and the pi-ai provider routes (server ≥ 0.47.0 with
 * deepseek-acp ≥ 0.10.0, [ServerFeature.DEEPSEEK_ROUTES]). One server session at a time
 * ([PanelSessions]); a save re-reads the row and writes over it only what was changed here.
 */
class DeepSeekPanel(
    private val scope: CoroutineScope,
    private val capabilities: ServerCapabilities,
    clientFor: (ServerConnection) -> CodegClient,
    private val onSaved: () -> Unit = {},
    /** The agents' write lock (the enable toggle's too): a save's re-read and its full-row write
     *  never interleave with another agent write's. */
    private val writeLock: Mutex = Mutex(),
) {
    private val sessions = PanelSessions(capabilities, clientFor)
    private var open = false

    private val _state = MutableStateFlow(DeepSeekPanelState())
    val state: StateFlow<DeepSeekPanelState> = _state.asStateFlow()

    init {
        scope.launch {
            capabilities.current.collect {
                transition()
                val before = _state.value
                _state.update { st -> st.withGates() }
                val now = _state.value
                // The routes editor became available (the version was confirmed): read them.
                if (open && now.routesAvailable && !before.routesAvailable && now.routes.loaded == null) {
                    sessions.live()?.let(::loadRoutes)
                }
            }
        }
    }

    private fun DeepSeekPanelState.withGates(): DeepSeekPanelState {
        val r = row ?: return copy(bindingEditable = false, routesAvailable = false)
        return copy(
            bindingEditable = capabilities.current.value.shownAtLeast(ServerFeature.MODEL_PROVIDER_V2) &&
                detailSchema(allProviders, r) == ProviderSchema.V2,
            routesAvailable = routesAvailable(r),
        )
    }

    /** Server ≥ 0.47.0 AND an agent that reads routes — the version installed, else the
     *  registry's; one that cannot be read is taken for the pinned release, which does. */
    private fun routesAvailable(row: AcpAgentInfo): Boolean =
        capabilities.current.value.shownAtLeast(ServerFeature.DEEPSEEK_ROUTES) &&
            DeepSeekConfig.readsProviderRoutes(DeepSeekConfig.agentVersion(row))

    fun open() {
        open = true
        sessions.sync()
        _state.value = DeepSeekPanelState(session = sessions.live()?.number ?: capabilities.current.value.session)
        sessions.live()?.let(::load)
    }

    fun close() {
        open = false
    }

    private fun transition() {
        val change = sessions.sync() ?: return
        _state.value = DeepSeekPanelState(session = change.now?.number ?: capabilities.current.value.session)
        if (open) change.now?.let(::load)
    }

    private fun apply(s: PanelSession, block: (DeepSeekPanelState) -> DeepSeekPanelState): Boolean {
        if (!sessions.isLive(s)) return false
        _state.update { if (it.session == s.number) block(it) else it }
        return true
    }

    private fun load(s: PanelSession) {
        apply(s) { it.copy(loading = true, loadError = null) }
        scope.launch {
            try {
                val row = s.client.latestRow(AgentType.DEEPSEEK)
                val providers = runCatching { s.client.listModelProviders() }
                apply(s) { st ->
                    // Mid-edit the form keeps the row it opened on as its baseline (see
                    // `AntigravityPanel.load`).
                    val keep = st.dirty && st.row != null
                    val seed = if (keep) st.baseline else DeepSeekForm.of(row)
                    st.copy(
                        loading = false,
                        row = if (keep) st.row else row,
                        allProviders = providers.getOrDefault(st.allProviders),
                        providersError = providers.exceptionOrNull(),
                        baseline = seed,
                        form = if (st.dirty) st.form else seed,
                    ).withGates()
                }
                if (_state.value.routesAvailable && _state.value.routes.loaded == null) loadRoutes(s)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                apply(s) { it.copy(loading = false, loadError = e) }
            }
        }
    }

    fun edit(transform: (DeepSeekForm) -> DeepSeekForm) = _state.update {
        it.copy(form = transform(it.form), saved = false, saveError = null)
    }

    fun dismissConflict() = _state.update { it.copy(conflicts = emptySet()) }

    /** Save over every conflict the last save named — the user saw them all in one prompt. */
    fun overwriteConflicts() = save(approved = _state.value.conflicts)

    /** Drop the edits and show the row as it is now (the answer to [DeepSeekPanelState.endpointConflict]). */
    fun discardEdits() {
        val s = sessions.live() ?: return
        _state.update { it.copy(form = it.baseline, conflicts = emptySet(), saveError = null) }
        load(s)
    }

    /**
     * Save the key / endpoint / binding. See [DeepSeekConfig.envForSave] and
     * [DeepSeekConfig.boundEnv] for what reaches the env. Every conflict is asked about in one
     * prompt ([DeepSeekPanelState.conflicts]); [approved] are the ones the user agreed to
     * overwrite with what is shown, and the save goes ahead only when it covers all it finds.
     */
    fun save(approved: Set<SaveConflict> = emptySet()) {
        val s = sessions.live() ?: return
        val st = _state.value
        val opened = st.row ?: return
        if (st.session != s.number || !st.canSave) return
        val submitted = st.form
        apply(s) { it.copy(saving = true, saveError = null, saved = false, conflicts = emptySet()) }
        scope.launch {
            try {
                writeLock.withLock {
                    val latest = s.client.latestRow(AgentType.DEEPSEEK)
                    val latestBinding = ProviderBindingArgs.of(latest)
                    // A typed key or endpoint is an "unbound" intent: had the desktop bound a
                    // provider meanwhile, it would silently not apply.
                    val typedChanged = !submitted.bound && (submitted.apiKey != st.baseline.apiKey || submitted.baseUrl != st.baseline.baseUrl)
                    val touched = st.bindingTouched || typedChanged
                    val unbindsHere = touched && !submitted.bound
                    // The pair this save writes, as shown here — typed, or the blank pair an
                    // unbind shows (a bound row's stored pair is the provider's, never shown) —
                    // whenever it writes one: a typed field, an unbind, or a row still bound.
                    // Only a form that unbinds or edits the pair writes it: anything else keeps the
                    // stored pair exactly as re-read.
                    val writesPair = unbindsHere
                    // The custom pair stored now, against the one the phone's pair was based on
                    // (including a blank one): different, and this save would replace a pair the
                    // user never saw — the desktop's new key on this endpoint, or a hidden key kept.
                    val freshPair = latest.env[DeepSeekConfig.API_KEY].orEmpty() to latest.env[DeepSeekConfig.BASE_URL].orEmpty()
                    val shownPair = st.baseline.apiKey to st.baseline.baseUrl
                    val conflicts = buildSet {
                        if (touched && latestBinding != ProviderBindingArgs.of(opened)) add(SaveConflict.BINDING)
                        if (writesPair && latest.modelProviderId == null && freshPair != shownPair) add(SaveConflict.ENDPOINT)
                    }
                    if (!approved.containsAll(conflicts)) {
                        apply(s) { it.copy(saving = false, conflicts = conflicts) }
                        return@launch
                    }
                    val binding = when {
                        !touched -> latestBinding
                        unbindsHere -> ProviderBindingArgs.NONE
                        else -> {
                            val providers = ProviderBinding.compatibleProviders(AgentType.DEEPSEEK, s.client.listModelProviders())
                            val provider = providers.firstOrNull { it.id == (submitted.providerId ?: st.provider?.id) }
                                ?: throw BoundProviderGoneException()
                            val url = provider.endpointUrl(DeepSeekConfig.PROTOCOL) ?: throw BoundProviderGoneException()
                            if (!DeepSeekConfig.isValidBaseUrl(url)) throw IllegalStateException("The provider's endpoint is not a usable URL")
                            // The launch model stays the raw env's.
                            ProviderBindingArgs(provider.id, DeepSeekConfig.PROTOCOL.wire, latest.env[DeepSeekConfig.MODEL]?.trim()?.ifEmpty { null })
                        }
                    }
                    // A new binding needs an adapter that speaks Anthropic Messages (judged on the
                    // row as it is now); keeping or clearing one does not.
                    if (binding.providerId != null && binding != latestBinding &&
                        !DeepSeekConfig.readsProviderRoutes(DeepSeekConfig.agentVersion(latest))
                    ) {
                        throw DeepSeekAdapterTooOldException(DeepSeekConfig.agentVersion(latest))
                    }
                    val env = if (binding.providerId != null) {
                        DeepSeekConfig.boundEnv(latest.env, keepStored = binding.providerId == latest.modelProviderId)
                    } else {
                        DeepSeekConfig.envForSave(
                            latest.env, st.baseline.apiKey, st.baseline.baseUrl, submitted.apiKey, submitted.baseUrl,
                            // Both fields together, as shown (a blank key deletes the key): never a
                            // hidden stored key paired with a changed endpoint.
                            replaceBoth = writesPair,
                        )
                    }
                    if (binding != latestBinding) {
                        capabilities.gatedWrite(ServerFeature.MODEL_PROVIDER_V2, s.snapshot) {
                            sessions.ensureLive(s)
                            s.client.acpUpdateAgentEnv(AgentType.DEEPSEEK, latest.enabled, env, binding)
                        }
                    } else {
                        capabilities.ensureCurrent(s.snapshot)
                        sessions.ensureLive(s)
                        s.client.acpUpdateAgentEnv(AgentType.DEEPSEEK, latest.enabled, env, binding)
                    }
                }
                onSaved()
                val row = s.client.latestRow(AgentType.DEEPSEEK)
                apply(s) { now ->
                    val seed = DeepSeekForm.of(row)
                    now.copy(
                        saving = false,
                        saved = true,
                        row = row,
                        baseline = seed,
                        form = if (now.form == submitted) seed else now.form,
                    ).withGates()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                apply(s) { it.copy(saving = false, saveError = e) }
            }
        }
    }

    // region Routes

    fun reloadRoutes() {
        sessions.live()?.let(::loadRoutes)
    }

    private fun loadRoutes(s: PanelSession) {
        apply(s) { it.copy(routes = it.routes.copy(loading = true, loadError = null)) }
        scope.launch {
            try {
                val loaded = s.client.acpLoadDeepseekProviderRoutes()
                apply(s) { it.copy(routes = DeepSeekRoutesState(loaded = loaded, draft = loaded.routes)) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                apply(s) { it.copy(routes = it.routes.copy(loading = false, loadError = e)) }
            }
        }
    }

    fun editRoutes(transform: (List<DeepSeekProviderRoute>) -> List<DeepSeekProviderRoute>) = _state.update {
        it.copy(routes = it.routes.copy(draft = transform(it.routes.draft), saved = false, saveError = null))
    }

    /** Drop the draft for the newer routes a conflicting save found. */
    fun takeNewerRoutes() = _state.update { st ->
        val newer = st.routes.conflict ?: return@update st
        st.copy(routes = DeepSeekRoutesState(loaded = newer, draft = newer.routes))
    }

    /** Having seen the newer routes, remove them all anyway: one clear, approved over exactly
     *  those routes (re-read once more first). Until it goes through the conflict stays open — a
     *  failed attempt leaves nothing approved behind. */
    fun clearOverNewer() {
        val routes = _state.value.routes
        val newer = routes.conflict ?: return
        if (!routes.pendingClear) return
        runRoutesWrite(clear = true, expected = newer)
    }

    /** Having seen the newer routes, keep the draft over them: one save, approved over exactly
     *  those routes (re-read once more first); the conflict stays open until it goes through. */
    fun keepDraftOverNewer() {
        val routes = _state.value.routes
        val newer = routes.conflict ?: return
        // A conflicting "Remove all" is not a draft to save.
        if (routes.pendingClear || routes.issue != null) return
        runRoutesWrite(clear = false, expected = newer)
    }

    /** Save the draft routes — or, with [clear], remove them all. The stored routes are read
     *  again first; if they changed since this draft's baseline was read, nothing is written and
     *  the newer ones are put beside the draft ([DeepSeekRoutesState.conflict]) until the user
     *  takes them or keeps the draft over them. */
    fun saveRoutes(clear: Boolean = false) {
        val routes = _state.value.routes
        val loaded = routes.loaded ?: return
        if (routes.conflict != null) return
        if (!clear && !routes.canSave) return
        runRoutesWrite(clear, expected = loaded)
    }

    /**
     * Write the routes — the draft, or none with [clear] — only while the stored ones are still
     * [expected] (the baseline, or the newer routes a conflict showed and the user approved), and
     * only for an adapter positively identified as one that reads them (the row is re-read: it
     * may have been downgraded since the panel opened). A conflict found stays open until a write
     * goes through; a failure changes nothing that was approved.
     */
    private fun runRoutesWrite(clear: Boolean, expected: DeepSeekProviderRoutes) {
        val s = sessions.live() ?: return
        val st = _state.value
        val routes = st.routes
        if (st.session != s.number || routes.saving || routes.readOnly || !st.routesAvailable) return
        val draft = routes.draft
        apply(s) { it.copy(routes = it.routes.copy(saving = true, saveError = null, saved = false)) }
        scope.launch {
            try {
                val agent = s.client.latestRow(AgentType.DEEPSEEK)
                if (!DeepSeekConfig.positivelyReadsRoutes(DeepSeekConfig.agentVersion(agent))) {
                    throw DeepSeekRoutesAdapterException(DeepSeekConfig.agentVersion(agent))
                }
                val fresh = s.client.acpLoadDeepseekProviderRoutes()
                if (!DeepSeekRoutes.sameDocument(fresh, expected)) {
                    // The draft's baseline stays the one it was made on, so a second Save cannot
                    // go through over routes the user has not seen.
                    apply(s) { it.copy(routes = it.routes.copy(saving = false, conflict = fresh, pendingClear = clear)) }
                    return@launch
                }
                capabilities.gatedWrite(ServerFeature.DEEPSEEK_ROUTES, s.snapshot) {
                    sessions.ensureLive(s)
                    s.client.acpUpdateDeepseekProviderRoutes(if (clear) null else draft.map(DeepSeekRoutes::prune))
                }
                val after = s.client.acpLoadDeepseekProviderRoutes()
                apply(s) { it.copy(routes = DeepSeekRoutesState(loaded = after, draft = after.routes, saved = true)) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                apply(s) { it.copy(routes = it.routes.copy(saving = false, saveError = e)) }
            }
        }
    }

    // endregion
}

/** A new binding refused: deepseek-acp before 0.10.0 sends OpenAI Chat Completions, not the
 *  Anthropic Messages a bound provider's endpoint serves. Nothing was written. */
class DeepSeekAdapterTooOldException(val version: String?) :
    IllegalStateException("Binding a model provider needs deepseek-acp 0.10.0 or later (this one is ${version ?: "unknown"}).")

/** A routes write refused: the adapter is not positively identified as deepseek-acp ≥ 0.10.0,
 *  the first release that reads `llm-pi-ai` routes. Nothing was written. */
class DeepSeekRoutesAdapterException(val version: String?) :
    IllegalStateException("Provider routes need deepseek-acp 0.10.0 or later (this one is ${version ?: "unknown"}).")
