package app.codeg.android.feature.sessiondetail

import app.codeg.android.core.model.AcpEvent
import app.codeg.android.core.model.ConnectionStatus
import app.codeg.android.core.model.LiveSessionSnapshot
import app.codeg.android.core.network.CodegJson
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * An Antigravity turn that failed says why in a reply chunk, then the server reports the same
 * words as the turn's failure (`echoed_in_reply`, codeg fe17c5e16): the account must show once,
 * as the failure line — the web's `dropEchoedFailureText`. Fixture strings from that commit's
 * `acp-connections-context.test.tsx`.
 */
class EchoedFailureTest {

    private fun texts(b: LiveTurnBuilder) =
        b.snapshot().segments.filterIsInstance<LiveSegment.Text>().map { it.text }

    private fun failure(json: String) = (AcpEvent.fromWire(
        CodegJson.response.parseToJsonElement("""{"type":"session_failure","record":$json}""").jsonObject,
        CodegJson.response,
    ) as AcpEvent.SessionFailure).record

    @Test
    fun `the account is cut out of the text, the rest joined by a blank line`() {
        val b = LiveTurnBuilder("t")
        b.appendText("Hello\n\nQuota exceeded.\n\nSee citations.")
        assertTrue(b.dropEchoedFailureText("Quota exceeded."))
        assertEquals(listOf("Hello\n\nSee citations."), texts(b))
    }

    @Test
    fun `a reply that was only the account is left with no text`() {
        val b = LiveTurnBuilder("t")
        b.appendText("Quota exceeded.")
        assertTrue(b.dropEchoedFailureText("Quota exceeded."))
        assertTrue(b.snapshot().segments.isEmpty())
    }

    @Test
    fun `only the last occurrence goes`() {
        val b = LiveTurnBuilder("t")
        b.appendText("Quota exceeded. Retrying… Quota exceeded.")
        b.dropEchoedFailureText("Quota exceeded.")
        assertEquals(listOf("Quota exceeded. Retrying…"), texts(b))
    }

    @Test
    fun `surrounding whitespace on either side does not stop the match`() {
        val b = LiveTurnBuilder("t")
        b.appendText("  \n Quota exceeded. \n")
        assertTrue(b.dropEchoedFailureText("  Quota exceeded.  "))
        assertTrue(b.snapshot().segments.isEmpty())
    }

    @Test
    fun `the last text segment is searched even when a tool follows it`() {
        val b = LiveTurnBuilder("t")
        b.appendText("Quota exceeded.")
        b.upsertToolCall("id1", "Bash", "execute", "completed", null, null, null)
        assertTrue(b.dropEchoedFailureText("Quota exceeded."))
        assertEquals(1, b.snapshot().segments.size)
        assertTrue(b.snapshot().segments.single() is LiveSegment.Tool)
    }

    @Test
    fun `text without the account is left alone`() {
        val b = LiveTurnBuilder("t")
        b.appendText("Something else")
        assertFalse(b.dropEchoedFailureText("Quota exceeded."))
        assertFalse(b.dropEchoedFailureText("   "))
        assertEquals(listOf("Something else"), texts(b))
    }

    @Test
    fun `an echoed terminal failure closes the turn once, with no reply text`() {
        val b = LiveTurnBuilder("t")
        b.appendText("You have exhausted your quota.")
        val record = failure(
            """{"id":"f1","revision":1,"category":"limit","severity":"error",
               "title":"You have exhausted your quota.","actions":[],"echoed_in_reply":true}""",
        )
        assertTrue(record.echoedInReply)
        // Counterfactual: without the drop in applyTerminalFailure the reply keeps its text.
        assertTrue(b.applyTerminalFailure(record, "Limit"))
        val live = b.snapshot()
        assertTrue(live.segments.none { it is LiveSegment.Text })
        assertEquals(LiveTurnError("You have exhausted your quota.", null, fromAgent = true), live.error)
    }

    @Test
    fun `a failure the server did not see echoed keeps the reply text`() {
        val b = LiveTurnBuilder("t")
        b.appendText("You have exhausted your quota.")
        val record = failure(
            """{"id":"f1","revision":1,"severity":"error","title":"You have exhausted your quota."}""",
        )
        assertFalse(record.echoedInReply)
        b.applyTerminalFailure(record, "Limit")
        assertEquals(listOf("You have exhausted your quota."), texts(b))
        assertEquals("You have exhausted your quota.", b.snapshot().error?.message)
    }

    @Test
    fun `a snapshot's turn_error is the turn's failure line, in the agent's words`() {
        val snapshot = LiveSessionSnapshot.fromWire(
            CodegJson.response.parseToJsonElement(
                """{"connection_id":"c1","status":"prompting",
                    "live_message":{"content":[],"turn_error":" Quota. "}}""",
            ).jsonObject,
            CodegJson.response,
        )
        assertEquals(" Quota. ", snapshot.liveMessage?.turnError)
        // The server took the echo out, so the content is empty — the turn still shows.
        assertTrue(snapshotShowsTurn(snapshot.copy(status = ConnectionStatus.CONNECTED)))
        val b = LiveTurnBuilder("t")
        b.seedFrom(snapshot)
        assertEquals(LiveTurnError("Quota.", null, fromAgent = true), b.snapshot().error)
        assertTrue(b.snapshot().segments.isEmpty())
    }

    @Test
    fun `a snapshot without turn_error seeds no failure`() {
        val snapshot = LiveSessionSnapshot.fromWire(
            CodegJson.response.parseToJsonElement(
                """{"connection_id":"c1","live_message":{"content":[{"kind":"text","text":"hi"}]}}""",
            ).jsonObject,
            CodegJson.response,
        )
        assertNull(snapshot.liveMessage?.turnError)
        val b = LiveTurnBuilder("t")
        b.seedFrom(snapshot)
        assertNull(b.snapshot().error)
    }

    private fun snapshot(json: String) = LiveSessionSnapshot.fromWire(
        CodegJson.response.parseToJsonElement(json).jsonObject,
        CodegJson.response,
    )

    @Test
    fun `a reconnect reseed from a snapshot with only turn_error keeps the turn and its failure`() {
        // Replay fell back to a snapshot: the echo was stripped, so the content is empty.
        val snap = snapshot("""{"connection_id":"c1","status":"prompting","live_message":{"content":[],"turn_error":"Quota."}}""")
        assertEquals(ReconnectRecovery.RESEED, reconnectRecovery(snap, turnRunning = true, ownTurnStarted = true, missedEvents = true))
        val b = LiveTurnBuilder("t")
        b.appendText("Quota.")
        b.reseedFrom(snap)
        val live = b.snapshot()
        assertTrue(live.segments.isEmpty())
        assertEquals(LiveTurnError("Quota.", null, fromAgent = true), live.error)
        assertFalse(b.isEmpty)
        // A turn this client was not yet showing is observed from it too.
        assertEquals(ReconnectRecovery.OBSERVE, reconnectRecovery(snap, turnRunning = false, ownTurnStarted = false))
        assertTrue(snapshotShowsTurn(snap))
    }

    @Test
    fun `a reconnect reseed with content copies the content and keeps the failure`() {
        val snap = snapshot(
            """{"connection_id":"c1","status":"prompting",
                "live_message":{"content":[{"kind":"text","text":"Working on it."}],"turn_error":"Quota."}}""",
        )
        val b = LiveTurnBuilder("t")
        b.reseedFrom(snap)
        assertEquals(listOf("Working on it."), texts(b))
        assertEquals(LiveTurnError("Quota.", null, fromAgent = true), b.snapshot().error)
    }
}
