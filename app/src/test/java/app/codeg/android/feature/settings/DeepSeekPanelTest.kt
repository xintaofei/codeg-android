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
    fun `a typed endpoint is written over the latest row, the key as the desktop left it`() = runTest {
        server.answer("acp_list_agents", row(mapOf("DEEPSEEK_API_KEY" to "k-old")), row(mapOf("DEEPSEEK_API_KEY" to "k-desktop", "DEEPSEEK_ACP_MODEL" to "m")))
        server.answer("list_model_providers", "[]")
        server.answer("acp_load_deepseek_provider_routes", routes)
        server.answer("acp_update_agent_env", "0")
        val h = Harness(this)
        h.openAt("0.50.1")
        h.panel.edit { it.copy(baseUrl = "https://gw/anthropic/") }
        h.panel.save()
        h.panel.state.first { it.saved }
        val body = lastEnvWrite()
        assertEquals(mapOf("DEEPSEEK_API_KEY" to "k-desktop", "DEEPSEEK_ACP_MODEL" to "m", "DEEPSEEK_BASE_URL" to "https://gw/anthropic"), body.env())
        assertNull(body["modelProviderId"])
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
        // The newer routes are the baseline now; the draft is kept for review.
        assertEquals("openrouter", st.routes.loaded!!.routes.single().id)
        assertEquals(listOf("opencode-go", "anthropic"), st.routes.draft.map { it.id })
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
}
