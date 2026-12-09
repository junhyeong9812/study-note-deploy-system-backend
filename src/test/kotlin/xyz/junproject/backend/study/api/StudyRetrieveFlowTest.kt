package xyz.junproject.backend.study.api

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.mock.web.MockHttpServletResponse
import xyz.junproject.backend.study.RetrieveFixture
import xyz.junproject.backend.study.RetrieveFixture.ALPHA
import xyz.junproject.backend.study.RetrieveFixture.ALPHA_SUB
import xyz.junproject.backend.study.RetrieveFixture.BRAVO
import xyz.junproject.backend.study.RetrieveFixture.CHARLIE
import xyz.junproject.backend.study.RetrieveFixture.TOPIC
import xyz.junproject.backend.study.StudyFixture
import xyz.junproject.backend.study.StudyTestBed
import xyz.junproject.backend.study.answer
import xyz.junproject.backend.study.assertNoneOf
import xyz.junproject.backend.study.confirm
import xyz.junproject.backend.study.connect
import xyz.junproject.backend.study.giveUp
import xyz.junproject.backend.study.hint
import xyz.junproject.backend.study.installRetrieve
import xyz.junproject.backend.study.integrationOf
import xyz.junproject.backend.study.integrationQuestion
import xyz.junproject.backend.study.passQuestion
import xyz.junproject.backend.study.questionOf
import xyz.junproject.backend.study.quizOf
import xyz.junproject.backend.study.retrieveTopic
import xyz.junproject.backend.study.visitorAtAlphaQuiz
import xyz.junproject.backend.study.domain.StudyContentReader
import xyz.junproject.backend.study.domain.StudyContentReading
import java.util.UUID

/**
 * 인출 → 통합의 상태 기계 — 명세 "조각 3b 의 계약" backend 2 · 3 과 "고침 1"의 4 · 5 · 6 · 7 · 8 · 9(17 은 "조각 5 의 계약 — 새 질문 N 을 받는다"가 없앴다).
 * 질문: LOCKED → ANSWER → CONFIRM → (맞음) DONE / (맞음 아님 · 첫 시도) RETRY → CONFIRM(둘째) → DONE · 포기(ANSWER → DONE · RETRY → DONE · CONFIRM 은 409).
 * 절: 예측이 있으면 열림(CONTRAST · QUIZ · CONTRASTED) · 다음 네 단계 절과 읽기만 절은 앞의 네 단계 절이 (대조 ∧ 퀴즈 모두 DONE)일 때.
 * 시도 전에는 요소 · 정답 글 · 열지 않은 힌트가 어떤 응답에도 없다 · 인출 중인 절의 글(`markdown`)은 topic 에 없다(제목은 남는다).
 * 실제 컨트롤러 · 서비스 위에 가짜 저장소 · 가짜 글 저장소([StudyTestBed]).
 */
class StudyRetrieveFlowTest {
    private val bed = StudyTestBed().also { it.installRetrieve() }

    @AfterEach
    fun close() = bed.close()

    private fun data(response: MockHttpServletResponse) = bed.data(response)
    private fun q1(data: Map<String, Any?>) = bed.questionOf(data, ALPHA.order, "Q1")

    @Test
    fun `표본 학습 콘텐츠는 읽는 도메인이 받고 절의 퀴즈와 통합이 기대대로다`() {
        val reading = StudyContentReader.read(RetrieveFixture.study(), RetrieveFixture.QUESTIONS, StudyFixture.SUMMARY)
        val content = (reading as? StudyContentReading.Read)?.content ?: fail("표본이 읽히지 않는다: $reading")
        assertEquals(listOf(1, 0, 1), content.sections.map { it.questions.size })
        assertEquals(1, content.integration.questions.size)
        assertEquals(3, content.sections[0].questions.single().answerElements.size)
        val withNew = StudyContentReader.read(RetrieveFixture.study(RetrieveFixture.NEW_QUESTION_TOPIC, quizOfAlpha = "N1"), RetrieveFixture.QUESTIONS,
            StudyFixture.SUMMARY)
        assertTrue(withNew is StudyContentReading.Read, "새 질문 표본이 읽히지 않는다: $withNew")
        val changed = StudyContentReader.read(RetrieveFixture.study(elementTag = "-V2", q1Elements = 2), RetrieveFixture.QUESTIONS, StudyFixture.SUMMARY)
        assertTrue(changed is StudyContentReading.Read, "바뀐 판의 표본이 읽히지 않는다: $changed")
    }

    // ── 열린 범위의 식(고침 1 의 6) ─────────────────────

    @Test
    fun `대조 뒤 퀴즈가 남은 절은 QUIZ 이고 다음 네 단계 절과 그 앞의 읽기만 절은 퀴즈가 모두 DONE 이 될 때까지 잠긴다`() {
        val cookie = bed.visitorAtAlphaQuiz()
        val waiting = data(bed.retrieveTopic(cookie))
        assertEquals("QUIZ", bed.sectionAt(waiting, ALPHA.order)["state"], "대조 뒤 퀴즈가 남은 절의 상태")
        assertEquals("LOCKED", bed.sectionAt(waiting, ALPHA_SUB.order)["state"], "퀴즈가 끝나기 전에 뒤 읽기만 절이 열렸다")
        assertEquals("LOCKED", bed.sectionAt(waiting, BRAVO.order)["state"], "퀴즈가 끝나기 전에 다음 절의 예측이 열렸다")
        assertEquals(409, bed.predict(BRAVO.order, cookie, topic = TOPIC).status, "퀴즈가 끝나기 전에 다음 절을 예측했다")

        bed.passQuestion("Q1", cookie)
        val passed = data(bed.retrieveTopic(cookie))
        assertEquals(listOf("OPEN", "OPEN", "CONTRASTED", "OPEN", "PREDICT", "LOCKED", "LOCKED", "LOCKED"), bed.states(passed), "퀴즈를 끝낸 뒤의 상태")
    }

    @Test
    fun `퀴즈가 없는 절은 대조까지로 끝나고 CONTRASTED 이다`() {
        val cookie = bed.visitorAtAlphaQuiz()
        bed.passQuestion("Q1", cookie)
        bed.predictAndContrast(BRAVO.order, cookie, TOPIC)
        val data = data(bed.retrieveTopic(cookie))
        assertEquals("CONTRASTED", bed.sectionAt(data, BRAVO.order)["state"])
        assertEquals(emptyList<Any>(), bed.quizOf(data, BRAVO.order), "퀴즈가 없는 절에 퀴즈가 있다")
        assertEquals("PREDICT", bed.sectionAt(data, CHARLIE.order)["state"])
    }

    @Test
    fun `예측 전과 대조 전의 절의 퀴즈는 LOCKED 이고 요소 정답 힌트가 없다`() {
        val cookie = bed.knownVisitor()
        val predicted = bed.predict(ALPHA.order, cookie, topic = TOPIC)
        val data = data(predicted)
        assertEquals("LOCKED", q1(data)["state"], "대조 전의 퀴즈")
        bed.assertNoneOf(bed.text(predicted), RetrieveFixture.hiddenMarks(1), "대조 전")
        assertEquals(409, bed.hint("Q1", RetrieveFixture.draft(1), cookie).status, "LOCKED 에서 힌트가 열렸다")
        assertEquals(409, bed.answer("Q1", cookie).status, "LOCKED 에서 답을 받았다")
    }

    // ── 질문의 상태와 칸(고침 1 의 5) ─────────────────────

    @Test
    fun `ANSWER 에는 질문 상태 연 힌트만 있고 요소 정답 열지 않은 힌트가 어떤 응답에도 없다`() {
        val cookie = bed.visitorAtAlphaQuiz()
        val topic = bed.retrieveTopic(cookie)
        val question = q1(data(topic))
        assertEquals("ANSWER", question["state"])
        assertEquals(0, (question["hints_opened"] as Number).toInt())
        assertEquals(emptyList<Any>(), question["hint_texts"])
        listOf("elements", "answer_text", "attempt_id", "grade", "suggestion").forEach { assertFalse(question.containsKey(it), "ANSWER 에 $it 가 있다") }
        bed.assertNoneOf(bed.text(topic), RetrieveFixture.hiddenMarks(1) + RetrieveFixture.hiddenMarks(2) + RetrieveFixture.hiddenMarks(3), "ANSWER 의 topic")
        // 오류 응답에도 없다
        listOf(bed.hint("Q1", "짧다", cookie), bed.answer("Q2", cookie), bed.confirm(UUID.randomUUID(), listOf(true), cookie),
            bed.answer("Q1", cookie, answer = " \t ")).forEach { response ->
            assertTrue(response.status >= 400, "준비: 거절이어야 한다(${response.status}) ${bed.text(response)}")
            bed.assertNoneOf(bed.text(response), RetrieveFixture.hiddenMarks(1), "오류 ${response.status}")
        }
    }

    @Test
    fun `힌트는 칸마다 새 초안이 있어야 차례로 열리고 연 칸의 글만 보인다`() {
        val cookie = bed.visitorAtAlphaQuiz()
        val first = bed.hint("Q1", RetrieveFixture.draft(1), cookie)
        val opened = q1(data(first))
        assertEquals(1, (opened["hints_opened"] as Number).toInt())
        assertEquals(listOf(RetrieveFixture.hintText(1, 1)), opened["hint_texts"])
        bed.assertNoneOf(bed.text(first), RetrieveFixture.hiddenMarks(1, openedHints = 1), "힌트 한 칸")

        assertEquals(422, bed.hint("Q1", RetrieveFixture.draft(1), cookie).status, "앞 초안과 같은 글로 다음 칸이 열렸다")
        assertEquals(422, bed.hint("Q1", "가나다라마바사아자", cookie).status, "공백을 뺀 9자의 초안으로 열렸다")
        assertEquals(422, bed.hint("Q1", "가".repeat(4_001), cookie).status, "4001 자의 초안으로 열렸다")
        assertEquals(1, (q1(data(bed.retrieveTopic(cookie)))["hints_opened"] as Number).toInt(), "거절된 초안이 칸을 열었다")

        bed.hint("Q1", RetrieveFixture.draft(2), cookie)
        val third = bed.hint("Q1", RetrieveFixture.draft(3), cookie)
        assertEquals((1..3).map { RetrieveFixture.hintText(1, it) }, q1(data(third))["hint_texts"])
        val fourth = bed.hint("Q1", RetrieveFixture.draft(4), cookie)
        assertEquals(409, fourth.status, "세 칸을 다 열었는데 또 열렸다: ${bed.text(fourth)}")
    }

    @Test
    fun `같은 힌트 번호는 처음 결과이고 칸을 더 열지 않는다`() {
        val cookie = bed.visitorAtAlphaQuiz()
        val id = UUID.randomUUID()
        assertEquals(200, bed.hint("Q1", RetrieveFixture.draft(1), cookie, hintId = id).status)
        val again = bed.hint("Q1", RetrieveFixture.draft(2), cookie, hintId = id)
        assertEquals(200, again.status, bed.text(again))
        assertEquals(1, (q1(data(again))["hints_opened"] as Number).toInt(), "같은 번호의 재전송이 칸을 더 열었다")
    }

    @Test
    fun `답을 내면 CONFIRM 이 되고 그 질문의 요소가 공개되지만 정답 글은 아직 없다`() {
        val cookie = bed.visitorAtAlphaQuiz()
        val attemptId = UUID.randomUUID()
        val response = bed.answer("Q1", cookie, attemptId = attemptId)
        val question = q1(data(response))
        assertEquals("CONFIRM", question["state"])
        assertEquals(attemptId.toString(), question["attempt_id"])
        assertEquals(1, (question["attempt_ordinal"] as Number).toInt())
        assertEquals((1..3).map { RetrieveFixture.elementText(1, it) }, question["elements"])
        bed.assertNoneOf(bed.text(response), listOf("ANSWER-R1-MARK", "HINT-Q1-1-MARK", "REPHRASED-Q1-MARK") + RetrieveFixture.hiddenMarks(2), "CONFIRM")
        assertEquals(409, bed.hint("Q1", RetrieveFixture.draft(1), cookie).status, "CONFIRM 에서 힌트가 열렸다")
        assertEquals(409, bed.answer("Q1", cookie).status, "CONFIRM 에서 새 답을 받았다")
    }

    @Test
    fun `요소가 모두 있음으로 확정되면 맞음이고 DONE 에 정답 글이 실리며 절의 글이 돌아온다`() {
        val cookie = bed.visitorAtAlphaQuiz()
        val attemptId = UUID.randomUUID()
        bed.answer("Q1", cookie, attemptId = attemptId)
        val confirmed = bed.confirm(attemptId, listOf(true, true, true), cookie)
        val question = q1(data(confirmed))
        assertEquals("DONE", question["state"])
        assertEquals("CORRECT", question["grade"])
        assertEquals(false, question["gave_up"])
        assertTrue(question["answer_text"].toString().contains("ANSWER-R1-MARK"), "DONE 에 정답 글이 없다: $question")
        assertEquals((1..3).map { RetrieveFixture.elementText(1, it) }, question["elements"])
        assertEquals(StudyFixture.sectionsOf()[ALPHA.order].markdown, bed.sectionAt(data(confirmed), ALPHA.order)["markdown"], "퀴즈가 끝났는데 절의 글이 없다")
    }

    @Test
    fun `첫 시도가 맞음이 아니면 RETRY 에 정답 글이 실리고 둘째 시도는 결과와 상관없이 DONE 이다`() {
        val cookie = bed.visitorAtAlphaQuiz()
        val first = UUID.randomUUID()
        bed.answer("Q1", cookie, attemptId = first)
        val partial = q1(data(bed.confirm(first, listOf(true, false, false), cookie)))
        assertEquals("RETRY", partial["state"])
        assertEquals("PARTIAL", partial["grade"])
        assertTrue(partial["answer_text"].toString().contains("ANSWER-R1-MARK"), "RETRY 에 정답 글이 없다")

        val second = UUID.randomUUID()
        val confirming = q1(data(bed.answer("Q1", cookie, attemptId = second)))
        assertEquals("CONFIRM", confirming["state"])
        assertEquals(2, (confirming["attempt_ordinal"] as Number).toInt(), "둘째 시도를 서버가 세지 않았다")
        val done = q1(data(bed.confirm(second, listOf(false, false, false), cookie)))
        assertEquals("DONE", done["state"], "둘째 시도 뒤에 끝나지 않았다")
        assertEquals("WRONG", done["grade"])
        assertEquals(409, bed.answer("Q1", cookie).status, "DONE 뒤에 새 답을 받았다")
    }

    @Test
    fun `채점은 확정한 요소로 맞음 부분 틀림이 갈린다`() {
        mapOf(listOf(true, true, true) to "CORRECT", listOf(true, true, false) to "PARTIAL", listOf(false, false, false) to "WRONG").forEach { (elements, grade) ->
            val cookie = bed.visitorAtAlphaQuiz()
            val attemptId = UUID.randomUUID()
            bed.answer("Q1", cookie, attemptId = attemptId)
            assertEquals(grade, q1(data(bed.confirm(attemptId, elements, cookie)))["grade"], "확정 $elements 의 채점")
        }
    }

    @Test
    fun `ANSWER 에서 포기하면 틀림의 DONE 이고 정답 글이 실린다`() {
        val cookie = bed.visitorAtAlphaQuiz()
        val question = q1(data(bed.giveUp("Q1", cookie)))
        assertEquals("DONE", question["state"])
        assertEquals("WRONG", question["grade"])
        assertEquals(true, question["gave_up"])
        assertTrue(question["answer_text"].toString().contains("ANSWER-R1-MARK"))
        assertEquals("PREDICT", bed.sectionAt(data(bed.retrieveTopic(cookie)), BRAVO.order)["state"], "포기 뒤에 다음 절이 열리지 않았다")
    }

    @Test
    fun `CONFIRM 에서 포기는 409 not_current 이고 RETRY 에서 포기하면 첫 시도의 채점 그대로 DONE 이다`() {
        val cookie = bed.visitorAtAlphaQuiz()
        val first = UUID.randomUUID()
        bed.answer("Q1", cookie, attemptId = first)
        val refused = bed.giveUp("Q1", cookie)
        assertEquals(409, refused.status, bed.text(refused))
        assertEquals("not_current", bed.errorCode(refused))
        bed.confirm(first, listOf(true, false, false), cookie)
        val done = q1(data(bed.giveUp("Q1", cookie)))
        assertEquals("DONE", done["state"])
        assertEquals(true, done["gave_up"])
        val revisit = bed.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/quiz/answers")
            .param("topic", TOPIC).param("number", "1").cookie(cookie))
        @Suppress("UNCHECKED_CAST")
        assertEquals(1, (bed.data(revisit)["attempts"] as List<Any?>).size, "RETRY 의 포기가 시도 줄을 더 넣었다")
    }

    // ── 확정(고침 1 의 8) ─────────────────────────────────

    @Test
    fun `확정은 요소 수가 다르면 422 이고 CONFIRM 이 아니면 409 이며 두 번째 확정은 처음 채점과 already 이다`() {
        val cookie = bed.visitorAtAlphaQuiz()
        val attemptId = UUID.randomUUID()
        assertEquals(409, bed.confirm(attemptId, listOf(true, true, true), cookie).status, "답 전의 확정을 받았다")
        bed.answer("Q1", cookie, attemptId = attemptId)
        listOf(listOf(true, true), listOf(true, true, true, true), emptyList()).forEach { elements ->
            assertEquals(422, bed.confirm(attemptId, elements, cookie).status, "요소 ${elements.size} 개의 확정을 받았다")
        }
        val first = data(bed.confirm(attemptId, listOf(true, true, true), cookie))
        assertEquals("CORRECT", q1(first)["grade"])
        val second = bed.confirm(attemptId, listOf(false, false, false), cookie)
        assertEquals(200, second.status, bed.text(second))
        assertEquals(true, data(second)["already"])
        assertEquals("CORRECT", q1(data(second))["grade"], "두 번째 확정이 채점을 바꿨다")
    }

    @Test
    fun `판이 바뀌어도 확정은 그 시도의 판의 요소에 매겨지고 그 판을 못 읽으며 요소 수가 다르면 409 content_changed 이다`() {
        val cookie = bed.visitorAtAlphaQuiz()
        val attemptId = UUID.randomUUID()
        bed.answer("Q1", cookie, attemptId = attemptId)
        // 지금 판은 Q1 의 요소가 둘 — 세 칸의 확정은 시도의 판(요소 셋)에서만 성립한다(지금 판으로 매기면 422)
        bed.commit("5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a", mapOf("$TOPIC/4-study.md" to RetrieveFixture.study(elementTag = "-V2", q1Elements = 2)))
        val confirming = bed.confirm(attemptId, listOf(true, true, true), cookie)
        assertEquals(200, confirming.status, "확정이 그 시도의 판(요소 셋)으로 매겨지지 않았다: ${bed.text(confirming)}")
        val confirmed = q1(data(confirming))
        assertEquals("CORRECT", confirmed["grade"], "확정의 채점이 그 시도의 판의 요소 셋으로 매겨지지 않았다")
        assertEquals("DONE", confirmed["state"])
        // 화면의 DONE 은 지금 판(고침 2 의 8)
        assertEquals((1..2).map { RetrieveFixture.elementText(1, it, "-V2") }, confirmed["elements"], "DONE 의 요소가 지금 판이 아니다")

        val other = bed.visitorAtAlphaQuiz()
        val otherAttempt = UUID.randomUUID()
        bed.answer("Q1", other, attemptId = otherAttempt)
        val attemptSha = bed.notes.head                    // 시도의 판 = 요소 둘(-V2)
        bed.commit("6b6b6b6b6b6b6b6b6b6b6b6b6b6b6b6b6b6b6b6b", mapOf("$TOPIC/4-study.md" to RetrieveFixture.study(elementTag = "-V3", q1Elements = 3)))
        bed.notes.forget(attemptSha)
        val changed = bed.confirm(otherAttempt, listOf(true, true), other)
        assertEquals(409, changed.status, bed.text(changed))
        assertEquals("content_changed", bed.errorCode(changed))
    }

    // ── 인출 동안 글을 가린다(고침 1 의 4) ──────────────

    @Test
    fun `인출 중인 절의 글은 topic 에 없고 제목은 남는다`() {
        val cookie = bed.visitorAtAlphaQuiz()
        val attemptId = UUID.randomUUID()
        val steps = listOf("ANSWER" to { bed.retrieveTopic(cookie) }, "CONFIRM" to { bed.answer("Q1", cookie, attemptId = attemptId) },
            "RETRY" to { bed.confirm(attemptId, listOf(false, false, false), cookie) })
        steps.forEach { (state, step) ->
            val response = step()
            val alpha = bed.sectionAt(data(response), ALPHA.order)
            assertEquals(state, q1(data(response))["state"], "준비: $state")
            assertFalse(alpha.containsKey("markdown"), "($state) 인출 중인 절의 글이 실렸다")
            assertFalse(bed.text(response).contains(ALPHA.bodyMark), "($state) 인출 중인 절의 본문 표지가 실렸다")
            assertEquals(ALPHA.title, alpha["title"], "($state) 제목이 없다")
        }
    }

    @Test
    fun `통합 퀴즈가 인출 중이면 모든 네 단계 절의 글이 topic 에 없다`() {
        val cookie = bed.visitorAtAlphaQuiz()
        bed.passQuestion("Q1", cookie)
        bed.predictAndContrast(BRAVO.order, cookie, TOPIC)
        bed.predictAndContrast(CHARLIE.order, cookie, TOPIC)
        bed.passQuestion("Q2", cookie)
        val connected = bed.connect(listOf("CONNECTION-TEXT-MARK 두 모드와 인터럽트는 전환으로 이어진다"), cookie)
        assertEquals(200, connected.status, bed.text(connected))
        assertEquals("ANSWER", integrationQuestion(data(connected), "Q3")["state"])
        listOf(ALPHA, BRAVO, CHARLIE).forEach { part ->
            assertFalse(bed.sectionAt(data(connected), part.order).containsKey("markdown"), "통합 인출 중에 ${part.name} 의 글이 실렸다")
            assertFalse(bed.text(connected).contains(part.bodyMark))
        }
        assertTrue(bed.text(connected).contains(StudyFixture.READ.bodyMark), "읽기만 절의 글까지 뺐다")
    }

    // ── 통합 ─────────────────────────────────────────────

    @Test
    fun `통합은 모든 네 단계 절이 끝나야 열리고 연결 쓰기를 내면 통합 퀴즈가 열린다`() {
        val cookie = bed.visitorAtAlphaQuiz()
        assertEquals("LOCKED", integrationOf(data(bed.retrieveTopic(cookie)))["state"])
        assertEquals(409, bed.connect(listOf("이른 연결 쓰기의 글입니다 열자 넘게"), cookie).status, "절이 끝나기 전에 연결 쓰기를 받았다")
        bed.passQuestion("Q1", cookie)
        bed.predictAndContrast(BRAVO.order, cookie, TOPIC)
        bed.predictAndContrast(CHARLIE.order, cookie, TOPIC)
        bed.passQuestion("Q2", cookie)
        val ready = integrationOf(data(bed.retrieveTopic(cookie)))
        assertEquals("CONNECT", ready["state"])
        assertEquals(listOf(RetrieveFixture.CONNECTING), ready["connecting_questions"])
        assertEquals("LOCKED", integrationQuestion(data(bed.retrieveTopic(cookie)), "Q3")["state"], "연결 쓰기 전에 통합 퀴즈가 열렸다")
        listOf(emptyList(), listOf("짧다"), listOf("가나다라마바사아자차카", "둘째 칸")).forEach { texts ->
            assertEquals(422, bed.connect(texts, cookie).status, "연결 쓰기 $texts 를 받았다")
        }
        val id = UUID.randomUUID()
        val connected = data(bed.connect(listOf("CONNECTION-TEXT-MARK 두 모드와 인터럽트는 전환으로 이어진다"), cookie, connectionId = id))
        assertEquals("QUIZ", integrationOf(connected)["state"])
        assertEquals(200, bed.connect(listOf("다른 글로 다시 낸 연결 쓰기의 글"), cookie, connectionId = id).status, "같은 번호의 재전송")
        bed.passQuestion("Q3", cookie)
        assertEquals("DONE", integrationOf(data(bed.retrieveTopic(cookie)))["state"])
    }

    // ── 고침 1 의 덧붙임: 앞쪽 연속 · 한 절의 질문은 함께 ──

    @Test
    fun `앞 절의 퀴즈가 DONE 이 아니면 뒤 절은 예측이 있어도 LOCKED 이고 그 글이 없다`() {
        // 앞선 판: ALPHA 에 퀴즈가 없다(Q1 은 통합) — 그 판에서 ALPHA 를 대조하고 BRAVO 를 예측한다
        val noQuizAtAlpha = RetrieveFixture.study().replace("- 퀴즈: Q1\n", "").replace("- 퀴즈: Q3\n", "- 퀴즈: Q1, Q3\n")
        bed.commit("7c7c7c7c7c7c7c7c7c7c7c7c7c7c7c7c7c7c7c7c", mapOf("$TOPIC/4-study.md" to noQuizAtAlpha))
        val cookie = bed.knownVisitor()
        bed.predictAndContrast(ALPHA.order, cookie, TOPIC)
        assertEquals(200, bed.predict(BRAVO.order, cookie, topic = TOPIC, prediction = "BRAVO-PREDICTION-MARK 앞선 판에서 낸 예측").status, "준비: BRAVO 예측")
        // 지금 판: ALPHA 에 Q1 — ALPHA 의 퀴즈가 끝나지 않았다
        bed.commit("8d8d8d8d8d8d8d8d8d8d8d8d8d8d8d8d8d8d8d8d", mapOf("$TOPIC/4-study.md" to RetrieveFixture.study()))
        val response = bed.retrieveTopic(cookie)
        assertEquals("QUIZ", bed.sectionAt(data(response), ALPHA.order)["state"], "준비: ALPHA 의 퀴즈가 남았다")
        assertEquals("LOCKED", bed.sectionAt(data(response), BRAVO.order)["state"], "앞 절의 퀴즈가 남았는데 예측이 있는 뒤 절이 열렸다")
        listOf(BRAVO.titleMark, BRAVO.bodyMark, "BRAVO-PREDICTION-MARK").forEach { assertFalse(bed.text(response).contains(it), "닫힌 뒤 절의 $it 가 실렸다") }
        bed.passQuestion("Q1", cookie)
        assertEquals("CONTRAST", bed.sectionAt(data(bed.retrieveTopic(cookie)), BRAVO.order)["state"], "앞 절의 퀴즈가 끝난 뒤 뒤 절의 예측이 다시 쓰이지 않았다")
    }

    @Test
    fun `한 절의 질문은 대조 뒤에 함께 ANSWER 이고 모두 DONE 이 되어야 다음 절이 열린다`() {
        val twoQuestions = twoQuestionsStudy()
        val reading = StudyContentReader.read(twoQuestions, RetrieveFixture.QUESTIONS, StudyFixture.SUMMARY)
        assertEquals(listOf(2, 0, 0), (reading as? StudyContentReading.Read)?.content?.sections?.map { it.questions.size } ?: fail("준비: 표본이 읽히지 않는다: $reading"))
        val topic = "cs/os/97-two-questions"
        bed.install(RetrieveFixture.allFiles() + RetrieveFixture.files(topic, twoQuestions))
        val cookie = bed.knownVisitor()
        bed.predictAndContrast(ALPHA.order, cookie, topic)
        val both = data(bed.retrieveTopic(cookie, topic))
        assertEquals(listOf("Q1" to "ANSWER", "Q3" to "ANSWER"), bed.quizOf(both, ALPHA.order).map { it["question"] to it["state"] }, "한 절의 질문이 함께 ANSWER 가 아니다")

        bed.passQuestion("Q1", cookie, topic)
        val oneLeft = data(bed.retrieveTopic(cookie, topic))
        assertEquals("QUIZ", bed.sectionAt(oneLeft, ALPHA.order)["state"], "질문이 남았는데 절의 퀴즈가 끝났다")
        assertEquals("LOCKED", bed.sectionAt(oneLeft, BRAVO.order)["state"], "질문이 남았는데 다음 절이 열렸다")
        bed.passQuestion("Q3", cookie, topic)
        assertEquals("PREDICT", bed.sectionAt(data(bed.retrieveTopic(cookie, topic)), BRAVO.order)["state"])
    }

    // ── 고침 2 ────────────────────────────────────────────

    private val twoQuestionsTopic = "cs/os/97-two-questions"

    /** ALPHA = Q1 · Q3 · BRAVO · CHARLIE 는 퀴즈 없음 · 통합 = Q2 */
    private fun twoQuestionsStudy() = RetrieveFixture.study(twoQuestionsTopic).replace("- 퀴즈: Q2\n", "").replace("- 퀴즈: Q3\n", "- 퀴즈: Q2\n")
        .replace("- 퀴즈: Q1\n", "- 퀴즈: Q1, Q3\n")

    @Test
    fun `정답 글을 질문마다 나눌 수 없는 주제는 malformed 이고 answer_text 가 null 로 실리지 않는다`() {
        val unsplittable = "## 정답\n\nANSWER-R1-MARK 질문으로 나누지 않은 한 덩어리의 정답 글\n"
        val missingOne = "## 정답\n\n### 1. 보호\n\nANSWER-R1-MARK 둘로 나눠 지킨다.\n\n### 3. 연결\n\nANSWER-R3-MARK 인터럽트가 모드를 바꾼다.\n"
        listOf("나눌 수 없음" to unsplittable, "퀴즈의 질문 하나가 빠짐" to missingOne).forEach { (what, answers) ->
            bed.install(RetrieveFixture.allFiles() + ("$TOPIC/3-answer.md" to answers))
            val cookie = bed.knownVisitor()
            val response = bed.retrieveTopic(cookie)
            val data = data(response)
            assertEquals(false, data["available"], "($what) 정답 글을 나누지 못하는데 주제가 열렸다: ${bed.text(response).take(1_500)}")
            assertEquals("malformed", data["unavailable_reason"], "($what)")
            assertEquals(emptyList<Any>(), data["sections"], "($what)")
            assertFalse(bed.text(response).contains("\"answer_text\":null"), "($what) answer_text 가 null 로 실렸다")
        }
    }

    @Test
    fun `인출 중인 절의 DONE 질문에는 요소와 정답 글이 없고 RETRY 질문에는 자기 정답 글이 있으며 절의 인출이 끝나면 다시 실린다`() {
        bed.install(RetrieveFixture.allFiles() + RetrieveFixture.files(twoQuestionsTopic, twoQuestionsStudy()))
        val cookie = bed.knownVisitor()
        bed.predictAndContrast(ALPHA.order, cookie, twoQuestionsTopic)
        bed.passQuestion("Q1", cookie, twoQuestionsTopic)
        val oneDone = bed.retrieveTopic(cookie, twoQuestionsTopic)
        val doneQ1 = bed.questionOf(data(oneDone), ALPHA.order, "Q1")
        assertEquals("DONE", doneQ1["state"], "준비")
        listOf("elements", "answer_text").forEach { assertFalse(doneQ1.containsKey(it), "인출 중인 절의 DONE 질문에 $it 가 있다: $doneQ1") }
        listOf("ANSWER-R1-MARK", "ELEMENT-Q1-1-MARK").forEach { assertFalse(bed.text(oneDone).contains(it), "인출 중인 절의 DONE 질문의 $it 가 실렸다") }

        val first = UUID.randomUUID()
        bed.answer("Q3", cookie, attemptId = first, topic = twoQuestionsTopic)
        val retry = data(bed.confirm(first, listOf(true, false), cookie))
        val retryQ3 = bed.questionOf(retry, ALPHA.order, "Q3")
        assertEquals("RETRY", retryQ3["state"], "준비")
        assertTrue(retryQ3["answer_text"].toString().contains("ANSWER-R3-MARK"), "RETRY 질문에 자기 정답 글이 없다: $retryQ3")
        assertFalse(bed.questionOf(retry, ALPHA.order, "Q1").containsKey("answer_text"), "RETRY 동안 같은 절의 DONE 질문에 정답 글이 실렸다")

        val second = UUID.randomUUID()
        bed.answer("Q3", cookie, attemptId = second, topic = twoQuestionsTopic)
        val finished = data(bed.confirm(second, listOf(true, true), cookie))
        val q1 = bed.questionOf(finished, ALPHA.order, "Q1")
        assertEquals((1..3).map { RetrieveFixture.elementText(1, it) }, q1["elements"], "절의 인출이 끝났는데 DONE 의 요소가 돌아오지 않았다")
        assertTrue(q1["answer_text"].toString().contains("ANSWER-R1-MARK"), "절의 인출이 끝났는데 DONE 의 정답 글이 돌아오지 않았다")
    }

    @Test
    fun `통합 퀴즈가 인출 중이면 모든 네 단계 절의 DONE 질문에 요소와 정답 글이 없고 통합이 끝나면 다시 실린다`() {
        val cookie = bed.visitorAtAlphaQuiz()
        bed.passQuestion("Q1", cookie)
        bed.predictAndContrast(BRAVO.order, cookie, TOPIC)
        bed.predictAndContrast(CHARLIE.order, cookie, TOPIC)
        bed.passQuestion("Q2", cookie)
        val connected = bed.connect(listOf("CONNECTION-TEXT-MARK 두 모드와 인터럽트는 전환으로 이어진다"), cookie)
        assertEquals("ANSWER", integrationQuestion(data(connected), "Q3")["state"], "준비")
        listOf(ALPHA.order to "Q1", CHARLIE.order to "Q2").forEach { (order, question) ->
            val done = bed.questionOf(data(connected), order, question)
            listOf("elements", "answer_text").forEach { assertFalse(done.containsKey(it), "통합 인출 중에 $question 의 $it 가 실렸다: $done") }
        }
        listOf("ANSWER-R1-MARK", "ANSWER-R2-MARK", "ELEMENT-Q1-1-MARK", "ELEMENT-Q2-1-MARK").forEach {
            assertFalse(bed.text(connected).contains(it), "통합 인출 중에 $it 가 실렸다")
        }
        bed.passQuestion("Q3", cookie)
        val after = bed.questionOf(data(bed.retrieveTopic(cookie)), ALPHA.order, "Q1")
        assertTrue(after["answer_text"].toString().contains("ANSWER-R1-MARK"), "통합이 끝났는데 정답 글이 돌아오지 않았다: $after")
    }

    @Test
    fun `학습 답은 공백을 뺀 1자부터 4000자까지 받고 공백뿐이거나 4001자면 422 이다`() {
        val one = bed.visitorAtAlphaQuiz()
        val accepted = bed.answer("Q1", one, answer = "가")
        assertEquals(200, accepted.status, "1자 답을 받지 않았다(10자 하한은 초안 · 연결 쓰기에만): ${bed.text(accepted)}")
        assertEquals("CONFIRM", q1(data(accepted))["state"])

        val rejected = bed.visitorAtAlphaQuiz()
        listOf("", "  \n\t ", "가".repeat(4_001)).forEach { answer ->
            val response = bed.answer("Q1", rejected, answer = answer)
            assertEquals(422, response.status, "답 ${answer.length} 자(공백 포함)를 받았다: ${bed.text(response).take(300)}")
            bed.assertNoneOf(bed.text(response), RetrieveFixture.hiddenMarks(1), "답 거절")
        }
        assertEquals("ANSWER", q1(data(bed.retrieveTopic(rejected)))["state"], "거절된 답이 상태를 바꿨다")
        assertEquals(200, bed.answer("Q1", rejected, answer = "가".repeat(4_000)).status, "4000 자 답을 받지 않았다")
    }

    @Test
    fun `DONE 은 지금 판의 요소와 정답 글이고 시도의 옛 판을 못 읽어도 503 이 아니라 지금 판이다`() {
        val cookie = bed.visitorAtAlphaQuiz()
        val attemptSha = bed.notes.head
        bed.passQuestion("Q1", cookie)
        bed.commit("9e9e9e9e9e9e9e9e9e9e9e9e9e9e9e9e9e9e9e9e", mapOf("$TOPIC/4-study.md" to RetrieveFixture.study(elementTag = "-V2")))
        assertEquals((1..3).map { RetrieveFixture.elementText(1, it, "-V2") }, q1(data(bed.retrieveTopic(cookie)))["elements"], "DONE 이 지금 판의 요소가 아니다")
        bed.notes.forget(attemptSha)
        val unreadable = bed.retrieveTopic(cookie)
        assertEquals(200, unreadable.status, "시도의 옛 판을 못 읽는다고 DONE 의 topic 이 실패했다: ${bed.text(unreadable)}")
        assertEquals((1..3).map { RetrieveFixture.elementText(1, it, "-V2") }, q1(data(unreadable))["elements"])
    }

    @Test
    fun `CONFIRM 의 시도 판을 못 읽으면 topic 은 503 이 아니라 지금 판의 요소로 물러서고 요소 수가 같으면 확정된다`() {
        val cookie = bed.visitorAtAlphaQuiz()
        val attemptId = UUID.randomUUID()
        bed.answer("Q1", cookie, attemptId = attemptId)
        val attemptSha = bed.notes.head
        bed.commit("afafafafafafafafafafafafafafafafafafafaf", mapOf("$TOPIC/4-study.md" to RetrieveFixture.study(elementTag = "-V2")))
        bed.notes.forget(attemptSha)
        val topic = bed.retrieveTopic(cookie)
        assertEquals(200, topic.status, "시도의 옛 판을 못 읽는다고 CONFIRM 의 topic 이 실패했다: ${bed.text(topic)}")
        assertEquals((1..3).map { RetrieveFixture.elementText(1, it, "-V2") }, q1(data(topic))["elements"], "지금 판으로 물러서지 않았다")
        assertEquals("CORRECT", q1(data(bed.confirm(attemptId, listOf(true, true, true), cookie)))["grade"])
    }

    @Test
    fun `같은 번호의 재전송은 처음 결과에 already false 이다`() {
        val cookie = bed.visitorAtAlphaQuiz()
        val hintId = UUID.randomUUID()
        bed.hint("Q1", RetrieveFixture.draft(1), cookie, hintId = hintId)
        val hintAgain = bed.hint("Q1", RetrieveFixture.draft(1), cookie, hintId = hintId)
        assertEquals(200, hintAgain.status, bed.text(hintAgain))
        assertEquals(false, data(hintAgain)["already"], "힌트의 재전송")

        val attemptId = UUID.randomUUID()
        bed.answer("Q1", cookie, attemptId = attemptId)
        val answerAgain = bed.answer("Q1", cookie, attemptId = attemptId)
        assertEquals(200, answerAgain.status, bed.text(answerAgain))
        assertEquals(false, data(answerAgain)["already"], "답의 재전송")

        val other = bed.visitorAtAlphaQuiz()
        val giveUpId = UUID.randomUUID()
        bed.giveUp("Q1", other, attemptId = giveUpId)
        val giveUpAgain = bed.giveUp("Q1", other, attemptId = giveUpId)
        assertEquals(200, giveUpAgain.status, bed.text(giveUpAgain))
        assertEquals(false, data(giveUpAgain)["already"], "포기의 재전송")
    }

    @Test
    fun `연결 쓰기는 같은 번호의 재전송이 already false 이고 다른 번호로 다시 내면 200 already true 이며 처음 글이 남는다`() {
        val cookie = bed.visitorAtAlphaQuiz()
        bed.passQuestion("Q1", cookie)
        bed.predictAndContrast(BRAVO.order, cookie, TOPIC)
        bed.predictAndContrast(CHARLIE.order, cookie, TOPIC)
        bed.passQuestion("Q2", cookie)
        val id = UUID.randomUUID()
        val firstText = "FIRST-CONNECTION-MARK 두 모드와 인터럽트는 전환으로 이어진다"
        assertEquals(200, bed.connect(listOf(firstText), cookie, connectionId = id).status, "준비")
        val resent = bed.connect(listOf(firstText), cookie, connectionId = id)
        assertEquals(200, resent.status, bed.text(resent))
        assertEquals(false, data(resent)["already"], "같은 번호의 재전송")
        val again = bed.connect(listOf("SECOND-CONNECTION-MARK 다른 번호로 다시 낸 연결 쓰기"), cookie)
        assertEquals(200, again.status, "이미 낸 연결 쓰기를 다른 번호로 다시 내면 200 이어야 한다: ${bed.text(again)}")
        assertEquals(true, data(again)["already"])
        @Suppress("UNCHECKED_CAST")
        val connections = integrationOf(data(again))["connections"] as List<Map<String, Any?>>
        assertEquals(listOf(firstText), connections.map { it["text"] }, "다른 번호의 연결 쓰기가 처음 글을 바꿨다")
    }

    // ── 고침 3 의 5 · 7 ───────────────────────────────────

    @Test
    fun `확정이 content_changed 인 CONFIRM 에서는 포기를 받아 틀림의 DONE 이 된다`() {
        val cookie = bed.visitorAtAlphaQuiz()
        val attemptId = UUID.randomUUID()
        bed.answer("Q1", cookie, attemptId = attemptId)
        val attemptSha = bed.notes.head
        bed.commit("6b6b6b6b6b6b6b6b6b6b6b6b6b6b6b6b6b6b6b6b", mapOf("$TOPIC/4-study.md" to RetrieveFixture.study(elementTag = "-V3", q1Elements = 2)))
        bed.notes.forget(attemptSha)
        assertEquals("content_changed", bed.errorCode(bed.confirm(attemptId, listOf(true, true), cookie)), "준비: 확정이 content_changed 가 아니다")
        val gaveUp = bed.giveUp("Q1", cookie)
        assertEquals(200, gaveUp.status, "확정할 수 없는 CONFIRM 에서 포기를 받지 않았다(빠져나갈 길이 없다): ${bed.text(gaveUp)}")
        val question = q1(data(gaveUp))
        assertEquals("DONE", question["state"])
        assertEquals("WRONG", question["grade"])
        assertEquals(true, question["gave_up"])
    }

    @Test
    fun `인출 중인 범위의 DONE 질문에는 힌트 글도 없고 범위의 인출이 끝나면 다시 실린다`() {
        bed.install(RetrieveFixture.allFiles() + RetrieveFixture.files(twoQuestionsTopic, twoQuestionsStudy()))
        val cookie = bed.knownVisitor()
        bed.predictAndContrast(ALPHA.order, cookie, twoQuestionsTopic)
        assertEquals(200, bed.hint("Q1", RetrieveFixture.draft(1), cookie, topic = twoQuestionsTopic).status, "준비: Q1 의 힌트")
        bed.passQuestion("Q1", cookie, twoQuestionsTopic)
        val retrieving = bed.retrieveTopic(cookie, twoQuestionsTopic)
        val doneQ1 = bed.questionOf(data(retrieving), ALPHA.order, "Q1")
        assertEquals("DONE", doneQ1["state"], "준비")
        assertFalse(doneQ1.containsKey("hint_texts"), "인출 중인 절의 DONE 질문에 힌트 글이 있다: $doneQ1")
        assertFalse(bed.text(retrieving).contains("HINT-Q1-1-MARK"), "인출 중인 절의 DONE 질문의 힌트 글이 실렸다")

        bed.passQuestion("Q3", cookie, twoQuestionsTopic)
        val after = bed.questionOf(data(bed.retrieveTopic(cookie, twoQuestionsTopic)), ALPHA.order, "Q1")
        assertEquals(listOf(RetrieveFixture.hintText(1, 1)), after["hint_texts"], "절의 인출이 끝났는데 힌트 글이 돌아오지 않았다")
    }

    // ── 새 질문 N(조각 5 의 계약 — 새 질문 N 을 받는다 · 고침 1: 3b 고침 1 의 17 을 없앤다) ──

    @Test
    fun `새 질문만 있는 절은 대조 뒤 그 새 질문을 퀴즈로 기다리고 WARN 이 없다`() {
        val cookie = bed.knownVisitor()
        bed.predictAndContrast(ALPHA.order, cookie, RetrieveFixture.NEW_QUESTION_TOPIC)
        val before = bed.logs.lines.size
        val response = bed.retrieveTopic(cookie, RetrieveFixture.NEW_QUESTION_TOPIC)
        val data = data(response)
        assertEquals(listOf("N1"), bed.quizOf(data, ALPHA.order).map { it["question"] }, "새 질문이 퀴즈 목록에 없다")
        assertEquals("ANSWER", bed.questionOf(data, ALPHA.order, "N1")["state"])
        assertEquals("QUIZ", bed.sectionAt(data, ALPHA.order)["state"], "새 질문이 남았는데 절이 대조까지로 끝났다")
        assertTrue(bed.text(response).contains("NEW-QUESTION-MARK"), "새 질문의 글이 실리지 않았다")
        assertEquals(emptyList<String>(), bed.logs.lines.drop(before).filter { it.startsWith("WARN") }, "새 질문을 받는 topic 이 WARN 을 남겼다")
    }
}
