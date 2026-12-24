package xyz.junproject.backend.practice.api

import jakarta.servlet.http.HttpServletRequest
import org.springframework.http.CacheControl
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import xyz.junproject.backend.owner.usecase.OwnerJudge
import xyz.junproject.backend.practice.usecase.PracticeOutcome
import xyz.junproject.backend.practice.usecase.PracticeRejection
import xyz.junproject.backend.practice.usecase.PracticeReviewService
import xyz.junproject.backend.practice.usecase.StoredReview
import xyz.junproject.backend.shared.api.Envelope
import xyz.junproject.backend.shared.infra.RequestLog
import java.util.UUID

/**
 * 제출 하나에 대한 Claude 의 의견 `/api/practice/submissions/{id}/review` — 주인만([PracticeController] 처럼 다른 어떤 검사보다 먼저).
 * `GET` 은 저장된 것을 주고 Claude 를 부르지 않는다. `POST` 는 몸을 읽지 않는다. 모든 응답에 `Cache-Control: no-store`.
 * 다른 사이트가 보낸 `POST` 는 front 의 중계가 거른다 — 주인 쿠키는 `Secure` 에 사이트의 도메인이라 LAN 의 이 서버로 바로 오는 요청에는 실리지 않는다.
 */
@RestController
@RequestMapping("/api/practice/submissions/{id}/review")
class PracticeReviewController(
    private val practiceReviewService: PracticeReviewService,
    private val requestLog: RequestLog,
    private val ownerJudge: OwnerJudge,
) {
    @GetMapping
    fun find(@PathVariable id: String, request: HttpServletRequest, @RequestHeader("X-Request-Id", required = false) incomingId: String?) =
        answer(id, request, incomingId, practiceReviewService::find) { found ->
            mapOf("available" to found.available, "review" to found.review?.let(::reviewJson))
        }

    @PostMapping
    fun request(@PathVariable id: String, request: HttpServletRequest, @RequestHeader("X-Request-Id", required = false) incomingId: String?): ResponseEntity<Map<String, Any?>> {
        val deadline = practiceReviewService.deadlineFromNow()
        return answer(id, request, incomingId, { requestId, submissionId -> practiceReviewService.request(requestId, submissionId, deadline) }) { reply ->
            mapOf("review" to reviewJson(reply.review), "saved" to reply.saved)
        }
    }

    private fun <T> answer(id: String, request: HttpServletRequest, incomingId: String?, work: (String, UUID) -> PracticeOutcome<T>, body: (T) -> Map<String, Any?>): ResponseEntity<Map<String, Any?>> {
        val requestId = requestLog.acceptOrIssue(incomingId)
        if (!ownerJudge.judge(requestId, request).owner) return fail(PracticeRejection.OWNER_ONLY)
        if (!PracticeController.UUID_FORM.matches(id)) return fail(PracticeRejection.INVALID_SUBMISSION_ID)
        return try {
            when (val outcome = work(requestId, UUID.fromString(id))) {
                is PracticeOutcome.Done -> respond(HttpStatus.OK, Envelope.ok(body(outcome.value)))
                is PracticeOutcome.Rejected -> fail(outcome.reason)
            }
        } catch (error: Exception) {
            // 예상하지 못한 예외 — 종류만 남긴다(공통 처리기는 예외의 글을 남겨 제출 · 의견이 섞일 수 있다)
            requestLog.log(requestId, "practice review failed: ${error.javaClass.simpleName}", "error")
            respond(HttpStatus.INTERNAL_SERVER_ERROR, Envelope.fail("internal"))
        }
    }

    private fun fail(reason: PracticeRejection) = respond(PracticeController.statusOf(reason), Envelope.fail(reason.code))

    private fun respond(status: HttpStatus, body: Map<String, Any?>): ResponseEntity<Map<String, Any?>> =
        ResponseEntity.status(status).cacheControl(CacheControl.noStore()).body(body)

    private fun reviewJson(stored: StoredReview): Map<String, Any?> = stored.review.fields() + ("created_at" to stored.createdAt.toString())
}
