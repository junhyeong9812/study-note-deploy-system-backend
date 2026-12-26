package xyz.junproject.backend.account

import jakarta.servlet.http.Cookie
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import xyz.junproject.backend.account.domain.LoginState
import xyz.junproject.backend.account.domain.LoginStateMark
import xyz.junproject.backend.account.usecase.LoginGate
import xyz.junproject.backend.progress.LogCapture
import xyz.junproject.backend.progress.domain.VisitorToken
import xyz.junproject.backend.progress.usecase.AccountSessions
import xyz.junproject.backend.progress.usecase.FakeProgressRecords
import xyz.junproject.backend.progress.usecase.StudyProgressService
import xyz.junproject.backend.quiz.MutableClock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate

/**
 * 로그인의 신뢰 경계 — 누가 보낸 콜백을 받는가(I3 · I5 · I11) · 로그인은 무엇으로 판정하는가(I3) · 어느 문이 먼저인가(2.4 · 5.1).
 * 거절된 콜백은 GitHub 도 저장소도 부르지 않는다.
 */
class AccountCallbackBoundaryTest {
    private val now = Instant.parse("2026-12-23T01:00:00Z")
    private val clock = MutableClock(now)
    private val logs = LogCapture()
    private val github = FakeGitHub()
    private val records = FakeProgressRecords()
    private val loginStates = ProgrammableLoginStates()
    private val allowed = setOf(4242L)
    private val progress = StudyProgressService(records, clock, logs.requestLog, accountSessions = AccountSessions(allowed))
    private val bed = AccountBed(records, progress, loginStates, { code, verifier -> github.client().identify(code, verifier) }, clock, logs, allowed)
    private val code = "CODE-MARKER-0123456789"

    @AfterEach fun close() { github.close(); logs.close() }

    private fun anonymousVisitor(): Cookie {
        val token = VisitorToken.issue()
        records.createVisitor(VisitorToken.hash(token), LocalDate.of(2026, 12, 1), now)
        records.calls.clear()
        return Cookie(VISITOR_COOKIE, token)
    }

    /** 문 앞에서 돌려보냈다 — GitHub 도 저장소도 닿지 않았다 */
    private fun assertStoppedAtTheDoor(what: String) {
        assertEquals(0, github.received.size, "$what: GitHub 을 불렀다")
        assertEquals(emptyList<String>(), records.calls, "$what: 저장소에 닿았다")
    }

    // ── state ────────────────────────────────────────────

    @Test
    fun `남의 브라우저에서 시작한 state 로는 돌아올 수 없고 그 state 는 주인에게 아직 유효하다`() {
        val attacker = bed.browser().start()
        val victim = bed.browser(anonymousVisitor()).start()
        assertRejected("state_mismatch", victim.callbackWith(mapOf("code" to code, "state" to attacker.state)))
        assertRejected("state_mismatch", bed.browser().callbackWith(mapOf("code" to code, "state" to attacker.state)), "쿠키 없는 브라우저")
        assertStoppedAtTheDoor("남의 state")
        assertEquals("ok", AccountBed.resultOf(attacker.callback(code)))
    }

    @Test
    fun `로그인 쿠키가 없거나 둘이거나 우리의 서명이 아니면 받지 않는다`() {
        val browser = bed.browser(anonymousVisitor()).start()
        val genuine = browser.login!!
        val visitor = browser.visitor!!
        val forged = LoginStateMark.value("ATTACKER-SECRET-0123456789abcdef-01", LoginState(now.toEpochMilli(), browser.state, "v".repeat(43), "/"))
        val query = mapOf("code" to code, "state" to browser.state)
        mapOf(
            "쿠키 없음" to listOf(visitor),
            "같은 쿠키 둘" to listOf(genuine, genuine, visitor),
            "우리 것과 지어낸 것" to listOf(genuine, Cookie(LOGIN_COOKIE, forged), visitor),
            "지어낸 것과 우리 것" to listOf(Cookie(LOGIN_COOKIE, forged), genuine, visitor),
            "다른 열쇠의 서명" to listOf(Cookie(LOGIN_COOKIE, forged), visitor),
            "빈 값" to listOf(Cookie(LOGIN_COOKIE, ""), visitor),
            "글자 하나를 뺀 서명" to listOf(Cookie(LOGIN_COOKIE, genuine.value.dropLast(1)), visitor),
            "접두사 없는 이름" to listOf(Cookie("study_login", genuine.value), visitor),
        ).forEach { (what, cookies) -> assertRejected("state_mismatch", browser.callbackWith(query, cookies), what) }
        assertStoppedAtTheDoor("쿠키의 꼴")
        assertTrue(loginStates.consumed.isEmpty(), "맞지 않은 요청이 state 를 소비했다")
        assertEquals("ok", AccountBed.resultOf(browser.callbackWith(query, listOf(genuine, visitor))), "준비: 바른 쿠키는 통과한다")
    }

    @Test
    fun `state 가 비었거나 길이가 다르거나 앞부분만 같으면 맞지 않은 요청이다`() {
        val browser = bed.browser().start()
        val genuine = browser.login!!
        listOf(null, "", browser.state.take(42), browser.state + "A", browser.state.take(10), browser.state.lowercase() + "!").forEach { state ->
            assertRejected("state_mismatch", browser.callbackWith(mapOf("code" to code, "state" to state), listOf(genuine)), "state=$state")
        }
        assertStoppedAtTheDoor("state 의 꼴")
    }

    @Test
    fun `로그인은 시작한 때부터 600초까지 끝낼 수 있고 601초에는 늦었다`() {
        val inTime = bed.browser().start()
        val late = bed.browser().start()
        clock.advance(Duration.ofSeconds(600))
        assertEquals("ok", AccountBed.resultOf(inTime.callback(code)))
        val exchanges = github.exchanges
        clock.advance(Duration.ofSeconds(1))
        assertRejected("state_expired", late.callback(code))
        assertEquals(exchanges, github.exchanges)
    }

    @Test
    fun `새 로그인을 시작하면 앞에 시작한 로그인으로는 돌아올 수 없다`() {
        val browser = bed.browser().start()
        val firstState = browser.state
        browser.start()
        assertRejected("state_mismatch", browser.callbackWith(mapOf("code" to code, "state" to firstState)))
        assertStoppedAtTheDoor("덮어쓴 로그인")
    }

    // ── 문의 차례 ─────────────────────────────────────────

    @Test
    fun `속도 제한은 state 의 소비보다 먼저라 막힌 로그인은 나중에 이어 할 수 있다`() {
        listOf(LoginGate.REFUSED to "reason=rate", LoginGate.UNAVAILABLE to "reason=redis_unavailable").forEach { (gate, reason) ->
            loginStates.admission = gate
            val browser = bed.browser().start()
            val genuine = browser.login!!
            assertRejected("busy", browser.callback(code), reason)
            assertTrue(logs.lines.any { it.startsWith("WARN") && it.contains("account login") && it.contains(reason) }, "$reason 의 로그가 없다: ${logs.lines}")
            assertStoppedAtTheDoor(reason)
            loginStates.admission = null
            assertEquals("ok", AccountBed.resultOf(browser.callbackWith(mapOf("code" to code, "state" to browser.state), listOf(genuine))))
            github.received.clear(); records.calls.clear()
        }
    }

    @Test
    fun `state 를 소비하지 못하면 진행하지 않는다`() {
        loginStates.consumption = LoginGate.UNAVAILABLE
        assertRejected("busy", bed.browser(anonymousVisitor()).start().callback(code))
        assertStoppedAtTheDoor("소비하지 못한 state")
    }

    @Test
    fun `이 브라우저의 기록을 차지하지 못하면 저장소를 열지 않는다`() {
        listOf(LoginGate.REFUSED to "reason=source_claimed", LoginGate.UNAVAILABLE to "reason=redis_unavailable").forEach { (gate, reason) ->
            loginStates.claim = gate
            assertRejected("busy", bed.browser(anonymousVisitor()).start().callback(code), reason)
            assertFalse("mergeIntoAccount" in records.calls, "$reason: 차지하지 못했는데 합쳤다")
            assertTrue(logs.lines.any { it.startsWith("WARN") && it.contains("account login") && it.contains(reason) }, "$reason 의 로그가 없다")
        }
        // 익명 기록이 없는 브라우저는 차지할 것이 없다
        assertEquals("ok", AccountBed.resultOf(bed.browser().start().callback(code)))
    }

    // ── 질의의 칸 ─────────────────────────────────────────

    @Test
    fun `거절도 우리가 시작한 로그인에서 온 것만 거절로 답한다`() {
        val browser = bed.browser().start()
        val genuine = browser.login!!
        assertRejected("state_mismatch", browser.callbackWith(mapOf("error" to "access_denied", "state" to "x".repeat(43)), listOf(genuine)))
        assertRejected("state_mismatch", browser.callbackWith(mapOf("error" to "access_denied"), listOf(genuine)))
        assertRejected("denied", browser.callbackWith(mapOf("error" to "access_denied", "state" to browser.state), listOf(genuine)))
        assertStoppedAtTheDoor("거절")
    }

    @Test
    fun `GitHub 이 돌려준 다른 오류는 쓸 수 없음이고 모르는 글은 로그에 옮기지 않는다`() {
        assertRejected("github_unavailable", bed.browser().start().let { it.callbackWith(mapOf("error" to "redirect_uri_mismatch", "state" to it.state)) })
        assertTrue(logs.lines.any { it.startsWith("ERROR") && it.contains("error=redirect_uri_mismatch") }, logs.lines.toString())
        assertRejected("github_unavailable", bed.browser().start().let { it.callbackWith(mapOf("error" to "INJECTED-MARKER\nERROR x", "state" to it.state)) })
        // 모르는 낱말은 누구나 지어 보낼 수 있다 — 우리 설정의 잘못이 아니므로 ERROR 로 알리지 않는다
        assertTrue(logs.lines.any { it.startsWith("WARN") && it.contains("error=other") }, logs.lines.toString())
        assertTrue(logs.lines.none { it.startsWith("ERROR") && it.contains("error=other") }, logs.lines.toString())
        assertTrue(logs.lines.none { it.contains("INJECTED-MARKER") }, "밖에서 온 글이 로그에 있다")
        assertStoppedAtTheDoor("GitHub 의 오류")
    }

    @Test
    fun `code 도 error 도 없으면 로그인되지 않는다`() {
        listOf(emptyMap(), mapOf("error" to "")).forEach { extra ->
            val browser = bed.browser(anonymousVisitor()).start()
            val response = browser.callbackWith(extra + ("state" to browser.state))
            assertNotEquals("ok", AccountBed.resultOf(response), "$extra")
            assertNull(response.getCookie(VISITOR_COOKIE), "$extra")
            assertStoppedAtTheDoor("$extra")
        }
    }

    @Test
    fun `질의의 칸은 256자까지이고 하나라도 넘으면 잘못된 요청이다`() {
        val browser = bed.browser().start()
        val genuine = browser.login!!
        val query = mapOf("code" to code, "state" to browser.state)
        listOf("code", "state", "error").forEach { name ->
            assertRejected("invalid_request", browser.callbackWith(query + (name to "a".repeat(257)), listOf(genuine)), name)
        }
        assertStoppedAtTheDoor("긴 질의")
        assertEquals("ok", AccountBed.resultOf(browser.callbackWith(query + ("code" to "a".repeat(256)), listOf(genuine))))
    }

    // ── 돌아갈 주소 ───────────────────────────────────────

    @Test
    fun `로그인 뒤 돌아갈 주소는 이 사이트의 상대 경로뿐이다`() {
        fun returnedTo(raw: String): Any? = AccountBed.dataOf(bed.browser().start(raw).callback(code))["return_to"]
        listOf(
            "https://evil.example", "HTTPS://evil.example/", "//evil.example", "///evil.example", "/\\evil.example", "\\\\evil.example", "\\/evil.example",
            "javascript:alert(1)", "data:text/html,x", "evil.example", "learn", " /learn", " //evil.example", "?x=1", "#x",
            "/\t/evil.example", "\t//evil.example", "/learn\r\nSet-Cookie: a=b", "/learn\u007f", "/learn\u0085", "/\u0000",
            "%2F%2Fevil.example", "/" + "a".repeat(512), "/" + "a".repeat(5_000),
        ).forEach { assertEquals("/", returnedTo(it), "받으면 안 되는 주소: $it") }
        listOf("/", "/learn", "/learn?x=1&y=//z#section", "/doc/cs/%ED%95%9C%EA%B8%80", "/" + "a".repeat(511)).forEach { assertEquals(it, returnedTo(it)) }
    }

    @Test
    fun `돌아갈 주소는 서명된 쿠키에서만 온다`() {
        val browser = bed.browser().start("/learn")
        val response = browser.callbackWith(mapOf("code" to code, "state" to browser.state, "return_to" to "/somewhere-else"))
        assertEquals("/learn", AccountBed.dataOf(response)["return_to"])
        assertEquals("no-referrer", response.getHeader("Referrer-Policy"))
    }

    // ── 로그인의 판정 ─────────────────────────────────────

    @Test
    fun `로그인은 서버가 적어 둔 세션 토큰으로만 판정한다`() {
        bed.browser().start().callback(code)
        val loggedOut = mapOf("available" to true, "logged_in" to false, "login" to null, "applications_open" to false)
        records.calls.clear()
        val identityHeaders = get("/api/account/me").param("account", "4242").param("github_id", "4242").header("X-Account-Id", "4242")
            .header("X-GitHub-Id", "4242").header("Authorization", "Bearer 4242").cookie(Cookie("account", "4242"), Cookie("account_id", "4242"))
        assertEquals(loggedOut, AccountBed.dataOf(bed.perform(identityHeaders)))
        assertEquals(loggedOut, bed.me(anonymousVisitor()))
        assertEquals(emptyList<String>(), records.calls, "익명의 내 정보가 저장소에 닿았다")

        listOf("s1_" + "A".repeat(43), "account:4242", "s1_", "s1_" + "A".repeat(44), "S1_" + "A".repeat(43), "4242", "").forEach { token ->
            assertEquals(loggedOut, bed.me(Cookie(VISITOR_COOKIE, token)), "지어낸 토큰 $token")
        }
    }

    @Test
    fun `내 정보에는 계정 번호도 GitHub 번호도 세션의 시각도 없다`() {
        val session = bed.browser().start().let { it.callback(code); it.visitor!! }
        assertEquals(mapOf("available" to true, "logged_in" to true, "login" to "octo-cat", "applications_open" to false), bed.me(session))
        records.failing += "findSessionVisitor"
        val response = bed.perform(get("/api/account/me").cookie(session))
        assertEquals(503, response.status)
        assertTrue(response.contentAsString.contains("storage_unavailable"), response.contentAsString)
    }

    @Test
    fun `로그아웃은 JSON 요청만 받고 세션이 없으면 쿠키를 건드리지 않는다`() {
        val session = bed.browser().start().let { it.callback(code); it.visitor!! }
        assertEquals(415, bed.perform(post("/api/account/logout").cookie(session)).status, "Content-Type 없음")
        assertEquals(415, bed.perform(post("/api/account/logout").contentType("application/x-www-form-urlencoded").content("a=b").cookie(session)).status)
        assertEquals(true, bed.me(session)["logged_in"], "거절한 로그아웃이 세션을 지웠다")
        listOf(null, anonymousVisitor(), Cookie(VISITOR_COOKIE, "s1_" + "B".repeat(43)), Cookie(VISITOR_COOKIE, "broken")).forEach { cookie ->
            val response = bed.logout(cookie)
            assertEquals(mapOf<String, Any?>("logged_out" to false), AccountBed.dataOf(response), "${cookie?.value}")
            assertNull(response.getHeader("Set-Cookie"), "${cookie?.value}")
        }
        assertEquals(mapOf<String, Any?>("logged_out" to true), AccountBed.dataOf(bed.logout(session)))
        assertEquals(false, bed.me(session)["logged_in"])
    }

    @Test
    fun `저장소가 죽어 세션을 지우지 못했으면 로그아웃했다고 답하지 않는다`() {
        val session = bed.browser().start().let { it.callback(code); it.visitor!! }
        records.failing += "deleteSession"
        val response = bed.logout(session)
        assertFalse(response.contentAsString.contains("\"logged_out\":true"), response.contentAsString)
        assertNull(response.getCookie(VISITOR_COOKIE), "세션이 남았는데 쿠키를 지웠다")
        records.failing.clear()
        assertEquals(true, bed.me(session)["logged_in"])
    }
}
