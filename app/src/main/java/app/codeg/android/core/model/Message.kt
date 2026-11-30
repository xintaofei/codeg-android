package app.codeg.android.core.model

import app.codeg.android.core.model.wire.InstantSerializer
import app.codeg.android.core.model.wire.nonEmptyString
import app.codeg.android.core.model.wire.objectOrNull
import app.codeg.android.core.model.wire.stringOrNull
import app.codeg.android.core.model.wire.boolOrNull
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.buildClassSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import java.time.Instant

/** Role of a rendered turn (Rust `TurnRole`). Unknown → [SYSTEM]. */
@Serializable(with = TurnRole.TurnRoleSerializer::class)
enum class TurnRole(val wire: String) {
    USER("user"),
    ASSISTANT("assistant"),
    SYSTEM("system");

    companion object {
        fun fromWire(raw: String): TurnRole =
            entries.firstOrNull { it.wire == raw } ?: SYSTEM
    }

    object TurnRoleSerializer : KSerializer<TurnRole> {
        override val descriptor =
            kotlinx.serialization.descriptors.PrimitiveSerialDescriptor(
                "com.codeg.TurnRole",
                kotlinx.serialization.descriptors.PrimitiveKind.STRING,
            )

        override fun serialize(encoder: Encoder, value: TurnRole) =
            encoder.encodeString(value.wire)

        override fun deserialize(decoder: Decoder): TurnRole =
            fromWire(decoder.decodeString())
    }
}

/** Token usage for a single turn (Rust `TurnUsage`). */
@Serializable
data class TurnUsage(
    val inputTokens: Int = 0,
    val outputTokens: Int = 0,
    val cacheCreationInputTokens: Int = 0,
    val cacheReadInputTokens: Int = 0,
) {
    val total: Int
        get() = inputTokens + outputTokens + cacheCreationInputTokens + cacheReadInputTokens
}

/** Inline image payload (Rust `ImageData`). */
@Serializable
data class ImageData(
    val data: String,
    val mimeType: String = "image/png",
    val uri: String? = null,
)

/**
 * A polymorphic block of message content (Rust `ContentBlock`, internally
 * tagged by `type`). Decode-only. Unknown future variants decode to [Unknown]
 * instead of throwing.
 *
 * Decoded by hand from the raw JSON object (snake_case wire keys), mirroring the
 * iOS `init(from:)`. The custom [ContentBlockSerializer] lets `MessageTurn`
 * stay a normal `@Serializable`.
 */
@Serializable(with = ContentBlock.ContentBlockSerializer::class)
sealed interface ContentBlock {
    data class Text(val text: String) : ContentBlock
    data class Thinking(val text: String) : ContentBlock
    data class Image(val image: ImageData) : ContentBlock
    data class ImageGeneration(val revisedPrompt: String?, val image: ImageData?) : ContentBlock
    /**
     * [meta] is the ACP extensibility metadata the agent stamped on the call — an
     * opaque pass-through (the convention is agent-defined). Read today by the
     * context-compaction detector and Grok's plan-mode tool resolution.
     */
    data class ToolUse(
        val id: String?,
        val name: String,
        val inputPreview: String?,
        val meta: JsonObject? = null,
        /**
         * The ACP `kind` of a call this client watched run, when its streamed reply is kept
         * in place of the transcript's copy (a local hand-off): [name] is then its live
         * title, and the card classifies as it did live. Null for the transcript's own
         * calls, which carry the tool's name and no kind.
         */
        val liveKind: String? = null,
    ) : ContentBlock
    data class ToolResult(val id: String?, val outputPreview: String?, val isError: Boolean) : ContentBlock
    /**
     * The turn FAILED, in the agent's own words ("API Error: 503 …"). Never agent prose:
     * the server's parsers put it alone in a [TurnRole.SYSTEM] turn that closes the failed
     * round (Rust `ContentBlock::TurnError`, `parsers::turn_error_message`), so a reopened
     * session still shows why the round stopped.
     */
    data class TurnError(val message: String) : ContentBlock
    data class Unknown(val type: String) : ContentBlock

    companion object {
        fun fromWire(obj: JsonObject): ContentBlock {
            return when (val type = obj.stringOrNull("type") ?: "") {
                "text" -> Text(obj.stringOrNull("text").orEmpty())
                "thinking" -> Thinking(obj.stringOrNull("text").orEmpty())
                "image" -> Image(
                    ImageData(
                        data = obj.stringOrNull("data").orEmpty(),
                        mimeType = obj.stringOrNull("mime_type") ?: "image/png",
                        uri = obj.stringOrNull("uri"),
                    ),
                )
                "image_generation" -> ImageGeneration(
                    revisedPrompt = obj.stringOrNull("revised_prompt"),
                    image = obj.objectOrNull("image")?.let {
                        ImageData(
                            data = it.stringOrNull("data").orEmpty(),
                            mimeType = it.stringOrNull("mime_type") ?: "image/png",
                            uri = it.stringOrNull("uri"),
                        )
                    },
                )
                "tool_use" -> ToolUse(
                    id = obj.stringOrNull("tool_use_id"),
                    name = obj.nonEmptyString("tool_name") ?: "tool",
                    inputPreview = obj.stringOrNull("input_preview"),
                    meta = obj.objectOrNull("meta"),
                )
                "tool_result" -> ToolResult(
                    id = obj.stringOrNull("tool_use_id"),
                    outputPreview = obj.stringOrNull("output_preview"),
                    isError = obj.boolOrNull("is_error") ?: false,
                )
                "turn_error" -> TurnError(obj.stringOrNull("message").orEmpty())
                else -> Unknown(type)
            }
        }
    }

    object ContentBlockSerializer : KSerializer<ContentBlock> {
        override val descriptor: SerialDescriptor =
            buildClassSerialDescriptor("com.codeg.ContentBlock")

        override fun deserialize(decoder: Decoder): ContentBlock {
            val input = decoder as? JsonDecoder
                ?: error("ContentBlock can only be decoded from JSON")
            return fromWire(input.decodeJsonElement().jsonObject)
        }

        override fun serialize(encoder: Encoder, value: ContentBlock) {
            throw UnsupportedOperationException("ContentBlock is decode-only")
        }
    }
}

/** One turn in a conversation transcript (Rust `MessageTurn`). */
@Serializable
data class MessageTurn(
    val id: String,
    val role: TurnRole,
    val blocks: List<ContentBlock> = emptyList(),
    @Serializable(with = InstantSerializer::class)
    val timestamp: Instant,
    val usage: TurnUsage? = null,
    val durationMs: Int? = null,
    val model: String? = null,
    @Serializable(with = InstantSerializer::class)
    val completedAt: Instant? = null,
    /**
     * The id the AGENT knows this turn's message by (`agent_message_id`, server ≥ 0.49). On a
     * USER turn it names the turn as a rewind point — what "edit and resend" cuts the agent's
     * session at (Claude's prompt record uuid, Codex's turn id); absent on a user message that
     * opens no turn of its own, and on one this client just sent until a read places it
     * ([app.codeg.android.feature.sessiondetail.turnMetadataPatches]).
     */
    val agentMessageId: String? = null,
    /**
     * Client-only: the transcript's name (`turn-N`) for a turn this client folded in itself
     * (`live-…`), once a metadata read could place it — what "Fork from here" names. Read a
     * fork point as `sourceTurnId ?: id`.
     */
    @kotlinx.serialization.Transient
    val sourceTurnId: String? = null,
)

/**
 * A failed round's closing record: a system turn made only of [ContentBlock.TurnError]
 * (`parsers::message_turn_count` excludes exactly this shape from the message count).
 * It ends a round just as an assistant reply does.
 */
val MessageTurn.isTurnErrorRecord: Boolean
    get() = role == TurnRole.SYSTEM && blocks.isNotEmpty() && blocks.all { it is ContentBlock.TurnError }

/** The turn's failure messages, blank ones dropped. */
val MessageTurn.turnErrors: List<String>
    get() = blocks.mapNotNull { (it as? ContentBlock.TurnError)?.message?.trim()?.takeIf(String::isNotEmpty) }
