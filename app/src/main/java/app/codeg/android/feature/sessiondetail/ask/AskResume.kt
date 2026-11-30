package app.codeg.android.feature.sessiondetail.ask

import app.codeg.android.core.data.AskHandoff
import app.codeg.android.core.model.ConversationDetail
import app.codeg.android.core.model.ContentBlock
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
    fun decide(claim: AskHandoff.Claim, detail: ConversationDetail): Step {
        val users = detail.turns.filter { it.role == TurnRole.USER }
        val text = collapseWhitespace(claim.text)
        val arrived = (claim.attemptId != null && detail.inFlightUserTurnId == claim.attemptId) ||
            users.any { turn ->
                userTurnText(turn) == text && turn.blocks.count { it is ContentBlock.Image } == claim.images.size
            }
        return when {
            arrived -> Step.SETTLE
            !claim.attempted && users.isEmpty() && detail.summary.messageCount == 0 -> Step.SEND
            else -> Step.RESTORE
        }
    }
}
