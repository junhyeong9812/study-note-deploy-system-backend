package xyz.junproject.backend.study.domain

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import xyz.junproject.backend.content.domain.DocumentSections
import xyz.junproject.backend.study.domain.StudyContentReaderTest.Companion.CONNECTING
import xyz.junproject.backend.study.domain.StudyContentReaderTest.Companion.NEW_QUESTION_TEXT
import xyz.junproject.backend.study.domain.StudyContentReaderTest.Companion.PRE_READING_THREE
import xyz.junproject.backend.study.domain.StudyContentReaderTest.Companion.QUESTIONS
import xyz.junproject.backend.study.domain.StudyContentReaderTest.Companion.SUMMARY
import xyz.junproject.backend.study.domain.StudyContentReaderTest.Companion.VALID_STUDY

/**
 * 학습 콘텐츠 읽기 — 명세 "조각 2 의 계약 — 고침 2"(검사기와 backend 가 같게 판정하는 1 ~ 11) 와 리뷰가 실행으로 보인 일곱(M1 ~ M7).
 * 바른 글은 [StudyContentReaderTest] 의 것을 쓰고, 규칙 하나만 어기도록 바꾼다(큰 꼴 · 줄의 꼴이 먼저인 것은 그 테스트의 주석).
 * 새 갈래는 이름(문자열)으로 견준다 — 갈래를 더하는 것은 구현의 몫이다(`TESTING-study-content.md` 의 표):
 * `EMPTY_SECTION_PART` · `EMPTY_NEW_QUESTION_PART` · `ANSWER_SEPARATOR_FORM`.
 * 두 번 적은 것(블록 · 읽기 전 질문 · 퀴즈 줄 · 새 질문의 정의)과 빈 칸의 줄(유니코드 공백뿐)은 기존 갈래 `UNEXPECTED_LINE`(꼴이 아닌 줄)이다.
 */
class StudyContentReaderAmendmentTest {

    companion object {
        const val NBSP = " "
        const val IDEOGRAPHIC_SPACE = "　"
    }

    private fun read(study: String, questions: String = QUESTIONS, summary: String = SUMMARY) =
        StudyContentReader.read(study, questions, summary)

    private fun readValid(study: String, questions: String = QUESTIONS, summary: String = SUMMARY): StudyContent {
        val reading = read(study, questions, summary)
        assertTrue(reading is StudyContentReading.Read, "받아야 할 글을 꼴이 어긋났다고 읽었다: $reading")
        return (reading as StudyContentReading.Read).content
    }

    /** 어긴 글은 [problemName] 의 갈래로 거절되고 까닭에 [mentions] 가 모두 든다 */
    private fun assertMalformed(study: String, problemName: String, vararg mentions: String,
                                questions: String = QUESTIONS, summary: String = SUMMARY) {
        val reading = read(study, questions, summary)
        assertTrue(reading is StudyContentReading.Malformed, "꼴이 어긋난 글($problemName)을 받아들였다: $reading")
        val malformed = reading as StudyContentReading.Malformed
        assertEquals(problemName, malformed.problem.name, "다른 갈래로 거절했다: ${malformed.reason}")
        mentions.forEach { mention -> assertTrue(malformed.reason.contains(mention), "까닭에 '$mention' 이 없다: ${malformed.reason}") }
    }

    private fun validWith(target: String, replacement: String, study: String = VALID_STUDY): String {
        assertEquals(1, study.split(target).size - 1, "글에서 '$target' 이 꼭 하나가 아니다")
        return study.replace(target, replacement)
    }

    /** 절 3 뒤에 절 하나(퀴즈 없음)를 더한 글 */
    private fun withSection(heading: String): String =
        validWith("- 퀴즈: N1\n", "- 퀴즈: N1\n\n### $heading\n- 읽기 전 질문: 더한 절의 물음이다.\n")

    // ── 1. H1 ───────────────────────────────────────────

    @Test
    fun `1 - H1 은 마지막 대시 조각이 학습이면 받고 경로가 폴더와 달라도 받는다`() {
        readValid(VALID_STUDY.replaceFirst("# cs/os/99-sample — 학습", "# cs/os/전혀-다른-폴더 — 학습"))
        readValid(VALID_STUDY.replaceFirst("# cs/os/99-sample — 학습", "# 커널 — 사용자 모드 — 학습"))
    }

    @Test
    fun `1 - H1 의 마지막 대시 조각이 정확히 학습이 아니면 꼴이 어긋남이다`() {
        listOf("# cs/os/99-sample — 학습 — 메모", "# cs/os/99-sample —학습", "# cs/os/99-sample - 학습", "# cs/os/99-sample — 학습 노트").forEach { title ->
            assertMalformed(VALID_STUDY.replaceFirst("# cs/os/99-sample — 학습", title), "TITLE_FORM")
        }
    }

    // ── 2. H1 과 첫 ## 사이 ───────────────────────────────

    @Test
    fun `2 - H1 과 첫 큰 절 사이의 글은 꼴이 어긋남이다`() {
        assertMalformed(validWith("— 학습\n\n## 절\n", "— 학습\n\n이 글은 머리말이다.\n\n## 절\n"), "UNEXPECTED_LINE", "머리말")
    }

    // ── 3. 이름의 수 ─────────────────────────────────────

    @Test
    fun `3 - 퀴즈 줄의 Q0 Q01 전각 숫자는 이름 오류다`() {
        listOf("Q0", "Q01", "Q１").forEach { name ->
            assertMalformed(validWith("- 퀴즈: Q3, Q4\n", "- 퀴즈: Q3, Q4, $name\n"), "QUESTION_NAME_FORM", name)
        }
    }

    @Test
    fun `3 - 블록 머리의 Q01 과 새 질문 정의의 N0 은 이름 오류다`() {
        assertMalformed(validWith("## 힌트\n\n", "## 힌트\n\n### Q01\n1. 가\n2. 나\n3. 다\n\n"), "QUESTION_NAME_FORM", "Q01")
        assertMalformed(validWith("- $NEW_QUESTION_TEXT\n", "- $NEW_QUESTION_TEXT\n- N0. (개념) 영 번 질문\n"), "QUESTION_NAME_FORM", "N0")
    }

    // ── 4. 새 질문 줄 ────────────────────────────────────

    @Test
    fun `4 - 새 질문 줄의 유형이나 질문 글이 비면 꼴이 어긋남이다`() {
        listOf(
            "- N1. () 인터럽트가 오면 CPU 는 무엇부터 하는가?",
            "- N1. (개념)",
            "- N1. (개념) ",
            "- N1. (개념)$NBSP$IDEOGRAPHIC_SPACE",
            "- N1. 인터럽트가 오면 CPU 는 무엇부터 하는가?",
        ).forEach { line ->
            assertMalformed(validWith("- $NEW_QUESTION_TEXT\n", "$line\n"), "UNEXPECTED_LINE")
        }
    }

    @Test
    fun `4 - 목록이 없는 빈 새 질문 절은 꼴이 어긋남이다`() {
        // N1 을 다 지우고 `## 새 질문` 머리만 남긴다
        val study = VALID_STUDY.replace("- 퀴즈: N1\n", "").replace("- $NEW_QUESTION_TEXT\n", "")
            .replace(Regex("\n### N1\n(?:[^#\n][^\n]*\n)+"), "\n")
        assertFalse(study.contains("N1"), "준비: N1 을 다 지우지 못했다: $study")
        assertTrue(study.contains("## 새 질문\n"), "준비: 새 질문의 머리가 없다")
        assertMalformed(study, "EMPTY_NEW_QUESTION_PART")
    }

    // ── 5. 빈 절 목록 ────────────────────────────────────

    @Test
    fun `5 - 절 큰 절에 샵 셋 항목이 하나도 없으면 꼴이 어긋남이다`() {
        val sectionsPart = VALID_STUDY.substringAfter("## 절\n").substringBefore("## 새 질문\n")
        assertMalformed(VALID_STUDY.replace(sectionsPart, "\n"), "EMPTY_SECTION_PART")
    }

    // ── 6. 답의 구분자 ───────────────────────────────────

    @Test
    fun `6 - 답의 구분자 뒤가 비면 꼴이 어긋남이다`() {
        listOf("- 바꾼 Q1-1 — 답: ", "- 바꾼 Q1-1 — 답:", "- 바꾼 Q1-1 — 답: $NBSP").forEach { line ->
            assertMalformed(validWith("- 바꾼 Q1-1\n", "$line\n"), "ANSWER_SEPARATOR_FORM", "Q1")
        }
    }

    @Test
    fun `6 - 구분자가 아니면서 답과 콜론이 대시나 괄호와 붙은 꼴은 꼴이 어긋남이다`() {
        listOf(
            "- 바꾼 Q1-1 —답: 답 하나",
            "- 바꾼 Q1-1 - 답: 답 하나",
            "- 바꾼 Q1-1 – 답: 답 하나",
            "- 바꾼 Q1-1 (답: 답 하나)",
            "- 바꾼 Q1-1—답: 답 하나",
            "- 바꾼 Q1-1 — 답:4 MB.",
        ).forEach { line ->
            assertMalformed(validWith("- 바꾼 Q1-1\n", "$line\n"), "ANSWER_SEPARATOR_FORM", "Q1")
        }
    }

    @Test
    fun `6 - 답이라는 낱말이 구분자의 꼴이 아니면 질문의 글로 받는다`() {
        val content = readValid(validWith("- 바꾼 Q1-1\n", "- 정답률이 높은 까닭은? 답을 외우지 말고 설명하라.\n"))
        val one = content.sections[0].questions.single { it.reference == StudyQuestionReference.Existing(1) }
        assertEquals(listOf(StudyRephrasedQuestion("정답률이 높은 까닭은? 답을 외우지 말고 설명하라.", null)), one.rephrasedQuestions)
    }

    // ── 7. 유니코드 공백 ─────────────────────────────────

    @Test
    fun `7 - 유니코드 공백뿐인 읽기 전 질문은 빈 칸의 줄이다`() {
        assertMalformed(validWith("- 읽기 전 질문: $PRE_READING_THREE\n", "- 읽기 전 질문: $NBSP$IDEOGRAPHIC_SPACE\n"),
            "UNEXPECTED_LINE", "읽기 전 질문")
    }

    @Test
    fun `7 - 유니코드 공백뿐인 연결 쓰기는 빈 칸의 줄이다`() {
        assertMalformed(validWith("- 연결 쓰기: $CONNECTING\n", "- 연결 쓰기: $IDEOGRAPHIC_SPACE\n"), "UNEXPECTED_LINE", "연결 쓰기")
    }

    @Test
    fun `7 - 글 앞의 유니코드 공백은 떼고 받는다`() {
        val content = readValid(validWith("- 읽기 전 질문: $PRE_READING_THREE\n", "- 읽기 전 질문: $NBSP$PRE_READING_THREE\n")
            .replace("- 연결 쓰기: $CONNECTING\n", "- 연결 쓰기: $IDEOGRAPHIC_SPACE$CONNECTING\n"))
        assertEquals(PRE_READING_THREE, content.sections[2].preReadingQuestion)
        assertEquals(listOf(CONNECTING), content.integration.connectingQuestions)
    }

    // ── 8. 절 제목 ───────────────────────────────────────

    /** 같은 부모 아래 같은 제목 둘 · `##` 와 그 아래 `###` 가 같은 제목 */
    private val summaryWithSameTitles = SUMMARY +
        "\n## 5. 부모\n\n부모 본문\n\n### 같은 제목\n\n첫째\n\n### 같은 제목\n\n둘째\n" +
        "\n## 6. 겹침\n\n겹침 본문\n\n### 6. 겹침\n\n하위 본문\n"

    @Test
    fun `8 M6 - 같은 부모 아래 같은 제목 둘은 부모를 적어도 적을 수 없다`() {
        assertMalformed(withSection("5. 부모 > 같은 제목"), "AMBIGUOUS_SECTION_TITLE", "같은 제목", summary = summaryWithSameTitles)
        assertMalformed(withSection("같은 제목"), "AMBIGUOUS_SECTION_TITLE", "같은 제목", summary = summaryWithSameTitles)
    }

    @Test
    fun `8 - 샵 둘과 샵 셋이 같은 제목이면 샵 둘은 제목으로 샵 셋은 부모 표기로 고른다`() {
        val sections = DocumentSections.of(summaryWithSameTitles)
        val upper = sections.single { it.title == "6. 겹침" && it.level == 2 }
        val lower = sections.single { it.title == "6. 겹침" && it.level == 3 }
        assertEquals(upper.id, readValid(withSection("6. 겹침"), summary = summaryWithSameTitles).sections[3].sectionId)
        assertEquals(lower.id, readValid(withSection("6. 겹침 > 6. 겹침"), summary = summaryWithSameTitles).sections[3].sectionId)
    }

    @Test
    fun `8 - 샵 둘의 제목과 다른 부모 아래 샵 셋의 제목이 같으면 제목만은 샵 둘을 가리키고 부모 표기는 샵 셋을 가리킨다`() {
        val summary = SUMMARY + "\n## 동작·원리\n\n원리 본문\n\n### 핵심 문장\n\n하위 본문\n\n## 핵심 문장\n\n핵심 본문\n"
        val sections = DocumentSections.of(summary)
        val upper = sections.single { it.title == "핵심 문장" && it.level == 2 }
        val lower = sections.single { it.title == "핵심 문장" && it.level == 3 }
        assertEquals("동작·원리", lower.parentTitle)
        assertEquals(upper.id, readValid(withSection("핵심 문장"), summary = summary).sections[3].sectionId)
        assertEquals(lower.id, readValid(withSection("동작·원리 > 핵심 문장"), summary = summary).sections[3].sectionId)
    }

    // ── 9. 코드 울타리 — DocumentSections 의 판정이 정본 ─────────

    @Test
    fun `9 - 정리 글에서 info 에 백틱이 있는 줄은 울타리가 아니어서 그 뒤의 샵 둘은 절이다`() {
        val summary = SUMMARY + "\n## 7. 인라인 앞\n\n```x``` y\n\n## 8. 인라인 뒤\n\n본문\n"
        readValid(withSection("8. 인라인 뒤"), summary = summary)
    }

    @Test
    fun `9 - 정리 글에서 네 칸 들여 쓴 백틱 줄은 울타리가 아니다`() {
        val summary = SUMMARY + "\n## 7. 들여쓴 앞\n\n    ```\n\n## 8. 들여쓴 뒤\n\n본문\n"
        readValid(withSection("8. 들여쓴 뒤"), summary = summary)
    }

    @Test
    fun `9 - 정리 글에서 물결 울타리는 백틱 줄로 닫히지 않아 그 안의 샵 둘은 절이 아니다`() {
        val summary = SUMMARY + "\n## 7. 물결 앞\n\n~~~\n```\n## 8. 물결 안\n~~~\n\n## 9. 물결 뒤\n\n본문\n"
        assertMalformed(withSection("8. 물결 안"), "UNKNOWN_SECTION_TITLE", "8. 물결 안", summary = summary)
        readValid(withSection("9. 물결 뒤"), summary = summary)
    }

    @Test
    fun `9 M5 - 학습 글 안의 울타리는 건너뛰지 않는다 - 울타리 안의 샵 둘을 숨기지 못한다`() {
        val study = validWith("- 퀴즈: Q3, Q4\n", "- 퀴즈: Q3, Q4\n```text\n## 가짜\n```\n")
        val reading = read(study)
        assertTrue(reading is StudyContentReading.Malformed, "울타리 안에 글을 숨긴 학습 글을 받아들였다: $reading")
    }

    // ── 10. 질문 번호 ────────────────────────────────────

    @Test
    fun `10 - 질문 절 밖의 번호 줄은 질문이 아니어서 빠진 질문으로 세지 않는다`() {
        readValid(VALID_STUDY, questions = QUESTIONS + "\n5. 복습 기록 아래의 번호 줄\n")
    }

    @Test
    fun `10 - 질문 절 밖의 번호를 Q 로 가리키면 없는 번호다`() {
        val study = validWith("- 퀴즈: Q1, Q2\n", "- 퀴즈: Q1, Q2, Q5\n").let { text ->
            text.replace("## 힌트\n\n", "## 힌트\n\n### Q5\n1. 가\n2. 나\n3. 다\n\n")
                .replace("## 정답의 요소\n\n", "## 정답의 요소\n\n### Q5\n- 요소 하나.\n- 요소 둘.\n\n")
                .replace("## 바꾼 질문\n\n", "## 바꾼 질문\n\n### Q5\n- 바꾼 Q5\n\n")
        }
        assertMalformed(study, "UNKNOWN_QUESTION_NUMBER", "Q5", questions = QUESTIONS + "\n5. 복습 기록 아래의 번호 줄\n")
    }

    @Test
    fun `10 - 전각 숫자의 질문 줄은 질문이 아니다`() {
        assertMalformed(VALID_STUDY, "UNKNOWN_QUESTION_NUMBER", "Q4",
            questions = QUESTIONS.replace("4. 인터럽트와", "４. 인터럽트와"))
    }

    // ── 11 · M1 ~ M7 — 두 번 ─────────────────────────────

    @Test
    fun `11 M1 - 같은 질문의 블록이 두 번이면 꼴이 어긋남이다`() {
        assertMalformed(validWith("## 힌트\n\n", "## 힌트\n\n### Q1\n1. 다른 1\n2. 다른 2\n3. 다른 3\n\n"), "UNEXPECTED_LINE", "Q1")
        assertMalformed(validWith("## 바꾼 질문\n\n", "## 바꾼 질문\n\n### Q2\n- 다른 바꾼 질문\n\n"), "UNEXPECTED_LINE", "Q2")
    }

    @Test
    fun `11 M2 - 한 절의 둘째 읽기 전 질문은 꼴이 어긋남이다`() {
        assertMalformed(validWith("- 읽기 전 질문: $PRE_READING_THREE\n", "- 읽기 전 질문: $PRE_READING_THREE\n- 읽기 전 질문: 둘째 물음이다.\n"),
            "UNEXPECTED_LINE", "읽기 전 질문")
    }

    @Test
    fun `11 - 한 절의 둘째 퀴즈 줄은 꼴이 어긋남이다`() {
        assertMalformed(validWith("- 퀴즈: Q1, Q2\n", "- 퀴즈: Q1\n- 퀴즈: Q2\n"), "UNEXPECTED_LINE", "퀴즈")
    }

    @Test
    fun `11 M3 - 통합의 둘째 퀴즈 줄은 꼴이 어긋남이다`() {
        assertMalformed(validWith("- 퀴즈: Q3, Q4\n", "- 퀴즈: Q3\n- 퀴즈: Q4\n"), "UNEXPECTED_LINE", "퀴즈")
    }

    @Test
    fun `11 M4 - 큰 절의 첫 샵 셋 앞의 글은 꼴이 어긋남이다`() {
        assertMalformed(validWith("## 힌트\n\n", "## 힌트\n\n힌트는 셋씩 쓴다.\n\n"), "UNEXPECTED_LINE", "힌트는 셋씩 쓴다.")
        assertMalformed(validWith("## 절\n\n", "## 절\n\n절을 적는다.\n\n"), "UNEXPECTED_LINE", "절을 적는다.")
    }

    @Test
    fun `11 M7 - 같은 새 질문의 정의가 두 번이면 꼴이 어긋남이다`() {
        assertMalformed(validWith("- $NEW_QUESTION_TEXT\n", "- $NEW_QUESTION_TEXT\n- N1. (개념) 같은 이름의 다른 질문\n"), "UNEXPECTED_LINE", "N1")
    }

    @Test
    fun `11 - 같은 큰 절이 두 번이면 꼴이 어긋남이다`() {
        assertMalformed(VALID_STUDY + "\n## 통합\n\n- 연결 쓰기: 다시.\n- 퀴즈: Q3\n", "PART_ORDER", "통합")
    }
}
