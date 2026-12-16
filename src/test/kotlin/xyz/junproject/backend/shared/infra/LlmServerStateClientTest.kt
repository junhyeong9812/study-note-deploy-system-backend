package xyz.junproject.backend.shared.infra

import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tools.jackson.databind.ObjectMapper
import xyz.junproject.backend.chat.usecase.ChatEvent
import xyz.junproject.backend.chat.usecase.LlmServerState
import xyz.junproject.backend.chat.usecase.LlmServerStateKeeper
import xyz.junproject.backend.chat.usecase.LlmUnreachable
import xyz.junproject.backend.chat.usecase.SteeredLlmServer
import xyz.junproject.backend.progress.LogCapture
import xyz.junproject.backend.search.domain.RewriteOutcome
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * 요청의 길에서 상태를 적는 곳(명세 2절 task 04) — 실제 소켓의 가짜 llm(JDK `HttpServer` · `ServerSocket` — 127.0.0.1 만)과 실제 클라이언트로.
 * - 연결 단계의 실패(거절되는 포트 · 주소를 풀지 못함 · 연결 시간 초과)를 보면 곧바로 꺼짐으로 적는다(로그의 까닭 `request_connect_failure`).
 * - 바쁜 것은 꺼짐이 아니다: 연결된 뒤의 실패(200 뒤 끊김 · 연결 직후 끊김 · 머리글이 늦음 · 다시 보낸 요청의 실패) · 503 · 읽기 시간 초과는 상태를 바꾸지 않는다.
 * - 헬스 확인([LlmHealthClient]): 200 이면 참 · 503 · 닿지 못함 · 늦은 답은 거짓이고, 늦은 답도 시간 제한 안에 끝난다.
 */
class LlmServerStateClientTest {
    private val logs = LogCapture()
    private val servers = mutableListOf<HttpServer>()
    private val sockets = mutableListOf<AutoCloseable>()
    private val releaseStalled = CountDownLatch(1)

    @AfterEach
    fun close() {
        releaseStalled.countDown()
        servers.forEach { it.stop(0) }
        sockets.forEach { runCatching { it.close() } }
        logs.close()
    }

    private val messages = listOf(mapOf("role" to "user", "content" to "질문"))

    /** 가짜 llm — [path] 에 [status] 와 [body] 를 답한다([stall] 이면 답하지 않고 멈춘다 · [cutAfterHeaders] 면 200 머리글과 한 줄 뒤 끊는다) */
    private fun fakeLlm(path: String, status: Int = 200, body: String = "", contentType: String = "application/json", stall: Boolean = false,
                        cutAfterHeaders: Boolean = false): String {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 8)
        server.executor = Executors.newCachedThreadPool()
        server.createContext(path) { exchange ->
            exchange.requestBody.readAllBytes()
            if (stall) releaseStalled.await(30, TimeUnit.SECONDS)
            val bytes = body.toByteArray()
            exchange.responseHeaders.add("Content-Type", contentType)
            if (cutAfterHeaders) {
                // 길이를 크게 알리고 조금만 보낸 뒤 닫는다 — 연결은 됐고 본문 도중에 끊긴다
                exchange.sendResponseHeaders(200, bytes.size.toLong() + 10_000)
                exchange.responseBody.write(bytes)
                exchange.responseBody.flush()
                exchange.close()
                return@createContext
            }
            exchange.sendResponseHeaders(status, if (bytes.isEmpty()) -1 else bytes.size.toLong())
            if (bytes.isNotEmpty()) exchange.responseBody.write(bytes)
            exchange.close()
        }
        server.start()
        servers += server
        return "http://127.0.0.1:${server.address.port}"
    }

    private fun closedPortUrl(): String = "http://127.0.0.1:${ServerSocket(0).use { it.localPort }}"
    private val unresolvableUrl = "http://llm-host-that-does-not-exist.invalid:8000"

    /** 받아들이지 않는 서버의 대기 줄을 채운다 — 그다음 연결은 핸드셰이크가 끝나지 않는다(LlmConnectStageTest 와 같은 방법) */
    private fun connectTimeoutUrl(): String {
        val server = ServerSocket().also { it.bind(InetSocketAddress("127.0.0.1", 0), 1); sockets += it }
        repeat(8) {
            runCatching { Socket().also { socket -> sockets += socket; socket.connect(InetSocketAddress("127.0.0.1", server.localPort), 200) } }
        }
        return "http://127.0.0.1:${server.localPort}"
    }

    /** 받아들이고 곧바로 닫는다 */
    private fun closingUrl(): String {
        val server = ServerSocket(0).also { sockets += it }
        thread(isDaemon = true) { runCatching { while (true) server.accept().close() } }
        return "http://127.0.0.1:${server.localPort}"
    }

    /** 받아들이고 머리글을 보내지 않는다 */
    private fun silentUrl(): String {
        val server = ServerSocket(0).also { sockets += it }
        thread(isDaemon = true) { runCatching { while (true) { server.accept().also { sockets += it } } } }
        return "http://127.0.0.1:${server.localPort}"
    }

    /** 첫 요청에 retry 를 답하고 닫는다 — 다시 보낸 요청은 연결이 거부된다 */
    private fun retryThenGoneUrl(): String {
        val server = ServerSocket(0).also { sockets += it }
        thread(isDaemon = true) {
            runCatching {
                server.accept().use { connection ->
                    val input = connection.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                    var length = 0
                    while (true) {
                        val line = input.readLine() ?: break
                        if (line.isEmpty()) break
                        if (line.lowercase().startsWith("content-length:")) length = line.substringAfter(':').trim().toInt()
                    }
                    repeat(length) { input.read() }
                    val body = "{\"type\":\"retry\"}\n"
                    connection.getOutputStream().write(("HTTP/1.1 200 OK\r\nContent-Type: application/x-ndjson\r\nContent-Length: ${body.length}\r\n" +
                        "Connection: close\r\n\r\n$body").toByteArray(Charsets.ISO_8859_1))
                    connection.getOutputStream().flush()
                }
                server.close()
            }
        }
        return "http://127.0.0.1:${server.localPort}"
    }

    private fun stateLines(requestId: String) = logs.lines.filter { it.contains("$requestId:") && it.contains("llm server state:") }

    /** 채팅의 클라이언트로 한 번 — 켜짐에 둔 간직하는 쪽을 주고, 그 뒤의 상태 */
    private fun streamOnce(url: String, requestId: String, headerTimeout: Duration = Duration.ofMillis(800)): Pair<LlmServerStateKeeper, Throwable?> {
        val keeper = SteeredLlmServer.at(LlmServerState.UP, logs.requestLog).keeper
        val client = LlmChatStreamClient(ObjectMapper(), url, Duration.ofSeconds(5), headerTimeout, llmServer = keeper)
        val thrown = runCatching { client.stream(requestId, messages) { _: ChatEvent -> } }.exceptionOrNull()
        return keeper to thrown
    }

    // ---- 채팅의 클라이언트 ----

    @Test
    fun `연결 실패를 보면 곧바로 꺼짐으로 적는다 - 채팅의 클라이언트가 연결 단계에서 실패하면`() {
        val cases = listOf("거절되는 포트" to closedPortUrl(), "주소를 풀지 못함" to unresolvableUrl)
        val wrong = mutableListOf<String>()
        cases.forEachIndexed { index, (name, url) ->
            val requestId = "req-stream-down-$index"
            val (keeper, thrown) = streamOnce(url, requestId)
            if ((thrown as? LlmUnreachable)?.neverConnected != true) wrong += "$name: 연결 단계의 실패로 끝나지 않았다 $thrown"
            if (keeper.state != LlmServerState.DOWN) wrong += "$name: 꺼짐으로 적지 않았다 ${keeper.state}"
            val lines = stateLines(requestId)
            if (lines.size != 1 || !lines.single().endsWith("llm server state: up -> down reason=request_connect_failure")) wrong += "$name: 로그 $lines"
        }
        assertEquals(emptyList<String>(), wrong)
    }

    @Test
    fun `바쁜 것은 꺼짐이 아니다 - 채팅의 클라이언트가 연결된 뒤에 실패하거나 503 이면 상태를 바꾸지 않는다`() {
        val ndjson = "application/x-ndjson"
        val cases = listOf(
            "200 뒤 끊김" to fakeLlm("/chat", body = "{\"type\":\"start\"}\n", contentType = ndjson, cutAfterHeaders = true),
            "503" to fakeLlm("/chat", status = 503, body = """{"success":false,"error":{"code":"busy"}}"""),
            "시작 뒤 오류 사건" to fakeLlm("/chat", body = "{\"type\":\"start\"}\n{\"type\":\"error\",\"code\":\"upstream\"}\n", contentType = ndjson),
            "연결 직후 끊김" to closingUrl(),
            "머리글이 늦음" to silentUrl(),
            "다시 보낸 요청의 실패" to retryThenGoneUrl(),
        )
        val wrong = mutableListOf<String>()
        cases.forEachIndexed { index, (name, url) ->
            val requestId = "req-stream-busy-$index"
            val (keeper, thrown) = streamOnce(url, requestId)
            if ((thrown as? LlmUnreachable)?.neverConnected == true) wrong += "$name: 준비 — 연결 단계의 실패로 끝났다"
            if (keeper.state != LlmServerState.UP) wrong += "$name: 상태가 ${keeper.state} 로 바뀌었다(던진 것 $thrown)"
            if (stateLines(requestId).isNotEmpty()) wrong += "$name: 상태의 로그 ${stateLines(requestId)}"
        }
        assertEquals(emptyList<String>(), wrong)
    }

    // ---- 질의 다듬기의 클라이언트 ----

    private fun rewriteOnce(url: String, requestId: String): Pair<LlmServerStateKeeper, RewriteOutcome> {
        val keeper = SteeredLlmServer.at(LlmServerState.UP, logs.requestLog).keeper
        val outcome = LlmClient(logs.requestLog, url, keeper).rewrite(requestId, "세마포어가 뭐야")
        return keeper to outcome
    }

    @Test
    fun `연결 실패를 보면 곧바로 꺼짐으로 적는다 - 질의 다듬기가 연결 단계에서 실패하면`() {
        val cases = listOf("거절되는 포트" to closedPortUrl(), "연결 시간 초과" to connectTimeoutUrl(), "주소를 풀지 못함" to unresolvableUrl)
        val wrong = mutableListOf<String>()
        cases.forEachIndexed { index, (name, url) ->
            val requestId = "req-rewrite-down-$index"
            val (keeper, outcome) = rewriteOnce(url, requestId)
            if (outcome != RewriteOutcome(used = false)) wrong += "$name: 다듬은 것으로 돌아왔다 $outcome"
            if (keeper.state != LlmServerState.DOWN) wrong += "$name: 꺼짐으로 적지 않았다 ${keeper.state} ${logs.lines.filter { it.contains("$requestId:") }}"
            val lines = stateLines(requestId)
            if (lines.size != 1 || !lines.single().endsWith("llm server state: up -> down reason=request_connect_failure")) wrong += "$name: 로그 $lines"
        }
        assertEquals(emptyList<String>(), wrong)
    }

    @Test
    fun `바쁜 것은 꺼짐이 아니다 - 질의 다듬기가 503 이거나 읽기 시간 초과거나 도중에 끊기면 상태를 바꾸지 않는다`() {
        val cases = listOf(
            "503" to fakeLlm("/rewrite", status = 503, body = """{"success":false,"error":{"code":"busy"}}"""),
            "읽기 시간 초과" to fakeLlm("/rewrite", stall = true),
            "200 뒤 끊김" to fakeLlm("/rewrite", body = """{"success":true,"data":""", cutAfterHeaders = true),
        )
        val wrong = mutableListOf<String>()
        cases.forEachIndexed { index, (name, url) ->
            val requestId = "req-rewrite-busy-$index"
            val (keeper, outcome) = rewriteOnce(url, requestId)
            if (outcome != RewriteOutcome(used = false)) wrong += "$name: 다듬은 것으로 돌아왔다 $outcome"
            if (logs.lines.none { it.contains("$requestId:") && it.contains("rewrite fallback:") }) wrong += "$name: 준비 — 물러난 로그가 없다"
            if (keeper.state != LlmServerState.UP) wrong += "$name: 상태가 ${keeper.state} 로 바뀌었다"
            if (stateLines(requestId).isNotEmpty()) wrong += "$name: 상태의 로그 ${stateLines(requestId)}"
        }
        assertEquals(emptyList<String>(), wrong)
    }

    @Test
    fun `질의 다듬기의 클라이언트는 받지 않으면 아무것도 적지 않는다`() {
        LlmClient(logs.requestLog, closedPortUrl()).rewrite("req-rewrite-unwatched", "세마포어가 뭐야")
        assertEquals(LlmServerState.UNKNOWN, LlmServerStateKeeper.UNWATCHED.state)
        assertEquals(emptyList<String>(), stateLines("req-rewrite-unwatched"))
    }

    // ---- 헬스 확인 ----

    @Test
    fun `잇달아 실패하면 꺼짐으로 본다 - 헬스의 200 만 성공이고 503 과 닿지 못함과 늦은 답은 시간 제한 안에 실패로 끝난다`() {
        val timeout = Duration.ofMillis(800)
        val cases = listOf(
            Triple("200", fakeLlm("/health", body = "ok", contentType = "text/plain"), true),
            Triple("503", fakeLlm("/health", status = 503, body = """{"status":"ollama_unreachable"}"""), false),
            Triple("거절되는 포트", closedPortUrl(), false),
            Triple("연결 시간 초과", connectTimeoutUrl(), false),
            Triple("늦은 답", fakeLlm("/health", stall = true), false),
            Triple("받아들이고 말이 없음", silentUrl(), false),
        )
        val wrong = mutableListOf<String>()
        cases.forEach { (name, url, expected) ->
            val started = System.nanoTime()
            val healthy = try { LlmHealthClient(url, timeout).healthy() } catch (error: Exception) { wrong += "$name: 던졌다 $error"; return@forEach }
            val tookMillis = (System.nanoTime() - started) / 1_000_000
            if (healthy != expected) wrong += "$name: $healthy"
            if (tookMillis > 5_000) wrong += "$name: ${tookMillis}ms 걸렸다(시간 제한 ${timeout.toMillis()}ms)"
        }
        assertEquals(emptyList<String>(), wrong)
        assertEquals(Duration.ofSeconds(2), LlmServerStateKeeper.CHECK_TIMEOUT, "확인의 시간 제한(기본으로 정한 것)")
    }

    @Test
    fun `잇달아 실패하면 꺼짐으로 본다 - 실제 헬스 확인이 닿지 못하면 두 번째에 꺼짐이고 200 이면 켜짐이다`() {
        val closed = LlmServerStateKeeper(LlmHealthClient(closedPortUrl(), Duration.ofMillis(800)), logs.requestLog)
        closed.checkOnce()
        assertEquals(LlmServerState.UNKNOWN, closed.state)
        closed.checkOnce()
        assertEquals(LlmServerState.DOWN, closed.state)
        val open = LlmServerStateKeeper(LlmHealthClient(fakeLlm("/health", body = "ok", contentType = "text/plain"), Duration.ofMillis(800)), logs.requestLog)
        open.checkOnce()
        assertEquals(LlmServerState.UP, open.state)
    }

    /**
     * 헬스에 200 머리글을 보내고 몸을 보내지 않은 채 연결을 붙잡는다(상대 PC 가 응답 도중 꺼지거나 절전) — [healthyAgain] 이 참이 되면 그 뒤의 연결에는 200 과 몸을 끝까지 보낸다.
     * 붙잡은 연결이 상대 쪽에서 닫혔는지는 [stalledClosed] 가 센다
     */
    private inner class BodyStallingHealth {
        @Volatile var healthyAgain = false
        val stalledClosed = CountDownLatch(1)
        private val server = ServerSocket(0).also { sockets += it }
        val url = "http://127.0.0.1:${server.localPort}"

        init {
            thread(isDaemon = true) {
                runCatching {
                    while (true) {
                        val connection = server.accept().also { sockets += it }
                        thread(isDaemon = true) { runCatching { answer(connection) } }
                    }
                }
            }
        }

        private fun answer(connection: Socket) {
            val input = connection.getInputStream().bufferedReader(Charsets.ISO_8859_1)
            while (true) { val line = input.readLine() ?: return; if (line.isEmpty()) break }
            val output = connection.getOutputStream()
            if (healthyAgain) {
                output.write("HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok".toByteArray(Charsets.ISO_8859_1))
                output.flush()
                connection.close()
                return
            }
            output.write("HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Length: 100\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
            output.flush()
            // 몸은 보내지 않는다 — 상대가 연결을 닫으면 읽기가 끝난다
            if (input.read() == -1) stalledClosed.countDown()
        }
    }

    @Test
    fun `헬스 확인은 몸에서 멈춘 답에도 시간 제한 안에 거짓으로 끝나고 연결을 남기지 않는다`() {
        val timeout = Duration.ofMillis(800)
        val stalling = BodyStallingHealth()
        val started = System.nanoTime()
        val waiting = Executors.newSingleThreadExecutor()
        val healthy = try {
            waiting.submit<Boolean> { LlmHealthClient(stalling.url, timeout).healthy() }.get(5, TimeUnit.SECONDS)
        } catch (error: java.util.concurrent.TimeoutException) {
            fail("5초가 지나도 헬스 확인이 끝나지 않았다(시간 제한 ${timeout.toMillis()}ms)")
        } finally {
            waiting.shutdownNow()
        }
        val tookMillis = (System.nanoTime() - started) / 1_000_000
        assertFalse(healthy, "몸에서 멈춘 답을 켜짐으로 봤다")
        assertTrue(tookMillis < timeout.toMillis() * 3, "${tookMillis}ms 걸렸다(시간 제한 ${timeout.toMillis()}ms)")
        assertTrue(stalling.stalledClosed.await(3, TimeUnit.SECONDS), "시간을 넘은 확인이 연결을 닫지 않았다")
    }

    @Test
    fun `꺼짐에 갇히지 않는다 - 헬스가 몸에서 멈춘 뒤 정상으로 답하면 다음 확인이 켜짐으로 돌린다`() {
        val stalling = BodyStallingHealth()
        val keeper = LlmServerStateKeeper(LlmHealthClient(stalling.url, Duration.ofMillis(800)), logs.requestLog)
        keeper.connectionFailed("req-health-stall")
        assertEquals(LlmServerState.DOWN, keeper.state, "준비: 꺼짐이 아니다")

        val waiting = Executors.newSingleThreadExecutor()
        try {
            try {
                waiting.submit { keeper.checkOnce() }.get(5, TimeUnit.SECONDS)
            } catch (error: java.util.concurrent.TimeoutException) {
                fail<Unit>("5초가 지나도 몸에서 멈춘 확인이 끝나지 않았다 — 그 뒤의 확인이 돌지 않는다")
            }
            assertEquals(LlmServerState.DOWN, keeper.state)

            stalling.healthyAgain = true
            waiting.submit { keeper.checkOnce() }.get(5, TimeUnit.SECONDS)
            assertEquals(LlmServerState.UP, keeper.state, "서버가 정상으로 답했는데 꺼짐에 남았다")
        } finally {
            waiting.shutdownNow()
        }
    }
}
