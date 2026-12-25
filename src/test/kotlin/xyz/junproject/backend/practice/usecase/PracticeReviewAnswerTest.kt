package xyz.junproject.backend.practice.usecase

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import xyz.junproject.backend.practice.PracticeFixtures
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
            good.replaceFirst("{", "{\"extra\":1,"), good.replaceFirst("{", "{\"next\":\"둘\","), good.replace("\"next\"", "\"after\""),
            answer(next = 3), answer(summary = null, issues = emptyList(), next = " \u200B"),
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
    fun `인용의 줄은 적은 자리 가까이에서 먼저 찾고 저마다 전체가 같은 줄을 일부가 같은 줄보다 먼저 본다`() {
        fun lineOf(lines: Map<Int, String>, written: Int, quote: String): Int? {
            val content = (1..30).joinToString("\n") { lines[it] ?: "other_$it" }
            val request = request(submission(listOf(SubmittedFile("sum.py", content))))
            return accepted(answer(issues = listOf(plain, issue(file = "sum.py", line = written, quote = quote))), request).issues.getOrNull(1)?.location?.line
        }
        // 1 → 2: 가까이에 전체가 같은 줄이 없으면 멀리 있는 전체보다 가까운 일부
        assertEquals(2, lineOf(mapOf(2 to "return None  # 없음", 24 to "return None"), 2, "return None"))
        assertEquals(2, lineOf(mapOf(2 to "return None  # 없음", 24 to "return None", 26 to "return None"), 2, "return None"))
        // 1: 두 줄 안에 전체가 같은 줄이 있으면, 적은 바로 그 줄이 일부로 맞아도 전체 쪽 — 적은 줄이 1이든 3이든 3
        val assignments = mapOf(1 to "x = 10", 3 to "x = 1")
        assertEquals(3, lineOf(assignments, 3, "x = 1"))
        assertEquals(3, lineOf(assignments, 1, "x = 1"))
        // 2: 가까운 일부가 둘이면 가까운 쪽
        assertEquals(6, lineOf(mapOf(3 to "f(value)", 6 to "g(value)"), 5, "(value)"))
        // 3: 가까이에 없으면 파일에 하나뿐인 전체 — 일부가 같은 줄이 더 있어도
        assertEquals(20, lineOf(mapOf(12 to "x = 10", 20 to "x = 1", 28 to "x = 15"), 5, "x = 1"))
        // 4: 전체가 하나로 정해지지 않으면 파일에 하나뿐인 일부, 그것도 여럿이면 뺀다
        assertEquals(20, lineOf(mapOf(20 to "x = 1  # 하나"), 5, "x = 1"))
        assertNull(lineOf(mapOf(12 to "x = 10", 20 to "x = 15"), 5, "x = 1"))
        assertNull(lineOf(mapOf(12 to "x = 1", 20 to "x = 1"), 5, "x = 1"))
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

    /** 모범 답안에 [solutionLine] 이 있는 문제에서 [text] 를 말한 의견이 빠진 수 */
    private fun droppedOf(solutionLine: String, text: String, language: String, name: String): Int {
        val files = PracticeReviewFixtures.problemFiles().apply {
            put("practice.json", PracticeFixtures.meta(language = language).toByteArray())
            if (language == "java") put("tests/SumTest.java", "class SumTest {}\n".toByteArray())
            put("solution/$name", "$solutionLine\n".toByteArray())
        }
        return accepted(answer(issues = listOf(plain, issue(direction = "`$text` 로 쓴다"))), request(source = PracticeReviewFixtures.source(files))).dropped
    }

    @Test
    fun `모범 답안의 줄은 끝의 부호와 주석을 떼어 옮겨도 뺀다`() {
        val java = listOf(
            "        nodes.put(key, node.value()); // 넣는다" to listOf("nodes.put(key, node.value())", "nodes.put(key, node.value());"),
            "        while (head.next() != tail) { /* 돈다 */" to listOf("while (head.next() != tail)", "while (head.next() != tail) {"),
            "        nodes.put(firstKey, secondValue);" to listOf("nodes.put(firstKey, secondValue)"),
            "123456789012345678901;" to listOf("123456789012345678901"),
            // 부호까지 21자 — 부호를 떼어 20자가 되어도 빠진다
            "12345678901234567890;" to listOf("12345678901234567890"),
        )
        for ((line, texts) in java) for (text in texts) assertEquals(1, droppedOf(line, text, "java", "Sum.java"), text)
        val python = listOf("    for key, node in self.nodes.items():  # 차례로" to "for key, node in self.nodes.items()", "    first_value, second_value,  # 둘" to "first_value, second_value")
        for ((line, text) in python) assertEquals(1, droppedOf(line, text, "python", "extra.py"), text)
        // 주석을 떼면 짧은 코드와, 다른 언어의 주석 글자는 거르지 않는다
        assertEquals(0, droppedOf("    index += 1  # 다음 자리로 한 칸 넘어간다", "index += 1", "python", "extra.py"))
        assertEquals(0, droppedOf("    middle_position = (lowest + highest) // 2", "middle_position = (lowest + highest)", "python", "extra.py"))
    }

    @Test
    fun `모범 답안의 줄은 앞의 낱말을 떼거나 따옴표의 종류를 바꿔 옮겨도 뺀다`() {
        val java = listOf(
            "        if (existing != null) return existing.value();" to "(existing != null) return existing.value()",
            "        private final Node head = Node.sentinel();" to "Node head = Node.sentinel()",
            "        } else if (count > capacity) {" to "else if (count > capacity)",
            "        throw new IllegalArgumentException(message);" to "IllegalArgumentException(message)",
            "        return nodes.get(\"first key\");" to "nodes.get('first key')",
        )
        for ((line, text) in java) assertEquals(1, droppedOf(line, text, "java", "Sum.java"), text)
        val python = listOf("    return first_value + second" to "first_value + second", "    status = 'delivered to user'" to "status = \"delivered to user\"",
            // 낱말까지 21자 — 떼어 짧아져도 빠진다
            "    return sum(rows) + extra" to "sum(rows) + extra")
        for ((line, text) in python) assertEquals(1, droppedOf(line, text, "python", "extra.py"), text)
        // 떼면 이름만 남는 줄의 이름과, 낱말로 시작하는 이름은 그대로 말할 수 있다
        assertEquals(0, droppedOf("    raise InsufficientPointError()", "InsufficientPointError()", "python", "extra.py"))
        assertEquals(0, droppedOf("    return self._evictions_count", "self._evictions_count", "python", "extra.py"))
        assertEquals(0, droppedOf("import java.util.LinkedHashMap;", "java.util.LinkedHashMap", "java", "Sum.java"))
        assertEquals(0, droppedOf("    return_value = first + second", "_value = first + second", "python", "extra.py"))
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

    // ── 결함을 찾는 문제 ──

    private val huntingSource = PracticeReviewFixtures.source(PracticeReviewFixtures.titled(PracticeReviewFixtures.HUNTING_TITLE))
    private val huntedFiles = listOf(SubmittedFile("sum.py", "def add(a, b):\n    return a - b\n"), SubmittedFile("notify/dispatch.py", "x = 1\n"))
    private val hunting = request(submission(huntedFiles), huntingSource)
    private val located = issue(file = "sum.py", line = 2, quote = "return a - b")

    @Test
    fun `결함을 찾는 문제에서는 위치를 지우고 막힌 곳은 처음 받은 하나만 남긴다`() {
        val praise = linkedMapOf("text" to "이름이 뜻을 말한다", "file" to "sum.py", "line" to 1, "quote" to "def add(a, b):")
        val text = answer(good = listOf(praise), issues = listOf(located, issue(look = "요구사항 2"), issue(look = "요구사항 3")))
        val review = accepted(text, hunting)
        assertEquals(listOf(ReviewPraise("이름이 뜻을 말한다", null)), review.good)
        assertEquals(listOf(ReviewIssue("요구사항 1", "빼기를 한다", "더하기로 바꾼다", null)), review.issues)
        assertEquals(0, review.dropped, "남긴 것 뒤의 수는 몇 군데인지를 말해 준다")
        // 통과한 제출과 다른 문제는 그대로
        val passedHunting = request(submission(huntedFiles, status = RunStatus.PASSED), huntingSource)
        for (other in listOf(passedHunting, failed)) accepted(text, other).let {
            assertEquals(listOf(2, null, null), it.issues.map { issue -> issue.location?.line })
            assertEquals(1, it.good.single().location?.line)
        }
    }

    @Test
    fun `결함을 찾는 문제에서 파일의 이름이나 줄 번호를 말하는 글은 빼고 다음 것을 본다`() {
        val places = listOf("sum.py 를 본다", "`notify/dispatch.py` 의 반복", "dispatch.py의 반복", "DISPATCH.PY", "12줄을 본다", "12째 줄", "12번째 줄", "12 번째 줄", "line 12", "Line 12 에서")
        for (place in places) {
            for (telling in listOf(issue(look = place), issue(why = place), issue(direction = place))) {
                val review = accepted(answer(issues = listOf(telling, issue(look = "요구사항 2"), issue(look = "요구사항 3"))), hunting)
                assertEquals(listOf("요구사항 2") to 1, review.issues.map { it.look } to review.dropped, place)
                assertEquals(0, accepted(answer(issues = listOf(telling)), passed).dropped, place)
                assertEquals(0, accepted(answer(issues = listOf(telling))).dropped, place)
            }
            val outside = accepted(answer(summary = place, good = listOf(linkedMapOf("text" to place)), next = place), hunting)
            assertEquals(listOf(null, null, 0, 3), listOf(outside.summary, outside.next, outside.good.size, outside.dropped), place)
        }
        // 막힌 곳이 모두 빠지면 0개 — 답 전체는 다른 문제와 같은 규칙을 따른다
        val telling = List(3) { issue(why = "12줄이 틀렸다") }
        assertEquals(ReviewReading.Unusable(ReviewReading.Reason.ALL_DROPPED), hunting.read(answer(issues = telling), truncated = false))
        val withPraise = accepted(answer(good = listOf(linkedMapOf("text" to "이름이 뜻을 말한다")), issues = telling), hunting)
        assertEquals(0 to 3, withPraise.issues.size to withPraise.dropped)
    }

    @Test
    fun `결함을 찾는 문제에서 요구사항의 수는 줄 번호로 보지 않는다`() {
        val texts = listOf("첫 번째는 1초, 두 번째는 2초를 기다린다", "처음 것까지 세 번, 곧 3번까지 시도한다", "요구사항 6 줄 나누기를 다시 읽는다", "요구사항 6(줄 나누기)", "같은 금액의 줄 2개",
            "1원씩 더한다", "10,000원짜리 줄", "30,000원 주문에 쓴다", "요구사항 1 ~ 3", "online 3", "id 가 line-1 인 주문", "한 줄에 하나씩")
        for (text in texts) assertEquals(0, accepted(answer(summary = text, issues = listOf(issue(look = text, why = text, direction = text)), next = text), hunting).dropped, text)
    }
}
