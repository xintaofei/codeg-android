package app.codeg.android.feature.settings

import app.codeg.android.core.model.AcpAgentInfo
import app.codeg.android.core.model.AgentDraft
import app.codeg.android.core.model.AgentType
import app.codeg.android.core.model.ClaudeEffortLevel
import app.codeg.android.core.model.CodexAuthMode
import app.codeg.android.core.model.ProviderEndpoint
import app.codeg.android.core.model.ProviderProtocol
import app.codeg.android.core.model.ProviderSchema
import app.codeg.android.core.model.ProviderView
import app.codeg.android.core.network.CodegClient
import app.codeg.android.core.network.CodegJson
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** A detail save's two writes as they leave the client ([saveDetail], the save path itself). */
class DetailSaveBindingTest {

    private class Sent(val route: String, val body: String)

    private val sent = mutableListOf<Sent>()

    private fun client(answers: Map<String, String>) = CodegClient(
        "https://example.test", "tok",
        HttpClient(MockEngine { req ->
            val route = req.url.encodedPath.removePrefix("/api/")
            sent += Sent(route, (req.body as io.ktor.http.content.TextContent).text)
            respond(ByteReadChannel(answers[route] ?: "null"), HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
        }),
    )

    private fun row(json: String) = CodegJson.response.decodeFromString(AcpAgentInfo.serializer(), json)

    private fun body(route: String) = CodegJson.camel.parseToJsonElement(sent.single { it.route == route }.body).jsonObject

    private fun configEnv(): JsonObject {
        val configJson = body("acp_update_agent_config")["configJson"]!!.jsonPrimitive.content
        return CodegJson.camel.parseToJsonElement(configJson).jsonObject["env"]!!.jsonObject
    }

    @Test
    fun `a V1 claude bound elsewhere keeps the provider row's model through an effort-only save`() = runTest {
        // v0.50.0. The phone opened an unbound Claude with no providers at all (schema unknown);
        // the desktop then created provider 5 (model B) and bound Claude to it.
        val opened = row("""{"agent_type":"claude_code","enabled":true,"env":{},"config_json":"{}"}""")
        val draft = AgentDraft.fromAgent(opened)
        val state = AgentDetailState(
            AgentType.CLAUDE_CODE, opened, draft = draft.copy(claudeEffortLevel = ClaudeEffortLevel.HIGH).reapplied(AgentType.CLAUDE_CODE),
            original = draft, allProviders = emptyList(), providerSchema = null,
        )
        val c = client(
            mapOf(
                "acp_list_agents" to """[{"agent_type":"claude_code","enabled":true,"env":{"ANTHROPIC_MODEL":"B"},
                    "model_provider_id":5,"config_json":"{\"env\":{\"ANTHROPIC_MODEL\":\"B\"}}"}]""",
                "list_model_providers" to """[{"id":5,"name":"GW","api_url":"https://gw","api_key_masked":"",
                    "agent_type":"claude_code","model":"{\"main\":\"B\"}"}]""",
            ),
        )
        assertEquals(DetailSaveOutcome.SAVED, saveDetail(c, state, overwriteBinding = false, ::makeConfigBody))
        // The provider row was read fresh, before either write.
        assertEquals(listOf("acp_list_agents", "list_model_providers", "acp_update_agent_env", "acp_update_agent_config"), sent.map { it.route })
        val env = body("acp_update_agent_env")
        assertEquals(JsonPrimitive(5), env["modelProviderId"])
        assertEquals(JsonPrimitive("B"), env["env"]!!.jsonObject["ANTHROPIC_MODEL"])
        // Counterfactual: without resolving the V1 row's model, the patch nulls this key and
        // deletes from settings.json what the server just wrote there.
        assertEquals(JsonPrimitive("B"), configEnv()["ANTHROPIC_MODEL"])
        assertEquals(JsonNull, configEnv()["ANTHROPIC_DEFAULT_HAIKU_MODEL"])
    }

    @Test
    fun `a binding whose provider is not on the fresh list is not written at all`() = runTest {
        val opened = row("""{"agent_type":"claude_code","enabled":true,"env":{}}""")
        val draft = AgentDraft.fromAgent(opened)
        val state = AgentDetailState(AgentType.CLAUDE_CODE, opened, draft = draft.copy(claudeEffortLevel = ClaudeEffortLevel.LOW), original = draft)
        val c = client(
            mapOf(
                "acp_list_agents" to """[{"agent_type":"claude_code","enabled":true,"env":{},"model_provider_id":5}]""",
                "list_model_providers" to "[]",
            ),
        )
        try {
            saveDetail(c, state, overwriteBinding = false, ::makeConfigBody)
            fail("saved without knowing the bound model")
        } catch (_: BindingUnresolvedException) {
        }
        assertTrue(sent.none { it.route.startsWith("acp_update_") })
    }

    private val v2Responses = """[{"id":9,"name":"GW","api_key_masked":"",
        "endpoints":[{"protocol":"openai_responses","baseUrl":"https://gw/v1"}],"models":[],"bound_agents":[]}]"""

    private fun codexState(raw: String?, bound: Boolean, model: String): AgentDetailState {
        val agent = row(
            if (bound) """{"agent_type":"codex","enabled":true,"model_provider_id":9,"model_provider_protocol":"openai_responses"${raw?.let { ",\"model_provider_model\":${JsonPrimitive(it)}" } ?: ""}}"""
            else """{"agent_type":"codex","enabled":true}""",
        )
        val original = AgentDraft.fromAgent(agent)
        val draft = original.copy(
            codexAuthMode = CodexAuthMode.MODEL_PROVIDER, modelProviderId = 9,
            modelProviderProtocol = "openai_responses", model = model,
        ).reapplied(AgentType.CODEX)
        val providers = listOf(ProviderView(9, "GW", "", ProviderSchema.V2, listOf(ProviderEndpoint(ProviderProtocol.OpenAiResponses, "https://gw/v1"))))
        return AgentDetailState(AgentType.CODEX, agent, draft = draft, original = original.copy(model = if (bound) original.model else "gpt-x"),
            allProviders = providers, providerSchema = ProviderSchema.V2)
    }

    @Test
    fun `binding codex from a custom endpoint carries the slug it had`() = runTest {
        val state = codexState(raw = null, bound = false, model = "gpt-x")
        val c = client(mapOf("acp_list_agents" to """[{"agent_type":"codex","enabled":true}]""", "list_model_providers" to v2Responses))
        saveDetail(c, state, overwriteBinding = false, ::makeConfigBody)
        val env = body("acp_update_agent_env")
        assertEquals(JsonPrimitive(9), env["modelProviderId"])
        // Counterfactual: read only from the (empty) stored binding model, this is absent and a
        // V2 server binds Codex with no model.
        assertEquals(JsonPrimitive("gpt-x"), env["modelProviderModel"])
    }

    @Test
    fun `a plain-slug codex binding takes the slug edited here, a structured one stays verbatim`() = runTest {
        val plain = codexState(raw = "gpt-x", bound = true, model = "gpt-y")
        assertEquals("gpt-x", plain.original.model)
        val c1 = client(mapOf("acp_list_agents" to """[{"agent_type":"codex","enabled":true,"model_provider_id":9,
            "model_provider_protocol":"openai_responses","model_provider_model":"gpt-x"}]""", "list_model_providers" to v2Responses))
        saveDetail(c1, plain, overwriteBinding = false, ::makeConfigBody)
        assertEquals(JsonPrimitive("gpt-y"), body("acp_update_agent_env")["modelProviderModel"])

        sent.clear()
        val structured = """{"customs":[{"slug":"a","base":"a"}],"default":"a"}"""
        val state = codexState(raw = structured, bound = true, model = "typed")
        val c2 = client(mapOf("acp_list_agents" to """[{"agent_type":"codex","enabled":true,"model_provider_id":9,
            "model_provider_protocol":"openai_responses","model_provider_model":${JsonPrimitive(structured)}}]""", "list_model_providers" to v2Responses))
        saveDetail(c2, state.copy(draft = state.draft.copy(codexReasoningEffort = state.draft.codexReasoningEffort)), overwriteBinding = false, ::makeConfigBody)
        assertEquals(JsonPrimitive(structured), body("acp_update_agent_env")["modelProviderModel"])
    }

    @Test
    fun `a warning-only Codex save patches that one root line over the latest config, profiles untouched`() = runTest {
        val opened = row("""{"agent_type":"codex","enabled":true,"env":{},
            "codex_config_toml":"model = \"a\"\n\n[profiles.review]\nmodel = \"b\"\n"}""")
        val draft = AgentDraft.fromAgent(opened)
        // The switch is flipped on its own: no re-bake of the draft's config.toml.
        val state = AgentDetailState(AgentType.CODEX, opened, draft = draft.copy(codexSuppressWarning = true), original = draft)
        // Meanwhile the desktop added a profile; CRLF endings on disk.
        // `disable_response_storage = false` is the user's (codex dropped the setting; the desktop
        // keeps it, and its absence, as it is). The profile header carries a comment.
        val latest = "model = \"a\"\r\ndisable_response_storage = false\r\n\r\n[profiles.review] # mine\r\nmodel = \"b\"\r\n[profiles.fast]\r\nmodel = \"c\"\r\n"
        val c = client(mapOf("acp_list_agents" to "[" + CodegJson.request.encodeToString(
            kotlinx.serialization.json.JsonObject.serializer(),
            kotlinx.serialization.json.buildJsonObject {
                put("agent_type", JsonPrimitive("codex")); put("enabled", JsonPrimitive(true))
                put("env", JsonObject(emptyMap())); put("codex_config_toml", JsonPrimitive(latest))
            },
        ) + "]"))
        assertEquals(DetailSaveOutcome.SAVED, saveDetail(c, state, overwriteBinding = false, ::makeConfigBody))
        val toml = body("acp_update_agent_config")["codexConfigToml"]!!.jsonPrimitive.content
        // Exactly one line added, at the end of the root table; nothing else moved.
        assertEquals(
            "model = \"a\"\r\ndisable_response_storage = false\r\nsuppress_unstable_features_warning = true\r\n\r\n[profiles.review] # mine\r\nmodel = \"b\"\r\n[profiles.fast]\r\nmodel = \"c\"\r\n",
            toml,
        )
    }

    @Test
    fun `a re-bake keeps the root model and leaves a profile's alone`() {
        val draft = AgentDraft.fromAgent(row("""{"agent_type":"codex","enabled":true,"env":{},
            "codex_config_toml":"model = \"a\"\n\n[profiles.review]\nmodel = \"b\"\nmodel_reasoning_effort = \"low\"\n"}"""))
        assertEquals("a", draft.model)
        val rebaked = draft.reapplied(AgentType.CODEX).codexConfigTomlText
        // Counterfactual: reading `model` in any section made every patch write "b" to the root.
        val root = rebaked.substringBefore("[")
        assertTrue(root, "model = \"a\"" in root && "\"b\"" !in root)
        assertTrue("[profiles.review]\nmodel = \"b\"" in rebaked)
    }

    @Test
    fun `a warning-only save to a file without disable_response_storage adds only the switch`() = runTest {
        val opened = row("""{"agent_type":"codex","enabled":true,"env":{},"codex_config_toml":"model = \"a\"\n"}""")
        val draft = AgentDraft.fromAgent(opened)
        val state = AgentDetailState(AgentType.CODEX, opened, draft = draft.copy(codexSuppressWarning = true), original = draft)
        val c = client(mapOf("acp_list_agents" to """[{"agent_type":"codex","enabled":true,"env":{},"codex_config_toml":"model = \"a\"\n"}]"""))
        saveDetail(c, state, overwriteBinding = false, ::makeConfigBody)
        assertEquals(
            "model = \"a\"\nsuppress_unstable_features_warning = true\n",
            body("acp_update_agent_config")["codexConfigToml"]!!.jsonPrimitive.content,
        )
    }

    @Test
    fun `an ordinary Codex save neither adds nor overwrites disable_response_storage`() = runTest {
        for ((file, kept) in listOf("model = \"a\"\n" to null, "model = \"a\"\ndisable_response_storage = false\n" to "disable_response_storage = false")) {
            sent.clear()
            val opened = row(CodegJson.request.encodeToString(
                JsonObject.serializer(),
                kotlinx.serialization.json.buildJsonObject {
                    put("agent_type", JsonPrimitive("codex")); put("enabled", JsonPrimitive(true))
                    put("env", JsonObject(emptyMap())); put("codex_config_toml", JsonPrimitive(file))
                },
            ))
            val draft = AgentDraft.fromAgent(opened)
            // A structured edit (the model) — the full rebuild path, not the warning-only one.
            val state = AgentDetailState(AgentType.CODEX, opened, draft = draft.copy(model = "b").reapplied(AgentType.CODEX), original = draft)
            val c = client(mapOf("acp_list_agents" to "[" + CodegJson.request.encodeToString(JsonObject.serializer(), CodegJson.camel.parseToJsonElement(
                CodegJson.request.encodeToString(JsonObject.serializer(), kotlinx.serialization.json.buildJsonObject {
                    put("agent_type", JsonPrimitive("codex")); put("enabled", JsonPrimitive(true))
                    put("env", JsonObject(emptyMap())); put("codex_config_toml", JsonPrimitive(file))
                }),
            ).jsonObject) + "]"))
            saveDetail(c, state, overwriteBinding = false, ::makeConfigBody)
            val toml = body("acp_update_agent_config")["codexConfigToml"]!!.jsonPrimitive.content
            assertTrue(toml, "model = \"b\"" in toml)
            if (kept == null) assertTrue(toml, "disable_response_storage" !in toml)
            else assertTrue(toml, kept in toml && "disable_response_storage = true" !in toml)
        }
    }

    @Test
    fun `a Grok save refused for an unterminated live config toml writes nothing at all`() = runTest {
        val opened = row("""{"agent_type":"grok","enabled":true,"env":{"XAI_API_KEY":"old"},"grok_config_toml":"[ui]\npermission_mode = \"ask\"\n"}""")
        val draft = AgentDraft.fromAgent(opened)
        val edited = draft.copy(apiKey = "new-key", grokReasoningEffort = "high").reapplied(AgentType.GROK)
        val state = AgentDetailState(AgentType.GROK, opened, draft = edited, original = draft)
        // Meanwhile the live file gained a value that is never closed.
        val c = client(mapOf("acp_list_agents" to """[{"agent_type":"grok","enabled":true,"env":{"XAI_API_KEY":"old"},
            "grok_config_toml":"[ui]\npermission_mode = [\n[session]\nx = 1\n"}]"""))
        try {
            saveDetail(c, state, overwriteBinding = false, ::makeConfigBody)
            fail("expected the save to be refused")
        } catch (_: app.codeg.android.core.model.TomlUnterminatedException) {
        }
        // Counterfactual: built after the env write, the key would already be on the server.
        assertEquals(listOf("acp_list_agents"), sent.map { it.route })
    }

    @Test
    fun `a Codex warning switch refused for an unterminated file writes nothing at all`() = runTest {
        val toml = "model = [\n"
        val opened = row("""{"agent_type":"codex","enabled":true,"env":{},"codex_config_toml":"$toml"}""")
        val draft = AgentDraft.fromAgent(opened)
        val state = AgentDetailState(AgentType.CODEX, opened, draft = draft.copy(codexSuppressWarning = true), original = draft)
        val c = client(mapOf("acp_list_agents" to """[{"agent_type":"codex","enabled":true,"env":{},"codex_config_toml":"$toml"}]"""))
        try {
            saveDetail(c, state, overwriteBinding = false, ::makeConfigBody)
            fail("expected the save to be refused")
        } catch (_: app.codeg.android.core.model.TomlUnterminatedException) {
        }
        assertEquals(listOf("acp_list_agents"), sent.map { it.route })
    }
}
