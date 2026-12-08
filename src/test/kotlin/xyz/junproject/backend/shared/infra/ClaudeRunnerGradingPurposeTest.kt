package xyz.junproject.backend.shared.infra

import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.json.JsonMapper
import xyz.junproject.backend.chat.usecase.EscalateResult
import java.net.InetSocketAddress
import java.time.Instant
import java.util.Collections

/**
 * 러너의 용도 `grading`(명세 "조각 3b 의 계약 — 고침 1"의 12) — 채점 제안을 묻는 [ClaudeRunnerClient] 는 몸의 `purpose` 에 `grading` 을 싣는다.
 * 채팅의 클라이언트(용도를 주지 않음)는 지금처럼 `chat`. 가짜 러너(JDK `HttpServer`)가 받은 몸을 본다.
 */
class ClaudeRunnerGradingPurposeTest {
    private val json = JsonMapper.builder().build()
    private val bodies: MutableList<Map<*, *>> = Collections.synchronizedList(mutableListOf())
    private val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 4).also { server ->
        server.createContext("/") { exchange ->
            bodies += json.readValue(exchange.requestBody.readAllBytes(), Map::class.java)
            val purpose = bodies.last()["purpose"]
            val bytes = """{"success":true,"data":{"text":"1. 없음 | -","purpose":"$purpose","request_id":"r","duration_ms":1,"usage":null,"truncated":false}}"""
                .toByteArray(Charsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.write(bytes)
            exchange.close()
        }
        server.start()
    }
    private val url = "http://127.0.0.1:${server.address.port}"

    @AfterEach
    fun close() = server.stop(0)

    @Test
    fun `채점 제안의 클라이언트는 러너의 용도 grading 으로 부르고 채팅은 chat 그대로다`() {
        val grading = ClaudeRunnerClient(url, "secret-for-test", ObjectMapper(), purpose = "grading")
        assertTrue(grading.ask("req-grading", "채점 제안의 프롬프트", Instant.now().plusSeconds(5)) is EscalateResult.Answered)
        val chat = ClaudeRunnerClient(url, "secret-for-test", ObjectMapper())
        assertTrue(chat.ask("req-chat", "채팅의 프롬프트", Instant.now().plusSeconds(5)) is EscalateResult.Answered)
        assertEquals(listOf("grading", "chat"), bodies.map { it["purpose"] }, "러너에 보낸 용도")
        assertEquals(setOf("purpose", "prompt", "request_id"), bodies.first().keys, "몸의 칸")
    }
}
