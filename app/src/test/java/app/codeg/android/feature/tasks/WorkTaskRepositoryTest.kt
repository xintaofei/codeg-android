package app.codeg.android.feature.tasks

import app.codeg.android.core.data.HubChannels
import app.codeg.android.core.data.ServerConnection
import app.codeg.android.core.data.ServerEventHub
import app.codeg.android.core.model.WorkTask
import app.codeg.android.core.model.WorkTaskStatus
import app.codeg.android.core.network.CodegJson
import app.codeg.android.core.network.StreamFrame
import app.codeg.android.feature.settings.PanelCaps
import app.codeg.android.feature.settings.PanelServer
import app.codeg.android.feature.settings.panelConn
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.consumeAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonElement
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The board's rows (appendix E §E.7.1 item 9, sync plan §3.3): `task://changed` refreshes the
 * whole list, debounced, one request at a time; a `deleted` event drops its row at once and an
 * older list cannot bring it back; an answer for another server session is dropped; and the
 * board's cadence is 30 s while the socket is down, 60 s while it is up.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class WorkTaskRepositoryTest {

    private val server = PanelServer()

    private fun settle(scope: TestScope) = repeat(30) { scope.runCurrent(); Thread.sleep(5) }

    private fun list(vararg ids: Int) = CodegJson.response.encodeToString(
        ListSerializer(WorkTask.serializer()),
        ids.map { WorkTask(id = it, folderId = 1, title = "T$it", status = WorkTaskStatus.Todo) },
    )

    private class Harness(val caps: PanelCaps, val repo: WorkTaskRepository, val changes: MutableSharedFlow<JsonElement>, val triggers: MutableSharedFlow<Unit>)

    private fun TestScope.harness(version: String? = "0.50.1"): Harness {
        val conn = panelConn()
        val caps = PanelCaps(this, conn)
        if (version != null) caps.health.answer(conn, version)
        runCurrent()
        server.answer("list_all_folder_details", "[]")
        val changes = MutableSharedFlow<JsonElement>(extraBufferCapacity = 16)
        val triggers = MutableSharedFlow<Unit>(extraBufferCapacity = 16)
        val repo = WorkTaskRepository(
            scope = backgroundScope,
            capabilities = caps.caps,
            clientFor = server::clientFor,
            changes = changes,
            triggers = { _ -> triggers },
            now = { testScheduler.currentTime },
        )
        runCurrent()
        return Harness(caps, repo, changes, triggers)
    }

    private fun payload(s: String) = CodegJson.response.parseToJsonElement(s)

    @Test
    fun `becoming visible loads at once`() = runTest {
        val h = harness()
        server.answer("work_task_list", list(1, 2))
        h.repo.setVisible("board", true)
        settle(this)
        assertEquals(listOf(1, 2), h.repo.state.value.tasks?.map { it.id })
        assertEquals("""{}""", server.sentTo("work_task_list").single().body)
    }

    @Test
    fun `a burst of events is one list request after the debounce`() = runTest {
        val h = harness()
        server.answer("work_task_list", list(1))
        h.repo.setVisible("board", true)
        settle(this)
        server.sent.clear()
        repeat(5) {
            h.triggers.emit(Unit)
            advanceTimeBy(100)
            runCurrent()
        }
        assertTrue(server.sentTo("work_task_list").isEmpty())
        advanceTimeBy(WorkTaskRepository.DEBOUNCE_MS + 1)
        settle(this)
        assertEquals(1, server.sentTo("work_task_list").size)
    }

    @Test
    fun `a steady stream still refreshes within the 2 s cap`() = runTest {
        val h = harness()
        server.answer("work_task_list", list(1))
        h.repo.setVisible("board", true)
        settle(this)
        server.sent.clear()
        repeat(12) {
            h.triggers.emit(Unit)
            advanceTimeBy(200)
            runCurrent()
        }
        settle(this)
        assertTrue(server.sentTo("work_task_list").isNotEmpty())
    }

    @Test
    fun `a trigger while a list is out runs one more after it, never two at once`() = runTest {
        val h = harness()
        server.answer("work_task_list", list(1), list(1, 2))
        h.repo.setVisible("board", true)
        val gate = CompletableDeferred<Unit>().also { server.gates["work_task_list"] = it }
        settle(this)
        h.repo.refreshNow()
        h.repo.refreshNow()
        settle(this)
        assertEquals(1, server.sentTo("work_task_list").size)
        gate.complete(Unit)
        settle(this)
        advanceTimeBy(WorkTaskRepository.DEBOUNCE_MAX_MS)
        settle(this)
        assertEquals(2, server.sentTo("work_task_list").size)
        assertEquals(listOf(1, 2), h.repo.state.value.tasks?.map { it.id })
    }

    @Test
    fun `a deleted event drops the row at once, and a list already out cannot bring it back`() = runTest {
        val h = harness()
        server.answer("work_task_list", list(1, 2))
        h.repo.setVisible("board", true)
        settle(this)
        val deletions = mutableListOf<Int>()
        backgroundScope.launch { h.repo.deletions.collect { deletions += it } }
        runCurrent()
        // A list goes out (still showing 2), then the delete event lands before it answers.
        val gate = CompletableDeferred<Unit>().also { server.gates["work_task_list"] = it }
        h.repo.refreshNow()
        settle(this)
        h.changes.emit(payload("""{"kind":"deleted","id":2}"""))
        settle(this)
        assertEquals(listOf(1), h.repo.state.value.tasks?.map { it.id })
        assertEquals(listOf(2), deletions)
        gate.complete(Unit)
        settle(this)
        assertEquals(listOf(1), h.repo.state.value.tasks?.map { it.id })
    }

    @Test
    fun `an answer for the server before a switch is dropped`() = runTest {
        val h = harness()
        server.answer("work_task_list", list(1, 2))
        h.repo.setVisible("board", true)
        val gate = CompletableDeferred<Unit>().also { server.gates["work_task_list"] = it }
        settle(this)
        val other = panelConn(id = "p2", url = "https://b")
        server.answer("work_task_list", list(9), baseUrl = "https://b")
        server.answer("list_all_folder_details", "[]", baseUrl = "https://b")
        h.caps.connections.value = other
        runCurrent()
        // Nothing of the first server is left; the second's own list may already be in.
        assertTrue(h.repo.state.value.tasks.orEmpty().none { it.id == 1 || it.id == 2 })
        gate.complete(Unit)
        settle(this)
        h.caps.health.answer(other, "0.50.1")
        settle(this)
        assertTrue(h.repo.state.value.tasks.orEmpty().none { it.id == 1 || it.id == 2 })
    }

    @Test
    fun `nothing is listed on a server too old for the board`() = runTest {
        val h = harness("0.45.0")
        server.answer("work_task_list", list(1))
        h.repo.setVisible("board", true)
        settle(this)
        assertTrue(server.sentTo("work_task_list").isEmpty())
    }

    @Test
    fun `the board's cadence - 30 s polls while the socket is down, 60 s while it is up, events in between`() = runTest {
        val socket = Channel<StreamFrame>(Channel.UNLIMITED)
        val target = MutableStateFlow<ServerConnection?>(panelConn())
        val hub = ServerEventHub(
            scope = backgroundScope,
            target = target,
            open = { _ -> socket.consumeAsFlow() },
            now = { testScheduler.currentTime },
        )
        val visible = MutableStateFlow(true)
        var fired = 0
        backgroundScope.launch { WorkTaskRepository.boardTriggers(hub, visible).collect { fired++ } }
        runCurrent()
        // Down: every 30 s.
        advanceTimeBy(30_000); runCurrent()
        assertEquals(1, fired)
        // Up (`__ready__` is itself a refresh), then every 60 s.
        socket.trySend(StreamFrame.Ready); runCurrent()
        assertEquals(2, fired)
        advanceTimeBy(59_999); runCurrent()
        assertEquals(2, fired)
        advanceTimeBy(1); runCurrent()
        assertEquals(3, fired)
        // A task event triggers; another channel does not.
        socket.trySend(StreamFrame.Channel(HubChannels.TASK_CHANGED, payload("""{"kind":"upsert","id":1}"""))); runCurrent()
        assertEquals(4, fired)
        socket.trySend(StreamFrame.Channel(HubChannels.MCP_CHANGED, payload("{}"))); runCurrent()
        assertEquals(4, fired)
        // Hidden: nothing reaches the board.
        visible.value = false; runCurrent()
        advanceTimeBy(120_000); runCurrent()
        assertEquals(4, fired)
    }

    @Test
    fun `the project list is read again on pull to refresh and on coming back to a board`() = runTest {
        val h = harness()
        server.answer("work_task_list", list(1))
        h.repo.setVisible("board", true)
        settle(this)
        assertEquals(1, server.sentTo("list_all_folder_details").size)
        // An event's refresh keeps the list it has.
        h.triggers.emit(Unit)
        advanceTimeBy(WorkTaskRepository.DEBOUNCE_MAX_MS)
        settle(this)
        assertEquals(2, server.sentTo("work_task_list").size)
        assertEquals(1, server.sentTo("list_all_folder_details").size)
        h.repo.refreshNow()
        settle(this)
        assertEquals(2, server.sentTo("list_all_folder_details").size)
        h.repo.setVisible("board", false)
        h.repo.setVisible("project tab", true)
        advanceTimeBy(WorkTaskRepository.DEBOUNCE_MAX_MS)
        settle(this)
        assertEquals(3, server.sentTo("list_all_folder_details").size)
    }

    @Test
    fun `the list stamps when its request went out`() = runTest {
        val h = harness()
        server.answer("work_task_list", list(1))
        advanceTimeBy(5_000)
        h.repo.setVisible("board", true)
        settle(this)
        assertEquals(5_000L, h.repo.state.value.listedAt)
    }
}
