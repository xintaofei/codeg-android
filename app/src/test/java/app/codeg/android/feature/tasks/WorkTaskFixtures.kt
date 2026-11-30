package app.codeg.android.feature.tasks

import app.codeg.android.core.model.WorkTask
import app.codeg.android.core.network.CodegJson

/**
 * Board fixtures (appendix E §E.7.1), shared with the iOS port by name: `task_v046` (an older
 * server: no `background_wait`, `conversation_selection`, PA fields or `agent_config_frozen`),
 * `task_v0501_full` (every field a 0.50.1 `work_task_get` can carry) and `task_unknown_status`.
 */
object WorkTaskFixtures {
    const val TASK_V046 = """{
      "id": 7, "folder_id": 3, "title": "Add retries",
      "config": {"prompt_blocks":[{"type":"text","text":"Retry the upload"}],"display_text":"Retry the upload","agent_type":null,"mode_id":null,"config_values":{}},
      "status": "todo", "failure_reason": null, "last_error": null,
      "run_seq": 0, "sort_order": 2, "worktree_folder_id": null, "worktree_missing": false,
      "agent_type": "codex", "conversation_id": null, "connection_id": null,
      "base_branch": null, "base_sha": null, "work_branch": null, "cleanup_state": null,
      "verdict": null, "result_summary": null, "files_changed": null, "additions": null, "deletions": null,
      "merge_commit": null, "preflight": null, "merge_queued": null,
      "archived_at": null, "scheduled_at": null, "deferred_at": null,
      "compacting": false,
      "created_at": "2026-11-01T08:00:00Z", "updated_at": "2026-11-01T08:00:00.5Z",
      "started_at": null, "settled_at": null, "finished_at": null
    }"""

    const val CONFIG_V0501 = """{"prompt_blocks":[{"type":"text","text":"Validate email on blur…"}],"display_text":"Validate email on blur…","agent_type":"claude_code","mode_id":null,"config_values":{"model":"opus","reasoning_effort":"high"},"label_snapshot":{"agent_label":"Claude Code","config_labels":{"model":"Opus"}},"base_branch":"main","executor_name":"Reviewer","agent_config_frozen":true,"deliverable":"report"}"""

    const val TASK_V0501_FULL = """{
      "id": 42, "folder_id": 3, "title": "Fix login validation",
      "config": $CONFIG_V0501,
      "status": "running", "failure_reason": null, "last_error": null,
      "run_seq": 3, "sort_order": 0,
      "worktree_folder_id": 17, "worktree_missing": false,
      "agent_type": "claude_code",
      "conversation_id": 881, "connection_id": "c-7f",
      "base_branch": "main", "base_sha": "a1b2", "work_branch": "codeg/task-42",
      "cleanup_state": null, "verdict": null, "result_summary": null,
      "files_changed": 4, "additions": 120, "deletions": 8, "merge_commit": null,
      "completion_kind": "merged",
      "preflight": {"status":"passed","command":"pnpm test","exit_code":0,"run_id":"r1"},
      "merge_queued": {"message": null, "delete_worktree": true, "instructions": null, "queued_at": "2026-11-29T03:00:00Z"},
      "archived_at": null, "scheduled_at": null, "deferred_at": null,
      "source_kind": "forge_issue", "source_key": "github:owner/repo#12",
      "source_meta": {"provider":"github","owner_repo":"owner/repo","url":"https://github.com/owner/repo/issues/12","title":"Login breaks","number":12,"result_pr":null},
      "delivery": null,
      "personal_agent_dispatch_id": 9,
      "writeback_drafts": {"12": "Fixed in …"},
      "latest_progress": "Running unit tests",
      "compacting": false,
      "background_wait": {"since": "2026-11-29T03:10:00Z", "tasks": ["pnpm dev (port 3000)"]},
      "conversation_selection": {
        "conversation_id": 881, "folder_id": 17, "agent_type": "claude_code",
        "config_values": {"model": "opus", "reasoning_effort": "high"}, "legacy": false, "replaces_conversation": false
      },
      "created_at": "2026-11-29T02:00:00Z", "updated_at": "2026-11-29T03:10:00Z", "started_at": "2026-11-29T02:30:00Z", "settled_at": null, "finished_at": null
    }"""

    const val TASK_UNKNOWN_STATUS = """{"id": 5, "folder_id": 3, "title": "Paused one", "config": {}, "status": "paused", "run_seq": 1, "sort_order": 0, "brand_new_field": {"x": 1}, "conversation_id": 12, "created_at": "2026-11-29T02:00:00Z", "updated_at": "2026-11-29T02:00:00Z"}"""

    fun decode(json: String): WorkTask = CodegJson.response.decodeFromString(WorkTask.serializer(), json)

    val v046: WorkTask get() = decode(TASK_V046)
    val full: WorkTask get() = decode(TASK_V0501_FULL)
}
