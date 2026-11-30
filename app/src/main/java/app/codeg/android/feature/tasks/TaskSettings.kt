package app.codeg.android.feature.tasks

import app.codeg.android.core.data.CapabilitySnapshot
import app.codeg.android.core.data.CapabilityState
import app.codeg.android.core.data.FeatureUnavailableException
import app.codeg.android.core.data.ServerCapabilities
import app.codeg.android.core.data.ServerConnection
import app.codeg.android.core.data.ServerFeature
import app.codeg.android.core.model.AcpAgentInfo
import app.codeg.android.core.model.AgentType
import app.codeg.android.core.network.CodegClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull

/** The global-defaults row's folder id (`GLOBAL_SETTINGS_FOLDER_ID`). */
const val GLOBAL_TASK_SETTINGS = 0

/** A `WorkTaskFolderSettings` key this app edits. Every other key of the row is carried over as read. */
enum class SettingKey(val wire: String) {
    DEFAULT_AGENT("default_agent_type"),
    AUTO_PROCESS("auto_process"),
    MAX_CONCURRENT("max_concurrent"),
    MERGE_STRATEGY("merge_strategy"),
    AUTO_MERGE("auto_merge"),
    DELETE_WORKTREE_DEFAULT("delete_worktree_default"),
    WORKTREE_ROOT("worktree_root"),
    PREFLIGHT_COMMAND("preflight_command"),
    INIT_COMMAND("init_command"),
    AUTO_COMPACT_PERCENT("auto_compact_percent"),
    COMPACT_COMMAND("compact_command"),
    STAGE_PROMPTS("stage_prompts"),
}

/** The launch stages a folder can add instructions to, `all` first (the engine's stage ids). */
val PROMPT_STAGES: List<String> = listOf("all", "work", "retry", "return", "merge")

/** Built-in values of a key absent from the row (the server's `Default`). */
private fun builtIn(key: SettingKey): JsonElement = when (key) {
    SettingKey.AUTO_PROCESS, SettingKey.AUTO_MERGE -> JsonPrimitive(false)
    SettingKey.MAX_CONCURRENT -> JsonPrimitive(2)
    SettingKey.MERGE_STRATEGY -> JsonPrimitive("squash")
    SettingKey.DELETE_WORKTREE_DEFAULT -> JsonPrimitive(true)
    SettingKey.AUTO_COMPACT_PERCENT -> JsonPrimitive(0)
    SettingKey.STAGE_PROMPTS -> JsonObject(emptyMap())
    else -> JsonNull
}

/**
 * A folder's (or the global) task settings as the sheet edits them (sync plan §3.6 "看板 P4：文件夹级
 * 任务设置"). The server replaces the whole row with a full struct, so the row is round-tripped as
 * raw JSON: a save re-reads it and replaces **only** the keys the user changed — a key the desktop
 * changed meanwhile (a new `preflight_command`), or one this build does not know, goes back as the
 * server has it now. A changed key that was changed elsewhere too stops the save instead.
 *
 * Folder scope only: [custom] says whether the folder keeps its own row ([ownOpened] non-null) or
 * follows the global defaults; switching to custom starts from the global row, as the desktop does.
 */
data class TaskSettingsDraft(
    val folderId: Int,
    val ownOpened: JsonObject?,
    val globalOpened: JsonObject,
    val custom: Boolean = folderId == GLOBAL_TASK_SETTINGS || ownOpened != null,
    val edits: Map<SettingKey, JsonElement> = emptyMap(),
    /** Per-stage instruction edits (null: the stage's text cleared) — each stage is its own key. */
    val stageEdits: Map<String, String?> = emptyMap(),
    /**
     * The project's own default agent, which a null `default_agent_type` falls back to (with this
     * row's mode and options); null for the global scope, where each project has its own.
     */
    val folderDefaultAgent: String? = null,
) {
    val isGlobal: Boolean get() = folderId == GLOBAL_TASK_SETTINGS

    /** What the form starts from: the folder's own row, else the global one. */
    val base: JsonObject get() = ownOpened ?: globalOpened

    fun value(key: SettingKey): JsonElement = edits[key] ?: base[key.wire] ?: builtIn(key)

    private fun stagesOf(row: JsonObject): Map<String, JsonElement> = (row[SettingKey.STAGE_PROMPTS.wire] as? JsonObject).orEmpty()

    fun string(key: SettingKey): String = (value(key) as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull.orEmpty()
    fun bool(key: SettingKey): Boolean = (value(key) as? JsonPrimitive)?.booleanOrNull ?: false
    fun int(key: SettingKey): Int = (value(key) as? JsonPrimitive)?.intOrNull ?: 0
    fun stagePrompt(stage: String): String =
        if (stage in stageEdits) stageEdits[stage].orEmpty()
        else (stagesOf(base)[stage] as? JsonPrimitive)?.contentOrNull.orEmpty()

    fun with(key: SettingKey, v: JsonElement) = copy(edits = edits + (key to v))
    fun withText(key: SettingKey, text: String) = with(key, text.trim().takeIf { it.isNotEmpty() }?.let(::JsonPrimitive) ?: JsonNull)
    fun withBool(key: SettingKey, v: Boolean) = with(key, JsonPrimitive(v))
    fun withInt(key: SettingKey, v: Int) = with(key, JsonPrimitive(v))
    fun withAgent(wire: String?) = with(SettingKey.DEFAULT_AGENT, wire?.let(::JsonPrimitive) ?: JsonNull)

    /** One stage's instructions; a blank one is dropped (the desktop does not store "" either). */
    fun withStagePrompt(stage: String, text: String): TaskSettingsDraft =
        copy(stageEdits = stageEdits + (stage to text.trim().takeIf { it.isNotEmpty() }))

    /** This draft's changes carried onto [fresh] (a reload): the same keys and stages, nothing else. */
    fun carriedOnto(fresh: TaskSettingsDraft): TaskSettingsDraft =
        fresh.copy(custom = custom, edits = edits, stageEdits = stageEdits)

    /**
     * Whether saving the agent picked here over [row] changes the agent tasks run with — a null
     * value falls back to [projectDefault] — and so drops the mode and options (model, effort…)
     * the row holds for the old one. Picking "the project's default" when that is the same agent
     * changes neither.
     */
    private fun resets(row: JsonObject, projectDefault: String?): Boolean {
        val picked = edits[SettingKey.DEFAULT_AGENT] ?: return false
        val before = (row[SettingKey.DEFAULT_AGENT.wire] as? JsonPrimitive)?.contentOrNull
        val after = (picked as? JsonPrimitive)?.contentOrNull
        if (before == after) return false
        val a = before ?: projectDefault
        val b = after ?: projectDefault
        return a == null || b == null || a != b
    }

    /** The agent tasks run with before and after saving this pick over [row] (a null value: [projectDefault]). */
    private fun effectiveAgents(row: JsonObject, projectDefault: String?): Pair<String?, String?> {
        val before = (row[SettingKey.DEFAULT_AGENT.wire] as? JsonPrimitive)?.contentOrNull ?: projectDefault
        val after = (edits[SettingKey.DEFAULT_AGENT] as? JsonPrimitive)?.contentOrNull ?: projectDefault
        return before to after
    }

    /** What the sheet says before the save: the agent change clears the mode and options. */
    val resetsAgentOptions: Boolean get() = resets(base, folderDefaultAgent)

    /** The row holds a mode or options that an agent change would drop. */
    val hasAgentOptions: Boolean
        get() = (base["mode_id"] as? JsonPrimitive)?.contentOrNull != null || (base["config_values"] as? JsonObject).orEmpty().isNotEmpty()

    /** The agent tuple an agent change clears, or keeps. */
    private fun agentOptions(row: JsonObject): List<JsonElement?> = listOf(row["mode_id"], row["config_values"], row["label_snapshot"])

    fun withCustom(v: Boolean) = copy(custom = v)

    /** What saving does, against the row(s) read right now. */
    sealed interface Save {
        /** Nothing changed: close. */
        data object Nothing : Save

        /** Drop the folder's own row: it follows the global defaults again. */
        data object FollowGlobal : Save

        /** `work_task_settings_set` with this whole row. */
        data class Set(val settings: JsonObject) : Save
    }

    /**
     * The save over [freshOwn] (the folder's own row now; for the global scope the global row)
     * and [freshGlobal]. Throws [TaskChangedElsewhereException] when the row the sheet opened on
     * changed under a key it changed, or the folder switched between its own row and the global
     * one elsewhere.
     */
    fun save(freshOwn: JsonObject?, freshGlobal: JsonObject, freshProjectDefault: String? = folderDefaultAgent): Save {
        if (!isGlobal && !custom) return if (ownOpened != null) Save.FollowGlobal else Save.Nothing
        if (!isGlobal && (ownOpened == null) != (freshOwn == null)) throw TaskChangedElsewhereException(setOf(TaskSnapshotField.EDITED_FIELDS))
        val freshBase = if (isGlobal) freshGlobal else freshOwn ?: freshGlobal
        val drifted = edits.keys.any { k -> (freshBase[k.wire] ?: builtIn(k)) != (base[k.wire] ?: builtIn(k)) } ||
            stageEdits.keys.any { stage -> stagesOf(freshBase)[stage] != stagesOf(base)[stage] }
        if (drifted) throw TaskChangedElsewhereException(setOf(TaskSnapshotField.EDITED_FIELDS))
        // An agent pick was confirmed on what it would clear, or keep: the project's default (which
        // decides whether it is the same agent) and the stored mode and options must still be those.
        if (SettingKey.DEFAULT_AGENT in edits) {
            val resetsNow = resets(freshBase, freshProjectDefault)
            // The agents themselves, not only whether they differ: the one replaced and the one
            // that runs after the save (a project default that went from Codex to Gemini under a
            // "project's default" pick still clears, but now for Gemini).
            val agentsNow = effectiveAgents(freshBase, freshProjectDefault)
            if (resetsNow != resetsAgentOptions || agentsNow != effectiveAgents(base, folderDefaultAgent) ||
                agentOptions(freshBase) != agentOptions(base)
            ) {
                throw TaskChangedElsewhereException(setOf(TaskSnapshotField.EDITED_FIELDS))
            }
        }
        // Nothing edited on a row that already exists: nothing to save. (A folder switched from the
        // global defaults to its own settings still saves — it gets its own copy of what applies.)
        if (edits.isEmpty() && stageEdits.isEmpty() && (isGlobal || ownOpened != null)) return Save.Nothing
        val row = LinkedHashMap(freshBase)
        for ((k, v) in edits) row[k.wire] = v
        if (stageEdits.isNotEmpty()) {
            // Only the stages edited here: another stage the desktop changed stays its.
            val stages = LinkedHashMap(stagesOf(freshBase))
            for ((stage, text) in stageEdits) if (text == null) stages.remove(stage) else stages[stage] = JsonPrimitive(text)
            row[SettingKey.STAGE_PROMPTS.wire] = JsonObject(stages)
        }
        if (resets(freshBase, freshProjectDefault)) {
            // Another agent runs: the mode and options were the old one's (the sheet said so).
            val wire = (edits[SettingKey.DEFAULT_AGENT] as? JsonPrimitive)?.contentOrNull
            row["mode_id"] = JsonNull
            row["config_values"] = JsonObject(emptyMap())
            row["label_snapshot"] = wire?.let { JsonObject(mapOf("agent_label" to JsonPrimitive(AgentType.fromWire(it).displayName))) } ?: JsonNull
        }
        // The free-text preflight is the only surface now; a legacy command id goes with an edit.
        if (SettingKey.PREFLIGHT_COMMAND in edits) row["preflight_command_id"] = JsonNull
        return Save.Set(JsonObject(row))
    }
}

/** The task settings sheet. */
data class TaskSettingsState(
    val folderId: Int,
    val draft: TaskSettingsDraft? = null,
    val loading: Boolean = true,
    val saving: Boolean = false,
    val error: Throwable? = null,
    val agents: List<AcpAgentInfo>? = null,
    /** Bumped when the draft is rebuilt (a reload), so typed fields re-seed. */
    val revision: Int = 0,
) {
    val conflict: Boolean get() = error is TaskChangedElsewhereException
}

/**
 * Opens, edits and saves one task-settings sheet. The draft lives here (a rotation keeps it, a
 * failed save keeps it); the save re-reads the rows and goes through the board's gate on the
 * connection the sheet was opened on.
 */
class TaskSettingsEditor(
    private val scope: CoroutineScope,
    private val capabilities: ServerCapabilities,
    private val clientFor: (ServerConnection) -> CodegClient,
    private val onSaved: () -> Unit = {},
) {
    private val _state = MutableStateFlow<TaskSettingsState?>(null)
    val state: StateFlow<TaskSettingsState?> = _state.asStateFlow()

    private var opened: CapabilitySnapshot? = null
    private var seq = 0L
    private var folderDefaultAgent: String? = null

    init {
        scope.launch {
            capabilities.current.collect { now -> if (opened != null && opened?.identity != now.identity) close() }
        }
    }

    /** [folderDefaultAgent]: the project's own default agent (see [TaskSettingsDraft.folderDefaultAgent]). */
    fun open(folderId: Int, folderDefaultAgent: String? = null) {
        val snap = capabilities.snapshot() ?: return
        this.folderDefaultAgent = if (folderId == GLOBAL_TASK_SETTINGS) null else folderDefaultAgent
        opened = snap
        seq += 1
        _state.value = TaskSettingsState(folderId)
        load(folderId, seq, rebuild = false)
        val id = seq
        scope.launch {
            val agents = runCatching { clientFor(snap.connection).acpListAgents() }.getOrNull() ?: return@launch
            update(id) { it.copy(agents = agents.filter { a -> a.enabled }) }
        }
    }

    private data class Rows(val own: JsonObject?, val global: JsonObject, val projectDefault: String?)

    /** The rows, and the project's own default agent (what a null `default_agent_type` runs). */
    private suspend fun read(client: CodegClient, folderId: Int): Rows {
        val global = client.workTaskSettingsGet(GLOBAL_TASK_SETTINGS)
        if (folderId == GLOBAL_TASK_SETTINGS) return Rows(global, global, null)
        val own = client.workTaskSettingsGetOwn(folderId)
        val projectDefault = client.listFolders().firstOrNull { it.id == folderId }?.defaultAgentType?.wire
        return Rows(own, global, projectDefault)
    }

    private fun load(folderId: Int, id: Long, rebuild: Boolean) {
        val snap = opened ?: return
        scope.launch {
            val result = try {
                Result.success(read(clientFor(snap.connection), folderId))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            }
            update(id) { s ->
                result.fold(
                    onSuccess = { rows ->
                        folderDefaultAgent = rows.projectDefault
                        val fresh = TaskSettingsDraft(folderId, if (folderId == GLOBAL_TASK_SETTINGS) null else rows.own, rows.global, folderDefaultAgent = rows.projectDefault)
                        // A reload carries the user's changes over — each key and each stage on its own.
                        val draft = s.draft?.takeIf { rebuild }?.carriedOnto(fresh) ?: fresh
                        s.copy(draft = draft, loading = false, saving = false, error = null, revision = s.revision + 1)
                    },
                    onFailure = { e -> s.copy(loading = false, saving = false, error = e) },
                )
            }
        }
    }

    private fun update(id: Long, transform: (TaskSettingsState) -> TaskSettingsState) {
        if (id != seq) return
        _state.value = _state.value?.let(transform)
    }

    /** Change the draft — refused while it saves or reloads. */
    fun edit(transform: (TaskSettingsDraft) -> TaskSettingsDraft): Boolean {
        val s = _state.value ?: return false
        val d = s.draft ?: return false
        if (s.saving || s.loading) return false
        _state.value = s.copy(draft = transform(d), error = s.error.takeIf { it is TaskChangedElsewhereException })
        return true
    }

    /** After "changed elsewhere": read the rows again and carry the changes over onto them. */
    fun reload() {
        val s = _state.value ?: return
        if (s.saving) return
        _state.value = s.copy(loading = true)
        load(s.folderId, seq, rebuild = true)
    }

    fun dismiss() {
        if (_state.value?.saving == true) return
        close()
    }

    private fun close() {
        seq += 1
        opened = null
        _state.value = null
    }

    fun save() {
        val s = _state.value ?: return
        val draft = s.draft ?: return
        if (s.saving || s.loading) return
        val first = opened ?: return
        val id = seq
        _state.value = s.copy(saving = true, error = null)
        scope.launch {
            try {
                // The session may have been renewed since the sheet opened (a reconnect); the
                // connection may not.
                val snap = capabilities.snapshot()?.takeIf { it.identity == first.identity } ?: throw app.codeg.android.core.data.ConnectionChangedException()
                val st = capabilities.state(ServerFeature.WORK_TASKS)
                if (st != CapabilityState.SUPPORTED) throw FeatureUnavailableException(ServerFeature.WORK_TASKS, st)
                val client = clientFor(snap.connection)
                val rows = read(client, draft.folderId)
                when (val plan = draft.save(if (draft.isGlobal) rows.global else rows.own, rows.global, rows.projectDefault)) {
                    TaskSettingsDraft.Save.Nothing -> Unit
                    TaskSettingsDraft.Save.FollowGlobal ->
                        capabilities.gatedWrite(ServerFeature.WORK_TASKS, snap) { client.workTaskSettingsDelete(draft.folderId) }
                    is TaskSettingsDraft.Save.Set ->
                        capabilities.gatedWrite(ServerFeature.WORK_TASKS, snap) { client.workTaskSettingsSet(draft.folderId, plan.settings) }
                }
                if (id == seq) close()
                onSaved()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                update(id) { it.copy(saving = false, error = e) }
            }
        }
    }
}

private fun JsonObject?.orEmpty(): Map<String, JsonElement> = this ?: emptyMap()
