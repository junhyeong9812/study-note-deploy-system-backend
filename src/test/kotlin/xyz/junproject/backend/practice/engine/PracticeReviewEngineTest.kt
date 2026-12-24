package xyz.junproject.backend.practice.engine

import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.jdbc.core.JdbcTemplate
import xyz.junproject.backend.chat.usecase.EscalateResult
import xyz.junproject.backend.chat.usecase.FakeEscalate
import xyz.junproject.backend.practice.PracticeReviewBed
import xyz.junproject.backend.practice.PracticeReviewBed.Companion.data
import xyz.junproject.backend.practice.PracticeReviewBed.Companion.review
import xyz.junproject.backend.practice.infra.PracticeStore
import xyz.junproject.backend.practice.usecase.PracticeReviewFixtures.answer
import xyz.junproject.backend.practice.usecase.PracticeReviewFixtures.issue
import xyz.junproject.backend.practice.usecase.PracticeReviewFixtures.submission
import xyz.junproject.backend.practice.usecase.PracticeSubmission
import xyz.junproject.backend.progress.engine.EngineSupport
import xyz.junproject.backend.progress.infra.ProgressStore
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** 실제 PostgreSQL — 의견의 저장 */
@Tag("engine")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PracticeReviewEngineTest {
    private val schema = "practice_review_engine"
    private val administration = EngineSupport.administration()
    private val administrationJdbc = JdbcTemplate(administration)
    private val pool = EngineSupport.schemaPool(schema)
    private val jdbc = JdbcTemplate(pool)
    private val store = PracticeStore(jdbc)
    private val claude = FakeEscalate()
    private lateinit var bed: PracticeReviewBed

    @BeforeEach
    fun reset() {
        EngineSupport.recreateSchema(administrationJdbc, schema)
        ProgressStore(jdbc).createSchema()
        claude.calls.set(0)
        claude.answer = { answered("요약") }
        bed = PracticeReviewBed(store, claude = claude)
    }

    @AfterEach
    fun closeBed() = bed.close()

    @AfterAll
    fun close() {
        administrationJdbc.execute("DROP SCHEMA IF EXISTS $schema CASCADE")
        pool.close()
        administration.close()
    }

    private fun answered(summary: String?) = EscalateResult.Answered(answer(summary, good = listOf(mapOf("text" to "이름이 \"뜻\"을 \\ 말한다 😀")),
        issues = listOf(issue(file = "sum.py", line = 2, quote = "return a - b"), issue(file = "none.py", line = 1, quote = "x"))), false)

    private fun stored(submission: PracticeSubmission = submission()): UUID = submission.also(store::recordSubmission).submissionId
    private fun reviewCount() = jdbc.queryForObject("SELECT count(*) FROM practice_review", Int::class.java)!!
    private fun submissionRows() = jdbc.queryForList("SELECT submission::text FROM practice_submission AS submission ORDER BY submission_id", String::class.java)

    @Test
    fun `저장한 의견이 그대로 돌아오고 채점의 기록과 목록은 바뀌지 않는다`() {
        val submission = submission()
        val id = stored(submission)
        val rows = submissionRows()
        val list = store.submissionsOf(submission.problemPath)

        claude.answer = { answered(null) }      // 빈 요약도 그대로 돌아온다
        val received = bed.post(id)
        assertEquals(true, data(received)["saved"], received.contentAsString)
        val expected = review(received)!!
        assertNull(expected["summary"])
        assertEquals(listOf(mapOf("text" to "이름이 \"뜻\"을 \\ 말한다 😀", "file" to null, "line" to null, "quote" to null)), expected["good"])
        assertEquals(expected, review(bed.get(id)))
        assertEquals(expected, review(bed.post(id)))
        assertEquals(1, claude.calls.get())

        assertEquals(rows, submissionRows())
        assertEquals(list, store.submissionsOf(submission.problemPath))
    }

    @Test
    fun `제출이 50개 밖으로 밀려 지워지면 그 의견만 지워진다`() {
        val submissions = (0L..50L).map { submission().let { made -> made.copy(submittedAt = made.submittedAt.plusSeconds(it)) } }
        submissions.take(50).forEach(::stored)
        bed.post(submissions[0].submissionId)
        bed.post(submissions[1].submissionId)
        assertEquals(2, reviewCount())
        stored(submissions[50])
        assertEquals(404, bed.get(submissions[0].submissionId).status)
        assertNotNull(review(bed.get(submissions[1].submissionId)))
        assertEquals(1, reviewCount())
    }

    @Test
    fun `두 번 함께 눌러 둘 다 답을 받으면 먼저 저장된 하나를 둘 다 준다`() {
        val id = stored()
        val bothAsked = CyclicBarrier(2)
        val order = AtomicInteger()
        claude.answer = { bothAsked.await(20, TimeUnit.SECONDS); answered("요약 ${order.incrementAndGet()}") }
        val replies = (1..2).map { CompletableFuture.supplyAsync { bed.post(id) } }.map { it.get(30, TimeUnit.SECONDS) }
        assertEquals(2, claude.calls.get())
        assertEquals(listOf(true, true), replies.map { data(it)["saved"] })
        assertEquals(1, replies.map(::review).toSet().size)
        assertEquals(review(replies[0]), review(bed.get(id)))
        assertEquals(1, reviewCount())
    }

    @Test
    fun `기다리는 사이 제출이 지워지면 저장하지 못했다고 알리고 의견은 준다`() {
        val id = stored()
        claude.answer = { jdbc.update("DELETE FROM practice_submission WHERE submission_id = ?", id); answered("요약") }
        val reply = bed.post(id)
        assertEquals(200, reply.status, reply.contentAsString)
        assertEquals(false, data(reply)["saved"])
        assertEquals("요약", review(reply)!!["summary"])
        assertEquals(0, reviewCount())
        assertTrue(bed.logs.lines.any { "practice review not saved" in it })
    }

    @Test
    fun `실패한 부름은 저장되지 않는다`() {
        val id = stored()
        claude.answer = { EscalateResult.Answered("JSON 이 아니다", false) }
        assertEquals(502, bed.post(id).status)
        assertEquals(0, reviewCount())
        claude.answer = { answered("요약") }
        assertEquals(200, bed.post(id).status)
        assertEquals(1 to 2, reviewCount() to claude.calls.get())
    }

    @Test
    fun `의견의 표가 없던 DB 에 표 만들기를 다시 하면 있던 제출은 남고 표가 생긴다`() {
        val id = stored()
        jdbc.execute("DROP TABLE practice_review")
        ProgressStore(jdbc).createSchema()
        assertEquals(200, bed.post(id).status)
        assertEquals(1, reviewCount())
    }
}
