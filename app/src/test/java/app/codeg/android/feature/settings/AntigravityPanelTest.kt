package app.codeg.android.feature.settings

import app.codeg.android.core.data.Capabilities
import app.codeg.android.core.data.FeatureUnavailableException
import app.codeg.android.core.data.ServerFeature
import app.codeg.android.core.data.ServerVersion
import app.codeg.android.core.data.VersionStatus
import app.codeg.android.core.model.AntigravityPermissionMode
import app.codeg.android.core.model.ProviderProtocol
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The Antigravity panel's gates (§2.1: the panel from 0.50.0, the binding and levels from
 * 0.50.1 with the endpoints shape) and its save (§3.6): the row re-read before writing, only
 * what changed here written over it, the binding as it is now unless changed here — and asked
 * about when it changed elsewhere too — bound to the server session it was loaded under.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AntigravityPanelTest {

    private val server = PanelServer()

    private fun row(env: Map<String, String> = emptyMap(), providerId: Int? = null, protocol: String? = null, model: String? = null): String {
        val e = JsonObject(env.mapValues { JsonPrimitive(it.value) })
        fun s(v: String?) = v?.let { JsonPrimitive(it).toString() } ?: "null"
        return """[{"agent_type":"antigravity","enabled":true,"distribution_type":"system","env":$e,
            "model_provider_id":${providerId ?: "null"},"model_provider_protocol":${s(protocol)},"model_provider_model":${s(model)}}]"""
    }

    private fun provider(id: Int, vararg endpoints: Pair<String, String>, models: List<String> = listOf("m1")) =
        """{"id":$id,"name":"P$id","api_key_masked":"sk-…","endpoints":[${endpoints.joinToString(",") { """{"protocol":"${it.first}","baseUrl":"${it.second}"}""" }}],
            "models":[${models.joinToString(",") { """{"id":"$it"}""" }}],"preset_id":null,"bound_agents":[]}"""

    private val both = provider(7, "openai_chat" to "https://gw/v1", "gemini" to "https://gw/gemini")
    private val chatOnly = provider(9, "openai_chat" to "https://other/v1")

    private inner class Harness(scope: TestScope, val conn: app.codeg.android.core.data.ServerConnection = panelConn()) {
        val caps = PanelCaps(scope, conn)
        val saved = mutableListOf<Unit>()
        val panel = AntigravityPanel(scope.backgroundScope, caps.caps, server::clientFor, onSaved = { saved += Unit })
    }

    private suspend fun Harness.openAt(version: String) {
        caps.health.answer(conn, version)
        caps.caps.current.first { it.status is VersionStatus.Known }
        panel.open()
        panel.state.first { it.row != null && !it.loading }
    }

    private fun lastEnvWrite(): JsonObject = Json.parseToJsonElement(server.sentTo("acp_update_agent_env").last().body).jsonObject

    private fun JsonObject.env(): Map<String, String> = this["env"]!!.jsonObject.mapValues { it.value.jsonPrimitive.content }

    // region Gates

    private fun known(v: String, reconfirming: Boolean = false) =
        Capabilities(null, VersionStatus.Known(ServerVersion.of(v), v), reconfirming = reconfirming)

    @Test
    fun `the panel shows from 0_50_0, stays through a re-check, and is the desktop's below`() {
        assertFalse(known("0.49.9").shownAtLeast(ServerFeature.ANTIGRAVITY_PANEL))
        assertTrue(known("0.50.0").shownAtLeast(ServerFeature.ANTIGRAVITY_PANEL))
        assertTrue(known("0.50.0", reconfirming = true).shownAtLeast(ServerFeature.ANTIGRAVITY_PANEL))
        assertFalse(Capabilities(null, VersionStatus.Checking).shownAtLeast(ServerFeature.ANTIGRAVITY_PANEL))
        assertFalse(Capabilities(null, VersionStatus.Unknown("down")).shownAtLeast(ServerFeature.ANTIGRAVITY_PANEL))
        // The binding and levels: 0.50.1 only.
        assertFalse(known("0.50.0").shownAtLeast(ServerFeature.ANTIGRAVITY_PROVIDER_BINDING))
        assertTrue(known("0.50.1").shownAtLeast(ServerFeature.ANTIGRAVITY_PROVIDER_BINDING))
        // Below the minimum nothing shows, whatever its threshold.
        assertFalse(known("0.45.0").shownAtLeast(ServerFeature.DEEPSEEK_ROUTES))
    }

    @Test
    fun `the binding is editable on 0_50_1 with providers in the endpoints shape only`() = runTest {
        server.answer("acp_list_agents", row())
        server.answer("list_model_providers", "[$both]")
        val h = Harness(this)
        h.openAt("0.50.1")
        assertTrue(h.panel.state.value.bindingEditable)

        val old = Harness(this, panelConn(url = "https://b"))
        server.answer("acp_list_agents", row(), baseUrl = "https://b")
        server.answer("list_model_providers", "[$both]", baseUrl = "https://b")
        old.openAt("0.50.0")
        // Counterfactual: a 0.50.0 server listing V2 rows (it cannot) still gets no binding editor.
        assertFalse(old.panel.state.value.bindingEditable)

        val v1 = Harness(this, panelConn(url = "https://c"))
        server.answer("acp_list_agents", row(), baseUrl = "https://c")
        server.answer("list_model_providers", """[{"id":1,"name":"x","api_key_masked":"","api_url":"https://x","agent_type":"claude_code","model":null}]""", baseUrl = "https://c")
        v1.openAt("0.50.1")
        assertFalse(v1.panel.state.value.bindingEditable)
    }

    @Test
    fun `the format is a choice only when the provider serves both, OpenAI Chat first`() = runTest {
        server.answer("acp_list_agents", row())
        server.answer("list_model_providers", "[$both,$chatOnly]")
        val h = Harness(this)
        h.openAt("0.50.1")
        h.panel.edit { it.copy(bound = true, providerId = 7) }
        var st = h.panel.state.value
        assertEquals(listOf(ProviderProtocol.OpenAiChat, ProviderProtocol.Gemini), st.protocols)
        assertEquals(ProviderProtocol.OpenAiChat, st.protocol)
        h.panel.edit { it.copy(protocolChoice = "gemini") }
        assertEquals("https://gw/gemini", h.panel.state.value.providerUrl)
        h.panel.edit { it.copy(providerId = 9) }
        st = h.panel.state.value
        assertEquals(listOf(ProviderProtocol.OpenAiChat), st.protocols)
        // The stored Gemini choice gives way to what this provider serves.
        assertEquals(ProviderProtocol.OpenAiChat, st.protocol)
    }

    @Test
    fun `a stored format the provider no longer serves is shown as the one it would talk, and saved so`() = runTest {
        // Stored Gemini; the provider now serves OpenAI Chat only.
        server.answer("acp_list_agents", row(providerId = 9, protocol = "gemini", model = """{"models":[]}"""))
        server.answer("list_model_providers", "[$chatOnly]")
        server.answer("acp_update_agent_env", "0")
        val h = Harness(this)
        h.openAt("0.50.1")
        val st = h.panel.state.value
        assertTrue(st.staleFormat)
        assertTrue(st.canSave)
        h.panel.save()
        h.panel.state.first { it.saved }
        val body = lastEnvWrite()
        assertEquals("openai_chat", body["modelProviderProtocol"]!!.jsonPrimitive.content)
        assertEquals("""{"models":[]}""", body["modelProviderModel"]!!.jsonPrimitive.content)
    }

    // endregion

    // region Save

    @Test
    fun `a switch saved here is written over the row re-read before, with its binding as it is now`() = runTest {
        val opened = row(mapOf("AGY_AUTH_METHOD" to "oauth-personal"))
        // Meanwhile the desktop bound a provider in Gemini and switched the sandbox on.
        val latest = row(
            mapOf("AGY_AUTH_METHOD" to "oauth-personal", "AGY_SANDBOX" to "1", "AGY_LLM_GATEWAY_URL" to "https://gw/gemini", "AGY_LLM_GATEWAY_API_KEY" to "pk"),
            providerId = 7, protocol = "gemini", model = """{"default":"m1"}""",
        )
        server.answer("acp_list_agents", opened, latest, latest)
        server.answer("list_model_providers", "[$both]")
        server.answer("acp_update_agent_env", "0")
        val h = Harness(this)
        h.openAt("0.50.1")
        h.panel.editValues { it.copy(permissionMode = AntigravityPermissionMode.TURBO) }
        h.panel.save()
        h.panel.state.first { it.saved }
        val body = lastEnvWrite()
        assertEquals(
            mapOf(
                "AGY_AUTH_METHOD" to "oauth-personal", "AGY_SANDBOX" to "1", "AGY_DANGEROUSLY_SKIP_PERMISSIONS" to "1",
                "AGY_LLM_GATEWAY_URL" to "https://gw/gemini", "AGY_LLM_GATEWAY_API_KEY" to "pk",
            ),
            body.env(),
        )
        // Counterfactual: the binding of the row as the phone opened it would unbind the agent.
        assertEquals(JsonPrimitive(7), body["modelProviderId"])
        assertEquals("gemini", body["modelProviderProtocol"]!!.jsonPrimitive.content)
        assertEquals("""{"default":"m1"}""", body["modelProviderModel"]!!.jsonPrimitive.content)
        assertEquals(1, h.saved.size)
    }

    @Test
    fun `binding a provider here writes its binding, drops gateway copies and leaves Google as stored`() = runTest {
        val env = mapOf(
            "AGY_AUTH_METHOD" to "gemini-api-key", "GEMINI_API_KEY" to "g", "AGY_ACP_DEFAULT_MODEL" to "m1",
            "AGY_LLM_GATEWAY_URL" to "https://hand/v1", "AGY_LLM_GATEWAY_API_KEY" to "hand-key",
        )
        server.answer("acp_list_agents", row(env))
        server.answer("list_model_providers", "[$both]")
        server.answer("acp_update_agent_env", "0")
        val h = Harness(this)
        h.openAt("0.50.1")
        h.panel.edit { it.copy(bound = true, providerId = 7) }
        h.panel.save()
        h.panel.state.first { it.saved }
        val body = lastEnvWrite()
        assertEquals(mapOf("AGY_AUTH_METHOD" to "gemini-api-key", "GEMINI_API_KEY" to "g", "AGY_ACP_DEFAULT_MODEL" to "m1"), body.env())
        assertEquals(JsonPrimitive(7), body["modelProviderId"])
        assertEquals("openai_chat", body["modelProviderProtocol"]!!.jsonPrimitive.content)
        assertEquals("""{"default":"m1","models":[{"id":"m1"}]}""", body["modelProviderModel"]!!.jsonPrimitive.content)
    }

    @Test
    fun `unbinding clears the gateway keys and sends no binding`() = runTest {
        val env = mapOf("AGY_LLM_GATEWAY_URL" to "https://gw/v1", "AGY_LLM_GATEWAY_API_KEY" to "pk", "AGY_AUTH_METHOD" to "oauth-personal")
        server.answer("acp_list_agents", row(env, providerId = 7, protocol = "openai_chat", model = """{"models":[]}"""))
        server.answer("list_model_providers", "[$both]")
        server.answer("acp_update_agent_env", "0")
        val h = Harness(this)
        h.openAt("0.50.1")
        h.panel.edit { it.copy(bound = false) }
        h.panel.save()
        h.panel.state.first { it.saved }
        val body = lastEnvWrite()
        assertEquals(mapOf("AGY_AUTH_METHOD" to "oauth-personal"), body.env())
        assertNull(body["modelProviderId"])
        assertNull(body["modelProviderProtocol"])
    }

    @Test
    fun `a binding changed here and elsewhere is asked about, and nothing is written until then`() = runTest {
        server.answer("acp_list_agents", row(), row(providerId = 9, protocol = "openai_chat"))
        server.answer("list_model_providers", "[$both,$chatOnly]")
        server.answer("acp_update_agent_env", "0")
        val h = Harness(this)
        h.openAt("0.50.1")
        h.panel.edit { it.copy(bound = true, providerId = 7) }
        h.panel.save()
        h.panel.state.first { it.bindingConflict }
        assertTrue(server.sentTo("acp_update_agent_env").isEmpty())
        h.panel.overwriteConflicts()
        h.panel.state.first { it.saved }
        assertEquals(JsonPrimitive(7), lastEnvWrite()["modelProviderId"])
    }

    @Test
    fun `nothing is written while the version is being re-checked`() = runTest {
        server.answer("acp_list_agents", row())
        server.answer("list_model_providers", "[]")
        server.answer("acp_update_agent_env", "0")
        val h = Harness(this)
        h.openAt("0.50.1")
        h.panel.editValues { it.copy(sandbox = true) }
        // A drop: the same address may now be a rolled-back server; /health has not answered.
        h.caps.health.versions.clear()
        h.caps.rechecks.emit(Unit)
        h.caps.caps.current.first { it.reconfirming }
        h.panel.save()
        val failed = h.panel.state.first { it.saveError != null }
        assertTrue(failed.saveError is FeatureUnavailableException)
        assertTrue(server.sentTo("acp_update_agent_env").isEmpty())
    }

    @Test
    fun `a save started on one server sends nothing once another is selected`() = runTest {
        server.answer("acp_list_agents", row())
        server.answer("list_model_providers", "[]")
        server.answer("acp_update_agent_env", "0")
        val h = Harness(this)
        h.openAt("0.50.1")
        h.panel.editValues { it.copy(sandbox = true) }
        val gate = CompletableDeferred<Unit>()
        server.gates["acp_list_agents"] = gate
        h.panel.save()
        runCurrent()
        // The re-read is out; the user switches to another server.
        h.caps.connections.value = panelConn(url = "https://b")
        h.panel.state.first { it.row == null }
        gate.complete(Unit)
        // Let the old save's re-read come back and its coroutine run to its end.
        repeat(30) { runCurrent(); Thread.sleep(10) }
        // The old session's answer is dropped and its write never goes out, to either server.
        assertTrue(server.sentTo("acp_update_agent_env").isEmpty())
        assertEquals(2, server.sent.count { it.baseUrl == "https://a" && it.path == "acp_list_agents" })
    }

    @Test
    fun `incomplete Google settings changed here cannot be saved, untouched ones do not block`() = runTest {
        server.answer("acp_list_agents", row(mapOf("AGY_AUTH_METHOD" to "gemini-api-key")))
        server.answer("list_model_providers", "[]")
        val h = Harness(this)
        h.openAt("0.50.1")
        // The stored row is already incomplete: a switch still saves.
        h.panel.editValues { it.copy(sandbox = true) }
        assertTrue(h.panel.state.value.canSave)
        h.panel.editValues { it.copy(method = app.codeg.android.core.model.AntigravityAuthMethod.OAUTH_BUSINESS, gcpProject = "p") }
        assertFalse(h.panel.state.value.canSave)
        h.panel.editValues { it.copy(gcpLocation = "global") }
        assertTrue(h.panel.state.value.canSave)
    }

    // endregion

    // region Review fixes

    @Test
    fun `a Gemini key rotated here while the desktop switched the method is asked about, not lost`() = runTest {
        val opened = row(mapOf("AGY_AUTH_METHOD" to "gemini-api-key", "GEMINI_API_KEY" to "old"))
        val latest = row(mapOf("AGY_AUTH_METHOD" to "oauth-personal"))
        server.answer("acp_list_agents", opened, latest)
        server.answer("list_model_providers", "[]")
        server.answer("acp_update_agent_env", "0")
        val h = Harness(this)
        h.openAt("0.50.1")
        h.panel.editValues { it.copy(geminiApiKey = "rotated") }
        h.panel.save()
        h.panel.state.first { it.googleConflict }
        // Counterfactual: without the check the desktop's method wins and the key is dropped.
        assertTrue(server.sentTo("acp_update_agent_env").isEmpty())
        h.panel.overwriteConflicts()
        h.panel.state.first { it.saved }
        assertEquals(mapOf("AGY_AUTH_METHOD" to "gemini-api-key", "GEMINI_API_KEY" to "rotated"), lastEnvWrite().env())
    }

    @Test
    fun `Google settings an unbind would put in force are checked, on screen and against the row now`() = runTest {
        val gemini = mapOf("AGY_AUTH_METHOD" to "gemini-api-key", "GEMINI_API_KEY" to "g")
        // The desktop cleared the key while the agent was bound.
        server.answer("acp_list_agents", row(gemini, providerId = 7, protocol = "openai_chat"), row(mapOf("AGY_AUTH_METHOD" to "gemini-api-key"), providerId = 7, protocol = "openai_chat"))
        server.answer("list_model_providers", "[$both]")
        server.answer("acp_update_agent_env", "0")
        val h = Harness(this)
        h.openAt("0.50.1")
        h.panel.edit { it.copy(bound = false) }
        assertTrue(h.panel.state.value.canSave)
        h.panel.save()
        val failed = h.panel.state.first { it.saveError != null }
        assertTrue(failed.saveError is AgyIncompleteException)
        assertTrue(server.sentTo("acp_update_agent_env").isEmpty())

        // On screen: an unbind to an incomplete stored method cannot be saved at all.
        val b = Harness(this, panelConn(url = "https://b"))
        server.answer("acp_list_agents", row(mapOf("AGY_AUTH_METHOD" to "gemini-api-key"), providerId = 7, protocol = "openai_chat"), baseUrl = "https://b")
        server.answer("list_model_providers", "[$both]", baseUrl = "https://b")
        b.openAt("0.50.1")
        b.panel.edit { it.copy(bound = false) }
        assertFalse(b.panel.state.value.canSave)
    }

    @Test
    fun `a save waits for the agents' write lock before it re-reads the row`() = runTest {
        server.answer("acp_list_agents", row())
        server.answer("list_model_providers", "[]")
        server.answer("acp_update_agent_env", "0")
        val lock = kotlinx.coroutines.sync.Mutex()
        val caps = PanelCaps(this, panelConn())
        val panel = AntigravityPanel(backgroundScope, caps.caps, server::clientFor, writeLock = lock)
        caps.health.answer(panelConn(), "0.50.1")
        caps.caps.current.first { it.status is VersionStatus.Known }
        panel.open()
        panel.state.first { it.row != null && !it.loading }
        panel.editValues { it.copy(sandbox = true) }
        lock.lock()
        panel.save()
        repeat(20) { runCurrent(); Thread.sleep(5) }
        // A toggle holding the lock: the save has not read the row yet, nor written.
        assertEquals(1, server.sentTo("acp_list_agents").size)
        assertTrue(server.sentTo("acp_update_agent_env").isEmpty())
        lock.unlock()
        panel.state.first { it.saved }
        assertEquals(1, server.sentTo("acp_update_agent_env").size)
    }

    // endregion

    @Test
    fun `an unbind with a rotated key over a desktop unbind to another method names both overwrites`() = runTest {
        val opened = row(mapOf("AGY_AUTH_METHOD" to "gemini-api-key", "GEMINI_API_KEY" to "old"), providerId = 7, protocol = "openai_chat")
        val latest = row(mapOf("AGY_AUTH_METHOD" to "agent-platform", "GOOGLE_API_KEY" to "desk"))
        server.answer("acp_list_agents", opened, latest)
        server.answer("list_model_providers", "[$both]")
        server.answer("acp_update_agent_env", "0")
        val h = Harness(this)
        h.openAt("0.50.1")
        h.panel.edit { it.copy(bound = false, values = it.values.copy(geminiApiKey = "rotated")) }
        h.panel.save()
        val st = h.panel.state.first { it.conflicts.isNotEmpty() }
        assertEquals(setOf(SaveConflict.BINDING, SaveConflict.GOOGLE), st.conflicts)
        // Counterfactual: a binding-only approval would restore Gemini and delete the desktop key.
        h.panel.save(approved = setOf(SaveConflict.BINDING))
        h.panel.state.first { it.conflicts.isNotEmpty() && !it.saving }
        assertTrue(server.sentTo("acp_update_agent_env").isEmpty())
        h.panel.overwriteConflicts()
        h.panel.state.first { it.saved }
        assertEquals(mapOf("AGY_AUTH_METHOD" to "gemini-api-key", "GEMINI_API_KEY" to "rotated"), lastEnvWrite().env())
    }
}
