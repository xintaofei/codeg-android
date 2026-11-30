package app.codeg.android.feature.tasks

import app.codeg.android.core.model.WorkTask
import app.codeg.android.core.model.WorkTaskBackgroundWait
import app.codeg.android.core.model.WorkTaskStatus
import app.codeg.android.core.model.WorkTaskStatus.AwaitingInput
import app.codeg.android.core.model.WorkTaskStatus.Canceled
import app.codeg.android.core.model.WorkTaskStatus.Done
import app.codeg.android.core.model.WorkTaskStatus.Failed
import app.codeg.android.core.model.WorkTaskStatus.Merging
import app.codeg.android.core.model.WorkTaskStatus.Preparing
import app.codeg.android.core.model.WorkTaskStatus.Queued
import app.codeg.android.core.model.WorkTaskStatus.Review
import app.codeg.android.core.model.WorkTaskStatus.Running
import app.codeg.android.core.model.WorkTaskStatus.Todo
import app.codeg.android.feature.tasks.TaskAction.ARCHIVE
import app.codeg.android.feature.tasks.TaskAction.CANCEL
import app.codeg.android.feature.tasks.TaskAction.CANCEL_TASK
import app.codeg.android.feature.tasks.TaskAction.COMPLETE
import app.codeg.android.feature.tasks.TaskAction.DEFER
import app.codeg.android.feature.tasks.TaskAction.DELETE
import app.codeg.android.feature.tasks.TaskAction.DELIVER_PR
import app.codeg.android.feature.tasks.TaskAction.EDIT
import app.codeg.android.feature.tasks.TaskAction.FOLLOW_UP
import app.codeg.android.feature.tasks.TaskAction.MERGE
import app.codeg.android.feature.tasks.TaskAction.OPEN_PR
import app.codeg.android.feature.tasks.TaskAction.REMOVE_WORKTREE
import app.codeg.android.feature.tasks.TaskAction.REQUEUE
import app.codeg.android.feature.tasks.TaskAction.RESPOND
import app.codeg.android.feature.tasks.TaskAction.RETRY
import app.codeg.android.feature.tasks.TaskAction.RETRY_CLEANUP
import app.codeg.android.feature.tasks.TaskAction.SCHEDULE
import app.codeg.android.feature.tasks.TaskAction.START
import app.codeg.android.feature.tasks.TaskAction.STOP_WAITING
import app.codeg.android.feature.tasks.TaskAction.UNARCHIVE
import app.codeg.android.feature.tasks.TaskAction.UNDEFER
import app.codeg.android.feature.tasks.TaskAction.UNQUEUE_MERGE
import app.codeg.android.feature.tasks.TaskAction.VIEW_SESSION
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.Instant

/**
 * The status → actions state machine (appendix E §E.4), one row per case. The case names are
 * the shared ones the iOS port uses (`TaskActionsTests`), so both tables can be read side by side.
 */
class TaskActionsTest {

    private val now = Instant.parse("2026-11-29T03:00:00Z")
    private val queued = JsonObject(mapOf("queued_at" to JsonPrimitive("2026-11-29T03:00:00Z")))

    private fun task(status: WorkTaskStatus, f: (WorkTask) -> WorkTask = { it }) = f(
        WorkTask(id = 1, folderId = 3, status = status, conversationId = 9, worktreeFolderId = 17, filesChanged = 2),
    )

    private data class Case(val name: String, val task: WorkTask, val expected: TaskActionSet)

    private fun set(primary: TaskAction?, secondaries: List<TaskAction>, menu: List<TaskAction>) = TaskActionSet(primary, secondaries, menu)

    private val cases = listOf(
        Case("archived", task(Done) { it.copy(archivedAt = now) }, set(UNARCHIVE, listOf(VIEW_SESSION), listOf(DELETE))),
        Case("todo", task(Todo) { it.copy(conversationId = null, worktreeFolderId = null) }, set(START, listOf(EDIT, SCHEDULE), listOf(DELETE))),
        Case("queued", task(Queued) { it.copy(conversationId = null) }, set(CANCEL, emptyList(), listOf(DELETE))),
        Case("preparing", task(Preparing), set(CANCEL, listOf(VIEW_SESSION), listOf(DELETE))),
        Case("running", task(Running), set(CANCEL, listOf(VIEW_SESSION), listOf(DELETE))),
        Case(
            "running_background_wait",
            task(Running) { it.copy(backgroundWait = WorkTaskBackgroundWait("2026-11-29T03:00:00Z", listOf("pnpm dev"))) },
            set(CANCEL, listOf(STOP_WAITING, VIEW_SESSION), listOf(DELETE)),
        ),
        Case("awaiting_input", task(AwaitingInput), set(RESPOND, listOf(CANCEL_TASK), listOf(DELETE))),
        Case("awaiting_input_no_conversation", task(AwaitingInput) { it.copy(conversationId = null) }, set(CANCEL, emptyList(), listOf(DELETE))),
        Case("review_merge_queued", task(Review) { it.copy(mergeQueued = queued) }, set(null, listOf(UNQUEUE_MERGE, VIEW_SESSION), listOf(DELETE))),
        Case("review_deferred", task(Review) { it.copy(deferredAt = now) }, set(FOLLOW_UP, listOf(UNDEFER, VIEW_SESSION), listOf(DELETE))),
        Case("review_nothing_to_merge", task(Review) { it.copy(filesChanged = 0) }, set(COMPLETE, listOf(DEFER, FOLLOW_UP, VIEW_SESSION), listOf(DELETE))),
        Case("review_worktree_gone", task(Review) { it.copy(worktreeMissing = true) }, set(COMPLETE, listOf(DEFER, FOLLOW_UP, VIEW_SESSION), listOf(DELETE))),
        Case("review_forge_pr", task(Review) { it.copy(sourceKind = "forge_pr") }, set(DELIVER_PR, listOf(DEFER, FOLLOW_UP, VIEW_SESSION), listOf(DELETE))),
        Case("review", task(Review), set(MERGE, listOf(DEFER, FOLLOW_UP, VIEW_SESSION), listOf(DELETE))),
        Case("merging", task(Merging), set(null, listOf(VIEW_SESSION), emptyList())),
        Case("failed", task(Failed), set(RETRY, listOf(EDIT, DEFER, ARCHIVE, VIEW_SESSION), listOf(DELETE))),
        Case("failed_deferred", task(Failed) { it.copy(deferredAt = now) }, set(RETRY, listOf(EDIT, UNDEFER, ARCHIVE, VIEW_SESSION), listOf(DELETE))),
        Case("done", task(Done), set(ARCHIVE, listOf(VIEW_SESSION), listOf(REMOVE_WORKTREE, DELETE))),
        Case(
            "done_with_pr",
            task(Done) { it.copy(completionKind = "delivered_pr", worktreeFolderId = null, delivery = JsonObject(mapOf("pr_url" to JsonPrimitive("https://x/pr/1")))) },
            set(ARCHIVE, listOf(OPEN_PR, VIEW_SESSION), listOf(DELETE)),
        ),
        Case("canceled", task(Canceled), set(REQUEUE, listOf(ARCHIVE, EDIT, VIEW_SESSION), listOf(REMOVE_WORKTREE, DELETE))),
        Case("cleanup_failed", task(Canceled) { it.copy(cleanupState = "failed") }, set(REQUEUE, listOf(ARCHIVE, EDIT, RETRY_CLEANUP, VIEW_SESSION), listOf(DELETE))),
        Case("unknown_status", task(WorkTaskStatus.Unknown("paused")), set(null, listOf(VIEW_SESSION), listOf(DELETE))),
    )

    @Test
    fun `every row of the state machine table`() {
        for (c in cases) assertEquals(c.name, c.expected, taskActions(c.task))
    }

    @Test
    fun `every known status has a row`() {
        val covered = cases.map { it.task.status }.toSet()
        WorkTaskStatus.KNOWN.forEach { assertEquals("missing $it", true, it in covered) }
    }

    @Test
    fun `this build offers only what P1 and P2 implement, in the same order`() {
        assertEquals(set(START, listOf(EDIT, SCHEDULE), listOf(DELETE)), taskActions(task(Todo) { it.copy(conversationId = null) }).limitedTo(IMPLEMENTED_TASK_ACTIONS))
        // A reviewed task's acceptances come with P3: nothing primary yet, the session stays.
        assertEquals(set(null, listOf(VIEW_SESSION), listOf(DELETE)), taskActions(task(Review)).limitedTo(IMPLEMENTED_TASK_ACTIONS))
        assertEquals(set(RESPOND, listOf(CANCEL_TASK), listOf(DELETE)), taskActions(task(AwaitingInput)).limitedTo(IMPLEMENTED_TASK_ACTIONS))
    }
}
