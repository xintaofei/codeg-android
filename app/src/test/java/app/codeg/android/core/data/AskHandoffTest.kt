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
        handoff.sending(a, 41, first, "why?", emptyList())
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
        assertFalse(handoff.sending(a, 41, second, "why?", emptyList()))
        assertFalse(handoff.claim(a, 41, first)!!.attempted)
    }

    @Test
    fun `taken by the server, it is gone — and it never crosses servers`() {
        val handoff = AskHandoff()
        handoff.put(a, 41, "why?")
        assertNull(handoff.claim(b, 41, handoff.newOwner()))
        handoff.drop(a, 41)
        assertNull(handoff.claim(a, 41, handoff.newOwner()))
    }

    @Test
    fun `a revised resend is what comes back, images and all, until the server takes it`() {
        val handoff = AskHandoff()
        handoff.put(a, 41, "why?")
        val first = handoff.newOwner()
        handoff.claim(a, 41, first)
        assertTrue(handoff.sending(a, 41, first, "why?", emptyList()))
        handoff.release(first)
        // Reopened: restored, revised, an image added, sent again — and left mid-attach.
        val second = handoff.newOwner()
        assertEquals("why?", handoff.claim(a, 41, second)!!.text)
        val image = AskHandoff.Image("img-1", "aGk=", "image/png")
        assertTrue(handoff.sending(a, 41, second, "why, exactly?", listOf(image)))
        handoff.release(second)
        val third = handoff.claim(a, 41, handoff.newOwner())!!
        assertEquals("why, exactly?", third.text)
        assertEquals(listOf(image), third.images)
        assertTrue(third.attempted)
        // A screen that doesn't hold it can't rewrite it.
        assertFalse(handoff.sending(a, 41, first, "other", emptyList()))
        handoff.drop(a, 41)
        assertNull(handoff.claim(a, 41, handoff.newOwner()))
    }

    @Test
    fun `only the last attempt's admission settles it`() {
        val handoff = AskHandoff()
        handoff.put(a, 41, "why?")
        val first = handoff.newOwner()
        handoff.claim(a, 41, first)
        handoff.sending(a, 41, first, "why?", emptyList())
        handoff.attempt(a, 41, first, "m-original", baseline = 0, priorPrompts = 0)
        handoff.release(first)
        // Its admission was hidden by a dropped answer; reopened, revised, resent, left mid-attach.
        val second = handoff.newOwner()
        handoff.claim(a, 41, second)
        val image = AskHandoff.Image("img-1", "aGk=", "image/png")
        handoff.sending(a, 41, second, "why, exactly?", listOf(image))
        handoff.attempt(a, 41, second, "m-revised", baseline = 2, priorPrompts = 0)
        // The original's echo (or a late answer) arriving now leaves the revision waiting.
        handoff.settle(a, 41, "m-original")
        handoff.release(second)
        val kept = handoff.claim(a, 41, handoff.newOwner())!!
        assertEquals("why, exactly?", kept.text)
        assertEquals(listOf(image), kept.images)
        assertEquals("m-revised", kept.attemptId)
        assertEquals(2, kept.baseline)
        handoff.settle(a, 41, "m-revised")
        assertNull(handoff.claim(a, 41, handoff.newOwner()))
    }
}
