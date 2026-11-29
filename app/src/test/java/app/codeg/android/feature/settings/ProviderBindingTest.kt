package app.codeg.android.feature.settings

import app.codeg.android.core.model.AcpAgentInfo
import app.codeg.android.core.model.AgentDraft
import app.codeg.android.core.model.AgentType
import app.codeg.android.core.model.BindingModelKeys
import app.codeg.android.core.model.ClaudeAuthMode
import app.codeg.android.core.model.ClaudeSlots
import app.codeg.android.core.model.JsonConfig
import app.codeg.android.core.model.ProviderBinding
import app.codeg.android.core.model.ProviderBindingArgs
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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The provider binding on agent writes (sync plan §3.6, appendix A §3.3, §4.3): the rule table,
 * the toggle that must send the freshly re-read row's binding, and the detail save's one final
 * binding, from which both of its writes take the model keys.
 */
class ProviderBindingTest {

    private fun v2(id: Int, vararg protocols: ProviderProtocol) =
        ProviderView(id, "P$id", "", ProviderSchema.V2, protocols.map { ProviderEndpoint(it, "https://p$id/${it.wire}") })

    private fun v1(id: Int, agent: AgentType, model: String?) = ProviderView(
        id, "L$id", "", ProviderSchema.V1,
        listOfNotNull(ProviderBinding.legacyProtocol(agent)?.let { ProviderEndpoint(it, "https://l$id") }),
        legacyAgentType = agent, legacyModel = model, legacyApiUrl = "https://l$id",
    )

    // --- the rule table -----------------------------------------------------------------

    @Test
    fun `the rule table matches provider_binding_rs`() {
        assertEquals(listOf(ProviderProtocol.AnthropicMessages), ProviderBinding.bindingProtocols(AgentType.CLAUDE_CODE))
        assertEquals(listOf(ProviderProtocol.OpenAiResponses), ProviderBinding.bindingProtocols(AgentType.CODEX))
        assertEquals(listOf(ProviderProtocol.Gemini), ProviderBinding.bindingProtocols(AgentType.GEMINI))
        assertEquals(listOf(ProviderProtocol.OpenAiChat, ProviderProtocol.Gemini), ProviderBinding.bindingProtocols(AgentType.ANTIGRAVITY))
        assertEquals(listOf(ProviderProtocol.AnthropicMessages), ProviderBinding.bindingProtocols(AgentType.DEEPSEEK))
        for (none in listOf(AgentType.OPEN_CODE, AgentType.MINIMAX_CODE, AgentType.CLINE)) {
            assertTrue(none.wire, !ProviderBinding.acceptsProvider(none))
        }
        assertEquals(setOf(AgentType.CLAUDE_CODE, AgentType.DEEPSEEK), ProviderBinding.agentsTalking(ProviderProtocol.AnthropicMessages).toSet())
    }

    @Test
    fun `the picker offers providers by the formats they serve`() {
        val providers = listOf(
            v2(1, ProviderProtocol.OpenAiChat),
            v2(2, ProviderProtocol.AnthropicMessages, ProviderProtocol.Gemini),
            v1(3, AgentType.CLAUDE_CODE, null),
            v1(4, AgentType.CODEX, null),
        )
        assertEquals(listOf(2, 3), ProviderBinding.compatibleProviders(AgentType.CLAUDE_CODE, providers).map { it.id })
        assertEquals(listOf(4), ProviderBinding.compatibleProviders(AgentType.CODEX, providers).map { it.id })
        assertEquals(listOf(1, 2), ProviderBinding.compatibleProviders(AgentType.ANTIGRAVITY, providers).map { it.id })
    }

    @Test
    fun `the format is the stored one while still served, else the agent's first served`() {
        val both = v2(1, ProviderProtocol.Gemini, ProviderProtocol.OpenAiChat)
        assertEquals(ProviderProtocol.Gemini, ProviderBinding.effectiveProtocol(AgentType.ANTIGRAVITY, both, "gemini"))
        // Antigravity prefers Chat Completions.
        assertEquals(ProviderProtocol.OpenAiChat, ProviderBinding.effectiveProtocol(AgentType.ANTIGRAVITY, both, null))
        val chatOnly = v2(2, ProviderProtocol.OpenAiChat)
        assertEquals(ProviderProtocol.OpenAiChat, ProviderBinding.effectiveProtocol(AgentType.ANTIGRAVITY, chatOnly, "gemini"))
        assertEquals(ProviderProtocol.OpenAiChat, ProviderBinding.effectiveProtocol(AgentType.ANTIGRAVITY, chatOnly, "bedrock_converse"))
        assertNull(ProviderBinding.effectiveProtocol(AgentType.CLAUDE_CODE, chatOnly, null))
        assertNull(ProviderBinding.effectiveProtocol(AgentType.CLAUDE_CODE, null, "anthropic_messages"))
    }

    // --- model values -----------------------------------------------------------------

    @Test
    fun `claude's slots merge onto the stored JSON, keeping what this app does not edit`() {
        val raw = """{"main":"old","haiku":"h","customOption":"gw/x","pickerModels":["a","b"],"future":1}"""
        val merged = ClaudeSlots.merge(raw, ClaudeSlots(main = "glm", opus = "o", fable = "f"))!!
        val obj = CodegJson.camel.parseToJsonElement(merged) as JsonObject
        assertEquals(JsonPrimitive("glm"), obj["main"])
        assertNull(obj["haiku"]) // a blank slot removes its key
        assertEquals(JsonPrimitive("o"), obj["opus"])
        assertEquals(JsonPrimitive("f"), obj["fable"])
        assertEquals(JsonPrimitive("gw/x"), obj["customOption"])
        assertEquals("""["a","b"]""", obj["pickerModels"].toString())
        assertEquals("1", obj["future"].toString())
        assertNull(ClaudeSlots.merge(null, ClaudeSlots()))
        assertNull(ClaudeSlots.merge("""{"main":"x"}""", ClaudeSlots()))
    }

    @Test
    fun `bindingModel follows the rule table`() {
        val d = AgentDraft(
            bindingModelRaw = """{"main":"a","pickerModels":["p"]}""",
            claudeMainModel = "b", model = " gem-2 ",
        )
        assertEquals("""{"main":"b","pickerModels":["p"]}""", bindingModel(AgentType.CLAUDE_CODE, d, ProviderSchema.V2))
        assertEquals("gem-2", bindingModel(AgentType.GEMINI, d, ProviderSchema.V2))
        assertNull(bindingModel(AgentType.GEMINI, d.copy(model = " "), ProviderSchema.V2))
        val codex = """{"customs":[{"slug":"x","base":"x"}],"default":"x"}"""
        assertEquals(codex, bindingModel(AgentType.CODEX, d.copy(bindingModelRaw = codex), ProviderSchema.V2))
        assertEquals("lv", bindingModel(AgentType.ANTIGRAVITY, d.copy(bindingModelRaw = "lv"), ProviderSchema.V2))
        // A V1 binding has no model (the server takes the provider row's).
        assertNull(bindingModel(AgentType.CLAUDE_CODE, d, ProviderSchema.V1))
    }

    @Test
    fun `the binding-managed keys are the server's parse_provider_model`() {
        val claude = BindingModelKeys.of(AgentType.CLAUDE_CODE, """{"main":"m","fable":"f","customOptionName":"N"}""")
        assertEquals(9, claude.size)
        assertEquals("m", claude["ANTHROPIC_MODEL"])
        assertEquals("f", claude["ANTHROPIC_DEFAULT_FABLE_MODEL"])
        assertEquals("N", claude["ANTHROPIC_CUSTOM_MODEL_OPTION_NAME"])
        assertNull(claude["ANTHROPIC_DEFAULT_HAIKU_MODEL"])
        assertTrue(BindingModelKeys.of(AgentType.CLAUDE_CODE, null).values.all { it == null })
        assertEquals(mapOf("GEMINI_MODEL" to "g"), BindingModelKeys.of(AgentType.GEMINI, " g "))
        assertEquals(mapOf("DEEPSEEK_ACP_MODEL" to null), BindingModelKeys.of(AgentType.DEEPSEEK, ""))
        assertEquals(mapOf("AGY_ACP_DEFAULT_MODEL" to "d"), BindingModelKeys.of(AgentType.ANTIGRAVITY, """{"default":"d","models":[]}"""))
        assertEquals("x", BindingModelKeys.codexDefaultSlug("""{"customs":[{"slug":"x"}]}"""))
        assertEquals("y", BindingModelKeys.codexDefaultSlug("""{"customs":[{"slug":"x"}],"default":"y"}"""))
        assertEquals("plain-slug", BindingModelKeys.codexDefaultSlug("plain-slug"))
    }

    // --- the toggle -------------------------------------------------------------------

    private fun row(model: String, protocol: String = "anthropic_messages") =
        """{"agent_type":"claude_code","name":"Claude Code","available":true,"enabled":true,"sort_order":0,
            "env":{"B":"2","A":"1"},"model_provider_id":7,"model_provider_protocol":"$protocol",
            "model_provider_model":${JsonPrimitive(model)}}"""

    @Test
    fun `a toggle re-reads the row and sends its binding byte for byte`() = runTest {
        // The phone loaded model A; the desktop then bound B. The phone toggles without
        // refreshing: what goes out must be B, exactly as the server has it now.
        val stale = CodegJson.response.decodeFromString(AcpAgentInfo.serializer(), row("""{"main":"A"}"""))
        val latestModel = """{"main":"glm","customOption":"x"}"""
        val paths = mutableListOf<String>()
        val bodies = mutableListOf<String>()
        val answers = mutableListOf("[${row(latestModel)}]", "null")
        val c = CodegClient(
            "https://example.test", "tok",
            HttpClient(MockEngine { req ->
                paths += req.url.encodedPath
                bodies += (req.body as io.ktor.http.content.TextContent).text
                respond(ByteReadChannel(answers.removeAt(0)), HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
            }),
        )
        c.writeToggle(stale.agentType, enabled = false)
        assertEquals(listOf("/api/acp_list_agents", "/api/acp_update_agent_env"), paths)
        // Counterfactual: built from the stale row this carries {"main":"A"}; without the
        // protocol and model it would make a V2 server drop the model altogether.
        assertEquals(
            """{"agentType":"claude_code","enabled":false,"env":{"B":"2","A":"1"},"modelProviderId":7,""" +
                """"modelProviderProtocol":"anthropic_messages","modelProviderModel":"{\"main\":\"glm\",\"customOption\":\"x\"}"}""",
            bodies[1],
        )
    }

    @Test
    fun `an antigravity row keeps its gemini format and levels, a V1 row sends only its id`() {
        val agy = CodegJson.response.decodeFromString(
            AcpAgentInfo.serializer(),
            """{"agent_type":"antigravity","model_provider_id":3,"model_provider_protocol":"gemini",
                "model_provider_model":"{\"default\":\"g\",\"models\":[{\"id\":\"g\",\"levels\":[\"high\"]}]}"}""",
        )
        assertEquals(ProviderBindingArgs(3, "gemini", """{"default":"g","models":[{"id":"g","levels":["high"]}]}"""), ProviderBindingArgs.of(agy))
        val legacy = CodegJson.response.decodeFromString(AcpAgentInfo.serializer(), """{"agent_type":"claude_code","model_provider_id":1}""")
        assertEquals(ProviderBindingArgs(1, null, null), ProviderBindingArgs.of(legacy))
        val unbound = CodegJson.response.decodeFromString(AcpAgentInfo.serializer(), """{"agent_type":"claude_code","model_provider_protocol":"x"}""")
        assertEquals(ProviderBindingArgs.NONE, ProviderBindingArgs.of(unbound))
    }

    // --- the detail save --------------------------------------------------------------

    private val a = ProviderBindingArgs(7, "anthropic_messages", """{"main":"A"}""")
    private val b = ProviderBindingArgs(7, "anthropic_messages", """{"main":"B"}""")
    private val mine = ProviderBindingArgs(7, "anthropic_messages", """{"main":"C"}""")

    @Test
    fun `an untouched binding is the row's latest, a touched one is the draft's or a conflict`() {
        assertEquals(BindingDecision.Write(b), decideBinding(opened = a, latest = b, original = a, draft = a, overwrite = false))
        assertEquals(BindingDecision.Write(mine), decideBinding(opened = a, latest = a, original = a, draft = mine, overwrite = false))
        assertEquals(BindingDecision.Conflict, decideBinding(opened = a, latest = b, original = a, draft = mine, overwrite = false))
        assertEquals(BindingDecision.Write(mine), decideBinding(opened = a, latest = b, original = a, draft = mine, overwrite = true))
    }

    @Test
    fun `an unbound claude bound elsewhere to B saves with B, keys and all`() {
        // The phone opened an unbound Claude; the desktop bound it to B; the phone changed only
        // the reasoning effort. The final binding is B, and the patch's model keys are B's.
        val opened = ProviderBindingArgs.NONE
        val decision = decideBinding(opened, latest = b, original = opened, draft = opened, overwrite = false)
        assertEquals(BindingDecision.Write(b), decision)
        val patch = configWithBindingModel("""{"effortLevel":"high"}""", AgentType.CLAUDE_CODE, boundModelValue(b, ProviderSchema.V2, emptyList()))
        val env = JsonConfig.parse(patch!!).config["env"] as JsonObject
        assertEquals(JsonPrimitive("B"), env["ANTHROPIC_MODEL"])
        assertEquals(JsonNull, env["ANTHROPIC_DEFAULT_HAIKU_MODEL"])
    }

    @Test
    fun `on a V1 server claude's model keys come from the bound provider row, not from nothing`() {
        // V1 bindings carry no model: the server bound with the provider row's model B. A
        // patch deleting the keys would erase what the server just wrote to settings.json.
        val binding = ProviderBindingArgs(5, null, null)
        val model = boundModelValue(binding, ProviderSchema.V1, listOf(v1(5, AgentType.CLAUDE_CODE, """{"main":"B"}""")))
        assertEquals("""{"main":"B"}""", model)
        val original = """{"env":{"ANTHROPIC_MODEL":"B","OTHER":"keep"}}"""
        // The linked draft scrubs the model from the draft's copy (merge: removed → null)…
        val draftPatch = """{"env":{"ANTHROPIC_MODEL":null,"OTHER":"keep"}}"""
        assertTrue(original.isNotEmpty())
        val patch = configWithBindingModel(draftPatch, AgentType.CLAUDE_CODE, model)
        val env = JsonConfig.parse(patch!!).config["env"] as JsonObject
        // …and the final binding writes it back as B.
        assertEquals(JsonPrimitive("B"), env["ANTHROPIC_MODEL"])
        assertEquals(JsonPrimitive("keep"), env["OTHER"])
        assertEquals("B", envWithBindingModel(mapOf("ANTHROPIC_MODEL" to "stale"), AgentType.CLAUDE_CODE, model)["ANTHROPIC_MODEL"])
    }

    @Test
    fun `a gemini binding changed to B writes B over a stale local model`() {
        // ~/.gemini/settings.json has env.GEMINI_MODEL = A, which would override the binding
        // at launch; the panel never saw it (an original without it nulls nothing).
        val patch = configWithBindingModel("""{"general":{"x":1}}""", AgentType.GEMINI, "B")
        assertEquals(JsonPrimitive("B"), (JsonConfig.parse(patch!!).config["env"] as JsonObject)["GEMINI_MODEL"])
        val cleared = configWithBindingModel(null, AgentType.GEMINI, null)
        assertEquals(JsonNull, (JsonConfig.parse(cleared!!).config["env"] as JsonObject)["GEMINI_MODEL"])
        // Codex's files go through the server's coordinator: its config.json is left alone.
        assertEquals("{}", configWithBindingModel("{}", AgentType.CODEX, "x"))
    }

    @Test
    fun `the draft's binding is the provider, its served format and the model value`() {
        val draft = AgentDraft(
            modelProviderId = 2, modelProviderProtocol = "openai_chat",
            claudeAuthMode = ClaudeAuthMode.MODEL_PROVIDER, claudeMainModel = "m",
        )
        val binding = draftBinding(AgentType.CLAUDE_CODE, draft, listOf(v2(2, ProviderProtocol.AnthropicMessages)), ProviderSchema.V2)
        assertEquals(ProviderBindingArgs(2, "anthropic_messages", """{"main":"m"}"""), binding)
        assertEquals(ProviderBindingArgs.NONE, draftBinding(AgentType.CLAUDE_CODE, draft.copy(modelProviderId = null), emptyList(), ProviderSchema.V2))
    }

    @Test
    fun `a V2 claude binding opens with the binding's slots, unbound with the env's`() {
        val bound = CodegJson.response.decodeFromString(
            AcpAgentInfo.serializer(),
            """{"agent_type":"claude_code","env":{"ANTHROPIC_MODEL":"env-model"},"model_provider_id":7,
                "model_provider_protocol":"anthropic_messages","model_provider_model":"{\"main\":\"bound\",\"fable\":\"f\"}"}""",
        )
        val draft = AgentDraft.fromAgent(bound)
        assertEquals("bound", draft.claudeMainModel)
        assertEquals("f", draft.claudeDefaultFableModel)
        assertEquals("""{"main":"bound","fable":"f"}""", draft.bindingModelRaw)
        // Nothing edited: the draft's binding is what the row stores (so a save keeps the latest).
        val providers = listOf(v2(7, ProviderProtocol.AnthropicMessages))
        assertEquals(
            draftBinding(AgentType.CLAUDE_CODE, draft, providers, ProviderSchema.V2).model?.let { ClaudeSlots.of(it) },
            ClaudeSlots(main = "bound", fable = "f"),
        )
        val unbound = AgentDraft.fromAgent(bound.copy(modelProviderId = null))
        assertEquals("env-model", unbound.claudeMainModel)
    }
}
