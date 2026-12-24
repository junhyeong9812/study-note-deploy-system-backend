package xyz.junproject.backend.progress.domain

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/** 토큰의 꼴 — 익명 방문자의 토큰 · 로그인한 세션의 토큰 · 꼴이 틀림 */
enum class VisitorTokenKind { ANONYMOUS, SESSION, MALFORMED }

/**
 * 방문자 토큰 — 브라우저를 알아보는 값(명세 2.1). 쿠키 `study_visitor` 에 익명 토큰(43글자) 또는 세션 토큰(`s1_` + 43글자 — 로그인)이 든다.
 * 두 꼴은 길이가 달라 겹치지 않는다: 익명 꼴은 방문자 표로만, 세션 꼴은 세션 표로만 찾는다.
 * 원문은 브라우저의 쿠키에만 있고 서버에는 [hash] 만 둔다.
 */
object VisitorToken {
    private const val RANDOM_BYTES = 32
    private const val SESSION_PREFIX = "s1_"
    private val anonymous = Regex("^[A-Za-z0-9_-]{43}$")
    private val session = Regex("^$SESSION_PREFIX[A-Za-z0-9_-]{43}$")

    /** 난수 32바이트(256비트)를 base64url(채움 없음)로 — 43글자 */
    fun issue(random: SecureRandom = SecureRandom()): String {
        val bytes = ByteArray(RANDOM_BYTES).also(random::nextBytes)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    /** 세션 토큰 — `s1_` + 난수 43글자. 글자 집합은 익명 토큰과 같다(front 가 쿠키 값의 글자를 본다) */
    fun issueSession(random: SecureRandom = SecureRandom()): String = SESSION_PREFIX + issue(random)

    fun kindOf(token: String): VisitorTokenKind = when {
        anonymous.matches(token) -> VisitorTokenKind.ANONYMOUS
        session.matches(token) -> VisitorTokenKind.SESSION
        else -> VisitorTokenKind.MALFORMED
    }

    /** 서버가 발급한 꼴(익명 · 세션 가운데 하나)인가 — 꼴이 틀린 값은 저장소에 묻지 않는다 */
    fun isWellFormed(token: String): Boolean = kindOf(token) != VisitorTokenKind.MALFORMED

    /** 저장소에 두는 값 — UTF-8 바이트의 SHA-256, 소문자 16진수 64글자 */
    fun hash(token: String): String =
        MessageDigest.getInstance("SHA-256").digest(token.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
}
