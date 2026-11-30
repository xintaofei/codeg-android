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
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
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
import kotlin.coroutines.CoroutineContext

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

    @Volatile private var healthDown = false

    private inner class Harness(scope: TestScope, initial: ServerConnection, pageScope: CoroutineScope? = null) {
        val connections = MutableStateFlow<ServerConnection?>(initial)
        val caps = ServerCapabilities(scope.backgroundScope, connections, MutableSharedFlow()) { c ->
            if (healthDown) throw app.codeg.android.core.network.ApiError.Transport("refused")
            versions[c.identity] ?: error("no version for ${c.profile.baseUrl}")
        }
        val page = ProviderPage(pageScope ?: scope.backgroundScope, caps, ::clientFor)
    }

    /** A dispatcher that runs nothing until [drain]: the page's collector and its requests'
     *  continuations wait there while the server's session moves on. */
    private class PausedDispatcher : CoroutineDispatcher() {
        private val queue = java.util.concurrent.ConcurrentLinkedQueue<Runnable>()
        override fun dispatch(context: CoroutineContext, block: Runnable) {
            queue.add(block)
        }
        fun drainOnce(): Boolean {
            var ran = false
            while (true) {
                val next = queue.poll() ?: return ran
                next.run()
                ran = true
            }
        }
    }

    /** Run [paused] (and the test scheduler) until [cond] holds. */
    private suspend fun TestScope.drainUntil(paused: PausedDispatcher, what: String, cond: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000
        while (true) {
            runCurrent()
            paused.drainOnce()
            runCurrent()
            if (cond()) return
            if (System.currentTimeMillis() > deadline) throw AssertionError("timed out waiting for $what")
            withContext(Dispatchers.Default) { delay(5) }
        }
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
        assertEquals(ProviderSchema.V2, h.page.openEditor(h.page.state.value.generation, null)!!.schema)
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
            .let { h.page.openEditor(h.page.state.value.generation, null)!! }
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
        assertEquals(ProviderSchema.V2, h.page.openEditor(h.page.state.value.generation, null)!!.schema)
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
        val editor = h.page.openEditor(shown.generation, row)!!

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
        val editor = h.page.openEditor(h.page.state.value.generation, null)!!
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
        assertEquals(ProviderSchema.V1, h.page.openEditor(h.page.state.value.generation, null)!!.schema)
    }

    @Test
    fun `A to B to A while the page saw none of it still drops the first visit's list`() = runTest {
        val firstVisit = CompletableDeferred<Pair<HttpStatusCode, String>>()
        var firstVisitLasts = true
        answer(a, "list_model_providers", { if (firstVisitLasts) firstVisit.await() else HttpStatusCode.OK to "[]" })
        answer(b, "list_model_providers", ok("[]"))
        versions[conn(a).identity] = "0.50.1"
        versions[conn(b).identity] = "0.50.1"
        val paused = PausedDispatcher()
        val pageScope = CoroutineScope(SupervisorJob() + paused)
        val h = Harness(this, conn(a), pageScope)
        drainUntil(paused, "A's first list") { listsTo(a) >= 1 && h.caps.current.value.version != null }
        drainUntil(paused, "the page on A's confirmed session") { h.page.state.value.generation == h.caps.current.value.session }
        val firstSession = h.page.state.value.generation

        // The page's collector is held: it sees nothing of A → B → A but, conflated, the end.
        h.connections.value = conn(b)
        runCurrent()
        firstVisitLasts = false
        h.connections.value = conn(a)
        runCurrent()
        assertTrue(h.caps.current.value.session > firstSession)
        firstVisit.complete(HttpStatusCode.OK to v1Rows)
        drainUntil(paused, "the second visit's list") { listsTo(a) >= 2 && !h.page.state.value.loading && h.page.state.value.generation != firstSession }
        // Counterfactual: a session named by the page's own counter (or by connection and
        // version) is still "valid" here, and the first visit's V1 rows land on this one.
        assertTrue(h.page.state.value.providers.isEmpty())
        assertNull(h.page.state.value.schema)
        assertEquals(h.caps.current.value.session, h.page.state.value.generation)
        pageScope.coroutineContext[kotlinx.coroutines.Job]!!.cancel()
    }

    @Test
    fun `a tap on the previous server's row opens nothing, while the next one's list is pending or failed`() = runTest {
        answer(a, "list_model_providers", ok(v1Rows))
        val bList = CompletableDeferred<Pair<HttpStatusCode, String>>()
        answer(b, "list_model_providers", held(bList))
        answer(b, "update_model_provider", ok("""{"affectedRunningSessions":0}"""))
        versions[conn(a).identity] = "0.50.0"
        versions[conn(b).identity] = "0.50.1"
        val h = Harness(this, conn(a))
        runCurrent()
        val shown = h.page.state.first { it.providers.isNotEmpty() && it.generation == h.caps.current.value.session }
        val row = shown.providers.single()

        h.connections.value = conn(b)
        runCurrent()
        h.page.state.first { it.generation != shown.generation }
        // A's edit callback, delivered now: B has the same id, but nothing opens.
        // Counterfactual: stamped with B's session, the editor saves over B's provider 1.
        assertNull(h.page.openEditor(shown.generation, row))
        assertNull(h.page.state.value.editor)
        // Nor a row the current session did not list, nor once B's list has failed.
        assertNull(h.page.openEditor(h.page.state.value.generation, row))
        bList.complete(HttpStatusCode.InternalServerError to """{"code":"database_error","message":"x"}""")
        h.page.state.first { it.error != null }
        assertNull(h.page.openEditor(shown.generation, row))
        assertNull(h.page.openEditor(h.page.state.value.generation, row))
        assertTrue(sent.none { it.baseUrl == b && it.route != "list_model_providers" })
    }

    @Test
    fun `a failed delete keeps the newer list, in the same session and after a switch`() = runTest {
        val rowsV1 = """[{"id":1,"name":"One","api_key_masked":"","endpoints":[],"models":[],"bound_agents":[]},
            {"id":2,"name":"Two","api_key_masked":"","endpoints":[],"models":[],"bound_agents":[]}]"""
        val rowsV2 = rowsV1.replace("\"Two\"", "\"Two, saved meanwhile\"")
        var listed = rowsV1
        answer(a, "list_model_providers", { HttpStatusCode.OK to listed })
        val firstDelete = CompletableDeferred<Pair<HttpStatusCode, String>>()
        val secondDelete = CompletableDeferred<Pair<HttpStatusCode, String>>()
        answer(a, "delete_model_provider", held(firstDelete), held(secondDelete))
        answer(b, "list_model_providers", ok("[]"))
        versions[conn(a).identity] = "0.50.1"
        versions[conn(b).identity] = "0.50.1"
        val h = Harness(this, conn(a))
        runCurrent()
        val shown = h.page.state.first { it.providers.size == 2 && it.generation == h.caps.current.value.session && !it.loading }
        val one = shown.providers.first { it.id == 1 }

        // Same session: the delete is out; the row stays, marked pending.
        val del = backgroundScope.async { runCatching { h.page.delete(shown.generation, one) } }
        until("the delete to go out") { sent.any { it.route == "delete_model_provider" } }
        assertEquals(setOf(1), h.page.state.value.deleting)
        assertEquals(2, h.page.state.value.providers.size)
        // A newer list arrives meanwhile (provider 2 was saved elsewhere)…
        listed = rowsV2
        h.page.reload()
        h.page.state.first { s -> s.providers.any { it.name == "Two, saved meanwhile" } }
        // …then the delete fails.
        firstDelete.complete(HttpStatusCode.InternalServerError to """{"code":"database_error","message":"x"}""")
        assertTrue(del.await().isFailure)
        val after = h.page.state.value
        // Counterfactual: restoring the pre-delete rows resurrects "Two" as it was.
        assertEquals(listOf("One", "Two, saved meanwhile"), after.providers.map { it.name })
        assertTrue(after.deleting.isEmpty())
        assertTrue(after.error != null)

        // After a switch: a delete started on A that fails once B is shown touches nothing of B's.
        val again = after.providers.first { it.id == 1 }
        val del2 = backgroundScope.async { runCatching { h.page.delete(after.generation, again) } }
        until("the second delete to go out") { sent.count { it.route == "delete_model_provider" } == 2 }
        h.connections.value = conn(b)
        runCurrent()
        val onB = h.page.state.first { it.generation != after.generation && !it.loading && h.caps.current.value.version != null }
        secondDelete.complete(HttpStatusCode.InternalServerError to """{"code":"database_error","message":"x"}""")
        assertTrue(del2.await().isFailure)
        runCurrent()
        assertEquals(onB.providers, h.page.state.value.providers)
        assertTrue(h.page.state.value.deleting.isEmpty())
        assertNull(h.page.state.value.error)
    }

    @Test
    fun `a failed version check retires the shown rows, so a replacement server's same-id provider is safe`() = runTest {
        answer(a, "list_model_providers", ok(v1Rows))
        answer(a, "delete_model_provider", ok("null"))
        versions[conn(a).identity] = "0.50.0"
        val h = Harness(this, conn(a))
        runCurrent()
        val shown = h.page.state.first { it.providers.isNotEmpty() && it.generation == h.caps.current.value.session }
        val row = shown.providers.single()
        // Behind the same address and token another server now answers; its /health fails.
        healthDown = true
        h.caps.recheck()
        runCurrent()
        h.page.state.first { it.generation != shown.generation }
        // Counterfactual: with the session kept, this deletes the replacement's provider 1.
        try {
            h.page.delete(shown.generation, row)
            fail("acted on a row of a server no longer confirmed")
        } catch (_: ConnectionChangedException) {
        }
        assertNull(h.page.openEditor(shown.generation, row))
        assertTrue(sent.none { it.route == "delete_model_provider" })
    }

    @Test
    fun `a deleted row is gone at once, even when the refresh fails or an older list arrives late`() = runTest {
        val rows = """[{"id":1,"name":"One","api_key_masked":"","endpoints":[],"models":[],"bound_agents":[]},
            {"id":2,"name":"Two","api_key_masked":"","endpoints":[],"models":[],"bound_agents":[]}]"""
        val older = CompletableDeferred<Pair<HttpStatusCode, String>>()
        val failed = CompletableDeferred<Pair<HttpStatusCode, String>>()
        var phase = 0
        answer(a, "list_model_providers", {
            when (phase) {
                0 -> HttpStatusCode.OK to rows
                1 -> older.await() // requested before the delete completes
                else -> failed.await() // the refresh after it
            }
        })
        val deleteGate = CompletableDeferred<Pair<HttpStatusCode, String>>()
        answer(a, "delete_model_provider", held(deleteGate))
        versions[conn(a).identity] = "0.50.1"
        val h = Harness(this, conn(a))
        runCurrent()
        val shown = h.page.state.first { it.providers.size == 2 && it.generation == h.caps.current.value.session && !it.loading }
        val one = shown.providers.first { it.id == 1 }

        val del = backgroundScope.async { runCatching { h.page.delete(shown.generation, one) } }
        until("the delete to go out") { sent.any { it.route == "delete_model_provider" } }
        // A list read goes out before the server acknowledges the delete.
        val listsBefore = sent.count { it.route == "list_model_providers" }
        phase = 1
        h.page.reload()
        until("the older list to go out") { sent.count { it.route == "list_model_providers" } > listsBefore }
        phase = 2
        deleteGate.complete(HttpStatusCode.OK to "null")
        assertTrue(del.await().isSuccess)
        // Gone at once, before any refresh.
        assertEquals(listOf(2), h.page.state.value.providers.map { it.id })
        // The refresh fails: the row stays gone, and is not actionable.
        failed.complete(HttpStatusCode.InternalServerError to """{"code":"database_error","message":"x"}""")
        h.page.state.first { it.error != null }
        assertEquals(listOf(2), h.page.state.value.providers.map { it.id })
        // The older read answers last, from before the delete: it must not bring row 1 back.
        older.complete(HttpStatusCode.OK to rows)
        // Its answer is applied (a successful read clears the refresh's error)…
        until("the older list to be applied") { h.page.state.value.error == null }
        assertEquals(listOf(2), h.page.state.value.providers.map { it.id })
        assertNull(h.page.openEditor(shown.generation, one))
        try {
            h.page.delete(shown.generation, one)
            fail("deleted a deleted row again")
        } catch (_: ConnectionChangedException) {
        }
        assertEquals(1, sent.count { it.route == "delete_model_provider" })
    }

    @Test
    fun `a delete acknowledged after the session was renewed on the same server removes the row there too`() = runTest {
        val rows = """[{"id":1,"name":"One","api_key_masked":"","endpoints":[],"models":[],"bound_agents":[]},
            {"id":2,"name":"Two","api_key_masked":"","endpoints":[],"models":[],"bound_agents":[]}]"""
        val renewedRead = CompletableDeferred<Pair<HttpStatusCode, String>>()
        var renewed = false
        var acked = false
        answer(a, "list_model_providers", {
            when {
                acked -> HttpStatusCode.OK to rows.replace(Regex("""\{"id":1,[^}]*\},\s*"""), "")
                renewed -> renewedRead.await() // the renewed session's read, from before the commit
                else -> HttpStatusCode.OK to rows
            }
        })
        val deleteGate = CompletableDeferred<Pair<HttpStatusCode, String>>()
        answer(a, "delete_model_provider", held(deleteGate))
        versions[conn(a).identity] = "0.50.1"
        val h = Harness(this, conn(a))
        runCurrent()
        val shown = h.page.state.first { it.providers.size == 2 && it.generation == h.caps.current.value.session && !it.loading }
        val one = shown.providers.first { it.id == 1 }
        val del = backgroundScope.async { runCatching { h.page.delete(shown.generation, one) } }
        until("the delete to go out") { sent.any { it.route == "delete_model_provider" } }

        // /health fails while the delete is out: a new session on the same connection, whose
        // read still lists provider 1.
        renewed = true
        healthDown = true
        h.caps.recheck()
        runCurrent()
        val next = h.page.state.first { it.generation != shown.generation }
        until("the renewed session's read") { sent.count { it.route == "list_model_providers" } >= 2 && renewedRead.isActive }
        renewedRead.complete(HttpStatusCode.OK to rows)
        h.page.state.first { it.generation == next.generation && it.providers.size == 2 }

        // The acknowledgement belongs to the retired session; the renewed one drops row 1 too.
        acked = true
        deleteGate.complete(HttpStatusCode.OK to "null")
        assertTrue(del.await().isSuccess)
        // Counterfactual: only the retired session is updated and row 1 stays openable here.
        assertEquals(listOf(2), h.page.state.value.providers.map { it.id })
        val now = h.page.state.value
        assertNull(h.page.openEditor(now.generation, now.providers.firstOrNull { it.id == 1 } ?: one))
        until("the renewed session's refresh") { !h.page.state.value.loading }
        assertEquals(listOf(2), h.page.state.value.providers.map { it.id })
    }

    // --- phase 2: fetching models, refusing a bound delete --------------------------------

    private val boundRow = """[{"id":5,"name":"Bound","api_key_masked":"","endpoints":[{"protocol":"anthropic_messages","baseUrl":"https://gw"}],
        "models":[],"bound_agents":[{"agentType":"claude_code","protocol":"anthropic_messages"}]}]"""

    @Test
    fun `an edit lists its provider's models by the saved key, a new one by the typed key, each on its own server`() = runTest {
        answer(a, "list_model_providers", ok(boundRow))
        answer(a, "list_provider_models", ok("""{"url":"https://gw/v1/models","models":[{"id":"glm-6","displayName":"GLM 6"}]}"""))
        versions[conn(a).identity] = "0.50.1"
        val h = Harness(this, conn(a))
        runCurrent()
        val shown = h.page.state.first { it.providers.isNotEmpty() && h.caps.current.value.version != null }
        val edit = h.page.openEditor(shown.generation, shown.providers.single())!!
        val listed = h.page.fetchModels(edit, ProviderEndpoint(ProviderProtocol.AnthropicMessages, " https://gw "), "")
        assertEquals(listOf("glm-6"), listed.models.map { it.id })
        assertEquals(
            """{"params":{"protocol":"anthropic","baseUrl":"https://gw","keySource":{"providerId":5,"kind":"provider"}}}""",
            sent.last { it.route == "list_provider_models" }.body,
        )
        h.page.closeEditor()
        val create = h.page.openEditor(shown.generation, null)!!
        h.page.fetchModels(create, ProviderEndpoint(ProviderProtocol.OpenAiChat, "https://gw/v1"), "sk-typed")
        assertEquals(
            """{"params":{"protocol":"openai","baseUrl":"https://gw/v1","keySource":{"apiKey":"sk-typed","kind":"inline"}}}""",
            sent.last { it.route == "list_provider_models" }.body,
        )

        // Another server selected: the old editor's fetch goes nowhere.
        answer(b, "list_model_providers", ok("[]"))
        versions[conn(b).identity] = "0.50.1"
        h.connections.value = conn(b)
        runCurrent()
        h.page.state.first { it.generation != shown.generation }
        val before = sent.count { it.route == "list_provider_models" }
        try {
            h.page.fetchModels(edit, ProviderEndpoint(ProviderProtocol.AnthropicMessages, "https://gw"), "")
            fail("fetched for a session that is gone")
        } catch (_: ConnectionChangedException) {
        }
        assertEquals(before, sent.count { it.route == "list_provider_models" })
    }

    @Test
    fun `a provider agents are bound to is refused here, with nothing sent`() = runTest {
        answer(a, "list_model_providers", ok(boundRow))
        answer(a, "delete_model_provider", ok("null"))
        versions[conn(a).identity] = "0.50.1"
        val h = Harness(this, conn(a))
        runCurrent()
        val shown = h.page.state.first { it.providers.isNotEmpty() && h.caps.current.value.version != null }
        val result = runCatching { h.page.delete(shown.generation, shown.providers.single()) }
        val refused = result.exceptionOrNull() as app.codeg.android.core.model.ProviderInUseException
        assertEquals(listOf(app.codeg.android.core.model.AgentType.CLAUDE_CODE), refused.agents)
        // Counterfactual: without the precheck the delete goes out and the server answers it.
        assertTrue(sent.none { it.route == "delete_model_provider" })
        assertEquals(refused, h.page.state.value.error)
        // Still listed, not pending.
        assertEquals(listOf(5), h.page.state.value.providers.map { it.id })
        assertTrue(h.page.state.value.deleting.isEmpty())
    }

    @Test
    fun `a saved key is never sent to a URL the provider is not saved with`() = runTest {
        answer(a, "list_model_providers", ok(boundRow))
        answer(a, "list_provider_models", ok("""{"url":"u","models":[]}"""))
        versions[conn(a).identity] = "0.50.1"
        val h = Harness(this, conn(a))
        runCurrent()
        val shown = h.page.state.first { it.providers.isNotEmpty() && h.caps.current.value.version != null }
        val edit = h.page.openEditor(shown.generation, shown.providers.single())!!
        // A DeepSeek template picked over it, key left blank: refused here, nothing sent.
        val deepseek = ProviderEndpoint(ProviderProtocol.AnthropicMessages, "https://api.deepseek.com/anthropic")
        assertTrue(runCatching { h.page.fetchModels(edit, deepseek, "") }.exceptionOrNull() is ProviderKeyRequiredException)
        assertTrue(sent.none { it.route == "list_provider_models" })
        // With a key typed, it is that key, inline — not the saved one under the provider's id.
        h.page.fetchModels(edit, deepseek, "sk-deepseek")
        assertEquals(
            """{"params":{"protocol":"anthropic","baseUrl":"https://api.deepseek.com/anthropic","keySource":{"apiKey":"sk-deepseek","kind":"inline"}}}""",
            sent.last { it.route == "list_provider_models" }.body,
        )
    }

    @Test
    fun `a V1 editor lists its saved URL's models by the saved key`() = runTest {
        answer(a, "list_model_providers", ok(v1Rows))
        answer(a, "list_provider_models", ok("""{"url":"u","models":[{"id":"glm"}]}"""))
        versions[conn(a).identity] = "0.50.0"
        val h = Harness(this, conn(a))
        runCurrent()
        val shown = h.page.state.first { it.providers.isNotEmpty() && h.caps.current.value.version != null }
        val edit = h.page.openEditor(shown.generation, shown.providers.single())!!
        assertEquals(ProviderSchema.V1, edit.schema)
        // Claude's V1 key is a bearer token (`ANTHROPIC_AUTH_TOKEN`), as the desktop's V1 editor asks.
        h.page.fetchModels(edit, ProviderEndpoint(ProviderProtocol.AnthropicMessages, "https://gw"), "", keyHeader = "bearer")
        assertEquals(
            """{"params":{"protocol":"anthropic","baseUrl":"https://gw","keySource":{"providerId":1,"kind":"provider"},"keyHeader":"bearer"}}""",
            sent.last { it.route == "list_provider_models" }.body,
        )
    }

    @Test
    fun `the saved key is checked against the provider as it is now, not as the editor opened it`() = runTest {
        // The desktop moved the provider to another URL (and key) after the editor opened.
        var moved = false
        answers["$a list_model_providers"] = mutableListOf({
            HttpStatusCode.OK to if (moved) boundRow.replace("https://gw", "https://other-vendor") else boundRow
        })
        answer(a, "list_provider_models", ok("""{"url":"u","models":[]}"""))
        versions[conn(a).identity] = "0.50.1"
        val h = Harness(this, conn(a))
        runCurrent()
        val shown = h.page.state.first { it.providers.isNotEmpty() && h.caps.current.value.version != null }
        val edit = h.page.openEditor(shown.generation, shown.providers.single())!!
        moved = true
        val result = runCatching { h.page.fetchModels(edit, ProviderEndpoint(ProviderProtocol.AnthropicMessages, "https://gw"), "") }
        // Counterfactual: judged by the opening snapshot, the new key would go to the old URL.
        assertTrue(result.exceptionOrNull() is ProviderKeyRequiredException)
        assertTrue(sent.none { it.route == "list_provider_models" })
        // The row was read again right before deciding.
        assertTrue(sent.count { it.route == "list_model_providers" } >= 2)
    }
}
