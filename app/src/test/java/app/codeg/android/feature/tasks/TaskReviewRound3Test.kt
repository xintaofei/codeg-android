package app.codeg.android.feature.tasks

import app.codeg.android.core.model.WorkTask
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
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** Regressions for the third P3/P4 review round. */
@OptIn(ExperimentalCoroutinesApi::class)
class TaskReviewRound3Test {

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

    // 1.
    @Test
    fun `a project's-default pick is confirmed again when that default became another agent, even if both clear the options`() {
        val own = obj("""{"default_agent_type":"claude_code","mode_id":"plan","config_values":{"model":"opus"}}""")
        val global = obj("{}")
        val pick = TaskSettingsDraft(3, own, global, folderDefaultAgent = "codex").withAgent(null)
        assertTrue(pick.resetsAgentOptions)
        try {
            pick.save(own, global, freshProjectDefault = "gemini")
            fail("expected a conflict: the pick would now run Gemini, not the Codex shown")
        } catch (_: TaskChangedElsewhereException) {
        }
        assertTrue(pick.save(own, global, freshProjectDefault = "codex") is TaskSettingsDraft.Save.Set)
    }

    // 2.
    private val textOnly = JsonArray(listOf(obj("""{"type":"text","text":"see"}""")))
    private val withRef = JsonArray(listOf(obj("""{"type":"text","text":"see"}"""), obj("""{"type":"resource_link","uri":"file:///a.kt"}""")))
    private fun task(blocks: JsonArray, title: String = "T") = WorkTask(
        id = 42, folderId = 3, title = title, status = WorkTaskStatus.Failed, runSeq = 1,
        config = JsonObject(mapOf("prompt_blocks" to blocks, "display_text" to JsonPrimitive("see"))),
    )

    @Test
    fun `reload waits for images being prepared, and an image finishing on a locked description waits to be discarded`() = runTest {
        val w = writes()
        val opened = task(textOnly)
        server.answer("work_task_get", json(task(withRef, title = "Desktop")))
        w.openEdit(opened)
        settle(this)
        w.updateDraft { it.withTitle("Phone") }
        w.saveEditor()
        settle(this)
        assertTrue(w.editor.value!!.conflict)
        val ready = CompletableDeferred<Unit>()
        w.attachEditorImages(1) { ready.await(); listOf(DescriptionBlocks.image("QUJD", "image/png")) }
        settle(this)
        // Reload is refused while the image is out.
        val before = server.sentTo("work_task_get").size
        w.rebaseEditor()
        settle(this)
        assertEquals(before, server.sentTo("work_task_get").size)
        ready.complete(Unit)
        settle(this)
        w.rebaseEditor()
        settle(this)
        val d = w.editor.value!!.draft
        // The description is locked now: the picked image waits, shown, and blocks the save.
        assertEquals(1, d.pendingImages.size)
        assertEquals(DraftProblem.IMAGES_PENDING, d.problem())
    }

    @Test
    fun `an image finishing after a reload locked the description goes to the waiting images, not the hidden list`() = runTest {
        val w = writes()
        val locked = task(withRef)
        server.answer("work_task_get", json(locked))
        w.openEdit(locked)
        settle(this)
        w.attachEditorImages(1) { listOf(DescriptionBlocks.image("QUJD", "image/png")) }
        settle(this)
        val d = w.editor.value!!.draft
        assertTrue(d.images.isEmpty())
        assertEquals(1, d.pendingImages.size)
        assertEquals(DraftProblem.IMAGES_PENDING, d.problem())
    }

    // 3.
    @Test
    fun `switching to an update of the desktop's pull request shows the issues it closes - here only one`() = runTest {
        val w = writes()
        val meta = obj("""{"provider":"github","owner_repo":"o/r","writeback":false,"items":[{"number":3,"title":"A"},{"number":4,"title":"B"}]}""")
        val issues = WorkTask(
            id = 42, folderId = 3, title = "Fix A and B", status = WorkTaskStatus.Review, runSeq = 3,
            worktreeFolderId = 17, filesChanged = 2, sourceKind = "forge_issue", sourceMeta = meta,
        )
        fun opened(closes: String) = issues.copy(
            sourceMeta = JsonObject(meta + obj("""{"result_pr":"https://github.com/o/r/pull/9","result_pr_number":9,"pr_closes":$closes}""")),
        )
        server.answer("work_task_get", json(opened("[4]")))
        w.requestDeliver(issues)
        settle(this)
        assertEquals(setOf(3, 4), (w.dialog.value as TaskDialog.DeliverPr).closes)
        w.confirmDialog()
        settle(this)
        val kept = w.dialog.value as TaskDialog.DeliverPr
        assertTrue(kept.intoOpen && !kept.closesEditable)
        assertEquals(setOf(4), kept.closes)

        // None closing is shown as none.
        w.dismissDialog()
        server.answer("work_task_get", json(opened("[]")))
        w.requestDeliver(issues)
        settle(this)
        w.confirmDialog()
        settle(this)
        assertEquals(emptySet<Int>(), (w.dialog.value as TaskDialog.DeliverPr).closes)
    }
}
