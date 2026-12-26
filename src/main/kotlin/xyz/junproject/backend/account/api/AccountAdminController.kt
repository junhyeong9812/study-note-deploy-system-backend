package xyz.junproject.backend.account.api

import jakarta.servlet.http.HttpServletRequest
import org.springframework.http.CacheControl
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import xyz.junproject.backend.account.usecase.AccountAdminService
import xyz.junproject.backend.progress.domain.AccountStatus
import xyz.junproject.backend.progress.usecase.AccountEdit
import xyz.junproject.backend.progress.usecase.AccountRefusal
import xyz.junproject.backend.progress.usecase.AccountRow
import xyz.junproject.backend.shared.api.Envelope
import xyz.junproject.backend.shared.infra.RequestLog

/**
 * 어드민이 부르는 `/internal/accounts` — 머리글 `X-Account-Admin-Secret` 이 맞아야 한다. 비밀값을 가장 먼저 본다: 틀리면 몸도 DB 도 읽지 않는다.
 * 이름이 든 응답이라 담아 두지 못하게 한다(`no-store`)
 */
@RestController
@RequestMapping("/internal/accounts")
class AccountAdminController(private val accounts: AccountAdminService, private val requestLog: RequestLog) {
    private companion object {
        const val SECRET_HEADER = "X-Account-Admin-Secret"
    }

    private fun answer(status: HttpStatus, body: Map<String, Any?>): ResponseEntity<Map<String, Any?>> =
        ResponseEntity.status(status).cacheControl(CacheControl.noStore()).body(body)

    /** 비밀값이 맞을 때만 [work] 를 돈다 */
    private fun authorized(presentedSecret: String?, incomingId: String?, work: (String) -> ResponseEntity<Map<String, Any?>>): ResponseEntity<Map<String, Any?>> {
        val requestId = requestLog.acceptOrIssue(incomingId)
        if (!accounts.authorizes(presentedSecret)) {
            requestLog.log(requestId, "account admin rejected(unauthorized)", "warning")
            return answer(HttpStatus.UNAUTHORIZED, Envelope.fail("unauthorized"))
        }
        return work(requestId)
    }

    private fun invalidRequest() = answer(HttpStatus.BAD_REQUEST, Envelope.fail("invalid_request"))

    private fun answerOf(edit: AccountEdit?, done: (AccountRow) -> Map<String, Any?>): ResponseEntity<Map<String, Any?>> = when (edit) {
        null -> answer(HttpStatus.SERVICE_UNAVAILABLE, Envelope.fail("storage_unavailable"))
        is AccountEdit.Done -> answer(HttpStatus.OK, Envelope.ok(done(edit.account)))
        is AccountEdit.Refused -> answer(
            when (edit.reason) {
                AccountRefusal.NOT_FOUND -> HttpStatus.NOT_FOUND
                AccountRefusal.ALLOWED_BY_CONFIGURATION, AccountRefusal.STATUS_CHANGED -> HttpStatus.CONFLICT
                AccountRefusal.TRANSITION_NOT_ALLOWED -> HttpStatus.UNPROCESSABLE_CONTENT
            }, Envelope.fail(edit.reason.word))
    }

    private fun viewOf(account: AccountRow): Map<String, Any?> = mapOf(
        "id" to account.id, "github_id" to account.githubId, "github_login" to account.githubLogin, "status" to account.status.word,
        "applied_at" to account.appliedAt.toString(), "status_changed_at" to account.statusChangedAt?.toString(),
        "last_login_at" to account.lastLoginAt.toString(), "allowed_by_configuration" to accounts.allowedByConfiguration(account),
    )

    @GetMapping
    fun list(
        @RequestHeader(SECRET_HEADER, required = false) presentedSecret: String?,
        @RequestHeader("X-Request-Id", required = false) incomingId: String?,
    ): ResponseEntity<Map<String, Any?>> = authorized(presentedSecret, incomingId) { requestId ->
        val listing = accounts.list(requestId) ?: return@authorized answer(HttpStatus.SERVICE_UNAVAILABLE, Envelope.fail("storage_unavailable"))
        answer(HttpStatus.OK, Envelope.ok(mapOf("accounts" to listing.accounts.map(::viewOf), "pending_count" to listing.pendingCount,
            "pending_limit" to accounts.pendingLimit, "login_available" to accounts.loginAvailable, "truncated" to listing.truncated)))
    }

    /** 몸 `{"from","to"}` — 어드민이 본 상태와 바꿀 상태. JSON 이 아닌 몸도 400 이다 */
    @PostMapping("/{id}/status")
    fun changeStatus(
        request: HttpServletRequest,
        @PathVariable id: String,
        @RequestHeader(SECRET_HEADER, required = false) presentedSecret: String?,
        @RequestHeader("X-Request-Id", required = false) incomingId: String?,
    ): ResponseEntity<Map<String, Any?>> = authorized(presentedSecret, incomingId) { requestId ->
        val body = if (AccountRequestBody.isJson(request)) AccountRequestBody.read(request) else null
        val accountId = accountIdOf(id)
        val from = AccountStatus.of(AccountRequestBody.text(body, "from"))
        val to = AccountStatus.of(AccountRequestBody.text(body, "to"))
        if (accountId == null || from == null || to == null) return@authorized invalidRequest()
        answerOf(accounts.changeStatus(requestId, accountId, from, to)) { account -> mapOf("account" to viewOf(account)) }
    }

    @DeleteMapping("/{id}")
    fun delete(
        @PathVariable id: String,
        @RequestParam("from", required = false) seenStatus: String?,
        @RequestHeader(SECRET_HEADER, required = false) presentedSecret: String?,
        @RequestHeader("X-Request-Id", required = false) incomingId: String?,
    ): ResponseEntity<Map<String, Any?>> = authorized(presentedSecret, incomingId) { requestId ->
        val accountId = accountIdOf(id)
        val from = AccountStatus.of(seenStatus)
        if (accountId == null || from == null) return@authorized invalidRequest()
        answerOf(accounts.delete(requestId, accountId, from)) { mapOf("deleted" to true) }
    }

    /** 숫자 id — 글자로 받아 여기서 본다(스프링의 변환에 맡기면 비밀값보다 먼저 거절되고 422 다) */
    private fun accountIdOf(raw: String): Long? = raw.takeIf { text -> text.isNotEmpty() && text.all { it in '0'..'9' } }?.toLongOrNull()?.takeIf { it > 0 }
}
