package app.codeg.android.feature.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.codeg.android.core.data.CapabilitySnapshot
import app.codeg.android.core.data.CapabilityState
import app.codeg.android.core.data.HubChannels
import app.codeg.android.core.data.ServerCapabilities
import app.codeg.android.core.data.ServerEventHub
import app.codeg.android.core.data.ServerRepository
import app.codeg.android.core.data.changedPayloadConcerns
import app.codeg.android.core.data.whileVisible
import app.codeg.android.core.model.AgentSkillItem
import app.codeg.android.core.model.AgentSkillsListResult
import app.codeg.android.core.model.AgentType
import app.codeg.android.core.network.CodegClient
import app.codeg.android.core.network.displayMessage
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * Per-agent skill files. Loads the server's usable agents, then the selected
 * agent's skills (global + project scope). CRUD mirrors the iOS `SkillsSettingsModel`:
 * a monotonic [loadToken] stops a slow `listAgentSkills` for a previously-selected
 * agent from overwriting the current selection, and mutations capture the agent
 * explicitly so a fast switch can't retarget a read/save/delete.
 */
@HiltViewModel
class SkillsViewModel @Inject constructor(
    private val repository: ServerRepository,
    hub: ServerEventHub,
    capabilities: ServerCapabilities,
) : ViewModel() {

    private val _ui = MutableStateFlow(SkillsUiState())
    val ui: StateFlow<SkillsUiState> = _ui.asStateFlow()

    /** Creating and the two-step delete: version-gated, bound to their connection. */
    private val writes = SkillWrites(viewModelScope, capabilities, repository::client) { agent ->
        if (agent == _ui.value.selectedAgent) loadSkills(agent)
    }

    /** Whether creating and deleting are possible on the selected server now (they pause
     *  while its version is unknown, and are off below the minimum). */
    val writeState: StateFlow<CapabilityState> = capabilities.current
        .map { it.state(SkillWrites.FEATURE) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, capabilities.state(SkillWrites.FEATURE))

    /** The open two-step delete, if any. */
    val deleteDialog: StateFlow<SkillDeleteDialog?> = writes.dialog

    private var client: CodegClient? = null
    private var loadToken = 0

    /** Whether the page is on screen: the server's `skills://changed` refetches only then. */
    private val visible = MutableStateFlow(false)

    init {
        load()
        viewModelScope.launch {
            val changes = hub.refetchTriggers(setOf(HubChannels.SKILLS_CHANGED)) { message ->
                changedPayloadConcerns(message.payload, _ui.value.selectedAgent)
            }
            whileVisible(visible, changes).collect { load() }
        }
    }

    fun setVisible(shown: Boolean) {
        visible.value = shown
    }

    fun load() {
        viewModelScope.launch {
            try {
                val profile = repository.selectedProfile.first() ?: throw IllegalStateException("No server selected")
                val c = repository.client(profile) ?: throw IllegalStateException("Missing token")
                client = c
                if (_ui.value.agents.isEmpty()) _ui.update { it.copy(phase = SkillsPhase.LOADING) }
                val agents = c.acpListAgents()
                    // `skillsCapable` is false for a custom agent that declared no skills
                    // directory — it has no store to read or write, so listing it here
                    // would only offer an editor whose every save fails.
                    .filter { it.available && it.enabled && it.skillsCapable }
                    .sortedBy { it.sortOrder }
                    .map { it.agentType }
                val selected = _ui.value.selectedAgent.takeIf { agents.contains(it) } ?: agents.firstOrNull()
                _ui.update { it.copy(phase = SkillsPhase.LOADED, agents = agents, selectedAgent = selected, error = null) }
                selected?.let { loadSkills(it) }
            } catch (e: Exception) {
                _ui.update { it.copy(phase = SkillsPhase.FAILED, error = e.displayMessage()) }
            }
        }
    }

    fun select(agent: AgentType) {
        if (agent == _ui.value.selectedAgent) return
        _ui.update { it.copy(selectedAgent = agent, result = null, resultAgent = null) }
        loadSkills(agent)
    }

    fun reloadCurrent() {
        _ui.value.selectedAgent?.let { loadSkills(it) }
    }

    private fun loadSkills(agent: AgentType) {
        val c = client ?: return
        val token = ++loadToken
        _ui.update { it.copy(skillsLoading = true) }
        viewModelScope.launch {
            try {
                val loaded = c.listAgentSkills(agent)
                if (token != loadToken) return@launch // superseded by a newer selection
                _ui.update { it.copy(skillsLoading = false, result = loaded, resultAgent = agent, refreshError = null) }
            } catch (e: Exception) {
                if (token != loadToken) return@launch
                _ui.update { it.copy(skillsLoading = false, refreshError = e.displayMessage()) }
            }
        }
    }

    /** Read a skill's markdown for the editor. */
    suspend fun content(skill: AgentSkillItem, agent: AgentType): String {
        val c = client ?: return ""
        return c.readAgentSkill(agent, skill.scope, skill.id).content
    }

    /** Save an existing skill (overwrite in place), then refresh if its agent is still selected. */
    suspend fun save(skillId: String, scope: String, content: String, layout: String?, agent: AgentType) {
        val c = client ?: return
        c.saveAgentSkill(agent, scope, skillId, content, layout)
        if (agent == _ui.value.selectedAgent) loadSkills(agent)
    }

    /** The connection a new-skill editor writes to, or null when creating is not possible
     *  now (see [writeState]). Taken when the editor opens. */
    fun beginCreate(): CapabilitySnapshot? = writes.beginCreate()

    /** Create a skill on [snapshot]'s connection: a taken id is refused (`id_taken`), never
     *  overwritten. Throws without sending when the connection changed since the editor
     *  opened, or creating is no longer known to be possible. */
    suspend fun create(snapshot: CapabilitySnapshot, skillId: String, scope: String, content: String, layout: String?, agent: AgentType) =
        writes.create(snapshot, agent, skillId, scope, content, layout)

    /** Start the two-step delete of [skill]: preflight, then the dialog. */
    fun requestDelete(skill: AgentSkillItem, agent: AgentType) {
        writes.requestDelete(SkillDeleteTarget(agent, skill))
    }

    fun confirmDelete(shown: SkillDeleteDialog.Confirm) = writes.confirm(shown)

    fun dismissDelete() = writes.dismiss()

    fun dismissRefreshError() = _ui.update { it.copy(refreshError = null) }
}

enum class SkillsPhase { LOADING, LOADED, FAILED }

data class SkillsUiState(
    val phase: SkillsPhase = SkillsPhase.LOADING,
    val agents: List<AgentType> = emptyList(),
    val selectedAgent: AgentType? = null,
    val result: AgentSkillsListResult? = null,
    /** The agent [result] actually belongs to (mutations target THIS, not [selectedAgent]). */
    val resultAgent: AgentType? = null,
    val skillsLoading: Boolean = false,
    val refreshError: String? = null,
    val error: String? = null,
) {
    /** Skills grouped by scope, global first, each sorted by name. */
    val grouped: List<Pair<String, List<AgentSkillItem>>>
        get() {
            val skills = result?.skills ?: emptyList()
            return listOf("global", "project").mapNotNull { scope ->
                val items = skills.filter { it.scope == scope }.sortedBy { it.name }
                if (items.isEmpty()) null else scope to items
            }
        }
}
