package xyz.junproject.backend.study.api

import jakarta.servlet.http.Cookie
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import xyz.junproject.backend.progress.domain.Grade
import xyz.junproject.backend.progress.usecase.AnswerSubmission
import xyz.junproject.backend.progress.usecase.StudyHint
import xyz.junproject.backend.quiz.api.QuizController
import xyz.junproject.backend.quiz.usecase.QuizService
import xyz.junproject.backend.shared.api.GlobalErrorHandler
import xyz.junproject.backend.study.NewQuestionFixture
import xyz.junproject.backend.study.NewQuestionFixture.ALPHA
import xyz.junproject.backend.study.NewQuestionFixture.MIXED_TOPIC
import xyz.junproject.backend.study.ReviewFixture
import xyz.junproject.backend.study.ReviewFixture.december
import xyz.junproject.backend.study.RetrieveFixture
import xyz.junproject.backend.study.StudyFixture
import xyz.junproject.backend.study.StudyTestBed
import xyz.junproject.backend.study.answer
import xyz.junproject.backend.study.confirm
import xyz.junproject.backend.study.hint
import xyz.junproject.backend.study.installNewQuestions
import xyz.junproject.backend.study.seedAttempt
import xyz.junproject.backend.study.visitorIdOf
import java.time.Duration
import java.util.UUID

/**
 * 새 질문의 기록과 위키 쪽 읽기의 경계 — 명세 "조각 5 의 계약 — 새 질문 N 을 받는다" 4 와 "고침 1"의 1 · 2 · 11.
 * - **글자까지 같아야 하는 것**: 위키의 퀴즈(`/api/quiz/questions` · 질문 상태 · 다시 보기) · `/api/quiz/review`(목록 · `missing_questions` · 잘림 —
 *   음수 번호의 줄은 SQL 의 LIMIT 앞에서 빠지고 없는 질문으로도 세지 않는다).
 * - **새 질문도 세는 것**: 하루 한도(힌트 · 답) · "내 기록"의 수와 지우기.
 * 새 질문의 기록은 저장의 꼴(`question_number = -k`)로 심거나 학습 흐름(HTTP)으로 만든다. 학습 경로 · 날짜별 공부량은 [xyz.junproject.backend.learning.LearningNewQuestionRecordsTest].
 */
class NewQuestionRecordsBoundaryTest {
    private val bed = StudyTestBed().also { it.installNewQuestions() }

    @AfterEach
    fun close() = bed.close()

    private fun seedNew(cookie: Cookie, k: Int, at: java.time.Instant, grade: Grade?) =
        bed.seedAttempt(cookie, MIXED_TOPIC, -k, at, grade, questionHash = NewQuestionFixture.newHashOf("N$k"))

    private fun seedOld(cookie: Cookie, n: Int, at: java.time.Instant, grade: Grade?) = bed.seedAttempt(cookie, MIXED_TOPIC, n, at, grade)

    private fun get(path: String, cookie: Cookie, vararg params: Pair<String, String>): MockHttpServletResponse =
        bed.perform(MockMvcRequestBuilders.get(path).apply { params.forEach { (name, value) -> param(name, value) } }.cookie(cookie))

    /** 위키 쪽 읽기의 응답 글(200 이어야 한다) */
    private fun wikiReads(cookie: Cookie): Map<String, String> = linkedMapOf(
        "questions" to get("/api/quiz/questions", cookie, "topic" to MIXED_TOPIC),
        "answers Q1" to get("/api/quiz/answers", cookie, "topic" to MIXED_TOPIC, "number" to "1"),
        "answers Q3" to get("/api/quiz/answers", cookie, "topic" to MIXED_TOPIC, "number" to "3"),
    ).mapValues { (what, response) -> assertEquals(200, response.status, "$what: ${bed.text(response)}"); bed.text(response) }

    // ── 글자까지 같아야 하는 것 ─────────────────────────────

    @Test
    fun `새 질문의 기록이 있어도 위키의 퀴즈 목록과 질문 상태와 다시 보기가 글자까지 같다`() {
        val cookie = bed.knownVisitor()
        seedOld(cookie, 1, december(7), Grade.CORRECT)
        seedOld(cookie, 3, december(6), Grade.WRONG)
        val before = wikiReads(cookie)
        seedNew(cookie, 1, december(7), Grade.CORRECT)
        seedNew(cookie, 3, december(6), Grade.WRONG)
        seedNew(cookie, 3, december(7), null)
        assertEquals(before, wikiReads(cookie))
    }

    @Test
    fun `새 질문의 기록이 있는 방문자와 없는 방문자의 위키 답과 채점 POST 응답이 글자까지 같다`() {
        val plain = bed.knownVisitor()
        val withNew = bed.knownVisitor()
        listOf(plain, withNew).forEach { cookie ->
            seedOld(cookie, 1, december(7), Grade.CORRECT)
            seedOld(cookie, 3, december(6), Grade.WRONG)
        }
        seedNew(withNew, 1, december(7), Grade.CORRECT)
        seedNew(withNew, 3, december(6), Grade.WRONG)
        seedNew(withNew, 3, december(7), null)

        fun wikiPosts(cookie: Cookie): List<String> {
            val attemptId = UUID.randomUUID()
            val answered = bed.post("/api/quiz/answers", linkedMapOf("attempt_id" to attemptId.toString(), "topic" to MIXED_TOPIC, "question_number" to 3,
                "answer" to "WIKI-ANSWER-MARK 위키에서 낸 답", "content_sha" to bed.notes.head, "question_hash" to ReviewFixture.hashOf(MIXED_TOPIC, 3)), cookie)
            assertEquals(200, answered.status, bed.text(answered))
            val graded = bed.post("/api/quiz/grades", linkedMapOf("attempt_id" to attemptId.toString(), "grade" to "PARTIAL"), cookie)
            assertEquals(200, graded.status, bed.text(graded))
            return listOf(answered, graded).map { bed.text(it).replace(attemptId.toString(), "ATTEMPT-ID") }
        }
        assertEquals(wikiPosts(plain), wikiPosts(withNew))
    }

    @Test
    fun `새 질문의 기록이 있어도 위키의 오늘 복습할 것은 목록 missing_questions 잘림이 글자까지 같다`() {
        val cookie = bed.knownVisitor()
        seedOld(cookie, 1, december(7), Grade.CORRECT)
        seedOld(cookie, 2, december(6), Grade.WRONG)
        val before = get("/api/quiz/review", cookie)
        assertEquals(200, before.status, bed.text(before))
        assertTrue(bed.text(before).contains("\"missing_questions\":0"), "준비: ${bed.text(before)}")
        seedNew(cookie, 1, december(7), Grade.CORRECT)
        seedNew(cookie, 3, december(6), Grade.WRONG)
        assertEquals(bed.text(before), bed.text(get("/api/quiz/review", cookie)))
    }

    @Test
    fun `위키의 오늘 복습할 것이 읽는 시도의 창은 새 질문의 줄을 세지 않는다`() {
        // 창을 3줄로 줄인 위키 퀴즈 — 같은 저장소 · 같은 글 저장소
        val narrow = QuizService(bed.notes, bed.progress, bed.chatHistory, bed.clock, bed.logs.requestLog, reviewAttemptLimit = 3,
            newVisitorLimit = bed.newVisitorLimit)
        val mockMvc = MockMvcBuilders.standaloneSetup(QuizController(narrow, bed.logs.requestLog))
            .setControllerAdvice(GlobalErrorHandler(bed.logs.requestLog)).build()
        val cookie = bed.knownVisitor()
        val start = december(7)
        (1..3).forEach { n -> seedOld(cookie, n, start.plus(Duration.ofMinutes(n.toLong())), Grade.CORRECT) }
        // 새 질문의 줄이 더 나중 — 창이 음수 번호의 줄을 세면 기존 질문의 줄이 밀려난다
        (1..2).forEach { k -> seedNew(cookie, k, start.plus(Duration.ofMinutes(10L + k)), Grade.CORRECT) }
        val response = mockMvc.perform(MockMvcRequestBuilders.get("/api/quiz/review").cookie(cookie)).andReturn().response
        val data = bed.data(response)
        assertEquals(false, data["truncated"], "새 질문의 줄이 창을 넘겨 잘렸다: ${bed.text(response)}")
        assertEquals(0, (data["missing_questions"] as Number).toInt(), "새 질문의 줄을 없는 질문으로 셌다")
        @Suppress("UNCHECKED_CAST")
        val numbers = (data["items"] as List<Map<String, Any?>>).filter { it["topic"] == MIXED_TOPIC }.map { (it["number"] as Number).toInt() }
        assertEquals(listOf(1, 2, 3), numbers.sorted(), "새 질문의 줄이 기존 질문의 줄을 창 밖으로 밀어냈다")
    }

    // ── 새 질문도 세는 것 ─────────────────────────────────

    @Test
    fun `하루 시도 한도는 새 질문의 답도 센다`() {
        val cookie = bed.knownVisitor()
        bed.predictAndContrast(ALPHA.order, cookie, MIXED_TOPIC)
        val visitorId = bed.visitorIdOf(cookie)
        val plainHash = ReviewFixture.hashOf(StudyFixture.PLAIN_TOPIC, 1)
        repeat(999) {
            bed.fake.put(visitorId, AnswerSubmission(UUID.randomUUID(), StudyFixture.PLAIN_TOPIC, 1, "심어 둔 답", bed.notes.head, plainHash), bed.clock.instant())
        }
        val newAnswer = bed.answer("N3", cookie, topic = MIXED_TOPIC)
        assertEquals(200, newAnswer.status, "준비: 1000번째 시도(새 질문): ${bed.text(newAnswer)}")
        val refused = bed.answer("Q3", cookie, topic = MIXED_TOPIC)
        assertEquals(429, refused.status, "새 질문의 답이 하루 시도 수에 들지 않았다: ${bed.text(refused)}")
        assertEquals("daily_limit", bed.errorCode(refused))
    }

    @Test
    fun `하루 힌트 한도는 새 질문의 힌트도 센다`() {
        val cookie = bed.knownVisitor()
        bed.predictAndContrast(ALPHA.order, cookie, MIXED_TOPIC)
        val visitorId = bed.visitorIdOf(cookie)
        repeat(299) { slot ->
            bed.fake.studyHints += visitorId to StudyHint(UUID.randomUUID(), "cs/os/70-elsewhere-$slot", 1, 1, RetrieveFixture.draft(slot), bed.clock.instant())
        }
        assertEquals(200, bed.hint("N3", RetrieveFixture.draft(1), cookie, topic = MIXED_TOPIC).status, "준비: 300번째 힌트(새 질문)")
        val refused = bed.hint("Q3", RetrieveFixture.draft(1), cookie, topic = MIXED_TOPIC)
        assertEquals(429, refused.status, "새 질문의 힌트가 하루 힌트 수에 들지 않았다: ${bed.text(refused)}")
        assertEquals("daily_limit", bed.errorCode(refused))
    }

    @Test
    fun `내 기록의 수는 새 질문의 시도도 세고 내 기록 지우기는 새 질문의 시도와 힌트도 지운다`() {
        val cookie = bed.knownVisitor()
        bed.predictAndContrast(ALPHA.order, cookie, MIXED_TOPIC)     // 복습일인 기록을 심기 전에(오늘 복습이 남으면 새 절을 예측하지 못한다)
        seedOld(cookie, 1, december(7), Grade.CORRECT)
        assertEquals(200, bed.hint("N3", RetrieveFixture.draft(1), cookie, topic = MIXED_TOPIC).status, "준비: N3 의 힌트")
        val attemptId = UUID.randomUUID()
        assertEquals(200, bed.answer("N3", cookie, attemptId = attemptId, topic = MIXED_TOPIC).status, "준비: N3 의 답")
        assertEquals(200, bed.confirm(attemptId, listOf(true, true), cookie).status, "준비: N3 의 확정")
        val visitorId = bed.visitorIdOf(cookie)

        val counts = bed.data(get("/api/quiz/my-records", cookie))
        assertEquals(2, (counts["quiz_attempts"] as Number).toInt(), "내 기록의 수가 새 질문의 시도를 세지 않았다")

        val deleted = bed.perform(MockMvcRequestBuilders.delete("/api/quiz/my-records").cookie(cookie))
        assertEquals(200, deleted.status, bed.text(deleted))
        assertEquals(2, (bed.data(deleted)["deleted_attempts"] as Number).toInt())
        assertTrue(bed.fake.attempts.values.none { it.questionNumber < 0 }, "새 질문의 시도가 남았다")
        assertTrue(bed.fake.studyHints.none { it.first == visitorId }, "새 질문의 힌트가 남았다")
        assertFalse(bed.fake.studyAttempts.containsKey(attemptId), "새 질문의 학습 시도가 남았다")
    }
}
