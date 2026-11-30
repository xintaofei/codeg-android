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
        server.answer("work_task_events", BOUNCED)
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

    private val BOUNCED = """[
        {"id":10,"task_id":42,"kind":"status_changed","actor":"engine","payload":{"from":"running","to":"review"}},
        {"id":11,"task_id":42,"kind":"deliver_attempt","actor":"user","payload":{"remote_branch":"feat"}},
        {"id":12,"task_id":42,"kind":"status_changed","actor":"user","payload":{"from":"review","to":"merging"}},
        {"id":13,"task_id":42,"kind":"status_changed","actor":"engine","payload":{"from":"merging","to":"review","error":"push rejected"}}
    ]"""

    /** Our delivery was refused before it started; the desktop sent the task back and it ran again. */
    private val RAN_AGAIN = """[
        {"id":10,"task_id":42,"kind":"status_changed","actor":"engine","payload":{"from":"running","to":"review"}},
        {"id":11,"task_id":42,"kind":"user_action","actor":"user","payload":{"action":"return"}},
        {"id":12,"task_id":42,"kind":"status_changed","actor":"user","payload":{"from":"review","to":"running"}},
        {"id":13,"task_id":42,"kind":"status_changed","actor":"engine","payload":{"from":"running","to":"review"}}
    ]"""

    @Test
    fun `a next round the failed delivery cannot be proven to have made closes as changed elsewhere`() = runTest {
        val notices = mutableListOf<TaskNotice>()
        val conn = panelConn()
        val caps = PanelCaps(this, conn)
        caps.health.answer(conn, "0.50.1")
        runCurrent()
        server.answer("work_task_settings_effective", "{}")
        server.answer("work_task_uncommitted_files", "[]")
        val w = TaskWrites(backgroundScope, caps.caps, server::clientFor, {})
        backgroundScope.launch { w.notices.collect { notices += it } }
        val pr = first.copy(sourceKind = "forge_pr", sourceMeta = obj("""{"provider":"github","owner_repo":"o/r","number":12,"head_ref":"feat","writeback":false}"""))
        server.answer("work_task_get", json(pr), json(pr.copy(runSeq = 4)))
        server.answer("work_task_set_writeback", "null")
        server.answer("work_task_deliver_pr", PanelServer.dbError("validation error: the task ran again"))
        server.answer("work_task_events", RAN_AGAIN)
        w.requestDeliver(pr)
        settle(this)
        w.confirmDialog()
        settle(this)
        assertTrue(w.dialog.value == null)
        assertEquals(TaskNotice.ChangedElsewhere, notices.last())
        assertFalse(ownDeliveryBounced(pr, pr.copy(runSeq = 4), CodegJson.response.decodeFromString(kotlinx.serialization.builtins.ListSerializer(app.codeg.android.core.model.WorkTaskEvent.serializer()), RAN_AGAIN)))
        assertFalse(ownDeliveryBounced(pr, pr.copy(runSeq = 5), CodegJson.response.decodeFromString(kotlinx.serialization.builtins.ListSerializer(app.codeg.android.core.model.WorkTaskEvent.serializer()), BOUNCED)))
    }

    @Test
    fun `the rebound form shows the issues the server pinned before the push`() = runTest {
        val w = writes()
        val meta = obj("""{"provider":"github","owner_repo":"o/r","writeback":false,"items":[{"number":3,"title":"A"},{"number":4,"title":"B"}]}""")
        val issues = first.copy(sourceKind = "forge_issue", sourceMeta = meta)
        val pinned = issues.copy(runSeq = 4, sourceMeta = JsonObject(meta + ("pr_closes" to JsonArray(listOf(JsonPrimitive(4))))))
        server.answer("work_task_get", json(issues), json(pinned))
        server.answer("work_task_set_writeback", "null")
        server.answer("work_task_deliver_pr", PanelServer.dbError("validation error: push rejected"))
        server.answer("work_task_events", BOUNCED)
        w.requestDeliver(issues)
        settle(this)
        w.confirmDialog()
        settle(this)
        val kept = w.dialog.value as TaskDialog.DeliverPr
        assertTrue(kept.error is DeliveryRoundAdvancedException)
        assertTrue(kept.opensOne && !kept.closesEditable)
        assertEquals(setOf(4), kept.closes)
    }

    private fun shot(kib: Int) = DescriptionBlocks.image("A".repeat(kib * 1024 * 4 / 3), "image/png")

    @Test
    fun `a new photo never cuts the to-do's saved screenshots - only the new picks are capped`() = runTest {
        val w = writes()
        // Chat-made screenshots, 600 + 800 KiB: kept whatever the caps say.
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
        // The request could not take another one: the pick is left out, said; the saved ones stay.
        assertEquals(listOf(a, b), w.editor.value!!.draft.images)
        assertTrue(w.editor.value!!.imagesTrimmed)

        // Smaller saved images: the new-pick budget (1.3 MB) applies to the picks alone.
        val small = chat.copy(config = JsonObject(chat.config + ("prompt_blocks" to JsonArray(listOf(obj("""{"type":"text","text":"see"}"""), shot(100))))))
        server.answer("work_task_get", json(small))
        w.openEdit(small)
        settle(this)
        w.attachEditorImages(2) { listOf(shot(700), shot(700)) }
        settle(this)
        assertEquals(2, w.editor.value!!.draft.images.size)
        assertTrue(w.editor.value!!.imagesTrimmed)
    }

    @Test
    fun `a pick that would push the update request past the server's body limit is left out - saved images travel in it too`() = runTest {
        val w = writes()
        val a = shot(600)
        val b = shot(600)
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
        // 2 × 600 KiB saved travel as ~1.6 MiB of base64: a 500 KiB pick (~0.67 MiB) would make it > 2 MiB.
        w.attachEditorImages(1) { listOf(shot(500)) }
        settle(this)
        assertEquals(listOf(a, b), w.editor.value!!.draft.images)
        assertTrue(w.editor.value!!.imagesTrimmed)
        // A small one still fits.
        w.attachEditorImages(1) { listOf(shot(50)) }
        settle(this)
        assertEquals(3, w.editor.value!!.draft.images.size)
    }

    /** A pull-request update kept in review that landed — only its answer was lost. */
    private val PUBLISHED = """[
        {"id":11,"task_id":42,"kind":"deliver_attempt","actor":"user","payload":{"remote_branch":"feat"}},
        {"id":12,"task_id":42,"kind":"status_changed","actor":"user","payload":{"from":"review","to":"merging"}},
        {"id":13,"task_id":42,"kind":"delivered_pr","actor":"engine","payload":{"pr_url":"https://github.com/o/r/pull/12","kept_in_review":true}},
        {"id":14,"task_id":42,"kind":"status_changed","actor":"engine","payload":{"from":"merging","to":"review","pr_url":"https://github.com/o/r/pull/12"}}
    ]"""

    private fun events(text: String) =
        CodegJson.response.decodeFromString(kotlinx.serialization.builtins.ListSerializer(app.codeg.android.core.model.WorkTaskEvent.serializer()), text)

    @Test
    fun `a delivery that published but lost its answer is reported delivered and never offered again`() = runTest {
        val notices = mutableListOf<TaskNotice>()
        val conn = panelConn()
        val caps = PanelCaps(this, conn)
        caps.health.answer(conn, "0.50.1")
        runCurrent()
        server.answer("work_task_settings_effective", "{}")
        server.answer("work_task_uncommitted_files", "[]")
        val w = TaskWrites(backgroundScope, caps.caps, server::clientFor, {})
        backgroundScope.launch { w.notices.collect { notices += it } }
        val pr = first.copy(sourceKind = "forge_pr", sourceMeta = obj("""{"provider":"github","owner_repo":"o/r","number":12,"head_ref":"feat","writeback":false}"""))
        server.answer("work_task_get", json(pr), json(pr.copy(runSeq = 4)))
        server.answer("work_task_set_writeback", "null")
        server.answer("work_task_deliver_pr", app.codeg.android.feature.settings.PanelServer.ERROR_500 + """{"code":"transport","message":"connection reset"}""")
        server.answer("work_task_events", PUBLISHED)
        w.requestDeliver(pr)
        settle(this)
        w.editDialog { (it as TaskDialog.DeliverPr).copy(markDone = false) }
        w.confirmDialog()
        settle(this)
        assertTrue(w.dialog.value == null)
        assertEquals(1, server.sentTo("work_task_deliver_pr").size)
        assertEquals("https://github.com/o/r/pull/12", (notices.last() as TaskNotice.Delivered).url)
        assertEquals(DeliveryOutcome.Delivered("https://github.com/o/r/pull/12"), deliveryOutcome(pr, pr.copy(runSeq = 4), events(PUBLISHED)))
        // A return to review without the delivery's error is not proof of a bounce either.
        val noError = BOUNCED.replace(""","error":"push rejected"""", "")
        assertEquals(DeliveryOutcome.Unproven, deliveryOutcome(pr, pr.copy(runSeq = 4), events(noError)))
        assertEquals(DeliveryOutcome.Bounced, deliveryOutcome(pr, pr.copy(runSeq = 4), events(BOUNCED)))
    }

    @Test
    fun `a reload that brings another saved image takes out the picture picked here that no longer fits, said`() = runTest {
        val w = writes()
        val a = shot(600)
        val b = shot(600)
        fun with(vararg imgs: JsonObject, title: String = "Fix") = first.copy(
            title = title, status = WorkTaskStatus.Failed, conversationId = null,
            config = JsonObject(
                mapOf(
                    "prompt_blocks" to JsonArray(listOf(obj("""{"type":"text","text":"see"}""")) + imgs),
                    "display_text" to JsonPrimitive("see"),
                ),
            ),
        )
        val opened = with(a)
        val desktop = with(a, b)
        server.answer("work_task_get", json(opened), json(desktop))
        server.answer("work_task_update", json(desktop))
        w.openEdit(opened)
        settle(this)
        val pick = shot(400)
        w.attachEditorImages(1) { listOf(pick) }
        settle(this)
        assertEquals(listOf(a, pick), w.editor.value!!.draft.images)
        assertFalse(w.editor.value!!.imagesTrimmed)
        // Save: the desktop saved a second image meanwhile — a conflict; reload merges all three.
        w.saveEditor()
        settle(this)
        assertTrue(w.editor.value!!.conflict)
        w.rebaseEditor()
        settle(this)
        val state = w.editor.value!!
        assertEquals(listOf(a, b), state.draft.images)
        assertTrue(state.imagesTrimmed)
        // Nothing over the limit is sent: the save goes out without the pick.
        w.updateDraft { it.imagesReviewed() }
        w.saveEditor()
        settle(this)
        val body = server.sentTo("work_task_update").single().body
        assertTrue(body.length < REQUEST_BODY_LIMIT)
    }

    @Test
    fun `the actual request is measured at save - picks over the limit come out, saved images stay`() {
        val a = shot(600)
        val saved = first.copy(
            status = WorkTaskStatus.Failed, conversationId = null,
            config = JsonObject(mapOf("prompt_blocks" to JsonArray(listOf(obj("""{"type":"text","text":"see"}"""), a, shot(600))), "display_text" to JsonPrimitive("see"))),
        )
        val picks = listOf(shot(400), shot(100))
        val draft = TaskDraft.forEdit(saved).let { it.withPicked(it.images + picks) }
        assertEquals(picks, draft.pickedImages)
        val (fit, dropped) = draft.withPicksFitting { d ->
            CodegJson.request.encodeToString(app.codeg.android.core.model.WorkTaskUpdateBody.serializer(), d.updateBody(saved, selectionFlags = true)).length.toLong()
        }
        assertTrue(dropped)
        assertEquals(TaskDraft.forEdit(saved).images, fit.images.take(2))
        assertTrue(fit.images.size < draft.images.size)
    }

    @Test
    fun `an older delivery's record before a follow-up moved the round on is not this failed attempt's success`() = runTest {
        val notices = mutableListOf<TaskNotice>()
        val conn = panelConn()
        val caps = PanelCaps(this, conn)
        caps.health.answer(conn, "0.50.1")
        runCurrent()
        server.answer("work_task_settings_effective", "{}")
        server.answer("work_task_uncommitted_files", "[]")
        val w = TaskWrites(backgroundScope, caps.caps, server::clientFor, {})
        backgroundScope.launch { w.notices.collect { notices += it } }
        // Round 3 is the review an earlier update (kept in review) left; this update fails before
        // it starts, while the desktop follows up: round 4, run and back to review.
        val older = """[
            {"id":11,"task_id":42,"kind":"deliver_attempt","actor":"user","payload":{}},
            {"id":12,"task_id":42,"kind":"status_changed","actor":"user","payload":{"from":"review","to":"merging"}},
            {"id":13,"task_id":42,"kind":"delivered_pr","actor":"engine","payload":{"pr_url":"https://github.com/o/r/pull/12","kept_in_review":true}},
            {"id":14,"task_id":42,"kind":"status_changed","actor":"engine","payload":{"from":"merging","to":"review"}},
            {"id":15,"task_id":42,"kind":"user_action","actor":"user","payload":{"action":"return"}},
            {"id":16,"task_id":42,"kind":"status_changed","actor":"user","payload":{"from":"review","to":"running"}},
            {"id":17,"task_id":42,"kind":"status_changed","actor":"engine","payload":{"from":"running","to":"review"}}
        ]"""
        val pr = first.copy(sourceKind = "forge_pr", sourceMeta = obj("""{"provider":"github","owner_repo":"o/r","number":12,"head_ref":"feat","writeback":false}"""))
        assertEquals(DeliveryOutcome.Unproven, deliveryOutcome(pr, pr.copy(runSeq = 4), events(older)))
        server.answer("work_task_get", json(pr), json(pr.copy(runSeq = 4)))
        server.answer("work_task_set_writeback", "null")
        server.answer("work_task_deliver_pr", PanelServer.dbError("validation error: the task ran again"))
        server.answer("work_task_events", older)
        w.requestDeliver(pr)
        settle(this)
        w.confirmDialog()
        settle(this)
        assertTrue(w.dialog.value == null)
        assertEquals(TaskNotice.ChangedElsewhere, notices.last())
        assertTrue(notices.none { it is TaskNotice.Delivered })
    }

    @Test
    fun `a template's screenshots under the hard limit are saved whole - only pictures picked here are ever taken out`() = runTest {
        val w = writes()
        server.answer("list_all_folder_details", """[{"id":3,"name":"app","path":"/a","kind":"regular"}]""")
        server.answer("work_task_create", json(first))
        // ~1.9 MiB on the wire: under the server's 2 MiB, inside the 128 KiB admission margin.
        val t1 = shot(730)
        val t2 = shot(730)
        val tpl = app.codeg.android.core.model.WorkTaskTemplate(
            1, "Shots", "Layout",
            JsonObject(mapOf("display_text" to JsonPrimitive("like this"), "prompt_blocks" to JsonArray(listOf(obj("""{"type":"text","text":"like this"}"""), t1, t2)))),
        )
        w.openNew(3)
        settle(this)
        w.applyTemplate(tpl)
        assertTrue(w.editor.value!!.draft.pickedImages.isEmpty())
        w.saveEditor()
        settle(this)
        val body = server.sentTo("work_task_create").single().body
        assertTrue(body.toByteArray().size in (REQUEST_BODY_LIMIT - REQUEST_MARGIN)..REQUEST_BODY_LIMIT)
        assertTrue(body.contains(t1["data"].toString()) && body.contains(t2["data"].toString()))
        // A picture picked next to them that would pass the hard limit is the one taken out.
        val d = TaskDraft.forNew(3).withTemplate(tpl).let { it.withPicked(it.images + shot(200)) }
        val (fit, dropped) = d.withPicksFitting { x -> CodegJson.request.encodeToString(app.codeg.android.core.model.WorkTaskDraftBody.serializer(), x.withTitle("Layout").createBody()).toByteArray().size.toLong() }
        assertTrue(dropped)
        assertEquals(listOf(t1, t2), fit.images)
    }

    @Test
    fun `a template saved from this editor brings its screenshots back as its own, not as picks`() {
        val pick = shot(300)
        val draft = TaskDraft.forNew(3).withTitle("Shots").withDescription("see").let { it.withPicked(it.images + pick) }
        assertEquals(listOf(pick), draft.pickedImages)
        val body = draft.templateBody()
        val tpl = app.codeg.android.core.model.WorkTaskTemplate(1, body.name, body.title, body.config)
        val applied = draft.withTemplate(tpl)
        assertEquals(listOf(pick), applied.images)
        assertTrue(applied.pickedImages.isEmpty())
        // Nothing is eligible to come out, however tight the limit.
        assertFalse(applied.withPicksFitting(limit = 1) { 10L }.second)
    }

    @Test
    fun `a screenshot picked here and saved elsewhere too is the saved copy after a reload - never taken out`() {
        val a = shot(300)
        val x = shot(200)
        fun with(vararg imgs: JsonObject) = first.copy(
            status = WorkTaskStatus.Failed, conversationId = null,
            config = JsonObject(mapOf("prompt_blocks" to JsonArray(listOf(obj("""{"type":"text","text":"see"}""")) + imgs), "display_text" to JsonPrimitive("see"))),
        )
        val draft = TaskDraft.forEdit(with(a)).let { it.withPicked(it.images + x) }
        assertEquals(listOf(x), draft.pickedImages)
        // Another editor saved the very same screenshot onto the card.
        val rebased = draft.rebasedOn(with(a, x))
        assertEquals(listOf(a, x), rebased.images)
        assertTrue(rebased.pickedImages.isEmpty())
        assertFalse(rebased.withPicksFitting(limit = 1) { 10L }.second)
        // A pick the server does not have stays a pick, entry by entry.
        val y = shot(100)
        val both = TaskDraft.forEdit(with(a)).let { it.withPicked(it.images + x + y) }.rebasedOn(with(a, x))
        assertEquals(listOf(a, x, y), both.images)
        assertEquals(listOf(y), both.pickedImages)
    }

    @Test
    fun `a request still over the hard limit with nothing picked to take out is not sent - the whole draft stays, with the reason`() = runTest {
        val w = writes()
        server.answer("list_all_folder_details", """[{"id":3,"name":"app","path":"/a","kind":"regular"}]""")
        server.answer("work_task_create", json(first))
        val t1 = shot(730)
        val t2 = shot(730)
        val tpl = app.codeg.android.core.model.WorkTaskTemplate(
            1, "Shots", "Layout",
            JsonObject(mapOf("display_text" to JsonPrimitive("like this"), "prompt_blocks" to JsonArray(listOf(obj("""{"type":"text","text":"like this"}"""), t1, t2)))),
        )
        w.openNew(3)
        settle(this)
        w.applyTemplate(tpl)
        // Pasted diagnostics: the description travels twice (its block and display_text).
        val diagnostics = "trace line\n".repeat(6000)
        w.updateDraft { it.withDescription(diagnostics) }
        w.saveEditor()
        settle(this)
        assertTrue(server.sentTo("work_task_create").isEmpty())
        val state = w.editor.value!!
        assertTrue(state.error is RequestTooLargeException)
        assertFalse(state.saving)
        assertEquals(listOf(t1, t2), state.draft.images)
        assertEquals(diagnostics, state.draft.description)

        // The same guard holds a follow-up whose note would not fit.
        server.answer("work_task_get", json(first))
        server.answer("work_task_return", "null")
        w.requestFollowUp(first)
        w.editDialog { (it as TaskDialog.FollowUp).copy(text = "x".repeat(2_200_000)) }
        w.confirmDialog()
        settle(this)
        assertTrue(server.sentTo("work_task_return").isEmpty())
        assertTrue((w.dialog.value as TaskDialog.FollowUp).error is RequestTooLargeException)
    }
}
