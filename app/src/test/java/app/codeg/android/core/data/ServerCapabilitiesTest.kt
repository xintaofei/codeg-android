package app.codeg.android.core.data

import app.codeg.android.core.datastore.ServerProfile
import app.codeg.android.core.network.ApiError
import app.codeg.android.core.network.CodegClient
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import kotlin.coroutines.Continuation
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.coroutines.suspendCoroutine

/** Server version, three-state capabilities, and their binding to one connection (sync plan §3.1). */
@OptIn(ExperimentalCoroutinesApi::class)
class ServerCapabilitiesTest {

    // --- version parsing ------------------------------------------------------

    @Test
    fun `a version is its leading x_y_z`() {
        assertEquals(ServerVersion(0, 50, 1), ServerVersion.parse("0.50.1"))
        assertEquals(ServerVersion(0, 46, 0), ServerVersion.parse("v0.46.0"))
        assertEquals(ServerVersion(0, 50, 1), ServerVersion.parse(" 0.50.1-rc.2 "))
        assertEquals(ServerVersion(0, 49, 0), ServerVersion.parse("0.49.0+g1234 (dev)"))
        assertEquals(ServerVersion(1, 2, 3), ServerVersion.parse("1.2.3.4"))
        assertEquals(ServerVersion(0, 100, 20), ServerVersion.parse("0.100.20"))
    }

    @Test
    fun `no leading x_y_z is no version`() {
        assertNull(ServerVersion.parse(null))
        assertNull(ServerVersion.parse(""))
        assertNull(ServerVersion.parse("0.50"))
        assertNull(ServerVersion.parse("dev"))
        assertNull(ServerVersion.parse("release-0.50.1"))
        assertNull(ServerVersion.parse("99999999999.0.0"))
    }

    @Test
    fun `versions compare numerically, field by field`() {
        assertTrue(ServerVersion.of("0.50.1") > ServerVersion.of("0.50.0"))
        assertTrue(ServerVersion.of("0.100.0") > ServerVersion.of("0.99.9"))
        assertTrue(ServerVersion.of("1.0.0") > ServerVersion.of("0.999.999"))
        assertEquals(0, ServerVersion.of("0.46.0").compareTo(ServerVersion.parse("v0.46.0-beta")!!))
    }

    // --- three states ---------------------------------------------------------

    private val identity = ConnectionIdentity.of("p1", "https://a", "tok")

    private fun known(raw: String) =
        Capabilities(identity, VersionStatus.Known(ServerVersion.of(raw), raw))

    @Test
    fun `atLeast is unknown, not false, while the version is unknown`() {
        val checking = Capabilities(identity, VersionStatus.Checking)
        assertEquals(CapabilityState.UNKNOWN, checking.atLeast("0.46.0"))
        assertEquals(CapabilityState.UNKNOWN, Capabilities(identity, VersionStatus.Unknown("timeout")).atLeast("0.1.0"))
        assertEquals(CapabilityState.SUPPORTED, known("0.50.1").atLeast("0.50.1"))
        assertEquals(CapabilityState.UNSUPPORTED, known("0.50.0").atLeast("0.50.1"))
    }

    @Test
    fun `gated features pause while the version is unknown, the others do not`() {
        val unknown = Capabilities(identity, VersionStatus.Unknown("timeout"))
        for (f in ServerFeature.entries) {
            val expected = if (f.gated) CapabilityState.UNKNOWN else CapabilityState.SUPPORTED
            assertEquals(f.name, expected, unknown.state(f))
        }
    }

    @Test
    fun `each gated feature turns on at its version`() {
        val v049 = known("0.49.0")
        assertEquals(CapabilityState.SUPPORTED, v049.state(ServerFeature.CODEX_SUPPRESS_WARNING))
        assertEquals(CapabilityState.SUPPORTED, v049.state(ServerFeature.SKILL_CREATE_AND_SAFE_DELETE))
        assertEquals(CapabilityState.SUPPORTED, v049.state(ServerFeature.WORK_TASK_SELECTION_UNTOUCHED))
        assertEquals(CapabilityState.UNSUPPORTED, v049.state(ServerFeature.WORK_TASK_EXPECT_RUN_SEQ))
        assertEquals(CapabilityState.UNSUPPORTED, v049.state(ServerFeature.ANTIGRAVITY_PANEL))
        assertEquals(CapabilityState.UNSUPPORTED, known("0.50.0").state(ServerFeature.MODEL_PROVIDER_V2))
        val latest = known("0.50.1")
        for (f in ServerFeature.entries) assertEquals(f.name, CapabilityState.SUPPORTED, latest.state(f))
    }

    @Test
    fun `below the minimum every feature is unsupported`() {
        val old = known("0.45.0")
        assertTrue(old.isBelowMinimum)
        for (f in ServerFeature.entries) assertEquals(f.name, CapabilityState.UNSUPPORTED, old.state(f))
        assertFalse(known("0.46.0").isBelowMinimum)
        assertFalse(Capabilities(identity, VersionStatus.Checking).isBelowMinimum)
    }

    @Test
    fun `a route marked missing turns its feature off`() {
        val marked = known("0.50.1").copy(unsupportedRoutes = setOf("mcp_inventory"))
        assertEquals(CapabilityState.UNSUPPORTED, marked.state(ServerFeature.MCP_ENGINE))
        assertTrue(marked.isRouteUnsupported("mcp_inventory"))
        assertEquals(CapabilityState.SUPPORTED, marked.state(ServerFeature.ASK_SESSIONS))
    }

    // --- one connection at a time ----------------------------------------------

    private fun conn(id: String = "p1", url: String = "https://a", token: String = "tok") =
        ServerConnection(ServerProfile(id, "Server $id", url), token)

    /** `/health` answers held until the test releases them. Not cancellable on purpose, like
     *  a response already on the wire: a superseded request still "arrives". */
    private class FakeHealth {
        val pending = mutableListOf<Pair<ServerConnection, Continuation<String>>>()
        suspend fun fetch(c: ServerConnection): String = suspendCoroutine { pending += c to it }
        fun answer(index: Int, version: String) = pending.removeAt(index).second.resume(version)
        fun fail(index: Int, error: Throwable) = pending.removeAt(index).second.resumeWithException(error)
        fun answerLast(version: String) = answer(pending.lastIndex, version)
    }

    private class Harness(
        val connections: MutableStateFlow<ServerConnection?>,
        val refreshes: MutableSharedFlow<Unit>,
        val health: FakeHealth,
        val caps: ServerCapabilities,
    )

    private fun TestScope.harness(initial: ServerConnection?): Harness {
        val connections = MutableStateFlow(initial)
        val refreshes = MutableSharedFlow<Unit>(extraBufferCapacity = 8)
        val health = FakeHealth()
        val caps = ServerCapabilities(backgroundScope, connections, refreshes, health::fetch)
        runCurrent()
        return Harness(connections, refreshes, health, caps)
    }

    @Test
    fun `selecting a server checks it, then knows its version`() = runTest {
        val h = harness(conn())
        assertEquals(VersionStatus.Checking, h.caps.current.value.status)
        assertEquals(CapabilityState.UNKNOWN, h.caps.state(ServerFeature.SKILL_CREATE_AND_SAFE_DELETE))
        h.health.answerLast("0.50.1")
        runCurrent()
        assertEquals(ServerVersion.of("0.50.1"), h.caps.current.value.version)
        assertEquals(CapabilityState.SUPPORTED, h.caps.state(ServerFeature.SKILL_CREATE_AND_SAFE_DELETE))
        assertEquals(conn().identity, h.caps.current.value.identity)
    }

    @Test
    fun `no server is no version`() = runTest {
        val h = harness(null)
        assertEquals(VersionStatus.NoServer, h.caps.current.value.status)
        assertNull(h.caps.snapshot())
        assertTrue(h.health.pending.isEmpty())
    }

    @Test
    fun `a new address under the same profile is unknown at once`() = runTest {
        val h = harness(conn())
        h.health.answerLast("0.50.1")
        runCurrent()
        h.connections.value = conn(url = "https://old-box")
        runCurrent()
        // Not the 0.50.1 of the address it used to have, while /health is still out.
        assertEquals(VersionStatus.Checking, h.caps.current.value.status)
        assertEquals(CapabilityState.UNKNOWN, h.caps.state(ServerFeature.SKILL_CREATE_AND_SAFE_DELETE))
        h.health.answerLast("0.45.0")
        runCurrent()
        assertTrue(h.caps.current.value.isBelowMinimum)
        assertEquals(CapabilityState.UNSUPPORTED, h.caps.state(ServerFeature.SKILL_CREATE_AND_SAFE_DELETE))
    }

    @Test
    fun `a new token alone is a new connection`() = runTest {
        val h = harness(conn())
        h.health.answerLast("0.50.1")
        runCurrent()
        h.connections.value = conn(token = "other")
        runCurrent()
        assertEquals(VersionStatus.Checking, h.caps.current.value.status)
        // Renaming the profile is not.
        h.health.answerLast("0.50.1")
        runCurrent()
        h.connections.value = ServerConnection(ServerProfile("p1", "Renamed", "https://a/"), "other")
        runCurrent()
        assertEquals(ServerVersion.of("0.50.1"), h.caps.current.value.version)
        assertTrue(h.health.pending.isEmpty())
    }

    @Test
    fun `a health answer for the previous connection is dropped`() = runTest {
        val h = harness(conn(url = "https://first"))
        h.connections.value = conn(url = "https://second")
        runCurrent()
        // The first server's answer arrives after the switch.
        h.health.answer(0, "0.50.1")
        runCurrent()
        assertEquals(VersionStatus.Checking, h.caps.current.value.status)
        assertEquals(CapabilityState.UNKNOWN, h.caps.state(ServerFeature.SKILL_CREATE_AND_SAFE_DELETE))
        h.health.answerLast("0.45.0")
        runCurrent()
        assertEquals(ServerVersion.of("0.45.0"), h.caps.current.value.version)
    }

    @Test
    fun `switching away and back drops the first request's answer too`() = runTest {
        val h = harness(conn(url = "https://a"))
        h.connections.value = conn(url = "https://b")
        runCurrent()
        h.connections.value = conn(url = "https://a")
        runCurrent()
        // Same identity as the first request, but that request was superseded.
        h.health.answer(0, "0.45.0")
        runCurrent()
        assertEquals(VersionStatus.Checking, h.caps.current.value.status)
        h.health.answerLast("0.50.1")
        runCurrent()
        assertEquals(ServerVersion.of("0.50.1"), h.caps.current.value.version)
    }

    @Test
    fun `a failed health is an unknown version with its reason, and retry asks again`() = runTest {
        val h = harness(conn())
        h.health.fail(0, ApiError.Transport("connection refused"))
        runCurrent()
        assertEquals(VersionStatus.Unknown("connection refused"), h.caps.current.value.status)
        assertEquals(CapabilityState.UNKNOWN, h.caps.state(ServerFeature.WORK_TASKS))
        // Ungated actions stay available.
        assertEquals(CapabilityState.SUPPORTED, h.caps.state(ServerFeature.PROVIDER_BINDING_FIELDS))
        h.caps.retry()
        assertEquals(VersionStatus.Checking, h.caps.current.value.status)
        runCurrent()
        h.health.answerLast("0.48.0")
        runCurrent()
        assertEquals(ServerVersion.of("0.48.0"), h.caps.current.value.version)
    }

    @Test
    fun `an unparseable version is unknown`() = runTest {
        val h = harness(conn())
        h.health.answerLast("dev")
        runCurrent()
        assertTrue(h.caps.current.value.status is VersionStatus.Unknown)
        assertEquals(CapabilityState.UNKNOWN, h.caps.atLeast("0.46.0"))
    }

    @Test
    fun `a re-check asks again, shows what is known, and pauses gated features meanwhile`() = runTest {
        val h = harness(conn())
        h.health.answerLast("0.49.0")
        runCurrent()
        h.refreshes.emit(Unit)
        runCurrent()
        assertEquals(1, h.health.pending.size)
        assertEquals(ServerVersion.of("0.49.0"), h.caps.current.value.version)
        assertEquals(CapabilityState.UNKNOWN, h.caps.state(ServerFeature.SKILL_CREATE_AND_SAFE_DELETE))
        h.health.answerLast("0.50.1")
        runCurrent()
        assertEquals(ServerVersion.of("0.50.1"), h.caps.current.value.version)
        assertEquals(CapabilityState.SUPPORTED, h.caps.state(ServerFeature.SKILL_CREATE_AND_SAFE_DELETE))
    }

    @Test
    fun `every re-check supersedes the one still out, whose late answer is dropped`() = runTest {
        // A drop starts a check that reaches the server as it was (0.50.1); then, behind the
        // same address and token, a rolled-back server comes back and the reconnect checks again.
        val h = harness(conn())
        h.health.answerLast("0.50.1")
        runCurrent()
        h.refreshes.emit(Unit) // drop
        runCurrent()
        h.refreshes.emit(Unit) // reconnect
        runCurrent()
        // Counterfactual: a reconnect that skips /health while the drop's check is out lets
        // that check's 0.50.1 answer re-enable gated writes.
        assertEquals(2, h.health.pending.size)
        h.health.answer(0, "0.50.1")
        runCurrent()
        assertTrue(h.caps.current.value.reconfirming)
        assertEquals(CapabilityState.UNKNOWN, h.caps.state(ServerFeature.SKILL_CREATE_AND_SAFE_DELETE))
        h.health.answerLast("0.45.0")
        runCurrent()
        assertFalse(h.caps.current.value.reconfirming)
        assertEquals(CapabilityState.UNSUPPORTED, h.caps.state(ServerFeature.SKILL_CREATE_AND_SAFE_DELETE))
        // A third trigger (foreground) also asks afresh.
        h.refreshes.emit(Unit)
        runCurrent()
        assertEquals(1, h.health.pending.size)
    }

    // --- 501 marks --------------------------------------------------------------

    private val codeg501 = CodegClient.errorFor(501, "Not Implemented", """{"code":"not_implemented","message":"x"}""")

    @Test
    fun `only codeg's 501 marks a route missing`() = runTest {
        val h = harness(conn())
        h.health.answerLast("0.50.1")
        runCurrent()
        assertFalse(h.caps.markUnsupported("mcp_inventory", CodegClient.errorFor(501, "Not Implemented", "<html/>")))
        assertFalse(h.caps.markUnsupported("mcp_inventory", CodegClient.errorFor(500, "x", """{"code":"not_implemented","message":"x"}""")))
        assertFalse(h.caps.markUnsupported("mcp_inventory", ApiError.Transport("timeout")))
        assertEquals(CapabilityState.SUPPORTED, h.caps.state(ServerFeature.MCP_ENGINE))
        assertTrue(h.caps.markUnsupported("mcp_inventory", codeg501))
        assertEquals(CapabilityState.UNSUPPORTED, h.caps.state(ServerFeature.MCP_ENGINE))
    }

    @Test
    fun `marks last for the version and connection they were made on`() = runTest {
        val h = harness(conn())
        h.health.answerLast("0.50.1")
        runCurrent()
        h.caps.markUnsupported("mcp_inventory", codeg501)
        // Same version again: still missing.
        h.caps.refresh()
        runCurrent()
        h.health.answerLast("0.50.1")
        runCurrent()
        assertTrue(h.caps.current.value.isRouteUnsupported("mcp_inventory"))
        // The server was upgraded: ask again.
        h.caps.refresh()
        runCurrent()
        h.health.answerLast("0.51.0")
        runCurrent()
        assertFalse(h.caps.current.value.isRouteUnsupported("mcp_inventory"))
        // Another connection starts clean.
        h.caps.markUnsupported("mcp_inventory", codeg501)
        h.connections.value = conn(id = "p2")
        runCurrent()
        assertFalse(h.caps.current.value.isRouteUnsupported("mcp_inventory"))
    }

    @Test
    fun `a 501 from a request on the previous connection marks nothing`() = runTest {
        val h = harness(conn())
        h.health.answerLast("0.50.1")
        runCurrent()
        val before = h.caps.snapshot()!!
        h.connections.value = conn(id = "p2")
        runCurrent()
        assertFalse(h.caps.markUnsupported("mcp_inventory", codeg501, before))
        assertFalse(h.caps.current.value.isRouteUnsupported("mcp_inventory"))
    }

    // --- gated writes -------------------------------------------------------------

    @Test
    fun `a gated write started on one connection is not sent on another`() = runTest {
        val h = harness(conn())
        h.health.answerLast("0.50.1")
        runCurrent()
        val snapshot = h.caps.snapshot()!!
        h.connections.value = conn(url = "https://old-box")
        runCurrent()
        var sent = false
        try {
            h.caps.gatedWrite(ServerFeature.SKILL_CREATE_AND_SAFE_DELETE, snapshot) { sent = true }
            fail("expected the write to be abandoned")
        } catch (_: ConnectionChangedException) {
        }
        assertFalse(sent)
        assertFalse(h.caps.isCurrent(snapshot))
    }

    @Test
    fun `a gated write waits out an unknown version and refuses an old server`() = runTest {
        val h = harness(conn())
        val snapshot = h.caps.snapshot()!!
        var sent = 0
        try {
            h.caps.gatedWrite(ServerFeature.SKILL_CREATE_AND_SAFE_DELETE, snapshot) { sent++ }
            fail("expected a refusal while the version is unknown")
        } catch (e: FeatureUnavailableException) {
            assertEquals(CapabilityState.UNKNOWN, e.state)
        }
        h.health.answerLast("0.45.0")
        runCurrent()
        try {
            h.caps.gatedWrite(ServerFeature.SKILL_CREATE_AND_SAFE_DELETE, h.caps.snapshot()!!) { sent++ }
            fail("expected a refusal below the minimum")
        } catch (e: FeatureUnavailableException) {
            assertEquals(CapabilityState.UNSUPPORTED, e.state)
        }
        assertEquals(0, sent)
    }

    @Test
    fun `a gated write on a supported server is sent`() = runTest {
        val h = harness(conn())
        h.health.answerLast("0.46.0")
        runCurrent()
        assertEquals("ok", h.caps.gatedWrite(ServerFeature.SKILL_CREATE_AND_SAFE_DELETE, h.caps.snapshot()!!) { "ok" })
    }

    // --- confirmations bound to a connection --------------------------------------

    @Test
    fun `an open confirmation closes when the connection changes`() = runTest {
        val h = harness(conn())
        h.health.answerLast("0.50.1")
        runCurrent()
        val slot = IdentityBoundSlot<String>(backgroundScope, h.caps)
        assertTrue(slot.open("delete foo"))
        runCurrent()
        assertEquals("delete foo", slot.value.value)
        // A refresh of the same connection keeps it open.
        h.caps.refresh()
        runCurrent()
        h.health.answerLast("0.50.1")
        runCurrent()
        assertEquals("delete foo", slot.value.value)
        assertTrue(slot.snapshot() != null)
        // Only the token changes: closed, before /health has even answered.
        h.connections.value = conn(token = "rotated")
        runCurrent()
        assertNull(slot.value.value)
        assertNull(slot.snapshot())
    }

    @Test
    fun `nothing opens with no server selected`() = runTest {
        val h = harness(null)
        val slot = IdentityBoundSlot<String>(backgroundScope, h.caps)
        assertFalse(slot.open("x"))
        runCurrent()
        assertNull(slot.value.value)
    }

    @Test
    fun `every connection change and every newly confirmed version is a new session`() = runTest {
        val h = harness(conn())
        val checkingA = h.caps.current.value.session
        h.health.answerLast("0.50.1")
        runCurrent()
        val confirmedA = h.caps.current.value.session
        assertTrue(confirmedA > checkingA)
        // A re-check confirming the same version is the same session.
        h.caps.recheck()
        runCurrent()
        assertEquals(confirmedA, h.caps.current.value.session)
        h.health.answerLast("0.50.1")
        runCurrent()
        assertEquals(confirmedA, h.caps.current.value.session)
        // A → B → A: never the first A's number again.
        h.connections.value = conn(id = "p2")
        runCurrent()
        h.connections.value = conn()
        runCurrent()
        h.health.answerLast("0.50.1")
        runCurrent()
        assertTrue(h.caps.current.value.session > confirmedA + 1)
        // A same-address upgrade is a new session too.
        val before = h.caps.current.value.session
        h.caps.recheck()
        runCurrent()
        h.health.answerLast("0.51.0")
        runCurrent()
        assertTrue(h.caps.current.value.session > before)
    }

    @Test
    fun `losing a confirmed version is a new session, and so is confirming one after it`() = runTest {
        val h = harness(conn())
        h.health.answerLast("0.50.1")
        runCurrent()
        val confirmed = h.caps.current.value.session
        // The re-check fails: whatever is behind the address now is not known to be that server.
        h.caps.recheck()
        runCurrent()
        h.health.fail(h.health.pending.lastIndex, ApiError.Transport("refused"))
        runCurrent()
        assertTrue(h.caps.current.value.status is VersionStatus.Unknown)
        val lost = h.caps.current.value.session
        // Counterfactual: keeping the stamp leaves the old server's rows actionable.
        assertTrue(lost > confirmed)
        // Failing again changes nothing more; confirming any version — even the same — is new.
        h.caps.retry()
        runCurrent()
        h.health.fail(h.health.pending.lastIndex, ApiError.Transport("refused"))
        runCurrent()
        assertEquals(lost, h.caps.current.value.session)
        h.caps.retry()
        runCurrent()
        h.health.answerLast("0.50.1")
        runCurrent()
        assertTrue(h.caps.current.value.session > lost)
    }
}
