package app.codeg.android.feature.settings

import app.codeg.android.core.data.Capabilities
import app.codeg.android.core.data.CapabilitySnapshot
import app.codeg.android.core.data.ConnectionChangedException
import app.codeg.android.core.data.ServerCapabilities
import app.codeg.android.core.data.ServerConnection
import app.codeg.android.core.data.ServerFeature
import app.codeg.android.core.network.CodegClient

/** One server session a panel is open under: what was known when it began
 *  ([CapabilitySnapshot]) and a client for exactly that connection. */
class PanelSession(val snapshot: CapabilitySnapshot, val client: CodegClient) {
    /** The server session number ([app.codeg.android.core.data.Capabilities.session]). */
    val number: Long get() = snapshot.capabilities.session
}

/**
 * Which server session a self-contained agent panel belongs to — the provider page's rule
 * (`ProviderPage`): a session is one connection with one confirmed version, named by the
 * number [ServerCapabilities] bumps on every change of either (A → B → A included). A panel's
 * rows, form and pending operations belong to the session they were loaded under; a request
 * takes its client from that session, and its answer is applied only while the session is
 * still the server's current one.
 */
class PanelSessions(
    private val capabilities: ServerCapabilities,
    private val clientFor: (ServerConnection) -> CodegClient,
) {
    private val lock = Any()
    private var current: PanelSession? = null

    /** A move from one session to another (either may be null: no server). */
    class Change(val previous: PanelSession?, val now: PanelSession?)

    /** Follow the server's session: a [Change] when it moved since the last call, else null. */
    fun sync(): Change? = synchronized(lock) {
        val snapshot = capabilities.snapshot()
        val number = snapshot?.capabilities?.session ?: capabilities.current.value.session
        val had = current
        if (had != null && snapshot != null && had.number == number) return null
        if (had == null && snapshot == null) return null
        current = snapshot?.let { PanelSession(it, clientFor(it.connection)) }
        Change(had, current)
    }

    /** The session now, while it is the server's current one. */
    fun live(): PanelSession? = synchronized(lock) { current }?.takeIf(::isLive)

    /** [live], or [ConnectionChangedException]. */
    fun require(): PanelSession = live() ?: throw ConnectionChangedException()

    /** [s] is still this panel's session and the server's current one. */
    fun isLive(s: PanelSession): Boolean =
        synchronized(lock) { current === s } && capabilities.isCurrentSession(s.number) && capabilities.isCurrent(s.snapshot)

    /** Throws [ConnectionChangedException] unless [s] [isLive]. */
    fun ensureLive(s: PanelSession) {
        if (!isLive(s)) throw ConnectionChangedException()
    }
}

/**
 * Whether a panel SHOWS what [feature] gates: the version last confirmed for this connection is
 * at least its threshold (and not below the minimum). Unlike [Capabilities.state] it holds while
 * that version is being re-checked after a drop or a return to the foreground, so an open form
 * (or a sign-in waiting for its code) is not torn down by a reconnect — its writes still pause
 * then, since they go through [ServerCapabilities.gatedWrite].
 */
fun Capabilities.shownAtLeast(feature: ServerFeature): Boolean {
    val v = version ?: return false
    if (isBelowMinimum) return false
    return feature.since?.let { v >= it } ?: true
}

/**
 * What a self-contained panel's save would overwrite that changed elsewhere since the panel
 * opened. A save asks once, naming every one of them, and goes ahead only with each approved
 * (a later save that finds a new one asks again).
 */
enum class SaveConflict {
    /** The model-provider binding. */
    BINDING,

    /** Antigravity's Google auth method and credentials. */
    GOOGLE,

    /** DeepSeek's key and endpoint (one pair). */
    ENDPOINT,
}
