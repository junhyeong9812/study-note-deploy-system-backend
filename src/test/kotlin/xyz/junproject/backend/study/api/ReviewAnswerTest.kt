package xyz.junproject.backend.study.api

import jakarta.servlet.http.Cookie
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.mock.web.MockHttpServletResponse
import xyz.junproject.backend.chat.usecase.EscalateRefusal
import xyz.junproject.backend.chat.usecase.EscalateResult
import xyz.junproject.backend.progress.domain.Grade
import xyz.junproject.backend.progress.usecase.AnswerSubmission
import xyz.junproject.backend.study.RetrieveFixture
import xyz.junproject.backend.study.ReviewFixture
import xyz.junproject.backend.study.ReviewFixture.PLAIN_TOPIC
import xyz.junproject.backend.study.ReviewFixture.STAGED_TOPIC
import xyz.junproject.backend.study.ReviewFixture.december
import xyz.junproject.backend.study.StudyTestBed
import xyz.junproject.backend.study.answer
import xyz.junproject.backend.study.answerItem
import xyz.junproject.backend.study.assertNoMarks
import xyz.junproject.backend.study.confirm
import xyz.junproject.backend.study.dueToday
import xyz.junproject.backend.study.finishReview
import xyz.junproject.backend.study.installReview
import xyz.junproject.backend.study.integrationOf
import xyz.junproject.backend.study.questionOf
import xyz.junproject.backend.study.retrieveTopic
import xyz.junproject.backend.study.reviewAnswer
import xyz.junproject.backend.study.reviewAnswerBody
import xyz.junproject.backend.study.reviewConfirm
import xyz.junproject.backend.study.reviewGiveUp
import xyz.junproject.backend.study.reviewGrade
import xyz.junproject.backend.study.reviewItem
import xyz.junproject.backend.study.reviewSuggest
import xyz.junproject.backend.study.seedAttempt
import xyz.junproject.backend.study.todayData
import xyz.junproject.backend.study.visitorAtAlphaQuiz
import xyz.junproject.backend.study.visitorIdOf
import xyz.junproject.backend.study.wikiAttemptIds
import xyz.junproject.backend.study.wikiStatus
import xyz.junproject.backend.study.usecase.QuotaUse
import java.time.Duration
import java.util.UUID

/**
 * 복습의 답 · 채점 · 포기 — 명세 "조각 4 의 계약" backend 2 · 3 · 5 와 "고침 1"의 1 · 2 · 5 ~ 9 · 13.
 * - 답의 판정 차례(고침 1 의 6): 같은 번호의 재전송(처음 결과) → 남의 · 다른 질문의 번호 409 `id_taken`(위키 · 학습 흐름과의 겹침 포함) →
 *   입력 422 `invalid_request` → 쿠키 없음 · 지운 방문자 409 `not_current` → 409 `question_changed` → 409 `not_in_today` → 409 `pending_attempt` →
 *   409 `variant_changed` → 429 `daily_limit`.
 * - elements 모드(콘텐츠 · 요소가 있는 주제): 답 → 요소 공개 → 제안(Claude) → 확정(RETRY 없이 DONE + 정답 글 · 바꾼 질문의 답).
 *   self 모드: 답 → 정답 글 → 스스로 채점(`/api/review/grades`) → DONE. Claude 를 부르지 않는다.
 * - 바꾼 질문은 서버가 고르고(채점된 복습 시도 수 mod 바꾼 질문 수) · 바꾼 질문으로 답해도 원래 질문의 일정이 움직인다.
 * - 포기는 한 요청에서 틀림 + DONE + 정답 글(답 전 · 확정 대기 중 모두).
 * - 복습 시도(`round='review'`)는 학습 흐름의 상태를 바꾸지 않고 · ASSISTED 는 learn 시도만 본다 · learn 의 답은 복습 시도의 번호를 받지 않는다.
 * 시험대의 오늘 = 2026-12-08(한국).
 */
class ReviewAnswerTest {
    private val bed = StudyTestBed().also { it.installReview() }

    @AfterEach
    fun close() = bed.close()

    private fun itemOf(cookie: Cookie, topic: String, question: String) = reviewItem(bed.todayData(cookie), topic, question)

    private fun assertRejected(response: MockHttpServletResponse, status: Int, code: String, what: String) {
        assertEquals(status, response.status, "$what: ${bed.text(response)}")
        assertEquals(code, bed.errorCode(response), what)
    }

    private fun storedAttemptsOf(topic: String, number: Int) = bed.fake.attempts.values.filter { it.topicPath == topic && it.questionNumber == number }

    // ── elements 모드 ───────────────────────────────────

    @Test
    fun `elements 모드의 답은 저장되고 그 질문의 요소가 공개되며 정답 글과 바꾼 질문의 답은 아직 없다`() {
        val cookie = bed.knownVisitor()
        bed.dueToday(cookie, STAGED_TOPIC, 1)
        val attemptId = UUID.randomUUID()
        val response = bed.answerItem(itemOf(cookie, STAGED_TOPIC, "Q1"), cookie, attemptId = attemptId)
        val item = reviewItem(bed.data(response), STAGED_TOPIC, "Q1")
        assertEquals("CONFIRM", item["state"])
        assertEquals(attemptId.toString(), item["attempt_id"])
        assertEquals((1..3).map { RetrieveFixture.elementText(1, it) }, item["elements"], "기준표는 원래 질문의 요소다")
        assertFalse(item.containsKey("grade"))
        assertNoMarks(bed.text(response), listOf("ANSWER-R1-MARK") + ReviewFixture.VARIANT_ANSWER_MARKS, "확정 전")
        assertTrue(response.getHeader("Cache-Control")?.contains("no-store") == true)
    }

    @Test
    fun `확정은 RETRY 없이 DONE 이고 확정한 요소로 채점하며 정답 글과 바꾼 질문의 답을 싣는다`() {
        val cookie = bed.knownVisitor()
        bed.dueToday(cookie, STAGED_TOPIC, 1)
        bed.dueToday(cookie, STAGED_TOPIC, 3)
        val partialId = UUID.randomUUID()
        bed.answerItem(itemOf(cookie, STAGED_TOPIC, "Q1"), cookie, attemptId = partialId)
        val partial = reviewItem(bed.data(bed.reviewConfirm(partialId, listOf(true, false, true), cookie)), STAGED_TOPIC, "Q1")
        assertEquals("DONE", partial["state"], "복습에는 RETRY 가 없다")
        assertEquals("PARTIAL", partial["grade"])
        assertEquals(ReviewFixture.answerTextOf(STAGED_TOPIC, 1), partial["answer_text"])
        assertEquals(ReviewFixture.VARIANT_ANSWER_Q1_A, partial["variant_answer"])
        assertEquals("ONE_DAY", bed.wikiStatus(cookie, STAGED_TOPIC, 1)?.get("stage"))
        assertEquals("2026-12-09", bed.wikiStatus(cookie, STAGED_TOPIC, 1)?.get("next_review_on"), "부분은 다음 날 다시")

        val correctId = UUID.randomUUID()
        bed.answerItem(itemOf(cookie, STAGED_TOPIC, "Q3"), cookie, attemptId = correctId)
        val correct = reviewItem(bed.data(bed.reviewConfirm(correctId, listOf(true, true), cookie)), STAGED_TOPIC, "Q3")
        assertEquals("DONE", correct["state"])
        assertEquals("CORRECT", correct["grade"])
        assertEquals(ReviewFixture.VARIANT_ANSWER_Q3_A, correct["variant_answer"])
        assertEquals("THREE_DAYS", bed.wikiStatus(cookie, STAGED_TOPIC, 3)?.get("stage"), "도움 없이 복습일에 맞혀 단계가 오르지 않았다")
    }

    @Test
    fun `확정의 요소 수가 다르면 422 이고 채점하지 않는다`() {
        val cookie = bed.knownVisitor()
        bed.dueToday(cookie, STAGED_TOPIC, 1)
        val attemptId = UUID.randomUUID()
        bed.answerItem(itemOf(cookie, STAGED_TOPIC, "Q1"), cookie, attemptId = attemptId)
        assertEquals(422, bed.reviewConfirm(attemptId, listOf(true, true), cookie).status)
        assertEquals("CONFIRM", itemOf(cookie, STAGED_TOPIC, "Q1")["state"])
        assertNull(bed.fake.attempts.getValue(attemptId).grade)
    }

    @Test
    fun `elements 모드의 제안은 Claude 를 한 번 부르고 보인 바꾼 질문과 원래 질문과 원래 요소를 싣는다`() {
        val cookie = bed.loggedIn(bed.knownVisitor())
        bed.dueToday(cookie, STAGED_TOPIC, 1)
        val attemptId = UUID.randomUUID()
        bed.answerItem(itemOf(cookie, STAGED_TOPIC, "Q1"), cookie, attemptId = attemptId)
        bed.grader.answer = { EscalateResult.Answered("1. 있음 | \"둘로 나눠 지키고\"\n2. 없음 | -\n3. 있음 | \"한쪽만 기계를 만진다\"", false) }

        val response = bed.reviewSuggest(attemptId, cookie)
        val item = reviewItem(bed.data(response), STAGED_TOPIC, "Q1")
        @Suppress("UNCHECKED_CAST")
        val suggested = ((item["suggestion"] as Map<String, Any?>)["elements"] as List<Map<String, Any?>>).map { it["present"] to it["quote"] }
        assertEquals(listOf(true to "둘로 나눠 지키고", false to null, true to "한쪽만 기계를 만진다"), suggested)
        assertEquals("CONFIRM", item["state"], "제안만으로 채점됐다")

        val prompt = bed.grader.prompts.single()
        listOf("VARIANT-Q1-A-MARK", "QUESTION-R1-MARK", "LEARNER-ANSWER-MARK", "기준표는 원래 질문의 요소").forEach { mark ->
            assertTrue(prompt.contains(mark), "제안의 재료에 $mark 가 없다")
        }
        (1..3).forEach { assertTrue(prompt.contains("ELEMENT-Q1-$it-MARK"), "원래 질문의 요소 $it 가 없다") }
        listOf("ANSWER-R1-MARK", "VARIANT-ANSWER-Q1-A-MARK", "VARIANT-Q1-B-MARK", "HINT-Q1", "ELEMENT-Q2").forEach { mark ->
            assertFalse(prompt.contains(mark), "제안의 재료에 $mark 가 실렸다")
        }

        assertEquals(200, bed.reviewSuggest(attemptId, cookie).status, "다시 부르면 저장된 결과다")
        assertEquals(1, bed.grader.calls.get(), "같은 시도에 Claude 를 두 번 불렀다")
    }

    @Test
    fun `elements 모드의 제안이 busy 로 거절되면 저장하지 않아 다시 부르면 제안을 받는다`() {
        val cookie = bed.loggedIn(bed.knownVisitor())
        bed.dueToday(cookie, STAGED_TOPIC, 1)
        val attemptId = UUID.randomUUID()
        bed.answerItem(itemOf(cookie, STAGED_TOPIC, "Q1"), cookie, attemptId = attemptId)
        bed.grader.answer = { EscalateResult.Refused(EscalateRefusal.BUSY) }
        assertEquals(429, bed.reviewSuggest(attemptId, cookie).status)
        assertFalse(itemOf(cookie, STAGED_TOPIC, "Q1").containsKey("suggestion"), "busy 가 실패로 저장되었다(표지 줄)")

        bed.grader.answer = { EscalateResult.Answered("1. 없음 | -\n2. 없음 | -\n3. 없음 | -", false) }
        val again = bed.reviewSuggest(attemptId, cookie)
        assertEquals(200, again.status, "자리가 난 뒤 다시 부르지 못했다: ${bed.text(again)}")
        @Suppress("UNCHECKED_CAST")
        val suggestion = reviewItem(bed.data(again), STAGED_TOPIC, "Q1")["suggestion"] as Map<String, Any?>
        assertEquals(3, (suggestion["elements"] as? List<*>)?.size, "제안이 요소가 아니다: $suggestion")
        assertEquals(2, bed.grader.calls.get())
    }

    @Test
    fun `복습의 제안도 로그인한 사람만 받고 단계 학습과 같은 한도로 센다`() {
        val anonymous = bed.knownVisitor()
        bed.dueToday(anonymous, STAGED_TOPIC, 1)
        val attemptId = UUID.randomUUID()
        bed.answerItem(itemOf(anonymous, STAGED_TOPIC, "Q1"), anonymous, attemptId = attemptId)
        val refused = bed.reviewSuggest(attemptId, anonymous)
        assertEquals(403, refused.status)
        assertEquals("login_required", bed.errorCode(refused))
        assertEquals(0, bed.grader.calls.get() + bed.gradingQuota.asked.size + bed.gradingClaim.asked.size, "Claude · 한도 · 점유를 썼다")
        assertFalse(itemOf(anonymous, STAGED_TOPIC, "Q1").containsKey("suggestion"), "표지 줄을 남겼다")

        val member = bed.loggedIn(anonymous, owner = false)
        bed.gradingQuota.answer = QuotaUse.EveryoneLimit
        val limited = bed.reviewSuggest(attemptId, member)
        assertEquals(429, limited.status)
        assertEquals("daily_limit_all", bed.errorCode(limited))
        assertFalse(itemOf(member, STAGED_TOPIC, "Q1").containsKey("suggestion"), "한도가 실패로 저장되었다")
        bed.gradingQuota.answer = QuotaUse.Granted()
        bed.grader.answer = { EscalateResult.Answered("1. 없음 | -\n2. 없음 | -\n3. 없음 | -", false) }
        assertEquals(200, bed.reviewSuggest(attemptId, member).status)
        assertEquals(listOf(false, false), bed.gradingQuota.asked.map { it.owner })
    }

    // ── self 모드 ───────────────────────────────────────

    @Test
    fun `콘텐츠가 없는 주제의 복습은 스스로 채점이고 Claude 를 부르지 않는다`() {
        val cookie = bed.loggedIn(bed.knownVisitor())
        bed.dueToday(cookie, PLAIN_TOPIC, 1)
        val item = itemOf(cookie, PLAIN_TOPIC, "Q1")
        assertEquals("self", item["mode"])
        val attemptId = UUID.randomUUID()
        val answered = reviewItem(bed.data(bed.answerItem(item, cookie, attemptId = attemptId)), PLAIN_TOPIC, "Q1")
        assertEquals("GRADE", answered["state"])
        assertEquals(ReviewFixture.answerTextOf(PLAIN_TOPIC, 1), answered["answer_text"])
        assertFalse(answered.containsKey("elements"))

        val suggestion = bed.reviewSuggest(attemptId, cookie)
        assertNotEquals(200, suggestion.status, "self 모드의 시도에 제안을 받았다: ${bed.text(suggestion)}")
        val done = reviewItem(bed.data(bed.reviewGrade(attemptId, "PARTIAL", cookie)), PLAIN_TOPIC, "Q1")
        assertEquals("DONE", done["state"])
        assertEquals("PARTIAL", done["grade"])
        assertEquals(0, bed.grader.calls.get(), "self 모드에서 Claude 를 불렀다")
        assertTrue(bed.gradingQuota.asked.isEmpty(), "self 모드에서 채점 제안의 한도를 썼다")
    }

    // ── 바꾼 질문(backend 5 · 고침 1 의 5) ─────────────────

    @Test
    fun `바꾼 질문으로 답해도 원래 질문의 번호와 해시로 기록되어 그 일정이 움직인다`() {
        val cookie = bed.knownVisitor()
        bed.dueToday(cookie, STAGED_TOPIC, 1)
        val item = itemOf(cookie, STAGED_TOPIC, "Q1")
        assertEquals(ReviewFixture.VARIANT_Q1_A, item["text"], "준비: 바꾼 질문이 보이지 않는다")
        val attemptId = UUID.randomUUID()
        bed.answerItem(item, cookie, attemptId = attemptId)
        assertEquals(200, bed.reviewConfirm(attemptId, listOf(true, true, true), cookie).status)

        assertEquals("THREE_DAYS", bed.wikiStatus(cookie, STAGED_TOPIC, 1)?.get("stage"))
        assertEquals("2026-12-11", bed.wikiStatus(cookie, STAGED_TOPIC, 1)?.get("next_review_on"))
        assertTrue(attemptId.toString() in bed.wikiAttemptIds(cookie, STAGED_TOPIC, 1), "복습 시도가 원래 질문의 지금 시도로 보이지 않는다")
        val stored = bed.fake.attempts.getValue(attemptId)
        assertEquals(1 to ReviewFixture.hashOf(STAGED_TOPIC, 1), stored.questionNumber to stored.questionHash)
    }

    @Test
    fun `바꾼 질문은 채점된 복습 시도 수에 따라 서버가 돌려 가며 고른다`() {
        val cookie = bed.knownVisitor()
        bed.dueToday(cookie, STAGED_TOPIC, 1)
        val first = itemOf(cookie, STAGED_TOPIC, "Q1")
        assertEquals(0, (first["variant"] as Number).toInt())
        assertEquals(ReviewFixture.VARIANT_Q1_A, first["text"])
        bed.finishReview(cookie, STAGED_TOPIC, "Q1")                       // 맞음 → 3일 단계 · 다음 12-11

        bed.clock.advance(Duration.ofDays(3))
        val second = itemOf(cookie, STAGED_TOPIC, "Q1")
        assertEquals(1, (second["variant"] as Number).toInt(), "채점된 복습 시도 1 mod 2")
        assertEquals(ReviewFixture.VARIANT_Q1_B, second["text"])
        bed.finishReview(cookie, STAGED_TOPIC, "Q1", present = false)     // 틀림 → 1일 단계 · 다음 12-12

        bed.clock.advance(Duration.ofDays(1))
        val third = itemOf(cookie, STAGED_TOPIC, "Q1")
        assertEquals(0, (third["variant"] as Number).toInt(), "채점된 복습 시도 2 mod 2")
        assertEquals(ReviewFixture.VARIANT_Q1_A, third["text"])
    }

    @Test
    fun `채점하지 않은 복습 시도는 바꾼 질문의 차례를 넘기지 않는다`() {
        val cookie = bed.knownVisitor()
        bed.dueToday(cookie, STAGED_TOPIC, 1)
        bed.answerItem(itemOf(cookie, STAGED_TOPIC, "Q1"), cookie)
        assertEquals(0, (itemOf(cookie, STAGED_TOPIC, "Q1")["variant"] as Number).toInt())
    }

    @Test
    fun `답의 variant 가 서버가 고른 것과 다르면 409 variant_changed 이다`() {
        val cookie = bed.knownVisitor()
        bed.dueToday(cookie, STAGED_TOPIC, 1)
        bed.dueToday(cookie, PLAIN_TOPIC, 1)
        val staged = itemOf(cookie, STAGED_TOPIC, "Q1")
        assertRejected(bed.reviewAnswer(reviewAnswerBody(staged, UUID.randomUUID(), "내 답의 글", variant = 1), cookie), 409, "variant_changed", "다른 바꾼 질문")
        assertRejected(bed.reviewAnswer(reviewAnswerBody(staged, UUID.randomUUID(), "내 답의 글", variant = null), cookie), 409, "variant_changed", "원래 질문")
        val plain = itemOf(cookie, PLAIN_TOPIC, "Q1")
        assertRejected(bed.reviewAnswer(reviewAnswerBody(plain, UUID.randomUUID(), "내 답의 글", variant = 0), cookie), 409, "variant_changed",
            "self 모드는 variant 가 늘 null")
        assertEquals(1, storedAttemptsOf(STAGED_TOPIC, 1).size, "거절된 답이 저장됐다(심어 둔 시도만 있어야 한다)")
        assertEquals(1, storedAttemptsOf(PLAIN_TOPIC, 1).size, "거절된 답이 저장됐다(심어 둔 시도만 있어야 한다)")
    }

    // ── 판정의 차례(고침 1 의 6) ────────────────────────────

    @Test
    fun `같은 시도 번호를 다시 보내면 처음 결과를 돌려주고 새 시도를 넣지 않는다`() {
        val cookie = bed.knownVisitor()
        bed.dueToday(cookie, PLAIN_TOPIC, 1)
        val item = itemOf(cookie, PLAIN_TOPIC, "Q1")
        val attemptId = UUID.randomUUID()
        assertEquals(200, bed.answerItem(item, cookie, answer = "처음 낸 답의 글", attemptId = attemptId).status)
        val again = bed.answerItem(item, cookie, answer = "다시 보낸 다른 글", attemptId = attemptId)
        assertEquals(200, again.status, bed.text(again))
        assertEquals("GRADE", reviewItem(bed.data(again), PLAIN_TOPIC, "Q1")["state"])
        assertEquals(2, storedAttemptsOf(PLAIN_TOPIC, 1).size, "재전송이 새 시도를 넣었다(심어 둔 시도 1 + 복습 1)")
        assertEquals("처음 낸 답의 글", bed.fake.attempts.getValue(attemptId).answer)
    }

    @Test
    fun `다른 방문자의 시도 번호는 409 id_taken 이다`() {
        val owner = bed.knownVisitor()
        val other = bed.knownVisitor()
        listOf(owner, other).forEach { bed.dueToday(it, PLAIN_TOPIC, 1) }
        val attemptId = UUID.randomUUID()
        assertEquals(200, bed.answerItem(itemOf(owner, PLAIN_TOPIC, "Q1"), owner, attemptId = attemptId).status)
        assertRejected(bed.answerItem(itemOf(other, PLAIN_TOPIC, "Q1"), other, attemptId = attemptId), 409, "id_taken", "남의 번호")
    }

    @Test
    fun `같은 방문자가 같은 시도 번호를 다른 질문에 다시 쓰면 409 id_taken 이다`() {
        val cookie = bed.knownVisitor()
        bed.dueToday(cookie, PLAIN_TOPIC, 1)
        bed.dueToday(cookie, PLAIN_TOPIC, 2)
        val attemptId = UUID.randomUUID()
        assertEquals(200, bed.answerItem(itemOf(cookie, PLAIN_TOPIC, "Q1"), cookie, attemptId = attemptId).status)
        assertRejected(bed.answerItem(itemOf(cookie, PLAIN_TOPIC, "Q2"), cookie, attemptId = attemptId), 409, "id_taken", "다른 질문")
    }

    @Test
    fun `위키 퀴즈의 시도 번호를 복습 답으로 보내면 같은 질문이어도 409 id_taken 이다`() {
        val cookie = bed.knownVisitor()
        val wikiId = bed.seedAttempt(cookie, PLAIN_TOPIC, 1, december(7), Grade.CORRECT)
        assertRejected(bed.answerItem(itemOf(cookie, PLAIN_TOPIC, "Q1"), cookie, attemptId = wikiId), 409, "id_taken", "위키의 번호")
    }

    @Test
    fun `학습 흐름의 시도 번호를 복습 답으로 보내면 409 id_taken 이다`() {
        val cookie = bed.visitorAtAlphaQuiz()
        val learnId = UUID.randomUUID()
        assertEquals(200, bed.answer("Q1", cookie, attemptId = learnId).status, "준비: 학습 답")
        bed.dueToday(cookie, PLAIN_TOPIC, 1)
        assertRejected(bed.answerItem(itemOf(cookie, PLAIN_TOPIC, "Q1"), cookie, attemptId = learnId), 409, "id_taken", "학습 흐름의 번호")
    }

    @Test
    fun `학습 흐름의 답은 복습 시도의 번호를 받지 않는다`() {
        val cookie = bed.visitorAtAlphaQuiz()                              // 학습 흐름의 Q1(cs/os/95) 이 ANSWER
        bed.dueToday(cookie, STAGED_TOPIC, 2)
        val reviewId = UUID.randomUUID()
        assertEquals(200, bed.answerItem(itemOf(cookie, STAGED_TOPIC, "Q2"), cookie, attemptId = reviewId).status)
        val learn = bed.answer("Q1", cookie, attemptId = reviewId)
        assertRejected(learn, 409, "id_taken", "학습 답에 복습 시도의 번호")
        assertEquals("ANSWER", bed.questionOf(bed.data(bed.retrieveTopic(cookie)), RetrieveFixture.ALPHA.order, "Q1")["state"])
    }

    @Test
    fun `입력의 꼴이 틀리면 쿠키 판정보다 먼저 422 invalid_request 이다`() {
        val cookie = bed.knownVisitor()
        bed.dueToday(cookie, PLAIN_TOPIC, 1)
        val item = itemOf(cookie, PLAIN_TOPIC, "Q1")
        assertRejected(bed.reviewAnswer(reviewAnswerBody(item, UUID.randomUUID(), " 　\n "), null), 422, "invalid_request", "쿠키 없이 공백뿐인 답")
        assertRejected(bed.reviewAnswer(reviewAnswerBody(item, UUID.randomUUID(), " 　\n"), cookie), 422, "invalid_request", "공백뿐인 답")
        assertRejected(bed.reviewAnswer(reviewAnswerBody(item, UUID.randomUUID(), null), cookie), 422, "invalid_request", "답 없음")
        assertRejected(bed.reviewAnswer(reviewAnswerBody(item, UUID.randomUUID(), "가".repeat(4_001)), cookie), 422, "invalid_request", "4,001자")
        assertRejected(bed.reviewAnswer(reviewAnswerBody(item, UUID.randomUUID(), "답").minus("attempt_id"), cookie), 422, "invalid_request", "시도 번호 없음")
        assertEquals(1, storedAttemptsOf(PLAIN_TOPIC, 1).size, "거절된 답이 저장됐다")
        assertEquals(200, bed.reviewAnswer(reviewAnswerBody(item, UUID.randomUUID(), "가".repeat(4_000)), cookie).status, "4,000자는 받는다")
    }

    @Test
    fun `쿠키가 없거나 모르는 방문자면 409 not_current 이고 방문자를 만들지 않는다`() {
        val cookie = bed.knownVisitor()
        bed.dueToday(cookie, PLAIN_TOPIC, 1)
        val item = itemOf(cookie, PLAIN_TOPIC, "Q1")
        val visitors = bed.fake.visitorsByHash.size
        assertRejected(bed.answerItem(item, null), 409, "not_current", "쿠키 없음")
        assertRejected(bed.answerItem(item, Cookie(StudyTestBed.VISITOR_COOKIE, "U".repeat(43))), 409, "not_current", "모르는 토큰")
        assertRejected(bed.reviewGiveUp(item, null), 409, "not_current", "쿠키 없는 포기")
        assertEquals(visitors, bed.fake.visitorsByHash.size, "복습 요청이 방문자를 만들었다")
        assertEquals(emptyList<String>(), bed.answerItem(item, null).getHeaders("Set-Cookie"))
    }

    @Test
    fun `질문의 해시가 지금 판과 다르면 오늘 목록의 판정보다 먼저 409 question_changed 이다`() {
        val cookie = bed.knownVisitor()
        bed.dueToday(cookie, PLAIN_TOPIC, 1)
        val item = itemOf(cookie, PLAIN_TOPIC, "Q1")
        val stale = "f".repeat(64)
        assertRejected(bed.reviewAnswer(reviewAnswerBody(item, UUID.randomUUID(), "내 답의 글", questionHash = stale), cookie), 409, "question_changed", "옛 해시")
        val notDue = item + mapOf("question" to "Q9")                      // 복습일이 아닌 질문 + 옛 해시
        assertRejected(bed.reviewAnswer(reviewAnswerBody(notDue, UUID.randomUUID(), "내 답의 글", questionHash = stale), cookie), 409, "question_changed",
            "복습일이 아닌 질문의 옛 해시")
    }

    @Test
    fun `오늘 목록에 없는 질문의 답은 409 not_in_today 이다`() {
        val cookie = bed.knownVisitor()
        (1..21).forEach { bed.dueToday(cookie, PLAIN_TOPIC, it) }
        val notDue = mapOf("topic" to PLAIN_TOPIC, "question" to "Q23", "question_hash" to ReviewFixture.hashOf(PLAIN_TOPIC, 23), "variant" to null)
        assertRejected(bed.reviewAnswer(reviewAnswerBody(notDue, UUID.randomUUID(), "내 답의 글"), cookie), 409, "not_in_today", "복습일이 아닌 질문")
        val beyondCap = mapOf("topic" to PLAIN_TOPIC, "question" to "Q21", "question_hash" to ReviewFixture.hashOf(PLAIN_TOPIC, 21), "variant" to null)
        assertRejected(bed.reviewAnswer(reviewAnswerBody(beyondCap, UUID.randomUUID(), "내 답의 글"), cookie), 409, "not_in_today", "상한 밖의 뒤쪽 질문")
        assertEquals(1, storedAttemptsOf(PLAIN_TOPIC, 21).size, "상한 밖의 답이 저장됐다")
    }

    @Test
    fun `확정 채점을 기다리는 시도가 있으면 새 답은 variant 판정보다 먼저 409 pending_attempt 이다`() {
        val cookie = bed.knownVisitor()
        bed.dueToday(cookie, STAGED_TOPIC, 1)
        bed.dueToday(cookie, PLAIN_TOPIC, 1)
        val staged = itemOf(cookie, STAGED_TOPIC, "Q1")
        val plain = itemOf(cookie, PLAIN_TOPIC, "Q1")
        assertEquals(200, bed.answerItem(staged, cookie).status)
        assertEquals(200, bed.answerItem(plain, cookie).status)
        assertRejected(bed.answerItem(staged, cookie), 409, "pending_attempt", "확정 대기")
        assertRejected(bed.answerItem(plain, cookie), 409, "pending_attempt", "채점 대기")
        assertRejected(bed.reviewAnswer(reviewAnswerBody(staged, UUID.randomUUID(), "내 답의 글", variant = 1), cookie), 409, "pending_attempt",
            "대기 중에 다른 variant")
    }

    @Test
    fun `복습의 답은 위키 학습과 같은 하루 시도 1000 을 쓰고 닿으면 429 daily_limit 이다`() {
        val cookie = bed.knownVisitor()
        bed.dueToday(cookie, PLAIN_TOPIC, 1)
        val visitorId = bed.visitorIdOf(cookie)
        val hash = ReviewFixture.hashOf(PLAIN_TOPIC, 24)
        repeat(1_000) { bed.fake.put(visitorId, AnswerSubmission(UUID.randomUUID(), PLAIN_TOPIC, 24, "오늘의 답", bed.notes.head, hash), bed.clock.instant()) }
        val item = itemOf(cookie, PLAIN_TOPIC, "Q1")
        assertRejected(bed.answerItem(item, cookie), 429, "daily_limit", "하루 시도 1000 뒤")
        assertEquals(1, storedAttemptsOf(PLAIN_TOPIC, 1).size)
    }

    // ── 포기(고침 1 의 8) ────────────────────────────────

    @Test
    fun `답 전의 포기는 한 요청으로 틀림 채점과 DONE 과 정답 글을 남기고 다음 날 다시 나온다`() {
        val cookie = bed.knownVisitor()
        bed.dueToday(cookie, PLAIN_TOPIC, 1)
        val response = bed.reviewGiveUp(itemOf(cookie, PLAIN_TOPIC, "Q1"), cookie)
        val done = reviewItem(bed.data(response), PLAIN_TOPIC, "Q1")
        assertEquals("DONE", done["state"])
        assertEquals("WRONG", done["grade"])
        assertEquals(ReviewFixture.answerTextOf(PLAIN_TOPIC, 1), done["answer_text"])
        assertEquals("ONE_DAY", bed.wikiStatus(cookie, PLAIN_TOPIC, 1)?.get("stage"))
        assertEquals("2026-12-09", bed.wikiStatus(cookie, PLAIN_TOPIC, 1)?.get("next_review_on"))
    }

    @Test
    fun `elements 모드의 답 전 포기도 DONE 이고 요소 정답 글 바꾼 질문의 답을 싣는다`() {
        val cookie = bed.knownVisitor()
        bed.dueToday(cookie, STAGED_TOPIC, 1)
        val done = reviewItem(bed.data(bed.reviewGiveUp(itemOf(cookie, STAGED_TOPIC, "Q1"), cookie)), STAGED_TOPIC, "Q1")
        assertEquals("DONE", done["state"])
        assertEquals("WRONG", done["grade"])
        assertEquals(ReviewFixture.answerTextOf(STAGED_TOPIC, 1), done["answer_text"])
        assertEquals((1..3).map { RetrieveFixture.elementText(1, it) }, done["elements"])
        assertEquals(ReviewFixture.VARIANT_ANSWER_Q1_A, done["variant_answer"])
        assertEquals(0, bed.grader.calls.get())
    }

    @Test
    fun `확정을 기다리는 중의 포기는 그 시도에 틀림을 채점하고 새 시도를 넣지 않는다`() {
        val cookie = bed.knownVisitor()
        bed.dueToday(cookie, STAGED_TOPIC, 1)
        val item = itemOf(cookie, STAGED_TOPIC, "Q1")
        val attemptId = UUID.randomUUID()
        bed.answerItem(item, cookie, attemptId = attemptId)
        val response = bed.reviewGiveUp(itemOf(cookie, STAGED_TOPIC, "Q1"), cookie)
        val done = reviewItem(bed.data(response), STAGED_TOPIC, "Q1")
        assertEquals("DONE", done["state"])
        assertEquals("WRONG", done["grade"])
        assertEquals(Grade.WRONG, bed.fake.attempts.getValue(attemptId).grade, "확정을 기다리던 시도에 틀림을 채점하지 않았다")
        assertEquals(2, storedAttemptsOf(STAGED_TOPIC, 1).size, "포기가 새 시도를 넣었다(심어 둔 시도 1 + 복습 1)")
    }

    @Test
    fun `확정이 content_changed 인 elements 시도는 포기로 끝낼 수 있다`() {
        val cookie = bed.knownVisitor()
        bed.dueToday(cookie, STAGED_TOPIC, 1)
        val attemptId = UUID.randomUUID()
        assertEquals(200, bed.answerItem(itemOf(cookie, STAGED_TOPIC, "Q1"), cookie, attemptId = attemptId).status)
        val old = bed.notes.head
        bed.commit("c4c4c4c4c4c4c4c4c4c4c4c4c4c4c4c4c4c4c4c4", mapOf("$STAGED_TOPIC/4-study.md" to ReviewFixture.stagedStudy(q1Elements = 4)))
        bed.notes.forget(old)
        assertRejected(bed.reviewConfirm(attemptId, listOf(true, true, true), cookie), 409, "content_changed", "옛 판을 못 읽고 요소 수가 다름")
        // 고침 2 의 2: 판을 읽을 수 없는 대기 시도는 give_up_only(요소 · 정답 글 없음)
        val pending = itemOf(cookie, STAGED_TOPIC, "Q1")
        assertEquals(true, pending["give_up_only"], "$pending")
        assertFalse(pending.containsKey("elements") || pending.containsKey("answer_text"), "give_up_only 항목에 요소 · 정답 글: $pending")
        val done = reviewItem(bed.data(bed.reviewGiveUp(pending, cookie)), STAGED_TOPIC, "Q1")
        assertEquals("DONE", done["state"])
        assertEquals("WRONG", done["grade"])
    }

    // ── 학습 흐름과의 경계(backend 2 · 고침 1 의 7) ─────────────

    @Test
    fun `복습 시도는 학습 흐름의 절 상태 인출 통합을 바꾸지 않는다`() {
        val cookie = bed.knownVisitor()
        bed.dueToday(cookie, RetrieveFixture.TOPIC, 1)
        bed.dueToday(cookie, RetrieveFixture.TOPIC, 2)
        bed.dueToday(cookie, RetrieveFixture.TOPIC, 3)
        listOf("Q1", "Q2", "Q3").forEach { bed.finishReview(cookie, RetrieveFixture.TOPIC, it) }

        bed.predictAndContrast(RetrieveFixture.ALPHA.order, cookie, RetrieveFixture.TOPIC)
        val data = bed.data(bed.retrieveTopic(cookie))
        val q1 = bed.questionOf(data, RetrieveFixture.ALPHA.order, "Q1")
        assertEquals("ANSWER", q1["state"], "복습 시도가 학습 흐름의 질문 상태를 바꿨다: $q1")
        assertFalse(q1.containsKey("attempt_id"))
        assertEquals("QUIZ", bed.sectionAt(data, RetrieveFixture.ALPHA.order)["state"])
        assertEquals("LOCKED", bed.sectionAt(data, RetrieveFixture.BRAVO.order)["state"])
        assertEquals("LOCKED", integrationOf(data)["state"])
        // 바꾼 질문의 글은 오늘의 복습에만 — 학습 흐름(topic)에는 여전히 없다(backend 5)
        assertTrue(RetrieveFixture.study().contains("REPHRASED-Q1-MARK"), "준비: 표본에 바꾼 질문이 없다")
        assertFalse(bed.text(bed.retrieveTopic(cookie)).contains("REPHRASED-Q"), "학습 흐름의 응답에 바꾼 질문이 실렸다")
    }

    @Test
    fun `학습 흐름에서 RETRY 인 질문을 복습에서 도움 없이 맞히면 단계가 오르고 학습 흐름은 RETRY 그대로다`() {
        StudyTestBed(start = december(7)).use { dayBefore ->
            dayBefore.installReview()
            val cookie = dayBefore.visitorAtAlphaQuiz()
            val learnId = UUID.randomUUID()
            assertEquals(200, dayBefore.answer("Q1", cookie, attemptId = learnId).status)
            val retry = dayBefore.questionOf(dayBefore.data(dayBefore.confirm(learnId, listOf(false, false, false), cookie)), RetrieveFixture.ALPHA.order, "Q1")
            assertEquals("RETRY", retry["state"], "준비: 학습 흐름의 RETRY")

            dayBefore.clock.advance(Duration.ofDays(1))                     // 12-08 — 1일 단계의 복습일
            dayBefore.finishReview(cookie, RetrieveFixture.TOPIC, "Q1")

            assertEquals("THREE_DAYS", dayBefore.wikiStatus(cookie, RetrieveFixture.TOPIC, 1)?.get("stage"),
                "복습 시도를 도움 받은 시도(learn 의 둘째 시도)로 셌다")
            assertEquals("RETRY", dayBefore.questionOf(dayBefore.data(dayBefore.retrieveTopic(cookie)), RetrieveFixture.ALPHA.order, "Q1")["state"],
                "복습 시도가 학습 흐름의 RETRY 를 바꿨다")
        }
    }

    @Test
    fun `복습의 학습자 글과 정답 조각은 로그에 없다`() {
        val cookie = bed.knownVisitor()
        bed.dueToday(cookie, STAGED_TOPIC, 1)
        bed.dueToday(cookie, PLAIN_TOPIC, 1)
        val attemptId = UUID.randomUUID()
        val answered = bed.answerItem(itemOf(cookie, STAGED_TOPIC, "Q1"), cookie, answer = "LOG-REVIEW-ANSWER-MARK 로그에 남으면 안 되는 답", attemptId = attemptId)
        assertEquals(200, answered.status, "준비: 복습 답")
        assertEquals(200, bed.reviewConfirm(attemptId, listOf(true, true, true), cookie).status, "준비: 확정")
        assertEquals(200, bed.answerItem(itemOf(cookie, PLAIN_TOPIC, "Q1"), cookie, answer = "LOG-SELF-ANSWER-MARK 로그에 남으면 안 되는 답").status, "준비: self 답")
        val marks = listOf("LOG-REVIEW-ANSWER-MARK", "LOG-SELF-ANSWER-MARK", "ELEMENT-Q1", "ANSWER-R1-MARK", "VARIANT-ANSWER-Q1", "VARIANT-Q1-A-MARK", "PLAIN-ANSWER-1-MARK")
        val leaked = bed.logs.lines.filter { line -> marks.any { line.contains(it) } }
        assertTrue(leaked.isEmpty(), "로그에 학습자의 글이나 정답 조각이 남았다: $leaked")
    }
}
