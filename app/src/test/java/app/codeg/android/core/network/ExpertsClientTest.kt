package app.codeg.android.core.network

import app.codeg.android.core.model.AgentType
import app.codeg.android.core.model.ExpertInstallStatus
import app.codeg.android.core.model.ExpertLinkOp
import app.codeg.android.core.model.ExpertLinkOpResult
import app.codeg.android.core.model.ExpertLinkState
import app.codeg.android.core.model.ExpertListItem
import app.codeg.android.feature.sessiondetail.ComposeInsert
import app.codeg.android.feature.settings.ExpertOpError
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Experts on the routes a 0.46+ server still has (`experts_list_all_install_statuses`,
 * `experts_apply_links`, both ≥ 0.44 — the per-expert routes were removed in 0.46), and the
 * compose "+" list built from them (`experts_list_for_agent` is gone since 0.18).
 */
class ExpertsClientTest {

    private val sentBodies = mutableListOf<String>()
    private val sentPaths = mutableListOf<String>()

    private fun client(vararg responses: String): CodegClient {
        val queue = responses.toMutableList()
        val engine = MockEngine { request ->
            sentPaths += request.url.encodedPath
            sentBodies += (request.body as io.ktor.http.content.TextContent).text
            respond(
                content = ByteReadChannel(queue.removeAt(0)),
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, "application/json"),
            )
        }
        return CodegClient("https://example.test", "tok", HttpClient(engine))
    }

    private fun item(id: String, extra: String = "") =
        """{"metadata":{"id":"$id","category":"planning","icon":null,"sort_order":1,
            "display_name":{"en":"$id"},"description":{},"bundled_hash":"h"},
            "installed_centrally":true,"user_modified":false,"central_path":"/s/$id"$extra}"""

    @Test
    fun `name_taken decodes on a current server and reads false without it`() = runTest {
        val c = client("[${item("a", ""","name_taken":true""")},${item("b")}]")
        val list = c.expertsList()
        assertEquals(listOf(true, false), list.map { it.nameTaken })
        assertEquals("/api/experts_list", sentPaths.single())
    }

    @Test
    fun `the matrix decodes camelCase, a custom agent and a state this build does not know`() = runTest {
        val c = client(
            """[{"expertId":"a","agentType":"claude_code","state":"linked_to_codeg","linkPath":"/l",
                 "targetPath":"/t","expectedTargetPath":"/t","copyMode":false},
                {"expertId":"a","agentType":"custom:foo","state":"some_future_state","linkPath":"/l2",
                 "targetPath":null,"expectedTargetPath":"/t2","copyMode":true}]""",
        )
        val statuses = c.expertsAllInstallStatuses()
        assertEquals("/api/experts_list_all_install_statuses", sentPaths.single())
        assertEquals("{}", sentBodies.single())
        assertEquals(ExpertLinkState.LINKED_TO_CODEG, statuses[0].state)
        assertEquals(AgentType.Custom("foo"), statuses[1].agentType)
        assertEquals(ExpertLinkState.UNKNOWN, statuses[1].state)
        assertFalse(statuses[1].state.isLinked)
        assertTrue(statuses[1].copyMode)
    }

    @Test
    fun `apply_links sends exactly one camelCase op and reads each result`() = runTest {
        val c = client(
            """[{"expertId":"x","agentType":"claude_code","ok":true,
                 "status":{"expertId":"x","agentType":"claude_code","state":"linked_to_codeg",
                   "linkPath":"/l","targetPath":"/t","expectedTargetPath":"/t","copyMode":false},
                 "error":null,"code":null}]""",
        )
        val results = c.expertsApplyLinks(listOf(ExpertLinkOp("x", AgentType.CLAUDE_CODE, true)))
        assertEquals("/api/experts_apply_links", sentPaths.single())
        assertEquals("""{"ops":[{"expertId":"x","agentType":"claude_code","enable":true}]}""", sentBodies.single())
        assertTrue(results.single().ok)
        assertEquals(ExpertLinkState.LINKED_TO_CODEG, results.single().status?.state)
    }

    @Test
    fun `a refused op carries its code, and a whole-batch lock refusal reads per op`() = runTest {
        val c = client(
            """[{"expertId":"x","agentType":"cline","ok":false,"status":null,
                 "error":"cline shares its skills directory","code":"acknowledgement_required"}]""",
            """[{"expertId":"x","agentType":"cline","ok":false,"error":"busy","code":"lock_busy"},
                {"expertId":"y","agentType":"cline","ok":false,"error":"busy","code":"lock_busy"}]""",
        )
        val ack = c.expertsApplyLinks(listOf(ExpertLinkOp("x", AgentType.CLINE, true))).single()
        assertEquals(ExpertOpError.AckRequired, ExpertOpError.from(ack))
        assertNull(ack.status)
        val busy = c.expertsApplyLinks(listOf(ExpertLinkOp("x", AgentType.CLINE, true), ExpertLinkOp("y", AgentType.CLINE, false)))
        assertEquals(listOf(ExpertOpError.Busy, ExpertOpError.Busy), busy.map(ExpertOpError::from))
    }

    @Test
    fun `every known code has its own words, and anything else is the server's text`() {
        fun r(code: String?, error: String? = "English") = ExpertLinkOpResult(code = code, error = error)
        val expected = mapOf(
            "name_taken" to ExpertOpError.NameTaken,
            "lock_held" to ExpertOpError.Busy,
            "target_occupied" to ExpertOpError.TargetOccupied,
            "target_linked_elsewhere" to ExpertOpError.LinkedElsewhere,
            "target_broken" to ExpertOpError.Broken,
            "skill_not_found" to ExpertOpError.NotInStore,
            "agent_unsupported" to ExpertOpError.Unsupported,
            "plugin_owned" to ExpertOpError.PluginOwned,
        )
        for ((code, err) in expected) assertEquals(code, err, ExpertOpError.from(r(code)))
        assertEquals(ExpertOpError.Raw("link failed: /x"), ExpertOpError.from(r("link_failed", "link failed: /x")))
        assertEquals(ExpertOpError.Raw("English"), ExpertOpError.from(r(null)))
        assertEquals(ExpertOpError.Raw("io_error"), ExpertOpError.from(r("io_error", null)))
    }

    @Test
    fun `the compose list keeps only experts linked to this agent through Codeg`() {
        fun cat(id: String) = CodegJson.response.decodeFromString(ExpertListItem.serializer(), item(id))
        fun cell(id: String, agent: AgentType, state: ExpertLinkState) =
            ExpertInstallStatus(expertId = id, agentType = agent, state = state)
        val catalog = listOf(cat("a"), cat("b"), cat("c"), cat("d"))
        val statuses = listOf(
            cell("a", AgentType.CLAUDE_CODE, ExpertLinkState.LINKED_TO_CODEG),
            cell("b", AgentType.CLAUDE_CODE, ExpertLinkState.LINKED_ELSEWHERE), // name taken
            cell("c", AgentType.CODEX, ExpertLinkState.LINKED_TO_CODEG), // another agent
            cell("d", AgentType.CLAUDE_CODE, ExpertLinkState.NOT_LINKED),
        )
        val out = ComposeInsert.expertsFor(AgentType.CLAUDE_CODE, catalog, statuses)
        assertEquals(listOf("a"), out.items.map { it.id })
        assertEquals(setOf("a", "b", "c", "d"), out.knownIds)
    }
}
