package app.codeg.android.feature.settings

import app.codeg.android.core.data.CapabilitySnapshot
import app.codeg.android.core.data.ConnectionChangedException
import app.codeg.android.core.data.ServerCapabilities
import app.codeg.android.core.data.ServerConnection
import app.codeg.android.core.data.ServerVersion
import app.codeg.android.core.model.InlineModelsKeySource
import app.codeg.android.core.model.ProviderCreate
import app.codeg.android.core.model.ProviderEndpoint
import app.codeg.android.core.model.ProviderInUseException
import app.codeg.android.core.model.ProviderModelList
import app.codeg.android.core.model.ProviderModelsKeySource
import app.codeg.android.core.model.ProviderSchema
import app.codeg.android.core.model.ProviderShapeChangedException
import app.codeg.android.core.model.ProviderUpdate
import app.codeg.android.core.model.ProviderView
import app.codeg.android.core.model.ProviderWriteResult
import app.codeg.android.core.model.sniffedSchema
import app.codeg.android.core.network.CodegClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** A model list was asked for at a URL the saved key does not belong to, with no key typed. */
class ProviderKeyRequiredException : IllegalStateException("Enter the API key to list this URL's models")

/** One open provider editor: the page session it belongs to, the provider (null for a new
 *  one) and the shape it edits in — all fixed when it opened. */
data class ProviderEditorSession(val generation: Long, val provider: ProviderView?, val schema: ProviderSchema)

/** Everything the provider page shows, for one session ([generation]). */
data class ProviderPageState(
    /** The session these rows, this shape and this editor belong to. */
    val generation: Long = 0,
    val providers: List<ProviderView> = emptyList(),
    /** The shape learned for this session (its list, or a write); null: nothing yet. */
    val schema: ProviderSchema? = null,
    val loading: Boolean = false,
    val error: Throwable? = null,
    /** A save went through and this many running sessions must reconnect to pick it up. */
    val affectedSessions: Int = 0,
    /** The open editor, if any — closed with its session. */
    val editor: ProviderEditorSession? = null,
    /** Providers whose delete is in flight: still listed (shown pending) until the list read
     *  after it says otherwise. */
    val deleting: Set<Int> = emptySet(),
)

/**
 * The model-providers page, owned by one server session at a time.
 *
 * A session is one [CapabilitySnapshot] — a connection (address and token) and the version
 * confirmed for it — taken atomically, and named by the server session number
 * [ServerCapabilities] stamps into it ([app.codeg.android.core.data.Capabilities.session]):
 * bumped there, in the same update, on every change of the connection or of the confirmed
 * version (A → B → A included), so a page that observed only the end of a burst of changes
 * still knows its session is gone. A new session clears the rows, the learned shape and the
 * open editor, and reads the list again under it.
 *
 * Every request takes its client from its session's own connection (no token lookup in
 * between), so a request and the session it answers to cannot come from different moments;
 * a result is applied only while its session is still the server's current one; and an
 * editor opens, and an edit, create or delete is sent, only for the session its row was shown
 * under and only for a row that session listed.
 */
class ProviderPage(
    private val scope: CoroutineScope,
    private val capabilities: ServerCapabilities,
    private val clientFor: (ServerConnection) -> CodegClient,
) {
    private class Session(val snapshot: CapabilitySnapshot, val client: CodegClient) {
        val generation: Long get() = snapshot.capabilities.session

        /** List reads requested so far in this session (guarded by the page's lock). */
        var listRequests = 0L

        /** Providers whose delete the server acknowledged → the list reads requested by then:
         *  an answer to one of those may predate the delete and must not bring the row back. */
        val deleted = mutableMapOf<Int, Long>()
    }

    private val lock = Any()
    private var session: Session? = null

    private val _state = MutableStateFlow(ProviderPageState())
    val state: StateFlow<ProviderPageState> = _state.asStateFlow()

    init {
        scope.launch { capabilities.current.collect { transition() } }
    }

    /** Start a new session when the server's session changed. */
    private fun transition() {
        val started = synchronized(lock) {
            val snapshot = capabilities.snapshot()
            val generation = snapshot?.capabilities?.session ?: capabilities.current.value.session
            if (session?.generation == generation && (snapshot == null) == (session == null)) return
            session = snapshot?.let { Session(it, clientFor(it.connection)) }
            _state.value = ProviderPageState(generation = generation)
            session
        }
        started?.let(::load)
    }

    /** [s] is the page's session and still the server's current one. */
    private fun isLive(s: Session): Boolean =
        synchronized(lock) { session === s } && capabilities.isCurrentSession(s.generation) && capabilities.isCurrent(s.snapshot)

    /** Read the list again (a retry, or after a write). */
    fun reload() {
        synchronized(lock) { session }?.let(::load)
    }

    private fun load(s: Session) {
        val request = synchronized(lock) { ++s.listRequests }
        apply(s) { it.copy(loading = true, error = null) }
        scope.launch {
            try {
                val fetched = s.client.listModelProviders()
                // A provider deleted after this read went out is gone whatever the read says.
                val list = synchronized(lock) {
                    fetched.filterNot { p -> s.deleted[p.id]?.let { by -> request <= by } == true }
                }
                // A list that shows a shape settles it; an empty one keeps what was learned.
                apply(s) { it.copy(loading = false, providers = list, schema = list.sniffedSchema() ?: it.schema, error = null) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                apply(s) { it.copy(loading = false, error = e) }
            }
        }
    }

    /** Apply [block] to the state only while [s] is the page's and the server's session. */
    private fun apply(s: Session, block: (ProviderPageState) -> ProviderPageState): Boolean = synchronized(lock) {
        if (!isLive(s)) return false
        _state.update { if (it.generation == s.generation) block(it) else it }
        true
    }

    /** The session [generation] names, while it is the page's and the server's current one. */
    private fun sessionFor(generation: Long): Session {
        val s = synchronized(lock) { session }
        if (s == null || s.generation != generation || !isLive(s)) throw ConnectionChangedException()
        return s
    }

    /** The shape to write in: what this session learned, else its version's (V2 from 0.50.1),
     *  else V1. A wrong guess costs one 422. */
    private fun writeSchema(s: Session): ProviderSchema {
        val st = _state.value
        if (st.generation == s.generation) st.schema?.let { return it }
        val version = s.snapshot.capabilities.version
        return if (version != null && version >= V2_SINCE) ProviderSchema.V2 else ProviderSchema.V1
    }

    /**
     * Open an editor for [existing] (null: a new provider) from a page rendered under session
     * [generation], in the shape a write would go in now. Null — nothing opens — when that is
     * no longer the session (a tap on A's row delivered after B became current), or [existing]
     * is not a row that session listed. The editor keeps [generation].
     */
    fun openEditor(generation: Long, existing: ProviderView?): ProviderEditorSession? {
        val s = runCatching { sessionFor(generation) }.getOrNull() ?: return null
        val st = _state.value
        if (st.generation != generation) return null
        if (existing != null && existing !in st.providers) return null
        val editor = ProviderEditorSession(generation, existing, existing?.schema ?: writeSchema(s))
        return editor.takeIf { apply(s) { cur -> cur.copy(editor = editor) } }
    }

    fun closeEditor() = _state.update { it.copy(editor = null) }

    fun dismissMessages() = _state.update { it.copy(error = null, affectedSessions = 0) }

    /** Create from [editor]: only on its session's server. On success the editor closes; on
     *  failure it stays open, draft and all. */
    suspend fun create(editor: ProviderEditorSession, write: ProviderCreate): ProviderWriteResult =
        send(editor) { c, schema -> c.createModelProvider(write, schema) }

    suspend fun update(editor: ProviderEditorSession, write: ProviderUpdate): ProviderWriteResult =
        send(editor) { c, schema -> c.updateModelProvider(write, schema) }

    private suspend fun send(
        editor: ProviderEditorSession,
        call: suspend (CodegClient, ProviderSchema) -> ProviderWriteResult,
    ): ProviderWriteResult {
        val s = sessionFor(editor.generation)
        val result = try {
            call(s.client, writeSchema(s))
        } catch (e: ProviderShapeChangedException) {
            // The server has the other shape: learned for THIS session (if still current); the
            // open editor keeps its shape and draft; the next one opens in the learned shape.
            apply(s) { it.copy(schema = e.detected) }
            load(s)
            throw e
        }
        apply(s) {
            it.copy(
                schema = result.schema,
                editor = it.editor.takeIf { open -> open != editor },
                affectedSessions = result.affectedRunningSessions,
            )
        }
        load(s)
        return result
    }

    /**
     * List the models [editor]'s provider serves at [endpoint], on its session's server only —
     * by the saved key (`kind: provider`, so it need not be typed again; a typed [apiKey] wins)
     * when [endpoint] is a URL the provider is saved with ([ProviderForms.savedKeyFits]), else
     * by the typed key only ([ProviderKeyRequiredException] without one). Throws [ConnectionChangedException] when
     * the session is gone, before or after the request: a list read from another server is no
     * suggestion for this one.
     */
    suspend fun fetchModels(
        editor: ProviderEditorSession,
        endpoint: ProviderEndpoint,
        apiKey: String,
        keyHeader: String? = null,
    ): ProviderModelList {
        val s = sessionFor(editor.generation)
        val protocol = requireNotNull(endpoint.protocol.modelsProtocol) { "No model list for ${endpoint.protocol.wire}" }
        val key = apiKey.trim()
        // The saved key only goes to a URL the provider is saved with NOW (never to another
        // vendor a template or a typed URL points at): the server resolves `kind: provider` to
        // the current key by id, so the row is read again right before, and the URL checked
        // against it — a desktop edit of URL and key since the editor opened would otherwise
        // send the new key to the old URL. Elsewhere only a typed key is sent.
        val saved = editor.provider
            ?.takeIf { key.isEmpty() || ProviderForms.savedKeyFits(it, endpoint.baseUrl) }
            ?.let { opened -> s.client.listModelProviders().firstOrNull { it.id == opened.id } }
            ?.takeIf { ProviderForms.savedKeyFits(it, endpoint.baseUrl) }
        if (!isLive(s)) throw ConnectionChangedException()
        val source = when {
            saved != null -> ProviderModelsKeySource(saved.id, key.ifEmpty { null })
            key.isNotEmpty() -> InlineModelsKeySource(key)
            else -> throw ProviderKeyRequiredException()
        }
        val list = s.client.listProviderModels(protocol, endpoint.baseUrl.trim(), source, keyHeader)
        if (!isLive(s)) throw ConnectionChangedException()
        return list
    }

    /**
     * Delete [provider], a row shown under session [generation]: only on that session's
     * server, and only if the row is one it listed — never a same-id provider of another. A
     * row whose `bound_agents` names agents is refused here, as the server would refuse it
     * (`PROVIDER_IN_USE`): nothing is sent, and the page says which agents to unbind. The
     * row stays listed, marked pending, while the delete is out; on success it is removed at
     * once (and kept out of any list read requested before), and a failure only says so —
     * nothing is put back from before, which a newer list may have replaced meanwhile.
     */
    suspend fun delete(generation: Long, provider: ProviderView) {
        val s = sessionFor(generation)
        val shown = _state.value
        if (shown.generation != s.generation || provider !in shown.providers) throw ConnectionChangedException()
        if (provider.boundAgents.isNotEmpty()) {
            val refused = ProviderInUseException(provider.boundAgents.map { it.agentType }.distinct())
            apply(s) { it.copy(error = refused) }
            throw refused
        }
        apply(s) { it.copy(deleting = it.deleting + provider.id, error = null) }
        try {
            s.client.deleteModelProvider(provider.id)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            apply(s) { it.copy(deleting = it.deleting - provider.id, error = e) }
            throw e
        }
        // Acknowledged: the row goes now — not with the next list, which may fail and would
        // leave a deleted row on screen, editable and deletable again — and no list read
        // requested before this moment may bring it back.
        // The same holds for a newer session on the same connection (the version was lost and
        // re-checked while the delete was out): its rows may list the provider from before the
        // server committed the delete.
        val sessions = synchronized(lock) {
            listOfNotNull(s, session?.takeIf { it !== s && it.snapshot.identity == s.snapshot.identity })
                .onEach { it.deleted[provider.id] = it.listRequests }
        }
        for (each in sessions) {
            apply(each) { st -> st.copy(deleting = st.deleting - provider.id, providers = st.providers.filterNot { it.id == provider.id }) }
            load(each)
        }
    }

    private companion object {
        val V2_SINCE = ServerVersion(0, 50, 1)
    }
}
