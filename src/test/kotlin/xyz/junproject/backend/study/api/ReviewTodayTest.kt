package xyz.junproject.backend.study.api

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders
import xyz.junproject.backend.progress.domain.Grade
import xyz.junproject.backend.study.RetrieveFixture
import xyz.junproject.backend.study.ReviewFixture
import xyz.junproject.backend.study.ReviewFixture.CAP
import xyz.junproject.backend.study.ReviewFixture.PLAIN_TOPIC
import xyz.junproject.backend.study.ReviewFixture.STAGED_TOPIC
import xyz.junproject.backend.study.ReviewFixture.december
import xyz.junproject.backend.study.ReviewFixture.november
import xyz.junproject.backend.study.StudyTestBed
import xyz.junproject.backend.study.answerItem
import xyz.junproject.backend.study.assertNoMarks
import xyz.junproject.backend.study.dueToday
import xyz.junproject.backend.study.finishReview
import xyz.junproject.backend.study.hasReviewItem
import xyz.junproject.backend.study.installReview
import xyz.junproject.backend.study.reviewConfirm
import xyz.junproject.backend.study.reviewGrade
import xyz.junproject.backend.study.reviewItem
import xyz.junproject.backend.study.reviewItems
import xyz.junproject.backend.study.reviewToday
import xyz.junproject.backend.study.seedAttempt
import xyz.junproject.backend.study.seedCorrectOn
import xyz.junproject.backend.study.todayData
import xyz.junproject.backend.study.wikiStatus
import java.util.UUID

/**
 * 오늘의 복습 목록 `GET /api/review/today` — 명세 "조각 4 의 계약" backend 1 · 3 · 5 와 "고침 1"의 2 · 3 · 4 · 5 · 11 · 12 · 13.
 * - 오늘 복습일이 된 지금 질문(모든 주제)을 다음 복습일 · 주제 · 번호의 차례로 · 정답 · 요소 · 바꾼 질문의 답이 없다.
 * - 하루 상한 20 = 오늘 시작한 문제 수(채점 여부와 상관없이) — 목록 = 시작한 것(대기 · 끝냄) + 아직 시작하지 않은 복습일 질문을 `20 − 시작한 수` 개까지.
 * - 채점하지 않은 복습 시도는 일정 계산에서 빠진다 — 답만 내고 떠나도 그 질문은 오늘의 할 일로 남는다.
 * - 일곱 단계(이름은 고침 1 의 11) · 옛 기록의 재계산(옛 익힘 = 7일 단계를 맞힌 날 + 21일).
 * 시험대의 오늘 = 2026-12-08(한국).
 */
class ReviewTodayTest {
    private val bed = StudyTestBed().also { it.installReview() }

    @AfterEach
    fun close() = bed.close()

    private val itemKeysBeforeAnswer = setOf("topic", "question", "question_hash", "text", "variant", "mode", "stage", "next_review_on", "state")

    @Test
    fun `오늘 복습일이 된 지금 질문을 다음 복습일 주제 번호의 차례로 싣고 정답 요소 바꾼 질문의 답이 없다`() {
        val cookie = bed.knownVisitor()
        bed.seedAttempt(cookie, STAGED_TOPIC, 3, december(7), Grade.CORRECT)    // 1일 단계 → 12-08 오늘
        bed.seedAttempt(cookie, PLAIN_TOPIC, 2, december(6), Grade.WRONG)        // → 12-07 지남
        bed.seedAttempt(cookie, STAGED_TOPIC, 1, december(5), Grade.PARTIAL)     // → 12-06 지남
        bed.seedAttempt(cookie, PLAIN_TOPIC, 5, december(8), Grade.CORRECT)      // → 12-09 아직
        bed.seedAttempt(cookie, PLAIN_TOPIC, 6, december(7), Grade.CORRECT, questionHash = "0".repeat(64))   // 옛 질문의 기록 — 계산에서 빠진다

        val response = bed.reviewToday(cookie)
        val data = bed.data(response)

        assertEquals(listOf(STAGED_TOPIC to "Q1", PLAIN_TOPIC to "Q2", STAGED_TOPIC to "Q3"), reviewItems(data).map { it["topic"] to it["question"] })
        val q1 = reviewItem(data, STAGED_TOPIC, "Q1")
        assertEquals(itemKeysBeforeAnswer, q1.keys, "답 전의 항목에 다른 칸이 있다: $q1")
        assertEquals(ReviewFixture.hashOf(STAGED_TOPIC, 1), q1["question_hash"])
        assertEquals("elements", q1["mode"])
        assertEquals("ONE_DAY", q1["stage"])
        assertEquals("2026-12-06", q1["next_review_on"])
        assertEquals("ANSWER", q1["state"])
        assertEquals(0, (q1["variant"] as Number).toInt(), "첫 복습은 첫 바꾼 질문(채점된 복습 시도 0 mod 2)")
        assertEquals(ReviewFixture.VARIANT_Q1_A, q1["text"], "보일 질문 = 바꾼 질문(답의 구분자 앞까지)")
        val q2 = reviewItem(data, PLAIN_TOPIC, "Q2")
        assertEquals(itemKeysBeforeAnswer, q2.keys)
        assertEquals("self", q2["mode"])
        assertNull(q2["variant"], "self 모드에는 바꾼 질문이 없다")
        assertEquals(ReviewFixture.questionTextOf(PLAIN_TOPIC, 2), q2["text"])
        assertEquals("2026-12-07", q2["next_review_on"])
        assertEquals(ReviewFixture.VARIANT_Q3_A, reviewItem(data, STAGED_TOPIC, "Q3")["text"])
        assertEquals(CAP, (data["cap"] as Number).toInt())
        assertEquals(0, (data["remaining"] as Number).toInt())
        val raw = bed.text(response)
        assertNoMarks(raw, ReviewFixture.hiddenBeforeAnswer(STAGED_TOPIC, 1) + ReviewFixture.hiddenBeforeAnswer(STAGED_TOPIC, 3) +
            ReviewFixture.hiddenBeforeAnswer(PLAIN_TOPIC, 2), "오늘의 복습 목록")
        assertTrue(response.getHeader("Cache-Control")?.contains("no-store") == true, "no-store 가 없다")
        assertEquals(emptyList<String>(), response.getHeaders("Set-Cookie"), "읽기는 쿠키를 놓지 않는다")
    }

    @Test
    fun `쿠키가 없으면 빈 목록이고 방문자를 만들지 않는다`() {
        val response = bed.reviewToday(null)
        val data = bed.data(response)
        assertEquals("none", data["progress"])
        assertEquals(emptyList<Any?>(), data["items"])
        assertEquals(CAP, (data["cap"] as Number).toInt())
        assertTrue(bed.fake.visitorsByHash.isEmpty(), "읽기가 방문자를 만들었다")
        assertEquals(emptyList<String>(), response.getHeaders("Set-Cookie"))
    }

    @Test
    fun `저장소를 쓸 수 없으면 목록은 불러올 수 없음이다`() {
        val cookie = bed.knownVisitor()
        bed.dueToday(cookie, PLAIN_TOPIC, 1)
        bed.fake.failingAll = true
        val data = bed.data(bed.reviewToday(cookie))
        assertEquals("unavailable", data["progress"])
        assertEquals(emptyList<Any?>(), data["items"])
    }

    @Test
    fun `내용 저장소를 읽지 못하면 503 content_unavailable 이다`() {
        val cookie = bed.knownVisitor()
        bed.dueToday(cookie, PLAIN_TOPIC, 1)
        bed.notes.failingPaths += "$PLAIN_TOPIC/1-question.md"
        val response = bed.reviewToday(cookie)
        assertEquals(503, response.status, bed.text(response))
        assertEquals("content_unavailable", bed.errorCode(response))
    }

    // ── 하루 상한(고침 1 의 4) ─────────────────────────────

    @Test
    fun `하루 상한은 20 이고 넘는 복습일 질문은 목록에 없고 remaining 으로 센다`() {
        val cookie = bed.knownVisitor()
        (1..22).forEach { bed.dueToday(cookie, PLAIN_TOPIC, it) }
        val data = bed.todayData(cookie)
        assertEquals((1..20).map { "Q$it" }, reviewItems(data).map { it["question"] })
        assertEquals(2, (data["remaining"] as Number).toInt())
        assertEquals(CAP, (data["cap"] as Number).toInt())
    }

    @Test
    fun `채점하지 않은 복습 시도는 오늘 목록에 대기로 남고 상한의 수에 든다`() {
        val cookie = bed.knownVisitor()
        (1..22).forEach { bed.dueToday(cookie, PLAIN_TOPIC, it) }
        val first = reviewItem(bed.todayData(cookie), PLAIN_TOPIC, "Q1")
        val attemptId = UUID.randomUUID()
        assertEquals(200, bed.answerItem(first, cookie, attemptId = attemptId).status)

        val data = bed.todayData(cookie)
        val waiting = reviewItem(data, PLAIN_TOPIC, "Q1")
        assertEquals("GRADE", waiting["state"])
        assertEquals(attemptId.toString(), waiting["attempt_id"])
        assertEquals(ReviewFixture.answerTextOf(PLAIN_TOPIC, 1), waiting["answer_text"], "self 모드는 답을 낸 뒤 정답 글을 보인다")
        assertFalse(waiting.containsKey("grade"))
        assertEquals(20, reviewItems(data).size, "시작한 1 + 시작하지 않은 19")
        assertFalse(hasReviewItem(data, PLAIN_TOPIC, "Q21"))
        assertEquals(2, (data["remaining"] as Number).toInt())
    }

    @Test
    fun `오늘 20 문제를 시작하면 목록은 시작한 것뿐이고 남은 복습일 질문은 내일로 미뤄진다`() {
        val cookie = bed.knownVisitor()
        (1..22).forEach { bed.dueToday(cookie, PLAIN_TOPIC, it) }
        (1..20).forEach { number ->
            val item = reviewItem(bed.todayData(cookie), PLAIN_TOPIC, "Q$number")
            assertEquals(200, bed.answerItem(item, cookie).status, "준비: Q$number 의 답")
        }
        val data = bed.todayData(cookie)
        assertEquals((1..20).map { "Q$it" }.toSet(), reviewItems(data).map { it["question"] }.toSet())
        assertTrue(reviewItems(data).all { it["state"] == "GRADE" }, "시작한 것이 아닌 항목이 있다: ${reviewItems(data).map { it["state"] }}")
        assertEquals(2, (data["remaining"] as Number).toInt())
    }

    @Test
    fun `오늘 끝낸 복습은 목록의 끝에 DONE 으로 남아 결과를 다시 볼 수 있고 상한의 수에 든다`() {
        val cookie = bed.knownVisitor()
        (1..21).forEach { bed.dueToday(cookie, PLAIN_TOPIC, it) }
        bed.seedAttempt(cookie, STAGED_TOPIC, 1, december(6), Grade.WRONG)      // 12-07 부터 복습일 — 목록의 맨 앞
        val attemptId = bed.finishReview(cookie, STAGED_TOPIC, "Q1", present = false)

        val data = bed.todayData(cookie)
        val done = reviewItems(data).last()
        assertEquals(STAGED_TOPIC to "Q1", done["topic"] to done["question"], "끝낸 것이 목록의 끝에 있지 않다: ${reviewItems(data).map { it["question"] }}")
        assertEquals("DONE", done["state"])
        assertEquals(attemptId.toString(), done["attempt_id"])
        assertEquals("WRONG", done["grade"])
        assertEquals(ReviewFixture.answerTextOf(STAGED_TOPIC, 1), done["answer_text"])
        assertEquals((1..3).map { RetrieveFixture.elementText(1, it) }, done["elements"])
        assertEquals(ReviewFixture.VARIANT_ANSWER_Q1_A, done["variant_answer"], "DONE 에는 보인 바꾼 질문의 답이 있다")
        assertEquals(20, reviewItems(data).size, "끝낸 1 + 시작하지 않은 19")
        assertEquals(2, (data["remaining"] as Number).toInt())
    }

    @Test
    fun `채점하지 않은 복습 시도는 질문의 일정 계산에서 빠져 위키의 상태가 그대로다`() {
        val cookie = bed.knownVisitor()
        bed.dueToday(cookie, PLAIN_TOPIC, 1)
        bed.dueToday(cookie, STAGED_TOPIC, 2)
        val before = listOf(bed.wikiStatus(cookie, PLAIN_TOPIC, 1), bed.wikiStatus(cookie, STAGED_TOPIC, 2))
        assertEquals(true, before[0]?.get("due"), "준비: 오늘 복습일이 아니다")
        val data = bed.todayData(cookie)
        assertEquals(200, bed.answerItem(reviewItem(data, PLAIN_TOPIC, "Q1"), cookie).status)
        assertEquals(200, bed.answerItem(reviewItem(data, STAGED_TOPIC, "Q2"), cookie).status)

        val after = listOf(bed.wikiStatus(cookie, PLAIN_TOPIC, 1), bed.wikiStatus(cookie, STAGED_TOPIC, 2))
        assertEquals(before, after, "채점하지 않은 복습 시도가 일정(단계 · 다음 복습일 · 채점 대기)을 바꿨다")
        @Suppress("UNCHECKED_CAST")
        val wikiReview = bed.data(bed.perform(MockMvcRequestBuilders.get("/api/quiz/review").cookie(cookie)))["items"] as List<Map<String, Any?>>
        assertEquals(setOf(PLAIN_TOPIC to 1, STAGED_TOPIC to 2), wikiReview.map { it["topic"] to (it["number"] as Number).toInt() }.toSet(),
            "채점하지 않은 복습 시도가 위키의 오늘 복습할 것에서 질문을 뺐다")
    }

    // ── 일곱 단계 · 옛 기록의 재계산(backend 1 · 고침 1 의 11) ─────

    @Test
    fun `옛 규칙의 익힘 기록은 7일 단계를 맞힌 날부터 21일 뒤에 오늘의 복습으로 나오고 기록은 그대로다`() {
        val cookie = bed.knownVisitor()
        // 11-01 → 11-02(3일) → 11-05(7일) → 11-12 맞힘: 옛 규칙의 익힘 · 새 규칙의 21일 단계(다음 12-03 — 지났다)
        bed.seedCorrectOn(cookie, PLAIN_TOPIC, 1, listOf(november(1), november(2), november(5), november(12)))
        // 11-17 에 7일 단계를 맞힘 → 다음 12-08(오늘)
        bed.seedCorrectOn(cookie, PLAIN_TOPIC, 2, listOf(november(6), november(7), november(10), november(17)))
        // 11-20 에 7일 단계를 맞힘 → 다음 12-11(아직)
        bed.seedCorrectOn(cookie, PLAIN_TOPIC, 3, listOf(november(9), november(10), november(13), november(20)))
        val storedBefore = bed.fake.attempts.values.toList()

        val data = bed.todayData(cookie)

        assertEquals(listOf("Q1", "Q2"), reviewItems(data).map { it["question"] })
        assertEquals("TWENTY_ONE_DAYS", reviewItem(data, PLAIN_TOPIC, "Q1")["stage"])
        assertEquals("2026-12-03", reviewItem(data, PLAIN_TOPIC, "Q1")["next_review_on"])
        assertEquals("2026-12-08", reviewItem(data, PLAIN_TOPIC, "Q2")["next_review_on"])
        assertEquals(storedBefore, bed.fake.attempts.values.toList(), "계산이 기록을 고쳤다")
        @Suppress("UNCHECKED_CAST")
        val wikiReview = bed.data(bed.perform(MockMvcRequestBuilders.get("/api/quiz/review").cookie(cookie)))["items"] as List<Map<String, Any?>>
        assertEquals(listOf(1 to "TWENTY_ONE_DAYS", 2 to "TWENTY_ONE_DAYS"), wikiReview.map { (it["number"] as Number).toInt() to it["stage"] },
            "위키의 오늘 복습할 것도 같은 계산이다")
        assertEquals("TWENTY_ONE_DAYS", bed.wikiStatus(cookie, PLAIN_TOPIC, 3)?.get("stage"))
        assertEquals("2026-12-11", bed.wikiStatus(cookie, PLAIN_TOPIC, 3)?.get("next_review_on"))
        assertEquals(false, bed.wikiStatus(cookie, PLAIN_TOPIC, 3)?.get("due"))
    }

    @Test
    fun `위키의 질문 목록은 60일 180일 단계와 익힘의 이름을 싣는다`() {
        val cookie = bed.knownVisitor()
        val toTwentyOne = listOf(november(1), november(2), november(5), november(12))           // 21일 단계 · 다음 12-03
        bed.seedCorrectOn(cookie, PLAIN_TOPIC, 1, toTwentyOne + december(3))                        // 60일 단계 · 다음 2027-02-01
        // 100일 전(08-30)부터 복습일마다 맞힘: 1 · 3 · 7 · 21 · 60일 단계를 지나 11-30 에 180일 단계
        val start = ReviewFixture.daysFrom(december(8), -100)
        bed.seedCorrectOn(cookie, PLAIN_TOPIC, 2, listOf(0L, 1, 4, 11, 32, 92).map { ReviewFixture.daysFrom(start, it) })
        assertEquals("SIXTY_DAYS", bed.wikiStatus(cookie, PLAIN_TOPIC, 1)?.get("stage"))
        assertEquals("2027-02-01", bed.wikiStatus(cookie, PLAIN_TOPIC, 1)?.get("next_review_on"))
        assertEquals("ONE_HUNDRED_EIGHTY_DAYS", bed.wikiStatus(cookie, PLAIN_TOPIC, 2)?.get("stage"))
    }

    @Test
    fun `elements 모드의 답 전 항목에는 요소가 없고 확정 대기 항목에는 요소만 있으며 정답 글은 끝낸 뒤에만 있다`() {
        val cookie = bed.knownVisitor()
        bed.dueToday(cookie, STAGED_TOPIC, 2)
        val item = reviewItem(bed.todayData(cookie), STAGED_TOPIC, "Q2")
        val attemptId = UUID.randomUUID()
        assertEquals(200, bed.answerItem(item, cookie, attemptId = attemptId).status)

        val response = bed.reviewToday(cookie)
        val waiting = reviewItem(bed.data(response), STAGED_TOPIC, "Q2")
        assertEquals("CONFIRM", waiting["state"])
        assertEquals(attemptId.toString(), waiting["attempt_id"])
        assertEquals((1..2).map { RetrieveFixture.elementText(2, it) }, waiting["elements"])
        assertFalse(waiting.containsKey("answer_text"), "elements 모드의 정답 글은 DONE 에서만: $waiting")
        assertFalse(waiting.containsKey("grade"))
        assertNoMarks(bed.text(response), listOf("ANSWER-R2-MARK"), "확정 대기")

        val confirmed = bed.reviewConfirm(attemptId, listOf(true, true), cookie)
        val done = reviewItem(bed.data(confirmed), STAGED_TOPIC, "Q2")
        assertEquals("DONE", done["state"])
        assertEquals("CORRECT", done["grade"])
        assertEquals(ReviewFixture.answerTextOf(STAGED_TOPIC, 2), done["answer_text"])
        assertFalse(done.containsKey("variant_answer"), "답이 없는 바꾼 질문에 variant_answer 를 실었다: $done")
    }

    @Test
    fun `self 모드의 채점이 끝나면 DONE 이고 끝낸 날의 일정으로 단계가 오른다`() {
        val cookie = bed.knownVisitor()
        bed.dueToday(cookie, PLAIN_TOPIC, 4)
        val item = reviewItem(bed.todayData(cookie), PLAIN_TOPIC, "Q4")
        val attemptId = UUID.randomUUID()
        assertEquals(200, bed.answerItem(item, cookie, attemptId = attemptId).status)
        val graded = bed.reviewGrade(attemptId, "CORRECT", cookie)
        val done = reviewItem(bed.data(graded), PLAIN_TOPIC, "Q4")
        assertEquals("DONE", done["state"])
        assertEquals("CORRECT", done["grade"])
        assertEquals(ReviewFixture.answerTextOf(PLAIN_TOPIC, 4), done["answer_text"])
        assertEquals("THREE_DAYS", bed.wikiStatus(cookie, PLAIN_TOPIC, 4)?.get("stage"))
        assertEquals("2026-12-11", bed.wikiStatus(cookie, PLAIN_TOPIC, 4)?.get("next_review_on"))
    }
}
