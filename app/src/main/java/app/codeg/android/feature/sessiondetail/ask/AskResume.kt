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

    /** A transcript turn and its index in the full transcript. */
    data class Indexed(val index: Int, val turn: MessageTurn)

    /** The loaded window's turns, by their place in the full transcript. */
    fun windowTurns(detail: ConversationDetail): List<Indexed> {
        val offset = detail.window?.offset ?: 0
        return detail.turns.mapIndexed { i, t -> Indexed(offset + i, t) }
    }

    /**
     * Settled only by a sign that THIS question — the last attempt of it, as last revised — arrived:
     * the server's in-flight prompt being that attempt, or a user message past the attempt's
     * baseline ([AskHandoff.Claim.baseline]) holding exactly what it held — its text and its very
     * images, by their data, not their count. An earlier attempt that arrived sits before the
     * baseline (and may carry another screenshot), so it proves nothing about the retry. The row's
     * status proves nothing either: the server creates every row `in_progress`
     * (`conversation_service::create_inner`). Admission confirmed live — the send's answer, or its
     * `user_message` echo — settles it where it happens, by the attempt's `clientMessageId`.
     *
     * Short of that: a question never tried in a conversation with nothing in it goes out; any
     * other comes back to the composer, for the user to send or not — never resent blind.
     */
    fun decide(claim: AskHandoff.Claim, detail: ConversationDetail, older: List<Indexed> = emptyList()): Step {
        val all = older + windowTurns(detail)
        val arrived = (claim.attemptId != null && detail.inFlightUserTurnId == claim.attemptId) || confirms(claim, all)
        return when {
            arrived -> Step.SETTLE
            !claim.attempted && all.none { it.turn.role == TurnRole.USER } && detail.summary.messageCount == 0 -> Step.SEND
            else -> Step.RESTORE
        }
    }

    /** Whether [turns] hold the last attempt: a user message past its baseline (and past the
     *  prompts this client already held there) with the same content. */
    fun confirms(claim: AskHandoff.Claim, turns: List<Indexed>): Boolean {
        val baseline = claim.baseline ?: return false
        return turns.asSequence()
            .filter { it.index >= baseline && it.turn.role == TurnRole.USER }
            .sortedBy { it.index }
            .drop(claim.priorPrompts)
            .any { sameContent(claim, it.turn) }
    }

    /** The same message: the text as the server compares it, and the same images, in order. */
    fun sameContent(claim: AskHandoff.Claim, turn: MessageTurn): Boolean {
        if (userTurnText(turn) != collapseWhitespace(claim.text)) return false
        val images = turn.blocks.filterIsInstance<ContentBlock.Image>().map { it.image.data }
        return images == claim.images.map { it.base64 }
    }

    /** One page of older history: its turns, and where it starts in the transcript. */
    data class Page(val turns: List<MessageTurn>, val offset: Int)

    /** What [searchOlder] read: the turns above the window, and whether everything an attempt
     *  could sit in was read — false when a read failed, stopped making progress, or the
     *  attempt's baseline isn't known. */
    data class Search(val turns: List<Indexed>, val complete: Boolean)

    /** Pages it reads at most before giving up (as incomplete). */
    private const val MAX_PAGES = 50

    /**
     * Page the history above the loaded window back to the last attempt's baseline — only when
     * the window alone would leave the question absent and the baseline lies above it.
     */
    suspend fun searchOlder(
        claim: AskHandoff.Claim,
        detail: ConversationDetail,
        page: suspend (beforeIndex: Int) -> Page,
    ): Search {
        if (decide(claim, detail) != Step.RESTORE) return Search(emptyList(), complete = true)
        // An attempt that never went out — or a question never tried — has nothing to find.
        val baseline = claim.baseline ?: return Search(emptyList(), complete = !claim.attempted)
        val window = detail.window ?: return Search(emptyList(), complete = true)
        if (baseline >= window.offset) return Search(emptyList(), complete = true)
        val older = ArrayList<Indexed>()
        var before = window.offset
        repeat(MAX_PAGES) {
            val next = try {
                page(before)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                return Search(older, complete = false)
            }
            if (next.turns.isEmpty() || next.offset >= before) return Search(older, complete = false)
            older.addAll(0, next.turns.mapIndexed { i, t -> Indexed(next.offset + i, t) })
            before = next.offset
            if (before <= baseline) return Search(older, complete = true)
        }
        return Search(older, complete = false)
    }
}
