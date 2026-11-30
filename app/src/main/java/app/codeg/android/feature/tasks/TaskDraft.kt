package app.codeg.android.feature.tasks

import app.codeg.android.core.model.AgentType
import app.codeg.android.core.model.WorkTask
import app.codeg.android.core.model.WorkTaskDraftBody
import app.codeg.android.core.model.WorkTaskStatus
import app.codeg.android.core.model.WorkTaskTemplate
import app.codeg.android.core.model.WorkTaskTemplateDraftBody
import app.codeg.android.core.model.WorkTaskUpdateBody
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** What the editor's agent selector holds. */
sealed interface AgentChoice {
    /** Never touched: an edit keeps the task's selection as the server has it now. */
    data object Untouched : AgentChoice

    /** "Inherit project settings": the folder's task settings decide. */
    data object Inherit : AgentChoice

    /** This agent, with its own defaults (mode and options are set on the desktop). */
    data class Agent(val wire: String) : AgentChoice
}

/** An editor field the user changed. Only these are written; everything else comes from the server's row. */
enum class DraftField { TITLE, DESCRIPTION, FOLDER, BASE_BRANCH, AGENT }

/**
 * The new / edit to-do form. Plain data so it lives in the ViewModel (rotation keeps it, a failed
 * save keeps it) and the merge rules below are testable.
 *
 * An edit is merged onto the row read **right before saving**, field by field: only [touched]
 * fields are replaced, and each of them only if the row still holds what the editor opened on —
 * a field changed elsewhere since stops the save ([TaskChangedElsewhereException]) instead of
 * being overwritten. Every other key of `config` (attachments, `deliverable`, the frozen marker…)
 * goes back exactly as the server has it.
 */
data class TaskDraft(
    /** The task being edited, as the editor opened on it; null for a new one. */
    val original: WorkTask?,
    val title: String,
    val description: String,
    val folderId: Int?,
    val baseBranch: String,
    val agent: AgentChoice,
    val touched: Set<DraftField> = emptySet(),
    /** The description's blocks when a template brought ones that are not plain text (kept verbatim). */
    val templateBlocks: JsonArray? = null,
) {
    val isEdit: Boolean get() = original != null

    /** The description can be edited here: plain text only — attachments or references are the desktop's. */
    val descriptionEditable: Boolean get() = templateBlocks == null && (original?.let { isPlainTextBlocks(it.promptBlocks) } ?: true)

    /** Moving to another folder: a new task, or a pristine to-do without forge provenance. */
    val folderEditable: Boolean
        get() = original == null || (original.status == WorkTaskStatus.Todo && original.worktreeFolderId == null && original.sourceKind == null)

    /** A pull-request task starts on its pull request; a task that already branched has its base recorded. */
    val baseBranchEditable: Boolean get() = original == null || (original.sourceKind != "forge_pr" && original.worktreeFolderId == null)

    /** A task with a conversation keeps its agent (the server refuses a change). */
    fun agentLocked(selectionReplacesConversation: Boolean = false): Boolean =
        original?.conversationId != null && !selectionReplacesConversation

    fun withTitle(v: String) = copy(title = v, touched = touched + DraftField.TITLE)
    fun withDescription(v: String) = copy(description = v, touched = touched + DraftField.DESCRIPTION)
    fun withFolder(v: Int) = copy(folderId = v, touched = touched + DraftField.FOLDER)
    fun withBaseBranch(v: String) = copy(baseBranch = v, touched = touched + DraftField.BASE_BRANCH)
    fun withAgent(v: AgentChoice) = copy(agent = v, touched = touched + DraftField.AGENT)

    /** A template brings its title and description only (never an agent or a folder). */
    fun withTemplate(t: WorkTaskTemplate): TaskDraft {
        val blocks = t.promptBlocks
        return copy(
            title = t.title.ifBlank { title },
            description = t.displayText,
            templateBlocks = blocks?.takeIf { !isPlainTextBlocks(it) },
            touched = touched + DraftField.TITLE + DraftField.DESCRIPTION,
        )
    }

    /**
     * Whether what the task would run with says anything: typed text, or the blocks it keeps —
     * a template's, or the task's own (a brief that is only a screenshot is still a brief, as the
     * desktop says) while its description is not being replaced.
     */
    private fun hasPrompt(): Boolean {
        if (description.isNotBlank()) return true
        if (!templateBlocks.isNullOrEmpty()) return true
        val stored = original?.promptBlocks
        return DraftField.DESCRIPTION !in touched && !stored.isNullOrEmpty() && !isPlainTextBlocks(stored)
    }

    /** Why it cannot be saved, or null. */
    fun problem(): DraftProblem? = when {
        title.isBlank() -> DraftProblem.TITLE
        !hasPrompt() -> DraftProblem.DESCRIPTION
        folderId == null -> DraftProblem.FOLDER
        else -> null
    }

    /**
     * This draft rebuilt on [fresh] (the row re-read after a conflict): the editor starts over from
     * it, and only the changes to fields still editable there carry over. A description that now
     * holds attachments or references is left as the server has it, so a save cannot replace the
     * desktop's new blocks with this draft's plain text.
     */
    fun rebasedOn(fresh: WorkTask, selectionReplacesConversation: Boolean = false): TaskDraft {
        var next = forEdit(fresh)
        if (DraftField.TITLE in touched) next = next.withTitle(title)
        if (DraftField.DESCRIPTION in touched && next.descriptionEditable) {
            next = next.withDescription(description).copy(templateBlocks = templateBlocks)
        }
        if (DraftField.FOLDER in touched && next.folderEditable) folderId?.let { next = next.withFolder(it) }
        if (DraftField.BASE_BRANCH in touched && next.baseBranchEditable) next = next.withBaseBranch(baseBranch)
        if (DraftField.AGENT in touched && !next.agentLocked(selectionReplacesConversation)) next = next.withAgent(agent)
        return next
    }

    /**
     * A template's config from this draft (desktop `saveTemplate`): the description as it would be
     * saved, and the agent only when one was picked (otherwise it stays inherited). Never a base
     * branch — a template is global, and a branch of one repository means nothing in another.
     */
    fun templateBody(): WorkTaskTemplateDraftBody {
        val config = LinkedHashMap<String, kotlinx.serialization.json.JsonElement>()
        val opened = original
        if (opened != null && DraftField.DESCRIPTION !in touched) {
            opened.promptBlocks?.let { config["prompt_blocks"] = it }
            config["display_text"] = JsonPrimitive(opened.displayText)
        } else {
            putDescription(config)
        }
        val agentWire = (agent as? AgentChoice.Agent)?.wire
        config["agent_type"] = agentWire?.let(::JsonPrimitive) ?: JsonNull
        config["mode_id"] = JsonNull
        config["config_values"] = JsonObject(emptyMap())
        if (agentWire != null) config["label_snapshot"] = labelSnapshot(agentWire)
        val name = title.trim()
        return WorkTaskTemplateDraftBody(name = name, title = name, config = JsonObject(config))
    }

    /** `work_task_create`'s draft. An inherited agent travels as `agent_type: null` (the server freezes it). */
    fun createBody(): WorkTaskDraftBody {
        val folder = requireNotNull(folderId) { "no folder" }
        val config = LinkedHashMap<String, kotlinx.serialization.json.JsonElement>()
        putDescription(config)
        val agentWire = (agent as? AgentChoice.Agent)?.wire
        config["agent_type"] = agentWire?.let(::JsonPrimitive) ?: JsonNull
        config["mode_id"] = JsonNull
        config["config_values"] = JsonObject(emptyMap())
        if (agentWire != null) config["label_snapshot"] = labelSnapshot(agentWire)
        config["base_branch"] = baseBranch.trim().takeIf { it.isNotEmpty() }?.let(::JsonPrimitive) ?: JsonNull
        return WorkTaskDraftBody(folder, title.trim(), JsonObject(config))
    }

    /**
     * `work_task_update`'s body over [fresh] — the row just read. [selectionFlags] says whether
     * the server takes `selectionUntouched` / `selectionReset` (0.48+); without them the selection
     * this sends is the fresh row's own unless the user picked another, so an untouched editor
     * never writes back what it displayed.
     */
    fun updateBody(fresh: WorkTask, selectionFlags: Boolean, selectionReplacesConversation: Boolean = false): WorkTaskUpdateBody {
        val opened = requireNotNull(original) { "not an edit" }
        val changed = conflictsWith(fresh, selectionReplacesConversation)
        if (changed.isNotEmpty()) throw TaskChangedElsewhereException(changed)

        val config = LinkedHashMap(fresh.config)
        if (DraftField.DESCRIPTION in touched) putDescription(config)
        if (DraftField.BASE_BRANCH in touched) {
            config["base_branch"] = baseBranch.trim().takeIf { it.isNotEmpty() }?.let(::JsonPrimitive) ?: JsonNull
        }
        val choice = effectiveAgent(fresh)
        when (choice) {
            is AgentChoice.Agent -> {
                config["agent_type"] = JsonPrimitive(choice.wire)
                config["mode_id"] = JsonNull
                config["config_values"] = JsonObject(emptyMap())
                config["label_snapshot"] = labelSnapshot(choice.wire)
            }
            AgentChoice.Inherit -> if (!selectionFlags) {
                // An older server stores the tuple as sent: inherit is an empty one.
                config["agent_type"] = JsonNull
                config["mode_id"] = JsonNull
                config["config_values"] = JsonObject(emptyMap())
                config.remove("label_snapshot")
            }
            AgentChoice.Untouched -> Unit
        }
        val draft = WorkTaskDraftBody(
            folderId = if (DraftField.FOLDER in touched) requireNotNull(folderId) else fresh.folderId,
            title = if (DraftField.TITLE in touched) title.trim() else fresh.title,
            config = JsonObject(config),
        )
        if (!selectionFlags) return WorkTaskUpdateBody(opened.id, draft)
        return WorkTaskUpdateBody(
            id = opened.id,
            draft = draft,
            selectionUntouched = choice == AgentChoice.Untouched,
            selectionReset = choice == AgentChoice.Inherit,
        )
    }

    /** The agent choice as it applies to [fresh]: picking the agent the task already has changes nothing. */
    private fun effectiveAgent(fresh: WorkTask): AgentChoice {
        if (DraftField.AGENT !in touched) return AgentChoice.Untouched
        val a = agent
        if (a is AgentChoice.Agent && a.wire == fresh.configAgentType) return AgentChoice.Untouched
        return a
    }

    /** The touched fields [fresh] no longer holds as opened — plus status and round, which gate any edit. */
    fun conflictsWith(fresh: WorkTask, selectionReplacesConversation: Boolean = false): Set<TaskSnapshotField> {
        val opened = original ?: return emptySet()
        val out = TaskSnapshot.of(opened, TaskAction.EDIT).changedIn(fresh).toMutableSet()
        if (fresh.status !in EDITABLE) out += TaskSnapshotField.STATUS
        val drifted = touched.filter { field ->
            when (field) {
                DraftField.TITLE -> fresh.title != opened.title
                DraftField.DESCRIPTION -> fresh.promptBlocks != opened.promptBlocks || fresh.displayText != opened.displayText
                DraftField.FOLDER -> fresh.folderId != opened.folderId || fresh.worktreeFolderId != null
                DraftField.BASE_BRANCH -> fresh.requestedBaseBranch != opened.requestedBaseBranch
                DraftField.AGENT -> fresh.configAgentType != opened.configAgentType ||
                    (fresh.conversationId != null && !selectionReplacesConversation && effectiveAgent(fresh) != AgentChoice.Untouched)
            }
        }
        if (drifted.isNotEmpty()) out += TaskSnapshotField.EDITED_FIELDS
        return out
    }

    private fun putDescription(config: MutableMap<String, kotlinx.serialization.json.JsonElement>) {
        val blocks = templateBlocks
        if (blocks != null) {
            config["prompt_blocks"] = blocks
            config["display_text"] = JsonPrimitive(description)
            return
        }
        val text = description.trim()
        config["prompt_blocks"] = JsonArray(listOf(JsonObject(mapOf("type" to JsonPrimitive("text"), "text" to JsonPrimitive(text)))))
        config["display_text"] = JsonPrimitive(text)
    }

    companion object {
        /** The statuses an edit is allowed in (`only todo, failed, or canceled tasks can be edited`). */
        val EDITABLE: Set<WorkTaskStatus> = setOf(WorkTaskStatus.Todo, WorkTaskStatus.Failed, WorkTaskStatus.Canceled)

        fun forNew(folderId: Int?): TaskDraft = TaskDraft(null, "", "", folderId, "", AgentChoice.Inherit)

        fun forEdit(task: WorkTask): TaskDraft = TaskDraft(
            original = task,
            title = task.title,
            description = task.displayText,
            folderId = task.folderId,
            baseBranch = task.requestedBaseBranch.orEmpty(),
            agent = AgentChoice.Untouched,
        )

        /** No blocks, or exactly one `text` block. */
        fun isPlainTextBlocks(blocks: JsonArray?): Boolean {
            if (blocks == null || blocks.isEmpty()) return true
            if (blocks.size != 1) return false
            val only = blocks[0] as? JsonObject ?: return false
            return (only["type"] as? JsonPrimitive)?.contentOrNull == "text"
        }

        private fun labelSnapshot(wire: String): JsonObject =
            JsonObject(mapOf("agent_label" to JsonPrimitive(AgentType.fromWire(wire).displayName)))
    }
}

/** Why a draft cannot be saved. */
enum class DraftProblem {
    TITLE,
    DESCRIPTION,
    FOLDER,

    /** The picked project is no longer a live project folder on the server. */
    FOLDER_GONE,
}
