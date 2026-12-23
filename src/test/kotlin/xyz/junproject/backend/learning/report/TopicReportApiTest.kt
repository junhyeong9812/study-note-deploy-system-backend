package xyz.junproject.backend.learning.report

import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.annotation.DirtiesContext
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.web.context.WebApplicationContext
import xyz.junproject.backend.content.usecase.NoteSourcePort
import xyz.junproject.backend.content.usecase.TreeService
import xyz.junproject.backend.learning.report.ReportFixture.PLAIN
import xyz.junproject.backend.learning.report.ReportFixture.PLAIN_OTHER
import xyz.junproject.backend.progress.usecase.StudyProgressService
import xyz.junproject.backend.quiz.usecase.NewVisitorLimit
import xyz.junproject.backend.shared.infra.RequestLog
import xyz.junproject.backend.study.usecase.StudyService
import java.time.Clock
import java.time.Duration
import java.time.Instant

/**
 * 보고 조회 API `GET /api/learning/reports?limit=<1..50>&offset=<0..10000>`(설계 7절 · 9절의 T-I4 · T-API).
 * 자기 것만 · 쪽 나누기 · 빈 목록 · 쿠키 없음 · 저장소 장애 · 꼴의 검사가 저장소 · 채우기보다 먼저. 쪽의 끝이 상한(10,000)을 넘는 경우는 줄이
 * 10,011 개 있어야 해서 엔진 테스트(`TopicReportApiEngineTest`)에 둔다.
 */
@SpringBootTest(
    properties = [
        "study.db.url=jdbc:postgresql://127.0.0.1:1/study",
        "study.db.user=study",
        "study.db.password=unused",
        "management.health.redis.enabled=false",
    ],
)
@Import(TopicReportApiTest.Fakes::class)
@DirtiesContext
class TopicReportApiTest {

    companion object {
        val world = ReportWorld()

        @JvmStatic @AfterAll
        fun closeLogs() = world.logs.close()

        val SEEDED: Instant = Instant.parse("2026-12-20T00:00:00Z")
        /** 쪽 나누기의 주제 수 */
        const val PAGE_TOPICS = 21
        fun pageTopic(index: Int) = "cs/os/70-page-%02d".format(index)
    }

    @TestConfiguration(proxyBeanMethods = false)
    class Fakes {
        @Bean @Primary fun reportApiNotes(): NoteSourcePort = world.notes
        @Bean @Primary fun reportApiRequestLog(): RequestLog = world.logs.requestLog
        @Bean @Primary fun reportApiClock(): Clock = world.clock
        @Bean @Primary fun reportApiProgress(): StudyProgressService = world.progress
        @Bean @Primary fun reportApiStudy(newVisitorLimit: NewVisitorLimit): StudyService = world.studyService(newVisitorLimit)
    }

    @Autowired private lateinit var context: WebApplicationContext
    @Autowired private lateinit var treeService: TreeService

    private lateinit var client: ReportClient

    @BeforeEach
    fun prepare() {
        world.reset()
        world.install(treeService, ReportFixture.baseFiles() + (1..PAGE_TOPICS).flatMap { ReportFixture.plainFiles(pageTopic(it), 1).entries }.associate { it.key to it.value })
        client = ReportClient(MockMvcBuilders.webAppContextSetup(context).build(), world)
    }

    private fun instantOf(value: Any?): Instant = Instant.parse(value as String)

    private fun assertNoStore(response: MockHttpServletResponse, what: String) =
        assertTrue(response.getHeader("Cache-Control")?.contains("no-store") == true, "$what 에 Cache-Control: no-store 가 없다: ${response.getHeader("Cache-Control")}")

    // ── T-I4 · 자기 것만 ───────────────────────────────────

    @Test
    fun `T-I4 방문자 A 의 쿠키로 조회하면 A 의 보고만 실리고 질의에 B 의 방문자 번호 · 보고 번호를 넣어도 응답이 같다`() {
        // 고장 내기: 목록 SQL 의 WHERE visitor_id = ? 를 빼거나 질의의 visitor_id 를 받으면 B 의 보고가 실려 빨강
        val (cookieA, visitorA) = world.knownVisitor()
        val (cookieB, visitorB) = world.knownVisitor()
        world.seedCompleted(visitorA, PLAIN, SEEDED)
        world.seedCompleted(visitorB, PLAIN_OTHER, SEEDED)
        val reportB = client.reportList(cookieB).single()
        val plain = client.reports(cookieA)
        val reportsA = client.reportsOf(client.data(plain, "A 의 조회"))
        assertEquals(listOf(PLAIN), reportsA.map { it["topic"] }, "A 의 조회에 A 의 보고만: $reportsA")

        val tampered = client.reports(cookieA, "visitor_id" to visitorB.id.toString(), "visitor" to visitorB.id.toString(),
            "report_id" to reportB["report_id"] as String)
        assertEquals(client.text(plain), client.text(tampered), "질의의 방문자 · 보고 번호가 응답을 바꿨다")
        assertNotEquals(visitorA.id, visitorB.id, "준비")
    }

    @Test
    fun `T-I4 쿠키가 없거나 모르는 토큰이면 200 progress none 이고 빈 목록이며 방문자를 만들지 않고 글을 읽지 않는다`() {
        // 고장 내기: 쿠키 없는 조회가 방문자를 발급하거나 채우기(트리 · 질문 계산)를 돌면 빨강
        val (_, visitor) = world.knownVisitor()
        world.seedCompleted(visitor, PLAIN, SEEDED)
        val visitorsBefore = world.fake.visitorsByHash.size
        val readsBefore = world.notes.readsAt.size
        val mark = world.logMark()
        listOf(null, jakarta.servlet.http.Cookie(ReportWorld.VISITOR_COOKIE, "Z".repeat(43))).forEach { cookie ->
            val response = client.reports(cookie)
            val data = client.data(response, "쿠키 ${cookie?.value?.take(3)}")
            assertEquals("none", data["progress"])
            assertEquals(null, data["completion_check"])
            assertEquals(emptyList<Any?>(), data["reports"])
            assertEquals(null, data["next_offset"])
            assertTrue(response.getHeaders("Set-Cookie").none { it.startsWith("${ReportWorld.VISITOR_COOKIE}=") }, "방문자 쿠키를 놓았다")
            assertNoStore(response, "방문자 없음의 응답")
        }
        assertEquals(visitorsBefore, world.fake.visitorsByHash.size, "방문자가 생겼다")
        assertEquals(readsBefore, world.notes.readsAt.size, "방문자가 없는데 글을 읽었다")
        assertFalse(world.linesSince(mark).any { it.contains("study report") }, "방문자가 없는데 보고를 판정했다")
    }

    // ── T-API ─────────────────────────────────────────────

    @Test
    fun `T-API 21개에서 limit 20 이면 next_offset 20 이고 둘째 쪽에 하나이며 차례는 created_at 내림차순이다`() {
        // 고장 내기: limit+1 읽기를 빼거나 차례를 오름차순으로 바꾸면 빨강
        val (cookie, visitor) = world.knownVisitor()
        (1..PAGE_TOPICS).forEach { index ->
            world.seedCompleted(visitor, pageTopic(index), SEEDED.plusSeconds(index.toLong()))
            world.clock.advance(Duration.ofMinutes(1))
            client.data(client.reports(cookie, "limit" to "1"), "채우기 $index")
        }
        val firstPage = client.reports(cookie, "limit" to "20")
        assertNoStore(firstPage, "첫 쪽")
        val first = client.data(firstPage, "첫 쪽")
        assertEquals("loaded", first["progress"])
        val firstReports = client.reportsOf(first)
        assertEquals(20, firstReports.size)
        assertEquals(20, first["next_offset"])
        val createdAts = firstReports.map { instantOf(it["created_at"]) }
        assertEquals(createdAts.sortedDescending(), createdAts, "created_at 내림차순이 아니다")
        assertEquals(createdAts.size, createdAts.toSet().size, "준비: 보고마다 created_at 이 달라야 한다")
        assertEquals(pageTopic(PAGE_TOPICS), firstReports.first()["topic"], "가장 나중에 생긴 보고가 맨 앞")

        val second = client.data(client.reports(cookie, "limit" to "20", "offset" to "20"), "둘째 쪽")
        val secondReports = client.reportsOf(second)
        assertEquals(listOf(pageTopic(1)), secondReports.map { it["topic"] }, "둘째 쪽: $secondReports")
        assertEquals(null, second["next_offset"])
        assertEquals(PAGE_TOPICS, (firstReports + secondReports).map { it["report_id"] }.toSet().size, "두 쪽의 보고가 겹치거나 빠졌다")

        val defaults = client.data(client.reports(cookie), "기본값")
        assertEquals(20, client.reportsOf(defaults).size, "limit 의 기본값 20")
        assertEquals(20, defaults["next_offset"])
    }

    @Test
    fun `T-API limit · offset 의 꼴이 틀리거나 범위 밖이면 422 이고 방문자를 만들지 않으며 채우기보다 먼저 거절한다`() {
        // 고장 내기: 꼴 검사를 채우기 뒤로 옮기면 거절된 요청이 보고를 넣어 created_at 이 앞서 빨강
        val (cookie, visitor) = world.knownVisitor()
        world.seedCompleted(visitor, PLAIN, SEEDED)
        val visitorsBefore = world.fake.visitorsByHash.size
        val invalid = listOf("limit" to "0", "limit" to "51", "limit" to "abc", "limit" to "-1", "limit" to "",
            "offset" to "-1", "offset" to "10001", "offset" to "x", "offset" to "1.5")
        invalid.forEach { parameter ->
            listOf(null, cookie).forEach { presented ->
                val response = client.reports(presented, parameter)
                assertEquals(422, response.status, "$parameter (쿠키 ${presented != null}) 를 받았다: ${client.text(response)}")
                assertEquals("invalid_request", client.errorCode(response))
                assertNoStore(response, "422")
                assertTrue(response.getHeaders("Set-Cookie").isEmpty(), "거절에 쿠키를 놓았다")
            }
        }
        assertEquals(visitorsBefore, world.fake.visitorsByHash.size, "거절된 요청이 방문자를 만들었다")

        world.clock.advance(Duration.ofHours(1))
        val acceptedAt = world.clock.instant()
        listOf("limit" to "1", "limit" to "50", "offset" to "0", "offset" to "10000").forEach { parameter ->
            assertEquals(200, client.reports(cookie, parameter).status, "$parameter 를 거절했다")
        }
        val report = client.reportList(cookie).single()
        assertEquals(acceptedAt, instantOf(report["created_at"]), "거절된 요청이 채우기를 했다(created_at 이 앞선다)")
    }

    @Test
    fun `T-API 저장소 장애면 200 progress unavailable 이고 completion_check 는 null 이며 빈 목록이다`() {
        // 고장 내기: 저장소 장애를 503 으로 내거나 채우기를 시도하면 빨강
        val (cookie, visitor) = world.knownVisitor()
        world.seedCompleted(visitor, PLAIN, SEEDED)
        world.fake.failingAll = true
        val response = client.reports(cookie)
        world.fake.failingAll = false
        val data = client.data(response, "저장소 장애")
        assertEquals("unavailable", data["progress"])
        assertEquals(null, data["completion_check"])
        assertEquals(emptyList<Any?>(), data["reports"])
        assertEquals(null, data["next_offset"])
        assertNoStore(response, "저장소 장애")
    }

    @Test
    fun `T-API 보고가 없는 아는 방문자는 200 loaded 빈 목록이고 completion_check 는 done 이다`() {
        // 고장 내기: 빈 목록에서 next_offset 을 0 으로 내거나 reports 칸을 빼면 빨강
        val (cookie, _) = world.knownVisitor()
        val data = client.data(client.reports(cookie), "빈 목록")
        assertEquals("loaded", data["progress"])
        assertEquals("done", data["completion_check"])
        assertEquals(emptyList<Any?>(), data["reports"])
        assertEquals(null, data["next_offset"])
        assertEquals(setOf("progress", "completion_check", "reports", "next_offset"), data.keys, "data 의 칸")
    }
}
