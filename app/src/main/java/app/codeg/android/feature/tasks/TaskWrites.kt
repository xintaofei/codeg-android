package app.codeg.android.feature.tasks

import app.codeg.android.core.data.CapabilitySnapshot
import app.codeg.android.core.data.CapabilityState
import app.codeg.android.core.data.ConnectionChangedException
import app.codeg.android.core.data.FeatureUnavailableException
import app.codeg.android.core.data.ServerCapabilities
import app.codeg.android.core.data.ServerConnection
import app.codeg.android.core.data.ServerFeature
import app.codeg.android.core.data.VersionStatus
import app.codeg.android.core.model.AcpAgentInfo
import app.codeg.android.core.model.WorkTask
import app.codeg.android.core.model.WorkTaskCancelBody
import app.codeg.android.core.model.WorkTaskCompleteBody
import app.codeg.android.core.model.WorkTaskDeliverPrBody
import app.codeg.android.core.model.WorkTaskUncommittedFile
import app.codeg.android.core.model.WorkTaskMergeBody
import app.codeg.android.core.model.WorkTaskRestartBody
import app.codeg.android.core.model.WorkTaskReturnBody
import app.codeg.android.core.model.WorkTaskStatus
import app.codeg.android.core.model.WorkTaskTemplate
import app.codeg.android.core.network.CodegClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.time.Instant

/** A board confirmation. Each was opened on one row as shown — what its confirm is checked against. */
sealed interface TaskDialog {
    val task: WorkTask
    val sending: Boolean

    data class Cancel(
        override val task: WorkTask,
        val reason: String = "",
        val deleteWorktree: Boolean = false,
        override val sending: Boolean = false,
    ) : TaskDialog

    data class Delete(
        override val task: WorkTask,
        val deleteWorktree: Boolean = false,
        override val sending: Boolean = false,
    ) : TaskDialog

    /** Plan a to-do's start; [at] null clears the plan. */
    data class Schedule(
        override val task: WorkTask,
        val at: Instant? = task.scheduledAt,
        override val sending: Boolean = false,
    ) : TaskDialog

    /**
     * Retry a failed task or requeue a canceled one, with an optional note for the next run.
     * [offerSession]: a requeue on 0.50.1+ of a task that has a session to continue — then
     * [continueSession] (the default) resumes it. [duplicate]: the guard refused because another
     * live task holds the same work item; the next confirm sends past it.
     */
    data class Restart(
        override val task: WorkTask,
        val kind: RestartKind,
        val offerSession: Boolean = false,
        val note: String = "",
        val continueSession: Boolean = true,
        val duplicate: DuplicateSource? = null,
        override val error: Throwable? = null,
        override val sending: Boolean = false,
    ) : TaskDialog, Typed

    /** Follow up on a reviewed task in its own session. */
    data class FollowUp(
        override val task: WorkTask,
        val intent: FollowUpIntent = FollowUpIntent.REVISE,
        val text: String = "",
        override val error: Throwable? = null,
        override val sending: Boolean = false,
    ) : TaskDialog, Typed

    /** Settle a run held open for background work (the desktop fires it directly; asked here). */
    data class StopWaiting(override val task: WorkTask, override val sending: Boolean = false) : TaskDialog

    /**
     * Merge a reviewed task. [deleteWorktree] is seeded from the folder's effective
     * `delete_worktree_default` once read ([seeded]) unless the user answered first.
     */
    data class Merge(
        override val task: WorkTask,
        val anotherMerging: Boolean = false,
        val autoMessage: Boolean = true,
        val message: String = task.title,
        val instructions: String = "",
        override val deleteWorktree: Boolean = false,
        override val worktreeAnswered: Boolean = false,
        override val seeded: Boolean = false,
        override val writeback: WritebackDraft? = WritebackDraft.of(task),
        override val error: Throwable? = null,
        override val sending: Boolean = false,
    ) : TaskDialog, Typed, SeedsWorktree, Accepts

    /** Accept a reviewed task that has nothing to merge. */
    data class Complete(
        override val task: WorkTask,
        override val deleteWorktree: Boolean = false,
        override val worktreeAnswered: Boolean = false,
        override val seeded: Boolean = false,
        override val writeback: WritebackDraft? = WritebackDraft.of(task),
        override val sending: Boolean = false,
    ) : TaskDialog, SeedsWorktree, Accepts

    /**
     * Deliver a reviewed task to a forge: open a pull request ([opensOne]), push back onto a
     * pull request's own branch, or into the one an earlier delivery opened. [leftovers] is what
     * the worktree holds uncommitted (read on open; committed first with [commitMessage]);
     * [closes] which issues a several-issues task's pull request closes; [remote] the project's
     * `origin` for an ordinary task's first delivery, which sends nothing until it is a forge.
     */
    data class DeliverPr(
        override val task: WorkTask,
        val title: String = task.title,
        val draft: Boolean = false,
        val markDone: Boolean = true,
        override val deleteWorktree: Boolean = false,
        override val worktreeAnswered: Boolean = false,
        override val seeded: Boolean = false,
        val leftovers: List<WorkTaskUncommittedFile>? = null,
        val commitMessage: String = task.title,
        val closes: Set<Int> = task.fixedCloses() ?: task.numberedSourceItems().mapNotNull { it.number }.toSet(),
        val remote: RemoteRead = if (task.deliversToFolderRemote()) RemoteRead.Loading else RemoteRead.NotNeeded,
        override val writeback: WritebackDraft? = WritebackDraft.of(task),
        override val error: Throwable? = null,
        override val sending: Boolean = false,
    ) : TaskDialog, Typed, SeedsWorktree, Accepts {
        val pushBack: Boolean get() = task.mustDeliverToPr()
        val intoOpen: Boolean get() = task.deliversIntoOpenPr()
        val opensOne: Boolean get() = !pushBack && !intoOpen
        val several: Boolean get() = task.sourceKind == "forge_issue" && task.numberedSourceItems().size > 1
        val closesEditable: Boolean get() = several && task.fixedCloses() == null && opensOne
        val commits: Boolean get() = !leftovers.isNullOrEmpty()
        val remoteBlocked: Boolean get() = task.deliversToFolderRemote() && (remote as? RemoteRead.Ready)?.remote?.supported != true
        val mergeRequests: Boolean get() = task.usesMergeRequests((remote as? RemoteRead.Ready)?.remote?.provider)
    }

    /** An acceptance: a forge-sourced task's thread comment is stored first, as the user left it. */
    sealed interface Accepts {
        val writeback: WritebackDraft?
    }

    /** Delete a settled task's worktree (and work branch). */
    data class RemoveWorktree(override val task: WorkTask, override val sending: Boolean = false) : TaskDialog

    /** A dialog holding typed text: a failure keeps it open, with the reason, instead of a toast. */
    sealed interface Typed {
        val error: Throwable?
    }

    /** A dialog whose "delete the worktree" box starts from the folder's default. */
    sealed interface SeedsWorktree {
        val deleteWorktree: Boolean
        val worktreeAnswered: Boolean
        val seeded: Boolean
    }
}

/** [this] with [sending] set (every dialog has one). */
internal fun TaskDialog.withSending(sending: Boolean): TaskDialog = when (this) {
    is TaskDialog.Cancel -> copy(sending = sending)
    is TaskDialog.Delete -> copy(sending = sending)
    is TaskDialog.Schedule -> copy(sending = sending)
    is TaskDialog.Restart -> copy(sending = sending, error = if (sending) null else error)
    is TaskDialog.FollowUp -> copy(sending = sending, error = if (sending) null else error)
    is TaskDialog.StopWaiting -> copy(sending = sending)
    is TaskDialog.Merge -> copy(sending = sending, error = if (sending) null else error)
    is TaskDialog.Complete -> copy(sending = sending)
    is TaskDialog.RemoveWorktree -> copy(sending = sending)
    is TaskDialog.DeliverPr -> copy(sending = sending, error = if (sending) null else error)
}

/** The action a dialog's confirm performs (what its snapshot is compared on). */
internal val TaskDialog.action: TaskAction
    get() = when (this) {
        is TaskDialog.Cancel -> TaskAction.CANCEL
        is TaskDialog.Delete -> TaskAction.DELETE
        is TaskDialog.Schedule -> TaskAction.SCHEDULE
        is TaskDialog.Restart -> if (kind == RestartKind.RETRY) TaskAction.RETRY else TaskAction.REQUEUE
        is TaskDialog.FollowUp -> TaskAction.FOLLOW_UP
        is TaskDialog.StopWaiting -> TaskAction.STOP_WAITING
        is TaskDialog.Merge -> TaskAction.MERGE
        is TaskDialog.Complete -> TaskAction.COMPLETE
        is TaskDialog.RemoveWorktree -> TaskAction.REMOVE_WORKTREE
        is TaskDialog.DeliverPr -> TaskAction.DELIVER_PR
    }

/** Whether the confirm button does anything now (a follow-up needs text unless it is a self-check, …). */
val TaskDialog.canConfirm: Boolean
    get() = !sending && when (this) {
        is TaskDialog.FollowUp -> intent.accepts(text)
        is TaskDialog.Merge -> seeded && (autoMessage || message.isNotBlank())
        is TaskDialog.Complete -> seeded
        is TaskDialog.DeliverPr -> seeded && !remoteBlocked && !(commits && commitMessage.isBlank())
        else -> true
    }

/** The new / edit to-do sheet. */
data class TaskEditorState(
    val draft: TaskDraft,
    val saving: Boolean = false,
    /** Why the last save did not happen (a [TaskChangedElsewhereException] keeps the draft for a rebase). */
    val error: Throwable? = null,
    val problem: DraftProblem? = null,
    /** Agents the selector offers (enabled ones), once read. */
    val agents: List<AcpAgentInfo>? = null,
    val templates: List<WorkTaskTemplate>? = null,
    val templatesLoading: Boolean = false,
    /** `conversation_selection.replaces_conversation` of the row as last read (unlocks the agent). */
    val replacesConversation: Boolean = false,
    /** Bumped when the draft's text changes other than by typing (a template), so the fields re-seed. */
    val revision: Int = 0,
    /** A template save or delete is out. */
    val templateBusy: Boolean = false,
    /** A template action waiting for the user's yes. */
    val templateConfirm: TemplateConfirm? = null,
    val templateError: Throwable? = null,
) {
    val conflict: Boolean get() = error is TaskChangedElsewhereException
}

/** A template action the editor asks about first. */
sealed interface TemplateConfirm {
    val template: WorkTaskTemplate

    /** Saving under [template]'s name replaces it. */
    data class Overwrite(override val template: WorkTaskTemplate) : TemplateConfirm

    data class Delete(override val template: WorkTaskTemplate) : TemplateConfirm
}

/** Something to tell the user once. */
sealed interface TaskNotice {
    /** The task moved since the dialog opened; nothing was sent. */
    data object ChangedElsewhere : TaskNotice

    /** The task is queued / preparing: its conversation may still change. */
    data object ConversationStarting : TaskNotice

    data object NoConversation : TaskNotice

    data class Failed(val error: Throwable) : TaskNotice

    /** The merge joined the project's queue: it starts once the current merge finishes. */
    data object MergeQueued : TaskNotice

    /** The delivery landed at [url] (a pull / merge request). */
    data class Delivered(val url: String, val pushBack: Boolean, val intoOpen: Boolean, val mergeRequests: Boolean) : TaskNotice
}

/** Where a write sends the user. */
sealed interface TaskNavigation {
    data class OpenConversation(val conversationId: Int, val taskId: Int) : TaskNavigation

    /** The task shown was deleted (by this client). */
    data class Deleted(val taskId: Int) : TaskNavigation

    data class Created(val taskId: Int, val title: String = "") : TaskNavigation
}

/**
 * The board's writes (create, edit, delete, reorder, schedule, start, cancel; retry, requeue,
 * follow-up, stop waiting, merge, unqueue, complete, defer, archive, worktree cleanup) and opening
 * a task's conversation, for one screen. Shared by the board and the detail view models.
 *
 * Every write:
 * - is bound to the server session it was opened on ([CapabilitySnapshot]): a confirmation closes
 *   on any new session, the editor on a change of connection; a request for an outdated session
 *   is never sent, and its late answer is dropped;
 * - reads the task again (`work_task_get`) right before sending and compares what the user saw
 *   ([TaskSnapshot], sync plan §3.6) — on a mismatch the dialog closes with
 *   [TaskNotice.ChangedElsewhere] and nothing is sent;
 * - goes through [ServerCapabilities.gatedWrite] on the board's feature, so it pauses while the
 *   server's version is not confirmed; cancel and merge add `expectRunSeq` from 0.50.0 only, a
 *   requeue `continueSession` from 0.50.1 only, edit the selection flags from 0.48 only;
 * - is not applied optimistically: the row stays, marked [pending], until the server's list says
 *   what happened.
 */
class TaskWrites(
    private val scope: CoroutineScope,
    private val capabilities: ServerCapabilities,
    private val clientFor: (ServerConnection) -> CodegClient,
    /** A write landed: the board should read its rows again. */
    private val onWritten: () -> Unit,
    /** Test hook: runs after the re-read compared clean, right before the request. */
    private val beforeSend: suspend (TaskAction) -> Unit = {},
    /** Milliseconds; the same clock the board stamps its list requests with. */
    private val clock: () -> Long = System::currentTimeMillis,
    /** The board's rows as last read (whether another task of a project is merging). */
    private val rows: () -> List<WorkTask> = { emptyList() },
) {
    /** One open dialog or editor: what it holds, the session it is bound to, and which one it is
     *  ([id] survives a rebind to a newer session of the same connection). */
    private class Bound<T : Any>(val value: T, val snapshot: CapabilitySnapshot, val id: Long = 0)

    private var editorSeq = 0L
    private var dialogSeq = 0L

    private val boundDialog = MutableStateFlow<Bound<TaskDialog>?>(null)
    private val _dialog = MutableStateFlow<TaskDialog?>(null)
    val dialog: StateFlow<TaskDialog?> = _dialog.asStateFlow()

    private val boundEditor = MutableStateFlow<Bound<TaskEditorState>?>(null)
    private val _editor = MutableStateFlow<TaskEditorState?>(null)
    val editor: StateFlow<TaskEditorState?> = _editor.asStateFlow()

    private val inFlight = MutableStateFlow<Set<Int>>(emptySet())
    /** Acknowledged writes waiting for a read issued after the ack: when ([Ack.at]) and in which session. */
    private val acked = MutableStateFlow<Map<Int, Ack>>(emptyMap())

    private data class Ack(val at: Long, val session: Long)
    private val _pending = MutableStateFlow<Set<Int>>(emptySet())

    /** Tasks with a write out, or acknowledged and not yet seen in a fresh list. */
    val pending: StateFlow<Set<Int>> = _pending.asStateFlow()

    private val _notices = MutableSharedFlow<TaskNotice>(extraBufferCapacity = 8, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val notices: SharedFlow<TaskNotice> = _notices.asSharedFlow()

    private val _navigation = MutableSharedFlow<TaskNavigation>(extraBufferCapacity = 4, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val navigation: SharedFlow<TaskNavigation> = _navigation.asSharedFlow()

    init {
        scope.launch {
            capabilities.current.collect { now ->
                boundDialog.value?.let { open ->
                    if (open.snapshot.capabilities.session != now.session || open.snapshot.identity != now.identity) closeDialog()
                }
                boundEditor.value?.let { open ->
                    when {
                        open.snapshot.identity != now.identity -> closeEditor()
                        // The same connection with its version confirmed again after a lapse (a
                        // `/health` failure, a reconnect): keep the draft, re-check its target on
                        // the new session and bind it there — or every save would fail for good.
                        open.snapshot.capabilities.session != now.session &&
                            now.status is VersionStatus.Known && !now.reconfirming -> rebindEditor(open.id)
                    }
                }
            }
        }
    }

    // region Sessions

    private fun isLive(snap: CapabilitySnapshot): Boolean =
        capabilities.isCurrent(snap) && capabilities.isCurrentSession(snap.capabilities.session)

    private fun ensureLive(snap: CapabilitySnapshot) {
        if (!isLive(snap)) throw ConnectionChangedException()
    }

    /** Writes are possible on the selected server now (known version, at least the board's minimum). */
    fun writable(): CapabilityState = capabilities.state(ServerFeature.WORK_TASKS)

    // endregion

    // region Pending marks

    private fun markInFlight(id: Int, on: Boolean) {
        inFlight.update { if (on) it + id else it - id }
        republishPending()
    }

    private fun markAcked(id: Int, snap: CapabilitySnapshot) {
        acked.update { it + (id to Ack(clock(), snap.capabilities.session)) }
        republishPending()
    }

    /**
     * A read of the rows came back for server session [session], issued at [issuedAt] (the
     * [clock]'s milliseconds): every write acknowledged at or before that is settled — its row
     * now shows what the server did. A mark from another session is dropped; those rows are gone.
     */
    fun onListUpdated(issuedAt: Long?, session: Long) {
        if (issuedAt == null) return
        acked.update { m -> m.filterValues { it.session == session && it.at > issuedAt } }
        republishPending()
    }

    /** The clock reads are stamped with (for a caller that reads the rows itself). */
    fun now(): Long = clock()

    private fun republishPending() {
        _pending.value = inFlight.value + acked.value.keys
    }

    // endregion

    // region Confirmations

    fun requestCancel(task: WorkTask) = openDialog(TaskDialog.Cancel(task))

    fun requestDelete(task: WorkTask) = openDialog(TaskDialog.Delete(task))

    fun requestSchedule(task: WorkTask) = openDialog(TaskDialog.Schedule(task))

    /** Retry (failed) or requeue (canceled); a requeue offers the session choice on 0.50.1+ only. */
    fun requestRestart(task: WorkTask, kind: RestartKind) =
        openDialog(TaskDialog.Restart(task, kind, offerSession = kind == RestartKind.REQUEUE && offersSessionChoice(task)))

    fun requestFollowUp(task: WorkTask) = openDialog(TaskDialog.FollowUp(task))

    fun requestStopWaiting(task: WorkTask) = openDialog(TaskDialog.StopWaiting(task))

    fun requestRemoveWorktree(task: WorkTask) = openDialog(TaskDialog.RemoveWorktree(task))

    fun requestMerge(task: WorkTask): Boolean {
        if (!openDialog(TaskDialog.Merge(task, anotherMerging = isAnotherTaskMerging(rows(), task)))) return false
        seedWorktreeDefault(task)
        return true
    }

    fun requestComplete(task: WorkTask): Boolean {
        if (!openDialog(TaskDialog.Complete(task))) return false
        seedWorktreeDefault(task)
        return true
    }

    /**
     * Deliver [task] to its forge. Reads what it needs on open: the folder's worktree default,
     * what the worktree holds uncommitted, and — for an ordinary task's first delivery — the
     * project's `origin`, fresh (a remembered one could name another repository than the push).
     */
    fun requestDeliver(task: WorkTask): Boolean {
        if (!openDialog(TaskDialog.DeliverPr(task))) return false
        seedWorktreeDefault(task)
        val open = boundDialog.value ?: return true
        val client = clientFor(open.snapshot.connection)
        if (!task.isWorktreeGone()) {
            scope.launch {
                val files = runCatching { client.workTaskUncommittedFiles(task.id) }.getOrNull() ?: return@launch
                updateIfOpen(open.id) { (it as? TaskDialog.DeliverPr)?.copy(leftovers = files) }
            }
        }
        if (task.deliversToFolderRemote()) {
            scope.launch {
                val read = try {
                    RemoteRead.Ready(client.folderForgeRemote(task.folderId))
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    RemoteRead.Failed
                }
                updateIfOpen(open.id) { (it as? TaskDialog.DeliverPr)?.copy(remote = read) }
            }
        }
        return true
    }

    /** Apply a late read to dialog [id] if it is still the one open (even while it sends: reads only). */
    private fun updateIfOpen(id: Long, transform: (TaskDialog) -> TaskDialog?) {
        val now = boundDialog.value?.takeIf { it.id == id } ?: return
        val next = transform(now.value) ?: return
        setDialog(now, next)
    }

    /**
     * Whether a requeue of [task] can continue its canceled session: it has one, and the server
     * takes `continueSession` (0.50.1; an older one ignores it and always starts over).
     */
    fun offersSessionChoice(task: WorkTask): Boolean =
        task.conversationId != null && capabilities.state(ServerFeature.WORK_TASK_CONTINUE_SESSION) == CapabilityState.SUPPORTED

    private fun openDialog(d: TaskDialog): Boolean {
        val snap = capabilities.snapshot() ?: return false
        dialogSeq += 1
        boundDialog.value = Bound(d, snap, dialogSeq)
        _dialog.value = d
        return true
    }

    /** Change the open dialog's fields (reason, checkbox, time) — not while it is sending. */
    fun editDialog(transform: (TaskDialog) -> TaskDialog) {
        val open = boundDialog.value ?: return
        if (open.value.sending) return
        setDialog(open, transform(open.value))
    }

    private fun setDialog(open: Bound<TaskDialog>, next: TaskDialog) {
        boundDialog.value = Bound(next, open.snapshot, open.id)
        _dialog.value = next
    }

    /**
     * Seed the open acceptance's "delete the worktree" box from the folder's effective default —
     * `true` when it cannot be read, as the desktop does. Lands only on the same dialog, and only
     * on a box the user has not answered yet (a default arriving late is still only a default).
     */
    private fun seedWorktreeDefault(task: WorkTask) {
        val open = boundDialog.value ?: return
        scope.launch {
            val settings = try {
                clientFor(open.snapshot.connection).workTaskSettingsEffective(task.folderId)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            val value = deleteWorktreeDefault(settings)
            val now = boundDialog.value?.takeIf { it.id == open.id } ?: return@launch
            val seeded = when (val d = now.value) {
                is TaskDialog.Merge -> d.copy(seeded = true, deleteWorktree = if (d.worktreeAnswered) d.deleteWorktree else value)
                is TaskDialog.Complete -> d.copy(seeded = true, deleteWorktree = if (d.worktreeAnswered) d.deleteWorktree else value)
                is TaskDialog.DeliverPr -> d.copy(seeded = true, deleteWorktree = if (d.worktreeAnswered) d.deleteWorktree else value)
                else -> return@launch
            }
            setDialog(now, seeded)
        }
    }

    fun dismissDialog() {
        if (boundDialog.value?.value?.sending == true) return
        closeDialog()
    }

    private fun closeDialog() {
        boundDialog.value = null
        _dialog.value = null
    }

    /** Confirm the open dialog. A second tap while it is sending does nothing. */
    fun confirmDialog() {
        val open = boundDialog.value ?: return
        val d = open.value
        if (!d.canConfirm) return
        val sending = d.withSending(true)
        setDialog(open, sending)
        scope.launch {
            var kept: TaskDialog? = null
            var queued = false
            var delivered: String? = null
            val ok = guarded(d.action, d.task, open.snapshot, onFailure = { e ->
                when {
                    // A run no longer held for background work: the stop already happened.
                    d is TaskDialog.StopWaiting && isNotWaitingForBackgroundWork(e) -> true
                    // The guard's refusal has a way through: say who holds the item, and let the
                    // next confirm send past it.
                    d is TaskDialog.Restart && duplicateActiveSource(e) != null -> {
                        kept = d.copy(duplicate = duplicateActiveSource(e), sending = false)
                        true
                    }
                    // Typed text is not thrown away with a toast: the reason shows beside it.
                    d is TaskDialog.Restart -> { kept = d.copy(error = e, sending = false); true }
                    d is TaskDialog.FollowUp -> { kept = d.copy(error = e, sending = false); true }
                    d is TaskDialog.Merge -> { kept = d.copy(error = e, sending = false); true }
                    d is TaskDialog.DeliverPr -> { kept = d.copy(error = e, sending = false); true }
                    else -> false
                }
            }) { client, fresh ->
                when (d) {
                    is TaskDialog.Cancel -> cancel(client, d, fresh)
                    is TaskDialog.Delete -> client.workTaskDelete(d.task.id, d.deleteWorktree && !d.task.isWorktreeGone())
                    is TaskDialog.Schedule -> client.workTaskSchedule(d.task.id, d.at?.toString())
                    is TaskDialog.Restart -> restart(client, d)
                    is TaskDialog.FollowUp -> client.workTaskReturn(WorkTaskReturnBody(d.task.id, d.text.trim(), d.intent.wire))
                    is TaskDialog.StopWaiting -> client.workTaskStopBackgroundWait(d.task.id)
                    is TaskDialog.Merge -> queued = merge(client, d, fresh)
                    is TaskDialog.Complete -> {
                        val body = WorkTaskCompleteBody(d.task.id, d.deleteWorktree && !fresh.isWorktreeGone())
                        storeWriteback(client, d, fresh)
                        client.workTaskComplete(body)
                    }
                    is TaskDialog.RemoveWorktree -> client.workTaskCleanup(d.task.id)
                    is TaskDialog.DeliverPr -> delivered = deliver(client, d, fresh)
                }
                Unit
            }
            // Closed whatever happened — a refusal is told as a notice and the row is read again —
            // unless the dialog keeps typed text, or a duplicate's override, for another try.
            val now = boundDialog.value
            if (now?.value === sending) {
                val keep = kept
                if (keep != null) setDialog(now, keep) else closeDialog()
            }
            if (ok && d is TaskDialog.Delete) _navigation.tryEmit(TaskNavigation.Deleted(d.task.id))
            if (ok && queued) _notices.tryEmit(TaskNotice.MergeQueued)
            if (ok && d is TaskDialog.DeliverPr && delivered != null) {
                _notices.tryEmit(TaskNotice.Delivered(delivered.orEmpty(), d.pushBack, d.intoOpen, d.mergeRequests))
            }
        }
    }

    /**
     * The round the dialog showed, for the routes that take it (cancel, merge, deliver): from
     * 0.50.0 the server refuses one run again since; below that only the client's comparison
     * guards it, and the field is not sent.
     */
    private fun expectRunSeq(shown: WorkTask): Int? = when (val s = capabilities.state(ServerFeature.WORK_TASK_EXPECT_RUN_SEQ)) {
        CapabilityState.SUPPORTED -> shown.runSeq
        CapabilityState.UNSUPPORTED -> null
        CapabilityState.UNKNOWN -> throw FeatureUnavailableException(ServerFeature.WORK_TASK_EXPECT_RUN_SEQ, s)
    }

    /** `work_task_cancel` of the round the dialog showed. */
    private suspend fun cancel(client: CodegClient, d: TaskDialog.Cancel, fresh: WorkTask) {
        client.workTaskCancel(
            WorkTaskCancelBody(
                id = d.task.id,
                reason = d.reason.trim().takeIf { it.isNotEmpty() },
                deleteWorktree = d.deleteWorktree && !fresh.isWorktreeGone(),
                expectRunSeq = expectRunSeq(d.task),
            ),
        )
    }

    /**
     * `work_task_retry` / `work_task_requeue`. A requeue's `continueSession` travels on 0.50.1+
     * only — the choice made, or `false` when there was no session to offer; never below it.
     */
    private suspend fun restart(client: CodegClient, d: TaskDialog.Restart) {
        val body = WorkTaskRestartBody(
            id = d.task.id,
            note = d.note.trim().takeIf { it.isNotEmpty() },
            allowDuplicateSource = d.duplicate != null,
        )
        when (d.kind) {
            RestartKind.RETRY -> client.workTaskRetry(body)
            RestartKind.REQUEUE -> {
                val cont = when (val s = capabilities.state(ServerFeature.WORK_TASK_CONTINUE_SESSION)) {
                    CapabilityState.SUPPORTED -> d.offerSession && d.continueSession
                    CapabilityState.UNSUPPORTED -> null
                    CapabilityState.UNKNOWN -> throw FeatureUnavailableException(ServerFeature.WORK_TASK_CONTINUE_SESSION, s)
                }
                client.workTaskRequeue(body.copy(continueSession = cont))
            }
        }
    }

    /** `work_task_merge` of the round shown, after the thread comment; whether it joined the queue. */
    private suspend fun merge(client: CodegClient, d: TaskDialog.Merge, fresh: WorkTask): Boolean {
        val body = WorkTaskMergeBody(
            id = d.task.id,
            message = if (d.autoMessage) null else d.message.trim(),
            deleteWorktree = d.deleteWorktree,
            instructions = d.instructions.trim().takeIf { it.isNotEmpty() },
            expectRunSeq = expectRunSeq(d.task),
        )
        storeWriteback(client, d, fresh)
        return client.workTaskMerge(body)
    }

    /**
     * Store a forge-sourced task's thread comment before accepting it (`work_task_set_writeback`
     * with the round shown): an acceptance is what posts it, and it reads the answer off the
     * task. A task with no source thread sends nothing (the server would refuse it). A failure
     * here stops the acceptance.
     */
    private suspend fun storeWriteback(client: CodegClient, d: TaskDialog.Accepts, fresh: WorkTask) {
        val draft = d.writeback ?: return
        client.workTaskSetWriteback(draft.body((d as TaskDialog).task, fresh))
    }

    /**
     * `work_task_deliver_pr` of the round shown, after the thread comment. A push into an existing
     * pull request names nothing (no title, no draft); the closing list travels only on the
     * delivery that fixes it; a commit message only when there is something to commit.
     */
    private suspend fun deliver(client: CodegClient, d: TaskDialog.DeliverPr, fresh: WorkTask): String {
        val picked = d.task.numberedSourceItems().mapNotNull { it.number }.filter { it in d.closes }
        val body = WorkTaskDeliverPrBody(
            id = d.task.id,
            prTitle = if (d.opensOne) d.title.trim().takeIf { it.isNotEmpty() } else null,
            draft = d.opensOne && d.draft,
            deleteWorktree = !fresh.isWorktreeGone() && d.markDone && d.deleteWorktree,
            markDone = d.markDone,
            closes = if (d.closesEditable) picked else null,
            commitMessage = if (d.commits) d.commitMessage.trim() else null,
            expectRunSeq = expectRunSeq(d.task),
        )
        storeWriteback(client, d, fresh)
        return client.workTaskDeliverPr(body)
    }

    // endregion

    // region Direct actions

    /** Start a to-do — after checking it is still the to-do shown. */
    fun start(task: WorkTask) {
        val snap = capabilities.snapshot() ?: return
        if (task.id in _pending.value) return
        scope.launch { guarded(TaskAction.START, task, snap) { client, _ -> client.workTaskStart(task.id) } }
    }

    /**
     * The one-tap actions — archive / unarchive, handle later / back, leave the merge queue,
     * retry a failed cleanup — each after checking the task is still the one shown.
     */
    fun act(task: WorkTask, action: TaskAction) {
        val send: suspend (CodegClient) -> Unit = when (action) {
            TaskAction.ARCHIVE -> { c -> c.workTaskArchive(task.id, true) }
            TaskAction.UNARCHIVE -> { c -> c.workTaskArchive(task.id, false) }
            TaskAction.DEFER -> { c -> c.workTaskDefer(task.id, true) }
            TaskAction.UNDEFER -> { c -> c.workTaskDefer(task.id, false) }
            TaskAction.UNQUEUE_MERGE -> { c -> c.workTaskMergeUnqueue(task.id) }
            TaskAction.RETRY_CLEANUP -> { c -> c.workTaskCleanup(task.id) }
            else -> return
        }
        val snap = capabilities.snapshot() ?: return
        if (task.id in _pending.value) return
        scope.launch { guarded(action, task, snap) { client, _ -> send(client) } }
    }

    /**
     * Move [task] one place up ([by] -1) or down (+1) among its folder's to-dos, sending the
     * whole order of [todoColumn] (the column as shown: one folder, no search, any time). Not
     * applied ahead: the rows keep their place, marked pending, until the server's order is read.
     */
    fun move(task: WorkTask, by: Int, todoColumn: List<WorkTask>) {
        val snap = capabilities.snapshot() ?: return
        val ids = reorderedTodoIds(todoColumn, task.folderId, task.id, by) ?: return
        if (ids.any { it in _pending.value }) return
        scope.launch {
            ids.forEach { markInFlight(it, true) }
            try {
                ensureLive(snap)
                gate(snap)
                val client = clientFor(snap.connection)
                // The server renumbers exactly the rows it is given — one that left the column
                // meanwhile too — so the column is read again and must still be the one shown.
                val fresh = client.workTaskList(task.folderId)
                ensureLive(snap)
                if (!sameTodoColumn(todoColumn.filter { it.folderId == task.folderId }, fresh, task.folderId)) {
                    throw TaskChangedElsewhereException(setOf(TaskSnapshotField.RUN_SEQ, TaskSnapshotField.STATUS))
                }
                beforeSend(TaskAction.EDIT)
                capabilities.gatedWrite(ServerFeature.WORK_TASKS, snap) { client.workTaskReorder(task.folderId, ids) }
                ids.forEach { markAcked(it, snap) }
                onWritten()
            } catch (e: CancellationException) {
                throw e
            } catch (e: TaskChangedElsewhereException) {
                if (isLive(snap)) {
                    _notices.tryEmit(TaskNotice.ChangedElsewhere)
                    onWritten()
                }
            } catch (e: Exception) {
                if (isLive(snap)) _notices.tryEmit(TaskNotice.Failed(e))
            } finally {
                ids.forEach { markInFlight(it, false) }
            }
        }
    }

    /**
     * Read the task again, compare what [action] was decided on, then [send] through the
     * board's gate. Returns whether it was sent and acknowledged.
     */
    private suspend fun guarded(
        action: TaskAction,
        shown: WorkTask,
        snap: CapabilitySnapshot,
        /** A failure the caller answers itself (true): no notice is shown for it. */
        onFailure: (Exception) -> Boolean = { false },
        send: suspend (CodegClient, WorkTask) -> Unit,
    ): Boolean {
        markInFlight(shown.id, true)
        try {
            ensureLive(snap)
            gate(snap)
            val client = clientFor(snap.connection)
            val fresh = client.workTaskGet(shown.id)
            ensureLive(snap)
            val changed = TaskSnapshot.of(shown, action).changedIn(fresh)
            if (changed.isNotEmpty()) throw TaskChangedElsewhereException(changed)
            beforeSend(action)
            capabilities.gatedWrite(ServerFeature.WORK_TASKS, snap) { send(client, fresh) }
            markAcked(shown.id, snap)
            onWritten()
            return true
        } catch (e: CancellationException) {
            throw e
        } catch (e: TaskChangedElsewhereException) {
            if (isLive(snap)) {
                _notices.tryEmit(TaskNotice.ChangedElsewhere)
                onWritten()
            }
        } catch (e: Exception) {
            // A late failure for a session that is gone is not this screen's to show.
            if (isLive(snap) || e is ConnectionChangedException) {
                if (!(isLive(snap) && onFailure(e))) _notices.tryEmit(TaskNotice.Failed(e))
                onWritten()
            }
        } finally {
            markInFlight(shown.id, false)
        }
        return false
    }

    /** Refuse before reading anything when the board cannot be written now. */
    private fun gate(snap: CapabilitySnapshot) {
        capabilities.ensureCurrent(snap)
        val s = capabilities.state(ServerFeature.WORK_TASKS)
        if (s != CapabilityState.SUPPORTED) throw FeatureUnavailableException(ServerFeature.WORK_TASKS, s)
    }

    // endregion

    // region Conversation

    /**
     * Open [task]'s conversation as it is bound NOW (desktop `use-open-task-conversation`): a
     * fresh `work_task_get`; a task still starting has none to open yet; from 0.48 the server's
     * `conversation_selection` names it (absent = none: deleted, or a run that will start a new
     * one); an older server only has `conversation_id`.
     */
    fun openConversation(task: WorkTask) {
        if (task.status == WorkTaskStatus.Queued || task.status == WorkTaskStatus.Preparing) {
            _notices.tryEmit(TaskNotice.ConversationStarting)
            return
        }
        val snap = capabilities.snapshot() ?: return
        scope.launch {
            try {
                val fresh = clientFor(snap.connection).workTaskGet(task.id)
                if (!isLive(snap)) return@launch
                if (fresh.status == WorkTaskStatus.Queued || fresh.status == WorkTaskStatus.Preparing) {
                    _notices.tryEmit(TaskNotice.ConversationStarting)
                    return@launch
                }
                val id = conversationToOpen(fresh, capabilities.current.value.atLeast(SELECTION_SINCE))
                if (id == null) _notices.tryEmit(TaskNotice.NoConversation)
                else _navigation.tryEmit(TaskNavigation.OpenConversation(id, task.id))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (isLive(snap)) _notices.tryEmit(TaskNotice.Failed(e))
            }
        }
    }

    // endregion

    // region Editor

    fun openNew(folderId: Int?) {
        val snap = capabilities.snapshot() ?: return
        bindEditor(TaskEditorState(TaskDraft.forNew(folderId)), snap)
        loadAgents()
    }

    /**
     * A new to-do from a chat message (desktop `TaskFromMessageHost`): the text as its description,
     * its first line as the title, in the conversation's project — resolved on a fresh folder list
     * (a worktree's conversation goes to its project), unless the user picked one meanwhile.
     */
    fun openFromMessage(text: String, conversationFolderId: Int?) {
        val snap = capabilities.snapshot() ?: return
        if (text.isBlank()) return
        val id = bindEditor(TaskEditorState(TaskDraft.fromMessage(text, null)), snap)
        loadAgents()
        scope.launch {
            val folders = runCatching { clientFor(snap.connection).listFolders() }.getOrNull() ?: return@launch
            val project = projectFolderFor(conversationFolderId, folders) ?: return@launch
            editEditor(id) { s ->
                if (s.saving || DraftField.FOLDER in s.draft.touched) s else s.copy(draft = s.draft.copy(folderId = project))
            }
        }
    }

    fun openEdit(task: WorkTask) {
        val snap = capabilities.snapshot() ?: return
        val id = bindEditor(TaskEditorState(TaskDraft.forEdit(task)), snap)
        loadAgents()
        // The row as the server has it now: whether its agent is unlocked (a legacy replacement).
        scope.launch {
            val fresh = runCatching { clientFor(snap.connection).workTaskGet(task.id) }.getOrNull() ?: return@launch
            editEditor(id) { it.copy(replacesConversation = fresh.conversationSelection?.replacesConversation == true) }
        }
    }

    private fun bindEditor(state: TaskEditorState, snap: CapabilitySnapshot): Long {
        editorSeq += 1
        boundEditor.value = Bound(state, snap, editorSeq)
        _editor.value = state
        return editorSeq
    }

    /** Change the open editor — only editor [id] when given (a late answer for a closed one is dropped). */
    private fun editEditor(id: Long? = null, transform: (TaskEditorState) -> TaskEditorState) {
        val open = boundEditor.value ?: return
        if (id != null && open.id != id) return
        val next = transform(open.value)
        boundEditor.value = Bound(next, open.snapshot, open.id)
        _editor.value = next
    }

    /**
     * Change the draft (typing, picking). Refused — false, nothing changes — while a save or a
     * reload is out: the fields are locked then, and what they show is always the draft a save sends.
     */
    fun updateDraft(transform: (TaskDraft) -> TaskDraft): Boolean {
        val open = boundEditor.value ?: return false
        if (open.value.saving) return false
        editEditor(open.id) { s -> s.copy(draft = transform(s.draft), problem = null) }
        return true
    }

    /**
     * Bind the open editor to the session now current (same connection), after checking its
     * target there: the task it edits must still exist. The draft itself is kept as typed.
     */
    private fun rebindEditor(id: Long) {
        val open = boundEditor.value?.takeIf { it.id == id } ?: return
        val snap = capabilities.snapshot() ?: return
        if (snap.identity != open.snapshot.identity) return
        val original = open.value.draft.original
        scope.launch {
            val problem: Throwable? = if (original == null) null else try {
                clientFor(snap.connection).workTaskGet(original.id)
                null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                e
            }
            val now = boundEditor.value?.takeIf { it.id == id } ?: return@launch
            if (!isLive(snap)) return@launch
            boundEditor.value = Bound(now.value.copy(error = problem ?: now.value.error.takeUnless { it is ConnectionChangedException }), snap, id)
            _editor.value = boundEditor.value?.value
        }
    }

    fun closeEditor() {
        boundEditor.value = null
        _editor.value = null
    }

    /** Close unless a save is out (it keeps the sheet until it answers). */
    fun dismissEditor() {
        if (boundEditor.value?.value?.saving == true) return
        closeEditor()
    }

    private fun loadAgents() {
        val open = boundEditor.value ?: return
        scope.launch {
            val agents = runCatching { clientFor(open.snapshot.connection).acpListAgents() }.getOrNull() ?: return@launch
            editEditor(open.id) { it.copy(agents = agents.filter { a -> a.enabled }) }
        }
    }

    fun loadTemplates() {
        val open = boundEditor.value ?: return
        if (open.value.templatesLoading) return
        editEditor { it.copy(templatesLoading = true) }
        scope.launch {
            val list = runCatching { clientFor(open.snapshot.connection).workTaskTemplateList() }
            editEditor(open.id) { s ->
                s.copy(templatesLoading = false, templates = list.getOrNull() ?: s.templates, error = list.exceptionOrNull() ?: s.error)
            }
        }
    }

    /**
     * Save the draft as a template, named by its title. The list is read again first: a template
     * of that name — someone else's, maybe made since — is replaced only after the user says so.
     */
    fun saveTemplate(overwrite: Boolean = false) {
        val open = boundEditor.value ?: return
        val s = open.value
        if (s.saving || s.templateBusy) return
        when (val p = s.draft.problem()) {
            DraftProblem.TITLE, DraftProblem.DESCRIPTION -> return editEditor(open.id) { it.copy(problem = p) }
            else -> Unit
        }
        val body = s.draft.templateBody()
        editEditor(open.id) { it.copy(templateBusy = true, templateConfirm = null, templateError = null) }
        scope.launch {
            try {
                gate(open.snapshot)
                ensureLive(open.snapshot)
                val client = clientFor(open.snapshot.connection)
                val existing = client.workTaskTemplateList()
                ensureLive(open.snapshot)
                val clash = existing.firstOrNull { it.name == body.name }
                if (clash != null && !overwrite) {
                    editEditor(open.id) { it.copy(templateBusy = false, templates = existing, templateConfirm = TemplateConfirm.Overwrite(clash)) }
                    return@launch
                }
                capabilities.gatedWrite(ServerFeature.WORK_TASKS, open.snapshot) { client.workTaskTemplateSave(body) }
                val list = runCatching { client.workTaskTemplateList() }.getOrNull()
                editEditor(open.id) { it.copy(templateBusy = false, templates = list ?: it.templates) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                editEditor(open.id) { it.copy(templateBusy = false, templateError = e) }
            }
        }
    }

    fun requestDeleteTemplate(template: WorkTaskTemplate) =
        editEditor(boundEditor.value?.id) { if (it.templateBusy) it else it.copy(templateConfirm = TemplateConfirm.Delete(template)) }

    fun dismissTemplateConfirm() = editEditor(boundEditor.value?.id) { if (it.templateBusy) it else it.copy(templateConfirm = null) }

    /** Answer yes to the open template question. */
    fun confirmTemplate() {
        val open = boundEditor.value ?: return
        when (val c = open.value.templateConfirm) {
            is TemplateConfirm.Overwrite -> saveTemplate(overwrite = true)
            is TemplateConfirm.Delete -> deleteTemplate(open.id, c.template)
            null -> Unit
        }
    }

    private fun deleteTemplate(id: Long, template: WorkTaskTemplate) {
        val open = boundEditor.value?.takeIf { it.id == id } ?: return
        if (open.value.templateBusy) return
        editEditor(id) { it.copy(templateBusy = true, templateConfirm = null, templateError = null) }
        scope.launch {
            try {
                gate(open.snapshot)
                val client = clientFor(open.snapshot.connection)
                capabilities.gatedWrite(ServerFeature.WORK_TASKS, open.snapshot) { client.workTaskTemplateDelete(template.id) }
                editEditor(id) { s -> s.copy(templateBusy = false, templates = s.templates?.filter { it.id != template.id }) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                editEditor(id) { it.copy(templateBusy = false, templateError = e) }
            }
        }
    }

    fun applyTemplate(template: WorkTaskTemplate) = editEditor(boundEditor.value?.id) { s ->
        if (s.saving) s else s.copy(draft = s.draft.withTemplate(template), problem = null, revision = s.revision + 1)
    }

    /**
     * Save the draft. A new task is created as typed; an edit is merged onto the row read right
     * now ([TaskDraft.updateBody]) — refused, keeping the draft, when a field it changes was
     * changed elsewhere or the task can no longer be edited.
     */
    fun saveEditor() {
        val open = boundEditor.value ?: return
        val state = open.value
        if (state.saving) return
        state.draft.problem()?.let { p -> return editEditor { it.copy(problem = p) } }
        editEditor { it.copy(saving = true, error = null, problem = null) }
        val snap = open.snapshot
        val id = open.id
        val draft = state.draft
        scope.launch {
            try {
                // The version first (a lapse is "not confirmed yet", and the editor is rebound
                // when it comes back), then the session this editor is bound to.
                gate(snap)
                ensureLive(snap)
                val client = clientFor(snap.connection)
                val original = draft.original
                // A destination picked from a list read earlier: it must still be a live project.
                if (original == null || DraftField.FOLDER in draft.touched) {
                    val live = projectFolders(client.listFolders()).map { it.id }
                    ensureLive(snap)
                    if (draft.folderId !in live) {
                        editEditor(id) { it.copy(saving = false, problem = DraftProblem.FOLDER_GONE) }
                        onWritten()
                        return@launch
                    }
                }
                if (original == null) {
                    val created = capabilities.gatedWrite(ServerFeature.WORK_TASKS, snap) { client.workTaskCreate(draft.createBody()) }
                    closeEditor()
                    onWritten()
                    _navigation.tryEmit(TaskNavigation.Created(created.id, created.title))
                    return@launch
                }
                val fresh = client.workTaskGet(original.id)
                ensureLive(snap)
                val flags = when (val s = capabilities.state(ServerFeature.WORK_TASK_SELECTION_UNTOUCHED)) {
                    CapabilityState.SUPPORTED -> true
                    CapabilityState.UNSUPPORTED -> false
                    CapabilityState.UNKNOWN -> throw FeatureUnavailableException(ServerFeature.WORK_TASK_SELECTION_UNTOUCHED, s)
                }
                val replaces = fresh.conversationSelection?.replacesConversation == true
                val body = draft.updateBody(fresh, selectionFlags = flags, selectionReplacesConversation = replaces)
                beforeSend(TaskAction.EDIT)
                capabilities.gatedWrite(ServerFeature.WORK_TASKS, snap) { client.workTaskUpdate(body) }
                closeEditor()
                markAcked(original.id, snap)
                onWritten()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                editEditor(id) { it.copy(saving = false, error = e) }
                if (e is TaskChangedElsewhereException) onWritten()
            }
        }
    }

    /**
     * After "changed elsewhere": re-read the task and carry this draft's changes over onto it,
     * so the next save applies them to what is there now — knowingly, since the user saw why.
     */
    fun rebaseEditor() {
        val open = boundEditor.value ?: return
        val original = open.value.draft.original ?: return
        if (open.value.saving) return
        editEditor(open.id) { it.copy(saving = true) }
        scope.launch {
            val fresh = runCatching { clientFor(open.snapshot.connection).workTaskGet(original.id) }
            editEditor(open.id) { s ->
                fresh.fold(
                    onSuccess = { row ->
                        val replaces = row.conversationSelection?.replacesConversation == true
                        s.copy(
                            saving = false,
                            error = null,
                            // Rebuilt from the row as it is now; only edits to fields still editable on it carry over.
                            draft = s.draft.rebasedOn(row, replaces),
                            replacesConversation = replaces,
                            revision = s.revision + 1,
                        )
                    },
                    onFailure = { e -> s.copy(saving = false, error = e) },
                )
            }
        }
    }

    // endregion

    companion object {
        /** `conversation_selection` exists from 0.48. */
        const val SELECTION_SINCE = "0.48.0"
    }
}

/**
 * Which conversation opening [fresh] leads to. From 0.48 ([selection] SUPPORTED) only the
 * server's `conversation_selection` counts — absent means there is none to open (it was deleted;
 * the next run starts a new one). Older, or not yet known: `conversation_id`, the only record.
 */
fun conversationToOpen(fresh: WorkTask, selection: CapabilityState): Int? =
    fresh.conversationSelection?.conversationId
        ?: if (selection == CapabilityState.SUPPORTED) null else fresh.conversationId
