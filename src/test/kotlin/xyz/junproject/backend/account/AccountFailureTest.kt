package xyz.junproject.backend.account

import com.sun.net.httpserver.HttpExchange
import jakarta.servlet.http.Cookie
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import xyz.junproject.backend.progress.LogCapture
import xyz.junproject.backend.progress.domain.VisitorToken
import xyz.junproject.backend.progress.usecase.AccountSessions
import xyz.junproject.backend.progress.usecase.FakeProgressRecords
import xyz.junproject.backend.progress.usecase.StudyProgressService
import xyz.junproject.backend.quiz.MutableClock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 실패의 갈래(설계 6절) — 실제 소켓의 가짜 GitHub 이 어떻게 답하든 화면에 가는 낱말 · 로그의 등급 · 남는 상태가 정해져 있고,
 * 어느 갈래에서도 비밀값이 로그 · 응답에 없다(I7 · I8).
 */
class AccountFailureTest {
    private val now = Instant.parse("2026-12-23T01:00:00Z")
    private val clock = MutableClock(now)
    private val logs = LogCapture()
    private val github = FakeGitHub()
    private val records = FakeProgressRecords()
    private val loginStates = ProgrammableLoginStates()
    private var callTimeout = Duration.ofSeconds(20)
    private var elapsedNanos = 0L
    private var githubTakes = Duration.ZERO
    private val silence = CountDownLatch(1)
    private val code = "CODE-MARKER-0123456789"
    private val bed = run {
        val allowed = setOf(4242L)
        val progress = StudyProgressService(records, clock, logs.requestLog, accountSessions = AccountSessions(allowed))
        AccountBed(records, progress, loginStates, { code, verifier -> github.client(callTimeout).identify(code, verifier).also { elapsedNanos += githubTakes.toNanos() } },
            clock, logs, allowed, nanoTime = { elapsedNanos })
    }

    @AfterEach fun close() { silence.countDown(); github.close(); logs.close() }

    private class Case(val what: String, val word: String, val logged: String, val level: String,
                       val token: ((HttpExchange) -> Unit)? = null, val user: ((HttpExchange) -> Unit)? = null)

    private fun reply(status: Int, body: String): (HttpExchange) -> Unit = { github.send(it, status, body) }

    /** 머리글만 보내고 몸을 끝내지 않는다 — 시험이 끝날 때까지 */
    private val stall: (HttpExchange) -> Unit = { exchange ->
        exchange.sendResponseHeaders(200, 100)
        exchange.responseBody.write('{'.code)
        exchange.responseBody.flush()
        silence.await(60, TimeUnit.SECONDS)
    }

    private val goodToken = reply(200, """{"access_token":"${FakeGitHub.ACCESS_TOKEN}","token_type":"bearer","scope":""}""")
    private val goodUser = reply(200, """{"id":4242,"login":"octo-cat"}""")

    private fun anonymousVisitor(): Cookie {
        val token = VisitorToken.issue()
        records.createVisitor(VisitorToken.hash(token), LocalDate.of(2026, 12, 1), now)
        records.calls.clear()
        return Cookie(VISITOR_COOKIE, token)
    }

    /** 이 갈래의 응답과 그 사이의 로그에 비밀값이 없다 */
    private fun rejectedBy(case: Case): List<String> {
        github.tokenAnswer = case.token ?: goodToken
        github.userAnswer = case.user ?: goodUser
        val visitor = anonymousVisitor()
        val browser = bed.browser(visitor).start()
        val login = browser.login!!
        val verifier = browser.verifier
        val before = logs.lines.size
        val response = browser.callback(code)
        val lines = logs.lines.drop(before)
        assertRejected(case.word, response, case.what)
        assertNoSecrets(lines + response.contentAsString + response.getHeaders("Set-Cookie"), mapOf("code" to code, "state" to browser.state, "verifier" to verifier,
            "로그인 쿠키" to login.value, "방문자 토큰" to visitor.value, "GitHub 토큰" to FakeGitHub.ACCESS_TOKEN, "client secret" to FakeGitHub.CLIENT_SECRET,
            "서명 열쇠" to AccountBed.LOGIN_SECRET), case.what)
        assertFalse("mergeIntoAccount" in records.calls, "${case.what}: 저장소에 썼다")
        assertTrue(loginStates.claims.isEmpty(), "${case.what}: 익명 기록을 차지한 채 끝났다")
        return lines
    }

    @Test
    fun `GitHub 이 어떻게 실패하든 정해진 낱말로 끝나고 비밀값을 흘리지 않는다`() {
        val echo = """"error_description":"${FakeGitHub.CLIENT_SECRET} $code","access":"${FakeGitHub.ACCESS_TOKEN}""""
        listOf(
            Case("200 인데 code 가 만료됨", "code_rejected", "code_rejected", "INFO", token = reply(200, """{"error":"bad_verification_code",$echo}""")),
            Case("4xx 로 온 code 만료 — 상태 코드가 아니라 몸으로 가른다", "code_rejected", "code_rejected", "INFO", token = reply(400, """{"error":"bad_verification_code",$echo}""")),
            Case("client secret 이 틀림", "github_unavailable", "stage=token", "ERROR", token = reply(200, """{"error":"incorrect_client_credentials",$echo}""")),
            Case("콜백 주소가 틀림", "github_unavailable", "stage=token", "ERROR", token = reply(200, """{"error":"redirect_uri_mismatch",$echo}""")),
            Case("모르는 오류", "github_unavailable", "stage=token", "WARN", token = reply(200, """{"error":"$code",$echo}""")),
            Case("교환의 500", "github_unavailable", "stage=token", "WARN", token = reply(500, "<html>${FakeGitHub.ACCESS_TOKEN}</html>")),
            Case("교환의 깨진 JSON", "github_unavailable", "stage=token", "WARN", token = reply(200, """{"access_token":"${FakeGitHub.ACCESS_TOKEN}""")),
            Case("교환의 빈 몸", "github_unavailable", "stage=token", "WARN", token = reply(200, "{}")),
            Case("교환의 토큰이 빈 글자", "github_unavailable", "stage=token", "WARN", token = reply(200, """{"access_token":""}""")),
            Case("사용자 조회의 401", "github_unavailable", "stage=user", "WARN", user = reply(401, """{"message":"${FakeGitHub.ACCESS_TOKEN}"}""")),
            Case("사용자 조회의 503", "github_unavailable", "stage=user", "WARN", user = reply(503, "")),
            Case("사용자 조회의 깨진 JSON", "github_unavailable", "stage=user", "WARN", user = reply(200, """{"id":4242,""")),
            Case("id 가 글자", "github_unavailable", "stage=user", "WARN", user = reply(200, """{"id":"4242","login":"octo-cat"}""")),
            Case("id 가 음수", "github_unavailable", "stage=user", "WARN", user = reply(200, """{"id":-4242,"login":"octo-cat"}""")),
            Case("id 가 64비트를 넘음", "github_unavailable", "stage=user", "WARN", user = reply(200, """{"id":18446744073709555858,"login":"octo-cat"}""")),
            Case("id 가 null", "github_unavailable", "stage=user", "WARN", user = reply(200, """{"id":null,"login":"octo-cat"}""")),
        ).forEach { case ->
            val lines = rejectedBy(case).filter { it.contains("account login") }
            assertTrue(lines.any { it.startsWith(case.level) && it.contains(case.logged) }, "${case.what}: ${case.level} ${case.logged} 가 없다 — $lines")
            if (case.level != "ERROR") assertTrue(lines.none { it.startsWith("ERROR") }, "${case.what}: 우리 잘못이 아닌데 ERROR 다 — $lines")
        }
    }

    @Test
    fun `GitHub 이 몸에서 멈추면 어느 호출이든 기한에 끝난다`() {
        // 가짜 서버가 이 안에 요청을 읽어야 아래의 수가 1 이다 — 바쁜 기계에서도 읽을 만큼 둔다
        callTimeout = Duration.ofSeconds(2)
        val tokenLines = rejectedBy(Case("교환이 멈춤", "github_unavailable", "stage=token", "WARN", token = stall))
        assertTrue(tokenLines.any { it.startsWith("WARN") && it.contains("stage=token") }, tokenLines.toString())
        assertEquals(1, github.received.size, "다시 불렀다")
        // 앞 호출(교환)은 정상으로 끝나야 하므로 기한을 더 넉넉히 둔다
        callTimeout = Duration.ofSeconds(5)
        val userLines = rejectedBy(Case("사용자 조회가 멈춤", "github_unavailable", "stage=user", "WARN", user = stall))
        assertTrue(userLines.any { it.startsWith("WARN") && it.contains("stage=user") }, userLines.toString())
    }

    @Test
    fun `허용 목록 밖의 계정은 번호만 로그에 남는다`() {
        val lines = rejectedBy(Case("허용 목록 밖", "not_allowed", "", "INFO", user = reply(200, """{"id":4243,"login":"LOGIN-MARKER"}""")))
        assertTrue(lines.any { it.startsWith("INFO") && it.contains("account login rejected(not_allowed) github_id=4243") }, lines.toString())
        assertTrue(lines.none { it.contains("LOGIN-MARKER") })
        assertEquals(listOf("applyForAccount"), records.calls, "계정 줄을 보는 것 말고 저장소에 닿았다")
        assertTrue(records.accounts.isEmpty(), "신청을 받지 않는데 계정 줄이 생겼다")
    }

    @Test
    fun `콜백을 받고 12초가 지났으면 합치지 않고 그 안이면 합친다`() {
        githubTakes = Duration.ofMillis(12_001)
        val lines = rejectedBy(Case("예산 초과", "github_unavailable", "stage=budget", "WARN"))
        assertTrue(lines.any { it.startsWith("WARN") && it.contains("stage=budget") }, lines.toString())
        githubTakes = Duration.ofMillis(11_900)
        assertEquals("ok", AccountBed.resultOf(bed.browser().start().callback(code)))
    }

    @Test
    fun `저장에 실패하면 예외의 이름만 로그에 남고 다른 계정이 이어서 로그인할 수 있다`() {
        github.tokenAnswer = goodToken
        val visitor = anonymousVisitor()
        records.failing += "mergeIntoAccount"
        val before = logs.lines.size
        assertRejected("storage_unavailable", bed.browser(visitor).start().callback(code))
        val lines = logs.lines.drop(before).filter { it.contains("account login") }
        assertTrue(lines.any { it.startsWith("ERROR") && it.contains("DataAccessResourceFailureException") }, lines.toString())
        assertTrue(lines.none { it.contains("connection refused (fake)") }, "예외의 글이 로그에 있다: $lines")
        assertTrue(loginStates.claims.isEmpty())
        records.failing.clear()
        assertEquals("ok", AccountBed.resultOf(bed.browser(visitor).start().callback(code)))
    }

    @Test
    fun `화면의 이름은 39자까지의 GitHub 이름꼴만 쓰고 틀리면 이름 없이 로그인한다`() {
        fun nameOf(json: String): Any? {
            github.userAnswer = reply(200, """{"id":4242,"login":$json}""")
            val browser = bed.browser().start()
            assertEquals("ok", AccountBed.resultOf(browser.callback(code)), json)
            val me = bed.me(browser.visitor)
            assertEquals(true, me["logged_in"], json)
            return me["login"]
        }
        listOf("octo-cat", "a".repeat(39), "managed_corp").forEach { assertEquals(it, nameOf("\"$it\"")) }
        listOf("\"${"a".repeat(40)}\"", "\"\"", "\"<script>\"", "\"a b\"", "\"한글\"", "null", "7").forEach { assertNull(nameOf(it), it) }
    }
}
