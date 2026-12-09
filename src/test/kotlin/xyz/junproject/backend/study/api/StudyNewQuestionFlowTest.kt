package xyz.junproject.backend.study.api

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import xyz.junproject.backend.study.NewQuestionFixture
import xyz.junproject.backend.study.NewQuestionFixture.ALPHA
import xyz.junproject.backend.study.NewQuestionFixture.BRAVO
import xyz.junproject.backend.study.NewQuestionFixture.CHARLIE
import xyz.junproject.backend.study.NewQuestionFixture.MIXED_TOPIC
import xyz.junproject.backend.study.NewQuestionFixture.RANGE_TOPIC
import xyz.junproject.backend.study.RetrieveFixture
import xyz.junproject.backend.study.StudyTestBed
import xyz.junproject.backend.study.anyQuestion
import xyz.junproject.backend.study.answer
import xyz.junproject.backend.study.confirm
import xyz.junproject.backend.study.connect
import xyz.junproject.backend.study.giveUp
import xyz.junproject.backend.study.hint
import xyz.junproject.backend.study.installNewQuestions
import xyz.junproject.backend.study.integrationOf
import xyz.junproject.backend.study.integrationQuestion
import xyz.junproject.backend.study.labelsAt
import xyz.junproject.backend.study.passLabel
import xyz.junproject.backend.study.questionOf
import xyz.junproject.backend.study.retrieveTopic
import xyz.junproject.backend.study.warningsDuring
import java.util.UUID

/**
 * 새 질문 `N<k>` 이 학습 흐름(인출 → 통합)을 기존 질문과 같은 길로 걷는다 — 명세 "조각 5 의 계약 — 새 질문 N 을 받는다" 1 · 2 · 3 과 "고침 1"의 3 · 4 · 5 · 11.
 * - 퀴즈 목록에 `question: "N<k>"` 로 · 잠김 · 답 · 힌트 셋(시도해야 다음 칸) · 요소 대조(확정) · 다시 한 번 · 포기 · 차례(절 · 통합) · WARN 이 없다.
 * - 끝난 뒤의 정답 글 = 요소의 줄을 `- <요소>` 로 이은 목록(3-answer.md 에는 새 질문의 글이 없다).
 * - 저장: `quiz_attempt.question_number` · `study_hint.question_number` 에 `-k` · Q3 과 N3 은 서로의 상태 · 힌트 · 시도에 섞이지 않는다.
 * - 이름: `N1` ~ `N9999` 를 받는다 · `N0` · `N01` · `N10000` · `n1` 은 422 · 콘텐츠의 `N10000` 은 그 질문만 목록에서 빠진다(예외 없음).
 * 표본은 [NewQuestionFixture]. 실제 컨트롤러 · 서비스 위에 가짜 저장소 · 가짜 글 저장소([StudyTestBed]).
 */
class StudyNewQuestionFlowTest {
    private val bed = StudyTestBed().also { it.installNewQuestions() }

    @AfterEach
    fun close() = bed.close()

    private fun data(response: org.springframework.mock.web.MockHttpServletResponse) = bed.data(response)

    /** ALPHA(Q3 · N3)를 예측 · 대조해 둔 방문자 */
    private fun visitorAtAlphaQuiz() = bed.knownVisitor().also { bed.predictAndContrast(ALPHA.order, it, MIXED_TOPIC) }

    // ── 1. 퀴즈 목록 ─────────────────────────────────────

    @Test
    fun `새 질문이 절과 통합의 퀴즈 목록에 N 의 이름으로 적힌 차례대로 나오고 WARN 이 없다`() {
        val cookie = visitorAtAlphaQuiz()
        val (response, warnings) = bed.warningsDuring { bed.retrieveTopic(cookie, MIXED_TOPIC) }
        val data = data(response)
        assertEquals(listOf("Q3", "N3"), bed.labelsAt(data, ALPHA.order), "ALPHA 의 퀴즈(적힌 차례 그대로)")
        val n3 = bed.questionOf(data, ALPHA.order, "N3")
        assertEquals("ANSWER", n3["state"], "대조 뒤의 새 질문")
        assertTrue(n3["text"].toString().contains("NEWQ-N3-MARK"), "새 질문의 글이 없다: $n3")
        assertEquals(0, (n3["hints_opened"] as Number).toInt())
        assertEquals(listOf("Q1", "N2"), (integrationOf(data)["quiz"] as List<*>).map { (it as Map<*, *>)["question"] }, "통합의 퀴즈")
        assertEquals("LOCKED", integrationQuestion(data, "N2")["state"])
        assertEquals("QUIZ", bed.sectionAt(data, ALPHA.order)["state"], "새 질문이 남은 절은 대조 뒤 QUIZ")
        // 시도 전에는 새 질문의 요소 · 힌트 · 바꾼 질문이 어떤 응답에도 없다
        val raw = bed.text(response)
        (NewQuestionFixture.elementsOf("N3").map { it.substringBefore(' ') } + (1..3).map { "NEW-HINT-N3-$it-MARK" } + "NEW-REPHRASED-N3-A-MARK")
            .forEach { mark ->
                assertTrue(NewQuestionFixture.mixedStudy().contains(mark), "준비: 표본에 $mark 가 없다")
                assertFalse(raw.contains(mark), "시도 전에 보이면 안 되는 $mark 가 실렸다")
            }
        assertEquals(emptyList<String>(), warnings, "새 질문을 받는 주제의 topic 이 WARN 을 남겼다")
    }

    // ── 2. 힌트 · 답 · 확정 · 다시 한 번 · 포기 ────────────

    @Test
    fun `새 질문의 힌트는 칸마다 새 초안이 있어야 차례로 열리고 연 칸의 글만 보인다`() {
        val cookie = visitorAtAlphaQuiz()
        val first = bed.hint("N3", RetrieveFixture.draft(1), cookie, topic = MIXED_TOPIC)
        assertEquals(200, first.status, bed.text(first))
        val opened = bed.questionOf(data(first), ALPHA.order, "N3")
        assertEquals(1, (opened["hints_opened"] as Number).toInt())
        assertEquals(listOf(NewQuestionFixture.newHintText(3, 1)), opened["hint_texts"])
        assertFalse(bed.text(first).contains("NEW-HINT-N3-2-MARK"), "열지 않은 둘째 칸이 실렸다")
        assertEquals(422, bed.hint("N3", RetrieveFixture.draft(1), cookie, topic = MIXED_TOPIC).status, "앞 초안과 같은 글로 다음 칸이 열렸다")
        bed.hint("N3", RetrieveFixture.draft(2), cookie, topic = MIXED_TOPIC)
        val third = bed.hint("N3", RetrieveFixture.draft(3), cookie, topic = MIXED_TOPIC)
        assertEquals((1..3).map { NewQuestionFixture.newHintText(3, it) }, bed.questionOf(data(third), ALPHA.order, "N3")["hint_texts"])
        assertEquals(409, bed.hint("N3", RetrieveFixture.draft(4), cookie, topic = MIXED_TOPIC).status, "세 칸을 다 열었는데 또 열렸다")
    }

    @Test
    fun `새 질문에 답하면 CONFIRM 에 요소가 공개되고 맞음이 아니면 RETRY 에 요소의 목록이 정답 글로 실리며 둘째 시도 뒤 DONE 이다`() {
        val cookie = visitorAtAlphaQuiz()
        val first = UUID.randomUUID()
        val answered = bed.answer("N3", cookie, attemptId = first, topic = MIXED_TOPIC)
        assertEquals(200, answered.status, bed.text(answered))
        val confirming = bed.questionOf(data(answered), ALPHA.order, "N3")
        assertEquals("CONFIRM", confirming["state"])
        assertEquals(first.toString(), confirming["attempt_id"])
        assertEquals(1, (confirming["attempt_ordinal"] as Number).toInt())
        assertEquals(NewQuestionFixture.elementsOf("N3"), confirming["elements"])
        assertFalse(confirming.containsKey("answer_text"), "CONFIRM 에 정답 글이 있다")
        assertEquals(409, bed.answer("N3", cookie, topic = MIXED_TOPIC).status, "CONFIRM 에서 새 답을 받았다")

        val retry = bed.questionOf(data(bed.confirm(first, listOf(true, false), cookie)), ALPHA.order, "N3")
        assertEquals("RETRY", retry["state"])
        assertEquals("PARTIAL", retry["grade"])
        assertEquals(NewQuestionFixture.answerTextOf("N3"), (retry["answer_text"]), "RETRY 의 정답 글이 요소의 목록이 아니다: $retry")

        val second = UUID.randomUUID()
        val again = bed.questionOf(data(bed.answer("N3", cookie, attemptId = second, topic = MIXED_TOPIC)), ALPHA.order, "N3")
        assertEquals("CONFIRM", again["state"])
        assertEquals(2, (again["attempt_ordinal"] as Number).toInt(), "둘째 시도를 서버가 세지 않았다")
        val done = bed.questionOf(data(bed.confirm(second, listOf(false, false), cookie)), ALPHA.order, "N3")
        assertEquals("DONE", done["state"], "둘째 시도 뒤에 끝나지 않았다")
        assertEquals("WRONG", done["grade"])
        assertEquals(false, done["gave_up"])
    }

    @Test
    fun `절의 인출이 끝나면 DONE 의 새 질문에 요소와 요소의 목록인 정답 글이 실린다`() {
        val cookie = visitorAtAlphaQuiz()
        bed.passLabel("N3", cookie)
        bed.passLabel("Q3", cookie)
        val n3 = bed.questionOf(data(bed.retrieveTopic(cookie, MIXED_TOPIC)), ALPHA.order, "N3")
        assertEquals("DONE", n3["state"])
        assertEquals("CORRECT", n3["grade"])
        assertEquals(NewQuestionFixture.elementsOf("N3"), n3["elements"])
        assertEquals(NewQuestionFixture.answerTextOf("N3"), (n3["answer_text"]), "DONE 의 정답 글이 요소의 목록이 아니다: $n3")
        val q3 = bed.questionOf(data(bed.retrieveTopic(cookie, MIXED_TOPIC)), ALPHA.order, "Q3")
        assertTrue(q3["answer_text"].toString().contains("ANSWER-R3-MARK"), "기존 질문의 정답 글은 3-answer.md 그대로여야 한다: $q3")
    }

    @Test
    fun `새 질문을 ANSWER 에서 포기하면 틀림의 DONE 이고 CONFIRM 에서는 409 not_current 이다`() {
        val cookie = visitorAtAlphaQuiz()
        val gaveUp = bed.giveUp("N3", cookie, topic = MIXED_TOPIC)
        assertEquals(200, gaveUp.status, bed.text(gaveUp))
        val n3 = bed.questionOf(data(gaveUp), ALPHA.order, "N3")
        assertEquals("DONE", n3["state"])
        assertEquals("WRONG", n3["grade"])
        assertEquals(true, n3["gave_up"])

        val other = visitorAtAlphaQuiz()
        bed.answer("N3", other, topic = MIXED_TOPIC)
        val refused = bed.giveUp("N3", other, topic = MIXED_TOPIC)
        assertEquals(409, refused.status, bed.text(refused))
        assertEquals("not_current", bed.errorCode(refused))
    }

    // ── 3. 차례 ──────────────────────────────────────────

    @Test
    fun `새 질문이 있는 절은 그 질문까지 끝나야 다음 절이 열리고 새 질문만 있는 절도 대조 뒤 퀴즈를 기다린다`() {
        val cookie = visitorAtAlphaQuiz()
        bed.passLabel("Q3", cookie)
        val oneLeft = data(bed.retrieveTopic(cookie, MIXED_TOPIC))
        assertEquals("QUIZ", bed.sectionAt(oneLeft, ALPHA.order)["state"], "새 질문이 남았는데 절의 퀴즈가 끝났다")
        assertEquals("LOCKED", bed.sectionAt(oneLeft, BRAVO.order)["state"], "새 질문이 남았는데 다음 절이 열렸다")
        assertEquals(409, bed.predict(BRAVO.order, cookie, topic = MIXED_TOPIC).status, "새 질문이 남았는데 다음 절을 예측했다")

        bed.passLabel("N3", cookie)
        assertEquals("PREDICT", bed.sectionAt(data(bed.retrieveTopic(cookie, MIXED_TOPIC)), BRAVO.order)["state"])
        bed.predictAndContrast(BRAVO.order, cookie, MIXED_TOPIC)
        val bravo = data(bed.retrieveTopic(cookie, MIXED_TOPIC))
        assertEquals(listOf("N1"), bed.labelsAt(bravo, BRAVO.order), "새 질문만 있는 절의 퀴즈")
        assertEquals("QUIZ", bed.sectionAt(bravo, BRAVO.order)["state"], "새 질문만 있는 절이 대조 뒤 바로 끝났다")
        assertEquals("LOCKED", bed.sectionAt(bravo, CHARLIE.order)["state"])
        bed.passLabel("N1", cookie)
        val passed = data(bed.retrieveTopic(cookie, MIXED_TOPIC))
        assertEquals("CONTRASTED", bed.sectionAt(passed, BRAVO.order)["state"])
        assertEquals("PREDICT", bed.sectionAt(passed, CHARLIE.order)["state"])
    }

    @Test
    fun `통합은 새 질문까지 끝나야 DONE 이다`() {
        val cookie = visitorAtAlphaQuiz()
        bed.passLabel("Q3", cookie)
        bed.passLabel("N3", cookie)
        bed.predictAndContrast(BRAVO.order, cookie, MIXED_TOPIC)
        bed.passLabel("N1", cookie)
        bed.predictAndContrast(CHARLIE.order, cookie, MIXED_TOPIC)
        bed.passLabel("Q2", cookie)
        val connected = bed.connect(listOf("CONNECTION-TEXT-MARK 두 모드와 인터럽트는 전환으로 이어진다"), cookie, topic = MIXED_TOPIC)
        assertEquals(200, connected.status, bed.text(connected))
        assertEquals("ANSWER", integrationQuestion(data(connected), "N2")["state"])
        bed.passLabel("Q1", cookie)
        assertEquals("QUIZ", integrationOf(data(bed.retrieveTopic(cookie, MIXED_TOPIC)))["state"], "새 질문이 남았는데 통합이 끝났다")
        bed.passLabel("N2", cookie)
        val done = data(bed.retrieveTopic(cookie, MIXED_TOPIC))
        assertEquals("DONE", integrationOf(done)["state"])
        assertEquals(NewQuestionFixture.answerTextOf("N2"), (integrationQuestion(done, "N2")["answer_text"]))
    }

    // ── 4. 저장 · 섞이지 않음 ─────────────────────────────

    @Test
    fun `새 질문의 시도와 힌트는 기존 표에 음수 번호로 들어가고 해시는 질문 글의 해시다`() {
        val cookie = visitorAtAlphaQuiz()
        assertEquals(200, bed.hint("N3", RetrieveFixture.draft(1), cookie, topic = MIXED_TOPIC).status, "준비: N3 의 힌트")
        val attemptId = UUID.randomUUID()
        assertEquals(200, bed.answer("N3", cookie, attemptId = attemptId, topic = MIXED_TOPIC).status, "준비: N3 의 답")
        val hint = bed.fake.studyHints.single().second
        assertEquals(-3, hint.questionNumber, "study_hint.question_number")
        assertEquals(MIXED_TOPIC, hint.topicPath)
        val stored = bed.fake.attempts.getValue(attemptId)
        assertEquals(-3, stored.questionNumber, "quiz_attempt.question_number")
        assertEquals(NewQuestionFixture.newHashOf("N3"), stored.questionHash, "quiz_attempt.question_hash")
        assertTrue(bed.fake.attempts.values.none { it.questionNumber == 3 }, "N3 의 시도가 Q3 의 번호로 들어갔다")
    }

    @Test
    fun `Q3 과 N3 이 한 절에 함께 있을 때 서로의 힌트 상태 시도에 섞이지 않는다`() {
        val cookie = visitorAtAlphaQuiz()
        bed.hint("N3", RetrieveFixture.draft(1), cookie, topic = MIXED_TOPIC)
        bed.hint("N3", RetrieveFixture.draft(2), cookie, topic = MIXED_TOPIC)
        val n3Attempt = UUID.randomUUID()
        val answered = data(bed.answer("N3", cookie, attemptId = n3Attempt, topic = MIXED_TOPIC))
        val q3 = bed.questionOf(answered, ALPHA.order, "Q3")
        assertEquals("ANSWER", q3["state"], "N3 의 답이 Q3 의 상태를 바꿨다")
        assertEquals(0, (q3["hints_opened"] as Number).toInt(), "N3 의 힌트가 Q3 에 셌다")
        assertEquals(emptyList<Any>(), q3["hint_texts"])
        assertEquals(2, (bed.questionOf(answered, ALPHA.order, "N3")["hints_opened"] as Number).toInt())

        val q3Hint = bed.hint("Q3", RetrieveFixture.draft(1), cookie, topic = MIXED_TOPIC)
        assertEquals(200, q3Hint.status, "N3 의 칸이 Q3 의 첫 힌트를 막았다: ${bed.text(q3Hint)}")
        assertEquals(listOf(RetrieveFixture.hintText(3, 1)), bed.questionOf(data(q3Hint), ALPHA.order, "Q3")["hint_texts"])
        bed.confirm(n3Attempt, listOf(true, false), cookie)                    // N3 = RETRY
        val q3Attempt = UUID.randomUUID()
        val q3Answered = bed.questionOf(data(bed.answer("Q3", cookie, attemptId = q3Attempt, topic = MIXED_TOPIC)), ALPHA.order, "Q3")
        assertEquals("CONFIRM", q3Answered["state"])
        assertEquals(1, (q3Answered["attempt_ordinal"] as Number).toInt(), "N3 의 시도가 Q3 의 시도 수에 셌다")
        assertEquals(RetrieveFixture.ELEMENT_COUNTS.getValue(3), (q3Answered["elements"] as List<*>).size)
        val bothNow = data(bed.retrieveTopic(cookie, MIXED_TOPIC))
        assertEquals("RETRY", bed.questionOf(bothNow, ALPHA.order, "N3")["state"], "Q3 의 답이 N3 의 상태를 바꿨다")
        assertEquals(3, bed.fake.attempts.getValue(q3Attempt).questionNumber)
        assertEquals(-3, bed.fake.attempts.getValue(n3Attempt).questionNumber)
    }

    // ── 5. 이름 ──────────────────────────────────────────

    @Test
    fun `N9999 까지 받고 콘텐츠의 N10000 은 그 질문만 목록에서 빠지며 예외가 없다`() {
        val cookie = bed.knownVisitor()
        bed.predictAndContrast(ALPHA.order, cookie, RANGE_TOPIC)
        val data = data(bed.retrieveTopic(cookie, RANGE_TOPIC))
        assertEquals(listOf("N9999"), bed.labelsAt(data, ALPHA.order))
        bed.passLabel("N9999", cookie, RANGE_TOPIC)
        bed.predictAndContrast(BRAVO.order, cookie, RANGE_TOPIC)
        val (response, warnings) = bed.warningsDuring { bed.retrieveTopic(cookie, RANGE_TOPIC) }
        assertEquals(1, warnings.size, "받지 않는 이름(N10000)을 뺀 WARN 이 한 줄이어야 한다: $warnings")
        assertFalse(warnings.single().contains("NEWQ-N10000-MARK"), "WARN 에 질문의 글이 실렸다")
        val after = data(response)
        assertEquals(emptyList<Any>(), bed.labelsAt(after, BRAVO.order), "N10000 이 퀴즈 목록에 있다")
        assertEquals("CONTRASTED", bed.sectionAt(after, BRAVO.order)["state"], "남은 퀴즈가 없는 절은 대조까지")
        assertNull(bed.anyQuestion(after, "N10000"))
        assertFalse(bed.text(response).contains("NEWQ-N10000-MARK"), "N10000 의 글이 실렸다")
    }

    @Test
    fun `질문의 이름이 N0 N01 N10000 n1 이면 힌트와 답은 422 이다`() {
        val cookie = bed.knownVisitor()
        bed.predictAndContrast(ALPHA.order, cookie, RANGE_TOPIC)
        listOf("N0", "N01", "N10000", "n1", "N").forEach { label ->
            val hinted = bed.hint(label, RetrieveFixture.draft(1), cookie, topic = RANGE_TOPIC)
            assertEquals(422, hinted.status, "힌트 $label: ${bed.text(hinted)}")
            val answered = bed.answer(label, cookie, topic = RANGE_TOPIC)
            assertEquals(422, answered.status, "답 $label: ${bed.text(answered)}")
        }
        // 받는 이름의 끝 — 같은 주제에서 N9999 는 받는다(위의 422 가 주제 탓이 아님을 보인다)
        assertEquals(200, bed.hint("N9999", RetrieveFixture.draft(1), cookie, topic = RANGE_TOPIC).status, "N9999 를 받지 않았다")
    }
}
