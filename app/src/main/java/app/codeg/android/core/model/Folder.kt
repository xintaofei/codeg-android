package app.codeg.android.core.model

import app.codeg.android.core.model.wire.InstantSerializer
import kotlinx.serialization.Serializable
import java.time.Instant

/**
 * A project/workspace on a codeg server (Rust `FolderDetail`). The app treats
 * folders as a filter dimension under a server and uses [path] as the
 * `workingDir` when (re)connecting an agent.
 *
 * Decoded with the snake_case response `Json`, so camelCase properties map to
 * `git_branch` / `default_agent_type` / `last_opened_at` / `sort_order` etc.
 */
@Serializable
data class FolderDetail(
    val id: Int,
    val name: String,
    val path: String,
    val gitBranch: String? = null,
    val defaultAgentType: AgentType? = null,
    @Serializable(with = InstantSerializer::class)
    val lastOpenedAt: Instant? = null,
    val sortOrder: Int = 0,
    val color: String = "",
    val parentId: Int? = null,
    val isChat: Boolean = false,
    /** `regular`, `chat` or `personal` — what a current server sends instead of `is_chat`. */
    val kind: String? = null,
    val alias: String? = null,
) {
    val displayName: String
        get() = alias?.trim()?.takeIf { it.isNotEmpty() }?.let { "$it [ $name ]" } ?: name

    /** A chat's hidden scratch folder, by either the old flag or the current `kind`. */
    val isChatFolder: Boolean get() = isChat || kind == "chat"

    /** The personal assistant's working folder (`Personal agent`, server ≥ 0.49): never shown. */
    val isPersonalFolder: Boolean get() = kind == "personal"
}
