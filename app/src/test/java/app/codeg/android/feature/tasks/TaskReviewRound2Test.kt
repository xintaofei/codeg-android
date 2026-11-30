package app.codeg.android.feature.tasks

import app.codeg.android.core.model.WorkTask
import app.codeg.android.core.model.WorkTaskStatus
import app.codeg.android.core.model.WorkTaskTemplate
import app.codeg.android.core.network.CodegJson
import app.codeg.android.feature.settings.PanelCaps
import app.codeg.android.feature.settings.PanelServer
import app.codeg.android.feature.settings.panelConn
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.time.Instant

/** Regressions for the second P3/P4 review round. */
@OptIn(ExperimentalCoroutinesApi::class)
class TaskReviewRound2Test {

    private val server = PanelServer()

    private fun settle(scope: TestScope) = repeat(30) { scope.runCurrent(); Thread.sleep(5) }

    private fun json(t: WorkTask) = CodegJson.response.encodeToString(WorkTask.serializer(), t)

    private fun list(vararg t: WorkTask) = CodegJson.response.encodeToString(ListSerializer(WorkTask.serializer()), t.toList())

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

    private val issue = WorkTask(
        id = 42, folderId = 3, title = "Fix #12", status = WorkTaskStatus.Review, runSeq = 3,
        worktreeFolderId = 17, filesChanged = 2, workBranch = "codeg/task-42", baseBranch = "main",
        sourceKind = "forge_issue",
        sourceMeta = obj("""{"provider":"github","owner_repo":"o/r","number":12,"writeback":true}"""),
        writebackDrafts = mapOf("12" to "Fixed"),
    )

    private fun deliver(w: TaskWrites, scope: TestScope, task: WorkTask, edit: (TaskDialog.DeliverPr) -> TaskDialog.DeliverPr = { it }) {
        w.requestDeliver(task)
        settle(scope)
        w.editDialog { edit(it as TaskDialog.DeliverPr) }
        w.confirmDialog()
        settle(scope)
    }

    // 1.
    @Test
    fun `a pull request the desktop opened in the same round turns the dialog into an update of it - nothing is written first`() = runTest {
        val w = writes()
        val delivered = issue.copy(sourceMeta = JsonObject(issue.sourceMeta!! + ("result_pr" to JsonPrimitive("https://github.com/o/r/pull/9")) + ("result_pr_number" to JsonPrimitive(9))))
        server.answer("work_task_get", json(delivered))
        server.answer("work_task_set_writeback", "null")
        server.answer("work_task_deliver_pr", "\"u\"")
        deliver(w, this, issue)
        assertTrue(server.sent.none { it.path == "work_task_set_writeback" || it.path == "work_task_deliver_pr" })
        val kept = w.dialog.value as TaskDialog.DeliverPr
        assertTrue(kept.error is DeliveryChangedException)
        assertTrue(kept.intoOpen && !kept.opensOne)
        assertEquals("https://github.com/o/r/pull/9", kept.task.recordedPullRequest())
        // Confirmed again: an update of that pull request, naming nothing.
        w.confirmDialog()
        settle(this)
        assertFalse(server.sentTo("work_task_deliver_pr").single().body.contains("prTitle"))
    }

    // 3.
    @Test
    fun `after a failed delivery a reply the desktop saved since is a conflict, not the new baseline`() = runTest {
        val w = writes()
        server.answer("work_task_get", json(issue), json(issue.copy(writebackDrafts = mapOf("12" to "Desktop's newer reply"))))
        server.answer("work_task_set_writeback", "null")
        server.answer("work_task_deliver_pr", PanelServer.dbError("validation error: push rejected"))
        deliver(w, this, issue) { it.copy(writeback = it.writeback!!.withDraft(12, "Mine\r\nsecond line ")) }
        // Sent as the server stores it.
        assertTrue(server.sentTo("work_task_set_writeback").single().body.contains(""""12":"Mine\nsecond line""""))
        w.confirmDialog()
        settle(this)
        assertEquals(1, server.sentTo("work_task_set_writeback").size)
        assertEquals(1, server.sentTo("work_task_deliver_pr").size)
        val kept = w.dialog.value as TaskDialog.DeliverPr
        assertTrue(kept.error is WritebackChangedException)
        assertEquals("Desktop's newer reply", kept.writeback!!.drafts[12])
    }

    @Test
    fun `a reply is normalized as the server stores it`() {
        assertEquals("a\nb", normalizeReply("  a\r\nb\u0000 "))
        assertNull(normalizeReply(" \r\n "))
        val long = "x".repeat(8005)
        assertEquals("x".repeat(8000) + "\n\n…", normalizeReply(long))
    }

    // 4.
    private val own = obj("""{"default_agent_type":"claude_code","mode_id":"plan","config_values":{"model":"opus"}}""")
    private val global = obj("{}")

    @Test
    fun `a default-agent pick is confirmed again when the project's default or the stored options changed`() {
        val pick = TaskSettingsDraft(3, own, global, folderDefaultAgent = "claude_code").withAgent(null)
        assertFalse(pick.resetsAgentOptions)
        // The project's default is another agent now: the same pick would run it with Claude's options.
        try {
            pick.save(own, global, freshProjectDefault = "codex")
            fail("expected a conflict")
        } catch (_: TaskChangedElsewhereException) {
        }
        // The options the sheet said it would clear changed meanwhile.
        val change = TaskSettingsDraft(3, own, global, folderDefaultAgent = "claude_code").withAgent("codex")
        try {
            change.save(JsonObject(own + ("config_values" to obj("""{"model":"sonnet"}"""))), global, "claude_code")
            fail("expected a conflict")
        } catch (_: TaskChangedElsewhereException) {
        }
        assertTrue(change.save(own, global, "claude_code") is TaskSettingsDraft.Save.Set)
    }

    // 5.
    private val ref = JsonArray(listOf(obj("""{"type":"text","text":"see"}"""), obj("""{"type":"resource_link","uri":"file:///a.kt","name":"a.kt"}""")))

    private fun locked() = WorkTask(id = 42, folderId = 3, title = "T", status = WorkTaskStatus.Failed, runSeq = 1, config = JsonObject(mapOf("prompt_blocks" to ref, "display_text" to JsonPrimitive("see"))))

    @Test
    fun `a template brings only its title onto a description with references, and the builder never rewrites one`() {
        val tpl = WorkTaskTemplate(1, "Lint", "Run lint", obj("""{"display_text":"pnpm lint","prompt_blocks":[{"type":"text","text":"pnpm lint"}]}"""))
        val task = locked()
        val d = TaskDraft.forEdit(task).withTemplate(tpl)
        assertEquals("Run lint", d.title)
        assertFalse(DraftField.DESCRIPTION in d.touched)
        assertEquals(ref, d.updateBody(task, selectionFlags = true).draft.config["prompt_blocks"])
        // Even a draft that claims a description edit cannot rewrite it.
        assertEquals(ref, TaskDraft.forEdit(task).withDescription("x").updateBody(task, selectionFlags = true).draft.config["prompt_blocks"])
    }

    // 6.
    private val editable = WorkTask(id = 42, folderId = 3, title = "T", status = WorkTaskStatus.Todo, config = JsonObject(mapOf("base_branch" to JsonPrimitive("main"))))

    @Test
    fun `an edit of a task archived or moved since is a conflict, and a reload takes the new project's values`() {
        val failed = editable.copy(status = WorkTaskStatus.Failed)
        val archived = failed.copy(archivedAt = Instant.parse("2026-11-29T04:00:00Z"))
        assertTrue(TaskSnapshotField.STATUS in TaskDraft.forEdit(failed).withTitle("x").conflictsWith(archived))
        val moved = editable.copy(folderId = 4, config = JsonObject(mapOf("base_branch" to JsonPrimitive("develop"))))
        val draft = TaskDraft.forEdit(editable).withBaseBranch("release").withAgent(AgentChoice.Inherit)
        assertTrue(TaskSnapshotField.FOLDER_ID in draft.conflictsWith(moved))
        // A title edit alone goes to the task where it is now.
        assertTrue(TaskDraft.forEdit(editable).withTitle("x").conflictsWith(moved).isEmpty())
        val rebased = draft.rebasedOn(moved)
        assertTrue(rebased.projectMoved)
        assertEquals("develop", rebased.baseBranch)
        assertEquals(AgentChoice.Untouched, rebased.agent)
        assertFalse(DraftField.BASE_BRANCH in rebased.touched)
        // An explicit agent is the project's to keep either way.
        assertEquals(AgentChoice.Agent("codex"), TaskDraft.forEdit(editable).withAgent(AgentChoice.Agent("codex")).rebasedOn(moved).agent)
    }

    // 7.
    @Test
    fun `a reorder is checked against the column as shown when the menu opened, not a refreshed one`() = runTest {
        val w = writes()
        fun todo(id: Int) = WorkTask(id = id, folderId = 3, title = "T$id", status = WorkTaskStatus.Todo)
        val shown = listOf(todo(1), todo(2))
        // The board refreshed meanwhile (a third to-do arrived): the re-list matches the refreshed
        // column, not the one the user moved on.
        server.answer("work_task_list", list(todo(1), todo(2), todo(3)))
        server.answer("work_task_reorder", "null")
        w.move(todo(2), -1, shown)
        settle(this)
        assertTrue(server.sentTo("work_task_reorder").isEmpty())
    }

    // 8.
    @Test
    fun `a global start all stops on a to-do moved to another project meanwhile`() = runTest {
        val w = writes()
        val t = WorkTask(id = 1, folderId = 3, title = "T", status = WorkTaskStatus.Todo)
        server.answer("work_task_list", list(t.copy(folderId = 4)))
        server.answer("work_task_start_all", "1")
        w.requestStartAll(null, listOf(t))
        w.confirmBulk()
        settle(this)
        assertTrue(server.sentTo("work_task_start_all").isEmpty())
        assertEquals("{}", server.sentTo("work_task_list").single().body)
    }

    // 9.
    private fun image(uri: String) = obj("""{"type":"image","uri":"$uri"}""")

    @Test
    fun `picked images wait, shown, when a reload finds the description now holds a reference`() {
        val opened = editable.copy(status = WorkTaskStatus.Failed, config = JsonObject(mapOf("prompt_blocks" to JsonArray(listOf(obj("""{"type":"text","text":"see"}"""))), "display_text" to JsonPrimitive("see"))))
        val draft = TaskDraft.forEdit(opened).withImages(listOf(image("phone")))
        val desktop = opened.copy(config = JsonObject(mapOf("prompt_blocks" to ref, "display_text" to JsonPrimitive("see"))))
        val rebased = draft.rebasedOn(desktop)
        assertFalse(rebased.descriptionEditable)
        assertEquals(listOf(image("phone")), rebased.pendingImages)
        assertEquals(DraftProblem.IMAGES_PENDING, rebased.problem())
        // Discarded knowingly: the save goes ahead, the reference stays.
        val saved = rebased.discardPendingImages()
        assertNull(saved.problem())
        assertEquals(ref, saved.updateBody(desktop, selectionFlags = true).draft.config["prompt_blocks"])
    }
}
