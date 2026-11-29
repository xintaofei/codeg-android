package app.codeg.android.feature.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.codeg.android.core.data.ServerRepository
import app.codeg.android.core.model.AgentType
import app.codeg.android.core.model.ExpertInstallStatus
import app.codeg.android.core.model.ExpertLinkState
import app.codeg.android.core.model.ExpertLinkOp
import app.codeg.android.core.model.ExpertLinkOpResult
import app.codeg.android.core.model.ExpertListItem
import app.codeg.android.core.network.CodegClient
import app.codeg.android.core.network.displayMessage
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * Built-in expert catalog (`experts_list`) plus the expert × agent link matrix. Mirrors
 * iOS `ExpertsSettingsModel` + `ExpertDetailModel`: the catalog is grouped by
 * category in the web's fixed pipeline order, and a selected expert shows its
 * markdown + per-agent link state, with link/unlink toggles.
 *
 * Every link state comes from one `experts_list_all_install_statuses`, and a toggle is one
 * `experts_apply_links` op (both ≥ 0.44; the per-expert routes were removed in 0.46). After
 * any toggle the whole matrix is read again: an op on a shared folder moves other agents'
 * cells too.
 */
@HiltViewModel
class ExpertsViewModel @Inject constructor(
    private val repository: ServerRepository,
) : ViewModel() {

    private val _ui = MutableStateFlow(ExpertsUiState())
    val ui: StateFlow<ExpertsUiState> = _ui.asStateFlow()

    private var client: CodegClient? = null

    init { load() }

    fun load() {
        viewModelScope.launch {
            try {
                val profile = repository.selectedProfile.first() ?: throw IllegalStateException("No server selected")
                val c = repository.client(profile) ?: throw IllegalStateException("Missing token")
                client = c
                if (_ui.value.experts.isEmpty()) _ui.update { it.copy(phase = ExpertsPhase.LOADING) }
                val (experts, statuses, agents) = coroutineScope {
                    val experts = async { c.expertsList() }
                    val statuses = async { runCatching { c.expertsAllInstallStatuses() } }
                    // Agents are best-effort — a failure here shouldn't blank the catalog.
                    val agents = async {
                        runCatching {
                            c.acpListAgents().filter { it.available && it.enabled }.sortedBy { it.sortOrder }.map { it.agentType }
                        }.getOrDefault(emptyList())
                    }
                    Triple(experts.await(), statuses.await(), agents.await())
                }
                _ui.update {
                    it.copy(
                        phase = ExpertsPhase.LOADED, experts = experts, agents = agents, refreshError = null,
                        statuses = statuses.getOrNull()?.let(::indexStatuses) ?: it.statuses,
                        statusesError = statuses.exceptionOrNull()?.displayMessage(),
                    )
                }
            } catch (e: Exception) {
                if (_ui.value.experts.isEmpty()) _ui.update { it.copy(phase = ExpertsPhase.FAILED, error = e.displayMessage()) }
                else _ui.update { it.copy(refreshError = e.displayMessage()) }
            }
        }
    }

    /** Read the whole link matrix again (after a toggle, or to retry a failed read). */
    private suspend fun reloadStatuses(c: CodegClient) {
        runCatching { c.expertsAllInstallStatuses() }
            .onSuccess { list -> _ui.update { it.copy(statuses = indexStatuses(list), statusesError = null) } }
            .onFailure { e -> _ui.update { it.copy(statusesError = e.displayMessage()) } }
    }

    fun dismissRefreshError() = _ui.update { it.copy(refreshError = null) }

    // region Detail (markdown + link matrix)

    fun openDetail(expert: ExpertListItem) {
        _ui.update { it.copy(detail = DetailState(expert = expert, loading = true)) }
        val c = client ?: return
        viewModelScope.launch {
            if (_ui.value.statusesError != null) reloadStatuses(c)
            try {
                val content = c.expertReadContent(expert.id)
                _ui.update { st ->
                    val d = st.detail
                    if (d == null || d.expert.id != expert.id) st // superseded
                    else st.copy(detail = d.copy(loading = false, content = content, error = null))
                }
            } catch (e: Exception) {
                _ui.update { st ->
                    val d = st.detail
                    if (d == null || d.expert.id != expert.id) st
                    else st.copy(detail = d.copy(loading = false, error = e.displayMessage()))
                }
            }
        }
    }

    fun closeDetail() = _ui.update { it.copy(detail = null) }

    fun dismissDetailError() = updateDetail { it.copy(error = null) }

    fun dismissOpError(agent: AgentType) = updateDetail { it.copy(opErrors = it.opErrors - agent) }

    /** Apply [transform] to the open detail, if any (centralizes the nullable map). */
    private fun updateDetail(transform: (DetailState) -> DetailState) =
        _ui.update { st -> st.detail?.let { d -> st.copy(detail = transform(d)) } ?: st }

    fun toggleLink(agent: AgentType, on: Boolean) {
        val c = client ?: return
        val detail = _ui.value.detail ?: return
        val expertId = detail.expert.id
        if (detail.toggling.contains(agent)) return
        updateDetail { it.copy(toggling = it.toggling + agent, opErrors = it.opErrors - agent) }
        viewModelScope.launch {
            try {
                val result = c.expertsApplyLinks(listOf(ExpertLinkOp(expertId, agent, on))).firstOrNull()
                when {
                    result == null -> updateDetail { it.copy(error = UNEXPECTED_RESULT) }
                    result.ok -> {
                        // An enable answers with the cell's state; a disable only with ok. The
                        // re-read below is what counts — a disable of a link that is not
                        // Codeg's is an ok no-op, and the cell stays linked elsewhere.
                        val cell = result.status ?: ExpertInstallStatus(expertId = expertId, agentType = agent, state = ExpertLinkState.NOT_LINKED)
                        _ui.update { it.copy(statuses = it.statuses.withCell(expertId, agent, cell)) }
                    }
                    else -> updateDetail { it.copy(opErrors = it.opErrors + (agent to ExpertOpError.from(result))) }
                }
            } catch (e: Exception) {
                updateDetail { it.copy(error = e.displayMessage()) }
            } finally {
                // Whatever happened: an op on a shared folder moves other agents' cells too.
                reloadStatuses(c)
                updateDetail { it.copy(toggling = it.toggling - agent) }
            }
        }
    }

    // endregion

    private companion object {
        const val UNEXPECTED_RESULT = "Unexpected response from the server"
    }
}

/** `expertId → agent → state`, from `experts_list_all_install_statuses`. */
internal fun indexStatuses(list: List<ExpertInstallStatus>): Map<String, Map<AgentType, ExpertInstallStatus>> =
    list.groupBy { it.expertId }.mapValues { (_, cells) -> cells.associateBy { it.agentType } }

private fun Map<String, Map<AgentType, ExpertInstallStatus>>.withCell(
    expertId: String,
    agent: AgentType,
    cell: ExpertInstallStatus,
): Map<String, Map<AgentType, ExpertInstallStatus>> =
    this + (expertId to (this[expertId].orEmpty() + (agent to cell)))

/**
 * Why one expert toggle was refused (`experts_apply_links` result `code`, server ≥ 0.46),
 * in the app's own words; [Raw] is the server's English for a code without any.
 */
sealed interface ExpertOpError {
    /** The agent shares its skills folder, so the change reaches other agents: done on the
     *  desktop's Harness Engineering → Skill Packs, which asks first. */
    data object AckRequired : ExpertOpError
    data object NameTaken : ExpertOpError
    data object Busy : ExpertOpError
    data object TargetOccupied : ExpertOpError
    data object LinkedElsewhere : ExpertOpError
    data object Broken : ExpertOpError
    data object NotInStore : ExpertOpError
    data object Unsupported : ExpertOpError
    data object PluginOwned : ExpertOpError
    data class Raw(val text: String) : ExpertOpError

    companion object {
        fun from(result: ExpertLinkOpResult): ExpertOpError = when (result.code) {
            "acknowledgement_required" -> AckRequired
            "name_taken" -> NameTaken
            "lock_busy", "lock_held" -> Busy
            "target_occupied" -> TargetOccupied
            "target_linked_elsewhere" -> LinkedElsewhere
            "target_broken" -> Broken
            "skill_not_found" -> NotInStore
            "agent_unsupported" -> Unsupported
            "plugin_owned" -> PluginOwned
            else -> Raw(result.error?.takeIf { it.isNotBlank() } ?: result.code ?: "Failed")
        }
    }
}

enum class ExpertsPhase { LOADING, LOADED, FAILED }

data class DetailState(
    val expert: ExpertListItem,
    val loading: Boolean = true,
    val content: String = "",
    val toggling: Set<AgentType> = emptySet(),
    /** The last refused toggle per agent, until dismissed or the next try. */
    val opErrors: Map<AgentType, ExpertOpError> = emptyMap(),
    val error: String? = null,
)

data class ExpertsUiState(
    val phase: ExpertsPhase = ExpertsPhase.LOADING,
    val experts: List<ExpertListItem> = emptyList(),
    val agents: List<AgentType> = emptyList(),
    /** `expertId → agent → state`; an agent missing from an expert's map has no skills folder. */
    val statuses: Map<String, Map<AgentType, ExpertInstallStatus>> = emptyMap(),
    /** The link matrix could not be read (the catalog still shows). */
    val statusesError: String? = null,
    val refreshError: String? = null,
    val error: String? = null,
    val detail: DetailState? = null,
) {
    /** Experts grouped by category in pipeline order, each group's items by sortOrder then id. */
    val grouped: List<Triple<String, String, List<ExpertListItem>>>
        get() = experts.groupBy { it.metadata.category }
            .toList()
            .sortedWith(compareBy({ ExpertCategory.rank(it.first) }, { it.first }))
            .map { (key, items) ->
                Triple(
                    key,
                    ExpertCategory.label(key),
                    items.sortedWith(compareBy({ it.metadata.sortOrder }, { it.metadata.id })),
                )
            }
}

/** Built-in expert categories in the web's fixed pipeline order (mirrors `CATEGORY_SORT`). */
object ExpertCategory {
    private val known = mapOf(
        "discovery" to (1 to "Discovery"),
        "planning" to (2 to "Planning"),
        "execution" to (3 to "Execution"),
        "quality" to (4 to "Quality"),
        "debugging" to (5 to "Debugging"),
        "review" to (6 to "Review"),
        "meta" to (7 to "Meta"),
    )

    fun rank(key: String): Int = known[key]?.first ?: 99

    fun label(key: String): String {
        known[key]?.second?.let { return it }
        val cleaned = key.replace('_', ' ').replace('-', ' ').trim()
        return if (cleaned.isEmpty()) "Other" else cleaned.replaceFirstChar { it.uppercase() }
    }
}
