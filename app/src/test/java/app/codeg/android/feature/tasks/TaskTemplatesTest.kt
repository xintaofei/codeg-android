package app.codeg.android.feature.tasks

import app.codeg.android.feature.settings.PanelCaps
import app.codeg.android.feature.settings.PanelServer
import app.codeg.android.feature.settings.panelConn
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** P4 templates: save the editor's draft as one (asking before replacing a same-named one) and delete one. */
@OptIn(ExperimentalCoroutinesApi::class)
class TaskTemplatesTest {

    private val server = PanelServer()

    private fun settle(scope: TestScope) = repeat(30) { scope.runCurrent(); Thread.sleep(5) }

    private fun TestScope.writes(): TaskWrites {
        val conn = panelConn()
        val caps = PanelCaps(this, conn)
        caps.health.answer(conn, "0.50.1")
        runCurrent()
        server.answer("acp_list_agents", "[]")
        return TaskWrites(backgroundScope, caps.caps, server::clientFor, {})
    }

    private val saved = """{"id":5,"name":"Lint","title":"Lint","config":{},"created_at":"2026-11-29T02:00:00Z","updated_at":"2026-11-29T02:00:00Z"}"""

    @Test
    fun `a new template is the draft's title and description, its picked agent, and never a base branch`() = runTest {
        val w = writes()
        server.answer("work_task_template_list", "[]", "[$saved]")
        server.answer("work_task_template_save", saved)
        w.openNew(3)
        settle(this)
        w.updateDraft { it.withTitle(" Lint ").withDescription("pnpm lint").withBaseBranch("dev").withAgent(AgentChoice.Agent("codex")) }
        w.saveTemplate()
        settle(this)
        assertEquals(
            """{"draft":{"name":"Lint","title":"Lint","config":{"prompt_blocks":[{"type":"text","text":"pnpm lint"}],"display_text":"pnpm lint","agent_type":"codex","mode_id":null,"config_values":{},"label_snapshot":{"agent_label":"Codex CLI"}}}}""",
            server.sentTo("work_task_template_save").single().body,
        )
        assertEquals(listOf(5), w.editor.value!!.templates!!.map { it.id })
    }

    @Test
    fun `a template of the same name is replaced only after a yes`() = runTest {
        val w = writes()
        server.answer("work_task_template_list", "[$saved]")
        server.answer("work_task_template_save", saved)
        w.openNew(3)
        settle(this)
        w.updateDraft { it.withTitle("Lint").withDescription("new text") }
        w.saveTemplate()
        settle(this)
        assertTrue(server.sentTo("work_task_template_save").isEmpty())
        val ask = w.editor.value!!.templateConfirm as TemplateConfirm.Overwrite
        assertEquals(5, ask.template.id)
        w.confirmTemplate()
        settle(this)
        assertTrue(server.sentTo("work_task_template_save").single().body.contains("\"display_text\":\"new text\""))
        assertNull(w.editor.value!!.templateConfirm)
    }

    @Test
    fun `deleting a template asks first, then drops it from the list`() = runTest {
        val w = writes()
        server.answer("work_task_template_list", "[$saved]")
        server.answer("work_task_template_delete", "null")
        w.openNew(3)
        w.loadTemplates()
        settle(this)
        val t = w.editor.value!!.templates!!.single()
        w.requestDeleteTemplate(t)
        assertTrue(server.sentTo("work_task_template_delete").isEmpty())
        w.confirmTemplate()
        settle(this)
        assertEquals("""{"id":5}""", server.sentTo("work_task_template_delete").single().body)
        assertTrue(w.editor.value!!.templates!!.isEmpty())
    }

    @Test
    fun `an edited to-do's untouched description goes into the template as stored`() {
        val task = WorkTaskFixtures.full
        val body = TaskDraft.forEdit(task).templateBody()
        assertEquals(task.promptBlocks, body.config["prompt_blocks"])
        assertEquals(kotlinx.serialization.json.JsonNull, body.config["agent_type"])
        assertTrue("base_branch" !in body.config)
    }
}
