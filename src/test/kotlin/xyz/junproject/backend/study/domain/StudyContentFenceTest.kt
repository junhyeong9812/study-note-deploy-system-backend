package xyz.junproject.backend.study.domain

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import xyz.junproject.backend.study.domain.StudyContentReaderTest.Companion.QUESTIONS
import xyz.junproject.backend.study.domain.StudyContentReaderTest.Companion.SUMMARY
import xyz.junproject.backend.study.domain.StudyContentReaderTest.Companion.VALID_STUDY

/**
 * `4-study.md` 에는 코드 울타리를 쓰지 않는다 — 명세 "고침 2 의 덧붙임"(어느 자리든 거절).
 * 울타리 줄은 그 자리의 꼴이 아닌 줄(`UNEXPECTED_LINE`)이다. 울타리를 건너뛰면 안의 글을 숨긴 채 받게 되고,
 * 울타리를 보지 못하면 안의 `## 가짜` 가 모르는 큰 절(`UNKNOWN_PART`)로 나온다 — 둘 다 아니어야 한다.
 */
class StudyContentFenceTest {

    private fun assertFenceRejected(target: String, fenced: String) {
        assertEquals(1, VALID_STUDY.split(target).size - 1, "준비: 바른 글에서 '$target' 이 꼭 하나가 아니다")
        val study = VALID_STUDY.replace(target, target + fenced)
        val reading = StudyContentReader.read(study, QUESTIONS, SUMMARY)
        assertTrue(reading is StudyContentReading.Malformed, "울타리가 있는 학습 글을 받아들였다: $reading")
        val malformed = reading as StudyContentReading.Malformed
        assertNotEquals(StudyContentProblem.UNKNOWN_PART, malformed.problem, "울타리 안의 `## 가짜` 를 큰 절로 읽었다: ${malformed.reason}")
        assertEquals(StudyContentProblem.UNEXPECTED_LINE, malformed.problem, "울타리 줄이 꼴이 아닌 줄로 거절되지 않았다: ${malformed.reason}")
    }

    @Test
    fun `통합의 끝에 있는 울타리는 거절한다`() =
        assertFenceRejected("- 퀴즈: Q3, Q4\n", "```\n## 가짜\n- 연결 쓰기: 숨긴 글.\n```\n")

    @Test
    fun `힌트 블록 안의 울타리는 거절한다`() =
        assertFenceRejected("3. 힌트 Q1-3\n", "```\n## 가짜\n4. 숨긴 힌트\n```\n")

    @Test
    fun `절의 샵 셋 항목 안의 울타리는 거절한다`() =
        assertFenceRejected("- 퀴즈: Q1, Q2\n", "```\n## 가짜\n- 읽기 전 질문: 숨긴 물음.\n```\n")

    @Test
    fun `언어 태그가 있는 울타리도 거절한다`() =
        assertFenceRejected("- 바꾼 Q1-1\n", "```kotlin\n## 가짜\nval answer = 42\n```\n")

    @Test
    fun `물결 울타리도 거절한다`() =
        assertFenceRejected("- 요소 Q1-2.\n", "~~~\n## 가짜\n- 숨긴 요소.\n~~~\n")
}
