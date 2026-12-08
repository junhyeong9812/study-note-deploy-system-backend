package xyz.junproject.backend.study.domain

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import xyz.junproject.backend.content.domain.DocumentSections
import xyz.junproject.backend.quiz.domain.QuizSplitResult
import xyz.junproject.backend.quiz.domain.QuizSplitter
import xyz.junproject.backend.study.domain.StudyQuestionReference.Existing
import xyz.junproject.backend.study.domain.StudyQuestionReference.New

/**
 * 학습 콘텐츠(`4-study.md`)를 읽는 한 곳 — 명세 "조각 2 의 계약"과 "조각 2 의 계약 — 고침 1"(study-note 저장소
 * `docs/cross-cutting/plans/2026-12-07/section-study-process/requirement-spec.md`).
 * 입력 = `4-study.md` · `1-question.md` · `2-summary.md` 의 글. 출력 = 구조([StudyContentReading.Read]) 또는
 * 꼴이 어긋남([StudyContentReading.Malformed] — 처음 만난 어긋남 하나의 갈래([StudyContentProblem])와 사람이 읽을 까닭).
 * 어긴 글은 바른 글에서 규칙 하나만 어기도록 바꾼 것이다. 큰 꼴(H1 · `##`)이나 줄의 꼴(질문의 이름)을 어기면 내용의 규칙도 함께
 * 어그러지는 글이 있다 — 그 꼴의 갈래가 먼저다([StudyContentProblem] 의 주석).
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
        val ANSWERS = "## 정답\n\n### 1. 보호\n\n둘로 나눠 지킨다.\n\n### 2. 트랩\n\n트랩으로.\n\n### 3. 상태 저장\n\n레지스터.\n\n### 4. 비동기와 동기\n\n바깥과 안.\n"

        /**
         * 정리 글 — `### 정리` 가 두 `##` 아래에 하나씩(같은 제목 둘) · 코드 울타리 안의 `##` 줄 하나 ·
         * 본문 없이 바로 `###` 가 오는 `## 4. 묶음`(제목만 있는 절).
         */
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

            ## 4. 묶음
            ### 4.1 하위

            하위 본문
        """.trimIndent() + "\n"

        const val TITLE_LINE = "# cs/os/99-sample — 학습"
        const val PRE_READING_ONE = "프로그램 하나가 기계 전체를 망가뜨리지 못하게 하려면 무엇을 나누겠는가?"
        const val PRE_READING_TWO = "경계를 넘을 때마다 무엇을 챙겨야 하는가?"
        const val PRE_READING_THREE = "바깥 장치가 CPU 를 부르려면 어떻게 하겠는가?"
        const val CONNECTING = "두 모드와 인터럽트를 이어 설명하라."
        const val CONNECTING_TWO = "모드 전환의 비용과 인터럽트의 처리를 이어 설명하라."
        const val NEW_QUESTION_TEXT = "N1. (개념) 인터럽트가 오면 CPU 는 무엇부터 하는가?"

        val SECTIONS_PART = """
            ### 1. 두 모드
            - 읽기 전 질문: $PRE_READING_ONE
            - 퀴즈: Q1, Q2

            ### 2. 모드 전환 > 정리
            - 읽기 전 질문: $PRE_READING_TWO

            ### 3. 인터럽트
            - 읽기 전 질문: $PRE_READING_THREE
            - 퀴즈: N1
        """.trimIndent() + "\n"

        val NEW_QUESTIONS_PART = "- $NEW_QUESTION_TEXT\n"

        /** 힌트 · 요소 · 바꾼 질문의 블록 차례 = 절에 적은 차례 → 통합(Q1 · Q2 · N1 · Q3 · Q4) */
        val LABELS = listOf("Q1", "Q2", "N1", "Q3", "Q4")

        val HINTS_PART = LABELS.joinToString("\n") { label -> "### $label\n1. 힌트 $label-1\n2. 힌트 $label-2\n3. 힌트 $label-3\n" }

        /** 요소 — Q1 이 2줄(하한) · Q2 가 6줄(상한) */
        val ELEMENT_COUNTS = mapOf("Q1" to 2, "Q2" to 6, "N1" to 2, "Q3" to 3, "Q4" to 2)
        val ELEMENTS_PART = LABELS.joinToString("\n") { label ->
            "### $label\n" + (1..ELEMENT_COUNTS.getValue(label)).joinToString("") { "- 요소 $label-$it.\n" }
        }

        /** 바꾼 질문 — Q1 이 1줄(하한) · Q2 가 3줄(상한, 첫째 · 셋째 줄에 답) */
        val REPHRASED_PART = """
            ### Q1
            - 바꾼 Q1-1

            ### Q2
            - 바꾼 Q2-1 — 답: 답 Q2-1
            - 바꾼 Q2-2
            - 바꾼 Q2-3 — 답: 답 Q2-3

            ### N1
            - 바꾼 N1-1

            ### Q3
            - 바꾼 Q3-1

            ### Q4
            - 바꾼 Q4-1
        """.trimIndent() + "\n"

        val INTEGRATION_PART = "- 연결 쓰기: $CONNECTING\n- 퀴즈: Q3, Q4\n"

        val VALID_PARTS = listOf(
            "절" to SECTIONS_PART, "새 질문" to NEW_QUESTIONS_PART, "힌트" to HINTS_PART,
            "정답의 요소" to ELEMENTS_PART, "바꾼 질문" to REPHRASED_PART, "통합" to INTEGRATION_PART,
        )

        /** 큰 절(`##`)들을 차례대로 이은 글 */
        fun studyOf(parts: List<Pair<String, String>>, titleLine: String = TITLE_LINE): String =
            "$titleLine\n\n" + parts.joinToString("\n") { (name, body) -> "## $name\n\n$body" }

        /**
         * 바른 글 — 절 셋(퀴즈 Q1 · Q2 / 퀴즈 없음 · 부모 표기 / 새 질문 N1) · 통합(Q3 · Q4).
         */
        val VALID_STUDY = studyOf(VALID_PARTS)

        private val summarySections = DocumentSections.of(SUMMARY)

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

    private fun allQuestions(content: StudyContent) = content.sections.flatMap { it.questions } + content.integration.questions

    /** 어긴 글을 읽으면 그 갈래로 거절되고, 사람이 읽을 까닭에 [mentions] 가 모두 든다 */
    private fun assertMalformed(study: String, expected: StudyContentProblem, vararg mentions: String,
                                questions: String = QUESTIONS, summary: String = SUMMARY) {
        val reading = read(study, questions, summary)
        assertTrue(reading is StudyContentReading.Malformed, "꼴이 어긋난 글($expected)을 받아들였다: $reading")
        val malformed = reading as StudyContentReading.Malformed
        assertEquals(expected, malformed.problem, "다른 갈래로 거절했다: ${malformed.reason}")
        assertTrue(malformed.reason.isNotBlank(), "까닭의 글이 비었다")
        mentions.forEach { mention -> assertTrue(malformed.reason.contains(mention), "까닭에 '$mention' 이 없다: ${malformed.reason}") }
    }

    /** 바른 글의 [target] 을 [replacement] 로 — 바꿀 곳이 꼭 하나여야 한다(고친 글이 생각한 꼴인지) */
    private fun validWith(target: String, replacement: String, study: String = VALID_STUDY): String {
        assertEquals(1, study.split(target).size - 1, "글에서 '$target' 이 꼭 하나가 아니다")
        return study.replace(target, replacement)
    }

    /** 질문 [label] 의 힌트 셋 · 요소 둘 · 바꾼 질문 하나를 더한 글 — 규칙 3 만 어기게(규칙 4 는 지키게) 할 때 */
    private fun withBlocksFor(study: String, label: String): String = study
        .replace("## 힌트\n\n", "## 힌트\n\n### $label\n1. 힌트 $label-1\n2. 힌트 $label-2\n3. 힌트 $label-3\n\n")
        .replace("## 정답의 요소\n\n", "## 정답의 요소\n\n### $label\n- 요소 $label-1.\n- 요소 $label-2.\n\n")
        .replace("## 바꾼 질문\n\n", "## 바꾼 질문\n\n### $label\n- 바꾼 $label-1\n\n")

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
        val chosen = readValid().sections[1]
        assertEquals(sectionIdOf("정리", parentTitle = "2. 모드 전환"), chosen.sectionId)
        assertNotEquals(sectionIdOf("정리", parentTitle = "1. 두 모드"), chosen.sectionId, "다른 부모 아래의 같은 제목을 골랐다")
    }

    @Test
    fun `절의 질문은 퀴즈 줄의 차례대로 Q 와 N 의 이름으로 나오고 퀴즈가 없는 절은 빈 목록이다`() {
        val content = readValid()
        assertEquals(listOf<StudyQuestionReference>(Existing(1), Existing(2)), content.sections[0].questions.map { it.reference })
        assertEquals(emptyList<StudyQuestion>(), content.sections[1].questions)
        assertEquals(listOf<StudyQuestionReference>(New("N1")), content.sections[2].questions.map { it.reference })
    }

    @Test
    fun `기존 질문의 글과 해시는 퀴즈가 쪼갠 그 질문과 같다`() {
        val all = allQuestions(readValid())
        listOf(1, 2, 3, 4).forEach { number ->
            val question = all.single { it.reference == Existing(number) }
            assertEquals(existingQuestion(number).text, question.text, "Q$number 의 글")
            assertEquals(existingQuestion(number).hash, question.hash, "Q$number 의 해시가 퀴즈 API 의 해시와 다르다")
        }
    }

    @Test
    fun `새 질문의 글은 불릿을 뺀 줄이고 해시는 퀴즈의 질문 해시 함수로 낸 그 글의 해시다`() {
        val question = readValid().sections[2].questions.single()
        assertEquals(NEW_QUESTION_TEXT, question.text)
        assertEquals(QuizSplitter.questionHash(NEW_QUESTION_TEXT), question.hash)
    }

    @Test
    fun `질문마다 힌트 셋이 번호를 뺀 글로 파일의 차례 그대로 나온다`() {
        val all = allQuestions(readValid())
        listOf("Q1" to Existing(1), "Q2" to Existing(2), "Q3" to Existing(3), "Q4" to Existing(4), "N1" to New("N1")).forEach { (label, reference) ->
            assertEquals(listOf("힌트 $label-1", "힌트 $label-2", "힌트 $label-3"), all.single { it.reference == reference }.hints, label)
        }
    }

    @Test
    fun `정답의 요소는 2줄과 6줄을 받고 바꾼 질문은 1줄과 3줄을 받는다`() {
        val questions = readValid().sections[0].questions
        val one = questions.single { it.reference == Existing(1) }
        val two = questions.single { it.reference == Existing(2) }
        assertEquals(listOf("요소 Q1-1.", "요소 Q1-2."), one.answerElements)
        assertEquals((1..6).map { "요소 Q2-$it." }, two.answerElements)
        assertEquals(1, one.rephrasedQuestions.size)
        assertEquals(3, two.rephrasedQuestions.size)
    }

    @Test
    fun `바꾼 질문의 줄 끝 답은 answer 로 떼어지고 text 에는 답이 남지 않는다`() {
        val two = readValid().sections[0].questions.single { it.reference == Existing(2) }
        assertEquals(
            listOf(StudyRephrasedQuestion("바꾼 Q2-1", "답 Q2-1"), StudyRephrasedQuestion("바꾼 Q2-2", null), StudyRephrasedQuestion("바꾼 Q2-3", "답 Q2-3")),
            two.rephrasedQuestions)
        allQuestions(readValid()).flatMap { it.rephrasedQuestions }.forEach { rephrased ->
            assertFalse(rephrased.text.contains("답"), "바꾼 질문의 글에 답이 남았다: $rephrased")
        }
        val one = readValid().sections[0].questions.single { it.reference == Existing(1) }
        assertEquals(listOf(StudyRephrasedQuestion("바꾼 Q1-1", null)), one.rephrasedQuestions)
    }

    @Test
    fun `통합은 연결 쓰기와 퀴즈 줄의 차례대로 질문을 준다`() {
        val integration = readValid().integration
        assertEquals(listOf(CONNECTING), integration.connectingQuestions)
        assertEquals(listOf<StudyQuestionReference>(Existing(3), Existing(4)), integration.questions.map { it.reference })
        val four = integration.questions.single { it.reference == Existing(4) }
        assertEquals(listOf("요소 Q4-1.", "요소 Q4-2."), four.answerElements)
    }

    @Test
    fun `연결 쓰기는 두 줄도 받는다`() {
        val study = validWith("- 연결 쓰기: $CONNECTING\n", "- 연결 쓰기: $CONNECTING\n- 연결 쓰기: $CONNECTING_TWO\n")
        assertEquals(listOf(CONNECTING, CONNECTING_TWO), readValid(study).integration.connectingQuestions)
    }

    @Test
    fun `새 질문이 없으면 새 질문의 큰 절을 쓰지 않아도 된다`() {
        val parts = VALID_PARTS.filter { it.first != "새 질문" }.map { (name, body) ->
            name to when (name) {
                "절" -> body.replace("- 읽기 전 질문: $PRE_READING_THREE\n- 퀴즈: N1\n", "- 읽기 전 질문: $PRE_READING_THREE\n")
                "힌트", "정답의 요소", "바꾼 질문" -> body.split("\n### ").filterNot { it.startsWith("N1\n") || it.startsWith("### N1\n") }
                    .joinToString("\n### ")
                else -> body
            }
        }
        val study = studyOf(parts)
        assertFalse(study.contains("N1"), "준비: 새 질문을 다 지우지 못했다: $study")
        val content = readValid(study)
        assertEquals(emptyList<StudyQuestion>(), content.sections[2].questions)
        assertEquals(4, allQuestions(content).size)
    }

    @Test
    fun `CRLF 줄끝의 글은 LF 의 글과 같은 구조로 읽힌다`() {
        fun crlf(text: String) = text.replace("\n", "\r\n")
        val expected = readValid()
        val actual = readValid(crlf(VALID_STUDY), crlf(QUESTIONS), crlf(SUMMARY))
        assertEquals(expected, actual)
        val texts = actual.sections.map { it.preReadingQuestion } + allQuestions(actual).flatMap { question ->
            question.hints + question.answerElements + question.rephrasedQuestions.flatMap { listOfNotNull(it.text, it.answer) }
        } + actual.integration.connectingQuestions
        assertFalse(texts.any { it.contains('\r') }, "읽은 글에 \\r 이 남았다: $texts")
    }

    // ── 꼴이 어긋남 — 글의 큰 꼴 ──────────────────────────

    @Test
    fun `빈 파일은 꼴이 어긋남이다`() {
        assertMalformed("", StudyContentProblem.EMPTY)
        assertMalformed("\n\n  \n", StudyContentProblem.EMPTY)
    }

    @Test
    fun `H1 이 경로 뒤 학습 꼴이 아니면 꼴이 어긋남이다`() {
        assertMalformed(studyOf(VALID_PARTS, titleLine = "# cs/os/99-sample"), StudyContentProblem.TITLE_FORM)
        assertMalformed(studyOf(VALID_PARTS, titleLine = "# cs/os/99-sample — 질문"), StudyContentProblem.TITLE_FORM)
    }

    @Test
    fun `모르는 이름의 큰 절은 꼴이 어긋남이고 까닭에 그 이름이 있다`() {
        assertMalformed(studyOf(VALID_PARTS + ("메모" to "- 덧붙인 메모\n")), StudyContentProblem.UNKNOWN_PART, "메모")
    }

    @Test
    fun `큰 절의 차례가 어긋나면 꼴이 어긋남이다`() {
        val swapped = VALID_PARTS.toMutableList().also { parts -> java.util.Collections.swap(parts, 2, 3) }   // 힌트 ↔ 정답의 요소
        assertMalformed(studyOf(swapped), StudyContentProblem.PART_ORDER)
    }

    @Test
    fun `꼭 있어야 하는 큰 절이 없으면 꼴이 어긋남이고 까닭에 그 이름이 있다`() {
        assertMalformed(studyOf(VALID_PARTS.filter { it.first != "바꾼 질문" }), StudyContentProblem.MISSING_PART, "바꾼 질문")
    }

    // ── 줄의 꼴 ─────────────────────────────────────────

    @Test
    fun `절 안의 꼴이 아닌 줄은 꼴이 어긋남이다`() {
        assertMalformed(validWith("- 퀴즈: Q1, Q2\n", "- 퀴즈: Q1, Q2\n이 절은 중요하다.\n"), StudyContentProblem.UNEXPECTED_LINE, "이 절은 중요하다.")
    }

    @Test
    fun `통합 안의 꼴이 아닌 줄도 꼴이 어긋남이다`() {
        assertMalformed(validWith("- 퀴즈: Q3, Q4\n", "- 퀴즈: Q3, Q4\n- 메모: 덧붙임\n"), StudyContentProblem.UNEXPECTED_LINE, "메모")
    }

    @Test
    fun `퀴즈 줄의 옛 꼴 이름은 꼴이 어긋남이다`() {
        assertMalformed(validWith("- 퀴즈: Q3, Q4\n", "- 퀴즈: 3, Q4\n"), StudyContentProblem.QUESTION_NAME_FORM, "3")
    }

    @Test
    fun `블록 머리의 옛 꼴 이름은 꼴이 어긋남이다`() {
        // 힌트에 `### 3` 블록을 더한다 — Q3 의 블록은 그대로
        assertMalformed(validWith("## 힌트\n\n", "## 힌트\n\n### 3\n1. 옛 힌트 1\n2. 옛 힌트 2\n3. 옛 힌트 3\n\n"),
            StudyContentProblem.QUESTION_NAME_FORM, "3")
    }

    // ── 질문 파일 ───────────────────────────────────────

    @Test
    fun `질문 파일이 쪼개지지 않으면 꼴이 어긋남이다`() {
        assertMalformed(VALID_STUDY, StudyContentProblem.UNSPLITTABLE_QUESTIONS, questions = "# 질문\n\n질문 절이 없는 글\n")
    }

    // ── 규칙 1 · 2 와 고침 1 의 5 · 7 — 절 ────────────────

    @Test
    fun `정리 글에 없는 절 제목은 꼴이 어긋남이고 까닭에 그 제목이 있다`() {
        assertMalformed(validWith("### 3. 인터럽트\n", "### 3. 인터럽트와 예외\n"), StudyContentProblem.UNKNOWN_SECTION_TITLE, "3. 인터럽트와 예외")
    }

    @Test
    fun `정리 글의 코드 울타리 안의 샵 둘 줄은 절이 아니다`() {
        assertMalformed(validWith("### 3. 인터럽트\n", "### 울타리 안의 제목\n"), StudyContentProblem.UNKNOWN_SECTION_TITLE, "울타리 안의 제목")
    }

    @Test
    fun `부모 표기의 부모 아래에 그 제목이 없으면 정리 글에 없는 절이다`() {
        assertMalformed(validWith("### 2. 모드 전환 > 정리\n", "### 3. 인터럽트 > 정리\n"),
            StudyContentProblem.UNKNOWN_SECTION_TITLE, "3. 인터럽트 > 정리")
    }

    @Test
    fun `같은 제목이 둘인데 부모를 적지 않으면 꼴이 어긋남이다`() {
        assertMalformed(validWith("### 2. 모드 전환 > 정리\n", "### 정리\n"), StudyContentProblem.AMBIGUOUS_SECTION_TITLE, "정리")
    }

    @Test
    fun `제목만 있고 본문이 없는 절은 적을 수 없다`() {
        assertMalformed(validWith("### 2. 모드 전환 > 정리\n", "### 4. 묶음\n"), StudyContentProblem.EMPTY_SECTION, "4. 묶음")
    }

    @Test
    fun `같은 절을 두 번 적으면 꼴이 어긋남이다`() {
        assertMalformed(validWith("- 퀴즈: N1\n", "- 퀴즈: N1\n\n### 1. 두 모드\n- 읽기 전 질문: 다시 묻는다.\n"),
            StudyContentProblem.DUPLICATE_SECTION, "1. 두 모드")
    }

    @Test
    fun `읽기 전 질문이 없는 절은 꼴이 어긋남이다`() {
        assertMalformed(validWith("- 읽기 전 질문: $PRE_READING_THREE\n", ""), StudyContentProblem.MISSING_PRE_READING_QUESTION, "3. 인터럽트")
    }

    // ── 규칙 3 과 고침 1 의 7 — 질문의 자리 ──────────────────

    @Test
    fun `질문 파일에 없는 번호는 꼴이 어긋남이고 까닭에 그 이름이 있다`() {
        assertMalformed(withBlocksFor(validWith("- 퀴즈: Q1, Q2\n", "- 퀴즈: Q1, Q2, Q9\n"), "Q9"), StudyContentProblem.UNKNOWN_QUESTION_NUMBER, "Q9")
    }

    @Test
    fun `새 질문 절에 정의가 없는 N 질문은 꼴이 어긋남이다`() {
        assertMalformed(withBlocksFor(validWith("- 퀴즈: N1\n", "- 퀴즈: N1, N2\n"), "N2"), StudyContentProblem.UNDEFINED_NEW_QUESTION, "N2")
    }

    @Test
    fun `한 퀴즈 줄에 같은 질문이 둘이면 꼴이 어긋남이다`() {
        assertMalformed(validWith("- 퀴즈: Q1, Q2\n", "- 퀴즈: Q1, Q2, Q1\n"), StudyContentProblem.REPEATED_QUESTION_IN_LINE, "Q1")
    }

    @Test
    fun `한 질문이 절과 통합 두 곳에 속하면 꼴이 어긋남이다`() {
        assertMalformed(validWith("- 퀴즈: Q3, Q4\n", "- 퀴즈: Q2, Q3, Q4\n"), StudyContentProblem.QUESTION_IN_TWO_PLACES, "Q2")
    }

    @Test
    fun `한 질문이 두 절에 속해도 꼴이 어긋남이다`() {
        assertMalformed(validWith("- 퀴즈: N1\n", "- 퀴즈: N1, Q1\n"), StudyContentProblem.QUESTION_IN_TWO_PLACES, "Q1")
    }

    @Test
    fun `어느 절에도 통합에도 속하지 않은 기존 질문이 있으면 꼴이 어긋남이다`() {
        // Q4 의 블록까지 지운다 — 속하지 않는 질문의 블록(다른 갈래)이 남지 않게
        val study = VALID_STUDY.replace("- 퀴즈: Q3, Q4\n", "- 퀴즈: Q3\n")
            .replace("\n### Q4\n1. 힌트 Q4-1\n2. 힌트 Q4-2\n3. 힌트 Q4-3\n", "\n")
            .replace("\n### Q4\n- 요소 Q4-1.\n- 요소 Q4-2.\n", "\n")
            .replace("\n\n### Q4\n- 바꾼 Q4-1\n", "\n")
        assertFalse(study.contains("Q4"), "준비: Q4 를 다 지우지 못했다")
        assertMalformed(study, StudyContentProblem.UNASSIGNED_QUESTION, "Q4")
    }

    @Test
    fun `쓰이지 않는 새 질문의 정의는 꼴이 어긋남이다`() {
        assertMalformed(validWith("- $NEW_QUESTION_TEXT\n", "- $NEW_QUESTION_TEXT\n- N2. (개념) 아무 절에도 없는 질문\n"),
            StudyContentProblem.UNUSED_NEW_QUESTION, "N2")
    }

    @Test
    fun `속하지 않는 질문의 힌트 블록은 꼴이 어긋남이다`() {
        assertMalformed(validWith("## 힌트\n\n", "## 힌트\n\n### N5\n1. 힌트 N5-1\n2. 힌트 N5-2\n3. 힌트 N5-3\n\n"),
            StudyContentProblem.STRAY_QUESTION_BLOCK, "N5")
    }

    // ── 규칙 4 — 개수와 번호 ─────────────────────────────

    @Test
    fun `힌트가 둘이면 꼴이 어긋남이다`() {
        assertMalformed(validWith("3. 힌트 Q1-3\n", ""), StudyContentProblem.HINT_COUNT, "Q1")
    }

    @Test
    fun `힌트가 넷이면 꼴이 어긋남이다`() {
        assertMalformed(validWith("3. 힌트 N1-3\n", "3. 힌트 N1-3\n4. 힌트 N1-4\n"), StudyContentProblem.HINT_COUNT, "N1")
    }

    @Test
    fun `힌트의 번호가 1 2 3 이 아니면 꼴이 어긋남이다`() {
        assertMalformed(validWith("3. 힌트 Q2-3\n", "2. 힌트 Q2-3\n"), StudyContentProblem.HINT_NUMBERING, "Q2")
    }

    @Test
    fun `정답의 요소가 1줄이면 꼴이 어긋남이다`() {
        assertMalformed(validWith("- 요소 Q1-2.\n", ""), StudyContentProblem.ANSWER_ELEMENT_COUNT, "Q1")
    }

    @Test
    fun `정답의 요소가 7줄이면 꼴이 어긋남이다`() {
        assertMalformed(validWith("- 요소 Q2-6.\n", "- 요소 Q2-6.\n- 요소 Q2-7.\n"), StudyContentProblem.ANSWER_ELEMENT_COUNT, "Q2")
    }

    @Test
    fun `바꾼 질문이 0줄이면 꼴이 어긋남이다`() {
        assertMalformed(validWith("### Q1\n- 바꾼 Q1-1\n\n", ""), StudyContentProblem.REPHRASED_QUESTION_COUNT, "Q1")
    }

    @Test
    fun `바꾼 질문이 4줄이면 꼴이 어긋남이다`() {
        assertMalformed(validWith("- 바꾼 Q2-3 — 답: 답 Q2-3\n", "- 바꾼 Q2-3 — 답: 답 Q2-3\n- 바꾼 Q2-4\n"),
            StudyContentProblem.REPHRASED_QUESTION_COUNT, "Q2")
    }

    // ── 규칙 5 와 고침 1 의 4 — 통합 ───────────────────────

    @Test
    fun `통합에 연결 쓰기가 없으면 꼴이 어긋남이다`() {
        assertMalformed(validWith("- 연결 쓰기: $CONNECTING\n", ""), StudyContentProblem.MISSING_CONNECTING_QUESTION)
    }

    @Test
    fun `연결 쓰기가 셋이면 꼴이 어긋남이다`() {
        assertMalformed(validWith("- 연결 쓰기: $CONNECTING\n", "- 연결 쓰기: $CONNECTING\n- 연결 쓰기: $CONNECTING_TWO\n- 연결 쓰기: 셋째.\n"),
            StudyContentProblem.CONNECTING_QUESTION_COUNT)
    }

    @Test
    fun `통합에 퀴즈가 없으면 꼴이 어긋남이다`() {
        // 통합의 Q3 · Q4 를 퀴즈가 없던 절로 옮긴다 — 빠진 질문 없음은 지킨다
        val moved = validWith("- 읽기 전 질문: $PRE_READING_TWO\n", "- 읽기 전 질문: $PRE_READING_TWO\n- 퀴즈: Q3, Q4\n")
        val withoutIntegrationQuiz = validWith("- 연결 쓰기: $CONNECTING\n- 퀴즈: Q3, Q4\n", "- 연결 쓰기: $CONNECTING\n", study = moved)
        assertMalformed(withoutIntegrationQuiz, StudyContentProblem.MISSING_INTEGRATION_QUIZ)
    }
}
