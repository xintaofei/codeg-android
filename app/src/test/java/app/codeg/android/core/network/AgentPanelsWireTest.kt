package app.codeg.android.core.network

import app.codeg.android.core.model.AgentPreflight
import app.codeg.android.core.model.AgentType
import app.codeg.android.core.model.AntigravityLoginOutcome
import app.codeg.android.core.model.AntigravityLoginStart
import app.codeg.android.core.model.DeepSeekProviderRoute
import app.codeg.android.core.model.DeepSeekProviderRoutes
import app.codeg.android.feature.settings.AgentInstallEvent
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The phase-3 panels' wire: Antigravity's sign-in (camelCase responses), the system-agent
 * upgrade and install stream, the preflight's `system_cli` check, the agent row's install
 * fields, and DeepSeek's provider routes (camelCase, `baseURL`) — each decoded with the codec
 * the plan names for it (§3.4), against fixtures shaped like the server's structs.
 */
class AgentPanelsWireTest {

    private val sentBodies = mutableListOf<String>()
    private val sentPaths = mutableListOf<String>()

    private fun client(vararg responses: String): CodegClient {
        val queue = responses.toMutableList()
        val engine = MockEngine { request ->
            sentPaths += request.url.encodedPath.removePrefix("/api/")
            sentBodies += (request.body as io.ktor.http.content.TextContent).text
            respond(ByteReadChannel(queue.removeAt(0)), HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
        }
        return CodegClient("https://example.test", "tok", HttpClient(engine))
    }

    // `AntigravityLoginStart` / `AntigravityLoginOutcome` (`antigravity_login.rs`, rename_all camelCase).
    private val startFixture =
        """{"handle":"h-1","authUrl":"https://accounts.google.com/o/oauth2/auth?x=1","redirectUri":"https://antigravity.google/oauth-callback","methodId":"oauth-personal","expiresInSecs":300}"""

    @Test
    fun `login start sends the method and decodes the camelCase link`() = runTest {
        val c = client(startFixture)
        val started = c.acpAntigravityLoginStart("oauth-personal")
        assertEquals("acp_antigravity_login_start", sentPaths.single())
        assertEquals("""{"methodId":"oauth-personal"}""", sentBodies.single())
        assertEquals("h-1", started.handle)
        assertEquals("https://accounts.google.com/o/oauth2/auth?x=1", started.authUrl)
        assertEquals("https://antigravity.google/oauth-callback", started.redirectUri)
        assertEquals(300L, started.expiresInSecs)
    }

    @Test
    fun `the snake_case codec would not read the link (why the camel codec)`() {
        // Counterfactual: the response codec renames `authUrl` to `auth_url`, so it does not
        // find the key and the required field fails the decode.
        val decoded = runCatching { CodegJson.response.decodeFromString(AntigravityLoginStart.serializer(), startFixture) }
        assertTrue(decoded.isFailure)
        assertEquals("h-1", CodegJson.camel.decodeFromString(AntigravityLoginStart.serializer(), startFixture).handle)
    }

    @Test
    fun `login finish decodes each verdict`() = runTest {
        val c = client(
            """{"signedIn":true,"message":null,"retryable":false}""",
            """{"signedIn":false,"message":"Enter the authorization code","retryable":true}""",
        )
        assertEquals(AntigravityLoginOutcome(signedIn = true, message = null, retryable = false), c.acpAntigravityLoginFinish("h-1", "code"))
        val refused = c.acpAntigravityLoginFinish("h-1", " ")
        assertFalse(refused.signedIn)
        assertTrue(refused.retryable)
        assertEquals("""{"handle":"h-1","redirect":"code"}""", sentBodies[0])
        // Counterfactual: the snake codec reads `signed_in`, so a success would read as false.
        assertFalse(CodegJson.response.decodeFromString(AntigravityLoginOutcome.serializer(), """{"signedIn":true}""").signedIn)
    }

    @Test
    fun `cancel and sign-out send what the handlers take`() = runTest {
        val c = client("null", "null")
        c.acpAntigravityLoginCancel("h-1")
        c.acpAntigravitySignOut()
        assertEquals(listOf("acp_antigravity_login_cancel", "acp_antigravity_sign_out"), sentPaths)
        assertEquals(listOf("""{"handle":"h-1"}""", "{}"), sentBodies)
    }

    @Test
    fun `a system upgrade sends its task id and reads the version or none`() = runTest {
        val c = client("\"1.5.21\"", "null")
        assertEquals("1.5.21", c.acpUpdateSystemAgent(AgentType.ANTIGRAVITY, "t-1"))
        assertNull(c.acpUpdateSystemAgent(AgentType.ANTIGRAVITY, "t-2"))
        assertEquals("""{"agentType":"antigravity","taskId":"t-1"}""", sentBodies[0])
    }

    @Test
    fun `an install event is read from the firehose payload`() {
        val payload = Json.parseToJsonElement("""{"task_id":"t-1","kind":"log","payload":"downloading 1.5.21"}""")
        assertEquals(AgentInstallEvent("t-1", "log", "downloading 1.5.21"), AgentInstallEvent.of(payload))
        assertNull(AgentInstallEvent.of(Json.parseToJsonElement("""{"taskId":"t-1"}""")))
    }

    @Test
    fun `the preflight's system_cli check and its install fix decode`() {
        val json = """{"agent_type":"antigravity","agent_name":"Antigravity","passed":false,"adapter":null,
            "checks":[{"check_id":"system_cli","label":"agy","status":"fail","message":"agy was not found",
            "fixes":[{"label":"Install guide","kind":"open_url","payload":"https://antigravity.google/download"}]}]}"""
        val p = CodegJson.response.decodeFromString(AgentPreflight.serializer(), json)
        val check = p.systemCli!!
        assertFalse(check.passed)
        assertEquals("open_url", check.fixes.single().kind)
        assertEquals("https://antigravity.google/download", check.fixes.single().payload)
    }

    @Test
    fun `the agent row carries a system agent's install page and updater flag, and reads without them`() {
        val agents = CodegClient.decodeAgentList(
            """[{"agent_type":"antigravity","distribution_type":"system","install_url":"https://antigravity.google/download","supports_self_update":true},
               {"agent_type":"codex","distribution_type":"npx","supports_self_update":false}]""",
        )
        assertEquals("https://antigravity.google/download", agents[0].installUrl)
        assertTrue(agents[0].supportsSelfUpdate)
        assertNull(agents[1].installUrl)
        assertFalse(agents[1].supportsSelfUpdate)
    }

    // `DeepSeekProviderRoutes` / `DeepSeekProviderRoute` (`deepseek_settings.rs`): camelCase, `baseURL`.
    private val routesFixture = """{"path":"/h/.dsh/deepseek-acp/settings.yaml","exists":true,"configured":true,
        "source":"/h/.dsh/settings.yaml","routes":[{"id":"opencode-go","displayName":"OpenCode Go","apiKeyEnv":"OPENCODE_API_KEY",
        "api":"openai-completions","baseURL":"https://gw/v1"},{"id":"anthropic"}],"error":null,"invalid":"route x refused"}"""

    @Test
    fun `routes decode with the camel codec, baseURL included`() = runTest {
        val c = client(routesFixture)
        val r = c.acpLoadDeepseekProviderRoutes()
        assertEquals("acp_load_deepseek_provider_routes", sentPaths.single())
        assertEquals("/h/.dsh/settings.yaml", r.source)
        assertEquals("route x refused", r.invalid)
        assertEquals(DeepSeekProviderRoute("opencode-go", "OpenCode Go", "OPENCODE_API_KEY", "openai-completions", "https://gw/v1"), r.routes[0])
        assertEquals(DeepSeekProviderRoute("anthropic"), r.routes[1])
        // Counterfactual: the snake codec reads `display_name` / `base_u_r_l` and loses both.
        val snake = CodegJson.response.decodeFromString(DeepSeekProviderRoutes.serializer(), routesFixture)
        assertNotEquals(r.routes[0], snake.routes[0])
    }

    @Test
    fun `routes encode baseURL and omit what is not set, and a clear sends no routes`() = runTest {
        val c = client("null", "null")
        c.acpUpdateDeepseekProviderRoutes(listOf(DeepSeekProviderRoute("opencode-go", apiKeyEnv = "K", baseUrl = "https://gw/v1"), DeepSeekProviderRoute("anthropic")))
        c.acpUpdateDeepseekProviderRoutes(null)
        assertEquals(
            """{"routes":[{"id":"opencode-go","apiKeyEnv":"K","baseURL":"https://gw/v1"},{"id":"anthropic"}]}""",
            sentBodies[0],
        )
        // `#[serde(default)]` on the server: an absent `routes` is None — clear.
        assertEquals("{}", sentBodies[1])
    }
}
