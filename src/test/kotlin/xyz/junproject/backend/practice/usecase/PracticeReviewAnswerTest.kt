package xyz.junproject.backend.practice.usecase

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import xyz.junproject.backend.practice.usecase.PracticeReviewFixtures.SOLUTION_LINE
import xyz.junproject.backend.practice.usecase.PracticeReviewFixtures.answer
import xyz.junproject.backend.practice.usecase.PracticeReviewFixtures.issue
import xyz.junproject.backend.practice.usecase.PracticeReviewFixtures.request
import xyz.junproject.backend.practice.usecase.PracticeReviewFixtures.submission

/** 의견의 답 — 꼴 · 위치 · 답을 주는 글 */
class PracticeReviewAnswerTest {
    private val failed = request()
    private val passed = request(submission(status = RunStatus.PASSED))
    private val plain = issue()

    private fun accepted(text: String, request: PracticeReviewRequest = failed): PracticeReview =
        assertInstanceOf(ReviewReading.Accepted::class.java, request.read(text, truncated = false)).review

    private fun assertUnusable(reason: ReviewReading.Reason, text: String, truncated: Boolean = false) =
        assertEquals(ReviewReading.Unusable(reason), failed.read(text, truncated), text)

    @Test
    fun `객체 하나와 그것을 한 겹 싼 울타리를 읽는다`() {
        val expected = PracticeReview("부호가 다르다", emptyList(), listOf(ReviewIssue("요구사항 1", "빼기를 한다", "더하기로 바꾼다", null)), "음수로 해 본다", 0)
        listOf(answer(), "\n${answer()}\n", "```json\n${answer()}\n```", "```\n${answer()}\n```").forEach { assertEquals(expected, accepted(it), it) }
    }

    @Test
    fun `틀린 꼴은 고쳐 쓰지 않고 버린다`() {
        val good = answer()
        listOf(
            "", "의견입니다.", "null", "[$good]", good.dropLast(1), "답: $good", "$good $good", "```json\n$good", "```\n```json\n$good\n```\n```",
            good.replaceFirst("{", "{\"extra\":1,"), good.replaceFirst("{", "{\"next\":\"둘\","), good.replace("\"why\"", "\"reason\""),
            answer(summary = null), answer(summary = " \u200B"), answer(next = 3), answer(summary = "가".repeat(301)), answer(issues = List(4) { plain }),
            answer(issues = listOf("글")), answer(issues = listOf(issue(file = "sum.py"))), answer(issues = listOf(issue(file = "sum.py", line = 1))),
            answer(issues = listOf(issue(file = "sum.py", line = "1", quote = "def"))), answer(issues = listOf(issue(file = "sum.py", line = 1.0, quote = "def"))),
            answer(issues = listOf(issue(file = "sum.py", line = 1, quote = " "))), answer(issues = listOf(issue(file = "sum.py", line = 1, quote = "d".repeat(121)))),
        ).forEach { assertUnusable(ReviewReading.Reason.MALFORMED, it) }
        assertUnusable(ReviewReading.Reason.TRUNCATED, good, truncated = true)
        accepted(answer(summary = "가".repeat(300), issues = List(3) { plain }))
    }

    @Test
    fun `제출에 없는 위치의 의견은 빼고 어긋난 줄은 바로잡는다`() {
        val lines = (1..12).map { if (it == 5 || it == 11) "twice = 1" else "value_$it  =  $it" }
        val files = listOf(SubmittedFile("sum.py", lines.joinToString("\n")), SubmittedFile("conftest.py", "hidden = 1"))
        val request = request(submission(files, overwrittenPaths = listOf("conftest.py")))
        fun locationOf(file: String, line: Any, quote: String): ReviewLocation? {
            val review = accepted(answer(issues = listOf(plain, issue(file = file, line = line, quote = quote))), request)
            assertEquals(2 - review.issues.size, review.dropped)
            return review.issues.getOrNull(1)?.location
        }
        assertEquals(ReviewLocation("sum.py", 3, "value_3 = 3"), locationOf("sum.py", 3, "value_3 = 3"))
        assertEquals(3, locationOf("sum.py", 1, "value_3 = 3")?.line, "두 줄 어긋남")
        assertEquals(9, locationOf("sum.py", 1, "value_9 = 9")?.line, "파일에 하나뿐")
        assertEquals(5, locationOf("sum.py", 7, "twice = 1")?.line, "둘 가운데 두 줄 안의 것")
        assertNull(locationOf("sum.py", 8, "twice = 1"), "어느 줄인지 모른다")
        assertNull(locationOf("sum.py", 3, "value_3 = 4"), "지어낸 인용")
        assertNull(locationOf("sum.py", 13, "value_12 = 12"), "넘친 줄")
        assertNull(locationOf("sum.py", 0, "value_1 = 1"))
        assertNull(locationOf("sum.py", 99_999_999_999, "value_1 = 1"))
        assertNull(locationOf("none.py", 1, "value_1 = 1"), "없는 파일")
        assertNull(locationOf("conftest.py", 1, "hidden = 1"), "채점에 쓰이지 않은 파일")
    }

    @Test
    fun `떨어진 제출에서 코드 덩어리와 모범 답안의 줄이 든 의견을 뺀다`() {
        val leaks = listOf("```return a + b```", "이렇게 쓴다\nreturn a + b", "이렇게\u2028쓴다", "`${SOLUTION_LINE.replace(" ", "")}` 로 쓴다",
            "`${SOLUTION_LINE.replace("sum", "su\u200Bm")}`")
        for (leak in leaks) {
            for (leaking in listOf(issue(look = leak), issue(why = leak), issue(direction = leak))) {
                val review = accepted(answer(issues = listOf(leaking, plain)))
                assertEquals(1 to 1, review.issues.size to review.dropped, leak)
                assertEquals(2, accepted(answer(issues = listOf(leaking, plain)), passed).issues.size, "통과한 제출은 거르지 않는다")
            }
            val praise = linkedMapOf("text" to leak, "file" to null, "line" to null, "quote" to null)
            assertEquals(0, accepted(answer(good = listOf(praise))).good.size, leak)
            val review = accepted(answer(summary = leak, next = leak))
            assertEquals(listOf(null, null, 2), listOf(review.summary, review.next, review.dropped), leak)
        }
        assertUnusable(ReviewReading.Reason.ALL_DROPPED, answer(issues = listOf(issue(direction = leaks[0]))))
        assertEquals(0, accepted(answer(issues = emptyList())).dropped, "처음부터 없으면 실패가 아니다")
    }

    @Test
    fun `제출이나 문제에 이미 있는 줄과 짧은 줄은 모범 답안의 줄로 보지 않는다`() {
        val direction = issue(direction = "`$SOLUTION_LINE` 의 차례를 본다")
        val copied = request(submission(listOf(SubmittedFile("sum.py", "    $SOLUTION_LINE\n"))))
        assertEquals(1, accepted(answer(issues = listOf(direction)), copied).issues.size)
        for (path in listOf("starter/sum.py", "tests/test_sum.py", "problem.md")) {
            val files = PracticeReviewFixtures.problemFiles().apply { put(path, "# $SOLUTION_LINE\n".toByteArray()) }
            assertEquals(1, accepted(answer(issues = listOf(direction)), request(source = PracticeReviewFixtures.source(files))).issues.size, path)
        }
        fun withSolution(line: String) = request(source = PracticeReviewFixtures.source(PracticeReviewFixtures.problemFiles().apply { put("solution/sum.py", "$line\n".toByteArray()) }))
        assertEquals(0, accepted(answer(issues = listOf(plain, issue(why = "a".repeat(20)))), withSolution("a".repeat(20))).dropped)
        assertEquals(1, accepted(answer(issues = listOf(plain, issue(why = "a".repeat(21)))), withSolution("a".repeat(21))).dropped)
    }

    @Test
    fun `보이는 글에는 제어 문자와 방향을 바꾸는 문자가 없다`() {
        val review = accepted(answer(summary = "가\u0000\u202E나\t다\n라\uD800", issues = listOf(issue(why = "마\u0007바", file = "sum.py", line = 2, quote = "return\ta - b"))), passed)
        assertEquals("가나 다 라", review.summary)
        assertEquals("마바", review.issues.single().why)
        assertEquals(ReviewLocation("sum.py", 2, "return a - b"), review.issues.single().location)
    }

    @Test
    fun `프롬프트에서 바꿔 적은 글자는 원래 글자로도 바꿔 적은 글로도 인용할 수 있다`() {
        val request = request(submission(listOf(SubmittedFile("sum.py", "mark = '\u2028'"))))
        for (quote in listOf("mark = '\u2028'", "mark = '\\u2028'")) {
            val review = accepted(answer(issues = listOf(issue(file = "sum.py", line = 1, quote = quote))), request)
            assertEquals("mark = '\\u2028'", review.issues.single().location?.quote)
        }
    }
}
