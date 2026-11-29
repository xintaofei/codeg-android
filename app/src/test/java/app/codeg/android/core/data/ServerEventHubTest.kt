package app.codeg.android.core.data

import app.codeg.android.core.datastore.ServerProfile
import app.codeg.android.core.model.AgentType
import app.codeg.android.core.network.CodegJson
import app.codeg.android.core.network.StreamFrame
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/** The global push channel: connect/disconnect, backoff, refresh, triggers (sync plan §3.3). */
@OptIn(ExperimentalCoroutinesApi::class)
class ServerEventHubTest {

    private fun conn(id: String = "p1", token: String = "tok") =
        ServerConnection(ServerProfile(id, "Server $id", "https://a"), token)

    /** One socket: the frames the test pushes; [close] ends it like the server hanging up. */
    private class FakeSocket(val connection: ServerConnection) {
        val incoming = Channel<StreamFrame>(Channel.UNLIMITED)
        var cancelled = false
        val frames: Flow<StreamFrame> = flow {
            try {
                for (f in incoming) emit(f)
            } finally {
                cancelled = true
            }
        }
        fun push(vararg frames: StreamFrame) = frames.forEach { incoming.trySend(it) }
        fun close() = incoming.close()
    }

    private val sockets = mutableListOf<FakeSocket>()
    /** Opens that fail outright (no socket), counted with [sockets]. */
    private var failOpens = false
    private var opens = 0

    private fun TestScope.hub(target: MutableStateFlow<ServerConnection?>): ServerEventHub {
        val hub = ServerEventHub(
            scope = backgroundScope,
            target = target,
            open = { c ->
                opens += 1
                if (failOpens) flow { throw IOException("refused") }
                else FakeSocket(c).also { sockets += it }.frames
            },
            now = { testScheduler.currentTime },
        )
        runCurrent()
        return hub
    }

    private fun TestScope.record(hub: ServerEventHub): MutableList<HubEvent> {
        val seen = mutableListOf<HubEvent>()
        backgroundScope.launch { hub.events.collect { seen += it } }
        runCurrent()
        return seen
    }

    private fun payload(json: String) = CodegJson.response.parseToJsonElement(json)

    @Test
    fun `connects for the selected server, and refreshes once ready`() = runTest {
        val target = MutableStateFlow<ServerConnection?>(conn())
        val hub = hub(target)
        val seen = record(hub)
        assertEquals(1, sockets.size)
        assertFalse(hub.connected.value)
        sockets[0].push(StreamFrame.Ready)
        runCurrent()
        assertTrue(hub.connected.value)
        assertEquals(listOf<HubEvent>(HubEvent.Refresh), seen)
    }

    @Test
    fun `firehose frames pass on, the attach protocol's do not`() = runTest {
        val hub = hub(MutableStateFlow(conn()))
        val seen = record(hub)
        val skills = payload("""{"kinds":["links"],"agents":["codex"]}""")
        sockets[0].push(
            StreamFrame.Ready,
            StreamFrame.Channel(HubChannels.SKILLS_CHANGED, skills),
            StreamFrame.Pong,
            StreamFrame.Channel(HubChannels.MCP_CHANGED, JsonNull),
        )
        runCurrent()
        assertEquals(
            listOf(
                HubEvent.Refresh,
                HubEvent.Message(HubChannels.SKILLS_CHANGED, skills),
                HubEvent.Message(HubChannels.MCP_CHANGED, JsonNull),
            ),
            seen,
        )
    }

    @Test
    fun `nothing is connected without a server, or in the background`() = runTest {
        val target = MutableStateFlow<ServerConnection?>(null)
        val hub = hub(target)
        assertEquals(0, opens)
        target.value = conn()
        runCurrent()
        sockets[0].push(StreamFrame.Ready)
        runCurrent()
        assertTrue(hub.connected.value)
        // Backgrounded (the injected target goes null): the socket is closed, no reconnect.
        target.value = null
        runCurrent()
        assertTrue(sockets[0].cancelled)
        assertFalse(hub.connected.value)
        advanceTimeBy(120_000)
        assertEquals(1, opens)
    }

    @Test
    fun `another connection reconnects`() = runTest {
        val target = MutableStateFlow<ServerConnection?>(conn())
        hub(target)
        target.value = conn(token = "rotated")
        runCurrent()
        assertTrue(sockets[0].cancelled)
        assertEquals(2, sockets.size)
        assertEquals(conn(token = "rotated"), sockets[1].connection)
    }

    @Test
    fun `failed connects back off 1, 2, 5, 10, then 30 seconds`() = runTest {
        failOpens = true
        hub(MutableStateFlow(conn()))
        assertEquals(1, opens)
        val waits = listOf(1_000L, 2_000L, 5_000L, 10_000L, 30_000L, 30_000L)
        for ((i, wait) in waits.withIndex()) {
            advanceTimeBy(wait - 1)
            runCurrent()
            assertEquals("before retry ${i + 1}", i + 1, opens)
            advanceTimeBy(1)
            runCurrent()
            assertEquals("retry ${i + 1}", i + 2, opens)
        }
    }

    @Test
    fun `a connection that got ready starts the backoff over`() = runTest {
        val hub = hub(MutableStateFlow(conn()))
        val seen = record(hub)
        // Two drops before ready: 1 s, then 2 s.
        sockets[0].close()
        advanceTimeBy(1_000); runCurrent()
        sockets[1].close()
        advanceTimeBy(2_000); runCurrent()
        assertEquals(3, sockets.size)
        // This one gets ready, stays up, then drops: back to 1 s.
        sockets[2].push(StreamFrame.Ready)
        runCurrent()
        advanceTimeBy(ServerEventHub.STABLE_CONNECTION_MS)
        sockets[2].close()
        runCurrent()
        assertFalse(hub.connected.value)
        advanceTimeBy(1_000); runCurrent()
        assertEquals(4, sockets.size)
        sockets[3].push(StreamFrame.Ready)
        runCurrent()
        // Each successful (re)connect refreshes.
        assertEquals(listOf<HubEvent>(HubEvent.Refresh, HubEvent.Refresh), seen)
    }

    @Test
    fun `a connection that drops right after ready backs off like a failure, and reports each drop`() = runTest {
        val hub = hub(MutableStateFlow(conn()))
        var drops = 0
        backgroundScope.launch { hub.drops.collect { drops++ } }
        runCurrent()
        // Ready, then down at once — each time: 1 s, 2 s, 5 s, 10 s, not 1 s forever.
        for ((i, wait) in listOf(1_000L, 2_000L, 5_000L, 10_000L).withIndex()) {
            sockets[i].push(StreamFrame.Ready)
            runCurrent()
            sockets[i].close()
            runCurrent()
            advanceTimeBy(wait - 1); runCurrent()
            assertEquals("before ${wait}ms", i + 1, sockets.size)
            advanceTimeBy(1); runCurrent()
            assertEquals("after ${wait}ms", i + 2, sockets.size)
        }
        assertEquals(4, drops)
    }

    @Test
    fun `refetch triggers follow their channels and reconnects`() = runTest {
        val hub = hub(MutableStateFlow(conn()))
        sockets[0].push(StreamFrame.Ready)
        runCurrent()
        var fired = 0
        backgroundScope.launch {
            hub.refetchTriggers(setOf(HubChannels.SKILLS_CHANGED)) { changedPayloadConcerns(it.payload, AgentType.CODEX) }
                .collect { fired++ }
        }
        runCurrent()
        sockets[0].push(StreamFrame.Channel(HubChannels.MCP_CHANGED, JsonNull))
        runCurrent()
        assertEquals(0, fired)
        sockets[0].push(StreamFrame.Channel(HubChannels.SKILLS_CHANGED, payload("""{"kinds":["links"],"agents":["gemini"]}""")))
        runCurrent()
        assertEquals(0, fired)
        sockets[0].push(StreamFrame.Channel(HubChannels.SKILLS_CHANGED, payload("""{"kinds":["links"],"agents":["codex"]}""")))
        runCurrent()
        assertEquals(1, fired)
        // A reconnect: whatever was broadcast while down is lost, so refetch.
        sockets[0].close()
        advanceTimeBy(1_000); runCurrent()
        sockets[1].push(StreamFrame.Ready)
        runCurrent()
        assertEquals(2, fired)
    }

    @Test
    fun `while the socket is down a visible page polls every 30 seconds`() = runTest {
        failOpens = true
        val hub = hub(MutableStateFlow(conn()))
        var fired = 0
        backgroundScope.launch { hub.refetchTriggers(setOf(HubChannels.MCP_CHANGED)).collect { fired++ } }
        runCurrent()
        advanceTimeBy(29_999); runCurrent()
        assertEquals(0, fired)
        advanceTimeBy(1); runCurrent()
        assertEquals(1, fired)
        advanceTimeBy(30_000); runCurrent()
        assertEquals(2, fired)
    }

    @Test
    fun `while the socket is up there is no poll unless asked for`() = runTest {
        val hub = hub(MutableStateFlow(conn()))
        sockets[0].push(StreamFrame.Ready)
        runCurrent()
        var plain = 0
        var insured = 0
        backgroundScope.launch { hub.refetchTriggers(setOf(HubChannels.TASK_CHANGED)).collect { plain++ } }
        backgroundScope.launch { hub.refetchTriggers(setOf(HubChannels.TASK_CHANGED), pollWhileUpMs = 60_000).collect { insured++ } }
        runCurrent()
        advanceTimeBy(60_000); runCurrent()
        assertEquals(0, plain)
        assertEquals(1, insured)
    }

    @Test
    fun `triggers reach a page only while it is visible, plus once on coming back`() = runTest {
        val visible = MutableStateFlow(false)
        val triggers = MutableSharedFlow<Unit>(extraBufferCapacity = 8)
        var fired = 0
        backgroundScope.launch { whileVisible(visible, triggers).collect { fired++ } }
        runCurrent()
        triggers.emit(Unit); runCurrent()
        assertEquals(0, fired)
        // First shown: the page loads itself, no extra trigger.
        visible.value = true; runCurrent()
        assertEquals(0, fired)
        triggers.emit(Unit); runCurrent()
        assertEquals(1, fired)
        visible.value = false; runCurrent()
        triggers.emit(Unit); runCurrent()
        assertEquals(1, fired)
        // Back on screen: what it missed while hidden is fetched once.
        visible.value = true; runCurrent()
        assertEquals(2, fired)
    }

    @Test
    fun `a skills change concerns the agents it lists, or everyone`() {
        assertTrue(changedPayloadConcerns(payload("""{"kinds":["links"],"agents":["codex","gemini"]}"""), AgentType.CODEX))
        assertFalse(changedPayloadConcerns(payload("""{"kinds":["links"],"agents":["gemini"]}"""), AgentType.CODEX))
        assertTrue(changedPayloadConcerns(payload("""{"kinds":["store"],"agents":[]}"""), AgentType.CODEX))
        assertTrue(changedPayloadConcerns(JsonNull, AgentType.CODEX))
        assertTrue(changedPayloadConcerns(payload("""{"agents":["gemini"]}"""), null))
    }

    @Test
    fun `backoff table`() {
        assertEquals(listOf(1_000L, 2_000L, 5_000L, 10_000L, 30_000L, 30_000L), (1..6).map(::hubBackoffMs))
    }
}
