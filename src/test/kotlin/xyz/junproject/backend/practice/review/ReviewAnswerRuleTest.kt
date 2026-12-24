package xyz.junproject.backend.practice.review

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.junit.jupiter.api.Test
import xyz.junproject.backend.practice.review.ReviewSamples.FILE
import xyz.junproject.backend.practice.review.ReviewSamples.accepted
import xyz.junproject.backend.practice.review.ReviewSamples.answer
import xyz.junproject.backend.practice.review.ReviewSamples.answerFields
import xyz.junproject.backend.practice.review.ReviewSamples.issue
import xyz.junproject.backend.practice.review.ReviewSamples.praise
import xyz.junproject.backend.practice.review.ReviewSamples.read
import xyz.junproject.backend.practice.review.ReviewSamples.ready
import xyz.junproject.backend.practice.review.ReviewSamples.submission
import xyz.junproject.backend.practice.review.ReviewSamples.toJson
import xyz.junproject.backend.practice.usecase.ReviewReading
import xyz.junproject.backend.practice.usecase.RunStatus
import xyz.junproject.backend.practice.usecase.SubmittedFile
import java.time.Duration

/** 답의 꼴과 위치 — 틀린 꼴은 고쳐 쓰지 않고 버리고, 보이는 위치는 제출에 실제로 있다 */
class ReviewAnswerRuleTest {

    private fun assertMalformed(answer: String, described: String = answer.take(200)) {
        val reading = read(answer)
        assertEquals(ReviewReading.Reason.MALFORMED, (reading as? ReviewReading.Unusable)?.reason, described)
    }

    // ── 꼴 ──

    @Test
    fun `맞는 답은 칸 그대로 받는다`() {
        val review = accepted(answer(good = listOf(praise()), issues = listOf(issue(file = FILE, line = 6, quote = "self.values[name] = 1"))))
        assertEquals("세는 값이 늘지 않는다", review.summary)
        assertEquals("빈 이름도 넣어 본다", review.next)
        assertEquals("이름이 뜻을 말한다", review.good.single().text)
        assertNull(review.good.single().location)
        val issue = review.issues.single()
        assertEquals(listOf("요구사항 2를 다시 읽는다", "값을 늘 1로 덮는다", "앞의 값에 더하도록 바꾼다"), listOf(issue.look, issue.why, issue.direction))
        assertEquals(listOf(FILE, 6, "self.values[name] = 1"), issue.location?.let { listOf(it.file, it.line, it.quote) })
        assertEquals(0, review.dropped)
    }

    @Test
    fun `한 겹의 코드 울타리로 싼 답은 받는다`() {
        val body = answer(good = listOf(praise()))
        assertEquals(1, accepted("```json\n$body\n```").good.size)
        assertEquals(1, accepted("```\n$body\n```").good.size)
        assertEquals(1, accepted("\n  $body \n").good.size)
    }

    @Test
    fun `의견이 하나도 없는 답은 뺀 것이 없으면 받는다`() {
        val review = accepted(answer())
        assertTrue(review.good.isEmpty() && review.issues.isEmpty())
        assertEquals(0, review.dropped)
    }

    @Test
    fun `객체 하나가 아닌 답은 틀린 꼴이다`() {
        val body = answer(good = listOf(praise()))
        listOf(
            "", "   ", "좋은 코드입니다.", "null", "[]", "[$body]", "\"text\"", "$body $body", "$body 이상입니다.", "답입니다. $body",
            "답입니다.\n```json\n$body\n```", "```json\n$body\n```\n이상입니다.", "```\n```json\n$body\n```\n```", body.dropLast(1), "```json\n$body",
        ).forEach { assertMalformed(it) }
    }

    @Test
    fun `잘렸다고 표시된 답은 꼴이 맞아도 쓰지 않는다`() {
        val reading = ready(submission()).read(answer(good = listOf(praise())), true)
        assertEquals(ReviewReading.Reason.TRUNCATED, assertInstanceOf(ReviewReading.Unusable::class.java, reading).reason)
    }

    @Test
    fun `모르는 칸이 있는 답은 틀린 꼴이다`() {
        assertMalformed(toJson(answerFields() + ("score" to 3)))
        assertMalformed(answer(good = listOf(praise() + ("score" to 3))))
        assertMalformed(answer(issues = listOf(issue() + ("code" to "x = 1"))))
    }

    @Test
    fun `같은 칸이 두 번인 답은 틀린 꼴이다`() {
        val body = answer(issues = listOf(issue()))
        assertMalformed(body.replaceFirst("{", "{\"summary\":\"다른 요약\","))
        assertMalformed(body.replaceFirst("{\"look\"", "{\"look\":\"다른 곳\",\"look\""))
        assertMalformed(body.replaceFirst("{", "{\"\\u0073ummary\":\"다른 요약\","))
    }

    @Test
    fun `칸이 빠진 답은 틀린 꼴이다`() {
        for (field in listOf("summary", "good", "issues", "next")) assertMalformed(toJson(answerFields() - field), field)
        for (field in listOf("look", "why", "direction", "file", "line", "quote")) assertMalformed(answer(issues = listOf(issue() - field)), field)
        for (field in listOf("text", "file", "line", "quote")) assertMalformed(answer(good = listOf(praise() - field)), field)
    }

    @Test
    fun `칸의 종류가 다른 답은 틀린 꼴이다`() {
        val quote = "self.values[name] = 1"
        for (line in listOf("6", 6.5, true, listOf(6))) assertMalformed(answer(issues = listOf(issue(file = FILE, line = line, quote = quote))), "line=$line")
        assertMalformed(toJson(answerFields(summary = 3)))
        assertMalformed(toJson(answerFields(next = listOf("a"))))
        assertMalformed(toJson(answerFields() + ("good" to praise())))
        assertMalformed(toJson(answerFields() + ("issues" to "없음")))
        assertMalformed(answer(issues = listOf("그냥 글")))
        assertMalformed(answer(issues = listOf(null)))
        assertMalformed(answer(issues = listOf(issue() + ("why" to null))))
        assertMalformed(answer(good = listOf(praise() + ("text" to 1))))
    }

    @Test
    fun `글은 300자까지이고 인용은 120자까지다`() {
        assertEquals(300, accepted(answer(good = listOf(praise(text = "가".repeat(300))))).good.single().text.length)
        for (long in listOf(
            answer(summary = "가".repeat(301)), answer(next = "가".repeat(301)), answer(good = listOf(praise(text = "가".repeat(301)))),
            answer(issues = listOf(issue(look = "가".repeat(301)))), answer(issues = listOf(issue(why = "가".repeat(301)))),
            answer(issues = listOf(issue(direction = "가".repeat(301)))),
        )) assertMalformed(long)

        val longLine = submission(files = listOf(SubmittedFile(FILE, "x".repeat(200))))
        assertEquals(1, accepted(answer(good = listOf(praise(file = FILE, line = 1, quote = "x".repeat(120)))), longLine).good.size)
        val reading = read(answer(good = listOf(praise(file = FILE, line = 1, quote = "x".repeat(121)))), longLine)
        assertEquals(ReviewReading.Reason.MALFORMED, assertInstanceOf(ReviewReading.Unusable::class.java, reading).reason)
    }

    @Test
    fun `좋은 점과 막힌 곳은 셋까지만 보인다`() {
        accepted(answer(good = List(3) { praise() }, issues = List(3) { issue() })).let { assertEquals(3 to 3, it.good.size to it.issues.size) }
        for (many in listOf(answer(good = List(4) { praise() }), answer(issues = List(4) { issue() }))) {
            val reading = read(many)
            if (reading is ReviewReading.Accepted) assertTrue(reading.review.good.size <= 3 && reading.review.issues.size <= 3)
        }
    }

    @Test
    fun `중첩이 깊은 답과 아주 큰 수는 예외 없이 틀린 꼴이다`() {
        val depth = 200_000
        assertTimeoutPreemptively(Duration.ofSeconds(20)) {
            assertMalformed("[".repeat(depth))
            assertMalformed("{\"summary\":".repeat(depth))
            assertMalformed(answer().replace("\"good\":[]", "\"good\":" + "[".repeat(depth) + "]".repeat(depth)))
            assertMalformed(answer(issues = listOf(issue(file = FILE, line = 6, quote = "x"))).replace("\"line\":6", "\"line\":1e999999999"))
        }
    }

    // ── R5 위치 ──

    private fun located(line: Any?, quote: String, file: String = FILE) = answer(good = listOf(praise()), issues = listOf(issue(file = file, line = line, quote = quote)))

    private fun assertDropped(answer: String, described: String = answer) {
        val review = accepted(answer)
        assertTrue(review.issues.isEmpty(), described)
        assertEquals(1, review.dropped, described)
        assertEquals(1, review.good.size, described)
    }

    private fun shownLine(line: Int, quote: String): Int? = accepted(located(line, quote)).issues.single().location?.line

    @Test
    fun `제출에 없는 파일을 가리킨 의견은 뺀다`() {
        assertDropped(located(6, "self.values[name] = 1", file = "other.py"))
        assertDropped(located(6, "self.values[name] = 1", file = "../$FILE"))
        assertDropped(located(6, "self.values[name] = 1", file = ReviewSamples.SOLUTION_ONLY_FILE))
    }

    @Test
    fun `파일의 줄 수를 벗어난 의견은 뺀다`() {
        for (line in listOf(0, -1, -6, Int.MIN_VALUE, 1_000, Int.MAX_VALUE)) assertDropped(located(line, "self.values[name] = 1"), "line=$line")
    }

    @Test
    fun `지어낸 인용이 있는 의견은 뺀다`() {
        assertDropped(located(6, "self.values[name] = 2"))
        assertDropped(located(6, "self.VALUES[name] = 1"))
    }

    @Test
    fun `두 줄 안에서 어긋난 인용은 남기고 실제 줄로 맞춘다`() {
        for (line in 4..8) assertEquals(6, shownLine(line, "self.values[name] = 1"), "line=$line")
    }

    @Test
    fun `멀리 어긋났지만 파일에 한 번만 나오는 인용은 줄을 바로잡는다`() {
        assertEquals(6, shownLine(13, "self.values[name] = 1"))
        assertEquals(10, shownLine(1, "return len(self.values)"))
    }

    @Test
    fun `멀리 어긋났고 파일에 두 번 나오는 인용은 뺀다`() {
        assertDropped(located(8, "self.values = {}"))
    }

    @Test
    fun `두 번 나오는 인용도 가리킨 줄에 있으면 그 줄로 남는다`() {
        assertEquals(3, shownLine(3, "self.values = {}"))
        assertEquals(13, shownLine(13, "self.values = {}"))
        assertEquals(13, shownLine(11, "self.values = {}"))
    }

    @Test
    fun `인용은 공백을 지우고 견주며 줄의 일부여도 된다`() {
        assertEquals(6, shownLine(6, "        self.values[name]=1  "))
        assertEquals(5, shownLine(5, "increase(self, name)"))
    }

    @Test
    fun `칭찬의 위치도 같은 규칙으로 본다`() {
        val review = accepted(answer(good = listOf(praise(file = FILE, line = 5, quote = "def increase"), praise(file = FILE, line = 5, quote = "def decrease"))))
        assertEquals(1, review.good.size)
        assertEquals(1, review.dropped)
    }

    @Test
    fun `위치가 없는 의견은 위치 없이 남는다`() {
        val review = accepted(answer(issues = listOf(issue(why = "빈 이름을 다루는 곳이 없다"))))
        assertNull(review.issues.single().location)
        assertEquals(0, review.dropped)
    }

    @Test
    fun `위치의 칸이 일부만 있는 의견은 보이지 않는다`() {
        val partial = listOf(issue(file = FILE), issue(line = 6), issue(quote = "self.values[name] = 1"), issue(file = FILE, line = 6), issue(file = FILE, quote = "class Counter:"))
        for (each in partial) {
            val reading = read(answer(good = listOf(praise()), issues = listOf(each)))
            if (reading is ReviewReading.Accepted) assertTrue(reading.review.issues.isEmpty(), "$each")
        }
    }

    @Test
    fun `의견이 모두 빠지면 쓰지 않는다`() {
        val reading = read(answer(good = listOf(praise(file = "other.py", line = 1, quote = "x")), issues = listOf(issue(file = FILE, line = 6, quote = "지어낸 줄"))))
        assertEquals(ReviewReading.Reason.ALL_DROPPED, assertInstanceOf(ReviewReading.Unusable::class.java, reading).reason)
    }

    @Test
    fun `탭으로 들여쓴 줄은 프롬프트에 보인 그대로 인용해도 남는다`() {
        val submission = submission(files = listOf(SubmittedFile("counter.go", "package counter\n\nfunc Total() int {\n\ttotal :=\t0\n\treturn total\n}\n")))
        val request = ready(submission)
        val shown = ReviewSamples.section(request.prompt, "[제출한 파일]").first { it.startsWith("4| ") }.removePrefix("4| ")
        for (quote in listOf(shown, "\ttotal :=\t0", "total := 0")) {
            val review = accepted(answer(issues = listOf(issue(file = "counter.go", line = 4, quote = quote))), submission)
            assertEquals(4, review.issues.single().location?.line, quote)
        }
    }

    @Test
    fun `줄 번호는 프롬프트에 붙인 번호와 같다`() {
        val submission = submission(files = listOf(SubmittedFile(FILE, "first = 1\rsecond = 2\r\nthird = 3\u2028tail\nfourth = 4")))
        val review = accepted(answer(issues = listOf(issue(file = FILE, line = 4, quote = "fourth = 4"), issue(file = FILE, line = 2, quote = "second = 2"))), submission)
        assertEquals(listOf(4, 2), review.issues.map { it.location?.line })
    }

    // ── 보이는 글의 문자 ──

    @Test
    fun `제어 문자와 글의 방향을 바꾸는 문자는 지운다`() {
        val direction = "\u202a\u202b\u202c\u202d\u202e\u2066\u2067\u2068\u2069"
        val hostile = "앞\u0000\u0007\u001b\u007f\u0085$direction 뒤"
        val review = accepted(answer(hostile, listOf(praise(hostile)), listOf(issue(hostile, hostile, hostile)), hostile), submission(RunStatus.PASSED))
        val texts = ReviewSamples.shownTexts(review)
        assertEquals(6, texts.size)
        for (text in texts) {
            assertTrue(text.none { it.isISOControl() || it in direction }, text)
            assertEquals("앞뒤", text.replace(" ", ""))
        }
    }

    @Test
    fun `보이는 인용에도 글의 방향을 바꾸는 문자가 없다`() {
        val submission = submission(files = listOf(SubmittedFile(FILE, "allowed = \"\u202eadmin\u202c\"\n")))
        val reading = read(answer(good = listOf(praise()), issues = listOf(issue(file = FILE, line = 1, quote = "allowed = \"\u202eadmin\u202c\""))), submission)
        val review = assertInstanceOf(ReviewReading.Accepted::class.java, reading).review
        assertTrue(review.issues.none { issue -> issue.location?.quote.orEmpty().any { it in "\u202e\u202c" } })
    }
}
