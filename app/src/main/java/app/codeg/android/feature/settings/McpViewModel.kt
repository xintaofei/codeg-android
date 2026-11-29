package app.codeg.android.feature.settings

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.codeg.android.core.data.HubChannels
import app.codeg.android.core.data.ServerCapabilities
import app.codeg.android.core.data.ServerEventHub
import app.codeg.android.core.data.ServerRepository
import app.codeg.android.core.data.whileVisible
import app.codeg.android.core.network.userMessage
import app.codeg.android.feature.settings.mcp.McpDialogInput
import app.codeg.android.feature.settings.mcp.McpPage
import app.codeg.android.feature.settings.mcp.McpPageState
import app.codeg.android.feature.settings.mcp.McpRowKey
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * The MCP page on the server's MCP engine (`mcp_inventory` / `mcp_apply` / `mcp_parse_snippet`,
 * server ≥ 0.46.0) — the only path; it replaced the legacy `mcp_scan_local` page. Rows, detail,
 * questions and dialogs belong to one server session at a time ([McpPage]); this adds the
 * words and the refetch on `mcp://changed` while the page is on screen.
 */
@HiltViewModel
class McpViewModel @Inject constructor(
    repository: ServerRepository,
    capabilities: ServerCapabilities,
    hub: ServerEventHub,
    @ApplicationContext private val appContext: Context,
) : ViewModel() {

    private val page = McpPage(viewModelScope, capabilities, repository::client)

    val ui: StateFlow<McpPageState> = page.state

    /** Whether the page is on screen: the server's `mcp://changed` refetches only then. */
    private val visible = MutableStateFlow(false)

    init {
        viewModelScope.launch {
            whileVisible(visible, hub.refetchTriggers(setOf(HubChannels.MCP_CHANGED))).collect { page.reload() }
        }
    }

    fun setVisible(shown: Boolean) {
        visible.value = shown
    }

    fun reload() = page.reload()
    fun select(generation: Long, key: String?) = page.select(generation, key)
    fun flip(generation: Long, agent: String, key: String) = page.flip(generation, agent, key)
    fun answer(generation: Long, confirmed: Boolean, choice: Int? = null) = page.answer(generation, confirmed, choice)
    fun dismissRow(row: McpRowKey) = page.dismissRow(row)

    fun openCreate(generation: Long) = page.openCreate(generation)
    fun openEdit(generation: Long, key: String, fingerprint: String) = page.openEdit(generation, key, fingerprint)
    fun openPaste(generation: Long) = page.openPaste(generation)
    fun openRename(generation: Long, key: String) = page.openRename(generation, key)
    fun openRemove(generation: Long, key: String) = page.openRemove(generation, key)
    fun closeDialog() = page.closeDialog()
    fun parsePaste(id: Long, text: String) = page.parsePaste(id, text)
    fun editPasteText(id: Long) = page.editPasteText(id)
    fun review(id: Long, input: McpDialogInput) = page.review(id, input)
    fun commit(id: Long) = page.commit(id)
    fun backToInput(id: Long) = page.backToInput(id)
    fun reloadEditor(id: Long) = page.reloadEditor(id)
    fun keepEditorVersion(id: Long) = page.keepEditorVersion(id)

    fun messageOf(error: Throwable): String = error.userMessage(appContext)
}
