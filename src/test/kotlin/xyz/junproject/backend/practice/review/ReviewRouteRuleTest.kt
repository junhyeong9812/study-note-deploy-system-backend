package xyz.junproject.backend.practice.review

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.mock.web.MockHttpServletResponse
import xyz.junproject.backend.chat.usecase.EscalateRefusal
import xyz.junproject.backend.chat.usecase.EscalateResult
import xyz.junproject.backend.practice.FakePracticeRecords
import xyz.junproject.backend.practice.PracticeReviewBed
import xyz.junproject.backend.practice.PracticeTestBed
import xyz.junproject.backend.practice.review.ReviewRoutes.data
import xyz.junproject.backend.practice.review.ReviewRoutes.id
import xyz.junproject.backend.practice.review.ReviewRoutes.outcome
import xyz.junproject.backend.practice.review.ReviewRoutes.review
import xyz.junproject.backend.practice.review.ScriptedClaude.Companion.answered
import xyz.junproject.backend.practice.usecase.PracticeRecords
import xyz.junproject.backend.practice.usecase.PracticeReview
import xyz.junproject.backend.practice.usecase.PracticeSourcePort
import xyz.junproject.backend.practice.usecase.PracticeSubmission
import xyz.junproject.backend.practice.usecase.RunStatus
import xyz.junproject.backend.practice.usecase.StoredReview
import xyz.junproject.backend.practice.usecase.SubmittedFile
import xyz.junproject.backend.quiz.MutableClock
import java.time.Duration
import java.time.Instant
import java.util.UUID

/** 의견을 받는 두 길의 규칙 — 거절의 차례 · 실패는 남지 않음 · 기한 · 로그에 글자가 없음 */
class ReviewRouteRuleTest {
    private val records = FakePracticeRecords()
    private val claude = ScriptedClaude()
    private val clock = MutableClock(PracticeTestBed.NOW)
    private val opened = mutableListOf<PracticeReviewBed>()

    @AfterEach fun close() = opened.forEach { it.close() }

    private fun bed(source: PracticeSourcePort = ReviewSamples.source(), records: PracticeRecords = this.records) =
        PracticeReviewBed(records, clock, source, claude).also { opened += it }

    private fun saved(submission: PracticeSubmission = ReviewSamples.submission()) = submission.also { records.submissions += it }

    private fun storedReview() = StoredReview(PracticeReview("저장된 요약", emptyList(), emptyList(), null, 2), PracticeTestBed.NOW.minusSeconds(60))

    private val brokenSource get() = ReviewSamples.source().apply { failing = true }
    private fun slowSource(delay: Duration) = HookedSource { clock.advance(delay) }
    private val hugeFiles = listOf(SubmittedFile(ReviewSamples.FILE, "x".repeat(60_000)))

    private fun assertRefused(status: Int, code: String, response: MockHttpServletResponse) {
        assertEquals(status to code, outcome(response), response.contentAsString)
        assertEquals(0, claude.prompts.size, "거절인데 불렀다")
        assertTrue(records.reviews.isEmpty(), "거절인데 저장했다")
    }

    // ── 받는 답 ──

    @Test
    fun `의견을 받아 저장하고 다시 읽으면 같다`() {
        val submission = saved()
        val bed = bed()
        claude.reply = { answered(ReviewSamples.answer(good = listOf(ReviewSamples.praise()),
            issues = listOf(ReviewSamples.issue(file = ReviewSamples.FILE, line = 6, quote = "self.values[name] = 1"), ReviewSamples.issue(file = "없는.py", line = 1, quote = "x")))) }
        assertEquals(mapOf("available" to true, "review" to null), data(bed.get(submission.id)))
        val posted = bed.post(submission.id)
        assertEquals(200, posted.status, posted.contentAsString)
        assertEquals(setOf("review", "saved"), data(posted).keys)
        assertEquals(true, data(posted)["saved"])
        val review = requireNotNull(review(posted))
        assertEquals(ReviewRoutes.REVIEW_FIELDS, review.keys)
        assertEquals(1, review["dropped"])
        assertEquals(listOf(mapOf("text" to "이름이 뜻을 말한다", "file" to null, "line" to null, "quote" to null)), review["good"])
        assertEquals(listOf(mapOf("look" to "요구사항 2를 다시 읽는다", "why" to "값을 늘 1로 덮는다", "direction" to "앞의 값에 더하도록 바꾼다",
            "file" to ReviewSamples.FILE, "line" to 6, "quote" to "self.values[name] = 1")), review["issues"])
        assertEquals(PracticeTestBed.NOW, Instant.parse(review["created_at"] as String))
        val read = bed.get(submission.id)
        assertEquals(200, read.status)
        assertEquals(mapOf("available" to true, "review" to review), data(read))
    }

    @Test
    fun `폭이 없는 글자는 지우고 그 밖의 글자는 바꾸지 않는다`() {
        val submission = saved()
        claude.reply = { answered(ReviewSamples.answer(summary = "\ud83d\udc69 폭이\u200b 없는\u200d 글자", issues = listOf(ReviewSamples.issue()))) }
        assertEquals("\ud83d\udc69 폭이 없는 글자", review(bed().post(submission.id))?.get("summary"))
    }

    @Test
    fun `이미 있는 의견은 다시 부르지 않고 그대로 준다`() {
        val submission = saved()
        val bed = bed()
        val first = data(bed.post(submission.id))
        clock.advance(Duration.ofHours(1))
        claude.reply = { answered(ReviewSamples.answer(summary = "다른 요약", issues = listOf(ReviewSamples.issue()))) }
        assertEquals(first, data(bed.post(submission.id)))
        assertEquals(1, claude.prompts.size)
    }

    @Test
    fun `새로 부를 수 없어도 저장된 의견은 준다`() {
        for (status in listOf(RunStatus.FAILED, RunStatus.REJECTED)) {
            records.submissions.clear()
            val submission = saved(ReviewSamples.submission(status))
            records.reviews[submission.id] = storedReview()
            claude.available = false
            val bed = bed(brokenSource)
            val read = bed.get(submission.id)
            assertEquals(200, read.status)
            assertEquals(false, data(read)["available"])
            assertEquals("저장된 요약", review(read)?.get("summary"))
            val posted = bed.post(submission.id)
            assertEquals(200, posted.status, posted.contentAsString)
            assertEquals(true, data(posted)["saved"])
            assertEquals(review(read), review(posted))
        }
        assertEquals(0, claude.prompts.size)
    }

    @Test
    fun `새로 부를 수 있는가는 설정과 판정으로 정하고 읽기는 Claude 를 부르지 않는다`() {
        for (status in RunStatus.entries) for (configured in listOf(true, false)) {
            records.submissions.clear()
            val submission = saved(ReviewSamples.submission(status))
            claude.available = configured
            assertEquals(mapOf("available" to (configured && status != RunStatus.REJECTED), "review" to null), data(bed().get(submission.id)), "$status $configured")
        }
        assertEquals(0, claude.prompts.size)
    }

    @Test
    fun `모든 답은 저장해 두지 못하게 한다`() {
        val submission = saved()
        val bed = bed()
        val responses = listOf(bed.get(submission.id), bed.post(submission.id), bed.post(submission.id), bed.get(submission.id, owner = false), bed.post(submission.id, owner = false),
            bed.get("abc"), bed.post(UUID.randomUUID()))
        for (response in responses) assertTrue("no-store" in response.getHeader("Cache-Control").orEmpty(), "${response.status} ${response.getHeader("Cache-Control")}")
    }

    // ── 주인 ──

    @Test
    fun `주인이 아니면 제출이 있는지도 번호가 틀렸는지도 알 수 없다`() {
        val submission = saved()
        records.reviews[submission.id] = storedReview()
        val bed = bed()
        for (call in listOf<(Any) -> MockHttpServletResponse>({ bed.get(it, owner = false) }, { bed.post(it, owner = false) })) {
            val responses = listOf(submission.id, UUID.randomUUID(), "abc").map(call)
            for (response in responses) assertEquals(403 to "owner_only", outcome(response))
            assertEquals(1, responses.map { it.contentAsString.replace(Regex("\"request_id\":\"[^\"]*\""), "") }.toSet().size)
        }
        assertEquals(emptyList<String>(), records.calls)
        assertEquals(0, claude.prompts.size)
    }

    // ── 거절의 차례 — 둘이 함께 틀리면 앞의 것이 이긴다 ──

    @Test
    fun `번호의 꼴을 기록보다 먼저 본다`() {
        records.failing += listOf("findSubmission", "findReview")
        val bed = bed()
        for (badId in listOf("abc", "1-1-1-1-1", "7b0c9a52-3f0e-4c0b-9a63-5d1f0e2a4c1", "7b0c9a52-3f0e-4c0b-9a63-5d1f0e2a4c11x", "7b0c9a523f0e4c0b9a635d1f0e2a4c11")) {
            assertRefused(422, "invalid_submission_id", bed.post(badId))
            assertRefused(422, "invalid_submission_id", bed.get(badId))
        }
        assertEquals(emptyList<String>(), records.calls)
    }

    @Test
    fun `없는 제출이 설정 없음보다 먼저다`() {
        claude.available = false
        val bed = bed(brokenSource)
        assertRefused(404, "submission_not_found", bed.post(UUID.randomUUID()))
        assertRefused(404, "submission_not_found", bed.get(UUID.randomUUID()))
    }

    @Test
    fun `기록을 읽지 못한 것이 판정과 설정보다 먼저다`() {
        val submission = saved(ReviewSamples.submission(RunStatus.REJECTED))
        claude.available = false
        for (broken in listOf("findSubmission", "findReview")) {
            records.failing.clear()
            records.failing += broken
            assertRefused(503, "storage_unavailable", bed(brokenSource).post(submission.id))
            assertRefused(503, "storage_unavailable", bed(brokenSource).get(submission.id))
        }
    }

    @Test
    fun `줄 수 없는 판정이 설정 없음보다 먼저다`() {
        val submission = saved(ReviewSamples.submission(RunStatus.REJECTED))
        assertRefused(409, "not_reviewable", bed().post(submission.id))
        claude.available = false
        assertRefused(409, "not_reviewable", bed(brokenSource).post(submission.id))
    }

    @Test
    fun `설정 없음이 문제를 읽지 못함보다 먼저다`() {
        val submission = saved()
        claude.available = false
        assertRefused(503, "claude_unavailable", bed(brokenSource).post(submission.id))
    }

    @Test
    fun `문제를 읽지 못함이 크기와 남은 시간보다 먼저다`() {
        val submission = saved(ReviewSamples.submission(files = hugeFiles))
        val source = HookedSource(brokenSource) { clock.advance(Duration.ofSeconds(50)) }
        assertRefused(503, "content_unavailable", bed(source).post(submission.id))
    }

    @Test
    fun `크기가 남은 시간보다 먼저다`() {
        val submission = saved(ReviewSamples.submission(files = hugeFiles))
        assertRefused(422, "too_large_for_review", bed(slowSource(Duration.ofSeconds(50))).post(submission.id))
    }

    // ── 기한 ──

    @Test
    fun `재료를 읽고 25초가 남으면 부르고 그보다 적으면 부르지 않는다`() {
        val submission = saved()
        assertRefused(504, "claude_timeout", bed(slowSource(Duration.ofSeconds(30).plusMillis(1))).post(submission.id))
        clock.instant = PracticeTestBed.NOW
        val response = bed(slowSource(Duration.ofSeconds(30))).post(submission.id)
        assertEquals(200, response.status, response.contentAsString)
        assertEquals(listOf(PracticeTestBed.NOW.plusSeconds(55)), claude.deadlines)
    }

    // ── 실패는 남지 않는다 ──

    private val refusals = listOf(
        EscalateRefusal.BUSY to (429 to "claude_busy"), EscalateRefusal.LIMIT_REACHED to (429 to "claude_limit"), EscalateRefusal.DISABLED to (429 to "claude_disabled"),
        EscalateRefusal.TIMEOUT to (504 to "claude_timeout"), EscalateRefusal.UNAVAILABLE to (503 to "claude_unavailable"), EscalateRefusal.REJECTED to (503 to "claude_unavailable"),
    )

    @Test
    fun `Claude 가 답하지 않으면 까닭을 답하고 다시 누르면 다시 불러 저장한다`() {
        for ((refusal, expected) in refusals) {
            records.reviews.clear(); records.submissions.clear(); claude.prompts.clear()
            val submission = saved()
            val bed = bed()
            claude.reply = { EscalateResult.Refused(refusal) }
            assertEquals(expected, outcome(bed.post(submission.id)), "$refusal")
            assertNull(review(bed.get(submission.id)), "$refusal")
            assertTrue(records.reviews.isEmpty())
            claude.reply = { answered(ReviewSamples.answer(issues = listOf(ReviewSamples.issue()))) }
            assertEquals(true, data(bed.post(submission.id))["saved"], "$refusal")
            assertEquals(2, claude.prompts.size)
            assertNotNull(review(bed.get(submission.id)))
        }
    }

    @Test
    fun `쓸 수 없는 답은 저장하지 않고 다시 누르면 다시 부른다`() {
        val good = ReviewSamples.answer(issues = listOf(ReviewSamples.issue()))
        val allDropped = ReviewSamples.answer(summary = null, next = null, issues = listOf(ReviewSamples.issue(file = "없는.py", line = 1, quote = "x")))
        for (unusable in listOf(answered("JSON 이 아니다"), answered(good, truncated = true), answered(""), answered(allDropped))) {
            records.reviews.clear(); records.submissions.clear(); claude.prompts.clear()
            val submission = saved()
            val bed = bed()
            claude.reply = { unusable }
            assertEquals(502 to "review_malformed", outcome(bed.post(submission.id)), "$unusable")
            assertTrue(records.reviews.isEmpty())
            claude.reply = { answered(good) }
            assertEquals(200, bed.post(submission.id).status)
            assertEquals(2, claude.prompts.size)
        }
    }

    @Test
    fun `저장하지 못하면 받은 의견을 보이고 저장되지 않았다고 답한다`() {
        val submission = saved()
        val bed = bed()
        records.failing += "saveReview"
        val response = bed.post(submission.id)
        assertEquals(200, response.status, response.contentAsString)
        assertEquals(false, data(response)["saved"])
        assertEquals("세는 값이 늘지 않는다", review(response)?.get("summary"))
        assertEquals(ReviewRoutes.REVIEW_FIELDS, review(response)?.keys)
        assertNull(review(bed.get(submission.id)))
        records.failing.clear()
        assertEquals(true, data(bed.post(submission.id))["saved"])
        assertEquals(2, claude.prompts.size)
    }

    @Test
    fun `기다리다 중단되면 503 이고 저장하지 않으며 중단 표시를 되돌려 놓는다`() {
        val submission = saved()
        claude.reply = { throw InterruptedException("EXCEPTION-MARK") }
        val response = bed().post(submission.id)
        assertTrue(Thread.interrupted(), "중단 표시가 없다")   // 읽으며 지운다 — 뒤의 시험에 남기지 않게
        assertEquals(503 to "claude_unavailable", outcome(response))
        assertTrue(records.reviews.isEmpty())
        assertNoMarks("중단")
    }

    // ── 로그 ──

    private val marks = listOf("CODE-MARK", "MESSAGE-MARK", "OPINION-MARK", "EXCEPTION-MARK", "이름마다 센다")

    private fun markedSubmission(files: List<SubmittedFile> = listOf(SubmittedFile(ReviewSamples.FILE, "value = 'CODE-MARK'\n"))) =
        ReviewSamples.submission(files = files, tests = listOf(ReviewSamples.failedTest(message = "MESSAGE-MARK")))

    private fun assertNoMarks(described: String) {
        for (line in opened.flatMap { it.logs.lines }) for (mark in marks) assertFalse(mark in line, "$described: $line")
    }

    @Test
    fun `성공과 실패의 로그에 코드와 프롬프트와 의견의 글이 없다`() {
        val markedAnswer = ReviewSamples.answer(summary = "OPINION-MARK", next = "OPINION-MARK", issues = listOf(
            ReviewSamples.issue(look = "OPINION-MARK", file = ReviewSamples.FILE, line = 1, quote = "value = 'CODE-MARK'"), ReviewSamples.issue(why = "OPINION-MARK", file = "없는.py", line = 1, quote = "x")))
        val replies = listOf(answered(markedAnswer), answered(markedAnswer, truncated = true), answered("OPINION-MARK $markedAnswer"), answered("{\"OPINION-MARK\": 1}"),
            answered("{\"summary\": OPINION-MARK}")) + refusals.map { EscalateResult.Refused(it.first) }
        val submission = saved(markedSubmission())
        for (reply in replies) {
            records.reviews.clear()
            claude.reply = { reply }
            val bed = bed()
            bed.post(submission.id)
            bed.get(submission.id)
            assertTrue(bed.logs.lines.isNotEmpty(), "호출의 줄이 없다: $reply")
        }
        assertTrue(claude.prompts.all { "CODE-MARK" in it && "MESSAGE-MARK" in it && "이름마다 센다" in it })
        assertNoMarks("답")

        records.submissions.clear()
        val huge = saved(markedSubmission(listOf(SubmittedFile(ReviewSamples.FILE, "CODE-MARK ".repeat(6_000)))))
        assertEquals(422, bed().post(huge.id).status)
        assertNoMarks("너무 큼")
    }

    @Test
    fun `성공한 호출의 로그에는 프롬프트와 답의 길이가 있다`() {
        val submission = saved()
        val answer = ReviewSamples.answer(issues = listOf(ReviewSamples.issue()))
        claude.reply = { answered(answer) }
        val bed = bed()
        bed.post(submission.id)
        val promptLength = claude.prompts.single().length
        assertTrue(bed.logs.lines.any { "$promptLength" in it && "${answer.length}" in it }, bed.logs.lines.joinToString("\n"))
    }

    @Test
    fun `저장의 예외에 담긴 글은 로그에 없다`() {
        val submission = saved(markedSubmission())
        val leaking = object : PracticeRecords by records {
            override fun saveReview(submissionId: UUID, review: StoredReview): StoredReview =
                throw DataIntegrityViolationException("EXCEPTION-MARK ${review.review}", IllegalStateException("EXCEPTION-MARK"))
        }
        claude.reply = { answered(ReviewSamples.answer(summary = "OPINION-MARK", issues = listOf(ReviewSamples.issue()))) }
        assertEquals(false, data(bed(records = leaking).post(submission.id))["saved"])
        assertNoMarks("저장의 예외")
    }

    @Test
    fun `Claude 를 부르다 난 예외의 글은 로그에도 답에도 없고 저장되지 않는다`() {
        val submission = saved(markedSubmission())
        claude.reply = { prompt -> throw IllegalStateException("EXCEPTION-MARK $prompt") }
        val response = bed().post(submission.id)
        assertTrue(response.status >= 500, "${response.status}")
        assertTrue(marks.none { it in response.contentAsString }, response.contentAsString)
        assertTrue(records.reviews.isEmpty())
        assertNoMarks("부르다 난 예외")
    }
}
