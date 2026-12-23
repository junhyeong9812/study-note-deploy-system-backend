package xyz.junproject.backend.progress.engine

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import jakarta.servlet.http.Cookie
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.annotation.DirtiesContext
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.web.context.WebApplicationContext
import xyz.junproject.backend.content.usecase.NoteSourcePort
import xyz.junproject.backend.content.usecase.TreeService
import xyz.junproject.backend.learning.report.ReportClient
import xyz.junproject.backend.learning.report.ReportFixture
import xyz.junproject.backend.learning.report.ReportFixture.PLAIN
import xyz.junproject.backend.learning.report.ReportProbeRecords
import xyz.junproject.backend.learning.report.ReportWorld
import xyz.junproject.backend.progress.LogCapture
import xyz.junproject.backend.progress.domain.Grade
import xyz.junproject.backend.progress.domain.ReviewSchedule
import xyz.junproject.backend.progress.domain.VisitorToken
import xyz.junproject.backend.progress.infra.ProgressStore
import xyz.junproject.backend.progress.usecase.AnswerSubmission
import xyz.junproject.backend.progress.usecase.StudyProgressService
import xyz.junproject.backend.quiz.FakeNoteSource
import xyz.junproject.backend.quiz.MutableClock
import xyz.junproject.backend.shared.infra.RequestLog
import java.time.Clock
import java.time.Instant
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 실제 앱의 문맥 + 실제 PostgreSQL — 보고 조회 `GET /api/learning/reports` 의 동시 조회(T-I8d) · 식별과 넣기 사이에 지워진 방문자(T-I3e) ·
 * 쪽의 끝이 상한(10,000)을 넘는 경우(T-API). 기록 저장소는 실제 [ProgressStore] 를 [ReportProbeRecords] 로 감싸 고리를 건다.
 * 글 저장소는 가짜([FakeNoteSource]) · 시계는 [MutableClock].
 */
@Tag("engine")
@SpringBootTest(
    properties = [
        "study.db.url=jdbc:postgresql://127.0.0.1:1/study",
        "study.db.user=study",
        "study.db.password=unused",
        "management.health.redis.enabled=false",
    ],
)
@Import(TopicReportApiEngineTest.Wiring::class)
@DirtiesContext
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class TopicReportApiEngineTest {

    /** 문맥이 뜰 때(엔진 테스트를 돌 때)에만 접속을 만든다 — 단위 테스트의 클래스 읽기가 환경 변수를 찾지 않게 */
    class EngineWorld {
        val pool = HikariDataSource(HikariConfig().apply {
            jdbcUrl = "${EngineSupport.databaseUrl}?currentSchema=$SCHEMA"
            username = EngineSupport.databaseUser; password = EngineSupport.databasePassword
            maximumPoolSize = 8
            connectionInitSql = "SET TIME ZONE 'Pacific/Honolulu'"
        })
        val jdbc = JdbcTemplate(pool)
        val store = ProgressStore(jdbc)
        val records = ReportProbeRecords(store)
        val notes = FakeNoteSource()
        val clock = MutableClock(ReportWorld.NOW)
        val logs = LogCapture()
        val progress = StudyProgressService(records, clock, logs.requestLog)
    }

    companion object {
        const val SCHEMA = "topic_report_api_engine"
        val engine: EngineWorld by lazy { EngineWorld() }
        val SEEDED: Instant = Instant.parse("2026-12-20T00:00:00Z")
    }

    @TestConfiguration(proxyBeanMethods = false)
    class Wiring {
        @Bean @Primary fun reportEngineNotes(): NoteSourcePort = engine.notes
        @Bean @Primary fun reportEngineRequestLog(): RequestLog = engine.logs.requestLog
        @Bean @Primary fun reportEngineClock(): Clock = engine.clock
        @Bean @Primary fun reportEngineProgress(): StudyProgressService = engine.progress
    }

    @Autowired private lateinit var context: WebApplicationContext
    @Autowired private lateinit var treeService: TreeService

    private val administration = EngineSupport.administration()
    private val administrationJdbc = JdbcTemplate(administration)
    private lateinit var client: ReportClient
    private val helper = ReportWorld()      // 쿠키 · 표지의 계산만 — 기록은 실제 저장소에

    @BeforeEach
    fun reset() {
        EngineSupport.recreateSchema(administrationJdbc, SCHEMA)
        engine.store.createSchema()
        engine.records.beforeTopicRead = null
        engine.records.afterTopicRead = null
        engine.clock.instant = ReportWorld.NOW
        val sha = ReportFixture.freshSha()
        engine.notes.head = sha
        engine.notes.current.clear()
        ReportFixture.baseFiles().forEach { (path, text) -> engine.notes.history[sha to path] = text; engine.notes.current[path] = text }
        treeService.rebuild("tally-engine-test", sha)
        // ReportClient 는 글(절 id · 질문 해시)을 helper 의 가짜 글 저장소에서 읽는다 — 같은 글을 둔다
        helper.notes.head = sha
        engine.notes.history.forEach { (key, text) -> helper.notes.history[key] = text }
        client = ReportClient(MockMvcBuilders.webAppContextSetup(context).build(), helper)
    }

    @AfterAll
    fun close() {
        administrationJdbc.execute("DROP SCHEMA IF EXISTS $SCHEMA CASCADE")
        engine.pool.close()
        administration.close()
        engine.logs.close()
        helper.logs.close()
    }

    private fun count(sql: String, vararg arguments: Any): Int = engine.jdbc.queryForObject(sql, Int::class.java, *arguments)!!

    /** 실제 저장소의 방문자 — 쿠키와 번호 */
    private fun visitor(): Pair<Cookie, Long> {
        val token = "E".repeat(37) + UUID.randomUUID().toString().replace("-", "").take(6)
        val created = engine.store.createVisitor(VisitorToken.hash(token), ReviewSchedule.dateOf(engine.clock.instant()), engine.clock.instant())
        return Cookie(ReportWorld.VISITOR_COOKIE, token) to created.id
    }

    /** 그 주제의 지금 판 질문을 모두 맞음으로 — 실제 저장소의 시도 · 채점 줄 */
    private fun seedCompleted(visitorId: Long, topic: String) {
        ReportFixture.questionsAt(engine.notes, engine.notes.head, topic).forEachIndexed { index, question ->
            val attemptId = UUID.randomUUID()
            val submittedAt = SEEDED.plusSeconds(60L * index)
            engine.store.recordAttempt(visitorId, AnswerSubmission(attemptId, topic, question.number, "${ReportFixture.LEARNER_MARK} 답",
                engine.notes.head, question.hash), submittedAt)!!
            engine.store.recordGrade(visitorId, attemptId, Grade.CORRECT, submittedAt.plusSeconds(60))
        }
    }

    @Test
    fun `T-I8d 한 방문자의 보고 조회 두 개를 동시에 보내도 회마다 줄이 정확히 하나이고 두 응답 모두 그 줄을 싣는다`() {
        // 고장 내기: 표의 UNIQUE 를 빼면(또는 ON CONFLICT 대신 읽고-넣기로 바꾸면) 동시 조회가 같은 줄을 둘 넣어 빨강
        val executor = Executors.newFixedThreadPool(2)
        try {
            repeat(30) { round ->
                val (cookie, visitorId) = visitor()
                seedCompleted(visitorId, PLAIN)
                val start = CountDownLatch(1)
                val calls = List(2) { executor.submit(Callable { start.await(); client.reports(cookie) }) }
                start.countDown()
                val responses = calls.map { it.get(30, TimeUnit.SECONDS) }
                val reportIds = responses.map { response ->
                    val reports = client.reportsOf(client.data(response, "($round) 동시 조회"))
                    assertEquals(listOf(PLAIN), reports.map { it["topic"] }, "($round) 응답이 그 줄을 싣지 않았다: $reports")
                    reports.single()["report_id"]
                }
                assertEquals(1, reportIds.toSet().size, "($round) 두 응답이 다른 줄을 실었다: $reportIds")
                assertEquals(1, count("SELECT count(*) FROM topic_report WHERE visitor_id = ?", visitorId), "($round) 표의 줄 수")
            }
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun `T-I3e 식별 뒤 넣기 전에 방문자가 지워지면 WARN reason=visitor_gone 이고 ERROR 가 없으며 응답은 200 이다`() {
        // 고장 내기: ② 넣기의 FK 위반(23503)을 따로 가르지 않으면 ERROR study report failed 가 찍혀 빨강
        val (cookie, visitorId) = visitor()
        seedCompleted(visitorId, PLAIN)
        engine.records.afterTopicRead = { readVisitor, topic ->
            if (topic == PLAIN && readVisitor == visitorId) {
                engine.records.afterTopicRead = null
                engine.store.deleteVisitor(visitorId)
            }
        }
        val before = engine.logs.lines.size
        val response = client.reports(cookie)
        val lines = engine.logs.lines.drop(before)
        assertEquals(null, engine.records.afterTopicRead, "준비: 고리가 돌지 않았다 — 채우기가 그 주제의 시도를 읽지 않았다")
        assertEquals(200, response.status, client.text(response))
        assertTrue(lines.any { it.startsWith("WARN") && it.contains("study report skipped reason=visitor_gone topic=$PLAIN") }, "visitor_gone 의 WARN 이 없다: $lines")
        assertFalse(lines.any { it.startsWith("ERROR") && it.contains("study report") }, "방문자가 지워진 것을 ERROR 로 적었다: $lines")
        assertEquals(0, count("SELECT count(*) FROM topic_report"))
    }

    @Test
    fun `T-API offset 9990 limit 20 에서 줄이 남아도 next_offset 은 null 이고 offset 9980 이면 10000 이다`() {
        // 고장 내기: next_offset 의 상한(10,000) 확인을 빼면 next_offset = 10010 이 실려 빨강
        val (cookie, visitorId) = visitor()
        engine.jdbc.update("INSERT INTO topic_report (report_id, visitor_id, topic_path, kind, version, content_sha, metrics, created_at) " +
            "SELECT gen_random_uuid(), ?, 'cs/os/page-' || g, 'path_completed', 'v' || g, 'c', '{\"schema\": 1}'::jsonb, " +
            "timestamptz '2026-12-01 00:00:00+00' - g * interval '1 second' FROM generate_series(1, 10011) g", visitorId)
        assertEquals(10_011, count("SELECT count(*) FROM topic_report WHERE visitor_id = ?", visitorId), "준비")

        val edge = client.data(client.reports(cookie, "offset" to "9990", "limit" to "20"), "끝 쪽")
        val edgeReports = client.reportsOf(edge)
        assertEquals(20, edgeReports.size, "준비: 9990 뒤에 20 줄이 있다")
        assertEquals(null, edge["next_offset"], "요청할 수 없는 next_offset(10010)을 냈다")
        assertEquals("cs/os/page-9991", edgeReports.first()["topic"], "created_at 내림차순의 9991 번째")

        val before = client.data(client.reports(cookie, "offset" to "9980", "limit" to "20"), "그 앞 쪽")
        assertEquals(10_000, before["next_offset"], "요청할 수 있는 끝(10,000)")
    }
}
