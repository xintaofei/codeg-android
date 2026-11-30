package app.codeg.android.core.model

import app.codeg.android.core.network.CodegJson
import app.codeg.android.feature.tasks.BoardColumn
import app.codeg.android.feature.tasks.TaskAction
import app.codeg.android.feature.tasks.WorkTaskFixtures
import app.codeg.android.feature.tasks.column
import app.codeg.android.feature.tasks.taskActions
import app.codeg.android.feature.tasks.timelineDetail
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

/**
 * The board's wire (appendix E §E.7.1 items 1, 2, 4): both task shapes decode with the default
 * snake_case codec (every nested object is snake_case too), an unknown status is kept raw,
 * `config` survives byte for byte, the change frames parse, and the request encoders put the
 * version-gated fields only where they belong.
 */
class WorkTaskJsonTest {

    @Test
    fun `task_v046 - an older server's row decodes, newer fields absent`() {
        val t = WorkTaskFixtures.v046
        assertEquals(7, t.id)
        assertEquals(3, t.folderId)
        assertEquals(WorkTaskStatus.Todo, t.status)
        assertEquals("codex", t.agentType)
        assertNull(t.backgroundWait)
        assertNull(t.conversationSelection)
        assertNull(t.mergeQueued)
        assertNull(t.completionKind)
        assertEquals("Retry the upload", t.displayText)
        assertEquals(Instant.parse("2026-11-01T08:00:00.500Z"), t.updatedAt)
    }

    @Test
    fun `task_v0501_full - every field, nested snake_case objects included`() {
        val t = WorkTaskFixtures.full
        assertEquals(WorkTaskStatus.Running, t.status)
        assertEquals(3, t.runSeq)
        assertEquals(17, t.worktreeFolderId)
        assertEquals("merged", t.completionKind)
        assertEquals(listOf("pnpm dev (port 3000)"), t.backgroundWait?.tasks)
        assertEquals("Running unit tests", t.latestProgress)
        assertEquals(Instant.parse("2026-11-29T03:00:00Z"), t.mergeQueuedAt)
        assertEquals("forge_issue", t.sourceKind)
        val sel = t.conversationSelection!!
        assertEquals(881, sel.conversationId)
        assertEquals(17, sel.folderId)
        assertFalse(sel.replacesConversation)
        // Map keys are never renamed by the naming strategy.
        assertEquals(mapOf("model" to "opus", "reasoning_effort" to "high"), sel.configValues)
        assertEquals("main", t.requestedBaseBranch)
        assertEquals("claude_code", t.configAgentType)
    }

    @Test
    fun `config round-trips byte for byte, unknown keys and snake_case values kept`() {
        val t = WorkTaskFixtures.full
        val out = CodegJson.request.encodeToString(JsonObject.serializer(), t.config)
        assertEquals(WorkTaskFixtures.CONFIG_V0501, out)
        assertEquals(JsonPrimitive("high"), t.config["config_values"]!!.jsonObject["reasoning_effort"])
    }

    @Test
    fun `task_unknown_status - kept raw, filed under Done, only the session and delete offered`() {
        val t = WorkTaskFixtures.decode(WorkTaskFixtures.TASK_UNKNOWN_STATUS)
        assertEquals(WorkTaskStatus.Unknown("paused"), t.status)
        assertEquals("paused", t.status.wire)
        assertEquals(BoardColumn.DONE, t.column())
        val actions = taskActions(t)
        assertNull(actions.primary)
        assertEquals(listOf(TaskAction.VIEW_SESSION), actions.secondaries)
        assertEquals(listOf(TaskAction.DELETE), actions.menu)
        // And it encodes back to the same string.
        assertEquals("\"paused\"", CodegJson.request.encodeToString(WorkTaskStatus.serializer(), t.status))
    }

    @Test
    fun `events_mixed - every known kind and an unknown one decode`() {
        val kinds = listOf(
            "created", "status_changed", "config_effective", "init_command", "agent_progress", "agent_verdict",
            "merge_attempt", "merge_queued", "deliver_attempt", "delivered_pr", "merge_conflict", "preflight_result",
            "cleanup_failed", "resume_fallback", "context_compact", "background_wait", "background_wait_end",
            "user_action", "diff_stat", "forge_writeback", "forge_writeback_failed", "brand_new_kind",
        )
        val json = kinds.mapIndexed { i, k ->
            """{"id":$i,"task_id":42,"kind":"$k","actor":"engine","payload":${payloadFor(k)},"created_at":"2026-11-29T03:00:0${i % 10}Z"}"""
        }.joinToString(",", "[", "]")
        val events = CodegJson.response.decodeFromString(ListSerializer(WorkTaskEvent.serializer()), json)
        assertEquals(kinds, events.map { it.kind })
        val byKind = events.associateBy { it.kind }
        assertEquals("pnpm i · exit 1", timelineDetail(byKind.getValue("init_command")))
        assertEquals("a.ts, b.ts", timelineDetail(byKind.getValue("merge_conflict")))
        assertEquals("91.2% → 34.8%", timelineDetail(byKind.getValue("context_compact")))
        assertEquals("done · 2m 5s", timelineDetail(byKind.getValue("background_wait_end")))
        assertEquals("3 files · +10 -2", timelineDetail(byKind.getValue("diff_stat")))
        assertEquals("return: please fix", timelineDetail(byKind.getValue("user_action")))
        assertNull(timelineDetail(byKind.getValue("brand_new_kind")))
        assertNull(timelineDetail(byKind.getValue("created")))
    }

    private fun payloadFor(kind: String): String = when (kind) {
        "init_command" -> """{"command":"pnpm i","exit_code":1}"""
        "merge_conflict" -> """{"files":["a.ts","b.ts"]}"""
        "context_compact" -> """{"before_percent":91.2,"after_percent":34.8}"""
        "background_wait_end" -> """{"outcome":"done","waited_secs":125}"""
        "diff_stat" -> """{"files_changed":3,"additions":10,"deletions":2}"""
        "user_action" -> """{"action":"return","feedback":"please fix"}"""
        "status_changed" -> """{"from":"todo","to":"queued"}"""
        "created" -> "null"
        else -> """{"anything":true}"""
    }

    @Test
    fun `task changed frames parse, an unknown kind is a refresh`() {
        fun parse(s: String) = WorkTaskChange.parse(CodegJson.response.parseToJsonElement(s))
        assertEquals(WorkTaskChange.Upsert(3), parse("""{"kind":"upsert","id":3}"""))
        assertEquals(WorkTaskChange.Deleted(3), parse("""{"kind":"deleted","id":3}"""))
        assertEquals(WorkTaskChange.Settings(4), parse("""{"kind":"settings","folder_id":4}"""))
        assertEquals(WorkTaskChange.Refresh, parse("""{"kind":"refresh"}"""))
        assertEquals(WorkTaskChange.Other("moved"), parse("""{"kind":"moved","id":3}"""))
        assertEquals(WorkTaskChange.Other(null), parse("""[1]"""))
    }

    @Test
    fun `requests - top level camelCase, the draft snake_case`() {
        val draft = WorkTaskDraftBody(3, "T", JsonObject(mapOf("display_text" to JsonPrimitive("d"))))
        assertEquals(
            """{"draft":{"folder_id":3,"title":"T","config":{"display_text":"d"}}}""",
            CodegJson.request.encodeToString(WorkTaskCreateBody.serializer(), WorkTaskCreateBody(draft)),
        )
        assertEquals("""{"taskId":42,"limit":500}""", CodegJson.request.encodeToString(WorkTaskEventsBody.serializer(), WorkTaskEventsBody(42)))
        assertEquals("""{"folderId":3,"orderedIds":[2,1]}""", CodegJson.request.encodeToString(WorkTaskReorderBody.serializer(), WorkTaskReorderBody(3, listOf(2, 1))))
        assertEquals("""{"id":4,"deleteWorktree":true}""", CodegJson.request.encodeToString(WorkTaskDeleteBody.serializer(), WorkTaskDeleteBody(4, true)))
    }

    @Test
    fun `update - the selection flags only where given (0_48+), absent on an older server`() {
        val draft = WorkTaskDraftBody(3, "T", JsonObject(emptyMap()))
        assertEquals(
            """{"id":1,"draft":{"folder_id":3,"title":"T","config":{}},"selectionUntouched":true,"selectionReset":false}""",
            CodegJson.request.encodeToString(WorkTaskUpdateBody.serializer(), WorkTaskUpdateBody(1, draft, selectionUntouched = true, selectionReset = false)),
        )
        val old = CodegJson.request.encodeToString(WorkTaskUpdateBody.serializer(), WorkTaskUpdateBody(1, draft))
        assertFalse(old.contains("selection"))
    }

    @Test
    fun `cancel - expectRunSeq only when given (0_50_0+)`() {
        assertEquals(
            """{"id":1,"reason":"why","deleteWorktree":false,"expectRunSeq":3}""",
            CodegJson.request.encodeToString(WorkTaskCancelBody.serializer(), WorkTaskCancelBody(1, "why", false, 3)),
        )
        val old = CodegJson.request.encodeToString(WorkTaskCancelBody.serializer(), WorkTaskCancelBody(1, null, true, null))
        assertEquals("""{"id":1,"deleteWorktree":true}""", old)
    }

    @Test
    fun `schedule - an instant, or an explicit null to clear`() {
        assertEquals("""{"id":2,"scheduledAt":"2026-12-01T09:00:00Z"}""", CodegJson.request.encodeToString(JsonObject.serializer(), workTaskScheduleBody(2, "2026-12-01T09:00:00Z")))
        assertEquals("""{"id":2,"scheduledAt":null}""", CodegJson.request.encodeToString(JsonObject.serializer(), workTaskScheduleBody(2, null)))
    }
}
