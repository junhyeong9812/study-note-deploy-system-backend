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
import xyz.junproject.backend.progress.usecase.QuestionAttempts
import xyz.junproject.backend.progress.usecase.QuestionAttemptsFoldShapes
import java.sql.Timestamp
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/**
 * 실제 PostgreSQL — 학습 경로가 읽는 "질문 하나로 접은 시도"(⑩ S4 조각 1 · T1).
 * 접은 줄의 마지막 채점은 낸 시각(같으면 시도 번호)의 차례로 가장 나중의 채점된 시도이고, 복습 계산이 같은 시도를 밟는 차례와 같다.
 * 줄 수는 시도의 수가 아니라 푼 질문의 수다 — 6,000줄을 넘는 시도에서도 잘리지 않는다.
 */
@Tag("engine")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class QuestionAttemptsEngineTest {
    private val schema = "question_attempts_engine"
    private val administration = EngineSupport.administration()
    private val administrationJdbc = JdbcTemplate(administration)
    private val pool = EngineSupport.schemaPool(schema)
    private val jdbc = JdbcTemplate(pool)
    private val store = ProgressStore(jdbc)
    private val now = Instant.parse("2026-11-25T01:00:00Z")
    private val today = LocalDate.of(2026, 11, 25)
    private val hash = "b".repeat(64)
    private val oldHash = "c".repeat(64)

    @BeforeEach
    fun reset() {
        EngineSupport.recreateSchema(administrationJdbc, schema)
        store.createSchema()
    }

    @AfterAll
    fun close() {
        administrationJdbc.execute("DROP SCHEMA IF EXISTS $schema CASCADE")
        pool.close()
        administration.close()
    }

    private fun record(visitorId: Long, topic: String, number: Int, submittedAt: Instant, grade: Grade? = null,
                       questionHash: String = hash, attemptId: UUID = UUID.randomUUID(), gradedAt: Instant = submittedAt.plusSeconds(60)): UUID {
        store.recordAttempt(visitorId, AnswerSubmission(attemptId, topic, number, "답", "a".repeat(40), questionHash), submittedAt)!!
        if (grade != null) store.recordGrade(visitorId, attemptId, grade, gradedAt)
        return attemptId
    }

    private fun folded(visitorId: Long) = store.questionAttemptsOf(visitorId, 100_000).associateBy { Triple(it.topicPath, it.questionNumber, it.questionHash) }

    @Test
    fun `같은 질문의 시도 여럿은 한 줄로 접히고 마지막 채점은 가장 나중에 낸 채점된 시도의 것이다`() {
        val visitor = store.createVisitor("h1", today, now)
        val other = store.createVisitor("h2", today, now)
        // 질문 1: 맞음 → 틀림 → 채점 전
        record(visitor.id, "cs/os/process", 1, now.minusSeconds(300), Grade.CORRECT)
        record(visitor.id, "cs/os/process", 1, now.minusSeconds(200), Grade.WRONG)
        record(visitor.id, "cs/os/process", 1, now.minusSeconds(100))
        // 질문 2: 틀림 → 맞음 → 채점 전(맞음이 남는다)
        record(visitor.id, "cs/os/process", 2, now.minusSeconds(300), Grade.WRONG)
        record(visitor.id, "cs/os/process", 2, now.minusSeconds(200), Grade.CORRECT)
        record(visitor.id, "cs/os/process", 2, now.minusSeconds(100))
        // 질문 3: 채점 전뿐
        record(visitor.id, "cs/os/process", 3, now.minusSeconds(50))
        // 질문 1 의 옛 해시 — 따로 접힌다
        record(visitor.id, "cs/os/process", 1, now.minusSeconds(10), Grade.CORRECT, questionHash = oldHash)
        // 다른 방문자의 맞음 — 섞이지 않는다
        record(other.id, "cs/os/process", 1, now, Grade.CORRECT)
        record(other.id, "cs/os/process", 3, now, Grade.CORRECT)

        val rows = folded(visitor.id)
        assertEquals(4, rows.size, rows.toString())
        assertEquals(QuestionAttempts("cs/os/process", 1, hash, 3, Grade.WRONG, now.minusSeconds(100)), rows[Triple("cs/os/process", 1, hash)])
        assertEquals(QuestionAttempts("cs/os/process", 2, hash, 3, Grade.CORRECT, now.minusSeconds(100)), rows[Triple("cs/os/process", 2, hash)])
        assertEquals(QuestionAttempts("cs/os/process", 3, hash, 1, null, now.minusSeconds(50)), rows[Triple("cs/os/process", 3, hash)])
        assertEquals(QuestionAttempts("cs/os/process", 1, oldHash, 1, Grade.CORRECT, now.minusSeconds(10)), rows[Triple("cs/os/process", 1, oldHash)])
        assertEquals(2, store.questionAttemptsOf(other.id, 100).size)
    }

    @Test
    fun `메모리 접기는 여러 꼴의 시도에서 실제 SQL 의 접기와 같은 줄을 낸다 — 한 벌에서의 끝냄 판정이 접은 기록의 판정과 같다`() {
        // 고장 내기: GradedQuestionAttempts.foldOf 의 같은 시각 차례를 바꾸면(오름차순 · UUID.compareTo) 같은 시각의 꼴에서 빨강
        QuestionAttemptsFoldShapes.shapes.forEachIndexed { index, shape ->
            val visitor = store.createVisitor("fold-$index", today, now)
            shape.seed(store, visitor.id, now)
            assertEquals(QuestionAttemptsFoldShapes.storeFold(store, visitor.id, shape.topic),
                QuestionAttemptsFoldShapes.memoryFold(store, visitor.id, shape.topic), "꼴: ${shape.name}")
            if (shape.topic == QuestionAttemptsFoldShapes.FIRST_TIE_TOPIC) {
                assertEquals(listOf(Grade.CORRECT, Grade.WRONG), store.attemptsOfTopic(visitor.id, shape.topic).map { it.grade },
                    "같은 낸 시각이면 시도 번호의 차례로 읽는다 — 보고의 first_grade 가 이 차례를 쓴다")
            }
        }
    }

    @Test
    fun `앞선 시도를 나중에 채점해도 마지막 채점은 낸 시각으로 고른다`() {
        val visitor = store.createVisitor("h1", today, now)
        record(visitor.id, "cs/os/process", 1, now.minusSeconds(300), Grade.CORRECT, gradedAt = now)              // 먼저 냈고 나중에 채점
        record(visitor.id, "cs/os/process", 1, now.minusSeconds(200), Grade.WRONG, gradedAt = now.minusSeconds(150))
        assertEquals(Grade.WRONG, folded(visitor.id).values.single().lastGrade)
    }

    @Test
    fun `같은 시각의 두 시도는 시도 번호의 차례로 가르고 복습 계산과 같은 시도를 마지막으로 본다`() {
        val visitor = store.createVisitor("h1", today, now)
        val low = UUID.fromString("00000000-0000-0000-0000-000000000001")
        val high = UUID.fromString("f0000000-0000-0000-0000-000000000001")      // 부호 있는 long 으로는 low 보다 작다 — 글자 차례로 가른다
        record(visitor.id, "cs/os/process", 1, now, Grade.CORRECT, attemptId = high)
        record(visitor.id, "cs/os/process", 1, now, Grade.WRONG, attemptId = low)
        record(visitor.id, "cs/os/process", 2, now, Grade.WRONG, attemptId = UUID.fromString("00000000-0000-0000-0000-000000000002"))
        record(visitor.id, "cs/os/process", 2, now, Grade.CORRECT, attemptId = UUID.fromString("f0000000-0000-0000-0000-000000000002"))

        val rows = folded(visitor.id)
        assertEquals(Grade.CORRECT, rows.getValue(Triple("cs/os/process", 1, hash)).lastGrade)
        assertEquals(Grade.CORRECT, rows.getValue(Triple("cs/os/process", 2, hash)).lastGrade)
        // 복습 계산(ReviewSchedule.progressOf)은 주제 단위 읽기의 차례(낸 시각 · 시도 번호)로 밟는다 — 마지막에 밟은 시도의 등급이 접은 줄의 등급과 같다
        val topicAttempts = store.attemptsOfTopic(visitor.id, "cs/os/process")
        listOf(1, 2).forEach { number ->
            val lastStepped = topicAttempts.filter { it.questionNumber == number }.sortedBy { it.submittedAt }.last()
            assertEquals(lastStepped.grade, rows.getValue(Triple("cs/os/process", number, hash)).lastGrade, "질문 $number")
        }
    }

    @Test
    fun `6,000줄을 넘는 시도에서도 접힌 결과가 옳고 줄 수는 푼 질문의 수다`() {
        val visitor = store.createVisitor("h1", today, now)
        val other = store.createVisitor("h2", today, now)
        // 질문 300개 × 시도 21번 = 6,300줄 — 질문마다 맞음 20번 뒤에 마지막이 (번호가 3 의 배수면 틀림, 아니면 맞음)
        val attempts = mutableListOf<Array<Any>>()
        val grades = mutableListOf<Array<Any>>()
        (1..300).forEach { question ->
            (0 until 21).forEach { step ->
                val attemptId = UUID.randomUUID()
                val submittedAt = now.minusSeconds(100_000L - question * 30L - step)
                attempts += arrayOf(attemptId, visitor.id, "cs/topic-${question % 30}", question, "답", "a".repeat(40), hash, Timestamp.from(submittedAt))
                val grade = if (step == 20 && question % 3 == 0) Grade.WRONG else Grade.CORRECT
                grades += arrayOf(attemptId, grade.name, Timestamp.from(submittedAt.plusSeconds(1)))
            }
        }
        jdbc.batchUpdate("INSERT INTO quiz_attempt (attempt_id, visitor_id, topic_path, question_number, answer, content_sha, question_hash, submitted_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?)", attempts)
        jdbc.batchUpdate("INSERT INTO quiz_grade (attempt_id, grade, graded_at) VALUES (?, ?, ?)", grades)
        record(other.id, "cs/topic-1", 1, now, Grade.WRONG)
        assertEquals(6_300, store.countAttempts(visitor.id))

        val rows = store.questionAttemptsOf(visitor.id, 100_000)
        assertEquals(300, rows.size)
        rows.forEach { row ->
            assertEquals(21, row.attempts, row.toString())
            assertEquals(if (row.questionNumber % 3 == 0) Grade.WRONG else Grade.CORRECT, row.lastGrade, row.toString())
        }
        assertEquals(5, store.questionAttemptsOf(visitor.id, 5).size, "limit 줄까지")

        // 계획 보기 — 다른 방문자 100명의 시도 30,000줄 사이에서 시도가 적은 방문자와 많은 방문자(색인을 타는지 보고용, 단언하지 않는다)
        val small = store.createVisitor("h-small", today, now)
        (1..3).forEach { number -> record(small.id, "cs/os/process", number, now, Grade.CORRECT) }
        val others = (1..100).map { store.createVisitor("h-other-$it", today, now).id }
        jdbc.batchUpdate("INSERT INTO quiz_attempt (attempt_id, visitor_id, topic_path, question_number, answer, content_sha, question_hash, submitted_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
            (0 until 30_000).map { index -> arrayOf<Any>(UUID.randomUUID(), others[index % 100], "cs/topic-${index % 30}", index % 300, "답", "a".repeat(40), hash, Timestamp.from(now.minusSeconds(index.toLong()))) })
        jdbc.execute("ANALYZE quiz_attempt")
        jdbc.execute("ANALYZE quiz_grade")
        listOf("small" to small.id, "large" to visitor.id).forEach { (label, visitorId) ->
            val plan = jdbc.queryForList("EXPLAIN ${ProgressStoreQuery.QUESTION_ATTEMPTS}", String::class.java, visitorId, 50_001)
            println("EXPLAIN question attempts ($label):\n" + plan.joinToString("\n"))
        }
        assertEquals(3, store.questionAttemptsOf(small.id, 100).size)
    }
}

/** 접어 읽는 SQL 을 EXPLAIN 에 그대로 넣으려고 — 저장소의 상수와 같은 글이다(바꾸면 함께 바꾼다) */
private object ProgressStoreQuery {
    val QUESTION_ATTEMPTS = """
        SELECT a.topic_path, a.question_number, a.question_hash, count(*) AS attempts, max(a.submitted_at) AS last_submitted_at,
               (array_agg(g.grade ORDER BY a.submitted_at DESC, a.attempt_id DESC) FILTER (WHERE g.grade IS NOT NULL))[1] AS last_grade
        FROM quiz_attempt a LEFT JOIN quiz_grade g ON g.attempt_id = a.attempt_id
        WHERE a.visitor_id = ?
        GROUP BY a.topic_path, a.question_number, a.question_hash
        ORDER BY a.topic_path, a.question_number, a.question_hash
        LIMIT ?""".trimIndent()
}
