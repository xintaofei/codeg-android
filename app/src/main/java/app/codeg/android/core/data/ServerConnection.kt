package app.codeg.android.core.data

import app.codeg.android.core.datastore.ServerProfile
import app.codeg.android.core.network.CodegClient
import java.security.MessageDigest

/**
 * Which server, at which address, with which token: what a cached answer about a server
 * (its version, a route it lacks) is valid for. Editing the address or the token makes a
 * different identity even under the same profile id — the profile may now point at another
 * server, or another server's version may be behind the same URL.
 *
 * The token is held only as a digest, so an identity can be logged or compared freely.
 */
data class ConnectionIdentity(
    val profileId: String,
    val baseUrl: String,
    private val tokenDigest: String,
) {
    companion object {
        fun of(profileId: String, baseUrl: String, token: String): ConnectionIdentity =
            ConnectionIdentity(profileId, CodegClient.normalizeBaseUrl(baseUrl), digest(token))

        private fun digest(token: String): String =
            MessageDigest.getInstance("SHA-256").digest(token.toByteArray())
                .joinToString("") { "%02x".format(it) }
    }
}

/**
 * The selected server as one value — its profile and token — so whatever is built from it
 * (a client, an event socket) is built for exactly [identity]. Equal by [identity]: renaming
 * the profile is not a different connection.
 */
class ServerConnection(val profile: ServerProfile, val token: String) {
    val identity: ConnectionIdentity = ConnectionIdentity.of(profile.id, profile.baseUrl, token)

    override fun equals(other: Any?): Boolean = other is ServerConnection && other.identity == identity
    override fun hashCode(): Int = identity.hashCode()
    override fun toString(): String = "ServerConnection(${profile.id}, ${identity.baseUrl})"
}
