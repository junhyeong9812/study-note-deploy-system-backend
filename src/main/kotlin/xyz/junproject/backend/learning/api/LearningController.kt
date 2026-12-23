package xyz.junproject.backend.learning.api

import jakarta.servlet.http.HttpServletRequest
import org.springframework.http.CacheControl
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.InvalidMediaTypeException
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.CookieValue
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import tools.jackson.core.JacksonException
import tools.jackson.core.StreamReadFeature
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.json.JsonMapper
import xyz.junproject.backend.learning.usecase.LearningOutcome
import xyz.junproject.backend.learning.usecase.LearningPathService
import xyz.junproject.backend.learning.usecase.LearningRejection
import xyz.junproject.backend.learning.usecase.PathProgress
import xyz.junproject.backend.learning.usecase.TopicProgress
import xyz.junproject.backend.progress.api.VisitorCookie
import xyz.junproject.backend.shared.api.Envelope
import xyz.junproject.backend.shared.infra.RequestLog

/**
 * 학습 경로 `/api/learning/…`(⑩ S4 조각 1 · 1b · 2). 모든 응답(거절 포함)에 `Cache-Control: no-store`.
 * 쿠키 `study_visitor`: 조회(GET)는 읽기만 한다. 읽음 표시(`POST /reading`)는 표시를 저장한 응답에만 놓는다(새 방문자는 발급, 아는 방문자는 기한 늘리기 —
 * 퀴즈의 답과 같은 관례). 글의 본문은 싣지 않는다(주제의 경로 · 이름 · 종류 · 상태 · 수만)
 */
@RestController
@RequestMapping("/api/learning")
class LearningController(
    private val learningPathService: LearningPathService,
    private val requestLog: RequestLog,
) {
    companion object {
        /** 읽음 표시의 본문 상한 — 주제 경로 하나(`{"topic", "read"}`)라 4KB 면 넉넉하다(퀴즈의 답보다 작다) */
        const val MAX_READING_BODY_BYTES = 4 * 1024
        /** 같은 칸 두 번 · 값 뒤의 글자는 틀린 JSON */
        private val bodyJson: JsonMapper = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build()
        /** 저장된 보고의 metrics(서버가 쓴 JSON)를 응답의 객체로 */
        private val metricsJson: JsonMapper = JsonMapper.builder().build()
    }

    private fun statusOf(reason: LearningRejection): HttpStatus = when (reason) {
        LearningRejection.INVALID_REQUEST -> HttpStatus.UNPROCESSABLE_ENTITY
        LearningRejection.NOT_FOUND -> HttpStatus.NOT_FOUND
        LearningRejection.QUIZ_TOPIC -> HttpStatus.CONFLICT
        LearningRejection.DAILY_LIMIT -> HttpStatus.TOO_MANY_REQUESTS
        LearningRejection.CONTENT_UNAVAILABLE, LearningRejection.STORAGE_UNAVAILABLE -> HttpStatus.SERVICE_UNAVAILABLE
    }

    private fun fail(status: HttpStatus, code: String): ResponseEntity<Map<String, Any?>> =
        ResponseEntity.status(status).cacheControl(CacheControl.noStore()).body(Envelope.fail(code))

    private fun <T> respond(outcome: LearningOutcome<T>, body: (T) -> Map<String, Any?>): ResponseEntity<Map<String, Any?>> = when (outcome) {
        is LearningOutcome.Done -> ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(Envelope.ok(body(outcome.value)))
        is LearningOutcome.Rejected -> ResponseEntity.status(statusOf(outcome.reason)).cacheControl(CacheControl.noStore())
            .body(Envelope.fail(outcome.reason.name.lowercase()))
    }

    private fun nextTopicJson(topic: TopicProgress?): Map<String, Any?>? = topic?.let { mapOf("topic" to it.topic, "name" to it.name) }

    private fun pathSummaryJson(path: PathProgress): Map<String, Any?> = mapOf(
        "id" to path.id, "name" to path.name, "topics_total" to path.topics.size,
        "topics_completed" to path.topicsCompleted, "topics_started" to path.topicsStarted,
        "next_topic" to nextTopicJson(path.nextTopic),
    )

    private fun topicJson(topic: TopicProgress): Map<String, Any?> = mapOf(
        "topic" to topic.topic, "name" to topic.name, "kind" to topic.kind.name.lowercase(), "state" to topic.state.name.lowercase(),
        "questions_total" to topic.questionsTotal, "questions_answered" to topic.questionsAnswered, "questions_correct" to topic.questionsCorrect,
    )

    @GetMapping("/paths")
    fun paths(
        @CookieValue(VisitorCookie.NAME, required = false) visitorToken: String?,
        @RequestHeader("X-Request-Id", required = false) incomingId: String?,
    ): ResponseEntity<Map<String, Any?>> {
        val requestId = requestLog.acceptOrIssue(incomingId)
        return respond(learningPathService.paths(requestId, visitorToken)) { list ->
            mapOf(
                "progress" to list.progress.name.lowercase(), "content_sha" to list.contentSha,
                "resume" to list.resume?.let { resume -> mapOf("path_id" to resume.pathId, "topic" to resume.topic.topic, "name" to resume.topic.name) },
                "groups" to list.groups.map { group ->
                    mapOf("id" to group.id, "title" to group.title, "parallel" to group.parallel, "section" to group.section,
                        "paths" to group.paths.map(::pathSummaryJson))
                },
            )
        }
    }

    @GetMapping("/path")
    fun path(
        @RequestParam(required = false) id: String?,
        @CookieValue(VisitorCookie.NAME, required = false) visitorToken: String?,
        @RequestHeader("X-Request-Id", required = false) incomingId: String?,
    ): ResponseEntity<Map<String, Any?>> {
        val requestId = requestLog.acceptOrIssue(incomingId)
        return respond(learningPathService.path(requestId, visitorToken, id)) { detail ->
            mapOf(
                "id" to detail.path.id, "name" to detail.path.name, "progress" to detail.progress.name.lowercase(), "content_sha" to detail.contentSha,
                "next_topic" to nextTopicJson(detail.path.nextTopic),
                "topics" to detail.path.topics.map(::topicJson),
            )
        }
    }

    @GetMapping("/history")
    fun history(
        @RequestParam(required = false) days: String?,
        @CookieValue(VisitorCookie.NAME, required = false) visitorToken: String?,
        @RequestHeader("X-Request-Id", required = false) incomingId: String?,
    ): ResponseEntity<Map<String, Any?>> {
        val requestId = requestLog.acceptOrIssue(incomingId)
        return respond(learningPathService.history(requestId, visitorToken, days)) { history ->
            mapOf(
                "progress" to history.progress.name.lowercase(), "today" to history.today.toString(), "visitor_label" to history.visitorLabel,
                "current_path" to history.currentPath?.let { path ->
                    mapOf("id" to path.id, "name" to path.name, "topics_total" to path.topics.size, "topics_completed" to path.topicsCompleted)
                },
                "days" to history.days.map { day ->
                    mapOf(
                        "date" to day.date.toString(), "answered" to day.answered, "correct" to day.correct, "read" to day.read,
                        "topics" to day.topics.map { mapOf("topic" to it.topic, "name" to it.name, "answered" to it.answered, "correct" to it.correct) },
                        "completed" to day.completed.map { mapOf("topic" to it.topic, "name" to it.name) },
                    )
                },
            )
        }
    }

    /**
     * 주제를 끝낼 때의 보고(T6a) — `?limit=<1..50>&offset=<0..10000>`. 쿠키의 방문자 자신의 것만(방문자 · 보고 번호를 가리키는 칸은 받지 않는다).
     * 쿠키를 읽기만 한다(`Set-Cookie` 없음). 조회 앞에 ②(단계 학습 콘텐츠가 없는 주제의 끝냄)를 채운다
     */
    @GetMapping("/reports")
    fun reports(
        @RequestParam(required = false) limit: String?,
        @RequestParam(required = false) offset: String?,
        @CookieValue(VisitorCookie.NAME, required = false) visitorToken: String?,
        @RequestHeader("X-Request-Id", required = false) incomingId: String?,
    ): ResponseEntity<Map<String, Any?>> {
        val requestId = requestLog.acceptOrIssue(incomingId)
        return respond(learningPathService.reports(requestId, visitorToken, limit, offset)) { page ->
            mapOf(
                "progress" to page.progress.name.lowercase(),
                "completion_check" to page.completionCheck?.name?.lowercase(),
                "reports" to page.reports.map { report ->
                    mapOf(
                        "report_id" to report.reportId.toString(), "topic" to report.topicPath, "kind" to report.kind.word,
                        "version" to report.version, "content_sha" to report.contentSha, "created_at" to report.createdAt.toString(),
                        "metrics" to metricsJson.readValue(report.metricsJson, LinkedHashMap::class.java),
                    )
                },
                "next_offset" to page.nextOffset,
            )
        }
    }

    /**
     * 읽음 표시 — 본문 `{"topic", "read"}`. 몸은 날것으로 받아 푸는 앞에서 거절한다: `Content-Type` 이 `application/json` 이 아니면 415
     * (다른 사이트의 단순 폼 POST 가 닿지 않게) · 몸이 [MAX_READING_BODY_BYTES] 를 넘으면 413(그 뒤를 읽지 않는다) · JSON 이 깨졌거나 칸의 꼴이
     * 틀리면 422 `invalid_request`. 저장한 응답에만 `Set-Cookie`. 새 방문자의 분당 상한을 넘으면 퀴즈의 첫 답처럼 200 · 저장하지 않음
     * (`marked_at` null · `not_saved_reason` `new_visitor_rate_limited`)
     */
    @PostMapping("/reading")
    fun markReading(
        request: HttpServletRequest,
        @CookieValue(VisitorCookie.NAME, required = false) visitorToken: String?,
        @RequestHeader("X-Request-Id", required = false) incomingId: String?,
    ): ResponseEntity<Map<String, Any?>> {
        val requestId = requestLog.acceptOrIssue(incomingId)
        val contentType = try {
            request.contentType?.let(MediaType::parseMediaType)
        } catch (_: InvalidMediaTypeException) {
            null
        }
        if (contentType == null || !contentType.equalsTypeAndSubtype(MediaType.APPLICATION_JSON)) {
            requestLog.log(requestId, "learning reading rejected(unsupported_media_type)", "warning")
            return fail(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "unsupported_media_type")
        }
        if (request.contentLengthLong > MAX_READING_BODY_BYTES) {
            requestLog.log(requestId, "learning reading rejected(body_too_large) length=${request.contentLengthLong}", "warning")
            return fail(HttpStatus.CONTENT_TOO_LARGE, "body_too_large")
        }
        val raw = request.inputStream.readNBytes(MAX_READING_BODY_BYTES + 1)
        if (raw.size > MAX_READING_BODY_BYTES) {
            requestLog.log(requestId, "learning reading rejected(body_too_large) chunked", "warning")
            return fail(HttpStatus.CONTENT_TOO_LARGE, "body_too_large")
        }
        val body = try {
            bodyJson.readTree(raw)
        } catch (_: JacksonException) {
            null
        }
        // 칸의 꼴이 틀리면(글자가 아닌 topic · 참거짓이 아닌 read · 객체가 아닌 몸) 없는 것으로 넘긴다 — 서비스가 invalid_request 로 거절한다
        val topic = body?.takeIf { it.isObject }?.get("topic")?.takeIf { it.isString }?.stringValue()
        val read = body?.takeIf { it.isObject }?.get("read")?.takeIf { it.isBoolean }?.booleanValue()
        val outcome = learningPathService.markReading(requestId, visitorToken, topic, read)
        val response = respond(outcome) { result ->
            buildMap {
                put("topic", result.topic)
                put("read", result.read)
                put("marked_at", result.markedAt?.toString())
                result.notSavedReason?.let { put("not_saved_reason", it.name.lowercase()) }
            }
        }
        // 저장했을 때만 쿠키를 놓는다 — 같은 상태 · 상한 · 거절 · 확인 불가에는 놓지도 지우지도 않는다
        val cookieToken = (outcome as? LearningOutcome.Done)?.value?.cookieToken ?: return response
        return ResponseEntity.status(response.statusCode).cacheControl(CacheControl.noStore())
            .header(HttpHeaders.SET_COOKIE, VisitorCookie.issue(cookieToken).toString()).body(response.body)
    }
}
