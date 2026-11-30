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
enum class DraftField { TITLE, DESCRIPTION, ATTACHMENTS, FOLDER, BASE_BRANCH, AGENT }

/**
 * A description's blocks as the editor can take them: at most one leading `text` block followed by
 * `image` blocks ([text], [images] kept raw — a stored image has an `uri`, a picked one its
 * `data`). Anything else — an inline reference, an embedded resource, text after an image — is
 * the desktop's to edit: [editable] null.
 */
data class DescriptionBlocks(val text: String?, val images: List<JsonObject>) {
    companion object {
        fun parse(blocks: JsonArray?): DescriptionBlocks? {
            if (blocks.isNullOrEmpty()) return DescriptionBlocks(null, emptyList())
            var text: String? = null
            val images = ArrayList<JsonObject>()
            for ((i, b) in blocks.withIndex()) {
                val o = b as? JsonObject ?: return null
                val type = (o["type"] as? JsonPrimitive)?.contentOrNull
                if (type == "text" && i == 0) {
                    text = (o["text"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                } else if (type == "image") {
                    images += o
                } else {
                    return null
                }
            }
            return DescriptionBlocks(text, images)
        }

        /** A picked image as a prompt block (`PromptInputBlock::Image`). */
        fun image(base64: String, mimeType: String): JsonObject =
            JsonObject(mapOf("type" to JsonPrimitive("image"), "data" to JsonPrimitive(base64), "mime_type" to JsonPrimitive(mimeType)))
    }
}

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
    /** The description's blocks when a template brought ones this editor cannot take apart (kept verbatim). */
    val templateBlocks: JsonArray? = null,
    /** The description's images, raw `image` blocks: the stored ones, then any picked here. */
    val images: List<JsonObject> = emptyList(),
    /**
     * A reload merged this draft's image changes with ones made elsewhere: the user looks at the
     * result ([imagesReviewed]) before it can be saved.
     */
    val imagesToReview: Boolean = false,
    /**
     * Images picked here that a reload could not keep in the description — it became one with
     * references, which is the desktop's to edit. Kept, and shown, until the user discards them
     * ([discardPendingImages]); the draft cannot be saved before.
     */
    val pendingImages: List<JsonObject> = emptyList(),
    /**
     * A reload found the to-do in another project: its base branch and inherited agent are that
     * project's now (this draft's were for the old one), for the user to look at.
     */
    val projectMoved: Boolean = false,
    /**
     * Per entry of [images], in step with it: whether that entry was picked with this device's
     * picker. Only those may be taken out to keep a request under the server's limit — never a
     * saved image, nor a template's, whatever their content. Out of step reads as "none picked".
     */
    val imagePicked: List<Boolean> = emptyList(),
) {
    /** Whether [images]'s entry [index] was picked on this device. */
    fun isPicked(index: Int): Boolean = imagePicked.size == images.size && imagePicked[index]

    /** The entries picked on this device. */
    val pickedImages: List<JsonObject> get() = images.filterIndexed { i, _ -> isPicked(i) }

    /** Without [images]'s entry [index] (and its source). */
    fun withoutImage(index: Int): TaskDraft {
        val flags = if (imagePicked.size == images.size) imagePicked.filterIndexed { j, _ -> j != index } else emptyList()
        return withImages(images.filterIndexed { j, _ -> j != index }).copy(imagePicked = flags)
    }

    fun imagesReviewed() = copy(imagesToReview = false)

    /**
     * What the update request carries besides the description's images: the row's other config
     * keys (as read), the description text (twice: its block and `display_text`), the title.
     */
    val requestBytesWithoutImages: Long
        get() {
            val other = original?.config?.filterKeys { it != "prompt_blocks" }?.let { JsonObject(it).toString().length } ?: 0
            return other.toLong() + 2L * description.toByteArray().size + title.toByteArray().size + 1024
        }

    /** The update request's size as estimated before it is built (a reload's check). */
    val estimatedRequestBytes: Long
        get() = requestBytesWithoutImages + images.sumOf { it.toString().length.toLong() } + (templateBlocks?.toString()?.length ?: 0)

    /**
     * This draft with the pictures picked here dropped, last first, until [size] of the request
     * fits under the server's body limit (with its margin) — the to-do's saved images always stay.
     * Whether any were dropped (the omission notice). Stops when nothing picked here is left.
     */
    fun withPicksFitting(limit: Long = REQUEST_BODY_LIMIT, size: (TaskDraft) -> Long): Pair<TaskDraft, Boolean> {
        var d = this
        var dropped = false
        while (size(d) > limit) {
            val i = d.images.indices.lastOrNull { d.isPicked(it) } ?: break
            d = d.withoutImage(i)
            dropped = true
        }
        return d to dropped
    }

    /** [admitted] ([images] then the picks [fitNewImages] let in): the new entries are marked picked. */
    fun withPicked(admitted: List<JsonObject>): TaskDraft {
        val flags = images.indices.map { isPicked(it) } + List(admitted.size - images.size) { true }
        return withImages(admitted).copy(imagePicked = flags)
    }

    fun discardPendingImages() = copy(pendingImages = emptyList())

    /** The task's own description holds references or embedded files: it is the desktop's to edit. */
    private val storedDescriptionLocked: Boolean
        get() = original != null && DescriptionBlocks.parse(original.promptBlocks) == null

    val isEdit: Boolean get() = original != null

    /**
     * The description can be edited here: text with images (added or removed here) — not one
     * holding references or embedded files, which are the desktop's.
     */
    val descriptionEditable: Boolean
        get() = templateBlocks == null && (original?.let { DescriptionBlocks.parse(it.promptBlocks) != null } ?: true)

    /** Moving to another folder: a new task, or a pristine to-do without forge provenance. */
    val folderEditable: Boolean
        get() = original == null || (original.status == WorkTaskStatus.Todo && original.worktreeFolderId == null && original.sourceKind == null)

    /** A pull-request task starts on its pull request; a task that already branched has its base recorded. */
    val baseBranchEditable: Boolean get() = original == null || (original.sourceKind != "forge_pr" && original.worktreeFolderId == null)

    /** A task with a conversation keeps its agent (the server refuses a change). */
    fun agentLocked(selectionReplacesConversation: Boolean = false): Boolean =
        original?.conversationId != null && !selectionReplacesConversation

    /** The description's text or its images were changed here: its blocks are written. */
    private val descriptionTouched: Boolean get() = DraftField.DESCRIPTION in touched || DraftField.ATTACHMENTS in touched

    fun withTitle(v: String) = copy(title = v, touched = touched + DraftField.TITLE)
    fun withDescription(v: String) = copy(description = v, touched = touched + DraftField.DESCRIPTION)
    /** Other images (their sources unknown here: none counts as picked). */
    fun withImages(v: List<JsonObject>) = copy(images = v, imagePicked = emptyList(), touched = touched + DraftField.ATTACHMENTS)
    fun withFolder(v: Int) = copy(folderId = v, touched = touched + DraftField.FOLDER)
    fun withBaseBranch(v: String) = copy(baseBranch = v, touched = touched + DraftField.BASE_BRANCH)
    fun withAgent(v: AgentChoice) = copy(agent = v, touched = touched + DraftField.AGENT)

    /**
     * A template brings its title and description only (never an agent or a folder) — only its
     * title onto a to-do whose description is the desktop's to edit.
     */
    fun withTemplate(t: WorkTaskTemplate): TaskDraft {
        if (storedDescriptionLocked) return copy(title = t.title.ifBlank { title }, touched = touched + DraftField.TITLE)
        val blocks = t.promptBlocks
        val parsed = DescriptionBlocks.parse(blocks)
        return copy(
            title = t.title.ifBlank { title },
            description = t.displayText,
            templateBlocks = blocks?.takeIf { parsed == null },
            images = parsed?.images.orEmpty(),
            // A template's images are its own, never picks — whoever saved it.
            imagePicked = emptyList(),
            touched = touched + DraftField.TITLE + DraftField.DESCRIPTION + DraftField.ATTACHMENTS,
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
        if (images.isNotEmpty()) return true
        val stored = original?.promptBlocks
        return !descriptionTouched && !stored.isNullOrEmpty() && !isPlainTextBlocks(stored)
    }

    /** Why it cannot be saved, or null. */
    fun problem(): DraftProblem? = when {
        pendingImages.isNotEmpty() -> DraftProblem.IMAGES_PENDING
        imagesToReview -> DraftProblem.IMAGES_TO_REVIEW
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
        // The text and the image set carry over separately: changing the text here must not take
        // back an image the desktop added meanwhile.
        if (DraftField.DESCRIPTION in touched && next.descriptionEditable) {
            next = next.withDescription(description).copy(templateBlocks = templateBlocks)
        }
        // The phone's image changes are re-applied to the fresh list — its removals taken out, its
        // additions put after — so an image the desktop added meanwhile stays. When both sides
        // changed the images, the editor asks for a look before the next save ([imagesToReview]).
        val before = DescriptionBlocks.parse(original?.promptBlocks)?.images.orEmpty()
        val added = (images.filter { it !in before } + pendingImages).distinct()
        if (DraftField.ATTACHMENTS in touched && next.descriptionEditable) {
            val removed = before.filter { it !in images }
            val freshImages = next.images
            // Each entry keeps its source: the fresh row's are saved — one the phone also picked
            // collapses into the saved copy, which is no pick — and the phone's additions keep theirs.
            val addedEntries = images.indices.filter { images[it] !in before && images[it] !in freshImages }
                .map { images[it] to isPicked(it) } +
                pendingImages.filter { it !in freshImages && it !in images }.map { it to true }
            val kept = freshImages.filter { it !in removed }
            val merged = kept + addedEntries.map { it.first }
            next = next.withImages(merged).copy(
                imagePicked = List(kept.size) { false } + addedEntries.map { it.second },
                imagesToReview = freshImages != before,
            )
        } else if (added.isNotEmpty() && !next.descriptionEditable) {
            // The description is no longer this editor's: the picked images wait, shown, for the user.
            next = next.copy(pendingImages = added)
        }
        if (DraftField.FOLDER in touched && next.folderEditable) folderId?.let { next = next.withFolder(it) }
        // Moved to another project elsewhere (and not by this draft): a base branch or "inherit the
        // project's settings" chosen for the old one means something else there — not carried.
        val moved = original != null && fresh.folderId != original.folderId && DraftField.FOLDER !in touched
        if (DraftField.BASE_BRANCH in touched && next.baseBranchEditable && !moved) next = next.withBaseBranch(baseBranch)
        if (DraftField.AGENT in touched && !next.agentLocked(selectionReplacesConversation) && !(moved && agent == AgentChoice.Inherit)) {
            next = next.withAgent(agent)
        }
        return next.copy(projectMoved = moved)
    }

    /**
     * A template's config from this draft (desktop `saveTemplate`): the description as it would be
     * saved, and the agent only when one was picked (otherwise it stays inherited). Never a base
     * branch — a template is global, and a branch of one repository means nothing in another.
     */
    fun templateBody(): WorkTaskTemplateDraftBody {
        val config = LinkedHashMap<String, kotlinx.serialization.json.JsonElement>()
        val opened = original
        if (opened != null && !descriptionTouched) {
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
        // The lock holds here too: a description with references is never rewritten from the phone.
        if (descriptionTouched && !storedDescriptionLocked) putDescription(config)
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
        // Still editable as the board has it now: not archived, in an editable status.
        if (fresh.status !in EDITABLE || !isStillOffered(TaskAction.EDIT, fresh)) out += TaskSnapshotField.STATUS
        // Moved to another project elsewhere: a base branch or an inherited agent picked here was
        // picked for the old one.
        if (fresh.folderId != opened.folderId && DraftField.FOLDER !in touched &&
            (DraftField.BASE_BRANCH in touched || (DraftField.AGENT in touched && agent == AgentChoice.Inherit))
        ) {
            out += TaskSnapshotField.FOLDER_ID
        }
        val drifted = touched.filter { field ->
            when (field) {
                DraftField.TITLE -> fresh.title != opened.title
                DraftField.DESCRIPTION, DraftField.ATTACHMENTS -> fresh.promptBlocks != opened.promptBlocks || fresh.displayText != opened.displayText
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
        // Prose first, then the images — the order a chat send composes them in. An image-only
        // brief has no empty text block in front.
        val prose = listOf(JsonObject(mapOf("type" to JsonPrimitive("text"), "text" to JsonPrimitive(text))))
        config["prompt_blocks"] = JsonArray(if (images.isNotEmpty() && text.isEmpty()) images else prose + images)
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
            images = DescriptionBlocks.parse(task.promptBlocks)?.images.orEmpty(),
        )

        /** A to-do made from a chat message (`TaskFromMessageHost`): its text, the first line as the title. */
        fun fromMessage(text: String, folderId: Int?): TaskDraft {
            val body = text.trim()
            val firstLine = body.lineSequence().firstOrNull()?.trim().orEmpty().take(80)
            return forNew(folderId).withTitle(firstLine).withDescription(body)
        }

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

    /** Images were changed here and elsewhere: look at the merged set first. */
    IMAGES_TO_REVIEW,

    /** Images picked here wait: the description became the desktop's to edit. */
    IMAGES_PENDING,

    /** Picked images are still being prepared. */
    IMAGES_PREPARING,
}

private fun imageBytes(img: JsonObject): Long =
    (img["data"] as? JsonPrimitive)?.contentOrNull?.let { it.length.toLong() * 3 / 4 } ?: 0L

/** axum's default request body limit (2 MiB), which the board's write routes keep. */
internal const val REQUEST_BODY_LIMIT = 2L * 1024 * 1024

/** Head room below [REQUEST_BODY_LIMIT] for the parts of a request not counted exactly. */
internal const val REQUEST_MARGIN = 128L * 1024

/** An image block's size in the request, as encoded. */
private fun encodedSize(img: JsonObject): Long = img.toString().length.toLong()

/**
 * [current] with as many of [added] (new picks) as the caps allow. Every image already there is
 * kept — the to-do's own (saved by the desktop or a chat, whatever their size) are never cut.
 * A new pick is admitted only while (a) the count stays within the cap, (b) the picks made here,
 * the ones already in [current] that are [picked] included, stay within the byte budget for
 * new images, and (c) the whole request — [otherBytes] for everything but the images, plus every
 * image as encoded, saved ones too, since they travel in it — stays under the server's body limit
 * with a margin. A pick that does not fit is left out (the caller says so).
 */
internal fun fitNewImages(
    current: List<JsonObject>,
    added: List<JsonObject>,
    picked: List<JsonObject> = current,
    otherBytes: Long = 0,
): List<JsonObject> {
    val prep = app.codeg.android.feature.sessiondetail.AttachmentPrep
    var bytes = current.filter { it in picked }.sumOf(::imageBytes)
    var request = otherBytes + current.sumOf(::encodedSize)
    val out = ArrayList(current)
    for (img in added) {
        if (out.size >= prep.MAX_COUNT) break
        val size = imageBytes(img)
        val encoded = encodedSize(img)
        if (bytes + size > prep.MAX_TOTAL_BYTES) continue
        if (request + encoded > REQUEST_BODY_LIMIT - REQUEST_MARGIN) continue
        bytes += size
        request += encoded
        out += img
    }
    return out
}

/** A request this size would be refused by the server (HTTP 413): nothing was sent. */
class RequestTooLargeException(val bytes: Long) : IllegalStateException("Request of $bytes bytes is over the server's limit")

/** The guard every write carrying inline content goes through: [bytes] (UTF-8) must fit the server's hard limit. */
internal fun ensureRequestFits(bytes: Long) {
    if (bytes > REQUEST_BODY_LIMIT) throw RequestTooLargeException(bytes)
}

/** [body] as the request codec sends it, in UTF-8 bytes. */
internal fun <T> requestBytes(serializer: kotlinx.serialization.KSerializer<T>, body: T): Long =
    app.codeg.android.core.network.CodegJson.request.encodeToString(serializer, body).toByteArray(Charsets.UTF_8).size.toLong()
