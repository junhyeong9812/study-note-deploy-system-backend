package xyz.junproject.backend.study.api

import jakarta.servlet.http.Cookie
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import xyz.junproject.backend.progress.domain.Grade
import xyz.junproject.backend.study.ReviewFixture
import xyz.junproject.backend.study.ReviewFixture.PLAIN_TOPIC
import xyz.junproject.backend.study.ReviewFixture.STAGED_TOPIC
import xyz.junproject.backend.study.ReviewFixture.december
import xyz.junproject.backend.study.StudyTestBed
import xyz.junproject.backend.study.answerItem
import xyz.junproject.backend.study.dueToday
import xyz.junproject.backend.study.installReview
import xyz.junproject.backend.study.reviewGrade
import xyz.junproject.backend.study.reviewItem
import xyz.junproject.backend.study.seedAttempt
import xyz.junproject.backend.study.todayData
import java.util.UUID

/**
 * 모드의 조건과 위키 채점의 가드 — 명세 "조각 4 의 계약 — 고침 2"의 5 · 6.
 * - 5: elements = 학습 콘텐츠에 그 질문이 있고 정답 요소가 하나 이상 · 아니면 self(variant null · Claude 없음 · `study_attempt` 없음).
 * - 6: `POST /api/quiz/grades` 는 `study_attempt`(round 와 상관없이) 또는 `review_attempt` 가 있는 시도를 409 `study_attempt` 로 거절한다.
 */
class ReviewModeTest {
    private val bed = StudyTestBed().also { it.installReview() }

    @AfterEach
    fun close() = bed.close()

    private fun itemOf(cookie: Cookie, topic: String, question: String) = reviewItem(bed.todayData(cookie), topic, question)

    private fun wikiGrade(attemptId: UUID, cookie: Cookie) =
        bed.post("/api/quiz/grades", linkedMapOf("attempt_id" to attemptId.toString(), "grade" to "CORRECT"), cookie)

    // ── 5: 모드의 조건 ────────────────────────────────────

    @Test
    fun `정답 요소를 읽을 수 없는 학습 콘텐츠의 질문은 self 모드이고 variant 없이 study_attempt 를 쓰지 않는다`() {
        // Q1 의 요소가 0 줄인 학습 콘텐츠 — 그 질문에 쓸 요소가 없다
        bed.commit("e0".repeat(20), mapOf("$STAGED_TOPIC/4-study.md" to ReviewFixture.stagedStudy(q1Elements = 0)))
        val cookie = bed.knownVisitor()
        bed.dueToday(cookie, STAGED_TOPIC, 1)

        val item = itemOf(cookie, STAGED_TOPIC, "Q1")
        assertEquals("self", item["mode"], "요소가 없는데 elements 모드다: $item")
        assertTrue(item.containsKey("variant") && item["variant"] == null, "self 의 variant 는 null: $item")
        assertEquals(ReviewFixture.questionTextOf(STAGED_TOPIC, 1), item["text"])

        val attemptId = UUID.randomUUID()
        val answered = reviewItem(bed.data(bed.answerItem(item, cookie, attemptId = attemptId)), STAGED_TOPIC, "Q1")
        assertEquals("GRADE", answered["state"])
        assertFalse(answered.containsKey("elements"))
        assertFalse(attemptId in bed.fake.studyAttempts, "self 모드의 복습 시도가 study_attempt 를 썼다")

        val done = reviewItem(bed.data(bed.reviewGrade(attemptId, "CORRECT", cookie)), STAGED_TOPIC, "Q1")
        assertEquals("DONE", done["state"])
        assertEquals(0, bed.grader.calls.get(), "self 모드에서 Claude 를 불렀다")
    }

    @Test
    fun `정답 요소가 있는 학습 콘텐츠의 질문은 elements 모드이고 study_attempt 를 쓴다`() {
        val cookie = bed.knownVisitor()
        bed.dueToday(cookie, STAGED_TOPIC, 1)
        val item = itemOf(cookie, STAGED_TOPIC, "Q1")
        assertEquals("elements", item["mode"])
        val attemptId = UUID.randomUUID()
        assertEquals(200, bed.answerItem(item, cookie, attemptId = attemptId).status)
        assertEquals("review", bed.fake.studyAttempts[attemptId]?.round)
    }

    // ── 6: 위키 채점의 가드 ────────────────────────────────

    @Test
    fun `위키 채점은 elements 복습 시도를 409 study_attempt 로 거절해 확정을 건너뛰지 못한다`() {
        val cookie = bed.knownVisitor()
        bed.dueToday(cookie, STAGED_TOPIC, 1)
        val attemptId = UUID.randomUUID()
        assertEquals(200, bed.answerItem(itemOf(cookie, STAGED_TOPIC, "Q1"), cookie, attemptId = attemptId).status)
        val graded = wikiGrade(attemptId, cookie)
        assertEquals(409, graded.status, bed.text(graded))
        assertEquals("study_attempt", bed.errorCode(graded))
        assertNull(bed.fake.attempts.getValue(attemptId).grade)
        assertEquals("CONFIRM", itemOf(cookie, STAGED_TOPIC, "Q1")["state"])
    }

    @Test
    fun `위키 채점은 self 복습 시도도 409 study_attempt 로 거절하고 복습의 채점은 받는다`() {
        val cookie = bed.knownVisitor()
        bed.dueToday(cookie, PLAIN_TOPIC, 1)
        val attemptId = UUID.randomUUID()
        assertEquals(200, bed.answerItem(itemOf(cookie, PLAIN_TOPIC, "Q1"), cookie, attemptId = attemptId).status)
        val graded = wikiGrade(attemptId, cookie)
        assertEquals(409, graded.status, bed.text(graded))
        assertEquals("study_attempt", bed.errorCode(graded))
        assertNull(bed.fake.attempts.getValue(attemptId).grade)
        assertEquals(200, bed.reviewGrade(attemptId, "WRONG", cookie).status)
    }

    @Test
    fun `위키 채점은 위키에서 낸 시도를 지금처럼 받는다`() {
        val cookie = bed.knownVisitor()
        val wikiId = bed.seedAttempt(cookie, PLAIN_TOPIC, 1, december(8), null)
        val graded = wikiGrade(wikiId, cookie)
        assertEquals(200, graded.status, bed.text(graded))
        assertEquals(Grade.CORRECT, bed.fake.attempts.getValue(wikiId).grade)
    }
}
