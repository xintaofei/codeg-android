package app.codeg.android.core.data

import app.codeg.android.core.datastore.ServerProfile
import app.codeg.android.core.network.StreamFrame
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A socket that gets `__ready__` and drops at once, over and over, against a healthy but slow
 * (1.5 s) `/health`. Every drop and reconnect re-checks the version and only the newest
 * answer counts; a flapping socket must therefore back off like a failing one, or each
 * check is superseded before it can answer and version-gated writes stay paused for good.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class FlappingSocketTest {

    @Test
    fun `repeated short-lived connections still let a slow health check restore gated writes`() = runTest {
        val connection = ServerConnection(ServerProfile("p1", "Server", "https://a"), "tok")
        // Nothing selected until every collector is subscribed: the hub's events do not replay.
        val target = MutableStateFlow<ServerConnection?>(null)
        var opens = 0
        val hub = ServerEventHub(
            scope = backgroundScope,
            target = target,
            // Ready, then the socket ends immediately.
            open = { flow { opens += 1; emit(StreamFrame.Ready) } },
            now = { testScheduler.currentTime },
        )
        var reconnects = 0
        var drops = 0
        backgroundScope.launch { hub.reconnects.collect { reconnects++ } }
        backgroundScope.launch { hub.drops.collect { drops++ } }
        var asks = 0
        val caps = ServerCapabilities(
            backgroundScope,
            target,
            ServerCapabilities.recheckTriggersOf(hub, emptyFlow()),
        ) { asks += 1; delay(1_500); "0.50.1" }
        val states = mutableListOf<CapabilityState>()
        backgroundScope.launch {
            caps.current.collect { states += it.state(ServerFeature.SKILL_CREATE_AND_SAFE_DELETE) }
        }
        runCurrent()
        target.value = connection
        runCurrent()
        advanceTimeBy(5_000)
        runCurrent()
        val pausedSince = states.lastIndexOf(CapabilityState.UNKNOWN)
        advanceTimeBy(60_000)
        runCurrent()

        // Both re-check triggers came for every short-lived connection…
        assertTrue("opens=$opens reconnects=$reconnects", opens > 0 && reconnects == opens)
        assertTrue("opens=$opens drops=$drops", drops == opens)
        // …the version was asked again (a re-check superseded in the same tick before it
        // started never reaches /health, which is fine: the newest one always does)…
        assertTrue("asks=$asks opens=$opens", asks > 1)
        // …and the backoff escalated (1, 2, 5, 10, 30 s) instead of retrying every second.
        assertTrue("opens=$opens", opens <= 8)
        // Counterfactual: with the backoff reset on every `__ready__` the socket retries each
        // second, every 1.5 s check is superseded, and this never turns SUPPORTED again.
        assertTrue("states=$states", pausedSince >= 0 && states.drop(pausedSince + 1).contains(CapabilityState.SUPPORTED))
        assertTrue(caps.current.value.version != null)
    }
}
