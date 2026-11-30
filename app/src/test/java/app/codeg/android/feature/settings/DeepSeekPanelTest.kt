package app.codeg.android.feature.settings

import app.codeg.android.core.data.ServerConnection
import app.codeg.android.core.data.VersionStatus
import app.codeg.android.core.model.DeepSeekConfig
import app.codeg.android.core.model.DeepSeekProviderRoute
import app.codeg.android.core.model.DeepSeekRouteIssue
import app.codeg.android.core.model.DeepSeekRoutes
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
 * The DeepSeek panel (B10): key and endpoint everywhere; the Anthropic Messages binding from
 * 0.50.1; the provider routes only on a 0.47+ server whose deepseek-acp reads them (≥ 0.10.0,
 * or a version that cannot be read) — re-read before every write, which stops when they moved.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class DeepSeekPanelTest {

    private val server = PanelServer()

    private fun row(env: Map<String, String> = emptyMap(), providerId: Int? = null, installed: String? = "0.12.1"): String {
        val e = JsonObject(env.mapValues { JsonPrimitive(it.value) })
        val v = installed?.let { "\"$it\"" } ?: "null"
        return """[{"agent_type":"deepseek","enabled":true,"env":$e,"installed_version":$v,
            "model_provider_id":${providerId ?: "null"},"model_provider_protocol":${if (providerId != null) "\"anthropic_messages\"" else "null"}}]"""
    }

    private val provider = """{"id":3,"name":"GW","api_key_masked":"sk-…","endpoints":[{"protocol":"anthropic_messages","baseUrl":"https://gw/anthropic"}],
        "models":[],"preset_id":null,"bound_agents":[]}"""
    private val provider4 = provider.replace("\"id\":3", "\"id\":4").replace("https://gw/anthropic", "https://gw4/anthropic")

    private val routes = """{"path":"/h/.dsh/deepseek-acp/settings.yaml","exists":true,"configured":true,"source":"/h/.dsh/deepseek-acp/settings.yaml",
        "routes":[{"id":"opencode-go","apiKeyEnv":"OPENCODE_API_KEY"}],"error":null,"invalid":null}"""

    private inner class Harness(scope: TestScope, val conn: ServerConnection = panelConn()) {
        val caps = PanelCaps(scope, conn)
        val panel = DeepSeekPanel(scope.backgroundScope, caps.caps, server::clientFor)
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

    @Test
    fun `routes need a 0_47 server and an agent that reads them`() = runTest {
        server.answer("acp_list_agents", row())
        server.answer("list_model_providers", "[]")
        server.answer("acp_load_deepseek_provider_routes", routes)
        val h = Harness(this)
        h.openAt("0.47.0")
        h.panel.state.first { it.routes.loaded != null }
        assertTrue(h.panel.state.value.routesAvailable)

        // Counterfactual: a 0.46 server — key and endpoint only, the routes never read.
        val old = Harness(this, panelConn(url = "https://b"))
        server.answer("acp_list_agents", row(), baseUrl = "https://b")
        server.answer("list_model_providers", "[]", baseUrl = "https://b")
        old.openAt("0.46.0")
        assertFalse(old.panel.state.value.routesAvailable)
        assertTrue(server.sent.none { it.baseUrl == "https://b" && it.path == "acp_load_deepseek_provider_routes" })

        // An agent older than 0.10.0 does not read them, whatever the server.
        val oldAgent = Harness(this, panelConn(url = "https://c"))
        server.answer("acp_list_agents", row(installed = "0.9.4"), baseUrl = "https://c")
        server.answer("list_model_providers", "[]", baseUrl = "https://c")
        oldAgent.openAt("0.50.1")
        assertFalse(oldAgent.panel.state.value.routesAvailable)
    }

    @Test
    fun `an agent version that cannot be read is taken for one that reads routes`() {
        assertTrue(DeepSeekConfig.readsProviderRoutes(null))
        assertTrue(DeepSeekConfig.readsProviderRoutes("dev"))
        assertTrue(DeepSeekConfig.readsProviderRoutes("0.10.0"))
        assertFalse(DeepSeekConfig.readsProviderRoutes("0.9.9"))
        assertEquals("https://api.deepseek.com", DeepSeekConfig.defaultBaseUrl("0.9.0"))
        assertEquals("https://api.deepseek.com/anthropic", DeepSeekConfig.defaultBaseUrl("0.12.0"))
    }

    // endregion

    // region Key, endpoint, binding

    @Test
    fun `the env build deletes empty fields, trims the endpoint and drops a URL left as the route id`() {
        val env = DeepSeekConfig.buildEnv(
            mapOf("DEEPSEEK_ACP_PROVIDER" to "https://old", "DEEPSEEK_ACP_MODEL" to "deepseek-v4", "DEEPSEEK_API_KEY" to "old"),
            apiKey = " ", baseUrl = " https://gw/anthropic// ",
        )
        assertEquals(mapOf("DEEPSEEK_ACP_MODEL" to "deepseek-v4", "DEEPSEEK_BASE_URL" to "https://gw/anthropic"), env)
        assertEquals("deepseek-official", DeepSeekConfig.buildEnv(mapOf("DEEPSEEK_ACP_PROVIDER" to "deepseek-official"), "", "")["DEEPSEEK_ACP_PROVIDER"])
    }

    @Test
    fun `endpoint rules`() {
        assertTrue(DeepSeekConfig.isValidBaseUrl(""))
        assertTrue(DeepSeekConfig.isValidBaseUrl("https://api.deepseek.com/anthropic"))
        assertFalse(DeepSeekConfig.isValidBaseUrl("api.deepseek.com"))
        assertFalse(DeepSeekConfig.isValidBaseUrl("https://gw/v1?api-version=1"))
        assertFalse(DeepSeekConfig.isValidBaseUrl("https://gw/v1#x"))
        assertFalse(DeepSeekConfig.isValidBaseUrl("https://user:pw@gw/v1"))
    }

    @Test
    fun `an endpoint typed here while the desktop rotated the key is asked about, and saved as one pair`() = runTest {
        server.answer("acp_list_agents", row(mapOf("DEEPSEEK_API_KEY" to "k-old")), row(mapOf("DEEPSEEK_API_KEY" to "k-desktop", "DEEPSEEK_ACP_MODEL" to "m")))
        server.answer("list_model_providers", "[]")
        server.answer("acp_load_deepseek_provider_routes", routes)
        server.answer("acp_update_agent_env", "0")
        val h = Harness(this)
        h.openAt("0.50.1")
        h.panel.edit { it.copy(baseUrl = "https://gw/anthropic/") }
        h.panel.save()
        h.panel.state.first { it.endpointConflict }
        // Counterfactual: merged field by field, the desktop's new key would go to this endpoint.
        assertTrue(server.sentTo("acp_update_agent_env").isEmpty())
        h.panel.overwriteConflicts()
        h.panel.state.first { it.saved }
        val body = lastEnvWrite()
        assertEquals(mapOf("DEEPSEEK_API_KEY" to "k-old", "DEEPSEEK_ACP_MODEL" to "m", "DEEPSEEK_BASE_URL" to "https://gw/anthropic"), body.env())
        assertNull(body["modelProviderId"])
    }

    @Test
    fun `an endpoint typed here is written over the latest row when only other keys moved`() = runTest {
        server.answer("acp_list_agents", row(mapOf("DEEPSEEK_API_KEY" to "k")), row(mapOf("DEEPSEEK_API_KEY" to "k", "DEEPSEEK_ACP_MODEL" to "m")))
        server.answer("list_model_providers", "[]")
        server.answer("acp_load_deepseek_provider_routes", routes)
        server.answer("acp_update_agent_env", "0")
        val h = Harness(this)
        h.openAt("0.50.1")
        h.panel.edit { it.copy(baseUrl = "https://gw/anthropic") }
        h.panel.save()
        h.panel.state.first { it.saved }
        assertEquals(mapOf("DEEPSEEK_API_KEY" to "k", "DEEPSEEK_ACP_MODEL" to "m", "DEEPSEEK_BASE_URL" to "https://gw/anthropic"), lastEnvWrite().env())
    }

    @Test
    fun `reloading drops the edits for the pair as it is now`() = runTest {
        server.answer("acp_list_agents", row(mapOf("DEEPSEEK_API_KEY" to "k-old")), row(mapOf("DEEPSEEK_API_KEY" to "k-desktop")))
        server.answer("list_model_providers", "[]")
        server.answer("acp_load_deepseek_provider_routes", routes)
        val h = Harness(this)
        h.openAt("0.50.1")
        h.panel.edit { it.copy(baseUrl = "https://x") }
        h.panel.save()
        h.panel.state.first { it.endpointConflict }
        h.panel.discardEdits()
        val st = h.panel.state.first { it.form.apiKey == "k-desktop" }
        assertEquals("", st.form.baseUrl)
        assertFalse(st.dirty)
    }

    @Test
    fun `a new binding needs deepseek-acp 0_10, an old binding can still be cleared`() = runTest {
        server.answer("acp_list_agents", row(installed = "0.9.4"))
        server.answer("list_model_providers", "[$provider]")
        val h = Harness(this)
        h.openAt("0.50.1")
        assertFalse(h.panel.state.value.agentSpeaksAnthropic)
        h.panel.edit { it.copy(bound = true, providerId = 3) }
        assertFalse(h.panel.state.value.canSave)

        val b = Harness(this, panelConn(url = "https://b"))
        server.answer("acp_list_agents", row(providerId = 3, installed = "0.9.4"), baseUrl = "https://b")
        server.answer("list_model_providers", "[$provider]", baseUrl = "https://b")
        server.answer("acp_update_agent_env", "0", baseUrl = "https://b")
        b.openAt("0.50.1")
        b.panel.edit { it.copy(bound = false) }
        assertTrue(b.panel.state.value.canSave)
        b.panel.save()
        b.panel.state.first { it.saved }
        assertNull(lastEnvWrite()["modelProviderId"])
    }

    @Test
    fun `a binding is refused when the row re-read shows an adapter older than 0_10`() = runTest {
        server.answer("acp_list_agents", row(), row(installed = "0.9.4"))
        server.answer("list_model_providers", "[$provider]")
        server.answer("acp_load_deepseek_provider_routes", routes)
        val h = Harness(this)
        h.openAt("0.50.1")
        h.panel.edit { it.copy(bound = true, providerId = 3) }
        h.panel.save()
        val st = h.panel.state.first { it.saveError != null }
        assertTrue(st.saveError is DeepSeekAdapterTooOldException)
        assertTrue(server.sentTo("acp_update_agent_env").isEmpty())
    }

    @Test
    fun `a save waits for the agents' write lock before it re-reads the row`() = runTest {
        server.answer("acp_list_agents", row())
        server.answer("list_model_providers", "[]")
        server.answer("acp_load_deepseek_provider_routes", routes)
        server.answer("acp_update_agent_env", "0")
        val lock = kotlinx.coroutines.sync.Mutex()
        val caps = PanelCaps(this, panelConn())
        val panel = DeepSeekPanel(backgroundScope, caps.caps, server::clientFor, writeLock = lock)
        caps.health.answer(panelConn(), "0.50.1")
        caps.caps.current.first { it.status is VersionStatus.Known }
        panel.open()
        panel.state.first { it.row != null && !it.loading }
        panel.edit { it.copy(apiKey = "k") }
        lock.lock()
        panel.save()
        repeat(20) { runCurrent(); Thread.sleep(5) }
        assertEquals(1, server.sentTo("acp_list_agents").size)
        assertTrue(server.sentTo("acp_update_agent_env").isEmpty())
        lock.unlock()
        panel.state.first { it.saved }
        assertEquals(1, server.sentTo("acp_update_agent_env").size)
    }

    @Test
    fun `binding sends Anthropic Messages with the env's model and drops the agent's own key`() = runTest {
        server.answer("acp_list_agents", row(mapOf("DEEPSEEK_API_KEY" to "own-key", "DEEPSEEK_BASE_URL" to "https://own", "DEEPSEEK_ACP_MODEL" to " deepseek-v4 ")))
        server.answer("list_model_providers", "[$provider]")
        server.answer("acp_load_deepseek_provider_routes", routes)
        server.answer("acp_update_agent_env", "0")
        val h = Harness(this)
        h.openAt("0.50.1")
        assertTrue(h.panel.state.value.bindingEditable)
        h.panel.edit { it.copy(bound = true, providerId = 3) }
        h.panel.save()
        h.panel.state.first { it.saved }
        val body = lastEnvWrite()
        assertEquals(JsonPrimitive(3), body["modelProviderId"])
        assertEquals("anthropic_messages", body["modelProviderProtocol"]!!.jsonPrimitive.content)
        assertEquals("deepseek-v4", body["modelProviderModel"]!!.jsonPrimitive.content)
        // Counterfactual: kept, the agent's own key would go to a keyless provider's endpoint.
        assertEquals(mapOf("DEEPSEEK_ACP_MODEL" to " deepseek-v4 "), body.env())
    }

    @Test
    fun `a bound row's stored key is never shown, and an unbind replaces both with what was typed`() = runTest {
        server.answer("acp_list_agents", row(mapOf("DEEPSEEK_API_KEY" to "provider-copy", "DEEPSEEK_BASE_URL" to "https://gw/anthropic"), providerId = 3))
        server.answer("list_model_providers", "[$provider]")
        server.answer("acp_load_deepseek_provider_routes", routes)
        server.answer("acp_update_agent_env", "0")
        val h = Harness(this)
        h.openAt("0.50.1")
        assertEquals("", h.panel.state.value.form.apiKey)
        assertEquals("", h.panel.state.value.form.baseUrl)
        h.panel.edit { it.copy(bound = false) }
        h.panel.save()
        h.panel.state.first { it.saved }
        val body = lastEnvWrite()
        // Nothing typed: neither the provider's key nor its endpoint stays as the agent's own.
        assertEquals(emptyMap<String, String>(), body.env())
        assertNull(body["modelProviderId"])
    }

    @Test
    fun `a typed key while the desktop bound a provider meanwhile is asked about`() = runTest {
        server.answer("acp_list_agents", row(), row(providerId = 4))
        server.answer("list_model_providers", "[$provider,$provider4]")
        server.answer("acp_load_deepseek_provider_routes", routes)
        val h = Harness(this)
        h.openAt("0.50.1")
        h.panel.edit { it.copy(apiKey = "typed") }
        h.panel.save()
        h.panel.state.first { it.bindingConflict }
        assertTrue(server.sentTo("acp_update_agent_env").isEmpty())
    }

    // endregion

    // region Routes

    @Test
    fun `route rules`() {
        val ok = listOf(DeepSeekProviderRoute("a", apiKeyEnv = "A_KEY", api = "openai-completions", baseUrl = "https://gw"))
        assertNull(DeepSeekRoutes.validate(ok))
        assertEquals(DeepSeekRouteIssue.MissingId(0), DeepSeekRoutes.validate(listOf(DeepSeekProviderRoute(" "))))
        assertEquals(DeepSeekRouteIssue.DuplicateId(1, "a"), DeepSeekRoutes.validate(listOf(DeepSeekProviderRoute("a"), DeepSeekProviderRoute(" a "))))
        assertEquals(DeepSeekRouteIssue.BadApiKeyEnv(0, "a"), DeepSeekRoutes.validate(listOf(DeepSeekProviderRoute("a", apiKeyEnv = "1KEY"))))
        assertEquals(DeepSeekRouteIssue.BadApi(0, "a"), DeepSeekRoutes.validate(listOf(DeepSeekProviderRoute("a", api = "grpc"))))
        assertEquals(DeepSeekRouteIssue.BadBaseUrl(0, "a"), DeepSeekRoutes.validate(listOf(DeepSeekProviderRoute("a", baseUrl = "https://gw?x"))))
        assertEquals(DeepSeekProviderRoute("a"), DeepSeekRoutes.prune(DeepSeekProviderRoute(" a ", displayName = " ", apiKeyEnv = "", api = "", baseUrl = " ")))
        assertEquals("anthropic", DeepSeekRoutes.addable(listOf(DeepSeekProviderRoute("x"))))
        assertEquals("openai", DeepSeekRoutes.addable(listOf(DeepSeekProviderRoute("anthropic"))))
        // A hand-declared id stays selectable.
        assertTrue(DeepSeekRoutes.choices(listOf(DeepSeekProviderRoute("my-gw"))).any { it.first == "my-gw" })
        assertEquals("OPENCODE_API_KEY", DeepSeekRoutes.providerEnvName("opencode-go"))
    }

    @Test
    fun `routes are saved pruned, re-read first`() = runTest {
        server.answer("acp_list_agents", row())
        server.answer("list_model_providers", "[]")
        server.answer("acp_load_deepseek_provider_routes", routes)
        server.answer("acp_update_deepseek_provider_routes", "null")
        val h = Harness(this)
        h.openAt("0.50.1")
        h.panel.state.first { it.routes.loaded != null }
        h.panel.editRoutes { it + DeepSeekProviderRoute(" anthropic ", displayName = " ") }
        h.panel.saveRoutes()
        h.panel.state.first { it.routes.saved }
        assertEquals(
            """{"routes":[{"id":"opencode-go","apiKeyEnv":"OPENCODE_API_KEY"},{"id":"anthropic"}]}""",
            server.sentTo("acp_update_deepseek_provider_routes").single().body,
        )
        // Loaded, re-read before the write, read after it.
        assertEquals(3, server.sentTo("acp_load_deepseek_provider_routes").size)
    }

    @Test
    fun `routes changed elsewhere since they were read are not overwritten`() = runTest {
        val moved = routes.replace("opencode-go", "openrouter")
        server.answer("acp_list_agents", row())
        server.answer("list_model_providers", "[]")
        server.answer("acp_load_deepseek_provider_routes", routes, moved)
        server.answer("acp_update_deepseek_provider_routes", "null")
        val h = Harness(this)
        h.openAt("0.50.1")
        h.panel.state.first { it.routes.loaded != null }
        h.panel.editRoutes { it + DeepSeekProviderRoute("anthropic") }
        h.panel.saveRoutes()
        val st = h.panel.state.first { it.routes.changedElsewhere }
        assertTrue(server.sentTo("acp_update_deepseek_provider_routes").isEmpty())
        // The newer routes are shown beside the draft; its baseline is still the one it was made on.
        assertEquals("openrouter", st.routes.conflict!!.routes.single().id)
        assertEquals("opencode-go", st.routes.loaded!!.routes.single().id)
        assertEquals(listOf("opencode-go", "anthropic"), st.routes.draft.map { it.id })
        // Counterfactual: a second Save would have dropped the desktop's route.
        assertFalse(st.routes.canSave)
        h.panel.saveRoutes()
        kotlinx.coroutines.yield()
        assertTrue(server.sentTo("acp_update_deepseek_provider_routes").isEmpty())
        // Seen and kept: the newer routes become the baseline and the draft is saved over them.
        h.panel.keepDraftOverNewer()
        h.panel.state.first { it.routes.saved }
        assertEquals(
            """{"routes":[{"id":"opencode-go","apiKeyEnv":"OPENCODE_API_KEY"},{"id":"anthropic"}]}""",
            server.sentTo("acp_update_deepseek_provider_routes").single().body,
        )
    }

    @Test
    fun `taking the newer routes drops the draft for them`() = runTest {
        val moved = routes.replace("opencode-go", "openrouter")
        server.answer("acp_list_agents", row())
        server.answer("list_model_providers", "[]")
        server.answer("acp_load_deepseek_provider_routes", routes, moved)
        val h = Harness(this)
        h.openAt("0.50.1")
        h.panel.state.first { it.routes.loaded != null }
        h.panel.editRoutes { it + DeepSeekProviderRoute("anthropic") }
        h.panel.saveRoutes()
        h.panel.state.first { it.routes.changedElsewhere }
        h.panel.takeNewerRoutes()
        val st = h.panel.state.value.routes
        assertNull(st.conflict)
        assertEquals(listOf("openrouter"), st.draft.map { it.id })
        assertFalse(st.changed)
    }

    @Test
    fun `an unreadable document is read-only, and a clear sends no routes`() = runTest {
        val unreadable = routes.replace("\"error\":null", "\"error\":\"bad yaml at 3:1\"")
        server.answer("acp_list_agents", row())
        server.answer("list_model_providers", "[]")
        server.answer("acp_load_deepseek_provider_routes", unreadable)
        val h = Harness(this)
        h.openAt("0.50.1")
        val st = h.panel.state.first { it.routes.loaded != null }
        assertTrue(st.routes.readOnly)
        assertFalse(st.routes.canSave)
        h.panel.saveRoutes(clear = true)
        kotlinx.coroutines.yield()
        assertTrue(server.sentTo("acp_update_deepseek_provider_routes").isEmpty())

        server.answer("acp_load_deepseek_provider_routes", routes, baseUrl = "https://b")
        server.answer("acp_list_agents", row(), baseUrl = "https://b")
        server.answer("list_model_providers", "[]", baseUrl = "https://b")
        server.answer("acp_update_deepseek_provider_routes", "null", baseUrl = "https://b")
        val b = Harness(this, panelConn(url = "https://b"))
        b.openAt("0.50.1")
        b.panel.state.first { it.routes.loaded != null }
        b.panel.saveRoutes(clear = true)
        b.panel.state.first { it.routes.saved }
        assertEquals("{}", server.sentTo("acp_update_deepseek_provider_routes").single().body)
    }

    // endregion

    // region Review round 2

    @Test
    fun `an unbind shows a blank pair, and a desktop unbind keeping the provider's pair is asked about with it`() = runTest {
        val copies = mapOf("DEEPSEEK_API_KEY" to "provider-key", "DEEPSEEK_BASE_URL" to "https://gw/anthropic")
        // Opened bound; the desktop then unbound, leaving the provider's key and endpoint stored.
        server.answer("acp_list_agents", row(copies, providerId = 3), row(copies))
        server.answer("list_model_providers", "[$provider]")
        server.answer("acp_load_deepseek_provider_routes", routes)
        server.answer("acp_update_agent_env", "0")
        val h = Harness(this)
        h.openAt("0.50.1")
        h.panel.edit { it.copy(bound = false, baseUrl = "https://mine/anthropic") }
        h.panel.save()
        val st = h.panel.state.first { it.conflicts.isNotEmpty() }
        // One prompt names both overwrites.
        assertEquals(setOf(SaveConflict.BINDING, SaveConflict.ENDPOINT), st.conflicts)
        // Approving the binding alone is not approving the pair.
        h.panel.save(approved = setOf(SaveConflict.BINDING))
        h.panel.state.first { it.conflicts.isNotEmpty() && !it.saving }
        assertTrue(server.sentTo("acp_update_agent_env").isEmpty())
        h.panel.overwriteConflicts()
        h.panel.state.first { it.saved }
        // Counterfactual: the hidden provider key would have gone to this endpoint.
        assertEquals(mapOf("DEEPSEEK_BASE_URL" to "https://mine/anthropic"), lastEnvWrite().env())
    }

    @Test
    fun `a conflicted Remove all is resolved by removing all, never by saving the old draft`() = runTest {
        val added = routes.replace("""{"id":"opencode-go","apiKeyEnv":"OPENCODE_API_KEY"}""", """{"id":"opencode-go","apiKeyEnv":"OPENCODE_API_KEY"},{"id":"openrouter"}""")
        server.answer("acp_list_agents", row())
        server.answer("list_model_providers", "[]")
        server.answer("acp_load_deepseek_provider_routes", routes, added)
        server.answer("acp_update_deepseek_provider_routes", "null")
        val h = Harness(this)
        h.openAt("0.50.1")
        h.panel.state.first { it.routes.loaded != null }
        h.panel.saveRoutes(clear = true)
        val st = h.panel.state.first { it.routes.changedElsewhere }
        assertTrue(st.routes.pendingClear)
        // Neither "save mine" nor a repeated Remove all writes the stale draft.
        h.panel.keepDraftOverNewer()
        h.panel.saveRoutes(clear = true)
        repeat(20) { runCurrent(); Thread.sleep(5) }
        assertTrue(server.sentTo("acp_update_deepseek_provider_routes").isEmpty())
        h.panel.clearOverNewer()
        h.panel.state.first { it.routes.saved }
        assertEquals("{}", server.sentTo("acp_update_deepseek_provider_routes").single().body)
        // Loaded, re-read by the first Remove all, re-read again before the write, read after.
        assertEquals(4, server.sentTo("acp_load_deepseek_provider_routes").size)
    }

    // endregion

    // region Review round 3

    @Test
    fun `a URL typed in custom mode and left by switching back to the provider is no edit`() = runTest {
        server.answer("acp_list_agents", row(providerId = 3), row(mapOf("DEEPSEEK_API_KEY" to "desk", "DEEPSEEK_BASE_URL" to "https://desk")))
        server.answer("list_model_providers", "[$provider]")
        server.answer("acp_load_deepseek_provider_routes", routes)
        server.answer("acp_update_agent_env", "0")
        val h = Harness(this)
        h.openAt("0.50.1")
        h.panel.edit { it.copy(bound = false, baseUrl = "https://hidden") }
        assertTrue(h.panel.state.value.dirty)
        h.panel.edit { it.copy(bound = true) }
        // Counterfactual: counted, the hidden URL kept Save on and a save deleted the desktop key.
        assertFalse(h.panel.state.value.dirty)
        assertFalse(h.panel.state.value.canSave)
        h.panel.save()
        repeat(20) { runCurrent(); Thread.sleep(5) }
        assertTrue(server.sentTo("acp_update_agent_env").isEmpty())
    }

    @Test
    fun `a failed Remove all anyway keeps the conflict open and approves nothing`() = runTest {
        val added = routes.replace("""{"id":"opencode-go","apiKeyEnv":"OPENCODE_API_KEY"}""", """{"id":"opencode-go","apiKeyEnv":"OPENCODE_API_KEY"},{"id":"openrouter"}""")
        server.answer("acp_list_agents", row())
        server.answer("list_model_providers", "[]")
        server.answer("acp_load_deepseek_provider_routes", routes, added, null)
        server.answer("acp_update_deepseek_provider_routes", "null")
        val h = Harness(this)
        h.openAt("0.50.1")
        h.panel.state.first { it.routes.loaded != null }
        h.panel.editRoutes { it + DeepSeekProviderRoute("anthropic") }
        h.panel.saveRoutes(clear = true)
        h.panel.state.first { it.routes.changedElsewhere }
        h.panel.clearOverNewer()
        val st = h.panel.state.first { it.routes.saveError != null }
        // The newer routes were never adopted as the draft's baseline.
        assertTrue(st.routes.changedElsewhere)
        assertEquals("opencode-go", st.routes.loaded!!.routes.single().id)
        assertFalse(st.routes.canSave)
        h.panel.saveRoutes()
        repeat(20) { runCurrent(); Thread.sleep(5) }
        assertTrue(server.sentTo("acp_update_deepseek_provider_routes").isEmpty())
    }

    @Test
    fun `route writes re-read the agent and need a positively identified 0_10 adapter`() = runTest {
        server.answer("acp_list_agents", row(), row(installed = "0.9.4"), row(installed = "dev"))
        server.answer("list_model_providers", "[]")
        server.answer("acp_load_deepseek_provider_routes", routes)
        server.answer("acp_update_deepseek_provider_routes", "null")
        val h = Harness(this)
        h.openAt("0.50.1")
        h.panel.state.first { it.routes.loaded != null }
        h.panel.editRoutes { it + DeepSeekProviderRoute("anthropic") }
        // Downgraded since the panel opened.
        h.panel.saveRoutes()
        var st = h.panel.state.first { it.routes.saveError != null }
        assertTrue(st.routes.saveError is DeepSeekRoutesAdapterException)
        // A version that cannot be read does not count either; nor does a clear go out.
        h.panel.saveRoutes(clear = true)
        st = h.panel.state.first { it.routes.saveError != null && !it.routes.saving }
        assertTrue(st.routes.saveError is DeepSeekRoutesAdapterException)
        assertTrue(server.sentTo("acp_update_deepseek_provider_routes").isEmpty())
        assertFalse(DeepSeekConfig.positivelyReadsRoutes(null))
        assertTrue(DeepSeekConfig.positivelyReadsRoutes("0.10.0"))
    }

    // endregion
}
