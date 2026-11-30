package app.codeg.android.feature.tasks

import app.codeg.android.core.model.WorkTask
import app.codeg.android.core.network.CodegJson
import app.codeg.android.feature.settings.PanelCaps
import app.codeg.android.feature.settings.PanelServer
import app.codeg.android.feature.settings.panelConn
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** P4 "create from a GitHub issue or pull request": the list read and the create wire (coordinates + snapshot only). */
@OptIn(ExperimentalCoroutinesApi::class)
class ForgeTaskCreatorTest {

    private val server = PanelServer()

    private fun settle(scope: TestScope) = repeat(30) { scope.runCurrent(); Thread.sleep(5) }

    private val remote = """{"server_host":"github.com","owner_repo":"o/r","remote_url":"git@github.com:o/r.git","web_origin":"https://github.com","provider":"github","supported":true}"""

    private val issues = """{"rows":[
        {"number":12,"title":"Login breaks","body":"Steps…","state":"open","draft":false,"labels":[{"name":"bug","color":"#ff0000"}],"author":"ann","author_avatar":null,"updated_at":"2026-11-29T02:00:00Z","html_url":"https://github.com/o/r/issues/12","is_pr":false,"comments":2}
    ],"page":1,"per_page":30,"total_count":1,"reachable_count":null,"has_next":false,"incomplete":false}"""

    private val pr = """{"rows":[
        {"number":40,"title":"Add retries","body":null,"state":"open","draft":true,"labels":[],"author":"bo","author_avatar":null,"updated_at":null,"html_url":"https://github.com/o/r/pull/40","is_pr":true,"comments":0}
    ],"page":1,"per_page":30,"total_count":null,"reachable_count":null,"has_next":false,"incomplete":false}"""

    private fun task(id: Int) = CodegJson.response.encodeToString(WorkTask.serializer(), WorkTask(id = id, folderId = 3, title = "Login breaks"))

    private fun TestScope.creator(): Pair<ForgeTaskCreator, MutableList<Int>> {
        val conn = panelConn()
        val caps = PanelCaps(this, conn)
        caps.health.answer(conn, "0.50.1")
        runCurrent()
        server.answer("acp_list_agents", "[]")
        val c = ForgeTaskCreator(backgroundScope, caps.caps, server::clientFor)
        val created = mutableListOf<Int>()
        backgroundScope.launch { c.created.collect { created += it } }
        return c to created
    }

    @Test
    fun `an issue becomes a to-do from its coordinates and list snapshot, with the scenario and the comment answer`() = runTest {
        val (c, created) = creator()
        server.answer("folder_forge_remote", remote)
        server.answer("forge_list_issues", issues)
        server.answer("work_task_create_from_forge", """{"outcome":"created","task":${task(51)}}""")
        c.open(3)
        settle(this)
        assertEquals("""{"folderId":3}""", server.sentTo("folder_forge_remote").single().body)
        assertEquals(
            """{"folderId":3,"query":{"tab":"issues","state":"open","assignedMe":false,"labels":[],"sort":"newest","page":1,"perPage":30}}""",
            server.sentTo("forge_list_issues").single().body,
        )
        c.pick(c.state.value!!.rows.single())
        c.create()
        settle(this)
        assertEquals(
            """{"draft":{"folder_id":3,"source":{"kind":"issue","provider":"github","server_host":"github.com","owner_repo":"o/r","number":12},"snapshot":{"title":"Login breaks","body":"Steps…","labels":["bug"],"author":"ann"},"scenario":"fix","writeback":true,"force":false}}""",
            server.sentTo("work_task_create_from_forge").single().body,
        )
        assertEquals(listOf(51), created)
        assertNull(c.state.value)
    }

    @Test
    fun `a pull request is handled by review, and a duplicate answer offers create-anyway with force`() = runTest {
        val (c, created) = creator()
        server.answer("folder_forge_remote", remote)
        server.answer("forge_list_issues", pr)
        server.answer(
            "work_task_create_from_forge",
            """{"outcome":"duplicate","existing":${task(7)}}""",
            """{"outcome":"created","task":${task(52)}}""",
        )
        c.open(3)
        settle(this)
        c.selectTab(ForgeTab.PRS)
        settle(this)
        assertTrue(server.sentTo("forge_list_issues").last().body.contains("\"tab\":\"prs\""))
        c.pick(c.state.value!!.rows.single())
        c.editTrigger { it.copy(scenario = "review_only", instruction = "  focus on retries ", writeback = false, agentType = "codex") }
        c.create()
        settle(this)
        assertEquals(7, c.state.value!!.trigger!!.duplicate!!.id)
        assertTrue(created.isEmpty())
        c.create(force = true)
        settle(this)
        val bodies = server.sentTo("work_task_create_from_forge").map { it.body }
        assertTrue(bodies[0].contains(""""source":{"kind":"pr","provider":"github","server_host":"github.com","owner_repo":"o/r","number":40}"""))
        assertTrue(bodies[0].contains(""""scenario":"review_only","instruction":"focus on retries","writeback":false,"agent_type":"codex","force":false"""))
        assertTrue(bodies[1].endsWith(""""force":true}}"""))
        assertEquals(listOf(52), created)
    }

    @Test
    fun `a project whose origin is no forge lists nothing, and a mismatch is said, not created`() = runTest {
        val (c, created) = creator()
        server.answer("folder_forge_remote", """{"server_host":"bitbucket.org","owner_repo":"o/r","remote_url":"x","provider":"github","supported":false}""", remote)
        server.answer("forge_list_issues", issues)
        server.answer("work_task_create_from_forge", """{"outcome":"folder_mismatch","folder_remote":{"server_host":"github.com","owner_repo":"o/other","remote_url":"x","provider":"github","supported":true}}""")
        c.open(3)
        settle(this)
        assertTrue(server.sentTo("forge_list_issues").isEmpty())
        c.selectFolder(4)
        settle(this)
        c.pick(c.state.value!!.rows.single())
        c.create()
        settle(this)
        assertEquals("o/other", c.state.value!!.trigger!!.mismatch!!.ownerRepo)
        assertTrue(created.isEmpty())
        assertTrue(server.sentTo("work_task_create_from_forge").single().body.contains("\"folder_id\":4"))
    }
}
