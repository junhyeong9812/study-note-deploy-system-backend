package xyz.junproject.backend.study.usecase

import xyz.junproject.backend.chat.usecase.ChatService
import xyz.junproject.backend.chat.usecase.StudyChatPort
import xyz.junproject.backend.chat.usecase.StudyChatView
import xyz.junproject.backend.content.domain.DocumentSection
import xyz.junproject.backend.content.domain.DocumentSections
import xyz.junproject.backend.content.usecase.NoteSourcePort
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
import xyz.junproject.backend.progress.usecase.StudyAttemptKind
import xyz.junproject.backend.progress.usecase.StudyAttemptRecord
import xyz.junproject.backend.progress.usecase.StudyConnection
import xyz.junproject.backend.progress.usecase.StudyDailyCount
import xyz.junproject.backend.progress.usecase.StudyElementCheck
import xyz.junproject.backend.progress.usecase.StudyHint
import xyz.junproject.backend.progress.usecase.StudyRetrieveSession
import xyz.junproject.backend.progress.usecase.VisitorLookup
import xyz.junproject.backend.quiz.domain.QuizSplitResult
import xyz.junproject.backend.quiz.domain.QuizSplitter
import xyz.junproject.backend.study.domain.ElementSuggestion
import xyz.junproject.backend.study.domain.GradingPrompt
import xyz.junproject.backend.study.domain.IntegrationState
import xyz.junproject.backend.study.domain.QuestionState
import xyz.junproject.backend.study.domain.QuestionStatus
import xyz.junproject.backend.study.domain.StudyIntegration
import xyz.junproject.backend.study.domain.StudyQuestion
import xyz.junproject.backend.study.domain.StudyRetrieval
import java.io.FileNotFoundException
import java.time.Clock
import java.util.UUID

/** 단계 학습의 거절 — 컨트롤러가 응답의 상태와 code(이름의 소문자)로 옮긴다. 어느 거절에도 절의 제목 · 글을 싣지 않는다 */
enum class StudyRejection {
    INVALID_REQUEST, NOT_FOUND, NOT_CURRENT, ID_TAKEN, DAILY_LIMIT, NEW_VISITOR_RATE_LIMITED, STORAGE_UNAVAILABLE, CONTENT_UNAVAILABLE,
    /** S3b: 확정할 시도의 판을 읽지 못했고 지금 판의 요소 수가 그때와 다르다 */
    CONTENT_CHANGED,
    /** S3b: 같은 시도의 채점 제안이 진행 중 */
    IN_PROGRESS,
}

sealed interface StudyOutcome<out T> {
    data class Done<T>(val value: T) : StudyOutcome<T>
    data class Rejected(val reason: StudyRejection) : StudyOutcome<Nothing>
    /** 채점 제안의 실패(S3b) — 학습자가 직접 확정한다(`error.manual`). [tooMany] 면 429(한도 · busy) · 아니면 503. [code] 는 실패의 갈래 */
    data class Manual(val code: String, val tooMany: Boolean) : StudyOutcome<Nothing>
}

/** 채점 제안의 보일 꼴 — 실패(manual) 또는 요소마다의 제안 */
sealed interface SuggestionView {
    data object Manual : SuggestionView
    data class Elements(val elements: List<ElementSuggestion>) : SuggestionView
}

/**
 * 인출 퀴즈의 질문 하나의 보일 꼴 — [label] = `Q<n>` · [hintTexts] = 연 칸의 글 · [elements] = 시도가 있을 때만(그 시도의 판) ·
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
    /** 채점 제안의 방문자 한도(S3b 고침 1 의 12 — 방문자 · 한국 날짜 하루 60) */
    private val gradingQuota: GradingQuotaPort = GradingQuotaPort.CLOSED,
    /** 채점 제안의 점유(S3b 고침 2 의 10 — 시도마다 · 인스턴스가 둘이어도 한 번) */
    private val gradingClaim: GradingClaimPort = GradingClaimPort.NONE,
) : StudyChatPort {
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
         * `<주제>/2-summary.md` 를 주제로 받지 않는다). 학습 API 와 학습 채팅(`study_topic`)이 이 한 판정을 쓴다
         */
        fun isTopicPath(value: String): Boolean = QuizService.isTopicPath(value) && !value.endsWith(".md", ignoreCase = true)

        /** 학습 채팅 기록의 방문자 자리 — 쿠키 없음 · 모르는 토큰 · 지운 방문자(고침 3 의 1) */
        const val ANONYMOUS = "anon"

        /** 질문의 꼴 `Q<n>`(S3b) */
        private val QUESTION_LABEL = Regex("Q[1-9][0-9]{0,3}")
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
                             val answers: QuizSplitResult.Split? = null) : TopicContent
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

    private fun summaryPath(topic: String) = "$topic/2-summary.md"

    /**
     * [head] 판에서 질문 · 정리 · 학습 콘텐츠를 읽는다([known] 을 주면 정리 글 · 학습 콘텐츠는 그것 — 이미 읽은 글을 다시 읽지 않는다). 질문 파일이 없으면 없는 주제.
     * 학습 콘텐츠가 없으면 no_content, 읽는 도메인이 거절하면 malformed. 로그는 부르는 쪽이 한 줄로 남긴다. 장애는 [ContentUnavailable]
     */
    private fun contentOf(topic: String, head: String = currentHead(), known: StudyTexts? = null): TopicContent {
        val questions = readAt(head, "$topic/1-question.md") ?: return TopicContent.NotFound
        val summary = known?.summary ?: readAt(head, summaryPath(topic))
        val study = known?.study ?: readAt(head, studyPath(topic)) ?: return TopicContent.Unavailable(UnavailableReason.NO_CONTENT)
        val content = when (val reading = StudyContentReader.read(study, questions, summary.orEmpty())) {
            is StudyContentReading.Read -> reading.content
            is StudyContentReading.Malformed -> return TopicContent.Unavailable(UnavailableReason.MALFORMED, reading.problem.name)
        }
        // 정답 글을 질문마다 나눌 수 없거나 퀴즈의 질문의 정답이 빠지면 3a 의 malformed 와 같다(고침 2 의 2)
        val answers = readAt(head, "$topic/3-answer.md")?.let { QuizSplitter.split(questions, it) as? QuizSplitResult.Split }
            ?: return TopicContent.Unavailable(UnavailableReason.MALFORMED, ANSWERS_UNSPLITTABLE)
        val quizNumbers = (content.sections.flatMap { it.questions } + content.integration.questions).mapNotNull(StudyRetrieval::numberOf)
        if (quizNumbers.any { answers.answerOf(it) == null }) return TopicContent.Unavailable(UnavailableReason.MALFORMED, ANSWERS_UNSPLITTABLE)
        return TopicContent.Available(head, DocumentSections.of(summary.orEmpty()), content.sections, content.integration, questions, answers)
    }

    private fun studyPath(topic: String) = "$topic/4-study.md"

    /** 이미 읽은 정리 글과 학습 콘텐츠 */
    private class StudyTexts(val summary: String, val study: String)

    /** 학습 콘텐츠를 쓸 수 없는 주제의 WARN 한 줄(고침 2 의 7) — 까닭의 갈래만 */
    private fun logUnavailable(requestId: String, action: String, topic: String, content: TopicContent.Unavailable) =
        requestLog.log(requestId, "study $action unavailable topic=$topic reason=${content.reason.name.lowercase()}" +
            (content.problem?.let { " problem=$it" } ?: ""), "warning")

    private fun statusesOf(content: TopicContent.Available, records: StudyTopicRecords): List<SectionStatus> = computeOf(content, records).statuses

    /**
     * 절 · 질문 · 통합의 상태(S3b 고침 1 의 5 · 6 · 9) — [sectionQuestions] 는 절 id 마다의 퀴즈(새 질문 N 은 빠진다) · [hidden] 은 글을 가릴 절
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

    /** 기존 질문(번호가 있는 것)만 — 새 질문 N 은 이 조각에서 받지 않는다(고침 1 의 17) */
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

        private fun contentAt(sha: String): TopicContent = if (sha == current.sha) current else read.getOrPut(sha) { contentOf(topic, sha) }

        /** 판정(확정 · 제안)의 질문 — 글 저장소의 장애는 [ContentUnavailable] */
        fun questionOf(attempt: StudyAttemptRecord): VersionQuestion {
            val content = contentAt(attempt.studySha)
            (content as? TopicContent.Available)?.let { questionIn(it, attempt.questionNumber) }?.let { return VersionQuestion.Found(it) }
            val now = questionIn(current, attempt.questionNumber) ?: return VersionQuestion.Changed
            return if (attempt.elementCount == null || attempt.elementCount == now.answerElements.size) VersionQuestion.Found(now) else VersionQuestion.Changed
        }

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
            return question.answerElements to version.answers?.answerOf(status.number)?.text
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
        val suggestion = if (status.state != QuestionState.CONFIRM || attempt == null) null else {
            val claude = records.checks.filter { it.attemptId == attempt.attemptId && it.source == ElementCheckSource.CLAUDE }
            when {
                claude.isEmpty() -> null
                // 요소 줄이 있으면 그것을 앞세운다(다른 탭의 표지 줄이 성공한 제안을 가리지 않게 — 고침 3 의 3)
                claude.none { it.elementNo > 0 } -> SuggestionView.Manual
                else -> SuggestionView.Elements(claude.filter { it.elementNo > 0 }.sortedBy { it.elementNo }.map { ElementSuggestion(it.present, it.quote) })
            }
        }
        val hintTexts = if (status.state == QuestionState.DONE && retrievingScope) null else status.question.hints.take(status.hints.size)
        return QuizQuestionView(status, "Q${status.number}", hintTexts, elements, answerText, suggestion)
    }

    /** 응답의 주제 상태 — 절 · 퀴즈 · 통합 · 가릴 절을 한 번에 */
    private fun topicStateOf(topic: String, content: TopicContent.Available, records: StudyTopicRecords, cookieToken: String? = null,
                             already: Boolean? = null): StudyTopicState {
        val computed = computeOf(content, records)
        val versions = Versions(topic, content)
        val quiz = computed.sectionQuestions.mapValues { (sectionId, questions) -> questions.map { viewOf(it, versions, records, sectionId in computed.hidden) } }
        val integrationRetrieving = computed.integrationQuestions.any { it.state.retrieving }
        val integration = IntegrationView(computed.integrationState,
            if (computed.integrationState == IntegrationState.LOCKED) emptyList() else content.integration.connectingQuestions,
            records.connections, computed.integrationQuestions.map { viewOf(it, versions, records, integrationRetrieving) })
        return StudyTopicState(topic, null, computed.statuses, records, cookieToken, already, RetrieveView(quiz, integration, computed.hidden))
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
        val records = when (val read = progress.studyRecords(requestId, presentedToken, topic)) {
            is VisitorRead.Read -> read.value
            VisitorRead.NoVisitor -> StudyTopicRecords.EMPTY
            VisitorRead.StorageUnavailable -> return rejected(requestId, action, StudyRejection.STORAGE_UNAVAILABLE, "topic=$topic")
        }
        val newQuestions = (available.staged.flatMap { it.questions } + available.integration.questions).count { StudyRetrieval.numberOf(it) == null }
        if (newQuestions > 0) requestLog.log(requestId, "study topic new questions skipped topic=$topic count=$newQuestions", "warning")
        val state = try {
            topicStateOf(topic, available, records)
        } catch (failure: ContentUnavailable) {
            return contentFailure(requestId, action, topic, failure)
        }
        requestLog.log(requestId, "study topic topic=$topic sections=${state.sections.size} open=${state.sections.count { it.state.open }}")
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

    private fun writtenOutcome(content: TopicContent.Available, topic: String, outcome: StudyWriteOutcome): StudyOutcome<StudyTopicState> = when (outcome) {
        is StudyWriteOutcome.Stored -> try {
            StudyOutcome.Done(topicStateOf(topic, content, outcome.records, outcome.cookieToken, already = outcome.result == StudyWriteResult.ALREADY))
        } catch (_: ContentUnavailable) {
            StudyOutcome.Rejected(StudyRejection.CONTENT_UNAVAILABLE)
        }
        StudyWriteOutcome.IdTaken -> StudyOutcome.Rejected(StudyRejection.ID_TAKEN)
        StudyWriteOutcome.NotCurrent -> StudyOutcome.Rejected(StudyRejection.NOT_CURRENT)
        StudyWriteOutcome.DailyLimitReached -> StudyOutcome.Rejected(StudyRejection.DAILY_LIMIT)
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
        val outcome = progress.submitPrediction(requestId, presentedToken, prediction,
            isCurrent = { records -> stateOf(content, records, sectionId) == SectionState.PREDICT }, admit, release)
        return writtenOutcome(content, topic, outcome)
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
        val outcome = progress.submitContrast(requestId, presentedToken, contrast,
            isCurrent = { records -> stateOf(content, records, sectionId) == SectionState.CONTRAST })
        return writtenOutcome(content, topic, outcome)
    }

    // ── 인출 → 통합(S3b) ───────────────────────────────────

    /** 잠금 아래의 판정 — 넣었으면(또는 같은 번호의 재전송이면) 그 뒤의 기록 · 아니면 거절 */
    private sealed interface Locked {
        data class Stored(val records: StudyTopicRecords, val already: Boolean) : Locked
        data class Refused(val reason: StudyRejection, val why: String) : Locked
    }

    /** 인출의 POST 는 방문자를 만들지 않는다 — 쿠키 없음 · 모르는 토큰은 409 not_current(고침 1 의 10) */
    private fun visitorOf(requestId: String, action: String, presentedToken: String?): StudyOutcome<Long> =
        when (val lookup = progress.identify(requestId, presentedToken)) {
            is VisitorLookup.Found -> StudyOutcome.Done(lookup.visitor.id)
            VisitorLookup.Unknown -> rejected(requestId, action, StudyRejection.NOT_CURRENT, "unknown visitor")
            VisitorLookup.Unavailable -> rejected(requestId, action, StudyRejection.STORAGE_UNAVAILABLE, "identify")
        }

    /**
     * 방문자 줄을 잠근 묶음에서 [work] 로 판정하고 넣는다 — [work] 는 잠금 아래에서 읽은 기록과 그 기록의 상태를 받는다. 응답은 넣은 뒤의 주제 상태.
     * 다른 방문자가 같은 번호를 막 넣었으면(키 위반) 409 id_taken · DB 오류는 503. 로그에는 갈래 · 주제 · 질문 번호 · 수만
     */
    private fun retrieveWrite(requestId: String, action: String, subject: String, visitorId: Long, topic: String, content: TopicContent.Available,
                              work: (StudyRetrieveSession, Computed, StudyTopicRecords) -> Locked): StudyOutcome<StudyTopicState> {
        val locked = try {
            progress.inStudyLock(visitorId, topic) { session ->
                val records = session.records()
                work(session, computeOf(content, records), records)
            }
        } catch (_: DuplicateKeyException) {
            return rejected(requestId, action, StudyRejection.ID_TAKEN, "$subject key taken")
        } catch (error: DataAccessException) {
            requestLog.log(requestId, "study $action storage failed $subject: ${error.javaClass.simpleName}", "error")
            return StudyOutcome.Rejected(StudyRejection.STORAGE_UNAVAILABLE)
        }
        return when (locked) {
            is Locked.Refused -> rejected(requestId, action, locked.reason, "$subject ${locked.why}")
            is Locked.Stored -> try {
                topicStateOf(topic, content, locked.records, already = locked.already).also {
                    requestLog.log(requestId, "study $action ${if (locked.already) "already" else "saved"} $subject")
                }.let { StudyOutcome.Done(it) }
            } catch (failure: ContentUnavailable) {
                contentFailure(requestId, action, topic, failure)
            }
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

    /** `Q<n>` 의 번호 — 꼴이 아니면 null */
    private fun questionNumberOf(label: String?): Int? = label?.takeIf(QUESTION_LABEL::matches)?.drop(1)?.toInt()

    /** 지금 판에 있는 기존 질문인가 */
    private fun hasQuestion(content: TopicContent.Available, number: Int) =
        (content.staged.flatMap { it.questions } + content.integration.questions).any { StudyRetrieval.numberOf(it) == number }

    /** 같은 꼴의 앞부분 — 번호 · 주제 · 질문 · 지금 판의 학습 콘텐츠 · 그 판의 질문 · 방문자 */
    private class Target(val topic: String, val number: Int, val content: TopicContent.Available, val visitorId: Long)

    private fun targetOf(requestId: String, action: String, presentedToken: String?, topicValue: String?, questionLabel: String?): StudyOutcome<Target> {
        val topic = topicValue?.takeIf(::isTopicPath) ?: return rejected(requestId, action, StudyRejection.INVALID_REQUEST, "topic")
        val number = questionNumberOf(questionLabel) ?: return rejected(requestId, action, StudyRejection.INVALID_REQUEST, "question")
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
        return retrieveWrite(requestId, action, subject, target.visitorId, target.topic, target.content) { session, computed, records ->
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
        return retrieveWrite(requestId, action, subject, target.visitorId, target.topic, target.content) { session, computed, records ->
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
        return retrieveWrite(requestId, action, subject, visitorId, attempt.topicPath, content) { session, computed, records ->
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
     * 저장된 제안이 있으면 그것(실패였으면 manual · 부르지 않는다) → 러너가 설정되어 있을 때만(아니면 한도를 쓰지 않고 503 manual) →
     * 점유(`GradingClaimPort` — 남이 쥐면 409 in_progress · 장애면 503 unavailable) → 점유 뒤 잠금 아래에서 다시(이미 확정 · 저장이면 한도 · Claude 없이) →
     * 방문자 한도(점유를 쥔 쪽만 — 걸리면 실패로 저장하고 429 · 장애면 저장 없이 503) → Claude(잠금 없이 · 기한 60초) → 저장.
     * 표지 줄은 요소 줄이 이미 있으면 넣지 않는다. 확정 뒤에 도착한 제안은 저장만 한다(화면의 상태가 CONFIRM 이 아니어서 싣지 않는다)
     */
    fun suggest(requestId: String, presentedToken: String?, attemptIdValue: String?): StudyOutcome<StudyTopicState> {
        val action = "suggestion"
        val attemptId = attemptIdValue?.takeIf(UUID_FORM::matches)?.let(UUID::fromString)
            ?: return rejected(requestId, action, StudyRejection.INVALID_REQUEST, "attempt id")
        val visitorId = when (val visitor = visitorOf(requestId, action, presentedToken)) {
            is StudyOutcome.Done -> visitor.value
            else -> return visitor as StudyOutcome.Rejected
        }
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
            StudyOutcome.Done(topicStateOf(topic, content, records))
        } catch (failure: ContentUnavailable) {
            contentFailure(requestId, action, topic, failure)
        }
        fun storageFailed(error: DataAccessException): StudyOutcome.Rejected {
            requestLog.log(requestId, "study $action storage failed: ${error.javaClass.simpleName}", "error")
            return StudyOutcome.Rejected(StudyRejection.STORAGE_UNAVAILABLE)
        }
        /** 제안의 줄을 넣는다 — 표지 줄(요소 0)은 그 시도에 claude 요소 줄이 이미 있으면 넣지 않는다(고침 3 의 3) */
        fun store(rows: List<StudyElementCheck>): StudyTopicRecords = progress.inStudyLock(visitorId, topic) { session ->
            val hasElements = session.records().checks.any { it.attemptId == attemptId && it.source == ElementCheckSource.CLAUDE && it.elementNo > 0 }
            val kept = if (hasElements) rows.filter { it.elementNo > 0 } else rows
            if (kept.isNotEmpty()) session.insertChecks(kept)
            session.records()
        }
        fun marker() = listOf(StudyElementCheck(attemptId, ElementCheckSource.CLAUDE, 0, null, null, clock.instant()))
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
            return storageFailed(error)
        }
        val question = when (val read = versionQuestionOf(requestId, action, attempt, content)) {
            is StudyOutcome.Done -> read.value
            else -> return read as StudyOutcome.Rejected
        }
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
        /** 점유 뒤 제안 줄을 남기지 못하고 일찍 끝나는 길 — 이 요청의 점유만 풀어 바로 다시 부를 수 있게(고침 4 의 3) */
        fun releaseClaim() = claimed.token?.let { gradingClaim.release(attemptId, it) }
        // 점유 뒤 다시 — 그 사이 확정되었거나 다른 곳이 저장했으면 한도 · Claude 를 쓰지 않는다
        try {
            val (gate, records) = gateOf()
            passed(gate, records)?.let { return it }
        } catch (error: DataAccessException) {
            releaseClaim()
            return storageFailed(error)
        }
        // 방문자 한도 — 점유를 쥔 쪽만 쓴다. 걸리면 실패로 저장(manual) · 장애는 저장하지 않고 503
        when (gradingQuota.use(visitorId)) {
            GradingAccess.GRANTED -> Unit
            GradingAccess.REFUSED -> {
                requestLog.log(requestId, "study $action rejected(daily_limit) $subject", "warning")
                try {
                    store(marker())
                } catch (error: DataAccessException) {
                    releaseClaim()
                    return storageFailed(error)
                }
                return StudyOutcome.Manual("daily_limit", tooMany = true)
            }
            GradingAccess.UNAVAILABLE -> {
                requestLog.log(requestId, "study $action rejected(unavailable) quota outage $subject", "warning")
                releaseClaim()
                return StudyOutcome.Manual("unavailable", tooMany = false)
            }
        }
        val count = question.answerElements.size
        val result = try {
            grader.ask(requestId, GradingPrompt.of(question.text, question.answerElements, attempt.answer), clock.instant().plus(SUGGESTION_TIMEOUT))
        } catch (error: Exception) {
            requestLog.log(requestId, "study $action grader failed: ${error.javaClass.simpleName}", "error")
            EscalateResult.Refused(EscalateRefusal.UNAVAILABLE)
        }
        val now = clock.instant()
        val failure: StudyOutcome.Manual?
        val rows: List<StudyElementCheck>
        when (result) {
            is EscalateResult.Answered -> {
                val parsed = GradingPrompt.parse(result.text, count, attempt.answer, ::isWhiteSpace)
                failure = if (parsed == null) StudyOutcome.Manual("malformed", tooMany = false) else null
                rows = parsed?.mapIndexed { index, element -> StudyElementCheck(attemptId, ElementCheckSource.CLAUDE, index + 1, element.present, element.quote, now) }
                    ?: marker()
                requestLog.log(requestId, "study $action answered $subject elements=$count " +
                    if (parsed == null) "malformed" else "present=${parsed.count { it.present == true }} absent=${parsed.count { it.present == false }} " +
                        "unquoted=${parsed.count { it.present == null }}")
            }
            is EscalateResult.Refused -> {
                val tooMany = result.reason == EscalateRefusal.BUSY || result.reason == EscalateRefusal.LIMIT_REACHED
                failure = StudyOutcome.Manual(result.reason.name.lowercase(), tooMany)
                rows = marker()
                requestLog.log(requestId, "study $action refused(${result.reason.name.lowercase()}) $subject", "warning")
            }
        }
        val stored = try {
            store(rows)
        } catch (error: DataAccessException) {
            return storageFailed(error)
        }
        return failure ?: respondWith(stored)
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
        return retrieveWrite(requestId, action, "topic=$topic texts=${texts.size}", visitorId, topic, content) { session, computed, records ->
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
            readAt(head, summaryPath(topic))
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
