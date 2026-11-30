package app.codeg.android.core.network

import android.content.Context
import app.codeg.android.R
import app.codeg.android.core.data.CapabilityState
import app.codeg.android.core.data.ConnectionChangedException
import app.codeg.android.core.data.FeatureUnavailableException
import app.codeg.android.core.model.ProviderEndpointInUseException
import app.codeg.android.core.model.ProviderInUseException

/** Maps a thrown error (typically an [ApiError]) to a short user-facing message. */
fun Throwable.displayMessage(): String = when (this) {
    is ApiError.Unauthorized -> "Invalid or missing token"
    is ApiError.TurnInProgress -> "A turn is already in progress"
    is ApiError.Transport -> detail
    is ApiError.Server -> displayText
    is ApiError.Decoding -> "Unexpected response from the server"
    else -> message ?: "Something went wrong"
}

/**
 * An error the app has its own (localized) words for. Recognised in one place
 * ([knownError]) so every screen says the same thing for the same refusal.
 */
sealed interface KnownError {
    /** A gated write abandoned because the selected server changed under it. */
    data object ConnectionChanged : KnownError

    /** A gated write refused before sending: unsupported, or the version not known yet. */
    data class FeatureUnavailable(val versionUnknown: Boolean) : KnownError

    /** codeg's own 501: the server lacks the route. */
    data object NotImplemented : KnownError

    /** `PROVIDER_IN_USE:<agents>` — deleting a model provider agents are bound to. */
    data class ProviderInUse(val agents: String) : KnownError

    /** `PROVIDER_ENDPOINT_IN_USE:<agents>` — an endpoint edit would leave agents no format. */
    data class ProviderEndpointInUse(val agents: String) : KnownError

    /** Skills `acknowledgement_required`: the action reaches other agents ([agents]) and
     *  needs the preflight's `ack`. */
    data class AcknowledgementRequired(val agents: String?) : KnownError

    /** Skills `effects_changed`: the effects changed since the preflight. */
    data object EffectsChanged : KnownError

    /** Skills `id_taken`; [id] from the taken path when the server named it. */
    data class IdTaken(val id: String?) : KnownError

    /** `not found: work task <id>` — the to-do was deleted elsewhere. */
    data object WorkTaskNotFound : KnownError

    /** `task engine not running` — the server's work-task engine is not up. */
    data object WorkTaskEngineDown : KnownError
}

/** The [KnownError] this is, or null for an error with no words of its own. */
fun Throwable.knownError(): KnownError? {
    when (this) {
        is ConnectionChangedException -> return KnownError.ConnectionChanged
        is FeatureUnavailableException -> return KnownError.FeatureUnavailable(state == CapabilityState.UNKNOWN)
        // The same refusals, said before sending from the provider's own `bound_agents`.
        is ProviderInUseException -> return KnownError.ProviderInUse(agents.joinToString(", ") { it.displayName })
        is ProviderEndpointInUseException -> return KnownError.ProviderEndpointInUse(agents.joinToString(", ") { it.displayName })
    }
    val e = this as? ApiError.Server ?: return null
    if (e.isNotImplemented) return KnownError.NotImplemented
    e.agentsAfter(PROVIDER_ENDPOINT_IN_USE)?.let { return KnownError.ProviderEndpointInUse(it) }
    e.agentsAfter(PROVIDER_IN_USE)?.let { return KnownError.ProviderInUse(it) }
    if (e.isWorkTaskNotFound) return KnownError.WorkTaskNotFound
    if (listOfNotNull(e.detail, e.serverMessage).any { it.contains(WORK_TASK_ENGINE_DOWN) }) return KnownError.WorkTaskEngineDown
    return when (e.reason) {
        "acknowledgement_required" -> KnownError.AcknowledgementRequired(e.reasonDetail?.takeIf { it.isNotBlank() })
        "effects_changed" -> KnownError.EffectsChanged
        "id_taken" -> KnownError.IdTaken(e.reasonDetail?.let(::skillIdOfPath))
        else -> null
    }
}

/** [displayMessage], in the app's own words where it has them. */
fun Throwable.userMessage(context: Context): String = when (val k = knownError()) {
    null -> displayMessage()
    KnownError.ConnectionChanged -> context.getString(R.string.error_server_changed)
    is KnownError.FeatureUnavailable -> context.getString(
        if (k.versionUnknown) R.string.error_server_version_unconfirmed else R.string.error_feature_unsupported,
    )
    KnownError.NotImplemented -> context.getString(R.string.error_not_implemented)
    is KnownError.ProviderInUse -> context.getString(R.string.error_provider_in_use, k.agents)
    is KnownError.ProviderEndpointInUse -> context.getString(R.string.error_provider_endpoint_in_use, k.agents)
    is KnownError.AcknowledgementRequired -> k.agents?.let { context.getString(R.string.error_acknowledgement_required, it) }
        ?: context.getString(R.string.error_acknowledgement_required_generic)
    KnownError.EffectsChanged -> context.getString(R.string.error_effects_changed)
    is KnownError.IdTaken -> k.id?.let { context.getString(R.string.error_id_taken, it) }
        ?: context.getString(R.string.error_id_taken_generic)
    KnownError.WorkTaskNotFound -> context.getString(R.string.error_work_task_not_found)
    KnownError.WorkTaskEngineDown -> context.getString(R.string.board_engine_down)
}

/**
 * `not found: work task <id>`: a work-task route's `DbError::NotFound`, which arrives as a
 * 500 `database_error` with the Display string in `detail` (matched on text, like
 * [isNoActiveTurn] — no code tells it apart).
 */
val ApiError.Server.isWorkTaskNotFound: Boolean
    get() = listOfNotNull(detail, serverMessage).any { it.contains(WORK_TASK_NOT_FOUND) }

/** The agents named after [prefix] (`PROVIDER_IN_USE:Claude Code, Codex`), when the
 *  message carries it. The server raises these as a 400 `invalid_input` whose message is
 *  the marker itself (`commands/model_provider.rs`). */
private fun ApiError.Server.agentsAfter(prefix: String): String? {
    val i = serverMessage.indexOf(prefix)
    if (i < 0) return null
    return serverMessage.substring(i + prefix.length).trim()
}

/** `…/skills/foo` or `…/foo.md` → `foo`. */
private fun skillIdOfPath(path: String): String? =
    path.trimEnd('/', '\\').substringAfterLast('/').substringAfterLast('\\')
        .removeSuffix(".md").takeIf { it.isNotBlank() }

private const val PROVIDER_IN_USE = "PROVIDER_IN_USE:"
private const val PROVIDER_ENDPOINT_IN_USE = "PROVIDER_ENDPOINT_IN_USE:"
private const val WORK_TASK_NOT_FOUND = "not found: work task"
private const val WORK_TASK_ENGINE_DOWN = "task engine not running"
