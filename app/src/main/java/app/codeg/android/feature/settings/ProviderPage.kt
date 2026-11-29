package app.codeg.android.feature.settings

import app.codeg.android.core.data.CapabilitySnapshot
import app.codeg.android.core.data.ConnectionChangedException
import app.codeg.android.core.data.ConnectionIdentity
import app.codeg.android.core.data.ServerCapabilities
import app.codeg.android.core.data.ServerConnection
import app.codeg.android.core.data.ServerVersion
import app.codeg.android.core.model.ProviderCreate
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
)

/**
 * The model-providers page, owned by one server session at a time.
 *
 * A session is one [CapabilitySnapshot] — a connection (address and token) and the version
 * confirmed for it — taken atomically, with a generation that only grows: every transition of
 * the connection or of the confirmed version starts a new one (A → B → A included), clearing
 * the rows, the learned shape and the open editor, and reading the list again under it.
 *
 * Every request takes its client from its session's own connection (no token lookup in
 * between), so a request and the session it answers to cannot come from different moments;
 * a result is applied only while its session is still the current one; and an edit, create
 * or delete is sent only for the session its row or editor was shown under, and only while
 * that session's connection is still selected ([ServerCapabilities.ensureCurrent]).
 */
class ProviderPage(
    private val scope: CoroutineScope,
    private val capabilities: ServerCapabilities,
    private val clientFor: (ServerConnection) -> CodegClient,
) {
    private class Session(val generation: Long, val snapshot: CapabilitySnapshot, val client: CodegClient) {
        val key = Key(snapshot.identity, snapshot.capabilities.version)
    }

    private data class Key(val identity: ConnectionIdentity?, val version: ServerVersion?)

    private val lock = Any()
    private var session: Session? = null
    private var generation = 0L

    private val _state = MutableStateFlow(ProviderPageState())
    val state: StateFlow<ProviderPageState> = _state.asStateFlow()

    init {
        scope.launch { capabilities.current.collect { transition() } }
    }

    /** Start a new session when the connection or its confirmed version changed. */
    private fun transition() {
        val started = synchronized(lock) {
            val snapshot = capabilities.snapshot()
            val key = snapshot?.let { Key(it.identity, it.capabilities.version) }
            if (key == session?.key && (snapshot == null) == (session == null)) return
            generation += 1
            session = snapshot?.let { Session(generation, it, clientFor(it.connection)) }
            _state.value = ProviderPageState(generation = generation)
            session
        }
        started?.let(::load)
    }

    /** Read the list again (a retry, or after a write). */
    fun reload() {
        synchronized(lock) { session }?.let(::load)
    }

    private fun load(s: Session) {
        apply(s) { it.copy(loading = true, error = null) }
        scope.launch {
            try {
                val list = s.client.listModelProviders()
                // A list that shows a shape settles it; an empty one keeps what was learned.
                apply(s) { it.copy(loading = false, providers = list, schema = list.sniffedSchema() ?: it.schema, error = null) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                apply(s) { it.copy(loading = false, error = e) }
            }
        }
    }

    /** Apply [block] to the state only while [s] is the current session. */
    private fun apply(s: Session, block: (ProviderPageState) -> ProviderPageState): Boolean = synchronized(lock) {
        if (session !== s) return false
        _state.update { if (it.generation == s.generation) block(it) else it }
        true
    }

    /** The current session, when [generation] is it and its connection is still selected. */
    private fun sessionFor(generation: Long): Session {
        val s = synchronized(lock) { session }
        if (s == null || s.generation != generation) throw ConnectionChangedException()
        capabilities.ensureCurrent(s.snapshot)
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

    /** Open an editor for [existing] (null: a new provider) in this session, in the shape a
     *  write would go in now. Null when no server is selected. */
    fun openEditor(existing: ProviderView?): ProviderEditorSession? {
        val s = synchronized(lock) { session } ?: return null
        val editor = ProviderEditorSession(s.generation, existing, existing?.schema ?: writeSchema(s))
        return editor.takeIf { apply(s) { st -> st.copy(editor = editor) } }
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
     * Delete [provider], a row shown under session [generation]: only on that session's
     * server, and only if the row is one it listed — never a same-id provider of another.
     */
    suspend fun delete(generation: Long, provider: ProviderView) {
        val s = sessionFor(generation)
        val before = _state.value
        if (before.generation != s.generation || provider !in before.providers) throw ConnectionChangedException()
        apply(s) { it.copy(providers = it.providers - provider) }
        try {
            s.client.deleteModelProvider(provider.id)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            apply(s) { it.copy(providers = before.providers, error = e) }
            throw e
        }
    }

    private companion object {
        val V2_SINCE = ServerVersion(0, 50, 1)
    }
}
