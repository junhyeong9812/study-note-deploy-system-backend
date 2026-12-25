package xyz.junproject.backend.practice.review

import org.junit.jupiter.api.Assertions.assertInstanceOf
import tools.jackson.databind.json.JsonMapper
import xyz.junproject.backend.practice.FakePracticeSource
import xyz.junproject.backend.practice.PracticeFixtures
import xyz.junproject.backend.practice.usecase.PracticeReview
import xyz.junproject.backend.practice.usecase.PracticeReviewRequest
import xyz.junproject.backend.practice.usecase.PracticeSubmission
import xyz.junproject.backend.practice.usecase.ReviewPreparation
import xyz.junproject.backend.practice.usecase.ReviewReading
import xyz.junproject.backend.practice.usecase.RunStatus
import xyz.junproject.backend.practice.usecase.SubmittedFile
import xyz.junproject.backend.practice.usecase.TestOutcome
import java.time.Instant
import java.util.UUID

/** 의견 테스트의 자료 — 세는 문제 하나와 그 제출, 그리고 Claude 의 답을 흉내 낸 JSON */
object ReviewSamples {
    const val FOLDER = "cs/algorithm/01-sample/practice/03-counter"
    const val FILE = "counter.py"
    const val SOLUTION_ONLY_FILE = "solution_only_helper.py"
    const val PROMPT_LIMIT = 48_000

    val LABELS = listOf("[문제]", "[채점 결과]", "[통과하지 못한 테스트]", "[실행 출력]", "[모범 답안의 파일 경로]", "[제출한 파일]", "[답]")

    /** 여섯 판정 가운데 떨어진 것 넷 */
    val FAILED_STATUSES = listOf(RunStatus.FAILED, RunStatus.INCOMPLETE, RunStatus.TIMEOUT, RunStatus.MEMORY_EXCEEDED)

    // 모범 답안의 줄 — 어디에 함께 있는지가 다르다
    const val SOLUTION_ONLY_LINE = "self.values[name] = self.values.get(name, 0) + 1"
    /** 공백을 빼면 꼭 20자 */
    const val TWENTY_CHARACTER_LINE = "edge_value = 123456789"
    /** 공백을 빼면 꼭 21자 */
    const val TWENTY_ONE_CHARACTER_LINE = "wide_value = 1234567890"
    const val LINE_IN_STARTER = "STARTER_NOTE = \"names are case sensitive\""
    const val LINE_IN_PROBLEM = "RETRY_MESSAGE = \"try again with a new name\""
    const val LINE_IN_TESTS = "EXPECTED_ORDER = [\"apple\", \"banana\", \"cherry\"]"
    const val LINE_IN_SUBMISSION = "return self.values[name]"

    /** 13줄 — `self.values = {}` 는 3줄과 13줄에 두 번 나온다 */
    val SUBMITTED_CODE = """
        class Counter:
            def __init__(self):
                self.values = {}

            def increase(self, name):
                self.values[name] = 1
                return self.values[name]

            def total(self):
                return len(self.values)

            def reset(self):
                self.values = {}
    """.trimIndent() + "\n"

    fun problemFiles(kind: String = "code", problemMarkdown: String = "# 세기\n이름마다 센다. 안내는 `$LINE_IN_PROBLEM` 이다.\n"): Map<String, ByteArray> = linkedMapOf(
        "problem.md" to problemMarkdown.toByteArray(),
        "practice.json" to PracticeFixtures.meta(kind = kind, title = "세기").toByteArray(),
        "starter/$FILE" to "$LINE_IN_STARTER\nclass Counter:\n    pass\n".toByteArray(),
        "tests/test_counter.py" to "# TESTS-MARK\n$LINE_IN_TESTS\n\ndef test_total():\n    assert True\n".toByteArray(),
        "tests/conftest.py" to "# TESTS-MARK\n".toByteArray(),
        "solution/$FILE" to listOf(
            "# SOLUTION-MARK", LINE_IN_STARTER, LINE_IN_PROBLEM, LINE_IN_TESTS, TWENTY_CHARACTER_LINE, TWENTY_ONE_CHARACTER_LINE,
            "class Counter:", "    def increase(self, name):", "        $SOLUTION_ONLY_LINE", "        $LINE_IN_SUBMISSION",
        ).joinToString("\n", postfix = "\n").toByteArray(),
        "solution/$SOLUTION_ONLY_FILE" to "# SOLUTION-MARK\n".toByteArray(),
    )

    fun source(files: Map<String, ByteArray> = problemFiles()) = FakePracticeSource().apply { putProblem(FOLDER, files) }

    fun failedTest(name: String = "test_counter::test_total", message: String? = "assert 1 == 2") = TestOutcome(name, "failed", message, 0.01)

    fun submission(
        status: RunStatus = RunStatus.FAILED,
        files: List<SubmittedFile> = listOf(SubmittedFile(FILE, SUBMITTED_CODE)),
        tests: List<TestOutcome> = if (status == RunStatus.PASSED) listOf(TestOutcome("test_counter::test_total", "passed", null, 0.01)) else listOf(failedTest()),
        output: String = "",
        overwrittenPaths: List<String> = emptyList(),
        reason: String? = null,
        contentSha: String = PracticeFixtures.HEAD,
    ) = PracticeSubmission(
        submissionId = UUID.fromString("7b0c9a52-3f0e-4c0b-9a63-5d1f0e2a4c11"), problemPath = FOLDER, contentSha = contentSha, status = status, reason = reason,
        tests = tests, output = output, outputTruncated = false, overwrittenPaths = overwrittenPaths, rejectedPaths = emptyList(), files = files,
        durationMs = 73_519, runtime = "python-runtime-mark", submittedAt = Instant.parse("2026-12-24T03:04:05Z"),
    )

    fun ready(submission: PracticeSubmission, source: FakePracticeSource = source()): PracticeReviewRequest =
        assertInstanceOf(ReviewPreparation.Ready::class.java, PracticeReviewRequest.prepare(submission, source)).request

    fun prompt(submission: PracticeSubmission, source: FakePracticeSource = source()): String = ready(submission, source).prompt

    /** 표지 줄 다음부터 다음 표지 줄 앞까지 */
    fun section(prompt: String, label: String): List<String> {
        val lines = prompt.split("\n")
        val start = lines.indexOf(label)
        check(start >= 0) { "$label 구획이 없다" }
        return lines.drop(start + 1).takeWhile { it !in LABELS }
    }

    // ── 답 ──

    private val json = JsonMapper.builder().build()

    fun toJson(value: Any?): String = json.writeValueAsString(value)

    fun praise(text: String = "이름이 뜻을 말한다", file: String? = null, line: Any? = null, quote: String? = null): Map<String, Any?> =
        linkedMapOf("text" to text, "file" to file, "line" to line, "quote" to quote)

    fun issue(
        look: String = "요구사항 2를 다시 읽는다", why: String = "값을 늘 1로 덮는다", direction: String = "앞의 값에 더하도록 바꾼다",
        file: String? = null, line: Any? = null, quote: String? = null,
    ): Map<String, Any?> = linkedMapOf("look" to look, "why" to why, "direction" to direction, "file" to file, "line" to line, "quote" to quote)

    fun answerFields(
        summary: Any? = "세는 값이 늘지 않는다", good: List<Any?> = emptyList(), issues: List<Any?> = emptyList(), next: Any? = "빈 이름도 넣어 본다",
    ): Map<String, Any?> = linkedMapOf("summary" to summary, "good" to good, "issues" to issues, "next" to next)

    fun answer(
        summary: Any? = "세는 값이 늘지 않는다", good: List<Any?> = emptyList(), issues: List<Any?> = emptyList(), next: Any? = "빈 이름도 넣어 본다",
    ): String = toJson(answerFields(summary, good, issues, next))

    fun read(answer: String, submission: PracticeSubmission = submission(), source: FakePracticeSource = source()): ReviewReading =
        ready(submission, source).read(answer, false)

    fun accepted(answer: String, submission: PracticeSubmission = submission(), source: FakePracticeSource = source()): PracticeReview =
        assertInstanceOf(ReviewReading.Accepted::class.java, read(answer, submission, source)) { "받지 않은 답: $answer" }.review

    fun shownTexts(review: PracticeReview): List<String> =
        listOfNotNull(review.summary, review.next) + review.good.map { it.text } + review.issues.flatMap { listOf(it.look, it.why, it.direction) }
}
