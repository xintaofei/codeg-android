package app.codeg.android.feature.settings.mcp

import app.codeg.android.core.data.CapabilityState
import app.codeg.android.core.data.ConnectionIdentity
import app.codeg.android.core.data.FeatureUnavailableException
import app.codeg.android.core.data.ServerCapabilities
import app.codeg.android.core.data.ServerConnection
import app.codeg.android.core.data.ServerFeature
import app.codeg.android.core.datastore.ServerProfile
import app.codeg.android.core.network.CodegClient
import app.codeg.android.core.network.McpFixtures
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The MCP page on the engine, against a real [ServerCapabilities] and per-server fake HTTP:
 * what each write sends (ops and basis), the preflight → re-read → preflight-again and
 * commit → back-to-review paths a changed file takes, an editor stopping on a definition
 * changed elsewhere, and nothing sent for a session that is gone.
 */
class McpPageTest {

    private class Sent(val baseUrl: String, val route: String, val body: String)

    private val sent = CopyOnWriteArrayList<Sent>()
    private val answers = ConcurrentHashMap<String, MutableList<() -> Pair<HttpStatusCode, String>>>()

    private fun answer(url: String, route: String, vararg replies: String) {
        answers["$url $route"] = replies.map { r -> { HttpStatusCode.OK to r } }.toMutableList()
    }

    private fun answerRaw(url: String, route: String, status: HttpStatusCode, body: String) {
        answers["$url $route"] = mutableListOf({ status to body })
    }

    private fun clientFor(conn: ServerConnection): CodegClient {
        val url = conn.profile.baseUrl
        val engine = MockEngine { req ->
            val route = req.url.encodedPath.removePrefix("/api/")
            sent += Sent(url, route, (req.body as io.ktor.http.content.TextContent).text)
            val queue = answers["$url $route"] ?: error("no answer for $url $route")
            val next = synchronized(queue) { if (queue.size > 1) queue.removeAt(0) else queue.single() }
            val (status, body) = next()
            val type = if (body.startsWith("{") || body.startsWith("[")) "application/json" else "text/plain"
            respond(ByteReadChannel(body), status, headersOf(HttpHeaders.ContentType, type))
        }
        return CodegClient(url, conn.token, HttpClient(engine))
    }

    private fun conn(url: String) = ServerConnection(ServerProfile("p1", "Server", url), "tok")
    private val versions = ConcurrentHashMap<ConnectionIdentity, String>()

    private inner class Harness(scope: TestScope, initial: ServerConnection) {
        val connections = MutableStateFlow<ServerConnection?>(initial)
        val caps = ServerCapabilities(scope.backgroundScope, connections, MutableSharedFlow()) { c -> versions[c.identity] ?: error("no version") }
        val page = McpPage(scope.backgroundScope, caps, ::clientFor)
    }

    private suspend fun TestScope.until(what: String, cond: () -> Boolean) {
        withContext(Dispatchers.Default) {
            try {
                withTimeout(5_000) { while (!cond()) { delay(5) } }
            } catch (e: Exception) {
                throw AssertionError("timed out waiting for $what", e)
            }
        }
        runCurrent()
    }

    private fun applies(url: String = a) = sent.filter { it.baseUrl == url && it.route == "mcp_apply" }
    private val a = "https://a"
    private val b = "https://b"

    private fun preflight(ok: Boolean = true, basis: String = "aaa2") =
        """{"outcome":"preflight","ok":$ok,"agents":[{"agent":"claude_code","path":"p","status":"ready","basis":"$basis","issues":[],"warnings":[],
            "ops":[{"index":0,"key":"github","effect":"updated"}],"writes":[{"path":"p","role":"servers","creates":false}],"backup_paths":[]}]}"""

    private val changed = """{"outcome":"changed_elsewhere","ok":false,"agents":[{"agent":"claude_code","path":"p","status":"changed_elsewhere","basis":"aaa9",
        "issues":[{"code":"basis_mismatch"}],"warnings":[],"ops":[],"writes":[],"backup_paths":[]}]}"""

    private suspend fun TestScope.loaded(h: Harness): McpPageState {
        until("the inventory") { h.page.state.value.model != null && h.caps.current.value.version != null }
        return h.page.state.value
    }

    @Test
    fun `a switch saves at once, one op with that agent's basis, and reads the files again`() = runTest {
        answer(a, "mcp_inventory", McpFixtures.inventory)
        answer(a, "mcp_apply", """{"outcome":"applied","ok":true,"agents":[]}""")
        versions[conn(a).identity] = "0.50.1"
        val h = Harness(this, conn(a))
        val st = loaded(h)
        h.page.flip(st.generation, "claude_code", "github")
        until("the save and the re-read") { applies().size == 1 && sent.count { it.route == "mcp_inventory" } >= 2 }
        assertEquals(
            """{"basis":{"claude_code":"aaa"},"ops":[{"agent":"claude_code","key":"github","action":"set_enabled","enabled":false}],"preflight":false}""",
            applies().single().body,
        )
        // Codex has no off flag: off asks first, and sends nothing until answered.
        h.page.flip(st.generation, "codex", "github")
        assertTrue(h.page.state.value.question is McpRowQuestion.RemoveToDisable)
        assertEquals(1, applies().size)
        h.page.answer(st.generation, confirmed = true)
        until("the remove") { applies().size == 2 }
        assertEquals("""{"basis":{"codex":"bbb"},"ops":[{"agent":"codex","key":"github","action":"remove"}],"preflight":false}""", applies()[1].body)
    }

    @Test
    fun `a review whose file changed reads again and asks once more, then commits with the preflight's basis`() = runTest {
        answer(a, "mcp_inventory", McpFixtures.inventory)
        answer(a, "mcp_parse_snippet", """{"format":"json_server","servers":[{"key":null,"definition":{"type":"stdio","command":"npx"},"extra":{},"problems":[]}],"problems":[]}""")
        answer(a, "mcp_apply", changed, preflight(), McpFixtures.writeFailed)
        versions[conn(a).identity] = "0.50.1"
        val h = Harness(this, conn(a))
        val st = loaded(h)
        val dialog = h.page.openEdit(st.generation, "github", "fpA")!!
        h.page.review(dialog.id, McpDialogInput.Editor("github", "{\"type\":\"stdio\",\"command\":\"npx\"}", listOf("claude_code")))
        until("the review") { h.page.state.value.dialog?.flow?.step == McpFlowStep.REVIEW }
        val flow = h.page.state.value.dialog!!.flow
        assertTrue(flow.changedElsewhere)
        // Two preflights with a re-read between them; only the agents ticked, only this key.
        assertEquals(2, applies().size)
        assertTrue(applies().all { it.body.endsWith("\"preflight\":true}") })
        assertEquals(
            """{"basis":{"claude_code":"aaa"},"ops":[{"agent":"claude_code","key":"github","action":"set","definition":{"type":"stdio","command":"npx"}}],"preflight":true}""",
            applies()[1].body,
        )
        h.page.commit(dialog.id)
        until("the result") { h.page.state.value.dialog?.flow?.step == McpFlowStep.RESULT }
        // The basis the preflight found, not the inventory's.
        assertTrue(applies()[2].body.startsWith("""{"basis":{"claude_code":"aaa2"}"""))
        assertTrue(applies()[2].body.endsWith("\"preflight\":false}"))
        // A part-way failure: the restore states and the backups are on the result.
        val result = h.page.state.value.dialog!!.flow.result!!
        assertEquals(listOf("restore_skipped", "restore_failed", "write_failed"), result.agents.map { it.status })
        assertEquals(listOf("/h/.codeg/mcp-backups/claude.json.1"), result.agents[0].backupPaths)
        assertEquals(McpHeadline.WRITE_FAILED, headlineOf(result))
    }

    @Test
    fun `a commit whose file changed in between writes nothing and goes back to review`() = runTest {
        answer(a, "mcp_inventory", McpFixtures.inventory)
        answer(a, "mcp_apply", preflight(), changed, preflight(basis = "aaa3"))
        versions[conn(a).identity] = "0.50.1"
        val h = Harness(this, conn(a))
        val st = loaded(h)
        val dialog = h.page.openRemove(st.generation, "github")!!
        h.page.review(dialog.id, McpDialogInput.Remove(listOf("claude_code")))
        until("the review") { h.page.state.value.dialog?.flow?.step == McpFlowStep.REVIEW }
        h.page.commit(dialog.id)
        until("the review again") { applies().size == 3 && h.page.state.value.dialog?.flow?.step == McpFlowStep.REVIEW }
        assertTrue(h.page.state.value.dialog!!.flow.changedElsewhere)
        assertTrue(applies()[2].body.endsWith("\"preflight\":true}"))
    }

    @Test
    fun `an editor whose definition changed elsewhere stops before any preflight`() = runTest {
        val moved = McpFixtures.inventory.replaceFirst("\"fpA\"", "\"fpZ\"")
        var desktopEdited = false
        answers["$a mcp_inventory"] = mutableListOf({ HttpStatusCode.OK to if (desktopEdited) moved else McpFixtures.inventory })
        answer(a, "mcp_parse_snippet", """{"format":"json_server","servers":[{"key":null,"definition":{"type":"stdio","command":"npx"},"extra":{},"problems":[]}],"problems":[]}""")
        answer(a, "mcp_apply", preflight())
        versions[conn(a).identity] = "0.50.1"
        val h = Harness(this, conn(a))
        val st = loaded(h)
        val dialog = h.page.openEdit(st.generation, "github", "fpA")!!
        // The desktop changed Claude's definition (`mcp://changed`).
        desktopEdited = true
        h.page.reload()
        until("the new inventory") { h.page.state.value.model?.server("github")?.holders?.first()?.entry?.fingerprint == "fpZ" }
        h.page.review(dialog.id, McpDialogInput.Editor("github", "{}", listOf("claude_code", "gemini")))
        until("the stop") { h.page.state.value.dialog?.flow?.problem != null }
        assertEquals(McpDrift.CHANGED, (h.page.state.value.dialog!!.flow.problem as McpInputProblem.Drift).drift)
        // Counterfactual: planning the stale draft would overwrite the desktop's edit.
        assertTrue(applies().isEmpty())
        // Keeping their version rebases the editor; the review then goes ahead.
        h.page.keepMine(dialog.id)
        h.page.review(dialog.id, McpDialogInput.Editor("github", "{}", listOf("claude_code", "gemini")))
        until("the review") { h.page.state.value.dialog?.flow?.step == McpFlowStep.REVIEW }
        assertEquals(1, applies().size)
    }

    @Test
    fun `a dialog of the server selected before closes with it, and its commit goes nowhere`() = runTest {
        answer(a, "mcp_inventory", McpFixtures.inventory)
        answer(a, "mcp_apply", preflight())
        answer(b, "mcp_inventory", McpFixtures.inventory)
        answer(b, "mcp_apply", preflight())
        versions[conn(a).identity] = "0.50.1"
        versions[conn(b).identity] = "0.50.1"
        val h = Harness(this, conn(a))
        val st = loaded(h)
        val dialog = h.page.openRemove(st.generation, "github")!!
        h.page.review(dialog.id, McpDialogInput.Remove(listOf("claude_code")))
        until("the review") { h.page.state.value.dialog?.flow?.step == McpFlowStep.REVIEW }

        h.connections.value = conn(b)
        runCurrent()
        until("B's session") { h.page.state.value.generation != st.generation && h.page.state.value.model != null }
        assertNull(h.page.state.value.dialog)
        h.page.commit(dialog.id)
        h.page.flip(st.generation, "claude_code", "github")
        delay(50)
        assertTrue(applies(b).isEmpty())
        assertEquals(1, applies(a).size)
    }

    @Test
    fun `only codeg's own 501 says the engine is missing, and a server below the minimum is not asked`() = runTest {
        answerRaw(a, "mcp_inventory", HttpStatusCode.NotImplemented, "Not Implemented")
        versions[conn(a).identity] = "0.50.1"
        val h = Harness(this, conn(a))
        until("the failure") { h.page.state.value.error != null }
        // A proxy's bare 501 is an ordinary error.
        assertEquals(CapabilityState.SUPPORTED, h.caps.state(ServerFeature.MCP_ENGINE))
        answerRaw(a, "mcp_inventory", HttpStatusCode.NotImplemented, """{"code":"not_implemented","message":"no route"}""")
        h.page.reload()
        until("the mark") { h.caps.state(ServerFeature.MCP_ENGINE) == CapabilityState.UNSUPPORTED }

        answer(b, "mcp_inventory", McpFixtures.inventory)
        versions[conn(b).identity] = "0.45.0"
        h.connections.value = conn(b)
        until("B's version and the refusal") {
            h.caps.current.value.version != null && h.page.state.value.error is FeatureUnavailableException
        }
        // Known to be below 0.46: the engine is not asked again, and nothing is shown.
        val asked = sent.count { it.baseUrl == b && it.route == "mcp_inventory" }
        h.page.reload()
        delay(50)
        runCurrent()
        assertEquals(asked, sent.count { it.baseUrl == b && it.route == "mcp_inventory" })
        assertNull(h.page.state.value.model)
    }

    private val npxSnippet = """{"format":"json_server","servers":[{"key":null,"definition":{"type":"stdio","command":"npx"},"extra":{},"problems":[]}],"problems":[]}"""

    @Test
    fun `an entry added elsewhere under an agent the editor ticks is not written over on a newer hash`() = runTest {
        // Kiro has no `github` when the editor opens on Codex's definition; the desktop then adds one.
        val added = McpFixtures.inventory.replace(
            "{\"key\":\"remote\"",
            "{\"key\":\"github\",\"definition\":{\"type\":\"stdio\",\"command\":\"desk\"},\"extra\":{},\"enabled\":true,\"fingerprint\":\"fpD\",\"read_only\":false,\"reserved\":false,\"legacy\":false,\"problems\":[]},{\"key\":\"remote\"",
        )
        check(added != McpFixtures.inventory)
        var desktopAdded = false
        answers["$a mcp_inventory"] = mutableListOf({ HttpStatusCode.OK to if (desktopAdded) added else McpFixtures.inventory })
        answer(a, "mcp_parse_snippet", npxSnippet)
        answer(a, "mcp_apply", preflight())
        versions[conn(a).identity] = "0.50.1"
        val h = Harness(this, conn(a))
        val st = loaded(h)
        val dialog = h.page.openEdit(st.generation, "github", "fpB")!!
        desktopAdded = true
        h.page.reload()
        until("the new inventory") { h.page.state.value.model?.agent("kiro")?.inventory?.entries?.any { it.key == "github" } == true }
        h.page.review(dialog.id, McpDialogInput.Editor("github", "{}", listOf("codex", "kiro")))
        until("the stop") { h.page.state.value.dialog?.flow?.problem != null }
        // Codex's own group did not drift; the conflict is Kiro's new entry.
        assertEquals(listOf("kiro"), (h.page.state.value.dialog!!.flow.problem as McpInputProblem.Conflict).agents)
        assertTrue(applies().isEmpty())
        h.page.keepMine(dialog.id)
        h.page.review(dialog.id, McpDialogInput.Editor("github", "{}", listOf("codex", "kiro")))
        until("the review") { h.page.state.value.dialog?.flow?.step == McpFlowStep.REVIEW }
        assertEquals(1, applies().size)
    }

    @Test
    fun `a remove whose entry was redefined elsewhere since the dialog opened stops`() = runTest {
        var redefined = false
        val moved = McpFixtures.inventory.replaceFirst("\"fpA\"", "\"fpZ\"")
        answers["$a mcp_inventory"] = mutableListOf({ HttpStatusCode.OK to if (redefined) moved else McpFixtures.inventory })
        answer(a, "mcp_apply", preflight())
        versions[conn(a).identity] = "0.50.1"
        val h = Harness(this, conn(a))
        val st = loaded(h)
        val dialog = h.page.openRemove(st.generation, "github")!!
        redefined = true
        h.page.reload()
        until("the new inventory") { h.page.state.value.model?.server("github")?.holders?.first()?.entry?.fingerprint == "fpZ" }
        h.page.review(dialog.id, McpDialogInput.Remove(listOf("claude_code", "codex")))
        until("the stop") { h.page.state.value.dialog?.flow?.problem != null }
        assertEquals(listOf("claude_code"), (h.page.state.value.dialog!!.flow.problem as McpInputProblem.Conflict).agents)
        assertTrue(applies().isEmpty())
    }

    @Test
    fun `a definition the engine read with changes is not saved until the user accepts it`() = runTest {
        answer(a, "mcp_inventory", McpFixtures.inventory)
        // `headers` given as an array: usable, but `invalid_headers` — the Authorization header is gone.
        answer(a, "mcp_parse_snippet", """{"format":"json_server","servers":[{"key":null,"definition":{"type":"http","url":"https://x"},"extra":{},
            "problems":[{"code":"invalid_headers","field":"headers"}]}],"problems":[]}""")
        answer(a, "mcp_apply", preflight())
        versions[conn(a).identity] = "0.50.1"
        val h = Harness(this, conn(a))
        val st = loaded(h)
        val dialog = h.page.openCreate(st.generation)!!
        val input = McpDialogInput.Editor("web", "{\"url\":\"https://x\",\"headers\":[\"Authorization: x\"]}", listOf("claude_code"))
        h.page.review(dialog.id, input)
        until("the stop") { h.page.state.value.dialog?.flow?.problem != null }
        val problem = h.page.state.value.dialog!!.flow.problem as McpInputProblem.Lossy
        assertEquals(listOf("invalid_headers"), problem.issues.map { it.code })
        // Counterfactual: preflighting the normalized definition would erase the header unseen.
        assertTrue(applies().isEmpty())
        // An approval of other text counts for nothing: that text is read and shown first.
        h.page.review(dialog.id, input.copy(json = "{\"url\":\"https://y\"}", acceptedLossyJson = input.json))
        until("the second stop") { (h.page.state.value.dialog?.flow?.problem as? McpInputProblem.Lossy)?.json == "{\"url\":\"https://y\"}" }
        assertTrue(applies().isEmpty())
        h.page.review(dialog.id, input.copy(acceptedLossyJson = input.json))
        until("the review") { h.page.state.value.dialog?.flow?.step == McpFlowStep.REVIEW }
        assertEquals(1, applies().size)
    }

    @Test
    fun `a switch that did not save cleanly keeps its result and backups after a refresh removes the server`() = runTest {
        var gone = false
        // After the failed save the re-read lists no `remote` any more.
        val without = McpFixtures.inventory.replace(Regex("""\{"key":"remote".*?"problems":\[\]\}""", RegexOption.DOT_MATCHES_ALL), "")
        check(without != McpFixtures.inventory)
        answers["$a mcp_inventory"] = mutableListOf({ HttpStatusCode.OK to if (gone) without else McpFixtures.inventory })
        answers["$a mcp_apply"] = mutableListOf({
            gone = true
            HttpStatusCode.OK to """{"outcome":"write_failed","ok":false,"agents":[{"agent":"kiro","path":"/h/.kiro/mcp.json","status":"restore_skipped",
                "basis":null,"issues":[{"code":"changed_after_write"}],"warnings":[],"ops":[],"writes":[],"backup_paths":["/h/.codeg/mcp-backups/kiro.1"]}]}"""
        })
        versions[conn(a).identity] = "0.50.1"
        val h = Harness(this, conn(a))
        val st = loaded(h)
        h.page.select(st.generation, "remote")
        h.page.flip(st.generation, "kiro", "remote")
        until("the re-read") { h.page.state.value.model?.server("remote") == null }
        val write = h.page.state.value.rows[McpRowKey("kiro", "remote")]!!
        assertEquals("restore_skipped", write.result!!.agents.single().status)
        assertEquals(listOf("/h/.codeg/mcp-backups/kiro.1"), write.result!!.agents.single().backupPaths)
        assertNull(h.page.state.value.selected)
    }

    @Test
    fun `a remove whose entry changed beside its definition still stops`() = runTest {
        // The desktop set `tool_timeout_sec` on Claude's entry: same fingerprint, other `extra`.
        var edited = false
        val withTimeout = McpFixtures.inventory.replaceFirst("\"extra\":{\"alwaysAllow\":[\"read\"]}", "\"extra\":{\"alwaysAllow\":[\"read\"],\"tool_timeout_sec\":30}")
        check(withTimeout != McpFixtures.inventory)
        answers["$a mcp_inventory"] = mutableListOf({ HttpStatusCode.OK to if (edited) withTimeout else McpFixtures.inventory })
        answer(a, "mcp_apply", preflight())
        versions[conn(a).identity] = "0.50.1"
        val h = Harness(this, conn(a))
        val st = loaded(h)
        val dialog = h.page.openRemove(st.generation, "github")!!
        edited = true
        h.page.reload()
        until("the new inventory") { h.page.state.value.model?.agent("claude_code")?.inventory?.entries?.first()?.extra?.containsKey("tool_timeout_sec") == true }
        h.page.review(dialog.id, McpDialogInput.Remove(listOf("claude_code")))
        until("the stop") { h.page.state.value.dialog?.flow?.problem != null }
        assertEquals(listOf("claude_code"), (h.page.state.value.dialog!!.flow.problem as McpInputProblem.Conflict).agents)
        assertTrue(applies().isEmpty())
    }

    @Test
    fun `keeping my version accepts only the entries the warning showed`() = runTest {
        // Step 1: Kiro gains `github` (the warning). Step 2, after it: Claude's is redefined.
        var step = 0
        val kiroAdded = McpFixtures.inventory.replace(
            "{\"key\":\"remote\"",
            "{\"key\":\"github\",\"definition\":{\"type\":\"stdio\",\"command\":\"desk\"},\"extra\":{},\"enabled\":true,\"fingerprint\":\"fpD\",\"read_only\":false,\"reserved\":false,\"legacy\":false,\"problems\":[]},{\"key\":\"remote\"",
        )
        val alsoClaude = kiroAdded.replaceFirst("\"fpA\"", "\"fpZ\"")
        val thenCodex = alsoClaude.replace("\"fpB\"", "\"fpY\"")
        answers["$a mcp_inventory"] = mutableListOf({
            HttpStatusCode.OK to when (step) { 0 -> McpFixtures.inventory; 1 -> kiroAdded; 2 -> alsoClaude; else -> thenCodex }
        })
        answer(a, "mcp_apply", preflight())
        versions[conn(a).identity] = "0.50.1"
        val h = Harness(this, conn(a))
        val st = loaded(h)
        val dialog = h.page.openRemove(st.generation, "github")!!
        step = 1
        h.page.reload()
        until("Kiro's entry") { h.page.state.value.model?.agent("kiro")?.inventory?.entries?.any { it.key == "github" } == true }
        // Kiro's new entry is not one this remove touches: no warning for it.
        h.page.review(dialog.id, McpDialogInput.Remove(listOf("claude_code", "codex")))
        until("the review") { h.page.state.value.dialog?.flow?.step == McpFlowStep.REVIEW || h.page.state.value.dialog?.flow?.problem != null }
        // Nothing of Claude's or Codex's changed yet: no warning.
        assertNull(h.page.state.value.dialog!!.flow.problem)
        h.page.backToInput(dialog.id)
        step = 2
        h.page.reload()
        until("Claude's redefinition") { h.page.state.value.model?.server("github")?.holders?.first()?.entry?.fingerprint == "fpZ" }
        h.page.review(dialog.id, McpDialogInput.Remove(listOf("claude_code", "codex")))
        until("the stop") { h.page.state.value.dialog?.flow?.problem is McpInputProblem.Conflict }
        h.page.keepMine(dialog.id)
        val accepted = h.page.state.value.dialog!!.accepted
        assertEquals(setOf(McpRowKey("claude_code", "github")), accepted.keys)
        // Counterfactual: adopting the whole newer inventory as the base would have hidden any
        // later change to Codex too; it is still compared with what the dialog opened on.
        assertTrue(McpRowKey("codex", "github") !in accepted)
        // Codex changes after the warning: the next review stops for it alone.
        step = 3
        h.page.reload()
        until("Codex's redefinition") { h.page.state.value.model?.agent("codex")?.inventory?.entries?.first()?.fingerprint == "fpY" }
        h.page.review(dialog.id, McpDialogInput.Remove(listOf("claude_code", "codex")))
        until("the second stop") { (h.page.state.value.dialog?.flow?.problem as? McpInputProblem.Conflict)?.agents == listOf("codex") }
        assertTrue(applies().size == 1)
    }

    @Test
    fun `a reloaded editor keeps no overwrite approval from the draft it discarded`() = runTest {
        fun kiroWith(fp: String) = McpFixtures.inventory.replace(
            "{\"key\":\"remote\"",
            "{\"key\":\"github\",\"definition\":{\"type\":\"stdio\",\"command\":\"$fp\"},\"extra\":{},\"enabled\":true,\"fingerprint\":\"$fp\",\"read_only\":false,\"reserved\":false,\"legacy\":false,\"problems\":[]},{\"key\":\"remote\"",
        )
        var inventory = McpFixtures.inventory
        answers["$a mcp_inventory"] = mutableListOf({ HttpStatusCode.OK to inventory })
        answer(a, "mcp_parse_snippet", npxSnippet)
        answer(a, "mcp_apply", preflight())
        versions[conn(a).identity] = "0.50.1"
        val h = Harness(this, conn(a))
        val st = loaded(h)
        val opened = h.page.openEdit(st.generation, "github", "fpB")!!
        suspend fun inventoryIs(fp: String) {
            h.page.reload()
            until("kiro at $fp") { h.page.state.value.model?.agent("kiro")?.inventory?.entries?.firstOrNull { it.key == "github" }?.fingerprint == fp }
        }
        // Kiro gains D1; the user approves writing over it.
        inventory = kiroWith("fpD1"); inventoryIs("fpD1")
        h.page.review(opened.id, McpDialogInput.Editor("github", "{}", listOf("codex", "kiro")))
        until("the warning") { h.page.state.value.dialog?.flow?.problem is McpInputProblem.Conflict }
        h.page.keepMine(opened.id)
        // Kiro moves to D2; the user reloads the editor (a fresh start, on D2).
        inventory = kiroWith("fpD2"); inventoryIs("fpD2")
        assertTrue(h.page.reloadEditor(opened.id))
        val reloaded = h.page.state.value.dialog!!
        assertTrue(reloaded.accepted.isEmpty())
        // Kiro goes back to D1: the old approval must not wave it through.
        inventory = kiroWith("fpD1"); inventoryIs("fpD1")
        h.page.review(reloaded.id, McpDialogInput.Editor("github", "{}", listOf("codex", "kiro")))
        until("the second warning") { (h.page.state.value.dialog?.flow?.problem as? McpInputProblem.Conflict)?.agents == listOf("kiro") }
        assertTrue(applies().isEmpty())
    }

    @Test
    fun `a remove is pinned to the file it was decided on - a hash moved with nothing shown changed needs a fresh yes`() = runTest {
        // A shadowed `[mcp.servers.github]` added beside Codex's `[mcp_servers.github]`: the
        // file's hash moves, the inventory still lists one unchanged entry.
        var shadowed = false
        val moved = McpFixtures.inventory.replace("\"basis\":\"bbb\"", "\"basis\":\"bbb2\"")
        check(moved != McpFixtures.inventory)
        answers["$a mcp_inventory"] = mutableListOf({ HttpStatusCode.OK to if (shadowed) moved else McpFixtures.inventory })
        answer(a, "mcp_apply", preflight())
        versions[conn(a).identity] = "0.50.1"
        val h = Harness(this, conn(a))
        val st = loaded(h)
        val dialog = h.page.openRemove(st.generation, "github")!!
        shadowed = true
        h.page.reload()
        until("the new hash") { h.page.state.value.model?.inventory?.agents?.first { it.agent == "codex" }?.config?.basis == "bbb2" }
        h.page.review(dialog.id, McpDialogInput.Remove(listOf("codex")))
        until("the stop") { h.page.state.value.dialog?.flow?.problem != null }
        val problem = h.page.state.value.dialog!!.flow.problem as McpInputProblem.Conflict
        assertTrue(problem.hidden)
        assertEquals(listOf("codex"), problem.agents)
        assertEquals(setOf(McpRowKey("codex", "github")), problem.observed.keys)
        // Counterfactual: comparing entries alone, the remove would go out on the new hash and
        // delete the shadowed definition too.
        assertTrue(applies().isEmpty())
        h.page.keepMine(dialog.id)
        h.page.review(dialog.id, McpDialogInput.Remove(listOf("codex")))
        until("the review") { h.page.state.value.dialog?.flow?.step == McpFlowStep.REVIEW }
        assertTrue(applies().single().body.startsWith("""{"basis":{"codex":"bbb2"}"""))
    }

    @Test
    fun `a set adding the key where it is absent is not held up by an unrelated hash change`() = runTest {
        var moved = false
        val other = McpFixtures.inventory.replace("\"basis\":\"missing\"", "\"basis\":\"kkk\"")
        answers["$a mcp_inventory"] = mutableListOf({ HttpStatusCode.OK to if (moved) other else McpFixtures.inventory })
        answer(a, "mcp_parse_snippet", npxSnippet)
        answer(a, "mcp_apply", preflight())
        versions[conn(a).identity] = "0.50.1"
        val h = Harness(this, conn(a))
        val st = loaded(h)
        val dialog = h.page.openCreate(st.generation)!!
        moved = true
        h.page.reload()
        until("Kiro's new hash") { h.page.state.value.model?.inventory?.agents?.first { it.agent == "kiro" }?.config?.basis == "kkk" }
        h.page.review(dialog.id, McpDialogInput.Editor("brand-new", "{}", listOf("kiro")))
        until("the review") { h.page.state.value.dialog?.flow?.step == McpFlowStep.REVIEW }
        assertEquals(1, applies().size)
    }

    @Test
    fun `a remove asks again for any move of its file's hash, whatever else visibly changed in the file`() = runTest {
        // Codex's file: its `github` entry unchanged, another server added (visible), and a
        // shadowed `github` definition perhaps with it — the hash moved.
        var changed = false
        val moved = McpFixtures.inventory.replace("\"basis\":\"bbb\"", "\"basis\":\"bbb3\"").replace(
            "{\"key\":\"github\",\"definition\":{\"type\":\"stdio\",\"command\":\"npx\",\"args\":[\"-y\",\"@gh/mcp@2\"]}",
            "{\"key\":\"other\",\"definition\":{\"type\":\"stdio\",\"command\":\"o\"},\"extra\":{},\"enabled\":true,\"fingerprint\":\"fpO\",\"read_only\":false,\"reserved\":false,\"legacy\":false,\"problems\":[]},{\"key\":\"github\",\"definition\":{\"type\":\"stdio\",\"command\":\"npx\",\"args\":[\"-y\",\"@gh/mcp@2\"]}",
        )
        check(moved.contains("fpO") && moved.contains("bbb3"))
        answers["$a mcp_inventory"] = mutableListOf({ HttpStatusCode.OK to if (changed) moved else McpFixtures.inventory })
        answer(a, "mcp_apply", preflight())
        versions[conn(a).identity] = "0.50.1"
        val h = Harness(this, conn(a))
        val st = loaded(h)
        val dialog = h.page.openRemove(st.generation, "github")!!
        changed = true
        h.page.reload()
        until("Codex's new file") { h.page.state.value.model?.server("other") != null }
        h.page.review(dialog.id, McpDialogInput.Remove(listOf("codex")))
        until("the stop") { h.page.state.value.dialog?.flow?.problem != null }
        // Counterfactual: the visible change to `other` used to count as explaining the hash.
        val problem = h.page.state.value.dialog!!.flow.problem as McpInputProblem.Conflict
        assertTrue(problem.hidden)
        assertEquals(setOf(McpRowKey("codex", "github")), problem.observed.keys)
        assertTrue(applies().isEmpty())
    }

    @Test
    fun `keeping my version over a visible change does not also accept the file's new hash`() = runTest {
        // One desktop edit: Claude's `github` gets a timeout (visible) AND the file's hash moves
        // — perhaps with a shadowed `github` the page cannot show.
        var edited = false
        val both = McpFixtures.inventory
            .replaceFirst("\"extra\":{\"alwaysAllow\":[\"read\"]}", "\"extra\":{\"alwaysAllow\":[\"read\"],\"tool_timeout_sec\":30}")
            .replace("\"basis\":\"aaa\"", "\"basis\":\"aaa7\"")
        answers["$a mcp_inventory"] = mutableListOf({ HttpStatusCode.OK to if (edited) both else McpFixtures.inventory })
        answer(a, "mcp_apply", preflight())
        versions[conn(a).identity] = "0.50.1"
        val h = Harness(this, conn(a))
        val st = loaded(h)
        val dialog = h.page.openRemove(st.generation, "github")!!
        edited = true
        h.page.reload()
        until("the edit") { h.page.state.value.model?.inventory?.agents?.first()?.config?.basis == "aaa7" }
        h.page.review(dialog.id, McpDialogInput.Remove(listOf("claude_code")))
        until("the first stop") { h.page.state.value.dialog?.flow?.problem != null }
        assertTrue(!(h.page.state.value.dialog!!.flow.problem as McpInputProblem.Conflict).hidden)
        h.page.keepMine(dialog.id)
        h.page.review(dialog.id, McpDialogInput.Remove(listOf("claude_code")))
        // Counterfactual: accepting the visible change used to accept the hash too, and the
        // remove went out deleting the shadowed definition with it.
        until("the second stop") { (h.page.state.value.dialog?.flow?.problem as? McpInputProblem.Conflict)?.hidden == true }
        assertTrue(applies().isEmpty())
        // Its own acknowledgement, then the remove goes ahead.
        h.page.keepMine(dialog.id)
        h.page.review(dialog.id, McpDialogInput.Remove(listOf("claude_code")))
        until("the review") { h.page.state.value.dialog?.flow?.step == McpFlowStep.REVIEW }
        assertEquals(1, applies().size)
    }

    @Test
    fun `a rename is pinned to the files it was decided on`() = runTest {
        // Codex's file gains a shadowed `github` (its hash moves, nothing shown changes): the
        // engine would rename — or delete — that copy too.
        var shadowed = false
        val moved = McpFixtures.inventory.replace("\"basis\":\"bbb\"", "\"basis\":\"bbb4\"")
        answers["$a mcp_inventory"] = mutableListOf({ HttpStatusCode.OK to if (shadowed) moved else McpFixtures.inventory })
        answer(a, "mcp_apply", preflight())
        versions[conn(a).identity] = "0.50.1"
        val h = Harness(this, conn(a))
        val st = loaded(h)
        val dialog = h.page.openRename(st.generation, "github")!!
        shadowed = true
        h.page.reload()
        until("the new hash") { h.page.state.value.model?.inventory?.agents?.first { it.agent == "codex" }?.config?.basis == "bbb4" }
        h.page.review(dialog.id, McpDialogInput.Rename("gh"))
        until("the stop") { h.page.state.value.dialog?.flow?.problem != null }
        val problem = h.page.state.value.dialog!!.flow.problem as McpInputProblem.Conflict
        assertTrue(problem.hidden)
        assertEquals(listOf("codex"), problem.agents)
        assertEquals(setOf(McpRowKey("codex", "github")), problem.observed.keys)
        // Counterfactual: unpinned, the rename went out on the new hash.
        assertTrue(applies().isEmpty())
        h.page.keepMine(dialog.id)
        h.page.review(dialog.id, McpDialogInput.Rename("gh"))
        until("the review") { h.page.state.value.dialog?.flow?.step == McpFlowStep.REVIEW }
        assertTrue(applies().single().body.contains("\"codex\":\"bbb4\""))
    }
}
