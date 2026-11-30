package app.codeg.android.feature.tasks

import app.codeg.android.core.model.FolderDetail
import app.codeg.android.core.model.WorkTask
import app.codeg.android.core.model.WorkTaskStatus
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Duration
import java.time.Instant

/** Columns, overlays, filters and search (appendix E §E.7.1 items 5, 6; desktop `board-columns.test.ts`, `task-search.test.ts`). */
class TaskBoardTest {

    private val now = Instant.parse("2026-11-29T12:00:00Z")

    private fun t(id: Int, status: WorkTaskStatus, updated: Instant = now, folder: Int = 1, f: (WorkTask) -> WorkTask = { it }) =
        f(WorkTask(id = id, folderId = folder, title = "Task $id", status = status, updatedAt = updated))

    @Test
    fun `every status lands in exactly one column`() {
        val expected = mapOf(
            WorkTaskStatus.Todo to BoardColumn.TODO,
            WorkTaskStatus.Queued to BoardColumn.TODO,
            WorkTaskStatus.Preparing to BoardColumn.IN_PROGRESS,
            WorkTaskStatus.Running to BoardColumn.IN_PROGRESS,
            WorkTaskStatus.AwaitingInput to BoardColumn.ATTENTION,
            WorkTaskStatus.Review to BoardColumn.ATTENTION,
            WorkTaskStatus.Merging to BoardColumn.ATTENTION,
            WorkTaskStatus.Failed to BoardColumn.ATTENTION,
            WorkTaskStatus.Done to BoardColumn.DONE,
            WorkTaskStatus.Canceled to BoardColumn.DONE,
            WorkTaskStatus.Unknown("paused") to BoardColumn.DONE,
        )
        expected.forEach { (s, c) -> assertEquals("$s", c, columnForStatus(s)) }
        assertEquals(WorkTaskStatus.KNOWN.toSet(), expected.keys.filterNot { it is WorkTaskStatus.Unknown }.toSet())
    }

    @Test
    fun `a deferred review or failure waits under Done, a stale mark on a live task does not`() {
        assertEquals(BoardColumn.DONE, t(1, WorkTaskStatus.Review) { it.copy(deferredAt = now) }.column())
        assertEquals(BoardColumn.DONE, t(1, WorkTaskStatus.Failed) { it.copy(deferredAt = now) }.column())
        assertEquals(BoardColumn.IN_PROGRESS, t(1, WorkTaskStatus.Running) { it.copy(deferredAt = now) }.column())
    }

    @Test
    fun `canceled and archived are hidden unless shown, columns freshest first and stable on ties`() {
        val tasks = listOf(
            t(1, WorkTaskStatus.Todo, now.minusSeconds(60)),
            t(2, WorkTaskStatus.Todo, now),
            t(3, WorkTaskStatus.Todo, now),
            t(4, WorkTaskStatus.Canceled),
            t(5, WorkTaskStatus.Done) { it.copy(archivedAt = now) },
        )
        val hidden = groupByColumn(tasks, showCanceled = false, showArchived = false)
        // 2 and 3 tie: the server's order (sort_order, id) is kept.
        assertEquals(listOf(2, 3, 1), hidden.getValue(BoardColumn.TODO).map { it.id })
        assertTrue(hidden.getValue(BoardColumn.DONE).isEmpty())
        val shown = groupByColumn(tasks, showCanceled = true, showArchived = true)
        assertEquals(listOf(4, 5), shown.getValue(BoardColumn.DONE).map { it.id })
    }

    @Test
    fun `time windows are rolling over updated_at, edges included`() {
        val edge = t(1, WorkTaskStatus.Todo, now.minus(Duration.ofHours(24)))
        val older = t(2, WorkTaskStatus.Todo, now.minus(Duration.ofHours(24)).minusMillis(1))
        assertTrue(edge.matchesTimeRange(TaskTimeRange.DAY, now))
        assertFalse(older.matchesTimeRange(TaskTimeRange.DAY, now))
        assertTrue(older.matchesTimeRange(TaskTimeRange.WEEK, now))
        assertTrue(older.matchesTimeRange(TaskTimeRange.ALL, now))
    }

    @Test
    fun `search - every term must match, hash-number is exact on the id or a forge item`() {
        val plain = t(12, WorkTaskStatus.Todo) { it.copy(title = "Fix login", config = JsonObject(mapOf("display_text" to JsonPrimitive("validate email")))) }
        val other = t(112, WorkTaskStatus.Todo) { it.copy(title = "Other") }
        val forge = t(5, WorkTaskStatus.Todo) {
            it.copy(
                title = "Issue task",
                config = JsonObject(mapOf("display_text" to JsonPrimitive("Handle issue boilerplate fix"))),
                sourceMeta = JsonObject(
                    mapOf(
                        "owner_repo" to JsonPrimitive("acme/web"),
                        "items" to JsonArray(listOf(JsonObject(mapOf("number" to JsonPrimitive(12), "title" to JsonPrimitive("Crash on save"))))),
                    ),
                ),
            )
        }
        assertEquals(listOf("fix", "email"), searchTerms("  Fix\tEMAIL "))
        assertTrue(taskMatchesSearch(plain, searchTerms("fix email"), null))
        assertFalse(taskMatchesSearch(plain, searchTerms("fix nothing"), null))
        assertTrue(taskMatchesSearch(plain, searchTerms("#12"), null))
        assertFalse(taskMatchesSearch(other, searchTerms("#12"), null))
        assertTrue(taskMatchesSearch(other, searchTerms("12"), null))
        assertTrue(taskMatchesSearch(forge, searchTerms("#12"), null))
        assertTrue(taskMatchesSearch(forge, searchTerms("acme/web#12 crash"), null))
        // A forge task's boilerplate description is not searched.
        assertFalse(taskMatchesSearch(forge, searchTerms("boilerplate"), null))
        assertTrue(taskMatchesSearch(plain, searchTerms("myproject"), "MyProject"))
    }

    @Test
    fun `a filter folder that no longer exists falls back to all, and reorder only on one folder, no search, any time`() {
        val tasks = listOf(t(1, WorkTaskStatus.Todo, folder = 1), t(2, WorkTaskStatus.Todo, folder = 2))
        val names = mapOf(1 to "a", 2 to "b")
        val gone = buildBoardView(tasks, TaskBoardFilter(folderId = 9), "", names, null, now)
        assertNull(gone.effectiveFolder)
        assertEquals(2, gone.columns.getValue(BoardColumn.TODO).size)
        assertFalse(gone.reorderable)
        val one = buildBoardView(tasks, TaskBoardFilter(folderId = 2), "", names, null, now)
        assertEquals(listOf(2), one.columns.getValue(BoardColumn.TODO).map { it.id })
        assertTrue(one.reorderable)
        assertFalse(buildBoardView(tasks, TaskBoardFilter(folderId = 2), "x", names, null, now).reorderable)
        assertFalse(buildBoardView(tasks, TaskBoardFilter(folderId = 2, time = TaskTimeRange.WEEK), "", names, null, now).reorderable)
        // A project's own board is always its folder.
        assertEquals(listOf(1), buildBoardView(tasks, TaskBoardFilter(folderId = 2), "", names, 1, now).columns.getValue(BoardColumn.TODO).map { it.id })
    }

    @Test
    fun `reorder sends the folder's whole to-do order with one task moved`() {
        val column = listOf(t(3, WorkTaskStatus.Todo), t(1, WorkTaskStatus.Queued), t(2, WorkTaskStatus.Todo))
        assertEquals(listOf(1, 3, 2), reorderedTodoIds(column, 1, 1, -1))
        assertEquals(listOf(3, 2, 1), reorderedTodoIds(column, 1, 1, 1))
        assertNull(reorderedTodoIds(column, 1, 3, -1))
        assertNull(reorderedTodoIds(column, 1, 2, 1))
    }

    @Test
    fun `attention counts needs-you tasks only - not archived, not deferred`() {
        val tasks = listOf(
            t(1, WorkTaskStatus.Review),
            t(2, WorkTaskStatus.Failed) { it.copy(deferredAt = now) },
            t(3, WorkTaskStatus.AwaitingInput, folder = 2),
            t(4, WorkTaskStatus.Failed) { it.copy(archivedAt = now) },
            t(5, WorkTaskStatus.Merging),
        )
        assertEquals(2, attentionCount(tasks))
        assertEquals(1, attentionCount(tasks, folderId = 1))
    }

    @Test
    fun `merge queue ranks per project, oldest first, id breaking a tie`() {
        fun q(id: Int, at: String, folder: Int = 1) = t(id, WorkTaskStatus.Review, folder = folder) {
            it.copy(mergeQueued = JsonObject(mapOf("queued_at" to JsonPrimitive(at))))
        }
        val ranks = mergeQueueRanks(
            listOf(q(5, "2026-11-29T03:00:00.5Z"), q(4, "2026-11-29T03:00:00Z"), q(3, "2026-11-29T03:00:00Z"), q(9, "2026-11-29T01:00:00Z", folder = 2)),
        )
        assertEquals(mapOf(3 to 1, 4 to 2, 5 to 3, 9 to 1), ranks)
    }

    @Test
    fun `only project roots can hold to-dos`() {
        val folders = listOf(
            FolderDetail(1, "app", "/a", kind = "regular"),
            FolderDetail(2, "wt", "/a-task-1", parentId = 1, kind = "regular"),
            FolderDetail(3, "chat", "/c", kind = "chat"),
            FolderDetail(4, "pa", "/p", kind = "personal"),
            FolderDetail(5, "legacy", "/l"),
        )
        assertEquals(listOf(1, 5), projectFolders(folders).map { it.id })
    }
}
