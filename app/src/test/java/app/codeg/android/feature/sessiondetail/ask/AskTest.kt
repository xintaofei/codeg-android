package app.codeg.android.feature.sessiondetail.ask

import app.codeg.android.core.data.Capabilities
import app.codeg.android.core.data.ConnectionIdentity
import app.codeg.android.core.data.ServerCapabilities
import app.codeg.android.core.data.ServerConnection
import app.codeg.android.core.data.ServerVersion
import app.codeg.android.core.data.VersionStatus
import app.codeg.android.core.datastore.ServerProfile
import app.codeg.android.core.model.AgentType
import app.codeg.android.core.model.ConversationStatus
import app.codeg.android.core.model.ConversationSummary
import app.codeg.android.core.network.CodegClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

/** Ask conversations: what the composer opens with, and when the entry is there at all. */
@OptIn(ExperimentalCoroutinesApi::class)
class AskTest {

    // region The quote (desktop `message-quote.test.ts`)

    @Test
    fun `a selection becomes one blockquote`() {
        assertEquals("> hello world", AskQuote.quoted("hello world"))
        assertEquals("> first\n> second\n> third", AskQuote.quoted("first\nsecond\nthird"))
        assertEquals("> para one\n>\n> para two", AskQuote.quoted("para one\n\npara two"))
        assertEquals("> kept", AskQuote.quoted("\n\n  \nkept\n \n\n"))
        assertEquals("> a\n> b\n> c", AskQuote.quoted("a\r\nb\rc"))
        assertEquals("> a\n> b", AskQuote.quoted("a  \nb\t"))
        assertEquals("> fn main() {\n>     let x = 1;\n> }", AskQuote.quoted("fn main() {\n    let x = 1;\n}"))
        assertEquals("> # Title\n> - item", AskQuote.quoted("# Title\n- item"))
        assertEquals("", AskQuote.quoted(""))
        assertEquals("", AskQuote.quoted("   \n\t\n"))
    }

    // endregion

    // region The composer text (desktop `selection-ask-composer.test.tsx`)

    @Test
    fun `the quote, then the mention on its own line, then room for the question`() {
        assertEquals(
            "> first\n> second\n[Fix the parser](codeg://session/42) ",
            AskQuote.composerText("first\nsecond", 42, "Fix the parser"),
        )
        assertEquals("[Fix the parser](codeg://session/42) ", AskQuote.composerText(" \n ", 42, "Fix the parser"))
    }

    @Test
    fun `a label that would break the link is escaped`() {
        assertEquals("> x\n[a \\[b\\] c](codeg://session/3) ", AskQuote.composerText("x", 3, "a [b] c"))
        assertEquals("[f\\(x\\)](codeg://session/3)", AskQuote.mention(3, "f(x)"))
        assertEquals("[#3](codeg://session/3)", AskQuote.mention(3, ""))
    }

    @Test
    fun `the label is the title, or the id`() {
        fun summary(title: String?) = ConversationSummary(
            id = 7, folderId = 1, title = title, agentType = AgentType.CLAUDE_CODE, status = ConversationStatus.COMPLETED,
            createdAt = Instant.EPOCH, updatedAt = Instant.EPOCH,
        )
        assertEquals("Fix it", AskQuote.label(summary("Fix it")))
        assertEquals("#7", AskQuote.label(summary("  ")))
        assertEquals("#7", AskQuote.label(summary(null)))
    }

    @Test
    fun `the new row is titled by its question, links folded`() {
        assertEquals("> quoted\nFix the parser why?", AskQuote.title("> quoted\n[Fix the parser](codeg://session/42) why?"))
        assertNull(AskQuote.title("   "))
        assertEquals(60, AskQuote.title("x".repeat(200))!!.length)
    }

    // endregion

    // region The entry

    private val screen = ConnectionIdentity.of("p1", "https://a", "tok")

    private fun known(raw: String, identity: ConnectionIdentity = screen) =
        Capabilities(identity, VersionStatus.Known(ServerVersion.of(raw), raw))

    @Test
    fun `offered from 0_49 on this screen's server only, and never while the version is unknown`() {
        assertTrue(AskGate.offered(known("0.49.0"), screen))
        assertTrue(AskGate.offered(known("0.50.1"), screen))
        assertFalse(AskGate.offered(known("0.48.3"), screen))
        assertFalse(AskGate.offered(Capabilities(screen, VersionStatus.Checking), screen))
        assertFalse(AskGate.offered(Capabilities(screen, VersionStatus.Unknown("timeout")), screen))
        assertFalse(AskGate.offered(known("0.50.1").copy(reconfirming = true), screen))
        // Another server selected (or the token edited): not this conversation's server.
        assertFalse(AskGate.offered(known("0.50.1", ConnectionIdentity.of("p1", "https://a", "other")), screen))
        assertFalse(AskGate.offered(known("0.50.1"), null))
    }

    @Test
    fun `codeg's 501 closes the entry in place, a bare proxy 501 does not`() = runTest {
        val conn = ServerConnection(ServerProfile("p1", "A", "https://a"), "tok")
        val health = CompletableDeferred<String>()
        val caps = ServerCapabilities(backgroundScope, MutableStateFlow(conn), MutableSharedFlow(), { health.await() })
        runCurrent()
        health.complete("0.50.1")
        runCurrent()
        assertTrue(AskGate.offered(caps.current.value, conn.identity))

        // A reverse proxy's 501 page: an ordinary failure, the entry stays.
        val bare = CodegClient.errorFor(501, "Not Implemented", "<html>501</html>")
        assertFalse(caps.markUnsupported("create_ask_conversation", bare, caps.snapshot()))
        assertTrue(AskGate.offered(caps.current.value, conn.identity))
        // `not_implemented` on another status isn't codeg's missing route either.
        assertFalse(caps.markUnsupported("create_ask_conversation", CodegClient.errorFor(500, "x", """{"code":"not_implemented","message":"x"}""")))
        assertTrue(AskGate.offered(caps.current.value, conn.identity))

        val codeg501 = CodegClient.errorFor(501, "Not Implemented", """{"code":"not_implemented","message":"API endpoint not found: /api/list_ask_conversations"}""")
        assertTrue(caps.markUnsupported("list_ask_conversations", codeg501, caps.snapshot()))
        assertFalse(AskGate.offered(caps.current.value, conn.identity))
    }

    // endregion

    @Test
    fun `one ask at a time, and none after it made its row`() {
        val draft = app.codeg.android.feature.sessiondetail.AskDraft("> x", AgentType.CODEX)
        val sending = draft.startSubmit()!!
        // The sheet a rotation recreated finds the same ask on its way: no second create.
        assertNull(sending.startSubmit())
        val created = sending.settle(app.codeg.android.feature.sessiondetail.AskOutcome.Created(41))
        assertEquals(41, created.created)
        assertNull(created.startSubmit())
        val failed = sending.settle(app.codeg.android.feature.sessiondetail.AskOutcome.Failed("boom"))
        assertFalse(failed.sending)
        assertTrue(failed.startSubmit() != null)
    }

    // region The question waiting for a new ask

    private fun detail(status: ConversationStatus, messages: Int = 0, vararg turns: app.codeg.android.core.model.MessageTurn) =
        app.codeg.android.core.model.ConversationDetail(
            summary = ConversationSummary(
                id = 41, folderId = 5, agentType = AgentType.CODEX, status = status, messageCount = messages,
                createdAt = Instant.EPOCH, updatedAt = Instant.EPOCH, kind = "ask", parentId = 9,
            ),
            turns = turns.toList(),
        )

    @Test
    fun `a fresh ask row is in_progress with nothing sent, and its question goes out`() {
        // The server creates every row `in_progress` (`conversation_service::create_inner`):
        // that status is no sign the question arrived.
        val fresh = detail(ConversationStatus.IN_PROGRESS)
        assertEquals(AskResume.Step.SEND, AskResume.decide(app.codeg.android.core.data.AskHandoff.Claim("why?", attempted = false), fresh))
        // Tried once and cut short, with still nothing to show for it: back into the composer.
        assertEquals(AskResume.Step.RESTORE, AskResume.decide(app.codeg.android.core.data.AskHandoff.Claim("why?", attempted = true), fresh))
    }

    @Test
    fun `a persisted user message settles it`() {
        val prompt = app.codeg.android.core.model.MessageTurn(
            "turn-0", app.codeg.android.core.model.TurnRole.USER,
            listOf(app.codeg.android.core.model.ContentBlock.Text("why?")), Instant.EPOCH,
        )
        val claim = app.codeg.android.core.data.AskHandoff.Claim("why?", attempted = true)
        assertEquals(AskResume.Step.SETTLE, AskResume.decide(claim, detail(ConversationStatus.IN_PROGRESS, 1, prompt)))
        // A count alone names no prompt: kept, for the user to send or not.
        assertEquals(AskResume.Step.RESTORE, AskResume.decide(claim, detail(ConversationStatus.COMPLETED, messages = 2)))
        // The server's in-flight prompt being this very attempt settles it too.
        val inFlight = detail(ConversationStatus.IN_PROGRESS).copy(inFlightUserTurnId = "m-1")
        assertEquals(AskResume.Step.SETTLE, AskResume.decide(claim.copy(attemptId = "m-1"), inFlight))
        assertEquals(AskResume.Step.RESTORE, AskResume.decide(claim.copy(attemptId = "m-2"), inFlight))
    }

    @Test
    fun `an earlier attempt in the transcript doesn't erase the revised resend`() {
        // The original "why?" was taken though its answer was lost; restored as failed, revised,
        // given an image and resent, the screen left mid-attach. The original in the transcript
        // is not the revision.
        val original = app.codeg.android.core.model.MessageTurn(
            "turn-0", app.codeg.android.core.model.TurnRole.USER,
            listOf(app.codeg.android.core.model.ContentBlock.Text("why?")), Instant.EPOCH,
        )
        val revision = app.codeg.android.core.data.AskHandoff.Claim(
            "why, exactly?", attempted = true,
            images = listOf(app.codeg.android.core.data.AskHandoff.Image("img-1", "aGk=", "image/png")),
            attemptId = "m-revised",
        )
        assertEquals(AskResume.Step.RESTORE, AskResume.decide(revision, detail(ConversationStatus.IN_PROGRESS, 1, original)))
        // Same text without its image is not it either.
        assertEquals(
            AskResume.Step.RESTORE,
            AskResume.decide(revision.copy(text = "why?"), detail(ConversationStatus.IN_PROGRESS, 1, original)),
        )
        // Never auto-sent into a conversation that holds other prompts.
        assertEquals(
            AskResume.Step.RESTORE,
            AskResume.decide(app.codeg.android.core.data.AskHandoff.Claim("other", attempted = false), detail(ConversationStatus.COMPLETED, 1, original)),
        )
    }

    // endregion

    // region A question a long reply pushed above the loaded window

    private fun turn(id: String, role: app.codeg.android.core.model.TurnRole, text: String) =
        app.codeg.android.core.model.MessageTurn(id, role, listOf(app.codeg.android.core.model.ContentBlock.Text(text)), Instant.EPOCH)

    /** The tail of a long reply: nothing but assistant turns, with 240 turns above it. */
    private val tail = detail(
        ConversationStatus.COMPLETED, 2,
        *Array(120) { turn("turn-${240 + it}", app.codeg.android.core.model.TurnRole.ASSISTANT, "step $it") },
    ).copy(turnsOffset = 240, turnsTotal = 360, prefixHash = "cbf29ce484222325")

    private val question = app.codeg.android.core.data.AskHandoff.Claim("why?", attempted = true, attemptId = "m-1")

    @Test
    fun `the question is looked for above the window before it is restored`() = kotlinx.coroutines.test.runTest {
        val asked = mutableListOf<Int>()
        val search = AskResume.searchOlder(question, tail) { before ->
            asked += before
            if (before == 240) {
                AskResume.Page(List(120) { turn("turn-${120 + it}", app.codeg.android.core.model.TurnRole.ASSISTANT, "s") }, 120)
            } else {
                AskResume.Page(listOf(turn("turn-0", app.codeg.android.core.model.TurnRole.USER, "why?")) + List(119) { turn("turn-${1 + it}", app.codeg.android.core.model.TurnRole.ASSISTANT, "s") }, 0)
            }
        }
        assertEquals(listOf(240, 120), asked)
        assertTrue(search.complete)
        // Found: it arrived, and Send won't run it again.
        assertEquals(AskResume.Step.SETTLE, AskResume.decide(question, tail, search.turns))
        // The window alone would have restored it.
        assertEquals(AskResume.Step.RESTORE, AskResume.decide(question, tail))
    }

    @Test
    fun `truly absent after reading to the top, it is restored without a doubt`() = kotlinx.coroutines.test.runTest {
        val search = AskResume.searchOlder(question, tail) { before ->
            AskResume.Page(listOf(turn("turn-0", app.codeg.android.core.model.TurnRole.USER, "something else")), 0)
        }
        assertTrue(search.complete)
        assertEquals(AskResume.Step.RESTORE, AskResume.decide(question, tail, search.turns))
    }

    @Test
    fun `history that can't be read leaves it in doubt`() = kotlinx.coroutines.test.runTest {
        val search = AskResume.searchOlder(question, tail) { throw app.codeg.android.core.network.ApiError.Transport("offline") }
        assertFalse(search.complete)
        assertEquals(AskResume.Step.RESTORE, AskResume.decide(question, tail, search.turns))
    }

    @Test
    fun `nothing is read when the window decides`() = kotlinx.coroutines.test.runTest {
        val fresh = detail(ConversationStatus.IN_PROGRESS)
        val search = AskResume.searchOlder(question.copy(attempted = false), fresh) { error("no read") }
        assertTrue(search.complete)
        assertTrue(search.turns.isEmpty())
    }

    // endregion
}
