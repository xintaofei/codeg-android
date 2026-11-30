package app.codeg.android.feature.settings.mcp

import app.codeg.android.core.model.McpApplyResult
import app.codeg.android.core.model.McpInventory
import app.codeg.android.core.model.McpOp
import app.codeg.android.core.model.McpSnippet
import app.codeg.android.core.network.CodegJson
import app.codeg.android.core.network.McpFixtures
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The pure MCP model — the desktop's `src/lib/mcp` tests cases, against the shared fixture. */
class McpModelTest {

    private val inventory = CodegJson.response.decodeFromString(McpInventory.serializer(), McpFixtures.inventory)
    private val model = McpModel.of(inventory)
    private fun state(agent: String, key: String) = agentServerState(model.server(key)!!, model.agent(agent)!!, model.rules)

    @Test
    fun `servers group by key, definitions apart and the most widely held first`() {
        assertEquals(listOf("1", "codeg-mcp", "github", "remote"), model.servers.map { it.key })
        val github = model.server("github")!!
        assertEquals(listOf("A", "B"), github.groups.map { it.letter })
        // fpA is held by Claude Code and Gemini, fpB by Codex alone.
        assertEquals(listOf("claude_code", "gemini"), github.groups[0].holders.map { it.info.id })
        assertEquals(listOf("codex"), github.groups[1].holders.map { it.info.id })
        assertEquals(listOf("stdio"), github.transports)
        assertTrue(model.server("codeg-mcp")!!.reserved)
        assertTrue(model.server("1")!!.undescribed.single().entry.problems.any { it.code == "duplicate_key" })
        assertTrue(model.server("1")!!.hasProblems)
    }

    @Test
    fun `the switch - off flag, remove to disable, add with a choice, and nothing for what is blocked`() {
        assertEquals(McpSwitch(true, McpSwitchAction.Disable), switchOf(state("claude_code", "github")))
        // Codex has no off flag: off removes.
        assertEquals(McpSwitch(true, McpSwitchAction.RemoveToDisable), switchOf(state("codex", "github")))
        // Kiro lacks it and could take either definition.
        assertEquals(McpSwitch(false, McpSwitchAction.Add(listOf(0, 1))), switchOf(state("kiro", "github")))
        // CodeBuddy's settings.json cannot be edited: listed, not added to.
        val buddy = state("code_buddy", "github") as McpAgentServerState.Absent
        assertTrue(buddy.block is McpAddBlock.Agent)
        assertNull(switchOf(buddy).action)
        // Cline's file is unreadable; the reserved entry takes nothing; an unknown agent neither.
        assertNull(switchOf(state("cline", "github")).action)
        assertNull(switchOf(state("claude_code", "codeg-mcp")).action)
        assertEquals(McpAgentBlock.UnknownAgent, model.agent("future_agent")!!.editBlock)
        assertNull(switchOf(state("future_agent", "github")).action)
        // Codex holds only stdio/http: an sse server cannot go there.
        assertEquals(McpAddBlock.Transport(listOf("sse")), (state("codex", "remote") as McpAgentServerState.Absent).block)
    }

    @Test
    fun `skipped in sessions, folding, and the agents in trouble`() {
        val kiro = model.agent("kiro")!!
        assertTrue(isSkippedInSessions(kiro, kiro.inventory.entries.single()))
        assertFalse(isSkippedInSessions(model.agent("claude_code")!!, model.agent("claude_code")!!.inventory.entries[0]))
        // Cline is not installed, but its file is in trouble: it stays in view.
        assertFalse(isFolded(model.agent("cline")!!))
        assertEquals(listOf("code_buddy", "cline"), model.troubledAgents.map { it.id })
    }

    @Test
    fun `targets, editable holders and keys`() {
        val codex = model.agent("codex")!!
        assertEquals(McpTargetBlock.Transport("sse"), setTargetBlock(codex, "sse", "x", model.rules))
        assertNull(setTargetBlock(codex, "stdio", "github", model.rules))
        assertTrue(setTargetBlock(model.agent("claude_code")!!, "stdio", "codeg-mcp", model.rules) is McpTargetBlock.Entry)
        assertEquals(McpTargetBlock.Key(McpKeyProblem.INVALID), setTargetBlock(codex, "stdio", "a.b", model.rules, newKey = true))
        assertEquals(listOf("claude_code", "codex", "gemini"), editableHolders(model, "github"))
        // Installed, writable, holding stdio: not Cline (not installed), not the unknown agent.
        assertEquals(listOf("claude_code", "codex", "gemini", "kiro"), defaultCreateTargets(model, "stdio"))
        assertEquals(McpKeyProblem.RESERVED, newKeyProblem("codeg-mcp", model.rules))
        assertEquals(McpKeyProblem.EMPTY, newKeyProblem("", model.rules))
        assertNull(newKeyProblem("my_server-2", model.rules))
    }

    @Test
    fun `basis comes from the inventory, never null, and the preflight's wins at commit`() {
        val plan = planOf(removeOps("github", listOf("claude_code", "cline")), inventory)
        // Cline's file could not be read: no basis for it (the engine says so).
        assertEquals(mapOf("claude_code" to "aaa"), plan.basis)
        val preflight = CodegJson.response.decodeFromString(McpApplyResult.serializer(), """{"outcome":"preflight","ok":true,"agents":[
            {"agent":"claude_code","path":"p","status":"ready","basis":"aaa2","issues":[],"warnings":[],"ops":[],"writes":[],"backup_paths":[]},
            {"agent":"future_agent","path":"p","status":"ready","basis":"f","issues":[],"warnings":[],"ops":[],"writes":[],"backup_paths":[]}]}""")
        assertEquals(mapOf("claude_code" to "aaa2"), commitBasis(plan, preflight))
    }

    @Test
    fun `headlines, never success for what is unknown`() {
        fun r(outcome: String, ok: Boolean) = McpApplyResult(outcome, ok)
        assertEquals(McpHeadline.READY, headlineOf(r("preflight", true)))
        assertEquals(McpHeadline.BLOCKED, headlineOf(r("preflight", false)))
        assertEquals(McpHeadline.SAVED, headlineOf(r("applied", true)))
        assertEquals(McpHeadline.UNKNOWN, headlineOf(r("applied", false)))
        assertEquals(McpHeadline.UNKNOWN, headlineOf(r("rolled_sideways", true)))
        assertFalse(isSaved(r("rolled_sideways", true)))
        val failed = CodegJson.response.decodeFromString(McpApplyResult.serializer(), McpFixtures.writeFailed)
        assertEquals(McpHeadline.WRITE_FAILED, headlineOf(failed))
        assertTrue(changedFiles(failed))
        assertEquals(listOf(true, true, false), failed.agents.map(::showsBackups))
    }

    @Test
    fun `secrets are masked by name and by look`() {
        assertTrue(McpSecrets.isSecretEntry("GITHUB_PERSONAL_ACCESS_TOKEN", "x"))
        assertTrue(McpSecrets.isSecretEntry("X-Api-Key", "x"))
        assertTrue(McpSecrets.isSecretEntry("PLAIN", "sk-abc"))
        assertFalse(McpSecrets.isSecretEntry("Accept", "text/event-stream"))
        val args = listOf("--token", "abc", "--api-key=xyz", "Bearer t0k", "ghp_123", "plain")
        assertEquals(listOf("--token", McpSecrets.MASK, "--api-key=${McpSecrets.MASK}", "Bearer ${McpSecrets.MASK}", McpSecrets.MASK, "plain"), args.indices.map { McpSecrets.maskArg(args, it) })
        assertEquals("https://api.example.com/sse?token=${McpSecrets.MASK}&v=1", McpSecrets.maskUrl("https://api.example.com/sse?token=abc&v=1"))
        assertEquals("https://u:${McpSecrets.MASK}@h/x", McpSecrets.maskUrl("https://u:pw@h/x"))
        assertEquals("https://h/x?q=1", McpSecrets.maskUrl("https://h/x?q=1"))
    }

    @Test
    fun `an editor's drift is a changed fingerprint or a holder gone`() {
        val group = model.server("github")!!.groups[0]
        val snapshot = snapshotOf(group)
        assertEquals(mapOf("claude_code" to "fpA", "gemini" to "fpA"), snapshot)
        assertNull(editorDrift(snapshot, model.server("github")))
        val changed = McpModel.of(CodegJson.response.decodeFromString(McpInventory.serializer(), McpFixtures.inventory.replaceFirst("\"fpA\"", "\"fpZ\"")))
        assertEquals(McpDrift.CHANGED, editorDrift(snapshot, changed.server("github")))
        assertEquals(McpDrift.REMOVED, editorDrift(snapshot, null))
    }

    @Test
    fun `a paste writes each ticked server's definition to the agents that can hold it`() {
        val snippet = CodegJson.response.decodeFromString(McpSnippet.serializer(), """{"format":"json_servers","servers":[
            {"key":"web","definition":{"type":"sse","url":"https://w"},"extra":{"alwaysAllow":[]},"problems":[]},
            {"key":null,"definition":{"type":"stdio","command":"x"},"extra":{},"problems":[]},
            {"key":"bad","definition":null,"extra":{},"problems":[{"code":"missing_command_or_url"}]}],"problems":[]}""")
        val choices = pasteChoicesOf(snippet)
        assertEquals(listOf(true, true, false), choices.map { it.chosen })
        // The unnamed one needs a name before anything is written.
        assertEquals(McpPasteIssue.Key(McpKeyProblem.EMPTY), pasteIssue(snippet, choices, 1, model))
        assertFalse(pasteReady(snippet, choices, listOf("codex", "kiro"), model))
        val named = choices.toMutableList().also { it[1] = it[1].copy(name = "web") }
        assertEquals(McpPasteIssue.Repeated, pasteIssue(snippet, named, 1, model))
        named[1] = named[1].copy(name = "local")
        val ops = pasteOps(snippet, named, listOf("codex", "kiro"), model)
        // Codex cannot hold sse: web goes to Kiro only; no `extra` is in any op.
        assertEquals(listOf("kiro" to "web", "codex" to "local", "kiro" to "local"), ops.map { it.agent to it.key })
        assertTrue(ops.all { it is McpOp.Set && "alwaysAllow" !in it.definition })
    }

    @Test
    fun `a diagnostic's source excerpt and secrets never reach a read-only view`() {
        // `toml_edit`'s error on a line with inline `http_headers`.
        val detail = "TOML parse error at line 3, column 52\n  |\n3 | github = { url = \"https://x\", http_headers = { Authorization = \"Bearer ghp_abcdef123\" } \n  |                                                    ^\nexpected `}`\n"
        val shown = McpSecrets.redactDetail(detail)
        assertEquals("TOML parse error at line 3, column 52 expected `}`", shown)
        // What a message still echoes is masked: named secrets, bearer tokens, known prefixes, quoted values.
        assertTrue("ghp_" !in McpSecrets.redactDetail("bad value ghp_abcdef123 here"))
        assertTrue("s3cr3t" !in McpSecrets.redactDetail("invalid type: string \"s3cr3t-value\", expected map"))
        assertTrue("xyz" !in McpSecrets.redactDetail("api_key=xyz"))
        assertTrue("abc123" !in McpSecrets.redactDetail("Authorization: Bearer abc123"))
        // A path stays.
        assertEquals("/h/.codex/config.toml.lock", McpSecrets.redactDetail("/h/.codex/config.toml.lock"))
    }

    @Test
    fun `a pasted server the engine read with changes comes unticked`() {
        val snippet = CodegJson.response.decodeFromString(McpSnippet.serializer(), """{"format":"json_servers","servers":[
            {"key":"a","definition":{"type":"http","url":"https://a"},"extra":{},"problems":[{"code":"invalid_headers"}]},
            {"key":"b.c","definition":{"type":"http","url":"https://b"},"extra":{},"problems":[{"code":"key_invalid","field":"key"}]}],"problems":[]}""")
        // Only its own name's problem leaves it ticked (the name field then says what to fix).
        assertEquals(listOf(false, true), pasteChoicesOf(snippet).map { it.chosen })
    }

    @Test
    fun `only allowlisted details are shown, and a parse error only by its location`() {
        // `unsupported_type` echoes the value verbatim, a URL with credentials say: never shown.
        assertNull(McpTexts.safeDetail("unsupported_type", "https://user:pw@host"))
        assertNull(McpTexts.safeDetail("rejected_by_agent", "Authorization: Bearer x"))
        assertNull(McpTexts.safeDetail("some_new_code", "anything"))
        assertEquals("line 3, column 52", McpTexts.safeDetail("invalid_toml", "TOML parse error at line 3, column 52\n3 | token = \"s\""))
        assertEquals("line 1, column 9", McpTexts.safeDetail("invalid_json", "expected value at line 1 column 9"))
        assertNull(McpTexts.safeDetail("invalid_yaml", "something without a place: secret"))
        assertEquals("/h/.codex/config.toml.lock", McpTexts.safeDetail("lock_held", "/h/.codex/config.toml.lock"))
        assertEquals("sse", McpTexts.safeDetail("transport_unsupported", "sse"))
        assertNull(McpTexts.safeDetail("unsupported_transport", "https://x?token=y"))
    }

    @Test
    fun `a parser error shows its line and column only, never a path or value quoted in its text`() {
        val toml = "TOML parse error at line 4, column 22\n  |\n4 | Authorization = \"Bearer /demo-token\n  |                      ^\ninvalid basic string, expected `\"`, found /demo-token\n"
        assertEquals("line 4, column 22", McpTexts.safeDetail("invalid_toml", toml))
        // The location read only where the parser puts it — not from quoted text.
        assertEquals("line 3, column 9", McpTexts.safeDetail("invalid_json", "invalid type: string \"/etc/line 9 column 9\" at line 3 column 9"))
        assertNull(McpTexts.safeDetail("invalid_yaml", "found /demo-token, line 2 column 3 is wrong here: /home/me"))
    }
}
