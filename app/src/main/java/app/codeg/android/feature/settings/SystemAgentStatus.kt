package app.codeg.android.feature.settings

import app.codeg.android.core.data.ServerCapabilities
import app.codeg.android.core.data.ServerConnection
import app.codeg.android.core.model.AcpAgentInfo
import app.codeg.android.core.model.AgentType
import app.codeg.android.core.model.PreflightCheck
import app.codeg.android.core.network.CodegClient
import app.codeg.android.core.network.displayMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.util.UUID

/** One `app://agent-install` event (`AgentInstallEvent`: `task_id`, `kind`, `payload`). */
data class AgentInstallEvent(val taskId: String, val kind: String, val payload: String) {
    companion object {
        /** The server's `AGENT_INSTALL_EVENT` firehose channel. */
        const val CHANNEL = "app://agent-install"

        fun of(payload: JsonElement): AgentInstallEvent? {
            val o = payload as? JsonObject ?: return null
            fun s(key: String) = (o[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
            val task = s("task_id") ?: return null
            return AgentInstallEvent(task, s("kind").orEmpty(), s("payload").orEmpty())
        }
    }
}

/** An upgrade through a `system` agent's own updater, and its streamed output. */
sealed interface SystemUpgrade {
    val log: List<String>

    data class Running(val taskId: String, override val log: List<String> = emptyList()) : SystemUpgrade

    /** [version]: what the server probed after (null: unreadable); [previous]: before. */
    data class Done(val version: String?, val previous: String?, override val log: List<String>) : SystemUpgrade {
        val alreadyLatest: Boolean get() = version != null && version == previous
    }

    data class Failed(val error: Throwable, override val log: List<String>) : SystemUpgrade
}

/** A `system` agent's install, as the server finds it. */
data class SystemAgentState(
    val session: Long = 0,
    val agentType: AgentType? = null,
    val checking: Boolean = false,
    /** The preflight's `system_cli` check: whether the binary a launch runs resolves. Null
     *  until it answers (or when it could not). */
    val systemCli: PreflightCheck? = null,
    val checkError: Throwable? = null,
    /** Upgrades by agent — one keeps running (and showing) when the panel is left and opened again. */
    val upgrades: Map<AgentType, SystemUpgrade> = emptyMap(),
) {
    val upgrade: SystemUpgrade? get() = agentType?.let { upgrades[it] }
}

/**
 * A `system` agent's install status and upgrade (B7) — the agents codeg launches but never
 * installs (`agy`, Kiro …): whether the server finds the CLI (the preflight's `system_cli`
 * check; the installed version only as a hint), and, when the vendor updater can, an upgrade
 * through `acp_update_system_agent` with its output streamed from the global event channel.
 *
 * Bound to the server session it ran on: a new session drops what was shown (an upgrade
 * already out keeps running on its server, but its answer is not shown for another one).
 */
class SystemAgentStatus(
    private val scope: CoroutineScope,
    capabilities: ServerCapabilities,
    clientFor: (ServerConnection) -> CodegClient,
    /** The global push channel's `app://agent-install` payloads. */
    private val installEvents: Flow<JsonElement>,
    /** An upgrade finished: the agents list should be read again. */
    private val onUpgraded: () -> Unit = {},
    private val newTaskId: () -> String = { UUID.randomUUID().toString() },
) {
    private val sessions = PanelSessions(capabilities, clientFor)

    private val _state = MutableStateFlow(SystemAgentState())
    val state: StateFlow<SystemAgentState> = _state.asStateFlow()

    init {
        scope.launch {
            capabilities.current.collect {
                val change = sessions.sync() ?: return@collect
                val agent = _state.value.agentType
                _state.value = SystemAgentState(session = change.now?.number ?: 0, agentType = agent)
                if (agent != null) change.now?.let { check(it, agent) }
            }
        }
    }

    /** Show [agent]'s status (a `system` agent's). */
    fun open(agent: AcpAgentInfo) {
        sessions.sync()
        val s = sessions.live()
        _state.update { it.copy(session = s?.number ?: it.session, agentType = agent.agentType, systemCli = null, checkError = null) }
        if (s != null) check(s, agent.agentType)
    }

    /** Ask the preflight again. */
    fun refresh() {
        val agent = _state.value.agentType ?: return
        sessions.live()?.let { check(it, agent) }
    }

    private fun check(s: PanelSession, agent: AgentType) {
        apply(s) { it.copy(checking = true, checkError = null) }
        scope.launch {
            try {
                val preflight = s.client.acpPreflight(agent)
                apply(s) { if (it.agentType == agent) it.copy(checking = false, systemCli = preflight.systemCli) else it }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                apply(s) { if (it.agentType == agent) it.copy(checking = false, checkError = e) else it }
            }
        }
    }

    private fun apply(s: PanelSession, block: (SystemAgentState) -> SystemAgentState) {
        if (!sessions.isLive(s)) return
        _state.update { if (it.session == s.number) block(it) else it }
    }

    /** Run [agent]'s own updater. One at a time per agent. */
    fun upgrade(agent: AcpAgentInfo) {
        val s = sessions.live() ?: return
        val type = agent.agentType
        if (_state.value.upgrades[type] is SystemUpgrade.Running) return
        val taskId = newTaskId()
        apply(s) { it.copy(upgrades = it.upgrades + (type to SystemUpgrade.Running(taskId))) }
        scope.launch {
            // Listening before the request goes out: the updater's first lines come at once.
            val listening = launch(start = CoroutineStart.UNDISPATCHED) {
                installEvents.collect { payload ->
                    val event = AgentInstallEvent.of(payload)?.takeIf { it.taskId == taskId } ?: return@collect
                    val line = event.payload.trimEnd().takeIf { it.isNotEmpty() && event.kind == "log" } ?: return@collect
                    apply(s) { st ->
                        val running = st.upgrades[type] as? SystemUpgrade.Running ?: return@apply st
                        if (running.taskId != taskId) return@apply st
                        st.copy(upgrades = st.upgrades + (type to running.copy(log = (running.log + line).takeLast(MAX_LOG_LINES))))
                    }
                }
            }
            val result = try {
                sessions.ensureLive(s)
                Result.success(s.client.acpUpdateSystemAgent(type, taskId))
            } catch (e: CancellationException) {
                listening.cancel()
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            }
            listening.cancel()
            apply(s) { st ->
                val running = st.upgrades[type] as? SystemUpgrade.Running
                if (running?.taskId != taskId) return@apply st
                val next = result.fold(
                    onSuccess = { SystemUpgrade.Done(it, agent.installedVersion, running.log) },
                    onFailure = { SystemUpgrade.Failed(it, running.log) },
                )
                st.copy(upgrades = st.upgrades + (type to next))
            }
            if (result.isSuccess && sessions.isLive(s)) {
                onUpgraded()
                if (_state.value.agentType == type) check(s, type)
            }
        }
    }

    /** Forget a finished upgrade's result. */
    fun dismiss(agent: AgentType) = _state.update { st ->
        if (st.upgrades[agent] is SystemUpgrade.Running) st else st.copy(upgrades = st.upgrades - agent)
    }

    companion object {
        /** How much of an updater's output is kept on screen. */
        const val MAX_LOG_LINES = 200
    }
}

/** The text of a failed upgrade, for the screen. */
internal fun SystemUpgrade.Failed.text(): String = error.displayMessage()
