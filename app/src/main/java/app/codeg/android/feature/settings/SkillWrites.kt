package app.codeg.android.feature.settings

import app.codeg.android.core.data.CapabilitySnapshot
import app.codeg.android.core.data.CapabilityState
import app.codeg.android.core.data.IdentityBoundSlot
import app.codeg.android.core.data.ServerCapabilities
import app.codeg.android.core.data.ServerConnection
import app.codeg.android.core.data.ServerFeature
import app.codeg.android.core.model.AgentSkillItem
import app.codeg.android.core.model.AgentType
import app.codeg.android.core.model.SkillDeletePlan
import app.codeg.android.core.network.ApiError
import app.codeg.android.core.network.CodegClient
import app.codeg.android.core.network.KnownError
import app.codeg.android.core.network.knownError
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/**
 * The Skills page's version-gated writes (server ≥ 0.46, [FEATURE]): creating a skill with
 * `create: true`, and the two-step delete. Gated on the version alone and never probed — an
 * older server ignores `create` (the new skill overwrites a taken id) and `preflight` (the
 * "check" deletes for real) — so while the version is unknown, or below the minimum, neither
 * is sent at all.
 *
 * Each write is bound to the connection it started on: a [CapabilitySnapshot] taken when the
 * editor or the delete dialog opened, checked again right before every request
 * ([ServerCapabilities.gatedWrite]), and the delete dialog closes by itself when the selected
 * connection changes ([IdentityBoundSlot]).
 */
class SkillWrites(
    private val scope: CoroutineScope,
    private val capabilities: ServerCapabilities,
    private val clientFor: (ServerConnection) -> CodegClient,
    /** The agents the page lists now (a refresh can drop one). */
    private val listedAgents: () -> List<AgentType> = { emptyList() },
    /** A write for this agent finished or failed: its list should be read again. */
    private val onChanged: (AgentType) -> Unit,
) {
    private val slot = IdentityBoundSlot<SkillDeleteDialog>(scope, capabilities)

    /** The delete dialog, or null when none is open. */
    val dialog: StateFlow<SkillDeleteDialog?> = slot.value

    /** Whether creating and deleting are possible on the selected server now. */
    fun state(): CapabilityState = capabilities.state(FEATURE)

    /** The connection a new-skill editor writes to, when creating is possible now; null
     *  otherwise (the editor is not offered). */
    fun beginCreate(): CapabilitySnapshot? =
        capabilities.snapshot()?.takeIf { it.capabilities.state(FEATURE) == CapabilityState.SUPPORTED }

    /**
     * Create a skill on [snapshot]'s connection; a taken id is refused (`id_taken`) instead of
     * overwritten. Throws instead of sending when the connection changed or the version is
     * no longer known to support it.
     */
    suspend fun create(
        snapshot: CapabilitySnapshot,
        agent: AgentType,
        skillId: String,
        scope: String,
        content: String,
        layout: String?,
    ) {
        capabilities.gatedWrite(FEATURE, snapshot) {
            clientFor(snapshot.connection).saveAgentSkill(agent, scope, skillId, content, layout, create = true)
        }
        onChanged(agent)
    }

    /**
     * Open an editor for [agent] — [skill] to edit it, null for a new one — bound to that
     * agent and to the connection selected now, whatever the page selects later: a refresh
     * that drops the agent and selects another must never turn this editor's save into a
     * write to that other agent. Null when it cannot be opened (no server; a new skill while
     * creating is not possible).
     */
    fun openEditor(agent: AgentType, skill: AgentSkillItem?): SkillEditorSession? {
        val snapshot = if (skill == null) beginCreate() else capabilities.snapshot()
        return snapshot?.let { SkillEditorSession(agent, it, skill) }
    }

    /** The edited skill's markdown, read from the editor's own agent and connection. */
    suspend fun read(session: SkillEditorSession): String {
        val skill = session.skill ?: return ""
        capabilities.ensureCurrent(session.snapshot)
        return clientFor(session.snapshot.connection).readAgentSkill(session.agent, skill.scope, skill.id).content
    }

    /**
     * Save from [session]'s editor — to its agent on its connection only. Throws without
     * sending when the agent is no longer listed ([SkillAgentGoneException]), the connection
     * changed ([app.codeg.android.core.data.ConnectionChangedException]), or — for a new
     * skill — creating is no longer known to be possible.
     */
    suspend fun save(session: SkillEditorSession, skillId: String, scope: String, content: String, layout: String?) {
        if (session.agent !in listedAgents()) throw SkillAgentGoneException(session.agent)
        if (session.skill == null) {
            create(session.snapshot, session.agent, skillId, scope, content, layout)
            return
        }
        capabilities.ensureCurrent(session.snapshot)
        clientFor(session.snapshot.connection).saveAgentSkill(session.agent, scope, skillId, content, layout)
        onChanged(session.agent)
    }

    /** Open the delete dialog for [target] and ask what the delete would do. False — nothing
     *  opened, nothing sent — while deleting is not possible on this server. */
    fun requestDelete(target: SkillDeleteTarget): Boolean {
        if (state() != CapabilityState.SUPPORTED) return false
        if (!slot.open(SkillDeleteDialog.Checking(target))) return false
        val snap = slot.snapshot() ?: return false
        scope.launch {
            try {
                val plan = preflight(snap, target)
                showIfOpen(snap, SkillDeleteDialog.Confirm(target, plan))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                fail(snap, target, e)
            }
        }
        return true
    }

    /**
     * The user confirmed [shown]. Right before deleting, the preflight runs again with the
     * same parameters and the row is read again; unless both still say what [shown] said
     * ([SkillDeleteCheck]) nothing is deleted and the new plan is put to the user instead.
     */
    fun confirm(shown: SkillDeleteDialog.Confirm) {
        val snap = slot.snapshot() ?: return slot.close()
        val target = shown.target
        slot.update(SkillDeleteDialog.Deleting(target, shown.plan))
        scope.launch {
            try {
                val client = clientFor(snap.connection)
                val again = preflight(snap, target)
                val fresh = SkillDeleteCheck.rowIn(client.listAgentSkills(target.agent).skills, target)
                if (!SkillDeleteCheck.samePlan(shown.plan, again) || !SkillDeleteCheck.sameOwner(target, fresh)) {
                    if (fresh == null || !fresh.deletable) {
                        fail(snap, target, SkillChangedException())
                    } else {
                        showIfOpen(
                            snap,
                            SkillDeleteDialog.Confirm(target.copy(skill = fresh), again, changed = true, changedElsewhere = true),
                        )
                    }
                    return@launch
                }
                capabilities.gatedWrite(FEATURE, snap) {
                    client.deleteAgentSkill(target.agent, target.skill.scope, target.skill.id, preflight = false, ack = again.ack)
                }
                if (slot.snapshot() === snap) slot.close()
                onChanged(target.agent)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                when (e.knownError()) {
                    // The server refused the ack: nothing was deleted. Ask again with what it
                    // would delete now.
                    is KnownError.AcknowledgementRequired, KnownError.EffectsChanged -> runCatching { preflight(snap, target) }
                        .onSuccess { showIfOpen(snap, SkillDeleteDialog.Confirm(target, it, changed = true)) }
                        .onFailure { fail(snap, target, it) }
                    else -> fail(snap, target, e)
                }
            }
        }
    }

    fun dismiss() = slot.close()

    private suspend fun preflight(snap: CapabilitySnapshot, target: SkillDeleteTarget): SkillDeletePlan =
        capabilities.gatedWrite(FEATURE, snap) {
            clientFor(snap.connection).deleteAgentSkill(target.agent, target.skill.scope, target.skill.id, preflight = true)
        } ?: throw ApiError.Decoding("The server returned no delete plan")

    /** Show [next] only while the dialog opened on [snap] is still the one open. */
    private fun showIfOpen(snap: CapabilitySnapshot, next: SkillDeleteDialog) {
        if (slot.snapshot() === snap) slot.update(next)
    }

    private fun fail(snap: CapabilitySnapshot, target: SkillDeleteTarget, error: Throwable) {
        showIfOpen(snap, SkillDeleteDialog.Failed(target, error))
        onChanged(target.agent)
    }

    companion object {
        val FEATURE = ServerFeature.SKILL_CREATE_AND_SAFE_DELETE
    }
}

/** One open skill editor: the agent and connection it was opened for, and the skill (null
 *  for a new one). */
data class SkillEditorSession(val agent: AgentType, val snapshot: CapabilitySnapshot, val skill: AgentSkillItem?)

/** The editor's agent left the page's list (disabled elsewhere, a refresh): nothing was saved. */
class SkillAgentGoneException(val agent: AgentType) : IllegalStateException("${agent.displayName} is no longer available")

/** The skill changed elsewhere between the confirmation and the delete, into one this page
 *  no longer offers to delete (or it is gone). Nothing was deleted. */
class SkillChangedException : IllegalStateException("The skill changed elsewhere")
