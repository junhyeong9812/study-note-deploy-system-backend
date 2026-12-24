package xyz.junproject.backend.practice.review

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import xyz.junproject.backend.practice.review.ReviewSamples.FAILED_STATUSES
import xyz.junproject.backend.practice.review.ReviewSamples.FILE
import xyz.junproject.backend.practice.review.ReviewSamples.SOLUTION_ONLY_LINE
import xyz.junproject.backend.practice.review.ReviewSamples.accepted
import xyz.junproject.backend.practice.review.ReviewSamples.answer
import xyz.junproject.backend.practice.review.ReviewSamples.issue
import xyz.junproject.backend.practice.review.ReviewSamples.praise
import xyz.junproject.backend.practice.review.ReviewSamples.read
import xyz.junproject.backend.practice.review.ReviewSamples.shownTexts
import xyz.junproject.backend.practice.review.ReviewSamples.submission
import xyz.junproject.backend.practice.usecase.ReviewReading
import xyz.junproject.backend.practice.usecase.RunStatus

/** 떨어진 제출의 의견에는 코드 덩어리와 모범 답안의 줄이 없다 — 그리고 정당한 의견은 빠지지 않는다 */
class ReviewHiddenAnswerRuleTest {
    private val fence = "`".repeat(3)
    private val codeBlocks = listOf(
        "이렇게 고친다 ${fence}python x = 1 $fence", "$fence x = 1", "첫 줄\n둘째 줄", "첫 줄\r\n둘째 줄", "첫 줄\r둘째 줄", "~~~ x = 1 ~~~",
    )

    /** 글 칸 넷(칭찬 하나 · 막힌 곳 셋)에 하나씩 넣은 답 — 빠지지 않을 의견 하나가 늘 함께 있다 */
    private fun answersWith(text: String) = listOf(
        "text" to answer(good = listOf(praise(), praise(text = text))),
        "look" to answer(good = listOf(praise()), issues = listOf(issue(look = text))),
        "why" to answer(good = listOf(praise()), issues = listOf(issue(why = text))),
        "direction" to answer(good = listOf(praise()), issues = listOf(issue(direction = text))),
    )

    private fun assertRemoved(text: String, status: RunStatus = RunStatus.FAILED) {
        for ((field, answer) in answersWith(text)) {
            val review = accepted(answer, submission(status))
            assertEquals(1, review.good.size + review.issues.size, "$status $field: $text")
            assertEquals(1, review.dropped, "$status $field: $text")
        }
    }

    private fun assertKept(text: String, status: RunStatus = RunStatus.FAILED) {
        for ((field, answer) in answersWith(text)) {
            val review = accepted(answer, submission(status))
            assertEquals(2, review.good.size + review.issues.size, "$status $field: $text")
            assertEquals(0, review.dropped, "$status $field: $text")
        }
        accepted(answer(summary = text, next = text), submission(status)).let { review ->
            assertNotNull(review.summary, text)
            assertNotNull(review.next, text)
        }
    }

    // ── 빼는 것 ──

    @Test
    fun `떨어진 제출에서 코드 울타리나 여러 줄이 든 의견은 뺀다`() {
        for (status in FAILED_STATUSES) for (text in codeBlocks) assertRemoved(text, status)
    }

    @Test
    fun `떨어진 제출에서 모범 답안에만 있는 줄이 든 의견은 뺀다`() {
        for (status in FAILED_STATUSES) assertRemoved("6줄을 `$SOLUTION_ONLY_LINE` 로 바꾼다", status)
        assertRemoved(SOLUTION_ONLY_LINE)
        assertRemoved("6줄을 ${SOLUTION_ONLY_LINE.replace(" ", "")} 로 바꾼다")
        assertRemoved("6줄을 ${SOLUTION_ONLY_LINE.replace(" ", "   ").replace("(", "( ")} 로 바꾼다")
    }

    @Test
    fun `모범 답안의 줄은 공백을 빼고 20자를 넘을 때만 센다`() {
        assertKept("값을 `${ReviewSamples.TWENTY_CHARACTER_LINE}` 로 둔다")
        assertRemoved("값을 `${ReviewSamples.TWENTY_ONE_CHARACTER_LINE}` 로 둔다")
    }

    @Test
    fun `떨어진 제출의 요약과 다음 할 일도 거르고 뺀 수에 넣는다`() {
        for (text in codeBlocks + "답은 $SOLUTION_ONLY_LINE 이다") {
            val summaryFiltered = accepted(answer(summary = text, good = listOf(praise())), submission())
            assertNull(summaryFiltered.summary, text)
            assertNotNull(summaryFiltered.next)
            assertEquals(1, summaryFiltered.dropped, text)
            val bothFiltered = accepted(answer(summary = text, good = listOf(praise()), next = text), submission())
            assertNull(bothFiltered.next, text)
            assertEquals(2, bothFiltered.dropped, text)
        }
    }

    @Test
    fun `지워질 문자를 끼워 넣어도 코드 울타리와 모범 답안의 줄은 보이지 않는다`() {
        for (hidden in listOf("\u0000", "\u0001", "\u0008", "\u007f", "\u202e", "\u2066")) {
            val splitFence = "이렇게 ``$hidden`python x = 1 ``$hidden`"
            val splitLine = "답은 ${SOLUTION_ONLY_LINE.replace("values", "val${hidden}ues")} 이다"
            for (text in listOf(splitFence, splitLine)) for ((field, answer) in answersWith(text) + ("summary" to answer(summary = text, good = listOf(praise()), next = text))) {
                val reading = assertInstanceOf(ReviewReading.Accepted::class.java, read(answer))
                val shown = shownTexts(reading.review)
                val described = "$field %04x: $shown".format(hidden.single().code)
                assertTrue(shown.none { fence in it }, described)
                assertTrue(shown.none { SOLUTION_ONLY_LINE.replace(" ", "") in it.replace(" ", "") }, described)
            }
        }
    }

    @Test
    fun `떨어진 제출의 보이는 글은 어떤 줄 구분 문자로도 여러 줄이 되지 않는다`() {
        val separators = "\n\r\u000b\u000c\u001c\u001d\u001e\u0085\u2028\u2029"
        for (separator in separators) for ((field, answer) in answersWith("첫 줄${separator}둘째 줄")) {
            val review = assertInstanceOf(ReviewReading.Accepted::class.java, read(answer)).review
            assertTrue(shownTexts(review).none { text -> text.any { it in separators } }, "$field %04x".format(separator.code))
        }
    }

    // ── 빼지 않는 것 ──

    @Test
    fun `통과한 제출의 의견은 코드와 모범 답안의 줄로 빼지 않는다`() {
        for (text in codeBlocks + "`$SOLUTION_ONLY_LINE` 처럼 쓸 수도 있다") assertKept(text, RunStatus.PASSED)
    }

    @Test
    fun `다른 재료에 이미 있는 줄을 옮긴 의견은 남긴다`() {
        for (line in listOf(ReviewSamples.LINE_IN_SUBMISSION, ReviewSamples.LINE_IN_STARTER, ReviewSamples.LINE_IN_PROBLEM, ReviewSamples.LINE_IN_TESTS)) {
            assertKept("`$line` 를 다시 본다")
        }
    }

    @Test
    fun `이름과 짧은 식과 백틱이 든 한 줄의 의견은 남긴다`() {
        listOf(
            "increase", "`increase`", "`increase` 를 다시 본다", "increase() 가 부르는 곳을 본다", "`self.values[name]` 이 앞의 값을 잃는다", "x = x + 1",
            "값 하나가 ` 로 끝난다", "``name`` 을 본다", "low <= high 일 때만 돈다", "test_counter::test_total 의 메시지를 읽는다", "a < b && b > c",
            "[답] 이라는 글자", "https://example.com 을 읽는다", "'따옴표' 와 \"큰따옴표\"",
        ).forEach { assertKept(it) }
    }

    @Test
    fun `모범 답안과 같은 줄이라도 제출에 있는 인용이면 의견을 남긴다`() {
        val review = accepted(answer(issues = listOf(issue(file = FILE, line = 7, quote = ReviewSamples.LINE_IN_SUBMISSION))))
        assertEquals(7, review.issues.single().location?.line)
        assertEquals(0, review.dropped)
    }
}
