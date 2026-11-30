package app.codeg.android.feature.tasks

import app.codeg.android.core.model.WorkTaskEvent
import app.codeg.android.core.model.WorkTaskStatus
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull

/** One timeline entry's detail line, as the desktop writes it (`timelineDetail`). Null when there is none. */
fun timelineDetail(event: WorkTaskEvent): String? {
    val p = event.payload as? JsonObject ?: return null
    fun str(k: String) = (p[k] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
    fun join(sep: String, vararg parts: String?) = parts.filterNotNull().filter { it.isNotEmpty() }.joinToString(sep).ifEmpty { null }
    fun strings(k: String) = (p[k] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.takeIf { e -> e.isString }?.contentOrNull }.orEmpty()
    return when (event.kind) {
        "init_command" -> join(" · ", str("command"), (p["exit_code"] as? JsonPrimitive)?.longOrNull?.let { "exit $it" })
        "config_effective" -> join(" · ", str("agent"), str("model"))
        "agent_progress" -> str("message")
        "agent_verdict" -> join(" · ", str("verdict"), str("summary"))
        "merge_attempt" -> str("strategy")
        "deliver_attempt" -> str("remote_branch")
        "delivered_pr" -> str("pr_url")
        "merge_conflict" -> strings("files").joinToString(", ").ifEmpty { null }
        "preflight_result" -> join(" · ", str("command"), str("status"))
        "cleanup_failed" -> str("error")
        "context_compact" -> {
            fun pct(k: String) = (p[k] as? JsonPrimitive)?.doubleOrNull?.let { "%.1f%%".format(java.util.Locale.ROOT, it) }
            val before = pct("before_percent")
            val after = pct("after_percent")
            val span = if (before != null && after != null) "$before → $after" else before ?: str("reason")
            join(" · ", str("status"), span, str("detail"), str("error"))
        }
        "background_wait" -> strings("tasks").joinToString(", ").ifEmpty { null } ?: str("reason")
        "background_wait_end" -> {
            val secs = (p["waited_secs"] as? JsonPrimitive)?.longOrNull
            val waited = secs?.let { if (it >= 60) "${it / 60}m ${it % 60}s" else "${it}s" }
            join(" · ", str("outcome"), waited, strings("leftover").joinToString(", ").ifEmpty { null })
        }
        "user_action" -> join(": ", str("action"), str("feedback"))
        "diff_stat" -> (p["files_changed"] as? JsonPrimitive)?.longOrNull?.let { fc ->
            val a = (p["additions"] as? JsonPrimitive)?.longOrNull ?: 0
            val d = (p["deletions"] as? JsonPrimitive)?.longOrNull ?: 0
            "$fc files · +$a -$d"
        }
        "forge_writeback" -> str("url")
        "forge_writeback_failed" -> str("error")
        else -> null
    }
}

/** A `status_changed` entry's target status, for its group header. */
fun statusChangedTo(event: WorkTaskEvent): WorkTaskStatus? =
    (event.payload as? JsonObject)?.let { (it["to"] as? JsonPrimitive)?.contentOrNull }?.let(WorkTaskStatus::fromWire)

/** The timeline in groups: each `status_changed` heads the entries after it (desktop's grouping). */
data class TimelineGroup(val header: WorkTaskEvent?, val entries: List<WorkTaskEvent>)

fun timelineGroups(events: List<WorkTaskEvent>): List<TimelineGroup> {
    val out = ArrayList<TimelineGroup>()
    var header: WorkTaskEvent? = null
    var entries = ArrayList<WorkTaskEvent>()
    for (e in events) {
        if (e.kind == "status_changed") {
            if (header != null || entries.isNotEmpty()) out += TimelineGroup(header, entries)
            header = e
            entries = ArrayList()
        } else {
            entries += e
        }
    }
    if (header != null || entries.isNotEmpty()) out += TimelineGroup(header, entries)
    return out
}
