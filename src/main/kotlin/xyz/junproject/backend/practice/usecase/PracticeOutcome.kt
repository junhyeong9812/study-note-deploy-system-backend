package xyz.junproject.backend.practice.usecase

import xyz.junproject.backend.practice.domain.PracticeProblem

/** 실습 경로가 답하지 못한 까닭 — 응답의 `code` 는 이름의 소문자(HTTP 상태는 컨트롤러가 정한다) */
enum class PracticeRejection {
    OWNER_ONLY, INVALID_BODY, BODY_TOO_LARGE, INVALID_SUBMISSION, INVALID_PATH, INVALID_SUBMISSION_ID,
    PROBLEM_NOT_FOUND, PROBLEM_INVALID, LANGUAGE_NOT_SUPPORTED, NO_SUBMISSION, SUBMISSION_NOT_FOUND,
    CONTENT_UNAVAILABLE, STORAGE_UNAVAILABLE,
    RUNNER_UNAVAILABLE, RUNNER_BUSY, RUNNER_LIMIT_REACHED, RUNNER_TIMEOUT, PROBLEM_BROKEN,
    /** 의견의 길 — 줄 수 없는 판정 · 너무 큰 제출 · Claude 가 답하지 않은 까닭 · 쓸 수 없는 답 */
    NOT_REVIEWABLE, TOO_LARGE_FOR_REVIEW, CLAUDE_BUSY, CLAUDE_LIMIT, CLAUDE_DISABLED, CLAUDE_TIMEOUT, CLAUDE_UNAVAILABLE, REVIEW_MALFORMED;

    val code: String get() = name.lowercase()
}

sealed interface PracticeOutcome<out T> {
    data class Done<T>(val value: T) : PracticeOutcome<T>
    /** [detail] 은 주인에게만 보이는 까닭(꼴이 틀린 문제 · 제출 파일) — 제출의 내용 · 테스트 코드는 싣지 않는다 */
    data class Rejected(val reason: PracticeRejection, val detail: String? = null) : PracticeOutcome<Nothing>
}

/** 한 주제의 문제 목록 — [problems] 는 꼴을 통과한 것만 · 경로 순 */
class ProblemList(val topic: String, val contentSha: String, val problems: List<PracticeProblem>)

/** 채점의 결과 — [recorded] 가 거짓이면 기록하지 못했다(결과는 그대로 답한다 · 번호는 가리킬 줄이 없다) */
class SubmissionResult(val submission: PracticeSubmission, val recorded: Boolean)
