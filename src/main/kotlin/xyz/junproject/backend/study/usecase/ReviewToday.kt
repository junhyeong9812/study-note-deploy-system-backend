package xyz.junproject.backend.study.usecase

import xyz.junproject.backend.progress.domain.Grade
import xyz.junproject.backend.progress.domain.QuestionProgress
import xyz.junproject.backend.quiz.usecase.ProgressLoad
import java.util.UUID

/** 복습 항목의 채점 방식 — 요소 확정(학습 콘텐츠의 요소가 있는 질문) · 스스로 채점(그 밖) */
enum class ReviewMode { ELEMENTS, SELF }

/** 복습 항목의 상태 — 답 전 · 요소 확정 대기 · 스스로 채점 대기 · 오늘 끝냄 */
enum class ReviewItemState { ANSWER, CONFIRM, GRADE, DONE }

/**
 * 오늘의 복습 항목 하나(S4 — 꼴은 TESTING-study-review.md · [giveUpOnly] 는 고침 2). [variant] = 보인 바꾼 질문의 번호(0 부터 · self 는 늘 null) ·
 * [progress] = 지금의 일정(DONE 은 채점 뒤의 것). 상태마다의 칸: CONFIRM = [attemptId] · [elements] · [suggestion] /
 * GRADE = [attemptId] · [answerText] / DONE = [attemptId] · [answerText] · [grade] · [elements](elements) · [variantAnswer](바꾼 질문에 답이 있으면) ·
 * [myAnswer] = CONFIRM · GRADE · DONE 에서 그 시도에 쓴 글 그대로(고침 4 의 2 — 포기로 끝난 시도 · [giveUpOnly] 에는 없다)
 */
data class ReviewTodayItem(
    val topic: String,
    val number: Int,
    val questionHash: String,
    val text: String,
    val variant: Int?,
    val mode: ReviewMode,
    val progress: QuestionProgress,
    val state: ReviewItemState,
    val attemptId: UUID? = null,
    val elements: List<String>? = null,
    val suggestion: SuggestionView? = null,
    val answerText: String? = null,
    val grade: Grade? = null,
    val variantAnswer: String? = null,
    /** 풀 수 없게 된 채점 대기(고침 2 의 2 — 해시가 바뀜 · 판을 읽을 수 없음) — 포기로만 끝낸다(요소 · 정답 글 · 제안 없이) */
    val giveUpOnly: Boolean = false,
    val myAnswer: String? = null,
)

/**
 * 오늘의 복습 목록 — [items] = 끝내지 않은 것(다음 복습일 · 주제 · 번호의 차례) 뒤에 오늘 끝낸 것. [doneToday] = DONE 항목 수 ·
 * [remaining] = 아직 시작하지 않은 복습일 질문 가운데 상한([cap]) 밖으로 밀린 수. 계산에 넣지 못한 기록은 수로(위키의 오늘 복습할 것과 같은 뜻)
 */
data class ReviewToday(
    val progress: ProgressLoad,
    val items: List<ReviewTodayItem>,
    val doneToday: Int,
    val cap: Int,
    val remaining: Int,
    val truncated: Boolean,
    val missingTopics: Int,
    val unsplittableTopics: Int,
    val missingQuestions: Int,
    /** 같은 번호의 재전송에 돌려준 처음 결과(POST 만 — 아니면 null 이고 싣지 않는다) */
    val already: Boolean? = null,
) {
    companion object {
        fun empty(progress: ProgressLoad, cap: Int) = ReviewToday(progress, emptyList(), 0, cap, 0, false, 0, 0, 0)
    }
}

/** 새 절의 잠금(S4) — [pending] = 오늘 목록에서 끝내지 않은 항목 수 · null 이면 계산하지 못했다(잠그지 않는다) */
data class ReviewGate(val pending: Int?) {
    val locks: Boolean get() = (pending ?: 0) > 0
}

/**
 * 브라우저가 보낸 복습의 답 · 포기 — 검증 전의 값 그대로. [variant] 는 칸이 없거나 null 이면 null · [variantMalformed] = 0 이상의 정수도 null 도 아니었다 ·
 * [giveUp] 이면 [answer] 를 보지 않는다
 */
data class ReviewAnswerRequest(
    val attemptId: String?,
    val topic: String?,
    val question: String?,
    val questionHash: String?,
    val variant: Int?,
    val variantMalformed: Boolean,
    val answer: String?,
    val giveUp: Boolean,
)
