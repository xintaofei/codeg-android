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
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P4 delivery (sync plan §3.6 "看板 P4：交付 PR", §6.1): a task with a source thread stores its
 * comment first — `work_task_set_writeback` with the round shown — and is delivered only once that
 * landed, with `expectRunSeq` from 0.50.0; a task without one sends no writeback at all. The
 * comment carries only what the user changed over what the server has now.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TaskDeliverWritesTest {

    private val server = PanelServer()

    private fun settle(scope: TestScope) = repeat(30) { scope.runCurrent(); Thread.sleep(5) }

    private fun json(t: WorkTask) = CodegJson.response.encodeToString(WorkTask.serializer(), t)

    private fun meta(vararg pairs: Pair<String, Any>) = JsonObject(
        pairs.associate { (k, v) ->
            k to when (v) {
                is Int -> JsonPrimitive(v)
                is Boolean -> JsonPrimitive(v)
                is JsonArray -> v
                else -> JsonPrimitive(v.toString())
            }
        },
    )

    /** A pull request's task in review: its only acceptance is delivering back. */
    private val prTask = WorkTask(
        id = 42, folderId = 3, title = "Review #12", status = WorkTaskStatus.Review, runSeq = 3,
        worktreeFolderId = 17, filesChanged = 2, workBranch = "codeg/task-42", baseBranch = "main",
        sourceKind = "forge_pr",
        sourceMeta = meta("provider" to "github", "owner_repo" to "o/r", "number" to 12, "head_ref" to "feat", "writeback" to true),
        writebackDrafts = mapOf("12" to "Fixed the null check"),
    )

    /** An ordinary task delivered once and kept in review: no thread, pushes into its pull request. */
    private val ordinary = prTask.copy(
        sourceKind = null, sourceMeta = null, writebackDrafts = null,
        delivery = meta("provider" to "github", "owner_repo" to "o/r", "pr_url" to "https://github.com/o/r/pull/5"),
    )

    private class Harness(val writes: TaskWrites, val notices: MutableList<TaskNotice>)

    private fun TestScope.harness(version: String): Harness {
        val conn = panelConn()
        val caps = PanelCaps(this, conn)
        caps.health.answer(conn, version)
        runCurrent()
        val writes = TaskWrites(backgroundScope, caps.caps, server::clientFor, {})
        val notices = mutableListOf<TaskNotice>()
        backgroundScope.launch { writes.notices.collect { notices += it } }
        runCurrent()
        server.answer("work_task_settings_effective", """{"delete_worktree_default":true}""")
        server.answer("work_task_uncommitted_files", "[]")
        return Harness(writes, notices)
    }

    private fun deliver(h: Harness, scope: TestScope, task: WorkTask, edit: (TaskDialog.DeliverPr) -> TaskDialog.DeliverPr = { it }) {
        h.writes.requestDeliver(task)
        settle(scope)
        h.writes.editDialog { edit(it as TaskDialog.DeliverPr) }
        h.writes.confirmDialog()
        settle(scope)
    }

    private fun index(route: String) = server.sent.indexOfFirst { it.path == route }

    @Test
    fun `a task with a source thread stores its comment for the round shown, then delivers it with expectRunSeq`() = runTest {
        val h = harness("0.50.0")
        server.answer("work_task_get", json(prTask))
        server.answer("work_task_set_writeback", "null")
        server.answer("work_task_deliver_pr", "\"https://github.com/o/r/pull/12\"")
        deliver(h, this, prTask)
        assertTrue(index("work_task_set_writeback") in 0 until index("work_task_deliver_pr"))
        // Untouched: the switch and the reply go back as the server has them.
        assertEquals("""{"id":42,"runSeq":3,"writeback":true,"drafts":{"12":"Fixed the null check"}}""", server.sentTo("work_task_set_writeback").single().body)
        // A push back names nothing; the worktree goes with a delivery that finishes the task.
        assertEquals("""{"id":42,"draft":false,"deleteWorktree":true,"markDone":true,"expectRunSeq":3}""", server.sentTo("work_task_deliver_pr").single().body)
        assertNull(h.writes.dialog.value)
        assertEquals(TaskNotice.Delivered("https://github.com/o/r/pull/12", pushBack = true, intoOpen = false, mergeRequests = false), h.notices.single())
    }

    @Test
    fun `below 0_50_0 the delivery carries no expectRunSeq`() = runTest {
        val h = harness("0.49.0")
        server.answer("work_task_get", json(prTask))
        server.answer("work_task_set_writeback", "null")
        server.answer("work_task_deliver_pr", "\"u\"")
        deliver(h, this, prTask)
        assertFalse(server.sentTo("work_task_deliver_pr").single().body.contains("expectRunSeq"))
        assertTrue(server.sentTo("work_task_set_writeback").single().body.contains("\"runSeq\":3"))
    }

    @Test
    fun `an edited reply and a closed comment go out as the user left them`() = runTest {
        val h = harness("0.50.1")
        server.answer("work_task_get", json(prTask))
        server.answer("work_task_set_writeback", "null")
        server.answer("work_task_deliver_pr", "\"u\"")
        deliver(h, this, prTask) { it.copy(writeback = it.writeback!!.withDraft(12, "  Rewritten reply  ")) }
        assertEquals("""{"id":42,"runSeq":3,"writeback":true,"drafts":{"12":"Rewritten reply"}}""", server.sentTo("work_task_set_writeback").last().body)
        deliver(h, this, prTask) { it.copy(writeback = it.writeback!!.withEnabled(false)) }
        assertEquals("""{"id":42,"runSeq":3,"writeback":false,"drafts":{"12":"Fixed the null check"}}""", server.sentTo("work_task_set_writeback").last().body)
    }

    @Test
    fun `a failed writeback delivers nothing and keeps the dialog`() = runTest {
        val h = harness("0.50.1")
        server.answer("work_task_get", json(prTask))
        server.answer("work_task_set_writeback", PanelServer.dbError("validation error: the task changed since this dialog opened"))
        server.answer("work_task_deliver_pr", "\"u\"")
        deliver(h, this, prTask) { it.copy(writeback = it.writeback!!.withDraft(12, "mine")) }
        assertEquals(1, server.sentTo("work_task_set_writeback").size)
        assertTrue(server.sentTo("work_task_deliver_pr").isEmpty())
        val kept = h.writes.dialog.value as TaskDialog.DeliverPr
        assertTrue(kept.error != null)
        assertEquals("mine", kept.writeback!!.drafts[12])
    }

    @Test
    fun `a comment the desktop changed since it was shown is not written - the dialog shows the server's and asks again`() = runTest {
        val h = harness("0.50.1")
        server.answer("work_task_get", json(prTask.copy(writebackDrafts = mapOf("12" to "Desktop's reply"))))
        server.answer("work_task_set_writeback", "null")
        server.answer("work_task_deliver_pr", "\"u\"")
        deliver(h, this, prTask) { it.copy(writeback = it.writeback!!.withDraft(12, "phone reply")) }
        assertTrue(server.sentTo("work_task_set_writeback").isEmpty())
        assertTrue(server.sentTo("work_task_deliver_pr").isEmpty())
        val kept = h.writes.dialog.value as TaskDialog.DeliverPr
        assertTrue(kept.error is WritebackChangedException)
        // The server's reply is what is shown now (the phone's edit was to the same reply).
        assertEquals("Desktop's reply", kept.writeback!!.drafts[12])
        assertTrue(h.notices.isEmpty())
        // Confirmed again, what is on screen goes out.
        h.writes.confirmDialog()
        settle(this)
        assertTrue(server.sentTo("work_task_set_writeback").single().body.contains("Desktop's reply"))
        assertEquals(1, server.sentTo("work_task_deliver_pr").size)
    }

    @Test
    fun `a switch the desktop turned on since is shown before anything is posted, even untouched here`() = runTest {
        val h = harness("0.50.1")
        val off = prTask.copy(sourceMeta = JsonObject(prTask.sourceMeta!! + ("writeback" to JsonPrimitive(false))))
        server.answer("work_task_get", json(prTask))
        server.answer("work_task_set_writeback", "null")
        server.answer("work_task_deliver_pr", "\"u\"")
        deliver(h, this, off)
        assertTrue(server.sent.none { it.path == "work_task_set_writeback" || it.path == "work_task_deliver_pr" })
        val kept = h.writes.dialog.value as TaskDialog.DeliverPr
        assertTrue(kept.writeback!!.enabled)
    }

    @Test
    fun `a delivery that fails after its comment saved keeps the form, and the retry is not taken for a change elsewhere`() = runTest {
        val h = harness("0.50.1")
        val saved = prTask.copy(writebackDrafts = mapOf("12" to "Rewritten reply"))
        // The guard's read, the re-read after the failure, the retry's read.
        server.answer("work_task_get", json(prTask), json(saved))
        server.answer("work_task_set_writeback", "null")
        server.answer("work_task_deliver_pr", PanelServer.dbError("validation error: push rejected"), "\"u\"")
        deliver(h, this, prTask) { it.copy(writeback = it.writeback!!.withDraft(12, "Rewritten reply  ")) }
        val kept = h.writes.dialog.value as TaskDialog.DeliverPr
        assertTrue(kept.error is app.codeg.android.core.network.ApiError)
        assertEquals("Rewritten reply  ", kept.writeback!!.drafts[12])
        h.writes.confirmDialog()
        settle(this)
        assertEquals(2, server.sentTo("work_task_set_writeback").size)
        assertEquals(2, server.sentTo("work_task_deliver_pr").size)
        assertNull(h.writes.dialog.value)
    }

    @Test
    fun `a complete whose comment failed to save keeps the typed reply`() = runTest {
        val h = harness("0.50.1")
        val empty = prTask.copy(sourceKind = "forge_issue", filesChanged = 0)
        server.answer("work_task_get", json(empty))
        server.answer("work_task_set_writeback", PanelServer.dbError("validation error: the task changed since this dialog opened"))
        h.writes.requestComplete(empty)
        settle(this)
        h.writes.editDialog { (it as TaskDialog.Complete).copy(writeback = it.writeback!!.withDraft(12, "typed")) }
        h.writes.confirmDialog()
        settle(this)
        assertTrue(server.sentTo("work_task_complete").isEmpty())
        val kept = h.writes.dialog.value as TaskDialog.Complete
        assertEquals("typed", kept.writeback!!.drafts[12])
        assertTrue(kept.error != null)
    }

    @Test
    fun `the uncommitted-files check must answer before the delivery can be confirmed, and a failed one can be retried`() = runTest {
        val h = harness("0.50.1")
        server.answer("work_task_uncommitted_files", null, "[]")
        h.writes.requestDeliver(prTask)
        settle(this)
        val failed = h.writes.dialog.value as TaskDialog.DeliverPr
        assertTrue(failed.files is FilesRead.Failed)
        assertFalse(failed.canConfirm)
        h.writes.retryUncommittedFiles()
        settle(this)
        assertTrue(h.writes.dialog.value!!.canConfirm)
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>().also { server.gates["work_task_uncommitted_files"] = it }
        h.writes.dismissDialog()
        h.writes.requestDeliver(prTask)
        settle(this)
        assertFalse(h.writes.dialog.value!!.canConfirm)
        gate.complete(Unit)
        settle(this)
        assertTrue(h.writes.dialog.value!!.canConfirm)
    }

    @Test
    fun `files the agent left since the dialog opened, or another origin, are shown before anything is written`() = runTest {
        val h = harness("0.50.1")
        server.answer("work_task_get", json(prTask))
        server.answer("work_task_uncommitted_files", "[]", """[{"file":"new.kt","status":"A"}]""")
        server.answer("work_task_set_writeback", "null")
        server.answer("work_task_deliver_pr", "\"u\"")
        deliver(h, this, prTask)
        assertTrue(server.sent.none { it.path == "work_task_set_writeback" || it.path == "work_task_deliver_pr" })
        val kept = h.writes.dialog.value as TaskDialog.DeliverPr
        assertTrue(kept.error is DeliveryChangedException)
        assertEquals(listOf("new.kt"), kept.leftovers!!.map { it.file })
        assertTrue(kept.commits)

        server.sent.clear()
        h.writes.dismissDialog()
        val first = ordinary.copy(delivery = null)
        server.answer("work_task_get", json(first))
        server.answer("work_task_uncommitted_files", "[]")
        val a = """{"server_host":"github.com","owner_repo":"o/r","remote_url":"x","provider":"github","supported":true}"""
        val b = """{"server_host":"github.com","owner_repo":"o/fork","remote_url":"y","provider":"github","supported":true}"""
        server.answer("folder_forge_remote", a, b)
        h.writes.onListUpdated(Long.MAX_VALUE, Long.MAX_VALUE)
        deliver(h, this, first)
        assertTrue(server.sentTo("work_task_deliver_pr").isEmpty())
        val moved = h.writes.dialog.value as TaskDialog.DeliverPr
        assertEquals("o/fork", (moved.remote as RemoteRead.Ready).remote!!.ownerRepo)
    }

    @Test
    fun `a task without a source thread sends no writeback, and a push into its pull request names nothing`() = runTest {
        val h = harness("0.50.1")
        server.answer("work_task_get", json(ordinary))
        server.answer("work_task_deliver_pr", "\"u\"")
        deliver(h, this, ordinary) { it.copy(markDone = false) }
        assertTrue(server.sentTo("work_task_set_writeback").isEmpty())
        assertEquals("""{"id":42,"draft":false,"deleteWorktree":false,"markDone":false,"expectRunSeq":3}""", server.sentTo("work_task_deliver_pr").single().body)
    }

    @Test
    fun `a round reviewed again since is not delivered`() = runTest {
        val h = harness("0.50.1")
        server.answer("work_task_get", json(prTask.copy(runSeq = 4)))
        server.answer("work_task_set_writeback", "null")
        deliver(h, this, prTask)
        assertTrue(server.sent.none { it.path == "work_task_set_writeback" || it.path == "work_task_deliver_pr" })
    }

    @Test
    fun `an issue task opens one pull request - title, leftovers committed, closes only on its first delivery`() = runTest {
        val h = harness("0.50.1")
        val issues = prTask.copy(
            sourceKind = "forge_issue",
            sourceMeta = meta(
                "provider" to "github", "owner_repo" to "o/r", "writeback" to false,
                "items" to JsonArray(listOf(meta("number" to 3, "title" to "A"), meta("number" to 4, "title" to "B"))),
            ),
            writebackDrafts = null,
        )
        server.answer("work_task_get", json(issues))
        server.answer("work_task_uncommitted_files", """[{"file":"a.kt","status":"M"}]""")
        server.answer("work_task_set_writeback", "null")
        server.answer("work_task_deliver_pr", "\"u\"")
        h.writes.requestDeliver(issues)
        settle(this)
        val d = h.writes.dialog.value as TaskDialog.DeliverPr
        assertTrue(d.opensOne && d.several && d.closesEditable && d.commits)
        h.writes.editDialog { (it as TaskDialog.DeliverPr).copy(closes = setOf(4), commitMessage = " ") }
        assertFalse(h.writes.dialog.value!!.canConfirm)
        h.writes.editDialog { (it as TaskDialog.DeliverPr).copy(commitMessage = "chore: leftovers", title = "Fix A and B") }
        h.writes.confirmDialog()
        settle(this)
        assertEquals("""{"id":42,"runSeq":3,"writeback":false,"drafts":{}}""", server.sentTo("work_task_set_writeback").single().body)
        assertEquals(
            """{"id":42,"prTitle":"Fix A and B","draft":false,"deleteWorktree":true,"markDone":true,"closes":[4],"commitMessage":"chore: leftovers","expectRunSeq":3}""",
            server.sentTo("work_task_deliver_pr").single().body,
        )
    }

    @Test
    fun `an ordinary task's first delivery waits for a forge origin`() = runTest {
        val h = harness("0.50.1")
        val first = ordinary.copy(delivery = null)
        server.answer("folder_forge_remote", """{"server_host":"git.example.com","owner_repo":"o/r","remote_url":"x","provider":"github","supported":false}""")
        h.writes.requestDeliver(first)
        settle(this)
        val d = h.writes.dialog.value as TaskDialog.DeliverPr
        assertTrue(d.remoteBlocked)
        assertFalse(d.canConfirm)
        assertEquals("""{"folderId":3}""", server.sentTo("folder_forge_remote").single().body)
    }

    @Test
    fun `a merge of an issue task stores its comment first, a merge of an ordinary one does not`() = runTest {
        val h = harness("0.50.1")
        val issue = prTask.copy(sourceKind = "forge_issue")
        server.answer("work_task_get", json(issue))
        server.answer("work_task_set_writeback", "null")
        server.answer("work_task_merge", "false")
        h.writes.requestMerge(issue)
        settle(this)
        h.writes.confirmDialog()
        settle(this)
        assertTrue(index("work_task_set_writeback") in 0 until index("work_task_merge"))

        server.sent.clear()
        val plain = issue.copy(sourceKind = null, sourceMeta = null)
        server.answer("work_task_get", json(plain))
        h.writes.onListUpdated(Long.MAX_VALUE, Long.MAX_VALUE)
        h.writes.requestMerge(plain)
        settle(this)
        h.writes.confirmDialog()
        settle(this)
        assertTrue(server.sentTo("work_task_set_writeback").isEmpty())
        assertEquals(1, server.sentTo("work_task_merge").size)
    }

    @Test
    fun `delivering is offered beside the merge for an issue task, and for an ordinary one only on a forge origin`() {
        val issue = prTask.copy(sourceKind = "forge_issue")
        assertTrue(TaskAction.DELIVER_PR in taskActions(issue).secondaries)
        assertEquals(TaskAction.MERGE, taskActions(issue).primary)
        val plain = issue.copy(sourceKind = null, sourceMeta = null)
        assertFalse(TaskAction.DELIVER_PR in taskActions(plain).secondaries)
        assertTrue(TaskAction.DELIVER_PR in taskActions(plain, folderRemoteSupported = true).secondaries)
        // Nothing to land and no pull request yet: nothing to deliver.
        assertFalse(TaskAction.DELIVER_PR in taskActions(issue.copy(filesChanged = 0)).secondaries)
        assertEquals(TaskAction.DELIVER_PR, taskActions(prTask).primary)
        assertFalse(TaskAction.DELIVER_PR in taskActions(prTask).secondaries)
    }
}
