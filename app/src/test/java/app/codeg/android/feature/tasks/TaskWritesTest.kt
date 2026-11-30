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

    /** The writes' clock (ms), moved by hand. */
    private var clock = 1_000L

    private fun TestScope.harness(version: String?, beforeSend: suspend (TaskAction) -> Unit = {}): Harness {
        val conn = panelConn()
        val caps = PanelCaps(this, conn)
        if (version != null) caps.health.answer(conn, version)
        runCurrent()
        val writes = TaskWrites(backgroundScope, caps.caps, server::clientFor, { written++ }, beforeSend, clock = { clock })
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

    @Test
    fun `typing is refused while a save is out, and a retry sends exactly what is shown`() = runTest {
        val h = harness("0.50.1")
        val gate = CompletableDeferred<Unit>().also { server.gates["work_task_update"] = it }
        server.answer("work_task_get", json(editable))
        server.answer("acp_list_agents", "[]")
        server.answer("work_task_update", null, json(editable))
        h.writes.openEdit(editable)
        settle(this)
        assertTrue(h.writes.updateDraft { it.withTitle("First") })
        h.writes.saveEditor()
        settle(this)
        assertTrue(h.writes.editor.value!!.saving)
        assertFalse(h.writes.updateDraft { it.withTitle("Typed while saving") })
        assertEquals("First", h.writes.editor.value!!.draft.title)
        gate.complete(Unit)
        settle(this)
        // The save failed (a 500): the draft is as shown, and editable again.
        assertFalse(h.writes.editor.value!!.saving)
        assertTrue(h.writes.updateDraft { it.withTitle("Second") })
        h.writes.saveEditor()
        settle(this)
        assertTrue(server.sentTo("work_task_update").last().body.contains("\"title\":\"Second\""))
    }

    @Test
    fun `a draft survives a lapse in the version check and saves on the session that follows`() = runTest {
        val h = harness("0.50.1")
        server.answer("work_task_get", json(editable))
        server.answer("acp_list_agents", "[]")
        server.answer("work_task_update", json(editable))
        h.writes.openEdit(editable)
        settle(this)
        h.writes.updateDraft { it.withTitle("Kept") }
        val first = h.caps.caps.current.value.session
        // `/health` fails once (a new session, version unknown), then answers again (another one).
        h.caps.health.down = true
        h.caps.rechecks.emit(Unit)
        settle(this)
        h.writes.saveEditor()
        settle(this)
        assertTrue(server.sentTo("work_task_update").isEmpty())
        assertTrue(h.writes.editor.value!!.error is FeatureUnavailableException)
        h.caps.health.down = false
        h.caps.rechecks.emit(Unit)
        settle(this)
        assertTrue(h.caps.caps.current.value.session > first)
        assertEquals("Kept", h.writes.editor.value!!.draft.title)
        h.writes.saveEditor()
        settle(this)
        assertTrue(server.sentTo("work_task_update").single().body.contains("\"title\":\"Kept\""))
        assertNull(h.writes.editor.value)
    }

    @Test
    fun `a new to-do aimed at a project that is gone is not created`() = runTest {
        val h = harness("0.50.1")
        server.answer("list_all_folder_details", """[{"id":5,"name":"other","path":"/o","kind":"regular"}]""")
        server.answer("acp_list_agents", "[]")
        h.writes.openNew(3)
        settle(this)
        h.writes.updateDraft { it.withTitle("T").withDescription("D") }
        h.writes.saveEditor()
        settle(this)
        assertTrue(server.sentTo("work_task_create").isEmpty())
        assertEquals(DraftProblem.FOLDER_GONE, h.writes.editor.value!!.problem)
        server.answer("work_task_create", json(todo(9, folder = 5)))
        h.writes.updateDraft { it.withFolder(5) }
        h.writes.saveEditor()
        settle(this)
        assertTrue(server.sentTo("work_task_create").single().body.contains("\"folder_id\":5"))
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
        val session = h.caps.caps.current.value.session
        // A read issued before the ack does not settle it; one issued after it does.
        h.writes.onListUpdated(clock - 1, session)
        assertTrue(42 in h.writes.pending.value)
        h.writes.onListUpdated(clock, session)
        assertFalse(42 in h.writes.pending.value)
    }

    @Test
    fun `a write's pending mark settles on a read issued after it, in its own session only`() = runTest {
        // The detail page's case: its actions stay off while the mark is up.
        val h = harness("0.50.1")
        val todo = running(0).copy(status = WorkTaskStatus.Todo)
        server.answer("work_task_get", json(todo))
        server.answer("work_task_start", "null")
        h.writes.start(todo)
        settle(this)
        assertTrue(42 in h.writes.pending.value)
        val session = h.caps.caps.current.value.session
        clock += 10
        h.writes.onListUpdated(clock, session)
        assertFalse(42 in h.writes.pending.value)
        // A mark left from another session is dropped by the next read, whatever its time.
        h.writes.start(todo)
        settle(this)
        assertTrue(42 in h.writes.pending.value)
        h.writes.onListUpdated(0, session + 1)
        assertFalse(42 in h.writes.pending.value)
    }

    // endregion

    // region Reorder, moved to-dos

    private fun todo(id: Int, folder: Int = 3) = WorkTask(id = id, folderId = folder, title = "T$id", status = WorkTaskStatus.Todo, updatedAt = Instant.parse("2026-11-29T03:00:00Z"))

    private fun list(vararg t: WorkTask) = CodegJson.response.encodeToString(kotlinx.serialization.builtins.ListSerializer(WorkTask.serializer()), t.toList())

    @Test
    fun `a reorder re-lists the folder and sends only over the column as shown`() = runTest {
        val h = harness("0.50.1")
        val column = listOf(todo(1), todo(2), todo(3))
        server.answer("work_task_list", list(*column.toTypedArray()))
        server.answer("work_task_reorder", "null")
        h.writes.move(column[1], -1, column)
        settle(this)
        assertEquals("""{"folderId":3}""", server.sentTo("work_task_list").single().body)
        assertEquals("""{"folderId":3,"orderedIds":[2,1,3]}""", server.sentTo("work_task_reorder").single().body)
    }

    @Test
    fun `a reorder whose column changed since - a task left it - is not sent, the board is read again`() = runTest {
        val h = harness("0.50.1")
        val column = listOf(todo(1), todo(2), todo(3))
        server.answer("work_task_list", list(todo(1), todo(2).copy(status = WorkTaskStatus.Preparing, runSeq = 1), todo(3)))
        val before = written
        h.writes.move(column[0], 1, column)
        settle(this)
        assertTrue(server.sentTo("work_task_reorder").isEmpty())
        assertEquals(listOf<TaskNotice>(TaskNotice.ChangedElsewhere), h.notices)
        assertTrue(written > before)
        assertTrue(h.writes.pending.value.isEmpty())
    }

    @Test
    fun `start, schedule and delete stop on a to-do moved to another project meanwhile`() = runTest {
        val h = harness("0.50.1")
        val shown = todo(42)
        server.answer("work_task_get", json(shown.copy(folderId = 4)))
        h.writes.start(shown)
        settle(this)
        h.writes.requestSchedule(shown)
        h.writes.editDialog { (it as TaskDialog.Schedule).copy(at = Instant.parse("2026-12-01T09:00:00Z")) }
        h.writes.confirmDialog()
        settle(this)
        h.writes.requestDelete(shown)
        h.writes.confirmDialog()
        settle(this)
        assertTrue(server.sentTo("work_task_start").isEmpty())
        assertTrue(server.sentTo("work_task_schedule").isEmpty())
        assertTrue(server.sentTo("work_task_delete").isEmpty())
        assertEquals(3, h.notices.count { it == TaskNotice.ChangedElsewhere })
    }

    @Test
    fun `start stops on a to-do planned for later meanwhile`() = runTest {
        val h = harness("0.50.1")
        val shown = todo(42)
        server.answer("work_task_get", json(shown.copy(scheduledAt = Instant.parse("2026-12-01T09:00:00Z"))))
        h.writes.start(shown)
        settle(this)
        assertTrue(server.sentTo("work_task_start").isEmpty())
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
