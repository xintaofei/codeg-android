package app.codeg.android.feature.settings

import app.codeg.android.core.model.AgentType
import app.codeg.android.core.model.CreateModelProviderV2Body
import app.codeg.android.core.model.ListProviderModelsBody
import app.codeg.android.core.model.ModelProviderInfo
import app.codeg.android.core.model.ProviderEndpoint
import app.codeg.android.core.model.ProviderEndpointInUseException
import app.codeg.android.core.model.ProviderInUseException
import app.codeg.android.core.model.ProviderModelEntry
import app.codeg.android.core.model.ProviderModelsKeySource
import app.codeg.android.core.model.ProviderModelsParams
import app.codeg.android.core.model.ProviderModelsProtocol
import app.codeg.android.core.model.ProviderPresets
import app.codeg.android.core.model.ProviderProtocol
import app.codeg.android.core.model.UpdateModelProviderV2Body
import app.codeg.android.core.network.CodegJson
import app.codeg.android.core.network.KnownError
import app.codeg.android.core.network.knownError
import kotlinx.serialization.builtins.ListSerializer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The provider page's second round (sync plan A §8 row 4): the desktop's 15 templates, the
 * template a save carries, fetched model metadata, the saved-key model list, and the local
 * checks a delete or endpoint edit gets from `bound_agents` before anything is sent.
 */
class ProviderTemplatesTest {

    private val json = CodegJson.request

    private val existing = CodegJson.camel.decodeFromString(
        ListSerializer(ModelProviderInfo.serializer()),
        """[{"id":7,"name":"GW","api_key_masked":"","preset_id":"zhipu",
            "endpoints":[{"protocol":"anthropic_messages","baseUrl":"https://open.bigmodel.cn/api/anthropic"},
                         {"protocol":"gemini","baseUrl":"https://g"}],
            "models":[{"id":"glm-5.2","name":"GLM 5.2","contextWindow":200000}],
            "bound_agents":[{"agentType":"claude_code","protocol":"anthropic_messages"},{"agentType":"antigravity","protocol":"gemini"}]}]""",
    ).single().toView()

    @Test
    fun `the 15 templates are the desktop's, by id and in its order`() {
        assertEquals(
            listOf(
                "anthropic", "openai", "gemini", "deepseek", "moonshot-cn", "moonshot", "zhipu", "zai",
                "bailian", "qwen", "minimax-cn", "minimax", "openrouter", "siliconflow-cn", "siliconflow",
            ),
            ProviderPresets.ALL.map { it.id },
        )
        for (p in ProviderPresets.ALL) {
            assertTrue(p.id, p.endpoints.isNotEmpty() && p.endpoints.all { ProviderForms.isValidBaseUrl(it.baseUrl) })
            assertEquals(p.id, p.endpoints.size, p.endpoints.map { it.protocol }.distinct().size)
            assertTrue(p.id, p.keysUrl.startsWith("https://"))
        }
        assertEquals("https://open.bigmodel.cn/api/paas/v4", ProviderPresets.find("zhipu")!!.endpoints.single { it.protocol == ProviderProtocol.OpenAiChat }.baseUrl)
        assertNull(ProviderPresets.find("bedrock"))
        assertNull(ProviderPresets.find(""))
    }

    @Test
    fun `a create from a template carries its id and, being more than V1 holds, no V1 retry`() {
        val zhipu = ProviderPresets.find("zhipu")!!
        val create = ProviderForms.create(ProviderFormV2("Zhipu GLM", "sk", zhipu.endpoints.take(1), emptyList(), PresetChoice("zhipu")))
        assertEquals(
            """{"input":{"name":"Zhipu GLM","apiKey":"sk","endpoints":[{"protocol":"anthropic_messages","baseUrl":"https://open.bigmodel.cn/api/anthropic"}],"models":[],"presetId":"zhipu"}}""",
            json.encodeToString(CreateModelProviderV2Body.serializer(), CreateModelProviderV2Body(create.v2!!)),
        )
        assertNull(create.v1)
        // Custom: no presetId at all.
        val custom = ProviderForms.create(ProviderFormV2("GW", "sk", zhipu.endpoints.take(1), emptyList(), PresetChoice(null)))
        assertTrue("presetId" !in json.encodeToString(CreateModelProviderV2Body.serializer(), CreateModelProviderV2Body(custom.v2!!)))
    }

    @Test
    fun `an edit sends the template only when it changed, and Custom clears it`() {
        fun body(choice: PresetChoice?) = json.encodeToString(
            UpdateModelProviderV2Body.serializer(),
            UpdateModelProviderV2Body(ProviderForms.update(existing, ProviderFormV2("GW", "", existing.endpoints, listOf("glm-5.2"), choice)).v2!!),
        )
        assertEquals("""{"input":{"id":7}}""", body(PresetChoice("zhipu")))
        // A form that says nothing about the template keeps it.
        assertEquals("""{"input":{"id":7}}""", body(null))
        assertEquals("""{"input":{"id":7,"presetId":""}}""", body(PresetChoice(null)))
        assertEquals("""{"input":{"id":7,"presetId":"zai"}}""", body(PresetChoice("zai")))
        // A template change has no V1 form: no retry.
        assertNull(ProviderForms.update(existing, ProviderFormV2("GW", "", existing.endpoints, listOf("glm-5.2"), PresetChoice(null))).v1)
    }

    @Test
    fun `an added model takes what the fetch said about it, a kept one what the server holds`() {
        val known = listOf(ProviderModelEntry("glm-5.2", "other name", 1), ProviderModelEntry("glm-6", "GLM 6", 400000))
        val update = ProviderForms.update(existing, ProviderFormV2("GW", "", existing.endpoints, listOf("glm-5.2", "glm-6", "x"), PresetChoice("zhipu"), known))
        assertEquals(
            """{"input":{"id":7,"models":[{"id":"glm-5.2","name":"GLM 5.2","contextWindow":200000},{"id":"glm-6","name":"GLM 6","contextWindow":400000},{"id":"x"}]}}""",
            json.encodeToString(UpdateModelProviderV2Body.serializer(), UpdateModelProviderV2Body(update.v2!!)),
        )
    }

    @Test
    fun `a saved provider's models are listed with its stored key, a typed one winning`() {
        fun body(source: ProviderModelsKeySource) = json.encodeToString(
            ListProviderModelsBody.serializer(),
            ListProviderModelsBody(ProviderModelsParams(ProviderModelsProtocol.ANTHROPIC, "https://gw", source)),
        )
        assertEquals(
            """{"params":{"protocol":"anthropic","baseUrl":"https://gw","keySource":{"providerId":7,"kind":"provider"}}}""",
            body(ProviderModelsKeySource(7)),
        )
        assertEquals(
            """{"params":{"protocol":"anthropic","baseUrl":"https://gw","keySource":{"providerId":7,"apiKey":"sk-new","kind":"provider"}}}""",
            body(ProviderModelsKeySource(7, "sk-new")),
        )
    }

    @Test
    fun `an endpoint edit is refused here only when a bound agent is left no format it talks`() {
        val anthropicOnly = existing.endpoints.filter { it.protocol == ProviderProtocol.AnthropicMessages }
        // Antigravity loses Gemini but talks nothing else here.
        assertEquals(listOf(AgentType.ANTIGRAVITY), ProviderForms.agentsLosingEveryFormat(existing, anthropicOnly))
        // Gemini → OpenAI Chat at the same URL: Antigravity talks both, so it moves (ab8582659).
        val moved = listOf(existing.endpoints[0], ProviderEndpoint(ProviderProtocol.OpenAiChat, "https://g"))
        assertTrue(ProviderForms.agentsLosingEveryFormat(existing, moved).isEmpty())
        // Claude's only format gone.
        assertEquals(listOf(AgentType.CLAUDE_CODE), ProviderForms.agentsLosingEveryFormat(existing, moved.drop(1)))
        // A row typed blank does not count as served.
        assertEquals(
            listOf(AgentType.CLAUDE_CODE),
            ProviderForms.agentsLosingEveryFormat(existing, listOf(ProviderEndpoint(ProviderProtocol.AnthropicMessages, " "), moved[1])),
        )
    }

    @Test
    fun `the local refusals say what the server's would`() {
        assertEquals(
            KnownError.ProviderInUse("Claude Code, Google Antigravity"),
            ProviderInUseException(listOf(AgentType.CLAUDE_CODE, AgentType.ANTIGRAVITY)).knownError(),
        )
        assertEquals(KnownError.ProviderEndpointInUse("Claude Code"), ProviderEndpointInUseException(listOf(AgentType.CLAUDE_CODE)).knownError())
    }

    @Test
    fun `the saved key fits only a URL the provider is saved with`() {
        assertTrue(ProviderForms.savedKeyFits(existing, "https://open.bigmodel.cn/api/anthropic"))
        assertTrue(ProviderForms.savedKeyFits(existing, " HTTPS://open.bigmodel.cn/api/anthropic/ "))
        // A template's other vendor, or a typed URL: never the saved key.
        assertTrue(!ProviderForms.savedKeyFits(existing, "https://api.deepseek.com/anthropic"))
        assertTrue(!ProviderForms.savedKeyFits(existing, ""))
        // Only the scheme and host are case-insensitive; the path is not.
        assertTrue(ProviderForms.savedKeyFits(existing, "https://OPEN.BIGMODEL.CN/api/anthropic"))
        assertTrue(!ProviderForms.savedKeyFits(existing, "https://open.bigmodel.cn/API/anthropic"))
    }

    @Test
    fun `the URL is compared by parts - trailing slashes off the path only, query and port exact`() {
        fun view(url: String) = existing.copy(endpoints = listOf(ProviderEndpoint(ProviderProtocol.AnthropicMessages, url)))
        assertTrue(ProviderForms.savedKeyFits(view("https://gw/v1?tenant=team"), "https://GW/v1/?tenant=team"))
        // The server keeps the query when it fetches: a slash there is another URL.
        assertTrue(!ProviderForms.savedKeyFits(view("https://gw/v1?tenant=team"), "https://gw/v1?tenant=team/"))
        assertTrue(!ProviderForms.savedKeyFits(view("https://gw/v1?tenant=team"), "https://gw/v1?tenant=Team"))
        assertTrue(!ProviderForms.savedKeyFits(view("https://gw/v1"), "https://gw:8443/v1"))
        assertTrue(!ProviderForms.savedKeyFits(view("https://gw/v1"), "https://gw/v1#x"))
        assertTrue(!ProviderForms.savedKeyFits(view("https://gw/v1"), "not a url"))
    }

    @Test
    fun `an internationalized host fits as saved, and never by folding`() {
        fun view(url: String) = existing.copy(endpoints = listOf(ProviderEndpoint(ProviderProtocol.AnthropicMessages, url)))
        // No parser reads this host: the unchanged saved URL must still pass.
        assertTrue(ProviderForms.savedKeyFits(view("https://模型.example/v1"), "https://模型.example/v1"))
        assertTrue(ProviderForms.savedKeyFits(view("https://模型.example/v1"), " https://模型.example/v1/ "))
        // No IDN folding: Codeg treats these as other hosts, so the saved key does not go there.
        assertTrue(!ProviderForms.savedKeyFits(view("https://faß.example/v1"), "https://fass.example/v1"))
        assertTrue(!ProviderForms.savedKeyFits(view("https://模型.example/v1"), "https://" + java.net.IDN.toASCII("模型") + ".example/v1"))
        assertTrue(!ProviderForms.savedKeyFits(view("https://模型.example/v1"), "https://其他.example/v1"))
        assertTrue(!ProviderForms.savedKeyFits(view("https://模型.example/v1?t=a"), "https://模型.example/v1?t=a/"))
        // An ASCII host still compares in any case.
        assertTrue(ProviderForms.savedKeyFits(view("https://gw.example/v1"), "https://GW.Example/v1"))
    }

    @Test
    fun `a backslash ends the host as the server's URL parser reads it, and paths compare exactly`() {
        fun view(url: String) = existing.copy(endpoints = listOf(ProviderEndpoint(ProviderProtocol.AnthropicMessages, url)))
        // WHATWG: `\` is a path separator for http(s) — the host is `gw.example` either way.
        assertTrue(!ProviderForms.savedKeyFits(view("https://gw.example\\TeamA/v1"), "https://gw.example\\teama/v1"))
        assertTrue(!ProviderForms.savedKeyFits(view("https://gw.example/TeamA/v1"), "https://gw.example\\teama/v1"))
        assertTrue(ProviderForms.savedKeyFits(view("https://gw.example\\TeamA/v1"), "https://GW.example\\TeamA/v1"))
        // Code unit by code unit: no Unicode normalization of the path or query (é vs e + ◌́).
        assertTrue(!ProviderForms.savedKeyFits(view("https://gw.example/caf\u00e9"), "https://gw.example/cafe\u0301"))
        assertTrue(!ProviderForms.savedKeyFits(view("https://gw.example/v1?q=\u00e9"), "https://gw.example/v1?q=e\u0301"))
    }

    @Test
    fun `a V1 model picked from a fetched list is Claude's main slot, or the plain id`() {
        assertEquals("""{"main":"glm-6","haiku":"h"}""".let { CodegJson.camel.parseToJsonElement(it) },
            CodegJson.camel.parseToJsonElement(ProviderForms.legacyModelPicking(AgentType.CLAUDE_CODE, """{"main":"old","haiku":"h"}""", "glm-6")))
        assertEquals("""{"main":"glm-6"}""", ProviderForms.legacyModelPicking(AgentType.CLAUDE_CODE, "", "glm-6"))
        assertEquals("gpt-5", ProviderForms.legacyModelPicking(AgentType.CODEX, "old", "gpt-5"))
        // A structured Codex model list is kept whole: a pick never turns it into a slug (U2).
        val structured = """{"customs":[{"slug":"a","base":"gpt-5"}],"catalog":{"url":"https://c"},"default":"a"}"""
        assertTrue(ProviderForms.legacyModelIsStructured(AgentType.CODEX, structured))
        assertEquals(structured, ProviderForms.legacyModelPicking(AgentType.CODEX, structured, "gpt-5"))
    }
}
