package xyz.junproject.backend.learning.api

import jakarta.servlet.http.HttpServletRequest
import org.springframework.http.CacheControl
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.CookieValue
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import xyz.junproject.backend.chat.api.ChatSessionCookie
import xyz.junproject.backend.chat.usecase.ChatService
import xyz.junproject.backend.learning.usecase.RoadmapAgentService
import xyz.junproject.backend.learning.usecase.RoadmapOutcome
import xyz.junproject.backend.learning.usecase.RoadmapRejection
import xyz.junproject.backend.learning.usecase.TopicProgress
import xyz.junproject.backend.progress.api.VisitorCookie
import xyz.junproject.backend.quiz.usecase.ProgressLoad
import xyz.junproject.backend.shared.api.Envelope
import xyz.junproject.backend.shared.infra.RequestLog
import xyz.junproject.backend.study.api.StudyRequestBody
import xyz.junproject.backend.study.api.text
import java.util.UUID

/**
 * 로드맵 에이전트 `/api/learning/roadmap/…`(T6b). 모든 응답(거절 포함)에 `Cache-Control: no-store`.
 * 쿠키 `study_visitor` 는 읽기만 한다(방문자를 만들지 않는다). 대화의 세션은 채팅과 같은 `chat_session` — 없으면 아는 방문자의 대화 조회와
 * 답을 저장한 응답에서만 발급한다(조회에서 미리 놓아야 답을 기다리다 떠난 브라우저가 돌아와 그 답을 본다)
 */
@RestController
@RequestMapping("/api/learning/roadmap")
class RoadmapController(
    private val roadmapAgentService: RoadmapAgentService,
    private val requestLog: RequestLog,
) {
    private fun statusOf(reason: RoadmapRejection): HttpStatus = when (reason) {
        RoadmapRejection.INVALID_REQUEST -> HttpStatus.UNPROCESSABLE_ENTITY
        RoadmapRejection.LOGIN_REQUIRED -> HttpStatus.UNAUTHORIZED
        RoadmapRejection.NO_RECORD, RoadmapRejection.VISITOR_CHANGED -> HttpStatus.CONFLICT
        RoadmapRejection.DAILY_LIMIT, RoadmapRejection.DAILY_LIMIT_ALL, RoadmapRejection.CLAUDE_LIMIT, RoadmapRejection.CLAUDE_DISABLED,
        RoadmapRejection.CLAUDE_BUSY -> HttpStatus.TOO_MANY_REQUESTS
        RoadmapRejection.CLAUDE_TIMEOUT -> HttpStatus.GATEWAY_TIMEOUT
        RoadmapRejection.CLAUDE_UNAVAILABLE, RoadmapRejection.CONTENT_UNAVAILABLE, RoadmapRejection.STORAGE_UNAVAILABLE -> HttpStatus.SERVICE_UNAVAILABLE
    }

    private fun respond(status: HttpStatus, body: Map<String, Any?>, issuedSession: String? = null): ResponseEntity<Map<String, Any?>> =
        ResponseEntity.status(status).cacheControl(CacheControl.noStore())
            .apply { issuedSession?.let { header(HttpHeaders.SET_COOKIE, ChatSessionCookie.issue(it).toString()) } }
            .body(body)

    private fun fail(reason: RoadmapRejection) = respond(statusOf(reason), Envelope.fail(reason.name.lowercase()))

    /** 예상하지 못한 예외 — 종류만 남긴다(공통 처리기는 예외의 글을 남겨 질문 · 답이 섞일 수 있다) */
    private fun guarded(requestId: String, action: String, work: () -> ResponseEntity<Map<String, Any?>>): ResponseEntity<Map<String, Any?>> = try {
        work()
    } catch (error: Exception) {
        requestLog.log(requestId, "roadmap $action failed: ${error.javaClass.simpleName}", "error")
        respond(HttpStatus.INTERNAL_SERVER_ERROR, Envelope.fail("internal"))
    }

    private fun recommendationsJson(topics: List<TopicProgress>) = topics.map { mapOf("topic" to it.topic, "name" to it.name) }

    @GetMapping("/messages")
    fun messages(
        @CookieValue(VisitorCookie.NAME, required = false) visitorToken: String?,
        @CookieValue(ChatSessionCookie.NAME, required = false) sessionValue: String?,
        @RequestHeader("X-Request-Id", required = false) incomingId: String?,
    ): ResponseEntity<Map<String, Any?>> {
        val requestId = requestLog.acceptOrIssue(incomingId)
        val sessionId = sessionValue?.takeIf(ChatService::isSessionId)
        return guarded(requestId, "messages") {
            when (val outcome = roadmapAgentService.messages(requestId, visitorToken, sessionId)) {
                is RoadmapOutcome.Rejected -> fail(outcome.reason)
                is RoadmapOutcome.Done -> {
                    val conversation = outcome.value
                    val issued = if (sessionId == null && conversation.available && conversation.progress == ProgressLoad.LOADED) UUID.randomUUID().toString() else null
                    respond(HttpStatus.OK, Envelope.ok(mapOf(
                        "available" to conversation.available, "progress" to conversation.progress.name.lowercase(),
                        "messages" to conversation.messages.map { message ->
                            buildMap {
                                put("role", message.role)
                                put("content", message.content)
                                message.recommendations?.let { put("recommendations", recommendationsJson(it)) }
                            }
                        },
                    )), issued)
                }
            }
        }
    }

    /** 질문 — 본문 `{"question": "1 ~ 1000자"}`. 몸은 단계 학습의 POST 와 같이 푼다(415 · 413 · 422). 질문 밖의 칸은 보지 않는다 */
    @PostMapping("/questions")
    fun ask(
        request: HttpServletRequest,
        @CookieValue(VisitorCookie.NAME, required = false) visitorToken: String?,
        @CookieValue(ChatSessionCookie.NAME, required = false) sessionValue: String?,
        @RequestHeader("X-Request-Id", required = false) incomingId: String?,
    ): ResponseEntity<Map<String, Any?>> {
        val deadline = roadmapAgentService.deadlineFromNow()      // 몸을 읽는 시간도 기한 안에 든다
        val requestId = requestLog.acceptOrIssue(incomingId)
        return guarded(requestId, "question") {
            val (refused, body) = StudyRequestBody.read(requestLog, requestId, request, "roadmap question")
            if (refused != null) return@guarded ResponseEntity.status(refused.statusCode).cacheControl(CacheControl.noStore()).body(refused.body)
            val existing = sessionValue?.takeIf(ChatService::isSessionId)
            val sessionId = existing ?: UUID.randomUUID().toString()
            when (val outcome = roadmapAgentService.ask(requestId, visitorToken, sessionId, body.text("question"), deadline)) {
                is RoadmapOutcome.Rejected -> fail(outcome.reason)
                is RoadmapOutcome.Done -> {
                    val reply = outcome.value
                    respond(HttpStatus.OK, Envelope.ok(mapOf("answer" to reply.answer, "truncated" to reply.truncated, "saved" to reply.saved,
                        "recommendations" to recommendationsJson(reply.recommendations))), sessionId.takeIf { existing == null && reply.saved })
                }
            }
        }
    }
}
