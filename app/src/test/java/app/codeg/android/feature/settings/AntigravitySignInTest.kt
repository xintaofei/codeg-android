package app.codeg.android.feature.settings

import app.codeg.android.core.data.ServerConnection
import app.codeg.android.core.data.VersionStatus
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Antigravity's browser-free sign-in (B6): the link and the paste go to the session they
 * started on; nothing pending is left on the server when the panel leaves, the method changes,
 * the server session changes, or the link expires; a late answer is dropped (a late start's
 * link cancelled at once); and only `oauth-personal` is ever asked for.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AntigravitySignInTest {

    private val server = PanelServer()

    private val start = """{"handle":"h-1","authUrl":"https://accounts.google.com/o?x","redirectUri":"https://antigravity.google/oauth-callback","methodId":"oauth-personal","expiresInSecs":300}"""

    /** A link's lifetime, released by the test. */
    private val expiry = CompletableDeferred<Unit>()

    /** The clock the sign-in reads. */
    private var clock = 1_000L

    private inner class Harness(scope: TestScope, val conn: ServerConnection = panelConn()) {
        val caps = PanelCaps(scope, conn)
        val signIn = AntigravitySignIn(scope.backgroundScope, caps.caps, server::clientFor, now = { clock }, sleep = { expiry.await() })
    }

    private suspend fun Harness.ready(version: String = "0.50.1") {
        caps.health.answer(conn, version)
        caps.caps.current.first { it.status is VersionStatus.Known }
        // Let the sign-in follow the confirmed session.
        signIn.state.first { it.session == caps.caps.current.value.session }
    }

    private fun cancels() = server.sentTo("acp_antigravity_login_cancel")

    private fun settle(scope: TestScope) = repeat(30) { scope.runCurrent(); Thread.sleep(5) }

    @Test
    fun `a link is asked for the personal sign-in only, and expires on the server's clock`() = runTest {
        server.answer("acp_antigravity_login_start", start)
        val h = Harness(this)
        h.ready()
        h.signIn.start()
        val pending = h.signIn.state.first { it.pending != null }.pending!!
        assertEquals("""{"methodId":"oauth-personal"}""", server.sentTo("acp_antigravity_login_start").single().body)
        assertEquals("https://accounts.google.com/o?x", pending.authUrl)
        assertEquals(1_000L + 300_000L, pending.expiresAtMillis)
    }

    @Test
    fun `nothing is asked for while the version is not confirmed, nor below 0_50`() = runTest {
        server.answer("acp_antigravity_login_start", start)
        val h = Harness(this)
        runCurrent()
        h.signIn.start()
        settle(this)
        assertTrue(server.sent.isEmpty())
        h.caps.health.answer(h.conn, "0.49.0")
        h.caps.caps.current.first { it.status is VersionStatus.Known }
        h.signIn.start()
        h.signIn.state.first { it.startError != null }
        assertTrue(server.sent.isEmpty())
    }

    @Test
    fun `a retryable refusal keeps the link, a spent one clears it`() = runTest {
        server.answer("acp_antigravity_login_start", start)
        server.answer(
            "acp_antigravity_login_finish",
            """{"signedIn":false,"message":"Paste a single-line authorization code","retryable":true}""",
            """{"signedIn":true,"message":null,"retryable":false}""",
        )
        val h = Harness(this)
        h.ready()
        h.signIn.start()
        h.signIn.state.first { it.pending != null }
        h.signIn.finish("bad code")
        val refused = h.signIn.state.first { it.outcome != null }
        assertTrue(refused.pending != null)
        assertEquals("""{"handle":"h-1","redirect":"bad code"}""", server.sentTo("acp_antigravity_login_finish").single().body)
        h.signIn.finish(" 4/0Abc ")
        val done = h.signIn.state.first { it.outcome?.signedIn == true }
        assertNull(done.pending)
        assertEquals("""{"handle":"h-1","redirect":"4/0Abc"}""", server.sentTo("acp_antigravity_login_finish").last().body)
        // A spent link needs no cancel.
        h.signIn.close()
        settle(this)
        assertTrue(cancels().isEmpty())
    }

    @Test
    fun `a finish that never got a verdict keeps the form for a retry`() = runTest {
        server.answer("acp_antigravity_login_start", start)
        server.answer("acp_antigravity_login_finish", null)
        val h = Harness(this)
        h.ready()
        h.signIn.start()
        h.signIn.state.first { it.pending != null }
        h.signIn.finish("code")
        val st = h.signIn.state.first { it.outcome != null }
        assertFalse(st.outcome!!.signedIn)
        assertTrue(st.outcome!!.retryable)
        assertTrue(st.pending != null)
    }

    @Test
    fun `leaving the panel cancels the pending sign-in on its server`() = runTest {
        server.answer("acp_antigravity_login_start", start)
        server.answer("acp_antigravity_login_cancel", "null")
        val h = Harness(this)
        h.ready()
        h.signIn.start()
        h.signIn.state.first { it.pending != null }
        h.signIn.close()
        assertNull(h.signIn.state.value.pending)
        settle(this)
        assertEquals("""{"handle":"h-1"}""", cancels().single().body)
    }

    @Test
    fun `a link that arrives after the panel left is cancelled at once and never shown`() = runTest {
        server.answer("acp_antigravity_login_start", start)
        server.answer("acp_antigravity_login_cancel", "null")
        val gate = CompletableDeferred<Unit>()
        server.gates["acp_antigravity_login_start"] = gate
        val h = Harness(this)
        h.ready()
        h.signIn.start()
        settle(this)
        h.signIn.close()
        gate.complete(Unit)
        settle(this)
        assertNull(h.signIn.state.value.pending)
        assertEquals("""{"handle":"h-1"}""", cancels().single().body)
    }

    @Test
    fun `another server selected cancels the pending sign-in where it was started`() = runTest {
        server.answer("acp_antigravity_login_start", start)
        server.answer("acp_antigravity_login_cancel", "null")
        val h = Harness(this)
        h.ready()
        h.signIn.start()
        h.signIn.state.first { it.pending != null }
        h.caps.connections.value = panelConn(url = "https://b")
        h.signIn.state.first { it.pending == null }
        settle(this)
        assertEquals("https://a", cancels().single().baseUrl)
        // A late paste for the old link goes nowhere.
        h.signIn.finish("code")
        settle(this)
        assertTrue(server.sentTo("acp_antigravity_login_finish").isEmpty())
    }

    @Test
    fun `an expired link is cleared and cancelled`() = runTest {
        server.answer("acp_antigravity_login_start", start)
        server.answer("acp_antigravity_login_cancel", "null")
        val h = Harness(this)
        h.ready()
        h.signIn.start()
        h.signIn.state.first { it.pending != null }
        expiry.complete(Unit)
        val st = h.signIn.state.first { it.expired }
        assertNull(st.pending)
        settle(this)
        assertEquals(1, cancels().size)
    }

    @Test
    fun `signing out reports its result and ends a sign-in still waiting`() = runTest {
        server.answer("acp_antigravity_login_start", start)
        server.answer("acp_antigravity_sign_out", "null", null)
        val h = Harness(this)
        h.ready()
        h.signIn.start()
        h.signIn.state.first { it.pending != null }
        h.signIn.signOut()
        val out = h.signIn.state.first { it.signedOut == true }
        assertNull(out.pending)
        assertEquals("{}", server.sentTo("acp_antigravity_sign_out").single().body)
        h.signIn.signOut()
        val failed = h.signIn.state.first { it.signedOut == false }
        assertTrue(failed.signOutError != null)
    }

    @Test
    fun `a retryable answer that comes back after the link expired clears the spent link`() = runTest {
        server.answer("acp_antigravity_login_start", start)
        server.answer("acp_antigravity_login_finish", """{"signedIn":false,"message":"Paste a single-line code","retryable":true}""")
        server.answer("acp_antigravity_login_cancel", "null")
        val gate = CompletableDeferred<Unit>()
        server.gates["acp_antigravity_login_finish"] = gate
        val h = Harness(this)
        h.ready()
        h.signIn.start()
        h.signIn.state.first { it.pending != null }
        h.signIn.finish("x")
        settle(this)
        // The link runs out while the finish is out.
        clock += 301_000L
        gate.complete(Unit)
        val st = h.signIn.state.first { it.outcome != null }
        assertNull(st.pending)
        assertTrue(st.expired)
    }

    @Test
    fun `the expiry applies only while waiting for a code, never to a finish in flight`() = runTest {
        server.answer("acp_antigravity_login_start", start)
        server.answer("acp_antigravity_login_finish", """{"signedIn":true,"message":null,"retryable":false}""")
        server.answer("acp_antigravity_login_cancel", "null")
        val gate = CompletableDeferred<Unit>()
        server.gates["acp_antigravity_login_finish"] = gate
        val h = Harness(this)
        h.ready()
        h.signIn.start()
        h.signIn.state.first { it.pending != null }
        h.signIn.finish("4/0Abc")
        settle(this)
        // The link's lifetime runs out while the code is being exchanged.
        expiry.complete(Unit)
        settle(this)
        assertFalse(h.signIn.state.value.expired)
        assertTrue(h.signIn.state.value.finishing)
        assertTrue(cancels().isEmpty())
        gate.complete(Unit)
        val st = h.signIn.state.first { it.outcome != null }
        assertTrue(st.outcome!!.signedIn)
        assertFalse(st.expired)
        settle(this)
        assertTrue(cancels().isEmpty())
    }
}
