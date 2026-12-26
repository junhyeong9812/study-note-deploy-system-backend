package xyz.junproject.backend.account.usecase

import org.springframework.dao.DataAccessException
import xyz.junproject.backend.account.domain.LoginState
import xyz.junproject.backend.account.domain.LoginStateMark
import xyz.junproject.backend.account.domain.LoginStateReason
import xyz.junproject.backend.account.domain.LoginStateVerdict
import xyz.junproject.backend.account.domain.ReturnPath
import xyz.junproject.backend.progress.domain.AccountStatus
import xyz.junproject.backend.progress.domain.ReviewSchedule
import xyz.junproject.backend.progress.domain.VisitorToken
import xyz.junproject.backend.progress.domain.VisitorTokenKind
import xyz.junproject.backend.progress.usecase.AccountApplication
import xyz.junproject.backend.progress.usecase.AccountLogin
import xyz.junproject.backend.progress.usecase.AccountMergeResult
import xyz.junproject.backend.progress.usecase.AccountSessions
import xyz.junproject.backend.progress.usecase.ProgressRecords
import xyz.junproject.backend.progress.usecase.StudyProgressService
import xyz.junproject.backend.progress.usecase.VisitorLookup
import xyz.junproject.backend.shared.infra.RequestLog
import java.net.URLEncoder
import java.time.Clock
import java.time.Duration

/**
 * 켜진 로그인의 설정 — 다섯 값이 모두 있고 꼴이 맞을 때만 만든다(client secret 은 GitHub 을 부르는 쪽만 쥔다). [pendingLimit] = 가입 신청의 대기 상한
 * (0 이면 신청을 받지 않는다). 비밀값이 있어 data class 로 두지 않는다
 */
class LoginSettings(val clientId: String, val redirectUri: String, val loginSecret: String, val allowedGithubIds: Set<Long>, val pendingLimit: Int = 0) {
    val sessions = AccountSessions(allowedGithubIds)
}

/** 콜백의 결과 — 응답 · front 의 결과 쪽이 이 낱말로 가른다 */
enum class LoginResult(val word: String) {
    OK("ok"), DENIED("denied"), STATE_MISMATCH("state_mismatch"), STATE_EXPIRED("state_expired"), STATE_REUSED("state_reused"),
    INVALID_REQUEST("invalid_request"), CODE_REJECTED("code_rejected"), GITHUB_UNAVAILABLE("github_unavailable"), NOT_ALLOWED("not_allowed"),
    STORAGE_UNAVAILABLE("storage_unavailable"), BUSY("busy"), LOGIN_UNAVAILABLE("login_unavailable"),
    /** 가입 신청이 대기 중 · 신청을 받지 않음(대기 줄이 참) — 둘 다 로그인하지 않은 것이다 */
    PENDING("pending"), CLOSED("closed"),
}

/** 시작의 결과 — 브라우저를 보낼 GitHub 의 주소와 로그인 쿠키의 값 */
class LoginStart(val authorizeUrl: String, val cookieValue: String)

/** 브라우저가 콜백에 실어 온 것 — [loginCookies] 는 로그인 쿠키의 값들 · [visitorToken] 은 `study_visitor` 의 값 */
class LoginCallback(
    val loginCookies: List<String>, val visitorToken: String?, val visitorAddress: String?,
    val code: String?, val state: String?, val error: String?,
)

/** [returnTo] · [sessionToken](쿠키로 내보낼 원문)은 [LoginResult.OK] 일 때만 있다 */
class LoginCallbackOutcome(val result: LoginResult, val returnTo: String? = null, val sessionToken: String? = null)

sealed interface AccountView {
    /** [applicationsOpen] = 가입 신청을 받는다(설정만 본다 — 대기 줄이 찼는지는 보지 않는다) */
    data class Known(val available: Boolean, val loggedIn: Boolean, val login: String?, val applicationsOpen: Boolean) : AccountView
    data object StorageUnavailable : AccountView
}

/** 탈퇴의 결과 — [LOGIN_REQUIRED] = 듣는 세션이 없다 · [ACCOUNT_CHANGED] = 확인 화면이 보인 계정과 지금 세션의 계정이 다르다 */
enum class WithdrawResult { WITHDRAWN, LOGIN_REQUIRED, ACCOUNT_CHANGED, STORAGE_UNAVAILABLE }

/** 탈퇴의 확인 화면이 보인 GitHub 이름 — 이름이 없는 계정이면 [login] 이 null */
class ConfirmedLogin(val login: String?)

/**
 * GitHub 로그인의 흐름 — [settings] 가 null 이면 기능이 꺼진 것이다(세션 표에도 GitHub 에도 닿지 않는다).
 * 로그에는 결과의 낱말 · GitHub 숫자 id · 수 · 걸린 시간만 남긴다 — code · state · verifier · 토큰은 싣지 않는다.
 */
class AccountLoginService(
    private val settings: LoginSettings?,
    private val github: GitHubIdentityPort,
    private val loginStates: LoginStatePort,
    private val records: ProgressRecords,
    private val progress: StudyProgressService,
    private val clock: Clock,
    private val requestLog: RequestLog,
    private val nanoTime: () -> Long = System::nanoTime,
) {
    companion object {
        /** 콜백을 받은 때부터 이만큼 지났으면 합치기를 시작하지 않는다 — front 가 기다리는 30초 안에 답이 가게 */
        val CALLBACK_BUDGET: Duration = Duration.ofSeconds(12)
        const val MAX_QUERY_CHARS = 256
        private const val AUTHORIZE_URL = "https://github.com/login/oauth/authorize"
        /**
         * 우리 설정(콜백 주소 · 앱)이 잘못됐다는 GitHub 의 오류 낱말 — 이것만 그대로 적고 ERROR 로 알린다.
         * 그 밖은 other 와 WARN(질의는 누구나 지어 보낼 수 있다 — 글자가 로그로 새지도, 알림을 울리지도 않게)
         */
        private val CONFIGURATION_ERRORS = setOf("redirect_uri_mismatch", "application_suspended")
    }

    /** 로그인을 시작한다 — 기능이 꺼져 있으면 null */
    fun start(requestId: String, returnTo: String?): LoginStart? {
        if (settings == null) {
            requestLog.log(requestId, "account login start rejected(login_unavailable)", "warning")
            return null
        }
        // state · verifier 도 익명 토큰과 같은 난수 43글자(SecureRandom 32바이트의 base64url)
        val login = LoginState(clock.instant().toEpochMilli(), VisitorToken.issue(), VisitorToken.issue(), ReturnPath.of(returnTo))
        val query = listOf(
            "client_id" to settings.clientId, "redirect_uri" to settings.redirectUri, "state" to login.state,
            "code_challenge" to LoginStateMark.challengeOf(login.verifier), "code_challenge_method" to "S256", "allow_signup" to "false",
        ).joinToString("&") { (name, value) -> "$name=${URLEncoder.encode(value, Charsets.UTF_8)}" }
        requestLog.log(requestId, "account login started")
        return LoginStart("$AUTHORIZE_URL?$query", LoginStateMark.value(settings.loginSecret, login))
    }

    /**
     * 콜백. 차례: 질의의 꼴 → 쿠키의 서명 · 수명 · state → 속도 제한 → state 소비 → GitHub 의 거절 → code 를 숫자 id 로 → 허용(목록에 없으면 계정 줄의 상태 — 줄이 없으면 가입 신청) →
     * 익명 기록의 차지 → 합치기(계정 줄을 잠근 뒤 허용을 다시 본다). 허용 앞까지는 DB 에 닿지 않는다
     */
    fun callback(requestId: String, request: LoginCallback): LoginCallbackOutcome {
        val startedAt = nanoTime()
        fun tookMs() = (nanoTime() - startedAt) / 1_000_000
        fun ended(result: LoginResult, message: String, level: String = "info"): LoginCallbackOutcome {
            requestLog.log(requestId, "account login $message", level)
            return LoginCallbackOutcome(result)
        }
        fun rejected(result: LoginResult, detail: String = "", level: String = "warning") = ended(result, "rejected(${result.word})$detail", level)

        if (settings == null) return rejected(LoginResult.LOGIN_UNAVAILABLE)
        val queryValues = listOf(request.code, request.state, request.error)
        if (queryValues.any { it != null && it.length > MAX_QUERY_CHARS } || (request.code == null && request.error == null)) {
            return rejected(LoginResult.INVALID_REQUEST)
        }
        val login = when (val verdict = LoginStateMark.verify(request.loginCookies, settings.loginSecret, request.state, clock.instant())) {
            is LoginStateVerdict.Valid -> verdict.login
            is LoginStateVerdict.Rejected ->
                return if (verdict.reason == LoginStateReason.EXPIRED) rejected(LoginResult.STATE_EXPIRED, level = "info")
                else rejected(LoginResult.STATE_MISMATCH, " reason=${verdict.reason.word}")
        }
        when (loginStates.admit(request.visitorAddress)) {
            LoginGate.PASSED -> Unit
            LoginGate.REFUSED -> return rejected(LoginResult.BUSY, " reason=rate")
            LoginGate.UNAVAILABLE -> return rejected(LoginResult.BUSY, " reason=redis_unavailable")
        }
        when (loginStates.consumeState(login.state)) {
            LoginGate.PASSED -> Unit
            LoginGate.REFUSED -> return rejected(LoginResult.STATE_REUSED)
            LoginGate.UNAVAILABLE -> return rejected(LoginResult.BUSY, " reason=redis_unavailable")
        }
        if (request.error == "access_denied") return rejected(LoginResult.DENIED, level = "info")
        if (request.error != null || request.code == null) {
            val configurationError = request.error?.takeIf { it in CONFIGURATION_ERRORS }
            return rejected(LoginResult.GITHUB_UNAVAILABLE, " error=${configurationError ?: "other"}", if (configurationError == null) "warning" else "error")
        }
        val identity = when (val answer = github.identify(request.code, login.verifier)) {
            is GitHubIdentity.Identified -> answer
            GitHubIdentity.CodeRejected -> return rejected(LoginResult.CODE_REJECTED, level = "info")
            is GitHubIdentity.Unavailable -> return rejected(LoginResult.GITHUB_UNAVAILABLE,
                " stage=${answer.stage} cause=${answer.cause} took_ms=${tookMs()}", if (answer.misconfigured) "error" else "warning")
        }
        if (!settings.sessions.permits(identity.id, status = null)) {
            val application = try {
                records.applyForAccount(identity.id, identity.login, clock.instant(), settings.pendingLimit, settings.sessions)
            } catch (error: Exception) {
                return ended(LoginResult.STORAGE_UNAVAILABLE, "failed(storage_unavailable): ${error.javaClass.simpleName} took_ms=${tookMs()}", "error")
            }
            val refusal = when (application) {
                is AccountApplication.Received -> {
                    // 관측 서버가 이 글자로 주인에게 알린다 — 이름과 번호를 싣지 않는다
                    requestLog.log(requestId, "account application received pending=${application.pendingCount}")
                    LoginResult.PENDING
                }
                is AccountApplication.Known -> when {
                    settings.sessions.permits(identity.id, application.status) -> null
                    application.status == AccountStatus.PENDING -> LoginResult.PENDING
                    else -> LoginResult.NOT_ALLOWED
                }
                AccountApplication.Removed -> LoginResult.NOT_ALLOWED
                AccountApplication.NotReceived -> if (settings.pendingLimit > 0) LoginResult.CLOSED else LoginResult.NOT_ALLOWED
            }
            if (refusal == LoginResult.PENDING) return ended(refusal, "pending github_id=${identity.id}")
            if (refusal != null) return rejected(refusal, " github_id=${identity.id}", "info")
        }

        val presentedKind = request.visitorToken?.let(VisitorToken::kindOf)
        val presentedHash = request.visitorToken?.let(VisitorToken::hash)
        val anonymousHash = presentedHash.takeIf { presentedKind == VisitorTokenKind.ANONYMOUS }
        if (anonymousHash != null) {
            when (loginStates.claimSource(anonymousHash, identity.id)) {
                LoginGate.PASSED -> Unit
                LoginGate.REFUSED -> return rejected(LoginResult.BUSY, " reason=source_claimed github_id=${identity.id}")
                LoginGate.UNAVAILABLE -> return rejected(LoginResult.BUSY, " reason=redis_unavailable")
            }
        }
        if (nanoTime() - startedAt > CALLBACK_BUDGET.toNanos()) {
            releaseSource(requestId, anonymousHash, identity.id)
            return rejected(LoginResult.GITHUB_UNAVAILABLE, " stage=budget cause=timeout took_ms=${tookMs()}")
        }
        val sessionToken = VisitorToken.issueSession()
        val now = clock.instant()
        val merged = try {
            records.mergeIntoAccount(AccountLogin(
                githubId = identity.id, githubLogin = identity.login, anonymousTokenHash = anonymousHash,
                previousSessionHash = presentedHash.takeIf { presentedKind == VisitorTokenKind.SESSION },
                sessionHash = VisitorToken.hash(sessionToken), sessionExpiresAt = now.plus(StudyProgressService.SESSION_LIFETIME),
                now = now, today = ReviewSchedule.dateOf(now),
            ), settings.sessions)
        } catch (error: Exception) {
            releaseSource(requestId, anonymousHash, identity.id)
            // 예외의 글은 싣지 않는다(SQL 오류의 글에 값이 섞일 수 있다)
            return ended(LoginResult.STORAGE_UNAVAILABLE, "failed(storage_unavailable): ${error.javaClass.simpleName} took_ms=${tookMs()}", "error")
        }
        if (merged == null) {
            releaseSource(requestId, anonymousHash, identity.id)
            return rejected(LoginResult.NOT_ALLOWED, " github_id=${identity.id} reason=changed_during_login", "info")
        }
        requestLog.log(requestId, "account login merged github_id=${identity.id} ${describe(merged)} took_ms=${tookMs()}")
        return LoginCallbackOutcome(LoginResult.OK, login.returnTo, sessionToken)
    }

    private fun describe(merged: AccountMergeResult): String {
        val moved = merged.moved.entries.joinToString(",", "{", "}") { (table, count) -> "$table=$count" }
        val dropped = merged.dropped.entries.joinToString(",", "{", "}") { (unit, count) -> "$unit=browser:${count.source}/account:${count.target}" }
        return "adopted=${merged.adopted} moved=$moved dropped_units=$dropped"
    }

    private fun releaseSource(requestId: String, anonymousHash: String?, githubId: Long) {
        if (anonymousHash != null && !loginStates.releaseSource(anonymousHash, githubId)) {
            requestLog.log(requestId, "account login source claim not released github_id=$githubId — expires by itself", "warning")
        }
    }

    /** 내 정보 — 세션 꼴의 토큰이 아니면 DB 에 닿지 않는다 */
    fun me(requestId: String, visitorToken: String?): AccountView {
        val loggedOut = AccountView.Known(available = settings != null, loggedIn = false, login = null, applicationsOpen = settings != null && settings.pendingLimit > 0)
        if (settings == null || !isSession(visitorToken)) return loggedOut
        return when (val lookup = progress.identify(requestId, visitorToken)) {
            is VisitorLookup.Found -> loggedOut.copy(loggedIn = true, login = lookup.account?.githubLogin)
            VisitorLookup.Unknown -> loggedOut
            VisitorLookup.Unavailable -> AccountView.StorageUnavailable
        }
    }

    /** 로그아웃 — 세션을 지웠으면 참, 지울 세션이 없으면 거짓(익명 토큰 · 이미 지워짐 · 기능 꺼짐), DB 오류면 null */
    fun logout(requestId: String, visitorToken: String?): Boolean? {
        if (settings == null || visitorToken == null || !isSession(visitorToken)) return false
        return try {
            records.deleteSession(VisitorToken.hash(visitorToken)).also { requestLog.log(requestId, "account logout logged_out=$it") }
        } catch (error: DataAccessException) {
            requestLog.log(requestId, "account logout failed: ${error.javaClass.simpleName}", "error")
            null
        }
    }

    /**
     * 탈퇴 — 그 계정의 기록 · 모든 세션 · 계정 줄을 지운다. 허용 목록의 계정도 스스로는 지울 수 있다(다시 로그인하면 새 줄이 생긴다).
     * [confirmed] 가 있으면 세션의 계정과 견준다 — 확인하는 사이 다른 탭에서 계정을 바꾸면 보이던 것과 다른 계정이 지워진다. 세션 토큰의 계정은 바뀌지 않으므로 잠그기 전에 봐도 된다
     */
    fun withdraw(requestId: String, visitorToken: String?, confirmed: ConfirmedLogin? = null): WithdrawResult {
        if (settings == null || visitorToken == null || !isSession(visitorToken)) return WithdrawResult.LOGIN_REQUIRED
        val account = when (val lookup = progress.identify(requestId, visitorToken)) {
            is VisitorLookup.Found -> lookup.account
            VisitorLookup.Unknown -> null
            VisitorLookup.Unavailable -> return WithdrawResult.STORAGE_UNAVAILABLE
        } ?: return WithdrawResult.LOGIN_REQUIRED
        if (confirmed != null && confirmed.login != account.githubLogin) {
            requestLog.log(requestId, "account withdraw rejected(account_changed) account_id=${account.accountId}", "warning")
            return WithdrawResult.ACCOUNT_CHANGED
        }
        return try {
            if (!records.withdrawAccount(account.accountId, VisitorToken.hash(visitorToken))) return WithdrawResult.LOGIN_REQUIRED
            requestLog.log(requestId, "account deleted account_id=${account.accountId} by=self")
            WithdrawResult.WITHDRAWN
        } catch (error: DataAccessException) {
            requestLog.log(requestId, "account withdraw failed: ${error.javaClass.simpleName}", "error")
            WithdrawResult.STORAGE_UNAVAILABLE
        }
    }

    private fun isSession(token: String?): Boolean = token != null && VisitorToken.kindOf(token) == VisitorTokenKind.SESSION
}
