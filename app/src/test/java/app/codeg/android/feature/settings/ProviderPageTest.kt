package app.codeg.android.feature.settings

import app.codeg.android.core.data.ConnectionChangedException
import app.codeg.android.core.data.ConnectionIdentity
import app.codeg.android.core.data.ServerCapabilities
import app.codeg.android.core.data.ServerConnection
import app.codeg.android.core.datastore.ServerProfile
import app.codeg.android.core.model.ProviderEndpoint
import app.codeg.android.core.model.ProviderProtocol
import app.codeg.android.core.model.ProviderSchema
import app.codeg.android.core.model.ProviderShapeChangedException
import app.codeg.android.core.network.CodegClient
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The model-providers page as its view model drives it ([ProviderPage]), against a real
 * [ServerCapabilities] and per-server fake HTTP: its rows, learned shape and open editor are
 * one server session's, a request's client and the session it answers to come from the same
 * snapshot, and nothing is sent for a row or editor of a session that is gone.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ProviderPageTest {

    private class Sent(val baseUrl: String, val route: String, val body: String)

    private val sent = CopyOnWriteArrayList<Sent>()

    /** Per server URL and route: the answers, in order (the last repeats). An answer may be
     *  held until the test releases it. */
    private val answers = ConcurrentHashMap<String, MutableList<suspend () -> Pair<HttpStatusCode, String>>>()

    private fun answer(url: String, route: String, vararg replies: suspend () -> Pair<HttpStatusCode, String>) {
        answers["$url $route"] = replies.toMutableList()
    }

    private fun ok(body: String): suspend () -> Pair<HttpStatusCode, String> = { HttpStatusCode.OK to body }

    private fun held(gate: CompletableDeferred<Pair<HttpStatusCode, String>>): suspend () -> Pair<HttpStatusCode, String> = { gate.await() }

    private fun clientFor(conn: ServerConnection): CodegClient {
        val url = conn.profile.baseUrl
        val engine = MockEngine { req ->
            val route = req.url.encodedPath.removePrefix("/api/")
            sent += Sent(url, route, (req.body as io.ktor.http.content.TextContent).text)
            val queue = answers["$url $route"] ?: error("no answer for $url $route")
            val next = synchronized(queue) { if (queue.size > 1) queue.removeAt(0) else queue.single() }
            val (status, body) = next()
            val type = if (body.startsWith("{") || body.startsWith("[") || body == "null") "application/json" else "text/plain"
            respond(ByteReadChannel(body), status, headersOf(HttpHeaders.ContentType, type))
        }
        return CodegClient(url, conn.token, HttpClient(engine))
    }

    private fun conn(url: String) = ServerConnection(ServerProfile("p1", "Server", url), "tok")

    private val versions = ConcurrentHashMap<ConnectionIdentity, String>()

    private inner class Harness(scope: TestScope, initial: ServerConnection) {
        val connections = MutableStateFlow<ServerConnection?>(initial)
        val caps = ServerCapabilities(scope.backgroundScope, connections, MutableSharedFlow()) { c ->
            versions[c.identity] ?: error("no version for ${c.profile.baseUrl}")
        }
        val page = ProviderPage(scope.backgroundScope, caps, ::clientFor)
    }

    private suspend fun until(what: String, cond: () -> Boolean) = withContext(Dispatchers.Default) {
        try {
            withTimeout(5_000) { while (!cond()) delay(5) }
        } catch (e: Exception) {
            throw AssertionError("timed out waiting for $what", e)
        }
    }

    private fun listsTo(url: String) = sent.count { it.baseUrl == url && it.route == "list_model_providers" }

    private val a = "https://a"
    private val b = "https://b"
    private val v1Rows = """[{"id":1,"name":"A-only","api_url":"https://gw","api_key_masked":"","agent_type":"claude_code","model":"m"}]"""
    private val v2Row = """[{"id":1,"name":"B's","api_key_masked":"","endpoints":[{"protocol":"gemini","baseUrl":"https://g"}],"models":[],"bound_agents":[]}]"""
    private val prefix = "Failed to deserialize the JSON body into the target type: "

    private fun twoEndpoints() = ProviderForms.create(
        ProviderFormV2(
            "GW", "sk",
            listOf(ProviderEndpoint(ProviderProtocol.AnthropicMessages, "https://x"), ProviderEndpoint(ProviderProtocol.Gemini, "https://y")),
            emptyList(),
        ),
    )

    @Test
    fun `a slow list from the server selected before never fills the next one's page or teaches its shape`() = runTest {
        val aList = CompletableDeferred<Pair<HttpStatusCode, String>>()
        answer(a, "list_model_providers", held(aList))
        answer(b, "list_model_providers", ok("[]"))
        versions[conn(a).identity] = "0.50.0"
        versions[conn(b).identity] = "0.50.1"
        val h = Harness(this, conn(a))
        runCurrent()
        until("A's list to go out") { listsTo(a) >= 1 }

        h.connections.value = conn(b)
        runCurrent()
        h.page.state.first { it.generation > 0 && !it.loading && listsTo(b) >= 1 && h.caps.current.value.version != null }
        // A's V1 rows arrive late — sent by A's client, answered under A's session.
        aList.complete(HttpStatusCode.OK to v1Rows)
        delay(50)
        runCurrent()
        val state = h.page.state.value
        // Counterfactual: stamping A's answer with B's session puts A's row on B's page and
        // makes B's next Add a V1 editor.
        assertTrue(state.providers.isEmpty())
        assertNull(state.schema)
        assertEquals(ProviderSchema.V2, h.page.openEditor(null)!!.schema)
        assertTrue(sent.filter { it.route == "list_model_providers" }.all { it.baseUrl == a || it.baseUrl == b })
    }

    @Test
    fun `a 422 from the server selected before teaches the next one nothing`() = runTest {
        answer(a, "list_model_providers", ok("[]"))
        answer(b, "list_model_providers", ok("[]"))
        val a422 = CompletableDeferred<Pair<HttpStatusCode, String>>()
        answer(a, "create_model_provider", held(a422))
        versions[conn(a).identity] = "0.50.1"
        versions[conn(b).identity] = "0.50.1"
        val h = Harness(this, conn(a))
        runCurrent()
        val editorA = h.page.state.first { it.generation > 0 && h.caps.current.value.version != null && !it.loading }
            .let { h.page.openEditor(null)!! }
        assertEquals(ProviderSchema.V2, editorA.schema)
        val save = backgroundScope.async { runCatching { h.page.create(editorA, twoEndpoints()) } }
        until("A's create to go out") { sent.any { it.route == "create_model_provider" } }

        h.connections.value = conn(b)
        runCurrent()
        h.page.state.first { listsTo(b) >= 1 && !it.loading && h.caps.current.value.identity == conn(b).identity && h.caps.current.value.version != null }
        a422.complete(HttpStatusCode.UnprocessableEntity to "${prefix}missing field `name` at line 1 column 150")
        assertTrue(save.await().exceptionOrNull() is ProviderShapeChangedException)
        // The request went to A, the server its editor was opened on…
        assertEquals(listOf(a), sent.filter { it.route == "create_model_provider" }.map { it.baseUrl })
        // …and what it showed is not B's: B's Add still opens as V2.
        assertNull(h.page.state.value.schema)
        assertEquals(ProviderSchema.V2, h.page.openEditor(null)!!.schema)
    }

    @Test
    fun `away and back is a new session, so the first visit's late list is dropped`() = runTest {
        val firstVisit = CompletableDeferred<Pair<HttpStatusCode, String>>()
        // Held while the first visit lasts; the visit after it is answered at once.
        var firstVisitLasts = true
        answer(a, "list_model_providers", { if (firstVisitLasts) firstVisit.await() else HttpStatusCode.OK to "[]" })
        answer(b, "list_model_providers", ok("[]"))
        versions[conn(a).identity] = "0.50.1"
        versions[conn(b).identity] = "0.50.1"
        val h = Harness(this, conn(a))
        runCurrent()
        until("A's first lists") { listsTo(a) >= 1 }
        val firstGeneration = h.page.state.value.generation

        h.connections.value = conn(b)
        runCurrent()
        firstVisitLasts = false
        h.connections.value = conn(a)
        runCurrent()
        h.page.state.first { it.generation > firstGeneration + 1 && !it.loading && h.caps.current.value.version != null }
        val back = h.page.state.value.generation
        firstVisit.complete(HttpStatusCode.OK to v1Rows)
        delay(50)
        runCurrent()
        // Counterfactual: keyed by the connection alone, A → B → A makes the first visit's
        // ticket valid again and its rows (and V1 shape) land on this visit.
        assertEquals(back, h.page.state.value.generation)
        assertTrue(h.page.state.value.providers.isEmpty())
        assertNull(h.page.state.value.schema)
    }

    @Test
    fun `a row or editor of the server selected before is never acted on, while the next one's list is pending or failed`() = runTest {
        answer(a, "list_model_providers", ok(v1Rows))
        val bList = CompletableDeferred<Pair<HttpStatusCode, String>>()
        answer(b, "list_model_providers", held(bList))
        answer(b, "delete_model_provider", ok("null"))
        answer(b, "update_model_provider", ok("""{"affectedRunningSessions":0}"""))
        versions[conn(a).identity] = "0.50.0"
        versions[conn(b).identity] = "0.50.1"
        val h = Harness(this, conn(a))
        runCurrent()
        val shown = h.page.state.first { it.providers.isNotEmpty() && h.caps.current.value.version != null }
        val row = shown.providers.single()
        val editor = h.page.openEditor(row)!!

        // B is selected; its list is slow.
        h.connections.value = conn(b)
        runCurrent()
        h.page.state.first { it.generation != shown.generation }
        // A's rows and editor are gone at once.
        assertTrue(h.page.state.value.providers.isEmpty())
        assertNull(h.page.state.value.editor)
        // A tap on A's row (or its editor's save) that was already on its way: nothing goes to B.
        // Counterfactual: a page-wide client swapped to B deletes B's unrelated provider 1.
        for (attempt in listOf<suspend () -> Unit>(
            { h.page.delete(shown.generation, row) },
            { h.page.update(editor, ProviderForms.update(row, ProviderFormV1("renamed", "https://gw", "", row.legacyAgentType!!, "m"))) },
        )) {
            try {
                attempt()
                fail("acted on a row of another server")
            } catch (_: ConnectionChangedException) {
            }
        }
        // The same once B's list has failed.
        bList.complete(HttpStatusCode.InternalServerError to """{"code":"database_error","message":"x"}""")
        h.page.state.first { it.error != null }
        try {
            h.page.delete(shown.generation, row)
            fail("acted on a row of another server")
        } catch (_: ConnectionChangedException) {
        }
        assertTrue(sent.none { it.baseUrl == b && it.route != "list_model_providers" })
        assertTrue(sent.none { it.route == "delete_model_provider" || it.route == "update_model_provider" })
    }

    @Test
    fun `on a rolled-back empty V1 server the open editor keeps its draft and the next opens as V1`() = runTest {
        answer(a, "list_model_providers", ok("[]"))
        answer(a, "create_model_provider", { HttpStatusCode.UnprocessableEntity to "${prefix}missing field `name` at line 1 column 150" })
        versions[conn(a).identity] = "0.50.1"
        val h = Harness(this, conn(a))
        runCurrent()
        h.page.state.first { h.caps.current.value.version != null && !it.loading }
        val editor = h.page.openEditor(null)!!
        assertEquals(ProviderSchema.V2, editor.schema)
        try {
            h.page.create(editor, twoEndpoints())
            fail("expected the shape change")
        } catch (e: ProviderShapeChangedException) {
            assertEquals(ProviderSchema.V1, e.detected)
        }
        // One request: no lossy retry. The open editor (V2, with its draft) stays open.
        assertEquals(1, sent.count { it.route == "create_model_provider" })
        assertEquals(editor, h.page.state.value.editor)
        h.page.state.first { !it.loading }
        assertEquals(ProviderSchema.V1, h.page.state.value.schema)
        h.page.closeEditor()
        assertEquals(ProviderSchema.V1, h.page.openEditor(null)!!.schema)
    }
}
