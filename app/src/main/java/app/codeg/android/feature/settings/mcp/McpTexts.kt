package app.codeg.android.feature.settings.mcp

import android.content.Context
import androidx.annotation.StringRes
import app.codeg.android.R
import app.codeg.android.core.model.AgentType
import app.codeg.android.core.model.McpIssue
import app.codeg.android.core.model.McpOpIssue

/**
 * The MCP engine's codes in the app's words (the desktop's `Harness.mcp.{issues,status,effect}`).
 * A code, status or effect this build does not know is shown as it came — never as a known one.
 */
object McpTexts {
    /** An agent id as the page names it (an unknown one by its raw id). */
    fun agentName(id: String): String = AgentType.fromWire(id).displayName

    fun issue(context: Context, issue: McpIssue, path: String? = null): String =
        issue(context, issue.code, issue.field, issue.detail, path)

    fun issue(context: Context, issue: McpOpIssue, path: String? = null): String =
        issue(context, issue.code, issue.field ?: issue.key, issue.detail, path)

    /** Codes whose detail is a parser's message: only its location is shown (the message can
     *  echo the source line, credentials and all). */
    private val PARSE_CODES = setOf("invalid_json", "invalid_toml", "invalid_yaml")

    /** Codes whose detail is a path or an OS error — shown, redacted. */
    private val PATH_CODES = setOf(
        "io_error", "io_permission_denied", "write_failed", "backup_failed", "lock_held",
        "changed_after_write", "restore_failed", "related_file_unreadable",
    )

    /** Codes whose detail names keys or fields the engine found — shown, redacted. */
    private val NAME_DETAIL_CODES = setOf("duplicate_key", "container_invalid", "key_exists", "fields_dropped")

    /** Codes whose detail is a transport — shown only when it is one this build knows. */
    private val TRANSPORT_CODES = setOf("unsupported_transport", "transport_unsupported")

    /** Where each parser puts the location — `toml_edit` first (`TOML parse error at line 3,
     *  column 15`), `serde_json` / YAML last (`… at line 1 column 9`) — read only there, never out
     *  of the rest of the message, which can quote the source. */
    private val LOCATION_FIRST = Regex("^TOML parse error at line (\\d+), column (\\d+)")
    private val LOCATION_LAST = Regex("at line (\\d+),? column (\\d+)\\s*$")

    /**
     * The part of an issue's detail a read-only view may show: an allowlist by code. A detail is
     * raw server text — an unsupported transport's value, a parser's echo of the source — and
     * may carry a URL with credentials or a header, so anything not listed is left out (the
     * code's own sentence says what is wrong).
     */
    internal fun safeDetail(code: String, detail: String?): String? {
        val raw = detail?.takeIf { it.isNotBlank() } ?: return null
        return when (code) {
            // A parser's message: its line and column only — no path, no value out of the text.
            in PARSE_CODES -> (LOCATION_FIRST.find(raw.trim()) ?: LOCATION_LAST.find(raw.trim().lines().first()) ?: LOCATION_LAST.find(raw.trim()))
                ?.let { "line ${it.groupValues[1]}, column ${it.groupValues[2]}" }
            in PATH_CODES, in NAME_DETAIL_CODES -> McpSecrets.redactDetail(raw).takeIf { it.isNotEmpty() }
            in TRANSPORT_CODES -> raw.trim().takeIf { it in MCP_TRANSPORTS }
            else -> null
        }
    }

    private fun issue(context: Context, code: String, field: String?, rawDetail: String?, path: String?): String {
        val detail = safeDetail(code, rawDetail)
        val arg = field ?: detail ?: ""
        fun s(@StringRes id: Int, vararg args: Any) = context.getString(id, *args)
        val text = when (code) {
            "io_permission_denied" -> s(R.string.mcp_issue_io_permission_denied)
            "io_error" -> s(R.string.mcp_issue_io_error)
            "not_utf8" -> s(R.string.mcp_issue_not_utf8)
            "invalid_json" -> s(R.string.mcp_issue_invalid_json)
            "invalid_toml" -> s(R.string.mcp_issue_invalid_toml)
            "invalid_yaml" -> s(R.string.mcp_issue_invalid_yaml)
            "root_not_object" -> s(R.string.mcp_issue_root_not_object)
            // On an entry: its own name ([field] null) or a field inside it; on a file: the
            // container (`detail`).
            "duplicate_key" -> when {
                field != null -> s(R.string.mcp_issue_duplicate_key_field, field)
                detail != null -> s(R.string.mcp_issue_duplicate_key_file, detail)
                else -> s(R.string.mcp_issue_duplicate_key_entry)
            }
            "container_invalid" -> s(R.string.mcp_issue_container_invalid, arg)
            "managed_by_agent" -> s(R.string.mcp_issue_managed_by_agent)
            "file_not_writable" -> s(R.string.mcp_issue_file_not_writable)
            "related_file_unreadable" -> s(R.string.mcp_issue_related_file_unreadable, path ?: arg)
            "entry_not_an_object" -> s(R.string.mcp_issue_entry_not_an_object)
            "missing_command_or_url" -> s(R.string.mcp_issue_missing_command_or_url)
            // The value is echoed verbatim by the server: never shown.
            "unsupported_type" -> s(R.string.mcp_issue_unsupported_type)
            "command_and_url" -> s(R.string.mcp_issue_command_and_url)
            "invalid_command" -> s(R.string.mcp_issue_invalid_command)
            "invalid_url" -> s(R.string.mcp_issue_invalid_url)
            "invalid_args" -> s(R.string.mcp_issue_invalid_args)
            "invalid_env" -> s(R.string.mcp_issue_invalid_env)
            "invalid_headers" -> s(R.string.mcp_issue_invalid_headers)
            "invalid_enabled_flag" -> s(R.string.mcp_issue_invalid_enabled_flag, arg)
            "unsupported_transport" -> s(R.string.mcp_issue_unsupported_transport, detail ?: "?")
            "rejected_by_agent" -> s(R.string.mcp_issue_rejected_by_agent)
            "legacy_location" -> s(R.string.mcp_issue_legacy_location)
            "reserved_key" -> s(R.string.mcp_issue_reserved_key)
            "agent_read_only" -> s(R.string.mcp_issue_agent_read_only)
            "file_read_only" -> s(R.string.mcp_issue_file_read_only)
            "basis_required" -> s(R.string.mcp_issue_basis_required)
            "basis_mismatch" -> s(R.string.mcp_issue_basis_mismatch)
            "key_invalid" -> s(R.string.mcp_issue_key_invalid)
            "key_reserved" -> s(R.string.mcp_issue_key_reserved)
            "key_exists" -> s(R.string.mcp_issue_key_exists, detail ?: arg)
            "key_structural" -> s(R.string.mcp_issue_key_structural)
            "entry_not_found" -> s(R.string.mcp_issue_entry_not_found)
            "entry_not_editable" -> s(R.string.mcp_issue_entry_not_editable)
            "transport_unsupported" -> s(R.string.mcp_issue_transport_unsupported, detail ?: "?")
            "command_required" -> s(R.string.mcp_issue_command_required)
            "url_required" -> s(R.string.mcp_issue_url_required)
            "env_name_required" -> s(R.string.mcp_issue_env_name_required)
            "header_name_required" -> s(R.string.mcp_issue_header_name_required)
            "disable_unsupported" -> s(R.string.mcp_issue_disable_unsupported)
            "edit_failed" -> s(R.string.mcp_issue_edit_failed)
            "lock_busy" -> s(R.string.mcp_issue_lock_busy)
            "lock_held" -> s(R.string.mcp_issue_lock_held, detail ?: path ?: arg)
            "codex_lock_busy" -> s(R.string.mcp_issue_codex_lock_busy)
            "codex_lock_held" -> s(R.string.mcp_issue_codex_lock_held)
            "codex_repair_needed" -> s(R.string.mcp_issue_codex_repair_needed)
            "backup_failed" -> s(R.string.mcp_issue_backup_failed)
            "write_failed" -> s(R.string.mcp_issue_write_failed)
            "changed_after_write" -> s(R.string.mcp_issue_changed_after_write, detail ?: path ?: arg)
            "restore_failed" -> s(R.string.mcp_issue_restore_failed, detail ?: path ?: arg)
            "outside_mcp_servers" -> s(R.string.mcp_issue_outside_mcp_servers)
            "yaml_comments_lost" -> s(R.string.mcp_issue_yaml_comments_lost)
            "fields_dropped" -> s(R.string.mcp_issue_fields_dropped, detail ?: arg)
            "snippet_empty" -> s(R.string.mcp_issue_snippet_empty)
            "snippet_unrecognized" -> s(R.string.mcp_issue_snippet_unrecognized)
            else -> return s(R.string.mcp_issue_unknown, code)
        }
        // The technical remainder, untranslated, where the sentence does not already carry it.
        return if (detail != null && detail !in text) "$text ($detail)" else text
    }

    fun status(context: Context, status: String): String = when (status) {
        "ready" -> context.getString(R.string.mcp_status_ready)
        "unchanged" -> context.getString(R.string.mcp_status_unchanged)
        "written" -> context.getString(R.string.mcp_status_written)
        "invalid" -> context.getString(R.string.mcp_status_invalid)
        "changed_elsewhere" -> context.getString(R.string.mcp_status_changed_elsewhere)
        "unreadable" -> context.getString(R.string.mcp_status_unreadable)
        "read_only" -> context.getString(R.string.mcp_status_read_only)
        "not_written" -> context.getString(R.string.mcp_status_not_written)
        "write_failed" -> context.getString(R.string.mcp_status_write_failed)
        "restored" -> context.getString(R.string.mcp_status_restored)
        "restore_skipped" -> context.getString(R.string.mcp_status_restore_skipped)
        "restore_failed" -> context.getString(R.string.mcp_status_restore_failed)
        else -> context.getString(R.string.mcp_status_unknown, status)
    }

    fun effect(context: Context, effect: String): String = when (effect) {
        "created" -> context.getString(R.string.mcp_effect_created)
        "updated" -> context.getString(R.string.mcp_effect_updated)
        "removed" -> context.getString(R.string.mcp_effect_removed)
        "renamed" -> context.getString(R.string.mcp_effect_renamed)
        "enabled" -> context.getString(R.string.mcp_effect_enabled)
        "disabled" -> context.getString(R.string.mcp_effect_disabled)
        "unchanged" -> context.getString(R.string.mcp_effect_unchanged)
        else -> effect
    }

    @StringRes
    fun headline(headline: McpHeadline, reread: Boolean): Int = when (headline) {
        McpHeadline.READY -> if (reread) R.string.mcp_plan_reread else R.string.mcp_plan_ready
        McpHeadline.BLOCKED -> R.string.mcp_plan_blocked
        McpHeadline.SAVED -> R.string.mcp_plan_saved
        McpHeadline.CHANGED_ELSEWHERE -> R.string.mcp_plan_changed_elsewhere
        McpHeadline.BUSY -> R.string.mcp_plan_busy_save
        McpHeadline.INVALID -> R.string.mcp_plan_not_saved
        McpHeadline.WRITE_FAILED -> R.string.mcp_plan_write_failed
        McpHeadline.UNKNOWN -> R.string.mcp_plan_unknown_outcome
    }

    /** Why an agent cannot take a server, or an entry no op — one line. */
    fun block(context: Context, block: McpAgentBlock): String = when (block) {
        McpAgentBlock.UnknownAgent -> context.getString(R.string.mcp_blocks_unknown_agent)
        is McpAgentBlock.File -> block.reason?.let { issue(context, it) } ?: context.getString(R.string.mcp_blocks_listed_only)
        is McpAgentBlock.Related -> issue(context, block.reason, block.path)
    }

    fun readOnly(context: Context, reason: McpReadOnlyReason): String = when (reason) {
        is McpReadOnlyReason.Agent -> block(context, reason.block)
        McpReadOnlyReason.Reserved -> context.getString(R.string.mcp_state_reserved)
        is McpReadOnlyReason.Duplicate -> reason.field?.let { context.getString(R.string.mcp_issue_duplicate_key_field, it) }
            ?: context.getString(R.string.mcp_issue_duplicate_key_entry)
        McpReadOnlyReason.Entry -> context.getString(R.string.mcp_state_read_only)
    }

    fun target(context: Context, block: McpTargetBlock): String = when (block) {
        is McpTargetBlock.Agent -> block(context, block.block)
        is McpTargetBlock.Transport -> context.getString(R.string.mcp_targets_cannot_hold, block.transport)
        is McpTargetBlock.Key -> context.getString(R.string.mcp_targets_key_not_new)
        is McpTargetBlock.Entry -> context.getString(R.string.mcp_targets_entry_read_only)
    }

    fun keyProblem(context: Context, problem: McpKeyProblem): String = context.getString(
        when (problem) {
            McpKeyProblem.EMPTY -> R.string.mcp_editor_key_empty
            McpKeyProblem.RESERVED -> R.string.mcp_editor_key_reserved
            McpKeyProblem.INVALID -> R.string.mcp_editor_key_invalid
        },
    )
}
