package app.codeg.android.feature.tasks

import app.codeg.android.core.model.WorkTask
import app.codeg.android.core.model.WorkTaskStatus
import app.codeg.android.core.model.WorkTaskTemplate
import app.codeg.android.core.model.WorkTaskUpdateBody
import app.codeg.android.core.network.CodegJson
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * The editor's merge rules (appendix E §E.7.1 item 10, sync plan §3.6 "看板编辑"): only touched
 * fields are written, onto the row read right before saving; the untouched agent selection is
 * never echoed back on 0.48+ (`selectionUntouched: true`) and is the fresh row's own below it.
 */
class TaskDraftTest {

    private val opened: WorkTask = WorkTaskFixtures.full.copy(status = WorkTaskStatus.Failed, conversationId = null, conversationSelection = null)

    private fun encode(b: WorkTaskUpdateBody) = CodegJson.request.encodeToString(WorkTaskUpdateBody.serializer(), b)

    @Test
    fun `only the title changed - config goes back exactly as the server has it, with selectionUntouched`() {
        val draft = TaskDraft.forEdit(opened).withTitle("New title")
        val body = draft.updateBody(opened, selectionFlags = true)
        assertEquals("New title", body.draft.title)
        assertEquals(opened.config, body.draft.config)
        assertEquals(true, body.selectionUntouched)
        assertEquals(false, body.selectionReset)
        assertTrue(encode(body).contains("\"selectionUntouched\":true"))
    }

    @Test
    fun `untouched selection is the FRESH row's, never the one the editor opened on`() {
        // The desktop picked another model meanwhile.
        val freshConfig = JsonObject(opened.config + ("config_values" to JsonObject(mapOf("model" to JsonPrimitive("sonnet")))))
        val fresh = opened.copy(config = freshConfig)
        val withFlags = TaskDraft.forEdit(opened).withTitle("T").updateBody(fresh, selectionFlags = true)
        assertEquals(freshConfig["config_values"], withFlags.draft.config["config_values"])
        // An older server stores what it gets: the fresh tuple, and no flags at all.
        val old = TaskDraft.forEdit(opened).withTitle("T").updateBody(fresh, selectionFlags = false)
        assertEquals(freshConfig["config_values"], old.draft.config["config_values"])
        assertNull(old.selectionUntouched)
        assertNull(old.selectionReset)
        assertFalse(encode(old).contains("selection"))
    }

    @Test
    fun `a description edit replaces the one text block only`() {
        val body = TaskDraft.forEdit(opened).withDescription("  Validate on submit  ").updateBody(opened, selectionFlags = true)
        val cfg = body.draft.config
        assertEquals(JsonPrimitive("Validate on submit"), cfg["display_text"])
        assertEquals("Validate on submit", (cfg["prompt_blocks"]!!.jsonArray[0].jsonObject["text"] as JsonPrimitive).content)
        assertEquals(opened.config["deliverable"], cfg["deliverable"])
        assertEquals(opened.config["label_snapshot"], cfg["label_snapshot"])
        assertEquals(opened.title, body.draft.title)
    }

    @Test
    fun `a description with references is read-only and its blocks go back verbatim`() {
        val blocks = JsonArray(
            listOf(
                JsonObject(mapOf("type" to JsonPrimitive("text"), "text" to JsonPrimitive("see"))),
                JsonObject(mapOf("type" to JsonPrimitive("resource_link"), "uri" to JsonPrimitive("file:///src/a.kt"), "name" to JsonPrimitive("a.kt"))),
            ),
        )
        val withRef = opened.copy(config = JsonObject(opened.config + ("prompt_blocks" to blocks)))
        val draft = TaskDraft.forEdit(withRef)
        assertFalse(draft.descriptionEditable)
        val body = draft.withTitle("T").updateBody(withRef, selectionFlags = true)
        assertEquals(blocks, body.draft.config["prompt_blocks"])
        assertTrue(TaskDraft.isPlainTextBlocks(null))
        assertTrue(TaskDraft.isPlainTextBlocks(JsonArray(emptyList())))
        // Text after an image is not this editor's shape either.
        val imageFirst = JsonArray(listOf(image("upload://1"), JsonObject(mapOf("type" to JsonPrimitive("text"), "text" to JsonPrimitive("x")))))
        assertNull(DescriptionBlocks.parse(imageFirst))
    }

    private fun image(uri: String) = JsonObject(mapOf("type" to JsonPrimitive("image"), "uri" to JsonPrimitive(uri)))

    private val withImage: WorkTask
        get() = opened.copy(
            config = JsonObject(
                opened.config + ("prompt_blocks" to JsonArray(listOf(JsonObject(mapOf("type" to JsonPrimitive("text"), "text" to JsonPrimitive("see"))), image("upload://1")))) +
                    ("display_text" to JsonPrimitive("see")),
            ),
        )

    @Test
    fun `a description with images is edited here - the text replaced, the images kept, added or removed`() {
        val draft = TaskDraft.forEdit(withImage)
        assertTrue(draft.descriptionEditable)
        assertEquals(listOf(image("upload://1")), draft.images)
        // Only the text: the stored image stays, after the new prose.
        val text = draft.withDescription("look here").updateBody(withImage, selectionFlags = true).draft.config
        assertEquals(
            JsonArray(listOf(JsonObject(mapOf("type" to JsonPrimitive("text"), "text" to JsonPrimitive("look here"))), image("upload://1"))),
            text["prompt_blocks"],
        )
        // A picked image goes after the stored one, as its own block; the text is untouched.
        val picked = DescriptionBlocks.image("QUJD", "image/png")
        val added = draft.withImages(draft.images + picked).updateBody(withImage, selectionFlags = true).draft.config
        assertEquals(
            """[{"type":"text","text":"see"},{"type":"image","uri":"upload://1"},{"type":"image","data":"QUJD","mime_type":"image/png"}]""",
            added["prompt_blocks"].toString(),
        )
        assertEquals(JsonPrimitive("see"), added["display_text"])
        // Removing the only image leaves plain text.
        val removed = draft.withImages(emptyList()).updateBody(withImage, selectionFlags = true).draft.config
        assertEquals("""[{"type":"text","text":"see"}]""", removed["prompt_blocks"].toString())
        // An image-only brief has no empty text block in front, and is a brief.
        val only = draft.withDescription("").updateBody(withImage, selectionFlags = true).draft.config
        assertEquals(JsonArray(listOf(image("upload://1"))), only["prompt_blocks"])
        assertNull(draft.withDescription("").problem())
        assertEquals(DraftProblem.DESCRIPTION, draft.withDescription("").withImages(emptyList()).problem())
    }

    @Test
    fun `an image change over a description the desktop changed since stops the save, and a reload keeps the desktop's images`() {
        val desktop = withImage.copy(
            config = JsonObject(withImage.config + ("prompt_blocks" to JsonArray(withImage.promptBlocks!! + image("upload://2")))),
        )
        val draft = TaskDraft.forEdit(withImage).withDescription("phone text")
        try {
            draft.updateBody(desktop, selectionFlags = true)
            fail("expected a conflict")
        } catch (e: TaskChangedElsewhereException) {
            assertTrue(TaskSnapshotField.EDITED_FIELDS in e.fields)
        }
        // The text carries over knowingly; the image set the phone did not touch is the desktop's.
        val blocks = draft.rebasedOn(desktop).updateBody(desktop, selectionFlags = true).draft.config["prompt_blocks"] as JsonArray
        assertEquals("phone text", (blocks[0].jsonObject["text"] as JsonPrimitive).content)
        assertEquals(listOf(image("upload://1"), image("upload://2")), blocks.drop(1))
    }

    @Test
    fun `a template with images brings them as the description's images`() {
        val tpl = WorkTaskTemplate(1, "Shot", "Fix the layout", JsonObject(mapOf("display_text" to JsonPrimitive("like this"), "prompt_blocks" to withImage.promptBlocks!!)))
        val d = TaskDraft.forNew(3).withTemplate(tpl)
        assertNull(d.templateBlocks)
        assertEquals(listOf(image("upload://1")), d.images)
        assertEquals("""[{"type":"text","text":"like this"},{"type":"image","uri":"upload://1"}]""", d.createBody().config["prompt_blocks"].toString())
    }

    @Test
    fun `a to-do from a chat message takes the text, its first line as the title`() {
        val d = TaskDraft.fromMessage("  Fix the login page\nIt breaks on Safari.  ", 3)
        assertEquals("Fix the login page", d.title)
        assertEquals("Fix the login page\nIt breaks on Safari.", d.description)
        assertEquals(3, d.folderId)
        assertNull(d.problem())
        assertEquals("x".repeat(80), TaskDraft.fromMessage("x".repeat(200), null).title)
    }

    @Test
    fun `a touched field changed elsewhere stops the save, an untouched one is taken from the server`() {
        val renamed = opened.copy(title = "Desktop title")
        try {
            TaskDraft.forEdit(opened).withTitle("Phone title").updateBody(renamed, selectionFlags = true)
            fail("expected a conflict")
        } catch (e: TaskChangedElsewhereException) {
            assertTrue(TaskSnapshotField.EDITED_FIELDS in e.fields)
        }
        // Editing only the base branch keeps the desktop's new title.
        val body = TaskDraft.forEdit(opened).withBaseBranch("dev").updateBody(renamed, selectionFlags = true)
        assertEquals("Desktop title", body.draft.title)
        assertEquals(JsonPrimitive("dev"), body.draft.config["base_branch"])
    }

    @Test
    fun `a task that started meanwhile cannot be edited`() {
        val running = opened.copy(status = WorkTaskStatus.Running, runSeq = opened.runSeq + 1)
        try {
            TaskDraft.forEdit(opened).withTitle("x").updateBody(running, selectionFlags = true)
            fail("expected a conflict")
        } catch (e: TaskChangedElsewhereException) {
            assertTrue(TaskSnapshotField.STATUS in e.fields)
        }
    }

    @Test
    fun `picking an agent writes its own tuple, inherit is a reset on 0_48+ and an empty tuple below`() {
        val picked = TaskDraft.forEdit(opened).withAgent(AgentChoice.Agent("codex")).updateBody(opened, selectionFlags = true)
        assertEquals(JsonPrimitive("codex"), picked.draft.config["agent_type"])
        assertEquals(JsonNull, picked.draft.config["mode_id"])
        assertEquals(JsonObject(emptyMap()), picked.draft.config["config_values"])
        assertEquals(false, picked.selectionUntouched)
        assertEquals(false, picked.selectionReset)

        val reset = TaskDraft.forEdit(opened).withAgent(AgentChoice.Inherit).updateBody(opened, selectionFlags = true)
        assertEquals(true, reset.selectionReset)
        assertEquals(false, reset.selectionUntouched)
        assertEquals(opened.config["config_values"], reset.draft.config["config_values"])

        val old = TaskDraft.forEdit(opened).withAgent(AgentChoice.Inherit).updateBody(opened, selectionFlags = false)
        assertEquals(JsonNull, old.draft.config["agent_type"])
        assertNull(old.draft.config["label_snapshot"])
        assertNull(old.selectionReset)

        // Picking the agent the task already has changes nothing.
        val same = TaskDraft.forEdit(opened).withAgent(AgentChoice.Agent("claude_code")).updateBody(opened, selectionFlags = true)
        assertEquals(true, same.selectionUntouched)
        assertEquals(opened.config, same.draft.config)
    }

    @Test
    fun `a task bound to a conversation keeps its agent`() {
        val bound = opened.copy(conversationId = 881)
        assertTrue(TaskDraft.forEdit(bound).agentLocked())
        assertFalse(TaskDraft.forEdit(bound).agentLocked(selectionReplacesConversation = true))
        try {
            TaskDraft.forEdit(opened).withAgent(AgentChoice.Agent("codex")).updateBody(bound, selectionFlags = true)
            fail("expected a conflict: it got a conversation since")
        } catch (_: TaskChangedElsewhereException) {
        }
    }

    @Test
    fun `create - inherit travels as agent_type null, a template brings title and description only`() {
        val body = TaskDraft.forNew(3).withTitle(" T ").withDescription("Do it").createBody()
        assertEquals(3, body.folderId)
        assertEquals("T", body.title)
        assertEquals(JsonNull, body.config["agent_type"])
        assertEquals(JsonNull, body.config["base_branch"])
        assertEquals(
            """{"folder_id":3,"title":"T","config":{"prompt_blocks":[{"type":"text","text":"Do it"}],"display_text":"Do it","agent_type":null,"mode_id":null,"config_values":{},"base_branch":null}}""",
            CodegJson.request.encodeToString(app.codeg.android.core.model.WorkTaskDraftBody.serializer(), body),
        )
        val tpl = WorkTaskTemplate(1, "Lint", "Run lint", JsonObject(mapOf("display_text" to JsonPrimitive("pnpm lint"), "agent_type" to JsonPrimitive("codex"))))
        val fromTemplate = TaskDraft.forNew(3).withTemplate(tpl)
        assertEquals("Run lint", fromTemplate.title)
        assertEquals("pnpm lint", fromTemplate.description)
        assertEquals(AgentChoice.Inherit, fromTemplate.agent)
        assertEquals(DraftProblem.FOLDER, TaskDraft.forNew(null).withTitle("a").withDescription("b").problem())
        assertEquals(DraftProblem.TITLE, TaskDraft.forNew(1).problem())
    }

    @Test
    fun `folder and base branch are fixed once the task has a worktree or came from a forge item`() {
        assertTrue(TaskDraft.forEdit(WorkTaskFixtures.v046).folderEditable)
        assertFalse(TaskDraft.forEdit(WorkTaskFixtures.v046.copy(sourceKind = "forge_issue")).folderEditable)
        assertFalse(TaskDraft.forEdit(opened).folderEditable)
        assertFalse(TaskDraft.forEdit(opened).baseBranchEditable)
        assertTrue(TaskDraft.forEdit(WorkTaskFixtures.v046).baseBranchEditable)
    }

    private val imageOnly = JsonArray(listOf(JsonObject(mapOf("type" to JsonPrimitive("image"), "uri" to JsonPrimitive("upload://1")))))

    @Test
    fun `an attachment-only task can be edited, its blocks kept`() {
        val shot = opened.copy(config = JsonObject(opened.config + ("prompt_blocks" to imageOnly) + ("display_text" to JsonPrimitive(""))))
        val draft = TaskDraft.forEdit(shot).withTitle("Renamed")
        assertNull(draft.problem())
        val body = draft.updateBody(shot, selectionFlags = true)
        assertEquals(imageOnly, body.draft.config["prompt_blocks"])
        // Plain text blanked by hand is still no brief.
        assertEquals(DraftProblem.DESCRIPTION, TaskDraft.forEdit(opened).withDescription("  ").problem())
    }

    @Test
    fun `reload after a conflict rebuilds on the fresh row - the desktop's new image and reference stay`() {
        val draft = TaskDraft.forEdit(opened).withTitle("Phone title").withDescription("phone text")
        val fresh = opened.copy(title = "Desktop title", config = JsonObject(opened.config + ("prompt_blocks" to imageOnly)))
        val rebased = draft.rebasedOn(fresh)
        assertEquals(fresh, rebased.original)
        assertEquals("Phone title", rebased.title)
        val body = rebased.updateBody(fresh, selectionFlags = true)
        // The phone's text over the desktop's new image, which stays.
        assertEquals(imageOnly.single(), (body.draft.config["prompt_blocks"] as JsonArray).last())
        assertEquals("Phone title", body.draft.title)
        // A description that gained a reference is left as the server has it.
        val ref = JsonArray(listOf(JsonObject(mapOf("type" to JsonPrimitive("resource_link"), "uri" to JsonPrimitive("file:///a")))))
        val withRef = opened.copy(title = "Desktop title", config = JsonObject(opened.config + ("prompt_blocks" to ref)))
        val locked = draft.rebasedOn(withRef)
        assertFalse(locked.descriptionEditable)
        assertFalse(DraftField.DESCRIPTION in locked.touched)
        assertEquals(ref, locked.updateBody(withRef, selectionFlags = true).draft.config["prompt_blocks"])
        // A description still plain text keeps the phone's edit.
        val plain = opened.copy(title = "Desktop title")
        assertEquals(JsonPrimitive("phone text"), draft.rebasedOn(plain).updateBody(plain, selectionFlags = true).draft.config["display_text"])
    }
}
