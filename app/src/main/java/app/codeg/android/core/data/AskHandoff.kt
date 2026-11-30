package app.codeg.android.core.data

import javax.inject.Inject
import javax.inject.Singleton

/**
 * An ask conversation's first message, between the screen that created the row and the screen
 * that opens it and sends it there (desktop: the drawer's first send). Held in memory, by server
 * identity and conversation id, until the server has taken a prompt in that conversation
 * ([settle]) — not merely until a screen picked it up: leaving the screen while it connects
 * cancels the send, and the question must still be there when the conversation is opened again.
 *
 * One screen at a time holds it ([claim]): two screens on one conversation never both send it.
 * A screen that goes away hands it back ([release]).
 */
@Singleton
class AskHandoff @Inject constructor() {
    private class Entry(val text: String) {
        var owner: Long? = null

        /** A screen started sending it; whether the server took it is not known. */
        var attempted = false
    }

    /** What a claim found: the question, and whether a send of it was already started once. */
    data class Claim(val text: String, val attempted: Boolean)

    private val pending = HashMap<Pair<ConnectionIdentity, Int>, Entry>()
    private var owners = 0L

    @Synchronized
    fun newOwner(): Long = ++owners

    @Synchronized
    fun put(identity: ConnectionIdentity, conversationId: Int, text: String) {
        pending[identity to conversationId] = Entry(text)
    }

    /** The question waiting in [conversationId] on [identity], for [owner] — null when there is
     *  none, or another screen holds it. */
    @Synchronized
    fun claim(identity: ConnectionIdentity, conversationId: Int, owner: Long): Claim? {
        val entry = pending[identity to conversationId] ?: return null
        if (entry.owner != null && entry.owner != owner) return null
        entry.owner = owner
        return Claim(entry.text, entry.attempted)
    }

    /** [owner] is sending it now: a later claim is told so, and restores it rather than resend. */
    @Synchronized
    fun markAttempted(identity: ConnectionIdentity, conversationId: Int, owner: Long) {
        pending[identity to conversationId]?.takeIf { it.owner == owner }?.attempted = true
    }

    /** The server took a prompt in [conversationId] (or the conversation shows it did): done. */
    @Synchronized
    fun settle(identity: ConnectionIdentity, conversationId: Int) {
        pending.remove(identity to conversationId)
    }

    /** [owner]'s screen is gone: whatever it held can be claimed again. */
    @Synchronized
    fun release(owner: Long) {
        for (entry in pending.values) if (entry.owner == owner) entry.owner = null
    }
}
