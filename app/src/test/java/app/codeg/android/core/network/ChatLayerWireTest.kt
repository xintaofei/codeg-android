package app.codeg.android.core.network

import app.codeg.android.core.common.DeepLinkRoute
import app.codeg.android.core.model.AgentType
import app.codeg.android.core.model.PromptInputBlock
import app.codeg.android.core.model.RewindTargetBody
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** The phase-4 chat-layer requests as they leave the client, and the answers as they are read. */
class ChatLayerWireTest {

    private val sent = mutableListOf<Pair<String, String>>()

    private fun client(body: String, status: HttpStatusCode = HttpStatusCode.OK): CodegClient {
        val engine = MockEngine { request ->
            sent += request.url.encodedPath to (request.body as io.ktor.http.content.TextContent).text
            respond(ByteReadChannel(body), status, headersOf(HttpHeaders.ContentType, "application/json"))
        }
        return CodegClient("https://example.test", "tok", HttpClient(engine))
    }

    // region Edit and resend

    @Test
    fun `an edited prompt carries its rewind target`() = runTest {
        val c = client("null")
        c.prompt("c1", listOf(PromptInputBlock.Text("new")), 3, 7, "m1", RewindTargetBody("uuid-1", "old"))
        val (path, body) = sent.single()
        assertEquals("/api/acp_prompt", path)
        assertEquals(
            """{"connectionId":"c1","blocks":[{"type":"text","text":"new"}],"folderId":3,"conversationId":7,"clientMessageId":"m1",""" +
                """"rewind":{"agentMessageId":"uuid-1","text":"old"}}""",
            body,
        )
    }

    @Test
    fun `an ordinary prompt has no rewind key at all`() = runTest {
        client("null").prompt("c1", listOf(PromptInputBlock.Text("hi")), 3, 7, "m1")
        assertTrue(!sent.single().second.contains("rewind"))
    }

    @Test
    fun `a declined rewind is read back with the agent's reason`() = runTest {
        val c = client("""{"code":"invalid_input","message":"edited message refused: beforeCompaction"}""", HttpStatusCode.BadRequest)
        try {
            c.prompt("c1", listOf(PromptInputBlock.Text("x")), 3, 7, "m1", RewindTargetBody("u", "t"))
            fail("expected a refusal")
        } catch (e: ApiError) {
            assertEquals("beforeCompaction", e.rewindRefusedReason)
        }
    }

    @Test
    fun `other failures are not a declined rewind`() {
        assertNull(ApiError.Server(400, "invalid_input", "conversation moved to another folder (folder 2)").rewindRefusedReason)
        assertNull(
            ApiError.Server(500, "task_execution_failed", "The message to edit is not in the agent's history; reopen the conversation and try again")
                .rewindRefusedReason,
        )
        assertNull(ApiError.TurnInProgress.rewindRefusedReason)
        assertNull(ApiError.Transport("edited message refused: busy").rewindRefusedReason)
    }

    @Test
    fun `a busy rewind is a turn in progress`() = runTest {
        val c = client("""{"code":"turn_in_progress","message":"A turn is already in progress"}""", HttpStatusCode.Conflict)
        try {
            c.prompt("c1", listOf(PromptInputBlock.Text("x")), 3, 7, "m1", RewindTargetBody("u", "t"))
            fail("expected busy")
        } catch (e: ApiError.TurnInProgress) {
            // expected
        }
    }

    // endregion

    // region Ask conversations

    @Test
    fun `creating an ask sends camelCase and reads the camelCase answer`() = runTest {
        // The response is camelCase (`AskConversationCreated`, rename_all camelCase): the
        // default snake_case codec would miss every key. The filed parent can differ from the
        // one asked from (an ask from an ask goes under its main conversation).
        val c = client("""{"conversationId":41,"folderId":5,"parentConversationId":9}""")
        val created = c.createAskConversation(parentConversationId = 12, folderId = 5, agentType = AgentType.CODEX, title = "Why?")
        assertEquals(41, created.conversationId)
        assertEquals(5, created.folderId)
        assertEquals(9, created.parentConversationId)
        assertEquals("/api/create_ask_conversation" to """{"parentConversationId":12,"folderId":5,"agentType":"codex","title":"Why?"}""", sent.single())
    }

    @Test
    fun `listing asks reads snake_case rows`() = runTest {
        val c = client(
            """[{"id":41,"folder_id":5,"title":"Why?","agent_type":"codex","status":"completed","kind":"ask","parent_id":9,
                "created_at":"2026-11-29T00:00:00Z","updated_at":"2026-11-29T00:00:00Z"}]""",
        )
        val rows = c.listAskConversations(9)
        assertEquals(41, rows.single().id)
        assertTrue(rows.single().isAsk)
        assertEquals(9, rows.single().parentId)
        assertEquals("/api/list_ask_conversations" to """{"parentConversationId":9}""", sent.single())
    }

    @Test
    fun `converting an ask names the conversation`() = runTest {
        client("null").detachAskConversation(41)
        assertEquals("/api/detach_ask_conversation" to """{"conversationId":41}""", sent.single())
    }

    @Test
    fun `an older server answers the ask routes with codeg's 501`() = runTest {
        val c = client("""{"code":"not_implemented","message":"API endpoint not found: /api/create_ask_conversation"}""", HttpStatusCode.NotImplemented)
        try {
            c.createAskConversation(1, 2, AgentType.CLAUDE_CODE, null)
            fail("expected 501")
        } catch (e: ApiError) {
            assertTrue(e.isNotImplemented)
        }
    }

    // endregion

    // region Deep links

    @Test
    fun `a transcript's session mention opens the conversation`() {
        assertEquals(DeepLinkRoute.OpenConversation(7), DeepLinkRoute.parse("codeg://session/7"))
        assertEquals(DeepLinkRoute.OpenConversation(7), DeepLinkRoute.parse("codeg://conversation/7"))
        assertEquals(DeepLinkRoute.OpenConversation(7), DeepLinkRoute.parse("CODEG://Session/7"))
        assertNull(DeepLinkRoute.parse("codeg://session/abc"))
        assertNull(DeepLinkRoute.parse("codeg://session"))
        assertNull(DeepLinkRoute.parse("codeg://agent/codex"))
        assertNull(DeepLinkRoute.parse("https://session/7"))
        assertNull(DeepLinkRoute.parse("not a url"))
    }

    // endregion
}
