package app.codeg.android.feature.sessiondetail.ask

import app.codeg.android.core.data.AskHandoff
import app.codeg.android.core.model.ConversationDetail
import app.codeg.android.core.model.ContentBlock
import app.codeg.android.core.model.MessageTurn
import app.codeg.android.core.model.TurnRole
import app.codeg.android.feature.sessiondetail.collapseWhitespace
import app.codeg.android.feature.sessiondetail.userTurnText

/** What an ask conversation's screen does with the question still waiting for it. */
internal object AskResume {
    enum class Step {
        /** The conversation shows this question, as last sent, arrived: nothing left to send. */
        SETTLE,

        /** Tried before (or the conversation already holds other prompts), with no sign this
         *  revision arrived: back into the composer, rather than risk sending it twice. */
        RESTORE,

        /** Never tried: send it now. */
        SEND,
    }

    /**
     * Settled only by a sign that THIS question — the last attempt of it, as last revised — arrived:
     * the server's in-flight prompt being that attempt, or a persisted user message saying what it
     * says, with as many images. Another prompt in the transcript (an earlier attempt whose
     * admission a dropped answer hid, then revised) proves nothing about the revision. The row's
     * status proves nothing either: the server creates every row `in_progress`
     * (`conversation_service::create_inner`). Admission confirmed live — the send's answer, or its
     * `user_message` echo — settles it where it happens, by the attempt's `clientMessageId`.
     *
     * Short of that: a question never tried in a conversation with nothing in it goes out; any
     * other comes back to the composer, for the user to send or not — never resent blind.
     */
    fun decide(claim: AskHandoff.Claim, detail: ConversationDetail, older: List<MessageTurn> = emptyList()): Step {
        val users = (older + detail.turns).filter { it.role == TurnRole.USER }
        val arrived = (claim.attemptId != null && detail.inFlightUserTurnId == claim.attemptId) || holds(claim, users)
        return when {
            arrived -> Step.SETTLE
            !claim.attempted && users.isEmpty() && detail.summary.messageCount == 0 -> Step.SEND
            else -> Step.RESTORE
        }
    }

    /** Whether [turns] hold a user message saying what [claim] says, with as many images. */
    fun holds(claim: AskHandoff.Claim, turns: List<MessageTurn>): Boolean {
        val text = collapseWhitespace(claim.text)
        return turns.any { turn ->
            turn.role == TurnRole.USER && userTurnText(turn) == text &&
                turn.blocks.count { it is ContentBlock.Image } == claim.images.size
        }
    }

    /** One page of older history: its turns, and where it starts in the transcript. */
    data class Page(val turns: List<MessageTurn>, val offset: Int)

    /** What [searchOlder] read: the turns above the window, oldest first, and whether it got to
     *  the top (or found the question) — false when a read failed or stopped making progress. */
    data class Search(val turns: List<MessageTurn>, val complete: Boolean)

    /** Pages it reads at most before giving up (as incomplete). */
    private const val MAX_PAGES = 50

    /**
     * Page the history above the loaded window until the question shows up or the top is
     * reached — only when the window alone would leave it absent and there is history above.
     */
    suspend fun searchOlder(
        claim: AskHandoff.Claim,
        detail: ConversationDetail,
        page: suspend (beforeIndex: Int) -> Page,
    ): Search {
        val window = detail.window ?: return Search(emptyList(), complete = true)
        if (!window.hasOlder || decide(claim, detail) != Step.RESTORE) return Search(emptyList(), complete = true)
        val older = ArrayList<MessageTurn>()
        var before = window.offset
        repeat(MAX_PAGES) {
            val next = try {
                page(before)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                return Search(older, complete = false)
            }
            older.addAll(0, next.turns)
            if (holds(claim, next.turns)) return Search(older, complete = true)
            if (next.offset >= before || next.turns.isEmpty()) return Search(older, complete = next.offset <= 0)
            before = next.offset
            if (before <= 0) return Search(older, complete = true)
        }
        return Search(older, complete = false)
    }
}
