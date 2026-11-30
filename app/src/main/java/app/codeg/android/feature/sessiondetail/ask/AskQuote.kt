package app.codeg.android.feature.sessiondetail.ask

import app.codeg.android.core.model.ConversationSummary
import app.codeg.android.feature.sessiondetail.composer.ComposerReferenceCodec

// What an ask conversation opens with (desktop `message-quote.ts` `buildQuotedMarkdown` and
// `selection-ask-composer.tsx` `buildAskComposerText`): the selection as a Markdown quote, then
// on the next line a mention of the conversation it was selected in — the same
// `codeg://session/<id>` link the desktop's `@` panel inserts, which the agent can resolve and
// a reader can tap back through — then a space for the question.

internal object AskQuote {

    /**
     * The selection as a blockquote: CR / CRLF to `\n`; leading and trailing blank lines dropped;
     * each line's trailing whitespace dropped; a line becomes `> line`, an interior blank one a
     * bare `>` so the quote stays one. Empty when the selection shows nothing.
     */
    fun quoted(selection: String): String {
        val lines = selection.replace("\r\n", "\n").replace('\r', '\n').split('\n')
        var start = 0
        var end = lines.size
        while (start < end && lines[start].isBlank()) start += 1
        while (end > start && lines[end - 1].isBlank()) end -= 1
        if (start == end) return ""
        return lines.subList(start, end).joinToString("\n") { line ->
            val trimmed = line.trimEnd()
            if (trimmed.isEmpty()) ">" else "> $trimmed"
        }
    }

    /** The mention of the conversation asked from: `[label](codeg://session/<id>)`, label and
     *  destination escaped the way the desktop's `referenceToMarkdown` does for a session. */
    fun mention(conversationId: Int, label: String): String {
        val text = ComposerReferenceCodec.escapeMarkdownText(ComposerReferenceCodec.collapseNewlines(label.ifEmpty { "#$conversationId" }))
        val destination = ComposerReferenceCodec.escapeLinkDestination("codeg://session/$conversationId")
        return "[$text]($destination)"
    }

    /** What the ask composer opens holding: quote, newline, mention, space; just the mention
     *  and a space for a selection with nothing visible. */
    fun composerText(selection: String, conversationId: Int, label: String): String {
        val quote = quoted(selection)
        val reference = mention(conversationId, label)
        return if (quote.isEmpty()) "$reference " else "$quote\n$reference "
    }

    /** The mention's label: the conversation's title, or `#id` without one. */
    fun label(summary: ConversationSummary): String = summary.trimmedTitle?.trim() ?: "#${summary.id}"

    /** The new row's title: the first message with its links folded to their labels, as a
     *  draft's first send names its conversation. Null when nothing is left. */
    fun title(text: String): String? =
        ComposerReferenceCodec.foldLinks(text).trim().take(TITLE_MAX).trim().ifEmpty { null }

    private const val TITLE_MAX = 60
}
