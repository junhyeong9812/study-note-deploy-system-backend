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
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import xyz.junproject.backend.progress.domain.Grade
import xyz.junproject.backend.progress.infra.ProgressStore
import xyz.junproject.backend.quiz.api.QuizController
import xyz.junproject.backend.quiz.usecase.QuizService
import xyz.junproject.backend.shared.api.GlobalErrorHandler
import xyz.junproject.backend.study.NewQuestionFixture
import xyz.junproject.backend.study.NewQuestionFixture.ALPHA
import xyz.junproject.backend.study.NewQuestionFixture.MIXED_TOPIC
import xyz.junproject.backend.study.ReviewFixture.december
import xyz.junproject.backend.study.RetrieveFixture
import xyz.junproject.backend.study.StudyTestBed
import xyz.junproject.backend.study.answer
import xyz.junproject.backend.study.hasReviewItem
import xyz.junproject.backend.study.hint
import xyz.junproject.backend.study.installNewQuestions
import xyz.junproject.backend.study.seedAttempt
import xyz.junproject.backend.study.todayData
import java.time.Duration
import java.util.UUID

/**
 * 실제 PostgreSQL — 새 질문 `N<k>`(명세 "조각 5 의 계약 — 새 질문 N 을 받는다" 1 · 4 와 "고침 1"의 1 · 2).
 * - 저장: 스키마를 바꾸지 않고 `quiz_attempt.question_number` · `study_hint.question_number` 에 `-k`.
 * - 위키의 오늘 복습할 것(`/api/quiz/review`)이 읽는 시도의 창: 음수 번호의 줄은 **SQL 의 LIMIT 앞에서** 빠진다(새 질문의 줄이 기존 질문의 줄을 밀어내지 않는다) —
 *   오늘의 복습(`/api/review/today`)은 같은 줄을 그대로 읽는다.
 * 실제 [ProgressStore] 위의 [StudyTestBed](HTTP). 창은 위키 퀴즈를 3줄로 줄여 만든다.
 */
@Tag("engine")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class NewQuestionEngineTest {
    private val schema = "new_question_engine"
    private val administration = EngineSupport.administration()
    private val administrationJdbc = JdbcTemplate(administration)
    private val pool = HikariDataSource(HikariConfig().apply {
        jdbcUrl = "${EngineSupport.databaseUrl}?currentSchema=${this@NewQuestionEngineTest.schema}"
        username = EngineSupport.databaseUser; password = EngineSupport.databasePassword
        maximumPoolSize = 4
        connectionInitSql = "SET TIME ZONE 'Pacific/Honolulu'"
    })
    private val jdbc = JdbcTemplate(pool)
    private val store = ProgressStore(jdbc)
    private lateinit var bed: StudyTestBed

    @BeforeEach
    fun reset() {
        EngineSupport.recreateSchema(administrationJdbc, schema)
        store.createSchema()
        bed = StudyTestBed(records = store).also { it.installNewQuestions() }
    }

    @AfterEach
    fun closeBed() = bed.close()

    @AfterAll
    fun close() {
        administrationJdbc.execute("DROP SCHEMA IF EXISTS $schema CASCADE")
        pool.close()
        administration.close()
    }

    @Test
    fun `새 질문의 시도와 힌트는 기존 표에 음수 번호로 들어간다`() {
        val cookie = bed.knownVisitor()
        bed.predictAndContrast(ALPHA.order, cookie, MIXED_TOPIC)
        assertEquals(200, bed.hint("N3", RetrieveFixture.draft(1), cookie, topic = MIXED_TOPIC).status, "준비: N3 의 힌트")
        val attemptId = UUID.randomUUID()
        val answered = bed.answer("N3", cookie, attemptId = attemptId, topic = MIXED_TOPIC)
        assertEquals(200, answered.status, bed.text(answered))
        assertEquals(-3, jdbc.queryForObject("SELECT question_number FROM quiz_attempt WHERE attempt_id = ?", Int::class.java, attemptId))
        assertEquals(NewQuestionFixture.newHashOf("N3"),
            jdbc.queryForObject("SELECT question_hash FROM quiz_attempt WHERE attempt_id = ?", String::class.java, attemptId))
        assertEquals(listOf(-3), jdbc.queryForList("SELECT question_number FROM study_hint", Int::class.java))
    }

    @Test
    fun `위키의 오늘 복습할 것이 읽는 창에서 새 질문의 줄은 LIMIT 앞에서 빠지고 오늘의 복습은 그 줄을 읽는다`() {
        val narrow = QuizService(bed.notes, bed.progress, bed.chatHistory, bed.clock, bed.logs.requestLog, reviewAttemptLimit = 3,
            newVisitorLimit = bed.newVisitorLimit)
        val mockMvc = MockMvcBuilders.standaloneSetup(QuizController(narrow, bed.logs.requestLog))
            .setControllerAdvice(GlobalErrorHandler(bed.logs.requestLog)).build()
        val cookie = bed.knownVisitor()
        val start = december(7)
        (1..3).forEach { n -> bed.seedAttempt(cookie, MIXED_TOPIC, n, start.plus(Duration.ofMinutes(n.toLong())), Grade.CORRECT) }
        (1..2).forEach { k ->
            bed.seedAttempt(cookie, MIXED_TOPIC, -k, start.plus(Duration.ofMinutes(10L + k)), Grade.CORRECT,
                questionHash = NewQuestionFixture.newHashOf("N$k"))
        }
        val response = mockMvc.perform(MockMvcRequestBuilders.get("/api/quiz/review").cookie(cookie)).andReturn().response
        val data = bed.data(response)
        assertEquals(false, data["truncated"], "새 질문의 줄이 창을 넘겨 잘렸다: ${bed.text(response)}")
        assertEquals(0, (data["missing_questions"] as Number).toInt(), "새 질문의 줄을 없는 질문으로 셌다")
        @Suppress("UNCHECKED_CAST")
        val numbers = (data["items"] as List<Map<String, Any?>>).map { (it["number"] as Number).toInt() }
        assertEquals(listOf(1, 2, 3), numbers.sorted(), "새 질문의 줄이 기존 질문의 줄을 창 밖으로 밀어냈다")

        val today = bed.todayData(cookie)
        assertTrue(hasReviewItem(today, MIXED_TOPIC, "N1") && hasReviewItem(today, MIXED_TOPIC, "N2"), "오늘의 복습이 새 질문의 줄을 읽지 않았다: $today")
    }
}
