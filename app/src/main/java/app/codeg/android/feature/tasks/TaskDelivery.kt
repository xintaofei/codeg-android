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
            normalizeReply(drafts[n].orEmpty())?.let { kept[n.toString()] = it }
        }
        return WorkTaskSetWritebackBody(id = shown.id, runSeq = shown.runSeq, writeback = enabled, drafts = kept)
    }

    /**
     * After this comment was saved (and the acceptance that followed failed): what this attempt
     * stored — [saved], as the server normalizes it — is the new baseline, so a retry does not
     * take its own save for a change made elsewhere, while anything else on the server later is
     * one. The form stays as typed.
     */
    fun savedAs(saved: WorkTaskSetWritebackBody): WritebackDraft =
        copy(openedEnabled = saved.writeback, openedDrafts = saved.drafts.mapNotNull { (k, v) -> k.toIntOrNull()?.let { it to v } }.toMap())

    companion object {
        /** The comment of [task], or null when it came from no issue or pull request (no thread). */
        fun of(task: WorkTask): WritebackDraft? {
            if (task.sourceKind == null || task.sourceMeta == null) return null
            return WritebackDraft(task.numberedSourceItems(), task.writebackEnabled, task.storedWritebackDrafts())
        }
    }
}

/** A reply's cap, in characters (`thread_reply::REPLY_CAP`). */
private const val REPLY_CAP = 8000

/**
 * A reply as the server stores it (`normalize_user_reply`): line breaks as `\n`, no NULs,
 * trimmed, cut at [REPLY_CAP] characters with a trailing `…`; null when nothing is left. Sent so,
 * what was saved is known exactly.
 */
fun normalizeReply(body: String): String? {
    val text = body.replace("\r\n", "\n").replace('\r', '\n').replace("\u0000", "").trim()
    if (text.isEmpty()) return null
    val count = text.codePointCount(0, text.length)
    if (count <= REPLY_CAP) return text
    return text.substring(0, text.offsetByCodePoints(0, REPLY_CAP)).trimEnd() + "\n\n…"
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
    /** The row when what the delivery does changed (it now pushes into a pull request recorded since). */
    val task: WorkTask? = null,
) : IllegalStateException("The delivery's destination or files changed")

/**
 * What a delivery of [task] does and where: back onto a pull request's branch, into the pull
 * request it recorded (which one), or a new one. The desktop can deliver in the same round
 * without finishing the task — the round stays, this changes.
 */
fun deliveryMode(task: WorkTask): Triple<Boolean, Boolean, String?> =
    Triple(task.mustDeliverToPr(), task.deliversIntoOpenPr(), task.recordedPullRequest())

/** The pull request this task delivered into before, if it did. */
fun WorkTask.recordedPullRequest(): String? = sourceMeta?.string("result_pr") ?: delivery?.string("pr_url")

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
    a?.serverHost == b?.serverHost && a?.ownerRepo == b?.ownerRepo && a?.provider == b?.provider && a?.supported == b?.supported &&
        // The instance itself — scheme, host, port, mount path — as the account reaching it says:
        // the same slug on another port or path is another server.
        a?.let(::destinationLabel) == b?.let(::destinationLabel)

/** Where a push goes, spelled out: the instance's web root and the repository. */
fun destinationLabel(remote: app.codeg.android.core.model.ForgeRemote): String =
    "${(remote.webOrigin ?: "https://${remote.serverHost}").trimEnd('/')}/${remote.ownerRepo}"

/**
 * This dialog's own delivery failed after it had started a round (0.50.1): the task is back in
 * review at [task]'s round. Nothing was published; the form is kept, bound to that round.
 */
class DeliveryRoundAdvancedException(val task: WorkTask, override val cause: Throwable) :
    IllegalStateException(cause.message, cause)

/** The same files to commit, in whatever order git listed them. */
fun sameFiles(a: List<app.codeg.android.core.model.WorkTaskUncommittedFile>, b: List<app.codeg.android.core.model.WorkTaskUncommittedFile>): Boolean =
    a.toSet() == b.toSet()

/** What the timeline says became of a delivery whose answer was an error. */
sealed interface DeliveryOutcome {
    /** It was published (`delivered_pr` in that round): the answer was lost, not the push. */
    data class Delivered(val prUrl: String?) : DeliveryOutcome

    /** It started a round and bounced back to review with its error: this attempt's own, retryable. */
    data object Bounced : DeliveryOutcome

    /** Anything else — another run, another client: not this attempt's to retry. */
    data object Unproven : DeliveryOutcome
}

/**
 * What became of one delivery of [shown] whose answer was an error, from [fresh] and its
 * [events]. `begin_delivery` bumps the round and records `deliver_attempt` then review → merging
 * in one write. From there, a delivery that published records `delivered_pr` (with merging →
 * review when kept in review, or → done) — whatever the answer said, it was delivered. One that
 * failed records merging → review carrying its `error`. Only that, at exactly the next round,
 * still in review awaiting the same delivery, with nothing in between, is this attempt bouncing.
 */
fun deliveryOutcome(shown: WorkTask, fresh: WorkTask, events: List<app.codeg.android.core.model.WorkTaskEvent>): DeliveryOutcome {
    if (fresh.runSeq != shown.runSeq + 1) return DeliveryOutcome.Unproven
    val sorted = events.sortedBy { it.id }
    val changes = sorted.withIndex().filter { it.value.kind == "status_changed" }
    fun payload(e: app.codeg.android.core.model.WorkTaskEvent) = e.payload as? kotlinx.serialization.json.JsonObject
    fun move(e: app.codeg.android.core.model.WorkTaskEvent) = payload(e)?.string("from") to payload(e)?.string("to")
    // The latest status pair must be one attempt's: review → merging right after its
    // deliver_attempt, then its terminal transition out of merging — nothing after. An older
    // delivery's record, before a run or a follow-up moved the round on, is never this attempt's.
    if (changes.size < 2) return DeliveryOutcome.Unproven
    val began = changes[changes.size - 2]
    val ended = changes[changes.size - 1]
    if (move(began.value) != ("review" to "merging")) return DeliveryOutcome.Unproven
    if (sorted.getOrNull(began.index - 1)?.kind != "deliver_attempt") return DeliveryOutcome.Unproven
    if (move(ended.value).first != "merging") return DeliveryOutcome.Unproven
    val between = sorted.subList(began.index + 1, ended.index)
    between.firstOrNull { it.kind == "delivered_pr" }?.let { return DeliveryOutcome.Delivered(payload(it)?.string("pr_url")) }
    if (fresh.status != WorkTaskStatus.Review) return DeliveryOutcome.Unproven
    if (fresh.mergeQueued != null || fresh.archivedAt != null || deliveryMode(fresh) != deliveryMode(shown)) return DeliveryOutcome.Unproven
    // Back to review, with the delivery's error on it.
    if (move(ended.value) != ("merging" to "review") || payload(ended.value)?.string("error").isNullOrBlank()) return DeliveryOutcome.Unproven
    return DeliveryOutcome.Bounced
}

/** Whether [fresh] is [shown] after nothing but one delivery attempt that bounced (see [deliveryOutcome]). */
fun ownDeliveryBounced(shown: WorkTask, fresh: WorkTask, events: List<app.codeg.android.core.model.WorkTaskEvent>): Boolean =
    deliveryOutcome(shown, fresh, events) == DeliveryOutcome.Bounced
