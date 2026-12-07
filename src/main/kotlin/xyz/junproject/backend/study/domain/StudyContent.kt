package xyz.junproject.backend.study.domain

/**
 * 주제 하나의 학습 콘텐츠(`4-study.md`)를 읽은 구조 — 절 단위 학습 프로세스 조각 2(S2) 의 계약.
 * 명세 `docs/cross-cutting/plans/2026-12-07/section-study-process/requirement-spec.md`(study-note 저장소) 의 "조각 2 의 계약".
 * [sections] 는 `4-study.md` 의 `## 절` 에 적힌 차례 그대로 · [integration] 은 `## 통합`.
 */
data class StudyContent(val sections: List<StudySection>, val integration: StudyIntegration)

/**
 * 적은 절 하나 — [sectionId] · [title] · [parentTitle] 은 같은 주제 정리 글(`2-summary.md`)을
 * [xyz.junproject.backend.content.domain.DocumentSections] 로 나눈 절의 `id` · `title` · `parentTitle` 그대로.
 * [questions] 는 `- 퀴즈:` 줄에 적힌 차례 그대로(없으면 빈 목록 — 예측 · 대조만 하는 절).
 */
data class StudySection(
    val sectionId: String,
    val title: String,
    val parentTitle: String?,
    val preReadingQuestion: String,
    val questions: List<StudyQuestion>,
)

/** `## 통합` — [connectingQuestion] 은 `- 연결 쓰기:` 의 글 · [questions] 는 `- 퀴즈:` 줄의 차례 그대로 */
data class StudyIntegration(val connectingQuestion: String, val questions: List<StudyQuestion>)

/**
 * 절이나 통합에 속한 질문 하나.
 * - [text]: 기존 질문은 [xyz.junproject.backend.quiz.domain.QuizSplitter] 가 쪼갠 그 질문의 글 그대로 · 새 질문은 `### ` 뒤의 머리 줄(`N1. (유형) <질문 한 줄>`).
 * - [hash]: [xyz.junproject.backend.quiz.domain.QuizSplitter.questionHash] 로 낸 [text] 의 해시(기존 질문은 퀴즈 API 의 해시와 같다).
 * - [answer]: 새 질문의 정답 글(머리 줄 아래 · 앞뒤 빈 줄을 뺀 것) · 기존 질문은 null(정답은 `3-answer.md` 에 있다).
 * - [hints]: 정확히 셋 · 파일의 차례 그대로(번호 `1. ` 을 뺀 글). [answerElements]: 2 ~ 6 · [rephrasedQuestions]: 1 ~ 3(`- ` 를 뺀 글).
 */
data class StudyQuestion(
    val reference: StudyQuestionReference,
    val text: String,
    val hash: String,
    val answer: String?,
    val hints: List<String>,
    val answerElements: List<String>,
    val rephrasedQuestions: List<String>,
)

/** 질문을 가리키는 것 — 기존 질문의 번호(`1-question.md`) 또는 새 질문의 이름(`N1`) */
sealed interface StudyQuestionReference {
    data class Existing(val number: Int) : StudyQuestionReference
    data class New(val label: String) : StudyQuestionReference
}

/** 읽은 결과 — 구조 또는 꼴이 어긋남(어느 규칙인지 + 사람이 읽을 까닭) */
sealed interface StudyContentReading {
    data class Read(val content: StudyContent) : StudyContentReading
    data class Malformed(val problem: StudyContentProblem, val reason: String) : StudyContentReading
}

/** 꼴이 어긋난 까닭의 갈래 — 명세 조각 2 의 규칙 번호를 괄호에 적는다 */
enum class StudyContentProblem {
    /** 빈 파일(공백뿐인 글 포함) */
    EMPTY,
    /** (규칙 1) 적은 절의 제목이 정리 글의 `##` · `###` 제목에 없다 */
    UNKNOWN_SECTION_TITLE,
    /** (규칙 1) 정리 글에 같은 제목이 둘 이상인데 `<부모 ## 제목> > <제목>` 으로 적지 않았다 */
    AMBIGUOUS_SECTION_TITLE,
    /** (규칙 2) 적은 절에 `- 읽기 전 질문:` 이 없다 */
    MISSING_PRE_READING_QUESTION,
    /** (규칙 3) `1-question.md` 에 없는 기존 질문 번호 */
    UNKNOWN_QUESTION_NUMBER,
    /** (규칙 3) `## 새 질문` 에 정의가 없는 `N<수>` */
    UNDEFINED_NEW_QUESTION,
    /** (규칙 3) 한 질문이 두 곳(절 · 통합)에 속한다 */
    QUESTION_IN_TWO_PLACES,
    /** (규칙 3) 어느 절에도 통합에도 속하지 않은 기존 질문이 있다 */
    UNASSIGNED_QUESTION,
    /** (규칙 4) 힌트가 정확히 셋이 아니다 */
    HINT_COUNT,
    /** (규칙 4) 정답의 요소가 2 ~ 6줄이 아니다 */
    ANSWER_ELEMENT_COUNT,
    /** (규칙 4) 바꾼 질문이 1 ~ 3줄이 아니다 */
    REPHRASED_QUESTION_COUNT,
    /** (규칙 5) `## 통합` 에 `- 연결 쓰기:` 가 없다(`## 통합` 자체가 없어도 이것) */
    MISSING_CONNECTING_QUESTION,
    /** (규칙 5) `## 통합` 에 `- 퀴즈:` 가 없거나 질문이 하나도 없다 */
    MISSING_INTEGRATION_QUIZ,
}
