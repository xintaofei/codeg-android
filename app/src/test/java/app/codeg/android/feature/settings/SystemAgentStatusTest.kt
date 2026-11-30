package app.codeg.android.feature.settings

import app.codeg.android.core.data.ServerConnection
import app.codeg.android.core.data.VersionStatus
import app.codeg.android.core.model.AcpAgentInfo
import app.codeg.android.core.model.AgentType
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A `system` agent's install status and upgrade (B7): found or not by the preflight's
 * `system_cli` check; the upgrade's output streamed from `app://agent-install` for its own task
 * only; its version (or failure) shown; bound to the server session it ran on.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SystemAgentStatusTest {

    private val server = PanelServer()
    private val events = MutableSharedFlow<JsonElement>(extraBufferCapacity = 16)

    private val agy = AcpAgentInfo(agentType = AgentType.ANTIGRAVITY, installedVersion = "1.5.20", distributionType = "system", supportsSelfUpdate = true)

    private fun preflight(pass: Boolean) =
        """{"agent_type":"antigravity","passed":$pass,"checks":[{"check_id":"system_cli","label":"agy","status":"${if (pass) "pass" else "fail"}","message":"m",
            "fixes":${if (pass) "[]" else """[{"label":"Install guide","kind":"open_url","payload":"https://antigravity.google/download"}]"""}}]}"""

    private inner class Harness(scope: TestScope, val conn: ServerConnection = panelConn()) {
        val caps = PanelCaps(scope, conn)
        var upgraded = 0
        val status = SystemAgentStatus(scope.backgroundScope, caps.caps, server::clientFor, events, onUpgraded = { upgraded++ }, newTaskId = { "t-1" })
    }

    private suspend fun Harness.ready() {
        caps.health.answer(conn, "0.50.1")
        caps.caps.current.first { it.status is VersionStatus.Known }
        status.state.first { it.session == caps.caps.current.value.session }
    }

    private fun event(task: String, kind: String, payload: String) =
        Json.parseToJsonElement("""{"task_id":"$task","kind":"$kind","payload":"$payload"}""")

    @Test
    fun `the preflight says whether the server finds the CLI`() = runTest {
        server.answer("acp_preflight", preflight(false))
        val h = Harness(this)
        h.ready()
        h.status.open(agy)
        val st = h.status.state.first { it.systemCli != null }
        assertFalse(st.systemCli!!.passed)
        assertEquals("https://antigravity.google/download", st.systemCli!!.fixes.single().payload)
        assertEquals("""{"agentType":"antigravity"}""", server.sentTo("acp_preflight").single().body)
    }

    @Test
    fun `an upgrade streams its own task's lines and ends with the version`() = runTest {
        server.answer("acp_preflight", preflight(true))
        server.answer("acp_update_system_agent", "\"1.5.21\"")
        val gate = CompletableDeferred<Unit>()
        server.gates["acp_update_system_agent"] = gate
        val h = Harness(this)
        h.ready()
        h.status.open(agy)
        h.status.upgrade(agy)
        runCurrent()
        events.emit(event("t-1", "started", ""))
        events.emit(event("t-1", "log", "$ agy update"))
        events.emit(event("other", "log", "someone else's install"))
        events.emit(event("t-1", "log", "downloading 1.5.21"))
        val running = h.status.state.first { (it.upgrade as? SystemUpgrade.Running)?.log?.size == 2 }
        assertEquals(listOf("$ agy update", "downloading 1.5.21"), running.upgrade!!.log)
        gate.complete(Unit)
        val done = h.status.state.first { it.upgrade is SystemUpgrade.Done }.upgrade as SystemUpgrade.Done
        assertEquals("1.5.21", done.version)
        assertEquals("1.5.20", done.previous)
        assertFalse(done.alreadyLatest)
        assertEquals("""{"agentType":"antigravity","taskId":"t-1"}""", server.sentTo("acp_update_system_agent").single().body)
        h.status.state.first { h.upgraded == 1 }
    }

    @Test
    fun `the same version after is already up to date, a failure is shown`() = runTest {
        server.answer("acp_preflight", preflight(true))
        server.answer("acp_update_system_agent", "\"1.5.20\"", null)
        val h = Harness(this)
        h.ready()
        h.status.open(agy)
        h.status.upgrade(agy)
        val done = h.status.state.first { it.upgrade is SystemUpgrade.Done }.upgrade as SystemUpgrade.Done
        assertTrue(done.alreadyLatest)
        h.status.upgrade(agy)
        val failed = h.status.state.first { it.upgrade is SystemUpgrade.Failed }.upgrade as SystemUpgrade.Failed
        assertTrue(failed.text().isNotBlank())
    }

    @Test
    fun `another server selected drops the upgrade's answer`() = runTest {
        server.answer("acp_preflight", preflight(true))
        server.answer("acp_preflight", preflight(true), baseUrl = "https://b")
        server.answer("acp_update_system_agent", "\"1.5.21\"")
        val gate = CompletableDeferred<Unit>()
        server.gates["acp_update_system_agent"] = gate
        val h = Harness(this)
        h.ready()
        h.status.open(agy)
        h.status.upgrade(agy)
        runCurrent()
        h.caps.connections.value = panelConn(url = "https://b")
        h.status.state.first { it.upgrade == null }
        gate.complete(Unit)
        repeat(30) { runCurrent(); Thread.sleep(5) }
        assertNull(h.status.state.value.upgrade)
        assertEquals(0, h.upgraded)
    }
}
