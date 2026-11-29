package app.codeg.android.core.network

import app.codeg.android.core.data.Capabilities
import app.codeg.android.core.data.ConnectionIdentity
import app.codeg.android.core.data.ServerVersion
import app.codeg.android.core.data.VersionStatus
import app.codeg.android.feature.settings.ProviderEditorSession
import app.codeg.android.feature.settings.ProviderWrites
import app.codeg.android.core.model.AgentType
import app.codeg.android.core.model.ModelProviderInfo
import app.codeg.android.core.model.ProviderBindingArgs
import app.codeg.android.core.model.ProviderEndpoint
import app.codeg.android.core.model.ProviderProtocol
import app.codeg.android.core.model.ProviderSchema
import app.codeg.android.core.model.ProviderShapeFlip
import app.codeg.android.core.model.ProviderView
import app.codeg.android.core.model.UpdateAgentEnvBody
import app.codeg.android.core.model.sniffedSchema
import app.codeg.android.feature.settings.ProviderFormV1
import app.codeg.android.feature.settings.ProviderFormV2
import app.codeg.android.feature.settings.ProviderForms
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.encodeToString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Model providers in both of the server's shapes (V1 ≤ 0.50.0, V2 ≥ 0.50.1, appendix A §1):
 * decoded per element, written in the shape the list showed with one 422 flip, and the
 * agent env write's binding triple.
 */
class ModelProviderWireTest {

    private val v1Json =
        """[{"id":1,"name":"GW","api_url":"https://gw/v1","api_key":"sk-plain","api_key_masked":"sk-t••••7890",
            "agent_type":"claude_code","model":"{\"main\":\"glm-5.2\"}","created_at":"x","updated_at":"x"},
           {"id":2,"name":"CX","api_url":"https://gw/codex","api_key_masked":"","agent_type":"codex","model":null},
           {"id":3,"name":"CL","api_url":"https://gw/cline","api_key_masked":"","agent_type":"cline","model":"m"}]"""

    private val v2Json =
        """[{"id":7,"name":"GW","api_key":"sk-plain","api_key_masked":"sk-t••••7890",
             "endpoints":[{"protocol":"anthropic_messages","baseUrl":"https://gw/anthropic"},
                          {"protocol":"bedrock_converse","baseUrl":"https://gw/bedrock"}],
             "models":[{"id":"glm-5.2","name":"GLM 5.2","contextWindow":200000},{"id":"kimi-k3"}],
             "preset_id":"zhipu",
             "bound_agents":[{"agentType":"claude_code","protocol":"anthropic_messages"},{"agentType":"antigravity","protocol":null}],
             "created_at":"2026-11-29T05:26:21+00:00","updated_at":"x"},
            {"id":8,"name":"Empty","api_key_masked":"","endpoints":[],"models":[],"preset_id":null,"bound_agents":[]}]"""

    private fun decode(json: String) =
        CodegJson.camel.decodeFromString(ListSerializer(ModelProviderInfo.serializer()), json).map { it.toView() }

    @Test
    fun `a V1 list decodes into views with one synthesised endpoint`() {
        val views = decode(v1Json)
        assertEquals(ProviderSchema.V1, views.sniffedSchema())
        val claude = views[0]
        assertEquals(listOf(ProviderEndpoint(ProviderProtocol.AnthropicMessages, "https://gw/v1")), claude.endpoints)
        assertEquals(AgentType.CLAUDE_CODE, claude.legacyAgentType)
        assertEquals("{\"main\":\"glm-5.2\"}", claude.legacyModel)
        assertEquals("sk-t••••7890", claude.apiKeyMasked)
        assertEquals(ProviderProtocol.OpenAiResponses, views[1].endpoints.single().protocol)
        // An agent type that takes no provider synthesises none.
        assertTrue(views[2].endpoints.isEmpty())
        assertEquals("m", views[2].legacyModel)
    }

    @Test
    fun `a V2 list decodes nested camelCase, absent optionals and an unknown format`() {
        val views = decode(v2Json)
        val gw = views[0]
        assertEquals(ProviderSchema.V2, gw.schema)
        assertEquals("https://gw/anthropic", gw.endpointUrl(ProviderProtocol.AnthropicMessages))
        // An unknown format keeps its raw string (and so round-trips).
        assertEquals(ProviderProtocol.Unknown("bedrock_converse"), gw.endpoints[1].protocol)
        assertEquals(200000L, gw.models[0].contextWindow)
        assertNull(gw.models[1].name)
        assertNull(gw.models[1].contextWindow)
        assertEquals("zhipu", gw.presetId)
        assertEquals(AgentType.ANTIGRAVITY, gw.boundAgents[1].agentType)
        assertNull(gw.boundAgents[1].protocol)
        // `endpoints: []` is still V2: the key's presence decides, not its contents.
        assertEquals(ProviderSchema.V2, views[1].schema)
        assertTrue(views[1].endpoints.isEmpty())
    }

    @Test
    fun `a mixed list is judged element by element`() {
        val views = decode(
            """[{"id":1,"name":"N","api_key_masked":"","endpoints":[{"protocol":"gemini","baseUrl":"https://g"}]},
                {"id":2,"name":"O","api_url":"https://o","api_key_masked":"","agent_type":"gemini","model":"m"}]""",
        )
        assertEquals(listOf(ProviderSchema.V2, ProviderSchema.V1), views.map { it.schema })
        assertEquals(listOf("https://g", "https://o"), views.map { it.endpointUrl(ProviderProtocol.Gemini) })
    }

    @Test
    fun `the snake_case codec cannot read V2's nested camelCase`() {
        // Counterfactual for decoding through CodegJson.camel: the naming strategy looks
        // `baseUrl` up as `base_url` (and `agentType` as `agent_type`).
        try {
            val views = CodegJson.response.decodeFromString(ListSerializer(ModelProviderInfo.serializer()), v2Json)
            assertEquals("", views[0].endpoints!![0].baseUrl)
        } catch (_: Exception) {
            // Failing outright (bound_agents' required agentType) proves the same.
        }
    }

    @Test
    fun `the client lists through the camelCase codec`() = runTest {
        val c = CodegClient(
            "https://example.test", "tok",
            HttpClient(MockEngine { respond(ByteReadChannel(v2Json), HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json")) }),
        )
        val views = c.listModelProviders()
        assertEquals("https://gw/anthropic", views[0].endpoints[0].baseUrl)
    }

    // --- encoders ----------------------------------------------------------------------

    private val json = CodegJson.request

    private val existing = decode(v2Json)[0]

    @Test
    fun `a V2 create is wrapped in input, with camelCase endpoints`() {
        val create = ProviderForms.create(
            ProviderFormV2(" GW ", "sk-1", listOf(ProviderEndpoint(ProviderProtocol.OpenAiChat, " https://gw/v1 "), ProviderEndpoint(ProviderProtocol.Gemini, " ")), listOf("glm", " glm ", "")),
        )
        assertEquals(
            """{"input":{"name":"GW","apiKey":"sk-1","endpoints":[{"protocol":"openai_chat","baseUrl":"https://gw/v1"}],"models":[{"id":"glm"}]}}""",
            json.encodeToString(app.codeg.android.core.model.CreateModelProviderV2Body(create.v2!!)),
        )
        // OpenAI Chat is no V1 agent type's format: no V1 body to fall back to.
        assertNull(create.v1)
    }

    @Test
    fun `a V2 update sends only what changed, and never a blank key`() {
        val unchanged = ProviderForms.update(existing, ProviderFormV2("GW", "", existing.endpoints, existing.models.map { it.id }))
        assertEquals(
            """{"input":{"id":7}}""",
            json.encodeToString(app.codeg.android.core.model.UpdateModelProviderV2Body(unchanged.v2!!)),
        )
        val renamed = ProviderForms.update(existing, ProviderFormV2("GW 2", "sk-new", existing.endpoints, listOf("glm-5.2")))
        assertEquals(
            """{"input":{"id":7,"name":"GW 2","apiKey":"sk-new","models":[{"id":"glm-5.2","name":"GLM 5.2","contextWindow":200000}]}}""",
            json.encodeToString(app.codeg.android.core.model.UpdateModelProviderV2Body(renamed.v2!!)),
        )
    }

    @Test
    fun `the V1 bodies are byte-for-byte what the V1 editor always sent`() {
        val create = ProviderForms.create(ProviderFormV1(" GW ", " https://gw/v1 ", "sk", AgentType.CLAUDE_CODE, " m "))
        assertEquals(
            """{"name":"GW","apiUrl":"https://gw/v1","apiKey":"sk","agentType":"claude_code","model":"m"}""",
            json.encodeToString(create.v1!!),
        )
        val v1 = decode(v1Json)[0]
        val update = ProviderForms.update(v1, ProviderFormV1("GW", "https://gw/v1", "", AgentType.CLAUDE_CODE, ""))
        assertEquals(
            """{"id":1,"name":"GW","apiUrl":"https://gw/v1","agentType":"claude_code","model":""}""",
            json.encodeToString(update.v1!!),
        )
    }

    @Test
    fun `the env write carries the binding triple, and none of it to unbind`() {
        val bound = ProviderBindingArgs(7, "anthropic_messages", """{"main":"glm"}""")
        assertEquals(
            """{"agentType":"claude_code","enabled":true,"env":{"K":"V"},"modelProviderId":7,"modelProviderProtocol":"anthropic_messages","modelProviderModel":"{\"main\":\"glm\"}"}""",
            json.encodeToString(UpdateAgentEnvBody(AgentType.CLAUDE_CODE, true, mapOf("K" to "V"), bound.providerId, bound.protocol, bound.model)),
        )
        val none = ProviderBindingArgs.NONE
        assertEquals(
            """{"agentType":"claude_code","enabled":false,"env":{}}""",
            json.encodeToString(UpdateAgentEnvBody(AgentType.CLAUDE_CODE, false, emptyMap(), none.providerId, none.protocol, none.model)),
        )
    }

    // --- the 422 flip -------------------------------------------------------------------

    private val prefix = "Failed to deserialize the JSON body into the target type: "

    @Test
    fun `only a top-level missing field of the other shape flips`() {
        val create = ProviderShapeFlip.Op.CREATE
        val update = ProviderShapeFlip.Op.UPDATE
        assertTrue(ProviderShapeFlip.shouldFlip(ProviderSchema.V1, create, 422, "${prefix}missing field `input` at line 1 column 80"))
        assertTrue(ProviderShapeFlip.shouldFlip(ProviderSchema.V1, update, 422, "${prefix}missing field `input` at line 1 column 30"))
        assertTrue(ProviderShapeFlip.shouldFlip(ProviderSchema.V2, create, 422, "${prefix}missing field `name` at line 1 column 120"))
        assertTrue(ProviderShapeFlip.shouldFlip(ProviderSchema.V2, update, 422, "${prefix}missing field `id` at line 1 column 40"))
        // A field missing INSIDE `input` is a malformed V2 request, not the wrong shape.
        assertFalse(ProviderShapeFlip.shouldFlip(ProviderSchema.V2, create, 422, "${prefix}input: missing field `name` at line 1 column 60"))
        assertFalse(ProviderShapeFlip.shouldFlip(ProviderSchema.V2, update, 422, "${prefix}input: missing field `id` at line 1 column 20"))
        assertFalse(ProviderShapeFlip.shouldFlip(ProviderSchema.V2, update, 422, "${prefix}missing field `name` at line 1 column 20"))
        assertFalse(ProviderShapeFlip.shouldFlip(ProviderSchema.V1, create, 422, "${prefix}missing field `name` at line 1 column 20"))
        assertFalse(ProviderShapeFlip.shouldFlip(ProviderSchema.V1, create, 400, "${prefix}missing field `input`"))
        assertFalse(ProviderShapeFlip.shouldFlip(ProviderSchema.V1, create, 422, null))
        assertFalse(ProviderShapeFlip.shouldFlip(ProviderSchema.V1, create, 422, "missing field `input`"))
    }

    private class Sent(val path: String, val body: String)

    private fun client(sent: MutableList<Sent>, vararg answers: Pair<HttpStatusCode, String>): CodegClient {
        val queue = answers.toMutableList()
        return CodegClient(
            "https://example.test", "tok",
            HttpClient(MockEngine { req ->
                sent += Sent(req.url.encodedPath, (req.body as io.ktor.http.content.TextContent).text)
                val (status, body) = queue.removeAt(0)
                val type = if (body.startsWith("{") || body.startsWith("[") || body == "null") "application/json" else "text/plain"
                respond(ByteReadChannel(body), status, headersOf(HttpHeaders.ContentType, type))
            }),
        )
    }

    @Test
    fun `a server reporting 0_50_0 that is already V2 takes the first provider on the retry`() = runTest {
        val sent = mutableListOf<Sent>()
        val c = client(
            sent,
            HttpStatusCode.UnprocessableEntity to "${prefix}missing field `input` at line 1 column 98",
            HttpStatusCode.OK to """{"id":1,"name":"GW","api_key_masked":"","endpoints":[],"models":[],"bound_agents":[]}""",
        )
        val form = ProviderForms.create(ProviderFormV1("GW", "https://gw/v1", "sk", AgentType.CLAUDE_CODE, null))
        val result = c.createModelProvider(form, ProviderSchema.V1)
        assertEquals(ProviderSchema.V2, result.schema)
        assertEquals(2, sent.size)
        assertEquals("""{"name":"GW","apiUrl":"https://gw/v1","apiKey":"sk","agentType":"claude_code"}""", sent[0].body)
        assertEquals(
            """{"input":{"name":"GW","apiKey":"sk","endpoints":[{"protocol":"anthropic_messages","baseUrl":"https://gw/v1"}],"models":[]}}""",
            sent[1].body,
        )
    }

    @Test
    fun `a V2 body missing a field inside input is not retried`() = runTest {
        val sent = mutableListOf<Sent>()
        val c = client(sent, HttpStatusCode.UnprocessableEntity to "${prefix}input: missing field `name` at line 1 column 60")
        val form = ProviderForms.create(ProviderFormV2("GW", "sk", listOf(ProviderEndpoint(ProviderProtocol.AnthropicMessages, "https://gw")), emptyList()))
        try {
            c.createModelProvider(form, ProviderSchema.V2)
            fail("expected the 422")
        } catch (e: ApiError.Server) {
            assertEquals(422, e.status)
        }
        assertEquals(1, sent.size)
    }

    @Test
    fun `an update reads the sessions that must reconnect`() = runTest {
        val sent = mutableListOf<Sent>()
        val c = client(sent, HttpStatusCode.OK to """{"provider":{"id":7,"name":"GW","endpoints":[]},"affectedRunningSessions":2}""")
        val update = ProviderForms.update(existing, ProviderFormV2("GW 2", "", existing.endpoints, existing.models.map { it.id }))
        assertEquals(2, c.updateModelProvider(update, ProviderSchema.V2).affectedRunningSessions)
        assertEquals("""{"input":{"id":7,"name":"GW 2"}}""", sent.single().body)
    }

    @Test
    fun `a V2 form is checked against the server's rules first`() {
        fun f(name: String = "GW", key: String = "sk", url: String = "https://gw/v1") =
            ProviderFormV2(name, key, listOf(ProviderEndpoint(ProviderProtocol.OpenAiChat, url)), emptyList())
        assertNull(ProviderForms.problem(f(), creating = true))
        assertEquals(app.codeg.android.feature.settings.ProviderFormProblem.NAME_REQUIRED, ProviderForms.problem(f(name = " "), true))
        assertEquals(app.codeg.android.feature.settings.ProviderFormProblem.API_KEY_REQUIRED, ProviderForms.problem(f(key = ""), true))
        assertNull(ProviderForms.problem(f(key = ""), creating = false))
        assertEquals(app.codeg.android.feature.settings.ProviderFormProblem.ENDPOINT_REQUIRED, ProviderForms.problem(f(url = " "), true))
        for (bad in listOf("ftp://gw", "https://", "https://gw/v1?x=1", "https://gw/#a", "https://u:p@gw/v1")) {
            assertEquals(bad, app.codeg.android.feature.settings.ProviderFormProblem.ENDPOINT_URL_INVALID, ProviderForms.problem(f(url = bad), true))
        }
    }

    @Test
    fun `a rename in a V1 editor retried as V2 sends only the name, never a one-endpoint list`() = runTest {
        // The editor opened on a V1 server, which was upgraded meanwhile; the desktop then gave
        // the provider a second endpoint. A V2 update replaces `endpoints` wholesale.
        val sent = mutableListOf<Sent>()
        val c = client(
            sent,
            HttpStatusCode.UnprocessableEntity to "${prefix}missing field `input` at line 1 column 90",
            HttpStatusCode.OK to """{"provider":{"id":1,"name":"GW 2","endpoints":[]},"affectedRunningSessions":0}""",
        )
        val v1 = decode(v1Json)[0]
        val rename = ProviderForms.update(v1, ProviderFormV1("GW 2", "https://gw/v1", "", AgentType.CLAUDE_CODE, v1.legacyModel))
        val result = c.updateModelProvider(rename, ProviderSchema.V1)
        assertEquals(ProviderSchema.V2, result.schema)
        assertEquals(2, sent.size)
        // Counterfactual: the old conversion sent `"endpoints":[{…"https://gw/v1"}]` here.
        assertEquals("""{"input":{"id":1,"name":"GW 2"}}""", sent[1].body)
    }

    @Test
    fun `an endpoint edit that has no lossless form in the other shape is not retried`() = runTest {
        val sent = mutableListOf<Sent>()
        val c = client(sent, HttpStatusCode.UnprocessableEntity to "${prefix}missing field `input` at line 1 column 90")
        val v1 = decode(v1Json)[0]
        val moved = ProviderForms.update(v1, ProviderFormV1("GW", "https://gw/v2", "", AgentType.CLAUDE_CODE, v1.legacyModel))
        try {
            c.updateModelProvider(moved, ProviderSchema.V1)
            fail("retried a lossy conversion")
        } catch (_: app.codeg.android.core.model.ProviderShapeChangedException) {
        }
        assertEquals(1, sent.size)
        // And the other way: a V2 endpoint edit is not restated as a V1 apiUrl.
        val v2Edit = ProviderForms.update(existing, ProviderFormV2("GW", "", existing.endpoints.take(1), existing.models.map { it.id }))
        assertNull(v2Edit.v1)
        val v2Rename = ProviderForms.update(existing, ProviderFormV2("GW 3", "", existing.endpoints, existing.models.map { it.id }))
        assertEquals("""{"id":7,"name":"GW 3"}""", json.encodeToString(v2Rename.v1!!))
        // A V2 create with more than V1 can hold has no V1 retry either.
        val two = ProviderForms.create(ProviderFormV2("GW", "sk", listOf(
            ProviderEndpoint(ProviderProtocol.AnthropicMessages, "https://a"), ProviderEndpoint(ProviderProtocol.Gemini, "https://g"),
        ), emptyList()))
        assertNull(two.v1)
    }

    @Test
    fun `a 422 that shows a rolled-back V1 server reopens the editor as V1`() = runTest {
        // The list once showed V2; the server was rolled back to an empty V1 one. A V2 create
        // with two endpoints has no lossless V1 form.
        val sent = mutableListOf<Sent>()
        val c = client(
            sent,
            HttpStatusCode.UnprocessableEntity to "${prefix}missing field `name` at line 1 column 150",
            HttpStatusCode.OK to """{"id":1,"name":"GW","api_url":"https://a","api_key_masked":"","agent_type":"claude_code"}""",
        )
        val caps = known("https://a", "0.50.1")
        val writes = ProviderWrites { caps }
        writes.adopt(decode(v2Json), writes.ticket())
        assertEquals(ProviderSchema.V2, writes.writeSchema())
        // The create editor opens as V2, and stays V2 while it is open.
        val open = ProviderEditorSession.open(null, writes)
        assertEquals(ProviderSchema.V2, open.schema)
        val two = ProviderForms.create(ProviderFormV2("GW", "sk", listOf(
            ProviderEndpoint(ProviderProtocol.AnthropicMessages, "https://a"), ProviderEndpoint(ProviderProtocol.Gemini, "https://g"),
        ), emptyList()))
        try {
            writes.create(c, two)
            fail("expected the shape change")
        } catch (e: app.codeg.android.core.model.ProviderShapeChangedException) {
            assertEquals(ProviderSchema.V1, e.detected)
        }
        // Exactly one request: no lossy retry.
        assertEquals(1, sent.size)
        // The list read again is empty; the shape the 422 showed is kept, even though the
        // version still says V2. Counterfactual: keeping the cached V2 reopens the V2 editor.
        writes.adopt(emptyList(), writes.ticket())
        assertEquals(ProviderSchema.V1, writes.writeSchema())
        // Counterfactual: deriving the open editor's shape from what the page learned swaps
        // the two-endpoint draft for a blank V1 form. The open one keeps its shape (and so its
        // draft and the error); the next one opens as V1.
        assertEquals(ProviderSchema.V2, open.schema)
        assertEquals(ProviderSchema.V1, ProviderEditorSession.open(null, writes).schema)
        // An existing provider's editor is in that provider's own shape.
        assertEquals(ProviderSchema.V2, ProviderEditorSession.open(existing, writes).schema)
        val result = writes.create(c, ProviderForms.create(ProviderFormV1("GW", "https://a", "sk", AgentType.CLAUDE_CODE, null)))
        assertEquals(ProviderSchema.V1, result.schema)
        assertEquals("""{"name":"GW","apiUrl":"https://a","apiKey":"sk","agentType":"claude_code"}""", sent[1].body)
    }

    // --- what a provider answer may teach -------------------------------------------------

    private fun known(url: String, version: String) = Capabilities(
        ConnectionIdentity.of("p1", url, "tok"),
        VersionStatus.Known(ServerVersion.of(version), version),
    )

    private val v1One = """[{"id":1,"name":"GW","api_url":"https://gw","api_key_masked":"","agent_type":"claude_code"}]"""

    @Test
    fun `a list read on the server selected before teaches nothing about the one there now`() {
        var caps = known("https://a", "0.50.0")
        val writes = ProviderWrites { caps }
        val ticket = writes.ticket() // A's list goes out…
        caps = known("https://b", "0.50.1") // …the user switches to an empty 0.50.1 server…
        writes.adopt(decode(v1One), ticket) // …and A's V1 list arrives late.
        // Counterfactual: learning from it opens B's Add as V1.
        assertNull(writes.schema)
        assertEquals(ProviderSchema.V2, ProviderEditorSession.open(null, writes).schema)
        // B's own (empty) list says nothing either: still the version's V2.
        writes.adopt(emptyList(), writes.ticket())
        assertEquals(ProviderSchema.V2, ProviderEditorSession.open(null, writes).schema)
    }

    @Test
    fun `a 422 answered by the server selected before teaches nothing`() = runTest {
        var caps = known("https://a", "0.50.0")
        val writes = ProviderWrites { caps }
        writes.adopt(decode(v2Json), writes.ticket())
        val sent = mutableListOf<Sent>()
        val c = CodegClient(
            "https://a", "tok",
            HttpClient(MockEngine { req ->
                sent += Sent(req.url.encodedPath, (req.body as io.ktor.http.content.TextContent).text)
                // While A answers, the user switches to an empty 0.50.1 server.
                caps = known("https://b", "0.50.1")
                respond(
                    ByteReadChannel("${prefix}missing field `name` at line 1 column 150"),
                    HttpStatusCode.UnprocessableEntity, headersOf(HttpHeaders.ContentType, "text/plain"),
                )
            }),
        )
        val two = ProviderForms.create(ProviderFormV2("GW", "sk", listOf(
            ProviderEndpoint(ProviderProtocol.AnthropicMessages, "https://a"), ProviderEndpoint(ProviderProtocol.Gemini, "https://g"),
        ), emptyList()))
        try {
            writes.create(c, two)
            fail("expected the shape change")
        } catch (_: app.codeg.android.core.model.ProviderShapeChangedException) {
        }
        assertEquals(1, sent.size)
        assertNull(writes.schema)
        writes.adopt(emptyList(), writes.ticket())
        assertEquals(ProviderSchema.V2, ProviderEditorSession.open(null, writes).schema)
    }

    @Test
    fun `a confirmed new version forgets what the old one taught, and its late answers`() {
        var caps = known("https://a", "0.50.0")
        val writes = ProviderWrites { caps }
        writes.adopt(decode(v1One), writes.ticket())
        assertEquals(ProviderSchema.V1, writes.writeSchema())
        val before = writes.ticket() // a list goes out before the upgrade…
        caps = known("https://a", "0.50.1") // …the same address is upgraded and confirmed…
        // What 0.50.0 taught is gone; the version decides until the new server says otherwise.
        assertNull(writes.schema)
        assertEquals(ProviderSchema.V2, writes.writeSchema())
        writes.adopt(decode(v1One), before) // …and the old list arrives late: ignored.
        assertEquals(ProviderSchema.V2, ProviderEditorSession.open(null, writes).schema)
        // A re-check of the same version keeps what was learned.
        writes.adopt(decode(v2Json), writes.ticket())
        caps = caps.copy(reconfirming = true)
        assertEquals(ProviderSchema.V2, writes.schema)
    }

    @Suppress("unused")
    private fun view(): ProviderView = existing
}
