package app.codeg.android.core.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import app.codeg.android.core.network.CodegJson

/*
 * INTERIM (sync phase 1). The legacy MCP page reads `mcp_scan_local`, whose result has been
 * `{servers, warnings}` since server 0.30.2 (the page decoded a bare array, so it never
 * loaded). This whole file goes when the MCP engine (`mcp_inventory` / `mcp_apply`) replaces
 * the page in phase 2.
 */

/** `mcp_scan_local`: every server the scan could read, and one warning per agent config it
 *  could not (`LocalMcpScan`, `commands/mcp.rs`). */
@Serializable
data class LocalMcpScan(
    val servers: List<LocalMcpServer> = emptyList(),
    val warnings: List<LocalMcpSourceWarning> = emptyList(),
) {
    /**
     * Saving is refused while any config is unreadable: the server computes a save's
     * assignments from the agents the scan could read, and removes the server from every
     * agent not in them — so a save now could drop it from one the page could not see (the
     * server's `require_complete_scan` refuses too).
     */
    val canSave: Boolean get() = warnings.isEmpty()

    companion object {
        /** The object shape, or a bare array (servers only) defensively. */
        fun decode(element: JsonElement): LocalMcpScan = when (element) {
            is JsonArray -> LocalMcpScan(servers = CodegJson.response.decodeFromJsonElement(element))
            is JsonObject -> CodegJson.response.decodeFromJsonElement(serializer(), element)
            else -> throw IllegalArgumentException("Unexpected mcp_scan_local result")
        }
    }
}

/** One agent whose MCP config the scan could not read; [app] is its wire id. */
@Serializable
data class LocalMcpSourceWarning(val app: String, val message: String = "") {
    val agentName: String get() = AgentType.fromWire(app).displayName
}
