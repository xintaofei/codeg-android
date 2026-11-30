package app.codeg.android.feature.settings

import app.codeg.android.core.data.ConnectionIdentity
import app.codeg.android.core.data.ServerCapabilities
import app.codeg.android.core.data.ServerConnection
import app.codeg.android.core.datastore.ServerProfile
import app.codeg.android.core.network.ApiError
import app.codeg.android.core.network.CodegClient
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import java.util.concurrent.CopyOnWriteArrayList

/** A fake codeg server for the self-contained panels' tests: answers per route (by the
 *  connection's base URL), records every request, and a `/health` per connection identity. */
class PanelServer {
    class Sent(val baseUrl: String, val path: String, val body: String)

    val sent = CopyOnWriteArrayList<Sent>()

    /** Answers per (base URL, route), in order; the last one repeats. A `null` body fails with
     *  a server error. */
    private val answers = mutableMapOf<Pair<String, String>, MutableList<String?>>()

    /** Held answers: a route waits on its gate (once) before answering. */
    val gates = mutableMapOf<String, CompletableDeferred<Unit>>()

    fun answer(route: String, vararg bodies: String?, baseUrl: String = "https://a") {
        answers[baseUrl to route] = bodies.toMutableList()
    }

    fun clientFor(conn: ServerConnection): CodegClient {
        val engine = MockEngine { request ->
            val route = request.url.encodedPath.removePrefix("/api/")
            sent += Sent(conn.profile.baseUrl, route, (request.body as io.ktor.http.content.TextContent).text)
            gates.remove(route)?.await()
            val queue = answers[conn.profile.baseUrl to route] ?: error("no answer for $route at ${conn.profile.baseUrl}")
            val body = if (queue.size > 1) queue.removeAt(0) else queue.single()
            if (body == null) {
                respond(ByteReadChannel("""{"code":"task_execution_failed","message":"boom"}"""), HttpStatusCode.InternalServerError, headersOf(HttpHeaders.ContentType, "application/json"))
            } else if (body.startsWith(ERROR_500)) {
                respond(ByteReadChannel(body.removePrefix(ERROR_500)), HttpStatusCode.InternalServerError, headersOf(HttpHeaders.ContentType, "application/json"))
            } else {
                respond(ByteReadChannel(body), HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
            }
        }
        return CodegClient(conn.profile.baseUrl, conn.token, HttpClient(engine))
    }

    fun sentTo(route: String): List<Sent> = sent.filter { it.path == route }

    companion object {
        /** An answer body starting with this fails with HTTP 500 and the rest as its envelope. */
        const val ERROR_500 = "!500 "

        /** A `database_error` whose detail is [detail] (every work-task refusal looks like this). */
        fun dbError(detail: String) = ERROR_500 + """{"code":"database_error","message":"Database operation failed","detail":"$detail"}"""
    }
}

fun panelConn(id: String = "p1", url: String = "https://a", token: String = "tok") =
    ServerConnection(ServerProfile(id, "Server $id", url), token)

/** `/health` answers per connection identity; [down] fails every ask. */
class PanelHealth {
    val versions = mutableMapOf<ConnectionIdentity, CompletableDeferred<String>>()
    var down = false

    suspend fun fetch(c: ServerConnection): String {
        if (down) throw ApiError.Transport("connection refused")
        return versions.getOrPut(c.identity) { CompletableDeferred() }.await()
    }

    fun answer(c: ServerConnection, version: String) {
        versions.getOrPut(c.identity) { CompletableDeferred() }.complete(version)
    }
}

/** Capabilities driven by a test: the selected connection, re-check triggers, `/health`. */
class PanelCaps(scope: TestScope, initial: ServerConnection) {
    val connections = MutableStateFlow<ServerConnection?>(initial)
    val rechecks = MutableSharedFlow<Unit>(extraBufferCapacity = 8)
    val health = PanelHealth()
    val caps = ServerCapabilities(scope.backgroundScope, connections, rechecks, health::fetch)
}
