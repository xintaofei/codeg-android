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
}
