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
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

/**
 * Regressions for the P3/P4 review: same-round changes stop an open action, settings carry only
 * edited stages and keep options for the same agent, a reload keeps the desktop's images, a save
 * waits for images being prepared, start all / archive all, and images on a follow-up or retry.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TaskReviewFixesTest {

    private val server = PanelServer()

    private fun settle(scope: TestScope) = repeat(30) { scope.runCurrent(); Thread.sleep(5) }

    private fun json(t: WorkTask) = CodegJson.response.encodeToString(WorkTask.serializer(), t)

    private fun list(vararg t: WorkTask) = CodegJson.response.encodeToString(ListSerializer(WorkTask.serializer()), t.toList())

    private fun task(status: WorkTaskStatus) = WorkTask(
        id = 42, folderId = 3, title = "Fix", status = status, runSeq = 3, conversationId = 9,
        worktreeFolderId = 17, filesChanged = 2, workBranch = "codeg/task-42", baseBranch = "main",
    )

    private val queued = JsonObject(mapOf("delete_worktree" to JsonPrimitive(true), "queued_at" to JsonPrimitive("2026-11-29T03:00:00Z")))

    private fun TestScope.writes(notices: MutableList<TaskNotice> = mutableListOf()): TaskWrites {
        val conn = panelConn()
        val caps = PanelCaps(this, conn)
        caps.health.answer(conn, "0.50.1")
        runCurrent()
        server.answer("acp_list_agents", "[]")
        val w = TaskWrites(backgroundScope, caps.caps, server::clientFor, {})
        backgroundScope.launch { w.notices.collect { notices += it } }
        runCurrent()
        return w
    }

    // region 1. Same-round changes

    @Test
    fun `a follow-up is not sent once the desktop queued the task for merge in the same round`() = runTest {
        val notices = mutableListOf<TaskNotice>()
        val w = writes(notices)
        val review = task(WorkTaskStatus.Review)
        server.answer("work_task_get", json(review.copy(mergeQueued = queued)))
        server.answer("work_task_return", "null")
        w.requestFollowUp(review)
        w.editDialog { (it as TaskDialog.FollowUp).copy(text = "one more thing") }
        w.confirmDialog()
        settle(this)
        assertTrue(server.sentTo("work_task_return").isEmpty())
        assertEquals(TaskNotice.ChangedElsewhere, notices.single())
    }

    @Test
    fun `a retry does not revive a task archived after the dialog opened`() = runTest {
        val w = writes()
        val failed = task(WorkTaskStatus.Failed)
        server.answer("work_task_get", json(failed.copy(archivedAt = Instant.parse("2026-11-29T04:00:00Z"))))
        server.answer("work_task_retry", "null")
        w.requestRestart(failed, RestartKind.RETRY)
        w.confirmDialog()
        settle(this)
        assertTrue(server.sentTo("work_task_retry").isEmpty())
    }

    @Test
    fun `an action no longer on offer for the fresh row is not sent - a complete once changes appeared`() = runTest {
        val w = writes()
        val empty = task(WorkTaskStatus.Review).copy(filesChanged = 0)
        server.answer("work_task_get", json(empty.copy(filesChanged = 3)))
        server.answer("work_task_settings_effective", "{}")
        server.answer("work_task_complete", "null")
        w.requestComplete(empty)
        settle(this)
        w.confirmDialog()
        settle(this)
        assertTrue(server.sentTo("work_task_complete").isEmpty())
        assertTrue(isStillOffered(TaskAction.STOP_WAITING, task(WorkTaskStatus.Running)))
        assertTrue(isStillOffered(TaskAction.CANCEL, task(WorkTaskStatus.AwaitingInput)))
        assertFalse(isStillOffered(TaskAction.FOLLOW_UP, task(WorkTaskStatus.Review).copy(mergeQueued = queued)))
    }

    // endregion

    // region 6, 7. Settings

    private fun obj(text: String) = Json.parseToJsonElement(text).jsonObject

    private val own = obj(
        """{"default_agent_type":"claude_code","mode_id":"plan","config_values":{"model":"opus"},"label_snapshot":{"agent_label":"Claude Code"},
           "stage_prompts":{"all":"Follow AGENTS.md","merge":"English"}}""",
    )
    private val global = obj("""{"max_concurrent":4}""")

    @Test
    fun `an edited stage is the only one written - a stage the desktop changed stays, on a save and on a reload`() {
        val draft = TaskSettingsDraft(3, own, global).withStagePrompt("work", "Read the tests first")
        val desktop = JsonObject(own + ("stage_prompts" to obj("""{"all":"Desktop rules","merge":"English"}""")))
        val saved = (draft.save(desktop, global) as TaskSettingsDraft.Save.Set).settings
        assertEquals(obj("""{"all":"Desktop rules","merge":"English","work":"Read the tests first"}"""), saved["stage_prompts"])
        // A reload carries the one stage over onto the fresh row.
        val reloaded = draft.carriedOnto(TaskSettingsDraft(3, desktop, global))
        assertEquals("Desktop rules", reloaded.stagePrompt("all"))
        assertEquals("Read the tests first", reloaded.stagePrompt("work"))
        // Changing a stage the desktop changed too stops the save.
        try {
            TaskSettingsDraft(3, own, global).withStagePrompt("all", "Mine").save(desktop, global)
            org.junit.Assert.fail("expected a conflict")
        } catch (_: TaskChangedElsewhereException) {
        }
    }

    @Test
    fun `the project's default agent when it is the same agent keeps its mode and options, another agent clears them visibly`() {
        val same = TaskSettingsDraft(3, own, global, folderDefaultAgent = "claude_code").withAgent(null)
        assertFalse(same.resetsAgentOptions)
        val kept = (same.save(own, global) as TaskSettingsDraft.Save.Set).settings
        assertEquals(JsonNull, kept["default_agent_type"])
        assertEquals(JsonPrimitive("plan"), kept["mode_id"])
        assertEquals(own["config_values"], kept["config_values"])
        val other = TaskSettingsDraft(3, own, global, folderDefaultAgent = "codex").withAgent(null)
        assertTrue(other.resetsAgentOptions && other.hasAgentOptions)
        assertEquals(JsonObject(emptyMap()), (other.save(own, global) as TaskSettingsDraft.Save.Set).settings["config_values"])
        assertFalse(TaskSettingsDraft(3, own, global).withAgent("claude_code").resetsAgentOptions)
    }

    // endregion

    // region 8, 9. Images in the editor

    private fun image(uri: String) = JsonObject(mapOf("type" to JsonPrimitive("image"), "uri" to JsonPrimitive(uri)))

    private fun withImages(vararg images: JsonObject): WorkTask {
        val t = task(WorkTaskStatus.Failed).copy(conversationId = null)
        val blocks = JsonArray(listOf(JsonObject(mapOf("type" to JsonPrimitive("text"), "text" to JsonPrimitive("see")))) + images)
        return t.copy(config = JsonObject(mapOf("prompt_blocks" to blocks, "display_text" to JsonPrimitive("see"))))
    }

    @Test
    fun `a reload re-applies the phone's image changes to the desktop's list and asks for a look`() {
        val opened = withImages(image("a"), image("b"))
        // Phone: removed b, added c. Desktop meanwhile: added d.
        val draft = TaskDraft.forEdit(opened).withImages(listOf(image("a"), image("c")))
        val fresh = withImages(image("a"), image("b"), image("d"))
        val rebased = draft.rebasedOn(fresh)
        assertEquals(listOf(image("a"), image("d"), image("c")), rebased.images)
        assertTrue(rebased.imagesToReview)
        assertEquals(DraftProblem.IMAGES_TO_REVIEW, rebased.problem())
        val blocks = rebased.imagesReviewed().updateBody(fresh, selectionFlags = true).draft.config["prompt_blocks"] as JsonArray
        assertEquals(listOf(image("a"), image("d"), image("c")), blocks.drop(1))
        // Nothing changed elsewhere: no question.
        assertFalse(draft.rebasedOn(opened).imagesToReview)
    }

    @Test
    fun `save and save-as-template wait while picked images are being prepared`() = runTest {
        val w = writes()
        server.answer("list_all_folder_details", """[{"id":3,"name":"app","path":"/a","kind":"regular"}]""")
        server.answer("work_task_create", json(WorkTask(id = 60, folderId = 3, title = "T")))
        server.answer("work_task_template_list", "[]")
        w.openNew(3)
        settle(this)
        w.updateDraft { it.withTitle("T").withDescription("D") }
        val ready = CompletableDeferred<Unit>()
        w.attachEditorImages(1) { ready.await(); listOf(DescriptionBlocks.image("QUJD", "image/png")) }
        settle(this)
        w.saveEditor()
        w.saveTemplate()
        settle(this)
        assertTrue(server.sentTo("work_task_create").isEmpty())
        assertTrue(server.sentTo("work_task_template_list").isEmpty())
        assertEquals(DraftProblem.IMAGES_PREPARING, w.editor.value!!.problem)
        ready.complete(Unit)
        settle(this)
        assertEquals(0, w.editor.value!!.preparingImages)
        w.saveEditor()
        settle(this)
        assertTrue(server.sentTo("work_task_create").single().body.contains(""""data":"QUJD""""))
    }

    // endregion

    // region Leftovers: start all, archive all, note images

    private fun todo(id: Int, planned: Boolean = false) = WorkTask(
        id = id, folderId = 3, title = "T$id", status = WorkTaskStatus.Todo,
        scheduledAt = if (planned) Instant.parse("2026-12-01T09:00:00Z") else null,
    )

    @Test
    fun `start all claims the unplanned to-dos shown, only while the project still holds exactly those`() = runTest {
        val notices = mutableListOf<TaskNotice>()
        val w = writes(notices)
        val column = listOf(todo(1), todo(2), todo(3, planned = true))
        server.answer("work_task_list", list(*column.toTypedArray()), list(*column.toTypedArray(), todo(4)))
        server.answer("work_task_start_all", "2")
        w.requestStartAll(3, column)
        assertEquals(listOf(1, 2), w.bulk.value!!.tasks.map { it.id })
        w.confirmBulk()
        settle(this)
        assertEquals("""{"folderId":3}""", server.sentTo("work_task_start_all").single().body)
        assertEquals(TaskNotice.StartedAll(2), notices.last())
        // A to-do added on the desktop since: nothing is started.
        w.onListUpdated(Long.MAX_VALUE, Long.MAX_VALUE)
        w.requestStartAll(3, column)
        w.confirmBulk()
        settle(this)
        assertEquals(1, server.sentTo("work_task_start_all").size)
        assertEquals(TaskNotice.ChangedElsewhere, notices.last())
    }

    @Test
    fun `archive all archives the finished rows shown and leaves one that changed`() = runTest {
        val notices = mutableListOf<TaskNotice>()
        val w = writes(notices)
        val done = WorkTask(id = 5, folderId = 3, status = WorkTaskStatus.Done)
        val canceled = WorkTask(id = 6, folderId = 3, status = WorkTaskStatus.Canceled)
        val deferredReview = WorkTask(id = 7, folderId = 3, status = WorkTaskStatus.Review, deferredAt = Instant.parse("2026-11-29T04:00:00Z"))
        server.answer("work_task_get", json(done))
        server.answer("work_task_archive", "null")
        w.requestArchiveAll(listOf(done, canceled, deferredReview))
        assertEquals(listOf(5, 6), w.bulk.value!!.tasks.map { it.id })
        // Task 6 was requeued on the desktop since: it is a to-do now.
        server.answer("work_task_get", json(done), json(canceled.copy(status = WorkTaskStatus.Todo)))
        w.confirmBulk()
        settle(this)
        assertEquals(listOf("""{"id":5,"archived":true}"""), server.sentTo("work_task_archive").map { it.body })
        assertEquals(TaskNotice.ArchivedAll(1, 1), notices.last())
    }

    @Test
    fun `a follow-up and a retry carry their images as blocks, and wait while they are prepared`() = runTest {
        val w = writes()
        val review = task(WorkTaskStatus.Review)
        server.answer("work_task_get", json(review))
        server.answer("work_task_return", "null")
        w.requestFollowUp(review)
        val ready = CompletableDeferred<Unit>()
        w.attachDialogImages(1) { ready.await(); listOf(DescriptionBlocks.image("QUJD", "image/png")) }
        settle(this)
        assertFalse(w.dialog.value!!.canConfirm)
        ready.complete(Unit)
        settle(this)
        // An image alone is a follow-up (the server takes blocks without text).
        assertTrue(w.dialog.value!!.canConfirm)
        w.confirmDialog()
        settle(this)
        assertEquals("""{"id":42,"feedback":"","intent":"revise","blocks":[{"type":"image","data":"QUJD","mime_type":"image/png"}]}""", server.sentTo("work_task_return").single().body)

        val failed = task(WorkTaskStatus.Failed)
        server.answer("work_task_get", json(failed))
        server.answer("work_task_retry", "null")
        w.onListUpdated(Long.MAX_VALUE, Long.MAX_VALUE)
        w.requestRestart(failed, RestartKind.RETRY)
        w.attachDialogImages(1) { listOf(DescriptionBlocks.image("QUJD", "image/png")) }
        settle(this)
        w.confirmDialog()
        settle(this)
        assertTrue(server.sentTo("work_task_retry").single().body.contains(""""blocks":[{"type":"image","data":"QUJD","mime_type":"image/png"}]"""))
    }

    // endregion
}
