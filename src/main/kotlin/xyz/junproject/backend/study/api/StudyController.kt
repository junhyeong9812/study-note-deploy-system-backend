package xyz.junproject.backend.study.api

import jakarta.servlet.http.HttpServletRequest
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.CookieValue
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import xyz.junproject.backend.progress.api.VisitorCookie
import xyz.junproject.backend.shared.infra.RequestLog
import xyz.junproject.backend.study.usecase.StudyService

/**
 * 단계 학습 API `/api/study/…`(S3a) — `GET /topic` · `POST /predictions` · `POST /contrasts`.
 * 껍데기: 길만 두고 늘 던진다 — S3a 의 구현 워커가 채운다. 응답의 꼴 · 코드는 TESTING-study-predict.md.
 */
@RestController
@RequestMapping("/api/study")
class StudyController(
    private val studyService: StudyService,
    private val requestLog: RequestLog,
) {
    @GetMapping("/topic")
    fun topic(
        @RequestParam(required = false) topic: String?,
        @CookieValue(VisitorCookie.NAME, required = false) visitorToken: String?,
        @RequestHeader("X-Request-Id", required = false) incomingId: String?,
    ): ResponseEntity<Map<String, Any?>> = TODO("S3a: 단계 학습의 주제 상태")

    @PostMapping("/predictions")
    fun predict(
        request: HttpServletRequest,
        @CookieValue(VisitorCookie.NAME, required = false) visitorToken: String?,
        @RequestHeader("X-Request-Id", required = false) incomingId: String?,
    ): ResponseEntity<Map<String, Any?>> = TODO("S3a: 예측을 낸다")

    @PostMapping("/contrasts")
    fun contrast(
        request: HttpServletRequest,
        @CookieValue(VisitorCookie.NAME, required = false) visitorToken: String?,
        @RequestHeader("X-Request-Id", required = false) incomingId: String?,
    ): ResponseEntity<Map<String, Any?>> = TODO("S3a: 대조를 낸다")
}
