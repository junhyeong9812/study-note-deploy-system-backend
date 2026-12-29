package xyz.junproject.backend.progress.usecase

import xyz.junproject.backend.progress.domain.AccountStatus
import xyz.junproject.backend.progress.domain.Grade
import xyz.junproject.backend.progress.domain.ReviewedAttempt
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

data class Visitor(val id: Long, val lastVisitOn: LocalDate)

// ── 계정(GitHub 로그인)의 기록 주인과 세션 ──────────────────────

/** 세션 토큰으로 찾은 것 — [visitor] 는 그 계정의 기록 주인. [githubLogin] 은 표시용(없으면 null) · [status] 는 읽은 때의 계정의 상태 */
data class SessionVisitor(val visitor: Visitor, val accountId: Long, val githubId: Long, val githubLogin: String?, val expiresAt: Instant, val status: AccountStatus)

/** 계정 한 줄 — [appliedAt] = 줄이 생긴 때(신청 시각) · [lastLoginAt] 은 로그인한 적이 없으면 신청 시각과 같다 */
data class AccountRow(
    val id: Long, val githubId: Long, val githubLogin: String?, val status: AccountStatus,
    val appliedAt: Instant, val statusChangedAt: Instant?, val lastLoginAt: Instant,
)

/** 허용 목록에 없는 계정이 로그인하려 할 때 계정 줄을 본 결과 */
sealed interface AccountApplication {
    /** 줄이 이미 있다 */
    data class Known(val status: AccountStatus) : AccountApplication
    /** 신청 줄을 새로 만들었다 — [pendingCount] 는 넣은 뒤의 대기 수 */
    data class Received(val pendingCount: Int) : AccountApplication
    /** 줄이 없고, 상한에 닿아 만들지 않았다 */
    data object NotReceived : AccountApplication
    /** 줄이 있었지만 보는 사이 지워졌다(탈퇴 · 삭제) — 되살리지 않는다 */
    data object Removed : AccountApplication
}

/** 어드민의 목록 — [pendingCount] 는 상한이 세는 수(허용 목록의 계정은 빠진다) · [truncated] = 줄이 더 있다 */
data class AccountListing(val accounts: List<AccountRow>, val pendingCount: Int, val truncated: Boolean)

/** 어드민의 바꾸기 · 삭제를 거절한 까닭 — [word] 는 응답의 낱말 */
enum class AccountRefusal(val word: String) {
    NOT_FOUND("account_not_found"), ALLOWED_BY_CONFIGURATION("allowed_by_configuration"),
    TRANSITION_NOT_ALLOWED("transition_not_allowed"), STATUS_CHANGED("status_changed"),
}

sealed interface AccountEdit {
    /** [account] = 바꾼 뒤의 줄(삭제면 지우기 전의 줄) */
    data class Done(val account: AccountRow) : AccountEdit
    data class Refused(val reason: AccountRefusal) : AccountEdit
}

/**
 * 로그인 한 번의 합치기에 드는 것. [anonymousTokenHash] = 브라우저가 내민 익명 토큰의 해시(합치기의 원천 — 없으면 null) ·
 * [previousSessionHash] = 내민 세션 토큰의 해시(그 세션을 지운다 — 없으면 null) · [sessionHash] = 새로 만든 세션 토큰의 해시
 */
data class AccountLogin(
    val githubId: Long,
    val githubLogin: String?,
    val anonymousTokenHash: String?,
    val previousSessionHash: String?,
    val sessionHash: String,
    val sessionExpiresAt: Instant,
    val now: Instant,
    val today: LocalDate,
)

/** 겹친 단계 학습 단위 가운데 지운 수 — 브라우저의 기록 쪽([source]) · 계정의 기록 쪽([target]) */
data class DroppedUnits(val source: Int, val target: Int)

/**
 * 합치기의 결과 — [adopted] = 브라우저의 방문자 줄이 그대로 계정의 기록 주인이 됨(줄을 옮기지 않는다) ·
 * [moved] = 표마다 옮긴 줄의 수 · [dropped] = 단위의 갈래마다 지운 수
 */
data class AccountMergeResult(val visitorId: Long, val adopted: Boolean, val moved: Map<String, Int>, val dropped: Map<String, DroppedUnits>)

/** 브라우저가 낸 답 — attemptId 는 브라우저가 시도마다 만든 고유 번호(같은 번호의 제출은 한 줄) */
data class AnswerSubmission(
    val attemptId: UUID,
    val topicPath: String,
    val questionNumber: Int,
    val answer: String,
    val contentSha: String,
    val questionHash: String,
)

/** 질문 하나의 지난 답을 다시 볼 때 본문을 읽는 수 — 바뀌기 전 질문의 답까지 합쳐 센다 */
const val QUESTION_ANSWERS = 100

/** 저장된 시도 + 그 채점(없으면 null) */
data class StoredAttempt(
    val attemptId: UUID,
    val topicPath: String,
    val questionNumber: Int,
    val answer: String,
    val contentSha: String,
    val questionHash: String,
    val submittedAt: Instant,
    val grade: Grade?,
    val gradedAt: Instant?,
)

/**
 * 상태 계산용 시도 한 줄 — 쓴 답의 본문은 싣지 않는다(명세 16). 본문은 질문 하나 단위로만 읽는다(03b).
 */
data class AttemptSummary(
    val attemptId: UUID,
    val topicPath: String,
    val questionNumber: Int,
    val contentSha: String,
    val questionHash: String,
    val submittedAt: Instant,
    val grade: Grade?,
    val gradedAt: Instant?,
    /** 학습 흐름에서 도움을 받은 시도인가(S3b 고침 1 의 16 — 힌트를 씀 · 포기 · 둘째 시도). 위키의 시도는 늘 거짓 */
    val assisted: Boolean = false,
) {
    /** 복습 단계 계산([xyz.junproject.backend.progress.domain.ReviewSchedule.progressOf])에 넘기는 꼴 */
    fun reviewed(): ReviewedAttempt = ReviewedAttempt(submittedAt, grade, assisted)
}

/**
 * 질문 하나(주제 · 번호 · 질문 해시)로 접은 시도 — 본문 없이. 학습 경로의 상태 계산이 쓴다(줄 수가 시도의 수가 아니라 푼 질문의 수에 묶인다).
 * [lastGrade] = 채점된 시도 가운데 가장 나중에 낸 것(낸 시각, 같으면 시도 번호의 차례 — 복습 계산과 같은 차례)의 등급, 채점된 시도가 없으면 null.
 * [lastSubmittedAt] = 그 묶음에서 가장 늦게 낸 시각
 */
data class QuestionAttempts(
    val topicPath: String,
    val questionNumber: Int,
    val questionHash: String,
    val attempts: Int,
    val lastGrade: Grade?,
    val lastSubmittedAt: Instant,
)

/**
 * [question] 과 그 마지막 채점([QuestionAttempts.lastGrade])을 고른 시도의 낸 시각 — 채점된 시도 가운데 가장 늦게 낸 시각이라
 * 뒤의 채점 전 시도는 옮기지 않는다([QuestionAttempts.lastSubmittedAt] 은 채점 전 시도까지 본다). 채점된 시도가 없으면 null. 히스토리의 끝낸 날이 쓴다
 */
data class GradedQuestionAttempts(val question: QuestionAttempts, val lastGradedSubmittedAt: Instant?) {
    companion object {
        /** 같은 낸 시각의 시도를 가르는 차례 — 시도 번호의 글자 차례(PostgreSQL 의 uuid 차례 — 바이트를 부호 없이 견준다. [UUID.compareTo] 는 부호 있게 견줘 다르다) */
        private val SUBMITTED_ORDER = compareBy<AttemptSummary>({ it.submittedAt }, { it.attemptId.toString() })

        /**
         * 이미 읽은 시도를 메모리에서 질문 하나(주제 · 번호 · 해시)로 접는다 — 저장소의 접기([ProgressRecords.gradedQuestionAttemptsOf] ·
         * `ProgressStore.QUESTION_ATTEMPTS`)와 같은 규칙: [QuestionAttempts.attempts] = 줄 수 · [QuestionAttempts.lastGrade] = 채점된 시도 가운데
         * (낸 시각, 시도 번호)의 차례로 마지막인 것(`ORDER BY submitted_at DESC, attempt_id DESC` 의 첫 줄)의 등급 · [QuestionAttempts.lastSubmittedAt] =
         * 가장 늦은 낸 시각 · [lastGradedSubmittedAt] = 그 마지막 채점된 시도의 낸 시각. [attempts] 는 시도를 읽는 길이 돌려준 보이는 시도여야 한다
         * (저장소의 접기와 같은 조건 — 학습 흐름의 확정 전 시도 · 채점 없는 복습 시도가 빠진 것). 돌려주는 차례는 주제 · 번호 · 해시(글자 차례).
         * 한 번 읽은 기록에서 끝냄의 판정과 보고의 수치를 함께 셀 때 쓴다(T6a ②)
         */
        fun foldOf(attempts: List<AttemptSummary>): List<GradedQuestionAttempts> =
            attempts.groupBy { Triple(it.topicPath, it.questionNumber, it.questionHash) }.map { (key, group) ->
                val lastGraded = group.filter { it.grade != null }.maxWithOrNull(SUBMITTED_ORDER)
                GradedQuestionAttempts(
                    QuestionAttempts(key.first, key.second, key.third, group.size, lastGraded?.grade, group.maxOf { it.submittedAt }),
                    lastGraded?.submittedAt,
                )
            }.sortedWith(compareBy({ it.question.topicPath }, { it.question.questionNumber }, { it.question.questionHash }))
    }
}

/** 한국 날짜 하루 · 주제 하나에 낸 시도의 수 — [answered] = 낸 시도(채점 전 · 옛 판도), [correct] = 그 가운데 채점이 맞음인 것(낸 날에 센다) */
data class TopicDayAttempts(val day: LocalDate, val topicPath: String, val answered: Int, val correct: Int)

/** 지금 "읽음"인 주제 하나 — 그 주제의 가장 나중의 표시가 읽음이고 [markedAt] 은 그 표시의 시각 */
data class ReadingMark(val topicPath: String, val markedAt: Instant)

/** 읽음 표시를 넣은 결과 */
sealed interface ReadingMarkWrite {
    /** 새 줄을 넣음 — [markedAt] 은 넣은 표시의 시각 */
    data class Saved(val markedAt: Instant) : ReadingMarkWrite
    /** 가장 나중의 상태가 이미 그 상태 — 넣지 않음. [markedAt] 은 그 상태를 만든 표시의 시각(표시가 없는 "안 읽음"이면 null) */
    data class Unchanged(val markedAt: Instant?) : ReadingMarkWrite
    /** 그날의 표시가 상한에 닿음 — 넣지 않음 */
    data object DailyLimitReached : ReadingMarkWrite
}

/** 채점 의견을 쓴 모델 — 로컬 모델 · Claude(넘김). 표 · 응답에는 [word] */
enum class OpinionSource(val word: String) { LOCAL("local"), CLAUDE("claude") }

/**
 * 시도 하나의 채점 의견(⑩ S4 조각 3) — 모델이 쓴 참고 글이다(채점이 아니다 — 진행 · 끝냄은 [Grade] 의 채점만 본다).
 * [text] = 모델의 출력 전체(마지막의 채점 줄 포함), [suggestedGrade] = 마지막 줄이 정해진 꼴일 때만
 */
data class QuizOpinion(val attemptId: UUID, val text: String, val suggestedGrade: Grade?, val source: OpinionSource, val createdAt: Instant)

/** 대조의 갈래(단계 학습 S3a) — 표 · 응답에는 이름 그대로 */
enum class ContrastVerdict { SAME, SAME_DIRECTION, DIFFERENT }

/** 예측 한 줄(단계 학습 S3a) — [studySha] 는 그 요청이 읽은 글 저장소의 판(기록용) · [text] 는 학습자의 글(로그에 남기지 않는다) */
data class StudyPrediction(
    val predictionId: UUID,
    val topicPath: String,
    val sectionId: String,
    val studySha: String,
    val text: String,
    val submittedAt: Instant,
)

/** 대조 한 줄(단계 학습 S3a) — [explanation] 은 갈래가 [ContrastVerdict.DIFFERENT] 일 때만 있다 */
data class StudyContrast(
    val contrastId: UUID,
    val topicPath: String,
    val sectionId: String,
    val verdict: ContrastVerdict,
    val explanation: String?,
    val submittedAt: Instant,
)

/**
 * 한 방문자 · 한 주제의 학습 기록 — 절의 상태는 이것과 지금 판의 글로 계산한다.
 * 예측 · 대조(S3a)와 인출의 기록(S3b — 힌트 · 학습 시도 · 요소 확인 · 연결 쓰기). 인출의 기록은 학습 흐름(`round = 'learn'`)의 것만
 */
data class StudyTopicRecords(
    val predictions: List<StudyPrediction>,
    val contrasts: List<StudyContrast>,
    val hints: List<StudyHint> = emptyList(),
    val attempts: List<StudyAttemptRecord> = emptyList(),
    val checks: List<StudyElementCheck> = emptyList(),
    val connections: List<StudyConnection> = emptyList(),
) {
    companion object {
        val EMPTY = StudyTopicRecords(emptyList(), emptyList())
    }
}

// ── 인출(S3b)의 기록 ───────────────────────────────────────

/** 학습 시도의 갈래 — 답 · 포기(표에는 이름 그대로) */
enum class StudyAttemptKind { ANSWER, GIVE_UP }

/**
 * 학습 흐름의 시도 하나(`study_attempt` + 그 `quiz_attempt` · `quiz_grade`). [answer] 는 학습자의 글(로그에 남기지 않는다) ·
 * [studySha] 는 그 시도가 읽은 글 저장소의 판(확정은 그 판의 요소로) · [elementCount] 는 그때 그 질문의 요소 수(옛 판을 읽지 못할 때 견준다 — 없으면 null)
 */
data class StudyAttemptRecord(
    val attemptId: UUID,
    val topicPath: String,
    val questionNumber: Int,
    val answer: String,
    val kind: StudyAttemptKind,
    val ordinal: Int,
    val hintsUsed: Int,
    val studySha: String,
    val elementCount: Int?,
    val submittedAt: Instant,
    val grade: Grade?,
    val gradedAt: Instant?,
)

/** 연 힌트 한 칸 — [draft] 는 그 칸을 열 때 쓴 초안(학습자의 글) */
data class StudyHint(val hintId: UUID, val topicPath: String, val questionNumber: Int, val slot: Int, val draft: String, val openedAt: Instant)

/** 요소 확인을 낸 쪽 — 표에는 [word] */
enum class ElementCheckSource(val word: String) { CLAUDE("claude"), LEARNER("learner") }

/**
 * 요소 하나의 확인 — Claude 의 제안 또는 학습자의 확정. [elementNo] 0 은 표지 줄이다:
 * Claude 쪽은 제안의 실패(present 없음) · 학습자 쪽은 RETRY 에서의 포기(그 첫 시도에 — 새 시도 줄 없이 끝낸다)
 */
data class StudyElementCheck(
    val attemptId: UUID,
    val source: ElementCheckSource,
    val elementNo: Int,
    val present: Boolean?,
    val quote: String?,
    val createdAt: Instant,
)

/** 통합의 연결 쓰기 한 칸 */
data class StudyConnection(val connectionId: UUID, val topicPath: String, val slot: Int, val text: String, val submittedAt: Instant)

/**
 * 그 번호의 줄의 주인 — 방문자 · 주제 · 질문 번호(연결 쓰기는 null) · 학습 흐름(`round = 'learn'`)의 시도인가(시도 번호만 — 위키 · 복습의 시도는 거짓) ·
 * 복습 화면의 시도인가(S4 — `review_attempt` 가 있다)
 */
data class StudyRowOwner(val visitorId: Long, val topicPath: String, val questionNumber: Int?, val study: Boolean = true, val review: Boolean = false)

/** 하루 상한을 세는 것 — 힌트 칸 · 시도(위키 · 학습 함께 — `quiz_attempt`) · 확정한 학습 시도 · 연결 쓰기의 줄 */
enum class StudyDailyCount { HINTS, ATTEMPTS, CONFIRMATIONS, CONNECTIONS }

/** 넣을 학습 시도 — `quiz_attempt`([submission]) + `study_attempt` 를 함께. [grade] 가 있으면 `quiz_grade` 도(포기의 틀림) */
data class NewStudyAttempt(
    val submission: AnswerSubmission,
    val kind: StudyAttemptKind,
    val ordinal: Int,
    val hintsUsed: Int,
    val elementCount: Int,
    val submittedAt: Instant,
    val grade: Grade?,
)

/**
 * 인출(S3b)의 쓰기 묶음 하나 — 방문자 줄을 잠근(FOR UPDATE) 트랜잭션 안의 읽기 · 넣기. 같은 방문자의 인출 쓰기는 여기서 한 줄로 선다.
 * 판정(지금 상태 · 하루 상한)은 부르는 쪽이 이것으로 읽어 한다. 넣기만 한다(고치거나 지우는 SQL 이 없다) — 예외면 묶음 전체가 되돌려진다
 */
interface StudyRetrieveSession {
    /** 잠금 아래에서 읽은 그 주제의 기록(넣은 뒤에 다시 부르면 넣은 것까지) */
    fun records(): StudyTopicRecords
    fun attemptOwner(attemptId: UUID): StudyRowOwner?
    fun hintOwner(hintId: UUID): StudyRowOwner?
    fun connectionOwner(connectionId: UUID): StudyRowOwner?
    /** 이 방문자가 [dayStart, dayEnd) 에 남긴 수 */
    fun count(what: StudyDailyCount, dayStart: Instant, dayEnd: Instant): Int
    fun insertHint(hint: StudyHint)
    fun insertAttempt(attempt: NewStudyAttempt)
    /** 요소 확인 줄들 — 같은 (시도, 쪽, 번호)가 이미 있으면 그 줄은 넣지 않는다(처음 것이 남는다). 넣은 줄의 수 */
    fun insertChecks(checks: List<StudyElementCheck>): Int
    fun insertGrade(attemptId: UUID, grade: Grade, gradedAt: Instant)
    fun insertConnections(connections: List<StudyConnection>)
    /** 이 방문자의 복습 기록(S4 — [ReviewRecords]) — 잠금 아래에서 읽은 것. 기본(복습의 기록을 두지 않는 저장소): 없음 */
    fun reviewRecords(dayStart: Instant, dayEnd: Instant): ReviewRecords = ReviewRecords.EMPTY
    /** 복습 시도를 넣는다(S4) — `quiz_attempt` + `review_attempt`(+ 단계 주제면 `study_attempt` 의 `round='review'` · + [NewReviewAttempt.grade] 면 채점) */
    fun insertReviewAttempt(attempt: NewReviewAttempt): Unit =
        throw org.springframework.dao.DataAccessResourceFailureException("this progress store keeps no review records")
    /**
     * 채점 대기 복습 시도의 포기(S4 고침 2 의 3) — 그 시도에 틀림을 채점하고 포기 요청의 번호([giveUpId])를 그 시도의 `review_attempt.give_up_id` 에 남긴다
     * (같은 번호의 재전송을 알아본다 · 번호는 겹치지 않는다 — 겹치면 키 위반)
     */
    fun giveUpReviewAttempt(attemptId: UUID, giveUpId: UUID, gradedAt: Instant): Unit =
        throw org.springframework.dao.DataAccessResourceFailureException("this progress store keeps no review records")
    /** 그 포기 번호를 남긴 복습 시도의 주인(S4 고침 2 의 3 — 없으면 null) — `review = true` · `study = false` */
    fun reviewGiveUpOwner(giveUpId: UUID): StudyRowOwner? = null
    /** 그 질문의 보이는 시도(낸 시각의 차례 · 본문 없이) — 잠금 아래에서 복습일인가를 다시 판정한다(S4 고침 2 의 4) */
    fun questionAttempts(topicPath: String, questionNumber: Int): List<AttemptSummary> =
        throw org.springframework.dao.DataAccessResourceFailureException("this progress store keeps no review records")
    /**
     * 보고 한 줄을 이 묶음 안에서 넣는다(T6a ①) — savepoint 안에서: 넣기가 실패해도 묶음은 살아 있고 [TopicReportWrite.Failed] 를 돌려준다.
     * savepoint 를 만들거나 되돌리지 못하면(묶음을 이어 쓸 수 없다) DataAccessException 을 던진다 — 묶음 전체가 실패한다.
     * 기본(보고를 두지 않는 저장소): 실패
     */
    fun insertTopicReport(report: TopicReport): TopicReportWrite = TopicReportWrite.Failed("NoTopicReportStore")
}

// ── 오늘의 복습(S4)의 기록 ────────────────────────────────────

/** 복습의 질문 하나 — 주제 · 번호 · 질문 해시(원래 질문의 것 — 바꾼 질문으로 답해도) */
data class ReviewQuestionKey(val topicPath: String, val questionNumber: Int, val questionHash: String)

/**
 * 복습 화면에서 낸 시도 하나(`review_attempt` + 그 `quiz_attempt` · `quiz_grade`). [variant] = 보인 바꾼 질문의 번호(0 부터 · null 이면 원래 질문) ·
 * [staged] = 단계 주제의 시도(`study_attempt` 의 `round='review'` 가 있다 — 요소 확정으로 채점) · [elementCount] = 그때 그 질문의 요소 수 ·
 * [answer] 는 학습자의 글(로그에 남기지 않는다) · [contentSha] 는 그 시도가 읽은 판
 */
data class ReviewAttemptRecord(
    val attemptId: UUID,
    val topicPath: String,
    val questionNumber: Int,
    val questionHash: String,
    val answer: String,
    val contentSha: String,
    val variant: Int?,
    val submittedAt: Instant,
    val grade: Grade?,
    val gradedAt: Instant?,
    val staged: Boolean,
    val elementCount: Int?,
    /** 채점 대기 중 포기한 요청의 번호(S4 고침 2 의 3 — 없으면 null) */
    val giveUpId: UUID? = null,
) {
    val key: ReviewQuestionKey get() = ReviewQuestionKey(topicPath, questionNumber, questionHash)
}

/**
 * 한 방문자의 복습 기록 — [attempts] = 그날([dayStart, dayEnd))에 낸 것 · 그날 채점된 것 · 아직 채점이 없는 것(낸 시각의 차례 — S4 고침 2 의 1) ·
 * [checks] = 그 시도들의 요소 확인 · [gradedCounts] = 질문마다 채점된 복습 시도의 수(바꾼 질문을 돌리는 차례)
 */
data class ReviewRecords(val attempts: List<ReviewAttemptRecord>, val checks: List<StudyElementCheck>, val gradedCounts: Map<ReviewQuestionKey, Int>) {
    companion object {
        val EMPTY = ReviewRecords(emptyList(), emptyList(), emptyMap())
    }
}

/**
 * 넣을 복습 시도 — `quiz_attempt`([submission] — 원래 질문의 번호 · 해시) + `review_attempt`([variant]).
 * [elementCount] 가 있으면 단계 주제의 시도라 `study_attempt(round='review', ordinal=1, hints_used=0)` 도 · [grade] 가 있으면 채점도(포기의 틀림)
 */
data class NewReviewAttempt(
    val submission: AnswerSubmission,
    val variant: Int?,
    val elementCount: Int?,
    val submittedAt: Instant,
    val grade: Grade?,
    /** 포기의 번호(S4 고침 3 의 3 — 답 전 포기는 그 시도 번호 자신을 `give_up_id` 에 남겨 번호의 종류를 안다) */
    val giveUpId: UUID? = null,
)

// ── 주제를 끝낼 때의 보고(T6a) ─────────────────────────────

/** 보고의 종류 — ① 단계 학습의 통합이 DONE 이 된 쓰기 · ② 단계 학습 콘텐츠가 없는 주제의 학습 경로 끝냄. 표 · 응답에는 [word] */
enum class TopicReportKind(val word: String) { STUDY_DONE("study_done"), PATH_COMPLETED("path_completed") }

/**
 * 보고 한 줄(표 `topic_report`) — 덧붙이기만 한다. [version] = 판(① `studyVersion` 8자 · ② 질문 집합의 지문 64자) · [contentSha] = 판단한 head ·
 * [metricsJson] = 수 · 시각 · 식별자만 담은 JSON(학습자의 글도 글 저장소의 글도 없다) · [createdAt] = 넣은 때
 */
data class TopicReport(
    val reportId: UUID,
    val topicPath: String,
    val kind: TopicReportKind,
    val version: String,
    val contentSha: String,
    val metricsJson: String,
    val createdAt: Instant,
)

/** 보고를 넣은 결과 — 던지지 않는다. 같은 (방문자, 주제, 종류, 판)이 이미 있으면 [Exists](처음 줄이 그대로) */
sealed interface TopicReportWrite {
    data object Saved : TopicReportWrite
    data object Exists : TopicReportWrite
    /** 넣기 전에 방문자 줄이 지워졌다(FK 위반) — ②에서만 */
    data object VisitorGone : TopicReportWrite
    /** [failure] = 예외의 클래스 이름만(문구에 값이 섞일 수 있어 싣지 않는다) */
    data class Failed(val failure: String) : TopicReportWrite
}

/** 저장된 예측 · 대조의 갈래 — 새로 넣음 · 같은 번호의 재전송(처음 결과) · 이미 낸 절(다른 번호 — 처음 것이 그대로) */
enum class StudyWriteResult { SAVED, REPLAYED, ALREADY }

/** 쓴 글의 총량이 상한에 닿아 새 글을 넣지 않음 — 넣던 트랜잭션은 되돌려진다. 저장소의 장애가 아니라 DataAccessException 이 아니다 */
class RecordFull : RuntimeException("record full")

/**
 * 예측 · 대조를 넣은 결과 — 판정의 차례: 같은 번호 → 남의 번호 → 이미 낸 절 → 지금 상태가 아님 → 그날의 상한 → 넣기.
 * 같은 번호는 같은 방문자 · 같은 주제 · 같은 절일 때만 처음 결과(지금의 기록)이고, 다른 주제 · 절이면 남의 번호와 같게 [IdTaken](고침 2 의 2)
 */
sealed interface StudyWrite {
    /** [records] = 그 뒤의 그 주제 기록(같은 트랜잭션에서 읽은 것) */
    data class Stored(val records: StudyTopicRecords, val result: StudyWriteResult) : StudyWrite
    /** 그 번호를 다른 방문자가 이미 씀 — 아무것도 넣지 않는다 */
    data object IdTaken : StudyWrite
    /** 그 절이 지금 그 단계가 아님(예측은 PREDICT · 대조는 CONTRAST) — 넣지 않는다 */
    data object NotCurrent : StudyWrite
    data object DailyLimitReached : StudyWrite
}

/**
 * 방문자 · 시도 · 채점 · 읽음 표시의 저장소. DB 오류는 예외(스프링의 DataAccessException)로 던진다 — "없음"과 "확인 불가"를 가른다.
 * 시도와 채점 · 읽음 표시는 덧붙이기만 한다(어느 줄도 고치지 않는다 — 지워지는 것은 방문자의 삭제에 딸려서뿐). 예외는 로그인의 합치기([mergeIntoAccount]) 하나다:
 * 기록 줄의 주인만 바꾸고, 두 쪽에 다 있는 단계 학습 단위의 오래된 쪽을 지운다.
 * 학습 흐름의 확정 전 시도(`study_attempt` 에 있고 채점이 없는 시도 — S3b 고침 1 의 3)와 채점 없는 복습 시도(`review_attempt` 에 있고 채점이 없는 시도 — S4 고침 1 의 3)는
 * 시도를 읽는 모든 길(상태 · 복습 · 다시 보기 · 끝냄 · 히스토리)에서 빠진다.
 * 세는 길(하루 상한 · 지울 수)과 시도 하나의 조회([findAttempt] · [recordGrade])는 그대로 본다. 학습 흐름(`round = 'learn'`)의 시도는 [AttemptSummary.assisted] 를 싣는다.
 */
interface ProgressRecords {
    /** 표 만들기 — 여러 번 · 두 자리가 동시에 돌아도 안전하다 */
    fun createSchema()
    /** 익명 토큰의 방문자 — 계정의 기록 주인은 어떤 토큰으로도 찾아지지 않는다 */
    fun findVisitor(tokenHash: String): Visitor?
    /** [now] 에 만료되지 않은 세션과 그 계정의 기록 주인 — 세션과 기록 주인의 계정이 다르면 null */
    fun findSessionVisitor(tokenHash: String, now: Instant): SessionVisitor?
    /** 세션의 만료를 [expiresAt] 으로 늘린다 — 지금 만료가 [onlyIfBefore] 보다 앞일 때만(함께 온 요청 가운데 하나만 쓴다). 늘린 줄의 수 */
    fun extendSession(tokenHash: String, expiresAt: Instant, onlyIfBefore: Instant): Int
    /** 세션 하나를 지운다(로그아웃) — 지웠으면 참 */
    fun deleteSession(tokenHash: String): Boolean
    /** [now] 전에 만료된 세션들을 지운다 — 지운 수 */
    fun deleteExpiredSessions(now: Instant): Int
    /**
     * 로그인 — 한 트랜잭션에서 계정을 만들거나 고치고, 브라우저의 익명 기록을 계정의 기록 주인 하나로 합치고, 세션을 넣는다.
     * 두 쪽에 다 있는 단계 학습 단위는 더 최근에 쓴 쪽만 남는다(같으면 계정 쪽). 실패하면 아무것도 바뀌지 않고 예외.
     * 계정 줄을 잠근 뒤 [sessions] 로 허용을 다시 본다 — 허용이 아니면(그 사이 정지 · 탈퇴 · 삭제) 아무것도 바뀌지 않고 null.
     * 줄이 없으면 설정의 허용 목록에 있는 계정만 새로 만든다
     */
    fun mergeIntoAccount(login: AccountLogin, sessions: AccountSessions): AccountMergeResult?
    /**
     * 허용 목록에 없는 계정의 줄을 본다 — 있으면 그 상태(신청이면 이름만 새로 적는다 — [githubLogin] 이 null 이면 전의 이름을 둔다), 없고 대기 수가 [pendingLimit] 보다 적으면 신청 줄을 하나 만든다.
     * 보는 사이 지워진 줄은 다시 만들지 않는다. 세기와 넣기는 한 줄로 서서 상한을 넘지 않는다. 대기 수에 허용 목록의 계정은 들지 않는다
     */
    fun applyForAccount(githubId: Long, githubLogin: String?, now: Instant, pendingLimit: Int, sessions: AccountSessions): AccountApplication
    /** 탈퇴 — [sessionHash] 가 아직 그 계정의 세션일 때만 [deleteAccount] 와 같은 것을 지운다. 지웠으면 참 */
    fun withdrawAccount(accountId: Long, sessionHash: String): Boolean
    /** 신청이 먼저(오래된 것부터), 나머지는 신청 시각의 최근 것부터 — [limit] 줄까지 */
    fun listAccounts(limit: Int, sessions: AccountSessions): AccountListing
    /** 계정 줄을 잠그고 [refusal] 이 null 이면 상태를 바꾼다. 정지 · 거절이면 그 계정의 세션을 모두 함께 지운다(기록은 남는다) */
    fun changeAccountStatus(accountId: Long, to: AccountStatus, now: Instant, refusal: (AccountRow) -> AccountRefusal?): AccountEdit
    /** 계정 줄을 잠그고 [refusal] 이 null 이면 기록 · 세션 · 계정 줄을 모두 지운다 */
    fun deleteAccount(accountId: Long, refusal: (AccountRow) -> AccountRefusal?): AccountEdit
    /** 그 계정의 기록 주인을 지운다 — 기록과 그 계정의 세션 모두가 함께 지워지고 계정 줄은 남는다. 지운 시도의 수 */
    fun deleteAccountRecords(accountId: Long): Int
    /**
     * 방문자 줄만 만든다 — 서비스는 부르지 않는다(첫 답은 [recordFirstAttempt] 가 방문자와 시도를 한 묶음으로 넣는다).
     * 방문자 줄만 따로 만들면 "첫 답에서만 발급 · 첫 답은 한 묶음"을 벗어난다. 테스트의 준비 단계가 쓴다.
     */
    fun createVisitor(tokenHash: String, today: LocalDate, now: Instant): Visitor
    fun touchVisit(visitorId: Long, today: LocalDate)
    /** 같은 attemptId 가 이미 이 방문자의 것이면 그 줄을 그대로 돌려준다. 다른 방문자의 것이면 null */
    fun recordAttempt(visitorId: Long, submission: AnswerSubmission, submittedAt: Instant): StoredAttempt?
    /** 이 방문자의 그 시도(채점 포함) — 없거나 남의 것이면 null. 하루 상한에 닿은 뒤의 재전송을 알아보는 데 쓴다 */
    fun findAttempt(visitorId: Long, attemptId: UUID): StoredAttempt?
    /** 이 방문자의 시도가 아니면 null. 이미 채점했으면 첫 채점을 그대로 둔 채 돌려준다 */
    fun recordGrade(visitorId: Long, attemptId: UUID, grade: Grade, gradedAt: Instant): StoredAttempt?
    /** 낸 시각 오름차순 — 답 본문 없이(본문 칸을 읽지 않는다, 명세 16) */
    fun attemptsOf(visitorId: Long): List<AttemptSummary>
    /**
     * 이 방문자의 그 주제 시도만(명세 18.2 — 주제 조건의 질의와 색인, 방문자의 모든 시도를 화면마다 읽지 않는다).
     * 낸 시각 오름차순 — 답 본문 없이(명세 16). 질문 목록의 상태 계산이 쓴다.
     */
    fun attemptsOfTopic(visitorId: Long, topicPath: String): List<AttemptSummary>
    /**
     * 이 방문자의 그 질문 하나의 시도 가운데 최근 [QUESTION_ANSWERS]개 — 답 본문 포함(쓴 답의 본문은 질문 하나 단위로만 읽는다, 명세 16).
     * 낸 시각 오름차순. 질문이 바뀌기 전의 답도 함께 센다 — 지금 질문에 답한 적이 있는지는 줄이지 않는 [attemptsOfTopic] 으로 본다
     */
    fun attemptsOfQuestion(visitorId: Long, topicPath: String, questionNumber: Int): List<StoredAttempt>
    /** 이 방문자의 고른 시도들 — 답 본문 포함 · 한 번의 조회(진행을 아는 채팅의 "내 답" — 고른 것만 읽는다). 남의 시도 번호는 빠진다 */
    fun answersOf(visitorId: Long, attemptIds: Collection<UUID>): List<StoredAttempt>
    /**
     * 이 방문자의 가장 최근 시도 [limit] 줄까지(명세 18.2 — 복습 목록의 읽는 줄 수 상한, 넘으면 최근 것부터).
     * 돌려주는 차례는 낸 시각 오름차순 — 답 본문 없이. [existingQuestionsOnly] 면 새 질문의 줄(저장 번호가 음수)을 [limit] 을 세기 **전에** 뺀다
     * (위키의 오늘 복습할 것 — 조각 5 의 계약(새 질문 N) 고침 1 의 1 · 2: 새 질문의 줄이 창을 먹거나 없는 질문으로 세어지지 않게)
     */
    fun recentAttemptsOf(visitorId: Long, limit: Int, existingQuestionsOnly: Boolean = false): List<AttemptSummary>
    /**
     * 이 방문자의 시도를 (주제, 질문 번호, 질문 해시)마다 한 줄로 접어 [limit] 줄까지([QuestionAttempts]) — 주제 · 번호 · 해시의 차례.
     * 답 본문 칸을 읽지 않는다(명세 16)
     */
    fun questionAttemptsOf(visitorId: Long, limit: Int): List<QuestionAttempts>
    /** [questionAttemptsOf] 와 같은 줄 · 같은 차례에 마지막 채점된 시도의 낸 시각을 더한 것([GradedQuestionAttempts]) */
    fun gradedQuestionAttemptsOf(visitorId: Long, limit: Int): List<GradedQuestionAttempts>
    /**
     * [from, until) 사이에 낸 이 방문자의 시도를 (한국 날짜, 주제)마다 한 줄로 접어 센다([TopicDayAttempts]) — 날짜의 최근 차례, 같은 날은 주제의 차례.
     * 답 본문 칸을 읽지 않는다(명세 16)
     */
    fun topicDayAttemptsOf(visitorId: Long, from: Instant, until: Instant): List<TopicDayAttempts>
    /** [from, until) 사이에 낸 시도의 수 */
    fun countAttemptsBetween(visitorId: Long, from: Instant, until: Instant): Int
    fun countAttempts(visitorId: Long): Int
    /**
     * 익명 방문자의 줄과 그 시도 · 채점을 지운다 — 지운 시도의 수. 지울 줄이 없으면(그 사이 지워졌거나 로그인이 계정의 기록으로 옮김) DataAccessException —
     * 지우지 못한 것을 0건 지움으로 답하지 않는다
     */
    fun deleteVisitor(visitorId: Long): Int
    /**
     * 첫 답(쿠키 없음 · 모르는 토큰) — 방문자 줄과 시도를 한 트랜잭션으로 넣는다(명세 15). 시도 번호가 이미 다른 방문자의 것이면
     * 아무것도 남기지 않고 null. DB 오류면 아무것도 남기지 않고 DataAccessException.
     */
    fun recordFirstAttempt(tokenHash: String, today: LocalDate, submission: AnswerSubmission, submittedAt: Instant): StoredAttempt?
    /** 마지막 방문이 cutoff 보다 앞선(cutoff 당일은 남는다) 익명 방문자를 [limit] 명까지 그 기록과 함께 지운다 — 지운 방문자의 수(명세 15: 묶음). 계정의 기록 주인은 지우지 않는다 */
    fun deleteVisitorsLastVisitedBefore(cutoff: LocalDate, limit: Int): Int
    /** 마지막 방문이 cutoff 보다 앞선 익명 방문자의 수 — 보관 삭제가 총량 상한에서 멈췄을 때 남은 수 */
    fun countVisitorsLastVisitedBefore(cutoff: LocalDate): Int
    /**
     * 읽음 표시를 덧붙인다 — 한 트랜잭션 안에서 방문자 줄을 잠그고(같은 방문자의 쓰기가 한 줄로 선다) 그 주제의 가장 나중의 상태(표시 번호의 차례)가
     * 이미 [read] 면 넣지 않고([ReadingMarkWrite.Unchanged] — 표시가 없으면 "안 읽음"), [dayStart, dayEnd) 의 표시가 [dailyLimit] 에 닿았으면
     * 넣지 않고([ReadingMarkWrite.DailyLimitReached]), 아니면 넣는다. 방문자 줄이 없으면(그 사이 지워짐) DataAccessException
     */
    fun recordReadingMark(visitorId: Long, topicPath: String, read: Boolean, markedAt: Instant, dayStart: Instant, dayEnd: Instant, dailyLimit: Int): ReadingMarkWrite
    /**
     * 첫 읽음(쿠키 없음 · 모르는 토큰) — 방문자 줄과 "읽음" 표시 하나를 한 트랜잭션으로 넣고 저장된 표시의 시각을 돌려준다.
     * DB 오류면 아무것도 남기지 않고 DataAccessException
     */
    fun recordFirstReadingMark(tokenHash: String, today: LocalDate, topicPath: String, markedAt: Instant): Instant
    /** 이 방문자의 지금 "읽음"인 주제들(주제마다 가장 나중의 표시가 읽음인 것 — 그 표시의 시각과) — 주제 경로의 차례 */
    fun readingMarksOf(visitorId: Long): List<ReadingMark>
    /**
     * 채점 의견을 한 번 넣는다 — 그 시도에 이미 의견이 있으면 넣지 않고(처음 것이 남는다 · 고치지 않는다) 거짓.
     * 시도가 없으면(그 사이 지워짐) DataAccessException. 시도의 소유는 부르는 쪽이 이미 본 것이다
     */
    fun recordOpinion(opinion: QuizOpinion): Boolean
    /** 시도 번호들의 의견 — 한 번의 조회. 의견이 없는 시도는 빠진다. 시도의 소유는 부르는 쪽이 이미 본 번호만 넘긴다 */
    fun opinionsOf(attemptIds: Collection<UUID>): List<QuizOpinion>
    /** 이 방문자의 그 주제 예측 · 대조(단계 학습 S3a) — 낸 시각의 차례 */
    fun studyRecordsOf(visitorId: Long, topicPath: String): StudyTopicRecords
    /**
     * 예측을 덧붙인다(단계 학습 S3a) — 한 트랜잭션 안에서 방문자 줄을 잠그고(같은 방문자의 예측 · 대조가 한 줄로 선다) [StudyWrite] 의 차례로 판정한다.
     * [isCurrent] 는 잠금 아래에서 읽은 그 주제의 기록으로 "그 절이 지금 PREDICT 인가"를 답한다. 그날 = [dayStart, dayEnd) 의 예측 수가 [dailyLimit] 에 닿으면 넣지 않는다.
     * 방문자 줄이 없으면(그 사이 지워짐) DataAccessException
     */
    fun recordPrediction(visitorId: Long, prediction: StudyPrediction, isCurrent: (StudyTopicRecords) -> Boolean,
                         dayStart: Instant, dayEnd: Instant, dailyLimit: Int): StudyWrite
    /**
     * 첫 예측(쿠키 없음 · 모르는 토큰) — 방문자 줄과 예측을 한 트랜잭션으로 넣고 그 주제의 기록을 돌려준다.
     * 예측 번호가 이미 다른 방문자의 것이면 아무것도 남기지 않고 null. DB 오류면 아무것도 남기지 않고 DataAccessException
     */
    fun recordFirstPrediction(tokenHash: String, today: LocalDate, prediction: StudyPrediction): StudyTopicRecords?
    /**
     * 대조를 덧붙인다 — [recordPrediction] 과 같은 묶음 · 같은 차례([isCurrent] 는 "그 절이 지금 CONTRAST 인가" · 상한은 그날의 대조 수).
     * [onSaved] 는 새로 넣었을 때만(SAVED) 같은 묶음 안에서 부른다 — (넣기 전 기록, 넣은 뒤 기록, 이 묶음 안의 보고 넣기 — T6a ①)
     */
    fun recordContrast(visitorId: Long, contrast: StudyContrast, isCurrent: (StudyTopicRecords) -> Boolean,
                       dayStart: Instant, dayEnd: Instant, dailyLimit: Int,
                       onSaved: (StudyTopicRecords, StudyTopicRecords, (TopicReport) -> TopicReportWrite) -> Unit = { _, _, _ -> }): StudyWrite
    /**
     * 이 방문자의 그 학습 시도(S3b) — 없거나 남의 것이거나 위키의 시도면 null.
     * 기본(인출의 기록을 두지 않는 저장소): 학습 시도가 없다
     */
    fun studyAttemptOf(visitorId: Long, attemptId: UUID): StudyAttemptRecord? = null
    /**
     * 인출(S3b)의 쓰기 묶음 — 방문자 줄을 잠근 트랜잭션에서 [work] 를 돈다([StudyRetrieveSession]). 방문자 줄이 없으면(그 사이 지워짐) DataAccessException.
     * 기본(인출의 기록을 두지 않는 저장소): 쓸 수 없음(DataAccessException — 학습 API 는 503)
     */
    fun <T> inStudyLock(visitorId: Long, topicPath: String, work: (StudyRetrieveSession) -> T): T =
        throw org.springframework.dao.DataAccessResourceFailureException("this progress store keeps no study retrieve records")
    /**
     * 학습 흐름(round 와 상관없이 `study_attempt`) 또는 복습(`review_attempt`)의 시도인가 — 위키 채점의 가드(S4 고침 2 의 6). 기본: 학습 흐름의 시도만
     */
    fun isStudyFlowAttempt(visitorId: Long, attemptId: UUID): Boolean = studyAttemptOf(visitorId, attemptId) != null
    /** 단계 학습의 기록(예측 · 대조 · 힌트 · 연결 쓰기)이 한 줄이라도 있는가 — 학습의 답은 시도([countAttempts])가 센다 */
    fun hasStudyRecord(visitorId: Long): Boolean
    /** 이 방문자의 복습 기록(S4 — 잠금 없이 읽는다). 기본(복습의 기록을 두지 않는 저장소): 없음 */
    fun reviewRecordsOf(visitorId: Long, dayStart: Instant, dayEnd: Instant): ReviewRecords = ReviewRecords.EMPTY
    /**
     * 보고 한 줄을 넣는다(T6a ② — 묶음 없이 한 문장). 같은 (방문자, 주제, 종류, 판)이 있으면 [TopicReportWrite.Exists] · 방문자 줄이 없으면
     * [TopicReportWrite.VisitorGone] · 넣기 문장의 실패는 [TopicReportWrite.Failed]. DB 에 닿지 못하면 DataAccessException
     */
    fun insertTopicReport(visitorId: Long, report: TopicReport): TopicReportWrite
    /** 이 방문자의 ② 보고(`path_completed`)가 이미 있는 (주제, 판) */
    fun pathReportKeysOf(visitorId: Long): Set<Pair<String, String>>
    /** 이 방문자의 보고 — `created_at` 내림차순 · 같으면 `report_id` 내림차순, [offset] 부터 [limit] 줄 */
    fun topicReportsOf(visitorId: Long, limit: Int, offset: Int): List<TopicReport>
}
