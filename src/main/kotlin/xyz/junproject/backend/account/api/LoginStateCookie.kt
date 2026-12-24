package xyz.junproject.backend.account.api

import org.springframework.http.ResponseCookie
import xyz.junproject.backend.account.domain.LoginStateMark
import java.time.Duration

/**
 * 로그인 흐름의 쿠키 — HttpOnly · Secure · SameSite=Lax(GitHub 에서 돌아오는 최상위 GET 에 실려야 한다) · Path=/ · Domain 없음.
 * `__Host-` 이름은 브라우저가 이 꼴일 때만 받는다 — 형제 하위 도메인이 같은 이름의 쿠키를 심지 못한다
 */
object LoginStateCookie {
    const val NAME = "__Host-study_login"

    private fun cookie(value: String, maxAge: Duration): ResponseCookie =
        ResponseCookie.from(NAME, value).httpOnly(true).secure(true).sameSite("Lax").path("/").maxAge(maxAge).build()

    fun issue(value: String): ResponseCookie = cookie(value, LoginStateMark.LIFETIME)

    fun expire(): ResponseCookie = cookie("", Duration.ZERO)
}
