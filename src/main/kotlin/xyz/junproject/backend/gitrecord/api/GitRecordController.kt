package xyz.junproject.backend.gitrecord.api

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
import tools.jackson.databind.JsonNode
import xyz.junproject.backend.account.api.AccountRequestBody
import xyz.junproject.backend.gitrecord.usecase.GitHubRepository
import xyz.junproject.backend.gitrecord.usecase.GitRecordLinkView
import xyz.junproject.backend.gitrecord.usecase.GitRecordOutcome
import xyz.junproject.backend.gitrecord.usecase.GitRecordRefusal
import xyz.junproject.backend.gitrecord.usecase.GitRecordService
import xyz.junproject.backend.progress.api.VisitorCookie
import xyz.junproject.backend.shared.api.Envelope
import xyz.junproject.backend.shared.infra.RequestLog
import java.util.UUID

/**
 * 깃 저장 `/api/account/git-record…` — front 의 라우트가 중계한다. 모든 응답에 `Cache-Control: no-store` · `Vary: Cookie`.
 * 켜짐 → Content-Type → 몸 → 세션 → 요청 수의 차례로 본다. 계정 · 설치 · 저장소 밖의 GitHub 의 글은 싣지 않는다
 */
@RestController
@RequestMapping("/api/account/git-record")
class GitRecordController(private val gitRecordService: GitRecordService, private val requestLog: RequestLog) {
    private fun answer(status: HttpStatus, body: Map<String, Any?>): ResponseEntity<Map<String, Any?>> =
        ResponseEntity.status(status).cacheControl(CacheControl.noStore()).header(HttpHeaders.VARY, HttpHeaders.COOKIE).body(body)

    private fun <T> answer(outcome: GitRecordOutcome<T>, success: HttpStatus = HttpStatus.OK, fields: (T) -> Map<String, Any?>): ResponseEntity<Map<String, Any?>> =
        when (outcome) {
            is GitRecordOutcome.Done -> answer(success, Envelope.ok(fields(outcome.value)))
            is GitRecordOutcome.Refused -> answer(statusOf(outcome.refusal), Envelope.fail(outcome.refusal.word))
        }

    /** 몸이 있는 요청의 공통 — [accepts] 가 몸의 꼴을 본다 */
    private fun posted(request: HttpServletRequest, incomingId: String?, accepts: (JsonNode) -> Boolean = { true },
                       work: (requestId: String, body: JsonNode) -> ResponseEntity<Map<String, Any?>>): ResponseEntity<Map<String, Any?>> {
        val requestId = requestLog.acceptOrIssue(incomingId)
        if (!gitRecordService.available) return answer(HttpStatus.NOT_FOUND, Envelope.fail(GitRecordRefusal.GIT_RECORD_UNAVAILABLE.word))
        if (!AccountRequestBody.isJson(request)) return answer(HttpStatus.UNSUPPORTED_MEDIA_TYPE, Envelope.fail("unsupported_media_type"))
        val body = AccountRequestBody.read(request)?.takeIf(accepts) ?: return answer(HttpStatus.BAD_REQUEST, Envelope.fail("invalid_request"))
        return work(requestId, body)
    }

    @GetMapping
    fun status(
        @CookieValue(VisitorCookie.NAME, required = false) visitorToken: String?,
        @RequestHeader("X-Request-Id", required = false) incomingId: String?,
    ): ResponseEntity<Map<String, Any?>> = answer(gitRecordService.status(requestLog.acceptOrIssue(incomingId), visitorToken)) { status ->
        mapOf("available" to status.available, "install_url" to status.installUrl, "link" to fieldsOf(status.link))
    }

    @PostMapping("/check")
    fun check(
        request: HttpServletRequest,
        @CookieValue(VisitorCookie.NAME, required = false) visitorToken: String?,
        @RequestHeader("X-Request-Id", required = false) incomingId: String?,
    ): ResponseEntity<Map<String, Any?>> = posted(request, incomingId) { requestId, _ ->
        answer(gitRecordService.check(requestId, visitorToken)) { mapOf("repository" to fieldsOf(it)) }
    }

    @PostMapping("/link")
    fun link(
        request: HttpServletRequest,
        @CookieValue(VisitorCookie.NAME, required = false) visitorToken: String?,
        @RequestHeader("X-Request-Id", required = false) incomingId: String?,
    ): ResponseEntity<Map<String, Any?>> = posted(request, incomingId, { repositoryIdOf(it) != null && it.path("public_confirmed").isBoolean }) { requestId, body ->
        answer(gitRecordService.link(requestId, visitorToken, repositoryIdOf(body)!!, body.path("public_confirmed").booleanValue())) { mapOf("link" to fieldsOf(it)) }
    }

    @PostMapping("/save")
    fun save(
        request: HttpServletRequest,
        @CookieValue(VisitorCookie.NAME, required = false) visitorToken: String?,
        @RequestHeader("X-Request-Id", required = false) incomingId: String?,
    ): ResponseEntity<Map<String, Any?>> = posted(request, incomingId, { linkIdOf(it) != null }) { requestId, body ->
        answer(gitRecordService.save(requestId, visitorToken, linkIdOf(body)!!), HttpStatus.ACCEPTED) { mapOf("link" to fieldsOf(it)) }
    }

    @PostMapping("/unlink")
    fun unlink(
        request: HttpServletRequest,
        @CookieValue(VisitorCookie.NAME, required = false) visitorToken: String?,
        @RequestHeader("X-Request-Id", required = false) incomingId: String?,
    ): ResponseEntity<Map<String, Any?>> = posted(request, incomingId, { AccountRequestBody.text(it, "confirm") == "unlink" && linkIdOf(it) != null }) { requestId, body ->
        answer(gitRecordService.unlink(requestId, visitorToken, linkIdOf(body)!!)) { mapOf("unlinked" to it) }
    }

    private fun repositoryIdOf(body: JsonNode): Long? =
        body.path("repository_id").takeIf { it.isIntegralNumber && it.canConvertToLong() }?.longValue()?.takeIf { it > 0 }

    /** [UUID.fromString] 은 자리가 모자란 글도 받으므로 되돌린 글까지 견준다 */
    private fun linkIdOf(body: JsonNode): UUID? = AccountRequestBody.text(body, "link_id")?.let { text ->
        try { UUID.fromString(text) } catch (_: IllegalArgumentException) { null }?.takeIf { it.toString().equals(text, ignoreCase = true) }
    }

    private fun fieldsOf(repository: GitHubRepository) =
        mapOf("id" to repository.id, "name" to repository.name, "private" to repository.private, "fork" to repository.fork)

    private fun fieldsOf(link: GitRecordLinkView?): Map<String, Any?>? = link?.let {
        mapOf("link_id" to it.linkId.toString(), "repository_name" to it.repositoryName, "private" to it.private, "state" to it.state, "reason" to it.reason, "saving" to it.saving,
            "last_success_at" to it.lastSuccessAt?.toString(), "last_attempt_at" to it.lastAttemptAt?.toString(),
            "next_manual_save_at" to it.nextManualSaveAt?.toString(), "settings_url" to it.settingsUrl,
            "overdue" to it.overdue, "next_auto_save_at" to it.nextAutoSaveAt?.toString())
    }

    private fun statusOf(refusal: GitRecordRefusal): HttpStatus = when (refusal) {
        GitRecordRefusal.GIT_RECORD_UNAVAILABLE -> HttpStatus.NOT_FOUND
        GitRecordRefusal.LOGIN_REQUIRED -> HttpStatus.UNAUTHORIZED
        GitRecordRefusal.STORAGE_UNAVAILABLE, GitRecordRefusal.GITHUB_UNAVAILABLE, GitRecordRefusal.GIT_RECORD_MISCONFIGURED, GitRecordRefusal.BUSY ->
            HttpStatus.SERVICE_UNAVAILABLE
        GitRecordRefusal.TOO_MANY_REQUESTS, GitRecordRefusal.TOO_SOON -> HttpStatus.TOO_MANY_REQUESTS
        else -> HttpStatus.CONFLICT
    }
}
