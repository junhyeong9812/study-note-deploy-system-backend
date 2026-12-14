package xyz.junproject.backend.shared.infra

import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tools.jackson.databind.ObjectMapper
import xyz.junproject.backend.chat.usecase.ChatEvent
import xyz.junproject.backend.chat.usecase.ChatService
import xyz.junproject.backend.chat.usecase.EscalateFixtures
import xyz.junproject.backend.chat.usecase.FakeEscalate
import xyz.junproject.backend.chat.usecase.FakeVisitorQuota
import xyz.junproject.backend.chat.usecase.MovableClock
import xyz.junproject.backend.chat.usecase.VisitorQuotaFixtures.ADDRESS
import xyz.junproject.backend.chat.usecase.VisitorQuotaResult
import xyz.junproject.backend.progress.LogCapture
import xyz.junproject.backend.search.domain.RewriteOutcome
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 로컬 LLM 이 제대로 답하지 못할 때의 지금의 길(특성 — 지금 그대로를 고정한다) — 실제 소켓의 가짜 llm(JDK `HttpServer`)과 실제 클라이언트로.
 * - 질의 다듬기(`POST /rewrite`, [LlmClient]): 닿지 못함(닫힌 포트) · 연결 시간 초과 · 503 · 읽기 시간 초과 — 어느 것도 던지지 않고
 *   다듬지 않음(`RewriteOutcome(used = false)`)으로 물러나며 `rewrite fallback: <예외의 종류>` 경고 한 줄을 남긴다.
 * - 채팅(`POST /chat`, [LlmChatStreamClient] + [ChatService]): 연결은 됐고 흐름이 시작(start)한 뒤 `error upstream` 으로 끝나면
 *   Claude 로 넘기지 않는다 — 주인도 · 주소를 아는 한도 안의 방문자도. 이벤트는 로컬의 것 그대로(start → error upstream)이고 계수를 묻지 않는다.
 */
class LocalLlmFailureTest {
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

    /** 가짜 llm — [path] 에 [status] 와 [body] 를 답한다([stall] 이면 답하지 않고 멈춘다) */
    private fun fakeLlm(path: String, status: Int = 200, body: String = "", contentType: String = "application/json", stall: Boolean = false): String {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 8)
        server.executor = Executors.newCachedThreadPool()
        server.createContext(path) { exchange ->
            exchange.requestBody.readAllBytes()
            if (stall) releaseStalled.await(30, TimeUnit.SECONDS)
            val bytes = body.toByteArray()
            exchange.responseHeaders.add("Content-Type", contentType)
            exchange.sendResponseHeaders(status, if (bytes.isEmpty()) -1 else bytes.size.toLong())
            if (bytes.isNotEmpty()) exchange.responseBody.write(bytes)
            exchange.close()
        }
        server.start()
        servers += server
        return "http://127.0.0.1:${server.address.port}"
    }

    private fun closedPortUrl(): String = "http://127.0.0.1:${ServerSocket(0).use { it.localPort }}"

    /** 받아들이지 않는 서버의 대기 줄을 채운다 — 그다음 연결은 핸드셰이크가 끝나지 않는다(LlmConnectStageTest 와 같은 방법) */
    private fun connectTimeoutUrl(): String {
        val server = ServerSocket().also { it.bind(InetSocketAddress("127.0.0.1", 0), 1); sockets += it }
        repeat(8) {
            runCatching { Socket().also { socket -> sockets += socket; socket.connect(InetSocketAddress("127.0.0.1", server.localPort), 200) } }
        }
        return "http://127.0.0.1:${server.localPort}"
    }

    private fun fallbackLines(requestId: String) = logs.lines.filter { it.contains("$requestId:") && it.contains("rewrite fallback:") }

    // ---- 질의 다듬기 ----

    @Test
    fun `질의 다듬기가 실패하면 다듬지 않고 검색한다 - 닿지 못함 연결 시간 초과 503 읽기 시간 초과 모두 던지지 않고 used false`() {
        val cases = listOf(
            Triple("닫힌 포트", closedPortUrl(), "ResourceAccessException"),
            Triple("연결 시간 초과", connectTimeoutUrl(), "ResourceAccessException"),
            Triple("503", fakeLlm("/rewrite", status = 503, body = """{"success":false,"error":{"code":"busy"}}"""), "ServiceUnavailable"),
            Triple("읽기 시간 초과", fakeLlm("/rewrite", stall = true), "RestClientException"),
        )
        val wrong = mutableListOf<String>()
        cases.forEachIndexed { index, (name, url, reason) ->
            val requestId = "req-rewrite-fail-$index"
            val outcome = try { LlmClient(logs.requestLog, url).rewrite(requestId, "세마포어가 뭐야") } catch (error: Exception) {
                wrong += "$name: 던졌다 ${error.javaClass.simpleName}"; return@forEachIndexed
            }
            if (outcome != RewriteOutcome(used = false)) wrong += "$name: 다듬은 것으로 돌아왔다 $outcome"
            val lines = fallbackLines(requestId)
            if (lines.size != 1 || !lines.single().startsWith("WARN ") || !lines.single().endsWith("rewrite fallback: $reason")) wrong += "$name: 로그 $lines"
        }
        assertEquals(emptyList<String>(), wrong)
    }

    // ---- 연결된 뒤의 실패 ----

    private val startThenError = "{\"type\":\"start\"}\n{\"type\":\"error\",\"code\":\"upstream\"}\n"

    @Test
    fun `연결된 뒤의 실패는 넘기지 않는다 - 실제 흐름에서 start 뒤 error upstream 이면 주인도 한도 안의 방문자도 로컬의 이벤트 그대로다`() {
        val url = fakeLlm("/chat", body = startThenError, contentType = "application/x-ndjson")
        val now = Instant.now()
        val wrong = mutableListOf<String>()
        listOf(true to null, false to ADDRESS).forEach { (owner, address) ->
            val escalate = FakeEscalate(available = true, autoEscalation = true)
            val quota = FakeVisitorQuota { VisitorQuotaResult.ALLOWED }
            val service = ChatService(EscalateFixtures.source(), LlmChatStreamClient(ObjectMapper(), url, Duration.ofSeconds(5)), escalate,
                EscalateFixtures.FakeRedis().redis, logs.requestLog, EscalateFixtures.objectMapper, MovableClock(now), quota)
            val events = mutableListOf<ChatEvent>()
            val thrown = runCatching { service.chat("req-after-connect", EscalateFixtures.SESSION, EscalateFixtures.DOC_PATH, EscalateFixtures.QUESTION,
                owner, now, address) { events += it } }.exceptionOrNull()
            val who = if (owner) "주인" else "주소를 아는 방문자"
            if (thrown != null) wrong += "$who: 던졌다 $thrown"
            if (events != listOf(ChatEvent.Start, ChatEvent.Error("upstream"))) wrong += "$who: 이벤트 $events"
            if (escalate.calls.get() != 0) wrong += "$who: Claude 쪽을 ${escalate.calls.get()}번 불렀다"
            if (quota.calls.get() != 0) wrong += "$who: 계수를 물었다"
        }
        assertEquals(emptyList<String>(), wrong)
    }
}
