package app.codeg.android.core.data

import app.codeg.android.core.common.AppForeground
import app.codeg.android.core.model.AgentType
import app.codeg.android.core.network.CodegClientFactory
import app.codeg.android.core.network.StreamFrame
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import javax.inject.Inject
import javax.inject.Singleton

/** What the [ServerEventHub] passes on. */
sealed interface HubEvent {
    /**
     * The socket (re)connected. Anything broadcast while it was down is lost, so whoever
     * shows server data should fetch it again.
     */
    data object Refresh : HubEvent

    /** One global firehose event: [channel] (e.g. `skills://changed`) and its raw payload. */
    data class Message(val channel: String, val payload: JsonElement) : HubEvent
}

/** Firehose channels the app listens to (server constants in parentheses). */
object HubChannels {
    /** The work-task board (`WORK_TASK_CHANGED_EVENT`). */
    const val TASK_CHANGED = "task://changed"

    /** MCP configuration changed; payload `{agents: [McpAppType]}` (`MCP_CHANGED_EVENT`). */
    const val MCP_CHANGED = "mcp://changed"

    /** Skills changed; payload `{kinds: [..], agents: [AgentType]}` (`SKILLS_CHANGED_EVENT`). */
    const val SKILLS_CHANGED = "skills://changed"
}

/**
 * The global push channel of the selected server (sync plan §3.3): one `/ws/events` socket
 * that attaches to nothing and only listens to the legacy firehose — `{channel, payload}`
 * frames every socket receives (`ws.rs`).
 *
 * - Connected while the app is in the foreground and a server is selected; closed in the
 *   background or when the selection goes. A new connection identity reconnects.
 * - A drop reconnects after 1, 2, 5, 10, then every 30 s; a connection that got as far as
 *   `__ready__` resets the backoff.
 * - Every successful (re)connect emits [HubEvent.Refresh].
 *
 * Pages subscribe with [refetchTriggers] (refetch on their channels, on a reconnect, and
 * every 30 s while the socket is down) gated by their own visibility ([whileVisible]).
 */
@OptIn(ExperimentalCoroutinesApi::class)
@Singleton
class ServerEventHub internal constructor(
    scope: CoroutineScope,
    target: Flow<ServerConnection?>,
    private val open: (ServerConnection) -> Flow<StreamFrame>,
    private val backoffMs: (failures: Int) -> Long = ::hubBackoffMs,
    /** Milliseconds, for how long a connection stayed up. */
    private val now: () -> Long = System::currentTimeMillis,
) {
    @Inject constructor(
        repository: ServerRepository,
        foreground: AppForeground,
        factory: CodegClientFactory,
    ) : this(
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
        target = combine(repository.selectedConnection, foreground.isForeground) { c, fg -> c.takeIf { fg } },
        open = { c -> factory.eventStream(c.profile.baseUrl, c.token).frames() },
    )

    private val _events = MutableSharedFlow<HubEvent>(
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    /** Everything the hub passes on, hot. No replay: a subscriber sees what comes after. */
    val events: SharedFlow<HubEvent> = _events.asSharedFlow()

    private val _connected = MutableStateFlow(false)

    /** Whether the socket is up (past `__ready__`) right now. */
    val connected: StateFlow<Boolean> = _connected.asStateFlow()

    /** Each successful (re)connect. */
    val reconnects: Flow<Unit> = events.filterIsInstance<HubEvent.Refresh>().map { }

    private val _drops = MutableSharedFlow<Unit>(extraBufferCapacity = 8, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /** Each time a connection that got ready goes down. Unlike [connected], which conflates,
     *  never misses one — however soon after `__ready__` it came. */
    val drops: Flow<Unit> = _drops.asSharedFlow()

    init {
        scope.launch {
            target.distinctUntilChangedBy { it?.identity }.collectLatest { conn ->
                _connected.value = false
                if (conn != null) run(conn)
            }
        }
    }

    /** Payloads of one [channel]. */
    fun channel(channel: String): Flow<JsonElement> =
        events.mapNotNull { (it as? HubEvent.Message)?.takeIf { m -> m.channel == channel }?.payload }

    /**
     * When a page showing [channels]' data should fetch it again: on each of their events that
     * [accept]s, on each reconnect, and every [pollWhileDownMs] while the socket is down —
     * plus every [pollWhileUpMs] while it is up, when given (the board's insurance poll).
     * Conflated: a burst collapses while the collector is still fetching.
     */
    fun refetchTriggers(
        channels: Set<String>,
        pollWhileDownMs: Long = POLL_WHILE_DOWN_MS,
        pollWhileUpMs: Long? = null,
        accept: (HubEvent.Message) -> Boolean = { true },
    ): Flow<Unit> = merge(
        events.filter { e ->
            when (e) {
                HubEvent.Refresh -> true
                is HubEvent.Message -> e.channel in channels && accept(e)
            }
        }.map { },
        connected.flatMapLatest { up ->
            val every = if (up) pollWhileUpMs else pollWhileDownMs
            if (every == null) emptyFlow() else ticker(every)
        },
    ).conflate()

    private suspend fun run(conn: ServerConnection) {
        var failures = 0
        while (true) {
            var readyAt: Long? = null
            try {
                open(conn).collect { frame ->
                    when (frame) {
                        StreamFrame.Ready -> {
                            readyAt = now()
                            _connected.value = true
                            _events.emit(HubEvent.Refresh)
                        }
                        is StreamFrame.Channel -> _events.emit(HubEvent.Message(frame.name, frame.payload))
                        else -> Unit
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // A failed connect or a broken socket: retry below.
            }
            _connected.value = false
            if (readyAt != null) _drops.emit(Unit)
            // Only a connection that stayed up starts the backoff over. One that drops right
            // after `__ready__` (a flapping proxy) counts as a failure like a refused connect:
            // otherwise it would retry every second, and every drop and reconnect re-checks the
            // server's version — a `/health` slower than the cycle would never be answered in
            // time and version-gated writes would stay paused for good.
            val upFor = readyAt?.let { now() - it }
            failures = if (upFor != null && upFor >= STABLE_CONNECTION_MS) 1 else failures + 1
            delay(backoffMs(failures))
        }
    }

    companion object {
        /** How long a connection must stay up past `__ready__` to start the backoff over. */
        const val STABLE_CONNECTION_MS = 10_000L

        /** Polling while the socket is down, for a page that is visible. */
        const val POLL_WHILE_DOWN_MS = 30_000L

        private fun ticker(periodMs: Long): Flow<Unit> = flow {
            while (true) {
                delay(periodMs)
                emit(Unit)
            }
        }
    }
}

/** 1, 2, 5, 10, then 30 s, by consecutive failures (≥ 1). */
fun hubBackoffMs(failures: Int): Long = when (failures) {
    1 -> 1_000L
    2 -> 2_000L
    3 -> 5_000L
    4 -> 10_000L
    else -> 30_000L
}

/**
 * [triggers] only while [visible] is true, plus one trigger each time [visible] turns true
 * again after having been false — what was broadcast while the page was hidden was not seen.
 * The first time it turns true does not trigger: the page loaded on its own then.
 */
@OptIn(ExperimentalCoroutinesApi::class)
fun whileVisible(visible: Flow<Boolean>, triggers: Flow<Unit>): Flow<Unit> = channelFlow {
    var shownBefore = false
    visible.distinctUntilChanged().collectLatest { shown ->
        if (!shown) return@collectLatest
        if (shownBefore) send(Unit)
        shownBefore = true
        triggers.collect { send(Unit) }
    }
}.conflate()

/**
 * Whether a `skills://changed` payload (`agents` are [AgentType] wire values) concerns
 * [agent]: it lists it, or lists no agents at all (a change for everyone). Not for
 * `mcp://changed`, whose `agents` are MCP app types, not agent types. A payload of another shape counts as
 * concerning it — refetching once too often is harmless, missing a change is not.
 */
fun changedPayloadConcerns(payload: JsonElement, agent: AgentType?): Boolean {
    if (agent == null) return true
    val agents = (payload as? JsonObject)?.get("agents") as? JsonArray ?: return true
    if (agents.isEmpty()) return true
    return agents.any { (it as? JsonPrimitive)?.contentOrNull == agent.wire }
}
