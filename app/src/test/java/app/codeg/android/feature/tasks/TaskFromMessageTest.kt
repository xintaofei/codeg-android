package app.codeg.android.feature.tasks

import app.codeg.android.core.model.FolderDetail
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
import org.junit.Test

/** P4 "create a to-do from a chat message" (desktop `TaskFromMessageHost` / `useCreateTaskFromMessage`). */
@OptIn(ExperimentalCoroutinesApi::class)
class TaskFromMessageTest {

    private val server = PanelServer()

    private fun settle(scope: TestScope) = repeat(30) { scope.runCurrent(); Thread.sleep(5) }

    private val folders = """[
        {"id":3,"name":"app","path":"/w/app","kind":"regular"},
        {"id":17,"name":"app-task-42","path":"/w/app-task-42","kind":"regular","parent_id":3},
        {"id":9,"name":"Chats","path":"/c","kind":"chat"}
    ]"""

    @Test
    fun `a worktree's conversation files its to-do under the project, a chat folder's under none`() {
        val list = CodegJson.response.decodeFromString(kotlinx.serialization.builtins.ListSerializer(FolderDetail.serializer()), folders)
        assertEquals(3, projectFolderFor(3, list))
        assertEquals(3, projectFolderFor(17, list))
        assertNull(projectFolderFor(9, list))
        assertNull(projectFolderFor(null, list))
        assertNull(projectFolderFor(404, list))
    }

    @Test
    fun `the message opens the editor as a new to-do and is created as typed, in the project`() = runTest {
        val conn = panelConn()
        val caps = PanelCaps(this, conn)
        caps.health.answer(conn, "0.50.1")
        runCurrent()
        val writes = TaskWrites(backgroundScope, caps.caps, server::clientFor, {})
        val nav = mutableListOf<TaskNavigation>()
        backgroundScope.launch { writes.navigation.collect { nav += it } }
        server.answer("acp_list_agents", "[]")
        server.answer("list_all_folder_details", folders)
        server.answer("work_task_create", CodegJson.response.encodeToString(WorkTask.serializer(), WorkTask(id = 50, folderId = 3, title = "Fix the login page")))
        writes.openFromMessage("Fix the login page\nIt breaks on Safari.", conversationFolderId = 17)
        settle(this)
        val draft = writes.editor.value!!.draft
        assertEquals(3, draft.folderId)
        assertEquals("Fix the login page", draft.title)
        writes.saveEditor()
        settle(this)
        assertEquals(
            """{"draft":{"folder_id":3,"title":"Fix the login page","config":{"prompt_blocks":[{"type":"text","text":"Fix the login page\nIt breaks on Safari."}],"display_text":"Fix the login page\nIt breaks on Safari.","agent_type":null,"mode_id":null,"config_values":{},"base_branch":null}}}""",
            server.sentTo("work_task_create").single().body,
        )
        assertEquals(listOf<TaskNavigation>(TaskNavigation.Created(50, "Fix the login page")), nav)
    }
}
