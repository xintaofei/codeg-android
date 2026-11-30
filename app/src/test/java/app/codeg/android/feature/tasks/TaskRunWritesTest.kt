package app.codeg.android.feature.tasks

import app.codeg.android.core.model.WorkTask
import app.codeg.android.core.model.WorkTaskBackgroundWait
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
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The P3 writes (sync plan §3.6 "看板各操作的保护方式", §6.1 "看板跨轮确认"): retry, requeue,
 * follow-up, stop waiting, merge, unqueue, complete, defer, archive and the worktree cleanups each
 * re-read and compare before sending; only merge carries `expectRunSeq` (0.50.0+), only a requeue
 * `continueSession` (0.50.1+).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TaskRunWritesTest {

    private val server = PanelServer()

    private fun settle(scope: TestScope) = repeat(30) { scope.runCurrent(); Thread.sleep(5) }

    private fun json(t: WorkTask) = CodegJson.response.encodeToString(WorkTask.serializer(), t)

    private fun task(status: WorkTaskStatus, runSeq: Int = 3) = WorkTask(
        id = 42, folderId = 3, title = "Fix", status = status, runSeq = runSeq, conversationId = 9,
        worktreeFolderId = 17, filesChanged = 2, workBranch = "codeg/task-42", baseBranch = "main",
    )

    private val review get() = task(WorkTaskStatus.Review)

    private class Harness(val writes: TaskWrites, val notices: MutableList<TaskNotice>)

    private fun TestScope.harness(version: String, rows: List<WorkTask> = emptyList(), beforeSend: suspend (TaskAction) -> Unit = {}): Harness {
        val conn = panelConn()
        val caps = PanelCaps(this, conn)
        caps.health.answer(conn, version)
        runCurrent()
        val writes = TaskWrites(backgroundScope, caps.caps, server::clientFor, {}, beforeSend, rows = { rows })
        val notices = mutableListOf<TaskNotice>()
        backgroundScope.launch { writes.notices.collect { notices += it } }
        runCurrent()
        return Harness(writes, notices)
    }

    private fun body(route: String) = server.sentTo(route).single().body

    // region Retry, requeue

    @Test
    fun `retry sends the note for the round shown, and nothing once it ran again`() = runTest {
        val h = harness("0.50.1")
        val failed = task(WorkTaskStatus.Failed)
        server.answer("work_task_get", json(failed))
        server.answer("work_task_retry", "null")
        h.writes.requestRestart(failed, RestartKind.RETRY)
        h.writes.editDialog { (it as TaskDialog.Restart).copy(note = "  run pnpm install first ") }
        h.writes.confirmDialog()
        settle(this)
        assertEquals("""{"id":42,"note":"run pnpm install first","blocks":[],"allowDuplicateSource":false}""", body("work_task_retry"))
        assertNull(h.writes.dialog.value)

        // Scenario 1: the desktop retried it meanwhile (round 4 failed again).
        server.sent.clear()
        server.answer("work_task_get", json(failed.copy(runSeq = 4)))
        h.writes.requestRestart(failed, RestartKind.RETRY)
        h.writes.confirmDialog()
        settle(this)
        assertTrue(server.sentTo("work_task_retry").isEmpty())
        assertEquals(TaskNotice.ChangedElsewhere, h.notices.last())
    }

    @Test
    fun `requeue continues the canceled session by default from 0_50_1 and says so`() = runTest {
        val h = harness("0.50.1")
        val canceled = task(WorkTaskStatus.Canceled)
        server.answer("work_task_get", json(canceled))
        server.answer("work_task_requeue", "null")
        assertTrue(h.writes.offersSessionChoice(canceled))
        h.writes.requestRestart(canceled, RestartKind.REQUEUE)
        assertTrue((h.writes.dialog.value as TaskDialog.Restart).offerSession)
        h.writes.confirmDialog()
        settle(this)
        assertTrue(body("work_task_requeue").endsWith(""""continueSession":true}"""))

        server.sent.clear()
        h.writes.requestRestart(canceled, RestartKind.REQUEUE)
        h.writes.editDialog { (it as TaskDialog.Restart).copy(continueSession = false) }
        h.writes.confirmDialog()
        settle(this)
        assertTrue(body("work_task_requeue").endsWith(""""continueSession":false}"""))

        // Nothing to continue: no choice offered, and the request says start over.
        server.sent.clear()
        val never = canceled.copy(conversationId = null)
        server.answer("work_task_get", json(never))
        assertFalse(h.writes.offersSessionChoice(never))
        h.writes.requestRestart(never, RestartKind.REQUEUE)
        h.writes.confirmDialog()
        settle(this)
        assertTrue(body("work_task_requeue").endsWith(""""continueSession":false}"""))
    }

    @Test
    fun `below 0_50_1 a requeue offers no session choice and never sends continueSession`() = runTest {
        val h = harness("0.50.0")
        val canceled = task(WorkTaskStatus.Canceled)
        server.answer("work_task_get", json(canceled))
        server.answer("work_task_requeue", "null")
        assertFalse(h.writes.offersSessionChoice(canceled))
        h.writes.requestRestart(canceled, RestartKind.REQUEUE)
        // Even a dialog state claiming the choice was made cannot put it on an older server's wire.
        h.writes.editDialog { (it as TaskDialog.Restart).copy(offerSession = true, continueSession = true) }
        h.writes.confirmDialog()
        settle(this)
        assertEquals("""{"id":42,"blocks":[],"allowDuplicateSource":false}""", body("work_task_requeue"))
    }

    @Test
    fun `a duplicate-source refusal keeps the dialog, names the other task, and the next confirm sends past it`() = runTest {
        val h = harness("0.50.1")
        val failed = task(WorkTaskStatus.Failed)
        server.answer("work_task_get", json(failed))
        server.answer(
            "work_task_retry",
            PanelServer.dbError("validation error: duplicate_active_source: task #51 (Login (again)) is already active for this work item"),
            "null",
        )
        h.writes.requestRestart(failed, RestartKind.RETRY)
        h.writes.editDialog { (it as TaskDialog.Restart).copy(note = "kept") }
        h.writes.confirmDialog()
        settle(this)
        val kept = h.writes.dialog.value as TaskDialog.Restart
        assertEquals(DuplicateSource(51, "Login (again)"), kept.duplicate)
        assertEquals("kept", kept.note)
        assertFalse(kept.sending)
        assertTrue(h.notices.isEmpty())
        h.writes.confirmDialog()
        settle(this)
        assertTrue(server.sentTo("work_task_retry").last().body.contains("\"allowDuplicateSource\":true"))
        assertNull(h.writes.dialog.value)
    }

    // endregion

    // region Follow-up, stop waiting

    @Test
    fun `a follow-up needs text unless it is a self-check, and is sent with its intent`() = runTest {
        val h = harness("0.50.1")
        server.answer("work_task_get", json(review))
        server.answer("work_task_return", "null")
        h.writes.requestFollowUp(review)
        h.writes.confirmDialog()
        settle(this)
        assertTrue(server.sent.isEmpty())
        h.writes.editDialog { (it as TaskDialog.FollowUp).copy(intent = FollowUpIntent.VERIFY) }
        h.writes.confirmDialog()
        settle(this)
        assertEquals("""{"id":42,"feedback":"","intent":"verify","blocks":[]}""", body("work_task_return"))
    }

    @Test
    fun `a failed follow-up keeps its text in the dialog, with the reason, and no toast`() = runTest {
        val h = harness("0.50.1")
        server.answer("work_task_get", json(review))
        server.answer("work_task_return", PanelServer.dbError("validation error: task is not in review"))
        h.writes.requestFollowUp(review)
        h.writes.editDialog { (it as TaskDialog.FollowUp).copy(text = "rename the helper") }
        h.writes.confirmDialog()
        settle(this)
        val kept = h.writes.dialog.value as TaskDialog.FollowUp
        assertEquals("rename the helper", kept.text)
        assertTrue(kept.error != null)
        assertTrue(h.notices.none { it is TaskNotice.Failed })
    }

    @Test
    fun `stop waiting on a run that already finished waiting is a success`() = runTest {
        val h = harness("0.50.1")
        val waiting = task(WorkTaskStatus.Running).copy(backgroundWait = WorkTaskBackgroundWait(tasks = listOf("pnpm dev")))
        server.answer("work_task_get", json(waiting))
        server.answer("work_task_stop_background_wait", PanelServer.dbError("validation error: this task is not waiting for background work"))
        h.writes.requestStopWaiting(waiting)
        h.writes.confirmDialog()
        settle(this)
        assertEquals("""{"id":42}""", body("work_task_stop_background_wait"))
        assertNull(h.writes.dialog.value)
        assertTrue(h.notices.isEmpty())
    }

    // endregion

    // region Merge and its queue

    @Test
    fun `merge pins the round shown from 0_50_0 only, and seeds the worktree box from the folder`() {
        for ((version, pinned) in listOf("0.50.0" to true, "0.49.0" to false)) runTest {
            server.sent.clear()
            val h = harness(version)
            server.answer("work_task_get", json(review))
            server.answer("work_task_settings_effective", """{"delete_worktree_default":false,"merge_strategy":"squash"}""")
            server.answer("work_task_merge", "false")
            h.writes.requestMerge(review)
            settle(this)
            val d = h.writes.dialog.value as TaskDialog.Merge
            assertTrue(d.seeded)
            assertFalse(d.deleteWorktree)
            h.writes.confirmDialog()
            settle(this)
            val sent = body("work_task_merge")
            assertEquals(version, pinned, sent.contains("\"expectRunSeq\":3"))
            assertTrue(sent.contains("\"deleteWorktree\":false"))
            assertFalse(sent.contains("\"message\""))
            assertTrue(h.notices.isEmpty())
        }
    }

    @Test
    fun `merge scenario 2 - a round started after the compare is still asked for round N`() = runTest {
        val h = harness("0.50.0", beforeSend = { server.answer("work_task_get", json(review.copy(runSeq = 4))) })
        server.answer("work_task_get", json(review))
        server.answer("work_task_settings_effective", "{}")
        server.answer("work_task_merge", "false")
        h.writes.requestMerge(review)
        settle(this)
        h.writes.confirmDialog()
        settle(this)
        assertTrue(body("work_task_merge").contains("\"expectRunSeq\":3"))
    }

    @Test
    fun `a merge the desktop queued in the same round is not overwritten by the phone's confirm`() = runTest {
        val h = harness("0.50.1")
        // Same round, still in review — but parked in the merge queue with the desktop's options.
        val queued = review.copy(
            mergeQueued = JsonObject(
                mapOf(
                    "message" to JsonPrimitive("desktop message"),
                    "delete_worktree" to JsonPrimitive(false),
                    "queued_at" to JsonPrimitive("2026-11-29T03:00:00Z"),
                ),
            ),
        )
        server.answer("work_task_get", json(queued))
        server.answer("work_task_settings_effective", "{}")
        server.answer("work_task_merge", "true")
        h.writes.requestMerge(review)
        settle(this)
        h.writes.editDialog { (it as TaskDialog.Merge).copy(autoMessage = false, message = "phone message") }
        h.writes.confirmDialog()
        settle(this)
        assertTrue(server.sentTo("work_task_merge").isEmpty())
        assertEquals(TaskNotice.ChangedElsewhere, h.notices.single())
    }

    @Test
    fun `a merge that joins the queue says so, and the queue hint follows another task merging`() = runTest {
        val other = review.copy(id = 7, status = WorkTaskStatus.Merging)
        val h = harness("0.50.1", rows = listOf(other))
        server.answer("work_task_get", json(review))
        server.answer("work_task_settings_effective", "{}")
        server.answer("work_task_merge", "true")
        h.writes.requestMerge(review)
        settle(this)
        assertTrue((h.writes.dialog.value as TaskDialog.Merge).anotherMerging)
        // The settings could be read without the key: the server's default (delete) applies.
        assertTrue((h.writes.dialog.value as TaskDialog.Merge).deleteWorktree)
        h.writes.confirmDialog()
        settle(this)
        assertEquals(listOf<TaskNotice>(TaskNotice.MergeQueued), h.notices)
    }

    @Test
    fun `leaving the merge queue compares the whole parked merge`() = runTest {
        val h = harness("0.50.1")
        fun parked(at: String) = review.copy(mergeQueued = JsonObject(mapOf("delete_worktree" to JsonPrimitive(true), "queued_at" to JsonPrimitive(at))))
        server.answer("work_task_get", json(parked("2026-11-29T03:05:00Z")))
        server.answer("work_task_merge_unqueue", "null")
        h.writes.act(parked("2026-11-29T03:00:00Z"), TaskAction.UNQUEUE_MERGE)
        settle(this)
        assertTrue(server.sentTo("work_task_merge_unqueue").isEmpty())
        server.answer("work_task_get", json(parked("2026-11-29T03:00:00Z")))
        h.writes.act(parked("2026-11-29T03:00:00Z"), TaskAction.UNQUEUE_MERGE)
        settle(this)
        assertEquals("""{"id":42}""", body("work_task_merge_unqueue"))
    }

    // endregion

    // region Complete, defer, archive, worktree

    @Test
    fun `complete scenario 1 - a task reviewed again since is not completed, the same round is, without expectRunSeq`() = runTest {
        val h = harness("0.50.1")
        val empty = review.copy(filesChanged = 0)
        server.answer("work_task_get", json(empty.copy(runSeq = 4)))
        server.answer("work_task_settings_effective", """{"delete_worktree_default":true}""")
        server.answer("work_task_complete", "null")
        h.writes.requestComplete(empty)
        settle(this)
        h.writes.confirmDialog()
        settle(this)
        assertTrue(server.sentTo("work_task_complete").isEmpty())
        assertEquals(TaskNotice.ChangedElsewhere, h.notices.single())

        server.answer("work_task_get", json(empty))
        h.writes.requestComplete(empty)
        settle(this)
        h.writes.confirmDialog()
        settle(this)
        assertEquals("""{"id":42,"deleteWorktree":true}""", body("work_task_complete"))
    }

    @Test
    fun `complete waits for the folder's default before it can be confirmed`() = runTest {
        val h = harness("0.50.1")
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>().also { server.gates["work_task_settings_effective"] = it }
        server.answer("work_task_settings_effective", """{"delete_worktree_default":false}""")
        h.writes.requestComplete(review.copy(filesChanged = 0))
        settle(this)
        assertFalse(h.writes.dialog.value!!.canConfirm)
        h.writes.confirmDialog()
        settle(this)
        assertTrue(server.sentTo("work_task_complete").isEmpty())
        gate.complete(Unit)
        settle(this)
        assertTrue(h.writes.dialog.value!!.canConfirm)
    }

    @Test
    fun `defer, archive and their way back send their flag for the task as shown`() = runTest {
        val h = harness("0.50.1")
        server.answer("work_task_get", json(review))
        server.answer("work_task_defer", "null")
        server.answer("work_task_archive", "null")
        h.writes.act(review, TaskAction.DEFER)
        settle(this)
        h.writes.onListUpdated(Long.MAX_VALUE, 0)
        assertEquals("""{"id":42,"deferred":true}""", body("work_task_defer"))
        val done = task(WorkTaskStatus.Done)
        server.answer("work_task_get", json(done))
        h.writes.act(done, TaskAction.ARCHIVE)
        settle(this)
        assertEquals("""{"id":42,"archived":true}""", body("work_task_archive"))
        // Archived elsewhere meanwhile: the archive is not sent again.
        server.sent.clear()
        server.answer("work_task_get", json(done.copy(archivedAt = java.time.Instant.parse("2026-11-29T04:00:00Z"))))
        h.writes.onListUpdated(Long.MAX_VALUE, Long.MAX_VALUE)
        h.writes.act(done, TaskAction.ARCHIVE)
        settle(this)
        assertTrue(server.sentTo("work_task_archive").isEmpty())
    }

    @Test
    fun `deleting a worktree that went missing meanwhile is not sent, the same one is`() = runTest {
        val h = harness("0.50.1")
        val done = task(WorkTaskStatus.Done)
        server.answer("work_task_get", json(done.copy(worktreeMissing = true)))
        server.answer("work_task_cleanup", "null")
        h.writes.requestRemoveWorktree(done)
        h.writes.confirmDialog()
        settle(this)
        assertTrue(server.sentTo("work_task_cleanup").isEmpty())
        server.answer("work_task_get", json(done))
        h.writes.requestRemoveWorktree(done)
        h.writes.confirmDialog()
        settle(this)
        assertEquals("""{"id":42}""", body("work_task_cleanup"))
    }

    @Test
    fun `only merge and cancel carry expectRunSeq - none of the other P3 requests does`() = runTest {
        val h = harness("0.50.1")
        server.answer("work_task_retry", "null")
        server.answer("work_task_requeue", "null")
        server.answer("work_task_return", "null")
        server.answer("work_task_complete", "null")
        server.answer("work_task_defer", "null")
        server.answer("work_task_archive", "null")
        server.answer("work_task_settings_effective", "{}")
        fun run(t: WorkTask, open: () -> Unit) {
            server.answer("work_task_get", json(t))
            open()
            settle(this)
            h.writes.confirmDialog()
            settle(this)
            h.writes.onListUpdated(Long.MAX_VALUE, Long.MAX_VALUE)
        }
        run(task(WorkTaskStatus.Failed)) { h.writes.requestRestart(task(WorkTaskStatus.Failed), RestartKind.RETRY) }
        run(task(WorkTaskStatus.Canceled)) { h.writes.requestRestart(task(WorkTaskStatus.Canceled), RestartKind.REQUEUE) }
        run(review) { h.writes.requestFollowUp(review); h.writes.editDialog { (it as TaskDialog.FollowUp).copy(text = "x") } }
        run(review.copy(filesChanged = 0)) { h.writes.requestComplete(review.copy(filesChanged = 0)) }
        run(review) { h.writes.act(review, TaskAction.DEFER) }
        run(task(WorkTaskStatus.Done)) { h.writes.act(task(WorkTaskStatus.Done), TaskAction.ARCHIVE) }
        val routes = listOf("work_task_retry", "work_task_requeue", "work_task_return", "work_task_complete", "work_task_defer", "work_task_archive")
        routes.forEach { r -> assertEquals(r, 1, server.sentTo(r).size) }
        assertTrue(server.sent.filter { it.path in routes }.none { it.body.contains("expectRunSeq") })
    }

    // endregion

    @Test
    fun `swipes reveal the primary on one side and archive or handle-later on the other`() {
        assertEquals(SwipeActions(TaskAction.DEFER, TaskAction.MERGE), swipeActions(taskActions(review)))
        assertEquals(SwipeActions(TaskAction.ARCHIVE, TaskAction.REQUEUE), swipeActions(taskActions(task(WorkTaskStatus.Canceled))))
        // Done leads with archive itself: nothing else to put on the other side.
        assertEquals(SwipeActions(null, TaskAction.ARCHIVE), swipeActions(taskActions(task(WorkTaskStatus.Done))))
        assertEquals(SwipeActions(null, TaskAction.CANCEL), swipeActions(taskActions(task(WorkTaskStatus.Running))))
    }

    @Test
    fun `the duplicate-source marker is recognized even when the rest no longer parses`() {
        val e = app.codeg.android.core.network.ApiError.Server(500, "database_error", "Database operation failed", detail = "validation error: duplicate_active_source: something else")
        assertEquals(DuplicateSource(null, null), duplicateActiveSource(e))
        assertNull(duplicateActiveSource(app.codeg.android.core.network.ApiError.Server(500, "database_error", "x", detail = "validation error: task is not canceled")))
    }
}
