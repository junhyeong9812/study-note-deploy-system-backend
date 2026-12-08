package xyz.junproject.backend.progress.engine

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders
import xyz.junproject.backend.progress.infra.ProgressStore
import xyz.junproject.backend.study.ReviewFixture
import xyz.junproject.backend.study.ReviewFixture.PLAIN_TOPIC
import xyz.junproject.backend.study.ReviewFixture.STAGED_TOPIC
import xyz.junproject.backend.study.ReviewFixture.december
import xyz.junproject.backend.study.ReviewFixture.november
import xyz.junproject.backend.study.RetrieveFixture
import xyz.junproject.backend.study.answer
import xyz.junproject.backend.study.confirm
import xyz.junproject.backend.study.hint
import xyz.junproject.backend.study.visitorAtAlphaQuiz
import xyz.junproject.backend.study.StudyTestBed
import xyz.junproject.backend.study.answerItem
import xyz.junproject.backend.study.dueToday
import xyz.junproject.backend.study.finishReview
import xyz.junproject.backend.study.installReview
import xyz.junproject.backend.study.reviewConfirm
import xyz.junproject.backend.study.reviewItem
import xyz.junproject.backend.study.reviewItems
import xyz.junproject.backend.study.seedCorrectOn
import xyz.junproject.backend.study.todayData
import xyz.junproject.backend.study.visitorIdOf
import xyz.junproject.backend.study.wikiStatus
import java.time.Duration
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 실제 PostgreSQL — 오늘의 복습(명세 "조각 4 의 계약" backend 1 · 2 와 "고침 1"의 3 · 4 · 6).
 * - 새 표 `review_attempt(attempt_id → quiz_attempt CASCADE, variant, submitted_at)` · 방문자를 지우면 함께 사라진다.
 * - 옛 기록의 재계산 — 저장된 칸이 없으므로 기록은 그대로이고 계산만 바뀐다(옛 익힘 = 7일 단계를 맞힌 날 + 21일).
 * - 채점하지 않은 복습 시도는 저장소의 시도 읽기(VISIBLE)에서 빠진다.
 * - 상한 · 대기 시도의 판정은 방문자 잠금 아래 — 여러 탭이 동시에 와도 한 질문에 복습 시도는 하나 · 시작한 문제는 20 을 넘지 않는다.
 * 실제 [ProgressStore] 위의 [StudyTestBed](HTTP). 연결의 세션 시간대는 한국과 날짜가 다른 곳(Pacific/Honolulu).
 */
@Tag("engine")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ReviewEngineTest {
    private val schema = "review_engine"
    private val administration = EngineSupport.administration()
    private val administrationJdbc = JdbcTemplate(administration)
    private val pool = HikariDataSource(HikariConfig().apply {
        jdbcUrl = "${EngineSupport.databaseUrl}?currentSchema=${this@ReviewEngineTest.schema}"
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
        bed = StudyTestBed(records = store).also { it.installReview() }
    }

    @AfterEach
    fun closeBed() = bed.close()

    @AfterAll
    fun close() {
        administrationJdbc.execute("DROP SCHEMA IF EXISTS $schema CASCADE")
        pool.close()
        administration.close()
    }

    private fun count(sql: String, vararg arguments: Any): Int = jdbc.queryForObject(sql, Int::class.java, *arguments)!!

    private fun <T> concurrently(count: Int, work: (Int) -> T): List<T> {
        val executor = Executors.newFixedThreadPool(count)
        val start = CountDownLatch(1)
        try {
            val futures = (0 until count).map { index -> executor.submit(Callable { start.await(); work(index) }) }
            start.countDown()
            return futures.map { it.get(60, TimeUnit.SECONDS) }
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun `복습 시도는 review_attempt 에 보인 바꾼 질문과 함께 남고 방문자를 지우면 함께 사라진다`() {
        val cookie = bed.knownVisitor()
        bed.dueToday(cookie, STAGED_TOPIC, 1)
        bed.dueToday(cookie, PLAIN_TOPIC, 1)
        val stagedId = UUID.randomUUID()
        val plainId = UUID.randomUUID()
        assertEquals(200, bed.answerItem(reviewItem(bed.todayData(cookie), STAGED_TOPIC, "Q1"), cookie, attemptId = stagedId).status)
        assertEquals(200, bed.answerItem(reviewItem(bed.todayData(cookie), PLAIN_TOPIC, "Q1"), cookie, attemptId = plainId).status)
        assertEquals(0, jdbc.queryForObject("SELECT variant FROM review_attempt WHERE attempt_id = ?", Int::class.java, stagedId))
        assertNull(jdbc.queryForObject("SELECT variant FROM review_attempt WHERE attempt_id = ?", Int::class.javaObjectType, plainId), "원래 질문은 null")
        assertEquals("review", jdbc.queryForObject("SELECT round FROM study_attempt WHERE attempt_id = ?", String::class.java, stagedId),
            "단계 주제의 복습 시도는 study_attempt 에 round='review'")
        assertEquals(1, count("SELECT count(*) FROM study_attempt WHERE attempt_id = ? AND ordinal = 1 AND hints_used = 0", stagedId))

        store.deleteVisitor(bed.visitorIdOf(cookie))
        assertEquals(0, count("SELECT count(*) FROM review_attempt"), "방문자를 지웠는데 review_attempt 가 남았다")
    }

    @Test
    fun `옛 규칙의 익힘 기록은 고치지 않고 7일 단계를 맞힌 날부터 21일 뒤 오늘의 복습으로 나온다`() {
        val cookie = bed.knownVisitor()
        bed.seedCorrectOn(cookie, PLAIN_TOPIC, 1, listOf(november(1), november(2), november(5), november(12)))   // 옛 익힘 · 새 21일 단계(12-03)
        bed.seedCorrectOn(cookie, PLAIN_TOPIC, 2, listOf(november(9), november(10), november(13), november(20)))  // 21일 단계 · 12-11(아직)
        val rowsBefore = jdbc.queryForList("SELECT a.attempt_id, g.grade, g.graded_at FROM quiz_attempt a LEFT JOIN quiz_grade g USING (attempt_id) ORDER BY 1")

        val data = bed.todayData(cookie)

        assertEquals(listOf("Q1"), reviewItems(data).map { it["question"] })
        assertEquals("TWENTY_ONE_DAYS", reviewItem(data, PLAIN_TOPIC, "Q1")["stage"])
        assertEquals("2026-12-03", reviewItem(data, PLAIN_TOPIC, "Q1")["next_review_on"])
        @Suppress("UNCHECKED_CAST")
        val wiki = bed.data(bed.perform(MockMvcRequestBuilders.get("/api/quiz/review").cookie(cookie)))["items"] as List<Map<String, Any?>>
        assertEquals(listOf(1 to "TWENTY_ONE_DAYS"), wiki.map { (it["number"] as Number).toInt() to it["stage"] })
        assertEquals(rowsBefore, jdbc.queryForList("SELECT a.attempt_id, g.grade, g.graded_at FROM quiz_attempt a LEFT JOIN quiz_grade g USING (attempt_id) ORDER BY 1"),
            "계산이 기록을 고쳤다")
    }

    @Test
    fun `채점하지 않은 복습 시도는 질문 상태와 위키의 복습에서 빠지고 채점하면 보인다`() {
        val cookie = bed.knownVisitor()
        bed.dueToday(cookie, STAGED_TOPIC, 1)
        bed.dueToday(cookie, PLAIN_TOPIC, 1)
        val before = listOf(bed.wikiStatus(cookie, STAGED_TOPIC, 1), bed.wikiStatus(cookie, PLAIN_TOPIC, 1))
        val stagedId = UUID.randomUUID()
        bed.answerItem(reviewItem(bed.todayData(cookie), STAGED_TOPIC, "Q1"), cookie, attemptId = stagedId)
        bed.answerItem(reviewItem(bed.todayData(cookie), PLAIN_TOPIC, "Q1"), cookie)
        assertEquals(before, listOf(bed.wikiStatus(cookie, STAGED_TOPIC, 1), bed.wikiStatus(cookie, PLAIN_TOPIC, 1)),
            "채점하지 않은 복습 시도가 질문의 일정을 바꿨다")

        assertEquals(200, bed.reviewConfirm(stagedId, listOf(true, true, true), cookie).status)
        assertEquals("THREE_DAYS", bed.wikiStatus(cookie, STAGED_TOPIC, 1)?.get("stage"), "채점한 복습 시도가 보이지 않는다")
    }

    @Test
    fun `같은 질문에 여러 탭이 동시에 답해도 복습 시도는 하나이고 나머지는 409 pending_attempt 다`() {
        val cookie = bed.knownVisitor()
        bed.dueToday(cookie, PLAIN_TOPIC, 1)
        val item = reviewItem(bed.todayData(cookie), PLAIN_TOPIC, "Q1")
        val responses: List<MockHttpServletResponse> = concurrently(6) { bed.answerItem(item, cookie) }
        val statuses = responses.map { it.status }
        assertEquals(1, statuses.count { it == 200 }, "동시 답의 응답: $statuses")
        assertTrue(responses.filter { it.status != 200 }.all { it.status == 409 && bed.errorCode(it) == "pending_attempt" },
            "동시 답의 거절: ${responses.map { it.status to bed.text(it).take(120) }}")
        assertEquals(1, count("SELECT count(*) FROM review_attempt"))
    }

    @Test
    fun `상한의 마지막 자리에 여러 탭이 동시에 와도 오늘 시작한 문제는 20 을 넘지 않는다`() {
        val cookie = bed.knownVisitor()
        (1..22).forEach { bed.dueToday(cookie, PLAIN_TOPIC, it) }
        (1..19).forEach { number -> bed.finishReview(cookie, PLAIN_TOPIC, "Q$number") }
        val today = bed.todayData(cookie)
        val open = reviewItems(today).filter { it["state"] == "ANSWER" }
        assertEquals(listOf("Q20"), open.map { it["question"] }, "준비: 남은 자리가 하나가 아니다")
        // 목록에 든 마지막 자리와 그 뒤의 질문(오래된 목록을 든 탭) — 여러 탭이 함께
        val stale = mapOf("topic" to PLAIN_TOPIC, "question" to "Q21", "question_hash" to ReviewFixture.hashOf(PLAIN_TOPIC, 21), "variant" to null)
        val responses = concurrently(8) { index -> bed.answerItem(if (index % 2 == 0) open.single() else stale, cookie) }
        assertEquals(1, responses.count { it.status == 200 }, "동시 답의 응답: ${responses.map { it.status to bed.text(it).take(120) }}")
        assertTrue(responses.all { it.status == 200 || it.status == 409 }, "동시 답의 응답: ${responses.map { it.status }}")
        assertEquals(20, count("SELECT count(DISTINCT a.question_number) FROM review_attempt r JOIN quiz_attempt a USING (attempt_id)"),
            "오늘 시작한 문제가 상한을 넘었다")
    }

    // ── ASSISTED 는 learn 만(고침 1 의 7) ──────────────────────

    @Test
    fun `학습 흐름에서 힌트를 쓰고 맞힌 질문은 1일 단계이고 다음 날 복습에서 도움 없이 맞히면 3일 단계로 오른다`() {
        StudyTestBed(records = store, start = december(7)).use { dayBefore ->
            dayBefore.installReview()
            val cookie = dayBefore.visitorAtAlphaQuiz()
            assertEquals(200, dayBefore.hint("Q1", RetrieveFixture.draft(1), cookie).status, "준비: 힌트")
            val learnId = UUID.randomUUID()
            assertEquals(200, dayBefore.answer("Q1", cookie, attemptId = learnId).status, "준비: 학습 답")
            assertEquals(200, dayBefore.confirm(learnId, List(RetrieveFixture.ELEMENT_COUNTS.getValue(1)) { true }, cookie).status, "준비: 확정")
            assertEquals(1, count("SELECT count(*) FROM study_attempt WHERE attempt_id = ? AND round = 'learn' AND hints_used > 0", learnId), "준비: 힌트를 쓴 학습 시도")
            assertEquals("ONE_DAY", dayBefore.wikiStatus(cookie, RetrieveFixture.TOPIC, 1)?.get("stage"), "학습 흐름의 힌트 맞음은 도움 받은 맞음 — 1일 단계")
            assertEquals("2026-12-08", dayBefore.wikiStatus(cookie, RetrieveFixture.TOPIC, 1)?.get("next_review_on"))

            dayBefore.clock.advance(Duration.ofDays(1))                     // 12-08 — 1일 단계의 복습일
            dayBefore.finishReview(cookie, RetrieveFixture.TOPIC, "Q1")
            assertEquals("THREE_DAYS", dayBefore.wikiStatus(cookie, RetrieveFixture.TOPIC, 1)?.get("stage"),
                "복습에서 도움 없이 맞혔는데 학습 흐름의 힌트 때문에 도움 받은 맞음으로 셌다")
        }
    }

    @Test
    fun `학습 흐름에서 RETRY 인 질문을 다음 날 복습에서 도움 없이 맞히면 3일 단계로 오른다`() {
        StudyTestBed(records = store, start = december(7)).use { dayBefore ->
            dayBefore.installReview()
            val cookie = dayBefore.visitorAtAlphaQuiz()
            val learnId = UUID.randomUUID()
            assertEquals(200, dayBefore.answer("Q1", cookie, attemptId = learnId).status, "준비: 학습 답")
            assertEquals(200, dayBefore.confirm(learnId, List(RetrieveFixture.ELEMENT_COUNTS.getValue(1)) { false }, cookie).status, "준비: 확정(틀림 → RETRY)")
            assertEquals(1, count("SELECT count(*) FROM study_attempt WHERE attempt_id = ? AND round = 'learn' AND ordinal = 1", learnId), "준비: 첫 학습 시도")

            dayBefore.clock.advance(Duration.ofDays(1))
            dayBefore.finishReview(cookie, RetrieveFixture.TOPIC, "Q1")
            assertEquals("THREE_DAYS", dayBefore.wikiStatus(cookie, RetrieveFixture.TOPIC, 1)?.get("stage"))
        }
    }

    @Test
    fun `도움을 받았는가는 round learn 의 학습 시도만 보고 review 의 줄에 힌트 표시가 있어도 도움 받은 맞음이 아니다`() {
        // 지금의 쓰기 길은 복습 시도를 ordinal 1 · hints_used 0 으로 넣어 HTTP 로는 이 규칙이 드러나지 않는다 —
        // 읽기 규칙(ASSISTED)이 round 를 보는지를 표의 줄로 직접 고정한다
        val cookie = bed.knownVisitor()
        bed.dueToday(cookie, STAGED_TOPIC, 1)
        val reviewId = UUID.randomUUID()
        assertEquals(200, bed.answerItem(reviewItem(bed.todayData(cookie), STAGED_TOPIC, "Q1"), cookie, attemptId = reviewId).status)
        assertEquals(200, bed.reviewConfirm(reviewId, listOf(true, true, true), cookie).status)
        assertEquals("THREE_DAYS", bed.wikiStatus(cookie, STAGED_TOPIC, 1)?.get("stage"), "준비: 복습의 맞음")

        assertEquals(1, jdbc.update("UPDATE study_attempt SET hints_used = 2, ordinal = 2 WHERE attempt_id = ? AND round = 'review'", reviewId),
            "준비: round review 의 학습 시도 줄")
        assertEquals("THREE_DAYS", bed.wikiStatus(cookie, STAGED_TOPIC, 1)?.get("stage"), "review 의 줄을 도움 받은 시도로 셌다")
        assertEquals("2026-12-11", bed.wikiStatus(cookie, STAGED_TOPIC, 1)?.get("next_review_on"))
    }
}
