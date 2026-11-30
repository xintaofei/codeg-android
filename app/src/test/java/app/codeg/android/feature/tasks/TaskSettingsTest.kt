package app.codeg.android.feature.tasks

import app.codeg.android.feature.settings.PanelCaps
import app.codeg.android.feature.settings.PanelServer
import app.codeg.android.feature.settings.panelConn
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * P4 folder task settings (sync plan §3.6, §6.1 "P4 文件夹设置"): the row is round-tripped as raw
 * JSON and only the keys the user changed are replaced — a `preflight_command` the desktop changed
 * after the phone opened the sheet, and keys this build does not know, are saved as the server
 * has them at save time.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TaskSettingsTest {

    private fun obj(text: String) = Json.parseToJsonElement(text).jsonObject

    /** The folder's own row as the desktop left it (a key from a newer build included). */
    private val own = obj(
        """{"default_agent_type":"claude_code","mode_id":"plan","config_values":{"model":"opus"},"label_snapshot":{"agent_label":"Claude Code"},
           "auto_process":false,"max_concurrent":2,"merge_strategy":"squash","auto_merge":false,"delete_worktree_default":true,
           "worktree_root":null,"preflight_command_id":null,"preflight_command":"pnpm test","init_command":"pnpm install",
           "auto_compact_percent":0,"compact_command":null,"stage_prompts":{"all":"Follow AGENTS.md"},"future_key":{"x":1}}""",
    )
    private val global = obj("""{"default_agent_type":null,"max_concurrent":4,"merge_strategy":"merge","delete_worktree_default":false}""")

    private fun withPreflight(row: JsonObject, cmd: String) = JsonObject(row + ("preflight_command" to JsonPrimitive(cmd)))

    @Test
    fun `changing only the agent keeps the desktop's new preflight_command and every unknown key`() {
        val draft = TaskSettingsDraft(3, own, global).withAgent("codex")
        val fresh = withPreflight(own, "pnpm test:ci")
        val saved = (draft.save(fresh, global) as TaskSettingsDraft.Save.Set).settings
        assertEquals(JsonPrimitive("pnpm test:ci"), saved["preflight_command"])
        assertEquals(own["future_key"], saved["future_key"])
        assertEquals(own["stage_prompts"], saved["stage_prompts"])
        assertEquals(JsonPrimitive("codex"), saved["default_agent_type"])
        // Another agent: the old one's mode and options go.
        assertEquals(JsonNull, saved["mode_id"])
        assertEquals(JsonObject(emptyMap()), saved["config_values"])
        assertEquals(JsonObject(mapOf("agent_label" to JsonPrimitive("Codex CLI"))), saved["label_snapshot"])
        // Every other key exactly as the fresh row has it.
        (fresh.keys - setOf("default_agent_type", "mode_id", "config_values", "label_snapshot")).forEach { k -> assertEquals(k, fresh[k], saved[k]) }
    }

    @Test
    fun `a key the user changed that the desktop changed too stops the save`() {
        val draft = TaskSettingsDraft(3, own, global).withText(SettingKey.PREFLIGHT_COMMAND, "pnpm lint")
        try {
            draft.save(withPreflight(own, "pnpm test:ci"), global)
            fail("expected a conflict")
        } catch (e: TaskChangedElsewhereException) {
            assertTrue(TaskSnapshotField.EDITED_FIELDS in e.fields)
        }
        // Unchanged elsewhere: it is written, and the legacy id goes with it.
        val saved = (draft.save(own, global) as TaskSettingsDraft.Save.Set).settings
        assertEquals(JsonPrimitive("pnpm lint"), saved["preflight_command"])
        assertEquals(JsonNull, saved["preflight_command_id"])
    }

    @Test
    fun `following the global defaults, switching to custom copies the global row, switching back drops the own row`() {
        val following = TaskSettingsDraft(3, null, global)
        assertEquals(TaskSettingsDraft.Save.Nothing, following.save(null, global))
        assertEquals(JsonPrimitive(4), following.value(SettingKey.MAX_CONCURRENT))
        val copied = (following.withCustom(true).withInt(SettingKey.MAX_CONCURRENT, 1).save(null, global) as TaskSettingsDraft.Save.Set).settings
        assertEquals(JsonPrimitive("merge"), copied["merge_strategy"])
        assertEquals(JsonPrimitive(1), copied["max_concurrent"])
        assertEquals(TaskSettingsDraft.Save.FollowGlobal, TaskSettingsDraft(3, own, global).withCustom(false).save(own, global))
        // The desktop gave the folder its own row meanwhile: a "custom" save from the global copy would replace it.
        try {
            following.withCustom(true).save(own, global)
            fail("expected a conflict")
        } catch (_: TaskChangedElsewhereException) {
        }
        assertEquals(TaskSettingsDraft.Save.Nothing, TaskSettingsDraft(3, own, global).save(own, global))
    }

    @Test
    fun `stage prompts are trimmed and a blank one is dropped`() {
        val d = TaskSettingsDraft(3, own, global).withStagePrompt("merge", "  English commits ").withStagePrompt("all", " ")
        val saved = (d.save(own, global) as TaskSettingsDraft.Save.Set).settings
        assertEquals(JsonObject(mapOf("merge" to JsonPrimitive("English commits"))), saved["stage_prompts"])
    }

    private fun settle(scope: TestScope) = repeat(30) { scope.runCurrent(); Thread.sleep(5) }

    @Test
    fun `the sheet re-reads the row at save and sends it whole with only the edited key replaced`() = runTest {
        val server = PanelServer()
        val conn = panelConn()
        val caps = PanelCaps(this, conn)
        caps.health.answer(conn, "0.50.1")
        runCurrent()
        val editor = TaskSettingsEditor(backgroundScope, caps.caps, server::clientFor)
        server.answer("acp_list_agents", "[]")
        server.answer("work_task_settings_get", global.toString())
        server.answer("work_task_settings_get_own", own.toString(), withPreflight(own, "pnpm test:ci").toString())
        server.answer("work_task_settings_set", "null")
        server.answer("list_all_folder_details", """[{"id":3,"name":"app","path":"/a","kind":"regular","default_agent_type":"claude_code"}]""")
        editor.open(3)
        settle(this)
        assertEquals("pnpm test", editor.state.value!!.draft!!.string(SettingKey.PREFLIGHT_COMMAND))
        assertTrue(editor.edit { it.withAgent("codex") })
        editor.save()
        settle(this)
        val body = obj(server.sentTo("work_task_settings_set").single().body)
        assertEquals(JsonPrimitive(3), body["folderId"])
        val settings = body["settings"]!!.jsonObject
        assertEquals(JsonPrimitive("pnpm test:ci"), settings["preflight_command"])
        assertEquals(own["future_key"], settings["future_key"])
        assertEquals(JsonPrimitive("codex"), settings["default_agent_type"])
        assertNull(editor.state.value)
    }
}
