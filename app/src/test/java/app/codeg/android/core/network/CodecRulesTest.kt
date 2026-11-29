package app.codeg.android.core.network

import app.codeg.android.core.model.wire.WireEnumSerializer
import app.codeg.android.core.model.wire.WireValue
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNames
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Pins down how the response codec's snake_case naming strategy meets `@SerialName`, nested
 * camelCase objects, `@JsonNames`, enums and map keys (sync plan §3.4; resolves the
 * "unverified" note of appendix A §4.1). Every response decoder written for the 0.50 shapes
 * picks [CodegJson.response] or [CodegJson.camel] by these rules.
 */
@OptIn(ExperimentalSerializationApi::class)
class CodecRulesTest {

    @Serializable
    private data class SerialNamed(
        @SerialName("baseUrl") val baseUrl: String? = null,
        @SerialName("api_key_masked") val apiKeyMasked: String? = null,
    )

    @Serializable
    private data class AlternativeNamed(
        @JsonNames("baseUrl") val baseUrl: String? = null,
    )

    @Serializable
    private data class Endpoint(val protocol: String? = null, val baseUrl: String? = null)

    @Serializable
    private data class BoundAgent(val agentType: String? = null)

    /** A V2-provider-like response: snake_case at the top, camelCase objects inside. */
    @Serializable
    private data class Mixed(
        val id: Int = 0,
        @SerialName("api_key_masked") val apiKeyMasked: String = "",
        val endpoints: List<Endpoint>? = null,
        @SerialName("bound_agents") val boundAgents: List<BoundAgent> = emptyList(),
    )

    @Serializable
    private enum class Format {
        @SerialName("openaiChat") OPENAI_CHAT,
        @SerialName("anthropic_messages") ANTHROPIC_MESSAGES,
        UNSET,
    }

    @Serializable
    private data class WithEnum(val format: Format = Format.UNSET)

    @Serializable
    private data class WithMap(val env: Map<String, String> = emptyMap(), val raw: JsonElement? = null)

    @Serializable(with = Protocol.Serializer::class)
    private sealed interface Protocol : WireValue {
        data object Gemini : Protocol { override val wire = "gemini" }
        data class Unknown(override val wire: String) : Protocol
        object Serializer : WireEnumSerializer<Protocol>("Protocol", { raw -> if (raw == Gemini.wire) Gemini else Unknown(raw) })
    }

    @Serializable
    private data class WithProtocol(val protocol: Protocol? = null)

    @Test
    fun `the snake_case strategy rewrites an explicit SerialName too`() {
        // `@SerialName("baseUrl")` is looked up as `base_url`: the camelCase key is ignored
        // as unknown, and the snake_case one is what fills the property.
        assertNull(CodegJson.response.decodeFromString<SerialNamed>("""{"baseUrl":"https://a"}""").baseUrl)
        assertEquals("https://a", CodegJson.response.decodeFromString<SerialNamed>("""{"base_url":"https://a"}""").baseUrl)
    }

    @Test
    fun `an already snake_case SerialName passes the strategy unchanged`() {
        assertEquals("sk-…ab", CodegJson.response.decodeFromString<SerialNamed>("""{"api_key_masked":"sk-…ab"}""").apiKeyMasked)
        assertEquals("sk-…ab", CodegJson.camel.decodeFromString<SerialNamed>("""{"api_key_masked":"sk-…ab"}""").apiKeyMasked)
    }

    @Test
    fun `the camel codec matches a SerialName verbatim`() {
        assertEquals("https://a", CodegJson.camel.decodeFromString<SerialNamed>("""{"baseUrl":"https://a"}""").baseUrl)
        assertNull(CodegJson.camel.decodeFromString<SerialNamed>("""{"base_url":"https://a"}""").baseUrl)
    }

    @Test
    fun `JsonNames alternatives are not rewritten by the strategy`() {
        assertEquals("https://a", CodegJson.response.decodeFromString<AlternativeNamed>("""{"baseUrl":"https://a"}""").baseUrl)
        // …while the property's own name still goes through it.
        assertEquals("https://a", CodegJson.response.decodeFromString<AlternativeNamed>("""{"base_url":"https://a"}""").baseUrl)
    }

    private val mixed = """{"id":7,"api_key_masked":"sk-…ab",
        "endpoints":[{"protocol":"openai_chat","baseUrl":"https://api.example/v1"}],
        "bound_agents":[{"agentType":"codex"}]}"""

    @Test
    fun `the strategy reaches nested objects, so a camelCase object inside is lost`() {
        val decoded = CodegJson.response.decodeFromString<Mixed>(mixed)
        assertEquals("sk-…ab", decoded.apiKeyMasked)
        // `protocol` has no capital to rewrite; `baseUrl` and `agentType` do.
        assertEquals("openai_chat", decoded.endpoints!!.single().protocol)
        assertNull(decoded.endpoints!!.single().baseUrl)
        assertNull(decoded.boundAgents.single().agentType)
    }

    @Test
    fun `the camel codec with explicit snake_case top-level names reads it all`() {
        val decoded = CodegJson.camel.decodeFromString<Mixed>(mixed)
        assertEquals(7, decoded.id)
        assertEquals("sk-…ab", decoded.apiKeyMasked)
        assertEquals(Endpoint("openai_chat", "https://api.example/v1"), decoded.endpoints!!.single())
        assertEquals("codex", decoded.boundAgents.single().agentType)
        // A missing key stays distinguishable from an empty list (the V1/V2 sniff).
        assertNull(CodegJson.camel.decodeFromString<Mixed>("""{"id":1}""").endpoints)
    }

    @Test
    fun `enum constants' SerialNames are not rewritten`() {
        assertEquals(Format.OPENAI_CHAT, CodegJson.response.decodeFromString<WithEnum>("""{"format":"openaiChat"}""").format)
        assertEquals(Format.ANTHROPIC_MESSAGES, CodegJson.response.decodeFromString<WithEnum>("""{"format":"anthropic_messages"}""").format)
    }

    @Test
    fun `coerceInputValues swallows an unknown enum value into the default`() {
        // Why new wire enums must not be plain enums: the value is gone, and writing the
        // object back would send `UNSET`'s name instead of what the server had.
        assertEquals(Format.UNSET, CodegJson.response.decodeFromString<WithEnum>("""{"format":"responses_v9"}""").format)
    }

    @Test
    fun `a WireEnumSerializer keeps an unknown value and writes it back as it was`() {
        val known = CodegJson.response.decodeFromString<WithProtocol>("""{"protocol":"gemini"}""")
        assertEquals(Protocol.Gemini, known.protocol)
        val unknown = CodegJson.response.decodeFromString<WithProtocol>("""{"protocol":"responses_v9"}""")
        assertEquals(Protocol.Unknown("responses_v9"), unknown.protocol)
        assertEquals("""{"protocol":"responses_v9"}""", CodegJson.request.encodeToString(WithProtocol.serializer(), unknown))
        assertEquals(Protocol.Unknown("responses_v9"), CodegJson.camel.decodeFromString<WithProtocol>("""{"protocol":"responses_v9"}""").protocol)
    }

    @Test
    fun `map keys and raw JSON trees keep the server's keys`() {
        val decoded = CodegJson.response.decodeFromString<WithMap>(
            """{"env":{"ANTHROPIC_MODEL":"m","camelKey":"v","snake_key":"s"},
               "raw":{"baseUrl":"https://a","preflight_command":"make"}}""",
        )
        assertEquals(mapOf("ANTHROPIC_MODEL" to "m", "camelKey" to "v", "snake_key" to "s"), decoded.env)
        val raw = decoded.raw!!.jsonObject
        assertEquals(setOf("baseUrl", "preflight_command"), raw.keys)
        // And written back unchanged (the request codec has no strategy at all).
        val back = CodegJson.request.parseToJsonElement(CodegJson.request.encodeToString(WithMap.serializer(), decoded)) as JsonObject
        assertEquals(setOf("ANTHROPIC_MODEL", "camelKey", "snake_key"), back["env"]!!.jsonObject.keys)
        assertEquals(setOf("baseUrl", "preflight_command"), back["raw"]!!.jsonObject.keys)
    }
}
