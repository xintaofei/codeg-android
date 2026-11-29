package app.codeg.android.core.network

import app.codeg.android.core.data.CapabilityState
import app.codeg.android.core.data.ConnectionChangedException
import app.codeg.android.core.data.FeatureUnavailableException
import app.codeg.android.core.data.ServerFeature
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** The server's error envelope as the client reads it (sync plan §3.2). */
class ErrorEnvelopeTest {

    private val idTaken = """{"code":"already_exists",
        "message":"a skill named 'foo' already exists at /home/u/.claude/skills/foo",
        "i18n_key":"errors.idTaken","i18n_params":{"code":"id_taken","detail":"/home/u/.claude/skills/foo"}}"""

    private fun server(status: Int, body: String) = CodegClient.errorFor(status, "Status $status", body) as ApiError.Server

    // --- the envelope -------------------------------------------------------

    @Test
    fun `every field of the envelope is read by its raw key`() {
        val e = ServerError.parse(idTaken)!!
        assertEquals("already_exists", e.code)
        assertEquals("errors.idTaken", e.i18nKey)
        assertEquals("id_taken", e.reason)
        assertEquals("/home/u/.claude/skills/foo", e.reasonDetail)
        assertNull(e.detail)

        val db = ServerError.parse(
            """{"code":"database_error","message":"Database operation failed","detail":"validation error: task is not canceled"}""",
        )!!
        assertEquals("validation error: task is not canceled", db.detail)
        assertNull(db.reason)
    }

    @Test
    fun `a body that is not an envelope reads as none, and odd fields as absent`() {
        assertNull(ServerError.parse("<html>502 Bad Gateway</html>"))
        assertNull(ServerError.parse(""))
        assertNull(ServerError.parse("[1,2]"))
        val odd = ServerError.parse("""{"code":5,"message":null,"i18n_params":"x"}""")!!
        assertNull(odd.code)
        assertNull(odd.message)
        assertNull(odd.reason)
    }

    @Test
    fun `the server error carries detail and reason`() {
        val e = server(409, idTaken)
        assertEquals(409, e.status)
        assertEquals("already_exists", e.code)
        assertEquals("id_taken", e.reason)
        assertEquals("/home/u/.claude/skills/foo", e.reasonDetail)
        assertEquals("a skill named 'foo' already exists at /home/u/.claude/skills/foo", e.serverMessage)
    }

    // --- 409 ------------------------------------------------------------------

    @Test
    fun `a 409 already_exists is a server error, not a running turn`() {
        assertTrue(CodegClient.errorFor(409, "Conflict", idTaken) is ApiError.Server)
    }

    @Test
    fun `turn_in_progress, or any other 409, is a running turn`() {
        assertEquals(ApiError.TurnInProgress, CodegClient.errorFor(409, "Conflict", """{"code":"turn_in_progress","message":"busy"}"""))
        assertEquals(ApiError.TurnInProgress, CodegClient.errorFor(409, "Conflict", ""))
        // The code decides even off a 409.
        assertEquals(ApiError.TurnInProgress, CodegClient.errorFor(400, "Bad Request", """{"code":"turn_in_progress","message":"busy"}"""))
        assertEquals(ApiError.Unauthorized, CodegClient.errorFor(401, "Unauthorized", idTaken))
    }

    @Test
    fun `the client throws the already_exists refusal as a server error`() = runTest {
        val engine = MockEngine {
            respond(
                content = ByteReadChannel(idTaken),
                status = HttpStatusCode.Conflict,
                headers = headersOf(HttpHeaders.ContentType, "application/json"),
            )
        }
        val client = CodegClient("https://example.test", "tok", HttpClient(engine))
        try {
            client.health()
            fail("expected a server error")
        } catch (e: ApiError.Server) {
            assertEquals("id_taken", e.reason)
        }
    }

    // --- 501 ------------------------------------------------------------------

    @Test
    fun `only codeg's own 501 is a missing route`() {
        val codeg = server(501, """{"code":"not_implemented","message":"API endpoint 'mcp_inventory' is not available in web mode"}""")
        assertTrue(codeg.isNotImplemented)
        assertTrue(codeg.isNotImplementedError)
    }

    @Test
    fun `a bare 501 from a proxy is an ordinary failure`() {
        assertFalse(server(501, "<html>Not Implemented</html>").isNotImplemented)
        assertFalse(server(501, "").isNotImplemented)
        assertFalse(server(501, """{"code":"bad_gateway","message":"upstream"}""").isNotImplemented)
    }

    @Test
    fun `a not_implemented code on another status is not a missing route`() {
        assertFalse(server(500, """{"code":"not_implemented","message":"x"}""").isNotImplemented)
        assertFalse(server(404, """{"code":"not_implemented","message":"x"}""").isNotImplemented)
        assertFalse(ApiError.Transport("timeout").isNotImplementedError)
        assertFalse(IllegalStateException("x").isNotImplementedError)
    }

    // --- what is shown --------------------------------------------------------

    @Test
    fun `the detail is shown, a database error's without its DbError prefix`() {
        assertEquals(
            "task is not canceled",
            server(500, """{"code":"database_error","message":"Database operation failed","detail":"validation error: task is not canceled"}""").displayMessage(),
        )
        assertEquals(
            "fatal: not a git repository",
            server(500, """{"code":"external_command_failed","message":"git failed","detail":"fatal: not a git repository"}""").displayMessage(),
        )
        assertEquals("git failed", server(500, """{"code":"external_command_failed","message":"git failed","detail":"  "}""").displayMessage())
        assertEquals("Status 502", server(502, "<html/>").displayMessage())
    }

    // --- errors with words of their own ---------------------------------------

    @Test
    fun `model provider refusals name the agents`() {
        assertEquals(
            KnownError.ProviderInUse("Claude Code, Codex"),
            server(400, """{"code":"invalid_input","message":"PROVIDER_IN_USE:Claude Code, Codex"}""").knownError(),
        )
        assertEquals(
            KnownError.ProviderEndpointInUse("Google Antigravity"),
            server(400, """{"code":"invalid_input","message":"PROVIDER_ENDPOINT_IN_USE:Google Antigravity"}""").knownError(),
        )
    }

    @Test
    fun `skills refusals are told by their stable code`() {
        assertEquals(KnownError.IdTaken("foo"), server(409, idTaken).knownError())
        assertEquals(
            KnownError.IdTaken("notes"),
            server(409, """{"code":"already_exists","message":"x","i18n_params":{"code":"id_taken","detail":"/u/.cursor/rules/notes.md"}}""").knownError(),
        )
        assertEquals(
            KnownError.AcknowledgementRequired("Codex, Gemini CLI"),
            server(400, """{"code":"invalid_input","message":"x","i18n_params":{"code":"acknowledgement_required","detail":"Codex, Gemini CLI"}}""").knownError(),
        )
        assertEquals(
            KnownError.EffectsChanged,
            server(400, """{"code":"invalid_input","message":"x","i18n_params":{"code":"effects_changed","detail":"Codex"}}""").knownError(),
        )
        // The coarse code alone says nothing about which refusal it is.
        assertNull(server(409, """{"code":"already_exists","message":"x"}""").knownError())
    }

    @Test
    fun `a deleted work task is recognised from the database error's detail`() {
        assertEquals(
            KnownError.WorkTaskNotFound,
            server(500, """{"code":"database_error","message":"Database operation failed","detail":"not found: work task 42"}""").knownError(),
        )
        assertNull(server(500, """{"code":"database_error","message":"Database operation failed","detail":"not found: folder 3"}""").knownError())
    }

    @Test
    fun `capability refusals and codeg's 501 have words of their own`() {
        assertEquals(KnownError.NotImplemented, server(501, """{"code":"not_implemented","message":"x"}""").knownError())
        assertNull(server(501, "").knownError())
        assertEquals(KnownError.ConnectionChanged, ConnectionChangedException().knownError())
        assertEquals(
            KnownError.FeatureUnavailable(versionUnknown = true),
            FeatureUnavailableException(ServerFeature.SKILL_CREATE_AND_SAFE_DELETE, CapabilityState.UNKNOWN).knownError(),
        )
        assertEquals(
            KnownError.FeatureUnavailable(versionUnknown = false),
            FeatureUnavailableException(ServerFeature.SKILL_CREATE_AND_SAFE_DELETE, CapabilityState.UNSUPPORTED).knownError(),
        )
    }
}
