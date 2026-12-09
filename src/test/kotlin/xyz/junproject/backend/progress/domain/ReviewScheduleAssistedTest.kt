package xyz.junproject.backend.progress.domain

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.time.Instant

/**
 * 도움을 받은 맞음(명세 "조각 3b 의 계약 — 고침 1"의 16) — [ReviewedAttempt.assisted] 가 참인 시도의 맞음은 1일 단계로 돌린다(단계를 올리지 않는다).
 * 학습 흐름에서 힌트를 씀 · 포기 · 정답을 본 뒤의 둘째 시도가 assisted 다. 위키의 시도(assisted 거짓)는 지금 그대로.
 */
class ReviewScheduleAssistedTest {
    /** 한국 날짜 2026-12-[day] 의 낮 — 31 을 넘으면 그 뒤의 날(예: 33 = 2027-01-02) */
    private fun on(day: Int): Instant = Instant.parse("2026-12-01T03:00:00Z").plus(java.time.Duration.ofDays(day - 1L))

    private val toThreeDays = listOf(ReviewedAttempt(on(1), Grade.CORRECT), ReviewedAttempt(on(2), Grade.CORRECT))

    @Test
    fun `3일 단계의 복습일에 도움을 받은 맞음은 1일 단계로 돌아가고 다음 날 다시 나온다`() {
        assertEquals(ReviewStage.THREE_DAYS, ReviewSchedule.progressOf(toThreeDays).stage, "준비")
        val progress = ReviewSchedule.progressOf(toThreeDays + ReviewedAttempt(on(5), Grade.CORRECT, assisted = true))
        assertEquals(ReviewStage.ONE_DAY, progress.stage)
        assertEquals(ReviewSchedule.dateOf(on(6)), progress.nextReviewOn)
    }

    @Test
    fun `21일 단계의 복습일에 도움을 받은 맞음도 1일 단계로 돌아간다`() {
        val toTwentyOne = listOf(1, 2, 5, 12).map { ReviewedAttempt(on(it), Grade.CORRECT) }
        assertEquals(ReviewStage.TWENTY_ONE_DAYS, ReviewSchedule.progressOf(toTwentyOne).stage, "준비")
        assertEquals(ReviewStage.ONE_DAY, ReviewSchedule.progressOf(toTwentyOne + ReviewedAttempt(on(33), Grade.CORRECT, assisted = true)).stage)
    }

    @Test
    fun `도움 없는 맞음은 지금처럼 단계가 오른다`() {
        assertEquals(ReviewStage.SEVEN_DAYS, ReviewSchedule.progressOf(toThreeDays + ReviewedAttempt(on(5), Grade.CORRECT)).stage)
    }

    @Test
    fun `복습일 전이나 익힘에서도 도움을 받은 맞음은 1일 단계다`() {
        assertEquals(ReviewStage.ONE_DAY, ReviewSchedule.progressOf(toThreeDays + ReviewedAttempt(on(3), Grade.CORRECT, assisted = true)).stage,
            "복습일 전의 도움 받은 맞음이 단계를 그대로 두었다")
        // 1 · 3 · 7 · 21 · 60 · 180일 단계를 모두 지나 익힘(조각 4 의 계약 — 180일 단계의 맞음이 익힘)
        val mastered = listOf(1, 2, 5, 12, 33, 93, 273).map { ReviewedAttempt(on(it), Grade.CORRECT) }
        assertEquals(ReviewStage.MASTERED, ReviewSchedule.progressOf(mastered).stage, "준비")
        assertEquals(ReviewStage.ONE_DAY, ReviewSchedule.progressOf(mastered + ReviewedAttempt(on(280), Grade.CORRECT, assisted = true)).stage)
    }
}
