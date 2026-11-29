package app.codeg.android.feature.settings

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.codeg.android.R
import app.codeg.android.core.data.CapabilityState
import app.codeg.android.core.data.ServerCapabilities
import app.codeg.android.core.data.ServerFeature
import app.codeg.android.core.data.ServerRepository
import app.codeg.android.core.model.AgentType
import app.codeg.android.core.model.ProviderSchema
import app.codeg.android.core.model.ProviderShapeChangedException
import app.codeg.android.core.model.ProviderView
import app.codeg.android.core.model.ProviderWriteResult
import app.codeg.android.core.model.sniffedSchema
import app.codeg.android.core.network.CodegClient
import app.codeg.android.core.network.userMessage
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * CRUD for model providers, in whichever shape the server has them: V1 (≤ 0.50.0, one
 * provider per agent type, grouped by agent) or V2 (≥ 0.50.1, one base URL per message
 * format, a flat list). The list is decoded per element; a write goes in the shape the list
 * showed, else the version's, and a 422 for the other shape is retried once in it.
 */
@HiltViewModel
class ModelProvidersViewModel @Inject constructor(
    private val repository: ServerRepository,
    private val capabilities: ServerCapabilities,
    @ApplicationContext private val appContext: Context,
) : ViewModel() {

    private val _ui = MutableStateFlow(ModelProvidersUiState())
    val ui: StateFlow<ModelProvidersUiState> = _ui.asStateFlow()

    private var client: CodegClient? = null

    private val writes = ProviderWrites { capabilities.current.value }

    init {
        load()
        // Another server, or a confirmed new version behind the same one: read the list again
        // (what was learned about the old one no longer applies).
        viewModelScope.launch {
            capabilities.current
                .map { ProviderWrites.Ticket(it.identity, it.version) }
                .distinctUntilChanged()
                .drop(1)
                .collect { load() }
        }
    }

    fun load() {
        _ui.update { it.copy(loading = true, error = null) }
        viewModelScope.launch {
            try {
                val profile = repository.selectedProfile.first() ?: throw IllegalStateException("No server selected")
                val c = repository.client(profile) ?: throw IllegalStateException("Missing token")
                client = c
                val ticket = writes.ticket()
                val providers = c.listModelProviders()
                // Started against a server (or version) that is no longer there: the reload the
                // change triggered says what is there now.
                if (!writes.isCurrent(ticket)) return@launch
                // A list that shows a shape settles it; an empty one keeps what a write last
                // learned (a 422 included).
                writes.adopt(providers, ticket)
                _ui.update { it.copy(loading = false, providers = providers, schema = writes.schema, error = null) }
            } catch (e: Exception) {
                _ui.update { it.copy(loading = false, error = e.userMessage(appContext)) }
            }
        }
    }

    /** The shape to write in: the list's, else the version's (V2 from 0.50.1), else V1. A
     *  wrong guess costs one 422 and a retry. */
    private fun writeSchema(): ProviderSchema = writes.writeSchema()

    /** Open an editor for [existing] (null: a new provider), in the shape a write would go in
     *  now — fixed for as long as it is open. */
    fun openEditor(existing: ProviderView?): ProviderEditorSession = ProviderEditorSession.open(existing, writes)

    fun saveV2(existing: ProviderView?, form: ProviderFormV2, onResult: (String?) -> Unit) {
        ProviderForms.problem(form, creating = existing == null)?.let { return onResult(problemText(it)) }
        write(onResult) { c ->
            if (existing == null) writes.create(c, ProviderForms.create(form))
            else writes.update(c, ProviderForms.update(existing, form))
        }
    }

    fun saveV1(existing: ProviderView?, form: ProviderFormV1, onResult: (String?) -> Unit) {
        write(onResult) { c ->
            if (existing == null) writes.create(c, ProviderForms.create(form))
            else writes.update(c, ProviderForms.update(existing, form))
        }
    }

    private fun write(onResult: (String?) -> Unit, send: suspend (CodegClient) -> ProviderWriteResult) {
        val c = client ?: return onResult(appContext.getString(R.string.server_none_selected))
        viewModelScope.launch {
            try {
                val result = send(c)
                _ui.update {
                    it.copy(
                        schema = writes.schema,
                        notice = result.affectedRunningSessions.takeIf { n -> n > 0 }?.let { n ->
                            appContext.resources.getQuantityString(R.plurals.providers_affected_sessions, n, n)
                        },
                    )
                }
                load()
                onResult(null)
            } catch (e: ProviderShapeChangedException) {
                // The 422 showed the server's shape ([writes] learned it): the list read again
                // keeps it when empty, so the editor reopens in that shape.
                _ui.update { it.copy(schema = writes.schema) }
                load()
                onResult(appContext.getString(R.string.providers_shape_changed))
            } catch (e: Exception) {
                onResult(e.userMessage(appContext))
            }
        }
    }

    fun delete(provider: ProviderView) {
        val c = client ?: return
        val previous = _ui.value.providers
        _ui.update { it.copy(providers = it.providers.filterNot { p -> p.id == provider.id }) }
        viewModelScope.launch {
            runCatching { c.deleteModelProvider(provider.id) }
                .onFailure { e -> _ui.update { it.copy(providers = previous, error = e.userMessage(appContext)) } }
        }
    }

    fun dismissNotice() = _ui.update { it.copy(notice = null, error = null) }

    private fun problemText(p: ProviderFormProblem): String = appContext.getString(
        when (p) {
            ProviderFormProblem.NAME_REQUIRED -> R.string.providers_name_required
            ProviderFormProblem.API_KEY_REQUIRED -> R.string.providers_api_key_required
            ProviderFormProblem.ENDPOINT_REQUIRED -> R.string.providers_endpoint_required
            ProviderFormProblem.ENDPOINT_URL_INVALID -> R.string.providers_endpoint_url_invalid
        },
    )
}

data class ModelProvidersUiState(
    val providers: List<ProviderView> = emptyList(),
    /** The shape the server's providers are in, once known (the list, or a write). */
    val schema: ProviderSchema? = null,
    val loading: Boolean = false,
    val error: String? = null,
    /** A save went through but running sessions must reconnect to pick it up. */
    val notice: String? = null,
) {
    /** Agent types a V1 provider can be for (iOS `modelProviderSupported`). */
    val supportedAgents: List<AgentType> = listOf(AgentType.CLAUDE_CODE, AgentType.CODEX, AgentType.GEMINI)
}
