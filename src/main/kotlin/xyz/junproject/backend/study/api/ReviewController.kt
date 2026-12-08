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
import xyz.junproject.backend.progress.api.VisitorCookie
import xyz.junproject.backend.shared.api.Envelope
import xyz.junproject.backend.shared.infra.RequestLog
import xyz.junproject.backend.study.usecase.StudyService

/**
 * 오늘의 복습 API `/api/review/…`(S4 — 명세 "조각 4 의 계약"과 "고침 1") — `GET /today` · `POST /answers` · `POST /suggestions` ·
 * `POST /confirmations` · `POST /grades` · `POST /give-ups`. 응답의 꼴 · 코드는 TESTING-study-review.md.
 * 껍데기: 모든 처리가 404 `not_found` 다 — 동작은 S4 의 구현 워커가 쓴다(서비스 · 저장소의 포트는 구현이 정한다).
 */
@RestController
@RequestMapping("/api/review")
class ReviewController(
    @Suppress("unused") private val studyService: StudyService,
    private val requestLog: RequestLog,
) {
    @ModelAttribute
    fun noStore(response: HttpServletResponse) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store")
    }

    private fun notYet(incomingId: String?, action: String): ResponseEntity<Map<String, Any?>> {
        val requestId = requestLog.acceptOrIssue(incomingId)
        requestLog.log(requestId, "review $action not implemented", "warning")
        return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Envelope.fail("not_found"))
    }

    @GetMapping("/today")
    fun today(@CookieValue(VisitorCookie.NAME, required = false) visitorToken: String?,
              @RequestHeader("X-Request-Id", required = false) incomingId: String?): ResponseEntity<Map<String, Any?>> = notYet(incomingId, "today")

    @PostMapping("/answers")
    fun answer(request: HttpServletRequest, @CookieValue(VisitorCookie.NAME, required = false) visitorToken: String?,
               @RequestHeader("X-Request-Id", required = false) incomingId: String?): ResponseEntity<Map<String, Any?>> = notYet(incomingId, "answer")

    @PostMapping("/suggestions")
    fun suggest(request: HttpServletRequest, @CookieValue(VisitorCookie.NAME, required = false) visitorToken: String?,
                @RequestHeader("X-Request-Id", required = false) incomingId: String?): ResponseEntity<Map<String, Any?>> = notYet(incomingId, "suggestion")

    @PostMapping("/confirmations")
    fun confirm(request: HttpServletRequest, @CookieValue(VisitorCookie.NAME, required = false) visitorToken: String?,
                @RequestHeader("X-Request-Id", required = false) incomingId: String?): ResponseEntity<Map<String, Any?>> = notYet(incomingId, "confirmation")

    @PostMapping("/grades")
    fun grade(request: HttpServletRequest, @CookieValue(VisitorCookie.NAME, required = false) visitorToken: String?,
              @RequestHeader("X-Request-Id", required = false) incomingId: String?): ResponseEntity<Map<String, Any?>> = notYet(incomingId, "grade")

    @PostMapping("/give-ups")
    fun giveUp(request: HttpServletRequest, @CookieValue(VisitorCookie.NAME, required = false) visitorToken: String?,
               @RequestHeader("X-Request-Id", required = false) incomingId: String?): ResponseEntity<Map<String, Any?>> = notYet(incomingId, "give-up")
}
