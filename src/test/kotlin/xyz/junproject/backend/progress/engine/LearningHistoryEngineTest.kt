package xyz.junproject.backend.progress.engine

import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.jdbc.core.JdbcTemplate
import xyz.junproject.backend.progress.domain.Grade
import xyz.junproject.backend.progress.infra.ProgressStore
import xyz.junproject.backend.progress.usecase.AnswerSubmission
import xyz.junproject.backend.progress.usecase.TopicDayAttempts
import java.sql.Timestamp
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/**
 * 실제 PostgreSQL — 진행의 히스토리(⑩ S4 조각 1b · T2b)가 읽는 두 조회.
 * 날짜별 수: 낸 시도를 (한국 날짜, 주제)로 접는다 — 날짜는 DB 세션의 시간대와 상관없이 Asia/Seoul(UTC 15:00 에 날이 바뀐다), 낸 날에 센다,
 * 기간은 [from, until) 의 낸 시각. 접은 시도의 "마지막 채점된 시도의 낸 시각": 마지막 채점을 고른 줄의 낸 시각 — 뒤의 채점 전 시도는 옮기지 않는다.
 * 저장소가 쓰는 연결의 세션 시간대를 일부러 한국과 먼 곳(Pacific/Honolulu)으로 둔다.
 */
@Tag("engine")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class LearningHistoryEngineTest {
    private val schema = "learning_history_engine"
    private val administration = EngineSupport.administration()
    private val administrationJdbc = JdbcTemplate(administration)
    /** 연결 하나뿐인 풀 — 저장소의 모든 조회가 [reset] 에서 시간대를 바꾼 그 연결을 쓴다 */
    private val pool = EngineSupport.schemaPool(schema, size = 1)
    private val jdbc = JdbcTemplate(pool)
    private val store = ProgressStore(jdbc)
    private val now = Instant.parse("2026-12-06T03:00:00Z")
    private val today = LocalDate.of(2026, 12, 6)
    private val hash = "b".repeat(64)
    /** 넓은 기간 — 기간을 보지 않는 사례가 쓴다 */
    private val from = Instant.parse("2026-01-01T00:00:00Z")
    private val until = Instant.parse("2027-01-01T00:00:00Z")

    @BeforeEach
    fun reset() {
        EngineSupport.recreateSchema(administrationJdbc, schema)
        store.createSchema()
        jdbc.execute("SET TIME ZONE 'Pacific/Honolulu'")
    }

    @AfterAll
    fun close() {
        administrationJdbc.execute("DROP SCHEMA IF EXISTS $schema CASCADE")
        pool.close()
        administration.close()
    }

    private fun record(visitorId: Long, topic: String, number: Int, submittedAt: Instant, grade: Grade? = null,
                       attemptId: UUID = UUID.randomUUID(), gradedAt: Instant = submittedAt.plusSeconds(60)): UUID {
        store.recordAttempt(visitorId, AnswerSubmission(attemptId, topic, number, "답", "a".repeat(40), hash), submittedAt)!!
        if (grade != null) store.recordGrade(visitorId, attemptId, grade, gradedAt)
        return attemptId
    }

    private fun tableCounts(): List<Int> = listOf("study_visitor", "quiz_attempt", "quiz_grade").map { table ->
        jdbc.queryForObject("SELECT count(*) FROM $table", Int::class.java)!!
    }

    @Test
    fun `세션의 시간대가 달라도 하루는 한국 날짜다 - UTC 14시 59분 59초와 15시는 다른 날이다`() {
        assertEquals("Pacific/Honolulu", jdbc.queryForObject("SHOW TIME ZONE", String::class.java), "준비 확인 — 세션 시간대")
        val visitor = store.createVisitor("h1", today, now)
        record(visitor.id, "cs/os/process", 1, Instant.parse("2026-12-04T14:59:59Z"), Grade.WRONG)      // 한국 12-04 23:59:59
        record(visitor.id, "cs/os/process", 1, Instant.parse("2026-12-04T15:00:00Z"), Grade.CORRECT)    // 한국 12-05 00:00:00

        assertEquals(
            listOf(
                TopicDayAttempts(LocalDate.of(2026, 12, 5), "cs/os/process", 1, 1),
                TopicDayAttempts(LocalDate.of(2026, 12, 4), "cs/os/process", 1, 0),
            ),
            store.topicDayAttemptsOf(visitor.id, from, until),
        )
    }

    @Test
    fun `채점 전 시도는 answered 에만 들고 correct 는 채점이 맞음인 것만이며 낸 날에 센다`() {
        val visitor = store.createVisitor("h1", today, now)
        val yesterday = Instant.parse("2026-12-05T13:00:00Z")                                            // 한국 12-05 22:00
        record(visitor.id, "cs/os/process", 1, yesterday, Grade.CORRECT, gradedAt = now)                 // 채점은 오늘 — 낸 날(12-05)에 센다
        record(visitor.id, "cs/os/process", 2, yesterday.plusSeconds(1))                                 // 채점 전
        record(visitor.id, "cs/os/process", 3, yesterday.plusSeconds(2), Grade.PARTIAL)
        record(visitor.id, "cs/os/process", 4, yesterday.plusSeconds(3), Grade.WRONG)

        assertEquals(listOf(TopicDayAttempts(LocalDate.of(2026, 12, 5), "cs/os/process", 4, 1)), store.topicDayAttemptsOf(visitor.id, from, until))
    }

    @Test
    fun `날짜는 최근 먼저이고 같은 날은 주제의 차례이며 다른 방문자의 시도는 섞이지 않는다`() {
        val visitor = store.createVisitor("h1", today, now)
        val other = store.createVisitor("h2", today, now)
        record(visitor.id, "cs/os/thread", 1, now)
        record(visitor.id, "cs/os/process", 1, now.plusSeconds(1), Grade.CORRECT)
        record(visitor.id, "playground/java/hello", 1, now.minusSeconds(86_400))
        record(other.id, "cs/os/process", 1, now, Grade.CORRECT)
        record(other.id, "cs/network/tcp", 1, now.minusSeconds(3 * 86_400), Grade.CORRECT)

        assertEquals(
            listOf(
                TopicDayAttempts(today, "cs/os/process", 1, 1),
                TopicDayAttempts(today, "cs/os/thread", 1, 0),
                TopicDayAttempts(today.minusDays(1), "playground/java/hello", 1, 0),
            ),
            store.topicDayAttemptsOf(visitor.id, from, until),
        )
        assertEquals(2, store.topicDayAttemptsOf(other.id, from, until).size)
    }

    @Test
    fun `기간은 낸 시각의 from 을 넣고 until 은 넣지 않는다`() {
        val visitor = store.createVisitor("h1", today, now)
        val start = Instant.parse("2026-12-03T15:00:00Z")                                                 // 한국 12-04 00:00
        val end = Instant.parse("2026-12-06T15:00:00Z")                                                   // 한국 12-07 00:00
        record(visitor.id, "cs/os/process", 1, start.minusMillis(1))
        record(visitor.id, "cs/os/process", 1, start)
        record(visitor.id, "cs/os/process", 1, end.minusMillis(1))
        record(visitor.id, "cs/os/process", 1, end)

        assertEquals(
            listOf(TopicDayAttempts(today, "cs/os/process", 1, 0), TopicDayAttempts(LocalDate.of(2026, 12, 4), "cs/os/process", 1, 0)),
            store.topicDayAttemptsOf(visitor.id, start, end),
        )
    }

    @Test
    fun `같은 낸 시각의 두 시도는 둘 다 세고 마지막 채점된 시도의 낸 시각은 그 시각이다`() {
        val visitor = store.createVisitor("h1", today, now)
        record(visitor.id, "cs/os/process", 1, now, Grade.CORRECT, attemptId = UUID.fromString("f0000000-0000-0000-0000-000000000001"))
        record(visitor.id, "cs/os/process", 1, now, Grade.WRONG, attemptId = UUID.fromString("00000000-0000-0000-0000-000000000001"))

        assertEquals(listOf(TopicDayAttempts(today, "cs/os/process", 2, 1)), store.topicDayAttemptsOf(visitor.id, from, until))
        val graded = store.gradedQuestionAttemptsOf(visitor.id, 100).single()
        assertEquals(Grade.CORRECT, graded.question.lastGrade, "시도 번호의 글자 차례로 가른다(접은 줄의 규칙 그대로)")
        assertEquals(now, graded.lastGradedSubmittedAt)
    }

    @Test
    fun `마지막 채점된 시도의 낸 시각은 뒤의 채점 전 시도로 옮기지 않고 채점한 시각이 아니라 낸 시각이다`() {
        val visitor = store.createVisitor("h1", today, now)
        val first = now.minusSeconds(300)
        val second = now.minusSeconds(200)
        record(visitor.id, "cs/os/process", 1, first, Grade.WRONG, gradedAt = now.plusSeconds(500))        // 먼저 냈고 가장 나중에 채점
        record(visitor.id, "cs/os/process", 1, second, Grade.CORRECT, gradedAt = now.minusSeconds(150))
        record(visitor.id, "cs/os/process", 1, now.minusSeconds(100))                                    // 채점 전 — 옮기지 않는다
        record(visitor.id, "cs/os/process", 2, now.minusSeconds(50))                                     // 채점 전뿐 — null

        val rows = store.gradedQuestionAttemptsOf(visitor.id, 100).associateBy { it.question.questionNumber }
        assertEquals(Grade.CORRECT, rows.getValue(1).question.lastGrade)
        assertEquals(second, rows.getValue(1).lastGradedSubmittedAt)
        assertEquals(now.minusSeconds(100), rows.getValue(1).question.lastSubmittedAt, "마지막으로 낸 시각은 채점 전 시도까지 본다(그대로)")
        assertNull(rows.getValue(2).lastGradedSubmittedAt)
        assertEquals(store.questionAttemptsOf(visitor.id, 100), store.gradedQuestionAttemptsOf(visitor.id, 100).map { it.question },
            "두 읽기는 같은 줄 · 같은 차례다")
    }

    @Test
    fun `두 조회는 줄을 만들거나 바꾸지 않는다`() {
        val visitor = store.createVisitor("h1", today, now)
        record(visitor.id, "cs/os/process", 1, now, Grade.CORRECT)
        record(visitor.id, "cs/os/process", 2, now)
        val before = tableCounts()
        val lastVisit = jdbc.queryForObject("SELECT last_visit_on FROM study_visitor WHERE id = ?", LocalDate::class.java, visitor.id)

        store.topicDayAttemptsOf(visitor.id, from, until)
        store.gradedQuestionAttemptsOf(visitor.id, 100)

        assertEquals(before, tableCounts())
        assertEquals(lastVisit, jdbc.queryForObject("SELECT last_visit_on FROM study_visitor WHERE id = ?", LocalDate::class.java, visitor.id))
    }

    @Test
    fun `계획 보기 - 다른 방문자의 시도 3만 줄 사이에서 날짜별 수는 기간 안의 시도를 모두 센다`() {
        val visitor = store.createVisitor("h1", today, now)
        val others = (1..100).map { store.createVisitor("h-other-$it", today, now).id }
        val insert = "INSERT INTO quiz_attempt (attempt_id, visitor_id, topic_path, question_number, answer, content_sha, question_hash, submitted_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?)"
        jdbc.batchUpdate(insert, (0 until 30_000).map { index ->
            arrayOf<Any>(UUID.randomUUID(), others[index % 100], "cs/topic-${index % 30}", index % 300, "답", "a".repeat(40), hash, Timestamp.from(now.minusSeconds(index * 600L)))
        })
        jdbc.batchUpdate(insert, (0 until 2_000).map { index ->
            arrayOf<Any>(UUID.randomUUID(), visitor.id, "cs/topic-${index % 30}", index % 300, "답", "a".repeat(40), hash, Timestamp.from(now.minusSeconds(index * 3_600L)))
        })
        jdbc.execute("ANALYZE quiz_attempt")
        jdbc.execute("ANALYZE quiz_grade")
        val start = Instant.parse("2026-09-13T15:00:00Z")                                                 // 84일 앞의 한국 0시
        val end = Instant.parse("2026-12-06T15:00:00Z")
        val rows = store.topicDayAttemptsOf(visitor.id, start, end)
        assertEquals(2_000, rows.sumOf { it.answered }, "2,000시간 앞까지 — 84일(2,016시간) 안")

        // 보고용으로 찍는다(단언하지 않는다 — 계획은 통계에 따라 바뀐다). 시도가 적은 방문자와 많은 방문자
        val small = store.createVisitor("h-small", today, now)
        (1..3).forEach { number -> record(small.id, "cs/os/process", number, now, Grade.CORRECT) }
        jdbc.execute("ANALYZE quiz_attempt")
        listOf("small" to small.id, "large" to visitor.id).forEach { (label, visitorId) ->
            val dayPlan = jdbc.queryForList("EXPLAIN ${HistoryQuery.TOPIC_DAY_ATTEMPTS}", String::class.java, visitorId, Timestamp.from(start), Timestamp.from(end))
            println("EXPLAIN topic day attempts ($label):\n" + dayPlan.joinToString("\n"))
            val gradedPlan = jdbc.queryForList("EXPLAIN ${HistoryQuery.QUESTION_ATTEMPTS}", String::class.java, visitorId, 50_001)
            println("EXPLAIN graded question attempts ($label):\n" + gradedPlan.joinToString("\n"))
        }
        assertEquals(1, store.topicDayAttemptsOf(small.id, start, end).size)
    }
}

/** 두 SQL 을 EXPLAIN 에 그대로 넣으려고 — 저장소의 상수와 같은 글이다(바꾸면 함께 바꾼다) */
private object HistoryQuery {
    val TOPIC_DAY_ATTEMPTS = """
        SELECT (a.submitted_at AT TIME ZONE 'Asia/Seoul')::date AS day, a.topic_path,
               count(*) AS answered, count(*) FILTER (WHERE g.grade = 'CORRECT') AS correct
        FROM quiz_attempt a LEFT JOIN quiz_grade g ON g.attempt_id = a.attempt_id
        WHERE a.visitor_id = ? AND a.submitted_at >= ? AND a.submitted_at < ?
        GROUP BY day, a.topic_path
        ORDER BY day DESC, a.topic_path""".trimIndent()

    val QUESTION_ATTEMPTS = """
        SELECT a.topic_path, a.question_number, a.question_hash, count(*) AS attempts, max(a.submitted_at) AS last_submitted_at,
               (array_agg(g.grade ORDER BY a.submitted_at DESC, a.attempt_id DESC) FILTER (WHERE g.grade IS NOT NULL))[1] AS last_grade,
               max(a.submitted_at) FILTER (WHERE g.grade IS NOT NULL) AS last_graded_submitted_at
        FROM quiz_attempt a LEFT JOIN quiz_grade g ON g.attempt_id = a.attempt_id
        WHERE a.visitor_id = ?
        GROUP BY a.topic_path, a.question_number, a.question_hash
        ORDER BY a.topic_path, a.question_number, a.question_hash
        LIMIT ?""".trimIndent()
}
