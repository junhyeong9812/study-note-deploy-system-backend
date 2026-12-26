package xyz.junproject.backend.account.api

import jakarta.servlet.http.HttpServletRequest
import org.springframework.http.CacheControl
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseCookie
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.CookieValue
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import xyz.junproject.backend.account.usecase.AccountLoginService
import xyz.junproject.backend.account.usecase.AccountView
import xyz.junproject.backend.account.usecase.ConfirmedLogin
import xyz.junproject.backend.account.usecase.LoginCallback
import xyz.junproject.backend.account.usecase.WithdrawResult
import xyz.junproject.backend.chat.domain.VisitorAddress
import xyz.junproject.backend.progress.api.VisitorCookie
import xyz.junproject.backend.shared.api.Envelope
import xyz.junproject.backend.shared.infra.RequestLog

/**
 * GitHub 로그인 `/api/account/…` — front 의 라우트가 부른다(브라우저를 GitHub 으로 보내고 받는 일은 front 가 한다).
 * 모든 응답에 `Cache-Control: no-store` · `Vary: Cookie`. 계정 id · GitHub id · 세션의 시각은 응답에 싣지 않는다
 */
@RestController
@RequestMapping("/api/account")
class AccountController(private val accountLoginService: AccountLoginService, private val requestLog: RequestLog) {
    private fun answer(status: HttpStatus, body: Map<String, Any?>, cookies: List<ResponseCookie> = emptyList(), referrerPolicy: String? = null):
        ResponseEntity<Map<String, Any?>> {
        val builder = ResponseEntity.status(status).cacheControl(CacheControl.noStore()).header(HttpHeaders.VARY, HttpHeaders.COOKIE)
        cookies.forEach { cookie -> builder.header(HttpHeaders.SET_COOKIE, cookie.toString()) }
        referrerPolicy?.let { builder.header("Referrer-Policy", it) }
        return builder.body(body)
    }

    /** 로그인을 시작한다 — 브라우저를 보낼 GitHub 의 주소와 로그인 쿠키. 기능이 꺼져 있으면 404 */
    @GetMapping("/login/start")
    fun start(
        @RequestParam("return_to", required = false) returnTo: String?,
        @RequestHeader("X-Request-Id", required = false) incomingId: String?,
    ): ResponseEntity<Map<String, Any?>> {
        val requestId = requestLog.acceptOrIssue(incomingId)
        val started = accountLoginService.start(requestId, returnTo) ?: return answer(HttpStatus.NOT_FOUND, Envelope.fail("login_unavailable"))
        return answer(HttpStatus.OK, Envelope.ok(mapOf("authorize_url" to started.authorizeUrl)), listOf(LoginStateCookie.issue(started.cookieValue)))
    }

    /**
     * GitHub 에서 돌아온 뒤 — 결과가 무엇이든 200 과 낱말 하나이고 로그인 쿠키를 없앤다. `study_visitor` 는 로그인에 성공했을 때만 세션 토큰으로 바꾼다
     * (실패하면 브라우저의 익명 기록이 그대로 이어진다)
     */
    @GetMapping("/login/callback")
    fun callback(
        request: HttpServletRequest,
        @RequestParam(required = false) code: String?,
        @RequestParam(required = false) state: String?,
        @RequestParam(required = false) error: String?,
        @CookieValue(VisitorCookie.NAME, required = false) visitorToken: String?,
        @RequestHeader("X-Request-Id", required = false) incomingId: String?,
    ): ResponseEntity<Map<String, Any?>> {
        val requestId = requestLog.acceptOrIssue(incomingId)
        val outcome = accountLoginService.callback(requestId, LoginCallback(
            loginCookies = request.cookies?.filter { it.name == LoginStateCookie.NAME }?.map { it.value } ?: emptyList(),
            visitorToken = visitorToken,
            visitorAddress = VisitorAddress.fromHeaderValues(request.getHeaders(VisitorAddress.HEADER).toList()),
            code = code, state = state, error = error,
        ))
        return answer(HttpStatus.OK, Envelope.ok(mapOf("result" to outcome.result.word, "return_to" to outcome.returnTo)),
            listOfNotNull(outcome.sessionToken?.let(VisitorCookie::issue), LoginStateCookie.expire()), referrerPolicy = "no-referrer")
    }

    @GetMapping("/me")
    fun me(
        @CookieValue(VisitorCookie.NAME, required = false) visitorToken: String?,
        @RequestHeader("X-Request-Id", required = false) incomingId: String?,
    ): ResponseEntity<Map<String, Any?>> =
        when (val view = accountLoginService.me(requestLog.acceptOrIssue(incomingId), visitorToken)) {
            is AccountView.Known -> answer(HttpStatus.OK, Envelope.ok(mapOf("available" to view.available, "logged_in" to view.loggedIn, "login" to view.login,
                "applications_open" to view.applicationsOpen)))
            AccountView.StorageUnavailable -> answer(HttpStatus.SERVICE_UNAVAILABLE, Envelope.fail("storage_unavailable"))
        }

    /** 로그아웃 — JSON 만 받는다(다른 사이트의 단순 폼 POST 가 닿지 않게). 지운 세션이 없으면 쿠키를 건드리지 않는다(익명 기록의 쿠키를 지우지 않게) */
    @PostMapping("/logout")
    fun logout(
        request: HttpServletRequest,
        @CookieValue(VisitorCookie.NAME, required = false) visitorToken: String?,
        @RequestHeader("X-Request-Id", required = false) incomingId: String?,
    ): ResponseEntity<Map<String, Any?>> {
        val requestId = requestLog.acceptOrIssue(incomingId)
        if (!AccountRequestBody.isJson(request)) return unsupportedMediaType(requestId, "logout")
        val loggedOut = accountLoginService.logout(requestId, visitorToken)
            ?: return answer(HttpStatus.SERVICE_UNAVAILABLE, Envelope.fail("storage_unavailable"))
        return answer(HttpStatus.OK, Envelope.ok(mapOf("logged_out" to loggedOut)), if (loggedOut) listOf(VisitorCookie.expire()) else emptyList())
    }

    private fun unsupportedMediaType(requestId: String, action: String): ResponseEntity<Map<String, Any?>> {
        requestLog.log(requestId, "account $action rejected(unsupported_media_type)", "warning")
        return answer(HttpStatus.UNSUPPORTED_MEDIA_TYPE, Envelope.fail("unsupported_media_type"))
    }

    /** 탈퇴 — 되돌릴 수 없어 몸 `{"confirm":"withdraw"}` 를 함께 요구한다. 몸의 `login`(확인 화면이 보인 이름 · 없어도 된다)이 세션의 계정과 다르면 409. 지웠을 때만 쿠키를 거둔다 */
    @PostMapping("/withdraw")
    fun withdraw(
        request: HttpServletRequest,
        @CookieValue(VisitorCookie.NAME, required = false) visitorToken: String?,
        @RequestHeader("X-Request-Id", required = false) incomingId: String?,
    ): ResponseEntity<Map<String, Any?>> {
        val requestId = requestLog.acceptOrIssue(incomingId)
        if (!AccountRequestBody.isJson(request)) return unsupportedMediaType(requestId, "withdraw")
        val body = AccountRequestBody.read(request)
        val shownLogin = body?.get("login")
        if (AccountRequestBody.text(body, "confirm") != "withdraw" || (shownLogin != null && !shownLogin.isString && !shownLogin.isNull)) {
            requestLog.log(requestId, "account withdraw rejected(invalid_request)", "warning")
            return answer(HttpStatus.BAD_REQUEST, Envelope.fail("invalid_request"))
        }
        val confirmed = shownLogin?.let { ConfirmedLogin(AccountRequestBody.text(body, "login")) }
        return when (accountLoginService.withdraw(requestId, visitorToken, confirmed)) {
            WithdrawResult.WITHDRAWN -> answer(HttpStatus.OK, Envelope.ok(mapOf("withdrawn" to true)), listOf(VisitorCookie.expire()))
            WithdrawResult.LOGIN_REQUIRED -> answer(HttpStatus.UNAUTHORIZED, Envelope.fail("login_required"))
            WithdrawResult.ACCOUNT_CHANGED -> answer(HttpStatus.CONFLICT, Envelope.fail("account_changed"))
            WithdrawResult.STORAGE_UNAVAILABLE -> answer(HttpStatus.SERVICE_UNAVAILABLE, Envelope.fail("storage_unavailable"))
        }
    }
}
