package xyz.junproject.backend.study.api

import jakarta.servlet.http.Cookie
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders
import xyz.junproject.backend.quiz.domain.QuizSplitResult
import xyz.junproject.backend.quiz.domain.QuizSplitter
import xyz.junproject.backend.study.RetrieveFixture
import xyz.junproject.backend.study.RetrieveFixture.ALPHA
import xyz.junproject.backend.study.RetrieveFixture.TOPIC
import xyz.junproject.backend.study.StudyTestBed
import xyz.junproject.backend.study.answer
import xyz.junproject.backend.study.confirm
import xyz.junproject.backend.study.connect
import xyz.junproject.backend.study.giveUp
import xyz.junproject.backend.study.hint
import xyz.junproject.backend.study.installRetrieve
import xyz.junproject.backend.study.questionOf
import xyz.junproject.backend.study.retrieveTopic
import xyz.junproject.backend.study.suggest
import xyz.junproject.backend.study.visitorAtAlphaQuiz
import java.time.Duration
import java.util.UUID

/**
 * 인출의 경계 — 명세 "조각 3b 의 계약 — 고침 1"의 1 · 2 · 3 · 10 · 16 · 18.
 * - 학습 흐름의 질문 상태는 학습 흐름의 기록으로만 — 위키 퀴즈의 시도는 세지 않는다 · 위키의 attempt_id 를 학습 answers 가 받으면 409 `id_taken`.
 * - `POST /api/quiz/grades` 는 학습 흐름의 시도를 409 `study_attempt` 로 거절한다.
 * - 확정 전의 학습 시도는 복습 · 질문 상태에 들지 않는다 · 확정되면 기존 퀴즈 화면에 보인다.
 * - 멱등 · 남의 번호 · 쿠키 없음(S3b 의 POST 는 방문자를 만들지 않는다 — 409 `not_current`).
 * - 힌트를 쓴 맞음은 복습 단계를 올리지 않는다(3일 단계의 복습일에 → 1일).
 * - 로그에 초안 · 답 · 연결이 없다.
 */
class StudyRetrieveBoundaryTest {
    private val bed = StudyTestBed().also { it.installRetrieve() }

    @AfterEach
    fun close() = bed.close()

    private fun q1(response: MockHttpServletResponse) = bed.questionOf(bed.data(response), ALPHA.order, "Q1")

    private fun questionHash(number: Int) = (QuizSplitter.split(RetrieveFixture.QUESTIONS, RetrieveFixture.ANSWERS) as QuizSplitResult.Split)
        .questions.single { it.number == number }.hash

    /** 위키 퀴즈의 답 — 저장된 시도 번호 */
    private fun wikiAnswer(cookie: Cookie, number: Int = 1, attemptId: UUID = UUID.randomUUID()): UUID {
        val response = bed.post("/api/quiz/answers", mapOf("attempt_id" to attemptId.toString(), "topic" to TOPIC, "question_number" to number,
            "answer" to "위키에서 낸 답", "content_sha" to bed.notes.head, "question_hash" to questionHash(number)), cookie)
        assertEquals(true, bed.data(response)["saved"], "준비: 위키의 답이 저장되지 않았다: ${bed.text(response)}")
        return attemptId
    }

    private fun wikiGrade(cookie: Cookie, attemptId: UUID, grade: String) =
        bed.post("/api/quiz/grades", mapOf("attempt_id" to attemptId.toString(), "grade" to grade), cookie)

    @Suppress("UNCHECKED_CAST")
    private fun quizStatus(cookie: Cookie, number: Int = 1): Map<String, Any?>? {
        val data = bed.data(bed.perform(MockMvcRequestBuilders.get("/api/quiz/questions").param("topic", TOPIC).cookie(cookie)))
        return (data["questions"] as List<Map<String, Any?>>).single { (it["number"] as Number).toInt() == number }["status"] as Map<String, Any?>?
    }

    // ── 위키와 학습의 경계(고침 1 의 1 · 2) ──────────────

    @Test
    fun `위키에서 먼저 풀어도 학습 흐름의 질문은 ANSWER 부터이다`() {
        val cookie = bed.knownVisitor()
        wikiGrade(cookie, wikiAnswer(cookie), "CORRECT")
        bed.predictAndContrast(ALPHA.order, cookie, TOPIC)
        assertEquals("ANSWER", q1(bed.retrieveTopic(cookie))["state"], "위키의 시도가 학습 흐름의 상태를 바꿨다")
    }

    @Test
    fun `위키에만 있는 시도 번호를 학습 답으로 보내면 409 id_taken 이다`() {
        val cookie = bed.visitorAtAlphaQuiz()
        val wikiId = wikiAnswer(cookie)
        val response = bed.answer("Q1", cookie, attemptId = wikiId)
        assertEquals(409, response.status, bed.text(response))
        assertEquals("id_taken", bed.errorCode(response))
    }

    @Test
    fun `학습 흐름의 시도는 기존 채점 API 로 채점되지 않는다`() {
        val cookie = bed.visitorAtAlphaQuiz()
        val attemptId = UUID.randomUUID()
        bed.answer("Q1", cookie, attemptId = attemptId)
        val graded = wikiGrade(cookie, attemptId, "CORRECT")
        assertEquals(409, graded.status, bed.text(graded))
        assertEquals("study_attempt", bed.errorCode(graded))
        assertEquals("CONFIRM", q1(bed.retrieveTopic(cookie))["state"], "기존 채점 API 가 학습 시도를 채점했다")
        assertEquals("PARTIAL", q1(bed.confirm(attemptId, listOf(true, false, false), cookie))["grade"], "확정이 버려졌다")
    }

    @Test
    fun `확정 전의 학습 시도는 질문 상태와 복습에 들지 않고 확정되면 기존 퀴즈 화면에 보인다`() {
        val plain = bed.knownVisitor()
        val cookie = bed.visitorAtAlphaQuiz()
        val attemptId = UUID.randomUUID()
        assertEquals(200, bed.answer("Q1", cookie, attemptId = attemptId).status, "준비: 학습 답이 저장되지 않았다")
        assertEquals(quizStatus(plain), quizStatus(cookie), "확정 전의 학습 시도가 질문 상태에 들었다(채점 대기)")
        val review = { visitor: Cookie -> bed.data(bed.perform(MockMvcRequestBuilders.get("/api/quiz/review").cookie(visitor))) }
        assertEquals(review(plain), review(cookie), "확정 전의 학습 시도가 복습에 들었다")

        bed.confirm(attemptId, listOf(true, false, false), cookie)
        val status = quizStatus(cookie) ?: fail("확정된 학습 시도가 질문 상태에 없다")
        assertEquals(true, status["answered"])
        assertEquals("ONE_DAY", status["stage"])
        assertEquals(false, status["awaiting_grade"])
    }

    @Test
    fun `포기는 기존 퀴즈 화면에 틀림의 시도로 보인다`() {
        val cookie = bed.visitorAtAlphaQuiz()
        assertEquals(200, bed.giveUp("Q1", cookie).status, "준비: 포기가 저장되지 않았다")
        val status = quizStatus(cookie) ?: fail("포기가 질문 상태에 없다")
        assertEquals(true, status["answered"])
        assertEquals("ONE_DAY", status["stage"])
    }

    @Test
    fun `위키의 채점 안 된 시도는 지금처럼 채점 대기다`() {
        val cookie = bed.knownVisitor()
        wikiAnswer(cookie)
        assertEquals(true, quizStatus(cookie)?.get("awaiting_grade"), "위키 시도의 채점 대기가 바뀌었다")
    }

    // ── 멱등 · 남의 번호 · 쿠키(고침 1 의 10) ─────────────

    @Test
    fun `같은 시도 번호의 재전송은 처음 결과이고 시도가 늘지 않는다`() {
        val cookie = bed.visitorAtAlphaQuiz()
        val attemptId = UUID.randomUUID()
        bed.answer("Q1", cookie, attemptId = attemptId)
        val again = bed.answer("Q1", cookie, answer = "다시 보낸 다른 답의 글입니다 열자 넘게", attemptId = attemptId)
        assertEquals(200, again.status, bed.text(again))
        val question = q1(again)
        assertEquals("CONFIRM", question["state"])
        assertEquals(1, (question["attempt_ordinal"] as Number).toInt(), "재전송이 시도를 늘렸다")
    }

    @Test
    fun `남의 시도 번호는 409 id_taken 이고 남의 요소 답이 실리지 않는다`() {
        val owner = bed.visitorAtAlphaQuiz()
        val attemptId = UUID.randomUUID()
        bed.answer("Q1", owner, attemptId = attemptId)
        val other = bed.visitorAtAlphaQuiz()
        val taken = bed.answer("Q1", other, attemptId = attemptId)
        assertEquals(409, taken.status, bed.text(taken))
        assertEquals("id_taken", bed.errorCode(taken))
        listOf("ELEMENT-Q1-1-MARK", "LEARNER-ANSWER-MARK").forEach { assertFalse(bed.text(taken).contains(it), "id_taken 에 $it 가 실렸다") }
        listOf(bed.confirm(attemptId, listOf(true, true, true), other), bed.suggest(attemptId, other)).forEach { response ->
            assertTrue(response.status in setOf(404, 409), "남의 시도를 확정 · 제안했다: ${response.status} ${bed.text(response)}")
        }
        assertEquals(0, bed.grader.calls.get(), "남의 시도로 Claude 를 불렀다")
    }

    @Test
    fun `쿠키가 없거나 모르는 방문자의 인출 요청은 409 not_current 이고 방문자를 만들지 않는다`() {
        val unknown = Cookie(StudyTestBed.VISITOR_COOKIE, "U".repeat(43))
        listOf<Cookie?>(null, unknown).forEach { cookie ->
            val responses = listOf(bed.hint("Q1", RetrieveFixture.draft(1), cookie), bed.answer("Q1", cookie), bed.giveUp("Q1", cookie),
                bed.confirm(UUID.randomUUID(), listOf(true), cookie), bed.connect(listOf("연결 쓰기의 글입니다 열자 넘게"), cookie))
            responses.forEach { response ->
                assertEquals(409, response.status, "(${cookie?.value?.take(3)}) ${bed.text(response)}")
                assertNull(bed.visitorCookieOf(response), "쿠키를 놓았다")
            }
        }
        assertTrue(bed.fake.visitorsByHash.isEmpty(), "인출 요청이 방문자를 만들었다")
    }

    @Test
    fun `인출 API 의 모든 응답에 Cache-Control no-store 가 있다`() {
        val cookie = bed.visitorAtAlphaQuiz()
        val attemptId = UUID.randomUUID()
        val responses = listOf(bed.hint("Q1", RetrieveFixture.draft(1), cookie), bed.hint("Q1", "짧다", cookie), bed.answer("Q1", cookie, attemptId = attemptId),
            bed.suggest(attemptId, cookie), bed.confirm(attemptId, listOf(true), cookie), bed.confirm(attemptId, listOf(true, true, true), cookie),
            bed.connect(listOf("연결 쓰기의 글입니다 열자 넘게"), cookie))
        assertTrue(setOf(200, 422, 409).all { status -> responses.any { it.status == status } }, "준비: 응답 코드의 갈래가 기대와 다르다: ${responses.map { it.status }}")
        responses.forEach { response ->
            assertTrue(response.getHeader("Cache-Control")?.contains("no-store") == true, "(${response.status}) no-store 가 없다")
        }
    }

    // ── 복습의 assisted(고침 1 의 16) ─────────────────────

    @Test
    fun `3일 단계의 복습일에 힌트를 쓰고 맞히면 1일 단계로 돌아간다`() {
        val cookie = bed.knownVisitor()
        // 오늘 복습이 남은 날에는 새 절의 예측이 잠기므로(조각 4 의 계약 backend 4) 복습일이 오기 전 첫날에 예측 · 대조한다
        bed.predictAndContrast(ALPHA.order, cookie, TOPIC)
        wikiGrade(cookie, wikiAnswer(cookie), "CORRECT")                     // 첫날 맞음 → 1일 단계
        bed.clock.advance(Duration.ofDays(1))
        wikiGrade(cookie, wikiAnswer(cookie), "CORRECT")                     // 복습일에 맞음 → 3일 단계
        assertEquals("THREE_DAYS", quizStatus(cookie)?.get("stage"), "준비: 3일 단계가 아니다")
        bed.clock.advance(Duration.ofDays(3))
        bed.hint("Q1", RetrieveFixture.draft(1), cookie)
        val attemptId = UUID.randomUUID()
        bed.answer("Q1", cookie, attemptId = attemptId)
        assertEquals("CORRECT", q1(bed.confirm(attemptId, listOf(true, true, true), cookie))["grade"])
        assertEquals("ONE_DAY", quizStatus(cookie)?.get("stage"), "힌트를 쓴 맞음이 복습 단계를 올렸다")
    }

    @Test
    fun `3일 단계의 복습일에 힌트 없이 맞히면 지금처럼 단계가 오른다`() {
        val cookie = bed.knownVisitor()
        bed.predictAndContrast(ALPHA.order, cookie, TOPIC)                  // 복습일 전에(조각 4 — 오늘 복습이 남으면 새 절이 잠긴다)
        wikiGrade(cookie, wikiAnswer(cookie), "CORRECT")
        bed.clock.advance(Duration.ofDays(1))
        wikiGrade(cookie, wikiAnswer(cookie), "CORRECT")
        bed.clock.advance(Duration.ofDays(3))
        val attemptId = UUID.randomUUID()
        assertEquals(200, bed.answer("Q1", cookie, attemptId = attemptId).status, "준비: 학습 답")
        assertEquals(200, bed.confirm(attemptId, listOf(true, true, true), cookie).status, "준비: 확정")
        assertEquals("SEVEN_DAYS", quizStatus(cookie)?.get("stage"), "도움 없는 맞음이 단계를 올리지 않았다")
    }

    // ── 로그(고침 1 의 18) ───────────────────────────────

    @Test
    fun `초안 답 연결 쓰기의 글은 로그에 없다`() {
        val cookie = bed.visitorAtAlphaQuiz()
        bed.hint("Q1", "LOG-DRAFT-MARK 로그에 남으면 안 되는 초안", cookie)
        bed.hint("Q1", "LOG-SHORT-MARK", cookie)
        val attemptId = UUID.randomUUID()
        val answered = bed.answer("Q1", cookie, answer = "LOG-ANSWER-MARK 로그에 남으면 안 되는 답의 글", attemptId = attemptId)
        assertEquals(200, answered.status, "준비: 답이 저장되지 않았다")
        bed.confirm(attemptId, listOf(true, true, true), cookie)
        bed.connect(listOf("LOG-CONNECTION-MARK 로그에 남으면 안 되는 연결"), cookie)
        val marks = listOf("LOG-DRAFT-MARK", "LOG-SHORT-MARK", "LOG-ANSWER-MARK", "LOG-CONNECTION-MARK", "ELEMENT-Q1", "ANSWER-R1-MARK", "HINT-Q1")
        val leaked = bed.logs.lines.filter { line -> marks.any { line.contains(it) } }
        assertTrue(leaked.isEmpty(), "로그에 학습자의 글이나 정답 조각이 남았다: $leaked")
    }
}
