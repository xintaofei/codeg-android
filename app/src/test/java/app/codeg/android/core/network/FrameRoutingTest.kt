package app.codeg.android.core.network

import app.codeg.android.core.model.AcpEvent
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Verifies the WebSocket frame router (dual-layer channel vs attach protocol). */
class FrameRoutingTest {

    private val json = CodegJson.response
    private fun parse(raw: String): StreamFrame? = EventStream.parseFrame(raw, json)

    @Test
    fun `legacy ready channel maps to Ready`() {
        assertEquals(StreamFrame.Ready, parse("""{"channel":"__ready__","payload":null}"""))
    }

    @Test
    fun `other firehose frames carry their channel and raw payload`() {
        // `ws.rs` forwards each `WebEvent` as `{channel, payload}`, payload untouched.
        assertEquals(
            StreamFrame.Channel("skills://changed", buildJsonObject {
                put("kinds", buildJsonArray { add("agent_skills") })
                put("agents", buildJsonArray { add("claude_code") })
            }),
            parse("""{"channel":"skills://changed","payload":{"kinds":["agent_skills"],"agents":["claude_code"]}}"""),
        )
        // The payload's keys are the server's, not converted by the response codec.
        val task = parse("""{"channel":"task://changed","payload":{"kind":"settings","folder_id":3}}""")
        assertEquals("3", ((task as StreamFrame.Channel).payload as JsonObject)["folder_id"].toString())
    }

    @Test
    fun `a firehose frame without a payload carries JSON null`() {
        assertEquals(StreamFrame.Channel("mcp://changed", JsonNull), parse("""{"channel":"mcp://changed"}"""))
    }

    @Test
    fun `a channel that is not a string is dropped`() {
        assertNull(parse("""{"channel":3,"payload":{}}"""))
        assertNull(parse("""{"channel":null,"payload":{}}"""))
    }

    @Test
    fun `event frame unwraps the envelope`() {
        val frame = parse(
            """{"type":"event","subscription_id":"s","envelope":
               {"seq":1,"connection_id":"c","type":"content_delta","text":"hello"}}""",
        )
        assertTrue(frame is StreamFrame.Event)
        val event = (frame as StreamFrame.Event).envelope.event
        assertEquals(AcpEvent.ContentDelta("hello"), event)
    }

    @Test
    fun `pong and detached route correctly`() {
        assertEquals(StreamFrame.Pong, parse("""{"type":"pong"}"""))
        assertEquals(StreamFrame.Detached("lagged"), parse("""{"type":"detached","reason":"lagged"}"""))
    }

    @Test
    fun `garbage and unknown frames are dropped`() {
        assertNull(parse("not json"))
        assertNull(parse("""{"type":"mystery"}"""))
    }

    @Test
    fun `websocket url derives ws and wss with the events path`() {
        assertEquals("ws://host:3080/ws/events", EventStream.websocketUrl("http://host:3080"))
        assertEquals("wss://host/ws/events", EventStream.websocketUrl("https://host/"))
    }
}
