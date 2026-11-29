package app.codeg.android.core.data

import app.codeg.android.core.common.AppForeground
import app.codeg.android.core.network.CodegClientFactory
import app.codeg.android.core.network.displayMessage
import app.codeg.android.core.network.isNotImplementedError
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

/** A codeg server version: the leading `x.y.z` of what `/health` reports. */
data class ServerVersion(val major: Int, val minor: Int, val patch: Int) : Comparable<ServerVersion> {
    override fun compareTo(other: ServerVersion): Int =
        compareValuesBy(this, other, ServerVersion::major, ServerVersion::minor, ServerVersion::patch)

    override fun toString(): String = "$major.$minor.$patch"

    companion object {
        /** The oldest server Codeg Mobile supports. Below it every gated capability is off. */
        val MINIMUM = ServerVersion(0, 46, 0)

        private val LEADING = Regex("""^[vV]?(\d+)\.(\d+)\.(\d+)""")

        /**
         * Lenient: only the leading `x.y.z` counts (an optional `v` before it); whatever
         * follows — `-rc.1`, `+build`, ` (dev)` — is ignored. Null when there is no leading
         * `x.y.z` at all.
         */
        fun parse(raw: String?): ServerVersion? {
            val m = LEADING.find(raw?.trim() ?: return null) ?: return null
            val (major, minor, patch) = m.destructured
            return ServerVersion(
                major.toIntOrNull() ?: return null,
                minor.toIntOrNull() ?: return null,
                patch.toIntOrNull() ?: return null,
            )
        }

        /** [parse] for a literal written in code; throws on a malformed one. */
        fun of(raw: String): ServerVersion = requireNotNull(parse(raw)) { "not a version: $raw" }
    }
}

/**
 * Whether a server can do something. Three states on purpose: when the version is not known,
 * guessing either way loses data — guessing "old" turns a skill's create into an overwrite on
 * a new server, guessing "new" turns a delete's preflight into a real delete on an old one.
 */
enum class CapabilityState { SUPPORTED, UNSUPPORTED, UNKNOWN }

/**
 * Everything the mobile app checks a server for — one constant per row of the sync plan's
 * support matrix (§2.1), so a feature names its gate instead of a version literal.
 *
 * [gated] features are decided by the server version alone and **pause while it is
 * unknown**: they send fields an older server would silently ignore (and so misread). The
 * others are decided some other way (a field being present, the connection's own report, or
 * always sent because older servers ignore them harmlessly); their state only turns
 * [CapabilityState.UNSUPPORTED] below [ServerVersion.MINIMUM] or after a codeg 501 on one of
 * their [routes].
 */
enum class ServerFeature(val since: ServerVersion?, val gated: Boolean, val routes: List<String> = emptyList()) {
    /** Model providers in the endpoints shape. Reads look at each element (`endpoints`
     *  present); writes follow the shape the list showed, then this, then a 422 flip. */
    MODEL_PROVIDER_V2(ServerVersion(0, 50, 1), gated = true),

    /** `modelProvider{Id,Protocol,Model}` on agent writes: always sent. */
    PROVIDER_BINDING_FIELDS(null, gated = false),

    /** `experts_list_all_install_statuses` / `experts_apply_links`: the only path. */
    EXPERTS_INSTALL_STATUSES(
        ServerVersion(0, 44, 0), gated = false,
        routes = listOf("experts_list_all_install_statuses", "experts_apply_links"),
    ),

    /** The MCP engine: the only path; a codeg 501 only says the server lacks it. */
    MCP_ENGINE(
        ServerVersion(0, 46, 0), gated = false,
        routes = listOf("mcp_inventory", "mcp_apply", "mcp_parse_snippet"),
    ),

    /** Skill `create: true` and the two-step delete (`preflight` / `ack`). Version only,
     *  never probed: an older server ignores both — the preflight deletes for real. */
    SKILL_CREATE_AND_SAFE_DELETE(ServerVersion(0, 46, 0), gated = true),

    /** A skill's `owner`: decided by the field being present (`read_only` without it). */
    SKILL_OWNER(null, gated = false),

    /** Codex's under-development warning switch. */
    CODEX_SUPPRESS_WARNING(ServerVersion(0, 49, 0), gated = true),

    /** The Antigravity panel, sign-in and switches. */
    ANTIGRAVITY_PANEL(ServerVersion(0, 50, 0), gated = true),

    /** Antigravity bound to a model provider, with reasoning levels (also needs the V2 shape). */
    ANTIGRAVITY_PROVIDER_BINDING(ServerVersion(0, 50, 1), gated = true),

    /** DeepSeek routes (also needs deepseek-acp ≥ 0.10.0). */
    DEEPSEEK_ROUTES(ServerVersion(0, 47, 0), gated = true),

    /** `acp_connect.conversationId`: always sent. */
    CONNECT_CONVERSATION_ID(ServerVersion(0, 48, 0), gated = false),

    /** Per-model reasoning level ranges: decided by the field being present. */
    REASONING_LEVEL_RANGES(ServerVersion(0, 48, 0), gated = false),

    /** Edit and resend: decided only by the connection's `rewind_supported` — an older
     *  server ignores `rewind` and sends the edit as a new message. */
    EDIT_AND_RESEND(ServerVersion(0, 49, 0), gated = false),

    /** Ask conversations; switched off in place by a codeg 501. */
    ASK_SESSIONS(
        ServerVersion(0, 49, 0), gated = true,
        routes = listOf("create_ask_conversation", "list_ask_conversations", "detach_ask_conversation"),
    ),

    /** The work-task board (with `background_wait`). */
    WORK_TASKS(ServerVersion(0, 46, 0), gated = true),

    /** Board edits' `selectionUntouched`. */
    WORK_TASK_SELECTION_UNTOUCHED(ServerVersion(0, 48, 0), gated = true),

    /** `expectRunSeq` on cancel / merge / deliver PR. */
    WORK_TASK_EXPECT_RUN_SEQ(ServerVersion(0, 50, 0), gated = true),

    /** Requeue's `continueSession`. */
    WORK_TASK_CONTINUE_SESSION(ServerVersion(0, 50, 1), gated = true),
}

/** Where knowing the selected server's version stands. */
sealed interface VersionStatus {
    /** No server selected (or its token is missing). */
    data object NoServer : VersionStatus

    /** Asking `/health`; nothing is known yet for this connection. */
    data object Checking : VersionStatus

    /** `/health` failed or reported something that is not a version. Recovers when it
     *  answers again (a retry, a reconnect, coming back to the foreground). */
    data class Unknown(val reason: String) : VersionStatus

    data class Known(val version: ServerVersion, val raw: String) : VersionStatus
}

/**
 * What is known about the selected server, for one [identity]. A pure value: every decision
 * ([state], [atLeast]) is a function of it, so a caller can hold one and decide consistently.
 */
data class Capabilities(
    val identity: ConnectionIdentity?,
    val status: VersionStatus,
    /** Routes a codeg 501 showed missing, for this identity and version. */
    val unsupportedRoutes: Set<String> = emptySet(),
    /**
     * The known version may be stale: the socket dropped, reconnected, or the app came back
     * to the foreground — the same address and token can now be a rolled-back server — and
     * `/health` has not answered since. [version] still shows the last answer, but every
     * version decision ([atLeast], a gated [state]) is [CapabilityState.UNKNOWN] until it does.
     */
    val reconfirming: Boolean = false,
    /**
     * Which server session this is: bumped — in the same update — on every change of the
     * connection and on every change of the confirmed version, never reused (A → B → A is a
     * third session). Whatever belongs to one server session (a page's rows, its open editor)
     * is valid only while this is unchanged; a conflated observer that missed the steps in
     * between still sees the number moved.
     */
    val session: Long = 0,
) {
    val version: ServerVersion? get() = (status as? VersionStatus.Known)?.version

    /** Known, and older than [ServerVersion.MINIMUM]: show the upgrade notice. */
    val isBelowMinimum: Boolean get() = version?.let { it < ServerVersion.MINIMUM } == true

    /** [CapabilityState.UNKNOWN] — not false — while the version is not known. */
    fun atLeast(min: ServerVersion): CapabilityState {
        if (reconfirming) return CapabilityState.UNKNOWN
        val v = version ?: return CapabilityState.UNKNOWN
        return if (v >= min) CapabilityState.SUPPORTED else CapabilityState.UNSUPPORTED
    }

    fun atLeast(min: String): CapabilityState = atLeast(ServerVersion.of(min))

    fun isRouteUnsupported(route: String): Boolean = route in unsupportedRoutes

    fun state(feature: ServerFeature): CapabilityState {
        if (feature.routes.any { it in unsupportedRoutes }) return CapabilityState.UNSUPPORTED
        if (isBelowMinimum) return CapabilityState.UNSUPPORTED
        if (!feature.gated) return CapabilityState.SUPPORTED
        if (reconfirming) return CapabilityState.UNKNOWN
        return atLeast(feature.since ?: return CapabilityState.SUPPORTED)
    }

    fun isSupported(feature: ServerFeature): Boolean = state(feature) == CapabilityState.SUPPORTED
}

/**
 * What a gated write was decided on: the connection it was for and what was known then.
 * Take one when the write starts (opening its editor or confirmation), build the client from
 * [connection], and check it with [ServerCapabilities.ensureCurrent] right before sending.
 */
data class CapabilitySnapshot(val connection: ServerConnection, val capabilities: Capabilities) {
    val identity: ConnectionIdentity get() = connection.identity
}

/** A gated write was abandoned because the selected connection changed since it started. */
class ConnectionChangedException : IllegalStateException("The server connection changed")

/** A gated write was refused because the server does not support it ([state] UNSUPPORTED)
 *  or its version is not known yet ([state] UNKNOWN). */
class FeatureUnavailableException(val feature: ServerFeature, val state: CapabilityState) :
    IllegalStateException("$feature is $state on this server")

/**
 * The selected server's capabilities (sync plan §3.1).
 *
 * - The version comes from `/health`, fetched when a connection is selected, when the event
 *   hub drops or reconnects, and when the app returns to the foreground — and by [retry].
 *   Those three triggers also make what is known [Capabilities.reconfirming]: gated writes
 *   pause until the fresh answer, since the server behind the same identity may have changed.
 * - It is held for one [ConnectionIdentity] (profile id + base URL + token). The moment the
 *   identity changes everything is [VersionStatus.Checking] again — nothing carries over,
 *   not even for a profile id seen before — and a `/health` answer for an earlier identity,
 *   or from a superseded request, is dropped.
 * - [markUnsupported] records a route a codeg 501 showed missing; the marks last for this
 *   identity and are cleared when the version changes.
 */
@Singleton
class ServerCapabilities internal constructor(
    private val scope: CoroutineScope,
    connections: Flow<ServerConnection?>,
    /** When the known version may have gone stale: re-check it, pausing gated writes. */
    recheckTriggers: Flow<Unit>,
    private val fetchVersion: suspend (ServerConnection) -> String,
) {
    @Inject constructor(
        repository: ServerRepository,
        hub: ServerEventHub,
        foreground: AppForeground,
        factory: CodegClientFactory,
    ) : this(
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
        connections = repository.selectedConnection,
        recheckTriggers = recheckTriggersOf(hub, foreground.returns),
        fetchVersion = { c -> factory.client(c.profile.baseUrl, c.token).health().version },
    )

    internal companion object {
        /** When the known version may have gone stale: the hub reconnecting or dropping, and
         *  the app coming back to the foreground. */
        fun recheckTriggersOf(hub: ServerEventHub, foregroundReturns: Flow<Unit>): Flow<Unit> = merge(
            hub.reconnects,
            foregroundReturns,
            // The socket going down: whatever comes back may be another server version.
            hub.drops,
        )
    }

    private val lock = Any()
    private val _current = MutableStateFlow(Capabilities(null, VersionStatus.NoServer))

    /** What is known now. Collect it to follow identity changes and version answers. */
    val current: StateFlow<Capabilities> = _current.asStateFlow()

    private var connection: ServerConnection? = null
    private var generation = 0L
    private var fetchJob: Job? = null
    /** The version the 501 marks were recorded under. */
    private var marksVersion: ServerVersion? = null
    /** The last [Capabilities.session] handed out. */
    private var sessions = 0L
    /** The version last confirmed for the current connection. */
    private var confirmedVersion: ServerVersion? = null

    init {
        scope.launch {
            connections.distinctUntilChangedBy { it?.identity }.collect { onConnection(it) }
        }
        scope.launch { recheckTriggers.collect { recheck() } }
    }

    fun state(feature: ServerFeature): CapabilityState = current.value.state(feature)

    fun atLeast(min: String): CapabilityState = current.value.atLeast(min)

    /** Ask `/health` again for the current connection, unless a request is already out.
     *  What is known stays shown meanwhile. */
    fun refresh() {
        synchronized(lock) {
            val conn = connection ?: return
            if (fetchJob?.isActive == true) return
            startFetch(conn)
        }
    }

    /**
     * The known version may be stale (see [Capabilities.reconfirming]): mark it so and ask
     * `/health` afresh. EVERY trigger supersedes the request before it — even a re-check
     * still out: that one may have been answered by the server as it was before this
     * trigger (a drop's check reaching the old server, then a rolled-back one behind the same
     * address on reconnect), so only the newest request's answer is taken.
     */
    fun recheck() {
        synchronized(lock) {
            val conn = connection ?: return
            val cur = _current.value
            if (cur.status is VersionStatus.Known) _current.value = cur.copy(reconfirming = true)
            generation += 1
            fetchJob?.cancel()
            startFetch(conn)
        }
    }

    /** The "retry" of an unknown version: shows [VersionStatus.Checking] and asks `/health`
     *  again. Only `/health` — nothing else is retried. */
    fun retry() {
        synchronized(lock) {
            val conn = connection ?: return
            val cur = _current.value
            if (cur.status is VersionStatus.Unknown) _current.value = cur.copy(status = VersionStatus.Checking)
            if (fetchJob?.isActive == true) return
            startFetch(conn)
        }
    }

    /**
     * Record that [route] is missing on this server — only when [error] is codeg's own 501
     * (`isNotImplemented`: HTTP 501 and `not_implemented`; a proxy's bare 501 does not count)
     * and, when given, [snapshot] is still the current connection. Returns whether it was
     * recorded. Read operations only: a write is gated by version, never probed.
     */
    fun markUnsupported(route: String, error: Throwable, snapshot: CapabilitySnapshot? = null): Boolean {
        if (!error.isNotImplementedError) return false
        synchronized(lock) {
            val cur = _current.value
            val identity = cur.identity ?: return false
            if (snapshot != null && snapshot.identity != identity) return false
            if (route in cur.unsupportedRoutes) return true
            marksVersion = cur.version
            _current.value = cur.copy(unsupportedRoutes = cur.unsupportedRoutes + route)
            return true
        }
    }

    /** The current connection and what is known about it, or null when none is selected. */
    fun snapshot(): CapabilitySnapshot? = synchronized(lock) {
        connection?.let { CapabilitySnapshot(it, _current.value) }
    }

    /** Whether [snapshot] was taken for the connection selected now. */
    fun isCurrent(snapshot: CapabilitySnapshot): Boolean = snapshot.identity == current.value.identity

    /** Whether [session] ([Capabilities.session]) is the server session now. */
    fun isCurrentSession(session: Long): Boolean = current.value.session == session

    /** Throws [ConnectionChangedException] when [snapshot] is no longer the current connection. */
    fun ensureCurrent(snapshot: CapabilitySnapshot) {
        if (!isCurrent(snapshot)) throw ConnectionChangedException()
    }

    /**
     * Send a write gated on [feature]: right before [send], check that [snapshot] is still the
     * current connection and that the feature is supported now. Throws
     * [ConnectionChangedException] or [FeatureUnavailableException] instead of sending.
     */
    suspend fun <T> gatedWrite(feature: ServerFeature, snapshot: CapabilitySnapshot, send: suspend () -> T): T {
        ensureCurrent(snapshot)
        val state = state(feature)
        if (state != CapabilityState.SUPPORTED) throw FeatureUnavailableException(feature, state)
        return send()
    }

    private fun onConnection(conn: ServerConnection?) {
        synchronized(lock) {
            connection = conn
            generation += 1
            fetchJob?.cancel()
            fetchJob = null
            marksVersion = null
            confirmedVersion = null
            sessions += 1
            _current.value = Capabilities(
                identity = conn?.identity,
                status = if (conn == null) VersionStatus.NoServer else VersionStatus.Checking,
                session = sessions,
            )
            if (conn != null) startFetch(conn)
        }
    }

    /** Caller holds [lock]. */
    private fun startFetch(conn: ServerConnection) {
        generation += 1
        val gen = generation
        fetchJob = scope.launch {
            val result = try {
                Result.success(fetchVersion(conn))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            }
            onHealth(conn.identity, gen, result)
        }
    }

    private fun onHealth(identity: ConnectionIdentity, gen: Long, result: Result<String>) {
        synchronized(lock) {
            // An answer for another connection, or from a request a newer one superseded.
            if (gen != generation || identity != connection?.identity) return
            val status = result.fold(
                onSuccess = { raw ->
                    ServerVersion.parse(raw)?.let { VersionStatus.Known(it, raw.trim()) }
                        ?: VersionStatus.Unknown("unrecognised version \"$raw\"")
                },
                onFailure = { VersionStatus.Unknown(it.displayMessage()) },
            )
            val cur = _current.value
            val known = (status as? VersionStatus.Known)?.version
            val marks = if (known != null && known != marksVersion) {
                marksVersion = known
                emptySet()
            } else {
                cur.unsupportedRoutes
            }
            // A newly confirmed version is a new server session; the same one re-confirmed is not.
            // Losing a confirmed version (the check failed, or answered something that is not a
            // version) is one too: whatever sits behind the address now may be another server,
            // and what was shown for the old one must not stay actionable — so confirming any
            // version after that is a new session again.
            val session = when {
                known != null && known != confirmedVersion -> {
                    confirmedVersion = known
                    sessions += 1
                    sessions
                }
                known == null && confirmedVersion != null -> {
                    confirmedVersion = null
                    sessions += 1
                    sessions
                }
                else -> cur.session
            }
            _current.value = Capabilities(identity, status, marks, session = session)
        }
    }
}
