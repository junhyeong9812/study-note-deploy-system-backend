package xyz.junproject.backend.practice.api

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.mock.web.MockHttpServletResponse
import tools.jackson.databind.ObjectMapper
import xyz.junproject.backend.learning.roadmap.StubRunner
import xyz.junproject.backend.practice.FakePracticeRecords
import xyz.junproject.backend.practice.FakePracticeSource
import xyz.junproject.backend.practice.PracticeConfiguration
import xyz.junproject.backend.practice.PracticeReviewBed
import xyz.junproject.backend.practice.PracticeReviewBed.Companion.data
import xyz.junproject.backend.practice.PracticeReviewBed.Companion.review
import xyz.junproject.backend.practice.PracticeTestBed
import xyz.junproject.backend.practice.usecase.PracticeReviewFixtures
import xyz.junproject.backend.practice.usecase.PracticeReviewFixtures.answer
import xyz.junproject.backend.practice.usecase.PracticeReviewFixtures.issue
import xyz.junproject.backend.practice.usecase.PracticeReviewFixtures.submission
import xyz.junproject.backend.practice.usecase.PracticeSubmission
import xyz.junproject.backend.practice.usecase.RunStatus
import xyz.junproject.backend.practice.usecase.SubmittedFile
import xyz.junproject.backend.quiz.MutableClock
import xyz.junproject.backend.shared.infra.ClaudeRunnerClient
import java.time.Duration
import java.util.UUID

/** 의견의 두 길 — 소켓을 여는 가짜 실행 자리와 실제 클라이언트로 */
class PracticeReviewApiTest {
    private val claude = StubRunner().also { stub -> stub.respond = { stub.answered(ANSWER) } }
    private val records = FakePracticeRecords()
    private val source: FakePracticeSource = PracticeReviewFixtures.source()
    private val clock = MutableClock(PracticeTestBed.NOW)
    private val beds = mutableListOf<PracticeReviewBed>()
    private val bed = bed(claude.url)

    private fun bed(claudeUrl: String) = PracticeReviewBed(records, clock, source,
        ClaudeRunnerClient(claudeUrl, StubRunner.SECRET, ObjectMapper(), clock, purpose = PracticeConfiguration.REVIEW_PURPOSE)).also { beds += it }

    @AfterEach
    fun close() {
        beds.forEach { it.close() }
        claude.close()
    }

    private fun stored(submission: PracticeSubmission = submission()): UUID = submission.also { records.submissions += it }.submissionId

    private fun assertFailed(status: Int, code: String, response: MockHttpServletResponse) {
        assertEquals(status, response.status, response.contentAsString)
        assertEquals("""{"success":false,"data":null,"error":{"code":"$code","detail":null}}""".filterNot { it == ' ' }, normalized(response), code)
        assertEquals("no-store", response.getHeader("Cache-Control"))
    }

    /** 봉투의 빈 칸이 적히든 빠지든 같게 */
    private fun normalized(response: MockHttpServletResponse): String {
        val body = PracticeTestBed.json.readTree(response.contentAsString)
        val error = body.get("error")
        return """{"success":${body.get("success")},"data":${body.get("data") ?: "null"},"error":{"code":${error.get("code")},"detail":${error.get("detail") ?: "null"}}}"""
    }

    @Test
    fun `의견을 받아 저장하고 다시 열면 같은 것을 주며 두 번째에는 부르지 않는다`() {
        val id = stored()
        assertEquals(mapOf("available" to true, "review" to null), data(bed.get(id)))

        val first = bed.post(id)
        assertEquals(200, first.status, first.contentAsString)
        assertEquals("no-store", first.getHeader("Cache-Control"))
        assertEquals(mapOf(
            "summary" to "SUMMARY-MARK", "good" to emptyList<Any>(),
            "issues" to listOf(mapOf("look" to "LOOK-MARK", "why" to "빼기를 한다", "direction" to "더하기로 바꾼다", "file" to "sum.py", "line" to 2, "quote" to "return a - b"),
                mapOf("look" to "요구사항 1", "why" to "빼기를 한다", "direction" to "더하기로 바꾼다", "file" to null, "line" to null, "quote" to null)),
            "next" to "음수로 해 본다", "dropped" to 1, "created_at" to PracticeTestBed.NOW.toString(),
        ), review(first))
        assertEquals(true, data(first)["saved"])
        assertEquals(review(first), review(bed.post(id)))
        assertEquals(mapOf("available" to true, "review" to review(first)), data(bed.get(id)))

        val received = claude.received.single()
        assertEquals("/runs" to StubRunner.SECRET, received.path to received.secret)
        assertEquals("practice_review", received.purpose)
        assertTrue("2|     return a - b" in received.prompt)
    }

    @Test
    fun `주인이 아니면 번호의 꼴도 제출이 있는지도 보지 않고 같은 403 이며 부르지 않는다`() {
        for (id in listOf(stored(), UUID.randomUUID(), "not-an-id")) {
            assertFailed(403, "owner_only", bed.get(id, owner = false))
            assertFailed(403, "owner_only", bed.post(id, owner = false))
        }
        assertEquals(emptyList<Any>(), records.calls + claude.received)
    }

    @Test
    fun `번호가 틀리거나 제출이 없거나 기록을 읽지 못하면 부르지 않는다`() {
        val id = stored()
        for (send in listOf<(Any) -> MockHttpServletResponse>({ bed.get(it) }, { bed.post(it) })) {
            assertFailed(422, "invalid_submission_id", send("1-1-1-1-1"))
            assertFailed(404, "submission_not_found", send(UUID.randomUUID()))
            for (call in listOf("findSubmission", "findReview")) {
                records.failing += call
                assertFailed(503, "storage_unavailable", send(id))
                records.failing.clear()
            }
        }
        assertTrue(claude.received.isEmpty())
    }

    @Test
    fun `러너가 거절한 제출에는 의견을 주지 않는다`() {
        val id = stored(submission(status = RunStatus.REJECTED))
        assertEquals(mapOf("available" to false, "review" to null), data(bed.get(id)))
        assertFailed(409, "not_reviewable", bed.post(id))
        assertTrue(claude.received.isEmpty())
    }

    @Test
    fun `실행 자리의 설정이 없어도 저장된 의견은 주고 새로 부르지는 못한다`() {
        val withReview = stored()
        val withoutReview = stored()
        val saved = review(bed.post(withReview))
        val unset = bed("")
        assertEquals(mapOf("available" to false, "review" to saved), data(unset.get(withReview)))
        assertEquals(saved, review(unset.post(withReview)))
        assertEquals(mapOf("available" to false, "review" to null), data(unset.get(withoutReview)))
        assertFailed(503, "claude_unavailable", unset.post(withoutReview))
    }

    @Test
    fun `채점한 판의 문제를 읽지 못하거나 프롬프트가 너무 크거나 남은 시간이 모자라면 부르지 않는다`() {
        assertFailed(503, "content_unavailable", bed.post(stored(submission().copy(contentSha = "5".repeat(40)))))
        assertFailed(422, "too_large_for_review", bed.post(stored(submission(listOf(SubmittedFile("sum.py", "x".repeat(48_000)))))))
        // 문제를 읽는 데 31초가 걸렸다 — 55초에서 24초만 남는다
        val slow = PracticeReviewBed(records, clock, object : xyz.junproject.backend.practice.usecase.PracticeSourcePort by source {
            override fun listTree(commit: String, folder: String) = source.listTree(commit, folder).also { clock.advance(Duration.ofSeconds(31)) }
        }, ClaudeRunnerClient(claude.url, StubRunner.SECRET, ObjectMapper(), clock)).also { beds += it }
        assertFailed(504, "claude_timeout", slow.post(stored()))
        assertTrue(claude.received.isEmpty())
    }

    @Test
    fun `Claude 가 답하지 않으면 까닭마다의 코드를 주고 저장하지 않으며 다시 누르면 다시 부른다`() {
        val id = stored()
        val refusals = listOf(Triple(429, "busy", 429 to "claude_busy"), Triple(429, "limit_reached", 429 to "claude_limit"), Triple(429, "disabled", 429 to "claude_disabled"),
            Triple(504, "timeout", 504 to "claude_timeout"), Triple(502, "claude_failed", 503 to "claude_unavailable"), Triple(422, "unknown_purpose", 503 to "claude_unavailable"))
        for ((status, code, expected) in refusals) {
            claude.respond = { claude.refused(status, code) }
            assertFailed(expected.first, expected.second, bed.post(id))
        }
        for ((text, truncated) in listOf("JSON 이 아니다" to false, ANSWER to true)) {
            claude.respond = { claude.answered(text, truncated) }
            assertFailed(502, "review_malformed", bed.post(id))
        }
        assertNull(data(bed.get(id))["review"])
        claude.respond = { claude.answered(ANSWER) }
        assertEquals(200, bed.post(id).status)
        assertEquals(refusals.size + 3, claude.received.size)
        assertTrue(bed.logs.lines.any { it.startsWith("ERROR") && "code=unknown_purpose" in it })
    }

    @Test
    fun `저장하지 못해도 받은 의견은 준다`() {
        val id = stored()
        records.failing += "saveReview"
        val response = bed.post(id)
        assertEquals(200, response.status)
        assertEquals(false, data(response)["saved"])
        assertEquals("SUMMARY-MARK", review(response)!!["summary"])
        records.failing.clear()
        assertNull(data(bed.get(id))["review"])
    }

    @Test
    fun `코드와 의견의 글자는 성공과 실패와 예외의 로그에 없다`() {
        val submission = submission(listOf(SubmittedFile("sum.py", "CODE-MARK = 1\nreturn a - b\n")), reason = "REASON-MARK")
        bed.post(stored(submission))
        val id = stored(submission.copy(submissionId = UUID.randomUUID()))
        claude.respond = { claude.answered("MALFORMED-MARK") }
        bed.post(id)
        claude.respond = { claude.refused(500, "CODE-MARK") }
        bed.post(id)
        claude.respond = { claude.answered(ANSWER) }
        records.exploding += "saveReview"
        assertFailed(500, "internal", bed.post(id))
        val lines = bed.logs.lines.filter { "practice review" in it }
        assertEquals(4, lines.size, lines.joinToString("\n"))
        assertTrue("answered id=${submission.submissionId} path=${submission.problemPath} status=failed" in lines[0] && "issues=2 dropped=1 saved=true" in lines[0], lines[0])
        for (mark in listOf("CODE-MARK", "REASON-MARK", "SUMMARY-MARK", "LOOK-MARK", "MALFORMED-MARK", "PROBLEM-MARK", "OUTPUT-MARK", "unexpected (fake)", StubRunner.SECRET)) {
            assertFalse(bed.logs.lines.any { mark in it }, mark)
        }
    }

    private companion object {
        val ANSWER = answer(summary = "SUMMARY-MARK", issues = listOf(
            issue(look = "LOOK-MARK", file = "sum.py", line = 2, quote = "return a - b"), issue(), issue(file = "none.py", line = 1, quote = "x")))
    }
}
