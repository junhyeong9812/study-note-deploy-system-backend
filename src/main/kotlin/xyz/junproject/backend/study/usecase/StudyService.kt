package xyz.junproject.backend.study.usecase

import xyz.junproject.backend.chat.usecase.ChatService
import xyz.junproject.backend.chat.usecase.StudyChatPort
import xyz.junproject.backend.chat.usecase.StudyChatView
import xyz.junproject.backend.content.domain.DocumentSection
import xyz.junproject.backend.content.domain.DocumentSections
import xyz.junproject.backend.content.domain.PathGuard
import xyz.junproject.backend.content.usecase.NoteSourcePort
import xyz.junproject.backend.learning.usecase.StudyContentKind
import xyz.junproject.backend.learning.usecase.StudyContentKindPort
import xyz.junproject.backend.progress.domain.VisitorToken
import xyz.junproject.backend.progress.usecase.TopicReport
import xyz.junproject.backend.progress.usecase.TopicReportKind
import xyz.junproject.backend.progress.usecase.TopicReportWrite
import xyz.junproject.backend.study.domain.TopicReports
import xyz.junproject.backend.progress.usecase.ContrastVerdict
import xyz.junproject.backend.progress.usecase.StudyContrast
import xyz.junproject.backend.progress.usecase.StudyPrediction
import xyz.junproject.backend.progress.usecase.StudyProgressService
import xyz.junproject.backend.progress.usecase.StudyTopicRecords
import xyz.junproject.backend.progress.usecase.StudyWriteOutcome
import xyz.junproject.backend.progress.usecase.StudyWriteResult
import xyz.junproject.backend.progress.usecase.VisitorRead
import xyz.junproject.backend.quiz.usecase.NewVisitorLimit
import xyz.junproject.backend.quiz.usecase.QuizService
import xyz.junproject.backend.shared.infra.RequestLog
import xyz.junproject.backend.study.domain.SectionState
import xyz.junproject.backend.study.domain.SectionStatus
import xyz.junproject.backend.study.domain.StudyContentReader
import xyz.junproject.backend.study.domain.StudyContentReading
import xyz.junproject.backend.study.domain.StudySection
import xyz.junproject.backend.study.domain.StudySectionStates
import org.springframework.dao.DataAccessException
import org.springframework.dao.DuplicateKeyException
import xyz.junproject.backend.chat.usecase.EscalateRefusal
import xyz.junproject.backend.chat.usecase.EscalateResult
import xyz.junproject.backend.progress.domain.Grade
import xyz.junproject.backend.progress.usecase.AnswerSubmission
import xyz.junproject.backend.progress.usecase.ElementCheckSource
import xyz.junproject.backend.progress.usecase.NewStudyAttempt
import xyz.junproject.backend.progress.usecase.SessionAccount
import xyz.junproject.backend.progress.usecase.StudyAttemptKind
import xyz.junproject.backend.progress.usecase.StudyAttemptRecord
import xyz.junproject.backend.progress.usecase.StudyConnection
import xyz.junproject.backend.progress.usecase.StudyDailyCount
import xyz.junproject.backend.progress.usecase.StudyElementCheck
import xyz.junproject.backend.progress.usecase.StudyHint
import xyz.junproject.backend.progress.usecase.StudyRetrieveSession
import xyz.junproject.backend.progress.usecase.VisitorLookup
import xyz.junproject.backend.quiz.domain.QuizQuestion
import xyz.junproject.backend.quiz.domain.QuizSplitResult
import xyz.junproject.backend.quiz.domain.QuizSplitter
import xyz.junproject.backend.study.domain.ElementSuggestion
import xyz.junproject.backend.study.domain.GradingPrompt
import xyz.junproject.backend.study.domain.IntegrationState
import xyz.junproject.backend.study.domain.QuestionName
import xyz.junproject.backend.study.domain.QuestionState
import xyz.junproject.backend.study.domain.QuestionStatus
import xyz.junproject.backend.study.domain.StudyIntegration
import xyz.junproject.backend.study.domain.StudyQuestion
import xyz.junproject.backend.study.domain.StudyQuestionReference
import xyz.junproject.backend.study.domain.StudyRetrieval
import xyz.junproject.backend.progress.domain.QuestionProgress
import xyz.junproject.backend.progress.domain.ReviewSchedule
import xyz.junproject.backend.progress.usecase.AttemptSummary
import xyz.junproject.backend.progress.usecase.NewReviewAttempt
import xyz.junproject.backend.progress.usecase.RecordFull
import xyz.junproject.backend.progress.usecase.ReviewAttemptRecord
import xyz.junproject.backend.progress.usecase.ReviewQuestionKey
import xyz.junproject.backend.progress.usecase.ReviewReading
import xyz.junproject.backend.progress.usecase.ReviewRecords
import xyz.junproject.backend.quiz.usecase.ProgressLoad
import xyz.junproject.backend.quiz.usecase.QuizSplitMemory
import xyz.junproject.backend.quiz.usecase.ShaTopicMemory
import xyz.junproject.backend.quiz.usecase.ReviewCalculation
import xyz.junproject.backend.quiz.usecase.ReviewItem
import xyz.junproject.backend.quiz.usecase.ReviewProgress
import java.io.FileNotFoundException
import java.time.Clock
import java.time.Instant
import java.util.UUID

/** 단계 학습의 거절 — 컨트롤러가 응답의 상태와 code(이름의 소문자)로 옮긴다. 어느 거절에도 절의 제목 · 글을 싣지 않는다 */
enum class StudyRejection {
    INVALID_REQUEST, NOT_FOUND, NOT_CURRENT, ID_TAKEN, DAILY_LIMIT, NEW_VISITOR_RATE_LIMITED, STORAGE_UNAVAILABLE, CONTENT_UNAVAILABLE,
    /** S3b: 확정할 시도의 판을 읽지 못했고 지금 판의 요소 수가 그때와 다르다 */
    CONTENT_CHANGED,
    /** S3b: 같은 시도의 채점 제안이 진행 중 */
    IN_PROGRESS,
    /** S4: 오늘의 복습이 남아 새 절의 예측을 받지 않는다 */
    REVIEW_PENDING,
    /** S4: 복습 답의 질문 해시가 지금 판과 다르다 */
    QUESTION_CHANGED,
    /** S4: 그 질문이 오늘의 복습 목록에 없다(복습일이 아님 · 상한 밖) */
    NOT_IN_TODAY,
    /** S4: 그 질문에 채점을 기다리는 복습 시도가 있다 */
    PENDING_ATTEMPT,
    /** S4: 답의 바꾼 질문이 서버가 고른 것과 다르다 */
    VARIANT_CHANGED,
    /** 쓴 글의 총량이 상한에 닿음 — 지우기 전에는 새 글을 저장하지 않는다 */
    RECORD_FULL,
}

sealed interface StudyOutcome<out T> {
    data class Done<T>(val value: T) : StudyOutcome<T>
    data class Rejected(val reason: StudyRejection) : StudyOutcome<Nothing>
    /** 채점 제안의 실패(S3b) — 학습자가 직접 확정한다(`error.manual`). [LOGIN_REQUIRED] 는 403 · [tooMany] 면 429(한도 · busy) · 아니면 503. [code] 는 실패의 갈래 */
    data class Manual(val code: String, val tooMany: Boolean) : StudyOutcome<Nothing>
    companion object {
        /** 로그인한 사람만 Claude 의 제안을 받는다 */
        val LOGIN_REQUIRED = Manual("login_required", tooMany = false)
    }
}

/** 채점 제안의 보일 꼴 — 실패(manual) 또는 요소마다의 제안 */
sealed interface SuggestionView {
    data object Manual : SuggestionView
    data class Elements(val elements: List<ElementSuggestion>) : SuggestionView
}

/**
 * 인출 퀴즈의 질문 하나의 보일 꼴 — [label] = `Q<n>` · `N<k>`([QuestionName]) · [hintTexts] = 연 칸의 글 · [elements] = 시도가 있을 때만(그 시도의 판) ·
 * [answerText] = RETRY · DONE 에서만(정답 글) · [suggestion] = CONFIRM 에서만(있을 때)
 */
data class QuizQuestionView(
    val status: QuestionStatus,
    val label: String,
    /** 연 칸의 글 — 가리는 범위의 DONE 은 null(싣지 않는다 — 고침 3 의 7) */
    val hintTexts: List<String>?,
    val elements: List<String>?,
    val answerText: String?,
    val suggestion: SuggestionView?,
)

/** 통합의 보일 꼴 */
data class IntegrationView(val state: IntegrationState, val connectingQuestions: List<String>, val connections: List<StudyConnection>, val quiz: List<QuizQuestionView>)

/** 인출(S3b)의 보일 꼴 — 절 id 마다의 퀴즈 · 통합 · 글을 가릴 절(인출 중) */
data class RetrieveView(val quiz: Map<String, List<QuizQuestionView>>, val integration: IntegrationView, val hidden: Set<String>)

/** 학습 콘텐츠를 쓸 수 없는 까닭 — 응답의 `unavailable_reason` 은 이름의 소문자 */
enum class UnavailableReason { NO_CONTENT, MALFORMED }

/**
 * 한 방문자의 주제 상태 — [unavailable] 이 있으면 절이 없다. [records] 는 [sections] 를 계산한 기록(열린 절의 예측 · 대조를 싣는다).
 * [already]: 예측 · 대조의 응답에서만 — 이미 낸 절에 다른 번호로 보냈나(처음 것이 그대로)
 */
data class StudyTopicState(
    val topic: String,
    val unavailable: UnavailableReason?,
    val sections: List<SectionStatus>,
    val records: StudyTopicRecords,
    val cookieToken: String? = null,
    val already: Boolean? = null,
    /** 인출 → 통합(S3b) — 학습 콘텐츠를 쓸 수 있을 때만 */
    val retrieve: RetrieveView? = null,
    /** 새 절의 잠금(S4) — 학습 콘텐츠를 쓸 수 있을 때만 */
    val reviewGate: ReviewGate? = null,
)

/** 브라우저가 보낸 힌트 열기(S3b) — 검증 전의 값 그대로 */
data class HintRequest(val hintId: String?, val topic: String?, val question: String?, val draft: String?)

/** 브라우저가 보낸 답 · 포기(S3b) — [giveUp] = `give_up: true` · [malformed] = 포기 칸이 참 · 거짓이 아니었거나 답과 포기를 함께 보냄 */
data class AnswerRequest(val attemptId: String?, val topic: String?, val question: String?, val answer: String?, val giveUp: Boolean, val malformed: Boolean = false)

/** 브라우저가 보낸 확정(S3b) — [elements] 는 참 · 거짓의 배열(꼴이 틀리면 null) */
data class ConfirmationRequest(val attemptId: String?, val elements: List<Boolean>?)

/** 브라우저가 보낸 연결 쓰기(S3b) — [texts] 는 글자의 배열(꼴이 틀리면 null) */
data class ConnectionRequest(val connectionId: String?, val topic: String?, val texts: List<String>?)

/** 브라우저가 보낸 예측 — 검증 전의 값 그대로(칸의 꼴이 틀렸으면 컨트롤러가 null 로 넘긴다) */
data class PredictionRequest(val predictionId: String?, val topic: String?, val sectionId: String?, val prediction: String?)

/** 브라우저가 보낸 대조 — [explanationMalformed]: 설명 칸이 글자도 null 도 아니었다 */
data class ContrastRequest(val contrastId: String?, val topic: String?, val sectionId: String?, val verdict: String?,
                           val explanation: String?, val explanationMalformed: Boolean = false)

/**
 * 단계 학습(예측 → 대조)의 일 — 절 단위 학습 프로세스 조각 3a(S3a) 의 계약과 그 "고침 1"(과 그 덧붙임).
 * 명세 `docs/cross-cutting/plans/2026-12-07/section-study-process/requirement-spec.md`(study-note 저장소). 응답의 꼴은 TESTING-study-predict.md.
 * - 내용은 늘 지금 판(SHA 를 한 번 얻어 그 판으로)에서 읽는다 — 상태는 지금 판의 글로 계산하고 지금 판에 없는 절의 기록은 쓰이지 않는다.
 * - 기록은 [StudyProgressService] 로만 닿는다(퀴즈와 같은 관례). 쿠키 없는 읽기는 방문자를 만들지 않는다.
 * - 입력 검증이 글 저장소 · 기록 저장소보다 먼저다. 로그에는 주제 · 절 id · 길이 · 결과의 갈래만(학습자의 글 · 절의 제목 · 글 · 읽기 전 질문은 쓰지 않는다).
 * 학습 채팅의 재료([StudyChatPort])도 여기서 같은 읽기 · 같은 상태 계산으로 낸다.
 */
class StudyService(
    private val notes: NoteSourcePort,
    private val progress: StudyProgressService,
    private val clock: Clock,
    private val requestLog: RequestLog,
    /** 새 방문자의 분당 상한 — 퀴즈의 첫 답 · 첫 읽음 표시와 같은 빈 하나를 함께 쓴다 */
    private val newVisitorLimit: NewVisitorLimit,
    /** 채점 제안을 묻는 Claude(S3b — 러너의 용도 `grading`). 껍데기: S3b 의 구현 워커가 쓴다 */
    private val grader: xyz.junproject.backend.chat.usecase.EscalatePort = UnavailableGrader,
    /** 채점 제안의 하루 한도(계정 · 한국 날짜 하루 — [QuotaLimits.GRADING]) */
    private val gradingQuota: GradingQuotaPort = GradingQuotaPort.CLOSED,
    /** 채점 제안의 점유(S3b 고침 2 의 10 — 시도마다 · 인스턴스가 둘이어도 한 번) */
    private val gradingClaim: GradingClaimPort = GradingClaimPort.NONE,
) : StudyChatPort, StudyContentKindPort, StudyQuestionPort {
    companion object {
        /** 공통의 "생각의 실마리"(명세 0절 — 모든 절 공통) */
        val THINKING_PROMPTS = listOf("내가 풀어야 한다면 가장 단순한 방법은?", "그 방법은 어디서 문제가 생길까?", "비슷한 문제를 어디서 봤나?")
        /** 예측의 길이(코드 포인트) — 유니코드 공백을 뺀 글자가 [PREDICTION_MIN_CODE_POINTS] 이상 · 전체가 [PREDICTION_MAX_CODE_POINTS] 이하 */
        const val PREDICTION_MIN_CODE_POINTS = 10
        const val PREDICTION_MAX_CODE_POINTS = 4_000
        /** 대조 "달랐다"의 한 줄 설명(코드 포인트) */
        const val EXPLANATION_MAX_CODE_POINTS = 1_000
        private val UUID_FORM = Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")

        /**
         * 공백 = 유니코드 White_Space 속성(고침 2 의 3 — front 와 같은 집합): U+0009 ~ U+000D · U+0020 · U+0085 · U+00A0 · U+1680 ·
         * U+2000 ~ U+200A · U+2028 · U+2029 · U+202F · U+205F · U+3000. U+FEFF 는 공백이 아니다
         */
        fun isWhiteSpace(codePoint: Int): Boolean = codePoint in 0x09..0x0D || codePoint == 0x20 || codePoint == 0x85 || codePoint == 0xA0 ||
            codePoint == 0x1680 || codePoint in 0x2000..0x200A || codePoint == 0x2028 || codePoint == 0x2029 || codePoint == 0x202F ||
            codePoint == 0x205F || codePoint == 0x3000

        /** 줄을 바꾸는 공백(U+000A ~ U+000D · U+0085 · U+2028 · U+2029) — 대조의 설명은 한 줄 */
        private fun breaksLine(codePoint: Int) = codePoint in 0x0A..0x0D || codePoint == 0x85 || codePoint == 0x2028 || codePoint == 0x2029

        /** 받지 않는 글자 — C0 제어 글자(탭 · U+000A · U+000D 밖 — NUL 포함)와 U+007F */
        private fun isRejectedControl(codePoint: Int) = (codePoint in 0x00..0x1F && codePoint != 0x09 && codePoint != 0x0A && codePoint != 0x0D) ||
            codePoint == 0x7F

        /** 홀로 선 서로게이트가 있나(짝이 없는 반쪽) — PostgreSQL 의 UTF-8 칸에 담을 수 없다 */
        private fun hasLoneSurrogate(text: String): Boolean {
            var index = 0
            while (index < text.length) {
                val character = text[index]
                if (Character.isHighSurrogate(character) && index + 1 < text.length && Character.isLowSurrogate(text[index + 1])) {
                    index += 2
                    continue
                }
                if (Character.isSurrogate(character)) return true
                index++
            }
            return false
        }

        /** 학습자의 글로 받을 수 없는 글자(제어 글자 · 홀로 선 서로게이트)가 있나 — 예측 · 설명 공통 */
        private fun hasForbiddenCharacters(text: String) = hasLoneSurrogate(text) || text.codePoints().anyMatch(::isRejectedControl)

        /**
         * 학습 채팅의 기록이 다는 판(고침 2 의 1) — 그 주제의 정리 글과 `4-study.md` 의 글을 구분자 없이 이은 UTF-8 의 sha256 앞 8자(소문자 16진).
         * 그 주제의 글이 바뀔 때만 바뀐다(다른 주제 · 저장소의 판과 상관없다)
         */
        fun studyVersionOf(summary: String, study: String): String =
            java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest((summary + study).toByteArray(Charsets.UTF_8))).take(8)

        private fun codePointsOf(text: String) = text.codePointCount(0, text.length)

        /**
         * 단계 학습이 받는 주제 경로 — 퀴즈의 주제 경로([QuizService.isTopicPath])이면서 글 파일(`.md`)이 아닌 것(주제는 폴더다 —
         * `<주제>/2-summary.md` 를 주제로 받지 않는다). 첫 마디는 `cs` · `playground` · `languages` 또는 `history`(편 — 두 마디). 학습 API 와 학습 채팅(`study_topic`)이 이 한 판정을 쓴다
         */
        fun isTopicPath(value: String): Boolean = QuizService.isTopicPath(value) && !value.endsWith(".md", ignoreCase = true)

        /** 변천사 편의 정리 글 — 편의 읽는 화면의 글 그대로(학습용 파일은 그 옆에 둔다) */
        const val HISTORY_SUMMARY_FILE = "post.md"
        const val SUMMARY_FILE = "2-summary.md"

        /**
         * 주제의 정리 글 경로를 정하는 한 곳 — 뿌리가 `history` 이면 `<주제>/post.md`, 아니면 `<주제>/2-summary.md`.
         * 단계 학습의 읽기 · 학습 채팅의 요청 판정과 escalate 가 이것을 쓰고, `history` 주제의 응답에는 이 경로를 실어 front 가 받은 것을 쓴다
         */
        fun summaryPathOf(topic: String): String =
            "$topic/" + if (PathGuard.isUnderHistory(topic)) HISTORY_SUMMARY_FILE else SUMMARY_FILE

        /** 학습 채팅 기록의 방문자 자리 — 쿠키 없음 · 모르는 토큰 · 지운 방문자(고침 3 의 1) */
        const val ANONYMOUS = "anon"

        /** 정답 글을 질문마다 나눌 수 없음(malformed 의 로그 갈래) */
        private const val ANSWERS_UNSPLITTABLE = "ANSWERS_UNSPLITTABLE"
        /** 인출 중의 학습 채팅 기록 키의 국면 표지(고침 2 의 3) */
        const val RETRIEVE_PHASE = "retrieve"

        /** 가린 범위의 짧은 표지(고침 3 의 1) — 가린 절 id 를 정렬해 줄바꿈으로 이은 UTF-8 의 sha256 앞 8자. 절 인출 · 통합 인출이 서로 다른 키 */
        fun phaseOf(hidden: Set<String>): String =
            java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(hidden.sorted().joinToString("\n").toByteArray(Charsets.UTF_8))).take(8)
        /** 학습 답의 하한(공백을 뺀 코드 포인트 — 위키 퀴즈와 같다 · 고침 2 의 5) */
        const val ANSWER_MIN_CODE_POINTS = 1
        /** 질문마다의 힌트 칸 */
        const val HINT_SLOTS = 3
        /** 포기의 시도에 남기는 답의 글(고침 1 의 15) */
        const val GIVE_UP_ANSWER = "(포기)"
        /** 채점 제안을 기다리는 기한 */
        val SUGGESTION_TIMEOUT: java.time.Duration = java.time.Duration.ofSeconds(60)
        /**
         * 학습 콘텐츠의 기억((판, 주제))의 상한 — 항목 하나가 60 ~ 100 KB 라 최악 약 30 MB(학습 콘텐츠가 있는 주제 38 의 일곱 판쯤).
         * 단순화: 학습 콘텐츠가 있는 주제가 상한보다 많아지면 한 판도 다 담지 못해 읽기가 다시 는다, 주제 수가 200 을 넘거나 힙을 잰 뒤 바꾼다
         */
        const val STUDY_CONTENT_CACHE_SIZE = 300
        /** 오늘의 복습의 하루 상한 — 그날 시작한 문제 수(채점 여부와 상관없이 — S4 고침 1 의 4) */
        const val REVIEW_DAILY_CAP = 20
        /** 질문 해시의 꼴(sha256 의 소문자 16진) */
        private val QUESTION_HASH_FORM = Regex("[0-9a-f]{64}")
    }

    // ── 내용 읽기 ──────────────────────────────────────────

    /** 글 저장소를 읽지 못함(git 의 장애 · 시간 초과) — "없음"과 다르다. 학습 API 는 503 content_unavailable */
    private class ContentUnavailable(cause: Exception) : RuntimeException(cause)

    /** 지금 판의 그 주제 — 없는 주제면 [NotFound] · 학습 콘텐츠를 쓸 수 없으면 [Unavailable] */
    private sealed interface TopicContent {
        data object NotFound : TopicContent
        /** [problem] = 꼴이 어긋난 갈래의 이름(malformed 일 때만 — 로그용 · 까닭의 글에는 제목이 섞일 수 있어 쓰지 않는다) */
        data class Unavailable(val reason: UnavailableReason, val problem: String? = null) : TopicContent
        /** [sha] = 읽은 판 · [sections] = 정리 글을 한 번 나눈 절 · [staged] = 학습 콘텐츠의 네 단계 절 · [integration] = 통합 · [questions] = 질문 파일의 글 */
        data class Available(val sha: String, val sections: List<DocumentSection>, val staged: List<StudySection>,
                             val integration: StudyIntegration = StudyIntegration(emptyList(), emptyList()), val questions: String = "",
                             /** 정답 글을 질문마다 나눈 것(S3b 고침 2 의 2 — 퀴즈의 질문마다 정답이 있다) */
                             val answers: QuizSplitResult.Split? = null,
                             /** 학습 채팅의 판과 같은 값([studyVersionOf]) — 주제를 끝낼 때의 보고 ①의 판(T6a) */
                             val studyVersion: String = "") : TopicContent
    }

    private fun readAt(sha: String, path: String): String? =
        try {
            notes.readFileAt(sha, path)
        } catch (_: FileNotFoundException) {
            null
        } catch (error: Exception) {
            throw ContentUnavailable(error)
        }

    /** 지금 판의 SHA — 한 요청에서 한 번 읽어 그 값으로 읽는다(두 번 읽으면 SHA 와 글이 갈릴 수 있다). 실패는 [ContentUnavailable] */
    private fun currentHead(): String =
        try {
            notes.currentHead().trim()
        } catch (error: Exception) {
            throw ContentUnavailable(error)
        }

    /**
     * [head] 판에서 질문 · 정리 · 학습 콘텐츠를 읽는다([known] 을 주면 정리 글 · 학습 콘텐츠는 그것 — 이미 읽은 글을 다시 읽지 않는다). 질문 파일이 없으면 없는 주제.
     * 학습 콘텐츠가 없으면 no_content, 읽는 도메인이 거절하면 malformed. 로그는 부르는 쪽이 한 줄로 남긴다. 장애는 [ContentUnavailable]
     */
    private fun contentOf(topic: String, head: String = currentHead(), known: StudyTexts? = null): TopicContent =
        studyContents.at(head, topic) { readContentOf(topic, head, known) } ?: TopicContent.NotFound

    /**
     * (판의 SHA, 주제) → 그 판의 학습 콘텐츠(조각 5 의 계약(새 질문 N) 고침 3 의 1) — 글이 정한 결과(읽힘 · 꼴 어긋남 · 없음 · 없는 주제)만 기억하고 장애는 기억하지 않는다.
     * 지금 판(head)의 학습 흐름 · 복습 · 관문의 읽기는 모두 [contentOf] 의 이 한 길을 지난다(시도의 옛 판은 [Versions] 가 따로 읽는다). 버리는 규칙은 퀴즈의 쪼갠 결과의 기억과 같고 크기는 [STUDY_CONTENT_CACHE_SIZE]
     */
    private val studyContents = ShaTopicMemory<TopicContent>(STUDY_CONTENT_CACHE_SIZE)

    private fun readContentOf(topic: String, head: String, known: StudyTexts?): TopicContent {
        val questions = readAt(head, "$topic/1-question.md") ?: return TopicContent.NotFound
        val summary = known?.summary ?: readAt(head, summaryPathOf(topic))
        val study = known?.study ?: readAt(head, studyPath(topic)) ?: return TopicContent.Unavailable(UnavailableReason.NO_CONTENT)
        val content = when (val reading = StudyContentReader.read(study, questions, summary.orEmpty())) {
            is StudyContentReading.Read -> reading.content
            is StudyContentReading.Malformed -> return TopicContent.Unavailable(UnavailableReason.MALFORMED, reading.problem.name)
        }
        // 정답 글을 질문마다 나눌 수 없거나 퀴즈의 기존 질문의 정답이 빠지면 3a 의 malformed 와 같다(고침 2 의 2) — 새 질문은 `3-answer.md` 에 글이 없다(조각 5 의 계약(새 질문 N) 3)
        val answers = readAt(head, "$topic/3-answer.md")?.let { QuizSplitter.split(questions, it) as? QuizSplitResult.Split }
            ?: return TopicContent.Unavailable(UnavailableReason.MALFORMED, ANSWERS_UNSPLITTABLE)
        val quizNumbers = (content.sections.flatMap { it.questions } + content.integration.questions)
            .mapNotNull { (it.reference as? StudyQuestionReference.Existing)?.number }
        if (quizNumbers.any { answers.answerOf(it) == null }) return TopicContent.Unavailable(UnavailableReason.MALFORMED, ANSWERS_UNSPLITTABLE)
        return TopicContent.Available(head, DocumentSections.of(summary.orEmpty()), content.sections, content.integration, questions, answers,
            studyVersionOf(summary.orEmpty(), study))
    }

    private fun studyPath(topic: String) = "$topic/4-study.md"

    /**
     * [head] 판의 그 주제에 단계 학습 콘텐츠가 있나(보고 ②의 경계 — T6a 의 I9) — 지금 판의 읽기와 같은 기억([contentOf])을 지난다.
     * 질문 파일이 없거나 콘텐츠가 없으면 NONE · 꼴이 어긋나면 MALFORMED. 글 저장소의 장애는 던진다
     */
    override fun kindAt(head: String, topic: String): StudyContentKind = when (val content = contentOf(topic, head)) {
        is TopicContent.Available -> StudyContentKind.AVAILABLE
        TopicContent.NotFound -> StudyContentKind.NONE
        is TopicContent.Unavailable -> if (content.reason == UnavailableReason.NO_CONTENT) StudyContentKind.NONE else StudyContentKind.MALFORMED
    }

    /** 이미 읽은 정리 글과 학습 콘텐츠 */
    private class StudyTexts(val summary: String, val study: String)

    /** 학습 콘텐츠를 쓸 수 없는 주제의 WARN 한 줄(고침 2 의 7) — 까닭의 갈래만 */
    private fun logUnavailable(requestId: String, action: String, topic: String, content: TopicContent.Unavailable) =
        requestLog.log(requestId, "study $action unavailable topic=$topic reason=${content.reason.name.lowercase()}" +
            (content.problem?.let { " problem=$it" } ?: ""), "warning")

    private fun statusesOf(content: TopicContent.Available, records: StudyTopicRecords): List<SectionStatus> = computeOf(content, records).statuses

    /**
     * 절 · 질문 · 통합의 상태(S3b 고침 1 의 5 · 6 · 9) — [sectionQuestions] 는 절 id 마다의 퀴즈(새 질문 N 포함 · 받는 범위 밖의 N 은 빠진다) · [hidden] 은 글을 가릴 절
     * (그 절의 질문이 인출 중 · 통합 퀴즈가 인출 중이면 모든 네 단계 절)
     */
    private class Computed(
        val statuses: List<SectionStatus>,
        val sectionQuestions: Map<String, List<QuestionStatus>>,
        val integrationState: IntegrationState,
        val integrationQuestions: List<QuestionStatus>,
        val hidden: Set<String>,
    ) {
        /** 그 번호의 질문(절 또는 통합) */
        fun questionOf(number: Int): QuestionStatus? =
            (sectionQuestions.values.flatten() + integrationQuestions).firstOrNull { it.number == number }
    }

    /** 퀴즈의 질문과 저장 번호 — `- 퀴즈:` 에 적힌 차례 그대로 · 받는 범위 밖의 새 질문(`N10000` 부터)만 빠진다(조각 5 의 계약(새 질문 N) 고침 1 의 4) */
    private fun quizOf(questions: List<StudyQuestion>): List<Pair<Int, StudyQuestion>> =
        questions.mapNotNull { question -> StudyRetrieval.numberOf(question)?.let { it to question } }

    /**
     * 상태 계산 — 질문은 먼저 "열려 있다"고 보고 셈해 퀴즈가 남은 절(대조 뒤 QUIZ)을 알고, 절을 앞에서부터 밟은 뒤
     * QUIZ · CONTRASTED 가 아닌 절의 질문은 LOCKED 로 다시 둔다. 통합은 모든 네 단계 절이 CONTRASTED 여야 CONNECT
     */
    private fun computeOf(content: TopicContent.Available, records: StudyTopicRecords): Computed {
        val assumed = content.staged.associate { section ->
            section.sectionId to quizOf(section.questions).map { (number, question) -> StudyRetrieval.statusOf(question, number, records, unlocked = true) }
        }
        val pending = assumed.filterValues { questions -> questions.any { it.state != QuestionState.DONE } }.keys
        val statuses = StudySectionStates.of(content.sections, content.staged, records.predictions.map { it.sectionId }.toSet(),
            records.contrasts.map { it.sectionId }.toSet(), pending)
        val stateById = statuses.associate { it.section.id to it.state }
        val sectionQuestions = content.staged.associate { section ->
            val reached = stateById[section.sectionId] == SectionState.QUIZ || stateById[section.sectionId] == SectionState.CONTRASTED
            section.sectionId to if (reached) assumed.getValue(section.sectionId)
            else quizOf(section.questions).map { (number, question) -> StudyRetrieval.statusOf(question, number, records, unlocked = false) }
        }
        val allContrasted = statuses.filter { it.staged != null }.all { it.state == SectionState.CONTRASTED }
        val connected = content.integration.connectingQuestions.isEmpty() || records.connections.isNotEmpty()
        val quizOpen = allContrasted && connected
        val integrationQuestions = quizOf(content.integration.questions).map { (number, question) ->
            StudyRetrieval.statusOf(question, number, records, unlocked = quizOpen)
        }
        val integrationState = when {
            !allContrasted -> IntegrationState.LOCKED
            !connected -> IntegrationState.CONNECT
            integrationQuestions.all { it.state == QuestionState.DONE } -> IntegrationState.DONE
            else -> IntegrationState.QUIZ
        }
        val hidden = if (integrationQuestions.any { it.state.retrieving }) content.staged.map { it.sectionId }.toSet()
        else sectionQuestions.filterValues { questions -> questions.any { it.state.retrieving } }.keys
        return Computed(statuses, sectionQuestions, integrationState, integrationQuestions, hidden)
    }

    /** 시도가 읽은 판의 그 질문 — [Changed] 는 그 판을 읽지 못했고 지금 판의 요소 수가 그때와 다름(확정 · 제안은 409 content_changed) */
    private sealed interface VersionQuestion {
        data class Found(val question: StudyQuestion) : VersionQuestion
        data object Changed : VersionQuestion
    }

    /**
     * 한 요청 안의 판 읽기 — 같은 판은 한 번만 읽는다. 그 시도의 판(`study_sha`)에서 질문을 찾고, 그 판을 읽지 못하면(파일 없음 · 꼴 어긋남 ·
     * 그 판에 그 질문이 없음) 지금 판의 그 질문을 요소 수가 그때와 같을 때만 쓴다(고침 1 의 8). 글 저장소의 장애는 [ContentUnavailable]
     */
    private inner class Versions(private val topic: String, private val current: TopicContent.Available) {
        private val read = HashMap<String, TopicContent>()

        private fun questionIn(content: TopicContent.Available, number: Int): StudyQuestion? =
            (content.staged.flatMap { it.questions } + content.integration.questions).firstOrNull { StudyRetrieval.numberOf(it) == number }

        /** 시도의 옛 판은 판마다의 기억([studyContents])을 지나지 않고 요청마다 읽는다 — 그 판을 못 읽게 되면 지금 판으로 물러선다(S3b 고침 1 의 8 그대로) */
        private fun contentAt(sha: String): TopicContent = if (sha == current.sha) current else read.getOrPut(sha) { readContentOf(topic, sha, null) }

        /** 판정(확정 · 제안)의 질문 — 글 저장소의 장애는 [ContentUnavailable] */
        fun questionOf(attempt: StudyAttemptRecord): VersionQuestion = questionAt(attempt.studySha, attempt.questionNumber, attempt.elementCount)

        /** [sha] 판의 [number] 질문(복습의 시도도 — S4) — 못 읽으면 지금 판의 그 질문을 요소 수가 [elementCount] 와 같을 때만 */
        fun questionAt(sha: String, number: Int, elementCount: Int?): VersionQuestion {
            val content = contentAt(sha)
            (content as? TopicContent.Available)?.let { questionIn(it, number) }?.let { return VersionQuestion.Found(it) }
            val now = questionIn(current, number) ?: return VersionQuestion.Changed
            return if (elementCount == null || elementCount == now.answerElements.size) VersionQuestion.Found(now) else VersionQuestion.Changed
        }

        /** 화면의 질문(복습의 확정 대기 — S4) — [sha] 판의 것, 못 읽으면(장애 포함) 지금 판으로 물러선다 */
        fun shownQuestionAt(sha: String, number: Int): StudyQuestion? {
            val version = try {
                (contentAt(sha) as? TopicContent.Available)?.takeIf { questionIn(it, number) != null } ?: current
            } catch (_: ContentUnavailable) {
                current
            }
            return questionIn(version, number) ?: questionIn(current, number)
        }

        /** 지금 판의 그 질문 */
        fun currentQuestion(number: Int): StudyQuestion? = questionIn(current, number)

        /**
         * 화면의 요소와 정답 글(고침 2 의 8) — CONFIRM · RETRY 는 그 시도의 판, DONE 은 지금 판. 시도의 판을 읽지 못하면(장애 포함) 지금 판으로 물러선다(503 아님)
         */
        fun shownOf(status: QuestionStatus): Pair<List<String>, String?> {
            val attempt = status.attempt
            val version = if (attempt == null || status.state == QuestionState.DONE) current else try {
                (contentAt(attempt.studySha) as? TopicContent.Available)?.takeIf { questionIn(it, status.number) != null } ?: current
            } catch (_: ContentUnavailable) {
                current
            }
            val question = questionIn(version, status.number) ?: status.question
            return question.answerElements to answerTextOf(status.number, question, version.answers)
        }
    }

    /**
     * 질문 하나의 보일 꼴 — [retrievingScope]: 그 질문이 글을 가리는 범위(그 절 · 통합이면 모든 네 단계 절과 통합) 안인가.
     * 범위 안의 DONE 은 요소 · 정답 글을 싣지 않는다(고침 2 의 4) · RETRY 는 자기 정답 글을 싣는다
     */
    private fun viewOf(status: QuestionStatus, versions: Versions, records: StudyTopicRecords, retrievingScope: Boolean): QuizQuestionView {
        val attempt = status.attempt
        val shown = when (status.state) {
            QuestionState.LOCKED, QuestionState.ANSWER -> false
            QuestionState.DONE -> !retrievingScope
            QuestionState.CONFIRM, QuestionState.RETRY -> attempt != null
        }
        val (shownElements, shownAnswer) = if (shown) versions.shownOf(status) else null to null
        val elements = shownElements
        val answerText = if (status.state == QuestionState.RETRY || status.state == QuestionState.DONE) shownAnswer else null
        val suggestion = if (status.state != QuestionState.CONFIRM || attempt == null) null else suggestionOf(records.checks, attempt.attemptId)
        val hintTexts = if (status.state == QuestionState.DONE && retrievingScope) null else status.question.hints.take(status.hints.size)
        return QuizQuestionView(status, QuestionName.nameOf(status.number), hintTexts, elements, answerText, suggestion)
    }

    /** 끝낸 뒤 보이는 정답 글 — 기존 질문은 `3-answer.md` 의 그 글 · 새 질문은 요소의 목록(학습의 RETRY · DONE 과 복습의 결과가 함께 쓴다 — 조각 5 의 계약(새 질문 N) 3) */
    private fun answerTextOf(number: Int, question: StudyQuestion?, answers: QuizSplitResult.Split?): String? =
        if (QuestionName.isNew(number)) question?.let(StudyRetrieval::elementListOf) else answers?.answerOf(number)?.text

    /** 그 시도의 저장된 제안(없으면 null) — 요소 줄이 있으면 그것을 앞세운다(다른 탭의 표지 줄이 성공한 제안을 가리지 않게 — 고침 3 의 3) */
    private fun suggestionOf(checks: List<StudyElementCheck>, attemptId: UUID): SuggestionView? {
        val claude = checks.filter { it.attemptId == attemptId && it.source == ElementCheckSource.CLAUDE }
        return when {
            claude.isEmpty() -> null
            claude.none { it.elementNo > 0 } -> SuggestionView.Manual
            else -> SuggestionView.Elements(claude.filter { it.elementNo > 0 }.sortedBy { it.elementNo }.map { ElementSuggestion(it.present, it.quote) })
        }
    }

    /**
     * 응답의 주제 상태 — 절 · 퀴즈 · 통합 · 가릴 절을 한 번에. [gate] 가 잠그면(오늘의 복습이 남음 — S4) PREDICT 절을 REVIEW_LOCKED 로 바꾼다 —
     * 이미 예측한 절(CONTRAST 부터)은 그대로다
     */
    private fun topicStateOf(topic: String, content: TopicContent.Available, records: StudyTopicRecords, gate: ReviewGate, cookieToken: String? = null,
                             already: Boolean? = null): StudyTopicState {
        val computed = computeOf(content, records)
        val versions = Versions(topic, content)
        val quiz = computed.sectionQuestions.mapValues { (sectionId, questions) -> questions.map { viewOf(it, versions, records, sectionId in computed.hidden) } }
        val integrationRetrieving = computed.integrationQuestions.any { it.state.retrieving }
        val integration = IntegrationView(computed.integrationState,
            if (computed.integrationState == IntegrationState.LOCKED) emptyList() else content.integration.connectingQuestions,
            records.connections, computed.integrationQuestions.map { viewOf(it, versions, records, integrationRetrieving) })
        val statuses = if (!gate.locks) computed.statuses
        else computed.statuses.map { if (it.state == SectionState.PREDICT) it.copy(state = SectionState.REVIEW_LOCKED) else it }
        return StudyTopicState(topic, null, statuses, records, cookieToken, already, RetrieveView(quiz, integration, computed.hidden), gate)
    }

    private fun stateOf(content: TopicContent.Available, records: StudyTopicRecords, sectionId: String): SectionState? =
        statusesOf(content, records).firstOrNull { it.section.id == sectionId }?.state

    private fun rejected(requestId: String, action: String, reason: StudyRejection, why: String): StudyOutcome.Rejected {
        requestLog.log(requestId, "study $action rejected(${reason.name.lowercase()}) $why", "warning")
        return StudyOutcome.Rejected(reason)
    }

    private fun contentFailure(requestId: String, action: String, topic: String, failure: ContentUnavailable): StudyOutcome.Rejected {
        requestLog.log(requestId, "study $action content unavailable topic=$topic: ${failure.cause?.javaClass?.simpleName}", "error")
        return StudyOutcome.Rejected(StudyRejection.CONTENT_UNAVAILABLE)
    }

    // ── 주제 상태 ──────────────────────────────────────────

    /** 그 방문자의 주제 상태 — 쿠키가 없거나 모르는 토큰이면 빈 기록(방문자를 만들지 않는다) · 쿠키가 있고 DB 를 쓸 수 없으면 503 */
    fun topic(requestId: String, presentedToken: String?, topicValue: String?): StudyOutcome<StudyTopicState> {
        val action = "topic"
        val topic = topicValue?.takeIf(::isTopicPath) ?: return rejected(requestId, action, StudyRejection.INVALID_REQUEST, "topic")
        val available = when (val content = try {
            contentOf(topic)
        } catch (failure: ContentUnavailable) {
            return contentFailure(requestId, action, topic, failure)
        }) {
            TopicContent.NotFound -> return rejected(requestId, action, StudyRejection.NOT_FOUND, "topic=$topic")
            is TopicContent.Unavailable -> {
                logUnavailable(requestId, action, topic, content)
                return StudyOutcome.Done(StudyTopicState(topic, content.reason, emptyList(), StudyTopicRecords.EMPTY))
            }
            is TopicContent.Available -> content
        }
        val (records, visitorId) = when (val read = progress.visitorStudyRecords(requestId, presentedToken, topic)) {
            is VisitorRead.Read -> read.value.records to read.value.visitorId
            VisitorRead.NoVisitor -> StudyTopicRecords.EMPTY to null
            VisitorRead.StorageUnavailable -> return rejected(requestId, action, StudyRejection.STORAGE_UNAVAILABLE, "topic=$topic")
        }
        val gate = reviewGateOf(requestId, visitorId)
        // 받는 범위 밖의 새 질문(`N10000` 부터)만 퀴즈 목록에서 빠진다(조각 5 의 계약(새 질문 N) 고침 1 의 4)
        val outOfRange = (available.staged.flatMap { it.questions } + available.integration.questions).count { StudyRetrieval.numberOf(it) == null }
        if (outOfRange > 0) requestLog.log(requestId, "study topic new questions out of range skipped topic=$topic count=$outOfRange", "warning")
        val state = try {
            topicStateOf(topic, available, records, gate)
        } catch (failure: ContentUnavailable) {
            return contentFailure(requestId, action, topic, failure)
        }
        requestLog.log(requestId, "study topic topic=$topic sections=${state.sections.size} open=${state.sections.count { it.state.open }} " +
            "reviewPending=${gate.pending ?: "unavailable"}")
        return StudyOutcome.Done(state)
    }

    // ── 예측 · 대조 ────────────────────────────────────────

    /** 쓸 수 있는 학습 콘텐츠 — 없는 주제 · 콘텐츠 없음 · 꼴 어긋남은 404(어느 경우에도 절의 글을 싣지 않는다) */
    private fun availableContentOf(requestId: String, action: String, topic: String): StudyOutcome<TopicContent.Available> =
        try {
            when (val content = contentOf(topic)) {
                is TopicContent.Available -> StudyOutcome.Done(content)
                TopicContent.NotFound -> rejected(requestId, action, StudyRejection.NOT_FOUND, "topic=$topic")
                is TopicContent.Unavailable -> rejected(requestId, action, StudyRejection.NOT_FOUND,
                    "topic=$topic reason=${content.reason.name.lowercase()}" + (content.problem?.let { " problem=$it" } ?: ""))
            }
        } catch (failure: ContentUnavailable) {
            contentFailure(requestId, action, topic, failure)
        }

    private fun writtenOutcome(content: TopicContent.Available, topic: String, outcome: StudyWriteOutcome, gate: ReviewGate,
                               blockedByReview: Boolean = false): StudyOutcome<StudyTopicState> = when (outcome) {
        is StudyWriteOutcome.Stored -> try {
            StudyOutcome.Done(topicStateOf(topic, content, outcome.records, gate, outcome.cookieToken, already = outcome.result == StudyWriteResult.ALREADY))
        } catch (_: ContentUnavailable) {
            StudyOutcome.Rejected(StudyRejection.CONTENT_UNAVAILABLE)
        }
        StudyWriteOutcome.IdTaken -> StudyOutcome.Rejected(StudyRejection.ID_TAKEN)
        StudyWriteOutcome.NotCurrent -> StudyOutcome.Rejected(if (blockedByReview) StudyRejection.REVIEW_PENDING else StudyRejection.NOT_CURRENT)
        StudyWriteOutcome.DailyLimitReached -> StudyOutcome.Rejected(StudyRejection.DAILY_LIMIT)
        StudyWriteOutcome.RecordFull -> StudyOutcome.Rejected(StudyRejection.RECORD_FULL)
        StudyWriteOutcome.NewVisitorRateLimited -> StudyOutcome.Rejected(StudyRejection.NEW_VISITOR_RATE_LIMITED)
        StudyWriteOutcome.StorageUnavailable -> StudyOutcome.Rejected(StudyRejection.STORAGE_UNAVAILABLE)
    }

    /**
     * 예측을 낸다 — 차례: 칸의 꼴(번호 · 주제 · 절 id · 글의 NUL · 길이 · 공백을 뺀 글자) → 지금 판의 학습 콘텐츠 → 기록(방문자 줄 잠금 아래에서
     * 같은 번호 → 남의 번호 → 이미 낸 절 → 그 절이 지금 PREDICT 인가 → 그날의 수 → 넣기). 첫 예측은 퀴즈의 첫 답과 같은 길로 방문자를 만든다
     */
    fun predict(requestId: String, presentedToken: String?, request: PredictionRequest): StudyOutcome<StudyTopicState> {
        val action = "prediction"
        val predictionId = request.predictionId?.takeIf(UUID_FORM::matches)?.let(UUID::fromString)
            ?: return rejected(requestId, action, StudyRejection.INVALID_REQUEST, "prediction id")
        val topic = request.topic?.takeIf(::isTopicPath) ?: return rejected(requestId, action, StudyRejection.INVALID_REQUEST, "topic")
        val sectionId = request.sectionId?.takeIf(ChatService::isSectionId) ?: return rejected(requestId, action, StudyRejection.INVALID_REQUEST, "section id")
        val text = request.prediction ?: return rejected(requestId, action, StudyRejection.INVALID_REQUEST, "prediction")
        val length = codePointsOf(text)
        // 제어 글자(NUL 포함 — PostgreSQL 의 글 칸은 NUL 을 담지 못한다) · 홀로 선 서로게이트는 저장소 장애가 아니라 잘못된 입력이다
        if (hasForbiddenCharacters(text)) return rejected(requestId, action, StudyRejection.INVALID_REQUEST, "control or lone surrogate length=$length")
        if (length > PREDICTION_MAX_CODE_POINTS) return rejected(requestId, action, StudyRejection.INVALID_REQUEST, "too long length=$length")
        if (text.codePoints().filter { !isWhiteSpace(it) }.count() < PREDICTION_MIN_CODE_POINTS) {
            return rejected(requestId, action, StudyRejection.INVALID_REQUEST, "too short length=$length")
        }
        val content = when (val read = availableContentOf(requestId, action, topic)) {
            is StudyOutcome.Done -> read.value
            is StudyOutcome.Rejected -> return read
            is StudyOutcome.Manual -> return read
        }
        val prediction = StudyPrediction(predictionId, topic, sectionId, content.sha, text, clock.instant())
        val (admit, release) = newVisitorLimit.forRequest()
        // 오늘의 복습이 남으면 새 절(PREDICT)의 예측을 받지 않는다(S4) — 잠금은 방문자 줄 잠금 밖에서 셈한다. 같은 번호의 재전송은 저장소가 이 판정보다 먼저 본다
        val gate = reviewGateFor(requestId, presentedToken)
        var blockedByReview = false
        val outcome = progress.submitPrediction(requestId, presentedToken, prediction, isCurrent = { records ->
            val predicting = stateOf(content, records, sectionId) == SectionState.PREDICT
            blockedByReview = predicting && gate.locks
            predicting && !gate.locks
        }, admit, release)
        if (blockedByReview && outcome == StudyWriteOutcome.NotCurrent) {
            requestLog.log(requestId, "study $action rejected(review_pending) topic=$topic section=$sectionId pending=${gate.pending}", "warning")
        }
        return writtenOutcome(content, topic, outcome, gate, blockedByReview)
    }

    /**
     * 대조를 낸다 — 차례: 칸의 꼴(번호 · 주제 · 절 id · 갈래 · 설명 — "달랐다"만 한 줄 설명 1 ~ 1,000 코드 포인트 · 나머지는 설명 없음) →
     * 지금 판의 학습 콘텐츠 → 기록(예측과 같은 묶음 · 그 절이 지금 CONTRAST 인가). 모르는 방문자는 만들지 않고 409
     */
    fun contrast(requestId: String, presentedToken: String?, request: ContrastRequest): StudyOutcome<StudyTopicState> {
        val action = "contrast"
        val contrastId = request.contrastId?.takeIf(UUID_FORM::matches)?.let(UUID::fromString)
            ?: return rejected(requestId, action, StudyRejection.INVALID_REQUEST, "contrast id")
        val topic = request.topic?.takeIf(::isTopicPath) ?: return rejected(requestId, action, StudyRejection.INVALID_REQUEST, "topic")
        val sectionId = request.sectionId?.takeIf(ChatService::isSectionId) ?: return rejected(requestId, action, StudyRejection.INVALID_REQUEST, "section id")
        val verdict = ContrastVerdict.entries.firstOrNull { it.name == request.verdict }
            ?: return rejected(requestId, action, StudyRejection.INVALID_REQUEST, "verdict")
        val explanation = request.explanation
        if (request.explanationMalformed) return rejected(requestId, action, StudyRejection.INVALID_REQUEST, "explanation")
        if (verdict == ContrastVerdict.DIFFERENT) {
            val length = explanation?.let(::codePointsOf) ?: 0
            val invalid = explanation == null || hasForbiddenCharacters(explanation) || explanation.codePoints().anyMatch(::breaksLine) ||
                explanation.codePoints().allMatch(::isWhiteSpace) || length > EXPLANATION_MAX_CODE_POINTS
            if (invalid) return rejected(requestId, action, StudyRejection.INVALID_REQUEST, "explanation length=$length")
        } else if (explanation != null) {
            return rejected(requestId, action, StudyRejection.INVALID_REQUEST, "explanation with verdict=${verdict.name}")
        }
        val content = when (val read = availableContentOf(requestId, action, topic)) {
            is StudyOutcome.Done -> read.value
            is StudyOutcome.Rejected -> return read
            is StudyOutcome.Manual -> return read
        }
        val contrast = StudyContrast(contrastId, topic, sectionId, verdict, explanation, clock.instant())
        val gate = reviewGateFor(requestId, presentedToken)
        // 판이 바뀌어 DONE 이 풀린 뒤 퀴즈 없는 새 절의 대조가 DONE 을 되살린다(T6a ① — 같은 묶음 안에서 판정 · 로그는 커밋된 뒤)
        var reportNote: ReportNote? = null
        val outcome = progress.submitContrast(requestId, presentedToken, contrast,
            isCurrent = { records -> stateOf(content, records, sectionId) == SectionState.CONTRAST },
            onSaved = { before, after, insert ->
                reportNote = studyDoneNote(content, topic, visitorLabelOf(presentedToken), { computeOf(content, before).integrationState == IntegrationState.DONE }, after, insert)
            })
        if (outcome is StudyWriteOutcome.Stored) reportNote?.let { requestLog.log(requestId, it.message, it.level) }
        return writtenOutcome(content, topic, outcome, gate)
    }

    // ── 인출 → 통합(S3b) ───────────────────────────────────

    /** 잠금 아래의 판정 — 넣었으면(또는 같은 번호의 재전송이면) 그 뒤의 기록 · 아니면 거절 */
    private sealed interface Locked {
        data class Stored(val records: StudyTopicRecords, val already: Boolean) : Locked
        data class Refused(val reason: StudyRejection, val why: String) : Locked
    }

    /** 인출의 POST 는 방문자를 만들지 않는다 — 쿠키 없음 · 모르는 토큰은 409 not_current(고침 1 의 10) */
    private fun visitorOf(requestId: String, action: String, presentedToken: String?): StudyOutcome<Long> =
        when (val found = learnerOf(requestId, action, presentedToken)) {
            is StudyOutcome.Done -> StudyOutcome.Done(found.value.visitor.id)
            else -> found as StudyOutcome.Rejected
        }

    /** [visitorOf] 와 같되 로그인한 계정까지 — 익명의 방문자면 계정이 null */
    private fun learnerOf(requestId: String, action: String, presentedToken: String?): StudyOutcome<VisitorLookup.Found> =
        when (val lookup = progress.identify(requestId, presentedToken)) {
            is VisitorLookup.Found -> StudyOutcome.Done(lookup)
            VisitorLookup.Unknown -> rejected(requestId, action, StudyRejection.NOT_CURRENT, "unknown visitor")
            VisitorLookup.Unavailable -> rejected(requestId, action, StudyRejection.STORAGE_UNAVAILABLE, "identify")
        }

    /**
     * 방문자 줄을 잠근 묶음에서 [work] 로 판정하고 넣는다 — [work] 는 잠금 아래에서 읽은 기록과 그 기록의 상태를 받는다. 응답은 넣은 뒤의 주제 상태.
     * 다른 방문자가 같은 번호를 막 넣었으면(키 위반) 409 id_taken · DB 오류는 503. 로그에는 갈래 · 주제 · 질문 번호 · 수만.
     * 새로 넣었으면 같은 묶음 안에서 통합이 DONE 이 되었나를 보고 보고를 넣는다(T6a ① — [studyDoneNote]) · 그 로그는 커밋된 뒤에 쓴다.
     * [visitorLabel] = 방문자 표지(보고 실패의 로그 — 토큰 해시의 앞자리)
     */
    private fun retrieveWrite(requestId: String, action: String, subject: String, visitorId: Long, topic: String, content: TopicContent.Available,
                              visitorLabel: String, work: (StudyRetrieveSession, Computed, StudyTopicRecords) -> Locked): StudyOutcome<StudyTopicState> {
        var reportNote: ReportNote? = null
        val locked = try {
            progress.inStudyLock(visitorId, topic) { session ->
                val records = session.records()
                val computed = computeOf(content, records)
                work(session, computed, records).also { locked ->
                    // 같은 번호의 재전송(already)은 넣은 것이 없다 — 판정하지 않는다. 쓰기 전 상태는 [work] 에 준 계산 그대로
                    if (locked is Locked.Stored && !locked.already) {
                        reportNote = studyDoneNote(content, topic, visitorLabel, { computed.integrationState == IntegrationState.DONE }, locked.records,
                            session::insertTopicReport)
                    }
                }
            }
        } catch (_: DuplicateKeyException) {
            return rejected(requestId, action, StudyRejection.ID_TAKEN, "$subject key taken")
        } catch (_: RecordFull) {
            return rejected(requestId, action, StudyRejection.RECORD_FULL, subject)
        } catch (error: DataAccessException) {
            requestLog.log(requestId, "study $action storage failed $subject: ${error.javaClass.simpleName}", "error")
            return StudyOutcome.Rejected(StudyRejection.STORAGE_UNAVAILABLE)
        }
        reportNote?.let { requestLog.log(requestId, it.message, it.level) }
        return when (locked) {
            is Locked.Refused -> rejected(requestId, action, locked.reason, "$subject ${locked.why}")
            is Locked.Stored -> try {
                topicStateOf(topic, content, locked.records, reviewGateOf(requestId, visitorId), already = locked.already).also {
                    requestLog.log(requestId, "study $action ${if (locked.already) "already" else "saved"} $subject")
                }.let { StudyOutcome.Done(it) }
            } catch (failure: ContentUnavailable) {
                contentFailure(requestId, action, topic, failure)
            }
        }
    }

    // ── 주제를 끝낼 때의 보고 ①(T6a) ──────────────────────

    /** 커밋된 뒤에 남길 보고의 로그 한 줄 */
    private class ReportNote(val message: String, val level: String)

    /** ①의 metrics 계산 — 시험이 계산의 예외를 만들려고 바꾼다(T-I3c). 프로덕션은 늘 [TopicReports.studyDoneMetrics] */
    internal var studyDoneMetrics: (List<String>, List<Pair<String?, QuestionStatus>>, StudyTopicRecords, Instant) -> String = TopicReports::studyDoneMetrics

    /** 방문자 표지 — 토큰 해시의 앞자리(히스토리의 `visitor_label` 과 같은 값 · 늘어나는 방문자 번호는 싣지 않는다) */
    private fun visitorLabelOf(presentedToken: String?): String =
        presentedToken?.let { VisitorToken.hash(it).take(StudyProgressService.VISITOR_LABEL_CHARS) } ?: "-"

    /**
     * ①의 판정 — 쓰기 전 기록에서 통합이 DONE 이 아니고([beforeDone] 이 거짓) 넣은 뒤 기록([after])에서 DONE 이면 그 판의 보고, 아니면 null.
     * 판정이 쓰기 전을 보아 DONE 이 그대로인 판의 같은 쓰기는 보고를 만들지 않는다. 새 DB 읽기가 없다(잠금 아래에서 이미 읽은 기록).
     * [beforeDone] 이 참이면 [after] 의 상태는 계산하지 않는다
     */
    private fun studyDoneReport(content: TopicContent.Available, topic: String, beforeDone: () -> Boolean, after: StudyTopicRecords): TopicReport? {
        if (beforeDone()) return null
        val computed = computeOf(content, after)
        if (computed.integrationState != IntegrationState.DONE) return null
        val questions = content.staged.flatMap { section -> computed.sectionQuestions[section.sectionId].orEmpty().map { section.sectionId to it } } +
            computed.integrationQuestions.map { null to it }
        val now = clock.instant()
        return TopicReport(UUID.randomUUID(), topic, TopicReportKind.STUDY_DONE, content.studyVersion, content.sha,
            studyDoneMetrics(content.staged.map { it.sectionId }, questions, after, now), now)
    }

    /**
     * ①을 판정하고 [insert](묶음 안의 savepoint 넣기)로 넣는다 — 계산의 Exception 은 stage=compute · 넣기의 Exception 은 stage=insert 로 바꾸고 던지지 않는다.
     * 단 넣기가 던진 DataAccessException 은 그대로 던진다 — 저장소가 savepoint 를 만들거나 되돌리지 못해 묶음을 이어 쓸 수 없다는 뜻이라 묶음 전체가 실패한다(설계가 받아들인 경우).
     * 전이가 아니면 null. 실패는 영구 손실이라 ERROR 에 메우는 데 필요한 값(주제 · 종류 · 판 · content_sha · 방문자 표지)을 싣는다(학습자의 글 · 토큰은 없다)
     */
    private fun studyDoneNote(content: TopicContent.Available, topic: String, visitorLabel: String, beforeDone: () -> Boolean, after: StudyTopicRecords,
                              insert: (TopicReport) -> TopicReportWrite): ReportNote? {
        val subject = "kind=${TopicReportKind.STUDY_DONE.word} topic=$topic version=${content.studyVersion}"
        val failed = "study report failed $subject content_sha=${content.sha} visitor=$visitorLabel"
        val report = try {
            studyDoneReport(content, topic, beforeDone, after) ?: return null
        } catch (error: Exception) {
            return ReportNote("$failed stage=compute: ${error.javaClass.simpleName}", "error")
        }
        val written = try {
            insert(report)
        } catch (error: DataAccessException) {
            throw error
        } catch (error: Exception) {
            TopicReportWrite.Failed(error.javaClass.simpleName)
        }
        return when (written) {
            TopicReportWrite.Saved -> ReportNote("study report saved $subject", "info")
            TopicReportWrite.Exists -> ReportNote("study report exists $subject", "info")
            TopicReportWrite.VisitorGone -> ReportNote("$failed stage=insert: VisitorGone", "error")
            is TopicReportWrite.Failed -> ReportNote("$failed stage=insert: ${written.failure}", "error")
        }
    }

    /** 학습자의 글(초안 · 답 · 연결 쓰기)이 받을 수 없는 까닭 — 공백을 뺀 10 ~ 4,000 코드 포인트 · 제어 글자 · 홀로 선 서로게이트. 받으면 null */
    private fun learnerTextProblem(text: String, minCodePoints: Int = PREDICTION_MIN_CODE_POINTS): String? {
        val length = codePointsOf(text)
        return when {
            hasForbiddenCharacters(text) -> "control or lone surrogate length=$length"
            length > PREDICTION_MAX_CODE_POINTS -> "too long length=$length"
            text.codePoints().filter { !isWhiteSpace(it) }.count() < minCodePoints -> "too short length=$length"
            else -> null
        }
    }

    /** 지금 판에 있는 질문(기존 · 새)인가 */
    private fun hasQuestion(content: TopicContent.Available, number: Int) =
        (content.staged.flatMap { it.questions } + content.integration.questions).any { StudyRetrieval.numberOf(it) == number }

    /** 같은 꼴의 앞부분 — 번호 · 주제 · 질문 · 지금 판의 학습 콘텐츠 · 그 판의 질문 · 방문자 */
    private class Target(val topic: String, val number: Int, val content: TopicContent.Available, val visitorId: Long)

    private fun targetOf(requestId: String, action: String, presentedToken: String?, topicValue: String?, questionLabel: String?): StudyOutcome<Target> {
        val topic = topicValue?.takeIf(::isTopicPath) ?: return rejected(requestId, action, StudyRejection.INVALID_REQUEST, "topic")
        val number = QuestionName.numberOf(questionLabel) ?: return rejected(requestId, action, StudyRejection.INVALID_REQUEST, "question")
        val content = when (val read = availableContentOf(requestId, action, topic)) {
            is StudyOutcome.Done -> read.value
            else -> return read as StudyOutcome.Rejected
        }
        if (!hasQuestion(content, number)) return rejected(requestId, action, StudyRejection.NOT_FOUND, "topic=$topic question=$number")
        val visitorId = when (val visitor = visitorOf(requestId, action, presentedToken)) {
            is StudyOutcome.Done -> visitor.value
            else -> return visitor as StudyOutcome.Rejected
        }
        return StudyOutcome.Done(Target(topic, number, content, visitorId))
    }

    /**
     * 힌트 한 칸을 연다(고침 1 의 7) — ANSWER 에서만 · 칸마다 새 초안(공백을 뺀 10 ~ 4,000자 · 앞 초안과 같은 글이면 422) · 세 칸까지(넘으면 409) ·
     * 같은 번호의 재전송은 처음 결과(already) · 그날의 힌트 300 칸
     */
    fun hint(requestId: String, presentedToken: String?, request: HintRequest): StudyOutcome<StudyTopicState> {
        val action = "hint"
        val hintId = request.hintId?.takeIf(UUID_FORM::matches)?.let(UUID::fromString)
            ?: return rejected(requestId, action, StudyRejection.INVALID_REQUEST, "hint id")
        val draft = request.draft ?: return rejected(requestId, action, StudyRejection.INVALID_REQUEST, "draft")
        learnerTextProblem(draft)?.let { return rejected(requestId, action, StudyRejection.INVALID_REQUEST, "draft $it") }
        val target = when (val read = targetOf(requestId, action, presentedToken, request.topic, request.question)) {
            is StudyOutcome.Done -> read.value
            else -> return read as StudyOutcome.Rejected
        }
        val now = clock.instant()
        val (dayStart, dayEnd) = progress.dayOf(now)
        val subject = "topic=${target.topic} question=${target.number}"
        return retrieveWrite(requestId, action, subject, target.visitorId, target.topic, target.content, visitorLabelOf(presentedToken)) { session, computed, records ->
            session.hintOwner(hintId)?.let { owner ->
                return@retrieveWrite if (owner.visitorId == target.visitorId && owner.topicPath == target.topic && owner.questionNumber == target.number)
                    Locked.Stored(records, already = false) else Locked.Refused(StudyRejection.ID_TAKEN, "hint id")
            }
            val status = computed.questionOf(target.number) ?: return@retrieveWrite Locked.Refused(StudyRejection.NOT_FOUND, "question")
            when {
                status.state != QuestionState.ANSWER -> Locked.Refused(StudyRejection.NOT_CURRENT, "state=${status.state}")
                status.hints.size >= minOf(HINT_SLOTS, status.question.hints.size) -> Locked.Refused(StudyRejection.NOT_CURRENT, "no hint left")
                status.hints.lastOrNull()?.draft == draft -> Locked.Refused(StudyRejection.INVALID_REQUEST, "same draft")
                session.count(StudyDailyCount.HINTS, dayStart, dayEnd) >= StudyProgressService.DAILY_HINT_LIMIT -> Locked.Refused(StudyRejection.DAILY_LIMIT, "hints")
                else -> {
                    session.insertHint(StudyHint(hintId, target.topic, target.number, status.hints.size + 1, draft, now))
                    Locked.Stored(session.records(), already = false)
                }
            }
        }
    }

    /**
     * 답 · 포기(고침 1 의 5 · 7 · 15) — 답은 ANSWER · RETRY 에서(→ CONFIRM · 둘째 시도인지는 서버가 센다) · 포기는 ANSWER 에서 `(포기)` 시도 + 틀림 + GIVE_UP 을
     * 한 묶음으로 · RETRY 에서 새 시도 없이(그 첫 시도에 학습자의 포기 표지 줄) · CONFIRM 이면 409. 같은 번호의 재전송은 처음 결과 ·
     * 남의 번호 · 위키의 번호는 409 id_taken · 답과 포기는 위키와 함께 그날의 시도 1,000
     */
    fun answer(requestId: String, presentedToken: String?, request: AnswerRequest): StudyOutcome<StudyTopicState> {
        val action = if (request.giveUp) "give up" else "answer"
        val attemptId = request.attemptId?.takeIf(UUID_FORM::matches)?.let(UUID::fromString)
            ?: return rejected(requestId, action, StudyRejection.INVALID_REQUEST, "attempt id")
        if (request.malformed) return rejected(requestId, action, StudyRejection.INVALID_REQUEST, "give up or answer")
        val text = if (request.giveUp) GIVE_UP_ANSWER else request.answer ?: return rejected(requestId, action, StudyRejection.INVALID_REQUEST, "answer")
        if (!request.giveUp) learnerTextProblem(text, ANSWER_MIN_CODE_POINTS)?.let { return rejected(requestId, action, StudyRejection.INVALID_REQUEST, "answer $it") }
        val target = when (val read = targetOf(requestId, action, presentedToken, request.topic, request.question)) {
            is StudyOutcome.Done -> read.value
            else -> return read as StudyOutcome.Rejected
        }
        val now = clock.instant()
        val (dayStart, dayEnd) = progress.dayOf(now)
        val subject = "topic=${target.topic} question=${target.number}" + if (request.giveUp) "" else " length=${codePointsOf(text)}"
        return retrieveWrite(requestId, action, subject, target.visitorId, target.topic, target.content, visitorLabelOf(presentedToken)) { session, computed, records ->
            session.attemptOwner(attemptId)?.let { owner ->
                val mine = owner.visitorId == target.visitorId && owner.study && owner.topicPath == target.topic && owner.questionNumber == target.number
                return@retrieveWrite if (mine) Locked.Stored(records, already = false) else Locked.Refused(StudyRejection.ID_TAKEN, "attempt id")
            }
            val status = computed.questionOf(target.number) ?: return@retrieveWrite Locked.Refused(StudyRejection.NOT_FOUND, "question")
            fun insert(kind: StudyAttemptKind, grade: Grade?): Locked {
                if (session.count(StudyDailyCount.ATTEMPTS, dayStart, dayEnd) >= StudyProgressService.DAILY_ATTEMPT_LIMIT) {
                    return Locked.Refused(StudyRejection.DAILY_LIMIT, "attempts")
                }
                val submission = AnswerSubmission(attemptId, target.topic, target.number, text, target.content.sha, status.question.hash)
                session.insertAttempt(NewStudyAttempt(submission, kind, (status.attempt?.ordinal ?: 0) + 1, status.hints.size,
                    status.question.answerElements.size, now, grade))
                return Locked.Stored(session.records(), already = false)
            }
            when {
                !request.giveUp && (status.state == QuestionState.ANSWER || status.state == QuestionState.RETRY) -> insert(StudyAttemptKind.ANSWER, null)
                !request.giveUp -> Locked.Refused(StudyRejection.NOT_CURRENT, "state=${status.state}")
                status.state == QuestionState.ANSWER -> insert(StudyAttemptKind.GIVE_UP, Grade.WRONG)
                status.state == QuestionState.RETRY -> {
                    session.insertChecks(listOf(StudyElementCheck(status.attempt!!.attemptId, ElementCheckSource.LEARNER, 0, null, null, now)))
                    Locked.Stored(session.records(), already = false)
                }
                // 확정이 409 content_changed 인 CONFIRM 은 빠져나갈 길로 포기를 받는다(고침 3 의 5) — 확정을 기다리던 시도는 채점 없이 남고 새 포기 시도가 끝낸다
                status.state == QuestionState.CONFIRM && confirmationBlocked(target, status.attempt!!) -> insert(StudyAttemptKind.GIVE_UP, Grade.WRONG)
                else -> Locked.Refused(StudyRejection.NOT_CURRENT, "state=${status.state}")
            }
        }
    }

    /** 그 시도의 확정이 409 content_changed 인가(옛 판을 못 읽고 요소 수가 다름) — 글 저장소의 장애는 판정하지 않는다(거짓) */
    private fun confirmationBlocked(target: Target, attempt: StudyAttemptRecord): Boolean =
        try {
            Versions(target.topic, target.content).questionOf(attempt) == VersionQuestion.Changed
        } catch (_: ContentUnavailable) {
            false
        }

    /** 이 방문자의 학습 시도 — 없거나 남의 것이면 409 not_current(남의 시도인지 알리지 않는다) */
    private fun ownAttemptOf(requestId: String, action: String, visitorId: Long, attemptId: UUID): StudyOutcome<StudyAttemptRecord> {
        val attempt = try {
            progress.studyAttemptOf(visitorId, attemptId)
        } catch (error: DataAccessException) {
            requestLog.log(requestId, "study $action storage failed: ${error.javaClass.simpleName}", "error")
            return StudyOutcome.Rejected(StudyRejection.STORAGE_UNAVAILABLE)
        }
        return attempt?.let { StudyOutcome.Done(it) } ?: rejected(requestId, action, StudyRejection.NOT_CURRENT, "no such study attempt")
    }

    /** 시도가 읽은 판의 질문 — 판이 바뀌어 요소를 알 수 없으면 409 content_changed */
    private fun versionQuestionOf(requestId: String, action: String, attempt: StudyAttemptRecord, content: TopicContent.Available): StudyOutcome<StudyQuestion> =
        try {
            when (val version = Versions(attempt.topicPath, content).questionOf(attempt)) {
                is VersionQuestion.Found -> StudyOutcome.Done(version.question)
                VersionQuestion.Changed -> rejected(requestId, action, StudyRejection.CONTENT_CHANGED, "topic=${attempt.topicPath} question=${attempt.questionNumber}")
            }
        } catch (failure: ContentUnavailable) {
            contentFailure(requestId, action, attempt.topicPath, failure)
        }

    /**
     * 확정(고침 1 의 8) — 그 시도의 판의 요소마다 있음 · 없음(수가 다르면 422) → 학습자의 요소 줄 + 채점(모두 있음 맞음 · 하나 이상 부분 · 없음 틀림)을
     * 한 묶음으로. CONFIRM 의 그 시도가 아니면 409 · 이미 확정했으면 처음 채점(already) · 그날 확정한 시도 300
     */
    fun confirm(requestId: String, presentedToken: String?, request: ConfirmationRequest): StudyOutcome<StudyTopicState> {
        val action = "confirmation"
        val attemptId = request.attemptId?.takeIf(UUID_FORM::matches)?.let(UUID::fromString)
            ?: return rejected(requestId, action, StudyRejection.INVALID_REQUEST, "attempt id")
        val present = request.elements ?: return rejected(requestId, action, StudyRejection.INVALID_REQUEST, "elements")
        val visitorId = when (val visitor = visitorOf(requestId, action, presentedToken)) {
            is StudyOutcome.Done -> visitor.value
            else -> return visitor as StudyOutcome.Rejected
        }
        val attempt = when (val read = ownAttemptOf(requestId, action, visitorId, attemptId)) {
            is StudyOutcome.Done -> read.value
            else -> return read as StudyOutcome.Rejected
        }
        val content = when (val read = availableContentOf(requestId, action, attempt.topicPath)) {
            is StudyOutcome.Done -> read.value
            else -> return read as StudyOutcome.Rejected
        }
        val question = when (val read = versionQuestionOf(requestId, action, attempt, content)) {
            is StudyOutcome.Done -> read.value
            else -> return read as StudyOutcome.Rejected
        }
        if (present.size != question.answerElements.size) {
            return rejected(requestId, action, StudyRejection.INVALID_REQUEST, "elements=${present.size} expected=${question.answerElements.size}")
        }
        val now = clock.instant()
        val (dayStart, dayEnd) = progress.dayOf(now)
        val grade = StudyRetrieval.gradeOf(present)
        val subject = "topic=${attempt.topicPath} question=${attempt.questionNumber} grade=$grade"
        return retrieveWrite(requestId, action, subject, visitorId, attempt.topicPath, content, visitorLabelOf(presentedToken)) { session, computed, records ->
            val stored = records.attempts.firstOrNull { it.attemptId == attemptId } ?: return@retrieveWrite Locked.Refused(StudyRejection.NOT_CURRENT, "attempt")
            if (stored.grade != null) {
                return@retrieveWrite if (stored.kind == StudyAttemptKind.ANSWER) Locked.Stored(records, already = true)
                else Locked.Refused(StudyRejection.NOT_CURRENT, "give up")
            }
            val status = computed.questionOf(attempt.questionNumber)
            when {
                status?.state != QuestionState.CONFIRM || status.attempt?.attemptId != attemptId -> Locked.Refused(StudyRejection.NOT_CURRENT, "state=${status?.state}")
                session.count(StudyDailyCount.CONFIRMATIONS, dayStart, dayEnd) >= StudyProgressService.DAILY_CONFIRMATION_LIMIT ->
                    Locked.Refused(StudyRejection.DAILY_LIMIT, "confirmations")
                else -> {
                    session.insertChecks(present.mapIndexed { index, value -> StudyElementCheck(attemptId, ElementCheckSource.LEARNER, index + 1, value, null, now) })
                    session.insertGrade(attemptId, grade, now)
                    Locked.Stored(session.records(), already = false)
                }
            }
        }
    }

    /** 잠금 아래에서 본 제안의 자리 — [STORED] = 그 시도의 CONFIRM 이고 저장된 제안(실패 포함)이 있다 · [OPEN] = CONFIRM 이고 제안이 없다 */
    private enum class SuggestionGate { NOT_CONFIRMING, STORED, OPEN }

    /**
     * 채점 제안(고침 1 의 11 · 13 · 고침 3 의 3 · 4) — 차례: 잠금 아래에서 계산한 상태가 그 시도의 CONFIRM 일 때만(아니면 Claude · 한도를 쓰지 않고 409) →
     * 저장된 제안이 있으면 그것(실패였으면 manual · 부르지 않는다) → 로그인한 계정의 요청일 때만(아니면 403 login_required manual) → 러너가 설정되어 있을 때만(아니면 한도를 쓰지 않고 503 manual) →
     * 점유(`GradingClaimPort` — 남이 쥐면 409 in_progress · 장애면 503 unavailable) → 점유 뒤 잠금 아래에서 다시(이미 확정 · 저장이면 한도 · Claude 없이) → 로그인도 다시(그 사이 끊겼으면 403) →
     * 하루 한도(점유를 쥔 쪽만 — 걸리면 저장 없이 429 · 장애면 저장 없이 503) → Claude(잠금 없이 · 기한 60초) → 저장(자리가 찬 `busy` 와 실행 자리의 한도는 저장 없이 429).
     * 표지 줄은 요소 줄이 이미 있으면 넣지 않는다. 확정 뒤에 도착한 제안은 저장만 한다(화면의 상태가 CONFIRM 이 아니어서 싣지 않는다)
     */
    fun suggest(requestId: String, presentedToken: String?, attemptIdValue: String?): StudyOutcome<StudyTopicState> {
        val action = "suggestion"
        val attemptId = attemptIdValue?.takeIf(UUID_FORM::matches)?.let(UUID::fromString)
            ?: return rejected(requestId, action, StudyRejection.INVALID_REQUEST, "attempt id")
        val learner = when (val found = learnerOf(requestId, action, presentedToken)) {
            is StudyOutcome.Done -> found.value
            else -> return found as StudyOutcome.Rejected
        }
        val visitorId = learner.visitor.id
        val attempt = when (val read = ownAttemptOf(requestId, action, visitorId, attemptId)) {
            is StudyOutcome.Done -> read.value
            else -> return read as StudyOutcome.Rejected
        }
        val topic = attempt.topicPath
        val subject = "topic=$topic question=${attempt.questionNumber}"
        val content = when (val read = availableContentOf(requestId, action, topic)) {
            is StudyOutcome.Done -> read.value
            else -> return read as StudyOutcome.Rejected
        }
        fun respondWith(records: StudyTopicRecords): StudyOutcome<StudyTopicState> = try {
            StudyOutcome.Done(topicStateOf(topic, content, records, reviewGateOf(requestId, visitorId)))
        } catch (failure: ContentUnavailable) {
            contentFailure(requestId, action, topic, failure)
        }
        /** 제안의 줄을 넣는다 — 표지 줄(요소 0)은 그 시도에 claude 요소 줄이 이미 있으면 넣지 않는다(고침 3 의 3) */
        fun store(rows: List<StudyElementCheck>): StudyTopicRecords = progress.inStudyLock(visitorId, topic) { session ->
            val hasElements = session.records().checks.any { it.attemptId == attemptId && it.source == ElementCheckSource.CLAUDE && it.elementNo > 0 }
            val kept = if (hasElements) rows.filter { it.elementNo > 0 } else rows
            if (kept.isNotEmpty()) session.insertChecks(kept)
            session.records()
        }
        /** 잠금 아래에서 그 시도가 아직 CONFIRM 이고 저장된 제안이 없는가 */
        fun gateOf(): Pair<SuggestionGate, StudyTopicRecords> = progress.inStudyLock(visitorId, topic) { session ->
            val records = session.records()
            val status = computeOf(content, records).questionOf(attempt.questionNumber)
            val gate = when {
                status?.state != QuestionState.CONFIRM || status.attempt?.attemptId != attemptId -> SuggestionGate.NOT_CONFIRMING
                records.checks.any { it.attemptId == attemptId && it.source == ElementCheckSource.CLAUDE } -> SuggestionGate.STORED
                else -> SuggestionGate.OPEN
            }
            gate to records
        }
        fun passed(gate: SuggestionGate, records: StudyTopicRecords): StudyOutcome<StudyTopicState>? = when (gate) {
            SuggestionGate.NOT_CONFIRMING -> rejected(requestId, action, StudyRejection.NOT_CURRENT, "$subject not confirming")
            SuggestionGate.STORED -> respondWith(records).also { requestLog.log(requestId, "study $action stored $subject") }
            SuggestionGate.OPEN -> null
        }

        try {
            val (gate, records) = gateOf()
            passed(gate, records)?.let { return it }
        } catch (error: DataAccessException) {
            return storageFailed(requestId, action, error)
        }
        val account = learner.account ?: return loginRequired(requestId, action, subject)
        val question = when (val read = versionQuestionOf(requestId, action, attempt, content)) {
            is StudyOutcome.Done -> read.value
            else -> return read as StudyOutcome.Rejected
        }
        val prompt = GradingPrompt.of(question.text, question.answerElements, attempt.answer)
        return suggestionTail(requestId, action, subject, presentedToken, account, attemptId, attempt.answer, question.answerElements.size, prompt,
            recheck = { val (gate, records) = gateOf(); passed(gate, records) }, store = ::store, respond = ::respondWith)
    }

    private fun storageFailed(requestId: String, action: String, error: DataAccessException): StudyOutcome.Rejected {
        requestLog.log(requestId, "study $action storage failed: ${error.javaClass.simpleName}", "error")
        return StudyOutcome.Rejected(StudyRejection.STORAGE_UNAVAILABLE)
    }

    private fun loginRequired(requestId: String, action: String, subject: String): StudyOutcome.Manual {
        requestLog.log(requestId, "study $action rejected(login_required) $subject")
        return StudyOutcome.LOGIN_REQUIRED
    }

    /**
     * 채점 제안의 뒤쪽 — 학습 흐름의 제안과 복습의 제안(S4)이 함께 쓴다. 차례: 러너가 설정됨(아니면 한도를 쓰지 않고 503 manual) → 점유(남이 쥐면 409 in_progress ·
     * 장애면 503 unavailable) → 점유 뒤 잠금 아래에서 다시([recheck] — null 이 아니면 그 결과로 끝) → 로그인도 다시([account] 의 세션이 아니면 저장 없이 403) → 하루 한도(걸리면 저장 없이 429 · 장애면 저장 없이 503) →
     * Claude([prompt] · 잠금 없이 · 기한 60초 · 실행 자리가 부르지 않고 거절하면([neverRan]) 센 수를 돌려주고 저장 없이 429 — 다시 부를 수 있다) → [store](요소 줄 또는 표지 줄) → [respond]. 점유 뒤 제안 줄을 남기지 못하고 끝나는 길은 점유를 푼다(고침 4 의 3)
     */
    private fun <R, T> suggestionTail(requestId: String, action: String, subject: String, presentedToken: String?, account: SessionAccount, attemptId: UUID, learnerAnswer: String,
                                      count: Int, prompt: String, recheck: () -> StudyOutcome<T>?, store: (List<StudyElementCheck>) -> R,
                                      respond: (R) -> StudyOutcome<T>): StudyOutcome<T> {
        if (!grader.available) {
            requestLog.log(requestId, "study $action rejected(unavailable) no runner $subject", "warning")
            return StudyOutcome.Manual("unavailable", tooMany = false)
        }
        // 점유 — DB 잠금을 쥐지 않고. 장애는 표지 줄 없이 503(풀리면 다시 부를 수 있다)
        val claimed = gradingClaim.acquire(attemptId)
        when (claimed.access) {
            GradingAccess.GRANTED -> Unit
            GradingAccess.REFUSED -> return rejected(requestId, action, StudyRejection.IN_PROGRESS, subject)
            GradingAccess.UNAVAILABLE -> {
                requestLog.log(requestId, "study $action rejected(unavailable) claim outage $subject", "warning")
                return StudyOutcome.Manual("unavailable", tooMany = false)
            }
        }
        fun releaseClaim() = claimed.token?.let { gradingClaim.release(attemptId, it) }
        fun marker() = listOf(StudyElementCheck(attemptId, ElementCheckSource.CLAUDE, 0, null, null, clock.instant()))
        // 점유 뒤 다시 — 그 사이 확정되었거나 다른 곳이 저장했으면 한도 · Claude 를 쓰지 않는다
        try {
            recheck()?.let { return it }
        } catch (error: DataAccessException) {
            releaseClaim()
            return storageFailed(requestId, action, error)
        }
        // 로그인도 다시 — 여기까지 기다리는 사이 정지 · 로그아웃 · 탈퇴했으면 부르지 않는다
        when (val current = progress.identify(requestId, presentedToken)) {
            VisitorLookup.Unavailable -> {
                releaseClaim()
                return rejected(requestId, action, StudyRejection.STORAGE_UNAVAILABLE, "identify")
            }
            else -> if ((current as? VisitorLookup.Found)?.account?.accountId != account.accountId) {
                releaseClaim()
                return loginRequired(requestId, action, subject)
            }
        }
        // 하루 한도 — 점유를 쥔 쪽만 쓴다. 걸려도 저장하지 않는다(저장하면 그 시도는 제안을 영영 받지 못한다)
        fun limited(code: String): StudyOutcome.Manual {
            requestLog.log(requestId, "study $action rejected($code) $subject", "warning")
            releaseClaim()
            return StudyOutcome.Manual(code, tooMany = true)
        }
        val used = when (val use = gradingQuota.use(account)) {
            is QuotaUse.Granted -> use
            QuotaUse.PersonLimit -> return limited("daily_limit")
            QuotaUse.EveryoneLimit -> return limited("daily_limit_all")
            QuotaUse.Unavailable -> {
                requestLog.log(requestId, "study $action rejected(unavailable) quota outage $subject", "warning")
                releaseClaim()
                return StudyOutcome.Manual("unavailable", tooMany = false)
            }
        }
        val result = try {
            grader.ask(requestId, prompt, clock.instant().plus(SUGGESTION_TIMEOUT))
        } catch (error: Exception) {
            requestLog.log(requestId, "study $action grader failed: ${error.javaClass.simpleName}", "error")
            EscalateResult.Refused(EscalateRefusal.UNAVAILABLE)
        }
        val now = clock.instant()
        val failure: StudyOutcome.Manual?
        val rows: List<StudyElementCheck>
        when (result) {
            is EscalateResult.Answered -> {
                val parsed = GradingPrompt.parse(result.text, count, learnerAnswer, ::isWhiteSpace)
                failure = if (parsed == null) StudyOutcome.Manual("malformed", tooMany = false) else null
                rows = parsed?.mapIndexed { index, element -> StudyElementCheck(attemptId, ElementCheckSource.CLAUDE, index + 1, element.present, element.quote, now) }
                    ?: marker()
                requestLog.log(requestId, "study $action answered $subject elements=$count " +
                    if (parsed == null) "malformed" else "present=${parsed.count { it.present == true }} absent=${parsed.count { it.present == false }} " +
                        "unquoted=${parsed.count { it.present == null }}")
            }
            is EscalateResult.Refused -> {
                val refused = StudyOutcome.Manual(result.reason.name.lowercase(), tooMany = result.reason.neverRan)
                requestLog.log(requestId, "study $action refused(${result.reason.name.lowercase()}) $subject", "warning")
                // 부르지 않은 거절은 나중에 풀린다 — 센 수를 돌려주고 점유만 푼다(점유가 먼저 풀리면 다시 온 요청이 아직 돌려주지 않은 수에 걸린다)
                if (result.reason.neverRan) {
                    gradingQuota.giveBack(used)
                    releaseClaim()
                    return refused
                }
                failure = refused
                rows = marker()
            }
        }
        val stored = try {
            store(rows)
        } catch (error: DataAccessException) {
            return storageFailed(requestId, action, error)
        }
        return failure ?: respond(stored)
    }

    /**
     * 연결 쓰기(고침 1 의 9) — 통합이 CONNECT 일 때만 · 연결 쓰기의 수만큼 칸마다 공백을 뺀 10 ~ 4,000자 · 같은 번호의 재전송은 처음 결과 ·
     * 그날의 연결 쓰기 300 줄. 칸이 여럿이면 둘째 칸부터의 번호는 첫 번호에서 이름 기반으로 만든다(`<번호>/<칸>`)
     */
    fun connect(requestId: String, presentedToken: String?, request: ConnectionRequest): StudyOutcome<StudyTopicState> {
        val action = "connection"
        val connectionId = request.connectionId?.takeIf(UUID_FORM::matches)?.let(UUID::fromString)
            ?: return rejected(requestId, action, StudyRejection.INVALID_REQUEST, "connection id")
        val topic = request.topic?.takeIf(::isTopicPath) ?: return rejected(requestId, action, StudyRejection.INVALID_REQUEST, "topic")
        val texts = request.texts ?: return rejected(requestId, action, StudyRejection.INVALID_REQUEST, "texts")
        texts.forEachIndexed { index, text -> learnerTextProblem(text)?.let { return rejected(requestId, action, StudyRejection.INVALID_REQUEST, "text ${index + 1} $it") } }
        val content = when (val read = availableContentOf(requestId, action, topic)) {
            is StudyOutcome.Done -> read.value
            else -> return read as StudyOutcome.Rejected
        }
        val expected = content.integration.connectingQuestions.size
        if (texts.size != expected) return rejected(requestId, action, StudyRejection.INVALID_REQUEST, "texts=${texts.size} expected=$expected")
        val visitorId = when (val visitor = visitorOf(requestId, action, presentedToken)) {
            is StudyOutcome.Done -> visitor.value
            else -> return visitor as StudyOutcome.Rejected
        }
        val now = clock.instant()
        val (dayStart, dayEnd) = progress.dayOf(now)
        val rows = texts.mapIndexed { index, text ->
            val slot = index + 1
            StudyConnection(if (slot == 1) connectionId else UUID.nameUUIDFromBytes("$connectionId/$slot".toByteArray(Charsets.UTF_8)), topic, slot, text, now)
        }
        return retrieveWrite(requestId, action, "topic=$topic texts=${texts.size}", visitorId, topic, content, visitorLabelOf(presentedToken)) { session, computed, records ->
            session.connectionOwner(connectionId)?.let { owner ->
                return@retrieveWrite if (owner.visitorId == visitorId && owner.topicPath == topic) Locked.Stored(records, already = false)
                else Locked.Refused(StudyRejection.ID_TAKEN, "connection id")
            }
            when {
                // 이미 낸 연결 쓰기를 다른 번호로 다시 내면 처음 글 그대로 already(고침 2 의 9 · 덧붙임 가)
                records.connections.isNotEmpty() -> Locked.Stored(records, already = true)
                computed.integrationState != IntegrationState.CONNECT -> Locked.Refused(StudyRejection.NOT_CURRENT, "integration=${computed.integrationState}")
                session.count(StudyDailyCount.CONNECTIONS, dayStart, dayEnd) + rows.size > StudyProgressService.DAILY_CONNECTION_LIMIT ->
                    Locked.Refused(StudyRejection.DAILY_LIMIT, "connections")
                else -> {
                    session.insertConnections(rows)
                    Locked.Stored(session.records(), already = false)
                }
            }
        }
    }

    // ── 오늘의 복습(S4) ────────────────────────────────────

    /** (판의 SHA, 주제) → 기존 질문으로 쪼갠 결과(오늘의 복습 · 새 절의 잠금) — 위키의 오늘 복습할 것과 같은 기억([QuizSplitMemory]) */
    private val reviewSplits = QuizSplitMemory(QuizService.CONTENT_CACHE_SIZE)

    /** 지금 판의 기존 질문(`1-question.md` · `3-answer.md`) — 새 질문은 [ReviewContents.splitOf] 가 이 요청에서 읽은 학습 콘텐츠로 더한다 */
    private fun reviewSplitOf(head: String, topic: String): QuizSplitResult? = reviewSplits.at(head, topic) {
        readAt(head, "$topic/1-question.md")?.let { QuizSplitter.split(it, readAt(head, "$topic/3-answer.md") ?: "") }
    }

    /** 학습 콘텐츠의 새 질문 — 저장 번호 `-k` · 글 · 해시는 읽는 도메인의 것 */
    private fun newQuestionsOf(content: TopicContent.Available): List<QuizQuestion> =
        (content.staged.flatMap { it.questions } + content.integration.questions).mapNotNull { question ->
            StudyRetrieval.numberOf(question)?.takeIf(QuestionName::isNew)?.let { QuizQuestion(it, null, question.text, question.hash) }
        }

    /** 깃 저장이 싣는 질문 — 오늘의 복습과 달리 새 질문을 읽지 못한 장애도 던진다(빠진 채로 올리지 않게) */
    override fun questionsAt(head: String, topic: String, withNew: Boolean): List<QuizQuestion> {
        val split = reviewSplitOf(head, topic) as? QuizSplitResult.Split ?: return emptyList()
        val content = if (withNew) contentOf(topic, head) as? TopicContent.Available else null
        return split.questions + content?.let(::newQuestionsOf).orEmpty()
    }

    /**
     * 오늘의 복습의 바탕 — 보이는 시도(채점 없는 복습 시도는 빠진다)를 지금 판의 질문마다 접은 일정([ReviewCalculation] — 위키의 오늘 복습할 것과 같은 계산).
     * [due] = 오늘 복습일인 지금 질문(다음 복습일 · 주제 · 번호의 차례). 글 저장소의 장애는 [ContentUnavailable]
     */
    private class ReviewBasis(val contents: ReviewContents, private val attempts: List<AttemptSummary>, val calculated: ReviewProgress, val due: List<ReviewItem>,
                              val truncated: Boolean) {
        private val byKey = calculated.items.associateBy { ReviewQuestionKey(it.topic, it.question.number, it.question.hash) }
        /** 지금 판의 그 질문(같은 번호 · 같은 해시)의 일정 — 지금 판의 질문이 아니면 null */
        fun itemOf(key: ReviewQuestionKey): ReviewItem? = byKey[key]
        /** 그 질문(해시가 지금 판과 달라도)의 일정 — 풀 수 없게 된 대기 시도의 칸 */
        fun progressOf(key: ReviewQuestionKey): QuestionProgress = itemOf(key)?.progress ?: ReviewSchedule.progressOf(
            attempts.filter { it.topicPath == key.topicPath && it.questionNumber == key.questionNumber && it.questionHash == key.questionHash }.map { it.reviewed() })
    }

    /**
     * [contents] = 이 요청의 판 · 학습 콘텐츠(쓰기 뒤의 목록은 쓰기의 것을 그대로 — 한 요청에서 주제마다 한 번 판정). 학습 콘텐츠를 읽을 수 없는 주제의
     * 새 질문의 시도는 계산 전에 뺀다(조각 5 의 계약(새 질문 N) 고침 2 의 1 — 항목 · 빠진 수 · 창에 들지 않는다)
     */
    private fun reviewBasisOf(requestId: String, attempts: List<AttemptSummary>, now: java.time.Instant,
                              contents: ReviewContents = ReviewContents(requestId, currentHead())): ReviewBasis {
        // 창과 잘림은 읽은 원래 줄로(기준의 식 — 고침 3 의 4) · 그 창에서 이 요청에 보이지 않는 새 질문의 줄을 뺀다
        val kept = attempts.takeLast(QuizService.REVIEW_ATTEMPT_LIMIT).filter { contents.shows(it.topicPath, it.questionNumber) }
        val newTopics = kept.filter { QuestionName.isNew(it.questionNumber) }.map { it.topicPath }.toSet()
        val computed = ReviewCalculation.progressOf(kept) { topic -> contents.splitOf(topic, withNew = topic in newTopics) }
        // 글이 바뀐(같은 해시의 시도가 없는) 새 질문은 빠진 수로 센다 — 새 질문은 다시 풀 길이 없어 조용히 빠지면 알 수 없다(고침 1 의 덧붙임 다).
        // 기존 질문은 지금처럼 세지 않는다(위키에서 새 글로 다시 푼다)
        val keptKeys = kept.map { ReviewQuestionKey(it.topicPath, it.questionNumber, it.questionHash) }.toSet()
        val changedNew = computed.items.count { QuestionName.isNew(it.question.number) && ReviewQuestionKey(it.topic, it.question.number, it.question.hash) !in keptKeys }
        val calculated = computed.copy(missingQuestions = computed.missingQuestions + changedNew)
        val today = ReviewSchedule.dateOf(now)
        return ReviewBasis(contents, kept, calculated, calculated.items.filter { it.progress.isDueOn(today) }.sortedWith(ReviewCalculation.ORDER),
            attempts.size > QuizService.REVIEW_ATTEMPT_LIMIT)
    }

    /**
     * 오늘 목록의 자리(고침 2 의 1) — 자리 = 채점 대기(날짜와 상관없이) · 오늘 낸 것 · 오늘 채점된 것의 복습 시도(질문마다 가장 나중 것).
     * 상한 수 = 그 자리들의 질문 수(지금 판의 해시와 상관없이 — 판이 바뀌어도 상한이 풀리지 않는다). [started] = 보이는 자리(지금 판의 질문 + 채점 대기는
     * 해시가 달라도 — 포기로만 끝낼 수 있다) · [fresh] = 아직 시작하지 않은 복습일 질문을 `상한 − 자리 수` 개까지 · [remaining] = 그 밖으로 밀린 수
     */
    private class ReviewSlots(val started: Map<ReviewQuestionKey, ReviewAttemptRecord>, val fresh: List<ReviewItem>, val remaining: Int) {
        /** 끝내지 않은 항목 수 — 새 절의 잠금 */
        val pending: Int get() = started.values.count { it.grade == null } + fresh.size

        /** 그 질문(주제 · 번호 — 해시와 상관없이)의 채점 대기 시도 */
        fun pendingOf(topic: String, number: Int): ReviewAttemptRecord? =
            started.values.firstOrNull { it.topicPath == topic && it.questionNumber == number && it.grade == null }
    }

    private fun slotsOf(basis: ReviewBasis, review: ReviewRecords): ReviewSlots {
        val all = LinkedHashMap<ReviewQuestionKey, ReviewAttemptRecord>()
        // 학습 콘텐츠를 읽을 수 없는 주제의 새 질문의 복습 시도는 이 요청에서 자리 · 상한 · 관문에 들지 않는다(대기는 그대로 남는다 — 고침 2 의 1)
        review.attempts.filter { basis.contents.shows(it.topicPath, it.questionNumber) }.forEach { all[it.key] = it }   // 낸 시각의 차례라 뒤의 것이 남는다
        val started = all.filter { (key, attempt) -> basis.itemOf(key) != null || attempt.grade == null }
        val startedQuestions = all.keys.map { it.topicPath to it.questionNumber }.toSet()
        val notStarted = basis.due.filter { (it.topic to it.question.number) !in startedQuestions }
        val room = (REVIEW_DAILY_CAP - all.size).coerceAtLeast(0)
        return ReviewSlots(started, notStarted.take(room), (notStarted.size - room).coerceAtLeast(0))
    }

    /**
     * 한 요청의 판([head])과 주제마다의 학습 콘텐츠 — 판마다 기억한 [contentOf] 위의 얇은 판정: 요청 안에서 주제마다 한 번(같은 요청에서 실패하는 읽기를
     * 되풀이하지 않는다 · WARN 은 주제마다 한 줄) · 장애의 판정은 요청을 넘어 기억하지 않는다(장애가 풀리면 다음 요청에서 돌아온다). 오늘의 목록 · 관문([slotsOf]) ·
     * 복습의 쓰기가 이것을 묻는다. "읽을 수 없다" = 그 판의 결과가 기억에 없고 읽기도 장애(`ContentUnavailable`)다 — 그 주제의 새 질문은 이 요청에서
     * 보이지 않고([shows]) · 기존 질문이 콘텐츠를 물으면([of]) 기준처럼 그 장애를 던진다(503) — 조각 5 의 계약(새 질문 N) 고침 2 의 1 · 3 · 고침 3 의 1 · 2
     */
    private inner class ReviewContents(private val requestId: String, val head: String) {
        private val read = HashMap<String, Result<TopicContent.Available?>>()
        private val versions = HashMap<String, Versions?>()

        private fun readingOf(topic: String): Result<TopicContent.Available?> = read.getOrPut(topic) {
            try {
                Result.success(contentOf(topic, head) as? TopicContent.Available)
            } catch (failure: ContentUnavailable) {
                requestLog.log(requestId, "study review content unavailable topic=$topic: ${failure.cause?.javaClass?.simpleName}", "warning")
                Result.failure(failure)
            }
        }

        /** 그 주제의 학습 콘텐츠 — 쓸 수 없으면(없음 · 꼴 어긋남) null(self 모드) · 장애면 [ContentUnavailable](이 요청에서 처음 난 그것) */
        fun of(topic: String): TopicContent.Available? = readingOf(topic).getOrThrow()

        /** 그 질문이 이 요청에서 보이는가 — 기존 질문은 늘 · 새 질문은 그 주제의 학습 콘텐츠를 이 요청에서 읽을 수 있을 때(없음 · 꼴 어긋남은 읽은 것 — "없는 질문") */
        fun shows(topic: String, number: Int): Boolean = !QuestionName.isNew(number) || !isTopicPath(topic) || readingOf(topic).isSuccess

        /**
         * 오늘의 복습이 대는 질문 — 기존 질문(판으로 기억한 쪼갬) + [withNew] 면 이 요청에서 읽은 학습 콘텐츠의 새 질문(저장 번호 `-k` · 글 · 해시는 읽는 도메인의 것 —
         * 계약 5 · 고침 1 의 2). 학습 콘텐츠가 없거나 꼴이 어긋나거나 장애면 기존 질문만(장애 주제의 새 질문의 시도는 이미 [shows] 로 빠졌다)
         */
        fun splitOf(topic: String, withNew: Boolean): QuizSplitResult? {
            val split = reviewSplitOf(head, topic)
            if (!withNew || split !is QuizSplitResult.Split) return split
            val content = readingOf(topic).getOrNull() ?: return split
            return split.copy(questions = split.questions + newQuestionsOf(content))
        }

        /** 지금 판의 그 질문(오늘의 복습이 대는 질문 — 없으면 null) */
        fun questionOf(topic: String, number: Int): QuizQuestion? =
            (splitOf(topic, withNew = QuestionName.isNew(number)) as? QuizSplitResult.Split)?.questions?.firstOrNull { it.number == number }

        fun versionsOf(topic: String): Versions? = versions.getOrPut(topic) { of(topic)?.let { Versions(topic, it) } }
        /** elements 모드의 질문(고침 2 의 5) — 지금 판의 학습 콘텐츠에 그 질문이 있고 정답 요소가 하나 이상. 아니면 null(self) */
        fun studyQuestionOf(topic: String, number: Int): StudyQuestion? =
            versionsOf(topic)?.currentQuestion(number)?.takeIf { it.answerElements.isNotEmpty() }

        /** 확정 대기 시도의 판(요소)을 읽을 수 없는가(고침 2 의 2) — 콘텐츠가 없어짐 · 꼴이 어긋남 · 판이 바뀌어 요소 수가 다름 */
        fun unreadable(attempt: ReviewAttemptRecord): Boolean {
            val versions = versionsOf(attempt.topicPath) ?: return true
            return versions.questionAt(attempt.contentSha, attempt.questionNumber, attempt.elementCount) == VersionQuestion.Changed
        }
    }

    /** 아직 시작하지 않은 질문에 서버가 고를 바꾼 질문 — 채점된 복습 시도 수 mod 바꾼 질문 수(0 부터 · 바꾼 질문이 없으면 null) */
    private fun variantFor(studyQuestion: StudyQuestion?, key: ReviewQuestionKey, review: ReviewRecords): Int? {
        val count = studyQuestion?.rephrasedQuestions?.size ?: 0
        return if (count == 0) null else (review.gradedCounts[key] ?: 0) % count
    }

    /** 목록의 차례 — 다음 복습일(날짜 없는 익힘은 맨 끝) · 주제 · 기존 질문의 번호순 뒤에 새 질문의 수의 차례(저장된 음수로 정렬하지 않는다 — 고침 1 의 5) */
    private val reviewOrder: Comparator<ReviewTodayItem> =
        compareBy<ReviewTodayItem, java.time.LocalDate?>(nullsLast()) { it.progress.nextReviewOn }.thenBy { it.topic }
            .thenBy { QuestionName.isNew(it.number) }.thenBy { kotlin.math.abs(it.number) }

    /** 오늘의 복습 목록 — 끝내지 않은 것을 차례대로, 오늘 끝낸 것을 끝에. 글 저장소의 장애는 [ContentUnavailable] */
    private fun todayOf(basis: ReviewBasis, review: ReviewRecords, already: Boolean? = null): ReviewToday {
        val slots = slotsOf(basis, review)
        val contents = basis.contents
        fun answerOf(topic: String, number: Int): String? = answerTextOf(number,
            if (QuestionName.isNew(number)) contents.versionsOf(topic)?.currentQuestion(number) else null, reviewSplitOf(contents.head, topic) as? QuizSplitResult.Split)
        val startedItems = slots.started.map { (key, attempt) ->
            val item = basis.itemOf(key)
            val mode = if (attempt.staged) ReviewMode.ELEMENTS else ReviewMode.SELF
            val state = when {
                attempt.grade != null -> ReviewItemState.DONE
                attempt.staged -> ReviewItemState.CONFIRM
                else -> ReviewItemState.GRADE
            }
            // 풀 수 없게 된 대기 시도(고침 2 의 2) — 해시가 지금 판과 다르거나 확정할 판(요소)을 읽을 수 없다. 포기로만 끝낸다(요소 · 정답 글 없이)
            if (state != ReviewItemState.DONE && (item == null || (attempt.staged && contents.unreadable(attempt)))) {
                return@map ReviewTodayItem(key.topicPath, key.questionNumber, key.questionHash,
                    contents.questionOf(key.topicPath, key.questionNumber)?.text ?: QuestionName.nameOf(key.questionNumber), attempt.variant, mode,
                    basis.progressOf(key), state, attempt.attemptId, giveUpOnly = true)
            }
            val shown = attempt.variant?.let { variant -> contents.versionsOf(key.topicPath)?.currentQuestion(key.questionNumber)?.rephrasedQuestions?.getOrNull(variant) }
            val elements = when {
                !attempt.staged -> null
                state == ReviewItemState.CONFIRM -> contents.versionsOf(key.topicPath)?.shownQuestionAt(attempt.contentSha, key.questionNumber)?.answerElements
                else -> contents.versionsOf(key.topicPath)?.currentQuestion(key.questionNumber)?.answerElements
            }
            ReviewTodayItem(key.topicPath, key.questionNumber, key.questionHash, shown?.text ?: item!!.question.text, attempt.variant, mode,
                item!!.progress, state, attempt.attemptId,
                elements = elements,
                suggestion = if (state == ReviewItemState.CONFIRM) suggestionOf(review.checks, attempt.attemptId) else null,
                answerText = if (state == ReviewItemState.CONFIRM) null else answerOf(key.topicPath, key.questionNumber),
                grade = attempt.grade,
                variantAnswer = if (state == ReviewItemState.DONE) shown?.answer else null,
                // 포기로 끝난 시도(포기 번호가 있다 — 답 전 포기는 그 시도 번호 자신)에는 싣지 않는다
                myAnswer = if (attempt.giveUpId == null) attempt.answer else null)
        }
        val freshItems = slots.fresh.map { item ->
            val key = ReviewQuestionKey(item.topic, item.question.number, item.question.hash)
            val studyQuestion = contents.studyQuestionOf(item.topic, item.question.number)
            val variant = variantFor(studyQuestion, key, review)
            ReviewTodayItem(item.topic, item.question.number, item.question.hash,
                variant?.let { studyQuestion?.rephrasedQuestions?.get(it)?.text } ?: item.question.text, variant,
                if (studyQuestion != null) ReviewMode.ELEMENTS else ReviewMode.SELF, item.progress, ReviewItemState.ANSWER)
        }
        val (done, open) = (startedItems + freshItems).partition { it.state == ReviewItemState.DONE }
        val calculated = basis.calculated
        return ReviewToday(ProgressLoad.LOADED, open.sortedWith(reviewOrder) + done.sortedWith(reviewOrder), done.size, REVIEW_DAILY_CAP, slots.remaining,
            basis.truncated, calculated.missingTopics, calculated.unsplittableTopics, calculated.missingQuestions, already)
    }

    /** 오늘의 복습 목록(`GET /api/review/today`) — 쿠키 없음 · 모르는 방문자는 빈 목록(none · 방문자를 만들지 않는다) · 저장소 장애는 unavailable · 글 저장소 장애는 503 */
    fun reviewToday(requestId: String, presentedToken: String?): StudyOutcome<ReviewToday> {
        val now = clock.instant()
        val reading = when (val read = progress.reviewReading(requestId, presentedToken, QuizService.REVIEW_ATTEMPT_LIMIT + 1, now)) {
            is VisitorRead.Read -> read.value
            VisitorRead.NoVisitor -> return StudyOutcome.Done(ReviewToday.empty(ProgressLoad.NONE, REVIEW_DAILY_CAP))
            VisitorRead.StorageUnavailable -> return StudyOutcome.Done(ReviewToday.empty(ProgressLoad.UNAVAILABLE, REVIEW_DAILY_CAP))
        }
        return todayResponse(requestId, "review today", reading)
    }

    private fun todayResponse(requestId: String, action: String, reading: ReviewReading, already: Boolean? = null,
                              contents: ReviewContents? = null): StudyOutcome<ReviewToday> {
        val today = try {
            val now = clock.instant()
            todayOf(if (contents == null) reviewBasisOf(requestId, reading.attempts, now) else reviewBasisOf(requestId, reading.attempts, now, contents),
                reading.review, already)
        } catch (failure: ContentUnavailable) {
            return contentFailure(requestId, action, "-", failure)
        }
        requestLog.log(requestId, "study $action items=${today.items.size} done=${today.doneToday} remaining=${today.remaining} " +
            "giveUpOnly=${today.items.count { it.giveUpOnly }} truncated=${today.truncated} missingTopics=${today.missingTopics} " +
            "unsplittableTopics=${today.unsplittableTopics} missingQuestions=${today.missingQuestions}")
        return StudyOutcome.Done(today)
    }

    /** 쓰기 뒤의 오늘 목록 — 다시 읽어 계산한다. [already] = 같은 번호의 재전송(처음 결과) · [contents] = 쓰기가 이미 판정한 이 요청의 학습 콘텐츠(있으면 그대로) */
    private fun todayAfterWrite(requestId: String, action: String, visitorId: Long, already: Boolean? = null,
                                contents: ReviewContents? = null): StudyOutcome<ReviewToday> {
        val reading = try {
            progress.reviewReadingOf(visitorId, QuizService.REVIEW_ATTEMPT_LIMIT + 1, clock.instant())
        } catch (error: DataAccessException) {
            return storageFailed(requestId, action, error)
        }
        return todayResponse(requestId, action, reading, already, contents)
    }

    /**
     * 새 절의 잠금(S4 — 조각 4 의 계약 backend 4 · 고침 1 의 10) — 오늘 목록에서 끝내지 않은 항목 수(포기로만 끝낼 수 있는 항목도). 방문자가 없으면 0 ·
     * 계산이 실패하면(저장소 · 글 저장소) `pending = null` 로 잠그지 않는다. 방문자 줄 잠금 밖에서 셈한다
     */
    private fun reviewGateOf(requestId: String, visitorId: Long?): ReviewGate {
        if (visitorId == null) return ReviewGate(0)
        return try {
            val now = clock.instant()
            val reading = progress.reviewReadingOf(visitorId, QuizService.REVIEW_ATTEMPT_LIMIT + 1, now)
            ReviewGate(slotsOf(reviewBasisOf(requestId, reading.attempts, now), reading.review).pending)
        } catch (error: DataAccessException) {
            requestLog.log(requestId, "study review gate unavailable: ${error.javaClass.simpleName}", "warning")
            ReviewGate(null)
        } catch (failure: ContentUnavailable) {
            requestLog.log(requestId, "study review gate unavailable: content ${failure.cause?.javaClass?.simpleName}", "warning")
            ReviewGate(null)
        }
    }

    /** 쿠키로 찾은 방문자의 [reviewGateOf] — 모르는 방문자는 0 · 식별 장애는 계산하지 못함 */
    private fun reviewGateFor(requestId: String, presentedToken: String?): ReviewGate = when (val lookup = progress.identify(requestId, presentedToken)) {
        is VisitorLookup.Found -> reviewGateOf(requestId, lookup.visitor.id)
        VisitorLookup.Unknown -> ReviewGate(0)
        VisitorLookup.Unavailable -> ReviewGate(null)
    }

    /** 잠금 아래의 판정 — null 이면 넣었다 · [REPLAY] 면 같은 번호의 재전송 */
    private class ReviewRefusal(val reason: StudyRejection, val why: String)

    /** 같은 번호의 재전송을 알리는 표지(잠금 아래의 판정 결과) */
    private val replayMark = ReviewRefusal(StudyRejection.ID_TAKEN, "replay")

    /**
     * 그 번호의 주인으로 본 재전송 판정 — 시도 번호(`quiz_attempt`)나 포기 번호(`review_attempt.give_up_id` — 고침 2 의 3)가 이 방문자의 그 질문의 복습이고
     * **같은 종류의 요청**(답의 번호로 답 · 포기의 번호로 포기 — 고침 3 의 3)이면 재전송([replayMark]), 남의 · 다른 질문 · 위키 · 학습 흐름 · 다른 종류의 번호면 id_taken,
     * 처음 보는 번호면 null. 답 전 포기는 그 시도 번호를 포기 번호로도 남겨 포기의 종류다
     */
    private fun ownerJudgement(session: StudyRetrieveSession, visitorId: Long, attemptId: UUID, topic: String?, question: String?, giveUp: Boolean): ReviewRefusal? {
        val giveUpOwner = session.reviewGiveUpOwner(attemptId)
        val owner = giveUpOwner ?: session.attemptOwner(attemptId) ?: return null
        val sameKind = (giveUpOwner != null) == giveUp
        val replay = sameKind && owner.visitorId == visitorId && owner.review && owner.topicPath == topic &&
            owner.questionNumber?.let(QuestionName::nameOf)?.let { it == question } == true
        return if (replay) replayMark else ReviewRefusal(StudyRejection.ID_TAKEN, "attempt id")
    }

    /**
     * 복습의 답 · 포기(고침 1 의 1 · 5 · 6 · 8 · 고침 2 의 2 ~ 4) — 판정 차례: 같은 번호의 재전송(이 방문자의 그 질문의 복습 시도 · 포기 번호 — 처음 결과 · `already`) →
     * 남의 · 다른 질문 · 위키 · 학습 흐름의 번호 409 id_taken → 입력 422 → 쿠키 없음 · 모르는 방문자 409 not_current(만들지 않는다) → 질문 해시 409 question_changed
     * (채점 대기 시도의 포기는 보지 않는다 — 대기 시도의 해시로) → 오늘 목록 밖 409 not_in_today(잠금 안에서 그 질문의 보이는 시도로 복습일인가를 다시 판정) →
     * 채점 대기 409 pending_attempt(포기는 그 대기 시도에 틀림을 채점하고 포기 번호를 남긴다 — 새 시도 줄 없이) → 바꾼 질문 409 variant_changed →
     * 위키 · 학습과 함께 하루 시도 1,000(429). 오늘 끝낸 질문은 409 not_current. 목록 · 대기 · 상한은 방문자 줄 잠금 아래에서 다시 읽은 복습 기록으로 판정한다
     */
    fun reviewAnswer(requestId: String, presentedToken: String?, request: ReviewAnswerRequest): StudyOutcome<ReviewToday> {
        val action = if (request.giveUp) "review give up" else "review answer"
        val attemptId = request.attemptId?.takeIf(UUID_FORM::matches)?.let(UUID::fromString)
            ?: return rejected(requestId, action, StudyRejection.INVALID_REQUEST, "attempt id")
        val lookup = progress.identify(requestId, presentedToken)
        val knownVisitor = (lookup as? VisitorLookup.Found)?.visitor?.id
        // 같은 번호 — 재전송이면 처음 결과, 아니면 id_taken(입력의 꼴보다 먼저)
        if (knownVisitor != null) {
            val judged = try {
                progress.inStudyLock(knownVisitor, request.topic.orEmpty()) { session ->
                    ownerJudgement(session, knownVisitor, attemptId, request.topic, request.question, request.giveUp)
                }
            } catch (error: DataAccessException) {
                return storageFailed(requestId, action, error)
            }
            if (judged === replayMark) return todayAfterWrite(requestId, action, knownVisitor, already = true).also { requestLog.log(requestId, "study $action already") }
            if (judged != null) return rejected(requestId, action, judged.reason, judged.why)
        }
        val topic = request.topic?.takeIf(::isTopicPath) ?: return rejected(requestId, action, StudyRejection.INVALID_REQUEST, "topic")
        val number = QuestionName.numberOf(request.question) ?: return rejected(requestId, action, StudyRejection.INVALID_REQUEST, "question")
        val questionHash = request.questionHash?.takeIf(QUESTION_HASH_FORM::matches)
            ?: return rejected(requestId, action, StudyRejection.INVALID_REQUEST, "question hash")
        if (request.variantMalformed) return rejected(requestId, action, StudyRejection.INVALID_REQUEST, "variant")
        val text = if (request.giveUp) GIVE_UP_ANSWER else request.answer ?: return rejected(requestId, action, StudyRejection.INVALID_REQUEST, "answer")
        if (!request.giveUp) learnerTextProblem(text, ANSWER_MIN_CODE_POINTS)?.let { return rejected(requestId, action, StudyRejection.INVALID_REQUEST, "answer $it") }
        val visitorId = when (lookup) {
            is VisitorLookup.Found -> lookup.visitor.id
            VisitorLookup.Unknown -> return rejected(requestId, action, StudyRejection.NOT_CURRENT, "unknown visitor")
            VisitorLookup.Unavailable -> return rejected(requestId, action, StudyRejection.STORAGE_UNAVAILABLE, "identify")
        }
        val subject = "topic=$topic question=$number" + if (request.giveUp) "" else " length=${codePointsOf(text)}"
        val now = clock.instant()
        val today = ReviewSchedule.dateOf(now)
        val (dayStart, dayEnd) = progress.dayOf(now)
        val reading = try {
            progress.reviewReadingOf(visitorId, QuizService.REVIEW_ATTEMPT_LIMIT + 1, now)
        } catch (error: DataAccessException) {
            return storageFailed(requestId, action, error)
        }
        // 채점 대기 시도의 포기는 질문 해시 · 지금 판의 질문을 보지 않는다(고침 2 의 2 — 대기 시도의 해시로 판정)
        val pendingGiveUp = request.giveUp && reading.review.attempts.any { it.topicPath == topic && it.questionNumber == number && it.grade == null }
        val prepared = try {
            val basis = reviewBasisOf(requestId, reading.attempts, now)
            // 학습 콘텐츠를 읽을 수 없는 주제의 새 질문의 쓰기는 기존 질문이 같은 장애에서 받는 실패와 같다(503 — 고침 2 의 1)
            if (QuestionName.isNew(number)) basis.contents.of(topic)
            val question = if (pendingGiveUp) null else {
                val found = when (val split = basis.contents.splitOf(topic, withNew = QuestionName.isNew(number))) {
                    is QuizSplitResult.Split -> split.questions.firstOrNull { it.number == number }
                        ?: return rejected(requestId, action, StudyRejection.NOT_FOUND, "$subject no question")
                    else -> return rejected(requestId, action, StudyRejection.NOT_FOUND, "$subject no quiz")
                }
                if (found.hash != questionHash) return rejected(requestId, action, StudyRejection.QUESTION_CHANGED, subject)
                found
            }
            Triple(basis, question, if (question == null) null else basis.contents.studyQuestionOf(topic, number))
        } catch (failure: ContentUnavailable) {
            return contentFailure(requestId, action, topic, failure)
        }
        val (basis, question, studyQuestion) = prepared
        val refusal = try {
            progress.inStudyLock(visitorId, topic) { session ->
                ownerJudgement(session, visitorId, attemptId, topic, request.question, request.giveUp)?.let { return@inStudyLock it }
                val review = session.reviewRecords(dayStart, dayEnd)
                val slots = slotsOf(basis, review)
                val pending = slots.pendingOf(topic, number)
                when {
                    pending != null && request.giveUp -> {
                        // 채점 대기 중의 포기 — 그 대기 시도에 틀림 + 포기 번호(새 시도 줄 없이 — 같은 번호의 재전송을 알아본다)
                        session.giveUpReviewAttempt(pending.attemptId, attemptId, now)
                        null
                    }
                    question == null -> ReviewRefusal(StudyRejection.NOT_CURRENT, "no pending attempt")
                    else -> freshJudgement(session, slots, review, question, studyQuestion, request, today, dayStart, dayEnd)
                        ?: run {
                            session.insertReviewAttempt(NewReviewAttempt(AnswerSubmission(attemptId, topic, number, text, basis.contents.head, question.hash),
                                request.variant, studyQuestion?.answerElements?.size, now, if (request.giveUp) Grade.WRONG else null,
                                giveUpId = if (request.giveUp) attemptId else null))
                            null
                        }
                }
            }
        } catch (_: DuplicateKeyException) {
            return rejected(requestId, action, StudyRejection.ID_TAKEN, "$subject key taken")
        } catch (_: RecordFull) {
            return rejected(requestId, action, StudyRejection.RECORD_FULL, subject)
        } catch (error: DataAccessException) {
            return storageFailed(requestId, action, error)
        }
        if (refusal === replayMark) {
            return todayAfterWrite(requestId, action, visitorId, already = true, contents = basis.contents).also { requestLog.log(requestId, "study $action already") }
        }
        if (refusal != null) return rejected(requestId, action, refusal.reason, "$subject ${refusal.why}")
        requestLog.log(requestId, "study $action saved $subject variant=${request.variant ?: "-"}" + if (pendingGiveUp) " pending" else "")
        return todayAfterWrite(requestId, action, visitorId, contents = basis.contents)
    }

    /**
     * 시작하지 않은 질문의 답 · 포기의 잠금 아래 판정(null 이면 받는다) — 오늘 목록의 자리(상한) · 그 질문의 보이는 시도로 다시 본 복습일(고침 2 의 4) ·
     * 대기 · 끝냄 · 바꾼 질문 · 하루 시도
     */
    private fun freshJudgement(session: StudyRetrieveSession, slots: ReviewSlots, review: ReviewRecords, question: xyz.junproject.backend.quiz.domain.QuizQuestion,
                               studyQuestion: StudyQuestion?, request: ReviewAnswerRequest, today: java.time.LocalDate,
                               dayStart: java.time.Instant, dayEnd: java.time.Instant): ReviewRefusal? {
        val topic = request.topic!!
        val key = ReviewQuestionKey(topic, question.number, question.hash)
        val started = slots.started[key]
        return when {
            started == null && slots.fresh.none { it.topic == topic && it.question.number == question.number } -> ReviewRefusal(StudyRejection.NOT_IN_TODAY, "not in today")
            started != null && started.grade != null -> ReviewRefusal(StudyRejection.NOT_CURRENT, "done today")
            started != null || slots.pendingOf(topic, question.number) != null -> ReviewRefusal(StudyRejection.PENDING_ATTEMPT, "pending")
            // 잠금 밖의 목록과 그 사이의 위키 · 학습 채점이 엇갈리지 않게 — 그 질문의 보이는 시도로 다시
            !ReviewSchedule.progressOf(session.questionAttempts(topic, question.number).filter { it.questionHash == question.hash }.map { it.reviewed() })
                .isDueOn(today) -> ReviewRefusal(StudyRejection.NOT_IN_TODAY, "not due under lock")
            request.variant != variantFor(studyQuestion, key, review) -> ReviewRefusal(StudyRejection.VARIANT_CHANGED, "variant")
            session.count(StudyDailyCount.ATTEMPTS, dayStart, dayEnd) >= StudyProgressService.DAILY_ATTEMPT_LIMIT -> ReviewRefusal(StudyRejection.DAILY_LIMIT, "attempts")
            else -> null
        }
    }

    /** 이 방문자의 복습 시도(오늘 낸 것 · 채점이 없는 것) — 없으면 409 not_current(남의 시도인지 알리지 않는다) */
    private fun ownReviewAttemptOf(requestId: String, action: String, visitorId: Long, attemptId: UUID): StudyOutcome<ReviewAttemptRecord> {
        val review = try {
            progress.reviewRecordsOf(visitorId, clock.instant())
        } catch (error: DataAccessException) {
            return storageFailed(requestId, action, error)
        }
        return review.attempts.firstOrNull { it.attemptId == attemptId }?.let { StudyOutcome.Done(it) }
            ?: rejected(requestId, action, StudyRejection.NOT_CURRENT, "no such review attempt")
    }

    /** elements 모드의 복습 시도가 읽은 판의 질문 — 판이 바뀌어 요소를 알 수 없으면 409 content_changed */
    private fun reviewQuestionOf(requestId: String, action: String, attempt: ReviewAttemptRecord, content: TopicContent.Available): StudyOutcome<StudyQuestion> =
        try {
            when (val version = Versions(attempt.topicPath, content).questionAt(attempt.contentSha, attempt.questionNumber, attempt.elementCount)) {
                is VersionQuestion.Found -> StudyOutcome.Done(version.question)
                VersionQuestion.Changed -> rejected(requestId, action, StudyRejection.CONTENT_CHANGED, "topic=${attempt.topicPath} question=${attempt.questionNumber}")
            }
        } catch (failure: ContentUnavailable) {
            contentFailure(requestId, action, attempt.topicPath, failure)
        }

    /**
     * 복습의 확정(elements 모드 — 고침 1 의 2) — 원래 질문의 요소마다 있음 · 없음(수가 다르면 422) → 학습자의 요소 줄 + 채점을 한 묶음으로. RETRY 없이 DONE.
     * 확정을 기다리는 그 시도가 아니면 409 · 이미 확정했으면 처음 채점 · 학습 흐름과 함께 그날 확정한 시도 300
     */
    fun reviewConfirm(requestId: String, presentedToken: String?, request: ConfirmationRequest): StudyOutcome<ReviewToday> {
        val action = "review confirmation"
        val attemptId = request.attemptId?.takeIf(UUID_FORM::matches)?.let(UUID::fromString)
            ?: return rejected(requestId, action, StudyRejection.INVALID_REQUEST, "attempt id")
        val present = request.elements ?: return rejected(requestId, action, StudyRejection.INVALID_REQUEST, "elements")
        val visitorId = when (val visitor = visitorOf(requestId, action, presentedToken)) {
            is StudyOutcome.Done -> visitor.value
            else -> return visitor as StudyOutcome.Rejected
        }
        val attempt = when (val read = ownReviewAttemptOf(requestId, action, visitorId, attemptId)) {
            is StudyOutcome.Done -> read.value
            else -> return read as StudyOutcome.Rejected
        }
        if (!attempt.staged) return rejected(requestId, action, StudyRejection.NOT_CURRENT, "self review attempt")
        val content = when (val read = availableContentOf(requestId, action, attempt.topicPath)) {
            is StudyOutcome.Done -> read.value
            else -> return read as StudyOutcome.Rejected
        }
        val question = when (val read = reviewQuestionOf(requestId, action, attempt, content)) {
            is StudyOutcome.Done -> read.value
            else -> return read as StudyOutcome.Rejected
        }
        if (present.size != question.answerElements.size) {
            return rejected(requestId, action, StudyRejection.INVALID_REQUEST, "elements=${present.size} expected=${question.answerElements.size}")
        }
        val now = clock.instant()
        val (dayStart, dayEnd) = progress.dayOf(now)
        val grade = StudyRetrieval.gradeOf(present)
        val subject = "topic=${attempt.topicPath} question=${attempt.questionNumber} grade=$grade"
        val refusal = try {
            progress.inStudyLock(visitorId, attempt.topicPath) { session ->
                val review = session.reviewRecords(dayStart, dayEnd)
                val stored = review.attempts.firstOrNull { it.attemptId == attemptId } ?: return@inStudyLock ReviewRefusal(StudyRejection.NOT_CURRENT, "attempt")
                val confirmed = review.checks.any { it.attemptId == attemptId && it.source == ElementCheckSource.LEARNER }
                when {
                    // 이미 확정했으면 처음 채점 그대로 · 포기로 끝났으면 409
                    stored.grade != null -> if (confirmed) null else ReviewRefusal(StudyRejection.NOT_CURRENT, "given up")
                    session.count(StudyDailyCount.CONFIRMATIONS, dayStart, dayEnd) >= StudyProgressService.DAILY_CONFIRMATION_LIMIT ->
                        ReviewRefusal(StudyRejection.DAILY_LIMIT, "confirmations")
                    else -> {
                        session.insertChecks(present.mapIndexed { index, value -> StudyElementCheck(attemptId, ElementCheckSource.LEARNER, index + 1, value, null, now) })
                        session.insertGrade(attemptId, grade, now)
                        null
                    }
                }
            }
        } catch (error: DataAccessException) {
            return storageFailed(requestId, action, error)
        }
        if (refusal != null) return rejected(requestId, action, refusal.reason, "$subject ${refusal.why}")
        requestLog.log(requestId, "study $action saved $subject")
        return todayAfterWrite(requestId, action, visitorId)
    }

    /**
     * 스스로 채점(self 모드 — 고침 1 의 2) — 채점을 기다리는 그 시도에 CORRECT · PARTIAL · WRONG. elements 의 시도 · 남의 시도는 409 ·
     * 이미 채점했으면 처음 채점 그대로
     */
    fun reviewGrade(requestId: String, presentedToken: String?, attemptIdValue: String?, gradeValue: String?): StudyOutcome<ReviewToday> {
        val action = "review grade"
        val attemptId = attemptIdValue?.takeIf(UUID_FORM::matches)?.let(UUID::fromString)
            ?: return rejected(requestId, action, StudyRejection.INVALID_REQUEST, "attempt id")
        val grade = Grade.entries.firstOrNull { it.name == gradeValue } ?: return rejected(requestId, action, StudyRejection.INVALID_REQUEST, "grade")
        val visitorId = when (val visitor = visitorOf(requestId, action, presentedToken)) {
            is StudyOutcome.Done -> visitor.value
            else -> return visitor as StudyOutcome.Rejected
        }
        val attempt = when (val read = ownReviewAttemptOf(requestId, action, visitorId, attemptId)) {
            is StudyOutcome.Done -> read.value
            else -> return read as StudyOutcome.Rejected
        }
        if (attempt.staged) return rejected(requestId, action, StudyRejection.NOT_CURRENT, "elements review attempt")
        val now = clock.instant()
        val (dayStart, dayEnd) = progress.dayOf(now)
        val subject = "topic=${attempt.topicPath} question=${attempt.questionNumber} grade=$grade"
        val refusal = try {
            progress.inStudyLock(visitorId, attempt.topicPath) { session ->
                val stored = session.reviewRecords(dayStart, dayEnd).attempts.firstOrNull { it.attemptId == attemptId }
                    ?: return@inStudyLock ReviewRefusal(StudyRejection.NOT_CURRENT, "attempt")
                if (stored.grade == null) session.insertGrade(attemptId, grade, now)
                null
            }
        } catch (error: DataAccessException) {
            return storageFailed(requestId, action, error)
        }
        if (refusal != null) return rejected(requestId, action, refusal.reason, "$subject ${refusal.why}")
        requestLog.log(requestId, "study $action saved $subject")
        return todayAfterWrite(requestId, action, visitorId)
    }

    /**
     * 복습의 채점 제안(elements 모드 — 조각 4 의 계약 backend 5) — 학습 흐름의 제안과 같은 차례 · 같은 점유 · 같은 하루 한도([suggestionTail]).
     * 재료 = 보인 바꾼 질문 · 원래 질문 · 원래 질문의 요소 · 학습자 답(바꾼 질문이 없으면 학습 흐름과 같은 재료). self 의 시도는 409 — Claude · 한도를 쓰지 않는다
     */
    fun reviewSuggest(requestId: String, presentedToken: String?, attemptIdValue: String?): StudyOutcome<ReviewToday> {
        val action = "review suggestion"
        val attemptId = attemptIdValue?.takeIf(UUID_FORM::matches)?.let(UUID::fromString)
            ?: return rejected(requestId, action, StudyRejection.INVALID_REQUEST, "attempt id")
        val learner = when (val found = learnerOf(requestId, action, presentedToken)) {
            is StudyOutcome.Done -> found.value
            else -> return found as StudyOutcome.Rejected
        }
        val visitorId = learner.visitor.id
        val attempt = when (val read = ownReviewAttemptOf(requestId, action, visitorId, attemptId)) {
            is StudyOutcome.Done -> read.value
            else -> return read as StudyOutcome.Rejected
        }
        val topic = attempt.topicPath
        val subject = "topic=$topic question=${attempt.questionNumber}"
        if (!attempt.staged) return rejected(requestId, action, StudyRejection.NOT_CURRENT, "$subject self review attempt")
        val content = when (val read = availableContentOf(requestId, action, topic)) {
            is StudyOutcome.Done -> read.value
            else -> return read as StudyOutcome.Rejected
        }
        /** 잠금 아래에서 그 시도가 아직 확정 대기이고 저장된 제안이 없는가 — 아니면 그 결과 */
        fun recheck(): StudyOutcome<ReviewToday>? {
            val (dayStart, dayEnd) = progress.dayOf(clock.instant())
            val gate = progress.inStudyLock(visitorId, topic) { session ->
                val review = session.reviewRecords(dayStart, dayEnd)
                when {
                    review.attempts.firstOrNull { it.attemptId == attemptId }?.grade != null || review.attempts.none { it.attemptId == attemptId } ->
                        SuggestionGate.NOT_CONFIRMING
                    review.checks.any { it.attemptId == attemptId && it.source == ElementCheckSource.CLAUDE } -> SuggestionGate.STORED
                    else -> SuggestionGate.OPEN
                }
            }
            return when (gate) {
                SuggestionGate.NOT_CONFIRMING -> rejected(requestId, action, StudyRejection.NOT_CURRENT, "$subject not confirming")
                SuggestionGate.STORED -> todayAfterWrite(requestId, action, visitorId).also { requestLog.log(requestId, "study $action stored $subject") }
                SuggestionGate.OPEN -> null
            }
        }
        /** 제안의 줄을 넣는다 — 표지 줄(요소 0)은 그 시도에 claude 요소 줄이 이미 있으면 넣지 않는다(고침 3 의 3) */
        fun store(rows: List<StudyElementCheck>) {
            val (dayStart, dayEnd) = progress.dayOf(clock.instant())
            progress.inStudyLock(visitorId, topic) { session ->
                val hasElements = session.reviewRecords(dayStart, dayEnd).checks
                    .any { it.attemptId == attemptId && it.source == ElementCheckSource.CLAUDE && it.elementNo > 0 }
                val kept = if (hasElements) rows.filter { it.elementNo > 0 } else rows
                if (kept.isNotEmpty()) session.insertChecks(kept)
            }
        }
        try {
            recheck()?.let { return it }
        } catch (error: DataAccessException) {
            return storageFailed(requestId, action, error)
        }
        val account = learner.account ?: return loginRequired(requestId, action, subject)
        val question = when (val read = reviewQuestionOf(requestId, action, attempt, content)) {
            is StudyOutcome.Done -> read.value
            else -> return read as StudyOutcome.Rejected
        }
        val shown = attempt.variant?.let { question.rephrasedQuestions.getOrNull(it) }
        val prompt = if (shown == null) GradingPrompt.of(question.text, question.answerElements, attempt.answer)
        else GradingPrompt.ofReview(shown.text, question.text, question.answerElements, attempt.answer)
        return suggestionTail(requestId, action, subject, presentedToken, account, attemptId, attempt.answer, question.answerElements.size, prompt,
            recheck = ::recheck, store = ::store, respond = { todayAfterWrite(requestId, action, visitorId) })
    }

    // ── 학습 채팅의 재료 ────────────────────────────────────

    /**
     * 그 방문자에게 열린 절 — 주제 상태와 같은 읽기 · 같은 계산(이 한 번의 결과를 로컬 · 단추 · 자동 넘김 · 기록 읽기가 함께 쓴다). 닫는 쪽으로 실패한다:
     * 지금 판 · 정리 글을 읽지 못함 → 문서 없이 / 없는 주제 · 학습 콘텐츠 없음 · 읽지 못함 · 꼴 어긋남 → 처음부터 열린 절만(어느 절이 네 단계 절인지 모르니 `intro` 만) /
     * DB 를 쓸 수 없음 → 빈 기록의 열린 절(첫 네 단계 절 앞의 읽기만 절) / 모르는 방문자 → 빈 기록(그 방문자의 상태 그대로). 방문자를 만들지 않는다.
     * 기록 자리([StudyChatView.historyKey] = `{판}/{방문자}` — 고침 3 의 1)는 상태를 정상으로 계산했을 때만: 판은 그 계산에 쓴 정리 글 + 학습 콘텐츠 ·
     * 방문자는 그 기록의 방문자 번호(쿠키 없음 · 모르는 토큰 · 지운 방문자는 [ANONYMOUS]). 물러선 상태(꼴 어긋남 · 질문 파일 없음 · 콘텐츠 읽기 장애 ·
     * DB 실패)와 판이 없을 때(정리 글 · 학습 콘텐츠가 없거나 읽지 못함)는 null — 기록을 싣지도 쓰지도 않는다
     */
    override fun viewFor(requestId: String, visitorToken: String?, topic: String): StudyChatView {
        val head = try {
            currentHead()
        } catch (failure: ContentUnavailable) {
            requestLog.log(requestId, "study chat without document: head unreadable topic=$topic (${failure.cause?.javaClass?.simpleName})", "warning")
            return StudyChatView.NO_DOCUMENT
        }
        val summary = try {
            readAt(head, summaryPathOf(topic))
        } catch (failure: ContentUnavailable) {
            requestLog.log(requestId, "study chat without document: summary unreadable topic=$topic (${failure.cause?.javaClass?.simpleName})", "warning")
            return StudyChatView.NO_DOCUMENT
        }
        if (summary == null) {
            requestLog.log(requestId, "study chat without document: no summary topic=$topic", "warning")
            return StudyChatView.NO_DOCUMENT
        }
        // 물러섬 — 어느 절이 네 단계 절인지 모르면 intro(제목이 없어 네 단계 절일 수 없다)만 · 기록 없이
        val introOnly = StudyChatView(DocumentSections.of(summary).filter { it.id == DocumentSections.INTRO_ID }, null, emptyMap())
        val study = try {
            readAt(head, studyPath(topic))
        } catch (failure: ContentUnavailable) {
            requestLog.log(requestId, "study chat intro only: study content unreadable topic=$topic (${failure.cause?.javaClass?.simpleName})", "warning")
            return introOnly
        }
        if (study == null) {
            requestLog.log(requestId, "study chat intro only: no study content topic=$topic", "warning")
            return introOnly
        }
        val content = try {
            contentOf(topic, head, StudyTexts(summary, study))
        } catch (failure: ContentUnavailable) {
            requestLog.log(requestId, "study chat intro only: content unreadable topic=$topic (${failure.cause?.javaClass?.simpleName})", "warning")
            return introOnly
        }
        val available = when (content) {
            is TopicContent.Available -> content
            TopicContent.NotFound -> return introOnly.also { requestLog.log(requestId, "study chat intro only: no question file topic=$topic", "warning") }
            is TopicContent.Unavailable -> return introOnly.also { logUnavailable(requestId, "chat", topic, content) }
        }
        val version = studyVersionOf(summary, study)
        val (records, historyKey) = when (val read = progress.visitorStudyRecords(requestId, visitorToken, topic)) {
            is VisitorRead.Read -> read.value.records to "$version/${read.value.visitorId}"
            VisitorRead.NoVisitor -> StudyTopicRecords.EMPTY to "$version/$ANONYMOUS"
            VisitorRead.StorageUnavailable -> StudyTopicRecords.EMPTY to null       // 물러섬 — 처음부터 열린 절만 · 기록 없이
        }
        val computed = computeOf(available, records)
        val statuses = computed.statuses
        // 인출 중인 절의 글은 채팅에도 없다(고침 1 의 4)
        val open = statuses.filter { it.state.open && it.section.id !in computed.hidden }
        val openIds = open.map { it.section.id }.toSet()
        requestLog.log(requestId, "study chat topic=$topic sections=${statuses.size} open=${open.size} history=${historyKey != null}")
        return StudyChatView(
            openSections = open.map { it.section },
            preReadingQuestion = statuses.firstOrNull { it.state == SectionState.PREDICT }?.staged?.preReadingQuestion,
            predictions = records.predictions.filter { it.sectionId in openIds }.associate { it.sectionId to it.text },
            // 인출 중(어느 절이든 글을 가리는 동안)의 대화는 국면 표지를 더한 따로의 기록(고침 2 의 3) — 끝나면 옛 기록이 돌아온다
            historyKey = historyKey?.let { if (computed.hidden.isNotEmpty()) "$it/$RETRIEVE_PHASE:${phaseOf(computed.hidden)}" else it },
        )
    }
}
