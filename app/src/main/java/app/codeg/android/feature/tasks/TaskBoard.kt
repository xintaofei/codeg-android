package app.codeg.android.feature.tasks

import app.codeg.android.core.model.FolderDetail
import app.codeg.android.core.model.WorkTask
import app.codeg.android.core.model.WorkTaskStatus
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import java.time.Duration
import java.time.Instant

/*
 * The board's pure rules, ported from the desktop (`board-columns.ts`, `task-acceptance.ts`,
 * `task-search.ts`, `tasks-time-filter.ts`) so the three clients file and find a task the same way.
 */

/** The four board columns. */
enum class BoardColumn { TODO, IN_PROGRESS, ATTENTION, DONE }

/** Status → column (`columnForStatus`). An unknown status waits under Done, where nothing is asked of it. */
fun columnForStatus(status: WorkTaskStatus): BoardColumn = when (status) {
    WorkTaskStatus.Todo, WorkTaskStatus.Queued -> BoardColumn.TODO
    WorkTaskStatus.Preparing, WorkTaskStatus.Running -> BoardColumn.IN_PROGRESS
    // A merge stays in the review column rather than bouncing across the board.
    WorkTaskStatus.AwaitingInput, WorkTaskStatus.Review, WorkTaskStatus.Merging, WorkTaskStatus.Failed -> BoardColumn.ATTENTION
    WorkTaskStatus.Done, WorkTaskStatus.Canceled, is WorkTaskStatus.Unknown -> BoardColumn.DONE
}

/** The statuses a task can be put aside in ("以后处理"), the backend's `DEFERRABLE_STATUSES`. */
private val DEFERRABLE: Set<WorkTaskStatus> = setOf(WorkTaskStatus.Review, WorkTaskStatus.Failed)

/** Put aside to handle later — read off the status too, so a stale mark never hides a live task. */
fun WorkTask.isDeferred(): Boolean = deferredAt != null && status in DEFERRABLE

/** Whether "handle later" is on offer (the backend's `set_deferred` conditions). */
fun WorkTask.canDefer(): Boolean = status in DEFERRABLE && deferredAt == null && archivedAt == null && mergeQueued == null

/** The column a task is filed in: its status's, except a deferred one waits under Done. */
fun WorkTask.column(): BoardColumn = if (isDeferred()) BoardColumn.DONE else columnForStatus(status)

/** The worktree is gone: never minted, detached, or its folder / directory missing. */
fun WorkTask.isWorktreeGone(): Boolean = worktreeFolderId == null || worktreeMissing

/** It HAD a worktree that has since been removed (the card's "worktree removed" badge). */
fun WorkTask.worktreeWasRemoved(): Boolean = (workBranch != null || worktreeFolderId != null) && isWorktreeGone()

/** A settled task still on its checkout: "delete worktree" on its own. */
fun WorkTask.canRemoveWorktree(): Boolean =
    (status == WorkTaskStatus.Done || status == WorkTaskStatus.Canceled) && !isWorktreeGone() && cleanupState != "failed"

/** A reviewed task with nothing to merge: no changes (only `0` counts) or no worktree. */
fun WorkTask.hasNothingToMerge(): Boolean = status == WorkTaskStatus.Review && (filesChanged == 0 || isWorktreeGone())

/** Waiting in its project's merge queue. */
fun WorkTask.isMergeQueued(): Boolean = status == WorkTaskStatus.Review && mergeQueued != null

/** A pull-request task's only acceptance is delivering back to that pull request. */
fun WorkTask.mustDeliverToPr(): Boolean = sourceKind == "forge_pr"

/** A live run's status (the card's progress line shows only for these). */
fun WorkTask.isLive(): Boolean = status == WorkTaskStatus.Preparing || status == WorkTaskStatus.Running ||
    status == WorkTaskStatus.AwaitingInput || status == WorkTaskStatus.Merging

/** The pull request its work went into, if any (`taskPullRequestUrl`). */
fun WorkTask.pullRequestUrl(): String? {
    val url = sourceMeta?.string("result_pr") ?: delivery?.string("pr_url") ?: return null
    if (status == WorkTaskStatus.Done && completionKind == null) return null
    return url
}

/** Waiting on the user: what the "needs you" count holds (`work_task_attention_count`). */
fun WorkTask.needsAttention(): Boolean =
    (status == WorkTaskStatus.AwaitingInput || status == WorkTaskStatus.Review || status == WorkTaskStatus.Failed) &&
        archivedAt == null && !isDeferred()

/** Place in line (1-based) of every queued merge, per project: oldest first, id breaking a tie. */
fun mergeQueueRanks(tasks: List<WorkTask>): Map<Int, Int> {
    val ranks = HashMap<Int, Int>()
    tasks.filter { it.isMergeQueued() }.groupBy { it.folderId }.values.forEach { bucket ->
        bucket.sortedWith(compareBy<WorkTask> { it.mergeQueuedAt ?: Instant.EPOCH }.thenBy { it.id })
            .forEachIndexed { i, t -> ranks[t.id] = i + 1 }
    }
    return ranks
}

/**
 * The tasks of each column, freshest first. Canceled ones only with [showCanceled], archived
 * ones only with [showArchived]. The sort is stable, so equal `updated_at` keep the server's
 * order (`sort_order, id`) — which is what makes a persisted reorder show.
 */
fun groupByColumn(tasks: List<WorkTask>, showCanceled: Boolean, showArchived: Boolean): Map<BoardColumn, List<WorkTask>> {
    val grouped = BoardColumn.entries.associateWith { ArrayList<WorkTask>() }
    for (task in tasks) {
        if (task.status == WorkTaskStatus.Canceled && !showCanceled) continue
        if (task.archivedAt != null && !showArchived) continue
        grouped.getValue(task.column()) += task
    }
    return grouped.mapValues { (_, list) -> list.sortedByDescending { it.updatedAt ?: Instant.EPOCH } }
}

/** The board's update-time windows (pure client-side; every server). */
enum class TaskTimeRange(val window: Duration?) {
    DAY(Duration.ofHours(24)),
    WEEK(Duration.ofDays(7)),
    MONTH(Duration.ofDays(30)),
    ALL(null),
}

fun WorkTask.matchesTimeRange(range: TaskTimeRange, now: Instant): Boolean {
    val window = range.window ?: return true
    val at = updatedAt ?: return false
    return !at.isBefore(now.minus(window))
}

/** The query as lower-cased terms; every term has to match. Split by hand — no regex flags
 *  Android's ICU engine might reject. */
fun searchTerms(query: String): List<String> = buildList {
    val sb = StringBuilder()
    for (ch in query.lowercase()) {
        if (ch.isWhitespace()) {
            if (sb.isNotEmpty()) add(sb.toString())
            sb.setLength(0)
        } else {
            sb.append(ch)
        }
    }
    if (sb.isNotEmpty()) add(sb.toString())
}

/** One forge item a task handles. */
data class SourceItem(val number: Int?, val url: String?, val title: String?)

/** Every item of a forge-sourced task, lead first (`sourceItems`). */
fun sourceItems(meta: JsonObject): List<SourceItem> {
    val items = (meta["items"] as? JsonArray)?.mapNotNull { e ->
        val o = e as? JsonObject ?: return@mapNotNull null
        SourceItem(o.int("number"), o.string("url"), o.string("title"))
    }
    if (!items.isNullOrEmpty()) return items
    return listOf(SourceItem(meta.int("number"), meta.string("url"), meta.string("title")))
}

/** `owner/repo#12` for the lead item of a forge task, or null. */
fun WorkTask.sourceLabel(): String? {
    val meta = sourceMeta ?: return null
    val repo = meta.string("owner_repo") ?: return null
    val number = sourceItems(meta).firstOrNull()?.number
    return if (number != null) "$repo#$number" else repo
}

/**
 * Whether [task] matches every term (`taskMatchesSearch`): its title, `#id`, branches, folder,
 * agent and — for a task someone wrote — description; a forge task's item instead of its
 * boilerplate description. `#12` is an exact number: the task's id or one of its items'.
 */
fun taskMatchesSearch(task: WorkTask, terms: List<String>, folderName: String?): Boolean {
    if (terms.isEmpty()) return true
    val text = searchableText(task, folderName)
    return terms.all { term ->
        val wanted = term.takeIf { it.length > 1 && it[0] == '#' && it.drop(1).all(Char::isDigit) }?.drop(1)?.toIntOrNull()
        if (wanted != null) {
            task.id == wanted || task.sourceMeta?.let { m -> sourceItems(m).any { it.number == wanted } } == true
        } else {
            text.contains(term)
        }
    }
}

private fun searchableText(task: WorkTask, folderName: String?): String {
    val parts = mutableListOf(task.title, "#${task.id}", task.workBranch, task.baseBranch, folderName, task.agentType)
    val meta = task.sourceMeta
    if (meta != null) {
        val repo = meta.string("owner_repo")
        parts += repo
        for (item in sourceItems(meta)) {
            parts += "$repo#${item.number}"
            parts += item.title
            parts += item.url
        }
    } else {
        parts += task.displayText
    }
    return parts.filterNotNull().filter { it.isNotEmpty() }.joinToString("\n").lowercase()
}

/** What the board is narrowed to. Kept per server profile (folder ids are a server's own). */
@Serializable
data class TaskBoardFilter(
    /** One project folder, or null for all. */
    val folderId: Int? = null,
    val time: TaskTimeRange = TaskTimeRange.ALL,
    val showCanceled: Boolean = false,
    val showArchived: Boolean = false,
) {
    companion object {
        val DEFAULT = TaskBoardFilter()
    }
}

/**
 * The project a to-do made from a conversation in [folderId] goes to (`useCreateTaskFromMessage`):
 * the folder itself when it is a project, its parent when it is one of its worktrees, else none
 * (a chat folder, an assistant's) — the editor then asks for one.
 */
fun projectFolderFor(folderId: Int?, folders: List<FolderDetail>): Int? {
    var folder = folders.firstOrNull { it.id == folderId } ?: return null
    folder.parentId?.let { parent -> folder = folders.firstOrNull { it.id == parent } ?: return null }
    return folder.id.takeIf { id -> projectFolders(folders).any { it.id == id } }
}

/** The folders a task can belong to: project roots only (never worktrees, chat or assistant folders). */
fun projectFolders(folders: List<FolderDetail>): List<FolderDetail> =
    folders.filter { it.parentId == null && !it.isChatFolder && !it.isPersonalFolder && (it.kind == null || it.kind == "regular") }

/**
 * The board's columns after every filter. A filter folder that no longer exists falls back to
 * all folders ([effectiveFolder]); [fixedFolderId] (a project's own tab) always applies.
 */
data class BoardView(
    val columns: Map<BoardColumn, List<WorkTask>>,
    /** The folder actually filtered on (null = all). */
    val effectiveFolder: Int?,
    /** Whether the to-do column can be reordered right now (one folder, no search, any time). */
    val reorderable: Boolean,
) {
    val attentionCount: Int get() = columns[BoardColumn.ATTENTION].orEmpty().count { it.needsAttention() }
}

fun buildBoardView(
    tasks: List<WorkTask>,
    filter: TaskBoardFilter,
    query: String,
    folderNames: Map<Int, String>,
    fixedFolderId: Int?,
    now: Instant,
): BoardView {
    val folder = fixedFolderId ?: filter.folderId?.takeIf { it in folderNames }
    val terms = searchTerms(query)
    val visible = tasks.filter { t ->
        (folder == null || t.folderId == folder) &&
            t.matchesTimeRange(filter.time, now) &&
            taskMatchesSearch(t, terms, folderNames[t.folderId])
    }
    return BoardView(
        columns = groupByColumn(visible, filter.showCanceled, filter.showArchived),
        effectiveFolder = folder,
        reorderable = folder != null && terms.isEmpty() && filter.time == TaskTimeRange.ALL,
    )
}

/** The count the 待办 segment shows: every task needing the user (optionally of one folder). */
fun attentionCount(tasks: List<WorkTask>, folderId: Int? = null): Int =
    tasks.count { (folderId == null || it.folderId == folderId) && it.needsAttention() }

/**
 * The column to open first: "needs you" when it has anything, else "in progress".
 */
fun defaultColumn(view: BoardView): BoardColumn =
    if (view.columns[BoardColumn.ATTENTION].orEmpty().isNotEmpty()) BoardColumn.ATTENTION else BoardColumn.IN_PROGRESS

/** The ids of [folderId]'s to-do column with [taskId] moved by [by] places, or null when it cannot move. */
fun reorderedTodoIds(todoColumn: List<WorkTask>, folderId: Int, taskId: Int, by: Int): List<Int>? {
    val ids = todoColumn.filter { it.folderId == folderId }.map { it.id }.toMutableList()
    val from = ids.indexOf(taskId)
    val to = from + by
    if (from < 0 || to !in ids.indices) return null
    ids.add(to, ids.removeAt(from))
    return ids
}

internal fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

internal fun JsonObject.int(key: String): Int? = (this[key] as? JsonPrimitive)?.intOrNull

/**
 * Whether [fresh] (the folder's tasks as just listed) still has [folderId]'s to-do column exactly
 * as [shown]: the same tasks, in the same order, each in the same status and round. A reorder is
 * sent only then — the server renumbers whatever ids it is given.
 */
fun sameTodoColumn(shown: List<WorkTask>, fresh: List<WorkTask>, folderId: Int): Boolean {
    val now = groupByColumn(fresh.filter { it.folderId == folderId }, showCanceled = true, showArchived = false)
        .getValue(BoardColumn.TODO)
    fun key(t: WorkTask) = Triple(t.id, t.status.wire, t.runSeq)
    return shown.filter { it.folderId == folderId }.map(::key) == now.map(::key)
}
