package app.codeg.android.feature.settings

import app.codeg.android.core.data.CapabilityState
import app.codeg.android.core.data.ConnectionChangedException
import app.codeg.android.core.data.ConnectionIdentity
import app.codeg.android.core.data.FeatureUnavailableException
import app.codeg.android.core.data.ServerCapabilities
import app.codeg.android.core.data.ServerConnection
import app.codeg.android.core.data.VersionStatus
import app.codeg.android.core.datastore.ServerProfile
import app.codeg.android.core.model.AgentSkillItem
import app.codeg.android.core.model.AgentType
import app.codeg.android.core.network.ApiError
import app.codeg.android.core.network.CodegClient
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The Skills page's gated writes (sync plan §2.2 rule 3, §3.6, §6.1): `create: true` and the
 * two-step delete go out only on a server known to be ≥ 0.46 — never while its version is
 * unknown, never below the minimum (where `preflight` would delete for real) — and only to the
 * connection they started on; and a confirmed delete runs only when a second preflight, and a
 * fresh read of the row, still say what the user confirmed.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SkillWritesTest {

    private class Sent(val baseUrl: String, val path: String, val body: String)

    private val sent = CopyOnWriteArrayList<Sent>()

    /** Answers per route, in order; the last one repeats. */
    private val answers = mutableMapOf<String, MutableList<Pair<HttpStatusCode, String>>>()

    private fun answer(route: String, vararg bodies: String) {
        answers[route] = bodies.map { HttpStatusCode.OK to it }.toMutableList()
    }

    private fun clientFor(conn: ServerConnection): CodegClient {
        val engine = MockEngine { request ->
            val route = request.url.encodedPath.removePrefix("/api/")
            sent += Sent(conn.profile.baseUrl, route, (request.body as io.ktor.http.content.TextContent).text)
            val queue = answers[route] ?: error("no answer for $route")
            val (status, body) = if (queue.size > 1) queue.removeAt(0) else queue.single()
            respond(ByteReadChannel(body), status, headersOf(HttpHeaders.ContentType, "application/json"))
        }
        return CodegClient(conn.profile.baseUrl, conn.token, HttpClient(engine))
    }

    private fun conn(id: String = "p1", url: String = "https://a", token: String = "tok") =
        ServerConnection(ServerProfile(id, "Server $id", url), token)

    /** `/health` answers per connection identity; [down] fails every ask. */
    private inner class Health {
        val versions = mutableMapOf<ConnectionIdentity, CompletableDeferred<String>>()
        var down = false
        /** Answers for the next asks, in order, before [versions] (a re-check held open). */
        val next = ArrayDeque<CompletableDeferred<String>>()
        var asks = 0

        suspend fun fetch(c: ServerConnection): String {
            asks += 1
            if (down) throw ApiError.Transport("connection refused")
            next.removeFirstOrNull()?.let { return it.await() }
            return versions.getOrPut(c.identity) { CompletableDeferred() }.await()
        }

        fun answer(c: ServerConnection, version: String) {
            versions.getOrPut(c.identity) { CompletableDeferred() }.complete(version)
        }
    }

    private inner class Harness(scope: TestScope, initial: ServerConnection) {
        val connections = MutableStateFlow<ServerConnection?>(initial)
        val refreshes = MutableSharedFlow<Unit>(extraBufferCapacity = 8)
        val health = Health()
        val caps = ServerCapabilities(scope.backgroundScope, connections, refreshes, health::fetch)
        val changed = CopyOnWriteArrayList<AgentType>()
        /** What the page lists now. */
        var listed: List<AgentType> = listOf(AgentType.CODEX, AgentType.CLINE)
        val writes = SkillWrites(scope.backgroundScope, caps, ::clientFor, { listed }) { changed += it }
    }

    private val skill = AgentSkillItem(id = "s", name = "s", scope = "global", path = "/home/u/.agents/skills/s", owner = "agent")
    private val target = SkillDeleteTarget(AgentType.CODEX, skill)

    private fun listJson(owner: String = "agent", path: String = skill.path) =
        """{"supported":true,"skills":[{"id":"s","name":"s","scope":"global","layout":"skill_directory",
            "path":"$path","read_only":false,"owner":"$owner","codeg_copy":false}]}"""

    private val sharedPlan =
        """{"deleted":false,"path":"/home/u/.agents/skills/s","kind":"folder","shared_with":["cline"],"ack":"a1"}"""

    private fun preflights() = sent.filter { it.path == "acp_delete_agent_skill" && "\"preflight\":true" in it.body }
    private fun realDeletes() = sent.filter { it.path == "acp_delete_agent_skill" && "\"preflight\":false" in it.body }

    @Test
    fun `nothing is sent while the version is unknown, nor below the minimum`() = runTest {
        val a = conn()
        val h = Harness(this, a)
        runCurrent()
        // Checking: neither creating nor deleting is offered, and nothing goes out.
        assertEquals(CapabilityState.UNKNOWN, h.writes.state())
        assertNull(h.writes.beginCreate())
        assertFalse(h.writes.requestDelete(target))

        h.health.answer(a, "0.45.0")
        runCurrent()
        assertEquals(CapabilityState.UNSUPPORTED, h.writes.state())
        assertNull(h.writes.beginCreate())
        // Counterfactual: on 0.45 this preflight would delete the skill for real.
        assertFalse(h.writes.requestDelete(target))
        runCurrent()
        assertNull(h.writes.dialog.value)
        assertTrue(sent.isEmpty())
    }

    @Test
    fun `a delete opened on one server closes when another is selected, and sends nothing there`() = runTest {
        answer("acp_delete_agent_skill", sharedPlan)
        val a = conn()
        val h = Harness(this, a)
        h.health.answer(a, "0.50.1")
        runCurrent()
        assertTrue(h.writes.requestDelete(target))
        val shown = h.writes.dialog.first { it is SkillDeleteDialog.Confirm } as SkillDeleteDialog.Confirm
        assertEquals(1, preflights().size)

        // The same profile now points at an old server whose /health has not answered yet.
        val b = conn(url = "https://old")
        h.connections.value = b
        h.writes.dialog.first { it == null }
        assertEquals(CapabilityState.UNKNOWN, h.writes.state())

        // A late tap on the closed dialog sends nothing to either server.
        h.writes.confirm(shown)
        runCurrent()
        assertFalse(h.writes.requestDelete(target))
        h.health.answer(b, "0.45.0")
        runCurrent()
        assertFalse(h.writes.requestDelete(target))
        runCurrent()
        assertEquals(1, sent.size)
        assertTrue(realDeletes().isEmpty())
        assertTrue(sent.none { it.baseUrl == "https://old" })
    }

    @Test
    fun `a token-only change also closes the dialog`() = runTest {
        answer("acp_delete_agent_skill", sharedPlan)
        val a = conn()
        val h = Harness(this, a)
        h.health.answer(a, "0.50.1")
        runCurrent()
        h.writes.requestDelete(target)
        h.writes.dialog.first { it is SkillDeleteDialog.Confirm }
        h.connections.value = conn(token = "rotated")
        h.writes.dialog.first { it == null }
        assertTrue(realDeletes().isEmpty())
    }

    @Test
    fun `an unchanged target is deleted with the second preflight's ack`() = runTest {
        answer("acp_delete_agent_skill", sharedPlan, sharedPlan, sharedPlan.replace("\"deleted\":false", "\"deleted\":true"))
        answer("acp_list_agent_skills", listJson())
        val a = conn()
        val h = Harness(this, a)
        h.health.answer(a, "0.50.1")
        runCurrent()
        h.writes.requestDelete(target)
        val shown = h.writes.dialog.first { it is SkillDeleteDialog.Confirm } as SkillDeleteDialog.Confirm
        assertEquals(listOf(AgentType.CLINE), shown.plan.sharedWith)
        h.writes.confirm(shown)
        h.writes.dialog.first { it == null }
        assertEquals(
            listOf("acp_delete_agent_skill", "acp_delete_agent_skill", "acp_list_agent_skills", "acp_delete_agent_skill"),
            sent.map { it.path },
        )
        assertEquals("""{"agentType":"codex","scope":"global","skillId":"s","preflight":true}""", sent[0].body)
        assertEquals(sent[0].body, sent[1].body)
        assertEquals("""{"agentType":"codex","scope":"global","skillId":"s","preflight":false,"ack":"a1"}""", sent[3].body)
        assertTrue(AgentType.CODEX in h.changed)
    }

    @Test
    fun `a target swapped for a private one elsewhere is not deleted, and is put to the user again`() = runTest {
        // Preflight, then the shared link is replaced by a same-id private folder elsewhere:
        // the second preflight reaches nobody else, so the server would not check the old ack.
        val swapped = """{"deleted":false,"path":"/home/u/.codex/skills/s","kind":"folder","shared_with":[],"ack":null}"""
        answer("acp_delete_agent_skill", sharedPlan, swapped)
        answer("acp_list_agent_skills", listJson(path = "/home/u/.codex/skills/s"))
        val a = conn()
        val h = Harness(this, a)
        h.health.answer(a, "0.50.1")
        runCurrent()
        h.writes.requestDelete(target)
        val shown = h.writes.dialog.first { it is SkillDeleteDialog.Confirm } as SkillDeleteDialog.Confirm
        h.writes.confirm(shown)
        val again = h.writes.dialog.first { it is SkillDeleteDialog.Confirm && it.changed } as SkillDeleteDialog.Confirm
        // Counterfactual: without the second preflight the delete goes out with ack a1.
        assertTrue(realDeletes().isEmpty())
        assertTrue(again.changedElsewhere)
        assertEquals("/home/u/.codex/skills/s", again.plan.path)
        assertTrue(again.plan.sharedWith.isEmpty())
    }

    @Test
    fun `a row whose owner changed is not deleted`() = runTest {
        answer("acp_delete_agent_skill", sharedPlan)
        // Now Codeg's link to a custom skill, in the agent's global folder: not deletable here.
        answer("acp_list_agent_skills", listJson(owner = "custom"))
        val a = conn()
        val h = Harness(this, a)
        h.health.answer(a, "0.50.1")
        runCurrent()
        h.writes.requestDelete(target)
        val shown = h.writes.dialog.first { it is SkillDeleteDialog.Confirm } as SkillDeleteDialog.Confirm
        h.writes.confirm(shown)
        val failed = h.writes.dialog.first { it is SkillDeleteDialog.Failed } as SkillDeleteDialog.Failed
        assertTrue(failed.error is SkillChangedException)
        assertTrue(realDeletes().isEmpty())
    }

    @Test
    fun `the server refusing the ack re-asks with what it would delete now`() = runTest {
        val refused = """{"code":"invalid_input","message":"acknowledgement required",
            "i18n_params":{"code":"effects_changed","detail":"cline, kimi_code"}}"""
        val now = sharedPlan.replace("[\"cline\"]", "[\"cline\",\"kimi_code\"]").replace("a1", "a2")
        answers["acp_delete_agent_skill"] = mutableListOf(
            HttpStatusCode.OK to sharedPlan,
            HttpStatusCode.OK to sharedPlan,
            HttpStatusCode.BadRequest to refused,
            HttpStatusCode.OK to now,
        )
        answer("acp_list_agent_skills", listJson())
        val a = conn()
        val h = Harness(this, a)
        h.health.answer(a, "0.50.1")
        runCurrent()
        h.writes.requestDelete(target)
        val shown = h.writes.dialog.first { it is SkillDeleteDialog.Confirm } as SkillDeleteDialog.Confirm
        h.writes.confirm(shown)
        val again = h.writes.dialog.first { it is SkillDeleteDialog.Confirm && it.changed } as SkillDeleteDialog.Confirm
        assertFalse(again.changedElsewhere)
        assertEquals("a2", again.plan.ack)
    }

    @Test
    fun `create sends create true, and nothing once the version is no longer known`() = runTest {
        answer("acp_save_agent_skill", "null")
        val a = conn()
        val h = Harness(this, a)
        h.health.answer(a, "0.50.1")
        runCurrent()
        val snap = h.writes.beginCreate()!!
        h.writes.create(snap, AgentType.CODEX, "s", "global", "# s", "skill_directory")
        assertEquals(
            """{"agentType":"codex","scope":"global","skillId":"s","content":"# s","layout":"skill_directory","create":true}""",
            sent.single().body,
        )

        // The editor is open; then /health stops answering: nothing is saved.
        val open = h.writes.beginCreate()!!
        h.health.down = true
        h.refreshes.emit(Unit)
        h.caps.current.first { it.status is VersionStatus.Unknown }
        try {
            h.writes.create(open, AgentType.CODEX, "s", "global", "# other", "skill_directory")
            fail("sent while the version was unknown")
        } catch (e: FeatureUnavailableException) {
            assertEquals(CapabilityState.UNKNOWN, e.state)
        }
        assertEquals(1, sent.size)
    }

    @Test
    fun `an editor opened on one server never saves to another`() = runTest {
        answer("acp_save_agent_skill", "null")
        val a = conn()
        val h = Harness(this, a)
        h.health.answer(a, "0.50.1")
        runCurrent()
        val snap = h.writes.beginCreate()!!
        val b = conn(id = "p2", url = "https://b")
        h.connections.value = b
        h.health.answer(b, "0.50.1")
        h.caps.current.first { it.identity == b.identity && it.version != null }
        try {
            h.writes.create(snap, AgentType.CODEX, "s", "global", "# s", null)
            fail("saved across a server switch")
        } catch (_: ConnectionChangedException) {
        }
        assertTrue(sent.isEmpty())
    }

    @Test
    fun `after a reconnect a confirmed delete waits for a fresh version, and never preflights a rolled-back server`() = runTest {
        // Same address and token; between the first preflight and the confirmation the server
        // was rolled back to 0.45, where a preflight deletes for real.
        answer("acp_delete_agent_skill", sharedPlan)
        answer("acp_list_agent_skills", listJson())
        val a = conn()
        val h = Harness(this, a)
        h.health.answer(a, "0.50.1")
        runCurrent()
        assertTrue(h.writes.requestDelete(target))
        val shown = h.writes.dialog.first { it is SkillDeleteDialog.Confirm } as SkillDeleteDialog.Confirm
        assertEquals(1, preflights().size)

        // The socket reconnects (or the app comes back): /health is asked again and held open.
        val fresh = CompletableDeferred<String>()
        h.health.next.addLast(fresh)
        h.refreshes.emit(Unit)
        runCurrent()
        assertTrue(h.caps.current.value.reconfirming)
        // The last answer still shows, but nothing gated goes by it.
        assertEquals("0.50.1", h.caps.current.value.version.toString())
        assertEquals(CapabilityState.UNKNOWN, h.writes.state())
        assertNull(h.writes.beginCreate())
        assertFalse(h.writes.requestDelete(target))

        // Counterfactual: with the cached 0.50.1 still authorising, this sends the second
        // preflight to the 0.45 server, which deletes the skill.
        h.writes.confirm(shown)
        val failed = h.writes.dialog.first { it is SkillDeleteDialog.Failed } as SkillDeleteDialog.Failed
        assertTrue(failed.error is FeatureUnavailableException)
        assertEquals(1, preflights().size)
        assertTrue(realDeletes().isEmpty())

        fresh.complete("0.45.0")
        h.caps.current.first { !it.reconfirming && it.version.toString() == "0.45.0" }
        assertEquals(CapabilityState.UNSUPPORTED, h.writes.state())
        assertFalse(h.writes.requestDelete(target))
        runCurrent()
        assertEquals(1, preflights().size)
    }

    @Test
    fun `a dropped socket pauses gated writes until health answers again`() = runTest {
        val a = conn()
        val h = Harness(this, a)
        h.health.answer(a, "0.50.1")
        runCurrent()
        assertEquals(CapabilityState.SUPPORTED, h.writes.state())
        h.caps.recheck()
        // The answer for this identity is the same version: writes resume once it is in.
        h.caps.current.first { !it.reconfirming }
        assertEquals(CapabilityState.SUPPORTED, h.writes.state())
        assertEquals(2, h.health.asks)
    }

    @Test
    fun `an editor opened for one agent never saves to another the page selects later`() = runTest {
        answer("acp_read_agent_skill", """{"skill":{"id":"review","name":"review","scope":"global"},"content":"# A's review"}""")
        answer("acp_save_agent_skill", "null")
        val a = conn()
        val h = Harness(this, a)
        h.health.answer(a, "0.50.1")
        runCurrent()
        val review = AgentSkillItem(id = "review", name = "review", scope = "global", owner = "agent")
        val session = h.writes.openEditor(AgentType.CODEX, review)!!
        assertEquals("# A's review", h.writes.read(session))

        // The desktop disables Codex; the phone reconnects and the refresh selects Cline. The
        // open editor is still Codex's: saving now must not land on Cline's `review`.
        h.listed = listOf(AgentType.CLINE)
        try {
            h.writes.save(session, "review", "global", "# A's review, edited", "skill_directory")
            fail("saved for an agent that is gone")
        } catch (e: SkillAgentGoneException) {
            assertEquals(AgentType.CODEX, e.agent)
        }
        assertTrue(sent.none { it.path == "acp_save_agent_skill" })

        // Codex is back: the save goes to Codex, never to the agent the page shows.
        h.listed = listOf(AgentType.CLINE, AgentType.CODEX)
        h.writes.save(session, "review", "global", "# A's review, edited", "skill_directory")
        val save = sent.single { it.path == "acp_save_agent_skill" }
        assertEquals(
            """{"agentType":"codex","scope":"global","skillId":"review","content":"# A's review, edited","layout":"skill_directory"}""",
            save.body,
        )
        assertTrue(sent.all { "\"agentType\":\"cline\"" !in it.body })
    }

    @Test
    fun `an editor opened on one server neither reads nor saves on another`() = runTest {
        val a = conn()
        val h = Harness(this, a)
        h.health.answer(a, "0.50.1")
        runCurrent()
        val session = h.writes.openEditor(AgentType.CODEX, AgentSkillItem(id = "s", scope = "global", owner = "agent"))!!
        val b = conn(id = "p2", url = "https://b")
        h.connections.value = b
        h.caps.current.first { it.identity == b.identity }
        try {
            h.writes.save(session, "s", "global", "x", null)
            fail("saved across a server switch")
        } catch (_: ConnectionChangedException) {
        }
        try {
            h.writes.read(session)
            fail("read across a server switch")
        } catch (_: ConnectionChangedException) {
        }
        assertTrue(sent.isEmpty())
    }

    @Test
    fun `a drop's late answer never re-enables a delete once the reconnect has asked again`() = runTest {
        answer("acp_delete_agent_skill", sharedPlan)
        answer("acp_list_agent_skills", listJson())
        val a = conn()
        val h = Harness(this, a)
        h.health.answer(a, "0.50.1")
        runCurrent()
        h.writes.requestDelete(target)
        val shown = h.writes.dialog.first { it is SkillDeleteDialog.Confirm } as SkillDeleteDialog.Confirm

        val dropCheck = CompletableDeferred<String>()
        val reconnectCheck = CompletableDeferred<String>()
        h.health.next.addLast(dropCheck)
        h.health.next.addLast(reconnectCheck)
        h.refreshes.emit(Unit) // the socket drops
        runCurrent()
        h.refreshes.emit(Unit) // it reconnects — to a server rolled back to 0.45, same URL and token
        runCurrent()
        assertEquals(3, h.health.asks)
        dropCheck.complete("0.50.1") // the drop's check reached the server as it was
        runCurrent()
        assertTrue(h.caps.current.value.reconfirming)
        assertFalse(h.writes.requestDelete(target))
        h.writes.confirm(shown)
        h.writes.dialog.first { it is SkillDeleteDialog.Failed }
        assertEquals(1, preflights().size)

        reconnectCheck.complete("0.45.0")
        h.caps.current.first { !it.reconfirming }
        assertEquals(CapabilityState.UNSUPPORTED, h.writes.state())
        assertFalse(h.writes.requestDelete(target))
        runCurrent()
        assertEquals(1, preflights().size)
        assertTrue(realDeletes().isEmpty())
    }

    @Test
    fun `a link replaced by a same-id private skill is confirmed once more, then deleted`() = runTest {
        // The shared link (owner linked_elsewhere) is replaced by a private folder with the same
        // id (owner agent). The first confirm stops on the change; the second, answering the
        // plan and owner it was shown, deletes — it must not stop on the old owner forever.
        val swapped = """{"deleted":false,"path":"/home/u/.codex/skills/s","kind":"folder","shared_with":[],"ack":null}"""
        answer("acp_delete_agent_skill", sharedPlan.replace("\"folder\"", "\"link\""), swapped, swapped, swapped.replace("\"deleted\":false", "\"deleted\":true"))
        answer("acp_list_agent_skills", listJson(owner = "agent", path = "/home/u/.codex/skills/s"))
        val a = conn()
        val h = Harness(this, a)
        h.health.answer(a, "0.50.1")
        runCurrent()
        val link = SkillDeleteTarget(AgentType.CODEX, skill.copy(owner = "linked_elsewhere"))
        h.writes.requestDelete(link)
        val first = h.writes.dialog.first { it is SkillDeleteDialog.Confirm } as SkillDeleteDialog.Confirm
        h.writes.confirm(first)
        val again = h.writes.dialog.first { it is SkillDeleteDialog.Confirm && it.changedElsewhere } as SkillDeleteDialog.Confirm
        // The plan and the owner it is checked against move together.
        assertEquals("agent", again.target.skill.owner)
        assertEquals("/home/u/.codex/skills/s", again.plan.path)
        assertTrue(realDeletes().isEmpty())

        h.writes.confirm(again)
        h.writes.dialog.first { it == null }
        assertEquals(1, realDeletes().size)
        assertEquals("""{"agentType":"codex","scope":"global","skillId":"s","preflight":false}""", realDeletes().single().body)
    }
}
