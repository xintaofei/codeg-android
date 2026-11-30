package app.codeg.android.feature.sessiondetail.ask

import app.codeg.android.core.data.Capabilities
import app.codeg.android.core.data.ConnectionIdentity
import app.codeg.android.core.data.ServerFeature

/** Whether a session screen offers Ask conversations (sync plan §2.1). */
internal object AskGate {
    /**
     * Only for the server the screen was loaded for ([screen]) while it is the selected one, and
     * only once it is known to have them: ≥ 0.49, with no codeg 501 on their routes — that closes
     * the entry in place; a proxy's bare 501 does not. Off while the version is unknown (a
     * create is a gated write), and below 0.49 the routes don't exist.
     */
    fun offered(caps: Capabilities, screen: ConnectionIdentity?): Boolean =
        screen != null && caps.identity == screen && caps.isSupported(ServerFeature.ASK_SESSIONS)
}
