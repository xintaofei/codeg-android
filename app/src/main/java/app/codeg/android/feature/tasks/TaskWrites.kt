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
import app.codeg.android.core.model.WorkTaskSetWritebackBody
import app.codeg.android.core.model.WorkTaskUncommittedFile
import app.codeg.android.core.model.WorkTaskMergeBody
import app.codeg.android.core.model.WorkTaskRestartBody
import app.codeg.android.core.model.WorkTaskReturnBody
import app.codeg.android.core.model.WorkTaskStatus
import app.codeg.android.core.model.WorkTaskTemplate
import app.codeg.android.core.network.CodegClient
import kotlinx.serialization.json.JsonObject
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
        override val images: List<JsonObject> = emptyList(),
        override val preparing: Int = 0,
        override val imagesTrimmed: Boolean = false,
        override val error: Throwable? = null,
        override val sending: Boolean = false,
    ) : TaskDialog, Typed, HoldsImages

    /** Follow up on a reviewed task in its own session. */
    data class FollowUp(
        override val task: WorkTask,
        val intent: FollowUpIntent = FollowUpIntent.REVISE,
        val text: String = "",
        override val images: List<JsonObject> = emptyList(),
        override val preparing: Int = 0,
        override val imagesTrimmed: Boolean = false,
        override val error: Throwable? = null,
        override val sending: Boolean = false,
    ) : TaskDialog, Typed, HoldsImages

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
        override val error: Throwable? = null,
        override val sending: Boolean = false,
    ) : TaskDialog, Typed, SeedsWorktree, Accepts

    /**
     * Deliver a reviewed task to a forge: open a pull request ([opensOne]), push back onto a
     * pull request's own branch, or into the one an earlier delivery opened. [files] is what the
     * worktree holds uncommitted (read on open, read again at confirmation; committed first with
     * [commitMessage]) — the confirm waits for it;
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
        val files: FilesRead = if (task.isWorktreeGone()) FilesRead.NotNeeded else FilesRead.Loading,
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
        val leftovers: List<WorkTaskUncommittedFile>? get() = (files as? FilesRead.Ready)?.files
        val filesKnown: Boolean get() = files is FilesRead.Ready || files is FilesRead.NotNeeded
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

    /** A note that can carry images (`blocks` beside the text), prepared off the UI. */
    sealed interface HoldsImages {
        val images: List<JsonObject>
        /** Picked images still being prepared: the confirm waits. */
        val preparing: Int
        /** Some picked images were left out (unreadable, or over the caps). */
        val imagesTrimmed: Boolean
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
    is TaskDialog.Complete -> copy(sending = sending, error = if (sending) null else error)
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
        is TaskDialog.Restart -> preparing == 0
        is TaskDialog.FollowUp -> preparing == 0 && (images.isNotEmpty() || intent.accepts(text))
        is TaskDialog.Merge -> seeded && (autoMessage || message.isNotBlank())
        is TaskDialog.Complete -> seeded
        is TaskDialog.DeliverPr -> seeded && filesKnown && !remoteBlocked && !(commits && commitMessage.isBlank())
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
    /** Picked images still being prepared: Save and Save as template wait. */
    val preparingImages: Int = 0,
    /** Some picked images were left out (unreadable, or over the caps). */
    val imagesTrimmed: Boolean = false,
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

/**
 * A bulk confirmation (appendix E §E.5 "全部开始 / 全部归档"), opened on the column as shown:
 * [tasks] are the rows it would act on.
 */
sealed interface BulkConfirm {
    val tasks: List<WorkTask>
    val sending: Boolean

    /** Start every unplanned to-do of [folderId] (null: of every project) — `work_task_start_all`. */
    data class StartAll(val folderId: Int?, override val tasks: List<WorkTask>, override val sending: Boolean = false) : BulkConfirm

    /** Archive every finished to-do shown under Done (one `work_task_archive` each). */
    data class ArchiveAll(override val tasks: List<WorkTask>, override val sending: Boolean = false) : BulkConfirm
}

/** The to-dos "start all" claims: unplanned to-dos (the server's bulk claim leaves a planned one to its time). */
fun startAllTargets(todoColumn: List<WorkTask>): List<WorkTask> =
    todoColumn.filter { it.status == WorkTaskStatus.Todo && it.scheduledAt == null && it.archivedAt == null }

/** The rows "archive all" takes: finished ones not archived yet — never one put aside to come back to. */
fun archiveAllTargets(doneColumn: List<WorkTask>): List<WorkTask> =
    doneColumn.filter { (it.status == WorkTaskStatus.Done || it.status == WorkTaskStatus.Canceled) && it.archivedAt == null && !it.isDeferred() }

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

    /** "Start all" claimed [count] to-dos. */
    data class StartedAll(val count: Int) : TaskNotice

    /** "Archive all" archived [count]; [skipped] had changed since and were left as they are. */
    data class ArchivedAll(val count: Int, val skipped: Int) : TaskNotice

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

    private val boundBulk = MutableStateFlow<Bound<BulkConfirm>?>(null)
    private val _bulk = MutableStateFlow<BulkConfirm?>(null)
    val bulk: StateFlow<BulkConfirm?> = _bulk.asStateFlow()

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
                boundBulk.value?.let { open ->
                    if (open.snapshot.capabilities.session != now.session || open.snapshot.identity != now.identity) closeBulk()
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
        if (!task.isWorktreeGone()) readUncommitted(open.id, task, client)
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

    /** Read what the worktree holds uncommitted; a failure is said, with [retryUncommittedFiles]. */
    private fun readUncommitted(id: Long, task: WorkTask, client: CodegClient) {
        scope.launch {
            val read = try {
                FilesRead.Ready(client.workTaskUncommittedFiles(task.id))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                FilesRead.Failed(e)
            }
            updateIfOpen(id) { (it as? TaskDialog.DeliverPr)?.takeUnless { d -> d.sending }?.copy(files = read) }
        }
    }

    /** Read the open delivery's uncommitted files again after a failed read. */
    fun retryUncommittedFiles() {
        val open = boundDialog.value ?: return
        val d = open.value as? TaskDialog.DeliverPr ?: return
        if (d.sending || d.files !is FilesRead.Failed) return
        setDialog(open, d.copy(files = FilesRead.Loading))
        readUncommitted(open.id, d.task, clientFor(open.snapshot.connection))
    }

    /**
     * Prepare images picked for the open note (retry / requeue / follow-up) off the UI, so a
     * rotation does not lose them; the confirm waits until they are in. [requested] is how many
     * were picked; fewer coming back (unreadable, over the caps) is said.
     */
    fun attachDialogImages(requested: Int, prepare: suspend () -> List<JsonObject>) {
        val open = boundDialog.value ?: return
        if (open.value !is TaskDialog.HoldsImages || open.value.sending) return
        updateIfOpen(open.id) { withPreparing(it, +1) }
        scope.launch {
            val blocks = try {
                prepare()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                emptyList()
            }
            updateIfOpen(open.id) { d ->
                val held = (d as? TaskDialog.HoldsImages)?.images.orEmpty()
                val note = when (d) {
                    is TaskDialog.FollowUp -> d.text
                    is TaskDialog.Restart -> d.note
                    else -> ""
                }
                val fit = fitNewImages(held, blocks, otherBytes = note.toByteArray().size + 1024L)
                withPreparing(d, -1, images = fit, trimmed = blocks.size < requested || fit.size < held.size + blocks.size)
            }
        }
    }

    /** Drop the open note's image at [index]. */
    fun removeDialogImage(index: Int) = editDialog { d ->
        when (d) {
            is TaskDialog.Restart -> d.copy(images = d.images.filterIndexed { i, _ -> i != index })
            is TaskDialog.FollowUp -> d.copy(images = d.images.filterIndexed { i, _ -> i != index })
            else -> d
        }
    }

    private fun withPreparing(d: TaskDialog, by: Int, images: List<JsonObject>? = null, trimmed: Boolean? = null): TaskDialog? = when (d) {
        is TaskDialog.Restart -> d.copy(preparing = (d.preparing + by).coerceAtLeast(0), images = images ?: d.images, imagesTrimmed = trimmed ?: d.imagesTrimmed)
        is TaskDialog.FollowUp -> d.copy(preparing = (d.preparing + by).coerceAtLeast(0), images = images ?: d.images, imagesTrimmed = trimmed ?: d.imagesTrimmed)
        else -> null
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
            // The row re-read after this confirm saved the thread comment and its acceptance then
            // failed: the comment's new baseline, so a retry does not take its own save for another's.
            var savedComment: WorkTaskSetWritebackBody? = null
            val ok = guarded(d.action, d.task, open.snapshot, onFailure = { e ->
                val comment = (d as? TaskDialog.Accepts)?.writeback?.let { w -> savedComment?.let(w::savedAs) ?: w }
                when {
                    // The comment changed on the server since it was shown: show the server's,
                    // nothing was written — the next confirm sends what is on screen then.
                    e is WritebackChangedException && d is TaskDialog.Merge -> { kept = d.copy(writeback = e.updated, error = e, sending = false); true }
                    e is WritebackChangedException && d is TaskDialog.Complete -> { kept = d.copy(writeback = e.updated, error = e, sending = false); true }
                    e is WritebackChangedException && d is TaskDialog.DeliverPr -> { kept = d.copy(writeback = e.updated, error = e, sending = false); true }
                    // Where the delivery goes, or what it commits, is not what was shown: show it.
                    // This attempt's failed delivery moved the task to the next round: rebind the
                    // form to it, keep everything typed, and ask for a look (re-checked on confirm).
                    e is DeliveryRoundAdvancedException && d is TaskDialog.DeliverPr -> {
                        // The issues it closes were pinned before the push: shown as pinned.
                        kept = d.copy(task = e.task, closes = e.task.fixedCloses() ?: d.closes, writeback = comment, error = e, sending = false)
                        true
                    }
                    e is DeliveryChangedException && d is TaskDialog.DeliverPr -> {
                        kept = d.copy(
                            task = e.task ?: d.task,
                            // An update of the pull request the desktop opened closes what that one
                            // fixed — possibly none — not what this dialog had ticked.
                            closes = e.task?.let { t -> t.fixedCloses() ?: t.numberedSourceItems().mapNotNull { it.number }.toSet() } ?: d.closes,
                            files = e.leftovers?.let { FilesRead.Ready(it) } ?: d.files,
                            remote = e.remote ?: d.remote,
                            error = e,
                            sending = false,
                        )
                        true
                    }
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
                    d is TaskDialog.Merge -> { kept = d.copy(writeback = comment, error = e, sending = false); true }
                    d is TaskDialog.Complete -> { kept = d.copy(writeback = comment, error = e, sending = false); true }
                    d is TaskDialog.DeliverPr -> { kept = d.copy(writeback = comment, error = e, sending = false); true }
                    else -> false
                }
            }) { client, fresh ->
                when (d) {
                    is TaskDialog.Cancel -> cancel(client, d, fresh)
                    is TaskDialog.Delete -> client.workTaskDelete(d.task.id, d.deleteWorktree && !d.task.isWorktreeGone())
                    is TaskDialog.Schedule -> client.workTaskSchedule(d.task.id, d.at?.toString())
                    is TaskDialog.Restart -> restart(client, d)
                    is TaskDialog.FollowUp -> {
                        val body = WorkTaskReturnBody(d.task.id, d.text.trim(), d.intent.wire, d.images)
                        ensureRequestFits(requestBytes(WorkTaskReturnBody.serializer(), body))
                        client.workTaskReturn(body)
                    }
                    is TaskDialog.StopWaiting -> client.workTaskStopBackgroundWait(d.task.id)
                    is TaskDialog.Merge -> queued = merge(client, d, fresh) { savedComment = it }
                    is TaskDialog.Complete -> {
                        val body = WorkTaskCompleteBody(d.task.id, d.deleteWorktree && !fresh.isWorktreeGone())
                        accept(client, d, fresh, { savedComment = it }) { client.workTaskComplete(body) }
                    }
                    is TaskDialog.RemoveWorktree -> client.workTaskCleanup(d.task.id)
                    is TaskDialog.DeliverPr -> delivered = deliver(client, d, fresh) { savedComment = it }
                }
                Unit
            }
            // Closed whatever happened — a refusal is told as a notice and the row is read again —
            // unless the dialog keeps typed text, or a duplicate's override, for another try.
            // Reconciled by the dialog's id, not its instance: a late read may have replaced it.
            val now = boundDialog.value
            if (now != null && now.id == open.id) {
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
            blocks = d.images,
            allowDuplicateSource = d.duplicate != null,
        )
        ensureRequestFits(requestBytes(WorkTaskRestartBody.serializer(), body.copy(continueSession = true)))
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
    private suspend fun merge(client: CodegClient, d: TaskDialog.Merge, fresh: WorkTask, onSaved: (WorkTaskSetWritebackBody) -> Unit): Boolean {
        val body = WorkTaskMergeBody(
            id = d.task.id,
            message = if (d.autoMessage) null else d.message.trim(),
            deleteWorktree = d.deleteWorktree,
            instructions = d.instructions.trim().takeIf { it.isNotEmpty() },
            expectRunSeq = expectRunSeq(d.task),
        )
        return accept(client, d, fresh, onSaved) { client.workTaskMerge(body) }
    }

    /**
     * Run [acceptance] after storing a forge-sourced task's thread comment
     * (`work_task_set_writeback` with the round shown): an acceptance is what posts it, and it
     * reads the answer off the task. A task with no source thread sends no comment (the server
     * would refuse it); a comment that failed to save, or that changed on the server since it
     * was shown ([WritebackChangedException]), stops the acceptance. When the comment saved and
     * the acceptance may still fail, what this attempt stored is handed to [onSaved] — the
     * comment's baseline for a retry (a later difference on the server is someone else's).
     */
    private suspend fun <T> accept(
        client: CodegClient,
        d: TaskDialog.Accepts,
        fresh: WorkTask,
        onSaved: (WorkTaskSetWritebackBody) -> Unit,
        acceptance: suspend () -> T,
    ): T {
        val draft = d.writeback ?: return acceptance()
        val task = (d as TaskDialog).task
        val body = draft.body(task, fresh)
        client.workTaskSetWriteback(body)
        onSaved(body)
        return acceptance()
    }

    /**
     * `work_task_deliver_pr` of the round shown, after the thread comment. Neither the project's
     * `origin` nor the worktree's leftovers move the round, so both are read again first and must
     * still be what the dialog shows ([DeliveryChangedException] otherwise — nothing is written).
     * A push into an existing pull request names nothing (no title, no draft); the closing list
     * travels only on the delivery that fixes it; a commit message only when there is something
     * to commit.
     */
    private suspend fun deliver(client: CodegClient, d: TaskDialog.DeliverPr, fresh: WorkTask, onSaved: (WorkTaskSetWritebackBody) -> Unit): String {
        // Opening a pull request, or pushing into the one recorded since: show which, ask again.
        if (deliveryMode(fresh) != deliveryMode(d.task)) throw DeliveryChangedException(null, null, task = fresh)
        val nowFiles = if (fresh.isWorktreeGone()) emptyList() else client.workTaskUncommittedFiles(d.task.id)
        val filesMoved = !sameFiles(nowFiles, d.leftovers.orEmpty())
        val shownRemote = (d.remote as? RemoteRead.Ready)?.remote
        val nowRemote = if (d.task.deliversToFolderRemote()) client.folderForgeRemote(d.task.folderId) else null
        val remoteMoved = d.task.deliversToFolderRemote() && !sameDestination(nowRemote, shownRemote)
        if (filesMoved || remoteMoved) {
            throw DeliveryChangedException(nowFiles.takeIf { filesMoved }, RemoteRead.Ready(nowRemote).takeIf { remoteMoved })
        }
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
        return accept(client, d, fresh, onSaved) {
            try {
                client.workTaskDeliverPr(body)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // From 0.50.1 a delivery starts a round; a rejected push brings the task back to
                // review in that new round. That advance is this attempt's own: the form is rebound
                // to it (inputs kept) for another look, not closed as changed elsewhere.
                // Only when that advance is provably this attempt's: anything else (the task sent
                // back and run again — commits nobody here reviewed) closes as changed elsewhere.
                val after = runCatching { client.workTaskGet(d.task.id) }.getOrNull() ?: throw e
                if (after.runSeq == d.task.runSeq) throw e
                val events = runCatching { client.workTaskEvents(d.task.id, EVENTS_FOR_PROOF) }.getOrNull()
                    ?.takeIf { it.size < EVENTS_FOR_PROOF }
                    ?: throw TaskChangedElsewhereException(setOf(TaskSnapshotField.RUN_SEQ))
                when (val outcome = deliveryOutcome(d.task, after, events)) {
                    // The push landed and only the answer was lost: delivered, never offered again.
                    is DeliveryOutcome.Delivered -> outcome.prUrl ?: after.recordedPullRequest().orEmpty()
                    DeliveryOutcome.Bounced -> throw DeliveryRoundAdvancedException(after, e)
                    DeliveryOutcome.Unproven -> throw TaskChangedElsewhereException(setOf(TaskSnapshotField.RUN_SEQ))
                }
            }
        }
    }

    // endregion

    // region Bulk

    /** Ask to start the to-dos of [todoColumn] (the column as shown, unfiltered) in [folderId] (null: every project). */
    fun requestStartAll(folderId: Int?, todoColumn: List<WorkTask>) {
        val targets = startAllTargets(todoColumn)
        if (targets.isEmpty()) return
        openBulk(BulkConfirm.StartAll(folderId, targets))
    }

    /** Ask to archive the finished to-dos of [doneColumn] (as shown). */
    fun requestArchiveAll(doneColumn: List<WorkTask>) {
        val targets = archiveAllTargets(doneColumn)
        if (targets.isEmpty()) return
        openBulk(BulkConfirm.ArchiveAll(targets))
    }

    private fun openBulk(b: BulkConfirm) {
        val snap = capabilities.snapshot() ?: return
        boundBulk.value = Bound(b, snap)
        _bulk.value = b
    }

    fun dismissBulk() {
        if (boundBulk.value?.value?.sending == true) return
        closeBulk()
    }

    private fun closeBulk() {
        boundBulk.value = null
        _bulk.value = null
    }

    fun confirmBulk() {
        val open = boundBulk.value ?: return
        if (open.value.sending) return
        val b = open.value
        val sending = when (b) {
            is BulkConfirm.StartAll -> b.copy(sending = true)
            is BulkConfirm.ArchiveAll -> b.copy(sending = true)
        }
        boundBulk.value = Bound(sending, open.snapshot)
        _bulk.value = sending
        scope.launch {
            val snap = open.snapshot
            b.tasks.forEach { markInFlight(it.id, true) }
            try {
                ensureLive(snap)
                gate(snap)
                val client = clientFor(snap.connection)
                when (b) {
                    is BulkConfirm.StartAll -> startAll(client, snap, b)
                    is BulkConfirm.ArchiveAll -> archiveAll(client, snap, b)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: TaskChangedElsewhereException) {
                if (isLive(snap)) _notices.tryEmit(TaskNotice.ChangedElsewhere)
            } catch (e: Exception) {
                if (isLive(snap) || e is ConnectionChangedException) _notices.tryEmit(TaskNotice.Failed(e))
            } finally {
                b.tasks.forEach { markInFlight(it.id, false) }
                if (boundBulk.value?.value === sending) closeBulk()
                onWritten()
            }
        }
    }

    /**
     * `work_task_start_all` claims every unplanned to-do of the scope the server finds, so the
     * scope is listed again first and must still hold exactly the to-dos shown — one added on the
     * desktop since would start unseen.
     */
    private suspend fun startAll(client: CodegClient, snap: CapabilitySnapshot, b: BulkConfirm.StartAll) {
        val fresh = client.workTaskList(b.folderId)
        ensureLive(snap)
        val now = startAllTargets(fresh.filter { b.folderId == null || it.folderId == b.folderId })
        // The project too: a to-do moved to another one meanwhile is not the one shown (a global
        // start would start it there).
        fun key(t: WorkTask) = listOf(t.id, t.folderId, t.status.wire, t.runSeq)
        if (now.map(::key).toSet() != b.tasks.map(::key).toSet()) {
            throw TaskChangedElsewhereException(setOf(TaskSnapshotField.RUN_SEQ, TaskSnapshotField.STATUS))
        }
        beforeSend(TaskAction.START)
        val count = capabilities.gatedWrite(ServerFeature.WORK_TASKS, snap) { client.workTaskStartAll(b.folderId) }
        b.tasks.forEach { markAcked(it.id, snap) }
        _notices.tryEmit(TaskNotice.StartedAll(count))
    }

    /**
     * One archive per row, each only while the row is still the one shown (re-read and compared
     * like a single archive); a row that changed is left alone and counted.
     */
    private suspend fun archiveAll(client: CodegClient, snap: CapabilitySnapshot, b: BulkConfirm.ArchiveAll) {
        var archived = 0
        var skipped = 0
        for (t in b.tasks) {
            val fresh = runCatching { client.workTaskGet(t.id) }.getOrNull()
            ensureLive(snap)
            if (fresh == null || TaskSnapshot.of(t, TaskAction.ARCHIVE).changedIn(fresh).isNotEmpty() || !isStillOffered(TaskAction.ARCHIVE, fresh)) {
                skipped += 1
                continue
            }
            val ok = runCatching { capabilities.gatedWrite(ServerFeature.WORK_TASKS, snap) { client.workTaskArchive(t.id, true) } }
            if (ok.isSuccess) {
                archived += 1
                markAcked(t.id, snap)
            } else {
                ok.exceptionOrNull()?.let { if (it is CancellationException) throw it }
                skipped += 1
            }
        }
        _notices.tryEmit(TaskNotice.ArchivedAll(archived, skipped))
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
            if (!isStillOffered(action, fresh)) throw TaskChangedElsewhereException(setOf(TaskSnapshotField.STATUS))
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

    /**
     * Prepare images picked for the description off the UI (a rotation does not lose them): the
     * sheet's Save waits while any are out. [requested] is how many were picked; fewer coming back
     * (unreadable, over the caps) is said.
     */
    fun attachEditorImages(requested: Int, prepare: suspend () -> List<JsonObject>) {
        val open = boundEditor.value ?: return
        if (open.value.saving) return
        editEditor(open.id) { it.copy(preparingImages = it.preparingImages + 1, imagesTrimmed = false) }
        scope.launch {
            val blocks = try {
                prepare()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                emptyList()
            }
            editEditor(open.id) { s ->
                // A reload may have found the description locked meanwhile: the images then wait,
                // shown, with the ones already waiting — never into a list that is not saved.
                if (!s.draft.descriptionEditable) {
                    return@editEditor s.copy(
                        draft = if (blocks.isEmpty()) s.draft else s.draft.copy(pendingImages = (s.draft.pendingImages + blocks).distinct()),
                        preparingImages = (s.preparingImages - 1).coerceAtLeast(0),
                        imagesTrimmed = blocks.size < requested,
                        problem = s.problem.takeUnless { it == DraftProblem.IMAGES_PREPARING },
                    )
                }
                // The to-do's saved images (and a template's) stay whatever their size; only the
                // pictures picked here are capped — and remembered as such.
                val fit = fitNewImages(s.draft.images, blocks, s.draft.pickedImages, s.draft.requestBytesWithoutImages)
                s.copy(
                    draft = if (blocks.isEmpty()) s.draft else s.draft.withPicked(fit),
                    preparingImages = (s.preparingImages - 1).coerceAtLeast(0),
                    imagesTrimmed = blocks.size < requested || fit.size < s.draft.images.size + blocks.size,
                    problem = s.problem.takeUnless { it == DraftProblem.IMAGES_PREPARING },
                )
            }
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
        if (s.preparingImages > 0) return editEditor(open.id) { it.copy(problem = DraftProblem.IMAGES_PREPARING) }
        when (val p = s.draft.problem()) {
            DraftProblem.TITLE, DraftProblem.DESCRIPTION, DraftProblem.IMAGES_TO_REVIEW, DraftProblem.IMAGES_PENDING ->
                return editEditor(open.id) { it.copy(problem = p) }
            else -> Unit
        }
        val body = s.draft.templateBody()
        // The same guard as every write carrying inline content: refused here, not by a 413.
        try {
            ensureRequestFits(requestBytes(app.codeg.android.core.model.WorkTaskTemplateSaveBody.serializer(), app.codeg.android.core.model.WorkTaskTemplateSaveBody(body)))
        } catch (e: RequestTooLargeException) {
            return editEditor(open.id) { it.copy(templateError = e) }
        }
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
        if (state.preparingImages > 0) return editEditor { it.copy(problem = DraftProblem.IMAGES_PREPARING) }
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
                    if (dropPicksOverLimit(id, draft) { d -> encodedSize(d.createBody()) }) return@launch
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
                // The request as it will go: pictures picked here that no longer fit beside the
                // saved ones (a reload can bring more) are taken out and said — nothing is sent.
                if (dropPicksOverLimit(id, draft) { d -> encodedSize(d.updateBody(fresh, flags, replaces)) }) return@launch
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

    /** The request's real size on the wire: its UTF-8 bytes. */
    private fun encodedSize(body: app.codeg.android.core.model.WorkTaskDraftBody): Long =
        requestBytes(app.codeg.android.core.model.WorkTaskCreateBody.serializer(), app.codeg.android.core.model.WorkTaskCreateBody(body))

    private fun encodedSize(body: app.codeg.android.core.model.WorkTaskUpdateBody): Long =
        requestBytes(app.codeg.android.core.model.WorkTaskUpdateBody.serializer(), body)

    /**
     * When the request [size] says is over the server's hard body limit (no margin: that is for
     * admitting picks): drop the pictures picked on this device (last first) until it fits, keep the editor open on that draft with the omission notice, and
     * say so (true) — the user saves again knowingly. Saved images are never dropped.
     */
    private fun dropPicksOverLimit(id: Long, draft: TaskDraft, size: (TaskDraft) -> Long): Boolean {
        val (fit, dropped) = draft.withPicksFitting(size = size)
        // Still too big without any of them (a large template, long pasted text): nothing is sent,
        // nothing is taken out — the whole draft stays, with the reason.
        ensureRequestFits(size(fit))
        if (!dropped) return false
        editEditor(id) { it.copy(saving = false, draft = fit, imagesTrimmed = true, revision = it.revision + 1) }
        return true
    }

    /**
     * After "changed elsewhere": re-read the task and carry this draft's changes over onto it,
     * so the next save applies them to what is there now — knowingly, since the user saw why.
     */
    fun rebaseEditor() {
        val open = boundEditor.value ?: return
        val original = open.value.draft.original ?: return
        // Picked images still being prepared would land after the rebuild: wait for them.
        if (open.value.saving || open.value.preparingImages > 0) return
        editEditor(open.id) { it.copy(saving = true) }
        scope.launch {
            val fresh = runCatching { clientFor(open.snapshot.connection).workTaskGet(original.id) }
            editEditor(open.id) { s ->
                fresh.fold(
                    onSuccess = { row ->
                        val replaces = row.conversationSelection?.replacesConversation == true
                        // Rebuilt from the row as it is now; only edits to fields still editable on it
                        // carry over. Images saved elsewhere meanwhile travel too: pictures picked here
                        // that no longer fit beside them come out, with the omission notice.
                        val (rebased, dropped) = s.draft.rebasedOn(row, replaces).withPicksFitting { it.estimatedRequestBytes }
                        s.copy(
                            saving = false,
                            error = null,
                            draft = rebased,
                            imagesTrimmed = s.imagesTrimmed || dropped,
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
        /** How many timeline entries are read to prove a round came from this client's delivery. */
        const val EVENTS_FOR_PROOF = 5000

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
