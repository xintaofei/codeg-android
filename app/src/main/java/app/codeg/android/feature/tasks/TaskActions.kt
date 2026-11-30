package app.codeg.android.feature.tasks

import app.codeg.android.core.model.WorkTask
import app.codeg.android.core.model.WorkTaskStatus

/**
 * Everything a task can offer. The names are shared with the iOS port (`TaskAction`) so the
 * two state-machine tables read case for case.
 */
enum class TaskAction {
    UNARCHIVE,
    START,
    EDIT,
    SCHEDULE,
    CANCEL,
    /** "Cancel task", spelled out beside "Respond". */
    CANCEL_TASK,
    /** Open the conversation to answer a permission, question or plan approval. */
    RESPOND,
    STOP_WAITING,
    VIEW_SESSION,
    UNQUEUE_MERGE,
    FOLLOW_UP,
    DEFER,
    UNDEFER,
    COMPLETE,
    DELIVER_PR,
    MERGE,
    RETRY,
    ARCHIVE,
    REQUEUE,
    OPEN_PR,
    RETRY_CLEANUP,
    REMOVE_WORKTREE,
    DELETE,
}

/** Opening the conversation or the pull request reads only: never paused with the writes. */
val TaskAction.isRead: Boolean
    get() = this == TaskAction.VIEW_SESSION || this == TaskAction.RESPOND || this == TaskAction.OPEN_PR

/** One task's actions: at most one [primary], the [secondaries] in order, then the "⋯" [menu]. */
data class TaskActionSet(
    val primary: TaskAction?,
    val secondaries: List<TaskAction>,
    val menu: List<TaskAction>,
) {
    val all: List<TaskAction> get() = listOfNotNull(primary) + secondaries + menu

    /** Only what this build implements, keeping the order (a filtered primary becomes none). */
    fun limitedTo(implemented: Set<TaskAction>): TaskActionSet = TaskActionSet(
        primary = primary?.takeIf { it in implemented },
        secondaries = secondaries.filter { it in implemented },
        menu = menu.filter { it in implemented },
    )
}

/** The actions this build wires up: every one (P1–P4). Kept as a filter for a port that lags. */
val IMPLEMENTED_TASK_ACTIONS: Set<TaskAction> = TaskAction.entries.toSet()

/**
 * The action set of [task] — the appendix E §E.4 table: the desktop's `buildTaskActions`
 * (card) plus its detail sheet, plus the server's own refusals (no delete while merging, archive
 * only of finished tasks, schedule only of to-dos, edit only of todo / failed / canceled).
 *
 * The session viewer is always last among the secondaries once a session exists, unless the
 * primary already opens it ("Respond"). A failed worktree cleanup adds "retry cleanup".
 *
 * Delivering to a pull request is a second way to accept a reviewed task that came from an issue,
 * or delivered once already — or, given [folderRemoteSupported] (the detail page reads the
 * project's `origin`), an ordinary one; a pull request's own task has it as its primary.
 */
fun taskActions(task: WorkTask, folderRemoteSupported: Boolean = false): TaskActionSet {
    val secondaries = ArrayList<TaskAction>()
    val menu = ArrayList<TaskAction>()
    var primary: TaskAction? = null
    var primaryOpensSession = false
    var deletable = true

    if (task.archivedAt != null) {
        primary = TaskAction.UNARCHIVE
    } else {
        when (task.status) {
            WorkTaskStatus.Todo -> {
                primary = TaskAction.START
                secondaries += TaskAction.EDIT
                secondaries += TaskAction.SCHEDULE
            }
            WorkTaskStatus.Queued, WorkTaskStatus.Preparing, WorkTaskStatus.Running -> primary = TaskAction.CANCEL
            WorkTaskStatus.AwaitingInput -> if (task.conversationId != null) {
                primary = TaskAction.RESPOND
                secondaries += TaskAction.CANCEL_TASK
                primaryOpensSession = true
            } else {
                primary = TaskAction.CANCEL
            }
            WorkTaskStatus.Review -> when {
                task.isMergeQueued() -> secondaries += TaskAction.UNQUEUE_MERGE
                task.isDeferred() -> {
                    primary = TaskAction.FOLLOW_UP
                    secondaries += TaskAction.UNDEFER
                }
                else -> {
                    primary = when {
                        task.hasNothingToMerge() -> TaskAction.COMPLETE
                        task.mustDeliverToPr() -> TaskAction.DELIVER_PR
                        else -> TaskAction.MERGE
                    }
                    if (!task.mustDeliverToPr() && task.canDeliverToPr(folderRemoteSupported)) secondaries += TaskAction.DELIVER_PR
                    if (task.canDefer()) secondaries += TaskAction.DEFER
                    secondaries += TaskAction.FOLLOW_UP
                }
            }
            WorkTaskStatus.Merging -> deletable = false
            WorkTaskStatus.Failed -> {
                primary = TaskAction.RETRY
                secondaries += TaskAction.EDIT
                if (task.isDeferred()) secondaries += TaskAction.UNDEFER else if (task.canDefer()) secondaries += TaskAction.DEFER
                secondaries += TaskAction.ARCHIVE
            }
            WorkTaskStatus.Done -> {
                primary = TaskAction.ARCHIVE
                if (task.pullRequestUrl() != null) secondaries += TaskAction.OPEN_PR
            }
            WorkTaskStatus.Canceled -> {
                primary = TaskAction.REQUEUE
                secondaries += TaskAction.ARCHIVE
                secondaries += TaskAction.EDIT
            }
            is WorkTaskStatus.Unknown -> Unit
        }
    }
    // A turn held open for its background work: the way out when it never finishes by itself.
    if (task.archivedAt == null && task.backgroundWait != null) secondaries += TaskAction.STOP_WAITING
    if (task.cleanupState == "failed") secondaries += TaskAction.RETRY_CLEANUP
    if (task.conversationId != null && !primaryOpensSession) secondaries += TaskAction.VIEW_SESSION
    if (task.archivedAt == null && task.canRemoveWorktree()) menu += TaskAction.REMOVE_WORKTREE
    if (deletable) menu += TaskAction.DELETE
    return TaskActionSet(primary, secondaries, menu)
}

/** What a card's swipes reveal (appendix E §E.2.2): [end] (swipe left) the primary, [start] (swipe right) archive or "handle later". */
data class SwipeActions(val start: TaskAction?, val end: TaskAction?)

/**
 * The swipe actions of [set]. Only revealed, never run by the swipe itself: the user taps the
 * button, and a destructive one still asks first. Archive or "handle later" goes right unless it
 * already is the primary.
 */
fun swipeActions(set: TaskActionSet): SwipeActions {
    val aside = listOf(TaskAction.ARCHIVE, TaskAction.DEFER).firstOrNull { it in set.secondaries }
    return SwipeActions(start = aside, end = set.primary)
}
