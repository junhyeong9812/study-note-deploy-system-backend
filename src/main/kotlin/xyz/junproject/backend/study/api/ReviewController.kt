package xyz.junproject.backend.study.api

import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.CookieValue
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.ModelAttribute
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import tools.jackson.databind.JsonNode
import xyz.junproject.backend.progress.api.VisitorCookie
import xyz.junproject.backend.shared.api.Envelope
import xyz.junproject.backend.shared.infra.RequestLog
import xyz.junproject.backend.study.domain.QuestionName
import xyz.junproject.backend.study.usecase.ConfirmationRequest
import xyz.junproject.backend.study.usecase.ReviewAnswerRequest
import xyz.junproject.backend.study.usecase.ReviewToday
import xyz.junproject.backend.study.usecase.ReviewTodayItem
import xyz.junproject.backend.study.usecase.StudyOutcome
import xyz.junproject.backend.study.usecase.StudyService

/**
 * 오늘의 복습 API `/api/review/…`(S4 — 명세 "조각 4 의 계약"과 "고침 1") — `GET /today` · `POST /answers` · `POST /give-ups` · `POST /suggestions` ·
 * `POST /confirmations` · `POST /grades`. 응답의 꼴 · 코드는 TESTING-study-review.md — POST 의 응답도 오늘의 복습 목록이다.
 * - 모든 응답에 `Cache-Control: no-store` · 쿠키를 놓지 않는다(복습은 방문자를 만들지 않는다).
 * - POST 의 몸은 단계 학습과 같이 푼다([StudyRequestBody] — 415 · 413 · 422).
 */
@RestController
@RequestMapping("/api/review")
class ReviewController(
    private val studyService: StudyService,
    private val requestLog: RequestLog,
) {
    @ModelAttribute
    fun noStore(response: HttpServletResponse) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store")
    }

    private fun respond(outcome: StudyOutcome<ReviewToday>): ResponseEntity<Map<String, Any?>> = when (outcome) {
        is StudyOutcome.Rejected -> StudyRequestBody.fail(statusOf(outcome.reason), outcome.reason.name.lowercase())
        // 채점 제안의 실패 — 학습자가 직접 확정한다(단계 학습과 같은 꼴)
        is StudyOutcome.Manual -> ResponseEntity.status(if (outcome.tooMany) HttpStatus.TOO_MANY_REQUESTS else HttpStatus.SERVICE_UNAVAILABLE)
            .body(mapOf("success" to false, "error" to mapOf("code" to outcome.code, "manual" to true)))
        is StudyOutcome.Done -> ResponseEntity.ok(Envelope.ok(todayJson(outcome.value)))
    }

    private fun todayJson(today: ReviewToday): Map<String, Any?> = linkedMapOf(
        "progress" to today.progress.name.lowercase(),
        "items" to today.items.map(::itemJson),
        "done_today" to today.doneToday,
        "cap" to today.cap,
        "remaining" to today.remaining,
        "truncated" to today.truncated,
        "missing_topics" to today.missingTopics,
        "unsplittable_topics" to today.unsplittableTopics,
        "missing_questions" to today.missingQuestions,
    ).apply { today.already?.let { put("already", it) } }

    /** 항목 하나 — 없는 칸은 싣지 않는다(`variant` 만 null 을 싣는다) */
    private fun itemJson(item: ReviewTodayItem): Map<String, Any?> = buildMap {
        put("topic", item.topic)
        put("question", QuestionName.nameOf(item.number))
        put("question_hash", item.questionHash)
        put("text", item.text)
        put("variant", item.variant)
        put("mode", item.mode.name.lowercase())
        item.progress.stage?.let { put("stage", it.name) }
        item.progress.nextReviewOn?.let { put("next_review_on", it.toString()) }
        put("state", item.state.name)
        item.attemptId?.let { put("attempt_id", it.toString()) }
        if (item.giveUpOnly) put("give_up_only", true)
        item.elements?.let { put("elements", it) }
        item.suggestion?.let { put("suggestion", suggestionJson(it)) }
        item.answerText?.let { put("answer_text", it) }
        item.grade?.let { put("grade", it.name) }
        item.variantAnswer?.let { put("variant_answer", it) }
        item.myAnswer?.let { put("my_answer", it) }
    }

    /** 처리 — 몸을 풀어 [handle] 에 넘긴다(415 · 413 이면 그 응답) */
    private fun post(request: HttpServletRequest, incomingId: String?, action: String,
                     handle: (requestId: String, body: JsonNode?) -> StudyOutcome<ReviewToday>): ResponseEntity<Map<String, Any?>> {
        val requestId = requestLog.acceptOrIssue(incomingId)
        val (refused, body) = StudyRequestBody.read(requestLog, requestId, request, action)
        if (refused != null) return refused
        return respond(handle(requestId, body))
    }

    /** 답 · 포기의 몸 — `variant` 는 없거나 null 이면 null · 0 이상의 정수가 아니면 꼴이 틀림 */
    private fun answerOf(body: JsonNode?, giveUp: Boolean): ReviewAnswerRequest {
        val variantNode = body?.get("variant")
        val variant = variantNode?.takeIf { it.isInt && it.intValue() >= 0 }?.intValue()
        val variantMalformed = variantNode != null && !variantNode.isNull && variant == null
        return ReviewAnswerRequest(body.text("attempt_id"), body.text("topic"), body.text("question"), body.text("question_hash"), variant,
            variantMalformed, if (giveUp) null else body.text("answer"), giveUp)
    }

    @GetMapping("/today")
    fun today(@CookieValue(VisitorCookie.NAME, required = false) visitorToken: String?,
              @RequestHeader("X-Request-Id", required = false) incomingId: String?): ResponseEntity<Map<String, Any?>> {
        val requestId = requestLog.acceptOrIssue(incomingId)
        return respond(studyService.reviewToday(requestId, visitorToken))
    }

    @PostMapping("/answers")
    fun answer(request: HttpServletRequest, @CookieValue(VisitorCookie.NAME, required = false) visitorToken: String?,
               @RequestHeader("X-Request-Id", required = false) incomingId: String?): ResponseEntity<Map<String, Any?>> =
        post(request, incomingId, "review answer") { requestId, body -> studyService.reviewAnswer(requestId, visitorToken, answerOf(body, giveUp = false)) }

    @PostMapping("/give-ups")
    fun giveUp(request: HttpServletRequest, @CookieValue(VisitorCookie.NAME, required = false) visitorToken: String?,
               @RequestHeader("X-Request-Id", required = false) incomingId: String?): ResponseEntity<Map<String, Any?>> =
        post(request, incomingId, "review give up") { requestId, body -> studyService.reviewAnswer(requestId, visitorToken, answerOf(body, giveUp = true)) }

    @PostMapping("/suggestions")
    fun suggest(request: HttpServletRequest, @CookieValue(VisitorCookie.NAME, required = false) visitorToken: String?,
                @RequestHeader("X-Request-Id", required = false) incomingId: String?): ResponseEntity<Map<String, Any?>> =
        post(request, incomingId, "review suggestion") { requestId, body -> studyService.reviewSuggest(requestId, visitorToken, body.text("attempt_id")) }

    @PostMapping("/confirmations")
    fun confirm(request: HttpServletRequest, @CookieValue(VisitorCookie.NAME, required = false) visitorToken: String?,
                @RequestHeader("X-Request-Id", required = false) incomingId: String?): ResponseEntity<Map<String, Any?>> =
        post(request, incomingId, "review confirmation") { requestId, body ->
            studyService.reviewConfirm(requestId, visitorToken,
                ConfirmationRequest(body.text("attempt_id"), body.arrayOf("elements") { node -> node.takeIf { it.isBoolean }?.booleanValue() }))
        }

    @PostMapping("/grades")
    fun grade(request: HttpServletRequest, @CookieValue(VisitorCookie.NAME, required = false) visitorToken: String?,
              @RequestHeader("X-Request-Id", required = false) incomingId: String?): ResponseEntity<Map<String, Any?>> =
        post(request, incomingId, "review grade") { requestId, body ->
            studyService.reviewGrade(requestId, visitorToken, body.text("attempt_id"), body.text("grade"))
        }
}
