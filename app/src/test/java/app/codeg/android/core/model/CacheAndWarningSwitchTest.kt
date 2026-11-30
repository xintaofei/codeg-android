package app.codeg.android.core.model

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Claude Code's cache mode (`promptCacheTtl` / `subagentPromptCacheTtl`, sync plan B3) and
 * Codex's under-development warning switch (`suppress_unstable_features_warning`, B4): what
 * reads as on, what a flip writes, and that a re-bake of the draft keeps it.
 */
class CacheAndWarningSwitchTest {

    private val main = AgentConfig.CLAUDE_PROMPT_CACHE_TTL_KEY
    private val sub = AgentConfig.CLAUDE_SUBAGENT_PROMPT_CACHE_TTL_KEY

    @Test
    fun `only exactly 1h reads as on`() {
        assertTrue(AgentConfig.claudePromptCacheOneHour("""{"promptCacheTtl":"1h"}""", main))
        assertFalse(AgentConfig.claudePromptCacheOneHour("""{"promptCacheTtl":"5m"}""", main))
        assertFalse(AgentConfig.claudePromptCacheOneHour("""{"promptCacheTtl":" 1h"}""", main))
        assertFalse(AgentConfig.claudePromptCacheOneHour("""{"promptCacheTtl":"1h"}""", sub))
        assertFalse(AgentConfig.claudePromptCacheOneHour("{not json", main))
    }

    @Test
    fun `on writes 1h, off removes the key, every other key stays`() {
        val on = AgentConfig.setClaudePromptCacheTtl("""{"effortLevel":"high","env":{"A":"1"},"promptCacheTtl":"5m"}""", main, true)!!
        val config = JsonConfig.parse(on).config
        assertEquals(JsonPrimitive("1h"), config[main])
        assertEquals(JsonPrimitive("high"), config["effortLevel"])
        assertEquals(JsonObject(mapOf("A" to JsonPrimitive("1"))), config["env"])

        val off = JsonConfig.parse(AgentConfig.setClaudePromptCacheTtl(on, main, false)!!).config
        assertFalse(main in off)
        assertEquals(JsonPrimitive("high"), off["effortLevel"])
    }

    @Test
    fun `invalid JSON locks the switches instead of rebuilding from an empty object`() {
        assertNull(AgentConfig.setClaudePromptCacheTtl("{not json", main, true))
        assertFalse(AgentConfig.claudePromptCacheEditable("{not json"))
        assertTrue(AgentConfig.claudePromptCacheEditable(""))
    }

    @Test
    fun `a re-bake of the Claude draft keeps both keys, and a merge save sends a removed one as null`() {
        val text = AgentConfig.setClaudePromptCacheTtl(
            AgentConfig.setClaudePromptCacheTtl("", main, true)!!, sub, true,
        )!!
        val draft = AgentDraft(configText = text, claudeEffortLevel = ClaudeEffortLevel.HIGH).reapplied(AgentType.CLAUDE_CODE)
        val rebaked = JsonConfig.parse(draft.configText).config
        assertEquals(JsonPrimitive("1h"), rebaked[main])
        assertEquals(JsonPrimitive("1h"), rebaked[sub])

        val off = JsonConfig.parse(AgentConfig.setClaudePromptCacheTtl(draft.configText, main, false)!!).config
        val sent = JsonConfig.markRemovedKeysNull(rebaked, off)
        assertEquals(JsonNull, sent[main])
        assertEquals(JsonPrimitive("1h"), sent[sub])
    }

    // --- Codex -----------------------------------------------------------------------

    private val key = AgentToml.CODEX_SUPPRESS_UNSTABLE_WARNING_KEY

    @Test
    fun `on writes the root line, off deletes it rather than writing false`() {
        val base = "model = \"gpt-5.5\"\n\n[features]\nskills = true"
        val on = AgentToml.patchCodexSuppressUnstableWarning(base, true)
        assertTrue(AgentToml.codexSuppressUnstableWarning(on))
        // Root table: before the first section.
        assertTrue(on.indexOf("$key = true") < on.indexOf("[features]"))
        val off = AgentToml.patchCodexSuppressUnstableWarning(on, false)
        assertFalse(key in off)
        assertEquals(base, off)
    }

    @Test
    fun `setRootBool with null deletes only the root line`() {
        val text = "a = 1\n$key = true\n\n[features]\n$key = true"
        val out = AgentToml.setRootBool(text, key, null)
        assertEquals("a = 1\n\n[features]\n$key = true", out)
        // Nothing to delete: unchanged.
        assertEquals("a = 1", AgentToml.setRootBool("a = 1", key, null))
    }

    @Test
    fun `the same key inside a section is not the switch`() {
        val text = "model = \"x\"\n[features]\n$key = true"
        assertFalse(AgentToml.codexSuppressUnstableWarning(text))
        val on = AgentToml.patchCodexSuppressUnstableWarning(text, true)
        assertEquals(2, Regex(key).findAll(on).count())
        assertTrue(AgentToml.codexSuppressUnstableWarning(on))
        assertFalse(AgentToml.codexSuppressUnstableWarning("$key = false"))
    }

    @Test
    fun `patchCodex, which every structured edit re-runs, keeps the switch`() {
        val on = AgentToml.patchCodexSuppressUnstableWarning("model = \"gpt-5.5\"", true)
        val draft = AgentDraft(model = "gpt-5.5", codexConfigTomlText = on).reapplied(AgentType.CODEX)
        assertTrue(AgentToml.codexSuppressUnstableWarning(draft.codexConfigTomlText))
        val off = AgentDraft(model = "gpt-5.5", codexConfigTomlText = AgentToml.patchCodexSuppressUnstableWarning(draft.codexConfigTomlText, false))
            .reapplied(AgentType.CODEX)
        assertFalse(key in off.codexConfigTomlText)
    }

    @Test
    fun `a header with a trailing comment ends the root table, for writing and for reading`() {
        val text = "model = \"a\"\n\n[profiles.work] # local\nmodel = \"w\"\n"
        val on = AgentToml.patchRootBoolLine(text, key, true)
        // Counterfactual: without seeing the header, the key landed inside the profile.
        assertEquals("model = \"a\"\n$key = true\n\n[profiles.work] # local\nmodel = \"w\"\n", on)
        assertEquals("a", AgentToml.extractCodexToml(text).model)
        assertFalse(AgentToml.codexSuppressUnstableWarning("[profiles.work] # local\n$key = true"))
    }

    @Test
    fun `a multi-line string's content is neither a header nor a key`() {
        val text = "developer_instructions = \"\"\"\n[not.a.header]\n$key = true\n\"\"\"\nmodel = \"a\"\n"
        assertFalse(AgentToml.codexSuppressUnstableWarning(text))
        val on = AgentToml.patchRootBoolLine(text, key, true)
        assertTrue(on.endsWith("model = \"a\"\n$key = true\n"))
        assertTrue(on.contains("[not.a.header]\n$key = true\n\"\"\""))
    }

    @Test
    fun `a commented section header is found by every section write, never doubled`() {
        val text = "model = \"a\"\n\n[features] # local\nskills = true\n\n[model_providers.codeg] # mine\nbase_url = \"https://old\"\n"
        val added = AgentToml.upsertSectionBool(text, "features", "responses_websockets_v2", true)
        // Counterfactual: missing the header appended a second `[features]` and broke the file.
        assertEquals(1, Regex("\\[features\\]").findAll(added).count())
        assertTrue("[features] # local\nskills = true\nresponses_websockets_v2 = true" in added)
        // An ordinary save's rebuild: the skills switch off, the provider's URL changed.
        val draft = AgentDraft(model = "a", apiBaseUrl = "https://new", codexSkills = false, codexConfigTomlText = text).reapplied(AgentType.CODEX)
        val out = draft.codexConfigTomlText
        assertEquals(1, Regex("\\[model_providers\\.codeg\\]").findAll(out).count())
        assertTrue(out, "base_url = \"https://new\"" in out && "https://old" !in out)
        assertTrue(out, "skills = true" !in out)
        assertTrue(Regex("\\[features\\]").findAll(out).count() <= 1)
        assertEquals("https://new", AgentToml.extractCodexToml(out).providerBaseUrls["codeg"])
    }

    @Test
    fun `an ordinary save never edits a multi-line string's content, nor cuts its closing delimiter`() {
        // A provider with no real `base_url`: its multi-line `name` holds one as text, the
        // second shape on the line that closes the string.
        for (name in listOf(
            "name = \"\"\"\nexample: base_url = \"https://ex\"\n[model_providers.fake]\n\"\"\"",
            "name = \"\"\"\nexample\nbase_url = \"https://ex\" \"\"\"",
            "name = \'\'\'\nbase_url = \"https://ex\"\n\'\'\'",
        )) {
            val text = "model = \"a\"\nmodel_provider = \"mine\"\n\n[model_providers.mine]\n$name\nwire_api = \"responses\"\n"
            val draft = AgentDraft(model = "a", apiBaseUrl = "", codexConfigTomlText = text).reapplied(AgentType.CODEX)
            val out = draft.codexConfigTomlText
            // The string survives whole, so the file still parses: every quote opened is closed.
            assertTrue(out, name in out)
            assertEquals(out, 0, Regex("\"\"\"").findAll(out).count() % 2)
            assertEquals(out, 0, Regex("\'\'\'").findAll(out).count() % 2)
            assertEquals("", AgentToml.extractCodexToml(out).providerBaseUrls["mine"].orEmpty())
            // A real base_url is then added after it, not inside it.
            val withUrl = AgentDraft(model = "a", apiBaseUrl = "https://real", codexConfigTomlText = text).reapplied(AgentType.CODEX).codexConfigTomlText
            assertTrue(withUrl, name in withUrl)
            assertEquals("https://real", AgentToml.extractCodexToml(withUrl).providerBaseUrls["mine"])
        }
    }

    @Test
    fun `a multi-line value replaced by a writer goes whole`() {
        val text = "[features]\nskills = \"\"\"\nnot = 1\n\"\"\"\nother = true\n"
        val out = AgentToml.upsertSectionBool(text, "features", "skills", true)
        assertEquals("[features]\nskills = true\nother = true", out)
    }

    @Test
    fun `a multi-line base_url is read whole, and an unrelated edit keeps it`() {
        for ((written, value) in listOf(
            "base_url = \"\"\"\nhttps://ml.example/v1\"\"\"" to "https://ml.example/v1",
            "base_url = \'\'\'\nhttps://lit.example/v1\'\'\'" to "https://lit.example/v1",
            "base_url = \"\"\"https://a.example/\\\n    v1\"\"\"" to "https://a.example/v1",
            "base_url = \"https://esc.example/\\u00761\"" to "https://esc.example/v1",
        )) {
            val text = "model = \"a\"\nmodel_provider = \"mine\"\n\n[model_providers.mine]\nname = \"Mine\"\n$written\n"
            // Counterfactual: read only off its opening line, the URL came back empty.
            assertEquals(written, value, AgentToml.extractCodexToml(text).providerBaseUrls["mine"])
            val values = AgentToml.extractCodex("", text)
            assertEquals(value, values.apiBaseUrl)
            // A model edit re-bakes the file: the URL is still there.
            val out = AgentDraft(model = "b", apiBaseUrl = values.apiBaseUrl, codexConfigTomlText = text).reapplied(AgentType.CODEX).codexConfigTomlText
            assertEquals(out, value, AgentToml.extractCodexToml(out).providerBaseUrls["mine"])
        }
    }

    @Test
    fun `headers and keys are read as TOML segments`() {
        assertEquals(listOf("a", "b.c"), AgentToml.sectionPath("[a.\"b.c\"]"))
        assertEquals(listOf("a", "b"), AgentToml.sectionPath("[ a . b ]"))
        assertEquals(listOf("profiles", "work[1]"), AgentToml.sectionPath("[profiles.\"work[1]\"] # mine"))
        assertEquals(listOf("model_providers", "mine"), AgentToml.sectionPath("[model_providers.'mine']"))
        assertNull(AgentToml.sectionPath("[[arrays]]"))
        assertTrue(AgentToml.isSectionHeader("[[arrays]] # x"))
        assertTrue(AgentToml.isSectionHeader("[profiles.\"work[1]\"]"))
        assertEquals(listOf("model_providers", "x", "base_url"), AgentToml.assignmentPath("model_providers . \"x\" . base_url = \"u\""))
        assertEquals(listOf("a.b"), AgentToml.assignmentPath("\"a.b\" = 1"))
    }

    @Test
    fun `a quoted provider header is the provider's table - a save writes into it, never a second one`() {
        val text = "model = \"a\"\nmodel_provider = \"mine\"\n\n[model_providers.\"mine\"] # local\nname = \"Mine\"\nbase_url = \"https://old\"\n\n[profiles.\"work[1]\"]\nmodel = \"w\"\n"
        assertEquals("https://old", AgentToml.extractCodexToml(text).providerBaseUrls["mine"])
        val out = AgentDraft(model = "a", apiBaseUrl = "https://new", codexConfigTomlText = text).reapplied(AgentType.CODEX).codexConfigTomlText
        // Counterfactual: missing the quoted header appended `[model_providers.mine]` — a
        // duplicate table, and a file codex refuses.
        assertTrue(out, "[model_providers.mine]" !in out)
        assertEquals(1, Regex("model_providers").findAll(out).count())
        assertTrue(out, "base_url = \"https://new\"" in out && "https://old" !in out)
        assertEquals("a", AgentToml.extractCodexToml(out).model)
    }

    @Test
    fun `a table defined by dotted keys is written where it is, never redeclared by a header`() {
        // `[features]` exists only as root dotted keys (one quoted).
        val text = "model = \"a\"\nfeatures.\"skills\" = true\nfeatures.other = 1\n"
        assertTrue(AgentToml.extractCodexToml(text).featureSkills)
        val off = AgentToml.upsertSectionBool(text, "features", "skills", null)
        assertEquals("model = \"a\"\nfeatures.other = 1", off)
        val on = AgentToml.upsertSectionBool(text, "features", "responses_websockets_v2", true)
        // Counterfactual: appending `[features]` redeclared the table — rejected by codex.
        assertTrue(on, "[features]" !in on)
        assertTrue(on, "features.other = 1\nfeatures.responses_websockets_v2 = true" in on)
        assertTrue(AgentToml.extractCodexToml(on).featureResponsesWebsocketsV2)
        // Neither form: the header is created as before.
        assertTrue("[features]\nskills = true" in AgentToml.upsertSectionBool("model = \"a\"", "features", "skills", true))
    }

    @Test
    fun `a provider defined by dotted keys keeps its form through a save`() {
        for (text in listOf(
            "model = \"a\"\nmodel_provider = \"mine\"\nmodel_providers.mine.base_url = \"https://old\"\n",
            "model = \"a\"\nmodel_provider = \"mine\"\n\n[model_providers]\nmine.base_url = \"https://old\"\n",
        )) {
            assertEquals("https://old", AgentToml.extractCodexToml(text).providerBaseUrls["mine"])
            val out = AgentDraft(model = "a", apiBaseUrl = "https://new", codexSupportsWebsockets = true, codexConfigTomlText = text)
                .reapplied(AgentType.CODEX).codexConfigTomlText
            assertTrue(out, "[model_providers.mine]" !in out)
            assertTrue(out, "https://old" !in out && "base_url = \"https://new\"" in out)
            val read = AgentToml.extractCodexToml(out)
            assertEquals(out, "https://new", read.providerBaseUrls["mine"])
            assertEquals(out, true, read.providerSupportsWebsockets["mine"])
        }
    }

    @Test
    fun `a key is never added under a child table of the one it belongs to`() {
        // Defined by a root dotted key, with a populated sub-table after it.
        val dotted = "model = \"a\"\nmodel_provider = \"mine\"\nmodel_providers.mine.base_url = \"https://u\"\n\n[model_providers.mine.http_headers]\nX-Team = \"t\"\n"
        val out = AgentDraft(model = "a", apiBaseUrl = "https://u", codexSupportsWebsockets = false, codexConfigTomlText = dotted)
            .reapplied(AgentType.CODEX).codexConfigTomlText
        // Counterfactual: anchored on `X-Team`, the key went in as ` = false` inside http_headers.
        assertTrue(out, out.lines().none { it.trim().startsWith("=") })
        assertTrue(out, "model_providers.mine.supports_websockets = false" in out)
        assertTrue(out, "[model_providers.mine.http_headers]\nX-Team = \"t\"" in out)
        assertEquals(false, AgentToml.extractCodexToml(out).providerSupportsWebsockets["mine"])
        // Defined by its child header only: its own header is the valid way to add to it.
        val childOnly = "model = \"a\"\nmodel_provider = \"mine\"\n\n[model_providers.mine.http_headers]\nX-Team = \"t\"\n"
        val out2 = AgentDraft(model = "a", apiBaseUrl = "https://u", codexConfigTomlText = childOnly).reapplied(AgentType.CODEX).codexConfigTomlText
        assertTrue(out2, out2.lines().none { it.trim().startsWith("=") })
        assertTrue(out2, "[model_providers.mine]" in out2)
        assertEquals(out2, "https://u", AgentToml.extractCodexToml(out2).providerBaseUrls["mine"])
        assertTrue(out2, "[model_providers.mine.http_headers]\nX-Team = \"t\"" in out2)
    }

    @Test
    fun `a key added after a multi-line array goes past the whole array`() {
        val array = "model_providers.mine.auth.args = [\n  \"--a\", # a ] comment\n  [\"x\", \"]\"],\n  { k = \"[\" },\n  [\"b\", \"c\"]\n]"
        for (tail in listOf("", "\n[model_providers.mine.http_headers]\nX-Team = \"t\"\n")) {
            val text = "model = \"a\"\nmodel_provider = \"mine\"\nmodel_providers.mine.base_url = \"https://u\"\n$array\n$tail"
            val out = AgentDraft(model = "a", apiBaseUrl = "https://u", codexSupportsWebsockets = false, codexConfigTomlText = text)
                .reapplied(AgentType.CODEX).codexConfigTomlText
            // Counterfactual: anchored on the array's first line, the key landed inside it.
            assertTrue(out, "$array\nmodel_providers.mine.supports_websockets = false" in out)
            assertTrue(out, out.lines().none { it.trim().startsWith("=") })
            // The `["b", "c"]` element is no header: nothing was read from or written under it.
            val read = AgentToml.extractCodexToml(out)
            assertEquals(out, false, read.providerSupportsWebsockets["mine"])
            assertEquals(out, "https://u", read.providerBaseUrls["mine"])
            if (tail.isNotEmpty()) assertTrue(out, "[model_providers.mine.http_headers]\nX-Team = \"t\"" in out)
        }
    }

    @Test
    fun `a multi-line array value is replaced or deleted whole`() {
        val text = "[features]\nskills = [\n  true,\n  [\"x\"]\n]\nother = true\n"
        assertEquals("[features]\nskills = true\nother = true", AgentToml.upsertSectionBool(text, "features", "skills", true))
        assertEquals("[features]\nother = true", AgentToml.upsertSectionBool(text, "features", "skills", null))
    }
}
