package app.codeg.android.core.network

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNamingStrategy

/**
 * Shared JSON coders for codeg's split-casing convention, mirroring the iOS
 * `CodegJSON`:
 *
 * - **[request]** — requests are camelCase. No naming strategy (Kotlin property
 *   names are already camelCase). `encodeDefaults = true` so non-null defaults
 *   like `declined = false` are sent; `explicitNulls = false` omits null fields
 *   (matching Swift `encodeIfPresent`).
 * - **[response]** — responses are snake_case → camelCase via
 *   [JsonNamingStrategy.SnakeCase]. Lenient + `ignoreUnknownKeys` so a newer
 *   server with extra fields never breaks a decode; `coerceInputValues` maps a
 *   stray `null` onto a non-null default.
 *
 * - **[camel]** — responses whose keys are camelCase (`list_directory_with_files`,
 *   `acp_fork`, and every response with a camelCase object nested anywhere in it).
 *   No naming strategy, so property names and `@SerialName` values are matched
 *   verbatim; a top-level snake_case key is spelled out with `@SerialName`.
 *
 * How [response]'s strategy behaves (pinned by `CodecRulesTest`; kotlinx 1.7.3
 * `JsonNamesMap.kt`):
 * - It is applied to **every** class property name *after* `@SerialName` — a
 *   `@SerialName("baseUrl")` is looked up as `base_url`, so it cannot spell a
 *   camelCase key. An already-snake_case `@SerialName("api_key_masked")` passes
 *   through unchanged.
 * - It applies to nested classes too: one camelCase object anywhere in a
 *   response means the whole response goes through [camel].
 * - `@JsonNames` alternatives are **not** transformed.
 * - Enum constants, map keys and `JsonElement` contents are not transformed.
 *
 * Enums new to the wire keep their raw string (an `Unknown(raw)` arm, see
 * `WireEnumSerializer`) rather than relying on `coerceInputValues`, which turns
 * an unknown value into the property's default and loses it on write-back.
 *
 * The hand-written decoders (`AcpEvent.fromWire`, `ContentBlock`, snapshots)
 * read raw snake_case keys directly off the parsed tree — the naming strategy
 * only affects `@Serializable` property matching, not `decodeJsonElement`.
 */
object CodegJson {
    val request: Json = Json {
        encodeDefaults = true
        explicitNulls = false
        // Default discriminator is already "type"; stated for the PromptInputBlock
        // sealed hierarchy which the server tags with `type`.
        classDiscriminator = "type"
    }

    @OptIn(ExperimentalSerializationApi::class)
    val response: Json = Json {
        namingStrategy = JsonNamingStrategy.SnakeCase
        ignoreUnknownKeys = true
        isLenient = true
        explicitNulls = false
        coerceInputValues = true
    }

    /** camelCase-wire responses: no naming strategy (see the class doc). */
    val camel: Json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
    }
}
