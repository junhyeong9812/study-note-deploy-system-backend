package xyz.junproject.backend.study.api

import jakarta.servlet.http.Cookie
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import xyz.junproject.backend.chat.usecase.EscalateResult
import xyz.junproject.backend.progress.domain.Grade
import xyz.junproject.backend.study.NewQuestionFixture
import xyz.junproject.backend.study.NewQuestionFixture.ALPHA
import xyz.junproject.backend.study.NewQuestionFixture.MIXED_TOPIC
import xyz.junproject.backend.study.ReviewFixture.december
import xyz.junproject.backend.study.RetrieveFixture
import xyz.junproject.backend.study.StudyTestBed
import xyz.junproject.backend.study.answerItem
import xyz.junproject.backend.study.answerLines
import xyz.junproject.backend.study.hasReviewItem
import xyz.junproject.backend.study.hint
import xyz.junproject.backend.study.installNewQuestions
import xyz.junproject.backend.study.passLabel
import xyz.junproject.backend.study.reviewAnswer
import xyz.junproject.backend.study.reviewAnswerBody
import xyz.junproject.backend.study.reviewConfirm
import xyz.junproject.backend.study.reviewGiveUp
import xyz.junproject.backend.study.reviewItem
import xyz.junproject.backend.study.reviewItems
import xyz.junproject.backend.study.reviewSuggest
import xyz.junproject.backend.study.reviewToday
import xyz.junproject.backend.study.seedAttempt
import xyz.junproject.backend.study.todayData
import java.time.Duration
import java.util.UUID

/**
 * 새 질문 `N<k>` 의 복습 — 명세 "조각 5 의 계약 — 새 질문 N 을 받는다" 5 와 "고침 1"의 2 · 5 · 6 · 7 · 8.
 * - 확정된 새 질문의 시도는 기존 질문과 같은 규칙으로 일정에 실린다 · `/api/review/today` 의 항목은 `question: "N<k>"` · 바꾼 질문 · 요소 모드.
 * - 쓰기(answers · suggestions · confirmations · give-ups)가 `N<k>` 를 받는다 · 차례 = 같은 날 · 같은 주제에서 기존 질문 번호순 뒤에 새 질문 수의 차례.
 * - "한 번호 하루 한 칸"의 열쇠는 (주제, 저장된 번호) — Q3 과 N3 은 다른 칸.
 * - 새 질문의 글이 바뀌면(해시가 다르면) 일정에서 빠지고 빠진 수(`missing_questions`)로 센다 · 채점 전의 시도가 옛 판이거나 새 질문이 지워지면 give_up_only.
 * - 주제의 학습 콘텐츠가 읽히지 않아도 그 주제의 기존 질문 복습은 그대로 나온다.
 * 새 질문의 기록은 저장의 꼴(계약 1 — `question_number = -k` · 해시 = 질문 글의 해시)로 심거나 학습 흐름(HTTP)으로 만든다. 시험대의 오늘 = 2026-12-08(한국).
 */
class ReviewNewQuestionTest {
    private val bed = StudyTestBed().also { it.installNewQuestions() }

    @AfterEach
    fun close() = bed.close()

    /** 새 질문 N<k> 의 시도 한 줄을 저장의 꼴로 심는다 */
    private fun seedNew(cookie: Cookie, k: Int, at: java.time.Instant, grade: Grade?, study: String = NewQuestionFixture.mixedStudy()) =
        bed.seedAttempt(cookie, MIXED_TOPIC, -k, at, grade, questionHash = NewQuestionFixture.newHashOf("N$k", study))

    private fun seedOld(cookie: Cookie, n: Int, at: java.time.Instant, grade: Grade?) = bed.seedAttempt(cookie, MIXED_TOPIC, n, at, grade)

    private fun item(cookie: Cookie, question: String) = reviewItem(bed.todayData(cookie), MIXED_TOPIC, question)

    /** 새 질문 N1 의 줄을 고친 판 */
    private fun changedN1Study() = NewQuestionFixture.mixedStudy(newQuestionLines = { k ->
        if (k == 1) "N1. (개념) NEWQ-N1-MARK 새 질문 1 을 고쳐 쓴 글" else NewQuestionFixture.newQuestionLine(k)
    })

    // ── 일정에 실린다 ──────────────────────────────────────

    @Test
    fun `학습 흐름에서 확정한 새 질문이 다음 날 오늘의 복습에 N 의 이름과 바꾼 질문의 요소 모드로 나온다`() {
        val cookie = bed.knownVisitor()
        bed.predictAndContrast(ALPHA.order, cookie, MIXED_TOPIC)
        bed.passLabel("N3", cookie)
        assertFalse(hasReviewItem(bed.todayData(cookie), MIXED_TOPIC, "N3"), "확정한 날에 복습으로 나왔다")

        bed.clock.advance(Duration.ofDays(1))
        val response = bed.reviewToday(cookie)
        val n3 = reviewItem(bed.data(response), MIXED_TOPIC, "N3")
        assertEquals("elements", n3["mode"])
        assertEquals("ONE_DAY", n3["stage"])
        assertEquals("2026-12-09", n3["next_review_on"])
        assertEquals("ANSWER", n3["state"])
        assertEquals(0, (n3["variant"] as Number).toInt(), "첫 복습은 첫 바꾼 질문")
        assertEquals(NewQuestionFixture.rephrasedOf(3), n3["text"], "보일 질문 = 새 질문의 바꾼 질문")
        assertEquals(NewQuestionFixture.newHashOf("N3"), n3["question_hash"])
        val raw = bed.text(response)
        NewQuestionFixture.elementsOf("N3").map { it.substringBefore(' ') }.forEach { assertFalse(raw.contains(it), "답 전에 요소 $it 가 실렸다") }
        assertFalse(raw.contains("\"Q-3\""), "새 질문이 음수 번호의 Q 로 나갔다")
    }

    @Test
    fun `새 질문의 일정은 같은 기록을 가진 기존 질문의 일정과 같다`() {
        val cookie = bed.knownVisitor()
        listOf(1, 2, 3).forEach { n ->
            val history = when (n) {
                1 -> listOf(december(4) to Grade.CORRECT, december(5) to Grade.CORRECT)   // 3일 단계 · 12-08
                2 -> listOf(december(6) to Grade.CORRECT, december(7) to Grade.WRONG)     // 틀림 → 1일 · 12-08
                else -> listOf(december(6) to Grade.CORRECT, december(7) to Grade.CORRECT) // 3일 단계 · 12-10(오늘이 아니다)
            }
            history.forEach { (at, grade) -> seedOld(cookie, n, at, grade); seedNew(cookie, n, at, grade) }
        }
        val data = bed.todayData(cookie)
        assertEquals("THREE_DAYS", reviewItem(data, MIXED_TOPIC, "Q1")["stage"], "준비: 기존 질문의 기대")
        assertEquals("ONE_DAY", reviewItem(data, MIXED_TOPIC, "Q2")["stage"], "준비: 기존 질문의 기대")
        assertFalse(hasReviewItem(data, MIXED_TOPIC, "Q3"), "준비: 기존 질문의 기대")
        listOf(1, 2).forEach { n ->
            val old = reviewItem(data, MIXED_TOPIC, "Q$n")
            val new = reviewItem(data, MIXED_TOPIC, "N$n")
            assertEquals(old["stage"], new["stage"], "N$n 의 단계")
            assertEquals(old["next_review_on"], new["next_review_on"], "N$n 의 다음 복습일")
        }
        assertFalse(hasReviewItem(data, MIXED_TOPIC, "N3"), "복습일이 아닌 새 질문이 나왔다")
    }

    @Test
    fun `힌트를 쓴 새 질문의 맞음은 기존 질문처럼 단계를 올리지 않고 다음 날 다시 나온다`() {
        val cookie = bed.knownVisitor()
        bed.predictAndContrast(ALPHA.order, cookie, MIXED_TOPIC)
        // 앞서 맞힌 기록(1일 단계 · 복습일 12-07) — 오늘(12-08)의 맞음은 도움이 없으면 3일 단계로 오른다
        seedOld(cookie, 3, december(6), Grade.CORRECT)
        seedNew(cookie, 3, december(6), Grade.CORRECT)
        listOf("Q3", "N3").forEach { label ->
            assertEquals(200, bed.hint(label, RetrieveFixture.draft(1), cookie, topic = MIXED_TOPIC).status, "준비: $label 의 힌트")
            bed.passLabel(label, cookie)
        }
        bed.clock.advance(Duration.ofDays(1))
        val data = bed.todayData(cookie)
        val old = reviewItem(data, MIXED_TOPIC, "Q3")
        assertEquals("ONE_DAY", old["stage"], "준비: 힌트를 쓴 기존 질문의 맞음은 1일")
        val new = reviewItem(data, MIXED_TOPIC, "N3")
        assertEquals("ONE_DAY", new["stage"], "힌트를 쓴 새 질문의 맞음이 단계를 올렸다")
        assertEquals("2026-12-09", new["next_review_on"])
    }

    // ── 차례 · 자리 ────────────────────────────────────────

    @Test
    fun `같은 날 같은 주제의 복습은 기존 질문이 번호순으로 먼저이고 새 질문이 그 뒤에 수의 차례다`() {
        val cookie = bed.knownVisitor()
        val at = december(7)
        seedOld(cookie, 3, at, Grade.CORRECT)
        seedNew(cookie, 3, at, Grade.CORRECT)
        seedNew(cookie, 1, at, Grade.CORRECT)
        seedOld(cookie, 1, at, Grade.CORRECT)
        seedNew(cookie, 2, at, Grade.CORRECT)
        val order = reviewItems(bed.todayData(cookie)).filter { it["topic"] == MIXED_TOPIC }.map { it["question"] }
        assertEquals(listOf("Q1", "Q3", "N1", "N2", "N3"), order)
    }

    @Test
    fun `Q3 과 N3 은 오늘 목록의 다른 칸이고 하나의 대기가 다른 하나의 답을 막지 않는다`() {
        val cookie = bed.knownVisitor()
        seedOld(cookie, 3, december(7), Grade.CORRECT)
        seedNew(cookie, 3, december(7), Grade.CORRECT)
        val newAttempt = UUID.randomUUID()
        val answered = bed.answerItem(item(cookie, "N3"), cookie, attemptId = newAttempt)
        assertEquals(200, answered.status, bed.text(answered))
        val afterNew = bed.data(answered)
        assertEquals("CONFIRM", reviewItem(afterNew, MIXED_TOPIC, "N3")["state"])
        assertEquals(NewQuestionFixture.elementsOf("N3"), reviewItem(afterNew, MIXED_TOPIC, "N3")["elements"], "새 질문의 요소(4-study.md 의 것)")
        assertEquals("ANSWER", reviewItem(afterNew, MIXED_TOPIC, "Q3")["state"], "N3 의 답이 Q3 의 칸을 차지했다")
        assertEquals(-3, bed.fake.attempts.getValue(newAttempt).questionNumber, "복습 시도의 저장 번호")

        val oldAttempt = UUID.randomUUID()
        val oldAnswered = bed.answerItem(item(cookie, "Q3"), cookie, attemptId = oldAttempt)
        assertEquals(200, oldAnswered.status, "N3 의 대기가 Q3 의 답을 막았다: ${bed.text(oldAnswered)}")
        val both = bed.data(oldAnswered)
        assertEquals(oldAttempt.toString(), reviewItem(both, MIXED_TOPIC, "Q3")["attempt_id"])
        assertEquals(newAttempt.toString(), reviewItem(both, MIXED_TOPIC, "N3")["attempt_id"])
        assertEquals(3, bed.fake.attempts.getValue(oldAttempt).questionNumber)
    }

    // ── 쓰기 ──────────────────────────────────────────────

    @Test
    fun `새 질문의 복습 답을 요소로 확정하면 DONE 에 채점과 요소의 목록인 정답 글이 실린다`() {
        val cookie = bed.knownVisitor()
        seedNew(cookie, 3, december(7), Grade.CORRECT)
        val attemptId = UUID.randomUUID()
        assertEquals(200, bed.answerItem(item(cookie, "N3"), cookie, attemptId = attemptId).status, "준비: N3 의 복습 답")
        val confirmed = bed.reviewConfirm(attemptId, listOf(true, false), cookie)
        assertEquals(200, confirmed.status, bed.text(confirmed))
        val done = reviewItem(bed.data(confirmed), MIXED_TOPIC, "N3")
        assertEquals("DONE", done["state"])
        assertEquals("PARTIAL", done["grade"])
        assertEquals(NewQuestionFixture.answerListOf("N3"), answerLines(done["answer_text"]), "새 질문의 정답 글이 요소의 목록이 아니다: $done")
        assertEquals(Grade.PARTIAL, bed.fake.attempts.getValue(attemptId).grade)
    }

    @Test
    fun `새 질문의 복습 제안은 새 질문의 요소와 보인 바꾼 질문으로 Claude 를 한 번 부른다`() {
        val cookie = bed.knownVisitor()
        seedNew(cookie, 1, december(7), Grade.CORRECT)
        val attemptId = UUID.randomUUID()
        assertEquals(200, bed.answerItem(item(cookie, "N1"), cookie, attemptId = attemptId).status, "준비: N1 의 복습 답")
        bed.grader.answer = { EscalateResult.Answered("1. 없음 | -\n2. 없음 | -\n3. 없음 | -", false) }
        val suggested = bed.reviewSuggest(attemptId, cookie)
        assertEquals(200, suggested.status, bed.text(suggested))
        assertEquals(1, bed.grader.calls.get())
        val prompt = bed.grader.prompts.single()
        NewQuestionFixture.elementsOf("N1").forEach { assertTrue(prompt.contains(it), "프롬프트에 새 질문의 요소가 없다: $it") }
        assertTrue(prompt.contains(NewQuestionFixture.REPHRASED_N1_A), "프롬프트에 보인 바꾼 질문이 없다")
        assertTrue(reviewItem(bed.data(suggested), MIXED_TOPIC, "N1").containsKey("suggestion"), "제안이 항목에 없다")
    }

    @Test
    fun `복습일인 새 질문을 답 전에 포기하면 틀림의 DONE 이다`() {
        val cookie = bed.knownVisitor()
        seedNew(cookie, 2, december(7), Grade.CORRECT)
        val gaveUp = bed.reviewGiveUp(item(cookie, "N2"), cookie)
        assertEquals(200, gaveUp.status, bed.text(gaveUp))
        val done = reviewItem(bed.data(gaveUp), MIXED_TOPIC, "N2")
        assertEquals("DONE", done["state"])
        assertEquals("WRONG", done["grade"])
        assertEquals(NewQuestionFixture.answerListOf("N2"), answerLines(done["answer_text"]))
    }

    @Test
    fun `복습 답의 질문 이름이 N0 N01 N10000 n1 이면 422 이다`() {
        val cookie = bed.knownVisitor()
        seedNew(cookie, 1, december(7), Grade.CORRECT)
        val base = reviewAnswerBody(item(cookie, "N1"), UUID.randomUUID(), RetrieveFixture.ANSWER_TEXT)
        listOf("N0", "N01", "N10000", "n1").forEach { label ->
            val response = bed.reviewAnswer(base + mapOf("attempt_id" to UUID.randomUUID().toString(), "question" to label), cookie)
            assertEquals(422, response.status, "$label: ${bed.text(response)}")
        }
        assertEquals(200, bed.reviewAnswer(base, cookie).status, "같은 몸의 N1 은 받아야 한다(위의 422 가 이름 탓임을 보인다)")
    }

    // ── 판이 바뀜 · 없어짐 ──────────────────────────────────

    @Test
    fun `새 질문의 글이 바뀌면 그 질문은 일정에서 빠지고 빠진 수로 세어진다`() {
        val cookie = bed.knownVisitor()
        seedOld(cookie, 1, december(7), Grade.CORRECT)
        seedNew(cookie, 1, december(7), Grade.CORRECT)
        val before = bed.todayData(cookie)
        assertTrue(hasReviewItem(before, MIXED_TOPIC, "N1"), "준비: 바뀌기 전에는 N1 이 나와야 한다")
        assertEquals(0, (before["missing_questions"] as Number).toInt())

        bed.commit("e1".repeat(20), mapOf("$MIXED_TOPIC/4-study.md" to changedN1Study()))
        val after = bed.todayData(cookie)
        assertFalse(hasReviewItem(after, MIXED_TOPIC, "N1"), "글이 바뀐 새 질문이 일정에 남았다")
        assertEquals(1, (after["missing_questions"] as Number).toInt(), "글이 바뀐 새 질문의 기록이 빠진 수로 세어지지 않았다")
        assertTrue(hasReviewItem(after, MIXED_TOPIC, "Q1"), "기존 질문의 복습이 사라졌다")
    }

    @Test
    fun `채점 전의 새 질문 복습 시도가 옛 판이 되면 give_up_only 이고 포기로 끝난다`() {
        val cookie = bed.knownVisitor()
        seedNew(cookie, 1, december(7), Grade.CORRECT)
        val attemptId = UUID.randomUUID()
        assertEquals(200, bed.answerItem(item(cookie, "N1"), cookie, attemptId = attemptId).status, "준비: N1 의 복습 답")
        bed.commit("e2".repeat(20), mapOf("$MIXED_TOPIC/4-study.md" to changedN1Study()))

        val pending = item(cookie, "N1")
        assertEquals(true, pending["give_up_only"], "옛 판의 대기 시도에 give_up_only 가 없다: $pending")
        assertEquals("CONFIRM", pending["state"])
        assertEquals(attemptId.toString(), pending["attempt_id"])
        listOf("elements", "answer_text", "suggestion").forEach { assertFalse(pending.containsKey(it), "give_up_only 항목에 $it 가 실렸다: $pending") }
        val gaveUp = bed.reviewGiveUp(pending, cookie)
        assertEquals(200, gaveUp.status, bed.text(gaveUp))
        assertEquals(Grade.WRONG, bed.fake.attempts.getValue(attemptId).grade, "대기 시도에 틀림을 채점하지 않았다")
        assertTrue(reviewItems(bed.todayData(cookie)).none { it["question"] == "N1" && it["state"] != "DONE" }, "포기 뒤에도 N1 이 대기로 남았다")
    }

    @Test
    fun `채점 전의 새 질문 복습 시도의 새 질문이 지워지면 give_up_only 이고 포기로 끝난다`() {
        val cookie = bed.knownVisitor()
        seedNew(cookie, 1, december(7), Grade.CORRECT)
        val attemptId = UUID.randomUUID()
        assertEquals(200, bed.answerItem(item(cookie, "N1"), cookie, attemptId = attemptId).status, "준비: N1 의 복습 답")
        val withoutN1 = NewQuestionFixture.study(MIXED_TOPIC, listOf("Q3, N3", null, "Q2"), "Q1, N2", listOf(2, 3))
        bed.commit("e3".repeat(20), mapOf("$MIXED_TOPIC/4-study.md" to withoutN1))

        val pending = item(cookie, "N1")
        assertEquals(true, pending["give_up_only"], "지워진 새 질문의 대기 시도에 give_up_only 가 없다: $pending")
        val gaveUp = bed.reviewGiveUp(pending, cookie)
        assertEquals(200, gaveUp.status, bed.text(gaveUp))
        assertEquals(Grade.WRONG, bed.fake.attempts.getValue(attemptId).grade)
    }

    @Test
    fun `주제의 학습 콘텐츠가 읽히지 않아도 그 주제의 기존 질문 복습은 그대로 나오고 새 질문은 빠진 수다`() {
        val cookie = bed.knownVisitor()
        seedOld(cookie, 1, december(7), Grade.CORRECT)
        seedNew(cookie, 1, december(7), Grade.CORRECT)
        val malformed = NewQuestionFixture.mixedStudy().substringBefore("\n## 통합")
        bed.commit("e4".repeat(20), mapOf("$MIXED_TOPIC/4-study.md" to malformed))
        val response = bed.reviewToday(cookie)
        assertEquals(200, response.status, bed.text(response))
        val data = bed.data(response)
        val q1 = reviewItem(data, MIXED_TOPIC, "Q1")
        assertEquals("self", q1["mode"], "학습 콘텐츠가 없으면 기존 질문은 스스로 채점")
        assertFalse(hasReviewItem(data, MIXED_TOPIC, "N1"), "읽히지 않는 콘텐츠의 새 질문이 나왔다")
        assertEquals(1, (data["missing_questions"] as Number).toInt(), "새 질문의 기록이 빠진 수로 세어지지 않았다")
    }
}
