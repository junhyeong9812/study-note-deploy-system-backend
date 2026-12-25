package xyz.junproject.backend.practice

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.core.env.Environment
import org.springframework.test.annotation.DirtiesContext
import xyz.junproject.backend.practice.api.PracticeController
import xyz.junproject.backend.practice.infra.PracticeStore
import xyz.junproject.backend.practice.usecase.PracticeRecords
import xyz.junproject.backend.practice.usecase.PracticeService
import xyz.junproject.backend.progress.usecase.ProgressRecords
import org.springframework.jdbc.core.JdbcTemplate
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import javax.sql.DataSource

/**
 * 실습 경로가 실제 앱에 조립되어 있다(명세 §19) — 주인이 아니면 주인의 길은 403 `owner_only`, 틀린 경로는 422 · 둘 다 `no-store`.
 * DB 는 아무도 듣지 않는 포트(ApplicationWithoutDatabaseTest 와 같은 꼴).
 * 층의 방향(퀴즈의 QuizStructureTest 와 같은 규칙): 컨트롤러는 기록 · DB 연결을 생성자로 받지 않고, 서비스는 DB 연결을 받지 않는다(기록은 포트로).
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
class PracticeWiringTest {
    @Autowired private lateinit var environment: Environment

    private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()

    private fun send(request: HttpRequest.Builder): HttpResponse<String> =
        http.send(request.timeout(Duration.ofSeconds(30)).build(), HttpResponse.BodyHandlers.ofString())

    private fun url(path: String) = URI("http://127.0.0.1:${environment.getProperty("local.server.port")}$path")

    private val storageTypes = listOf(ProgressRecords::class.java, PracticeRecords::class.java, PracticeStore::class.java, JdbcTemplate::class.java, DataSource::class.java)
    private fun constructorParameterTypes(type: Class<*>) = type.declaredConstructors.flatMap { it.parameterTypes.toList() }

    @Test
    fun `실습 경로가 앱에 붙어 있다 - 주인의 길은 403 이고 틀린 경로는 422 이며 no-store 다 - 층의 방향이 맞다`() {
        val owner = send(HttpRequest.newBuilder(url("/api/practice/submissions")).header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString("""{"path":"cs/a/practice/01-a","files":[]}""")))
        assertEquals(403, owner.statusCode(), owner.body())
        assertTrue(owner.body().contains("\"owner_only\""), owner.body())
        assertTrue(owner.headers().firstValue("Cache-Control").orElse("").contains("no-store"), owner.headers().toString())

        val badPath = send(HttpRequest.newBuilder(url("/api/practice/problem?path=cs/..%2F..%2Fetc/practice/01-a")).GET())
        assertEquals(422, badPath.statusCode(), badPath.body())
        assertTrue(badPath.body().contains("\"invalid_path\""), badPath.body())
        assertTrue(badPath.headers().firstValue("Cache-Control").orElse("").contains("no-store"))

        val review = "/api/practice/submissions/11111111-2222-3333-4444-555555555555/review"
        for (request in listOf(HttpRequest.newBuilder(url(review)).GET(), HttpRequest.newBuilder(url(review)).POST(HttpRequest.BodyPublishers.noBody()))) {
            val answer = send(request)
            assertEquals(403, answer.statusCode(), answer.body())
            assertTrue(answer.headers().firstValue("Cache-Control").orElse("").contains("no-store"))
        }

        // 층의 방향 — 컨트롤러는 기록 · DB 연결을 받지 않고 서비스를 받는다 · 서비스는 DB 연결 · 구현체를 받지 않는다
        // (뼈대의 생성자만으로는 초록이라 앱에 붙은 것과 한 테스트로 둔다 — 뼈대에서 이 테스트는 빨강)
        val controller = constructorParameterTypes(PracticeController::class.java)
        storageTypes.forEach { storage -> assertTrue(controller.none { storage.isAssignableFrom(it) || it.isAssignableFrom(storage) }, "$storage 를 받는다: $controller") }
        assertTrue(PracticeService::class.java in controller, controller.toString())
        val service = constructorParameterTypes(PracticeService::class.java)
        listOf(JdbcTemplate::class.java, DataSource::class.java, PracticeStore::class.java).forEach { storage ->
            assertTrue(service.none { storage.isAssignableFrom(it) }, "$storage 를 받는다: $service")   // 포트(PracticeRecords)는 받는다 — 구현체 · DB 연결은 받지 않는다
        }
    }
}
