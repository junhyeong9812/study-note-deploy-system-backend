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
import xyz.junproject.backend.progress.usecase.OpinionSource
import xyz.junproject.backend.progress.usecase.QuizOpinion
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/**
 * 실제 PostgreSQL — 저장소의 의견 함수(⑩ S4 조각 3): 넣기는 처음 것이 남고 두 번째에 예외가 없다 · 시도 번호 목록의 한 번 조회는 그 번호의 의견만 준다.
 * 표의 꼴 · CASCADE 는 [QuizOpinionEngineTest](SQL 로 넣는다)가 본다.
 */
@Tag("engine")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class QuizOpinionStoreEngineTest {
    private val schema = "quiz_opinion_store_engine"
    private val administration = EngineSupport.administration()
    private val administrationJdbc = JdbcTemplate(administration)
    private val pool = EngineSupport.schemaPool(schema)
    private val store = ProgressStore(JdbcTemplate(pool))
    private val now = Instant.parse("2026-12-06T03:00:00Z")
    private val today = LocalDate.of(2026, 12, 6)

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

    private fun attemptOf(visitorId: Long): UUID {
        val attemptId = UUID.randomUUID()
        store.recordAttempt(visitorId, AnswerSubmission(attemptId, "cs/os/process", 1, "답", "a".repeat(40), "b".repeat(64)), now)!!
        return attemptId
    }

    @Test
    fun `의견을 두 번 넣으면 처음 것이 남고 두 번째는 예외 없이 거짓이다`() {
        val visitor = store.createVisitor("h1", today, now)
        val attemptId = attemptOf(visitor.id)
        val first = QuizOpinion(attemptId, "처음 의견\n[권하는 채점: 부분]", Grade.PARTIAL, OpinionSource.LOCAL, now)
        assertTrue(store.recordOpinion(first))
        assertFalse(store.recordOpinion(QuizOpinion(attemptId, "두 번째 의견", null, OpinionSource.CLAUDE, now.plusSeconds(60))))
        assertEquals(listOf(first), store.opinionsOf(listOf(attemptId)))
    }

    @Test
    fun `고른 시도의 답 본문은 그 방문자의 것만 한 번에 읽는다`() {
        val visitor = store.createVisitor("h1", today, now)
        val other = store.createVisitor("h2", today, now)
        val mine = (1..3).map { attemptOf(visitor.id) }
        val others = (1..2).map { attemptOf(other.id) }
        store.recordGrade(visitor.id, mine[0], Grade.WRONG, now)

        val mixed = store.answersOf(visitor.id, mine + others)
        assertEquals(mine.toSet(), mixed.map { it.attemptId }.toSet(), "남의 시도가 섞였거나 내 것이 빠졌다")
        assertEquals(Grade.WRONG, mixed.single { it.attemptId == mine[0] }.grade)
        assertEquals(emptyList<Any>(), store.answersOf(visitor.id, emptyList()))
        assertEquals(emptyList<Any>(), store.answersOf(other.id, mine), "남의 방문자로 내 번호를 읽었다")
        assertEquals(1, store.answersOf(visitor.id, listOf(mine[1], mine[1])).size)
        assertEquals(emptyList<Any>(), store.answersOf(visitor.id, listOf(UUID.randomUUID())))
    }

    @Test
    fun `시도 번호 목록으로 읽으면 그 번호의 의견만 오고 남의 의견은 섞이지 않는다`() {
        val visitor = store.createVisitor("h1", today, now)
        val other = store.createVisitor("h2", today, now)
        val mine = attemptOf(visitor.id)
        val mineWithout = attemptOf(visitor.id)
        val others = attemptOf(other.id)
        val myOpinion = QuizOpinion(mine, "내 의견", Grade.CORRECT, OpinionSource.LOCAL, now)
        store.recordOpinion(myOpinion)
        store.recordOpinion(QuizOpinion(others, "남의 의견", Grade.WRONG, OpinionSource.CLAUDE, now))

        assertEquals(listOf(myOpinion), store.opinionsOf(listOf(mine, mineWithout)))
        assertEquals(emptyList<QuizOpinion>(), store.opinionsOf(emptyList()))
        assertEquals(setOf("내 의견", "남의 의견"), store.opinionsOf(listOf(mine, others)).map { it.text }.toSet())
    }
}
