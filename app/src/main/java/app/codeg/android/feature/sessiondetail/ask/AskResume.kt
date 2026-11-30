package app.codeg.android.feature.sessiondetail.ask

import app.codeg.android.core.data.AskHandoff
import app.codeg.android.core.model.ConversationDetail
import app.codeg.android.core.model.TurnRole

/** What an ask conversation's screen does with the question still waiting for it. */
internal object AskResume {
    enum class Step {
        /** The conversation shows the question arrived: nothing left to send. */
        SETTLE,

        /** A send of it was started and cut short, with no sign it arrived: back into the
         *  composer, rather than risk sending it twice. */
        RESTORE,

        /** Never tried: send it now. */
        SEND,
    }

    /**
     * Only a persisted user message proves the question arrived. The row's status proves
     * nothing: the server creates an ask row `in_progress` before anything was sent to it
     * (`conversation_service::create_inner`), and an in-flight id names no prompt of ours.
     * Admission confirmed live (the send's answer, or its `user_message` echo) settles it
     * where it happens.
     */
    fun decide(claim: AskHandoff.Claim, detail: ConversationDetail): Step = when {
        detail.turns.any { it.role == TurnRole.USER } || detail.summary.messageCount > 0 -> Step.SETTLE
        claim.attempted -> Step.RESTORE
        else -> Step.SEND
    }
}
