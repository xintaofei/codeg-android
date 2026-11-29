package app.codeg.android.core.network

import app.codeg.android.core.model.AgentSkillItem
import app.codeg.android.core.model.AgentType
import app.codeg.android.core.model.SkillDeleteBody
import app.codeg.android.core.model.SkillDeletePlan
import app.codeg.android.core.model.SkillSaveBody
import app.codeg.android.feature.settings.SkillDeleteCheck
import app.codeg.android.feature.settings.SkillDeleteTarget
import kotlinx.serialization.encodeToString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The skills wire as a 0.46+ server speaks it (B9): owner-based editability, the delete
 *  plan, and request fields that appear only when set. */
class SkillsWireTest {

    private fun item(extra: String, scope: String = "global", readOnly: Boolean = false) =
        CodegJson.response.decodeFromString(
            AgentSkillItem.serializer(),
            """{"id":"s","name":"s","scope":"$scope","layout":"skill_directory","path":"/p/s",
                "description":null,"read_only":$readOnly$extra}""",
        )

    @Test
    fun `without an owner read_only decides, as on an older server`() {
        val rw = item("")
        assertNull(rw.owner)
        assertTrue(rw.editable)
        assertTrue(rw.deletable)
        val ro = item("", readOnly = true)
        assertFalse(ro.editable)
        assertFalse(ro.deletable)
    }

    @Test
    fun `the owner decides when present`() {
        data class Row(val owner: String, val scope: String, val editable: Boolean, val deletable: Boolean)
        val rows = listOf(
            Row("agent", "global", true, true),
            Row("linked_elsewhere", "global", true, true),
            Row("custom", "global", false, false),
            Row("custom", "project", false, true),
            Row("pack", "global", false, false),
            Row("harness", "project", false, true),
            Row("broken", "global", false, false),
            Row("from_the_future", "global", false, false),
        )
        for (r in rows) {
            val it = item(""","owner":"${r.owner}","link_target":"/x","pack":"experts","codeg_copy":true""", scope = r.scope)
            assertEquals("${r.owner}/${r.scope} editable", r.editable, it.editable)
            assertEquals("${r.owner}/${r.scope} deletable", r.deletable, it.deletable)
        }
        val packed = item(""","owner":"pack","pack":"science","codeg_copy":true,"link_target":"/store/s"""")
        assertEquals("science", packed.pack)
        assertTrue(packed.codegCopy)
        assertEquals("/store/s", packed.linkTarget)
        assertTrue(packed.managedInCodeg)
        // A Harness plugin's member is never edited or deleted here.
        val plugin = item(""","owner":"agent","plugin":"srn-tools"""")
        assertFalse(plugin.editable)
        assertFalse(plugin.deletable)
    }

    @Test
    fun `a delete plan decodes, with and without other agents`() {
        val shared = CodegJson.response.decodeFromString(
            SkillDeletePlan.serializer(),
            """{"deleted":false,"path":"/p/s","kind":"link","shared_with":["cline","custom:foo"],"ack":"abc"}""",
        )
        assertEquals(listOf(AgentType.CLINE, AgentType.Custom("foo")), shared.sharedWith)
        assertEquals("abc", shared.ack)
        assertTrue(shared.isLink)
        val alone = CodegJson.response.decodeFromString(
            SkillDeletePlan.serializer(),
            """{"deleted":true,"path":"/p/s","kind":"folder","shared_with":[]}""",
        )
        assertTrue(alone.sharedWith.isEmpty())
        assertNull(alone.ack)
        assertFalse(alone.isLink)
    }

    @Test
    fun `create, preflight and ack appear only when set`() {
        val json = CodegJson.request
        assertEquals(
            """{"agentType":"codex","scope":"global","skillId":"s","content":"c"}""",
            json.encodeToString(SkillSaveBody(AgentType.CODEX, "global", "s", "c")),
        )
        assertEquals(
            """{"agentType":"codex","scope":"global","skillId":"s","content":"c","create":true}""",
            json.encodeToString(SkillSaveBody(AgentType.CODEX, "global", "s", "c", create = true)),
        )
        assertEquals(
            """{"agentType":"codex","scope":"global","skillId":"s"}""",
            json.encodeToString(SkillDeleteBody(AgentType.CODEX, "global", "s")),
        )
        assertEquals(
            """{"agentType":"codex","scope":"global","skillId":"s","preflight":false,"ack":"abc"}""",
            json.encodeToString(SkillDeleteBody(AgentType.CODEX, "global", "s", preflight = false, ack = "abc")),
        )
    }

    @Test
    fun `two preflights agree only on path, kind, the agents reached and the ack`() {
        val p = SkillDeletePlan(path = "/p/s", kind = "folder", sharedWith = listOf(AgentType.CLINE, AgentType.KIMI_CODE), ack = "a")
        assertTrue(SkillDeleteCheck.samePlan(p, p.copy(sharedWith = listOf(AgentType.KIMI_CODE, AgentType.CLINE))))
        assertFalse(SkillDeleteCheck.samePlan(p, p.copy(path = "/q/s")))
        assertFalse(SkillDeleteCheck.samePlan(p, p.copy(kind = "link")))
        assertFalse(SkillDeleteCheck.samePlan(p, p.copy(sharedWith = emptyList())))
        assertFalse(SkillDeleteCheck.samePlan(p, p.copy(ack = "b")))
    }

    @Test
    fun `a fresh row must keep the owner the delete started from`() {
        val start = item(""","owner":"agent"""")
        val target = SkillDeleteTarget(AgentType.CODEX, start)
        assertTrue(SkillDeleteCheck.sameOwner(target, start))
        assertFalse(SkillDeleteCheck.sameOwner(target, start.copy(owner = "linked_elsewhere")))
        assertFalse(SkillDeleteCheck.sameOwner(target, null))
        assertEquals(start, SkillDeleteCheck.rowIn(listOf(start.copy(scope = "project", path = "/q"), start), target))
    }

    @Test
    fun `a taken id is the editor's own message, not a running turn`() {
        val e = ApiError.Server(409, "already_exists", "skill id taken", reason = "id_taken", reasonDetail = "/home/u/.codex/skills/s")
        assertEquals(KnownError.IdTaken("s"), e.knownError())
    }
}
