package app.codeg.android.feature.settings

import app.codeg.android.core.data.ServerCapabilities
import app.codeg.android.core.data.ServerConnection
import app.codeg.android.core.data.ServerFeature
import app.codeg.android.core.model.AcpAgentInfo
import app.codeg.android.core.model.AgentType
import app.codeg.android.core.model.AntigravityAuthMethod
import app.codeg.android.core.model.AntigravityConfig
import app.codeg.android.core.model.AntigravityEnv
import app.codeg.android.core.model.AntigravityFormValues
import app.codeg.android.core.model.AntigravityGateway
import app.codeg.android.core.model.AntigravityIncomplete
import app.codeg.android.core.model.AntigravityLevels
import app.codeg.android.core.model.AntigravityLoginOutcome
import app.codeg.android.core.model.AntigravityModelLevels
import app.codeg.android.core.model.LevelRows
import app.codeg.android.core.model.ProviderBinding
import app.codeg.android.core.model.ProviderBindingArgs
import app.codeg.android.core.model.ProviderModelsKeySource
import app.codeg.android.core.model.ProviderProtocol
import app.codeg.android.core.model.ProviderSchema
import app.codeg.android.core.model.ProviderView
import app.codeg.android.core.network.CodegClient
import app.codeg.android.core.network.displayMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** The Antigravity panel's form: the Google side ([values]) and the model source. */
data class AgyForm(
    val values: AntigravityFormValues = AntigravityFormValues(),
    /** Models from a model provider rather than Google. */
    val bound: Boolean = false,
    val providerId: Int? = null,
    /** The format picked (null: the agent's preferred one the provider serves). */
    val protocolChoice: String? = null,
    /** Level rows edited here, for one provider; null: derived from the binding / provider. */
    val levels: LevelRows? = null,
) {
    companion object {
        fun of(row: AcpAgentInfo): AgyForm = AgyForm(
            values = AntigravityFormValues.of(row.env),
            bound = row.modelProviderId != null,
            providerId = row.modelProviderId,
            protocolChoice = row.modelProviderProtocol,
        )
    }
}

/** Everything the Antigravity panel shows, for one server session. */
data class AgyPanelState(
    val session: Long = 0,
    val loading: Boolean = false,
    val loadError: Throwable? = null,
    /** The row the form was seeded from (and a save's "opened" binding). */
    val row: AcpAgentInfo? = null,
    /** Every provider the server listed, and the ones Antigravity can bind. */
    val allProviders: List<ProviderView> = emptyList(),
    val providersError: Throwable? = null,
    /** Whether binding a provider (and its levels) can be edited here: server ≥ 0.50.1 with the
     *  providers in the endpoints shape. */
    val bindingEditable: Boolean = false,
    val form: AgyForm = AgyForm(),
    val baseline: AgyForm = AgyForm(),
    val saving: Boolean = false,
    val saveError: Throwable? = null,
    /** The last save went through (cleared by the next edit). */
    val saved: Boolean = false,
    /** What the last save would have overwritten that changed elsewhere: asked about together
     *  — the binding, and the Google method or credentials (a key rotated here while the
     *  desktop switched the method). */
    val conflicts: Set<SaveConflict> = emptySet(),
    val fetchingModels: Boolean = false,
    /** A model list fetched from the bound provider, for the levels editor's picker. */
    val fetchedModels: List<String>? = null,
    val fetchError: Throwable? = null,
) {
    val bindingConflict: Boolean get() = SaveConflict.BINDING in conflicts
    val googleConflict: Boolean get() = SaveConflict.GOOGLE in conflicts

    val providers: List<ProviderView> get() = ProviderBinding.compatibleProviders(AgentType.ANTIGRAVITY, allProviders)

    /** The provider shown: the one picked, else (bound) the first. */
    val provider: ProviderView?
        get() = providers.firstOrNull { it.id == form.providerId } ?: if (form.bound) providers.firstOrNull() else null

    /** The format the binding would talk: the one picked while the provider serves it, else
     *  OpenAI Chat before Gemini. */
    val protocol: ProviderProtocol? get() = ProviderBinding.effectiveProtocol(AgentType.ANTIGRAVITY, provider, form.protocolChoice)

    /** The formats the provider serves that Antigravity talks; a choice only when there are two. */
    val protocols: List<ProviderProtocol> get() = provider?.let { ProviderBinding.sharedProtocols(AgentType.ANTIGRAVITY, it) }.orEmpty()

    val providerUrl: String? get() = provider?.endpointUrl(protocol)

    /** The level rows shown: the ones edited for this provider, else the binding's / provider's. */
    val levelRows: LevelRows
        get() = form.levels?.takeIf { it.providerId == provider?.id }
            ?: AntigravityLevels.rowsForProvider(row?.modelProviderId, row?.modelProviderModel, provider)

    val dirty: Boolean get() = form != baseline || staleFormat

    /** The form's Google settings are incomplete — shown, and blocking a save that changes them. */
    val incomplete: AntigravityIncomplete? get() = AntigravityConfig.incompleteReason(form.values)

    /**
     * Why the personal sign-in cannot start now, as the desktop judges it: it uses the STORED
     * env, so the method shown must be the stored one. Null when it can.
     */
    val signInNeedsSave: Boolean
        get() = row?.let { form.values.method != AntigravityConfig.inferMethod(it.env) } ?: true

    /** The model source / binding part of the form changed here (picking the source sets the
     *  provider explicitly, so the raw fields say it). */
    val bindingTouched: Boolean
        get() = form.bound != baseline.bound ||
            (form.bound && (form.providerId != baseline.providerId || form.protocolChoice != baseline.protocolChoice || form.levels != baseline.levels)) ||
            staleFormat

    /** The stored format is one the provider no longer serves (U4: the list's toggle then
     *  fails): the panel shows the one it would talk now, and a save writes that. */
    val staleFormat: Boolean
        get() = form.bound && baseline.bound && bindingEditable && provider != null && protocol != null &&
            protocol?.wire != baseline.protocolChoice

    val canSave: Boolean
        get() = row != null && !saving && dirty && when {
            // A binding changed here is written from the provider shown, in a format it serves.
            form.bound && bindingTouched -> bindingEditable && provider != null && protocol != null
            // The stored binding goes back as it is; only the switches can have changed.
            form.bound -> true
            // A Google block that is written — or brought back into force by an unbind — is
            // checked; an untouched one under an unchanged source is the stored row's.
            else -> (!form.values.googleDiffers(baseline.values) && !baseline.bound) || incomplete == null
        }
}

/** A save would put Google settings in force that cannot start a session (the rows as they are
 *  now, with this panel's edits). Nothing was written. */
class AgyIncompleteException(val reason: AntigravityIncomplete) :
    IllegalStateException("The Google settings this save would use are incomplete: $reason")

/** A bound save could not tell which provider it binds (it left the server's list). */
class BoundProviderGoneException : IllegalStateException("The model provider is no longer on the server's list; pick it again.")

/**
 * The Antigravity panel (server ≥ 0.50.0, [ServerFeature.ANTIGRAVITY_PANEL]): the auth
 * method and its credentials, Turbo, the terminal sandbox, telemetry, and — server ≥ 0.50.1
 * ([ServerFeature.ANTIGRAVITY_PROVIDER_BINDING]) — a model provider's OpenAI Chat or Gemini
 * endpoint with per-model reasoning levels.
 *
 * Owned by one server session at a time ([PanelSessions]): the row, providers and form are
 * that session's; a new session clears them and reads again. A save re-reads the row first
 * and writes over it ONLY what was changed here ([AntigravityConfig.envForSave]), with the
 * binding as it is now unless the binding was changed here — and asks first when it was also
 * changed elsewhere ([AgyPanelState.bindingConflict]).
 */
class AntigravityPanel(
    private val scope: CoroutineScope,
    private val capabilities: ServerCapabilities,
    clientFor: (ServerConnection) -> CodegClient,
    /** A save went through: the agents list should be read again. */
    private val onSaved: () -> Unit = {},
    /** The agents' write lock (the enable toggle's too): a save's re-read and its full-row write
     *  never interleave with another agent write's. */
    private val writeLock: Mutex = Mutex(),
) {
    private val sessions = PanelSessions(capabilities, clientFor)
    private var open = false

    private val _state = MutableStateFlow(AgyPanelState())
    val state: StateFlow<AgyPanelState> = _state.asStateFlow()

    init {
        scope.launch {
            capabilities.current.collect {
                transition()
                // The binding editor follows the version (it pauses while it is re-checked).
                _state.update { st -> st.copy(bindingEditable = bindingEditable(st.allProviders, st.row)) }
            }
        }
    }

    /** The panel came on screen: read it under the session now. */
    fun open() {
        open = true
        sessions.sync()
        _state.value = AgyPanelState(session = sessions.live()?.number ?: capabilities.current.value.session)
        sessions.live()?.let(::load)
    }

    /** The panel left the screen. */
    fun close() {
        open = false
    }

    private fun transition() {
        val change = sessions.sync() ?: return
        _state.value = AgyPanelState(session = change.now?.number ?: capabilities.current.value.session)
        if (open) change.now?.let(::load)
    }

    /** Read the row (and the providers) again. */
    fun reload() {
        sessions.live()?.let(::load)
    }

    private fun bindingEditable(all: List<ProviderView>, row: AcpAgentInfo?): Boolean {
        row ?: return false
        return capabilities.current.value.shownAtLeast(ServerFeature.ANTIGRAVITY_PROVIDER_BINDING) &&
            detailSchema(all, row) == ProviderSchema.V2
    }

    private fun load(s: PanelSession) {
        apply(s) { it.copy(loading = true, loadError = null) }
        scope.launch {
            try {
                val row = s.client.latestRow(AgentType.ANTIGRAVITY)
                val providers = runCatching { s.client.listModelProviders() }
                apply(s) { st ->
                    val all = providers.getOrDefault(st.allProviders)
                    // Mid-edit, the form keeps the row it was opened on as its baseline (the
                    // desktop's re-seed rule: edits in progress win) — a save tells changed
                    // fields from untouched ones against it, and a new baseline would make a
                    // field changed elsewhere look changed here. Otherwise it follows the row.
                    val shown = if (st.dirty && st.row != null) st.row else row
                    val seed = if (st.dirty && st.row != null) st.baseline else AgyForm.of(row)
                    st.copy(
                        loading = false,
                        row = shown,
                        allProviders = all,
                        providersError = providers.exceptionOrNull(),
                        bindingEditable = bindingEditable(all, shown),
                        baseline = seed,
                        form = if (st.dirty) st.form else seed,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                apply(s) { it.copy(loading = false, loadError = e) }
            }
        }
    }

    private fun apply(s: PanelSession, block: (AgyPanelState) -> AgyPanelState): Boolean {
        if (!sessions.isLive(s)) return false
        _state.update { if (it.session == s.number) block(it) else it }
        return true
    }

    // region Edits

    fun edit(transform: (AgyForm) -> AgyForm) = _state.update {
        it.copy(form = transform(it.form), saved = false, saveError = null)
    }

    fun editValues(transform: (AntigravityFormValues) -> AntigravityFormValues) = edit { it.copy(values = transform(it.values)) }

    /** Edit the shown provider's level rows. */
    fun editLevels(transform: (List<AntigravityModelLevels>) -> List<AntigravityModelLevels>) =
        _state.update { st ->
            val shown = st.levelRows
            st.copy(
                form = st.form.copy(levels = LevelRows(st.provider?.id, transform(shown.rows), owned = true)),
                saved = false,
                saveError = null,
            )
        }

    fun dismissFetched() = _state.update { it.copy(fetchedModels = null, fetchError = null) }

    fun dismissConflict() = _state.update { it.copy(conflicts = emptySet()) }

    /** Save over every conflict the last save named — the user saw them all in one prompt. */
    fun overwriteConflicts() = save(approved = _state.value.conflicts)

    /** Drop the edits and show the row as it is now (the other answer to a conflict). */
    fun discardEdits() {
        val s = sessions.live() ?: return
        _state.update { it.copy(form = it.baseline, conflicts = emptySet(), saveError = null) }
        load(s)
    }

    // endregion

    /**
     * List the shown provider's models for the levels editor — by its saved key, at the URL that
     * key is saved with: the provider row is read again right before, and the URL taken from
     * that row (never a URL typed or shown from an older read), in the format the binding talks,
     * the key sent as a Bearer token the way `agy acp` sends it.
     */
    fun fetchModels() {
        val s = sessions.live() ?: return
        val st = _state.value
        val shown = st.provider ?: return
        val protocol = st.protocol ?: return
        val modelsProtocol = protocol.modelsProtocol ?: return
        apply(s) { it.copy(fetchingModels = true, fetchError = null, fetchedModels = null) }
        scope.launch {
            try {
                val fresh = s.client.listModelProviders().firstOrNull { it.id == shown.id } ?: throw BoundProviderGoneException()
                val url = fresh.endpointUrl(protocol) ?: throw BoundProviderGoneException()
                sessions.ensureLive(s)
                val list = s.client.listProviderModels(modelsProtocol, url, ProviderModelsKeySource(fresh.id), keyHeader = "bearer")
                apply(s) { it.copy(fetchingModels = false, fetchedModels = list.models.map { m -> m.id }.filter { id -> id.isNotBlank() }.distinct()) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                apply(s) { it.copy(fetchingModels = false, fetchError = e) }
            }
        }
    }

    /**
     * Save. The row is read again first; the env written is the latest row's with only what was
     * changed here applied over it; the binding is the latest row's unless it was changed here
     * (then this panel's — after asking, when it also changed elsewhere since the panel opened).
     * Google settings changed here AND elsewhere are asked about the same way — every conflict in
     * one prompt ([AgyPanelState.conflicts]); [approved] are the ones the user agreed to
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
                    val latest = s.client.latestRow(AgentType.ANTIGRAVITY)
                    // Editing the Google settings while unbound is an "unbound" intent too: had the
                    // desktop bound a provider meanwhile, they would silently not apply.
                    val googleTouched = !submitted.bound && submitted.values.googleDiffers(st.baseline.values)
                    val touched = st.bindingTouched || googleTouched
                    val latestBinding = ProviderBindingArgs.of(latest)
                    // The method and its credentials are one decision: a key rotated here while the
                    // desktop switched the method would save "successfully" and use neither.
                    val googleMovedElsewhere = AntigravityFormValues.of(latest.env).googleDiffers(AntigravityFormValues.of(opened.env))
                    val conflicts = buildSet {
                        if (touched && latestBinding != ProviderBindingArgs.of(opened)) add(SaveConflict.BINDING)
                        if (googleTouched && googleMovedElsewhere) add(SaveConflict.GOOGLE)
                    }
                    if (!approved.containsAll(conflicts)) {
                        apply(s) { it.copy(saving = false, conflicts = conflicts) }
                        return@launch
                    }
                    val binding: ProviderBindingArgs = when {
                        !touched -> latestBinding
                        !submitted.bound -> ProviderBindingArgs.NONE
                        else -> {
                            // The provider as the server lists it now.
                            val providers = ProviderBinding.compatibleProviders(AgentType.ANTIGRAVITY, s.client.listModelProviders())
                            val provider = providers.firstOrNull { it.id == (submitted.providerId ?: st.provider?.id) } ?: throw BoundProviderGoneException()
                            val protocol = ProviderBinding.effectiveProtocol(AgentType.ANTIGRAVITY, provider, submitted.protocolChoice)
                                ?: throw BoundProviderGoneException()
                            val moved = provider.id != latest.modelProviderId
                            ProviderBindingArgs(provider.id, protocol.wire, AntigravityLevels.bindingModelFor(latest.env, st.levelRows, moved))
                        }
                    }
                    val gateway = when {
                        binding.providerId != null -> AntigravityGateway.BoundAtLaunch(
                            keepStored = binding.providerId == latest.modelProviderId && binding.protocol == latest.modelProviderProtocol,
                        )
                        latest.modelProviderId != null -> AntigravityGateway.Clear
                        else -> AntigravityGateway.Keep
                    }
                    val env = LinkedHashMap(
                        AntigravityConfig.envForSave(
                            latest.env, st.baseline.values, submitted.values, gateway,
                            googleFromForm = googleTouched && googleMovedElsewhere,
                        ),
                    )
                    // The Google settings this save puts in force — written here, or back in force
                    // after an unbind — must be able to start a session.
                    if (binding.providerId == null && (googleTouched || latest.modelProviderId != null)) {
                        AntigravityConfig.incompleteReason(AntigravityFormValues.of(env))?.let { throw AgyIncompleteException(it) }
                    }
                    // A default model the binding dropped leaves the env too (the server does the same).
                    if (binding.providerId != null && binding != latestBinding &&
                        AntigravityLevels.parse(binding.model).default == null
                    ) {
                        env.remove(AntigravityEnv.DEFAULT_MODEL)
                    }
                    val feature = if (binding != latestBinding) ServerFeature.ANTIGRAVITY_PROVIDER_BINDING else ServerFeature.ANTIGRAVITY_PANEL
                    capabilities.gatedWrite(feature, s.snapshot) {
                        sessions.ensureLive(s)
                        s.client.acpUpdateAgentEnv(AgentType.ANTIGRAVITY, latest.enabled, env, binding)
                    }
                }
                onSaved()
                val row = s.client.latestRow(AgentType.ANTIGRAVITY)
                apply(s) { now ->
                    val seed = AgyForm.of(row)
                    now.copy(
                        saving = false,
                        saved = true,
                        row = row,
                        baseline = seed,
                        // An edit made while the save was out is newer than what was stored.
                        form = if (now.form == submitted) seed else now.form,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                apply(s) { it.copy(saving = false, saveError = e) }
            }
        }
    }
}

/** Why sign-in or sign-out cannot run, or how it went. */
data class AgySignInState(
    val session: Long = 0,
    val starting: Boolean = false,
    /** The link of the sign-in waiting for its code, and when it expires. */
    val pending: PendingSignIn? = null,
    val finishing: Boolean = false,
    val outcome: AntigravityLoginOutcome? = null,
    val startError: Throwable? = null,
    /** The link ran out before a code came back. */
    val expired: Boolean = false,
    val signingOut: Boolean = false,
    /** null: not tried; true: signed out; false: [signOutError]. */
    val signedOut: Boolean? = null,
    val signOutError: Throwable? = null,
)

/** A sign-in waiting for its authorization code. */
data class PendingSignIn(
    val authUrl: String,
    val redirectUri: String,
    val expiresAtMillis: Long,
    internal val handle: String,
) {
    override fun toString(): String = "PendingSignIn(expiresAtMillis=$expiresAtMillis)"
}

/**
 * Antigravity's browser-free sign-in (`oauth-personal` only) and sign-out, bound to the
 * server session they started on.
 *
 * Every sign-in is an `agy acp --login` process waiting on the server for a code, so it is
 * never left dangling when that can be helped: [close] (the panel leaving, the method changing)
 * and a change of server session cancel a pending one, on the server it was started on; a
 * start answered after it stopped being wanted is cancelled at once; and the link's own expiry
 * (`expiresInSecs`, 300 s — the server ends it then too) clears it. A finish answered late is
 * dropped (the server has already ended that attempt either way).
 */
class AntigravitySignIn(
    private val scope: CoroutineScope,
    private val capabilities: ServerCapabilities,
    clientFor: (ServerConnection) -> CodegClient,
    private val now: () -> Long = System::currentTimeMillis,
    /** Waits out a link's lifetime (a test fakes it). */
    private val sleep: suspend (Long) -> Unit = { delay(it) },
) {
    private val sessions = PanelSessions(capabilities, clientFor)
    private val lock = Any()

    /** Bumped whenever what is on screen stops wanting an answer: a start, a close, a cancel. */
    private var attempt = 0L

    /** The client a pending sign-in was started through — its cancel goes there. */
    private var pendingClient: CodegClient? = null

    private val _state = MutableStateFlow(AgySignInState())
    val state: StateFlow<AgySignInState> = _state.asStateFlow()

    init {
        scope.launch {
            capabilities.current.collect {
                val change = sessions.sync() ?: return@collect
                abandon()
                _state.value = AgySignInState(session = change.now?.number ?: 0)
            }
        }
    }

    private fun stillOurs(s: PanelSession, mine: Long): Boolean = synchronized(lock) { attempt == mine } && sessions.isLive(s)

    /** Get a sign-in link. */
    fun start() {
        val s = sessions.live() ?: return
        if (_state.value.starting || _state.value.finishing) return
        val mine = synchronized(lock) { ++attempt }
        abandonPending()
        _state.update { it.copy(starting = true, pending = null, outcome = null, startError = null, expired = false, signedOut = null, signOutError = null) }
        scope.launch {
            try {
                val started = capabilities.gatedWrite(ServerFeature.ANTIGRAVITY_PANEL, s.snapshot) {
                    sessions.ensureLive(s)
                    s.client.acpAntigravityLoginStart(AntigravityAuthMethod.OAUTH_PERSONAL.wire)
                }
                if (!stillOurs(s, mine)) {
                    // Nobody wants this link any more: end its process now.
                    cancelOnServer(s.client, started.handle)
                    return@launch
                }
                val expiresAt = now() + started.expiresInSecs * 1000
                synchronized(lock) { pendingClient = s.client }
                _state.update {
                    it.copy(
                        starting = false,
                        pending = PendingSignIn(started.authUrl, started.redirectUri, expiresAt, started.handle),
                    )
                }
                scope.launch {
                    sleep(started.expiresInSecs * 1000)
                    if (!stillOurs(s, mine) || _state.value.pending?.handle != started.handle || _state.value.finishing) return@launch
                    synchronized(lock) { attempt++ }
                    cancelOnServer(s.client, started.handle)
                    _state.update { it.copy(pending = null, expired = true, outcome = null) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (stillOurs(s, mine)) _state.update { it.copy(starting = false, startError = e) }
            }
        }
    }

    /** Complete the pending sign-in with the pasted code (or the address the browser landed on). */
    fun finish(redirect: String) {
        val s = sessions.live() ?: return
        val pending = _state.value.pending ?: return
        if (_state.value.finishing || redirect.isBlank()) return
        val mine = synchronized(lock) { attempt }
        _state.update { it.copy(finishing = true, outcome = null) }
        scope.launch {
            val outcome = try {
                capabilities.gatedWrite(ServerFeature.ANTIGRAVITY_PANEL, s.snapshot) {
                    sessions.ensureLive(s)
                    s.client.acpAntigravityLoginFinish(pending.handle, redirect.trim())
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // No verdict was reached, so nothing is known about the attempt: keep the form
                // (a retry works, or the server says in plain words that nothing is waiting).
                AntigravityLoginOutcome(signedIn = false, message = e.displayMessage(), retryable = true)
            }
            if (!stillOurs(s, mine)) return@launch
            // A retryable answer that came back after the link ran out leaves nothing to retry:
            // the server ended the attempt at expiry (its expiry check skipped a finish in flight).
            val spent = !outcome.retryable || now() >= pending.expiresAtMillis
            _state.update {
                it.copy(
                    finishing = false,
                    outcome = outcome,
                    // The code went out and the CLI consumed it: the link is spent.
                    pending = if (spent) null else it.pending,
                    expired = it.expired || (outcome.retryable && spent),
                )
            }
            if (spent) {
                synchronized(lock) { pendingClient = null }
                if (outcome.retryable) cancelOnServer(s.client, pending.handle)
            }
        }
    }

    /** Abandon the pending sign-in (the user's cancel). */
    fun cancel() {
        synchronized(lock) { attempt++ }
        abandonPending()
        _state.update { it.copy(starting = false, pending = null, finishing = false, outcome = null, expired = false) }
    }

    /** The panel left the screen, or the method changed: nothing pending may stay behind. */
    fun close() {
        abandon()
        _state.update { AgySignInState(session = it.session) }
    }

    /** Sign out (ends running Antigravity sessions first, server-side). */
    fun signOut() {
        val s = sessions.live() ?: return
        if (_state.value.signingOut) return
        _state.update { it.copy(signingOut = true, signedOut = null, signOutError = null) }
        scope.launch {
            try {
                capabilities.gatedWrite(ServerFeature.ANTIGRAVITY_PANEL, s.snapshot) {
                    sessions.ensureLive(s)
                    s.client.acpAntigravitySignOut()
                }
                if (!sessions.isLive(s)) return@launch
                // The server ended any sign-in still waiting on the way.
                synchronized(lock) { attempt++; pendingClient = null }
                _state.update { it.copy(signingOut = false, signedOut = true, pending = null, starting = false, finishing = false, outcome = null) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (sessions.isLive(s)) _state.update { it.copy(signingOut = false, signedOut = false, signOutError = e) }
            }
        }
    }

    private fun abandon() {
        synchronized(lock) { attempt++ }
        abandonPending()
    }

    /** Cancel the pending sign-in on the server it was started on, best-effort. */
    private fun abandonPending() {
        val handle = _state.value.pending?.handle ?: return
        val client = synchronized(lock) { pendingClient.also { pendingClient = null } } ?: return
        cancelOnServer(client, handle)
    }

    private fun cancelOnServer(client: CodegClient, handle: String) {
        scope.launch {
            // Best-effort: the server ends the attempt on its own when the link expires.
            runCatching { client.acpAntigravityLoginCancel(handle) }
        }
    }
}
