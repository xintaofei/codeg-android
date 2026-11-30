package app.codeg.android.feature.sessiondetail

import app.codeg.android.core.model.ContentBlock
import app.codeg.android.core.model.MessageTurn
import app.codeg.android.core.model.PromptInputBlock
import app.codeg.android.core.model.RewindTargetBody
import app.codeg.android.core.model.TurnRole
import app.codeg.android.core.model.TurnWindowState

// "Edit and resend" a sent message (codeg 0.49 `handleEditUserTurn`): the edited text goes out as
// a prompt carrying a `rewind` target, and the server cuts the agent's session back to just
// before the message and admits the prompt in its place, in one step.
//
// The one thing that decides whether a server can do it is the CONNECTION's own report,
// `rewind_supported` — never the version: an older server ignores `rewind` and would send the
// edit as a brand-new message, with everything after the original left standing. So a prompt
// carries `rewind` only on the connection that reported it ([RewindGate]), checked again right
// before it goes out ([EditResend.plan]).

/**
 * Which connection reported `rewind_supported: true` — the evidence an edit is sent on. Held
 * for ONE connection: another connection's word says nothing about this one, and a connection
 * that ended took its agent's capability with it.
 *
 * - A `rewind_supported` event is the attached connection's current word, either way.
 * - A snapshot is the connection's whole state: it replaces what was held for it (the server
 *   omits the key when false, and an older server never sends it).
 * - Cleared when the connection is forgotten, gone, or its agent process ends.
 */
internal class RewindGate {
    /** The connection the evidence is for, or null when there is none. */
    var connection: String? = null
        private set

    fun onEvent(connection: String?, supported: Boolean) {
        if (connection == null) return
        if (supported) {
            this.connection = connection
        } else if (this.connection == connection) {
            this.connection = null
        }
    }

    /** A snapshot of [connection]: the stream is on it now, so whatever was held — for it or
     *  for a connection left behind — gives way to what the snapshot says. */
    fun onSnapshot(connection: String?, supported: Boolean) {
        this.connection = connection?.takeIf { supported }
    }

    fun clear() {
        connection = null
    }

    /** Whether an edit may go out on [connection]. */
    fun allows(connection: String?): Boolean = connection != null && this.connection == connection
}

/**
 * The edit on its way, by the `clientMessageId` the server stamps on its `user_message`: that
 * echo proves the server took the edit whatever its HTTP answer says — a lost answer is not a
 * failed edit, and retrying it would run the replacement twice.
 *
 * Kept after an answer that may have been lost (the echo can still come); forgotten once the
 * outcome is certain.
 */
internal class EditEcho {
    private var awaiting: Pair<String, String>? = null
    private var landed: String? = null

    /** An edit of [agentMessageId] goes out as [clientMessageId]. */
    fun expect(clientMessageId: String, agentMessageId: String) {
        awaiting = clientMessageId to agentMessageId
    }

    /** The edit's outcome is certain (sent, refused, busy): no echo is waited for. */
    fun forget(clientMessageId: String) {
        if (awaiting?.first == clientMessageId) awaiting = null
    }

    /** A `user_message` arrived: the agent id of the message an edit replaced, when it is that
     *  edit's echo. */
    fun onUserMessage(messageId: String?): String? {
        val (clientId, agentId) = awaiting ?: return null
        if (messageId != clientId) return null
        awaiting = null
        landed = clientId
        return agentId
    }

    /** Whether [clientMessageId]'s echo arrived. */
    fun landed(clientMessageId: String): Boolean = landed == clientMessageId
}

/** Why a user message offers an edit, or how it can't be one. */
enum class EditEligibility {
    EDITABLE,

    /**
     * Its images were not stored with their data (U10). The edit would have to drop them, and
     * silently dropping a user's attachment is not an edit — so it isn't offered; the menu
     * says why instead.
     */
    IMAGES_NOT_STORED,
}

/** Why an edit was not sent. Each maps to the line the edit sheet shows. */
enum class EditRefusal {
    /** The connection has not reported `rewind_supported` (or it is gone, or the stream is
     *  not attached to it right now). */
    UNSUPPORTED,

    /** A turn is running, or a send, move or fork is on its way. */
    BUSY,

    /** Messages wait in the queue: they would go out on the cut history ahead of the edit. */
    QUEUED,

    /** Not a message that can be edited (any more): the first one, one with no agent id. */
    NOT_EDITABLE,

    IMAGES_NOT_STORED,

    EMPTY,
}

/** What [EditResend.plan] decided. */
internal sealed interface EditPlan {
    /** Send [blocks] on [connectionId] with [rewind]. */
    data class Send(
        val connectionId: String,
        val blocks: List<PromptInputBlock>,
        val rewind: RewindTargetBody,
    ) : EditPlan

    data class Refuse(val reason: EditRefusal) : EditPlan
}

/**
 * The transcript as an edit leaves it: the edited message and everything after it gone. A
 * message in the server's window cuts the window there and drops every local turn; a local one
 * (this client's hand-off) cuts the local turns and keeps the batch where it starts.
 *
 * [baseline] and [priorPrompts] are where the edited message's round starts — what the reads
 * after it count from ([SessionDetailViewModel]'s `turnBaseline`).
 */
internal data class EditCut(
    val turns: List<MessageTurn>,
    val localTurns: List<MessageTurn>,
    val window: TurnWindowState?,
    /** Whether the local batch stays pinned (a local cut); false clears it. */
    val keepsBatch: Boolean,
    val baseline: Int,
    val priorPrompts: Int,
)

internal object EditResend {

    /**
     * Whether this screen offers "Edit message" at all: the connection it sends on reported
     * `rewind_supported` ([rewindSupported], false with no connection — a v0.48 server never
     * reports it), on a saved conversation that is not a delegated sub-session's view.
     */
    fun offersEdit(rewindSupported: Boolean, summary: app.codeg.android.core.model.ConversationSummary?): Boolean =
        rewindSupported && summary != null && (summary.parentId == null || summary.isAsk)

    /**
     * The conversation's first user message — the one no rewind can reach (both adapters
     * refuse it). Only knowable while the window starts at the top: a paged window's first
     * user turn is not the conversation's, and then none is excluded (the server refuses the
     * real first one as `unavailable`). Web `firstUserTurnId`.
     */
    fun firstUserTurnId(window: TurnWindowState?, turns: List<MessageTurn>, localTurns: List<MessageTurn>): String? {
        if (window != null && window.offset > 0) return null
        return (turns.asSequence() + localTurns.asSequence()).firstOrNull { it.role == TurnRole.USER }?.id
    }

    /**
     * Whether [turn] offers an edit, and how (web `isEditableUserTurn`, plus U10): a user turn
     * with the agent's id for it, not the conversation's first. Null: no edit entry at all.
     */
    fun eligibility(turn: MessageTurn, firstUserTurnId: String?): EditEligibility? {
        if (turn.role != TurnRole.USER) return null
        if (turn.id == firstUserTurnId) return null
        if (turn.agentMessageId.isNullOrBlank()) return null
        return if (imagesStored(turn)) EditEligibility.EDITABLE else EditEligibility.IMAGES_NOT_STORED
    }

    /** Every user turn shown that offers an edit, by id — what the bubbles' menus read. */
    fun editableTurns(
        window: TurnWindowState?,
        turns: List<MessageTurn>,
        localTurns: List<MessageTurn>,
    ): Map<String, EditEligibility> {
        val first = firstUserTurnId(window, turns, localTurns)
        val out = HashMap<String, EditEligibility>()
        for (turn in turns.asSequence() + localTurns.asSequence()) {
            eligibility(turn, first)?.let { out[turn.id] = it }
        }
        return out
    }

    /** The user turn the agent knows as [agentMessageId] — what an edit is bound to. */
    fun findByAgentId(turns: List<MessageTurn>, localTurns: List<MessageTurn>, agentMessageId: String): MessageTurn? =
        (turns.asSequence() + localTurns.asSequence())
            .firstOrNull { it.role == TurnRole.USER && it.agentMessageId == agentMessageId }

    /** Whether every image of [turn] came with its data: it is resent with the edit. */
    private fun imagesStored(turn: MessageTurn): Boolean =
        turn.blocks.all { it !is ContentBlock.Image || it.image.data.isNotBlank() }

    /** The ORIGINAL message's text as `rewind.text`: its text blocks joined with a newline
     *  (the server collapses whitespace before comparing). */
    fun originalText(turn: MessageTurn): String =
        turn.blocks.filterIsInstance<ContentBlock.Text>().joinToString("\n") { it.text }

    /** What the edit sheet opens holding: the message's text. */
    fun editableText(turn: MessageTurn): String = originalText(turn).trim()

    /** How many images go out again with the edit. */
    fun imageCount(turn: MessageTurn): Int = turn.blocks.count { it is ContentBlock.Image }

    /** The edited prompt: the new text, then the original message's images (web: the editor
     *  edits only the text). */
    fun promptBlocks(turn: MessageTurn, newText: String): List<PromptInputBlock> = buildList {
        add(PromptInputBlock.Text(newText))
        turn.blocks.forEach { b ->
            if (b is ContentBlock.Image) add(PromptInputBlock.Image(b.image.data, b.image.mimeType, b.image.uri))
        }
    }

    /** The optimistic turn shown for the edit while it goes out. */
    fun optimisticBlocks(turn: MessageTurn, newText: String): List<ContentBlock> = buildList {
        add(ContentBlock.Text(newText))
        turn.blocks.forEach { if (it is ContentBlock.Image) add(it) }
    }

    /**
     * Whether an edit of [turn] to [newText] may go out now, and on what. Refuses — and so
     * sends nothing, `rewind` least of all — unless [rewindConnection] (the connection that
     * reported `rewind_supported`) IS [connectionId], the connection the prompt would go to,
     * and the stream is attached to it right now.
     */
    fun plan(
        turn: MessageTurn?,
        firstUserTurnId: String?,
        newText: String,
        connectionId: String?,
        rewindConnection: String?,
        streamAttached: Boolean,
        busy: Boolean,
        queued: Boolean,
        conversationId: Int?,
    ): EditPlan {
        val text = newText.trim()
        if (connectionId == null || conversationId == null || rewindConnection != connectionId || !streamAttached) {
            return EditPlan.Refuse(EditRefusal.UNSUPPORTED)
        }
        if (busy) return EditPlan.Refuse(EditRefusal.BUSY)
        if (queued) return EditPlan.Refuse(EditRefusal.QUEUED)
        val target = turn ?: return EditPlan.Refuse(EditRefusal.NOT_EDITABLE)
        when (eligibility(target, firstUserTurnId)) {
            null -> return EditPlan.Refuse(EditRefusal.NOT_EDITABLE)
            EditEligibility.IMAGES_NOT_STORED -> return EditPlan.Refuse(EditRefusal.IMAGES_NOT_STORED)
            EditEligibility.EDITABLE -> Unit
        }
        if (text.isEmpty()) return EditPlan.Refuse(EditRefusal.EMPTY)
        val agentMessageId = target.agentMessageId ?: return EditPlan.Refuse(EditRefusal.NOT_EDITABLE)
        return EditPlan.Send(
            connectionId = connectionId,
            blocks = promptBlocks(target, text),
            rewind = RewindTargetBody(agentMessageId = agentMessageId, text = originalText(target)),
        )
    }

    /**
     * Cut the transcript at [turnId]: it and everything after it go. Null when the turn is not
     * shown (a reload moved it out from under the edit).
     */
    fun cut(
        turns: List<MessageTurn>,
        localTurns: List<MessageTurn>,
        window: TurnWindowState?,
        batchStart: Int?,
        turnId: String,
    ): EditCut? {
        val inWindow = turns.indexOfFirst { it.id == turnId }
        if (inWindow >= 0) {
            val offset = window?.offset ?: 0
            val kept = turns.subList(0, inWindow).toList()
            return EditCut(
                turns = kept,
                localTurns = emptyList(),
                // The server's transcript ends here once the session is cut; a later read counts
                // from it.
                window = window?.copy(total = offset + inWindow),
                keepsBatch = false,
                baseline = offset + inWindow,
                priorPrompts = 0,
            )
        }
        val inLocal = localTurns.indexOfFirst { it.id == turnId }
        if (inLocal < 0) return null
        val keptLocal = localTurns.subList(0, inLocal).toList()
        return EditCut(
            turns = turns,
            localTurns = keptLocal,
            window = window,
            keepsBatch = true,
            baseline = batchStart ?: loadedEnd(window, turns),
            priorPrompts = promptCount(keptLocal),
        )
    }
}

/** How an edit ended, for the edit sheet. Anything but [Sent] keeps the sheet open, with the
 *  user's text. */
sealed interface EditOutcome {
    data object Sent : EditOutcome

    /** Never sent; see [EditRefusal]. */
    data class Refused(val reason: EditRefusal) : EditOutcome

    /** The agent declined the rewind: nothing changed. [reason] is its word for why. */
    data class Declined(val reason: String) : EditOutcome

    /** A turn started first (409): nothing changed. */
    data object Busy : EditOutcome

    data class Failed(val message: String) : EditOutcome
}
