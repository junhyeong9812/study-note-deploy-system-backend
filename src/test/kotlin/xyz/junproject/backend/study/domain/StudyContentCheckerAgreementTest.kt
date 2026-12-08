package xyz.junproject.backend.study.domain

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/**
 * 검사기와 backend 의 읽기가 같은 글을 같게 판정한다 — 명세 S2 불변식 "검사기와 backend 의 읽기가 같은 글을 같게 판정한다" 와 "고침 2".
 * 리뷰의 사례 묶음(실제 시범 주제를 한 곳씩 바꾼 글 — `src/test/resources/study/cases/<사례>/{1-question,2-summary,4-study}.md`)
 * 가운데 검사기와 backend 가 갈렸던 아홉과 기준 글 · H1 경로 사례의 기대를 고침 2 대로 적는다.
 * 기대가 "받음"이면 구조로 읽히고, 갈래가 있으면 그 갈래로 거절된다(새 갈래는 이름으로 견준다).
 */
class StudyContentCheckerAgreementTest {

    private fun file(case: String, name: String): String {
        val resource = javaClass.getResource("/study/cases/$case/$name") ?: fail("사례 파일이 없다: $case/$name")
        return resource.readText(Charsets.UTF_8)
    }

    private fun readCase(case: String): StudyContentReading =
        StudyContentReader.read(file(case, "4-study.md"), file(case, "1-question.md"), file(case, "2-summary.md"))

    private fun assertAccepted(case: String) {
        val reading = readCase(case)
        assertTrue(reading is StudyContentReading.Read, "$case: 받아야 할 글을 거절했다: $reading")
    }

    private fun assertRejected(case: String, problemName: String) {
        val reading = readCase(case)
        assertTrue(reading is StudyContentReading.Malformed, "$case: 거절해야 할 글($problemName)을 받아들였다")
        assertEquals(problemName, (reading as StudyContentReading.Malformed).problem.name, "$case: 다른 갈래 — ${reading.reason}")
    }

    @Test
    fun `c00 기준 글은 받는다`() = assertAccepted("c00-baseline")

    @Test
    fun `c06 H1 의 경로가 폴더와 달라도 backend 는 받는다 - 경로는 검사기만 본다`() = assertAccepted("c06-title-path-wrong")

    @Test
    fun `c01 같은 부모 아래 같은 제목의 절은 부모를 적어도 거절한다`() = assertRejected("c01-same-parent-duplicate", "AMBIGUOUS_SECTION_TITLE")

    @Test
    fun `c02 info 에 백틱이 있는 줄은 울타리가 아니라 꼴이 아닌 줄이다`() = assertRejected("c02-backtick-info-line", "UNEXPECTED_LINE")

    @Test
    fun `c03 콜론 뒤 NBSP 로 시작해도 글이 있으면 받는다`() = assertAccepted("c03-nbsp-after-colon")

    @Test
    fun `c04 연결 쓰기가 전각 공백으로 시작해도 글이 있으면 받는다`() = assertAccepted("c04-ideographic-space-connect")

    @Test
    fun `c05 목록이 없는 빈 새 질문 절은 거절한다`() = assertRejected("c05-empty-new-questions-part", "EMPTY_NEW_QUESTION_PART")

    @Test
    fun `c14 대시와 답 사이에 빈칸이 없는 구분자는 거절한다`() = assertRejected("c14-answer-sep-no-space", "ANSWER_SEPARATOR_FORM")

    @Test
    fun `c20 질문 절의 이름이 다르면 질문 파일이 쪼개지지 않는다`() = assertRejected("c20-question-section-renamed", "UNSPLITTABLE_QUESTIONS")

    @Test
    fun `c21 절 큰 절에 항목이 없으면 거절한다`() = assertRejected("c21-no-section-items", "EMPTY_SECTION_PART")

    @Test
    fun `c26 전각 숫자의 질문 줄은 질문이 아니어서 Q1 은 없는 번호다`() = assertRejected("c26-fullwidth-digit-question-file", "UNKNOWN_QUESTION_NUMBER")
}
