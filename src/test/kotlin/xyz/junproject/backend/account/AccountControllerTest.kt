package xyz.junproject.backend.account

import jakarta.servlet.http.Cookie
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.web.util.UriComponentsBuilder
import tools.jackson.databind.json.JsonMapper
import xyz.junproject.backend.account.api.AccountController
import xyz.junproject.backend.account.usecase.AccountLoginService
import xyz.junproject.backend.account.usecase.LoginGate
import xyz.junproject.backend.account.usecase.LoginSettings
import xyz.junproject.backend.account.usecase.LoginStatePort
import xyz.junproject.backend.progress.LogCapture
import xyz.junproject.backend.progress.domain.VisitorToken
import xyz.junproject.backend.progress.usecase.AccountSessions
import xyz.junproject.backend.progress.usecase.FakeProgressRecords
import xyz.junproject.backend.progress.usecase.StudyProgressService
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

/** `/api/account/…` — 실제 소켓의 가짜 GitHub 과 메모리의 저장소로 흐름 전체를 돈다 */
class AccountControllerTest {
    private val now = Instant.parse("2026-12-23T01:00:00Z")
    private val clock = Clock.fixed(now, ZoneOffset.UTC)
    private val logs = LogCapture()
    private val github = FakeGitHub()
    private val records = FakeProgressRecords()
    private val json = JsonMapper.builder().build()

    /** 메모리의 표시 — 낱말마다 강제로 결과를 바꿀 수 있다 */
    private class FakeLoginStates : LoginStatePort {
        val consumed = mutableSetOf<String>()
        val claims = mutableMapOf<String, Long>()
        val addresses = mutableListOf<String?>()
        var admission = LoginGate.PASSED
        override fun admit(visitorAddress: String?) = admission.also { addresses += visitorAddress }
        override fun consumeState(state: String) = if (consumed.add(state)) LoginGate.PASSED else LoginGate.REFUSED
        override fun claimSource(anonymousTokenHash: String, githubId: Long) =
            if (claims.getOrPut(anonymousTokenHash) { githubId } == githubId) LoginGate.PASSED else LoginGate.REFUSED
        override fun releaseSource(anonymousTokenHash: String, githubId: Long): Boolean { claims.remove(anonymousTokenHash, githubId); return true }
    }

    private val loginStates = FakeLoginStates()
    private var elapsedNanos = 0L

    @AfterEach fun close() { github.close(); logs.close() }

    private fun mockMvc(enabled: Boolean = true, allowed: Set<Long> = setOf(4242)) = run {
        val sessions = if (enabled) AccountSessions(allowed) else AccountSessions.OFF
        val progress = StudyProgressService(records, clock, logs.requestLog, accountSessions = sessions)
        val settings = if (enabled) LoginSettings("client-id", FakeGitHub.REDIRECT_URI, "test-login-secret-0123456789abcdef", allowed) else null
        val service = AccountLoginService(settings, { code, verifier -> github.client().identify(code, verifier).also { elapsedNanos += extraNanos } },
            loginStates, records, progress, clock, logs.requestLog, nanoTime = { elapsedNanos })
        MockMvcBuilders.standaloneSetup(AccountController(service, logs.requestLog)).build()
    }
    private var extraNanos = 0L

    private var mvc = mockMvc()

    private fun perform(request: MockHttpServletRequestBuilder): MockHttpServletResponse = mvc.perform(request).andReturn().response.also { response ->
        assertEquals("no-store", response.getHeader("Cache-Control"))
        assertEquals("Cookie", response.getHeader("Vary"))
    }

    private fun dataOf(response: MockHttpServletResponse) = json.readValue(response.contentAsString, Map::class.java)["data"] as Map<*, *>

    private class Started(val state: String, val cookie: Cookie)

    private fun start(returnTo: String = "/learn"): Started {
        val response = perform(get("/api/account/login/start").param("return_to", returnTo))
        assertEquals(200, response.status)
        val url = UriComponentsBuilder.fromUriString(dataOf(response)["authorize_url"] as String).build()
        return Started(url.queryParams.getFirst("state")!!, response.getCookie("__Host-study_login")!!)
    }

    private fun callback(started: Started, vararg cookies: Cookie, state: String = started.state, code: String = CODE) =
        perform(get("/api/account/login/callback").param("code", code).param("state", state).header("X-Visitor-Address", "203.0.113.7")
            .cookie(started.cookie, *cookies))

    private fun assertRejected(word: String, response: MockHttpServletResponse) {
        assertEquals(200, response.status)
        assertEquals(mapOf("result" to word, "return_to" to null), dataOf(response))
        assertNull(response.getCookie("study_visitor"), "실패한 로그인이 방문자 쿠키를 바꿨다")
        assertEquals(0, response.getCookie("__Host-study_login")?.maxAge)
        assertEquals("no-referrer", response.getHeader("Referrer-Policy"))
        assertTrue(records.logins.isEmpty())
    }

    private fun anonymousVisitor(): Cookie {
        val token = VisitorToken.issue()
        records.createVisitor(VisitorToken.hash(token), LocalDate.of(2026, 12, 1), now)
        return Cookie("study_visitor", token)
    }

    private companion object {
        const val CODE = "CODE-MARKER-0123456789"
    }

    @Test
    fun `시작은 권한 범위 없이 GitHub 으로 보내고 쿠키는 Host 접두사의 꼴이다`() {
        val response = perform(get("/api/account/login/start").param("return_to", "//evil.example"))
        val url = dataOf(response)["authorize_url"] as String
        assertTrue(url.startsWith("https://github.com/login/oauth/authorize?"), url)
        val query = UriComponentsBuilder.fromUriString(url).build().queryParams
        assertEquals(setOf("client_id", "redirect_uri", "state", "code_challenge", "code_challenge_method", "allow_signup"), query.keys)
        assertEquals(listOf("S256"), query["code_challenge_method"])
        val header = response.getHeader("Set-Cookie")!!
        listOf("__Host-study_login=ls1.", "Path=/", "Max-Age=600", "Secure", "HttpOnly", "SameSite=Lax").forEach { assertTrue(header.contains(it), "$it 이 없다") }
        assertFalse(header.contains("Domain"))
    }

    @Test
    fun `로그인하면 새 세션 토큰을 놓고 익명 기록을 넘기며 어떤 비밀도 로그와 본문에 남기지 않는다`() {
        val visitor = anonymousVisitor()
        val started = start()
        val response = callback(started, visitor)
        assertEquals(mapOf("result" to "ok", "return_to" to "/learn"), dataOf(response))
        val session = response.getCookie("study_visitor")!!
        assertTrue(session.value.startsWith("s1_"))
        val login = records.logins.single()
        assertEquals(VisitorToken.hash(visitor.value), login.anonymousTokenHash)
        assertEquals(VisitorToken.hash(session.value), login.sessionHash)
        assertEquals(now.plusSeconds(31L * 86_400), login.sessionExpiresAt)
        assertEquals(listOf<String?>("203.0.113.7"), loginStates.addresses)
        assertEquals(mapOf("available" to true, "logged_in" to true, "login" to "octo-cat", "applications_open" to false), dataOf(perform(get("/api/account/me").cookie(session))))

        val verifier = started.cookie.value.split('.')[3]
        val outputs = logs.lines + response.contentAsString
        listOf(CODE, started.state, verifier, session.value, visitor.value, FakeGitHub.ACCESS_TOKEN, FakeGitHub.CLIENT_SECRET, "test-login-secret").forEach { secret ->
            assertTrue(outputs.none { it.contains(secret) }, "로그나 본문에 비밀이 있다")
        }
        assertTrue(logs.lines.any { it.contains("account login merged github_id=4242 adopted=true") })
    }

    @Test
    fun `같은 state 로 두 번 돌아오면 두 번째는 GitHub 을 부르지 않는다`() {
        val started = start()
        callback(started)
        records.logins.clear()
        assertRejected("state_reused", callback(started))
        assertEquals(1, github.exchanges)
    }

    @Test
    fun `state 의 마지막 글자만 다르거나 속도 제한에 걸리면 GitHub 을 부르지 않는다`() {
        val started = start()
        val last = if (started.state.last() == 'A') "B" else "A"
        assertRejected("state_mismatch", callback(started, state = started.state.dropLast(1) + last))
        assertRejected("invalid_request", callback(started, code = "c".repeat(257)))
        loginStates.admission = LoginGate.UNAVAILABLE
        assertRejected("busy", callback(started))
        assertEquals(0, github.received.size)
    }

    @Test
    fun `허용 목록 밖의 계정은 신청을 받지 않으면 계정 줄을 보기만 하고 아무것도 남기지 않는다`() {
        mvc = mockMvc(allowed = setOf(1))
        val visitor = anonymousVisitor()
        records.calls.clear()
        assertRejected("not_allowed", callback(start(), visitor))
        assertEquals(listOf("applyForAccount"), records.calls)
        assertTrue(records.accounts.isEmpty())
        assertTrue(loginStates.claims.isEmpty())
    }

    @Test
    fun `거절 · 저장 실패 · 예산 초과 · 다른 계정의 차지는 쿠키를 바꾸지 않는다`() {
        val denied = start()
        assertRejected("denied", perform(get("/api/account/login/callback").param("error", "access_denied").param("state", denied.state).cookie(denied.cookie)))

        val visitor = anonymousVisitor()
        records.failing += "mergeIntoAccount"
        assertRejected("storage_unavailable", callback(start(), visitor))
        assertTrue(loginStates.claims.isEmpty(), "합치지 못한 차지가 남았다")
        records.failing.clear()

        extraNanos = 12_000_000_001
        assertRejected("github_unavailable", callback(start(), visitor))
        assertTrue(loginStates.claims.isEmpty())
        extraNanos = 0

        loginStates.claims[VisitorToken.hash(visitor.value)] = 1
        assertRejected("busy", callback(start(), visitor))
    }

    @Test
    fun `로그아웃은 세션을 지우고 익명 쿠키는 건드리지 않으며 JSON 만 받는다`() {
        val session = callback(start()).getCookie("study_visitor")!!
        fun logout(cookie: Cookie) = perform(post("/api/account/logout").contentType("application/json").content("{}").cookie(cookie))
        assertEquals(415, perform(post("/api/account/logout").contentType("text/plain").content("{}").cookie(session)).status)
        val first = logout(session)
        assertEquals(mapOf("logged_out" to true), dataOf(first))
        assertEquals(0, first.getCookie("study_visitor")?.maxAge)
        listOf(session, anonymousVisitor()).forEach { cookie ->
            val again = logout(cookie)
            assertEquals(mapOf("logged_out" to false), dataOf(again))
            assertNull(again.getHeader("Set-Cookie"))
        }
        assertEquals(mapOf("available" to true, "logged_in" to false, "login" to null, "applications_open" to false), dataOf(perform(get("/api/account/me").cookie(session))))
    }

    @Test
    fun `기능이 꺼져 있으면 시작은 404 이고 세션이 있어도 저장소에 묻지 않는다`() {
        val session = callback(start()).getCookie("study_visitor")!!
        records.logins.clear()
        mvc = mockMvc(enabled = false)
        val callsBefore = records.calls.size
        assertEquals(404, perform(get("/api/account/login/start")).status)
        assertRejected("login_unavailable", perform(get("/api/account/login/callback").param("code", CODE)))
        assertEquals(mapOf("available" to false, "logged_in" to false, "login" to null, "applications_open" to false), dataOf(perform(get("/api/account/me").cookie(session))))
        assertEquals(callsBefore, records.calls.size)
    }
}
