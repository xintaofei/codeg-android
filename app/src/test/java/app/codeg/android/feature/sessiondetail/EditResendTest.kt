package app.codeg.android.feature.sessiondetail

import app.codeg.android.core.model.AcpEvent
import app.codeg.android.core.model.ContentBlock
import app.codeg.android.core.model.ImageData
import app.codeg.android.core.model.LiveSessionSnapshot
import app.codeg.android.core.model.MessageTurn
import app.codeg.android.core.model.PromptBody
import app.codeg.android.core.model.PromptInputBlock
import app.codeg.android.core.model.RewindTargetBody
import app.codeg.android.core.model.TurnRole
import app.codeg.android.core.model.TurnUsage
import app.codeg.android.core.model.TurnWindowState
import app.codeg.android.core.network.CodegJson
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

/** Edit and resend: what offers an edit, what goes out, and — above all — what never does. */
class EditResendTest {

    private fun user(id: String, text: String = "q $id", agentId: String? = "agent-$id", vararg images: ImageData) = MessageTurn(
        id, TurnRole.USER,
        listOf<ContentBlock>(ContentBlock.Text(text)) + images.map { ContentBlock.Image(it) },
        Instant.EPOCH, agentMessageId = agentId,
    )

    private fun reply(id: String, agentId: String? = null) =
        MessageTurn(id, TurnRole.ASSISTANT, listOf(ContentBlock.Text("a $id")), Instant.EPOCH, agentMessageId = agentId)

    private val transcript = listOf(user("u0"), reply("a0"), user("u1"), reply("a1"), user("u2"), reply("a2"))
    private val top = TurnWindowState(offset = 0, total = 6, prefixHash = FNV_SEED_HEX)

    private fun plan(
        turn: MessageTurn? = transcript[2],
        rewindConnection: String? = "c1",
        connection: String? = "c1",
        attached: Boolean = true,
        busy: Boolean = false,
        queued: Boolean = false,
        text: String = "edited",
    ) = EditResend.plan(
        turn = turn,
        firstUserTurnId = EditResend.firstUserTurnId(top, transcript, emptyList()),
        newText = text,
        connectionId = connection,
        rewindConnection = rewindConnection,
        streamAttached = attached,
        busy = busy,
        queued = queued,
        conversationId = 7,
    )

    // region The gate: only the connection's own `rewind_supported`

    @Test
    fun `no rewind_supported on the connection sends nothing — the v0_48 server case`() {
        // A v0.48 server never sends `rewind_supported` and ignores a prompt's `rewind`: the edit
        // would go out as a new message. Counterfactual: with no evidence, no plan to send.
        val gate = RewindGate()
        gate.onSnapshot("c1", LiveSessionSnapshot.fromWire(snapshotJson("""{"connection_id":"c1"}"""), CodegJson.response).rewindSupported)
        assertNull(gate.connection)
        assertEquals(EditPlan.Refuse(EditRefusal.UNSUPPORTED), plan(rewindConnection = gate.connection))
        assertEquals(EditPlan.Refuse(EditRefusal.UNSUPPORTED), plan(rewindConnection = null))
    }

    @Test
    fun `no rewind_supported hides the entry, and so does a delegated sub-session`() {
        fun summary(parentId: Int? = null, kind: String? = null) = app.codeg.android.core.model.ConversationSummary(
            id = 7, folderId = 1, agentType = app.codeg.android.core.model.AgentType.CLAUDE_CODE,
            status = app.codeg.android.core.model.ConversationStatus.COMPLETED,
            createdAt = Instant.EPOCH, updatedAt = Instant.EPOCH, parentId = parentId, kind = kind,
        )
        assertFalse(EditResend.offersEdit(rewindSupported = false, summary = summary()))
        assertTrue(EditResend.offersEdit(rewindSupported = true, summary = summary()))
        assertFalse(EditResend.offersEdit(rewindSupported = true, summary = null))
        assertFalse(EditResend.offersEdit(rewindSupported = true, summary = summary(parentId = 3, kind = "delegate")))
        assertTrue(EditResend.offersEdit(rewindSupported = true, summary = summary(parentId = 3, kind = "ask")))
    }

    @Test
    fun `evidence from another connection, or with the stream off it, sends nothing`() {
        assertEquals(EditPlan.Refuse(EditRefusal.UNSUPPORTED), plan(rewindConnection = "c0", connection = "c1"))
        assertEquals(EditPlan.Refuse(EditRefusal.UNSUPPORTED), plan(attached = false))
        assertEquals(EditPlan.Refuse(EditRefusal.UNSUPPORTED), plan(connection = null))
    }

    @Test
    fun `the gate follows its connection's own word`() {
        val gate = RewindGate()
        gate.onEvent("c1", supported = true)
        assertTrue(gate.allows("c1"))
        assertFalse(gate.allows("c2"))
        // An event for another connection saying false doesn't touch c1's evidence.
        gate.onEvent("c2", supported = false)
        assertTrue(gate.allows("c1"))
        gate.onEvent("c1", supported = false)
        assertFalse(gate.allows("c1"))

        // A snapshot is the connection's whole state: without the key it is false.
        gate.onSnapshot("c1", supported = true)
        assertTrue(gate.allows("c1"))
        gate.onSnapshot("c1", supported = false)
        assertFalse(gate.allows("c1"))
        // Attached to another connection: the old evidence goes.
        gate.onSnapshot("c1", supported = true)
        gate.onSnapshot("c2", supported = false)
        assertFalse(gate.allows("c1"))
        gate.onEvent("c3", supported = true)
        gate.clear()
        assertFalse(gate.allows("c3"))
        assertFalse(gate.allows(null))
    }

    @Test
    fun `rewind_supported is read off the event and the snapshot`() {
        val json = CodegJson.response
        assertEquals(
            AcpEvent.RewindSupported(true),
            AcpEvent.fromWire(json.parseToJsonElement("""{"type":"rewind_supported","supported":true}""").jsonObject, json),
        )
        assertTrue(LiveSessionSnapshot.fromWire(snapshotJson("""{"connection_id":"c1","rewind_supported":true}"""), json).rewindSupported)
        assertFalse(LiveSessionSnapshot.fromWire(snapshotJson("""{"connection_id":"c1"}"""), json).rewindSupported)
    }

    private fun snapshotJson(raw: String) = CodegJson.response.parseToJsonElement(raw).jsonObject

    // endregion

    // region What goes out

    @Test
    fun `an edit goes out with the original text and its images, on the reporting connection`() {
        val image = ImageData("aGk=", "image/png", "file:///x.png")
        val turn = user("u1", text = "first line\nsecond", agentId = "uuid-1", image)
        val sent = plan(turn = turn, text = "  new text  ") as EditPlan.Send
        assertEquals("c1", sent.connectionId)
        assertEquals(RewindTargetBody(agentMessageId = "uuid-1", text = "first line\nsecond"), sent.rewind)
        assertEquals(
            listOf(PromptInputBlock.Text("new text"), PromptInputBlock.Image("aGk=", "image/png", "file:///x.png")),
            sent.blocks,
        )
    }

    @Test
    fun `the body carries rewind in camelCase, and a plain prompt carries none`() {
        val edit = PromptBody("c1", listOf(PromptInputBlock.Text("x")), 3, 7, "m1", RewindTargetBody("uuid-1", "old"))
        assertEquals(
            """{"connectionId":"c1","blocks":[{"type":"text","text":"x"}],"folderId":3,"conversationId":7,"clientMessageId":"m1",""" +
                """"rewind":{"agentMessageId":"uuid-1","text":"old"}}""",
            CodegJson.request.encodeToString(PromptBody.serializer(), edit),
        )
        val plain = CodegJson.request.encodeToString(PromptBody.serializer(), PromptBody("c1", listOf(PromptInputBlock.Text("x")), 3, 7, "m1"))
        assertFalse(plain.contains("rewind"))
    }

    @Test
    fun `busy, queued and empty edits wait`() {
        assertEquals(EditPlan.Refuse(EditRefusal.BUSY), plan(busy = true))
        assertEquals(EditPlan.Refuse(EditRefusal.QUEUED), plan(queued = true))
        assertEquals(EditPlan.Refuse(EditRefusal.EMPTY), plan(text = "   "))
    }

    // endregion

    // region Which messages offer an edit

    @Test
    fun `the first message, one with no agent id, and replies offer none`() {
        val first = EditResend.firstUserTurnId(top, transcript, emptyList())
        assertEquals("u0", first)
        assertNull(EditResend.eligibility(transcript[0], first))
        assertEquals(EditEligibility.EDITABLE, EditResend.eligibility(transcript[2], first))
        assertNull(EditResend.eligibility(user("u9", agentId = null), first))
        // An assistant turn carries an agent id too (a fork point) — never an edit.
        assertNull(EditResend.eligibility(reply("a9", agentId = "msg_1"), first))
        assertEquals(EditPlan.Refuse(EditRefusal.NOT_EDITABLE), plan(turn = transcript[0]))
        assertEquals(EditPlan.Refuse(EditRefusal.NOT_EDITABLE), plan(turn = user("u9", agentId = null)))
    }

    @Test
    fun `a paged window excludes no first message — the server refuses the real one`() {
        val paged = TurnWindowState(offset = 40, total = 46, prefixHash = FNV_SEED_HEX)
        assertNull(EditResend.firstUserTurnId(paged, transcript, emptyList()))
        assertEquals(setOf("u0", "u1", "u2"), EditResend.editableTurns(paged, transcript, emptyList()).keys)
        assertEquals(setOf("u1", "u2"), EditResend.editableTurns(top, transcript, emptyList()).keys)
    }

    @Test
    fun `a message whose images were not stored is not editable, and says so (U10)`() {
        val stored = user("u1", agentId = "a", images = *arrayOf(ImageData("aGk=", "image/png")))
        val lost = user("u2", agentId = "b", images = *arrayOf(ImageData("", "image/png", "file:///gone.png")))
        val first = "u0"
        assertEquals(EditEligibility.EDITABLE, EditResend.eligibility(stored, first))
        assertEquals(EditEligibility.IMAGES_NOT_STORED, EditResend.eligibility(lost, first))
        assertEquals(EditPlan.Refuse(EditRefusal.IMAGES_NOT_STORED), plan(turn = lost))
        // Nothing is dropped silently: no plan sends a message with fewer images than it had.
        val sent = plan(turn = stored) as EditPlan.Send
        assertEquals(1, sent.blocks.count { it is PromptInputBlock.Image })
    }

    // endregion

    // region The cut

    @Test
    fun `cutting a server turn cuts the window there and drops the local batch`() {
        val window = TurnWindowState(offset = 10, total = 16, prefixHash = FNV_SEED_HEX)
        val local = listOf(user("p1", agentId = null), reply("live-1"))
        val cut = EditResend.cut(transcript, local, window, batchStart = 16, turnId = "u1")!!
        assertEquals(listOf("u0", "a0"), cut.turns.map { it.id })
        assertTrue(cut.localTurns.isEmpty())
        assertEquals(12, cut.window!!.total)
        assertEquals(10, cut.window!!.offset)
        assertFalse(cut.keepsBatch)
        assertEquals(12, cut.baseline)
        assertEquals(0, cut.priorPrompts)
    }

    @Test
    fun `cutting a local turn keeps the batch where it starts`() {
        val local = listOf(user("p1"), reply("live-1"), user("p2"), reply("live-2"))
        val cut = EditResend.cut(transcript, local, top, batchStart = 6, turnId = "p2")!!
        assertEquals(transcript, cut.turns)
        assertEquals(listOf("p1", "live-1"), cut.localTurns.map { it.id })
        assertTrue(cut.keepsBatch)
        assertEquals(6, cut.baseline)
        assertEquals(1, cut.priorPrompts)
        assertNull(EditResend.cut(transcript, local, top, batchStart = 6, turnId = "nowhere"))
    }

    // endregion

    // region A message this client sent gets its agent id from a placed read

    private fun t(id: String, role: TurnRole, text: String = "x", agentId: String? = null, usage: TurnUsage? = null) =
        MessageTurn(id, role, listOf(ContentBlock.Text(text)), Instant.EPOCH, usage = usage, agentMessageId = agentId)

    @Test
    fun `a read that lines up names the local prompts`() {
        val local = listOf(t("pending-1", TurnRole.USER, "hello  world"), t("live-1", TurnRole.ASSISTANT))
        val read = listOf(t("turn-6", TurnRole.USER, "hello world", agentId = "uuid-6"), t("turn-7", TurnRole.ASSISTANT, usage = TurnUsage(outputTokens = 3)))
        val patched = applyMetadataPatches(local, turnMetadataPatches(local, read))
        assertEquals("uuid-6", patched[0].agentMessageId)
        assertEquals("turn-6", patched[0].sourceTurnId)
    }

    @Test
    fun `a read whose prompts differ names none`() {
        val local = listOf(t("pending-1", TurnRole.USER, "hello"), t("live-1", TurnRole.ASSISTANT))
        val other = listOf(t("turn-6", TurnRole.USER, "something else", agentId = "uuid-6"), t("turn-7", TurnRole.ASSISTANT))
        assertNull(applyMetadataPatches(local, turnMetadataPatches(local, other))[0].agentMessageId)
        // A failure record the read holds and this client doesn't: not the same prompts.
        val withError = listOf(
            t("turn-6", TurnRole.USER, "hello", agentId = "uuid-6"),
            MessageTurn("turn-7", TurnRole.SYSTEM, listOf(ContentBlock.TurnError("boom")), Instant.EPOCH),
            t("turn-8", TurnRole.ASSISTANT),
        )
        assertNull(applyMetadataPatches(local, turnMetadataPatches(local, withError))[0].agentMessageId)
    }

    @Test
    fun `the transcript's agent id decodes onto the turn`() {
        val turn = CodegJson.response.decodeFromString(
            MessageTurn.serializer(),
            """{"id":"turn-2","role":"user","blocks":[{"type":"text","text":"hi"}],"timestamp":"2026-11-29T00:00:00Z","agent_message_id":"uuid-2"}""",
        )
        assertEquals("uuid-2", turn.agentMessageId)
    }

    // endregion

    // region Review fixes: an edit is bound to the message, not to its slot

    @Test
    fun `a retry after a lost answer finds the original gone, not the replacement in its slot`() {
        // The edit of u1 (agent id agent-u1) landed but its answer was lost; the reload shows the
        // replacement in the same `turn-N` slot with the agent's new id for it.
        val reloaded = listOf(user("u0"), reply("a0"), user("u1", text = "edited", agentId = "agent-new"), reply("a1'"))
        assertNull(EditResend.findByAgentId(reloaded, emptyList(), "agent-u1"))
        // Aimed at the slot, the retry would have rewound the replacement and run it twice.
        assertEquals("agent-new", reloaded[2].agentMessageId)
        // The original, where it still stands, is found by its id wherever it sits.
        assertEquals("u1", EditResend.findByAgentId(transcript, emptyList(), "agent-u1")?.id)
        assertEquals("p1", EditResend.findByAgentId(emptyList(), listOf(user("p1", agentId = "x")), "x")?.id)
        // A reply's agent id is never a user message's.
        assertNull(EditResend.findByAgentId(listOf(reply("a9", agentId = "msg_1")), emptyList(), "msg_1"))
    }

    @Test
    fun `the server's echo of the edit proves it landed, whatever the answer said`() {
        val echo = EditEcho()
        echo.expect("m1", "agent-u1")
        assertNull(echo.onUserMessage("someone-else"))
        assertFalse(echo.landed("m1"))
        assertEquals("agent-u1", echo.onUserMessage("m1"))
        assertTrue(echo.landed("m1"))
        // Once is enough.
        assertNull(echo.onUserMessage("m1"))
    }

    @Test
    fun `an edit refused for certain waits for no echo`() {
        val echo = EditEcho()
        echo.expect("m1", "agent-u1")
        echo.forget("m1")
        assertNull(echo.onUserMessage("m1"))
        assertFalse(echo.landed("m1"))
        // Forgetting another edit's id leaves this one waited for.
        echo.expect("m2", "agent-u2")
        echo.forget("m1")
        assertEquals("agent-u2", echo.onUserMessage("m2"))
    }

    @Test
    fun `one edit at a time, across a recreated sheet`() {
        val draft = EditDraft("u1", "agent-u1", "q", images = 0)
        val sending = draft.startSubmit()!!
        assertTrue(sending.sending)
        // A second tap — or the sheet a rotation recreated — finds it on its way.
        assertNull(sending.startSubmit())
        assertNull(sending.settle(EditOutcome.Sent))
        val failed = sending.settle(EditOutcome.Busy)!!
        assertFalse(failed.sending)
        assertEquals(EditOutcome.Busy, failed.outcome)
        assertTrue(failed.startSubmit()!!.outcome == null)
    }

    // endregion
}
