package app.codeg.android.core.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** An ask's first question survives the screen that sends it until the server has taken it. */
class AskHandoffTest {

    private val a = ConnectionIdentity.of("p1", "https://a", "tok")
    private val b = ConnectionIdentity.of("p2", "https://b", "tok")

    @Test
    fun `leaving while it connects keeps the question for the next screen, marked as tried`() {
        val handoff = AskHandoff()
        handoff.put(a, 41, "why?")
        val first = handoff.newOwner()
        val claim = handoff.claim(a, 41, first)!!
        assertEquals("why?", claim.text)
        assertFalse(claim.attempted)
        handoff.markAttempted(a, 41, first)
        // Back cancels the send; the screen goes.
        handoff.release(first)
        val again = handoff.claim(a, 41, handoff.newOwner())!!
        assertEquals("why?", again.text)
        // Restored into the composer rather than sent blind a second time.
        assertTrue(again.attempted)
    }

    @Test
    fun `one screen sends it`() {
        val handoff = AskHandoff()
        handoff.put(a, 41, "why?")
        val first = handoff.newOwner()
        val second = handoff.newOwner()
        assertEquals("why?", handoff.claim(a, 41, first)?.text)
        assertNull(handoff.claim(a, 41, second))
        // The holder may look again.
        assertEquals("why?", handoff.claim(a, 41, first)?.text)
        handoff.markAttempted(a, 41, second)
        assertFalse(handoff.claim(a, 41, first)!!.attempted)
    }

    @Test
    fun `taken by the server, it is gone — and it never crosses servers`() {
        val handoff = AskHandoff()
        handoff.put(a, 41, "why?")
        assertNull(handoff.claim(b, 41, handoff.newOwner()))
        handoff.settle(a, 41)
        assertNull(handoff.claim(a, 41, handoff.newOwner()))
    }
}
