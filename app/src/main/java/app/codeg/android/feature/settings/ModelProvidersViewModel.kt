package app.codeg.android.feature.settings

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.codeg.android.R
import app.codeg.android.core.data.ServerCapabilities
import app.codeg.android.core.data.ServerRepository
import app.codeg.android.core.model.AgentType
import app.codeg.android.core.model.ProviderEndpoint
import app.codeg.android.core.model.ProviderEndpointInUseException
import app.codeg.android.core.model.ProviderModelList
import app.codeg.android.core.model.ProviderShapeChangedException
import app.codeg.android.core.model.ProviderView
import app.codeg.android.core.model.ProviderWriteResult
import app.codeg.android.core.network.userMessage
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * CRUD for model providers, in whichever shape the server has them: V1 (≤ 0.50.0, one
 * provider per agent type, grouped by agent) or V2 (≥ 0.50.1, one base URL per message
 * format, a flat list). The page's rows, learned shape and open editor belong to one server
 * session at a time ([ProviderPage]); this only adds the words.
 */
@HiltViewModel
class ModelProvidersViewModel @Inject constructor(
    repository: ServerRepository,
    capabilities: ServerCapabilities,
    @ApplicationContext private val appContext: Context,
) : ViewModel() {

    private val page = ProviderPage(viewModelScope, capabilities, repository::client)

    val ui: StateFlow<ProviderPageState> = page.state

    /** Agent types a V1 provider can be for (iOS `modelProviderSupported`). */
    val supportedAgents: List<AgentType> = listOf(AgentType.CLAUDE_CODE, AgentType.CODEX, AgentType.GEMINI)

    fun load() = page.reload()

    /** Open an editor from a page rendered under session [generation]: nothing opens when
     *  that session is gone or [existing] is not one of its rows. */
    fun openEditor(generation: Long, existing: ProviderView?) {
        page.openEditor(generation, existing)
    }

    fun closeEditor() = page.closeEditor()

    fun saveV2(editor: ProviderEditorSession, form: ProviderFormV2, onResult: (String?) -> Unit) {
        ProviderForms.problem(form, creating = editor.provider == null)?.let { return onResult(problemText(it)) }
        // An endpoint edit that leaves a bound agent no format it talks: the server would refuse
        // it, so it is said now (a move to another format the agent talks is allowed).
        editor.provider?.let { existing ->
            if (ProviderForms.cleanEndpoints(form.endpoints) == existing.endpoints) return@let
            val losing = ProviderForms.agentsLosingEveryFormat(existing, form.endpoints)
            if (losing.isNotEmpty()) return onResult(ProviderEndpointInUseException(losing).userMessage(appContext))
        }
        write(onResult) {
            val existing = editor.provider
            if (existing == null) page.create(editor, ProviderForms.create(form))
            else page.update(editor, ProviderForms.update(existing, form))
        }
    }

    fun saveV1(editor: ProviderEditorSession, form: ProviderFormV1, onResult: (String?) -> Unit) {
        write(onResult) {
            val existing = editor.provider
            if (existing == null) page.create(editor, ProviderForms.create(form))
            else page.update(editor, ProviderForms.update(existing, form))
        }
    }

    private fun write(onResult: (String?) -> Unit, send: suspend () -> ProviderWriteResult) {
        viewModelScope.launch {
            try {
                send()
                onResult(null)
            } catch (e: ProviderShapeChangedException) {
                onResult(appContext.getString(R.string.providers_shape_changed))
            } catch (e: Exception) {
                onResult(e.userMessage(appContext))
            }
        }
    }

    /** The models [editor]'s provider lists at [endpoint] (see [ProviderPage.fetchModels]). */
    suspend fun fetchModels(editor: ProviderEditorSession, endpoint: ProviderEndpoint, apiKey: String, keyHeader: String? = null): ProviderModelList =
        page.fetchModels(editor, endpoint, apiKey, keyHeader)

    /** Delete a row shown under session [generation] (never another server's same-id one). */
    fun delete(generation: Long, provider: ProviderView) {
        viewModelScope.launch { runCatching { page.delete(generation, provider) } }
    }

    fun dismissNotice() = page.dismissMessages()

    fun messageOf(error: Throwable): String = error.userMessage(appContext)

    private fun problemText(p: ProviderFormProblem): String = appContext.getString(
        when (p) {
            ProviderFormProblem.NAME_REQUIRED -> R.string.providers_name_required
            ProviderFormProblem.API_KEY_REQUIRED -> R.string.providers_api_key_required
            ProviderFormProblem.ENDPOINT_REQUIRED -> R.string.providers_endpoint_required
            ProviderFormProblem.ENDPOINT_URL_INVALID -> R.string.providers_endpoint_url_invalid
        },
    )
}
