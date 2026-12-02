package xyz.junproject.backend.quiz.api

import jakarta.servlet.http.Cookie
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import xyz.junproject.backend.progress.api.VisitorCookie
import xyz.junproject.backend.progress.domain.Grade
import xyz.junproject.backend.quiz.PlaygroundQuizContent
import xyz.junproject.backend.quiz.PlaygroundQuizContent.BISECT_TOPIC
import xyz.junproject.backend.quiz.PlaygroundQuizContent.Material
import xyz.junproject.backend.quiz.PlaygroundQuizContent.NUMBER_THEORY_TOPIC
import xyz.junproject.backend.quiz.QuizContent
import xyz.junproject.backend.quiz.QuizTestBed
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * 퀴즈가 `playground/` 아래의 주제도 받는다 — 질문 받기 · 답 내기 · 채점 · 다시 보기 · 복습 목록 · 진행(질문의 상태 · 내 기록의 수)의
 * 모든 길이 같은 판정을 쓴다(한 길만 열리고 다른 길이 닫혀 있지 않다). `cs/` 의 같은 흐름은 그대로다.
 * 자료: [PlaygroundQuizContent] — 퀴즈의 꼴로 된 playground 주제(실습 절 · 실습의 정답 · 실습 폴더가 섞여 있다).
 * 같은 자료를 `cs/` 아래의 경로에 둔 흐름이 지금 초록이다 — 자료가 쪼개지지 않아 영영 빨강인 테스트가 아니다.
 */
class QuizPlaygroundTopicTest {
    private val bed = QuizTestBed()

    @AfterEach
    fun close() = bed.close()

    @Suppress("UNCHECKED_CAST")
    private fun entries(data: Map<String, Any?>, key: String) = data[key] as List<Map<String, Any?>>

    private fun at(text: String): Instant = Instant.parse(text)

    private fun assertNoAnswerOrPracticeText(text: String) {
        assertFalse(text.contains(PlaygroundQuizContent.ANSWER_MARK), "정답 자료가 응답에 있다: $text")
        assertFalse(text.contains(PlaygroundQuizContent.PRACTICE_MARK), "실습의 글이 응답에 있다: $text")
    }

    private fun answerBody(topic: String, material: Material, number: Int, attemptId: UUID = UUID.randomUUID()) = linkedMapOf<String, Any?>(
        "attempt_id" to attemptId.toString(), "topic" to topic, "question_number" to number,
        "answer" to "내 답 $number", "content_sha" to QuizContent.HEAD, "question_hash" to PlaygroundQuizContent.hashOf(material, number),
    )

    /**
     * 끝에서 끝까지 — 질문 받기 → 답 내기(쿠키 발급) → 채점 → 질문의 상태(진행) → 다시 보기 → 하루 뒤 복습 목록 → 내 기록의 수.
     * [topic] 에 [material] 을 두고 돈다. 어느 단계든 기대와 다르면 그 단계의 이름과 응답으로 실패한다.
     */
    private fun fullFlow(topic: String, material: Material) {
        PlaygroundQuizContent.install(bed.notes, topic, material)
        val split = PlaygroundQuizContent.split(material)
        val number = 2

        // 1. 질문 받기
        val questions = bed.questions(topic)
        assertEquals(200, questions.status, "질문 받기 topic=$topic ${questions.contentAsString}")
        val questionData = bed.data(questions)
        assertEquals(topic, questionData["topic"])
        assertEquals(true, questionData["quiz_available"])
        assertEquals(QuizContent.HEAD, questionData["content_sha"])
        assertEquals(split.questions.map { listOf(it.number, it.group, it.text, it.hash) },
            entries(questionData, "questions").map { listOf(it["number"], it["group"], it["text"], it["hash"]) })
        assertNoAnswerOrPracticeText(questions.contentAsString)

        // 2. 답 내기 — 질문 목록에서 받은 해시로
        val hash = entries(questionData, "questions").single { it["number"] == number }["hash"]
        val attemptId = UUID.randomUUID()
        val submitted = bed.submit(answerBody(topic, material, number, attemptId).also { it["question_hash"] = hash })
        assertEquals(200, submitted.status, "답 내기 topic=$topic ${submitted.contentAsString}")
        val submitData = bed.data(submitted)
        assertEquals(true, submitData["saved"])
        val expectedAnswer = split.answerOf(number)!!
        assertEquals(mapOf("number" to number, "title" to expectedAnswer.title, "text" to expectedAnswer.text), submitData["correct_answer"])
        @Suppress("UNCHECKED_CAST")
        assertEquals(topic, (submitData["attempt"] as Map<String, Any?>)["topic"])
        assertFalse(submitted.contentAsString.contains(PlaygroundQuizContent.PRACTICE_MARK), submitted.contentAsString)
        val token = bed.issuedTokens.single()
        val cookie = Cookie(VisitorCookie.NAME, token)
        assertEquals(topic, bed.fake.attempts.getValue(attemptId).topicPath)

        // 3. 채점
        val graded = bed.grade(linkedMapOf("attempt_id" to attemptId.toString(), "grade" to "WRONG"), cookie)
        assertEquals(200, graded.status, "채점 topic=$topic ${graded.contentAsString}")
        assertEquals(Grade.WRONG, bed.fake.attempts.getValue(attemptId).grade)

        // 4. 질문의 상태(진행) — 쿠키가 있으면 그 질문이 풀렸고 1일 단계다
        val withStatus = bed.questions(topic, cookie)
        assertEquals(200, withStatus.status, "질문의 상태 topic=$topic ${withStatus.contentAsString}")
        val statusData = bed.data(withStatus)
        assertEquals("loaded", statusData["progress"])
        @Suppress("UNCHECKED_CAST")
        val status = entries(statusData, "questions").single { it["number"] == number }["status"] as Map<String, Any?>
        assertEquals(true, status["answered"])
        assertEquals("ONE_DAY", status["stage"])
        assertEquals("2026-11-26", status["next_review_on"])

        // 5. 다시 보기
        val revisit = bed.revisit(topic, number.toString(), cookie)
        assertEquals(200, revisit.status, "다시 보기 topic=$topic ${revisit.contentAsString}")
        val revisitData = bed.data(revisit)
        assertEquals(mapOf("number" to number, "title" to expectedAnswer.title, "text" to expectedAnswer.text), revisitData["correct_answer"])
        assertEquals(listOf(attemptId.toString()), entries(revisitData, "attempts").map { it["attempt_id"] })

        // 6. 하루 뒤 복습 목록에 뜬다
        bed.clock.advance(Duration.ofDays(1))
        val review = bed.review(cookie)
        assertEquals(200, review.status, "복습 목록 ${review.contentAsString}")
        val reviewData = bed.data(review)
        assertEquals(listOf(mapOf("topic" to topic, "number" to number)),
            entries(reviewData, "items").map { mapOf("topic" to it["topic"], "number" to it["number"]) }, "복습 목록 ${review.contentAsString}")
        assertEquals(0, reviewData["missing_topics"], "복습 목록이 그 주제를 없어진 주제로 셌다 ${review.contentAsString}")
        assertEquals(0, reviewData["unsplittable_topics"])
        assertEquals(0, reviewData["missing_questions"])
        assertNoAnswerOrPracticeText(review.contentAsString)

        // 7. 내 기록의 수
        val records = bed.myRecords(cookie)
        assertEquals(200, records.status, records.contentAsString)
        assertEquals(1, bed.data(records)["quiz_attempts"])

        assertFalse(bed.notes.everyReadPath().any { it.contains("/practice/") }, "실습 폴더의 파일을 읽었다: ${bed.notes.everyReadPath()}")
    }

    // ── 끝에서 끝까지 ─────────────────────────────────────

    @Test
    fun `조각 넷의 playground 주제에서 질문을 받고 답을 내고 채점하고 복습 목록에 뜨고 진행이 남는다`() =
        fullFlow(BISECT_TOPIC, Material.BISECT)

    @Test
    fun `조각 셋의 playground 주제에서 질문을 받고 답을 내고 채점하고 복습 목록에 뜨고 진행이 남는다`() =
        fullFlow(NUMBER_THEORY_TOPIC, Material.NUMBER_THEORY)

    @Test
    fun `같은 자료를 cs 아래에 두면 같은 흐름이 지금 그대로 돈다 - 자료가 퀴즈의 꼴이다`() {
        fullFlow("cs/python/python-data-structures/07-bisect", Material.BISECT)
    }

    @Test
    fun `같은 자료를 cs 아래의 조각 둘에 두어도 같은 흐름이 지금 그대로 돈다`() {
        fullFlow("cs/cse/05-number-theory", Material.NUMBER_THEORY)
    }

    @Test
    fun `cs 주제의 같은 흐름은 그대로다`() {
        val (token, _) = bed.knownVisitor()
        val cookie = bed.visitorCookie(token)
        val questions = bed.questions(QuizContent.TOPIC, cookie)
        assertEquals(200, questions.status, questions.contentAsString)
        assertEquals(QuizContent.processSplit.questions.map { it.text }, entries(bed.data(questions), "questions").map { it["text"] })
        val attemptId = UUID.randomUUID()
        val submitted = bed.submit(bed.answerBody(number = 2, attemptId = attemptId.toString()), cookie)
        assertEquals(200, submitted.status, submitted.contentAsString)
        assertEquals(true, bed.data(submitted)["saved"])
        assertEquals(200, bed.grade(linkedMapOf("attempt_id" to attemptId.toString(), "grade" to "WRONG"), cookie).status)
        assertEquals(200, bed.revisit(QuizContent.TOPIC, "2", cookie).status)
        bed.clock.advance(Duration.ofDays(1))
        val reviewData = bed.data(bed.review(cookie))
        assertEquals(listOf(mapOf("topic" to QuizContent.TOPIC, "number" to 2)),
            entries(reviewData, "items").map { mapOf("topic" to it["topic"], "number" to it["number"]) })
        assertEquals(0, reviewData["missing_topics"])
    }

    // ── 길마다 따로 — 어느 길이 닫혀 있는지 하나씩 드러난다 ──────────

    @Test
    fun `질문 받기 - playground 주제의 질문이 파일의 차례대로 나오고 실습 절의 번호 줄은 질문이 아니다`() {
        PlaygroundQuizContent.install(bed.notes, BISECT_TOPIC, Material.BISECT)
        val response = bed.questions(BISECT_TOPIC)
        assertEquals(200, response.status, response.contentAsString)
        val questions = entries(bed.data(response), "questions")
        assertEquals(listOf(1, 2, 3, 4), questions.map { it["number"] })
        assertTrue((questions[0]["text"] as String).contains("bisect_left(3)"), "질문 1 의 코드 울타리가 질문의 글에 들지 않았다: ${questions[0]}")
        assertNoAnswerOrPracticeText(response.contentAsString)
    }

    @Test
    fun `질문 받기 - 묶음 제목이 있는 playground 주제는 묶음 이름이 질문마다 나온다`() {
        PlaygroundQuizContent.install(bed.notes, NUMBER_THEORY_TOPIC, Material.NUMBER_THEORY)
        val response = bed.questions(NUMBER_THEORY_TOPIC)
        assertEquals(200, response.status, response.contentAsString)
        assertEquals(listOf(1 to "A. 예측", 2 to "A. 예측", 3 to "B. 왜 · 경계"),
            entries(bed.data(response), "questions").map { it["number"] to it["group"] })
    }

    @Test
    fun `답 내기 - playground 주제의 답이 저장되고 그 질문의 정답만 실리며 실습의 정답은 섞이지 않는다`() {
        PlaygroundQuizContent.install(bed.notes, BISECT_TOPIC, Material.BISECT)
        val response = bed.submit(answerBody(BISECT_TOPIC, Material.BISECT, 4))
        assertEquals(200, response.status, response.contentAsString)
        val data = bed.data(response)
        assertEquals(true, data["saved"])
        @Suppress("UNCHECKED_CAST")
        val correct = data["correct_answer"] as Map<String, Any?>
        assertEquals(4, correct["number"])
        assertTrue((correct["text"] as String).contains("PG-ANSWER-MARK-BISECT-4"), correct.toString())
        assertFalse(response.contentAsString.contains(PlaygroundQuizContent.PRACTICE_MARK), "마지막 정답에 실습의 정답이 섞였다: ${response.contentAsString}")
        assertFalse(response.contentAsString.contains("PG-ANSWER-MARK-BISECT-3"), response.contentAsString)
        assertEquals(BISECT_TOPIC, bed.fake.attempts.values.single().topicPath)
    }

    @Test
    fun `채점 - playground 주제의 시도에 스스로 고른 결과가 덧붙는다`() {
        PlaygroundQuizContent.install(bed.notes, BISECT_TOPIC, Material.BISECT)
        val (token, visitor) = bed.knownVisitor()
        val attemptId = bed.putAttempt(visitor, BISECT_TOPIC, 1, QuizTestBed.NOW, questionHash = PlaygroundQuizContent.hashOf(Material.BISECT, 1))
        val response = bed.grade(linkedMapOf("attempt_id" to attemptId.toString(), "grade" to "CORRECT"), bed.visitorCookie(token))
        assertEquals(200, response.status, response.contentAsString)
        assertEquals(Grade.CORRECT, bed.fake.attempts.getValue(attemptId).grade)
    }

    @Test
    fun `진행 - 쿠키가 있으면 playground 주제의 질문마다 상태가 붙는다`() {
        PlaygroundQuizContent.install(bed.notes, NUMBER_THEORY_TOPIC, Material.NUMBER_THEORY)
        val (token, visitor) = bed.knownVisitor()
        bed.putAttempt(visitor, NUMBER_THEORY_TOPIC, 3, at("2026-11-24T01:00:00Z"), Grade.CORRECT,
            questionHash = PlaygroundQuizContent.hashOf(Material.NUMBER_THEORY, 3))
        val response = bed.questions(NUMBER_THEORY_TOPIC, bed.visitorCookie(token))
        assertEquals(200, response.status, response.contentAsString)
        val data = bed.data(response)
        assertEquals("loaded", data["progress"])
        @Suppress("UNCHECKED_CAST")
        val statuses = entries(data, "questions").associate { it["number"] to (it["status"] as Map<String, Any?>)["answered"] }
        assertEquals(mapOf(1 to false, 2 to false, 3 to true), statuses)
        assertEquals(listOf(NUMBER_THEORY_TOPIC), bed.fake.topicReads.map { it.second }.distinct())
    }

    @Test
    fun `다시 보기 - 답을 낸 playground 주제의 질문은 정답과 내 답이 나온다`() {
        PlaygroundQuizContent.install(bed.notes, BISECT_TOPIC, Material.BISECT)
        val (token, visitor) = bed.knownVisitor()
        val attemptId = bed.putAttempt(visitor, BISECT_TOPIC, 3, QuizTestBed.NOW, questionHash = PlaygroundQuizContent.hashOf(Material.BISECT, 3))
        val response = bed.revisit(BISECT_TOPIC, "3", bed.visitorCookie(token))
        assertEquals(200, response.status, response.contentAsString)
        val data = bed.data(response)
        val expected = PlaygroundQuizContent.split(Material.BISECT).answerOf(3)!!
        assertEquals(mapOf("number" to 3, "title" to expected.title, "text" to expected.text), data["correct_answer"])
        assertEquals(listOf(attemptId.toString()), entries(data, "attempts").map { it["attempt_id"] })
    }

    @Test
    fun `복습 목록 - 복습일이 된 playground 주제의 질문이 cs 주제와 함께 뜨고 없어진 주제로 세지 않는다`() {
        PlaygroundQuizContent.install(bed.notes, BISECT_TOPIC, Material.BISECT)
        PlaygroundQuizContent.install(bed.notes, NUMBER_THEORY_TOPIC, Material.NUMBER_THEORY)
        val (token, visitor) = bed.knownVisitor()
        bed.putAttempt(visitor, QuizContent.TOPIC, 1, at("2026-11-24T01:00:00Z"), Grade.CORRECT)                       // 11-25 오늘
        bed.putAttempt(visitor, BISECT_TOPIC, 2, at("2026-11-23T01:00:00Z"), Grade.WRONG,                              // 11-24 지남
            questionHash = PlaygroundQuizContent.hashOf(Material.BISECT, 2))
        bed.putAttempt(visitor, NUMBER_THEORY_TOPIC, 1, at("2026-11-20T01:00:00Z"), Grade.WRONG,                       // 11-21 지남
            questionHash = PlaygroundQuizContent.hashOf(Material.NUMBER_THEORY, 1))

        val response = bed.review(bed.visitorCookie(token))

        assertEquals(200, response.status, response.contentAsString)
        val data = bed.data(response)
        assertEquals(listOf(
            mapOf("topic" to NUMBER_THEORY_TOPIC, "number" to 1, "group" to "A. 예측", "next_review_on" to "2026-11-21"),
            mapOf("topic" to BISECT_TOPIC, "number" to 2, "group" to null, "next_review_on" to "2026-11-24"),
            mapOf("topic" to QuizContent.TOPIC, "number" to 1, "group" to "A. 개념", "next_review_on" to "2026-11-25"),
        ), entries(data, "items").map { mapOf("topic" to it["topic"], "number" to it["number"], "group" to it["group"], "next_review_on" to it["next_review_on"]) },
            response.contentAsString)
        assertEquals(0, data["missing_topics"], response.contentAsString)
        assertEquals(0, data["unsplittable_topics"])
        assertEquals(0, data["missing_questions"])
        assertNoAnswerOrPracticeText(response.contentAsString)
    }

    // ── 받지 않는 것은 그대로 ─────────────────────────────

    @Test
    fun `playground 를 닮았지만 다른 첫 조각과 조각 다섯과 실습 폴더는 파일이 있어도 422 이고 파일 저장소에 닿지 않는다`() {
        val lookAlikes = listOf(
            "playgroundx/cse/05-number-theory",
            "Playground/cse/05-number-theory",
            "playground/python/python-data-structures/07-bisect/extra/more",   // 첫 조각 뒤 조각 다섯
            "$BISECT_TOPIC/practice/01-bisect-search",
        )
        lookAlikes.forEach { topic -> PlaygroundQuizContent.install(bed.notes, topic, Material.NUMBER_THEORY) }
        bed.notes.reads.clear()
        val (token, _) = bed.knownVisitor()
        lookAlikes.forEach { topic ->
            val questions = bed.questions(topic)
            assertEquals(422, questions.status, "질문 받기 topic=$topic ${questions.contentAsString}")
            assertEquals("invalid_request", bed.errorCode(questions), "topic=$topic")
            val submitted = bed.submit(answerBody(topic, Material.NUMBER_THEORY, 1), bed.visitorCookie(token))
            assertEquals(422, submitted.status, "답 내기 topic=$topic ${submitted.contentAsString}")
            assertNoAnswerOrPracticeText(submitted.contentAsString)
            val revisit = bed.revisit(topic, "1", bed.visitorCookie(token))
            assertEquals(422, revisit.status, "다시 보기 topic=$topic ${revisit.contentAsString}")
        }
        assertEquals(emptyList<String>(), bed.notes.everyReadPath())
        assertTrue(bed.fake.attempts.isEmpty())
    }

    @Test
    fun `복습 목록 - 저장된 시도의 주제가 받지 않는 경로면 파일을 읽지 않고 없어진 주제로 센다`() {
        PlaygroundQuizContent.install(bed.notes, "playgroundx/cse/05-number-theory", Material.NUMBER_THEORY)
        val (token, visitor) = bed.knownVisitor()
        bed.putAttempt(visitor, "playgroundx/cse/05-number-theory", 1, at("2026-11-20T01:00:00Z"), Grade.WRONG,
            questionHash = PlaygroundQuizContent.hashOf(Material.NUMBER_THEORY, 1))
        bed.notes.reads.clear()
        val data = bed.data(bed.review(bed.visitorCookie(token)))
        assertEquals(emptyList<Any>(), data["items"])
        assertEquals(1, data["missing_topics"])
        assertFalse(bed.notes.everyReadPath().any { it.startsWith("playgroundx/") }, bed.notes.everyReadPath().toString())
    }
}
