package app.codeg.android.feature.tasks

import app.codeg.android.core.data.CapabilityState
import app.codeg.android.core.data.FeatureUnavailableException
import app.codeg.android.core.model.WorkTask
import app.codeg.android.core.model.WorkTaskConversationSelection
import app.codeg.android.core.model.WorkTaskStatus
import app.codeg.android.core.network.CodegJson
import app.codeg.android.feature.settings.PanelCaps
import app.codeg.android.feature.settings.PanelServer
import app.codeg.android.feature.settings.panelConn
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

/**
 * The board's writes against a fake server (sync plan §3.6, §6.1 "看板跨轮确认" / "看板并发编辑",
 * §2.2 rule 3): each re-reads its task and compares before sending, carries the version-gated
 * fields only where the version is known to take them, pauses while it is not, and never lands
 * on a server or session other than the one it was opened on.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TaskWritesTest {

    private val server = PanelServer()
    private var written = 0

    private fun settle(scope: TestScope) = repeat(30) { scope.runCurrent(); Thread.sleep(5) }

    private fun json(t: WorkTask) = CodegJson.response.encodeToString(WorkTask.serializer(), t)

    private fun running(runSeq: Int) = WorkTask(id = 42, folderId = 3, title = "Fix", status = WorkTaskStatus.Running, runSeq = runSeq, conversationId = 9, worktreeFolderId = 17)

    private class Harness(val caps: PanelCaps, val writes: TaskWrites, val notices: MutableList<TaskNotice>, val nav: MutableList<TaskNavigation>)

    private fun TestScope.harness(version: String?, beforeSend: suspend (TaskAction) -> Unit = {}): Harness {
        val conn = panelConn()
        val caps = PanelCaps(this, conn)
        if (version != null) caps.health.answer(conn, version)
        runCurrent()
        val writes = TaskWrites(backgroundScope, caps.caps, server::clientFor, { written++ }, beforeSend)
        val notices = mutableListOf<TaskNotice>()
        val nav = mutableListOf<TaskNavigation>()
        backgroundScope.launch { writes.notices.collect { notices += it } }
        backgroundScope.launch { writes.navigation.collect { nav += it } }
        runCurrent()
        return Harness(caps, writes, notices, nav)
    }

    // region Cancel across rounds

    @Test
    fun `cancel scenario 1 - the re-read shows round N+1, so no cancel is sent (0_49_0 and 0_50_0)`() {
        for (version in listOf("0.49.0", "0.50.0")) runTest {
            server.sent.clear()
            val h = harness(version)
            server.answer("work_task_get", json(running(4)))
            assertTrue(h.writes.requestCancel(running(3)))
            h.writes.confirmDialog()
            settle(this)
            assertEquals(version, 1, server.sentTo("work_task_get").size)
            assertTrue(version, server.sentTo("work_task_cancel").isEmpty())
            assertNull(h.writes.dialog.value)
            assertEquals(listOf<TaskNotice>(TaskNotice.ChangedElsewhere), h.notices)
        }
    }

    @Test
    fun `cancel scenario 1 counterfactual - the same round is canceled, with expectRunSeq only from 0_50_0`() {
        for ((version, expect) in listOf("0.50.0" to true, "0.49.0" to false)) runTest {
            server.sent.clear()
            val h = harness(version)
            server.answer("work_task_get", json(running(3)))
            server.answer("work_task_cancel", "null")
            h.writes.requestCancel(running(3))
            h.writes.editDialog { (it as TaskDialog.Cancel).copy(reason = " wrong approach ") }
            h.writes.confirmDialog()
            settle(this)
            val body = server.sentTo("work_task_cancel").single().body
            assertEquals(version, expect, body.contains("\"expectRunSeq\":3"))
            assertTrue(body.contains("\"reason\":\"wrong approach\""))
            assertTrue(body.contains("\"deleteWorktree\":false"))
            assertTrue(h.notices.isEmpty())
        }
    }

    @Test
    fun `cancel scenario 2 - a round started after the compare is still asked for round N (0_50_0)`() = runTest {
        // The server would refuse it (`RAN_AGAIN`); the client's part is to name the round it showed.
        val h = harness("0.50.0", beforeSend = { server.answer("work_task_get", json(running(4))) })
        server.answer("work_task_get", json(running(3)))
        server.answer("work_task_cancel", "null")
        h.writes.requestCancel(running(3))
        h.writes.confirmDialog()
        settle(this)
        assertTrue(server.sentTo("work_task_cancel").single().body.contains("\"expectRunSeq\":3"))
    }

    @Test
    fun `a second tap while the cancel is out sends nothing more`() = runTest {
        val h = harness("0.50.1")
        val gate = CompletableDeferred<Unit>().also { server.gates["work_task_get"] = it }
        server.answer("work_task_get", json(running(3)))
        server.answer("work_task_cancel", "null")
        h.writes.requestCancel(running(3))
        h.writes.confirmDialog()
        settle(this)
        h.writes.confirmDialog()
        h.writes.dismissDialog()
        assertTrue(h.writes.dialog.value?.sending == true)
        gate.complete(Unit)
        settle(this)
        assertEquals(1, server.sentTo("work_task_cancel").size)
    }

    // endregion

    // region Gating

    @Test
    fun `while the version is unknown no board write is sent at all - not even its re-read`() = runTest {
        val h = harness(version = null)
        server.answer("work_task_get", json(running(3)))
        h.writes.requestCancel(running(3))
        h.writes.confirmDialog()
        h.writes.start(running(3).copy(status = WorkTaskStatus.Todo))
        settle(this)
        assertTrue(server.sent.isEmpty())
        val failure = h.notices.filterIsInstance<TaskNotice.Failed>().first().error as FeatureUnavailableException
        assertEquals(CapabilityState.UNKNOWN, failure.state)
    }

    @Test
    fun `below the minimum nothing is sent`() = runTest {
        val h = harness("0.45.0")
        server.answer("work_task_get", json(running(3)))
        h.writes.requestDelete(running(3))
        h.writes.confirmDialog()
        settle(this)
        assertTrue(server.sent.isEmpty())
        assertEquals(CapabilityState.UNSUPPORTED, h.writes.writable())
    }

    @Test
    fun `a new server closes the open confirmation, and its confirm never reaches either server`() = runTest {
        val h = harness("0.50.1")
        server.answer("work_task_get", json(running(3)))
        h.writes.requestCancel(running(3))
        assertNotNull(h.writes.dialog.value)
        h.caps.connections.value = panelConn(id = "p2", url = "https://b")
        runCurrent()
        assertNull(h.writes.dialog.value)
        h.writes.confirmDialog()
        settle(this)
        assertTrue(server.sent.isEmpty())
    }

    @Test
    fun `a server change while the re-read is out drops it - no cancel is sent`() = runTest {
        val h = harness("0.50.1")
        val gate = CompletableDeferred<Unit>().also { server.gates["work_task_get"] = it }
        server.answer("work_task_get", json(running(3)))
        server.answer("work_task_cancel", "null")
        h.writes.requestCancel(running(3))
        h.writes.confirmDialog()
        settle(this)
        h.caps.connections.value = panelConn(token = "rotated")
        runCurrent()
        gate.complete(Unit)
        settle(this)
        assertTrue(server.sentTo("work_task_cancel").isEmpty())
    }

    // endregion

    // region Edit

    private val editable = WorkTaskFixtures.full.copy(status = WorkTaskStatus.Failed, conversationId = null, conversationSelection = null)

    @Test
    fun `an edit of the title only sends selectionUntouched true on 0_48 and never the displayed selection`() = runTest {
        val h = harness("0.48.0")
        // The desktop changed the model since the phone opened the editor.
        val fresh = editable.copy(config = kotlinx.serialization.json.JsonObject(editable.config + ("config_values" to kotlinx.serialization.json.JsonObject(mapOf("model" to kotlinx.serialization.json.JsonPrimitive("sonnet"))))))
        server.answer("work_task_get", json(fresh))
        server.answer("work_task_update", json(fresh))
        server.answer("acp_list_agents", "[]")
        h.writes.openEdit(editable)
        settle(this)
        h.writes.updateDraft { it.withTitle("Renamed") }
        h.writes.saveEditor()
        settle(this)
        val body = server.sentTo("work_task_update").single().body
        assertTrue(body.contains("\"selectionUntouched\":true"))
        assertTrue(body.contains("\"selectionReset\":false"))
        assertTrue(body.contains("\"model\":\"sonnet\""))
        assertFalse(body.contains("\"model\":\"opus\""))
        assertNull(h.writes.editor.value)
    }

    @Test
    fun `an edit on 0_47 sends no selection flags`() = runTest {
        val h = harness("0.47.0")
        server.answer("work_task_get", json(editable))
        server.answer("work_task_update", json(editable))
        server.answer("acp_list_agents", "[]")
        h.writes.openEdit(editable)
        settle(this)
        h.writes.updateDraft { it.withTitle("Renamed") }
        h.writes.saveEditor()
        settle(this)
        assertFalse(server.sentTo("work_task_update").single().body.contains("selection"))
    }

    @Test
    fun `an edit whose field changed elsewhere keeps the draft and sends nothing`() = runTest {
        val h = harness("0.50.1")
        server.answer("work_task_get", json(editable.copy(title = "Desktop title")))
        server.answer("acp_list_agents", "[]")
        h.writes.openEdit(editable)
        settle(this)
        h.writes.updateDraft { it.withTitle("Phone title") }
        h.writes.saveEditor()
        settle(this)
        assertTrue(server.sentTo("work_task_update").isEmpty())
        val state = h.writes.editor.value!!
        assertTrue(state.conflict)
        assertEquals("Phone title", state.draft.title)
        // Reload carries the change over onto what is there now; the next save is knowing.
        h.writes.rebaseEditor()
        settle(this)
        server.answer("work_task_update", json(editable))
        h.writes.saveEditor()
        settle(this)
        assertTrue(server.sentTo("work_task_update").single().body.contains("\"title\":\"Phone title\""))
    }

    // endregion

    // region Delete, start, conversation

    @Test
    fun `a delete keeps the row, marked pending, until a newer list`() = runTest {
        val h = harness("0.50.1")
        val todo = running(0).copy(status = WorkTaskStatus.Todo, worktreeFolderId = null)
        server.answer("work_task_get", json(todo))
        server.answer("work_task_delete", "null")
        h.writes.requestDelete(todo)
        h.writes.confirmDialog()
        settle(this)
        assertEquals("""{"id":42,"deleteWorktree":false}""", server.sentTo("work_task_delete").single().body)
        assertTrue(42 in h.writes.pending.value)
        assertEquals(listOf<TaskNavigation>(TaskNavigation.Deleted(42)), h.nav)
        h.writes.onListUpdated(Instant.now().plusSeconds(1))
        assertFalse(42 in h.writes.pending.value)
    }

    @Test
    fun `start re-reads and does not start a to-do claimed meanwhile`() = runTest {
        val h = harness("0.50.1")
        val todo = running(0).copy(status = WorkTaskStatus.Todo)
        server.answer("work_task_get", json(todo.copy(status = WorkTaskStatus.Queued, runSeq = 1)))
        h.writes.start(todo)
        settle(this)
        assertTrue(server.sentTo("work_task_start").isEmpty())
        assertEquals(listOf<TaskNotice>(TaskNotice.ChangedElsewhere), h.notices)
    }

    @Test
    fun `opening the conversation follows the server's current binding`() = runTest {
        val h = harness("0.48.0")
        // 0.48+: no selection means none to open, whatever conversation_id still says.
        server.answer("work_task_get", json(running(3).copy(status = WorkTaskStatus.Review)))
        h.writes.openConversation(running(3).copy(status = WorkTaskStatus.Review))
        settle(this)
        assertEquals(listOf<TaskNotice>(TaskNotice.NoConversation), h.notices)
        server.answer("work_task_get", json(running(3).copy(status = WorkTaskStatus.Review, conversationSelection = WorkTaskConversationSelection(conversationId = 77))))
        h.writes.openConversation(running(3).copy(status = WorkTaskStatus.Review))
        settle(this)
        assertEquals(listOf<TaskNavigation>(TaskNavigation.OpenConversation(77, 42)), h.nav)
        h.writes.openConversation(running(3).copy(status = WorkTaskStatus.Preparing))
        settle(this)
        assertEquals(TaskNotice.ConversationStarting, h.notices.last())
    }

    @Test
    fun `below 0_48 the conversation is the task's conversation_id`() {
        val t = running(3)
        assertEquals(9, conversationToOpen(t, CapabilityState.UNSUPPORTED))
        assertEquals(9, conversationToOpen(t, CapabilityState.UNKNOWN))
        assertNull(conversationToOpen(t, CapabilityState.SUPPORTED))
    }

    // endregion
}
