package xyz.junproject.backend.practice.usecase

import org.junit.jupiter.api.Assertions.assertInstanceOf
import tools.jackson.databind.json.JsonMapper
import xyz.junproject.backend.practice.FakePracticeSource
import xyz.junproject.backend.practice.PracticeFixtures
import java.time.Instant
import java.util.UUID

/** 의견 시험의 자료 — 저장된 제출 하나와 Claude 의 답을 짓는다 */
object PracticeReviewFixtures {
    const val SOLUTION_LINE = "return sum((first_number, second_number))  # SOLUTION-MARK"
    private val json = JsonMapper.builder().build()

    fun problemFiles(kind: String = "code"): MutableMap<String, ByteArray> = PracticeFixtures.goodProblem().apply {
        put("practice.json", PracticeFixtures.meta(kind = kind).toByteArray())
        put("solution/sum.py", "def add(first_number, second_number):\n    $SOLUTION_LINE\n".toByteArray())
        put("solution/layers/adder.py", "# SOLUTION-MARK\n".toByteArray())
    }

    /** [title] 의 문제 — 나머지 재료는 [problemFiles] 와 같다 */
    fun titled(title: String): MutableMap<String, ByteArray> = problemFiles().apply { put("practice.json", PracticeFixtures.meta(title = title).toByteArray()) }

    /** 숨은 결함을 찾는 문제의 제목 */
    const val HUNTING_TITLE = "코드 리뷰 — 두 수의 합"

    fun source(files: Map<String, ByteArray> = problemFiles()) = FakePracticeSource().apply { putProblem(PracticeFixtures.SUM, files) }

    fun submission(
        files: List<SubmittedFile> = listOf(SubmittedFile("sum.py", "def add(a, b):\n    return a - b\n")),
        status: RunStatus = RunStatus.FAILED,
        tests: List<TestOutcome> = listOf(TestOutcome("test_sum::test_one", if (status == RunStatus.PASSED) "passed" else "failed", "assert -1 == 3", 0.01)),
        output: String = "OUTPUT-MARK",
        reason: String? = null,
        overwrittenPaths: List<String> = emptyList(),
    ) = PracticeSubmission(UUID.randomUUID(), PracticeFixtures.SUM, PracticeFixtures.HEAD, status, reason, tests, output, false, overwrittenPaths,
        emptyList(), files, 1_500, "runc", Instant.parse("2026-12-24T03:00:00Z"))

    fun request(submission: PracticeSubmission = submission(), source: PracticeSourcePort = source()): PracticeReviewRequest =
        assertInstanceOf(ReviewPreparation.Ready::class.java, PracticeReviewRequest.prepare(submission, source)).request

    fun issue(look: String = "요구사항 1", why: String = "빼기를 한다", direction: String = "더하기로 바꾼다", file: Any? = null, line: Any? = null, quote: Any? = null) =
        linkedMapOf("look" to look, "why" to why, "direction" to direction, "file" to file, "line" to line, "quote" to quote)

    fun answer(summary: Any? = "부호가 다르다", good: List<Any?> = emptyList(), issues: List<Any?> = listOf(issue()), next: Any? = "음수로 해 본다"): String =
        json.writeValueAsString(linkedMapOf("summary" to summary, "good" to good, "issues" to issues, "next" to next))
}
