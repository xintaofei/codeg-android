package app.codeg.android.core.network

import app.codeg.android.core.model.AgentType
import app.codeg.android.core.model.AskConversationCreated
import app.codeg.android.core.model.CreateAskConversationBody
import app.codeg.android.core.model.ParentConversationBody
import app.codeg.android.core.model.RewindTargetBody
import app.codeg.android.core.model.AntigravityLoginOutcome
import app.codeg.android.core.model.AntigravityLoginStart
import app.codeg.android.core.model.DeepSeekProviderRoute
import app.codeg.android.core.model.DeepSeekProviderRoutes
import app.codeg.android.core.model.DeepSeekRoutesBody
import app.codeg.android.core.model.ConversationConnectionInfo
import app.codeg.android.core.model.ConversationDetail
import app.codeg.android.core.model.ConversationDetailBody
import app.codeg.android.core.model.ConversationIdBody
import app.codeg.android.core.model.ConversationOutline
import app.codeg.android.core.model.ConversationOutlineBody
import app.codeg.android.core.model.BranchTagSetting
import app.codeg.android.core.model.ConversationTag
import app.codeg.android.core.model.ConversationTagIdBody
import app.codeg.android.core.model.CreateConversationTagBody
import app.codeg.android.core.model.ReorderConversationTagsBody
import app.codeg.android.core.model.UpdateBranchTagBody
import app.codeg.android.core.model.UpdateConversationTagBody
import app.codeg.android.core.model.UpdateConversationTagsBody
import app.codeg.android.core.model.ForkBody
import app.codeg.android.core.model.ForkResult
import app.codeg.android.core.model.MoveConversationsBody
import app.codeg.android.core.model.MoveConversationsResult
import app.codeg.android.core.model.ConversationTurnsBody
import app.codeg.android.core.model.ConversationTurnsPage
import app.codeg.android.core.model.TurnWindow
import app.codeg.android.core.model.ConnectBody
import app.codeg.android.core.model.ConnectionIdBody
import app.codeg.android.core.model.AnswerPlanApprovalBody
import app.codeg.android.core.model.AnswerQuestionBody
import app.codeg.android.core.model.PlanApprovalAnswer
import app.codeg.android.core.model.PlanApprovalDecision
import app.codeg.android.core.model.CreateConversationBody
import app.codeg.android.core.model.EmptyBody
import app.codeg.android.core.model.FeedbackNote
import app.codeg.android.core.model.InlineModelsKeySource
import app.codeg.android.core.model.McpApplyResult
import app.codeg.android.core.model.McpInventory
import app.codeg.android.core.model.McpOp
import app.codeg.android.core.model.McpSnippet
import app.codeg.android.core.model.mcpApplyBody
import app.codeg.android.core.model.ModelsKeySource
import app.codeg.android.core.model.ListProviderModelsBody
import app.codeg.android.core.model.ProviderModelList
import app.codeg.android.core.model.ProviderModelsParams
import app.codeg.android.core.model.ProviderModelsProtocol
import app.codeg.android.core.model.FindConnectionBody
import app.codeg.android.core.model.PiCommandValidation
import app.codeg.android.core.model.PiConfigProjection
import app.codeg.android.core.model.TaskIdBody
import app.codeg.android.core.model.WorkTask
import app.codeg.android.core.model.ForgeCreateBody
import app.codeg.android.core.model.ForgeCreateResult
import app.codeg.android.core.model.ForgeIssueList
import app.codeg.android.core.model.ForgeListBody
import app.codeg.android.core.model.ForgeListQuery
import app.codeg.android.core.model.ForgeRemote
import app.codeg.android.core.model.ForgeTaskDraftBody
import app.codeg.android.core.model.WorkTaskArchiveBody
import app.codeg.android.core.model.WorkTaskDeliverPrBody
import app.codeg.android.core.model.WorkTaskSetWritebackBody
import app.codeg.android.core.model.WorkTaskUncommittedFile
import app.codeg.android.core.model.WorkTaskCancelBody
import app.codeg.android.core.model.WorkTaskCompleteBody
import app.codeg.android.core.model.WorkTaskDeferBody
import app.codeg.android.core.model.WorkTaskFolderBody
import app.codeg.android.core.model.WorkTaskMergeBody
import app.codeg.android.core.model.WorkTaskRestartBody
import app.codeg.android.core.model.WorkTaskReturnBody
import app.codeg.android.core.model.WorkTaskChangedFile
import app.codeg.android.core.model.WorkTaskCreateBody
import app.codeg.android.core.model.WorkTaskDeleteBody
import app.codeg.android.core.model.WorkTaskDiffBody
import app.codeg.android.core.model.WorkTaskDraftBody
import app.codeg.android.core.model.WorkTaskEvent
import app.codeg.android.core.model.WorkTaskEventsBody
import app.codeg.android.core.model.WorkTaskListBody
import app.codeg.android.core.model.WorkTaskReorderBody
import app.codeg.android.core.model.WorkTaskTemplate
import app.codeg.android.core.model.WorkTaskTemplateDraftBody
import app.codeg.android.core.model.WorkTaskTemplateSaveBody
import app.codeg.android.core.model.WorkTaskUpdateBody
import app.codeg.android.core.model.workTaskScheduleBody
import app.codeg.android.core.model.UpdateKimiCodeConfigBody
import app.codeg.android.core.model.UpdatePiConfigBody
import app.codeg.android.core.model.ValidatePiCommandBody
import app.codeg.android.core.model.FolderDetail
import app.codeg.android.core.model.HealthResponse
import app.codeg.android.core.model.ListConversationsBody
import app.codeg.android.core.model.PromptBody
import app.codeg.android.core.model.PromptInputBlock
import app.codeg.android.core.model.QuestionAnswer
import app.codeg.android.core.model.RespondPermissionBody
import app.codeg.android.core.model.StopAsyncTaskBody
import app.codeg.android.core.model.LiveSessionSnapshot
import app.codeg.android.core.model.GoalControlBody
import app.codeg.android.core.model.ConversationSummary
import app.codeg.android.core.model.UpdateConversationPinnedBody
import app.codeg.android.core.model.UpdateConversationStatusBody
import app.codeg.android.core.model.UpdateConversationTitleBody
import app.codeg.android.core.model.CloneRepositoryBody
import app.codeg.android.core.model.DirectoryEntry
import app.codeg.android.core.model.DirectoryItem
import app.codeg.android.core.model.FilePreviewContent
import app.codeg.android.core.model.AccountTokenBody
import app.codeg.android.core.model.GitAddFilesBody
import app.codeg.android.core.model.GitBranchList
import app.codeg.android.core.model.GitCheckoutBody
import app.codeg.android.core.model.GitCommitBody
import app.codeg.android.core.model.GitCommitResult
import app.codeg.android.core.model.DeleteFileTreeEntryBody
import app.codeg.android.core.model.GitCredentials
import app.codeg.android.core.model.GitDiffBody
import app.codeg.android.core.model.GitFetchBody
import app.codeg.android.core.model.GitLogBody
import app.codeg.android.core.model.GitLogResult
import app.codeg.android.core.model.GitNewBranchBody
import app.codeg.android.core.model.GitPullBody
import app.codeg.android.core.model.GitPullResult
import app.codeg.android.core.model.GitPushBody
import app.codeg.android.core.model.GitPushInfo
import app.codeg.android.core.model.GitPushResult
import app.codeg.android.core.model.GitRemote
import app.codeg.android.core.model.GitShowDiffBody
import app.codeg.android.core.model.GitStatusBody
import app.codeg.android.core.model.GitStatusEntry
import app.codeg.android.core.model.PathFileBody
import app.codeg.android.core.model.OpenWorktreeFolderBody
import app.codeg.android.core.model.PathBody
import app.codeg.android.core.model.ReadFilePreviewBody
import app.codeg.android.core.model.ResolveWorktreeFolderBody
import app.codeg.android.core.model.WorktreeResolution
import app.codeg.android.core.model.EnabledFlag
import app.codeg.android.core.model.EnabledSettingsBody
import app.codeg.android.core.model.IdBody
import app.codeg.android.core.model.ModelProviderInfo
import app.codeg.android.core.model.CreateModelProviderV2Body
import app.codeg.android.core.model.UpdateModelProviderV2Body
import app.codeg.android.core.model.ProviderBindingArgs
import app.codeg.android.core.model.ProviderCreate
import app.codeg.android.core.model.ProviderUpdate
import app.codeg.android.core.model.ProviderSchema
import app.codeg.android.core.model.ProviderShapeFlip
import app.codeg.android.core.model.ProviderShapeChangedException
import app.codeg.android.core.model.ProviderView
import app.codeg.android.core.model.ProviderWriteResult
import app.codeg.android.core.model.QuickMessage
import app.codeg.android.core.model.QuickMessageCreateBody
import app.codeg.android.core.model.QuickMessageReorderBody
import app.codeg.android.core.model.QuickMessageUpdateBody
import app.codeg.android.core.model.AcpAgentInfo
import app.codeg.android.core.model.AgentPreflight
import app.codeg.android.core.model.AgentTypeBody
import app.codeg.android.core.model.CursorAuthStatus
import app.codeg.android.core.model.CursorModelsResult
import app.codeg.android.core.model.CursorStructuredConfig
import app.codeg.android.core.model.AppUpdateCheckResult
import app.codeg.android.core.model.GitDetectResult
import app.codeg.android.core.model.GitHubAccount
import app.codeg.android.core.model.GitHubAccountList
import app.codeg.android.core.model.GitHubTokenValidation
import app.codeg.android.core.model.GitSettings
import app.codeg.android.core.model.ValidateGitHubTokenBody
import app.codeg.android.core.model.SystemProxySettings
import app.codeg.android.core.model.UpdateAgentEnvBody
import app.codeg.android.core.model.AgentSkillContent
import app.codeg.android.core.model.AgentSkillsListResult
import app.codeg.android.core.model.SkillListBody
import app.codeg.android.core.model.CancelWorkspaceFileSearchBody
import app.codeg.android.core.model.WorkspaceFileEntry
import app.codeg.android.core.model.WorkspaceFileSearchBody
import app.codeg.android.core.model.WorkspaceSearchRequest
import app.codeg.android.core.model.SkillReadBody
import app.codeg.android.core.model.SkillSaveBody
import app.codeg.android.core.model.SkillDeleteBody
import app.codeg.android.core.model.SkillDeletePlan
import app.codeg.android.core.model.ExpertListItem
import app.codeg.android.core.model.ExpertInstallStatus
import app.codeg.android.core.model.ExpertApplyLinksBody
import app.codeg.android.core.model.ExpertLinkOp
import app.codeg.android.core.model.ExpertLinkOpResult
import app.codeg.android.core.model.ExpertIdBody
import app.codeg.android.core.model.ChatChannelInfo
import app.codeg.android.core.model.ChannelStatusInfo
import app.codeg.android.core.model.ChatChannelMessageLog
import app.codeg.android.core.model.ChannelType
import app.codeg.android.core.model.WebhookConfig
import app.codeg.android.core.model.WeixinQrcode
import app.codeg.android.core.model.WeixinQrStatus
import app.codeg.android.core.model.CreateChatChannelBody
import app.codeg.android.core.model.UpdateChatChannelBody
import app.codeg.android.core.model.FieldEdit
import app.codeg.android.core.model.ChannelTokenBody
import app.codeg.android.core.model.ChannelIdOnlyBody
import app.codeg.android.core.model.ListChannelMessagesBody
import app.codeg.android.core.model.WeixinCheckBody
import app.codeg.android.core.model.ChatPrefixBody
import app.codeg.android.core.model.ChatLanguageBody
import app.codeg.android.core.model.ChatWebhooksBody
import app.codeg.android.core.model.SessionSnapshot
import app.codeg.android.core.model.SubmitFeedbackBody
import app.codeg.android.core.model.AgentOptionsSnapshot
import app.codeg.android.core.model.DescribeAgentOptionsBody
import app.codeg.android.core.model.SetModeBody
import app.codeg.android.core.model.SetConfigOptionBody
import io.ktor.client.HttpClient
import io.ktor.client.plugins.timeout
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * HTTP client for a single codeg server. Cheap to create per selected server;
 * holds the resolved base URL + bearer token and shares the injected Ktor
 * [HttpClient]. Every endpoint is `POST /api/<name>` with a JSON body
 * (camelCase) and a (usually snake_case) JSON response — see [CodegJson].
 *
 * Faithful port of the iOS `CodegClient`.
 */
class CodegClient(
    rawBaseUrl: String,
    private val token: String,
    private val http: HttpClient,
) {
    /** Base URL with any trailing slash trimmed; `/api/<name>` is appended. */
    val baseUrl: String = normalizeBaseUrl(rawBaseUrl)

    // region Endpoints

    /** Validate connectivity + auth for a server profile. */
    suspend fun health(): HealthResponse =
        decode(send("health", encode(EmptyBody)), HealthResponse.serializer())

    /** All projects/folders known to the server. */
    suspend fun listFolders(): List<FolderDetail> =
        decode(send("list_all_folder_details", encode(EmptyBody)), ListSerializer(FolderDetail.serializer()))

    /** Open (non-chat) folders only — the new-session folder picker's source. */
    suspend fun listOpenFolders(): List<FolderDetail> =
        decode(send("list_open_folder_details", encode(EmptyBody)), ListSerializer(FolderDetail.serializer()))

    /** Conversations, optionally filtered by folder / status / search text. */
    /**
     * Every conversation list in the app comes through here, so this is the one place a
     * personal assistant's dispatches are dropped ([ConversationSummary.isAssistantWork]).
     * The server's `search` still applies; the filter runs on what it returned.
     */
    suspend fun listConversations(
        folderIds: List<Int>? = null,
        status: String? = null,
        search: String? = null,
        sortBy: String? = null,
    ): List<ConversationSummary> =
        decode(
            send(
                "list_all_conversations",
                encode(
                    ListConversationsBody(
                        folderIds = folderIds,
                        search = search,
                        sortBy = sortBy,
                        status = status,
                    ),
                ),
            ),
            ListSerializer(ConversationSummary.serializer()),
        ).let(::listedConversations)

    /**
     * Session detail incl. message history. [window] asks for a slice instead of
     * the whole transcript; the response then carries window coordinates and a
     * prefix fingerprint (see [ConversationDetail.window]).
     *
     * A pre-0.24.0 server ignores the selector and answers with the full
     * transcript and no window fields — which is exactly the legacy behaviour,
     * so callers need no version check, only a null-window branch.
     */
    suspend fun conversationDetail(id: Int, window: TurnWindow? = null): ConversationDetail =
        decode(
            send("get_folder_conversation", encode(ConversationDetailBody.of(id, window))),
            ConversationDetail.serializer(),
        )

    /**
     * One page of older history, ending just before [beforeIndex]. Verify
     * [ConversationTurnsPage.prefixHashBeforeIndex] against the window
     * fingerprint held when the request was made before joining the page —
     * otherwise the prefix was rewritten in between and the two do not abut.
     *
     * A pre-0.24.0 server has no such route and fails the call; callers only
     * reach it when a windowed response already proved the server is new enough.
     */
    suspend fun conversationTurnsPage(id: Int, beforeIndex: Int, limit: Int): ConversationTurnsPage =
        decode(
            send("get_folder_conversation_turns", encode(ConversationTurnsBody(id, beforeIndex, limit))),
            ConversationTurnsPage.serializer(),
        )

    /**
     * The turns above [beforeIndex] (the window's offset), cut down for the message navigator.
     * One response, no paging. Only on a server whose windowed detail carries
     * `user_turns_before_offset`.
     */
    suspend fun conversationOutline(id: Int, beforeIndex: Int): ConversationOutline =
        decode(
            send("get_folder_conversation_outline", encode(ConversationOutlineBody(id, beforeIndex))),
            ConversationOutline.serializer(),
        )

    /** Create a conversation row up front and return its id (a bare JSON int). */
    suspend fun createConversation(folderId: Int, agentType: AgentType, title: String?): Int =
        decode(
            send("create_conversation", encode(CreateConversationBody(folderId, agentType, title))),
            Int.serializer(),
        )

    /**
     * Spawn (or resume, when [sessionId] is set) an agent process. Returns the
     * connection id (a bare JSON string). [conversationId] names the conversation's row (see
     * [ConnectBody.conversationId]); null for a draft.
     */
    suspend fun connect(
        agentType: AgentType,
        workingDir: String?,
        sessionId: String?,
        preferredModeId: String? = null,
        preferredConfigValues: Map<String, String>? = null,
        conversationId: Int? = null,
    ): String {
        val text = send(
            "acp_connect",
            encode(ConnectBody(agentType, workingDir, sessionId, preferredModeId, preferredConfigValues, conversationId)),
        )
        return decodeConnectionId(text)
    }

    /** Find a live connection already bound to a conversation, if any. */
    suspend fun findConnection(
        conversationId: Int,
        sessionId: String?,
        agentType: AgentType,
    ): ConversationConnectionInfo? {
        val text = send(
            "acp_find_connection_for_conversation",
            encode(FindConnectionBody(conversationId, sessionId, agentType)),
        )
        if (isJsonNull(text)) return null
        return decode(text, ConversationConnectionInfo.serializer())
    }

    /**
     * Send a prompt to a live connection. The reply streams over the WebSocket. [rewind] makes
     * it an edited message (see [PromptBody.rewind]): only for a connection that reported
     * `rewind_supported`.
     */
    suspend fun prompt(
        connectionId: String,
        blocks: List<PromptInputBlock>,
        folderId: Int?,
        conversationId: Int?,
        clientMessageId: String?,
        rewind: RewindTargetBody? = null,
    ) {
        send("acp_prompt", encode(PromptBody(connectionId, blocks, folderId, conversationId, clientMessageId, rewind)))
    }

    /** Cancel the in-flight turn on a connection. */
    suspend fun cancel(connectionId: String) {
        send("acp_cancel", encode(ConnectionIdBody(connectionId)))
    }

    /**
     * Stop one AIR async task (`_session/async_task/stop`). The adapter's own verdict: false for
     * a task it declines to stop (unknown, already finished, a stop already in flight).
     */
    suspend fun stopAsyncTask(connectionId: String, taskId: String): Boolean =
        decode(send("acp_stop_async_task", encode(StopAsyncTaskBody(connectionId, taskId))), Boolean.serializer())

    /** Pause or clear the session's active goal (codex `/goal`, claude's neutral goal). */
    suspend fun goalControl(connectionId: String, action: String) {
        send("acp_goal_control", encode(GoalControlBody(connectionId, action)))
    }

    /**
     * Fork the session at [forkFromTurnId] (a transcript turn id; null = the tail). The same
     * connection goes on in the fork, and this conversation with it; a sibling row keeps the
     * history as it was. Refused with [ApiError.TurnInProgress] while a turn runs.
     */
    suspend fun fork(connectionId: String, conversationId: Int?, folderId: Int?, forkFromTurnId: String?): ForkResult =
        decodeCamel(
            send("acp_fork", encode(ForkBody(connectionId, conversationId, folderId, forkFromTurnId))),
            ForkResult.serializer(),
        )

    /** End a connection and its agent process. The conversation stays; the next prompt
     *  connects afresh and resumes it (how a settings change made after spawn applies). */
    suspend fun disconnect(connectionId: String) {
        send("acp_disconnect", encode(ConnectionIdBody(connectionId)))
    }

    /** Resolve a `permission_request` (or ExitPlanMode) by picking an option. */
    suspend fun respondPermission(connectionId: String, requestId: String, optionId: String) {
        send("acp_respond_permission", encode(RespondPermissionBody(connectionId, requestId, optionId)))
    }

    /** Answer an `ask_user_question`. Pass [QuestionAnswer.dismissed] to decline. */
    suspend fun answerQuestion(connectionId: String, questionId: String, answer: QuestionAnswer) {
        send("acp_answer_question", encode(AnswerQuestionBody(connectionId, questionId, answer)))
    }

    /**
     * Resolve Grok's blocked `exit_plan_mode`. The backend broadcasts
     * `plan_approval_resolved` so every client viewing the conversation clears its
     * card, then unblocks the parked ext request.
     */
    suspend fun answerPlanApproval(
        connectionId: String,
        approvalId: String,
        decision: PlanApprovalDecision,
        feedback: String?,
    ) {
        send(
            "acp_answer_plan_approval",
            encode(AnswerPlanApprovalBody(connectionId, approvalId, PlanApprovalAnswer(decision, feedback))),
        )
    }

    /** Pin or unpin a conversation (server `update_conversation_pinned`). */
    suspend fun setPinned(conversationId: Int, pinned: Boolean) {
        send("update_conversation_pinned", encode(UpdateConversationPinnedBody(conversationId, pinned)))
    }

    /** Rename a conversation (server `update_conversation_title`). */
    suspend fun renameConversation(conversationId: Int, title: String) {
        send("update_conversation_title", encode(UpdateConversationTitleBody(conversationId, title)))
    }

    /** Set a conversation's lifecycle status (server `update_conversation_status`). */
    suspend fun setStatus(conversationId: Int, status: String) {
        send("update_conversation_status", encode(UpdateConversationStatusBody(conversationId, status)))
    }

    /**
     * Move root conversations (their delegation children with them) to another open folder.
     * The agent works there from the next message on; an idle connection is torn down, and a
     * busy one skips its conversation. Only an unusable target fails the whole call.
     */
    suspend fun moveConversations(conversationIds: List<Int>, targetFolderId: Int): MoveConversationsResult =
        decodeCamel(
            send("move_conversations", encode(MoveConversationsBody(conversationIds, targetFolderId))),
            MoveConversationsResult.serializer(),
        )

    // Conversation tags (all camelCase in, snake_case out).

    /** Every tag: global ones first, then by folder, each scope in its order. */
    suspend fun listConversationTags(): List<ConversationTag> =
        decode(send("list_conversation_tags", encode(EmptyBody)), ListSerializer(ConversationTag.serializer()))

    /** A new tag at the end of its scope. Null [folderId] = global; a worktree's folder gives
     *  its repo's scope. The server trims the name and caps it at 64 characters. */
    suspend fun createConversationTag(folderId: Int?, name: String, color: String): ConversationTag =
        decode(
            send("create_conversation_tag", encode(CreateConversationTagBody(folderId, name, color))),
            ConversationTag.serializer(),
        )

    /** Rename and/or recolour a tag; a null field is left alone. */
    suspend fun updateConversationTag(tagId: Int, name: String?, color: String?): ConversationTag =
        decode(
            send("update_conversation_tag", encode(UpdateConversationTagBody(tagId, name, color))),
            ConversationTag.serializer(),
        )

    /** Delete a tag, taking it off every conversation that has it. */
    suspend fun deleteConversationTag(tagId: Int) {
        send("delete_conversation_tag", encode(ConversationTagIdBody(tagId)))
    }

    /** One scope's complete order: each id takes its position in [tagIds]. */
    suspend fun reorderConversationTags(tagIds: List<Int>) {
        send("reorder_conversation_tags", encode(ReorderConversationTagsBody(tagIds)))
    }

    /** Put tags on or take them off a conversation; answers with its summary as it now stands. */
    suspend fun updateConversationTags(conversationId: Int, add: List<Int>, remove: List<Int>): ConversationSummary =
        decode(
            send("update_conversation_tags", encode(UpdateConversationTagsBody(conversationId, add, remove))),
            ConversationSummary.serializer(),
        )

    suspend fun conversationBranchTag(): BranchTagSetting =
        decode(send("get_conversation_branch_tag", encode(EmptyBody)), BranchTagSetting.serializer())

    /** Save the whole setting (both fields). */
    suspend fun updateConversationBranchTag(enabled: Boolean, color: String): BranchTagSetting =
        decode(
            send("update_conversation_branch_tag", encode(UpdateBranchTagBody(enabled, color))),
            BranchTagSetting.serializer(),
        )

    // Ask conversations (server ≥ 0.49).

    /** Open an ask conversation under [parentConversationId], running in [folderId]. The answer
     *  is camelCase ([AskConversationCreated]). */
    suspend fun createAskConversation(
        parentConversationId: Int,
        folderId: Int,
        agentType: AgentType,
        title: String?,
    ): AskConversationCreated =
        decodeCamel(
            send(
                "create_ask_conversation",
                encode(CreateAskConversationBody(parentConversationId, folderId, agentType, title)),
            ),
            AskConversationCreated.serializer(),
        )

    /** The ask conversations filed under [parentConversationId], newest first (snake_case rows). */
    suspend fun listAskConversations(parentConversationId: Int): List<ConversationSummary> =
        decode(
            send("list_ask_conversations", encode(ParentConversationBody(parentConversationId))),
            ListSerializer(ConversationSummary.serializer()),
        ).let(::listedConversations)

    /** Turn an ask conversation into an ordinary one (a quiet no-op for one that is not). */
    suspend fun detachAskConversation(conversationId: Int) {
        send("detach_ask_conversation", encode(ConversationIdBody(conversationId)))
    }

    /** Permanently delete a conversation (server `delete_conversation`). */
    suspend fun deleteConversation(conversationId: Int) {
        send("delete_conversation", encode(ConversationIdBody(conversationId)))
    }

    // endregion

    // region Projects / Git / filesystem

    /** Register/open a folder by absolute path; returns the upserted [FolderDetail]. */
    suspend fun openFolder(path: String): FolderDetail =
        decode(send("open_folder", encode(PathBody(path))), FolderDetail.serializer())

    /** The server's home directory (bare JSON string). */
    suspend fun getHomeDirectory(): String =
        decodeConnectionId(send("get_home_directory", encode(EmptyBody)))

    /** Directories under [path] (browser; dirs only). */
    suspend fun listDirectoryEntries(path: String): List<DirectoryEntry> =
        decode(send("list_directory_entries", encode(PathBody(path))), ListSerializer(DirectoryEntry.serializer()))

    /** Files + directories under [path] (file browser; camelCase wire). */
    suspend fun listDirectoryWithFiles(path: String): List<DirectoryItem> =
        decodeCamel(send("list_directory_with_files", encode(PathBody(path))), ListSerializer(DirectoryItem.serializer()))

    /** Read a file's text (path is relative to [rootPath]). */
    suspend fun readFilePreview(rootPath: String, path: String): FilePreviewContent =
        decode(send("read_file_preview", encode(ReadFilePreviewBody(rootPath, path))), FilePreviewContent.serializer())

    /** Working-tree changes. Throws [ApiError.Server] with code `not_a_git_repository` if not a repo. */
    suspend fun gitStatus(path: String, showAllUntracked: Boolean = true): List<GitStatusEntry> =
        decode(send("git_status", encode(GitStatusBody(path, showAllUntracked))), ListSerializer(GitStatusEntry.serializer()))

    /** Commit history (newest first). */
    suspend fun gitLog(path: String, limit: Int? = null): GitLogResult =
        decode(send("git_log", encode(GitLogBody(path, limit))), GitLogResult.serializer())

    /** Working-tree diff (bare unified-diff string; empty if none). */
    suspend fun gitDiff(path: String, file: String? = null): String =
        decodeBareString(send("git_diff", encode(GitDiffBody(path, file))))

    /** A single commit's diff (bare unified-diff string). Pass the full 40-char SHA. */
    suspend fun gitShowDiff(path: String, commit: String, file: String? = null): String =
        decodeBareString(send("git_show_diff", encode(GitShowDiffBody(path, commit, file))))

    /** Clone a repo into [targetDir] (full destination path). Long-running. */
    suspend fun cloneRepository(url: String, targetDir: String, credentials: GitCredentials?) {
        send("clone_repository", encode(CloneRepositoryBody(url, targetDir, credentials)))
    }

    /** Local + remote + worktree branch names. */
    suspend fun gitListAllBranches(path: String): GitBranchList =
        decode(send("git_list_all_branches", encode(PathBody(path))), GitBranchList.serializer())

    /** Current branch name, or null for detached HEAD / non-git. */
    suspend fun getGitBranch(path: String): String? {
        val text = send("get_git_branch", encode(PathBody(path)))
        if (isJsonNull(text)) return null
        return runCatching { CodegJson.response.decodeFromString(String.serializer(), text) }.getOrNull()
    }

    /** Check out an existing branch. */
    suspend fun gitCheckout(path: String, branchName: String) {
        send("git_checkout", encode(GitCheckoutBody(path, branchName)))
    }

    /** Create and check out a new branch. */
    suspend fun gitNewBranch(path: String, branchName: String, startPoint: String? = null) {
        send("git_new_branch", encode(GitNewBranchBody(path, branchName, startPoint)))
    }

    /** Resolve where [branch] is checked out, relative to the repo at [repoPath]. */
    suspend fun resolveWorktreeFolder(repoPath: String, branch: String): WorktreeResolution =
        decode(send("resolve_worktree_folder", encode(ResolveWorktreeFolderBody(repoPath, branch))), WorktreeResolution.serializer())

    /** Register a worktree directory as a folder (parented to [sourceFolderId]); returns it. */
    suspend fun openWorktreeFolder(path: String, sourceFolderId: Int): FolderDetail =
        decode(send("open_worktree_folder", encode(OpenWorktreeFolderBody(path, sourceFolderId))), FolderDetail.serializer())

    /**
     * Commit [files] (repo-root-relative paths) with [message]. The server stages
     * the listed files itself, so untracked paths commit directly. [folderId] lets
     * the server broadcast a commit event to other workspace clients.
     */
    suspend fun gitCommit(path: String, message: String, files: List<String>, folderId: Int? = null): GitCommitResult =
        decode(send("git_commit", encode(GitCommitBody(folderId, path, message, files))), GitCommitResult.serializer())

    /**
     * Push the current branch to [remote] (null = the branch's upstream / default).
     * [credentials] is optional — the server falls back to stored GitHub accounts and
     * throws `authentication_failed` when none match.
     */
    suspend fun gitPush(path: String, remote: String? = null, credentials: GitCredentials? = null, folderId: Int? = null): GitPushResult =
        decode(send("git_push", encode(GitPushBody(folderId, path, remote, credentials))), GitPushResult.serializer())

    /** Pull (fetch + merge) the current branch's upstream; reports changed files + any conflict. */
    suspend fun gitPull(path: String, credentials: GitCredentials? = null): GitPullResult =
        decode(send("git_pull", encode(GitPullBody(path, credentials))), GitPullResult.serializer())

    /** Fetch all remotes. Returns the raw fetch summary text (bare JSON string). */
    suspend fun gitFetch(path: String, credentials: GitCredentials? = null): String =
        decodeBareString(send("git_fetch", encode(GitFetchBody(path, credentials))))

    /** Branch + remotes + tracking remote — drives the Commits tab sync header. */
    suspend fun gitPushInfo(path: String): GitPushInfo =
        decode(send("git_push_info", encode(PathBody(path))), GitPushInfo.serializer())

    /** The repo's configured remotes (used to resolve the origin host for credentials). */
    suspend fun gitListRemotes(path: String): List<GitRemote> =
        decode(send("git_list_remotes", encode(PathBody(path))), ListSerializer(GitRemote.serializer()))

    /** Stage (`git add`) untracked/modified [files] so git starts tracking them. */
    suspend fun gitAddFiles(path: String, files: List<String>) {
        send("git_add_files", encode(GitAddFilesBody(path, files)))
    }

    /** Discard a tracked file's working-tree + staged changes (`git restore --source=HEAD`). */
    suspend fun gitRollbackFile(path: String, file: String) {
        send("git_rollback_file", encode(PathFileBody(path, file)))
    }

    /**
     * Delete a file (or directory) under [rootPath] from disk — [path] is relative
     * to [rootPath]. Used to remove an untracked file from the Changes tab (untracked
     * files have no HEAD to `gitRollbackFile` back to).
     */
    suspend fun deleteFileTreeEntry(rootPath: String, path: String) {
        send("delete_file_tree_entry", encode(DeleteFileTreeEntryBody(rootPath, path)))
    }

    /** Decode a bare JSON string response, tolerating empty/null as "". */
    private fun decodeBareString(text: String): String =
        if (isJsonNull(text)) "" else runCatching {
            CodegJson.response.decodeFromString(String.serializer(), text)
        }.getOrDefault("")

    /** Decode a camelCase-wire response (e.g. `list_directory_with_files`). */
    private fun <T> decodeCamel(text: String, deserializer: DeserializationStrategy<T>): T =
        runCatching { CodegJson.camel.decodeFromString(deserializer, text) }
            .getOrElse { throw ApiError.Decoding(it.message ?: "Failed to decode response") }

    // endregion

    // region Work tasks (the board; every route is `POST /api/work_task_*`)

    /** Every task of every folder, archived ones included (the board filters client-side). */
    suspend fun workTaskList(folderId: Int? = null): List<WorkTask> =
        decode(send("work_task_list", encode(WorkTaskListBody(folderId))), ListSerializer(WorkTask.serializer()))

    /** One task, with `conversation_selection` on 0.48+ (never the list-only live fields). */
    suspend fun workTaskGet(id: Int): WorkTask =
        decode(send("work_task_get", encode(IdBody(id))), WorkTask.serializer())

    /** The task's timeline, oldest first. */
    suspend fun workTaskEvents(taskId: Int, limit: Int = 500): List<WorkTaskEvent> =
        decode(send("work_task_events", encode(WorkTaskEventsBody(taskId, limit))), ListSerializer(WorkTaskEvent.serializer()))

    /** How many tasks need the user (not archived, not put aside). */
    suspend fun workTaskAttentionCount(): Long =
        decode(send("work_task_attention_count", encode(EmptyBody)), Long.serializer())

    suspend fun workTaskChangedFiles(id: Int): List<WorkTaskChangedFile> =
        decode(send("work_task_changed_files", encode(IdBody(id))), ListSerializer(WorkTaskChangedFile.serializer()))

    /** Unified diff of the worktree vs the task's base — one [file], or all of them. */
    suspend fun workTaskDiff(id: Int, file: String? = null): String =
        decodeBareString(send("work_task_diff", encode(WorkTaskDiffBody(id, file))))

    suspend fun workTaskTemplateList(): List<WorkTaskTemplate> =
        decode(send("work_task_template_list", encode(EmptyBody)), ListSerializer(WorkTaskTemplate.serializer()))

    /** Save a template (upsert by exact name). */
    suspend fun workTaskTemplateSave(draft: WorkTaskTemplateDraftBody): WorkTaskTemplate =
        decode(send("work_task_template_save", encode(WorkTaskTemplateSaveBody(draft))), WorkTaskTemplate.serializer())

    suspend fun workTaskTemplateDelete(id: Int) {
        send("work_task_template_delete", encode(IdBody(id)))
    }

    suspend fun workTaskCreate(draft: WorkTaskDraftBody): WorkTask =
        decode(send("work_task_create", encode(WorkTaskCreateBody(draft))), WorkTask.serializer())

    suspend fun workTaskUpdate(body: WorkTaskUpdateBody): WorkTask =
        decode(send("work_task_update", encode(body)), WorkTask.serializer())

    suspend fun workTaskDelete(id: Int, deleteWorktree: Boolean) {
        send("work_task_delete", encode(WorkTaskDeleteBody(id, deleteWorktree)))
    }

    suspend fun workTaskReorder(folderId: Int, orderedIds: List<Int>) {
        send("work_task_reorder", encode(WorkTaskReorderBody(folderId, orderedIds)))
    }

    /** Plan a to-do's start ([scheduledAt] an RFC 3339 instant), or clear it with null —
     *  sent as an explicit `"scheduledAt": null`. */
    suspend fun workTaskSchedule(id: Int, scheduledAt: String?) {
        send("work_task_schedule", encode(workTaskScheduleBody(id, scheduledAt)))
    }

    suspend fun workTaskStart(id: Int) {
        send("work_task_start", encode(IdBody(id)))
    }

    suspend fun workTaskCancel(body: WorkTaskCancelBody) {
        send("work_task_cancel", encode(body))
    }

    /** Claim every unplanned to-do of [folderId] (null: of every project); how many were claimed. */
    suspend fun workTaskStartAll(folderId: Int?): Int {
        val body = JsonObject(mapOf("folderId" to (folderId?.let(::JsonPrimitive) ?: JsonNull)))
        return decode(send("work_task_start_all", CodegJson.request.encodeToString(JsonObject.serializer(), body), timeoutMillis = DISPATCH_TIMEOUT_MS), Int.serializer())
    }

    /** failed → queued, with an optional note (and, after a confirm, past the duplicate-source guard). */
    suspend fun workTaskRetry(body: WorkTaskRestartBody) {
        send("work_task_retry", encode(body), timeoutMillis = DISPATCH_TIMEOUT_MS)
    }

    /** canceled → todo; `continueSession` (0.50.1+) resumes the canceled session at the next start. */
    suspend fun workTaskRequeue(body: WorkTaskRestartBody) {
        send("work_task_requeue", encode(body))
    }

    /** A follow-up on a reviewed task: the agent picks it back up in its own session. */
    suspend fun workTaskReturn(body: WorkTaskReturnBody) {
        send("work_task_return", encode(body), timeoutMillis = DISPATCH_TIMEOUT_MS)
    }

    /** Settle a run held open for its background work now (0.45+). */
    suspend fun workTaskStopBackgroundWait(id: Int) {
        send("work_task_stop_background_wait", encode(IdBody(id)))
    }

    /** Dispatch the merge (validation + agent spawn); `true` = it joined the project's merge queue. */
    suspend fun workTaskMerge(body: WorkTaskMergeBody): Boolean =
        decode(send("work_task_merge", encode(body), timeoutMillis = DISPATCH_TIMEOUT_MS), Boolean.serializer())

    suspend fun workTaskMergeUnqueue(id: Int) {
        send("work_task_merge_unqueue", encode(IdBody(id)))
    }

    /** Accept a reviewed task with nothing to merge (review → done). */
    suspend fun workTaskComplete(body: WorkTaskCompleteBody) {
        send("work_task_complete", encode(body), timeoutMillis = DISPATCH_TIMEOUT_MS)
    }

    suspend fun workTaskDefer(id: Int, deferred: Boolean) {
        send("work_task_defer", encode(WorkTaskDeferBody(id, deferred)))
    }

    suspend fun workTaskArchive(id: Int, archived: Boolean) {
        send("work_task_archive", encode(WorkTaskArchiveBody(id, archived)))
    }

    /** Remove a settled task's worktree, or retry a cleanup that failed. */
    suspend fun workTaskCleanup(id: Int) {
        send("work_task_cleanup", encode(IdBody(id)), timeoutMillis = DISPATCH_TIMEOUT_MS)
    }

    /** What the task's worktree holds uncommitted — what a delivery would commit first. */
    suspend fun workTaskUncommittedFiles(id: Int): List<WorkTaskUncommittedFile> =
        decode(send("work_task_uncommitted_files", encode(IdBody(id))), ListSerializer(WorkTaskUncommittedFile.serializer()))

    /** Store the thread comment's answer for the round shown (before an acceptance). */
    suspend fun workTaskSetWriteback(body: WorkTaskSetWritebackBody) {
        send("work_task_set_writeback", encode(body))
    }

    /** Push the task's branch and open / update its pull request; the pull request URL. Awaits the push. */
    suspend fun workTaskDeliverPr(body: WorkTaskDeliverPrBody): String =
        decodeBareString(send("work_task_deliver_pr", encode(body), timeoutMillis = DELIVER_TIMEOUT_MS))

    /** The forge repository a project folder's `origin` names, or null when it has none. */
    suspend fun folderForgeRemote(folderId: Int): ForgeRemote? {
        val text = send("folder_forge_remote", encode(WorkTaskFolderBody(folderId)))
        return if (isJsonNull(text)) null else decode(text, ForgeRemote.serializer())
    }

    /** One settings row as stored ([folderId] 0 = the global defaults), built-in defaults when absent; raw. */
    suspend fun workTaskSettingsGet(folderId: Int): JsonObject =
        decode(send("work_task_settings_get", encode(WorkTaskFolderBody(folderId))), JsonObject.serializer())

    /** The folder's own settings row, raw, or null while it follows the global defaults. */
    suspend fun workTaskSettingsGetOwn(folderId: Int): JsonObject? {
        val text = send("work_task_settings_get_own", encode(WorkTaskFolderBody(folderId)))
        return if (isJsonNull(text)) null else decode(text, JsonObject.serializer())
    }

    /** Replace a settings row wholesale — send the row as read, with only the edited keys changed. */
    suspend fun workTaskSettingsSet(folderId: Int, settings: JsonObject) {
        val body = JsonObject(mapOf("folderId" to JsonPrimitive(folderId), "settings" to settings))
        send("work_task_settings_set", CodegJson.request.encodeToString(JsonObject.serializer(), body))
    }

    /** Drop the folder's own row: it follows the global defaults again. */
    suspend fun workTaskSettingsDelete(folderId: Int) {
        send("work_task_settings_delete", encode(WorkTaskFolderBody(folderId)))
    }

    /** One page of the project's forge issues or pull requests (the repository is the folder's own `origin`). */
    suspend fun forgeListIssues(folderId: Int, query: ForgeListQuery): ForgeIssueList =
        decode(send("forge_list_issues", encode(ForgeListBody(folderId, query))), ForgeIssueList.serializer())

    /** Mint a to-do from a forge item: the new task, the live one already handling it, or a repository mismatch. */
    suspend fun workTaskCreateFromForge(draft: ForgeTaskDraftBody): ForgeCreateResult {
        val obj = decode(send("work_task_create_from_forge", encode(ForgeCreateBody(draft))), JsonObject.serializer())
        val outcome = (obj["outcome"] as? JsonPrimitive)?.contentOrNull
        fun task(key: String) = obj[key]?.let { CodegJson.response.decodeFromJsonElement(WorkTask.serializer(), it) }
            ?: throw ApiError.Decoding("work_task_create_from_forge: no $key")
        return when (outcome) {
            "created" -> ForgeCreateResult.Created(task("task"))
            "duplicate" -> ForgeCreateResult.Duplicate(task("existing"))
            "folder_mismatch" -> ForgeCreateResult.FolderMismatch(
                obj["folder_remote"]?.takeUnless { it is JsonNull }?.let { CodegJson.response.decodeFromJsonElement(ForgeRemote.serializer(), it) },
            )
            else -> throw ApiError.Decoding("work_task_create_from_forge: unknown outcome $outcome")
        }
    }

    /** The folder's effective task settings (own row → global → built-in), raw. */
    suspend fun workTaskSettingsEffective(folderId: Int): JsonObject =
        decode(send("work_task_settings_effective", encode(WorkTaskFolderBody(folderId))), JsonObject.serializer())

    // endregion

    // region Settings

    /** Reusable message templates. */
    suspend fun quickMessagesList(): List<QuickMessage> =
        decode(send("quick_messages_list", encode(EmptyBody)), ListSerializer(QuickMessage.serializer()))

    suspend fun quickMessageCreate(title: String, content: String): QuickMessage =
        decode(send("quick_messages_create", encode(QuickMessageCreateBody(title, content))), QuickMessage.serializer())

    suspend fun quickMessageUpdate(id: Int, title: String, content: String): QuickMessage =
        decode(send("quick_messages_update", encode(QuickMessageUpdateBody(id, title, content))), QuickMessage.serializer())

    suspend fun quickMessageDelete(id: Int) {
        send("quick_messages_delete", encode(IdBody(id)))
    }

    suspend fun quickMessagesReorder(ids: List<Int>) {
        send("quick_messages_reorder", encode(QuickMessageReorderBody(ids)))
    }

    /** "Live feedback" conversation-tool toggle. */
    suspend fun getFeedbackEnabled(): Boolean =
        decode(send("get_feedback_settings", encode(EmptyBody)), EnabledFlag.serializer()).enabled

    suspend fun setFeedbackEnabled(enabled: Boolean) {
        send("set_feedback_settings", encode(EnabledSettingsBody(EnabledFlag(enabled))))
    }

    /** "Ask user questions" conversation-tool toggle. */
    suspend fun getQuestionEnabled(): Boolean =
        decode(send("get_question_settings", encode(EmptyBody)), EnabledFlag.serializer()).enabled

    suspend fun setQuestionEnabled(enabled: Boolean) {
        send("set_question_settings", encode(EnabledSettingsBody(EnabledFlag(enabled))))
    }

    /** Multi-agent delegation settings (raw object; the UI patches scalars and re-sends). */
    suspend fun getDelegationSettings(): JsonObject =
        (runCatching { CodegJson.response.parseToJsonElement(send("get_delegation_settings", encode(EmptyBody))) }
            .getOrNull() as? JsonObject) ?: JsonObject(emptyMap())

    suspend fun setDelegationSettings(settings: JsonObject) {
        val body = JsonObject(mapOf("settings" to settings)).toString()
        send("set_delegation_settings", body)
    }

    /**
     * The model providers, each element in whichever shape it came (`endpoints` present ⇒ V2,
     * server ≥ 0.50.1). Decoded with the camelCase codec: a V2 element nests camelCase
     * objects (`baseUrl`, `contextWindow`, `agentType`), which the snake_case codec's naming
     * strategy would look up as `base_url` (see `CodecRulesTest`).
     */
    suspend fun listModelProviders(): List<ProviderView> =
        decodeCamel(send("list_model_providers", encode(EmptyBody)), ListSerializer(ModelProviderInfo.serializer()))
            .map { it.toView() }

    /** Create a provider in [schema]'s shape; a 422 that means the other shape is retried once
     *  in it ([ProviderShapeFlip]). */
    suspend fun createModelProvider(write: ProviderCreate, schema: ProviderSchema): ProviderWriteResult =
        writeProvider("create_model_provider", ProviderShapeFlip.Op.CREATE, schema) { shape ->
            when (shape) {
                ProviderSchema.V2 -> write.v2?.let { encode(CreateModelProviderV2Body(it)) }
                ProviderSchema.V1 -> write.v1?.let { encode(it) }
            }
        }

    /** Update a provider in [schema]'s shape (see [createModelProvider]). */
    suspend fun updateModelProvider(write: ProviderUpdate, schema: ProviderSchema): ProviderWriteResult =
        writeProvider("update_model_provider", ProviderShapeFlip.Op.UPDATE, schema) { shape ->
            when (shape) {
                ProviderSchema.V2 -> write.v2?.let { encode(UpdateModelProviderV2Body(it)) }
                ProviderSchema.V1 -> write.v1?.let { encode(it) }
            }
        }

    private suspend fun writeProvider(
        route: String,
        op: ProviderShapeFlip.Op,
        schema: ProviderSchema,
        bodyFor: (ProviderSchema) -> String?,
    ): ProviderWriteResult {
        val first = bodyFor(schema) ?: throw IllegalArgumentException("No $schema body")
        val (shape, text) = try {
            schema to send(route, first)
        } catch (e: ApiError.Server) {
            if (!ProviderShapeFlip.shouldFlip(schema, op, e.status, e.rawBody)) throw e
            val other = if (schema == ProviderSchema.V1) ProviderSchema.V2 else ProviderSchema.V1
            // Refused while deserializing: nothing happened, so the other shape is safe to try —
            // when this edit can be said in it without loss.
            val retry = bodyFor(other) ?: throw ProviderShapeChangedException(e, other)
            other to send(route, retry)
        }
        return ProviderWriteResult(shape, affectedRunningSessionsOf(text))
    }

    /** `affectedRunningSessions` off an update's result (a create's has none). */
    private fun affectedRunningSessionsOf(text: String): Int =
        runCatching {
            (CodegJson.camel.parseToJsonElement(text) as? JsonObject)
                ?.get("affectedRunningSessions")?.let { (it as? JsonPrimitive)?.intOrNull }
        }.getOrNull() ?: 0

    suspend fun deleteModelProvider(id: Int) {
        send("delete_model_provider", encode(IdBody(id)))
    }

    /** Server HTTP proxy settings. */
    suspend fun getSystemProxySettings(): SystemProxySettings =
        decode(send("get_system_proxy_settings", encode(EmptyBody)), SystemProxySettings.serializer())

    suspend fun updateSystemProxySettings(enabled: Boolean, proxyUrl: String?) {
        val body = buildJsonObject {
            putJsonObject("settings") {
                put("enabled", enabled)
                put("proxy_url", proxyUrl)
            }
        }.toString()
        send("update_system_proxy_settings", body)
    }

    /** Check for a server-side codeg update (camelCase wire). */
    suspend fun checkAppUpdate(): AppUpdateCheckResult =
        decodeCamel(send("check_app_update", encode(EmptyBody)), AppUpdateCheckResult.serializer())

    /** Every agent's MCP servers, never merged (`mcp_inventory`, server ≥ 0.46.0). */
    suspend fun mcpInventory(): McpInventory =
        decode(send("mcp_inventory", encode(EmptyBody)), McpInventory.serializer())

    /**
     * Carry out [ops] against the files as [basis] says they were read (`mcp_apply`) — or, with
     * [preflight], check everything and write nothing. Business failures (a file changed
     * elsewhere, a busy lock, a write that failed part-way) come back in the 200 result.
     */
    suspend fun mcpApply(basis: Map<String, String>, ops: List<McpOp>, preflight: Boolean): McpApplyResult =
        decode(send("mcp_apply", mcpApplyBody(basis, ops, preflight)), McpApplyResult.serializer())

    /** The servers pasted text names (`mcp_parse_snippet`); writes nothing. */
    suspend fun mcpParseSnippet(text: String): McpSnippet =
        decode(send("mcp_parse_snippet", buildJsonObject { put("text", text) }.toString()), McpSnippet.serializer())

    /**
     * Registered agents. Agent types this build doesn't recognise — a newer server exposing
     * more than the app knows (this build recognises every current server type through
     * [AgentType.CURSOR], so this is a forward-compat safety net) — KEEP their own identity as
     * [AgentType.Unknown] rather than collapsing onto [AgentType.CLAUDE_CODE] during decode.
     * Otherwise each would masquerade as Claude Code and the Agents list, keyed by `agentType`,
     * would hit duplicate keys and crash its LazyColumn. See [decodeAgentList].
     */
    suspend fun acpListAgents(): List<AcpAgentInfo> {
        val text = send("acp_list_agents", encode(EmptyBody))
        return runCatching { decodeAgentList(text) }
            .getOrElse { throw ApiError.Decoding(it.message ?: "Failed to decode response") }
    }

    /**
     * Probe the server's launch environment for one agent (`acp_preflight`).
     *
     * This client reads it for one thing: [AgentPreflight.adapter], the explainer for agents
     * codeg launches through an ACP adapter rather than the vendor CLI. Cheap for those — the
     * adapter probe is path resolution only, no `--version` spawns — but the surrounding
     * toolchain checks can spawn `node`/`npm`, so callers should treat it as slow and
     * best-effort rather than gating a screen on it.
     */
    suspend fun acpPreflight(agentType: AgentType): AgentPreflight =
        decode(send("acp_preflight", encode(AgentTypeBody(agentType))), AgentPreflight.serializer())

    /**
     * Replace an agent's enabled flag, full env map, and model-provider link in one
     * call (`acp_update_agent_env`) — used both by the enable toggle and the
     * detail/config editor. Pass the *live* enabled value (toggling is a separate op).
     */
    suspend fun acpUpdateAgentEnv(agentType: AgentType, enabled: Boolean, env: Map<String, String>, binding: ProviderBindingArgs) {
        send(
            "acp_update_agent_env",
            encode(UpdateAgentEnvBody(agentType, enabled, env, binding.providerId, binding.protocol, binding.model)),
        )
    }

    /**
     * Write an agent's native config files (`acp_update_agent_config`). Every payload
     * key is always sent (explicit `null` when not applicable for the agent type),
     * matching the web/iOS clients which never omit them.
     *
     * Grok's `XAI_API_KEY` rides the env (`acpUpdateAgentEnv`); its two controls + the
     * raw `~/.grok/config.toml` come through [grokConfigToml]. The Android client
     * patches the controls into the FULL config.toml itself (see AgentToml.patchGrok)
     * and sends that as [grokConfigToml] — deliberately leaving `grokStructured` an
     * explicit `null`. Sending `grokStructured` would omit the web-only custom-model /
     * `[session]` fields, and the server treats an omitted field as "delete", wiping
     * config the mobile panel never exposes; persisting our verbatim toml preserves it.
     *
     * Cursor's `cursorStructured` is safe to send, unlike Grok's: the server treats an
     * absent field there as "leave that key alone" (a patch), not "delete", so the
     * panel's two rule lists + sandbox mode merge onto the on-disk cli-config.json
     * while the CLI's own keys survive. A null field is therefore OMITTED, not sent as
     * an explicit null.
     */
    suspend fun acpUpdateAgentConfig(
        agentType: AgentType,
        configJson: String?,
        opencodeAuthJson: String?,
        codexAuthJson: String?,
        codexConfigToml: String?,
        grokConfigToml: String? = null,
        cursorCliConfigJson: String? = null,
        cursorStructured: CursorStructuredConfig? = null,
    ) {
        val body = buildJsonObject {
            put("agentType", agentType.wire)
            put("configJson", configJson)
            put("opencodeAuthJson", opencodeAuthJson)
            put("codexAuthJson", codexAuthJson)
            put("codexConfigToml", codexConfigToml)
            put("grokConfigToml", grokConfigToml)
            put("grokStructured", JsonNull)
            put("cursorCliConfigJson", cursorCliConfigJson)
            if (cursorStructured == null) {
                put("cursorStructured", JsonNull)
            } else {
                putJsonObject("cursorStructured") {
                    cursorStructured.sandboxMode?.let { put("sandboxMode", it) }
                    cursorStructured.permissionsAllow?.let { rules ->
                        putJsonArray("permissionsAllow") { rules.forEach { add(it) } }
                    }
                    cursorStructured.permissionsDeny?.let { rules ->
                        putJsonArray("permissionsDeny") { rules.forEach { add(it) } }
                    }
                }
            }
        }
        send("acp_update_agent_config", body.toString())
    }

    /**
     * Probe `cursor-agent status` for the Cursor panel's auth card. [apiKey] is the key
     * currently typed into the form (empty ⇒ test the browser login). Never throws for
     * an unauthenticated account — that's reported in the result — only for transport
     * failures.
     */
    suspend fun acpCursorAuthStatus(apiKey: String): CursorAuthStatus = decode(
        send("acp_cursor_auth_status", buildJsonObject { put("apiKey", apiKey) }.toString()),
        CursorAuthStatus.serializer(),
    )

    /**
     * Probe `cursor-agent models` for the Cursor panel's model picker. A probe that
     * could not run comes back as an empty list plus `error`.
     */
    suspend fun acpCursorListModels(apiKey: String): CursorModelsResult = decode(
        send("acp_cursor_list_models", buildJsonObject { put("apiKey", apiKey) }.toString()),
        CursorModelsResult.serializer(),
    )

    /**
     * Hermes' dedicated save path (`acp_update_hermes_config`). `apiKey`/`baseUrl`
     * follow [FieldEdit]: `Keep` omits the key, `Clear` sends explicit null
     * (= keep the stored secret), `Set` writes the value. `model`/`rawConfigYaml`
     * are omitted when null.
     */
    suspend fun acpUpdateHermesConfig(
        provider: String,
        model: String?,
        apiKey: FieldEdit,
        baseUrl: FieldEdit,
        rawConfigYaml: String? = null,
    ) {
        val body = buildJsonObject {
            put("provider", provider)
            if (model != null) put("model", model)
            when (apiKey) {
                FieldEdit.Keep -> {}
                FieldEdit.Clear -> put("apiKey", JsonNull)
                is FieldEdit.Set -> put("apiKey", apiKey.value)
            }
            when (baseUrl) {
                FieldEdit.Keep -> {}
                FieldEdit.Clear -> put("baseUrl", JsonNull)
                is FieldEdit.Set -> put("baseUrl", baseUrl.value)
            }
            if (rawConfigYaml != null) put("rawConfigYaml", rawConfigYaml)
        }
        send("acp_update_hermes_config", body.toString())
    }

    /** Kimi Code's dedicated save (apikey/login/raw). Returns affected running sessions. */
    suspend fun acpUpdateKimiCodeConfig(body: UpdateKimiCodeConfigBody): Int =
        decode(send("acp_update_kimi_code_config", encode(body)), Int.serializer())

    /** List a provider's models with a typed key (also validates the key). The response is
     *  camelCase on the wire, unlike most. */
    suspend fun listProviderModels(
        protocol: ProviderModelsProtocol,
        baseUrl: String,
        apiKey: String,
    ): ProviderModelList = listProviderModels(protocol, baseUrl, InlineModelsKeySource(apiKey))

    /** [listProviderModels] with any key source — a saved provider's ([ProviderModelsKeySource]). */
    suspend fun listProviderModels(
        protocol: ProviderModelsProtocol,
        baseUrl: String,
        keySource: ModelsKeySource,
        keyHeader: String? = null,
    ): ProviderModelList =
        decodeCamel(
            send("list_provider_models", encode(ListProviderModelsBody(ProviderModelsParams(protocol, baseUrl, keySource, keyHeader)))),
            ProviderModelList.serializer(),
        )

    /**
     * Read pi's native config projection (defaults + linked/custom providers). The
     * response is **camelCase** (unlike most responses), so it's decoded accordingly.
     */
    suspend fun acpLoadPiConfig(): PiConfigProjection =
        decodeCamel(send("acp_load_pi_config", encode(EmptyBody)), PiConfigProjection.serializer())

    /** pi's credentials/model save (native settings.json / auth.json / models.json). */
    suspend fun acpUpdatePiConfig(body: UpdatePiConfigBody) {
        send("acp_update_pi_config", encode(body))
    }

    /** Validate a BYO-pi command/binary path. Not-found is a normal (non-throwing) result. */
    suspend fun acpValidatePiCommand(command: String): PiCommandValidation =
        decodeCamel(send("acp_validate_pi_command", encode(ValidatePiCommandBody(command))), PiCommandValidation.serializer())

    /** Install / uninstall the global `pi` binary that pi-acp spawns (long-running). */
    suspend fun acpInstallPiBinary(taskId: String) {
        send("acp_install_pi_binary", encode(TaskIdBody(taskId)))
    }

    suspend fun acpUninstallPiBinary(taskId: String) {
        send("acp_uninstall_pi_binary", encode(TaskIdBody(taskId)))
    }

    // region Antigravity (server ≥ 0.50.0; camelCase responses)

    /**
     * Start Antigravity's browser-free sign-in (`agy acp --login`) for [methodId] — only
     * `oauth-personal` has one — and get its consent link. The server spawns the CLI and waits
     * up to 20 s for the link, hence the long ceiling. A newer start ends this one server-side.
     */
    suspend fun acpAntigravityLoginStart(methodId: String): AntigravityLoginStart = decodeCamel(
        send("acp_antigravity_login_start", buildJsonObject { put("methodId", methodId) }.toString(), timeoutMillis = ANTIGRAVITY_LOGIN_START_TIMEOUT_MS),
        AntigravityLoginStart.serializer(),
    )

    /** Finish it with the pasted authorization code (or the address the browser landed on).
     *  The CLI gets up to 180 s to exchange it: timing out first would lose a spent attempt's
     *  verdict. */
    suspend fun acpAntigravityLoginFinish(handle: String, redirect: String): AntigravityLoginOutcome = decodeCamel(
        send(
            "acp_antigravity_login_finish",
            buildJsonObject { put("handle", handle); put("redirect", redirect) }.toString(),
            timeoutMillis = ANTIGRAVITY_LOGIN_FINISH_TIMEOUT_MS,
        ),
        AntigravityLoginOutcome.serializer(),
    )

    /** Abandon a pending sign-in, ending its CLI process. A no-op for a handle no longer
     *  waiting. */
    suspend fun acpAntigravityLoginCancel(handle: String) {
        send("acp_antigravity_login_cancel", buildJsonObject { put("handle", handle) }.toString())
    }

    /** Discard the account Antigravity is signed in as (the CLI's ACP `logout`). Ends running
     *  Antigravity sessions first. */
    suspend fun acpAntigravitySignOut() {
        send("acp_antigravity_sign_out", encode(EmptyBody), timeoutMillis = ANTIGRAVITY_SIGN_OUT_TIMEOUT_MS)
    }

    // endregion

    /**
     * Upgrade a `system` agent's own install through its vendor updater, streaming its output
     * as `app://agent-install` events tagged with [taskId]. Returns the version probed after,
     * null when none could be read. The server gives the updater up to 15 minutes.
     */
    suspend fun acpUpdateSystemAgent(agentType: AgentType, taskId: String): String? {
        val text = send(
            "acp_update_system_agent",
            buildJsonObject { put("agentType", agentType.wire); put("taskId", taskId) }.toString(),
            timeoutMillis = SYSTEM_UPDATE_TIMEOUT_MS,
        )
        return if (isJsonNull(text)) null else decodeBareString(text).ifBlank { null }
    }

    // region DeepSeek provider routes (server ≥ 0.47.0; camelCase, `baseURL`)

    suspend fun acpLoadDeepseekProviderRoutes(): DeepSeekProviderRoutes =
        decodeCamel(send("acp_load_deepseek_provider_routes", encode(EmptyBody)), DeepSeekProviderRoutes.serializer())

    /** Replace the stored routes; null (or empty) clears them, leaving the official route. */
    suspend fun acpUpdateDeepseekProviderRoutes(routes: List<DeepSeekProviderRoute>?) {
        send("acp_update_deepseek_provider_routes", encode(DeepSeekRoutesBody(routes)))
    }

    // endregion

    /** Git installation detection / custom path. */
    suspend fun detectGit(): GitDetectResult =
        decode(send("detect_git", encode(EmptyBody)), GitDetectResult.serializer())

    suspend fun testGitPath(path: String): GitDetectResult =
        decode(send("test_git_path", encode(PathBody(path))), GitDetectResult.serializer())

    suspend fun getGitSettings(): GitSettings =
        decode(send("get_git_settings", encode(EmptyBody)), GitSettings.serializer())

    suspend fun updateGitSettings(customPath: String?) {
        val body = buildJsonObject { putJsonObject("settings") { put("custom_path", customPath) } }.toString()
        send("update_git_settings", body)
    }

    /** Linked GitHub accounts. */
    suspend fun getGitHubAccounts(): List<GitHubAccount> =
        decode(send("get_github_accounts", encode(EmptyBody)), GitHubAccountList.serializer()).accounts

    /** Validate a GitHub token against [serverUrl] before saving it as an account. */
    suspend fun validateGithubToken(serverUrl: String, token: String): GitHubTokenValidation =
        decode(send("validate_github_token", encode(ValidateGitHubTokenBody(serverUrl, token))), GitHubTokenValidation.serializer())

    /** Persist an account's keyring token (`save_account_token`). */
    suspend fun saveAccountToken(accountId: String, token: String) {
        send("save_account_token", encode(AccountTokenBody(accountId, token)))
    }

    /**
     * Full-replace the linked GitHub accounts. Wrapped `{settings:{accounts:[…]}}`
     * with **snake_case** account keys (this endpoint mirrors the server's settings
     * store, unlike the usual camelCase request bodies — same shape as
     * `update_git_settings`).
     */
    suspend fun updateGithubAccounts(accounts: List<GitHubAccount>) {
        val body = buildJsonObject {
            putJsonObject("settings") {
                putJsonArray("accounts") {
                    accounts.forEach { acc ->
                        add(buildJsonObject {
                            put("id", acc.id)
                            put("server_url", acc.serverUrl)
                            put("username", acc.username)
                            put("is_default", acc.isDefault)
                            putJsonArray("scopes") { acc.scopes.forEach { add(it) } }
                            acc.avatarUrl?.let { put("avatar_url", it) }
                            acc.createdAt?.let { put("created_at", it) }
                        })
                    }
                }
            }
        }.toString()
        send("update_github_accounts", body)
    }

    /** Per-agent markdown skills. */
    suspend fun listAgentSkills(agentType: AgentType): AgentSkillsListResult =
        decode(send("acp_list_agent_skills", encode(SkillListBody(agentType))), AgentSkillsListResult.serializer())

    suspend fun readAgentSkill(agentType: AgentType, scope: String, skillId: String): AgentSkillContent =
        decode(send("acp_read_agent_skill", encode(SkillReadBody(agentType, scope, skillId))), AgentSkillContent.serializer())

    /**
     * Write a skill. [create] (a new skill) asks the server to refuse a taken id
     * (`id_taken`) instead of overwriting it — server ≥ 0.46 only, so the caller gates it
     * on the version (an older server ignores it and overwrites).
     */
    suspend fun saveAgentSkill(
        agentType: AgentType,
        scope: String,
        skillId: String,
        content: String,
        layout: String?,
        create: Boolean = false,
    ) {
        send(
            "acp_save_agent_skill",
            encode(SkillSaveBody(agentType, scope, skillId, content, layout = layout, create = true.takeIf { create })),
        )
    }

    /**
     * The two-step skill delete (server ≥ 0.46 — the caller gates it on the version: an
     * older server ignores [preflight] and deletes). With [preflight] nothing is deleted and
     * the plan says what would be; the real delete sends back the plan's [ack].
     */
    suspend fun deleteAgentSkill(
        agentType: AgentType,
        scope: String,
        skillId: String,
        preflight: Boolean,
        ack: String? = null,
    ): SkillDeletePlan? {
        val text = send(
            "acp_delete_agent_skill",
            encode(SkillDeleteBody(agentType, scope, skillId, preflight = preflight, ack = ack)),
        )
        if (text.isBlank() || text.trim() == "null") return null
        return decode(text, SkillDeletePlan.serializer())
    }

    // region Composer (`/` menu skills, `@` file search)

    /**
     * The skills an agent's sessions can load from [workspacePath], for the composer's `/`·`$`
     * menu (`acp_list_agent_runtime_skills`). For OpenCode that is more than the Skills settings
     * page manages (`.claude` folders and the folders above the workspace); for every other
     * agent the two agree.
     */
    suspend fun listAgentRuntimeSkills(agentType: AgentType, workspacePath: String?): AgentSkillsListResult =
        decode(
            send("acp_list_agent_runtime_skills", encode(SkillListBody(agentType, workspacePath))),
            AgentSkillsListResult.serializer(),
        )

    /**
     * Rank the workspace's files against [query] server-side and return at most [limit]
     * (clamped 1…200 by the server). The first search of a cold root builds its index — the
     * backend bounds that at five minutes — so this one call waits as long as the web does
     * (`timeoutMs: 330_000`) instead of the 30s every other call gets.
     */
    suspend fun searchWorkspaceFiles(
        path: String,
        query: String,
        limit: Int,
        request: WorkspaceSearchRequest,
    ): List<WorkspaceFileEntry> =
        decode(
            send(
                "search_workspace_files",
                encode(WorkspaceFileSearchBody(path, query, limit, request)),
                timeoutMillis = FILE_SEARCH_TIMEOUT_MS,
            ),
            ListSerializer(WorkspaceFileEntry.serializer()),
        )

    /** Stop the search [request] names (and any older one of its consumer). */
    suspend fun cancelWorkspaceFileSearch(request: WorkspaceSearchRequest) {
        send("cancel_workspace_file_search", encode(CancelWorkspaceFileSearchBody(request)))
    }

    // endregion

    /** The global built-in expert catalog (`experts_list`). */
    suspend fun expertsList(): List<ExpertListItem> =
        decode(send("experts_list", encode(EmptyBody)), ListSerializer(ExpertListItem.serializer()))

    /** An expert's markdown content (`experts_read_content`, bare string). */
    suspend fun expertReadContent(expertId: String): String =
        decode(send("experts_read_content", encode(ExpertIdBody(expertId))), String.serializer())

    /**
     * Every expert's link state on every agent with a skills folder, in one call
     * (`experts_list_all_install_statuses`, camelCase; ≥ 0.44 — the per-expert
     * `experts_get_install_status` it replaces was removed in 0.46).
     */
    suspend fun expertsAllInstallStatuses(): List<ExpertInstallStatus> =
        decodeCamel(send("experts_list_all_install_statuses", encode(EmptyBody)), ListSerializer(ExpertInstallStatus.serializer()))

    /**
     * Turn experts on or off for agents (`experts_apply_links`, camelCase both ways). One
     * result per op, in order; a failed op does not stop the rest. Re-read
     * [expertsAllInstallStatuses] afterwards: an op on a shared folder changes other agents'
     * cells too.
     */
    suspend fun expertsApplyLinks(ops: List<ExpertLinkOp>): List<ExpertLinkOpResult> =
        decodeCamel(send("experts_apply_links", encode(ExpertApplyLinksBody(ops))), ListSerializer(ExpertLinkOpResult.serializer()))

    // region Chat channels

    suspend fun listChatChannels(): List<ChatChannelInfo> =
        decode(send("list_chat_channels", encode(EmptyBody)), ListSerializer(ChatChannelInfo.serializer()))

    suspend fun chatChannelStatus(): List<ChannelStatusInfo> =
        decode(send("get_chat_channel_status", encode(EmptyBody)), ListSerializer(ChannelStatusInfo.serializer()))

    suspend fun createChatChannel(
        name: String, channelType: ChannelType, configJson: String,
        enabled: Boolean, dailyReportEnabled: Boolean, dailyReportTime: String?,
    ): ChatChannelInfo = decode(
        send("create_chat_channel", encode(CreateChatChannelBody(name, channelType, configJson, enabled, dailyReportEnabled, dailyReportTime))),
        ChatChannelInfo.serializer(),
    )

    suspend fun updateChatChannel(body: UpdateChatChannelBody): ChatChannelInfo {
        val json = buildJsonObject {
            put("id", body.id)
            body.name?.let { put("name", it) }
            body.enabled?.let { put("enabled", it) }
            body.configJson?.let { put("configJson", it) }
            body.dailyReportEnabled?.let { put("dailyReportEnabled", it) }
            when (val t = body.dailyReportTime) {
                FieldEdit.Keep -> {}
                FieldEdit.Clear -> put("dailyReportTime", JsonNull)
                is FieldEdit.Set -> put("dailyReportTime", t.value)
            }
        }
        return decode(send("update_chat_channel", json.toString()), ChatChannelInfo.serializer())
    }

    suspend fun deleteChatChannel(id: Int) { send("delete_chat_channel", encode(IdBody(id))) }
    suspend fun connectChatChannel(id: Int) { send("connect_chat_channel", encode(IdBody(id))) }
    suspend fun disconnectChatChannel(id: Int) { send("disconnect_chat_channel", encode(IdBody(id))) }
    suspend fun testChatChannel(id: Int) { send("test_chat_channel", encode(IdBody(id))) }

    suspend fun saveChatChannelToken(channelId: Int, token: String) {
        send("save_chat_channel_token", encode(ChannelTokenBody(channelId, token)))
    }

    suspend fun chatChannelHasToken(channelId: Int): Boolean =
        runCatching { decode(send("get_chat_channel_has_token", encode(ChannelIdOnlyBody(channelId))), Boolean.serializer()) }.getOrDefault(false)

    suspend fun deleteChatChannelToken(channelId: Int) {
        send("delete_chat_channel_token", encode(ChannelIdOnlyBody(channelId)))
    }

    suspend fun listChatChannelMessages(channelId: Int, limit: Int? = 50, offset: Int? = null): List<ChatChannelMessageLog> =
        decode(send("list_chat_channel_messages", encode(ListChannelMessagesBody(channelId, limit, offset))), ListSerializer(ChatChannelMessageLog.serializer()))

    suspend fun weixinGetQrcode(): WeixinQrcode =
        decode(send("weixin_get_qrcode", encode(EmptyBody)), WeixinQrcode.serializer())

    /** Returns the raw status string (e.g. "pending"/"scanned"/"confirmed"/"expired"). */
    suspend fun weixinCheckQrcode(channelId: Int, qrcode: String): String =
        decode(send("weixin_check_qrcode", encode(WeixinCheckBody(channelId, qrcode))), WeixinQrStatus.serializer()).status

    // Global chat behavior settings. GET endpoints return bare JSON fragments.

    suspend fun chatCommandPrefix(): String =
        runCatching { decode(send("get_chat_command_prefix", encode(EmptyBody)), String.serializer()) }.getOrDefault("/")

    suspend fun setChatCommandPrefix(prefix: String) { send("set_chat_command_prefix", encode(ChatPrefixBody(prefix))) }

    suspend fun chatMessageLanguage(): String =
        runCatching { decode(send("get_chat_message_language", encode(EmptyBody)), String.serializer()) }.getOrDefault("en")

    suspend fun setChatMessageLanguage(language: String) { send("set_chat_message_language", encode(ChatLanguageBody(language))) }

    /** `null` = the server's default-on set (it stored `null`). */
    suspend fun chatEventFilter(): List<String>? =
        runCatching { decode(send("get_chat_event_filter", encode(EmptyBody)), ListSerializer(String.serializer())) }.getOrNull()

    suspend fun setChatEventFilter(filter: List<String>?) {
        val json = buildJsonObject {
            if (filter == null) put("filter", JsonNull)
            else putJsonArray("filter") { filter.forEach { add(it) } }
        }
        send("set_chat_event_filter", json.toString())
    }

    suspend fun chatEventWebhooks(): List<WebhookConfig> =
        decode(send("get_chat_event_webhooks", encode(EmptyBody)), ListSerializer(WebhookConfig.serializer()))

    suspend fun setChatEventWebhooks(webhooks: List<WebhookConfig>) {
        send("set_chat_event_webhooks", encode(ChatWebhooksBody(webhooks)))
    }

    // endregion

    // region Session snapshot / agent options

    /** Authoritative live snapshot by conversation; null when no live session exists. */
    suspend fun sessionSnapshotByConversation(conversationId: Int): SessionSnapshot? {
        val text = send("acp_get_session_snapshot_by_conversation", encode(ConversationIdBody(conversationId)))
        if (isJsonNull(text)) return null
        return decode(text, SessionSnapshot.serializer())
    }

    /** Authoritative live snapshot by connection id (for reconcile after apply). */
    suspend fun sessionSnapshot(connectionId: String): SessionSnapshot? {
        val text = send("acp_get_session_snapshot", encode(ConnectionIdBody(connectionId)))
        if (isJsonNull(text)) return null
        return decode(text, SessionSnapshot.serializer())
    }

    /** The connection's live snapshot in the stream's own shape ([LiveSessionSnapshot]), for a
     *  field the attach snapshot came too early to carry (goal actions before `initialize`). */
    suspend fun liveSnapshot(connectionId: String): LiveSessionSnapshot? {
        val text = send("acp_get_session_snapshot", encode(ConnectionIdBody(connectionId)))
        if (isJsonNull(text)) return null
        val obj = runCatching { CodegJson.response.parseToJsonElement(text) as? JsonObject }.getOrNull() ?: return null
        return LiveSessionSnapshot.fromWire(obj, CodegJson.response)
    }

    /** Per-agent catalog of modes + config (probes the agent; slow). */
    suspend fun describeAgentOptions(agentType: AgentType, workingDir: String?): AgentOptionsSnapshot =
        decode(send("acp_describe_agent_options", encode(DescribeAgentOptionsBody(agentType, workingDir))), AgentOptionsSnapshot.serializer())

    suspend fun acpSetMode(connectionId: String, modeId: String) {
        send("acp_set_mode", encode(SetModeBody(connectionId, modeId)))
    }

    suspend fun acpSetConfigOption(connectionId: String, configId: String, valueId: String) {
        send("acp_set_config_option", encode(SetConfigOptionBody(connectionId, configId, valueId)))
    }

    /**
     * Send a mid-turn steering note to a running connection, returning the note the server
     * recorded. Its `status` reveals which channel carried it: `delivered` means the native
     * `_session/steering` push already handed the text to the turn, `pending` means it waits
     * for the agent's next `check_user_feedback`.
     *
     * The same note also arrives as a `feedback_submitted` event (dedup by `id`) — this
     * return value exists so the sender sees its own note without waiting for the broadcast.
     *
     * Throws [ApiError.Server] for the three expected refusals, all HTTP 400: the turn ended
     * ([isNoActiveTurn]), the session has neither channel, or the text is empty/oversized.
     */
    suspend fun submitSessionFeedback(connectionId: String, text: String): FeedbackNote =
        decode(
            send("submit_session_feedback", encode(SubmitFeedbackBody(connectionId, text))),
            FeedbackNote.serializer(),
        )

    // endregion

    // endregion

    // region Transport

    /**
     * `POST /api/<path>` with [bodyJson] as the body. Returns the raw response
     * text, or throws an [ApiError] for any non-2xx / transport failure.
     *
     * [timeoutMillis] lifts the engine's 30s ceiling for one call that legitimately runs long
     * (a cold workspace index); null keeps the engine's own timeouts.
     */
    private suspend fun send(path: String, bodyJson: String, timeoutMillis: Long? = null): String {
        val url = "$baseUrl/api/$path"
        val response = try {
            http.post(url) {
                header(HttpHeaders.Authorization, "Bearer $token")
                contentType(ContentType.Application.Json)
                setBody(bodyJson)
                if (timeoutMillis != null) {
                    timeout {
                        requestTimeoutMillis = timeoutMillis + TIMEOUT_GRACE_MS
                        socketTimeoutMillis = timeoutMillis
                    }
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            // Cancellation must stay cancellation — never masquerade as a transport error,
            // or a caller (e.g. the send path) would treat a user Stop as a real send failure.
            throw e
        } catch (e: Exception) {
            throw ApiError.Transport(e.message ?: "Network error")
        }

        val text = response.bodyAsText()
        val code = response.status.value
        if (code !in 200..299) throw errorFor(code, response.status.description, text)
        return text
    }

    private inline fun <reified T> encode(body: T): String =
        CodegJson.request.encodeToString(body)

    private fun <T> decode(text: String, deserializer: DeserializationStrategy<T>): T =
        runCatching { CodegJson.response.decodeFromString(deserializer, text) }
            .getOrElse { throw ApiError.Decoding(it.message ?: "Failed to decode response") }

    // endregion

    companion object {
        /** The server waits up to 20 s for the CLI to print its link; the desktop allows 180 s. */
        private const val ANTIGRAVITY_LOGIN_START_TIMEOUT_MS = 180_000L

        /** The CLI gets 180 s for the token exchange; the desktop allows 240 s. */
        private const val ANTIGRAVITY_LOGIN_FINISH_TIMEOUT_MS = 240_000L

        /** Two 30 s ACP requests after ending any exchange; the desktop allows 180 s. */
        private const val ANTIGRAVITY_SIGN_OUT_TIMEOUT_MS = 180_000L

        /** The server gives a vendor updater 15 minutes; outlast it (the desktop's 16). */
        private const val SYSTEM_UPDATE_TIMEOUT_MS = 16 * 60_000L

        /** A delivery awaits a push and two forge calls. */
        private const val DELIVER_TIMEOUT_MS = 300_000L

        /** A board action that awaits an engine step (an agent spawn, a git operation). */
        private const val DISPATCH_TIMEOUT_MS = 120_000L

        /** The backend bounds a file search's queue wait + traversal to five minutes. */
        private const val FILE_SEARCH_TIMEOUT_MS = 330_000L

        /** How much longer a long call may take end to end than it may sit silent. */
        private const val TIMEOUT_GRACE_MS = 30_000L

        /**
         * The [ApiError] for a non-2xx response. A 409 is a turn already running unless the
         * envelope says `already_exists` (a taken skill id, …), which stays a [ApiError.Server]
         * so its `i18n_params` reach the caller.
         */
        fun errorFor(status: Int, statusDescription: String, body: String): ApiError {
            if (status == 401) return ApiError.Unauthorized
            val parsed = ServerError.parse(body)
            if (parsed?.code == "turn_in_progress" || (status == 409 && parsed?.code != "already_exists")) {
                return ApiError.TurnInProgress
            }
            return ApiError.Server(
                status = status,
                code = parsed?.code,
                serverMessage = parsed?.message?.takeIf { it.isNotBlank() } ?: statusDescription,
                detail = parsed?.detail,
                reason = parsed?.reason,
                reasonDetail = parsed?.reasonDetail,
                i18nKey = parsed?.i18nKey,
                rawBody = body.takeIf { parsed == null && it.isNotBlank() }?.take(RAW_BODY_LIMIT),
            )
        }

        /** How much of a non-envelope error body is kept ([ApiError.Server.rawBody]). */
        private const val RAW_BODY_LIMIT = 4096

        /** Trim a trailing slash so `"$baseUrl/api/<name>"` never doubles up. */
        fun normalizeBaseUrl(raw: String): String =
            raw.trim().trimEnd('/')

        /**
         * `acp_connect` returns a bare JSON string connection id. Require exactly
         * that: a non-empty JSON string. A `null`, object, array, or empty body
         * is rejected so we never attach/prompt against a bogus id.
         */
        fun decodeConnectionId(text: String): String {
            val raw = runCatching {
                CodegJson.response.decodeFromString(String.serializer(), text)
            }.getOrElse { throw ApiError.Decoding("acp_connect did not return a connection id string") }
            val id = raw.trim()
            if (id.isEmpty()) throw ApiError.Decoding("acp_connect returned an empty connection id")
            return id
        }

        /**
         * Decode an `acp_list_agents` response, de-duplicating by agent type — the
         * Agents/Experts/Skills lists are keyed by `agentType`, so a repeated type
         * would crash their LazyColumn.
         *
         * Nothing is dropped for being unrecognised any more: [AgentType] keeps a
         * `custom:<id>` agent and even a wire value from a newer server as its own
         * distinct identity, so an unknown agent can no longer masquerade as Claude
         * Code (which is what made duplicate keys possible in the first place).
         */
        fun decodeAgentList(text: String): List<AcpAgentInfo> {
            val serializer = ListSerializer(AcpAgentInfo.serializer())
            return CodegJson.response.decodeFromString(serializer, text).distinctBy { it.agentType }
        }

        /** True when the raw response is empty or the JSON literal `null`. */
        fun isJsonNull(text: String): Boolean {
            val s = text.trim()
            return s.isEmpty() || s == "null"
        }

    }
}

/** What a conversation list shows of what the server listed: no personal-assistant work. */
internal fun listedConversations(all: List<ConversationSummary>): List<ConversationSummary> =
    all.filterNot { it.isAssistantWork }
