package app.codeg.android.feature.tasks

import app.codeg.android.core.model.WorkTask
import app.codeg.android.core.model.WorkTaskStatus
import app.codeg.android.core.network.ApiError
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull

/*
 * The P3 requests' pure rules, ported from the desktop (`task-restart-guard.ts`,
 * `task-follow-up.ts`, `task-acceptance.ts`), so the dialogs and their tests share one source.
 */

/** Which restart a dialog asks for: a failed task's retry, or a canceled task's requeue. */
enum class RestartKind { RETRY, REQUEUE }

/**
 * What a follow-up means (`FollowUpIntent`, `models/work_task.rs`). The wire value picks the
 * wording the agent receives; only [VERIFY] is a complete instruction without any text.
 */
enum class FollowUpIntent(val wire: String, val allowsEmpty: Boolean) {
    REVISE("revise", false),
    CONTINUE("continue", false),
    QUESTION("question", false),
    VERIFY("verify", true),
    ;

    /** Whether [text] is enough to send with this intent (`canSubmitFollowUp`). */
    fun accepts(text: String): Boolean = text.isNotBlank() || allowsEmpty
}

/** The OTHER task that already holds this work item; both null when the detail was reworded. */
data class DuplicateSource(val id: Int?, val title: String?)

private const val DUPLICATE_MARKER = "duplicate_active_source:"

/** Greedy title (an issue title may itself hold `)`), anchored on the fixed suffix. No flags. */
private val DUPLICATE_PATTERN = Regex("""duplicate_active_source: task #(\d+) \(([\s\S]*)\) is already active""")

/**
 * The resurrection guard's refusal of a retry or requeue (`duplicate_active_source_error`): a
 * validation error with no code of its own, so it is matched on its marker. The marker is the
 * contract; a detail that no longer parses still offers the override, nameless.
 */
fun duplicateActiveSource(error: Throwable): DuplicateSource? {
    val e = error as? ApiError.Server ?: return null
    val text = listOfNotNull(e.detail, e.serverMessage).firstOrNull { it.contains(DUPLICATE_MARKER) } ?: return null
    val match = DUPLICATE_PATTERN.find(text) ?: return DuplicateSource(null, null)
    return DuplicateSource(match.groupValues[1].toIntOrNull(), match.groupValues[2].trim().ifEmpty { null })
}

private const val NOT_WAITING_MARKER = "this task is not waiting for background work"

/** The run is no longer held for background work (`engine.rs`): the stop already happened. */
fun isNotWaitingForBackgroundWork(error: Throwable): Boolean {
    val e = error as? ApiError.Server ?: return false
    return listOfNotNull(e.detail, e.serverMessage).any { it.contains(NOT_WAITING_MARKER) }
}

/** Another task of the same project is landing right now: a merge of [task] joins the queue. */
fun isAnotherTaskMerging(tasks: List<WorkTask>, task: WorkTask): Boolean =
    tasks.any { it.id != task.id && it.folderId == task.folderId && it.status == WorkTaskStatus.Merging }

/** `delete_worktree_default` of a folder's effective settings; `true` when absent (the server's default). */
fun deleteWorktreeDefault(settings: JsonObject?): Boolean =
    (settings?.get("delete_worktree_default") as? JsonPrimitive)?.booleanOrNull ?: true
