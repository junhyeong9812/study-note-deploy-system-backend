package xyz.junproject.backend.quiz.api

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.mock.web.MockHttpServletResponse
import xyz.junproject.backend.progress.domain.Grade
import xyz.junproject.backend.quiz.LanguagesQuizContent
import xyz.junproject.backend.quiz.LanguagesQuizContent.ANSWER_MARKERS
import xyz.junproject.backend.quiz.LanguagesQuizContent.CS
import xyz.junproject.backend.quiz.LanguagesQuizContent.DEEP_TOPIC
import xyz.junproject.backend.quiz.LanguagesQuizContent.LANGUAGES
import xyz.junproject.backend.quiz.LanguagesQuizContent.REJECTED
import xyz.junproject.backend.quiz.LanguagesQuizContent.SHALLOW_TOPIC
import xyz.junproject.backend.quiz.LanguagesQuizContent.WITHOUT_QUESTIONS_TOPIC
import xyz.junproject.backend.quiz.LanguagesQuizContent.hashOf
import xyz.junproject.backend.quiz.LanguagesQuizContent.underCs
import xyz.junproject.backend.quiz.QuizContent
import xyz.junproject.backend.quiz.QuizTestBed
import java.time.Duration
import java.util.UUID

/**
 * 퀴즈의 길마다(질문 목록 · 답을 냄 · 다시 보기 · 복습 목록) 언어 주제를 받고, 받지 않는 경로는 `cs` 와 같은 응답으로 거절한다 —
 * 명세 study-note 저장소 `docs/cross-cutting/plans/2026-12-23/languages-in-path/requirement-spec.md` 2절의 불변식 1 · 5.
 * 길마다 테스트가 따로 있어, 한 길만 열리면 열리지 않은 길이 이름으로 드러난다.
 */
class QuizLanguagesTopicTest {
    private val bed = QuizTestBed()

    @AfterEach
    fun close() = bed.close()

    @Suppress("UNCHECKED_CAST")
    private fun entries(data: Map<String, Any?>, key: String) = data[key] as List<Map<String, Any?>>

    private fun answerBody(topic: String, number: Int, attemptId: UUID = UUID.randomUUID()) = linkedMapOf<String, Any?>(
        "attempt_id" to attemptId.toString(), "topic" to topic, "question_number" to number,
        "answer" to "내 답 $number", "content_sha" to QuizContent.HEAD, "question_hash" to hashOf(number))

    private fun assertNoAnswerText(response: MockHttpServletResponse) = ANSWER_MARKERS.forEach { marker ->
        assertTrue(LanguagesQuizContent.ANSWERS.contains(marker), "준비: 정답 글에 $marker 가 없다")
        assertFalse(response.contentAsString.contains(marker), "정답 자료($marker)가 응답에 있다: ${response.contentAsString}")
    }

    /** 언어 주제 둘(깊이 셋 · 둘)에 같은 자료를 두고 하나씩 본다 */
    private fun forEachTopic(check: (topic: String) -> Unit) = listOf(DEEP_TOPIC, SHALLOW_TOPIC).forEach { topic ->
        LanguagesQuizContent.install(bed.notes, topic)
        check(topic)
    }

    // ── 받는다 ────────────────────────────────────────────

    @Test
    fun `질문 목록 - 언어 주제의 질문이 코드와 작은 물음까지 나오고 답을 내기 전에는 정답이 응답에 없다`() = forEachTopic { topic ->
        val (token, visitor) = bed.knownVisitor()
        bed.putAttempt(visitor, topic, 1, QuizTestBed.NOW, Grade.CORRECT, questionHash = hashOf(1))
        listOf(bed.questions(topic), bed.questions(topic, bed.visitorCookie(token))).forEach { response ->
            assertEquals(200, response.status, "topic=$topic ${response.contentAsString}")
            val data = bed.data(response)
            assertEquals(topic, data["topic"])
            assertEquals(true, data["quiz_available"])
            assertEquals(listOf(1, 2), entries(data, "questions").map { it["number"] })
            val first = entries(data, "questions").first()
            assertTrue((first["text"] as String).contains("new int[3]") && (first["text"] as String).contains("필드인가 메서드인가"), first.toString())
            assertEquals(setOf("number", "group", "text", "hash", "status"), first.keys, "질문의 칸 — 정답 칸이 없다")
            assertNoAnswerText(response)
        }
    }

    @Test
    fun `답을 냄 - 언어 주제의 답이 저장되고 그 질문의 정답만 실린다`() = forEachTopic { topic ->
        val attemptId = UUID.randomUUID()
        val response = bed.submit(answerBody(topic, 1, attemptId))
        assertEquals(200, response.status, "topic=$topic ${response.contentAsString}")
        val data = bed.data(response)
        assertEquals(true, data["saved"])
        val expected = LanguagesQuizContent.split.answerOf(1)!!
        assertEquals(mapOf("number" to 1, "title" to expected.title, "text" to expected.text), data["correct_answer"])
        assertFalse(response.contentAsString.contains("LANG-ANSWER-MARK-2"), "답하지 않은 질문의 정답이 실렸다: ${response.contentAsString}")
        assertEquals(topic, bed.fake.attempts.getValue(attemptId).topicPath)
    }

    @Test
    fun `다시 보기 - 언어 주제에서 답을 낸 질문은 정답과 내 답이 나오고 답하지 않은 질문은 정답이 나오지 않는다`() = forEachTopic { topic ->
        val (token, visitor) = bed.knownVisitor()
        val attemptId = bed.putAttempt(visitor, topic, 1, QuizTestBed.NOW, questionHash = hashOf(1))
        val answered = bed.revisit(topic, "1", bed.visitorCookie(token))
        assertEquals(200, answered.status, "topic=$topic ${answered.contentAsString}")
        assertEquals(LanguagesQuizContent.split.answerOf(1)!!.text, (bed.data(answered)["correct_answer"] as Map<*, *>)["text"])
        assertEquals(listOf(attemptId.toString()), entries(bed.data(answered), "attempts").map { it["attempt_id"] })
        val notAnswered = bed.revisit(topic, "2", bed.visitorCookie(token))
        assertEquals("not_answered", bed.errorCode(notAnswered), notAnswered.contentAsString)
        assertNoAnswerText(notAnswered)
    }

    @Test
    fun `복습 목록 - 복습일이 된 언어 주제의 질문이 뜨고 없어진 주제로 세지 않는다`() {
        val (token, visitor) = bed.knownVisitor()
        forEachTopic { topic -> bed.putAttempt(visitor, topic, 2, QuizTestBed.NOW, Grade.WRONG, questionHash = hashOf(2)) }
        bed.clock.advance(Duration.ofDays(1))
        val response = bed.review(bed.visitorCookie(token))
        assertEquals(200, response.status, response.contentAsString)
        val data = bed.data(response)
        assertEquals(0, data["missing_topics"], "언어 주제를 없어진 주제로 셌다: ${response.contentAsString}")
        assertEquals(listOf(DEEP_TOPIC to 2, SHALLOW_TOPIC to 2), entries(data, "items").map { it["topic"] to it["number"] })
        assertNoAnswerText(response)
    }

    // ── 퀴즈가 없는 언어 글 ────────────────────────────────

    @Test
    fun `질문 글이 없는 언어 편은 cs 의 같은 편처럼 404 not_found 이다`() {
        listOf(underCs(WITHOUT_QUESTIONS_TOPIC), WITHOUT_QUESTIONS_TOPIC).forEach { topic ->
            LanguagesQuizContent.installFiles(bed.notes, mapOf("$topic/README.md" to "# 기초\n"))
            val (token, _) = bed.knownVisitor()
            listOf(bed.questions(topic), bed.submit(answerBody(topic, 1)), bed.revisit(topic, "1", bed.visitorCookie(token))).forEach { response ->
                assertEquals(404, response.status, "topic=$topic ${response.contentAsString}")
                assertEquals("not_found", bed.errorCode(response), "topic=$topic")
            }
        }
        assertTrue(bed.fake.attempts.isEmpty(), "퀴즈가 없는 편에 답이 저장됐다")
    }

    @Test
    fun `질문을 제목 꼴로 적은 언어 글은 cs 의 같은 글처럼 예외가 아니라 퀴즈 없음으로 200 이다`() {
        val headingQuestions = LanguagesQuizContent.QUESTIONS.replace("\n1. ", "\n### 1. ").replace("\n2. ", "\n### 2. ")
        listOf(underCs(DEEP_TOPIC), DEEP_TOPIC).forEach { topic ->
            LanguagesQuizContent.install(bed.notes, topic, headingQuestions)
            val response = bed.questions(topic)
            assertEquals(200, response.status, "topic=$topic ${response.contentAsString}")
            val data = bed.data(response)
            assertEquals(false, data["quiz_available"], "topic=$topic")
            assertEquals("NO_NUMBERED_QUESTION", data["unavailable_reason"], "topic=$topic")
            assertNoAnswerText(response)
        }
    }

    // ── 받지 않는다 ───────────────────────────────────────

    @Test
    fun `cs 가 거절하는 꼴은 뿌리를 languages 로 바꿔도 질문 목록과 답과 다시 보기가 같은 응답으로 거절하고 글과 기록에 닿지 않는다`() {
        REJECTED.forEach { path -> listOf(CS, LANGUAGES).forEach { root -> LanguagesQuizContent.install(bed.notes, path.at(root)) } }
        val (token, _) = bed.knownVisitor()
        val cookie = bed.visitorCookie(token)
        val wrong = REJECTED.flatMap { path ->
            listOf(CS, LANGUAGES).flatMap { root ->
                val topic = path.at(root)
                mapOf("질문 목록" to bed.questions(topic), "답을 냄" to bed.submit(answerBody(topic, 1), cookie), "다시 보기" to bed.revisit(topic, "1", cookie))
                    .filterValues { it.status != 422 || bed.errorCode(it) != "invalid_request" }
                    .map { (site, response) -> "[$site · $root · ${path.what}] ${response.status}" }
            }
        }
        assertEquals(emptyList<String>(), wrong, "422 invalid_request 가 아닌 응답")
        assertEquals(emptyList<String>(), bed.notes.everyReadPath(), "거절한 경로의 글을 읽었다")
        assertTrue(bed.fake.attempts.isEmpty(), "거절한 경로에 답이 저장됐다")
    }

    @Test
    fun `복습 목록 - 저장된 시도의 주제가 받지 않는 꼴이면 cs 와 같이 글을 읽지 않고 없어진 주제로 센다`() {
        listOf(CS, LANGUAGES).forEach { root ->
            val (token, visitor) = bed.knownVisitor()
            REJECTED.forEach { path ->
                LanguagesQuizContent.install(bed.notes, path.at(root))
                bed.putAttempt(visitor, path.at(root), 1, QuizTestBed.NOW.minus(Duration.ofDays(3)), Grade.WRONG, questionHash = hashOf(1))
            }
            val data = bed.data(bed.review(bed.visitorCookie(token)))
            assertEquals(emptyList<Any>(), data["items"], root)
            assertEquals(REJECTED.size, data["missing_topics"], root)
        }
        assertEquals(emptyList<String>(), bed.notes.everyReadPath(), "받지 않는 경로의 글을 읽었다")
    }
}
