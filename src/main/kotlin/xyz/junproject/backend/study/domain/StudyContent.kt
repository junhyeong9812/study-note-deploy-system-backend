package xyz.junproject.backend.study.domain

/**
 * 주제 하나의 학습 콘텐츠(`4-study.md`)를 읽은 구조 — 절 단위 학습 프로세스 조각 2(S2) 의 계약과 그 "고침 1".
 * 명세 `docs/cross-cutting/plans/2026-12-07/section-study-process/requirement-spec.md`(study-note 저장소).
 * [sections] 는 `4-study.md` 의 `## 절` 에 적힌 차례 그대로 · [integration] 은 `## 통합`.
 */
data class StudyContent(val sections: List<StudySection>, val integration: StudyIntegration)

/**
 * 적은 절 하나 — [sectionId] · [title] · [parentTitle] 은 같은 주제 정리 글(`2-summary.md` — 변천사 편은 `post.md`)을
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

/** `## 통합` — [connectingQuestions] 는 `- 연결 쓰기:` 줄들의 글(하나 또는 둘) · [questions] 는 `- 퀴즈:` 줄의 차례 그대로 */
data class StudyIntegration(val connectingQuestions: List<String>, val questions: List<StudyQuestion>)

/**
 * 절이나 통합에 속한 질문 하나.
 * - [text]: 기존 질문(`Q<번호>`)은 [xyz.junproject.backend.quiz.domain.QuizSplitter] 가 쪼갠 그 질문의 글 그대로 ·
 *   새 질문(`N<수>`)은 `## 새 질문` 의 줄에서 불릿 `- ` 를 뺀 글(`N1. (유형) <질문 한 줄>`).
 * - [hash]: [xyz.junproject.backend.quiz.domain.QuizSplitter.questionHash] 로 낸 [text] 의 해시(기존 질문은 퀴즈 API 의 해시와 같다).
 * - [hints]: 정확히 셋 · `1. ` `2. ` `3. ` 을 뺀 글 · 차례 그대로. [answerElements]: 2 ~ 6(`- ` 를 뺀 글) · [rephrasedQuestions]: 1 ~ 3.
 */
data class StudyQuestion(
    val reference: StudyQuestionReference,
    val text: String,
    val hash: String,
    val hints: List<String>,
    val answerElements: List<String>,
    val rephrasedQuestions: List<StudyRephrasedQuestion>,
)

/** 바꾼 질문 한 줄 — 줄 끝의 ` — 답: <한 줄>` 을 뗀 것이 [answer](없으면 null) · [text] 에는 답이 남지 않는다(복습 화면이 질문만 먼저 보여 준다) */
data class StudyRephrasedQuestion(val text: String, val answer: String?)

/** 질문을 가리키는 것 — 기존 질문 `Q<번호>`(`1-question.md` 의 번호) 또는 새 질문 `N<수>`(이름 그대로 — 예 `N1`) */
sealed interface StudyQuestionReference {
    data class Existing(val number: Int) : StudyQuestionReference
    data class New(val label: String) : StudyQuestionReference
}

/** 읽은 결과 — 구조 또는 꼴이 어긋남(처음 만난 어긋남 하나의 갈래 + 사람이 읽을 까닭) */
sealed interface StudyContentReading {
    data class Read(val content: StudyContent) : StudyContentReading
    data class Malformed(val problem: StudyContentProblem, val reason: String) : StudyContentReading
}

/**
 * 꼴이 어긋난 까닭의 갈래 — 검사기와 같이 보는 것(고침 1 의 1 ~ 7 과 H1). 머리말 · 깨진 링크 · 빈 불릿 · 울타리의 언어 태그는 보지 않는다(검사기만).
 * 글의 큰 꼴(H1 · `##` 의 이름 · 차례 · 빠짐)과 줄의 꼴(꼴이 아닌 줄 · 질문의 이름)은 내용의 규칙보다 먼저 본다.
 */
enum class StudyContentProblem {
    /** 빈 파일(공백뿐인 글 포함) */
    EMPTY,
    /** 첫 줄이 `# <폴더 경로> — 학습` 꼴이 아니다 */
    TITLE_FORM,
    /** `##` 의 이름이 `절` · `새 질문` · `힌트` · `정답의 요소` · `바꾼 질문` · `통합` 이 아니다 */
    UNKNOWN_PART,
    /** `##` 가 정해진 차례가 아니다(같은 `##` 두 번 포함) */
    PART_ORDER,
    /** 꼭 있어야 하는 `##`(새 질문 밖 전부)가 없다 */
    MISSING_PART,
    /** `## 절` 에 `###` 가 하나도 없다(고침 2 의 5) */
    EMPTY_SECTION_PART,
    /** `## 새 질문` 을 두었는데 목록이 없다(고침 2 의 4) */
    EMPTY_NEW_QUESTION_PART,
    /** 그 자리의 꼴이 아닌 줄(빈 줄은 괜찮다 · H1 과 첫 `##` 사이의 글 · 칸이 유니코드 공백뿐인 줄 · 학습 글의 코드 울타리 포함) */
    UNEXPECTED_LINE,
    /** 질문의 이름이 `Q<번호>` · `N<수>` 꼴이 아니다(옛 꼴 `3` · `### 3` 포함 · 수는 ASCII `[1-9][0-9]*` — `Q0` · `Q01` · 전각 숫자는 이름 오류) */
    QUESTION_NAME_FORM,
    /** 바꾼 질문의 답 구분자가 ` — 답: <글>` 이 아니다(뒤가 빔 · `—답:` · `- 답:` · `– 답:` · `(답:` 같은 변형 — 고침 2 의 6) */
    ANSWER_SEPARATOR_FORM,
    /** 질문 파일(`1-question.md`)이 쪼개지지 않는다 */
    UNSPLITTABLE_QUESTIONS,
    /** 적은 절의 제목이 정리 글의 `##` · `###` 제목에 없다(부모 표기의 부모 아래에 없을 때 포함) */
    UNKNOWN_SECTION_TITLE,
    /** 정리 글에 같은 제목이 둘 이상인데 `<부모 ## 제목> > <제목>` 으로 적지 않았다 */
    AMBIGUOUS_SECTION_TITLE,
    /** 그 절이 제목만 있고 본문이 없다(`DocumentSections.bodyOf` 가 빈 글) */
    EMPTY_SECTION,
    /** 같은 절을 두 번 적었다 */
    DUPLICATE_SECTION,
    /** 적은 절에 `- 읽기 전 질문:` 이 없다 */
    MISSING_PRE_READING_QUESTION,
    /** `1-question.md` 에 없는 `Q<번호>` */
    UNKNOWN_QUESTION_NUMBER,
    /** `## 새 질문` 에 정의가 없는 `N<수>` */
    UNDEFINED_NEW_QUESTION,
    /** 한 `- 퀴즈:` 줄에 같은 질문이 둘 */
    REPEATED_QUESTION_IN_LINE,
    /** 한 질문이 두 곳(절 · 통합)에 속한다 */
    QUESTION_IN_TWO_PLACES,
    /** 어느 절에도 통합에도 속하지 않은 기존 질문이 있다 */
    UNASSIGNED_QUESTION,
    /** `## 새 질문` 에 정의했지만 어느 절에도 통합에도 쓰이지 않는다 */
    UNUSED_NEW_QUESTION,
    /** `## 힌트` · `## 정답의 요소` · `## 바꾼 질문` 에 절 · 통합에 속하지 않는 질문의 블록이 있다 */
    STRAY_QUESTION_BLOCK,
    /** 힌트가 정확히 셋이 아니다 */
    HINT_COUNT,
    /** 힌트의 번호가 차례로 `1.` `2.` `3.` 이 아니다 */
    HINT_NUMBERING,
    /** 정답의 요소가 2 ~ 6줄이 아니다 */
    ANSWER_ELEMENT_COUNT,
    /** 바꾼 질문이 1 ~ 3줄이 아니다 */
    REPHRASED_QUESTION_COUNT,
    /** `## 통합` 에 `- 연결 쓰기:` 가 없다 */
    MISSING_CONNECTING_QUESTION,
    /** `- 연결 쓰기:` 가 셋 이상이다 */
    CONNECTING_QUESTION_COUNT,
    /** `## 통합` 에 `- 퀴즈:` 가 없거나 질문이 하나도 없다 */
    MISSING_INTEGRATION_QUIZ,
}
