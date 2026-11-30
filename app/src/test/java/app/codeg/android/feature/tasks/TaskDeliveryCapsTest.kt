package app.codeg.android.feature.tasks

import app.codeg.android.core.model.WorkTask
import app.codeg.android.core.model.WorkTaskStatus
import app.codeg.android.core.network.CodegJson
import app.codeg.android.feature.settings.PanelCaps
import app.codeg.android.feature.settings.PanelServer
import app.codeg.android.feature.settings.panelConn
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The targeted check shared with iOS: a delivery's destination is the whole forge instance, a
 * rejected push's new round keeps the form, and a new photo never cuts the to-do's saved images.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TaskDeliveryCapsTest {

    private val server = PanelServer()

    private fun settle(scope: TestScope) = repeat(30) { scope.runCurrent(); Thread.sleep(5) }

    private fun json(t: WorkTask) = CodegJson.response.encodeToString(WorkTask.serializer(), t)

    private fun obj(text: String) = Json.parseToJsonElement(text).jsonObject

    private fun TestScope.writes(): TaskWrites {
        val conn = panelConn()
        val caps = PanelCaps(this, conn)
        caps.health.answer(conn, "0.50.1")
        runCurrent()
        server.answer("acp_list_agents", "[]")
        server.answer("work_task_settings_effective", "{}")
        server.answer("work_task_uncommitted_files", "[]")
        val w = TaskWrites(backgroundScope, caps.caps, server::clientFor, {})
        backgroundScope.launch { w.notices.collect { } }
        runCurrent()
        return w
    }

    /** An ordinary task's first delivery: to the project's origin. */
    private val first = WorkTask(
        id = 42, folderId = 3, title = "Fix", status = WorkTaskStatus.Review, runSeq = 3,
        worktreeFolderId = 17, filesChanged = 2, workBranch = "codeg/task-42", baseBranch = "main",
    )

    private fun gitea(port: Int) =
        """{"server_host":"forge.lan","owner_repo":"team/app","remote_url":"git@forge.lan:team/app.git","web_origin":"http://forge.lan:$port","provider":"gitea","supported":true}"""

    @Test
    fun `the same repository slug on another port of the instance is another destination - nothing is written`() = runTest {
        val w = writes()
        server.answer("work_task_get", json(first))
        server.answer("folder_forge_remote", gitea(3000), gitea(3001))
        server.answer("work_task_deliver_pr", "\"u\"")
        w.requestDeliver(first)
        settle(this)
        w.confirmDialog()
        settle(this)
        assertTrue(server.sentTo("work_task_deliver_pr").isEmpty())
        val kept = w.dialog.value as TaskDialog.DeliverPr
        assertTrue(kept.error is DeliveryChangedException)
        val now = (kept.remote as RemoteRead.Ready).remote!!
        assertEquals("http://forge.lan:3001/team/app", destinationLabel(now))
        // Confirmed again on the destination now shown: sent.
        w.confirmDialog()
        settle(this)
        assertEquals(1, server.sentTo("work_task_deliver_pr").size)
    }

    @Test
    fun `a rejected push that moved the task to the next round keeps the form, rebound to that round`() = runTest {
        val w = writes()
        val pr = first.copy(
            sourceKind = "forge_pr",
            sourceMeta = obj("""{"provider":"github","owner_repo":"o/r","number":12,"head_ref":"feat","writeback":false}"""),
        )
        val next = pr.copy(runSeq = 4)
        // The guard's read (round 3); the read after the failure (round 4, back in review); the retry's.
        server.answer("work_task_get", json(pr), json(next))
        server.answer("work_task_set_writeback", "null")
        server.answer("work_task_deliver_pr", PanelServer.dbError("validation error: push rejected: non-fast-forward"), "\"u\"")
        w.requestDeliver(pr)
        settle(this)
        w.editDialog { (it as TaskDialog.DeliverPr).copy(markDone = false) }
        w.confirmDialog()
        settle(this)
        val kept = w.dialog.value as TaskDialog.DeliverPr
        assertTrue(kept.error is DeliveryRoundAdvancedException)
        assertEquals(4, kept.task.runSeq)
        assertFalse(kept.markDone)
        w.confirmDialog()
        settle(this)
        val sent = server.sentTo("work_task_deliver_pr")
        assertEquals(2, sent.size)
        assertTrue(sent.last().body.contains("\"expectRunSeq\":4"))
        assertTrue(sent.last().body.contains("\"markDone\":false"))
    }

    private fun shot(kib: Int) = DescriptionBlocks.image("A".repeat(kib * 1024 * 4 / 3), "image/png")

    @Test
    fun `a new photo never cuts the to-do's saved screenshots - only the new pick is capped`() = runTest {
        val w = writes()
        val a = shot(600)
        val b = shot(800)
        val chat = first.copy(
            status = WorkTaskStatus.Failed, conversationId = null,
            config = JsonObject(
                mapOf(
                    "prompt_blocks" to JsonArray(listOf(obj("""{"type":"text","text":"see"}"""), a, b)),
                    "display_text" to JsonPrimitive("see"),
                ),
            ),
        )
        server.answer("work_task_get", json(chat))
        w.openEdit(chat)
        settle(this)
        w.attachEditorImages(1) { listOf(shot(100)) }
        settle(this)
        val state = w.editor.value!!
        assertEquals(listOf(a, b, shot(100)), state.draft.images)
        assertFalse(state.imagesTrimmed)
        // A pick over what is left for new images is left out, said — the saved ones stay.
        w.attachEditorImages(1) { listOf(shot(1300)) }
        settle(this)
        assertEquals(listOf(a, b, shot(100)), w.editor.value!!.draft.images)
        assertTrue(w.editor.value!!.imagesTrimmed)
    }
}
