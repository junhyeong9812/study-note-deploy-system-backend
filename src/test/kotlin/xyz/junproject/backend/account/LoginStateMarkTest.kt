package xyz.junproject.backend.account

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import xyz.junproject.backend.account.domain.AllowedGithubIds
import xyz.junproject.backend.account.domain.LoginState
import xyz.junproject.backend.account.domain.LoginStateMark
import xyz.junproject.backend.account.domain.LoginStateReason
import xyz.junproject.backend.account.domain.LoginStateVerdict
import xyz.junproject.backend.account.domain.ReturnPath
import xyz.junproject.backend.progress.domain.VisitorToken
import xyz.junproject.backend.progress.domain.VisitorTokenKind
import java.time.Instant

/** 로그인 흐름의 순수한 판정 — 쿠키의 서명 · state · 돌아갈 주소 · 허용 목록 · 토큰의 꼴 */
class LoginStateMarkTest {
    private val secret = "test-login-secret-0123456789abcdef"
    private val made = Instant.parse("2026-12-23T01:00:00Z")
    private val state = "s".repeat(42) + "A"
    private val login = LoginState(made.toEpochMilli(), state, "v".repeat(43), "/learn?x=1&이름=가")
    private val value = LoginStateMark.value(secret, login)

    private fun reasonOf(cookies: List<String>, presented: String? = state, at: Instant = made.plusSeconds(1), key: String = secret): LoginStateReason? =
        (LoginStateMark.verify(cookies, key, presented, at) as? LoginStateVerdict.Rejected)?.reason

    @Test
    fun `우리가 만든 값은 만든 상태로 되돌아온다`() {
        val valid = LoginStateMark.verify(listOf(value), secret, state, made.plusSeconds(600)) as LoginStateVerdict.Valid
        assertEquals(listOf(login.state, login.verifier, login.returnTo), listOf(valid.login.state, valid.login.verifier, valid.login.returnTo))
    }

    @Test
    fun `쿠키가 없거나 둘이거나 한 칸이라도 바뀌면 받지 않는다`() {
        assertEquals(LoginStateReason.NO_COOKIE, reasonOf(emptyList()))
        assertEquals(LoginStateReason.MALFORMED, reasonOf(listOf(value, value)))
        assertEquals(LoginStateReason.MALFORMED, reasonOf(listOf("$value.x")))
        val fields = value.split('.')
        (1..5).forEach { index ->
            val changed = fields.toMutableList().also { it[index] = it[index].dropLast(1) + (if (it[index].last() == '1') '2' else '1') }.joinToString(".")
            assertEquals(LoginStateReason.BAD_SIGNATURE, reasonOf(listOf(changed)), "칸 $index 을 바꿨는데 서명이 맞다")
        }
        assertEquals(LoginStateReason.BAD_SIGNATURE, reasonOf(listOf(value), key = "other-login-secret-0123456789abcdef"))
    }

    @Test
    fun `state 는 마지막 글자까지 견준다`() {
        assertNull(reasonOf(listOf(value)))
        assertEquals(LoginStateReason.MISMATCH, reasonOf(listOf(value), presented = state.dropLast(1) + "B"))
        assertEquals(LoginStateReason.MISMATCH, reasonOf(listOf(value), presented = null))
    }

    @Test
    fun `10분이 지났거나 60초 넘게 앞선 값은 받지 않는다`() {
        assertEquals(LoginStateReason.EXPIRED, reasonOf(listOf(value), at = made.plusSeconds(601)))
        assertNull(reasonOf(listOf(value), at = made.minusSeconds(60)))
        assertEquals(LoginStateReason.MALFORMED, reasonOf(listOf(value), at = made.minusSeconds(61)))
    }

    @Test
    fun `돌아갈 주소는 이 사이트의 상대 경로만이다`() {
        listOf(null, "", "https://x.example", "//x.example", "/\\x.example", "javascript:alert(1)", "/a\nb", "/a\u0000", "/" + "a".repeat(512))
            .forEach { assertEquals("/", ReturnPath.of(it), "받으면 안 되는 주소: $it") }
        listOf("/", "/learn?x=1", "/" + "a".repeat(511)).forEach { assertEquals(it, ReturnPath.of(it)) }
    }

    @Test
    fun `허용 목록은 숫자가 아닌 항목이 하나라도 있으면 쓰지 않는다`() {
        assertEquals(setOf(11L, 22L), AllowedGithubIds.parse(" 11 , 22"))
        assertEquals(emptySet<Long>(), AllowedGithubIds.parse(" "))
        listOf("11,octocat", "11,", "-1", "0", "99999999999999999999").forEach { assertNull(AllowedGithubIds.parse(it), it) }
    }

    @Test
    fun `세션 토큰과 익명 토큰은 꼴이 다르다`() {
        val sessionToken = VisitorToken.issueSession()
        assertEquals(46, sessionToken.length)
        assertEquals(VisitorTokenKind.SESSION, VisitorToken.kindOf(sessionToken))
        assertEquals(VisitorTokenKind.ANONYMOUS, VisitorToken.kindOf(VisitorToken.issue()))
        listOf("", "s1_", "s2_" + "a".repeat(43), "a".repeat(44), "s1_" + "a".repeat(42)).forEach {
            assertEquals(VisitorTokenKind.MALFORMED, VisitorToken.kindOf(it), it)
        }
    }
}
