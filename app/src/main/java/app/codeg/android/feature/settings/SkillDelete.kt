package app.codeg.android.feature.settings

import app.codeg.android.core.model.AgentSkillItem
import app.codeg.android.core.model.AgentType
import app.codeg.android.core.model.SkillDeletePlan

/** One skill to delete: the agent it was listed for, and the row as that list showed it. */
data class SkillDeleteTarget(val agent: AgentType, val skill: AgentSkillItem)

/**
 * The two-step skill delete's dialog (server ≥ 0.46): the preflight runs, its plan is shown,
 * and the real delete runs only after it is confirmed — and after a second preflight still
 * agrees with the plan the user confirmed (see [SkillDeleteCheck]).
 */
sealed interface SkillDeleteDialog {
    val target: SkillDeleteTarget

    /** Asking what the delete would do. */
    data class Checking(override val target: SkillDeleteTarget) : SkillDeleteDialog

    /** The plan, awaiting the user. [changed] when it is shown again because the target
     *  changed since the plan the user was answering ([changedElsewhere]: noticed here, by
     *  the second preflight; otherwise the server refused the ack). */
    data class Confirm(
        override val target: SkillDeleteTarget,
        val plan: SkillDeletePlan,
        val changed: Boolean = false,
        val changedElsewhere: Boolean = false,
    ) : SkillDeleteDialog

    /** Confirmed: re-checking, then deleting. */
    data class Deleting(override val target: SkillDeleteTarget, val plan: SkillDeletePlan) : SkillDeleteDialog

    /** The preflight, or the delete, failed; nothing more is offered. */
    data class Failed(override val target: SkillDeleteTarget, val error: Throwable) : SkillDeleteDialog
}

/**
 * Whether the target of a confirmed delete is still the one the user confirmed (sync plan
 * §3.6). Between the preflight and the confirmation the entry can be swapped: the server
 * looks the target up by id again and — when no other agent reads the folder now — deletes
 * recursively without checking the old `ack`. The list carries neither `kind` nor
 * `shared_with` and the plan carries no `owner`, so a second preflight with the same
 * parameters is compared with the first, and the owner of the row in a fresh list with the
 * one the delete started from.
 */
object SkillDeleteCheck {
    /** The second preflight says the same as the first. */
    fun samePlan(confirmed: SkillDeletePlan, again: SkillDeletePlan): Boolean =
        confirmed.path == again.path &&
            confirmed.kind == again.kind &&
            confirmed.sharedWith.map { it.wire }.toSet() == again.sharedWith.map { it.wire }.toSet() &&
            confirmed.ack == again.ack

    /** The row in a fresh [list] for [target] — the same id and scope — or null when gone. */
    fun rowIn(list: List<AgentSkillItem>, target: SkillDeleteTarget): AgentSkillItem? =
        list.firstOrNull { it.id == target.skill.id && it.scope == target.skill.scope }

    /** The fresh row is still the one the delete started from, by owner. */
    fun sameOwner(target: SkillDeleteTarget, fresh: AgentSkillItem?): Boolean =
        fresh != null && fresh.owner == target.skill.owner && fresh.deletable
}
