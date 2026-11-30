package app.codeg.android.feature.tasks

import androidx.lifecycle.SavedStateHandle
import app.codeg.android.core.data.ServerConnection
import app.codeg.android.core.data.ServerEventHub
import app.codeg.android.core.model.WorkTask
import app.codeg.android.core.model.WorkTaskStatus
import app.codeg.android.core.network.CodegJson
import app.codeg.android.feature.settings.PanelCaps
import app.codeg.android.feature.settings.PanelServer
import app.codeg.android.feature.settings.panelConn
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonElement
import org.junit.Assert.assertEquals
import org.junit.Test

/** The task page's pull to refresh reads the project list too: Edit's project picker is built from it. */
@OptIn(ExperimentalCoroutinesApi::class)
class TaskDetailRefreshTest {

    private val server = PanelServer()

    private fun settle(scope: TestScope) = repeat(30) { scope.runCurrent(); Thread.sleep(5) }

    @Test
    fun `pull to refresh on the task page re-reads the projects as well as the task`() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val conn = panelConn()
            val caps = PanelCaps(this, conn)
            caps.health.answer(conn, "0.50.1")
            runCurrent()
            val task = WorkTask(id = 42, folderId = 1, title = "T", status = WorkTaskStatus.Todo)
            server.answer("work_task_get", CodegJson.response.encodeToString(WorkTask.serializer(), task))
            server.answer("work_task_events", "[]")
            server.answer("work_task_changed_files", "[]")
            server.answer("work_task_list", CodegJson.response.encodeToString(ListSerializer(WorkTask.serializer()), listOf(task)))
            server.answer("list_all_folder_details", "[]")
            val repo = WorkTaskRepository(
                scope = backgroundScope,
                capabilities = caps.caps,
                clientFor = server::clientFor,
                changes = MutableSharedFlow<JsonElement>(),
                triggers = { _ -> emptyFlow() },
                now = { testScheduler.currentTime },
            )
            val hub = ServerEventHub(backgroundScope, MutableStateFlow<ServerConnection?>(null), { emptyFlow() })
            val vm = TaskDetailViewModel(SavedStateHandle(mapOf("id" to 42)), repo, caps.caps, server::clientFor, hub)
            vm.setVisible(true)
            settle(this)
            val folders = server.sentTo("list_all_folder_details").size
            val gets = server.sentTo("work_task_get").size
            vm.refresh()
            settle(this)
            assertEquals(folders + 1, server.sentTo("list_all_folder_details").size)
            assertEquals(gets + 1, server.sentTo("work_task_get").size)
            vm.setVisible(false)
            vm.viewModelScope.cancel()
            settle(this)
        } finally {
            Dispatchers.resetMain()
        }
    }
}
