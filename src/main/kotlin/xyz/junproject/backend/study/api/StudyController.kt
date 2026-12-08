package xyz.junproject.backend.study.api

import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.InvalidMediaTypeException
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.CookieValue
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.ModelAttribute
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import tools.jackson.core.JacksonException
import tools.jackson.core.StreamReadFeature
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import xyz.junproject.backend.progress.api.VisitorCookie
import xyz.junproject.backend.progress.usecase.StudyTopicRecords
import xyz.junproject.backend.shared.api.Envelope
import xyz.junproject.backend.shared.infra.RequestLog
import xyz.junproject.backend.study.domain.SectionState
import xyz.junproject.backend.study.domain.SectionStatus
import xyz.junproject.backend.study.usecase.ContrastRequest
import xyz.junproject.backend.study.usecase.PredictionRequest
import xyz.junproject.backend.study.usecase.StudyOutcome
import xyz.junproject.backend.study.usecase.StudyRejection
import xyz.junproject.backend.study.usecase.StudyService
import xyz.junproject.backend.study.usecase.StudyTopicState

/**
 * 단계 학습 API `/api/study/…`(S3a) — `GET /topic` · `POST /predictions` · `POST /contrasts`. 응답의 꼴 · 코드는 TESTING-study-predict.md.
 * - 모든 응답(거절 · 처리하지 못한 예외 포함)에 `Cache-Control: no-store` — 같은 주소가 방문자마다 다른 절을 싣는다.
 * - 닫힌 절(LOCKED · PREDICT)의 제목 · 글은 어느 응답에도 없다: LOCKED 는 `order` · `kind` · `state` 만, PREDICT 는 + `id` · `pre_reading_question`.
 *   거절의 몸에는 코드만(절 · 입력의 조각을 싣지 않는다).
 * - 쿠키 `study_visitor` 는 예측 · 대조가 저장된 응답에만 놓는다(새 방문자는 발급 · 아는 방문자는 기한 늘리기 — 퀴즈의 답과 같은 관례).
 * - POST 의 몸은 날것으로 받아 푼다: `Content-Type` 이 JSON 이 아니면 415 · [MAX_BODY_BYTES] 를 넘으면 413 · JSON 이 깨졌거나 칸의 꼴이 틀리면 422.
 */
@RestController
@RequestMapping("/api/study")
class StudyController(
    private val studyService: StudyService,
    private val requestLog: RequestLog,
) {
    companion object {
        /** 몸의 상한 — 예측 4,000 코드 포인트를 모두 `\uXXXX` 짝(12바이트)으로 적어도 드는 크기(48,000)에 칸의 자리를 더한 것 */
        const val MAX_BODY_BYTES = 64 * 1024
        /** 같은 칸 두 번 · 값 뒤의 글자는 틀린 JSON */
        private val bodyJson: JsonMapper = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build()
    }

    /** 이 컨트롤러의 모든 처리 앞에서 — 처리 중의 예외가 전역 오류 처리로 가도 머리글이 남는다 */
    @ModelAttribute
    fun noStore(response: HttpServletResponse) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store")
    }

    private fun statusOf(reason: StudyRejection): HttpStatus = when (reason) {
        StudyRejection.INVALID_REQUEST -> HttpStatus.UNPROCESSABLE_ENTITY
        StudyRejection.NOT_FOUND -> HttpStatus.NOT_FOUND
        StudyRejection.NOT_CURRENT, StudyRejection.ID_TAKEN -> HttpStatus.CONFLICT
        StudyRejection.DAILY_LIMIT, StudyRejection.NEW_VISITOR_RATE_LIMITED -> HttpStatus.TOO_MANY_REQUESTS
        StudyRejection.STORAGE_UNAVAILABLE, StudyRejection.CONTENT_UNAVAILABLE -> HttpStatus.SERVICE_UNAVAILABLE
    }

    private fun fail(status: HttpStatus, code: String): ResponseEntity<Map<String, Any?>> = ResponseEntity.status(status).body(Envelope.fail(code))

    /** 저장된 예측 · 대조의 응답에만 쿠키를 놓는다 — 거절 · 확인 불가에는 놓지도 지우지도 않는다 */
    private fun respond(outcome: StudyOutcome<StudyTopicState>): ResponseEntity<Map<String, Any?>> = when (outcome) {
        is StudyOutcome.Rejected -> fail(statusOf(outcome.reason), outcome.reason.name.lowercase())
        is StudyOutcome.Done -> {
            val builder = ResponseEntity.ok()
            outcome.value.cookieToken?.let { token -> builder.header(HttpHeaders.SET_COOKIE, VisitorCookie.issue(token).toString()) }
            builder.body(Envelope.ok(topicJson(outcome.value)))
        }
    }

    private fun topicJson(state: StudyTopicState): Map<String, Any?> = buildMap {
        put("topic", state.topic)
        put("available", state.unavailable == null)
        put("unavailable_reason", state.unavailable?.name?.lowercase())
        put("sections", state.sections.map { sectionJson(it, state.records) })
        put("thinking_prompts", StudyService.THINKING_PROMPTS)
        state.already?.let { put("already", it) }
    }

    /** 절 하나 — 닫힌 절은 칸을 덜어 낸다(제목 · 글 · 그 절의 기록이 없다) */
    private fun sectionJson(status: SectionStatus, records: StudyTopicRecords): Map<String, Any?> = buildMap {
        put("order", status.order)
        put("kind", status.kind.name)
        put("state", status.state.name)
        if (status.state == SectionState.LOCKED) return@buildMap
        put("id", status.section.id)
        if (status.state.open) {
            put("title", status.section.title)
            put("markdown", status.section.markdown)
        }
        status.staged?.let { put("pre_reading_question", it.preReadingQuestion) }
        if (!status.state.open) return@buildMap
        records.predictions.firstOrNull { it.sectionId == status.section.id }?.let { prediction ->
            put("prediction", mapOf("text" to prediction.text, "submitted_at" to prediction.submittedAt.toString()))
        }
        records.contrasts.firstOrNull { it.sectionId == status.section.id }?.takeIf { status.state == SectionState.CONTRASTED }?.let { contrast ->
            put("contrast", mapOf("verdict" to contrast.verdict.name, "explanation" to contrast.explanation, "submitted_at" to contrast.submittedAt.toString()))
        }
    }

    /** 몸을 JSON 객체로 — 415 · 413 이면 그 응답(왼쪽), 깨졌거나 객체가 아니면 null(오른쪽 — 서비스가 invalid_request 로 거절한다) */
    private fun bodyOf(requestId: String, request: HttpServletRequest, action: String): Pair<ResponseEntity<Map<String, Any?>>?, JsonNode?> {
        val contentType = try {
            request.contentType?.let(MediaType::parseMediaType)
        } catch (_: InvalidMediaTypeException) {
            null
        }
        if (contentType == null || !contentType.equalsTypeAndSubtype(MediaType.APPLICATION_JSON)) {
            requestLog.log(requestId, "study $action rejected(unsupported_media_type)", "warning")
            return fail(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "unsupported_media_type") to null
        }
        if (request.contentLengthLong > MAX_BODY_BYTES) {
            requestLog.log(requestId, "study $action rejected(body_too_large) length=${request.contentLengthLong}", "warning")
            return fail(HttpStatus.CONTENT_TOO_LARGE, "body_too_large") to null
        }
        val raw = request.inputStream.readNBytes(MAX_BODY_BYTES + 1)
        if (raw.size > MAX_BODY_BYTES) {
            requestLog.log(requestId, "study $action rejected(body_too_large) chunked", "warning")
            return fail(HttpStatus.CONTENT_TOO_LARGE, "body_too_large") to null
        }
        val body = try {
            bodyJson.readTree(raw)
        } catch (_: JacksonException) {
            null
        }
        return null to body?.takeIf { it.isObject }
    }

    /** 글자 칸 — 없거나 글자가 아니면 null(꼴이 틀린 값은 없는 것으로 넘겨 서비스가 거절한다) */
    private fun JsonNode?.text(field: String): String? = this?.get(field)?.takeIf { it.isString }?.stringValue()

    @GetMapping("/topic")
    fun topic(
        @RequestParam(required = false) topic: String?,
        @CookieValue(VisitorCookie.NAME, required = false) visitorToken: String?,
        @RequestHeader("X-Request-Id", required = false) incomingId: String?,
    ): ResponseEntity<Map<String, Any?>> {
        val requestId = requestLog.acceptOrIssue(incomingId)
        return respond(studyService.topic(requestId, visitorToken, topic))     // 읽기의 상태에는 쿠키 토큰이 없다 — 쿠키를 놓지 않는다
    }

    @PostMapping("/predictions")
    fun predict(
        request: HttpServletRequest,
        @CookieValue(VisitorCookie.NAME, required = false) visitorToken: String?,
        @RequestHeader("X-Request-Id", required = false) incomingId: String?,
    ): ResponseEntity<Map<String, Any?>> {
        val requestId = requestLog.acceptOrIssue(incomingId)
        val (refused, body) = bodyOf(requestId, request, "prediction")
        if (refused != null) return refused
        val prediction = PredictionRequest(body.text("prediction_id"), body.text("topic"), body.text("section_id"), body.text("prediction"))
        return respond(studyService.predict(requestId, visitorToken, prediction))
    }

    @PostMapping("/contrasts")
    fun contrast(
        request: HttpServletRequest,
        @CookieValue(VisitorCookie.NAME, required = false) visitorToken: String?,
        @RequestHeader("X-Request-Id", required = false) incomingId: String?,
    ): ResponseEntity<Map<String, Any?>> {
        val requestId = requestLog.acceptOrIssue(incomingId)
        val (refused, body) = bodyOf(requestId, request, "contrast")
        if (refused != null) return refused
        val explanationNode = body?.get("explanation")
        val contrast = ContrastRequest(body.text("contrast_id"), body.text("topic"), body.text("section_id"), body.text("verdict"),
            body.text("explanation"), explanationMalformed = explanationNode != null && !explanationNode.isNull && !explanationNode.isString)
        return respond(studyService.contrast(requestId, visitorToken, contrast))
    }
    // ── S3b(인출 → 통합) — 껍데기: 길만 두고 늘 던진다(S3b 의 구현 워커가 채운다 · 꼴은 TESTING-study-retrieve.md) ──

    @PostMapping("/hints")
    fun hint(request: HttpServletRequest, @CookieValue(VisitorCookie.NAME, required = false) visitorToken: String?,
             @RequestHeader("X-Request-Id", required = false) incomingId: String?): ResponseEntity<Map<String, Any?>> = TODO("S3b: 힌트")

    @PostMapping("/answers")
    fun answer(request: HttpServletRequest, @CookieValue(VisitorCookie.NAME, required = false) visitorToken: String?,
               @RequestHeader("X-Request-Id", required = false) incomingId: String?): ResponseEntity<Map<String, Any?>> = TODO("S3b: 답 · 포기")

    @PostMapping("/suggestions")
    fun suggest(request: HttpServletRequest, @CookieValue(VisitorCookie.NAME, required = false) visitorToken: String?,
                @RequestHeader("X-Request-Id", required = false) incomingId: String?): ResponseEntity<Map<String, Any?>> = TODO("S3b: 채점 제안")

    @PostMapping("/confirmations")
    fun confirm(request: HttpServletRequest, @CookieValue(VisitorCookie.NAME, required = false) visitorToken: String?,
                @RequestHeader("X-Request-Id", required = false) incomingId: String?): ResponseEntity<Map<String, Any?>> = TODO("S3b: 확정")

    @PostMapping("/connections")
    fun connect(request: HttpServletRequest, @CookieValue(VisitorCookie.NAME, required = false) visitorToken: String?,
                @RequestHeader("X-Request-Id", required = false) incomingId: String?): ResponseEntity<Map<String, Any?>> = TODO("S3b: 연결 쓰기")
}
