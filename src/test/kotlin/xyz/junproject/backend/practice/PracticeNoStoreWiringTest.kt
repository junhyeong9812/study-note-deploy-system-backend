package xyz.junproject.backend.practice

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.core.env.Environment
import org.springframework.test.annotation.DirtiesContext
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/**
 * no-store 의 빈 곳(명세 §21 "`/api/practice` 아래의 지원하지 않는 메서드 · 없는 길(405 · 404)에도 `Cache-Control: no-store`").
 * 컨트롤러 밖(스프링이 내는 405 · 404)이라 실제 앱으로 본다 — `PracticeWiringTest` 와 같은 꼴(DB 는 아무도 듣지 않는 포트).
 * 상태는 405 · 404 다(앱의 다른 길이 지금 무엇을 내든 이 아래는 이 둘).
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "study.db.url=jdbc:postgresql://127.0.0.1:1/study",
        "study.db.user=study",
        "study.db.password=unused",
        "management.health.redis.enabled=false",
    ],
)
@DirtiesContext
class PracticeNoStoreWiringTest {
    @Autowired private lateinit var environment: Environment

    private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()

    private fun send(request: HttpRequest.Builder): HttpResponse<String> =
        http.send(request.timeout(Duration.ofSeconds(30)).build(), HttpResponse.BodyHandlers.ofString())

    private fun url(path: String) = URI("http://127.0.0.1:${environment.getProperty("local.server.port")}$path")

    // 지키는 줄: §21 "no-store 의 빈 곳 — /api/practice 아래의 지원하지 않는 메서드 · 없는 길(405 · 404)에도 Cache-Control: no-store"
    @Test
    fun `실습 경로 아래의 지원하지 않는 메서드는 405 없는 길은 404 이고 둘 다 no-store 다`() {
        val cases = listOf(
            Triple("PUT /api/practice/submissions", HttpRequest.newBuilder(url("/api/practice/submissions")).header("Content-Type", "application/json")
                .PUT(HttpRequest.BodyPublishers.ofString("{}")), 405),
            Triple("DELETE /api/practice/problem", HttpRequest.newBuilder(url("/api/practice/problem?path=cs/a/practice/01-a")).DELETE(), 405),
            Triple("GET /api/practice/nothing", HttpRequest.newBuilder(url("/api/practice/nothing")).GET(), 404),
            Triple("GET /api/practice/submissions/a/b", HttpRequest.newBuilder(url("/api/practice/submissions/a/b")).GET(), 404),
        )
        cases.forEach { (what, request, status) ->
            val response = send(request)
            assertEquals(status, response.statusCode(), "$what: ${response.body()}")
            assertTrue(response.headers().allValues("Cache-Control").any { it.contains("no-store") }, "$what: Cache-Control=${response.headers().allValues("Cache-Control")}")
        }
    }

    // 지키는 줄: §22 "no-store 의 남은 빈 곳 — GET /api/practice(끝에 / 없음) · GET /api//practice/nothing → 404 와 Cache-Control: no-store"
    @Test
    fun `실습 경로의 뿌리와 빗금이 겹친 실습 경로도 404 이고 no-store 다`() {
        listOf("/api/practice", "/api//practice/nothing").forEach { path ->
            val response = send(HttpRequest.newBuilder(url(path)).GET())
            assertEquals(404, response.statusCode(), "GET $path: ${response.body()}")
            assertTrue(response.headers().allValues("Cache-Control").any { it.contains("no-store") }, "GET $path: Cache-Control=${response.headers().allValues("Cache-Control")}")
        }
    }

    // 대조군(§22): 실습 밖의 길은 지금의 응답 그대로다 — 상태 · 오류 코드는 12-02 지금의 구현에서 본 값(옳다는 뜻이 아니라 "실습의 고침이 번지지 않는다"는 뜻) · no-store 를 붙이지 않는다
    @Test
    fun `실습 밖의 없는 길과 지원하지 않는 메서드는 지금의 응답 그대로이고 no-store 를 붙이지 않는다`() {
        val cases = listOf(
            Triple("GET /api/nothing", HttpRequest.newBuilder(url("/api/nothing")).GET(), CONTROL_NOTHING),
            Triple("PUT /api/doc", HttpRequest.newBuilder(url("/api/doc?path=cs/a.md")).header("Content-Type", "application/json").PUT(HttpRequest.BodyPublishers.ofString("{}")), CONTROL_PUT_DOC),
        )
        cases.forEach { (what, request, expected) ->
            val response = send(request)
            assertEquals(expected.first, response.statusCode(), "$what: ${response.body()}")
            assertTrue(response.body().contains(expected.second), "$what: ${response.body()}")
            assertFalse(response.headers().allValues("Cache-Control").any { it.contains("no-store") }, "$what: 실습 밖에 no-store 가 붙었다 ${response.headers().allValues("Cache-Control")}")
        }
    }

    private companion object {
        /** 12-02 지금의 구현에서 본 (상태, 몸에 든 글자) */
        val CONTROL_NOTHING = 500 to "\"internal\""
        val CONTROL_PUT_DOC = 500 to "\"internal\""
    }
}
