package app.codeg.android.core.common

import android.net.Uri
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * A parsed `codeg://` deep link. Mirrors the iOS `Route.from(url:)` cases:
 * `codeg://tab/<name>`, `codeg://conversation/<id>`, `codeg://project/<id>`,
 * `codeg://settings/<slug>` — and `codeg://session/<id>`, the mention a transcript holds for a
 * conversation (an ask's link back to the one it was asked from), which opens it too — and
 * `codeg://task/<id>`, a to-do on the board. Unknown
 * hosts / unparseable ids yield null.
 */
sealed interface DeepLinkRoute {
    data class OpenTab(val tab: String) : DeepLinkRoute
    data class OpenConversation(val id: Int) : DeepLinkRoute
    data class OpenProject(val id: Int) : DeepLinkRoute
    data class OpenSettings(val slug: String) : DeepLinkRoute
    data class OpenTask(val id: Int) : DeepLinkRoute

    companion object {
        fun parse(uri: Uri?): DeepLinkRoute? {
            if (uri == null) return null
            return fromParts(uri.scheme, uri.host, uri.pathSegments.firstOrNull())
        }

        /** [parse] for a link as written (a transcript's `codeg://session/7`), without
         *  android.net.Uri. Null for anything that is not a well-formed `codeg://` link. */
        fun parse(url: String): DeepLinkRoute? {
            val uri = runCatching { java.net.URI(url.trim()) }.getOrNull() ?: return null
            val first = uri.path?.split('/')?.firstOrNull { it.isNotEmpty() }
            return fromParts(uri.scheme, uri.host, first)
        }

        private fun fromParts(scheme: String?, rawHost: String?, seg: String?): DeepLinkRoute? {
            if (!scheme.equals("codeg", ignoreCase = true)) return null
            val host = rawHost?.lowercase() ?: return null
            return when (host) {
                "tab" -> seg?.let { OpenTab(it.lowercase()) }
                "conversation", "session" -> seg?.toIntOrNull()?.let { OpenConversation(it) }
                "project", "folder" -> seg?.toIntOrNull()?.let { OpenProject(it) }
                "settings" -> seg?.let { OpenSettings(it.lowercase()) }
                "task" -> seg?.toIntOrNull()?.takeIf { it > 0 }?.let { OpenTask(it) }
                else -> null
            }
        }
    }
}

/**
 * Process-wide holder for the latest incoming deep link. [MainActivity] dispatches
 * parsed routes here from `onCreate`/`onNewIntent`; the navigation shell collects
 * [pending] and calls [consume] once it has navigated. A [StateFlow] (not a
 * replay-less SharedFlow) so a link dispatched in `onCreate` — before the shell's
 * collector subscribes — is still seen.
 */
object DeepLinkBus {
    private val _pending = MutableStateFlow<DeepLinkRoute?>(null)
    val pending: StateFlow<DeepLinkRoute?> = _pending.asStateFlow()

    fun dispatch(uri: Uri?) {
        DeepLinkRoute.parse(uri)?.let { _pending.value = it }
    }

    /** Clear [route] if it's still the pending one (called after navigation). */
    fun consume(route: DeepLinkRoute) {
        _pending.compareAndSet(route, null)
    }
}
