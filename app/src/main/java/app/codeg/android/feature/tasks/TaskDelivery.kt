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
 * such a task (`work_task_set_writeback`, with the round shown).
 *
 * What goes out is only ever what the dialog shows: the switch and replies as the user left
 * them over the values it was opened on ([openedEnabled], [openedDrafts]). If the server's
 * comment differs from those at confirmation — the desktop saved another answer in the same
 * round — nothing is written: [body] throws [WritebackChangedException] carrying this comment
 * rebuilt on the server's values (the user's edits kept where the server did not change that
 * reply), for the user to look at and confirm again.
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

    private fun numbers(): List<Int> = items.mapNotNull { it.number }

    /** Whether the server's comment on [fresh] is still the one this dialog was opened on. */
    fun matches(fresh: WorkTask): Boolean {
        val freshDrafts = fresh.storedWritebackDrafts()
        return fresh.writebackEnabled == openedEnabled && numbers().all { freshDrafts[it] == openedDrafts[it] }
    }

    /** This comment over [fresh]'s values: the server's wherever it changed, the user's edits elsewhere. */
    fun rebasedOn(fresh: WorkTask): WritebackDraft {
        val freshDrafts = fresh.storedWritebackDrafts()
        val keepEnabled = touchedEnabled && fresh.writebackEnabled == openedEnabled
        val keptItems = touchedItems.filter { freshDrafts[it] == openedDrafts[it] }.toSet()
        val shown = numbers().mapNotNull { n -> (if (n in keptItems) drafts[n] else freshDrafts[n])?.let { n to it } }.toMap()
        return copy(
            openedEnabled = fresh.writebackEnabled,
            openedDrafts = freshDrafts,
            enabled = if (keepEnabled) enabled else fresh.writebackEnabled,
            drafts = shown,
            touchedEnabled = keepEnabled,
            touchedItems = keptItems,
        )
    }

    /** `work_task_set_writeback` for the round [shown] was opened on, after checking [fresh] still holds what was shown. */
    fun body(shown: WorkTask, fresh: WorkTask): WorkTaskSetWritebackBody {
        if (!matches(fresh)) throw WritebackChangedException(rebasedOn(fresh))
        val kept = LinkedHashMap<String, String>()
        for (n in numbers()) {
            val text = drafts[n]?.trim()
            if (!text.isNullOrEmpty()) kept[n.toString()] = text
        }
        return WorkTaskSetWritebackBody(id = shown.id, runSeq = shown.runSeq, writeback = enabled, drafts = kept)
    }

    /**
     * After this comment was saved (and the acceptance that followed failed): the server's
     * stored values — [saved], re-read, as the server normalized them — are the new baseline,
     * so a retry does not take its own save for a change made elsewhere. The form stays as typed.
     */
    fun savedAs(saved: WorkTask): WritebackDraft =
        copy(openedEnabled = saved.writebackEnabled, openedDrafts = saved.storedWritebackDrafts())

    companion object {
        /** The comment of [task], or null when it came from no issue or pull request (no thread). */
        fun of(task: WorkTask): WritebackDraft? {
            if (task.sourceKind == null || task.sourceMeta == null) return null
            return WritebackDraft(task.numberedSourceItems(), task.writebackEnabled, task.storedWritebackDrafts())
        }
    }
}

/** The thread comment changed on the server since it was shown; [updated] shows the server's. Nothing was written. */
class WritebackChangedException(val updated: WritebackDraft) : IllegalStateException("The thread comment changed elsewhere")

/**
 * Where a delivery goes, or what it would commit, changed since the dialog showed it: [leftovers]
 * / [remote] are what the server reports now (null: that part is unchanged). Nothing was written.
 */
class DeliveryChangedException(
    val leftovers: List<app.codeg.android.core.model.WorkTaskUncommittedFile>?,
    val remote: RemoteRead?,
) : IllegalStateException("The delivery's destination or files changed")

/** How a delivery dialog reads the project's `origin` (an ordinary task's first delivery only). */
sealed interface RemoteRead {
    data object NotNeeded : RemoteRead
    data object Loading : RemoteRead
    data class Ready(val remote: app.codeg.android.core.model.ForgeRemote?) : RemoteRead
    data object Failed : RemoteRead
}

/** What a delivery dialog read of the worktree's uncommitted files. */
sealed interface FilesRead {
    /** No worktree: nothing to commit, nothing to read. */
    data object NotNeeded : FilesRead
    data object Loading : FilesRead
    data class Ready(val files: List<app.codeg.android.core.model.WorkTaskUncommittedFile>) : FilesRead
    data class Failed(val error: Throwable) : FilesRead
}

/** The same destination: the repository and forge a push would go to (the web origin aside). */
fun sameDestination(a: app.codeg.android.core.model.ForgeRemote?, b: app.codeg.android.core.model.ForgeRemote?): Boolean =
    a?.serverHost == b?.serverHost && a?.ownerRepo == b?.ownerRepo && a?.provider == b?.provider && a?.supported == b?.supported

/** The same files to commit, in whatever order git listed them. */
fun sameFiles(a: List<app.codeg.android.core.model.WorkTaskUncommittedFile>, b: List<app.codeg.android.core.model.WorkTaskUncommittedFile>): Boolean =
    a.toSet() == b.toSet()
