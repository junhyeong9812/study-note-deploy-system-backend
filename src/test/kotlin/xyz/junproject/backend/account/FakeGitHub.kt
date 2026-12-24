package xyz.junproject.backend.account

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import tools.jackson.databind.ObjectMapper
import xyz.junproject.backend.account.infra.GitHubOAuthClient
import java.net.InetSocketAddress
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

/** 실제 소켓을 여는 가짜 GitHub — 토큰 교환과 `/user`. 받은 요청을 남긴다 */
class FakeGitHub : AutoCloseable {
    companion object {
        const val ACCESS_TOKEN = "TOKEN-MARKER-gho_0123456789"
        const val CLIENT_SECRET = "SECRET-MARKER-client-0123456789"
        const val REDIRECT_URI = "https://study.example/api/account/github/callback"
    }

    data class Received(val path: String, val headers: Map<String, String>, val body: String)

    val received = CopyOnWriteArrayList<Received>()
    @Volatile var tokenAnswer: (HttpExchange) -> Unit = { send(it, 200, """{"access_token":"$ACCESS_TOKEN","token_type":"bearer","scope":""}""") }
    @Volatile var userAnswer: (HttpExchange) -> Unit = { send(it, 200, """{"id":4242,"login":"octo-cat"}""") }

    private val threads = Executors.newCachedThreadPool()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 16).also { server ->
        server.executor = threads
        server.createContext("/") { exchange ->
            received += Received(exchange.requestURI.path, exchange.requestHeaders.entries.associate { it.key.lowercase() to it.value.joinToString() },
                exchange.requestBody.readAllBytes().toString(Charsets.UTF_8))
            try {
                if (exchange.requestURI.path == "/user") userAnswer(exchange) else tokenAnswer(exchange)
            } catch (_: Exception) {
            } finally {
                runCatching { exchange.close() }
            }
        }
        server.start()
    }
    private val url = "http://127.0.0.1:${server.address.port}"

    val exchanges: Int get() = received.count { it.path == "/login/oauth/access_token" }

    fun send(exchange: HttpExchange, status: Int, body: String) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        exchange.sendResponseHeaders(status, bytes.size.toLong())
        exchange.responseBody.write(bytes)
    }

    fun client(callTimeout: Duration = Duration.ofSeconds(5)) =
        GitHubOAuthClient("client-id", CLIENT_SECRET, REDIRECT_URI, ObjectMapper(), url, url, callTimeout = callTimeout)

    override fun close() {
        server.stop(0)
        threads.shutdownNow()
    }
}
