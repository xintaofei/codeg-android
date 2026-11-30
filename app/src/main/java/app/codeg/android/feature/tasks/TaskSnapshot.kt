package app.codeg.android.feature.tasks

import app.codeg.android.core.model.WorkTask

/**
 * The fields of a task an action was decided on (sync plan §3.6). The phone's row can be
 * minutes old and the desktop may have moved the task since; only `cancel`, `merge` and
 * `deliver_pr` carry a server-side round guard (`expectRunSeq`, 0.50.0+), so before every board
 * action the client reads the task again and compares what the user saw. A mismatch stops the
 * action — the dialog closes with "this to-do changed elsewhere" — and nothing is sent.
 */
enum class TaskSnapshotField {
    RUN_SEQ,
    STATUS,
    /** The whole parked merge: a same-round queue from the desktop must not be overwritten. */
    MERGE_QUEUED,
    WORKTREE_FOLDER_ID,
    WORKTREE_MISSING,
    CLEANUP_STATE,
    ARCHIVED,
    SCHEDULED_AT,
    CONVERSATION_ID,
    FOLDER_ID,
    /** Not a row field: a field the editor changed was changed elsewhere too (see `TaskDraft`). */
    EDITED_FIELDS,
}

/** What each action compares — the §3.6 table, plus the P2 actions it does not list. */
fun snapshotFieldsFor(action: TaskAction): Set<TaskSnapshotField> = when (action) {
    TaskAction.CANCEL, TaskAction.CANCEL_TASK -> RUN_AND_STATUS
    // The same round can change under an open acceptance or restart without its status moving:
    // the desktop queues it for merge (a follow-up or a delivery would clear that queue), or
    // archives it (a retry would revive it). Both are compared, besides the action still being
    // on offer for the row as it is now (`isStillOffered`).
    TaskAction.MERGE, TaskAction.UNQUEUE_MERGE, TaskAction.DELIVER_PR, TaskAction.FOLLOW_UP,
    TaskAction.COMPLETE, TaskAction.DEFER, TaskAction.UNDEFER ->
        RUN_AND_STATUS + TaskSnapshotField.MERGE_QUEUED + TaskSnapshotField.ARCHIVED
    TaskAction.RETRY, TaskAction.REQUEUE, TaskAction.ARCHIVE, TaskAction.UNARCHIVE -> RUN_AND_STATUS + TaskSnapshotField.ARCHIVED
    TaskAction.REMOVE_WORKTREE, TaskAction.RETRY_CLEANUP -> RUN_AND_STATUS + WORKTREE
    // A start of a to-do that was claimed, planned for later, or moved to another project meanwhile
    // (the desktop moves a pristine to-do without touching its status, round or worktree) is not
    // what was asked.
    TaskAction.START -> RUN_AND_STATUS + TaskSnapshotField.FOLDER_ID + TaskSnapshotField.SCHEDULED_AT
    // A plan over one set elsewhere since would replace it unseen; nor is it this project's any more once moved.
    TaskAction.SCHEDULE -> RUN_AND_STATUS + TaskSnapshotField.SCHEDULED_AT + TaskSnapshotField.FOLDER_ID
    // A delete cancels an active run first, and its "also delete the worktree" was asked about
    // the worktree shown — of the task in the project shown.
    TaskAction.DELETE -> RUN_AND_STATUS + WORKTREE + TaskSnapshotField.FOLDER_ID
    // An edit is merged field by field instead (`TaskDraft`); its run and status still gate it.
    TaskAction.EDIT -> RUN_AND_STATUS
    TaskAction.STOP_WAITING -> RUN_AND_STATUS
    TaskAction.RESPOND, TaskAction.VIEW_SESSION, TaskAction.OPEN_PR -> emptySet()
}

private val RUN_AND_STATUS = setOf(TaskSnapshotField.RUN_SEQ, TaskSnapshotField.STATUS)
private val WORKTREE = setOf(TaskSnapshotField.WORKTREE_FOLDER_ID, TaskSnapshotField.WORKTREE_MISSING, TaskSnapshotField.CLEANUP_STATE)

/** [field]'s value on [task], comparable by equality (raw JSON for the parked merge). */
fun TaskSnapshotField.of(task: WorkTask): Any? = when (this) {
    TaskSnapshotField.RUN_SEQ -> task.runSeq
    TaskSnapshotField.STATUS -> task.status.wire
    TaskSnapshotField.MERGE_QUEUED -> task.mergeQueued
    TaskSnapshotField.WORKTREE_FOLDER_ID -> task.worktreeFolderId
    TaskSnapshotField.WORKTREE_MISSING -> task.worktreeMissing
    TaskSnapshotField.CLEANUP_STATE -> task.cleanupState
    TaskSnapshotField.ARCHIVED -> task.archivedAt
    TaskSnapshotField.SCHEDULED_AT -> task.scheduledAt
    TaskSnapshotField.CONVERSATION_ID -> task.conversationId
    TaskSnapshotField.FOLDER_ID -> task.folderId
    TaskSnapshotField.EDITED_FIELDS -> null
}

/** The values of [fields] a dialog was opened on. */
data class TaskSnapshot(val taskId: Int, val values: Map<TaskSnapshotField, Any?>) {
    /** The fields whose value on [fresh] differs (empty: the action may go ahead). */
    fun changedIn(fresh: WorkTask): Set<TaskSnapshotField> {
        if (fresh.id != taskId) return values.keys
        return values.filter { (field, value) -> field.of(fresh) != value }.keys
    }

    fun matches(fresh: WorkTask): Boolean = changedIn(fresh).isEmpty()

    companion object {
        fun of(task: WorkTask, fields: Set<TaskSnapshotField>): TaskSnapshot =
            TaskSnapshot(task.id, fields.associateWith { it.of(task) })

        fun of(task: WorkTask, action: TaskAction): TaskSnapshot = of(task, snapshotFieldsFor(action))
    }
}

/** The action was stopped before sending: the task moved since the dialog opened. */
class TaskChangedElsewhereException(val fields: Set<TaskSnapshotField>) :
    IllegalStateException("The to-do changed elsewhere: $fields")

/**
 * Whether [action] is still on offer for [fresh] — the row as just re-read — by the same rules
 * the board decided it on. Stop-waiting is exempt (a re-read never carries `background_wait`;
 * the server answers for it), and a cancel counts whichever of its two labels the row shows.
 * A delivery is judged as if the project's `origin` were a forge: that is checked on its own.
 */
fun isStillOffered(action: TaskAction, fresh: WorkTask): Boolean {
    if (action == TaskAction.STOP_WAITING || action.isRead) return true
    val offered = taskActions(fresh, folderRemoteSupported = true).all
    return when (action) {
        TaskAction.CANCEL, TaskAction.CANCEL_TASK -> TaskAction.CANCEL in offered || TaskAction.CANCEL_TASK in offered
        // A remove-worktree / retry-cleanup / edit / delete is a menu or secondary entry the row may show either way.
        else -> action in offered
    }
}
