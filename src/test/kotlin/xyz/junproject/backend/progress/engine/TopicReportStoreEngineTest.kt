package xyz.junproject.backend.progress.engine

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import jakarta.servlet.http.Cookie
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders
import xyz.junproject.backend.learning.report.ReportFixture
import xyz.junproject.backend.progress.domain.VisitorToken
import xyz.junproject.backend.progress.infra.ProgressStore
import xyz.junproject.backend.study.RetrieveFixture
import xyz.junproject.backend.study.RetrieveFixture.BRAVO
import xyz.junproject.backend.study.RetrieveFixture.CHARLIE
import xyz.junproject.backend.study.RetrieveFixture.TOPIC
import xyz.junproject.backend.study.StudyFixture
import xyz.junproject.backend.study.StudyTestBed
import xyz.junproject.backend.study.answer
import xyz.junproject.backend.study.confirm
import xyz.junproject.backend.study.connect
import xyz.junproject.backend.study.giveUp
import xyz.junproject.backend.study.hint
import xyz.junproject.backend.study.installRetrieve
import xyz.junproject.backend.study.integrationOf
import xyz.junproject.backend.study.passQuestion
import xyz.junproject.backend.study.visitorAtAlphaQuiz
import java.sql.Timestamp
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 실제 PostgreSQL — 보고의 표 `topic_report`(설계 5.1)의 뜻: savepoint(T-I3b) · UNIQUE(T-I8c · T-I8e) · CASCADE(T-I5) · 표 전체의 글(T-I10).
 * 실제 [ProgressStore] 위의 [StudyTestBed](HTTP — 단계 학습의 쓰기). 보고는 `SELECT … FROM topic_report` 로 본다.
 * 연결의 세션 시간대는 한국과 날짜가 다른 곳(Pacific/Honolulu).
 */
@Tag("engine")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class TopicReportStoreEngineTest {
    private val schema = "topic_report_store_engine"
    private val administration = EngineSupport.administration()
    private val administrationJdbc = JdbcTemplate(administration)
    private val pool = HikariDataSource(HikariConfig().apply {
        jdbcUrl = "${EngineSupport.databaseUrl}?currentSchema=${this@TopicReportStoreEngineTest.schema}"
        username = EngineSupport.databaseUser; password = EngineSupport.databasePassword
        maximumPoolSize = 8
        connectionInitSql = "SET TIME ZONE 'Pacific/Honolulu'"
    })
    private val jdbc = JdbcTemplate(pool)
    private val store = ProgressStore(jdbc)
    private lateinit var bed: StudyTestBed

    @BeforeEach
    fun reset() {
        EngineSupport.recreateSchema(administrationJdbc, schema)
        store.createSchema()
        bed = StudyTestBed(records = store).also { it.installRetrieve() }
    }

    @AfterEach
    fun closeBed() = bed.close()

    @AfterAll
    fun close() {
        administrationJdbc.execute("DROP SCHEMA IF EXISTS $schema CASCADE")
        pool.close()
        administration.close()
    }

    private fun visitorIdOf(cookie: Cookie): Long = store.findVisitor(VisitorToken.hash(cookie.value))!!.id
    private fun count(sql: String, vararg arguments: Any): Int = jdbc.queryForObject(sql, Int::class.java, *arguments)!!
    private fun reportsOf(visitorId: Long): Int = count("SELECT count(*) FROM topic_report WHERE visitor_id = ?", visitorId)

    /** 통합 퀴즈(Q3 가 ANSWER)까지 — 실제 API */
    private fun reachIntegrationQuiz(cookie: Cookie) {
        bed.passQuestion("Q1", cookie)
        bed.predictAndContrast(BRAVO.order, cookie, TOPIC)
        bed.predictAndContrast(CHARLIE.order, cookie, TOPIC)
        bed.passQuestion("Q2", cookie)
        val connected = bed.connect(listOf("${ReportFixture.LEARNER_MARK} 연결 쓰기 — 두 모드와 인터럽트는 전환으로 이어진다"), cookie)
        assertEquals(200, connected.status, "준비: 연결 쓰기: ${bed.text(connected)}")
    }

    /** 보고 한 줄을 SQL 로 바로 넣는다(설계 5.1 의 칸 그대로) */
    private fun insertReportRow(visitorId: Long, topic: String, kind: String = "path_completed", version: String = "v-$topic") {
        jdbc.update("INSERT INTO topic_report (report_id, visitor_id, topic_path, kind, version, content_sha, metrics, created_at) " +
            "VALUES (?, ?, ?, ?, ?, ?, ?::jsonb, ?)", UUID.randomUUID(), visitorId, topic, kind, version, "c".repeat(40), "{\"schema\": 1}",
            Timestamp.from(bed.clock.instant()))
    }

    // ── T-I3b · savepoint ──────────────────────────────────

    @Test
    fun `T-I3b topic_report 에 늘 거짓인 CHECK 를 더해도 통합의 마지막 확정과 대조는 200 이고 학습 줄이 커밋되며 보고는 0줄이다`() {
        // 고장 내기: savepoint 를 빼고 같은 tx 에 바로 넣으면 넣기 실패가 tx 를 aborted 로 만들어 COMMIT 이 실패 → 503 · 채점 줄 0 이어서 빨강
        jdbc.execute("ALTER TABLE topic_report ADD CONSTRAINT topic_report_never CHECK (false)")
        val cookie = bed.visitorAtAlphaQuiz()
        val visitorId = visitorIdOf(cookie)
        reachIntegrationQuiz(cookie)
        val q3 = UUID.randomUUID()
        assertEquals(200, bed.answer("Q3", cookie, attemptId = q3).status, "준비: Q3 의 답")
        val confirmed = bed.confirm(q3, listOf(true, true), cookie)
        assertEquals(200, confirmed.status, "보고 넣기의 실패가 확정을 실패시켰다: ${bed.text(confirmed)}")
        assertEquals(1, count("SELECT count(*) FROM quiz_grade WHERE attempt_id = ?", q3), "확정의 채점이 커밋되지 않았다")
        assertEquals(2, count("SELECT count(*) FROM study_element_check WHERE attempt_id = ? AND source = 'learner'", q3), "요소 확인이 커밋되지 않았다")
        assertEquals(0, count("SELECT count(*) FROM topic_report"))
        assertTrue(bed.logs.lines.any { it.startsWith("ERROR") && it.contains("study report failed") && it.contains("kind=study_done") },
            "넣기 실패의 ERROR 가 없다")

        // 대조(T-I7c 꼴) — 판 B 에 퀴즈 없는 네 단계 절(READ)
        bed.commit("b7b7b7b7b7b7b7b7b7b7b7b7b7b7b7b7b7b7b7b7", mapOf("$TOPIC/4-study.md" to ReportFixture.studyWithStagedRead(TOPIC)))
        val predicted = bed.predict(StudyFixture.READ.order, cookie, topic = TOPIC)
        assertEquals(200, predicted.status, "준비: READ 의 예측: ${bed.text(predicted)}")
        val readId = bed.sectionIdAt(StudyFixture.READ.order, TOPIC)
        val mark = bed.logs.lines.size
        val contrasted = bed.contrast(readId, cookie, verdict = "SAME", explanation = null, topic = TOPIC)
        val contrastLines = bed.logs.lines.drop(mark)
        assertEquals(200, contrasted.status, "보고 넣기의 실패가 대조를 실패시켰다: ${bed.text(contrasted)}")
        assertEquals(1, count("SELECT count(*) FROM study_contrast WHERE visitor_id = ? AND section_id = ?", visitorId, readId), "대조가 커밋되지 않았다")
        assertEquals(0, count("SELECT count(*) FROM topic_report"))
        // 그린 위장 막기: 대조가 DONE 을 되살렸고(전이) 대조의 고리가 넣기를 실제로 시도해 CHECK 에 막혔다 — 고리를 빼면 이 ERROR 가 없어 빨강
        assertEquals("DONE", integrationOf(bed.data(bed.topic(TOPIC, cookie)))["state"], "준비: 판 B 의 READ 대조 뒤 DONE 이 되살아나지 않았다")
        val versionB = ReportFixture.studyVersion(StudyFixture.SUMMARY, ReportFixture.studyWithStagedRead(TOPIC))
        assertTrue(contrastLines.any { it.startsWith("ERROR") && it.contains("study report failed") && it.contains("kind=study_done") &&
            it.contains("version=$versionB") && it.contains("stage=insert") }, "대조의 고리가 넣기를 시도하지 않았다: $contrastLines")
    }

    // ── T-I8 · 한 줄뿐 ─────────────────────────────────────

    @Test
    fun `T-I8c 같은 키의 넣기를 저장소 함수로 두 번 하면 둘째는 EXISTS 이고 줄은 하나이며 첫 줄의 metrics 와 created_at 이 그대로다`() {
        // 고장 내기: 표의 UNIQUE 를 빼면 ON CONFLICT 의 대상 제약이 없어 넣기가 FAILED 가 되거나(대상 없이 고치면) 줄이 둘이어서 빨강
        val visitorId = store.createVisitor("report-store", LocalDate.of(2026, 12, 8), bed.clock.instant()).id
        val firstAt = Instant.parse("2026-12-08T01:00:00Z")
        val first = insertThroughStore(store, visitorId, "cs/os/81-tally-plain", "path_completed", "v".repeat(64), "a".repeat(40),
            "{\"schema\": 1, \"questions_total\": 2}", firstAt)
        val second = insertThroughStore(store, visitorId, "cs/os/81-tally-plain", "path_completed", "v".repeat(64), "b".repeat(40),
            "{\"schema\": 1, \"questions_total\": 9}", firstAt.plusSeconds(3_600))
        assertEquals("SAVED", first)
        assertEquals("EXISTS", second)
        assertEquals(1, reportsOf(visitorId))
        assertEquals(2, jdbc.queryForObject("SELECT (metrics->>'questions_total')::int FROM topic_report WHERE visitor_id = ?", Int::class.java, visitorId))
        assertEquals("a".repeat(40), jdbc.queryForObject("SELECT content_sha FROM topic_report WHERE visitor_id = ?", String::class.java, visitorId))
        assertEquals(firstAt, jdbc.queryForObject("SELECT created_at FROM topic_report WHERE visitor_id = ?", Timestamp::class.java, visitorId)!!.toInstant())
        // 판이 다르면 다른 줄
        assertEquals("SAVED", insertThroughStore(store, visitorId, "cs/os/81-tally-plain", "path_completed", "w".repeat(64), "a".repeat(40),
            "{\"schema\": 1}", firstAt))
        assertEquals(2, reportsOf(visitorId))
    }

    @Test
    fun `T-I8e 같은 방문자의 두 탭이 ANSWER 인 마지막 통합 질문을 동시에 포기해도 하나만 끝내고 보고는 하나이며 두 응답 모두 500 이 아니다`() {
        // 두 탭이 같은 전이(Q3 의 ANSWER → 포기로 DONE)를 다툰다 — 시도 번호가 달라 키 위반이 없어, 막는 것은 방문자 줄의 잠금과 표의 UNIQUE 둘이다.
        // 고장 내기: inStudyLock 의 잠금(lockVisitor)을 빼면 두 탭이 모두 ANSWER 를 보고 포기를 둘 넣어 둘 다 200 이어서 빨강(보고는 UNIQUE 가 하나로 지킨다).
        // 잠금과 UNIQUE 를 함께 빼면 두 탭이 모두 "쓰기 전 DONE 아님 → 뒤 DONE"으로 판정해 보고가 둘이어서 빨강. UNIQUE 하나만 빼는 것은 T-I8c 가 본다
        val executor = Executors.newFixedThreadPool(2)
        try {
            repeat(10) { round ->
                val cookie = bed.visitorAtAlphaQuiz()
                reachIntegrationQuiz(cookie)
                val start = CountDownLatch(1)
                val tabs = List(2) { executor.submit(Callable { start.await(); bed.giveUp("Q3", cookie, attemptId = UUID.randomUUID()) }) }
                start.countDown()
                val responses = tabs.map { it.get(30, TimeUnit.SECONDS) }
                val statuses = responses.map { it.status }
                statuses.forEach { status -> assertTrue(status < 500, "($round) 동시 쓰기의 응답이 $status") }
                assertEquals(listOf(200, 409), statuses.sorted(), "($round) 하나만 끝내고 다른 하나는 거절되어야 한다: ${responses.map { bed.text(it) }}")
                assertEquals(1, count("SELECT count(*) FROM quiz_attempt WHERE visitor_id = ? AND question_number = 3", visitorIdOf(cookie)),
                    "($round) 포기의 시도가 하나여야 한다")
                assertEquals(1, reportsOf(visitorIdOf(cookie)), "($round) 동시에 끝낸 쓰기의 보고 수")
            }
        } finally {
            executor.shutdownNow()
        }
    }

    // ── T-I5 · 지우기 ──────────────────────────────────────

    @Test
    fun `T-I5 보고가 있는 방문자를 내 기록 지우기와 1년 정리로 지우면 그 방문자의 보고가 0줄이고 다른 방문자의 보고는 그대로다`() {
        // 고장 내기: visitor_id 의 FK 에서 ON DELETE CASCADE 를 빼면 방문자 지우기가 FK 위반으로 실패하거나 보고가 남아 빨강
        val cookie = bed.knownVisitor()
        val deleted = visitorIdOf(cookie)
        val kept = store.createVisitor("report-kept", StudyTestBed.TODAY, bed.clock.instant()).id
        val inactive = store.createVisitor("report-inactive", StudyTestBed.TODAY.minusYears(2), bed.clock.instant()).id
        insertReportRow(deleted, "cs/os/81-tally-plain")
        insertReportRow(deleted, RetrieveFixture.TOPIC, kind = "study_done", version = "1a2b3c4d")
        insertReportRow(kept, "cs/os/81-tally-plain")
        insertReportRow(inactive, "cs/os/81-tally-plain")

        val response = bed.perform(MockMvcRequestBuilders.delete("/api/quiz/my-records").cookie(cookie))
        assertEquals(200, response.status, "내 기록 지우기: ${bed.text(response)}")
        assertEquals(0, reportsOf(deleted), "내 기록 지우기 뒤 보고가 남았다")

        assertEquals(1, store.deleteVisitorsLastVisitedBefore(StudyTestBed.TODAY.minusYears(1), 100), "준비: 1년 정리가 한 방문자를 지운다")
        assertEquals(0, reportsOf(inactive), "1년 정리 뒤 보고가 남았다")
        assertEquals(1, reportsOf(kept), "다른 방문자의 보고가 지워졌다")
    }

    // ── T-I10 · 표 전체의 글 ──────────────────────────────

    @Test
    fun `T-I10 학습자의 글과 글 저장소의 글에 심은 표지가 topic_report 표 어디에도 없다`() {
        // 고장 내기: metrics 에 답의 글이나 절 제목을 실으면 표지가 표에 있어 빨강
        val cookie = bed.knownVisitor()
        bed.predictAndContrast(RetrieveFixture.ALPHA.order, cookie, TOPIC)
        assertEquals(200, bed.hint("Q1", "${ReportFixture.LEARNER_MARK} 초안 — 두 모드를 나눠 지킨다", cookie).status, "준비: 힌트")
        val q1 = UUID.randomUUID()
        assertEquals(200, bed.answer("Q1", cookie, answer = "${ReportFixture.LEARNER_MARK} 답", attemptId = q1).status, "준비")
        assertEquals(200, bed.confirm(q1, listOf(true, true, true), cookie).status, "준비")
        bed.predictAndContrast(BRAVO.order, cookie, TOPIC)
        bed.predictAndContrast(CHARLIE.order, cookie, TOPIC)
        bed.passQuestion("Q2", cookie)
        assertEquals(200, bed.connect(listOf("${ReportFixture.LEARNER_MARK} 연결 쓰기의 글 — 전환으로 이어진다"), cookie).status, "준비")
        val q3 = UUID.randomUUID()
        assertEquals(200, bed.answer("Q3", cookie, answer = "${ReportFixture.LEARNER_MARK} 마지막 답", attemptId = q3).status, "준비")
        assertEquals(200, bed.confirm(q3, listOf(true, true), cookie).status, "준비")
        assertEquals(1, reportsOf(visitorIdOf(cookie)), "준비: 보고가 하나 생겨야 한다")

        val whole = jdbc.queryForObject("SELECT coalesce(string_agg(t::text, ''), '') FROM topic_report t", String::class.java)!!
        assertTrue(whole.isNotEmpty(), "준비")
        (listOf(ReportFixture.LEARNER_MARK, StudyFixture.PREDICTION.substringBefore(' '), StudyFixture.EXPLANATION.substringBefore(' ')) +
            ReportFixture.CONTENT_MARKS).forEach { mark ->
            assertFalse(whole.contains(mark), "topic_report 에 표지 $mark 가 있다: ${whole.take(2_000)}")
        }
    }
}

/**
 * 저장소의 ② 넣기(설계 10.1 `ProgressStore.insertTopicReport` — autocommit · `INSERT … ON CONFLICT (visitor_id, topic_path, kind, version) DO NOTHING` ·
 * 결과 `TopicReportWrite` 의 SAVED · EXISTS · VISITOR_GONE · FAILED)를 부르는 한 자리.
 * 설계가 이 함수의 인자 꼴(`TopicReport` 의 칸 · metrics 의 타입)을 정하지 않아 테스트가 이름을 지어내지 않는다 —
 * **구현 워커가 이 함수의 몸만 채운다**(받은 값을 그대로 넘기고 결과의 이름을 돌려준다). 다른 줄은 바꾸지 않는다.
 */
@Suppress("UNUSED_PARAMETER")
private fun insertThroughStore(
    store: ProgressStore, visitorId: Long, topic: String, kind: String, version: String, contentSha: String, metricsJson: String, createdAt: Instant,
): String = when (store.insertTopicReport(visitorId, xyz.junproject.backend.progress.usecase.TopicReport(UUID.randomUUID(), topic,
    xyz.junproject.backend.progress.usecase.TopicReportKind.entries.single { it.word == kind }, version, contentSha, metricsJson, createdAt))) {
    xyz.junproject.backend.progress.usecase.TopicReportWrite.Saved -> "SAVED"
    xyz.junproject.backend.progress.usecase.TopicReportWrite.Exists -> "EXISTS"
    xyz.junproject.backend.progress.usecase.TopicReportWrite.VisitorGone -> "VISITOR_GONE"
    is xyz.junproject.backend.progress.usecase.TopicReportWrite.Failed -> "FAILED"
}
