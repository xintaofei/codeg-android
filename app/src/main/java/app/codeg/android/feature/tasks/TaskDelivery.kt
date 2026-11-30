package app.codeg.android.feature.tasks

import app.codeg.android.core.model.WorkTask
import app.codeg.android.core.model.WorkTaskSetWritebackBody
import app.codeg.android.core.model.WorkTaskStatus
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull

/*
 * Delivering a reviewed task to a forge and its thread comment, ported from the desktop
 * (`task-acceptance.ts`, `task-deliver-pr-dialog.tsx`, `task-thread-comment.tsx`).
 */

/**
 * The next delivery pushes INTO a pull request this task already opened (an issue's task with
 * the number beside the link, or an ordinary task with a delivery record) rather than opening one.
 */
fun WorkTask.deliversIntoOpenPr(): Boolean {
    if (status != WorkTaskStatus.Review) return false
    if (sourceKind == "forge_issue") return sourceMeta?.string("result_pr") != null && sourceMeta.int("result_pr_number") != null
    return sourceKind == null && delivery != null
}

/**
 * Whether a reviewed task can be delivered (`canDeliverToPr`): into the pull request it opened
 * while its worktree is there; otherwise only with something to land, and somewhere to go —
 * forge provenance, or a project `origin` the server recognizes ([remoteSupported]).
 */
fun WorkTask.canDeliverToPr(remoteSupported: Boolean): Boolean {
    if (status != WorkTaskStatus.Review) return false
    if (deliversIntoOpenPr()) return !isWorktreeGone()
    if (hasNothingToMerge()) return false
    return sourceKind == "forge_issue" || sourceKind == "forge_pr" || remoteSupported
}

/** An ordinary task not delivered yet: it goes to the project's `origin`, read fresh. */
fun WorkTask.deliversToFolderRemote(): Boolean = sourceKind == null && delivery == null

/** The forge calls a proposed change a merge request (GitLab, CNB) — wording only. */
fun WorkTask.usesMergeRequests(folderProvider: String? = null): Boolean {
    val provider = sourceMeta?.string("provider") ?: delivery?.string("provider") ?: folderProvider
    return provider == "gitlab" || provider == "cnb"
}

/** The issues a several-issues task's pull request closes, once fixed at its first delivery. */
fun WorkTask.fixedCloses(): Set<Int>? =
    (sourceMeta?.get("pr_closes") as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.intOrNull }?.toSet()

/** The forge items a forge-sourced task handles, numbered ones only. */
fun WorkTask.numberedSourceItems(): List<SourceItem> = sourceMeta?.let { m -> sourceItems(m).filter { it.number != null } }.orEmpty()

/** `source_meta.writeback`: whether a comment is posted when the task finishes. */
val WorkTask.writebackEnabled: Boolean get() = (sourceMeta?.get("writeback") as? JsonPrimitive)?.booleanOrNull == true

/** The stored draft replies by item number. */
fun WorkTask.storedWritebackDrafts(): Map<Int, String> =
    writebackDrafts.orEmpty().mapNotNull { (k, v) -> k.toIntOrNull()?.let { it to v } }.toMap()

/**
 * The thread comment of a forge-sourced task, as an acceptance dialog edits it: whether one is
 * posted when the task finishes, and the reply for each item. Sent before every acceptance of
 * such a task (`work_task_set_writeback`, with the round shown) — but only what the user
 * changed: the switch and each reply left alone go back as the server has them now, and one the
 * user changed that was changed elsewhere since stops the acceptance instead of overwriting it.
 */
data class WritebackDraft(
    val items: List<SourceItem>,
    val openedEnabled: Boolean,
    val openedDrafts: Map<Int, String>,
    val enabled: Boolean = openedEnabled,
    val drafts: Map<Int, String> = openedDrafts,
    val touchedEnabled: Boolean = false,
    val touchedItems: Set<Int> = emptySet(),
) {
    fun withEnabled(v: Boolean) = copy(enabled = v, touchedEnabled = true)

    fun withDraft(number: Int, text: String) = copy(drafts = drafts + (number to text), touchedItems = touchedItems + number)

    /** `work_task_set_writeback` over [fresh] for the round [shown] was opened on. */
    fun body(shown: WorkTask, fresh: WorkTask): WorkTaskSetWritebackBody {
        val freshDrafts = fresh.storedWritebackDrafts()
        val drifted = (touchedEnabled && fresh.writebackEnabled != openedEnabled) ||
            touchedItems.any { freshDrafts[it] != openedDrafts[it] }
        if (drifted) throw TaskChangedElsewhereException(setOf(TaskSnapshotField.EDITED_FIELDS))
        val kept = LinkedHashMap<String, String>()
        for (item in items) {
            val n = item.number ?: continue
            val text = (if (n in touchedItems) drafts[n] else freshDrafts[n])?.trim()
            if (!text.isNullOrEmpty()) kept[n.toString()] = text
        }
        return WorkTaskSetWritebackBody(
            id = shown.id,
            runSeq = shown.runSeq,
            writeback = if (touchedEnabled) enabled else fresh.writebackEnabled,
            drafts = kept,
        )
    }

    companion object {
        /** The comment of [task], or null when it came from no issue or pull request (no thread). */
        fun of(task: WorkTask): WritebackDraft? {
            if (task.sourceKind == null || task.sourceMeta == null) return null
            return WritebackDraft(task.numberedSourceItems(), task.writebackEnabled, task.storedWritebackDrafts())
        }
    }
}

/** How a delivery dialog reads the project's `origin` (an ordinary task's first delivery only). */
sealed interface RemoteRead {
    data object NotNeeded : RemoteRead
    data object Loading : RemoteRead
    data class Ready(val remote: app.codeg.android.core.model.ForgeRemote?) : RemoteRead
    data object Failed : RemoteRead
}
