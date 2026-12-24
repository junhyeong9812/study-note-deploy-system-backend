package xyz.junproject.backend.practice.engine

import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.dao.DataAccessException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import xyz.junproject.backend.owner.usecase.OwnerJudge
import xyz.junproject.backend.practice.PracticeReviewBed
import xyz.junproject.backend.practice.PracticeTestBed
import xyz.junproject.backend.practice.api.PracticeController
import xyz.junproject.backend.practice.infra.PracticeStore
import xyz.junproject.backend.practice.review.ReviewRoutes.data
import xyz.junproject.backend.practice.review.ReviewRoutes.outcome
import xyz.junproject.backend.practice.review.ReviewRoutes.review
import xyz.junproject.backend.practice.review.ReviewSamples
import xyz.junproject.backend.practice.review.ScriptedClaude
import xyz.junproject.backend.practice.review.ScriptedClaude.Companion.answered
import xyz.junproject.backend.practice.usecase.PracticeReview
import xyz.junproject.backend.practice.usecase.PracticeRunnerPort
import xyz.junproject.backend.practice.usecase.PracticeService
import xyz.junproject.backend.practice.usecase.PracticeSubmission
import xyz.junproject.backend.practice.usecase.ReviewIssue
import xyz.junproject.backend.practice.usecase.ReviewLocation
import xyz.junproject.backend.practice.usecase.ReviewPraise
import xyz.junproject.backend.practice.usecase.RunRequest
import xyz.junproject.backend.practice.usecase.RunResult
import xyz.junproject.backend.practice.usecase.RunStatus
import xyz.junproject.backend.practice.usecase.StoredReview
import xyz.junproject.backend.practice.usecase.SubmittedFile
import xyz.junproject.backend.progress.engine.EngineSupport
import xyz.junproject.backend.progress.infra.ProgressStore
import xyz.junproject.backend.quiz.MutableClock
import java.time.Instant
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** 실제 PostgreSQL — 의견은 채점 결과를 바꾸지 않고, 제출 하나에 하나만 남고, 제출과 함께 사라지고, 글자까지 그대로 돌아온다 */
@Tag("engine")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ReviewStorageEngineTest {
    private val schema = "practice_review_storage_engine"
    private val administration = EngineSupport.administration()
    private val administrationJdbc = JdbcTemplate(administration)
    private val pool = EngineSupport.schemaPool(schema)
    private val jdbc = JdbcTemplate(pool)
    private val store = PracticeStore(jdbc)
    /** 마이크로초보다 잔 시각 — PostgreSQL 은 마이크로초까지만 담는다 */
    private val clock = MutableClock(PracticeTestBed.NOW.plusNanos(123_456_789))
    private lateinit var claude: ScriptedClaude
    private lateinit var bed: PracticeReviewBed

    @BeforeEach
    fun reset() {
        EngineSupport.recreateSchema(administrationJdbc, schema)
        ProgressStore(jdbc).createSchema()
        claude = ScriptedClaude()
        bed = PracticeReviewBed(store, clock, ReviewSamples.source(), claude)
    }

    @AfterEach fun closeBed() = bed.close()

    @AfterAll
    fun close() {
        administrationJdbc.execute("DROP SCHEMA IF EXISTS $schema CASCADE")
        pool.close()
        administration.close()
    }

    private fun recorded(submission: PracticeSubmission = ReviewSamples.submission()) =
        submission.copy(submissionId = UUID.randomUUID()).also { store.recordSubmission(it) }

    private fun reviewCount() = jdbc.queryForObject("SELECT count(*) FROM practice_review", Int::class.java)!!

    private fun submissionRows() = jdbc.queryForList("SELECT to_jsonb(submission)::text FROM practice_submission submission ORDER BY submission_id", String::class.java)

    // ── R1 ──

    @Test
    fun `의견을 받은 앞뒤로 제출의 줄과 목록과 한 건의 답이 같다`() {
        val submissions = listOf(RunStatus.PASSED, RunStatus.FAILED).map { recorded(ReviewSamples.submission(it)) }
        val runner = object : PracticeRunnerPort {
            override fun run(requestId: String, request: RunRequest, deadline: Instant): RunResult = error("러너를 부르지 않는다")
        }
        val service = PracticeService(ReviewSamples.source(), runner, store, clock, bed.logs.requestLog)
        val mockMvc = MockMvcBuilders.standaloneSetup(PracticeController(service, bed.logs.requestLog, OwnerJudge(PracticeTestBed.OWNER_SECRET, clock, bed.logs.requestLog))).build()
        val ownerCookie = PracticeTestBed().use { it.ownerCookie() }
        fun read(path: String): Any? {
            val response = mockMvc.perform(MockMvcRequestBuilders.get(path).param("path", ReviewSamples.FOLDER).cookie(ownerCookie)).andReturn().response
            assertEquals(200, response.status, response.contentAsString)
            return data(response)
        }
        fun everything() = listOf(submissionRows(), read("/api/practice/submissions")) + submissions.map { read("/api/practice/submissions/${it.submissionId}") }

        val before = everything()
        for (submission in submissions) assertEquals(true, data(bed.post(submission.submissionId))["saved"])
        assertEquals(2, reviewCount())
        assertEquals(before, everything())
    }

    // ── R8 ──

    @Test
    fun `함께 두 번 눌러 둘 다 불렸어도 저장은 하나이고 둘 다 같은 의견을 받는다`() {
        val submission = recorded()
        val together = CyclicBarrier(2)
        val order = AtomicInteger()
        claude.reply = {
            val answer = answered(ReviewSamples.answer(summary = "의견 ${order.incrementAndGet()}", issues = listOf(ReviewSamples.issue())))
            together.await(20, TimeUnit.SECONDS)
            answer
        }
        val executor = Executors.newFixedThreadPool(2)
        val responses: List<MockHttpServletResponse> = try {
            executor.invokeAll(List(2) { Callable { bed.post(submission.submissionId) } }, 40, TimeUnit.SECONDS).map { it.get() }
        } finally {
            executor.shutdownNow()
        }
        assertEquals(2, claude.prompts.size)
        assertEquals(listOf(200, 200), responses.map { it.status })
        assertEquals(data(responses[0]), data(responses[1]))
        assertEquals(true, data(responses[0])["saved"])
        assertEquals(1, reviewCount())
        assertEquals(review(responses[0]), review(bed.get(submission.submissionId)))
    }

    @Test
    fun `실패한 부름은 줄을 남기지 않는다`() {
        val submission = recorded()
        claude.reply = { answered("JSON 이 아니다") }
        assertEquals(502 to "review_malformed", outcome(bed.post(submission.submissionId)))
        assertEquals(0, reviewCount())
    }

    @Test
    fun `먼저 저장된 의견은 바뀌지 않고 나중의 저장은 먼저 것을 돌려받는다`() {
        val submission = recorded()
        fun opinion(summary: String) = StoredReview(PracticeReview(summary, emptyList(), emptyList(), null, 0), PracticeTestBed.NOW)
        val first = store.saveReview(submission.submissionId, opinion("먼저"))
        assertEquals(first, store.saveReview(submission.submissionId, opinion("나중")))
        assertEquals(first, store.findReview(submission.submissionId))
        assertEquals("먼저", first.review.summary)
    }

    // ── R10 ──

    @Test
    fun `기다리는 사이 제출이 지워지면 의견은 보이되 저장되지 않는다`() {
        val submission = recorded()
        claude.reply = {
            jdbc.update("DELETE FROM practice_submission WHERE submission_id = ?", submission.submissionId)
            answered(ReviewSamples.answer(issues = listOf(ReviewSamples.issue())))
        }
        val response = bed.post(submission.submissionId)
        assertEquals(200, response.status, response.contentAsString)
        assertEquals(false, data(response)["saved"])
        assertEquals("세는 값이 늘지 않는다", review(response)?.get("summary"))
        assertEquals(0, reviewCount())
        assertEquals(404 to "submission_not_found", outcome(bed.get(submission.submissionId)))
        assertThrows(DataAccessException::class.java) {
            store.saveReview(submission.submissionId, StoredReview(PracticeReview("요약", emptyList(), emptyList(), null, 0), PracticeTestBed.NOW))
        }
    }

    @Test
    fun `제출이 50개 밖으로 밀리면 그 의견만 함께 지워진다`() {
        val base = Instant.parse("2026-12-01T00:00:00Z")
        val submissions = (0 until 50).map { index -> recorded(ReviewSamples.submission().copy(submittedAt = base.plusSeconds(index.toLong()))) }
        val (oldest, second) = submissions
        for (submission in listOf(oldest, second)) assertEquals(true, data(bed.post(submission.submissionId))["saved"])
        recorded(ReviewSamples.submission().copy(submittedAt = base.plusSeconds(100)))
        assertNull(store.findReview(oldest.submissionId))
        assertNotNull(store.findReview(second.submissionId))
        assertEquals(1, reviewCount())
        assertEquals(404 to "submission_not_found", outcome(bed.get(oldest.submissionId)))
    }

    @Test
    fun `표를 다시 만들어도 의견이 남는다`() {
        val submission = recorded()
        bed.post(submission.submissionId)
        ProgressStore(jdbc).createSchema()
        assertEquals(1, reviewCount())
        assertNotNull(review(bed.get(submission.submissionId)))
    }

    // ── 글자까지 같다 ──

    private fun assertSameAfterReading(submission: PracticeSubmission): Map<String, Any?> {
        val posted = bed.post(submission.submissionId)
        assertEquals(200, posted.status, posted.contentAsString)
        assertEquals(true, data(posted)["saved"], posted.contentAsString)
        val review = requireNotNull(review(posted))
        assertEquals(review, review(bed.get(submission.submissionId)))
        assertEquals(data(posted), data(bed.post(submission.submissionId)))
        assertEquals(1, claude.prompts.size)
        return review
    }

    @Test
    fun `저장했다 다시 읽은 의견은 처음 답과 글자와 시각까지 같다`() {
        val code = "path = 'C:\\\\u0000\\\\temp'  # 😀 \"따옴표\"\nsecond = 2\n"
        val submission = recorded(ReviewSamples.submission(RunStatus.PASSED, files = listOf(SubmittedFile(ReviewSamples.FILE, code))))
        val text = "역슬래시 \\ 와 \\n 과 \\u0000 이라는 글자 · 😀 é 한글 · \"따옴표\" '홑' <b>&amp;</b> \$1 ? %s {}"
        claude.reply = { answered(ReviewSamples.answer(summary = text, next = null, good = listOf(ReviewSamples.praise(text = text)),
            issues = listOf(ReviewSamples.issue(look = text, why = text, direction = text, file = ReviewSamples.FILE, line = 1, quote = code.lines().first())))) }
        val review = assertSameAfterReading(submission)
        assertEquals(text, review["summary"])
        assertNull(review["next"])
        assertTrue(review.containsKey("next"))
        @Suppress("UNCHECKED_CAST")
        val issue = (review["issues"] as List<Map<String, Any?>>).single()
        assertEquals(listOf(text, text, text, 1, code.lines().first()), listOf("look", "why", "direction", "line", "quote").map { issue[it] })
        @Suppress("UNCHECKED_CAST")
        val praise = (review["good"] as List<Map<String, Any?>>).single()
        assertEquals(mapOf("text" to text, "file" to null, "line" to null, "quote" to null), praise)
    }

    @Test
    fun `NUL 과 짝 없는 서로게이트가 든 답도 저장되고 처음 답과 같다`() {
        val submission = recorded(ReviewSamples.submission(files = listOf(SubmittedFile(ReviewSamples.FILE, "value = 1\n"))))
        claude.reply = {
            val text = "앞\u0000뒤"
            answered(ReviewSamples.answer(summary = text, next = text, good = listOf(ReviewSamples.praise(text = "SURROGATE 글")),
                issues = listOf(ReviewSamples.issue(look = text, why = text, direction = text, file = ReviewSamples.FILE, line = 1, quote = "value\u0000 = 1"),
                    ReviewSamples.issue(look = text))).replace("SURROGATE", "\\ud800"))
        }
        val review = assertSameAfterReading(submission)
        assertFalse('\u0000' in review.toString())
    }

    @Test
    fun `NUL 이 든 의견을 바로 저장해도 제출과 같은 글자로 바꿔 담는다`() {
        val submission = recorded()
        val text = "앞\u0000뒤 \\u0000"
        val location = ReviewLocation("counter.py", 1, text)
        val stored = store.saveReview(submission.submissionId,
            StoredReview(PracticeReview(text, listOf(ReviewPraise(text, null)), listOf(ReviewIssue(text, text, text, location)), text, 0), PracticeTestBed.NOW))
        assertEquals(stored, store.findReview(submission.submissionId))
        val replaced = "앞\ufffd뒤 \\u0000"
        assertEquals(replaced, stored.review.summary)
        assertEquals(replaced, stored.review.good.single().text)
        assertEquals(ReviewIssue(replaced, replaced, replaced, location.copy(quote = replaced)), stored.review.issues.single())
    }
}
