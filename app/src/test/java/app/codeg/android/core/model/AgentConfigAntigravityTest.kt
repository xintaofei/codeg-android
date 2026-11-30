package app.codeg.android.core.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The Antigravity panel's env algorithm, completeness rules and reasoning levels — the
 * desktop's `buildAntigravityEnv` / `antigravityIncompleteReason` /
 * `antigravity-model-levels.tsx`. Case names match the iOS `AntigravityEnvTests` where the
 * cases are shared.
 */
class AgentConfigAntigravityTest {

    private val creds = mapOf(
        "GEMINI_API_KEY" to "g-old", "GOOGLE_API_KEY" to "k-old",
        "GOOGLE_CLOUD_PROJECT" to "p-old", "GOOGLE_CLOUD_LOCATION" to "l-old",
    )

    private fun values(method: AntigravityAuthMethod, gemini: String = "", google: String = "", project: String = "", location: String = "") =
        AntigravityFormValues(method = method, geminiApiKey = gemini, googleApiKey = google, gcpProject = project, gcpLocation = location)

    // region buildEnv — per method

    @Test
    fun `oauthPersonal writes the method and deletes every Google credential`() {
        val env = AntigravityConfig.buildEnv(creds + ("OTHER" to "x"), values(AntigravityAuthMethod.OAUTH_PERSONAL))
        assertEquals(
            mapOf(
                "OTHER" to "x", "AGY_DANGEROUSLY_SKIP_PERMISSIONS" to "0", "AGY_SANDBOX" to "0",
                "AGY_DISABLE_TELEMETRY" to "0", "AGY_AUTH_METHOD" to "oauth-personal",
            ),
            env,
        )
    }

    @Test
    fun `geminiApiKey writes only GEMINI_API_KEY, trimmed`() {
        val env = AntigravityConfig.buildEnv(creds, values(AntigravityAuthMethod.GEMINI_API_KEY, gemini = "  AIza1 ", project = "p"))
        assertEquals("gemini-api-key", env["AGY_AUTH_METHOD"])
        assertEquals("AIza1", env["GEMINI_API_KEY"])
        listOf("GOOGLE_API_KEY", "GOOGLE_CLOUD_PROJECT", "GOOGLE_CLOUD_LOCATION").forEach { assertFalse(it, it in env) }
    }

    @Test
    fun `geminiApiKey blank deletes the key`() {
        val env = AntigravityConfig.buildEnv(creds, values(AntigravityAuthMethod.GEMINI_API_KEY, gemini = "  "))
        assertFalse("GEMINI_API_KEY" in env)
    }

    @Test
    fun `agentPlatform with a key writes no project or location`() {
        val env = AntigravityConfig.buildEnv(emptyMap(), values(AntigravityAuthMethod.AGENT_PLATFORM, google = "k", project = "p", location = "l"))
        assertEquals("k", env["GOOGLE_API_KEY"])
        assertFalse("GOOGLE_CLOUD_PROJECT" in env)
        assertFalse("GOOGLE_CLOUD_LOCATION" in env)
    }

    @Test
    fun `agentPlatform without a key writes project and location`() {
        val env = AntigravityConfig.buildEnv(creds, values(AntigravityAuthMethod.AGENT_PLATFORM, project = " p ", location = "l"))
        assertFalse("GOOGLE_API_KEY" in env)
        assertEquals("p", env["GOOGLE_CLOUD_PROJECT"])
        assertEquals("l", env["GOOGLE_CLOUD_LOCATION"])
        assertFalse("GEMINI_API_KEY" in env)
    }

    @Test
    fun `oauthBusiness writes project and location only`() {
        val env = AntigravityConfig.buildEnv(creds, values(AntigravityAuthMethod.OAUTH_BUSINESS, gemini = "g", google = "k", project = "p", location = "l"))
        assertEquals("oauth-business", env["AGY_AUTH_METHOD"])
        assertEquals("p", env["GOOGLE_CLOUD_PROJECT"])
        assertEquals("l", env["GOOGLE_CLOUD_LOCATION"])
        assertFalse("GEMINI_API_KEY" in env)
        assertFalse("GOOGLE_API_KEY" in env)
    }

    @Test
    fun `switches are always written explicitly as 1 or 0`() {
        val on = AntigravityConfig.buildEnv(
            emptyMap(),
            AntigravityFormValues(permissionMode = AntigravityPermissionMode.TURBO, sandbox = true, disableTelemetry = true),
        )
        assertEquals("1", on["AGY_DANGEROUSLY_SKIP_PERMISSIONS"])
        assertEquals("1", on["AGY_SANDBOX"])
        assertEquals("1", on["AGY_DISABLE_TELEMETRY"])
        val off = AntigravityConfig.buildEnv(mapOf("AGY_SANDBOX" to "true"), AntigravityFormValues())
        assertEquals("0", off["AGY_SANDBOX"])
    }

    // endregion

    // region buildEnv — gateway

    private val gw = mapOf("AGY_LLM_GATEWAY_URL" to "https://hand/v1", "AGY_LLM_GATEWAY_API_KEY" to "hand-key")

    @Test
    fun `never bound keeps a hand-written gateway`() {
        val env = AntigravityConfig.buildEnv(gw, AntigravityFormValues(), AntigravityGateway.Keep)
        assertEquals("https://hand/v1", env["AGY_LLM_GATEWAY_URL"])
        assertEquals("hand-key", env["AGY_LLM_GATEWAY_API_KEY"])
    }

    @Test
    fun `unbinding clears both gateway keys`() {
        val env = AntigravityConfig.buildEnv(gw, AntigravityFormValues(), AntigravityGateway.Clear)
        assertFalse("AGY_LLM_GATEWAY_URL" in env)
        assertFalse("AGY_LLM_GATEWAY_API_KEY" in env)
        assertEquals("oauth-personal", env["AGY_AUTH_METHOD"])
    }

    @Test
    fun `bound keeps the Google method and credentials exactly as stored`() {
        val stored = creds + ("AGY_AUTH_METHOD" to "gemini-api-key")
        val env = AntigravityConfig.buildEnv(stored, values(AntigravityAuthMethod.OAUTH_PERSONAL), AntigravityGateway.Bound("https://p/v1", "pk"))
        assertEquals("gemini-api-key", env["AGY_AUTH_METHOD"])
        creds.forEach { (k, v) -> assertEquals(k, v, env[k]) }
        assertEquals("https://p/v1", env["AGY_LLM_GATEWAY_URL"])
        assertEquals("pk", env["AGY_LLM_GATEWAY_API_KEY"])
    }

    @Test
    fun `a legacy row that only infers its method gets none written while bound`() {
        val env = AntigravityConfig.buildEnv(emptyMap(), AntigravityFormValues(), AntigravityGateway.BoundAtLaunch(keepStored = true))
        assertFalse("AGY_AUTH_METHOD" in env)
    }

    @Test
    fun `the phone's bound save keeps the stored gateway copies for the same binding and drops them when it moved`() {
        val kept = AntigravityConfig.buildEnv(gw, AntigravityFormValues(), AntigravityGateway.BoundAtLaunch(keepStored = true))
        assertEquals(gw["AGY_LLM_GATEWAY_URL"], kept["AGY_LLM_GATEWAY_URL"])
        assertEquals(gw["AGY_LLM_GATEWAY_API_KEY"], kept["AGY_LLM_GATEWAY_API_KEY"])
        val moved = AntigravityConfig.buildEnv(gw, AntigravityFormValues(), AntigravityGateway.BoundAtLaunch(keepStored = false))
        assertFalse("AGY_LLM_GATEWAY_URL" in moved)
        assertFalse("AGY_LLM_GATEWAY_API_KEY" in moved)
    }

    // endregion

    // region envForSave — only what changed here

    @Test
    fun `a switch flipped here is the only switch written, over a desktop flip since`() {
        val opened = mapOf("AGY_AUTH_METHOD" to "oauth-personal", "AGY_SANDBOX" to "0")
        val latest = mapOf("AGY_AUTH_METHOD" to "oauth-personal", "AGY_SANDBOX" to "1", "AGY_DISABLE_TELEMETRY" to "true")
        val baseline = AntigravityFormValues.of(opened)
        val form = baseline.copy(permissionMode = AntigravityPermissionMode.TURBO)
        val env = AntigravityConfig.envForSave(latest, baseline, form, AntigravityGateway.Keep)
        assertEquals("1", env["AGY_DANGEROUSLY_SKIP_PERMISSIONS"])
        // The desktop's sandbox and its spelling of telemetry stay as they are.
        assertEquals("1", env["AGY_SANDBOX"])
        assertEquals("true", env["AGY_DISABLE_TELEMETRY"])
    }

    @Test
    fun `untouched Google settings are the latest row's, byte for byte`() {
        val latest = mapOf("AGY_AUTH_METHOD" to "gemini-api-key", "GEMINI_API_KEY" to " typed-on-desktop ", "GOOGLE_CLOUD_PROJECT" to "stray")
        val baseline = AntigravityFormValues.of(mapOf("AGY_AUTH_METHOD" to "gemini-api-key", "GEMINI_API_KEY" to "old"))
        val form = baseline.copy(sandbox = true)
        val env = AntigravityConfig.envForSave(latest, baseline, form, AntigravityGateway.Keep)
        assertEquals(" typed-on-desktop ", env["GEMINI_API_KEY"])
        assertEquals("stray", env["GOOGLE_CLOUD_PROJECT"])
        assertEquals("1", env["AGY_SANDBOX"])
        assertFalse("AGY_DANGEROUSLY_SKIP_PERMISSIONS" in env)
    }

    @Test
    fun `a Google change writes the whole block, the latest row's values for fields not changed here`() {
        val latest = mapOf("AGY_AUTH_METHOD" to "oauth-business", "GOOGLE_CLOUD_PROJECT" to "p-desktop", "GOOGLE_CLOUD_LOCATION" to "l", "GEMINI_API_KEY" to "g")
        val baseline = AntigravityFormValues.of(mapOf("AGY_AUTH_METHOD" to "oauth-business", "GOOGLE_CLOUD_PROJECT" to "p-old", "GOOGLE_CLOUD_LOCATION" to "l-old"))
        val form = baseline.copy(gcpLocation = "us-central1")
        val env = AntigravityConfig.envForSave(latest, baseline, form, AntigravityGateway.Keep)
        assertEquals("p-desktop", env["GOOGLE_CLOUD_PROJECT"])
        assertEquals("us-central1", env["GOOGLE_CLOUD_LOCATION"])
        // A credential of another method does not stay behind.
        assertFalse("GEMINI_API_KEY" in env)
    }

    // endregion

    // region reading

    @Test
    fun `switches read only an explicit 1 or true`() {
        assertTrue(AntigravityConfig.knobOn(mapOf("K" to " TRUE "), "K"))
        assertTrue(AntigravityConfig.knobOn(mapOf("K" to "1"), "K"))
        assertFalse(AntigravityConfig.knobOn(mapOf("K" to "yes"), "K"))
        assertFalse(AntigravityConfig.knobOn(mapOf("K" to "0"), "K"))
        assertFalse(AntigravityConfig.knobOn(emptyMap(), "K"))
    }

    @Test
    fun `an unknown or legacy method reads as the personal sign-in`() {
        assertEquals(AntigravityAuthMethod.OAUTH_PERSONAL, AntigravityConfig.inferMethod(mapOf("AGY_AUTH_METHOD" to "vertex-ai")))
        assertEquals(AntigravityAuthMethod.OAUTH_PERSONAL, AntigravityConfig.inferMethod(emptyMap()))
        assertEquals(AntigravityAuthMethod.AGENT_PLATFORM, AntigravityConfig.inferMethod(mapOf("AGY_AUTH_METHOD" to " agent-platform ")))
    }

    // endregion

    // region incompleteReason

    @Test
    fun `incompleteReason follows the server's auth rules`() {
        val r = AntigravityConfig::incompleteReason
        assertNull(r(values(AntigravityAuthMethod.OAUTH_PERSONAL)))
        assertEquals(AntigravityIncomplete.MISSING_GEMINI_API_KEY, r(values(AntigravityAuthMethod.GEMINI_API_KEY, gemini = " ")))
        assertNull(r(values(AntigravityAuthMethod.GEMINI_API_KEY, gemini = "k")))
        assertEquals(AntigravityIncomplete.MISSING_AGENT_PLATFORM_CONFIG, r(values(AntigravityAuthMethod.AGENT_PLATFORM, project = "p")))
        assertNull(r(values(AntigravityAuthMethod.AGENT_PLATFORM, google = "k")))
        assertNull(r(values(AntigravityAuthMethod.AGENT_PLATFORM, project = "p", location = "l")))
        assertEquals(AntigravityIncomplete.MISSING_ENTERPRISE_CONFIG, r(values(AntigravityAuthMethod.OAUTH_BUSINESS, google = "k", location = "l")))
        assertNull(r(values(AntigravityAuthMethod.OAUTH_BUSINESS, project = "p", location = "l")))
    }

    // endregion

    // region levels

    @Test
    fun `a plain string is the default model, and junk is nothing`() {
        assertEquals(AntigravityBindingModel(default = "gemini-3.8-flash"), AntigravityLevels.parse(" gemini-3.8-flash "))
        assertEquals(AntigravityBindingModel(), AntigravityLevels.parse("{not json"))
        assertEquals(AntigravityBindingModel(), AntigravityLevels.parse(null))
    }

    @Test
    fun `parse drops unknown levels and a default that is not one of them`() {
        val v = AntigravityLevels.parse("""{"default":" m ","models":[{"id":" a ","levels":["max","bogus","low"],"defaultLevel":"high"},{"id":""},{"id":"b"}]}""")
        assertEquals("m", v.default)
        assertEquals(
            listOf(AntigravityModelLevels("a", listOf(AntigravityLevel.MAX, AntigravityLevel.LOW), null), AntigravityModelLevels("b")),
            v.models,
        )
    }

    @Test
    fun `serialize orders levels and falls back to high, else the first`() {
        val out = AntigravityLevels.serialize(
            AntigravityBindingModel(
                default = "a-high",
                models = listOf(
                    AntigravityModelLevels("a", listOf(AntigravityLevel.MAX, AntigravityLevel.HIGH, AntigravityLevel.LOW)),
                    AntigravityModelLevels("b", listOf(AntigravityLevel.MEDIUM, AntigravityLevel.LOW), AntigravityLevel.XHIGH),
                    AntigravityModelLevels(" c ", emptyList(), AntigravityLevel.LOW),
                ),
            ),
        )
        assertEquals(
            """{"default":"a-high","models":[{"id":"a","levels":["low","high","max"],"defaultLevel":"high"},""" +
                """{"id":"b","levels":["low","medium"],"defaultLevel":"low"},{"id":"c"}]}""",
            out,
        )
    }

    @Test
    fun `an emptied list is kept, and nothing at all is null`() {
        assertEquals("""{"models":[]}""", AntigravityLevels.serialize(AntigravityBindingModel(models = emptyList())))
        assertNull(AntigravityLevels.serialize(AntigravityBindingModel(default = " ")))
    }

    @Test
    fun `a round trip keeps what the server validates`() {
        val raw = """{"default":"gemini-4-hydrogen-xhigh","models":[{"id":"gemini-4-hydrogen","levels":["low","medium","high","xhigh"],"defaultLevel":"xhigh"}]}"""
        assertEquals(raw, AntigravityLevels.serialize(AntigravityLevels.parse(raw)))
    }

    @Test
    fun `toggling keeps the fixed order and moves a removed default`() {
        var row = AntigravityLevels.rowFor("gemini-3.8-flash")
        assertEquals(listOf(AntigravityLevel.LOW, AntigravityLevel.MEDIUM, AntigravityLevel.HIGH), row.levels)
        assertEquals(AntigravityLevel.HIGH, row.defaultLevel)
        row = AntigravityLevels.toggle(row, AntigravityLevel.HIGH)
        assertEquals(AntigravityLevel.LOW, row.defaultLevel)
        row = AntigravityLevels.toggle(row, AntigravityLevel.MAX)
        assertEquals(listOf(AntigravityLevel.LOW, AntigravityLevel.MEDIUM, AntigravityLevel.MAX), row.levels)
        assertEquals(AntigravityLevel.LOW, row.defaultLevel)
    }

    @Test
    fun `rowsFor keeps existing rows and fills catalog levels for new known ids`() {
        val existing = listOf(AntigravityModelLevels("x", listOf(AntigravityLevel.MAX), AntigravityLevel.MAX))
        val rows = AntigravityLevels.rowsFor(listOf(" x", "gemini-4-hydrogen", "x", "", "y"), existing)
        assertEquals(listOf("x", "gemini-4-hydrogen", "y"), rows.map { it.id })
        assertEquals(existing[0], rows[0])
        assertEquals(4, rows[1].levels.size)
        assertTrue(rows[2].levels.isEmpty())
        assertEquals(listOf("a", "b", "c"), AntigravityLevels.splitTyped(" a, b\tc ,"))
    }

    @Test
    fun `rows list a model by bare id or level variant, and replace the gateway list once any has a level`() {
        val rows = listOf(AntigravityModelLevels("a", listOf(AntigravityLevel.HIGH)), AntigravityModelLevels("b"))
        assertTrue(AntigravityLevels.rowsList(rows, "a-high"))
        assertTrue(AntigravityLevels.rowsList(rows, "b"))
        assertFalse(AntigravityLevels.rowsList(rows, "a-low"))
        assertTrue(AntigravityLevels.rowsReplaceList(rows))
        assertFalse(AntigravityLevels.rowsReplaceList(listOf(AntigravityModelLevels("b"))))
    }

    @Test
    fun `the bound provider's rows are the binding's, another provider's its own models`() {
        val p7 = provider(7, models = listOf("m1"))
        val owned = AntigravityLevels.rowsForProvider(7, """{"models":[]}""", p7)
        assertTrue(owned.owned)
        assertTrue(owned.rows.isEmpty())
        val other = AntigravityLevels.rowsForProvider(9, """{"models":[{"id":"z"}]}""", p7)
        assertFalse(other.owned)
        assertEquals(listOf("m1"), other.rows.map { it.id })
    }

    @Test
    fun `a move to another provider drops a default its list does not hold`() {
        val rows = LevelRows(7, listOf(AntigravityModelLevels("a", listOf(AntigravityLevel.HIGH))), owned = false)
        val env = mapOf("AGY_ACP_DEFAULT_MODEL" to "old-model")
        assertEquals("""{"models":[{"id":"a","levels":["high"],"defaultLevel":"high"}]}""", AntigravityLevels.bindingModelFor(env, rows, movedProvider = true))
        assertEquals(
            """{"default":"old-model","models":[{"id":"a","levels":["high"],"defaultLevel":"high"}]}""",
            AntigravityLevels.bindingModelFor(env, rows, movedProvider = false),
        )
        // No level declared: no list replaces the gateway's, so the default stays.
        val bare = LevelRows(7, listOf(AntigravityModelLevels("a")), owned = false)
        assertEquals("""{"default":"old-model","models":[{"id":"a"}]}""", AntigravityLevels.bindingModelFor(env, bare, movedProvider = true))
        // Nothing listed and nothing owned: only the default.
        assertEquals("""{"default":"old-model"}""", AntigravityLevels.bindingModelFor(env, LevelRows(7, emptyList(), owned = false), movedProvider = false))
    }

    // endregion

    @Test
    fun `secrets stay out of toString`() {
        val v = values(AntigravityAuthMethod.GEMINI_API_KEY, gemini = "AIza-secret")
        assertFalse("AIza-secret" in v.toString())
        assertFalse("pk-secret" in AntigravityGateway.Bound("https://u", "pk-secret").toString())
        val start = AntigravityLoginStart(handle = "h-123", authUrl = "https://accounts.google.com/o?state=s3cr3t")
        assertFalse("h-123" in start.toString())
        assertFalse("s3cr3t" in start.toString())
    }

    private fun provider(id: Int, models: List<String>) = ProviderView(
        id = id, name = "P$id", apiKeyMasked = "", schema = ProviderSchema.V2,
        endpoints = listOf(ProviderEndpoint(ProviderProtocol.OpenAiChat, "https://p$id/v1")),
        models = models.map { ProviderModelEntry(it) },
    )
}
