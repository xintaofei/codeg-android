package app.codeg.android.core.data

import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * An ask conversation's first message, between the screen that created the row and the screen
 * that opens it and sends it there (desktop: the drawer's first send). Held in memory, by server
 * identity and conversation id: only the screen of that conversation on that server takes it,
 * once — on a failed send it lands in that screen's composer, as any failed first send does.
 */
@Singleton
class AskHandoff @Inject constructor() {
    private val pending = ConcurrentHashMap<Pair<ConnectionIdentity, Int>, String>()

    fun put(identity: ConnectionIdentity, conversationId: Int, text: String) {
        pending[identity to conversationId] = text
    }

    /** The message waiting for [conversationId] on [identity], handed over once. */
    fun take(identity: ConnectionIdentity, conversationId: Int): String? = pending.remove(identity to conversationId)
}
