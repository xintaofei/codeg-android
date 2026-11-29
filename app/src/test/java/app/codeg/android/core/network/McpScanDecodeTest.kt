package app.codeg.android.core.network

import app.codeg.android.core.model.LocalMcpScan
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The interim legacy MCP page (sync phase 1; deleted with the page in phase 2): since server
 * 0.30.2 `mcp_scan_local` answers `{servers, warnings}`, which the page used to fail to
 * decode as a bare array. While any agent config is unreadable, saving is refused.
 */
class McpScanDecodeTest {

    private fun client(body: String) = CodegClient(
        "https://example.test", "tok",
        HttpClient(MockEngine {
            respond(ByteReadChannel(body), HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
        }),
    )

    @Test
    fun `the object shape decodes servers and warnings`() = runTest {
        val scan = client(
            """{"servers":[{"id":"github","spec":{"type":"stdio","command":"npx","env":{"GITHUB_TOKEN":"x"}},
                  "apps":["claude_code","codex"]}],
                "warnings":[{"app":"gemini","message":"expected value at line 3"}]}""",
        ).mcpScanLocal()
        assertEquals(listOf("github"), scan.servers.map { it.id })
        assertEquals(listOf("claude_code", "codex"), scan.servers.single().apps)
        // Spec keys round-trip verbatim (a JsonElement, untouched by the naming strategy).
        assertTrue(scan.servers.single().spec.toString().contains("GITHUB_TOKEN"))
        assertEquals("gemini", scan.warnings.single().app)
        assertEquals("Gemini CLI", scan.warnings.single().agentName)
        assertFalse(scan.canSave)
    }

    @Test
    fun `a clean scan can save`() = runTest {
        val scan = client("""{"servers":[],"warnings":[]}""").mcpScanLocal()
        assertTrue(scan.servers.isEmpty())
        assertTrue(scan.canSave)
    }

    @Test
    fun `a bare array still decodes, as servers only`() {
        val scan = LocalMcpScan.decode(
            CodegJson.response.parseToJsonElement("""[{"id":"a","spec":{},"apps":[]}]"""),
        )
        assertEquals(listOf("a"), scan.servers.map { it.id })
        assertTrue(scan.canSave)
    }
}
