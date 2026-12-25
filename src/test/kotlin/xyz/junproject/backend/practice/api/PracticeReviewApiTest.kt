package xyz.junproject.backend.practice.api

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.mock.web.MockHttpServletResponse
import tools.jackson.databind.ObjectMapper
import xyz.junproject.backend.learning.roadmap.StubRunner
import xyz.junproject.backend.practice.FakePracticeRecords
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
import xyz.junproject.backend.practice.usecase.SubmittedFile
import xyz.junproject.backend.quiz.MutableClock
import xyz.junproject.backend.shared.infra.ClaudeRunnerClient
import java.util.UUID

/** 의견의 두 길 — 소켓을 여는 가짜 실행 자리와 실제 클라이언트로 */
class PracticeReviewApiTest {
    private val claude = StubRunner().also { stub -> stub.respond = { stub.answered(ANSWER) } }
    private val records = FakePracticeRecords()
    private val clock = MutableClock(PracticeTestBed.NOW)
    private val bed = PracticeReviewBed(records, clock, PracticeReviewFixtures.source(),
        ClaudeRunnerClient(claude.url, StubRunner.SECRET, ObjectMapper(), clock, purpose = PracticeConfiguration.REVIEW_PURPOSE))

    @AfterEach
    fun close() {
        bed.close()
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
    fun `의견에 섞인 모르는 칸의 글은 응답과 저장과 로그에 없다`() {
        val id = stored()
        claude.respond = { claude.answered(answer(issues = listOf(issue() + ("text" to "EXTRA-MARK ${PracticeReviewFixtures.SOLUTION_LINE}")))) }
        val response = bed.post(id)
        assertEquals(0, review(response)!!["dropped"])
        assertEquals(setOf("look", "why", "direction", "file", "line", "quote"), ((review(response)!!["issues"] as List<*>).single() as Map<*, *>).keys)
        for (place in listOf(response.contentAsString, bed.get(id).contentAsString, records.reviews.getValue(id).toString()) + bed.logs.lines) {
            assertFalse("EXTRA-MARK" in place || "SOLUTION-MARK" in place, place)
        }
    }

    @Test
    fun `결함을 찾는 문제의 의견은 위치가 응답에도 저장에도 없다`() {
        val huntingBed = PracticeReviewBed(records, clock, PracticeReviewFixtures.source(PracticeReviewFixtures.titled(PracticeReviewFixtures.HUNTING_TITLE)),
            ClaudeRunnerClient(claude.url, StubRunner.SECRET, ObjectMapper(), clock, purpose = PracticeConfiguration.REVIEW_PURPOSE))
        huntingBed.use {
            val id = stored()
            claude.respond = { claude.answered(answer(issues = listOf(issue(look = "sum.py 의 2줄"), issue(file = "sum.py", line = 2, quote = "return a - b"), issue(look = "SECOND-MARK")))) }
            val response = it.post(id)
            assertEquals(200, response.status, response.contentAsString)
            assertEquals(listOf(mapOf("look" to "요구사항 1", "why" to "빼기를 한다", "direction" to "더하기로 바꾼다", "file" to null, "line" to null, "quote" to null)), review(response)!!["issues"])
            for (place in listOf(response.contentAsString, it.get(id).contentAsString, records.reviews.getValue(id).toString())) {
                for (mark in listOf("sum.py", "return a - b", "SECOND-MARK")) assertFalse(mark in place, place)
            }
        }
    }

    @Test
    fun `실행 자리가 용도를 모르면 설정이 틀린 것이라 ERROR 로 남긴다`() {
        claude.respond = { claude.refused(422, "unknown_purpose") }
        assertFailed(503, "claude_unavailable", bed.post(stored()))
        assertTrue(bed.logs.lines.any { it.startsWith("ERROR") && "code=unknown_purpose" in it })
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
