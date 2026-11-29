package app.codeg.android.feature.sessions

import app.codeg.android.core.model.AgentType
import app.codeg.android.core.model.ConversationStatus
import app.codeg.android.core.model.ConversationSummary
import app.codeg.android.core.model.FolderDetail
import app.codeg.android.core.network.CodegClient
import app.codeg.android.core.network.CodegJson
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
import java.time.Instant

/**
 * A personal assistant's dispatches (server ≥ 0.49, `source: "personal_agent"`) stay out of
 * every list — the mobile app has no assistant surface (sync plan U8) — and so do the folders
 * they leave behind: the assistant's own `Personal agent` folder and a chat folder whose chat
 * is hidden. A `cli` conversation is ordinary.
 */
class AssistantWorkFilterTest {

    private fun summaryJson(id: Int, folderId: Int, extra: String = "") =
        """{"id":$id,"folder_id":$folderId,"agent_type":"claude_code","status":"completed",
            "created_at":"2026-11-29T00:00:00Z","updated_at":"2026-11-29T00:00:0${id % 10}Z"$extra}"""

    private val dispatched = summaryJson(1, 5, ""","source":"personal_agent","bot_uid":"b-1","assistant_name":"Ada"""")
    private val fromCli = summaryJson(2, 6, ""","source":"cli"""")
    private val plain = summaryJson(3, 6)

    @Test
    fun `the source decodes, and only personal_agent is assistant work`() {
        val decoded = listOf(dispatched, fromCli, plain).map {
            CodegJson.response.decodeFromString(ConversationSummary.serializer(), it)
        }
        assertEquals(listOf("personal_agent", "cli", null), decoded.map { it.source })
        assertEquals(listOf(true, false, false), decoded.map { it.isAssistantWork })
    }

    @Test
    fun `the client's one list entry point drops the assistant's dispatches`() = runTest {
        val engine = MockEngine {
            respond(
                content = ByteReadChannel("[$dispatched,$fromCli,$plain]"),
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, "application/json"),
            )
        }
        val client = CodegClient("https://example.test", "tok", HttpClient(engine))
        // Counterfactual: without the filter in listConversations all three come back.
        assertEquals(listOf(2, 3), client.listConversations().map { it.id })
        assertEquals(listOf(2, 3), client.listConversations(search = "x").map { it.id })
    }

    private fun conv(id: Int, folderId: Int) = ConversationSummary(
        id = id,
        folderId = folderId,
        agentType = AgentType.CLAUDE_CODE,
        status = ConversationStatus.COMPLETED,
        createdAt = Instant.EPOCH,
        updatedAt = Instant.ofEpochSecond(id.toLong()),
    )

    private fun folder(id: Int, kind: String?, isChat: Boolean = false) =
        FolderDetail(id = id, name = "f$id", path = "/p/$id", kind = kind, isChat = isChat)

    @Test
    fun `the assistant's folder and an emptied chat folder are no group`() {
        val folders = listOf(
            folder(1, "regular"),
            folder(2, "chat"),
            folder(3, "personal"),
        )
        val sections = buildSessionSections(folders, listOf(conv(10, folderId = 1)))
        assertEquals(listOf("folder-1"), sections.map { it.id })
        assertTrue(folders[2].isPersonalFolder)
        assertFalse(folders[0].isPersonalFolder)
    }

    @Test
    fun `a chat folder with its chat still shows, and an empty regular folder keeps its header`() {
        val folders = listOf(
            folder(1, "regular"),
            folder(2, null, isChat = true),
            folder(4, "regular"),
        )
        val sections = buildSessionSections(folders, listOf(conv(10, folderId = 1), conv(20, folderId = 2)))
        assertEquals(listOf("folder-1", "folder-2", "folder-4"), sections.map { it.id })
        assertEquals(0, sections.last().count)
    }

    @Test
    fun `a conversation in the assistant's folder does not fall into Other`() {
        // Defensive: such a row is not expected, but it must not surface as an orphan either.
        val sections = buildSessionSections(listOf(folder(3, "personal")), listOf(conv(30, folderId = 3)))
        assertTrue(sections.none { it.id == "other" })
    }
}
