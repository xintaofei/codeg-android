package app.codeg.android.core.model.wire

import kotlinx.serialization.KSerializer
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder

/** A value that is a string on the wire. */
interface WireValue {
    val wire: String
}

/**
 * The serializer for a wire "enum" that must survive values this build does not know: the
 * type's [fromWire] maps a known string to its constant and anything else to an
 * `Unknown(raw)` arm, which encodes back to the same string. The rule for every enum new to
 * the wire (`AgentType` follows the same idea): never `coerceInputValues`, which turns an
 * unknown value into the property's default — so a write-back would replace what the
 * server sent with something it did not.
 *
 * ```
 * @Serializable(with = Protocol.Serializer::class)
 * sealed interface Protocol : WireValue {
 *     data object Gemini : Protocol { override val wire = "gemini" }
 *     data class Unknown(override val wire: String) : Protocol
 *     object Serializer : WireEnumSerializer<Protocol>("Protocol", { raw ->
 *         if (raw == Gemini.wire) Gemini else Unknown(raw)
 *     })
 * }
 * ```
 */
open class WireEnumSerializer<T : WireValue>(
    serialName: String,
    private val fromWire: (String) -> T,
) : KSerializer<T> {
    override val descriptor: SerialDescriptor = PrimitiveSerialDescriptor(serialName, PrimitiveKind.STRING)

    override fun serialize(encoder: Encoder, value: T) = encoder.encodeString(value.wire)

    override fun deserialize(decoder: Decoder): T = fromWire(decoder.decodeString())
}
