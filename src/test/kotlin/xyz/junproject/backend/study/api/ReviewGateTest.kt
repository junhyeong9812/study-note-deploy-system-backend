package xyz.junproject.backend.study.api

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import xyz.junproject.backend.progress.domain.Grade
import xyz.junproject.backend.study.ReviewFixture.PLAIN_TOPIC
import xyz.junproject.backend.study.ReviewFixture.december
import xyz.junproject.backend.study.StudyFixture
import xyz.junproject.backend.study.StudyFixture.ALPHA
import xyz.junproject.backend.study.StudyFixture.BRAVO
import xyz.junproject.backend.study.StudyFixture.TOPIC
import xyz.junproject.backend.study.StudyTestBed
import xyz.junproject.backend.study.answerItem
import xyz.junproject.backend.study.dueToday
import xyz.junproject.backend.study.finishReview
import xyz.junproject.backend.study.installReview
import xyz.junproject.backend.study.reviewItem
import xyz.junproject.backend.study.reviewItems
import xyz.junproject.backend.study.seedAttempt
import xyz.junproject.backend.study.todayData
import java.time.Duration
import java.util.UUID

/**
 * 새 절 전에 오늘 복습부터 — 명세 "조각 4 의 계약" backend 4 와 "고침 1"의 4 · 10(잠금 범위 = 모든 주제의 오늘 복습).
 * - `GET /api/study/topic` 의 `review_gate: {pending: N}` — N = 오늘 목록 가운데 DONE 이 아닌 항목 수(상한 20 안).
 * - N > 0 이면 아직 예측하지 않은 절(PREDICT)은 `REVIEW_LOCKED`(`id` 만 — 읽기 전 질문 · 제목이 없다) · 예측은 409 `review_pending`.
 * - 같은 `prediction_id` 의 재전송은 잠금보다 먼저 받는다 · 이미 예측을 낸 절은 닫지 않는다(대조할 수 있다).
 * - 오늘 복습을 끝내거나 상한을 채우면 풀린다 · 계산이 실패하면 잠그지 않는다(`{pending: null, unavailable: true}`).
 * 잠그는 복습은 다른 주제(콘텐츠가 없는 [PLAIN_TOPIC])의 것이다 — 잠금은 모든 주제의 오늘 복습을 본다.
 */
class ReviewGateTest {
    private val bed = StudyTestBed().also { it.installReview() }

    @AfterEach
    fun close() = bed.close()

    @Suppress("UNCHECKED_CAST")
    private fun gateOf(data: Map<String, Any?>): Map<String, Any?> = data["review_gate"] as? Map<String, Any?> ?: error("review_gate 가 없다: ${data.keys}")

    @Test
    fun `오늘 복습이 남으면 예측하지 않은 새 절은 REVIEW_LOCKED 이고 id 만 싣는다`() {
        val cookie = bed.knownVisitor()
        bed.dueToday(cookie, PLAIN_TOPIC, 1)
        bed.dueToday(cookie, PLAIN_TOPIC, 2)
        val response = bed.topic(TOPIC, cookie)
        val data = bed.data(response)

        assertEquals(mapOf("pending" to 2), gateOf(data))
        val locked = bed.sectionAt(data, ALPHA.order)
        assertEquals("REVIEW_LOCKED", locked["state"])
        assertEquals(setOf("order", "kind", "state", "id"), locked.keys, "REVIEW_LOCKED 는 id 만 싣는다: $locked")
        assertEquals(bed.sectionIdAt(ALPHA.order), locked["id"])
        assertEquals(listOf("OPEN", "OPEN"), listOf(0, 1).map { bed.sectionAt(data, it)["state"] }, "앞의 읽기만 절은 그대로 열린다")
        assertTrue((3..7).all { bed.sectionAt(data, it)["state"] == "LOCKED" }, "뒤의 절이 LOCKED 가 아니다: ${bed.states(data)}")
        bed.assertClosedHidden(bed.text(response), closedOrders = listOf(ALPHA.order), lockedOrders = emptyList(), what = "REVIEW_LOCKED")
        assertFalse(bed.text(response).contains(ALPHA.preMark), "REVIEW_LOCKED 에 읽기 전 질문이 실렸다")
    }

    @Test
    fun `오늘 복습이 남으면 예측은 409 review_pending 이고 저장되지 않는다`() {
        val cookie = bed.knownVisitor()
        bed.dueToday(cookie, PLAIN_TOPIC, 1)
        val response = bed.predict(ALPHA.order, cookie)
        assertEquals(409, response.status, bed.text(response))
        assertEquals("review_pending", bed.errorCode(response))
        assertTrue(bed.records.studyRecordsOf(bed.fake.visitorsByHash.values.single().id, TOPIC).predictions.isEmpty(), "잠긴 절의 예측이 저장됐다")
        assertEquals("REVIEW_LOCKED", bed.sectionAt(bed.data(bed.topic(TOPIC, cookie)), ALPHA.order)["state"])
    }

    @Test
    fun `쿠키가 없거나 오늘 복습이 없으면 pending 은 0 이고 잠그지 않는다`() {
        val anonymous = bed.data(bed.topic(TOPIC))
        assertEquals(mapOf("pending" to 0), gateOf(anonymous))
        assertEquals("PREDICT", bed.sectionAt(anonymous, ALPHA.order)["state"])
        val cookie = bed.knownVisitor()
        bed.seedAttempt(cookie, PLAIN_TOPIC, 1, december(8), Grade.CORRECT)      // 다음 복습은 내일
        assertEquals(mapOf("pending" to 0), gateOf(bed.data(bed.topic(TOPIC, cookie))))
        assertEquals(200, bed.predict(ALPHA.order, cookie).status)
    }

    @Test
    fun `같은 prediction_id 의 재전송은 잠금보다 먼저 처음 결과를 받는다`() {
        StudyTestBed(start = december(7)).use { dayBefore ->
            dayBefore.installReview()
            val cookie = dayBefore.knownVisitor()
            dayBefore.seedAttempt(cookie, PLAIN_TOPIC, 1, december(7), Grade.WRONG)   // 내일(12-08)이 복습일
            val predictionId = UUID.randomUUID()
            assertEquals(200, dayBefore.predict(ALPHA.order, cookie, predictionId = predictionId).status, "준비: 복습일 전의 예측")

            dayBefore.clock.advance(Duration.ofDays(1))
            assertEquals(1, (dayBefore.data(dayBefore.topic(TOPIC, cookie))["review_gate"] as Map<*, *>)["pending"], "준비: 오늘 복습이 없다")
            val again = dayBefore.predict(ALPHA.order, cookie, predictionId = predictionId)
            assertEquals(200, again.status, "같은 번호의 재전송이 잠겼다: ${dayBefore.text(again)}")
            assertEquals("CONTRAST", dayBefore.sectionAt(dayBefore.data(again), ALPHA.order)["state"])
        }
    }

    @Test
    fun `이미 예측을 낸 절은 오늘 복습이 남아도 닫히지 않고 대조할 수 있으며 다음 새 절이 잠긴다`() {
        StudyTestBed(start = december(7)).use { dayBefore ->
            dayBefore.installReview()
            val cookie = dayBefore.knownVisitor()
            dayBefore.seedAttempt(cookie, PLAIN_TOPIC, 1, december(7), Grade.WRONG)
            assertEquals(200, dayBefore.predict(ALPHA.order, cookie).status, "준비: 복습일 전의 예측")

            dayBefore.clock.advance(Duration.ofDays(1))
            val open = dayBefore.data(dayBefore.topic(TOPIC, cookie))
            val alpha = dayBefore.sectionAt(open, ALPHA.order)
            assertEquals("CONTRAST", alpha["state"], "예측한 절이 오늘 복습 때문에 닫혔다")
            assertTrue((alpha["markdown"] as String).contains(ALPHA.bodyMark))
            val contrasted = dayBefore.contrast(alpha["id"] as String, cookie, verdict = "SAME", explanation = null)
            assertEquals(200, contrasted.status, dayBefore.text(contrasted))
            assertEquals("REVIEW_LOCKED", dayBefore.sectionAt(dayBefore.data(contrasted), BRAVO.order)["state"], "다음 새 절이 잠기지 않았다")
        }
    }

    @Test
    fun `오늘 복습을 끝내면 잠금이 풀리고 예측할 수 있다`() {
        val cookie = bed.knownVisitor()
        bed.dueToday(cookie, PLAIN_TOPIC, 1)
        val attemptId = UUID.randomUUID()
        assertEquals(200, bed.answerItem(reviewItem(bed.todayData(cookie), PLAIN_TOPIC, "Q1"), cookie, attemptId = attemptId).status)
        assertEquals(mapOf("pending" to 1), gateOf(bed.data(bed.topic(TOPIC, cookie))), "채점 전의 복습은 아직 남은 것이다")
        assertEquals(409, bed.predict(ALPHA.order, cookie).status)

        bed.post("/api/review/grades", mapOf("attempt_id" to attemptId.toString(), "grade" to "WRONG"), cookie)
        val data = bed.data(bed.topic(TOPIC, cookie))
        assertEquals(mapOf("pending" to 0), gateOf(data), "끝낸 복습(DONE)은 남은 것이 아니다 — 틀려도")
        assertEquals("PREDICT", bed.sectionAt(data, ALPHA.order)["state"])
        assertEquals(200, bed.predict(ALPHA.order, cookie).status)
    }

    @Test
    fun `하루 상한을 채우면 복습일 질문이 남아도 잠금이 풀린다`() {
        val cookie = bed.knownVisitor()
        (1..21).forEach { bed.dueToday(cookie, PLAIN_TOPIC, it) }
        assertEquals(mapOf("pending" to 20), gateOf(bed.data(bed.topic(TOPIC, cookie))), "pending 은 상한 안의 목록에서 센다")
        (1..19).forEach { bed.finishReview(cookie, PLAIN_TOPIC, "Q$it") }
        assertEquals(mapOf("pending" to 1), gateOf(bed.data(bed.topic(TOPIC, cookie))))
        assertEquals(409, bed.predict(ALPHA.order, cookie).status)
        bed.finishReview(cookie, PLAIN_TOPIC, "Q20")

        val today = bed.todayData(cookie)
        assertTrue(reviewItems(today).all { it["state"] == "DONE" }, "준비: 끝내지 않은 항목")
        assertEquals(1, (today["remaining"] as Number).toInt(), "준비: 상한 밖의 질문이 없다")
        val data = bed.data(bed.topic(TOPIC, cookie))
        assertEquals(mapOf("pending" to 0), gateOf(data))
        assertEquals("PREDICT", bed.sectionAt(data, ALPHA.order)["state"])
        assertEquals(200, bed.predict(ALPHA.order, cookie).status, "상한을 채웠는데 잠겨 있다")
    }

    @Test
    fun `복습의 계산이 실패하면 잠그지 않고 review_gate 는 unavailable 이다`() {
        val cookie = bed.knownVisitor()
        bed.dueToday(cookie, PLAIN_TOPIC, 1)
        bed.notes.failingPaths += "$PLAIN_TOPIC/1-question.md"
        val response = bed.topic(TOPIC, cookie)
        val data = bed.data(response)
        assertEquals(mapOf("pending" to null, "unavailable" to true), gateOf(data))
        assertEquals("PREDICT", bed.sectionAt(data, ALPHA.order)["state"], "계산이 실패했는데 잠갔다")
        val predicted = bed.predict(ALPHA.order, cookie)
        assertEquals(200, predicted.status, "계산이 실패했는데 예측을 막았다: ${bed.text(predicted)}")
    }

    @Test
    fun `학습 콘텐츠가 없는 주제의 상태는 지금 그대로다`() {
        val cookie = bed.knownVisitor()
        bed.dueToday(cookie, PLAIN_TOPIC, 1)
        val data = bed.data(bed.topic(StudyFixture.PLAIN_TOPIC, cookie))
        assertEquals(false, data["available"])
        assertEquals(emptyList<Any?>(), data["sections"])
    }
}
