package xyz.junproject.backend.study.api

import jakarta.servlet.http.Cookie
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import xyz.junproject.backend.progress.domain.Grade
import xyz.junproject.backend.study.NewQuestionFixture
import xyz.junproject.backend.study.NewQuestionFixture.MIXED_TOPIC
import xyz.junproject.backend.study.ReviewFixture
import xyz.junproject.backend.study.ReviewFixture.PLAIN_TOPIC
import xyz.junproject.backend.study.ReviewFixture.december
import xyz.junproject.backend.study.StudyFixture
import xyz.junproject.backend.study.StudyTestBed
import xyz.junproject.backend.study.answerItem
import xyz.junproject.backend.study.hasReviewItem
import xyz.junproject.backend.study.reviewGiveUp
import xyz.junproject.backend.study.reviewGrade
import xyz.junproject.backend.study.reviewItem
import xyz.junproject.backend.study.reviewItems
import xyz.junproject.backend.study.reviewToday
import xyz.junproject.backend.study.seedAttempt
import xyz.junproject.backend.study.todayData
import java.util.UUID

/**
 * 새 질문과 복습의 상한 · 관문 · 장애 — 명세 "조각 5 의 계약 — 새 질문 N 을 받는다" 4 · 5 와 "고침 1"의 1 · 7 · 8(구현 리뷰 1 의 판정).
 * - 글 저장소의 읽기 장애(한 주제의 `4-study.md` · `2-summary.md`)는 기존 질문의 복습 · 관문을 깨지 않는다 — 그 주제의 새 질문만 그동안 "없는 질문"
 *   (채점 전의 대기는 give_up_only)이고, 장애가 풀리면 다시 나온다(장애 때의 결과를 기억하지 않는다).
 * - `/api/review/grades` 는 새 질문의 복습 시도를 요소 모드의 기존 질문처럼 거절한다 · 하루 상한 20 과 새 절의 잠금은 새 질문도 센다.
 * 시험대의 오늘 = 2026-12-08(한국) · 새 질문의 기록은 저장의 꼴(`question_number = -k`)로 심는다.
 */
class ReviewNewQuestionGateTest {
    private val bed = StudyTestBed().also { it.install(NewQuestionFixture.allFiles() + ReviewFixture.files()) }

    @AfterEach
    fun close() = bed.close()

    private fun seedNew(cookie: Cookie, k: Int, at: java.time.Instant, grade: Grade?) =
        bed.seedAttempt(cookie, MIXED_TOPIC, -k, at, grade, questionHash = NewQuestionFixture.newHashOf("N$k"))

    private fun topicData(cookie: Cookie) = bed.data(bed.topic(StudyFixture.TOPIC, cookie))

    @Suppress("UNCHECKED_CAST")
    private fun pendingOf(data: Map<String, Any?>): Any? = (data["review_gate"] as Map<String, Any?>)["pending"]

    /** 지금 판을 같은 글의 새 판으로 옮긴다 — 판으로 기억한 쪼갬을 비켜 그 판의 첫 읽기를 만든다 */
    private fun freshHead(sha: String) = bed.commit(sha, mapOf("$MIXED_TOPIC/4-study.md" to NewQuestionFixture.mixedStudy()))

    // ── A. 글 저장소의 읽기 장애 ───────────────────────────

    @Test
    fun `한 주제의 학습 콘텐츠를 읽다 장애가 나도 기존 질문의 복습과 관문은 그대로이고 새 질문만 빠졌다가 장애가 풀리면 돌아온다`() {
        listOf("4-study.md" to "a1".repeat(20), "2-summary.md" to "a2".repeat(20)).forEach { (file, sha) ->
            freshHead(sha)
            val cookie = bed.knownVisitor()
            bed.seedAttempt(cookie, PLAIN_TOPIC, 1, december(7), Grade.CORRECT)       // 다른 주제 — 오늘 복습일
            bed.seedAttempt(cookie, MIXED_TOPIC, 2, december(8), Grade.CORRECT)       // 장애 주제의 기존 질문 — 복습일 아님
            seedNew(cookie, 1, december(7), Grade.CORRECT)                            // 장애 주제의 새 질문 — 오늘 복습일
            bed.notes.failingAt += bed.notes.head to "$MIXED_TOPIC/$file"

            val faulty = bed.reviewToday(cookie)
            assertEquals(200, faulty.status, "($file 장애) 오늘의 복습이 실패했다: ${bed.text(faulty)}")
            val during = bed.data(faulty)
            assertEquals(listOf(PLAIN_TOPIC to "Q1"), reviewItems(during).map { it["topic"] to it["question"] }, "($file 장애) 오늘 목록")
            assertEquals(1, (during["missing_questions"] as Number).toInt(), "($file 장애) 그동안의 새 질문은 없는 질문으로 센다")
            val gate = topicData(cookie)
            assertTrue("REVIEW_LOCKED" in bed.states(gate), "($file 장애) 기존 질문의 복습일인데 새 절이 잠기지 않았다: ${bed.states(gate)}")
            assertEquals(1, (pendingOf(gate) as Number).toInt(), "($file 장애) 관문의 수")

            bed.notes.failingAt.clear()
            val after = bed.todayData(cookie)
            assertTrue(hasReviewItem(after, MIXED_TOPIC, "N1"), "($file) 장애가 풀렸는데 새 질문이 돌아오지 않았다(장애 때의 결과를 기억했다)")
            assertEquals(reviewItem(during, PLAIN_TOPIC, "Q1"), reviewItem(after, PLAIN_TOPIC, "Q1"), "($file) 장애가 기존 질문의 항목을 바꿨다")
            assertEquals(0, (after["missing_questions"] as Number).toInt())
        }
    }

    @Test
    fun `학습 콘텐츠를 읽는 장애 동안 채점 전의 새 질문 복습 시도는 give_up_only 이고 포기로 끝난다`() {
        val cookie = bed.knownVisitor()
        seedNew(cookie, 1, december(7), Grade.CORRECT)
        val attemptId = UUID.randomUUID()
        assertEquals(200, bed.answerItem(reviewItem(bed.todayData(cookie), MIXED_TOPIC, "N1"), cookie, attemptId = attemptId).status, "준비: N1 의 복습 답")
        freshHead("a3".repeat(20))
        bed.notes.failingAt += bed.notes.head to "$MIXED_TOPIC/4-study.md"

        val response = bed.reviewToday(cookie)
        assertEquals(200, response.status, bed.text(response))
        val pending = reviewItem(bed.data(response), MIXED_TOPIC, "N1")
        assertEquals(true, pending["give_up_only"], "장애 동안의 대기 시도에 give_up_only 가 없다: $pending")
        assertEquals(attemptId.toString(), pending["attempt_id"])
        listOf("elements", "answer_text").forEach { assertFalse(pending.containsKey(it), "give_up_only 항목에 $it 가 실렸다") }
        val gaveUp = bed.reviewGiveUp(pending, cookie)
        assertEquals(200, gaveUp.status, bed.text(gaveUp))
        assertEquals(Grade.WRONG, bed.fake.attempts.getValue(attemptId).grade)
    }

    // ── C. 스스로 채점의 거절 ─────────────────────────────

    @Test
    fun `review grades 는 새 질문의 복습 시도를 요소 모드의 기존 질문 시도와 같이 거절한다`() {
        val cookie = bed.knownVisitor()
        seedNew(cookie, 1, december(7), Grade.CORRECT)
        bed.seedAttempt(cookie, MIXED_TOPIC, 1, december(7), Grade.CORRECT)
        val today = bed.todayData(cookie)
        assertEquals("elements", reviewItem(today, MIXED_TOPIC, "Q1")["mode"], "준비: 견줄 기존 질문은 요소 모드")
        val newAttempt = UUID.randomUUID()
        val oldAttempt = UUID.randomUUID()
        assertEquals(200, bed.answerItem(reviewItem(today, MIXED_TOPIC, "N1"), cookie, attemptId = newAttempt).status)
        assertEquals(200, bed.answerItem(reviewItem(today, MIXED_TOPIC, "Q1"), cookie, attemptId = oldAttempt).status)
        val old = bed.reviewGrade(oldAttempt, "CORRECT", cookie)
        val new = bed.reviewGrade(newAttempt, "CORRECT", cookie)
        assertEquals(409, old.status, "준비: 요소 모드의 기존 질문 · ${bed.text(old)}")
        assertEquals(old.status, new.status, bed.text(new))
        assertEquals(bed.text(old), bed.text(new), "새 질문의 거절이 기존 질문과 다르다")
        assertNull(bed.fake.attempts.getValue(newAttempt).grade, "거절된 스스로 채점이 새 질문의 시도에 채점을 남겼다")
    }

    // ── D · E. 하루 상한 · 새 절의 잠금 ────────────────────

    @Test
    fun `하루 상한 20 은 새 질문의 시작한 칸도 센다`() {
        val cookie = bed.knownVisitor()
        seedNew(cookie, 1, december(7), Grade.CORRECT)
        assertEquals(200, bed.answerItem(reviewItem(bed.todayData(cookie), MIXED_TOPIC, "N1"), cookie).status, "준비: N1 을 시작")
        (1..20).forEach { bed.seedAttempt(cookie, PLAIN_TOPIC, it, december(7), Grade.CORRECT) }
        val data = bed.todayData(cookie)
        val items = reviewItems(data)
        assertEquals(ReviewFixture.CAP, items.size, "목록이 상한 20 이 아니다: ${items.map { it["question"] }}")
        assertEquals("CONFIRM", reviewItem(data, MIXED_TOPIC, "N1")["state"])
        assertEquals(19, items.count { it["topic"] == PLAIN_TOPIC }, "새 질문의 칸이 상한에 들지 않았다")
        assertEquals(1, (data["remaining"] as Number).toInt())
    }

    @Test
    fun `새 질문만 복습일이어도 새 절이 잠긴다`() {
        val cookie = bed.knownVisitor()
        seedNew(cookie, 1, december(7), Grade.CORRECT)
        val data = topicData(cookie)
        assertEquals(1, (pendingOf(data) as Number).toInt())
        assertTrue("REVIEW_LOCKED" in bed.states(data), "새 질문의 복습일인데 새 절이 잠기지 않았다: ${bed.states(data)}")
        val predicted = bed.predict(StudyFixture.ALPHA.order, cookie)
        assertEquals(409, predicted.status, bed.text(predicted))
        assertEquals("review_pending", bed.errorCode(predicted))
    }
}
