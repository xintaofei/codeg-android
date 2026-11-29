package app.codeg.android.core.network

import app.codeg.android.core.model.McpApplyResult
import app.codeg.android.core.model.McpDefinitionView
import app.codeg.android.core.model.McpInventory
import app.codeg.android.core.model.McpOp
import app.codeg.android.core.model.mcpApplyBody
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import kotlinx.serialization.json.add
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Shared MCP engine fixtures (`commands/mcp_engine/model.rs`, codeg 0.50.1): snake_case
 *  throughout; env / headers / extra as the agents wrote them. */
object McpFixtures {
    val inventory = """{
      "agents":[
        {"agent":"claude_code","installed":true,
         "config":{"path":"/h/.claude.json","format":"json","status":"ok","basis":"aaa","symlink":false,"comments_lost_on_write":false,
                   "related":[{"role":"plugin_gate","path":"/h/.claude/settings.json"}]},
         "writable":true,"transports":["stdio","http","sse"],"delivery":"agent_file","can_disable":true,"codeg_mcp":true,
         "session_capabilities":null,
         "entries":[
           {"key":"github","definition":{"type":"stdio","command":"npx","args":["-y","@gh/mcp"],"env":{"GITHUB_PERSONAL_ACCESS_TOKEN":"ghp_secret"}},
            "extra":{"alwaysAllow":["read"]},"enabled":true,"fingerprint":"fpA","read_only":false,"reserved":false,"legacy":false,"problems":[]},
           {"key":"codeg-mcp","definition":{"type":"stdio","command":"codeg-mcp"},"extra":{},"enabled":true,"fingerprint":"fpR",
            "read_only":true,"reserved":true,"legacy":false,"problems":[{"code":"reserved_key"}]}
         ]},
        {"agent":"codex","installed":true,
         "config":{"path":"/h/.codex/config.toml","format":"toml","status":"ok","basis":"bbb","symlink":false,"comments_lost_on_write":false,"related":[]},
         "writable":true,"transports":["stdio","http"],"delivery":"agent_file","can_disable":false,"codeg_mcp":true,"session_capabilities":null,
         "entries":[
           {"key":"github","definition":{"type":"stdio","command":"npx","args":["-y","@gh/mcp@2"]},"extra":{},"enabled":true,"fingerprint":"fpB",
            "read_only":false,"reserved":false,"legacy":false,"problems":[]}
         ]},
        {"agent":"gemini","installed":true,
         "config":{"path":"/h/.gemini/settings.json","format":"json","status":"ok","basis":"ccc","symlink":false,"comments_lost_on_write":false,"related":[]},
         "writable":true,"transports":["stdio","http","sse"],"delivery":"agent_file","can_disable":false,"codeg_mcp":true,"session_capabilities":null,
         "entries":[
           {"key":"github","definition":{"type":"stdio","command":"npx","args":["-y","@gh/mcp"],"env":{"GITHUB_PERSONAL_ACCESS_TOKEN":"ghp_secret"}},
            "extra":{},"enabled":true,"fingerprint":"fpA","read_only":false,"reserved":false,"legacy":false,"problems":[]},
           {"key":"1","definition":null,"extra":{},"enabled":true,"fingerprint":null,"read_only":true,"reserved":false,"legacy":false,
            "problems":[{"code":"duplicate_key"}]}
         ]},
        {"agent":"code_buddy","installed":true,
         "config":{"path":"/h/.codebuddy.json","format":"json","status":"ok","basis":"ddd","symlink":false,"comments_lost_on_write":false,
                   "related":[{"role":"plugin_gate","path":"/h/.codebuddy/settings.json","reason":{"code":"related_file_unreadable"}}]},
         "writable":true,"transports":["stdio","http","sse"],"delivery":"agent_file","can_disable":true,"codeg_mcp":false,"session_capabilities":null,
         "entries":[]},
        {"agent":"cline","installed":false,
         "config":{"path":"/h/cline.json","format":"json","status":"unreadable","reason":{"code":"invalid_json","detail":"line 3"},"basis":null,
                   "symlink":false,"comments_lost_on_write":false,"related":[]},
         "writable":false,"transports":["stdio"],"delivery":"agent_file","can_disable":true,"codeg_mcp":false,"session_capabilities":null,"entries":[]},
        {"agent":"kiro","installed":true,
         "config":{"path":"/h/.kiro/mcp.json","format":"json","status":"ok","basis":"missing","symlink":false,"comments_lost_on_write":false,"related":[]},
         "writable":true,"transports":["stdio","http","sse"],"delivery":"codeg_session","can_disable":true,"codeg_mcp":true,
         "session_capabilities":{"http":true,"sse":false,"recorded_at":"2026-11-29T05:26:21Z"},
         "entries":[
           {"key":"remote","definition":{"type":"sse","url":"https://api.example.com/sse?token=abc","headers":{"X-Api-Key":"k1","Accept":"text/event-stream"}},
            "extra":{},"enabled":true,"fingerprint":"fpS","read_only":false,"reserved":false,"legacy":false,"problems":[]}
         ]},
        {"agent":"future_agent","installed":true,
         "config":{"path":"/h/future.json","format":"json","status":"ok","basis":"eee","symlink":false,"comments_lost_on_write":false,"related":[]},
         "writable":true,"transports":["stdio"],"delivery":"agent_file","can_disable":true,"codeg_mcp":false,"session_capabilities":null,"entries":[]}
      ],
      "reserved_keys":["codeg-mcp"],"key_pattern":"^[A-Za-z0-9_-]{1,64}$"}"""

    val writeFailed = """{"outcome":"write_failed","ok":false,"agents":[
      {"agent":"claude_code","path":"/h/.claude.json","status":"restore_skipped","basis":"a2","issues":[{"code":"changed_after_write","detail":"/h/.claude.json"}],
       "warnings":[],"ops":[{"index":0,"key":"github","effect":"updated"}],"writes":[{"path":"/h/.claude.json","role":"servers","creates":false}],
       "backup_paths":["/h/.codeg/mcp-backups/claude.json.1"]},
      {"agent":"gemini","path":"/h/.gemini/settings.json","status":"restore_failed","basis":null,"issues":[{"code":"restore_failed","detail":"/h/.gemini/settings.json"}],
       "warnings":[],"ops":[{"index":1,"key":"github","effect":"updated"}],"writes":[],"backup_paths":["/h/.codeg/mcp-backups/gemini.json.1"]},
      {"agent":"codex","path":"/h/.codex/config.toml","status":"write_failed","basis":"bbb","issues":[{"code":"write_failed","op_index":2,"key":"github","detail":"EACCES"}],
       "warnings":[{"code":"yaml_comments_lost"}],"ops":[],"writes":[],"backup_paths":[]}]}"""
}

class McpEngineWireTest {

    private val sent = mutableListOf<Pair<String, String>>()

    private fun client(vararg answers: String): CodegClient {
        val queue = answers.toMutableList()
        val engine = MockEngine { req ->
            sent += req.url.encodedPath.removePrefix("/api/") to (req.body as io.ktor.http.content.TextContent).text
            respond(ByteReadChannel(queue.removeAt(0)), HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
        }
        return CodegClient("https://example.test", "tok", HttpClient(engine))
    }

    @Test
    fun `the inventory decodes with the snake_case codec, every flag and the agents' own keys intact`() = runTest {
        val inv = client(McpFixtures.inventory).mcpInventory()
        assertEquals("mcp_inventory" to "{}", sent.single())
        assertEquals(7, inv.agents.size)
        val claude = inv.agents[0]
        assertTrue(claude.canDisable && claude.codegMcp && claude.writable)
        val github = claude.entries[0]
        // Map keys are no class properties: no naming strategy renames them.
        assertEquals(
            "ghp_secret",
            ((github.definition!!["env"] as kotlinx.serialization.json.JsonObject)["GITHUB_PERSONAL_ACCESS_TOKEN"] as JsonPrimitive).content,
        )
        assertTrue("alwaysAllow" in github.extra)
        assertTrue(claude.entries[1].readOnly && claude.entries[1].reserved)
        assertFalse(inv.agents[1].canDisable)
        assertNull(inv.agents[4].config.basis)
        assertEquals("invalid_json", inv.agents[4].config.reason!!.code)
        assertEquals("related_file_unreadable", inv.agents[3].config.related.single().reason!!.code)
        assertEquals("2026-11-29T05:26:21Z", inv.agents[5].sessionCapabilities!!.recordedAt)
        assertEquals("future_agent", inv.agents[6].agent)
        assertEquals(listOf("codeg-mcp"), inv.reservedKeys)
        assertEquals("^[A-Za-z0-9_-]{1,64}$", inv.keyPattern)
        val remote = McpDefinitionView.of(inv.agents[5].entries.single().definition!!) as McpDefinitionView.Remote
        assertEquals("k1", remote.headers["X-Api-Key"])
    }

    @Test
    fun `counterfactual - the camelCase codec misses every two-word flag`() {
        val inv = CodegJson.camel.decodeFromString(McpInventory.serializer(), McpFixtures.inventory)
        // `can_disable` is not `canDisable`: read this way every agent would look flagless.
        assertFalse(inv.agents[0].canDisable)
        assertTrue(inv.reservedKeys.isEmpty())
    }

    @Test
    fun `the four ops encode exactly as the engine's serde shape, with snake_case keys`() {
        val def = buildJsonObject {
            put("type", "stdio")
            put("command", "npx")
            putJsonArray("args") { add("-y") }
            putJsonObject("env") { put("T", "x") }
        }
        assertEquals(
            """{"basis":{"codex":"bbb","claude_code":"aaa"},"ops":[""" +
                """{"agent":"codex","key":"github","action":"set","definition":{"type":"stdio","command":"npx","args":["-y"],"env":{"T":"x"}}},""" +
                """{"agent":"codex","key":"github","action":"remove"},""" +
                """{"agent":"claude_code","key":"github","action":"set_enabled","enabled":false},""" +
                """{"agent":"gemini","key":"old","action":"rename","new_key":"new"}],"preflight":true}""",
            mcpApplyBody(
                linkedMapOf("codex" to "bbb", "claude_code" to "aaa"),
                listOf(
                    McpOp.Set("codex", "github", def),
                    McpOp.Remove("codex", "github"),
                    McpOp.SetEnabled("claude_code", "github", false),
                    McpOp.Rename("gemini", "old", "new"),
                ),
                preflight = true,
            ),
        )
    }

    @Test
    fun `apply goes out as the engine reads it and its results decode, restore states and backups included`() = runTest {
        val c = client(McpFixtures.writeFailed)
        val result = c.mcpApply(mapOf("claude_code" to "aaa"), listOf(McpOp.Remove("claude_code", "github")), preflight = false)
        assertEquals(
            "mcp_apply" to """{"basis":{"claude_code":"aaa"},"ops":[{"agent":"claude_code","key":"github","action":"remove"}],"preflight":false}""",
            sent.single(),
        )
        assertEquals("write_failed", result.outcome)
        val (skipped, failed, codex) = result.agents
        assertEquals("restore_skipped", skipped.status)
        assertEquals(listOf("/h/.codeg/mcp-backups/claude.json.1"), skipped.backupPaths)
        assertEquals("restore_failed", failed.status)
        assertNull(failed.basis)
        assertEquals(2, codex.issues.single().opIndex)
        assertEquals("yaml_comments_lost", codex.warnings.single().code)
        assertEquals("updated", skipped.ops.single().effect)
    }

    @Test
    fun `every outcome decodes, an unknown one too`() {
        for (outcome in listOf("preflight", "applied", "changed_elsewhere", "invalid", "busy", "write_failed", "rolled_sideways")) {
            val r = CodegJson.response.decodeFromString(McpApplyResult.serializer(), """{"outcome":"$outcome","ok":false,"agents":[
                {"agent":"codex","path":"p","status":"invalid","basis":null,"issues":[{"code":"basis_required"}],"warnings":[],"ops":[],"writes":[],"backup_paths":[]}]}""")
            assertEquals(outcome, r.outcome)
            assertEquals("basis_required", r.agents.single().issues.single().code)
        }
    }

    @Test
    fun `parse_snippet sends the text and reads what it found`() = runTest {
        val c = client(
            """{"format":"json_servers","servers":[{"key":"a","definition":{"type":"http","url":"https://a"},"extra":{"alwaysAllow":[]},"problems":[]},
                {"key":null,"definition":null,"extra":{},"problems":[{"code":"missing_command_or_url"}]}],"problems":[]}""",
            """{"format":"toml_server","servers":[{"key":null,"definition":{"type":"stdio","command":"x"},"extra":{},"problems":[]}],"problems":[]}""",
            """{"format":"unknown","servers":[],"problems":[{"code":"snippet_unrecognized"}]}""",
        )
        val json = c.mcpParseSnippet("{\"mcpServers\":{}}")
        assertEquals("""{"text":"{\"mcpServers\":{}}"}""", sent.single().second)
        assertEquals("a", json.servers[0].key)
        assertTrue("alwaysAllow" in json.servers[0].extra)
        assertNull(json.servers[1].definition)
        assertEquals("toml_server", c.mcpParseSnippet("command = 'x'").format)
        assertEquals("snippet_unrecognized", c.mcpParseSnippet("?").problems.single().code)
    }
}
