package app.codeg.android.core.model

import app.codeg.android.feature.settings.AgentDetailState
import app.codeg.android.feature.settings.codexTomlForSave
import app.codeg.android.feature.settings.grokConfigTomlForSave
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Two ways a config.toml could make a structured edit destroy the file (found in the sibling iOS
 * scanner): a value left open at its end, whose span runs to the end of the file, and a leading
 * byte order mark hiding the first line's key or header.
 */
class AgentConfigTomlGuardsTest {

    // region A value left open at the end

    private val openArray = "model = [\nmodel_provider = \"codeg\"\n\n[features]\nskills = true\n"

    @Test
    fun `an array, inline table or multi-line string never closed is unterminated`() {
        assertTrue(AgentToml.hasUnterminatedValue(openArray))
        assertTrue(AgentToml.hasUnterminatedValue("x = { a = 1\n[features]\n"))
        assertTrue(AgentToml.hasUnterminatedValue("developer_instructions = \"\"\"\nno end\n"))
        assertTrue(AgentToml.hasUnterminatedValue("developer_instructions = '''\nno end\n"))
    }

    @Test
    fun `closed values, including multi-line ones, are not`() {
        assertFalse(AgentToml.hasUnterminatedValue(""))
        assertFalse(AgentToml.hasUnterminatedValue("model = \"a\"\n[features]\nskills = true\n"))
        assertFalse(AgentToml.hasUnterminatedValue("models = [\n  \"a\", # c\n  \"b\",\n]\nx = 1\n"))
        assertFalse(AgentToml.hasUnterminatedValue("t = \"\"\"\n[features]\n\"\"\"\n"))
        // A bracket inside a string or a comment opens nothing.
        assertFalse(AgentToml.hasUnterminatedValue("a = \"[\" # [\nb = '{'\n"))
    }

    @Test
    fun `every structured writer leaves an unterminated text exactly as it is`() {
        // Without the guard each of these replaces or deletes `model = [` through to the end of
        // the file — `model_provider`, `[features]` and `skills` all gone.
        assertEquals(openArray, AgentToml.setRootString(openArray, "model", "gpt-5"))
        assertEquals(openArray, AgentToml.setRootString(openArray, "model", ""))
        assertEquals(openArray, AgentToml.setRootBool(openArray, "model", true))
        assertEquals(openArray, AgentToml.patchRootBoolLine(openArray, "model", null))
        assertEquals(openArray, AgentToml.patchRootBoolLine(openArray, AgentToml.CODEX_SUPPRESS_UNSTABLE_WARNING_KEY, true))
        assertEquals(openArray, AgentToml.upsertSectionBool(openArray, "features", "skills", null))
        assertEquals(openArray, AgentToml.upsertSectionString(openArray, "ui", "permission_mode", "ask"))
        assertEquals(openArray, AgentToml.patchGrok(openArray, "ask", "high"))
        assertEquals(openArray, AgentToml.patchCodex(openArray, AgentDraft(model = "gpt-5", codexSkills = false)))
    }

    @Test
    fun `the Codex warning switch is refused, not written, over an unterminated file`() {
        val original = AgentDraft(codexConfigTomlText = openArray)
        val state = AgentDetailState(
            agentType = AgentType.CODEX,
            agent = AcpAgentInfo(agentType = AgentType.CODEX, codexConfigToml = openArray),
            draft = original.copy(codexSuppressWarning = true),
            original = original,
        )
        val latest = AcpAgentInfo(agentType = AgentType.CODEX, codexConfigToml = openArray)
        assertThrows(TomlUnterminatedException::class.java) { codexTomlForSave(state, latest, openArray) }
        // A raw edit with the switch untouched still goes as typed (that is how it gets fixed).
        val raw = state.copy(draft = original.copy(codexConfigTomlText = "model = []\n"))
        assertEquals("model = []\n", codexTomlForSave(raw, latest, "model = []\n"))
    }

    @Test
    fun `a Grok dropdown save over an unterminated live file is refused`() {
        val snapshot = AcpAgentInfo(agentType = AgentType.GROK, grokConfigToml = "[ui]\npermission_mode = \"ask\"\n")
        val draft = AgentDraft(grokConfigTomlText = "[ui]\npermission_mode = \"ask\"\n", grokPermissionMode = "always-approve")
        assertThrows(TomlUnterminatedException::class.java) {
            grokConfigTomlForSave(draft, snapshot, "[ui]\npermission_mode = [\n[session]\nx = 1\n")
        }
    }

    // endregion

    // region A leading byte order mark

    private val bom = "\uFEFF"

    @Test
    fun `a BOM does not hide the first line's key from the readers`() {
        val text = "${bom}model = \"gpt-5\"\nsuppress_unstable_features_warning = true\n"
        assertEquals("gpt-5", AgentToml.extractCodexToml(text).model)
        assertTrue(AgentToml.codexSuppressUnstableWarning("${bom}suppress_unstable_features_warning = true\n"))
    }

    @Test
    fun `a BOM does not hide a header on the first line`() {
        // Without skipping it, `[features]` is no header and `skills` reads as a root key.
        assertTrue(AgentToml.extractCodexToml("${bom}[features]\nskills = true\n").featureSkills)
        val out = AgentToml.upsertSectionBool("${bom}[features]\nskills = true\n", "features", "skills", false)
        assertEquals("${bom}[features]\nskills = false", out)
    }

    @Test
    fun `a BOM before a multi-line string keeps a standalone header line inside it as text`() {
        val text = "${bom}developer_instructions = \"\"\"\n[features]\nskills = true\n\"\"\"\nmodel = \"a\"\n"
        val read = AgentToml.extractCodexToml(text)
        assertFalse(read.featureSkills)
        assertEquals("a", read.model)
        // The root write finds the root key, not a key "under" the string's fake header.
        val out = AgentToml.setRootString(text, "model", "b")
        assertEquals("${bom}developer_instructions = \"\"\"\n[features]\nskills = true\n\"\"\"\nmodel = \"b\"", out)
    }

    @Test
    fun `a BOM is kept on write and the first line's key is replaced, not duplicated`() {
        val text = "${bom}model = \"a\"\n[features]\nskills = true\n"
        val out = AgentToml.setRootString(text, "model", "b")
        assertTrue(out.startsWith(bom))
        assertEquals(1, Regex("""(?m)^\uFEFF?model = """).findAll(out).count())
        assertEquals("${bom}model = \"b\"\n[features]\nskills = true", out)

        val patched = AgentToml.patchRootBoolLine(text, AgentToml.CODEX_SUPPRESS_UNSTABLE_WARNING_KEY, true)
        assertEquals("${bom}model = \"a\"\nsuppress_unstable_features_warning = true\n[features]\nskills = true\n", patched)

        val bool = AgentToml.setRootBool("${bom}flag = true\n", "flag", false)
        assertEquals("${bom}flag = false", bool)

        val section = AgentToml.upsertSectionBool(text, "features", "skills", null)
        assertEquals("${bom}model = \"a\"", section)
    }

    @Test
    fun `patchCodex keeps a BOM once, at the start`() {
        val text = "${bom}model = \"a\"\n"
        val out = AgentToml.patchCodex(text, AgentDraft(model = "b"))
        assertTrue(out.startsWith(bom))
        assertEquals(1, out.count { it == '\uFEFF' })
        assertEquals("b", AgentToml.extractCodexToml(out).model)
        assertEquals(1, Regex("""(?m)^\uFEFF?model = """).findAll(out).count())
    }

    // endregion
}
