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
    /** An image going with the question (the composer's prepared attachment). */
    data class Image(val id: String, val base64: String, val mimeType: String)

    private class Entry(var text: String) {
        var images: List<Image> = emptyList()
        var owner: Long? = null

        /** A screen started sending it; whether the server took it is not known. */
        var attempted = false

        /** The `clientMessageId` the last send of it went out as: only that send's admission
         *  settles it — an earlier attempt arriving says nothing about this revision. */
        var attemptId: String? = null

        /** Where the transcript stood when that attempt went out (see [Claim.baseline]). */
        var baseline: Int? = null
        var priorPrompts: Int = 0
    }

    /** What a claim found: the question as last sent, its images, and whether a send of it was
     *  already started once. */
    data class Claim(
        val text: String,
        val attempted: Boolean,
        val images: List<Image> = emptyList(),
        /** The last send's `clientMessageId`, once one went out. */
        val attemptId: String? = null,
        /**
         * The transcript index the last attempt's round would start at, when it went out, and
         * the prompts already past it this client held (the session screen's turn baseline).
         * Only a user turn after those can be that attempt — an earlier attempt that did arrive
         * sits before it. Null until an attempt went out.
         */
        val baseline: Int? = null,
        val priorPrompts: Int = 0,
    )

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
        return Claim(entry.text, entry.attempted, entry.images, entry.attemptId, entry.baseline, entry.priorPrompts)
    }

    /**
     * [owner] is sending the question now, as [text] with [images] — revised, maybe, after it came
     * back to the composer. What a later claim restores is this, not what was first asked; and a
     * later claim restores rather than resends it. False when [owner] doesn't hold it (nothing
     * waits, or another screen does).
     */
    @Synchronized
    fun sending(identity: ConnectionIdentity, conversationId: Int, owner: Long, text: String, images: List<Image>): Boolean {
        val entry = pending[identity to conversationId]?.takeIf { it.owner == owner } ?: return false
        entry.text = text
        entry.images = images
        entry.attempted = true
        entry.attemptId = null
        entry.baseline = null
        entry.priorPrompts = 0
        return true
    }

    /** The send [sending] announced goes out as [clientMessageId], with the transcript at
     *  [baseline] past [priorPrompts] prompts of this client's. */
    @Synchronized
    fun attempt(identity: ConnectionIdentity, conversationId: Int, owner: Long, clientMessageId: String, baseline: Int, priorPrompts: Int) {
        val entry = pending[identity to conversationId]?.takeIf { it.owner == owner } ?: return
        entry.attemptId = clientMessageId
        entry.baseline = baseline
        entry.priorPrompts = priorPrompts
    }

    /** The send [clientMessageId] was taken (its answer, or its `user_message` echo): done — but
     *  only when it is the last attempt; an older one arriving leaves the revision waiting. */
    @Synchronized
    fun settle(identity: ConnectionIdentity, conversationId: Int, clientMessageId: String) {
        val key = identity to conversationId
        if (pending[key]?.attemptId == clientMessageId) pending.remove(key)
    }

    /** The conversation shows this very question arrived ([app.codeg.android.feature.sessiondetail.ask.AskResume]): done. */
    @Synchronized
    fun drop(identity: ConnectionIdentity, conversationId: Int) {
        pending.remove(identity to conversationId)
    }

    /** [owner]'s screen is gone: whatever it held can be claimed again. */
    @Synchronized
    fun release(owner: Long) {
        for (entry in pending.values) if (entry.owner == owner) entry.owner = null
    }
}
