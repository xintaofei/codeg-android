package app.codeg.android.core.network

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * Typed failure surface for the HTTP client, mirroring the iOS `APIError`.
 * Thrown by [CodegClient]; the UI layer maps these to user-facing messages.
 */
sealed class ApiError(message: String) : Exception(message) {
    /** A network/transport failure (no HTTP response, DNS, TLS, timeout). */
    data class Transport(val detail: String) : ApiError(detail)

    /** HTTP 401 — the token is missing or rejected. */
    data object Unauthorized : ApiError("Invalid or missing token")

    /**
     * `turn_in_progress`, or an HTTP 409 that is not `already_exists` — a turn is already
     * running on the connection. A 409 `already_exists` (e.g. a skill id that is taken) is a
     * [Server] error like any other.
     */
    data object TurnInProgress : ApiError("A turn is already in progress")

    /**
     * Any other non-2xx, with the server's error envelope if present
     * (`{code, message, detail?, i18n_key?, i18n_params?}`, `app_error.rs`).
     *
     * - [code] is the coarse class (`invalid_input`, `already_exists`, `database_error`, …).
     * - [detail] is where the real cause often is: every work-task refusal is a 500
     *   `database_error` whose `message` is only "Database operation failed".
     * - [reason] is `i18n_params.code`, the stable code the skills/MCP engines stamp on an
     *   error (`id_taken`, `acknowledgement_required`, …); [reasonDetail] is
     *   `i18n_params.detail` (a path, or the agents an action reaches).
     */
    data class Server(
        val status: Int,
        val code: String?,
        val serverMessage: String,
        val detail: String? = null,
        val reason: String? = null,
        val reasonDetail: String? = null,
        val i18nKey: String? = null,
        /** The body as sent when it was not codeg's JSON envelope (axum's plain-text 422 for a
         *  request body it could not deserialize, a proxy's page); null otherwise. */
        val rawBody: String? = null,
    ) : ApiError(serverMessage)

    /** The response body could not be decoded into the expected shape. */
    data class Decoding(val detail: String) : ApiError(detail)
}

/**
 * Error envelope returned by the server on non-2xx (`{code, message, detail?, i18n_key?,
 * i18n_params?}`). Read off the parsed tree by the raw wire keys rather than through the
 * response decoder, whose snake_case naming strategy would have to round-trip names like
 * `i18n_params` through a camelCase property — the tree has no such question.
 */
data class ServerError(
    val code: String? = null,
    val message: String? = null,
    val detail: String? = null,
    val i18nKey: String? = null,
    /** `i18n_params.code`: the stable code of a skills/MCP engine refusal. */
    val reason: String? = null,
    /** `i18n_params.detail`. */
    val reasonDetail: String? = null,
) {
    companion object {
        private val tree = Json { isLenient = true }

        /** The envelope in [body], or null when it is not a JSON object (a proxy's HTML
         *  page, an empty body). Wrong-typed fields read as null. */
        fun parse(body: String): ServerError? {
            val root = runCatching { tree.parseToJsonElement(body) }.getOrNull() as? JsonObject
                ?: return null
            val params = root["i18n_params"] as? JsonObject
            return ServerError(
                code = root.string("code"),
                message = root.string("message"),
                detail = root.string("detail"),
                i18nKey = root.string("i18n_key"),
                reason = params?.string("code"),
                reasonDetail = params?.string("detail"),
            )
        }

        private fun JsonObject.string(key: String): String? =
            (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
    }
}

/**
 * The route does not exist on this server: HTTP 501 **and** the codeg envelope's
 * `not_implemented` code (`router.rs` `api_not_found`). Both are required — a reverse proxy
 * or gateway answering a bare 501 is an ordinary failure, and a `not_implemented` code on any
 * other status is not codeg's missing-route answer. Only this may downgrade a capability
 * ([app.codeg.android.core.data.ServerCapabilities.markUnsupported]); it is never retried.
 */
val ApiError.isNotImplemented: Boolean
    get() = this is ApiError.Server && status == 501 && code == "not_implemented"

/** [ApiError.isNotImplemented] for any throwable. */
val Throwable.isNotImplementedError: Boolean
    get() = (this as? ApiError)?.isNotImplemented == true

/**
 * The text to show for a server error, the way the desktop does (`app-error.ts`
 * `toErrorMessage`): the `detail` when there is one, else the `message`. A
 * `database_error`'s detail is a `DbError` Display string; its English variant prefix
 * (`validation error: `, `not found: `, …) is dropped.
 */
val ApiError.Server.displayText: String
    get() {
        val d = detail?.trim()?.takeIf { it.isNotEmpty() } ?: return serverMessage
        if (code != "database_error") return d
        val prefix = DB_ERROR_PREFIXES.firstOrNull { d.startsWith(it) } ?: return d
        return d.removePrefix(prefix).trim().ifEmpty { d }
    }

/** `DbError`'s Display prefixes (`db/error.rs`). */
private val DB_ERROR_PREFIXES = listOf("validation error: ", "not found: ", "conflict: ", "database error: ")

/**
 * A reused/looked-up ACP connection the server no longer knows about — the caller
 * should drop the cached id and reconnect. Mirrors iOS `APIError.isStaleConnection`
 * (HTTP 404, or the `connection_not_found` / `unknown_connection` server codes).
 */
val ApiError.isStaleConnection: Boolean
    get() = this is ApiError.Server &&
        (status == 404 || code == "connection_not_found" || code == "unknown_connection")

/**
 * The server refused a mid-turn steering note because the turn had already finished
 * (`AcpError::NoActiveTurn`) — an expected race, not a fault: the agent can stop between
 * the user typing the note and tapping send.
 *
 * Matched on the message rather than [ApiError.Server.code] because the code cannot tell
 * this apart. The HTTP layer maps every recoverable feedback refusal — turn ended, no
 * channel on this session, empty/oversized text — onto one `AppErrorCode::InvalidInput`, so
 * they all arrive as 400 `invalid_input`; only the `AcpError` Display string survives. The
 * web client recognizes it the same way (`turn-busy.ts`), which is what keeps the marker
 * stable on the server side.
 */
val ApiError.isNoActiveTurn: Boolean
    get() = this is ApiError.Server && serverMessage.contains(NO_ACTIVE_TURN_MARKER, ignoreCase = true)

/**
 * The session has no channel left to carry a steering note (`AcpError::FeedbackDisabled`).
 *
 * Reachable mid-session, not just at launch: a native-only session (steering advertised, but
 * the `check_user_feedback` tool never injected) whose adapter mishandles the push gets its
 * native channel revoked server-side, and from then on has neither. The client has to stop
 * offering to send — the refusal is the only notice it gets.
 *
 * Matched on the message for the same reason as [isNoActiveTurn].
 */
val ApiError.isFeedbackDisabled: Boolean
    get() = this is ApiError.Server && serverMessage.contains(FEEDBACK_DISABLED_MARKER, ignoreCase = true)

/** Substring of `AcpError::NoActiveTurn`'s Display text ("no active turn to send feedback
 *  to"). A substring so the recognition survives the server elaborating the message. */
private const val NO_ACTIVE_TURN_MARKER = "no active turn"

/** Substring of `AcpError::FeedbackDisabled`'s Display text ("live feedback is disabled"). */
private const val FEEDBACK_DISABLED_MARKER = "live feedback is disabled"

/**
 * The server refused a prompt because the conversation was moved to another folder
 * (`AcpError::ConversationMoved`): the connection was started in the folder it left, and
 * the turn would run in the old directory. Recoverable — re-point at [folderId] and connect
 * fresh there.
 *
 * Matched on the message, as the web does (`conversation-moved.ts`): over HTTP it arrives as
 * a 400 `invalid_input` like the other recoverable refusals, and only the Display string
 * (`conversation moved to another folder (folder <id>)`) carries it — and the folder.
 */
data class ConversationMoved(val folderId: Int?)

val ApiError.conversationMoved: ConversationMoved?
    get() {
        if (this !is ApiError.Server || !serverMessage.contains(CONVERSATION_MOVED_MARKER)) return null
        return ConversationMoved(CONVERSATION_MOVED_FOLDER.find(serverMessage)?.groupValues?.get(1)?.toIntOrNull())
    }

private const val CONVERSATION_MOVED_MARKER = "conversation moved to another folder"
private val CONVERSATION_MOVED_FOLDER = Regex("""conversation moved to another folder \(folder (\d+)\)""")

/**
 * A **git remote** authentication failure (push/pull/fetch), signalling the
 * credential-retry flow to prompt for a token / username+password and retry.
 * Mirrors iOS `APIError.isAuthFailure`: the `authentication_failed` server code, or
 * a message matching git's known auth phrases. NOT [ApiError.Unauthorized] — that
 * is the codeg server token, never a git remote.
 */
val ApiError.isAuthFailure: Boolean
    get() {
        if (this !is ApiError.Server) return false
        if (code == "authentication_failed") return true
        val lower = serverMessage.lowercase()
        return lower.contains("authentication failed") ||
            lower.contains("could not read username") ||
            lower.contains("could not read password") ||
            lower.contains("logon failed")
    }

/**
 * The agent declined an edited message's rewind (`AcpError::RewindRefused`): nothing changed and
 * nothing was sent. Its word for why — `busy`, `backgroundWork`, `beforeCompaction`,
 * `clearedContext`, codeg's `unavailable`, or another the client reads as "other". Over HTTP it
 * is a 400 `invalid_input` like the other recoverable refusals, so it is matched on the message,
 * as the web does (`rewind-refused.ts`); null for any other failure.
 */
val ApiError.rewindRefusedReason: String?
    get() {
        if (this !is ApiError.Server) return null
        return REWIND_REFUSED.find(serverMessage)?.groupValues?.get(1)
    }

private val REWIND_REFUSED = Regex("""edited message refused: ([A-Za-z_]+)""")
