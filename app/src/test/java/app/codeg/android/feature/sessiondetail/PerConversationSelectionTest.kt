package app.codeg.android.feature.sessiondetail

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import app.codeg.android.core.data.CapabilityState
import app.codeg.android.core.datastore.SelectorPrefsStore
import app.codeg.android.core.model.AgentType
import app.codeg.android.core.model.FolderDetail
import app.codeg.android.core.network.CodegClient
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockEngineConfig
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Each conversation's own model, mode and options (server ≥ 0.48.0, #1179; sync plan D4 with
 * U9): `acp_connect` names the conversation's row; a pick in an existing conversation stays the
 * conversation's and is not written into the defaults new sessions start from; and opening the
 * options of a conversation that is not connected starts no agent to read its settings.
 */
class PerConversationSelectionTest {

    @get:Rule val tmp = TemporaryFolder()

    private val sent = CopyOnWriteArrayList<Pair<String, String>>()

    private val catalog = """{"config_options":[{"id":"model","name":"Model","kind":{"type":"select","current_value":"opus",
        "options":[{"value":"opus","name":"Opus"},{"value":"haiku","name":"Haiku"}]}}]}"""

    private fun TestScope.client(acceptModel: Boolean = true, releaseSetter: CompletableDeferred<Unit>? = null): CodegClient {
        var model = "opus"
        val config = MockEngineConfig().apply {
            // Use the same virtual clock as the controller's snapshot timeout.
            dispatcher = StandardTestDispatcher(testScheduler)
            addHandler { req ->
                val route = req.url.encodedPath.removePrefix("/api/")
                val request = (req.body as io.ktor.http.content.TextContent).text
                sent += route to request
                val body = when (route) {
                    "acp_describe_agent_options" -> catalog
                    "acp_connect" -> "\"conn-1\""
                    "acp_set_config_option" -> {
                        releaseSetter?.await()
                        if (acceptModel) model = Json.parseToJsonElement(request).jsonObject.getValue("valueId").jsonPrimitive.content
                        "null"
                    }
                    "acp_get_session_snapshot" -> catalog.replace("\"current_value\":\"opus\"", "\"current_value\":\"$model\"")
                    else -> "null"
                }
                respond(ByteReadChannel(body), HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
            }
        }
        return CodegClient("https://example.test", "tok", HttpClient(MockEngine(config)))
    }

    private fun TestScope.store() = SelectorPrefsStore(
        PreferenceDataStoreFactory.create(scope = backgroundScope) { tmp.newFile("prefs.preferences_pb").also { it.delete() } },
    )

    private class Host(
        override val client: CodegClient,
        override val conversationId: Int?,
        override val selectionPerConversation: Boolean,
    ) : AgentOptionsController.Host {
        override val agent: AgentType = AgentType.CLAUDE_CODE
        override val folder: FolderDetail? = null
        override val externalId: String? = null
        override var connectionId: String? = null
        override fun forgetConnection() {
            connectionId = null
        }
        // What the view model's connect sends: the conversation's row along.
        override suspend fun connect(c: CodegClient, agent: AgentType, folder: FolderDetail?): String =
            c.connect(agent, folder?.path, externalId, conversationId = conversationId)
    }

    private fun TestScope.controller(store: SelectorPrefsStore, conversationId: Int?, perConversation: Boolean) =
        AgentOptionsController(
            scope = backgroundScope,
            ui = MutableStateFlow(SessionDetailUiState(isNew = conversationId == null)),
            selectorPrefs = store,
            host = Host(client(), conversationId, perConversation),
        )

    @Test
    fun `an existing conversation counts as per-conversation unless the server is known to be older`() {
        assertTrue(selectionIsPerConversation(42, CapabilityState.SUPPORTED))
        assertTrue(selectionIsPerConversation(42, CapabilityState.UNKNOWN))
        assertFalse(selectionIsPerConversation(42, CapabilityState.UNSUPPORTED))
        assertFalse(selectionIsPerConversation(null, CapabilityState.SUPPORTED))
    }

    @Test
    fun `acp_connect names the conversation, and a draft's leaves the key out`() = runTest {
        val c = client()
        c.connect(AgentType.CODEX, "/p", "019", preferredModeId = null, preferredConfigValues = null, conversationId = 42)
        c.connect(AgentType.CODEX, "/p", null)
        val (named, draft) = sent.filter { it.first == "acp_connect" }.map { it.second }
        assertEquals("""{"agentType":"codex","workingDir":"/p","sessionId":"019","conversationId":42}""", named)
        assertFalse("conversationId" in draft)
    }

    @Test
    fun `opening a disconnected conversation's options starts no agent at all, and shows no defaults`() = runTest {
        val store = store()
        store.saveConfig(AgentType.CLAUDE_CODE, "model", "haiku")
        val data = controller(store, conversationId = 42, perConversation = true).loadAgentOptions()

        // Counterfactual (U9): connecting first, or probing the catalog — which spawns a
        // temporary agent on the server (`manager.rs` describe) — would send one of these.
        assertTrue(sent.none { it.first in setOf("acp_connect", "acp_find_connection_for_conversation", "acp_describe_agent_options") })
        assertEquals(listOf("acp_get_session_snapshot_by_conversation"), sent.map { it.first })
        assertTrue(data.storedSelectionPending)
        // Nothing held in the app yet, and never the remembered default "haiku".
        assertTrue(data.configOptions.isEmpty())
        assertNull(data.initialConfig["model"])
    }

    @Test
    fun `a catalog the screen already holds is shown for a disconnected conversation, still without asking`() = runTest {
        val store = store()
        val options = app.codeg.android.core.network.CodegJson.response.decodeFromString(
            app.codeg.android.core.model.AgentOptionsSnapshot.serializer(), catalog,
        ).configOptions
        val ui = MutableStateFlow(
            SessionDetailUiState(isNew = false).copy(
                liveSelectors = LiveSelectors(AgentType.CLAUDE_CODE, configOptions = Pushed(options, 1)),
            ),
        )
        val c = AgentOptionsController(backgroundScope, ui, store, Host(client(), 42, true))
        val data = c.loadAgentOptions()
        assertTrue(data.storedSelectionPending)
        assertEquals(listOf("model"), data.configOptions.map { it.id })
        assertTrue(sent.none { it.first == "acp_describe_agent_options" })
    }

    @Test
    fun `a draft's options still open on the remembered defaults`() = runTest {
        val store = store()
        store.saveConfig(AgentType.CLAUDE_CODE, "model", "haiku")
        val data = controller(store, conversationId = null, perConversation = false).loadAgentOptions()
        assertFalse(data.storedSelectionPending)
        assertEquals("haiku", data.initialConfig["model"])
    }

    @Test
    fun `a pick in an existing conversation reaches the agent but not the defaults`() = runTest {
        val store = store()
        val outcome = controller(store, conversationId = 42, perConversation = true).applyConfig("model", "haiku", "opus").await()

        assertTrue(outcome is ApplyOutcome.Applied && outcome.remembered)
        assertTrue(sent.any { it.first == "acp_set_config_option" })
        // The connect the pick opened named the conversation, whose row then keeps the pick.
        assertTrue(sent.first { it.first == "acp_connect" }.second.contains("\"conversationId\":42"))
        // Counterfactual: saving it as before would leave "haiku" as every new session's model.
        assertNull(store.prefs(AgentType.CLAUDE_CODE).configValues?.get("model"))
    }

    @Test
    fun `a draft's pick, or one on a server older than 0_48, is remembered as the default`() = runTest {
        val store = store()
        controller(store, conversationId = null, perConversation = false).applyConfig("model", "haiku", "opus").await()
        assertEquals("haiku", store.prefs(AgentType.CLAUDE_CODE).configValues?.get("model"))

        controller(store, conversationId = 42, perConversation = false).applyConfig("model", "opus", "haiku").await()
        assertEquals("opus", store.prefs(AgentType.CLAUDE_CODE).configValues?.get("model"))
    }

    @Test
    fun `a send waits for the draft model before using the options connection`() = runTest {
        val releaseSetter = CompletableDeferred<Unit>()
        val host = Host(client(releaseSetter = releaseSetter), conversationId = null, selectionPerConversation = false)
        val controller = AgentOptionsController(backgroundScope, MutableStateFlow(SessionDetailUiState(isNew = true)), store(), host)
        controller.loadAgentOptions()
        val apply = controller.applyConfig("model", "haiku", "opus")
        val readyToSend = async(start = CoroutineStart.UNDISPATCHED) { controller.awaitModelSelection() }

        assertFalse(readyToSend.isCompleted)
        assertEquals("opus", controller.summary.state.value?.config?.get("model"))
        releaseSetter.complete(Unit)

        assertTrue(readyToSend.await())
        assertEquals("conn-1", host.connectionId)
        assertEquals(ApplyOutcome.Applied("haiku", remembered = true), apply.await())
        assertEquals("haiku", controller.summary.state.value?.config?.get("model"))
    }

    @Test
    fun `a server keeping the old model leaves it displayed and stops a waiting send`() = runTest {
        val store = store()
        val host = Host(client(acceptModel = false), conversationId = null, selectionPerConversation = false)
        val controller = AgentOptionsController(backgroundScope, MutableStateFlow(SessionDetailUiState(isNew = true)), store, host)
        controller.loadAgentOptions()
        val apply = controller.applyConfig("model", "haiku", "opus")

        assertFalse(controller.awaitModelSelection())
        assertEquals(ApplyOutcome.Failed(rolledBack = true, observedValue = "opus"), apply.await())
        assertEquals("opus", controller.summary.state.value?.config?.get("model"))
        assertNull(store.prefs(AgentType.CLAUDE_CODE).configValues?.get("model"))
    }
}
