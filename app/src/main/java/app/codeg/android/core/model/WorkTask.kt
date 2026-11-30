package app.codeg.android.core.model

import app.codeg.android.core.model.wire.InstantSerializer
import app.codeg.android.core.model.wire.Rfc3339
import app.codeg.android.core.model.wire.WireEnumSerializer
import app.codeg.android.core.model.wire.WireValue
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import java.time.Instant

/**
 * A work task's status (Rust `WorkTaskStatus`, snake_case on the wire). A value this build does
 * not know — a newer server's — is kept verbatim in [Unknown]: never coerced onto a known one,
 * which would file a new state under the wrong column and offer actions it does not allow.
 */
@Serializable(with = WorkTaskStatus.Serializer::class)
sealed interface WorkTaskStatus : WireValue {
    data object Todo : WorkTaskStatus { override val wire = "todo" }
    data object Queued : WorkTaskStatus { override val wire = "queued" }
    data object Preparing : WorkTaskStatus { override val wire = "preparing" }
    data object Running : WorkTaskStatus { override val wire = "running" }
    data object AwaitingInput : WorkTaskStatus { override val wire = "awaiting_input" }
    data object Review : WorkTaskStatus { override val wire = "review" }
    data object Merging : WorkTaskStatus { override val wire = "merging" }
    data object Done : WorkTaskStatus { override val wire = "done" }
    data object Failed : WorkTaskStatus { override val wire = "failed" }
    data object Canceled : WorkTaskStatus { override val wire = "canceled" }
    data class Unknown(override val wire: String) : WorkTaskStatus

    companion object {
        /** Every status this build knows, in board order. */
        val KNOWN: List<WorkTaskStatus> = listOf(Todo, Queued, Preparing, Running, AwaitingInput, Review, Merging, Failed, Done, Canceled)

        fun fromWire(raw: String): WorkTaskStatus = KNOWN.firstOrNull { it.wire == raw } ?: Unknown(raw)
    }

    object Serializer : WireEnumSerializer<WorkTaskStatus>("WorkTaskStatus", { WorkTaskStatus.fromWire(it) })
}

/**
 * One work task (Rust `WorkTaskInfo`, `models/work_task.rs`). Decoded with the default snake_case
 * response codec: every nested object of this response is snake_case too, and the opaque blocks
 * ([config], [preflight], [mergeQueued], [sourceMeta], [delivery]) are raw JSON, which the naming
 * strategy never touches — so [config] round-trips with every key as the server wrote it.
 *
 * Fields newer than the oldest supported server default to absent; [conversationSelection] is only
 * ever stamped by `work_task_get` (0.48+), and [latestProgress] / [compacting] / [backgroundWait]
 * only by `work_task_list`. PA-only fields (`personal_agent_dispatch_id`, `config.executor_name`)
 * are deliberately not read.
 */
@Serializable
data class WorkTask(
    val id: Int,
    val folderId: Int,
    val title: String = "",
    /** The opaque `WorkTaskConfig` snapshot — kept whole, written back with only edited keys replaced. */
    val config: JsonObject = JsonObject(emptyMap()),
    val status: WorkTaskStatus = WorkTaskStatus.Todo,
    val failureReason: String? = null,
    val lastError: String? = null,
    val runSeq: Int = 0,
    val sortOrder: Int = 0,
    val worktreeFolderId: Int? = null,
    val worktreeMissing: Boolean = false,
    /** The agent that runs (or ran) it, as the server resolved it; null when none is configured. */
    val agentType: String? = null,
    val conversationId: Int? = null,
    val connectionId: String? = null,
    val baseBranch: String? = null,
    val baseSha: String? = null,
    val workBranch: String? = null,
    val cleanupState: String? = null,
    val verdict: String? = null,
    val resultSummary: String? = null,
    val filesChanged: Int? = null,
    val additions: Int? = null,
    val deletions: Int? = null,
    val mergeCommit: String? = null,
    val completionKind: String? = null,
    val preflight: JsonObject? = null,
    /** The parked merge (`WorkTaskQueuedMerge`), raw — compared whole before a merge confirm. */
    val mergeQueued: JsonObject? = null,
    @Serializable(with = InstantSerializer::class) val archivedAt: Instant? = null,
    @Serializable(with = InstantSerializer::class) val scheduledAt: Instant? = null,
    @Serializable(with = InstantSerializer::class) val deferredAt: Instant? = null,
    val sourceKind: String? = null,
    val sourceKey: String? = null,
    val sourceMeta: JsonObject? = null,
    val delivery: JsonObject? = null,
    /** The agent's draft thread replies by item number (`BTreeMap<i64, String>`; keys are the
     *  numbers as strings). A forge-sourced task in review only. */
    val writebackDrafts: Map<String, String>? = null,
    val latestProgress: String? = null,
    val compacting: Boolean = false,
    val backgroundWait: WorkTaskBackgroundWait? = null,
    val conversationSelection: WorkTaskConversationSelection? = null,
    @Serializable(with = InstantSerializer::class) val createdAt: Instant? = null,
    @Serializable(with = InstantSerializer::class) val updatedAt: Instant? = null,
    @Serializable(with = InstantSerializer::class) val startedAt: Instant? = null,
    @Serializable(with = InstantSerializer::class) val settledAt: Instant? = null,
    @Serializable(with = InstantSerializer::class) val finishedAt: Instant? = null,
) {
    /** `config.display_text`: the description as the user wrote it. */
    val displayText: String get() = (config["display_text"] as? JsonPrimitive)?.contentOrNull.orEmpty()

    /** `config.base_branch`: the branch the task was asked to start from (not the recorded one). */
    val requestedBaseBranch: String? get() = (config["base_branch"] as? JsonPrimitive)?.contentOrNull

    /** `config.agent_type`: the task's own agent override; null = it inherits the folder's. */
    val configAgentType: String? get() = (config["agent_type"] as? JsonPrimitive)?.contentOrNull

    /** `config.prompt_blocks`, raw. */
    val promptBlocks: JsonArray? get() = config["prompt_blocks"] as? JsonArray

    /** When it joined its project's merge queue (`merge_queued.queued_at`). */
    val mergeQueuedAt: Instant? get() = mergeQueued?.let { (it["queued_at"] as? JsonPrimitive)?.contentOrNull }?.let(Rfc3339::parse)

    val agent: AgentType? get() = agentType?.let(AgentType::fromWire)
}

/** A run held open past its turn for background work (`WorkTaskBackgroundWait`). */
@Serializable
data class WorkTaskBackgroundWait(
    val since: String? = null,
    val tasks: List<String> = emptyList(),
)

/** The bound conversation's own selection (`WorkTaskConversationSelection`, 0.48+, `work_task_get` only). */
@Serializable
data class WorkTaskConversationSelection(
    val conversationId: Int,
    val folderId: Int? = null,
    val agentType: String? = null,
    /** Option values by option id — map keys are never renamed by the naming strategy. */
    val configValues: Map<String, String> = emptyMap(),
    val legacy: Boolean = false,
    val replacesConversation: Boolean = false,
)

/** One timeline entry (`WorkTaskEventInfo`). Unknown kinds are shown by their raw name. */
@Serializable
data class WorkTaskEvent(
    val id: Int,
    val taskId: Int = 0,
    val kind: String = "",
    val actor: String = "",
    val payload: JsonElement? = null,
    @Serializable(with = InstantSerializer::class) val createdAt: Instant? = null,
)

/** One changed file of a task's worktree vs its base (`WorkTaskChangedFile`). */
@Serializable
data class WorkTaskChangedFile(
    val file: String,
    val additions: Int = 0,
    val deletions: Int = 0,
)

/** A saved template (`WorkTaskTemplateInfo`); mobile only applies one. */
@Serializable
data class WorkTaskTemplate(
    val id: Int,
    val name: String = "",
    val title: String = "",
    val config: JsonObject = JsonObject(emptyMap()),
) {
    val displayText: String get() = (config["display_text"] as? JsonPrimitive)?.contentOrNull.orEmpty()
    val promptBlocks: JsonArray? get() = config["prompt_blocks"] as? JsonArray
}

/** A file the task's worktree holds uncommitted (`WorkTaskUncommittedFile`): `A`/`M`/`D`/`R`. */
@Serializable
data class WorkTaskUncommittedFile(
    val file: String,
    val status: String = "",
)

/** A `task://changed` payload (`WorkTaskChange`, unchanged since 0.44). */
sealed interface WorkTaskChange {
    data class Upsert(val id: Int) : WorkTaskChange
    data class Deleted(val id: Int) : WorkTaskChange
    data class Settings(val folderId: Int?) : WorkTaskChange
    data object Refresh : WorkTaskChange

    /** A kind this build does not know: treated as a refresh. */
    data class Other(val kind: String?) : WorkTaskChange

    companion object {
        fun parse(payload: JsonElement?): WorkTaskChange {
            val obj = payload as? JsonObject ?: return Other(null)
            val kind = (obj["kind"] as? JsonPrimitive)?.contentOrNull
            val id = (obj["id"] as? JsonPrimitive)?.intOrNull
            return when (kind) {
                "upsert" -> id?.let(::Upsert) ?: Other(kind)
                "deleted" -> id?.let(::Deleted) ?: Other(kind)
                "settings" -> Settings((obj["folder_id"] as? JsonPrimitive)?.intOrNull)
                "refresh" -> Refresh
                else -> Other(kind)
            }
        }
    }
}

// MARK: - Request bodies (camelCase at the top level; the draft is snake_case)

@Serializable
data class WorkTaskListBody(val folderId: Int? = null)

@Serializable
data class WorkTaskEventsBody(val taskId: Int, val limit: Int = 500)

@Serializable
data class WorkTaskDiffBody(val id: Int, val file: String? = null)

/** `WorkTaskDraft` — no `rename_all` on the server, so its keys are snake_case. */
@Serializable
data class WorkTaskDraftBody(
    @SerialName("folder_id") val folderId: Int,
    val title: String,
    val config: JsonObject,
)

@Serializable
data class WorkTaskCreateBody(val draft: WorkTaskDraftBody)

/**
 * `work_task_update`. The selection flags are 0.48+: null omits them (an older server would
 * ignore them anyway, but the encoder only ever writes them where they mean something).
 */
@Serializable
data class WorkTaskUpdateBody(
    val id: Int,
    val draft: WorkTaskDraftBody,
    val selectionUntouched: Boolean? = null,
    val selectionReset: Boolean? = null,
)

@Serializable
data class WorkTaskDeleteBody(val id: Int, val deleteWorktree: Boolean)

@Serializable
data class WorkTaskReorderBody(val folderId: Int, val orderedIds: List<Int>)

/** `work_task_cancel`. [expectRunSeq] is 0.50.0+ and omitted (null) below it. */
@Serializable
data class WorkTaskCancelBody(
    val id: Int,
    val reason: String? = null,
    val deleteWorktree: Boolean = false,
    val expectRunSeq: Int? = null,
)

/**
 * `work_task_schedule`'s body. Built by hand so a clear is an explicit `"scheduledAt": null`
 * (the request codec omits nulls) — the server reads absent the same way, but the intent is
 * spelled out on the wire.
 */
fun workTaskScheduleBody(id: Int, scheduledAt: String?): JsonObject = JsonObject(
    mapOf(
        "id" to JsonPrimitive(id),
        "scheduledAt" to (scheduledAt?.let(::JsonPrimitive) ?: kotlinx.serialization.json.JsonNull),
    ),
)

/**
 * `work_task_retry` / `work_task_requeue` (`RestartParams`). [continueSession] is requeue-only
 * and 0.50.1+: null omits it (an older server would ignore it and always start over).
 */
@Serializable
data class WorkTaskRestartBody(
    val id: Int,
    val note: String? = null,
    val blocks: List<JsonElement> = emptyList(),
    val allowDuplicateSource: Boolean = false,
    val continueSession: Boolean? = null,
)

/** `work_task_return` (a follow-up): `intent` is `revise` / `continue` / `question` / `verify`. */
@Serializable
data class WorkTaskReturnBody(
    val id: Int,
    val feedback: String,
    val intent: String,
    val blocks: List<JsonElement> = emptyList(),
)

/** `work_task_merge`. `deleteWorktree` is required; [message] null = the agent writes it;
 *  [expectRunSeq] is 0.50.0+ and omitted below it. */
@Serializable
data class WorkTaskMergeBody(
    val id: Int,
    val message: String? = null,
    val deleteWorktree: Boolean,
    val instructions: String? = null,
    val expectRunSeq: Int? = null,
)

/** `work_task_complete`: `deleteWorktree` is required. */
@Serializable
data class WorkTaskCompleteBody(val id: Int, val deleteWorktree: Boolean)

@Serializable
data class WorkTaskDeferBody(val id: Int, val deferred: Boolean)

@Serializable
data class WorkTaskArchiveBody(val id: Int, val archived: Boolean)

@Serializable
data class WorkTaskFolderBody(val folderId: Int)

/**
 * `work_task_set_writeback`: the thread comment's answer for the round shown ([runSeq], required
 * since 0.44 — a task reviewed again since refuses it). [drafts] by item number, as strings.
 */
@Serializable
data class WorkTaskSetWritebackBody(
    val id: Int,
    val runSeq: Int,
    val writeback: Boolean,
    val drafts: Map<String, String> = emptyMap(),
)

/**
 * `work_task_deliver_pr`. [prTitle] / [draft] only when the delivery opens a pull request;
 * [closes] only on the first delivery of a several-issues task; [commitMessage] only when the
 * worktree holds uncommitted files; [expectRunSeq] 0.50.0+.
 */
@Serializable
data class WorkTaskDeliverPrBody(
    val id: Int,
    val prTitle: String? = null,
    val draft: Boolean = false,
    val deleteWorktree: Boolean,
    val markDone: Boolean,
    val closes: List<Int>? = null,
    val commitMessage: String? = null,
    val expectRunSeq: Int? = null,
)

/** A project folder's forge repository (`ForgeRemote`), as `folder_forge_remote` derives it. */
@Serializable
data class ForgeRemote(
    val serverHost: String = "",
    val ownerRepo: String = "",
    val remoteUrl: String = "",
    val webOrigin: String? = null,
    val provider: String = "",
    val supported: Boolean = false,
)

/** `WorkTaskTemplateDraft` (no `rename_all`): saving under an existing name replaces that template. */
@Serializable
data class WorkTaskTemplateDraftBody(val name: String, val title: String, val config: JsonObject)

@Serializable
data class WorkTaskTemplateSaveBody(val draft: WorkTaskTemplateDraftBody)

// MARK: - Forge (create a to-do from an issue or pull request)

/** One label of a forge item (`ForgeLabel`). */
@Serializable
data class ForgeLabel(val name: String = "", val color: String? = null)

/** One row of a project's forge list (`ForgeIssueRow`): an issue, or a pull request with [isPr]. */
@Serializable
data class ForgeIssueRow(
    val number: Int,
    val title: String = "",
    /** Capped body from the list payload — the trigger snapshot's source. */
    val body: String? = null,
    val state: String = "",
    val draft: Boolean = false,
    val labels: List<ForgeLabel> = emptyList(),
    val author: String? = null,
    val updatedAt: String? = null,
    val htmlUrl: String = "",
    val isPr: Boolean = false,
    val comments: Int = 0,
)

/** One page of it (`ForgeIssueList`). */
@Serializable
data class ForgeIssueList(
    val rows: List<ForgeIssueRow> = emptyList(),
    val page: Int = 1,
    val perPage: Int = 0,
    val totalCount: Int? = null,
    val hasNext: Boolean = false,
    val incomplete: Boolean = false,
)

/** `forge_list_issues`'s `query` (`ListFilters`, camelCase). The repository is never the client's to name. */
@Serializable
data class ForgeListQuery(
    val tab: String,
    val state: String = "open",
    val assignedMe: Boolean = false,
    val labels: List<String> = emptyList(),
    val search: String? = null,
    val sort: String = "newest",
    val page: Int = 1,
    val perPage: Int = 30,
)

@Serializable
data class ForgeListBody(val folderId: Int, val query: ForgeListQuery)

/** The item's coordinates (`ForgeTaskSourceInput`, no `rename_all`): the server derives everything trusted. */
@Serializable
data class ForgeTaskSourceBody(
    val kind: String,
    val provider: String,
    @SerialName("server_host") val serverHost: String,
    @SerialName("owner_repo") val ownerRepo: String,
    val number: Int,
)

/** The list row's display snapshot (`ForgeSnapshot`). */
@Serializable
data class ForgeSnapshotBody(
    val title: String,
    val body: String? = null,
    val labels: List<String> = emptyList(),
    val author: String? = null,
)

/**
 * `ForgeTaskDraft` (snake_case). [writeback] is always sent: an absent answer is read as "silent".
 * [scenario] by name (`fix` / `plan_first` for an issue, `review_fix` / `review_only` for a pull
 * request); [agentType] null inherits the project's settings; [force] creates a second live task
 * for the same item after a duplicate answer.
 */
@Serializable
data class ForgeTaskDraftBody(
    @SerialName("folder_id") val folderId: Int,
    val source: ForgeTaskSourceBody,
    val snapshot: ForgeSnapshotBody,
    val scenario: String,
    val instruction: String? = null,
    val writeback: Boolean,
    @SerialName("agent_type") val agentType: String? = null,
    val force: Boolean = false,
)

@Serializable
data class ForgeCreateBody(val draft: ForgeTaskDraftBody)

/** `ForgeCreateResult` (tagged by `outcome`). */
sealed interface ForgeCreateResult {
    data class Created(val task: WorkTask) : ForgeCreateResult
    data class Duplicate(val existing: WorkTask) : ForgeCreateResult
    data class FolderMismatch(val folderRemote: ForgeRemote?) : ForgeCreateResult
}
