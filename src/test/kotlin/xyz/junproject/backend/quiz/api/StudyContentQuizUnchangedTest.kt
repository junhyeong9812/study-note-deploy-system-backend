package xyz.junproject.backend.quiz.api

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.mock.web.MockHttpServletResponse
import xyz.junproject.backend.quiz.QuizContent
import xyz.junproject.backend.quiz.QuizContent.TOPIC
import xyz.junproject.backend.quiz.QuizTestBed
import java.util.UUID

/**
 * 학습 콘텐츠 파일 `4-study.md` 가 생겨도 퀴즈는 그대로다 — 명세 "조각 2 의 계약" 불변식 "콘텐츠 파일이 생겨도 기존 질문의 해시 ·
 * 퀴즈 API 의 응답이 그대로다" · "꼴이 어긋난 주제는 콘텐츠가 없는 주제로 다룬다(화면은 지금 그대로)".
 * 같은 주제를 `4-study.md` 가 없는 시험대와 있는 시험대(바른 꼴 · 어긋난 꼴)에 두고 같은 요청의 응답을 견준다.
 */
class StudyContentQuizUnchangedTest {
    companion object {
        const val STUDY_PATH = "$TOPIC/4-study.md"

        /** 이 주제에 맞춘 바른 꼴의 학습 콘텐츠(고침 1 의 꼴 — 새 질문 N1 을 더한다 · 바꾼 질문 하나에 답) */
        val STUDY = """
            # $TOPIC — 학습

            ## 절

            ### 요약
            - 읽기 전 질문: 여러 일을 한 CPU 로 돌리려면 무엇을 나누겠는가?
            - 퀴즈: Q1, Q2, N1

            ## 새 질문

            - N1. (개념) 프로세스의 상태는 몇 가지인가?

            ## 힌트

            ### Q1
            1. 힌트 Q1-1
            2. 힌트 Q1-2
            3. 힌트 Q1-3

            ### Q2
            1. 힌트 Q2-1
            2. 힌트 Q2-2
            3. 힌트 Q2-3

            ### N1
            1. 힌트 N1-1
            2. 힌트 N1-2
            3. 힌트 N1-3

            ### Q3
            1. 힌트 Q3-1
            2. 힌트 Q3-2
            3. 힌트 Q3-3

            ## 정답의 요소

            ### Q1
            - 요소 Q1-1.
            - 요소 Q1-2.

            ### Q2
            - 요소 Q2-1.
            - 요소 Q2-2.

            ### N1
            - 요소 N1-1.
            - 요소 N1-2.

            ### Q3
            - 요소 Q3-1.
            - 요소 Q3-2.

            ## 바꾼 질문

            ### Q1
            - 바꾼 Q1-1

            ### Q2
            - 바꾼 Q2-1 — 답: 답 Q2-1

            ### N1
            - 바꾼 N1-1

            ### Q3
            - 바꾼 Q3-1

            ## 통합
            - 연결 쓰기: 프로세스와 스레드와 문맥 교환을 이어 설명하라.
            - 퀴즈: Q3
        """.trimIndent() + "\n"

        /** 꼴이 어긋난 학습 콘텐츠 — 옛 꼴의 이름 · 없는 절 · 없는 번호 · 힌트 둘 · 통합 없음 */
        val MALFORMED_STUDY = "# $TOPIC — 학습\n\n## 절\n\n### 없는 절\n- 퀴즈: 99, Q99\n\n## 힌트\n\n### 99\n1. 하나\n2. 둘\n"
    }

    private val beds = mutableListOf<QuizTestBed>()

    @AfterEach
    fun close() = beds.forEach { it.close() }

    /** 시험대 — [study] 가 있으면 지금 판(작업 트리와 판별 글 둘 다)에 `4-study.md` 를 둔다 */
    private fun bed(study: String?): QuizTestBed = QuizTestBed().also { bed ->
        beds += bed
        if (study != null) {
            bed.notes.current[STUDY_PATH] = study
            bed.notes.history[QuizContent.HEAD to STUDY_PATH] = study
        }
    }

    /** Set-Cookie 한 줄에서 `Expires=…` 속성만 뺀 것(이름=값 · 나머지 속성은 차례 그대로) */
    private fun withoutExpires(setCookieLine: String): String =
        setCookieLine.split(";").map { it.trim() }.filterNot { it.lowercase().startsWith("expires=") }.joinToString("; ")

    private fun assertSameResponse(expected: MockHttpServletResponse, actual: MockHttpServletResponse, what: String) {
        assertEquals(expected.status, actual.status, "$what: 상태가 다르다 — ${actual.getContentAsString(Charsets.UTF_8)}")
        assertEquals(expected.getContentAsString(Charsets.UTF_8), actual.getContentAsString(Charsets.UTF_8), "$what: 본문이 다르다")
        // 쿠키는 Expires 를 빼고 견준다 — Expires 는 실제 시계로 적혀 두 요청 사이에 초가 넘어가면 흔들린다(값 · Max-Age · 다른 속성은 그대로 견준다)
        assertEquals(expected.getHeaders("Set-Cookie").map(::withoutExpires), actual.getHeaders("Set-Cookie").map(::withoutExpires), "$what: 쿠키가 다르다")
    }

    @Suppress("UNCHECKED_CAST")
    private fun hashesOf(bed: QuizTestBed, response: MockHttpServletResponse): List<Any?> =
        (bed.data(response)["questions"] as List<Map<String, Any?>>).map { it["hash"] }

    private fun assertQuestionsUnchanged(study: String) {
        val without = bed(null)
        val with = bed(study)
        val expected = without.questions(TOPIC)
        val actual = with.questions(TOPIC)
        assertEquals(200, expected.status, expected.contentAsString)
        assertSameResponse(expected, actual, "질문 받기")
        assertEquals(QuizContent.processSplit.questions.map { it.hash }, hashesOf(with, actual), "기존 질문의 해시가 바뀌었다")
    }

    private fun assertAnswerUnchanged(study: String) {
        val without = bed(null)
        val with = bed(study)
        val attemptId = UUID.randomUUID().toString()
        val expected = without.submit(without.answerBody(number = 2, attemptId = attemptId))
        val actual = with.submit(with.answerBody(number = 2, attemptId = attemptId))
        assertEquals(200, expected.status, expected.contentAsString)
        assertSameResponse(expected, actual, "답 내기")
    }

    @Test
    fun `4-study 가 있는 주제와 없는 주제의 질문 응답이 해시까지 같다`() = assertQuestionsUnchanged(STUDY)

    @Test
    fun `4-study 가 있는 주제와 없는 주제의 답 내기 응답이 같다`() = assertAnswerUnchanged(STUDY)

    @Test
    fun `꼴이 어긋난 4-study 가 있어도 질문 응답이 해시까지 같다`() = assertQuestionsUnchanged(MALFORMED_STUDY)

    @Test
    fun `꼴이 어긋난 4-study 가 있어도 답 내기 응답이 같다`() = assertAnswerUnchanged(MALFORMED_STUDY)
}
