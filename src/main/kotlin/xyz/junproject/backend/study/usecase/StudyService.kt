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
import java.io.FileNotFoundException
import java.time.Clock
import java.util.UUID

/** 단계 학습의 거절 — 컨트롤러가 응답의 상태와 code(이름의 소문자)로 옮긴다. 어느 거절에도 절의 제목 · 글을 싣지 않는다 */
enum class StudyRejection {
    INVALID_REQUEST, NOT_FOUND, NOT_CURRENT, ID_TAKEN, DAILY_LIMIT, NEW_VISITOR_RATE_LIMITED, STORAGE_UNAVAILABLE, CONTENT_UNAVAILABLE,
}

sealed interface StudyOutcome<out T> {
    data class Done<T>(val value: T) : StudyOutcome<T>
    data class Rejected(val reason: StudyRejection) : StudyOutcome<Nothing>
}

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
)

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
    }

    // ── 내용 읽기 ──────────────────────────────────────────

    /** 글 저장소를 읽지 못함(git 의 장애 · 시간 초과) — "없음"과 다르다. 학습 API 는 503 content_unavailable */
    private class ContentUnavailable(cause: Exception) : RuntimeException(cause)

    /** 지금 판의 그 주제 — 없는 주제면 [NotFound] · 학습 콘텐츠를 쓸 수 없으면 [Unavailable] */
    private sealed interface TopicContent {
        data object NotFound : TopicContent
        /** [problem] = 꼴이 어긋난 갈래의 이름(malformed 일 때만 — 로그용 · 까닭의 글에는 제목이 섞일 수 있어 쓰지 않는다) */
        data class Unavailable(val reason: UnavailableReason, val problem: String? = null) : TopicContent
        /** [sha] = 읽은 판 · [sections] = 정리 글을 한 번 나눈 절 · [staged] = 학습 콘텐츠의 네 단계 절 */
        data class Available(val sha: String, val sections: List<DocumentSection>, val staged: List<StudySection>) : TopicContent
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
        return when (val reading = StudyContentReader.read(study, questions, summary.orEmpty())) {
            is StudyContentReading.Read -> TopicContent.Available(head, DocumentSections.of(summary.orEmpty()), reading.content.sections)
            is StudyContentReading.Malformed -> TopicContent.Unavailable(UnavailableReason.MALFORMED, reading.problem.name)
        }
    }

    private fun studyPath(topic: String) = "$topic/4-study.md"

    /** 이미 읽은 정리 글과 학습 콘텐츠 */
    private class StudyTexts(val summary: String, val study: String)

    /** 학습 콘텐츠를 쓸 수 없는 주제의 WARN 한 줄(고침 2 의 7) — 까닭의 갈래만 */
    private fun logUnavailable(requestId: String, action: String, topic: String, content: TopicContent.Unavailable) =
        requestLog.log(requestId, "study $action unavailable topic=$topic reason=${content.reason.name.lowercase()}" +
            (content.problem?.let { " problem=$it" } ?: ""), "warning")

    private fun statusesOf(content: TopicContent.Available, records: StudyTopicRecords): List<SectionStatus> =
        StudySectionStates.of(content.sections, content.staged, records.predictions.map { it.sectionId }.toSet(), records.contrasts.map { it.sectionId }.toSet())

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
        val statuses = statusesOf(available, records)
        requestLog.log(requestId, "study topic topic=$topic sections=${statuses.size} open=${statuses.count { it.state.open }}")
        return StudyOutcome.Done(StudyTopicState(topic, null, statuses, records))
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
        is StudyWriteOutcome.Stored -> StudyOutcome.Done(StudyTopicState(topic, null, statusesOf(content, outcome.records), outcome.records,
            outcome.cookieToken, already = outcome.result == StudyWriteResult.ALREADY))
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
        }
        val contrast = StudyContrast(contrastId, topic, sectionId, verdict, explanation, clock.instant())
        val outcome = progress.submitContrast(requestId, presentedToken, contrast,
            isCurrent = { records -> stateOf(content, records, sectionId) == SectionState.CONTRAST })
        return writtenOutcome(content, topic, outcome)
    }

    // ── 학습 채팅의 재료 ────────────────────────────────────

    /** 지금 판의 정리 글과 학습 콘텐츠 — 둘 중 하나라도 없으면 그 칸이 null. 장애는 [ContentUnavailable] */
    private class ReadTexts(val head: String, val summary: String?, val study: String?)

    private fun readTexts(topic: String): ReadTexts = currentHead().let { head -> ReadTexts(head, readAt(head, summaryPath(topic)), readAt(head, studyPath(topic))) }

    /**
     * 그 방문자에게 열린 절 — 주제 상태와 같은 읽기 · 같은 계산. 닫는 쪽으로 실패한다:
     * 지금 판 · 정리 글을 읽지 못함 → 문서 없이 / 없는 주제 · 학습 콘텐츠 없음 · 읽지 못함 · 꼴 어긋남 → 처음부터 열린 절만(어느 절이 네 단계 절인지 모르니 `intro` 만) /
     * DB 를 쓸 수 없음 · 모르는 방문자 → 빈 기록의 열린 절(첫 네 단계 절 앞의 읽기만 절). 방문자를 만들지 않는다.
     * 기록의 판([StudyChatView.historyVersion])은 정리 글과 학습 콘텐츠를 모두 읽었을 때만 — 아니면 null(기록 없이 · 쓰지 않는다)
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
        val introOnly = { version: String? -> StudyChatView(DocumentSections.of(summary).filter { it.id == DocumentSections.INTRO_ID }, null, emptyMap(), version) }
        val study = try {
            readAt(head, studyPath(topic))
        } catch (failure: ContentUnavailable) {
            requestLog.log(requestId, "study chat intro only: study content unreadable topic=$topic (${failure.cause?.javaClass?.simpleName})", "warning")
            return introOnly(null)
        }
        if (study == null) {
            requestLog.log(requestId, "study chat intro only: no study content topic=$topic", "warning")
            return introOnly(null)
        }
        val version = studyVersionOf(summary, study)
        // 어느 절이 네 단계 절인지 모르면 intro(제목이 없어 네 단계 절일 수 없다)만
        val content = try {
            contentOf(topic, head, StudyTexts(summary, study))
        } catch (failure: ContentUnavailable) {
            requestLog.log(requestId, "study chat intro only: content unreadable topic=$topic (${failure.cause?.javaClass?.simpleName})", "warning")
            return introOnly(version)
        }
        val available = when (content) {
            is TopicContent.Available -> content
            TopicContent.NotFound -> return introOnly(version).also { requestLog.log(requestId, "study chat intro only: no question file topic=$topic", "warning") }
            is TopicContent.Unavailable -> return introOnly(version).also { logUnavailable(requestId, "chat", topic, content) }
        }
        val records = when (val read = progress.studyRecords(requestId, visitorToken, topic)) {
            is VisitorRead.Read -> read.value
            VisitorRead.NoVisitor, VisitorRead.StorageUnavailable -> StudyTopicRecords.EMPTY
        }
        val statuses = statusesOf(available, records)
        val open = statuses.filter { it.state.open }
        val openIds = open.map { it.section.id }.toSet()
        requestLog.log(requestId, "study chat topic=$topic sections=${statuses.size} open=${open.size}")
        return StudyChatView(
            openSections = open.map { it.section },
            preReadingQuestion = statuses.firstOrNull { it.state == SectionState.PREDICT }?.staged?.preReadingQuestion,
            predictions = records.predictions.filter { it.sectionId in openIds }.associate { it.sectionId to it.text },
            historyVersion = version,
        )
    }

    /** 학습 채팅 기록의 지금 판 — 정리 글과 학습 콘텐츠를 모두 읽었을 때만(아니면 null — 기록을 보이지 않는다) */
    override fun historyVersionOf(requestId: String, topic: String): String? =
        try {
            val texts = readTexts(topic)
            if (texts.summary == null || texts.study == null) null else studyVersionOf(texts.summary, texts.study)
        } catch (failure: ContentUnavailable) {
            requestLog.log(requestId, "study chat history without version topic=$topic (${failure.cause?.javaClass?.simpleName})", "warning")
            null
        }
}
