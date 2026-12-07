package xyz.junproject.backend.study.domain

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import xyz.junproject.backend.content.domain.DocumentSections
import xyz.junproject.backend.quiz.domain.QuizSplitResult
import xyz.junproject.backend.quiz.domain.QuizSplitter
import xyz.junproject.backend.study.domain.StudyQuestionReference.Existing
import xyz.junproject.backend.study.domain.StudyQuestionReference.New

/**
 * 학습 콘텐츠(`4-study.md`)를 읽는 한 곳 — 명세 "조각 2 의 계약"(study-note 저장소
 * `docs/cross-cutting/plans/2026-12-07/section-study-process/requirement-spec.md`)의 새 파일의 꼴과 규칙 1 ~ 5.
 * 입력 = `4-study.md` · `1-question.md` · `2-summary.md` 의 글. 출력 = 구조([StudyContentReading.Read]) 또는
 * 꼴이 어긋남([StudyContentReading.Malformed] — 어느 규칙인지([StudyContentProblem])와 사람이 읽을 까닭).
 * 어긴 글은 바른 글에서 규칙 하나만 어기도록 바꾼 것이다(다른 규칙은 그대로 지킨다).
 * 절의 식별자는 정리 글을 [DocumentSections] 로 나눈 `id`(S1 의 규칙) · 질문의 해시는 [QuizSplitter.questionHash].
 */
class StudyContentReaderTest {

    companion object {
        val QUESTIONS = """
            # cs/os/99-sample — 질문

            ## 질문

            ### A. 개념

            1. 커널 모드와 사용자 모드는 왜 나뉘는가?
            2. 시스템 콜은 어떻게 커널로 들어가는가?

            ### B. 응용

            3. 모드 전환이 비싼 까닭은 무엇인가?
            4. 인터럽트와 시스템 콜은 무엇이 같고 무엇이 다른가?

            ## 복습 기록

            | 날짜 | 결과 |
            |------|------|
        """.trimIndent() + "\n"

        /** 기존 질문의 해시를 [QuizSplitter] 로 얻으려고만 쓰는 정답 글(읽는 도메인의 입력이 아니다) */
        val ANSWERS = """
            ## 정답

            ### 1. 보호

            둘로 나눠 지킨다.

            ### 2. 트랩

            트랩으로 들어간다.

            ### 3. 상태 저장

            레지스터를 저장한다.

            ### 4. 비동기와 동기

            하나는 바깥에서, 하나는 프로그램에서.
        """.trimIndent() + "\n"

        /** 정리 글 — `### 정리` 가 두 `##` 아래에 하나씩(같은 제목 둘) · 코드 울타리 안의 `##` 줄 하나 */
        val SUMMARY = """
            # 커널과 사용자 모드

            머리말

            ## 1. 두 모드

            두 모드 본문

            ### 정리

            첫 정리

            ## 2. 모드 전환

            전환 본문

            ```text
            ## 울타리 안의 제목
            ```

            ### 정리

            둘째 정리

            ## 3. 인터럽트

            인터럽트 본문
        """.trimIndent() + "\n"

        const val PRE_READING_ONE = "프로그램 하나가 기계 전체를 망가뜨리지 못하게 하려면 무엇을 나누겠는가?"
        const val PRE_READING_TWO = "경계를 넘을 때마다 무엇을 챙겨야 하는가?"
        const val PRE_READING_THREE = "바깥 장치가 CPU 를 부르려면 어떻게 하겠는가?"
        const val CONNECTING = "두 모드와 인터럽트를 이어 설명하라."
        const val NEW_QUESTION_LINE = "N1. (개념) 인터럽트가 오면 CPU 는 무엇부터 하는가?"

        /**
         * 바른 글 — 절 셋(퀴즈 1 · 2 / 퀴즈 없음 · 부모 표기 / 새 질문 N1) · 통합(3 · 4).
         * 요소는 질문 1 이 2줄(하한) · 질문 2 가 6줄(상한). 바꾼 질문은 질문 1 이 1줄(하한) · 질문 2 가 3줄(상한).
         * 새 질문 N1 의 정답 안에 코드 울타리가 있고, 그 안에 `### 3` · `1. …` 줄이 있다(머리 · 힌트가 아니다).
         */
        val VALID_STUDY = """
            # cs/os/99-sample — 학습

            ## 절

            ### 1. 두 모드
            - 읽기 전 질문: $PRE_READING_ONE
            - 퀴즈: 1, 2

            ### 2. 모드 전환 > 정리
            - 읽기 전 질문: $PRE_READING_TWO

            ### 3. 인터럽트
            - 읽기 전 질문: $PRE_READING_THREE
            - 퀴즈: N1

            ## 새 질문

            ### $NEW_QUESTION_LINE
            지금 하던 일의 상태를 저장하고 처리기로 뛴다.

            ```text
            ### 3
            1. 울타리 안의 가짜 힌트
            ```

            ## 힌트

            ### 1
            1. 힌트 1-1
            2. 힌트 1-2
            3. 힌트 1-3

            ### 2
            1. 힌트 2-1
            2. 힌트 2-2
            3. 힌트 2-3

            ### 3
            1. 힌트 3-1
            2. 힌트 3-2
            3. 힌트 3-3

            ### 4
            1. 힌트 4-1
            2. 힌트 4-2
            3. 힌트 4-3

            ### N1
            1. 힌트 N1-1
            2. 힌트 N1-2
            3. 힌트 N1-3

            ## 정답의 요소

            ### 1
            - 요소 1-1
            - 요소 1-2

            ### 2
            - 요소 2-1
            - 요소 2-2
            - 요소 2-3
            - 요소 2-4
            - 요소 2-5
            - 요소 2-6

            ### 3
            - 요소 3-1
            - 요소 3-2
            - 요소 3-3

            ### 4
            - 요소 4-1
            - 요소 4-2

            ### N1
            - 요소 N1-1
            - 요소 N1-2

            ## 바꾼 질문

            ### 1
            - 바꾼 1-1

            ### 2
            - 바꾼 2-1
            - 바꾼 2-2
            - 바꾼 2-3

            ### 3
            - 바꾼 3-1

            ### 4
            - 바꾼 4-1

            ### N1
            - 바꾼 N1-1

            ## 통합
            - 연결 쓰기: $CONNECTING
            - 퀴즈: 3, 4
        """.trimIndent() + "\n"

        private val summarySections = DocumentSections.of(SUMMARY)

        /** 정리 글의 그 절의 식별자 — [parentTitle] 이 null 이면 제목이 하나뿐인 절 */
        fun sectionIdOf(title: String, parentTitle: String? = null): String =
            summarySections.single { it.title == title && (parentTitle == null || it.parentTitle == parentTitle) }.id

        private val split = QuizSplitter.split(QUESTIONS, ANSWERS) as QuizSplitResult.Split
        fun existingQuestion(number: Int) = split.questions.single { it.number == number }
    }

    // ── 부르기와 읽기 ───────────────────────────────────

    private fun read(study: String, questions: String = QUESTIONS, summary: String = SUMMARY) =
        StudyContentReader.read(study, questions, summary)

    private fun readValid(study: String = VALID_STUDY, questions: String = QUESTIONS, summary: String = SUMMARY): StudyContent {
        val reading = read(study, questions, summary)
        assertTrue(reading is StudyContentReading.Read, "바른 글을 꼴이 어긋났다고 읽었다: $reading")
        return (reading as StudyContentReading.Read).content
    }

    /** 어긴 글을 읽으면 그 규칙의 까닭으로 거절되고, 사람이 읽을 까닭에 [mentions] 가 모두 든다 */
    private fun assertMalformed(study: String, expected: StudyContentProblem, vararg mentions: String,
                                questions: String = QUESTIONS, summary: String = SUMMARY) {
        val reading = read(study, questions, summary)
        assertTrue(reading is StudyContentReading.Malformed, "꼴이 어긋난 글($expected)을 받아들였다: $reading")
        val malformed = reading as StudyContentReading.Malformed
        assertEquals(expected, malformed.problem, "다른 규칙의 까닭으로 거절했다: ${malformed.reason}")
        assertTrue(malformed.reason.isNotBlank(), "까닭의 글이 비었다")
        mentions.forEach { mention -> assertTrue(malformed.reason.contains(mention), "까닭에 '$mention' 이 없다: ${malformed.reason}") }
    }

    /** 바른 글의 [target] 을 [replacement] 로 — 바꿀 곳이 꼭 하나여야 한다(고친 글이 생각한 꼴인지) */
    private fun validWith(target: String, replacement: String): String {
        assertEquals(1, VALID_STUDY.split(target).size - 1, "바른 글에서 '$target' 이 꼭 하나가 아니다")
        return VALID_STUDY.replace(target, replacement)
    }

    /** 질문 [label] 의 힌트 셋 · 요소 둘 · 바꾼 질문 하나를 더한 글 — 규칙 3 만 어기게(규칙 4 는 지키게) 할 때 */
    private fun withBlocksFor(study: String, label: String): String = study
        .replace("## 힌트\n", "## 힌트\n\n### $label\n1. 힌트 $label-1\n2. 힌트 $label-2\n3. 힌트 $label-3\n")
        .replace("## 정답의 요소\n", "## 정답의 요소\n\n### $label\n- 요소 $label-1\n- 요소 $label-2\n")
        .replace("## 바꾼 질문\n", "## 바꾼 질문\n\n### $label\n- 바꾼 $label-1\n")

    // ── 바른 글 ─────────────────────────────────────────

    @Test
    fun `바른 글은 적은 절마다 정리 글의 절 식별자와 제목과 읽기 전 질문을 적은 차례대로 준다`() {
        val content = readValid()
        assertEquals(
            listOf(sectionIdOf("1. 두 모드"), sectionIdOf("정리", parentTitle = "2. 모드 전환"), sectionIdOf("3. 인터럽트")),
            content.sections.map { it.sectionId })
        assertEquals(listOf("1. 두 모드", "정리", "3. 인터럽트"), content.sections.map { it.title })
        assertEquals(listOf(null, "2. 모드 전환", null), content.sections.map { it.parentTitle })
        assertEquals(listOf(PRE_READING_ONE, PRE_READING_TWO, PRE_READING_THREE), content.sections.map { it.preReadingQuestion })
    }

    @Test
    fun `부모 제목 표기는 같은 제목 둘 가운데 그 부모 아래의 절을 고른다`() {
        val content = readValid()
        val chosen = content.sections[1]
        assertEquals(sectionIdOf("정리", parentTitle = "2. 모드 전환"), chosen.sectionId)
        assertNotEquals(sectionIdOf("정리", parentTitle = "1. 두 모드"), chosen.sectionId, "다른 부모 아래의 같은 제목을 골랐다")
    }

    @Test
    fun `절의 질문은 퀴즈 줄의 차례대로 기존 번호와 새 질문으로 나오고 퀴즈가 없는 절은 빈 목록이다`() {
        val content = readValid()
        assertEquals(listOf<StudyQuestionReference>(Existing(1), Existing(2)), content.sections[0].questions.map { it.reference })
        assertEquals(emptyList<StudyQuestion>(), content.sections[1].questions)
        assertEquals(listOf<StudyQuestionReference>(New("N1")), content.sections[2].questions.map { it.reference })
    }

    @Test
    fun `기존 질문의 글과 해시는 퀴즈가 쪼갠 그 질문과 같고 정답은 싣지 않는다`() {
        val content = readValid()
        val all = content.sections.flatMap { it.questions } + content.integration.questions
        listOf(1, 2, 3, 4).forEach { number ->
            val question = all.single { it.reference == Existing(number) }
            assertEquals(existingQuestion(number).text, question.text, "질문 $number 의 글")
            assertEquals(existingQuestion(number).hash, question.hash, "질문 $number 의 해시가 퀴즈 API 의 해시와 다르다")
            assertNull(question.answer, "기존 질문 $number 에 정답을 실었다")
        }
    }

    @Test
    fun `새 질문의 해시는 퀴즈의 질문 해시 함수로 낸 머리 줄의 해시다`() {
        val question = readValid().sections[2].questions.single()
        assertEquals(NEW_QUESTION_LINE, question.text)
        assertEquals(QuizSplitter.questionHash(NEW_QUESTION_LINE), question.hash)
    }

    @Test
    fun `새 질문의 정답은 머리 줄 아래 글이고 코드 울타리 안의 샵 셋 줄은 머리가 아니다`() {
        val question = readValid().sections[2].questions.single()
        val answer = question.answer
        assertNotNull(answer, "새 질문의 정답이 없다")
        assertTrue(answer!!.startsWith("지금 하던 일의 상태를 저장하고 처리기로 뛴다."), answer)
        assertTrue(answer.contains("```text\n### 3\n1. 울타리 안의 가짜 힌트\n```"), "울타리 안의 글이 정답에 그대로 없다: $answer")
        // 울타리 안의 `### 3` · `1. …` 을 힌트로 읽지 않았다 — 질문 3 의 힌트는 셋 그대로
        val three = readValid().integration.questions.single { it.reference == Existing(3) }
        assertEquals(listOf("힌트 3-1", "힌트 3-2", "힌트 3-3"), three.hints)
    }

    @Test
    fun `질문마다 힌트 셋이 파일의 차례 그대로 나온다`() {
        val content = readValid()
        val all = content.sections.flatMap { it.questions } + content.integration.questions
        listOf("1" to Existing(1), "2" to Existing(2), "3" to Existing(3), "4" to Existing(4), "N1" to New("N1")).forEach { (label, reference) ->
            assertEquals(listOf("힌트 $label-1", "힌트 $label-2", "힌트 $label-3"), all.single { it.reference == reference }.hints, "질문 $label")
        }
    }

    @Test
    fun `정답의 요소는 2줄과 6줄을 받고 바꾼 질문은 1줄과 3줄을 받는다`() {
        val questions = readValid().sections[0].questions
        val one = questions.single { it.reference == Existing(1) }
        val two = questions.single { it.reference == Existing(2) }
        assertEquals(listOf("요소 1-1", "요소 1-2"), one.answerElements)
        assertEquals((1..6).map { "요소 2-$it" }, two.answerElements)
        assertEquals(listOf("바꾼 1-1"), one.rephrasedQuestions)
        assertEquals((1..3).map { "바꾼 2-$it" }, two.rephrasedQuestions)
    }

    @Test
    fun `통합은 연결 쓰기 하나와 퀴즈 줄의 차례대로 질문을 준다`() {
        val integration = readValid().integration
        assertEquals(CONNECTING, integration.connectingQuestion)
        assertEquals(listOf<StudyQuestionReference>(Existing(3), Existing(4)), integration.questions.map { it.reference })
        val four = integration.questions.single { it.reference == Existing(4) }
        assertEquals(listOf("요소 4-1", "요소 4-2"), four.answerElements)
        assertEquals(listOf("바꾼 4-1"), four.rephrasedQuestions)
    }

    @Test
    fun `CRLF 줄끝의 글은 LF 의 글과 같은 구조로 읽힌다`() {
        fun crlf(text: String) = text.replace("\n", "\r\n")
        val expected = readValid()
        val actual = readValid(crlf(VALID_STUDY), crlf(QUESTIONS), crlf(SUMMARY))
        assertEquals(expected, actual)
        val texts = actual.sections.map { it.preReadingQuestion } + actual.sections.flatMap { section -> section.questions.flatMap { it.hints } }
        assertFalse(texts.any { it.contains('\r') }, "읽은 글에 \\r 이 남았다: $texts")
    }

    // ── 꼴이 어긋남 — 규칙마다 하나씩 ─────────────────────

    @Test
    fun `빈 파일은 꼴이 어긋남이다`() {
        assertMalformed("", StudyContentProblem.EMPTY)
        assertMalformed("\n\n  \n", StudyContentProblem.EMPTY)
    }

    @Test
    fun `규칙 1 - 정리 글에 없는 절 제목은 꼴이 어긋남이고 까닭에 그 제목이 있다`() {
        assertMalformed(validWith("### 3. 인터럽트\n", "### 3. 인터럽트와 예외\n"),
            StudyContentProblem.UNKNOWN_SECTION_TITLE, "3. 인터럽트와 예외")
    }

    @Test
    fun `규칙 1 - 정리 글의 코드 울타리 안의 샵 둘 줄은 절이 아니다`() {
        assertMalformed(validWith("### 3. 인터럽트\n", "### 울타리 안의 제목\n"),
            StudyContentProblem.UNKNOWN_SECTION_TITLE, "울타리 안의 제목")
    }

    @Test
    fun `규칙 1 - 같은 제목이 둘인데 부모를 적지 않으면 꼴이 어긋남이다`() {
        assertMalformed(validWith("### 2. 모드 전환 > 정리\n", "### 정리\n"),
            StudyContentProblem.AMBIGUOUS_SECTION_TITLE, "정리")
    }

    @Test
    fun `규칙 1 - 부모 표기의 부모 아래에 그 제목이 없으면 정리 글에 없는 절이다`() {
        assertMalformed(validWith("### 2. 모드 전환 > 정리\n", "### 3. 인터럽트 > 정리\n"),
            StudyContentProblem.UNKNOWN_SECTION_TITLE, "3. 인터럽트 > 정리")
    }

    @Test
    fun `규칙 2 - 읽기 전 질문이 없는 절은 꼴이 어긋남이다`() {
        assertMalformed(validWith("- 읽기 전 질문: $PRE_READING_THREE\n", ""),
            StudyContentProblem.MISSING_PRE_READING_QUESTION, "3. 인터럽트")
    }

    @Test
    fun `규칙 3 - 질문 파일에 없는 번호는 꼴이 어긋남이고 까닭에 그 번호가 있다`() {
        assertMalformed(withBlocksFor(validWith("- 퀴즈: 1, 2\n", "- 퀴즈: 1, 2, 9\n"), "9"),
            StudyContentProblem.UNKNOWN_QUESTION_NUMBER, "9")
    }

    @Test
    fun `규칙 3 - 새 질문 절에 정의가 없는 N 질문은 꼴이 어긋남이다`() {
        assertMalformed(withBlocksFor(validWith("- 퀴즈: N1\n", "- 퀴즈: N1, N2\n"), "N2"),
            StudyContentProblem.UNDEFINED_NEW_QUESTION, "N2")
    }

    @Test
    fun `규칙 3 - 한 질문이 절과 통합 두 곳에 속하면 꼴이 어긋남이다`() {
        assertMalformed(validWith("- 퀴즈: 3, 4\n", "- 퀴즈: 2, 3, 4\n"),
            StudyContentProblem.QUESTION_IN_TWO_PLACES, "2")
    }

    @Test
    fun `규칙 3 - 한 질문이 두 절에 속해도 꼴이 어긋남이다`() {
        assertMalformed(validWith("- 퀴즈: N1\n", "- 퀴즈: N1, 1\n"),
            StudyContentProblem.QUESTION_IN_TWO_PLACES, "1")
    }

    @Test
    fun `규칙 3 - 어느 절에도 통합에도 속하지 않은 기존 질문이 있으면 꼴이 어긋남이다`() {
        assertMalformed(validWith("- 퀴즈: 3, 4\n", "- 퀴즈: 3\n"),
            StudyContentProblem.UNASSIGNED_QUESTION, "4")
    }

    @Test
    fun `규칙 4 - 힌트가 둘이면 꼴이 어긋남이다`() {
        assertMalformed(validWith("3. 힌트 1-3\n", ""), StudyContentProblem.HINT_COUNT, "1")
    }

    @Test
    fun `규칙 4 - 힌트가 넷이면 꼴이 어긋남이다`() {
        assertMalformed(validWith("3. 힌트 N1-3\n", "3. 힌트 N1-3\n4. 힌트 N1-4\n"), StudyContentProblem.HINT_COUNT, "N1")
    }

    @Test
    fun `규칙 4 - 정답의 요소가 1줄이면 꼴이 어긋남이다`() {
        assertMalformed(validWith("- 요소 1-2\n", ""), StudyContentProblem.ANSWER_ELEMENT_COUNT, "1")
    }

    @Test
    fun `규칙 4 - 정답의 요소가 7줄이면 꼴이 어긋남이다`() {
        assertMalformed(validWith("- 요소 2-6\n", "- 요소 2-6\n- 요소 2-7\n"), StudyContentProblem.ANSWER_ELEMENT_COUNT, "2")
    }

    @Test
    fun `규칙 4 - 바꾼 질문이 0줄이면 꼴이 어긋남이다`() {
        assertMalformed(validWith("### 1\n- 바꾼 1-1\n\n", ""), StudyContentProblem.REPHRASED_QUESTION_COUNT, "1")
    }

    @Test
    fun `규칙 4 - 바꾼 질문이 4줄이면 꼴이 어긋남이다`() {
        assertMalformed(validWith("- 바꾼 2-3\n", "- 바꾼 2-3\n- 바꾼 2-4\n"), StudyContentProblem.REPHRASED_QUESTION_COUNT, "2")
    }

    @Test
    fun `규칙 5 - 통합에 연결 쓰기가 없으면 꼴이 어긋남이다`() {
        assertMalformed(validWith("- 연결 쓰기: $CONNECTING\n", ""), StudyContentProblem.MISSING_CONNECTING_QUESTION)
    }

    @Test
    fun `규칙 5 - 통합에 퀴즈가 없으면 꼴이 어긋남이다`() {
        // 통합의 3 · 4 를 퀴즈가 없던 절로 옮긴다 — 규칙 3(빠진 질문 없음)은 지킨다
        val moved = validWith("- 읽기 전 질문: $PRE_READING_TWO\n", "- 읽기 전 질문: $PRE_READING_TWO\n- 퀴즈: 3, 4\n")
        val withoutIntegrationQuiz = moved.replace("- 연결 쓰기: $CONNECTING\n- 퀴즈: 3, 4\n", "- 연결 쓰기: $CONNECTING\n")
        assertNotEquals(moved, withoutIntegrationQuiz, "통합의 퀴즈 줄을 지우지 못했다")
        assertMalformed(withoutIntegrationQuiz, StudyContentProblem.MISSING_INTEGRATION_QUIZ)
    }
}
