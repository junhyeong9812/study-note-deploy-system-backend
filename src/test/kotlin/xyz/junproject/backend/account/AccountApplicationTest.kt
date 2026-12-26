package xyz.junproject.backend.account

import jakarta.servlet.http.Cookie
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import xyz.junproject.backend.account.usecase.GitHubIdentity
import xyz.junproject.backend.account.usecase.LoginGate
import xyz.junproject.backend.account.usecase.LoginStatePort
import xyz.junproject.backend.progress.LogCapture
import xyz.junproject.backend.progress.domain.AccountStatus
import xyz.junproject.backend.progress.domain.VisitorToken
import xyz.junproject.backend.progress.usecase.AccountSessions
import xyz.junproject.backend.progress.usecase.FakeProgressRecords
import xyz.junproject.backend.progress.usecase.StudyProgressService
import xyz.junproject.backend.quiz.MutableClock
import java.time.Instant
import java.time.LocalDate

/** 허용 목록에 없는 계정의 로그인 — 신청 · 상태마다의 결과 · 요청마다의 허용 · 탈퇴 */
class AccountApplicationTest {
    private companion object {
        const val OWNER = 1L
        const val STRANGER = 4243L
        const val LOGIN_MARKER = "LOGIN-MARKER"
    }

    private val now = Instant.parse("2026-12-26T01:00:00Z")
    private val clock = MutableClock(now)
    private val logs = LogCapture()
    private val records = FakeProgressRecords()
    private val loginStates = ProgrammableLoginStates()
    private var beforeClaim: () -> Unit = {}

    @AfterEach fun close() = logs.close()

    private fun bed(pendingLimit: Int): AccountBed {
        val allowed = setOf(OWNER)
        val hooked = object : LoginStatePort by loginStates {
            override fun claimSource(anonymousTokenHash: String, githubId: Long): LoginGate { beforeClaim(); return loginStates.claimSource(anonymousTokenHash, githubId) }
        }
        return AccountBed(records, StudyProgressService(records, clock, logs.requestLog, accountSessions = AccountSessions(allowed)), hooked,
            { code, _ -> GitHubIdentity.Identified(code.removePrefix("code-").toLong(), LOGIN_MARKER) }, clock, logs, allowed, pendingLimit = pendingLimit)
    }

    private fun anonymousVisitor(): Cookie {
        val token = VisitorToken.issue()
        records.createVisitor(VisitorToken.hash(token), LocalDate.of(2026, 12, 1), now)
        return Cookie(VISITOR_COOKIE, token)
    }

    /** 로그인하지 않은 채 [word] 로 끝난다 — 세션 · 차지 · 합치기가 없고 브라우저의 쿠키와 익명 기록이 그대로다 */
    private fun assertStaysAnonymous(word: String, bed: AccountBed, githubId: Long = STRANGER) {
        val visitor = anonymousVisitor()
        val before = records.visitorsByHash.toMap()
        assertRejected(word, bed.browser(visitor).loginAs(githubId))
        assertEquals(before, records.visitorsByHash.toMap(), "$word: 익명 기록이 바뀌었다")
        assertTrue(records.sessions.isEmpty(), "$word: 세션이 생겼다")
        assertTrue(records.logins.isEmpty(), "$word: 합쳤다")
        assertTrue(loginStates.claims.isEmpty(), "$word: 익명 기록을 차지했다")
    }

    @Test
    fun `처음 온 계정은 신청 줄 하나를 남기고 다시 와도 늘지 않으며 이름만 새로 적는다`() {
        assertStaysAnonymous("pending", bed(pendingLimit = 1))
        assertEquals(listOf("INFO account application received pending=1"),
            logs.lines.filter { it.contains("account application") }.map { it.replace(Regex("req-[^:]+:[^:]+:"), "") })
        records.accounts[STRANGER] = records.accounts.getValue(STRANGER).copy(githubLogin = "old-name")
        clock.instant = now.plusSeconds(3_600)

        assertStaysAnonymous("pending", bed(pendingLimit = 1))
        assertStaysAnonymous("pending", bed(pendingLimit = 0))
        val account = records.accounts.values.single()
        assertEquals(listOf(LOGIN_MARKER, now, now, null), listOf(account.githubLogin, account.appliedAt, account.lastLoginAt, account.statusChangedAt))
        assertEquals(1, logs.lines.count { it.contains("account application received") }, "새 줄이 없는데 신청을 알렸다")
        assertTrue(logs.lines.none { it.contains(LOGIN_MARKER) }, "이름이 로그에 있다")
    }

    @Test
    fun `대기 줄이 찼으면 closed 이고 신청을 받지 않으면 not_allowed 이며 둘 다 줄이 없다`() {
        records.putAccount(9, AccountStatus.PENDING, now)
        assertStaysAnonymous("closed", bed(pendingLimit = 1))
        assertStaysAnonymous("not_allowed", bed(pendingLimit = 0))
        assertEquals(setOf(9L), records.accounts.keys)
    }

    @Test
    fun `거절되거나 정지된 계정은 not_allowed 이고 줄이 그대로다`() {
        listOf(AccountStatus.REJECTED, AccountStatus.SUSPENDED).forEach { status ->
            val before = records.putAccount(STRANGER, status, now.minusSeconds(60))
            assertStaysAnonymous("not_allowed", bed(pendingLimit = 50))
            assertEquals(before, records.accounts[STRANGER])
        }
    }

    @Test
    fun `승인된 계정은 상한과 무관하게 로그인되고 다른 상태가 되면 다음 요청부터 세션이 듣지 않는다`() {
        records.putAccount(STRANGER, AccountStatus.APPROVED, now)
        val bed = bed(pendingLimit = 0)
        val session = bed.browser(anonymousVisitor()).signIn(STRANGER)
        assertEquals(true, bed.me(session)["logged_in"])
        listOf(AccountStatus.PENDING, AccountStatus.REJECTED, AccountStatus.SUSPENDED).forEach { status ->
            records.accounts[STRANGER] = records.accounts.getValue(STRANGER).copy(status = status)
            assertEquals(false, bed.me(session)["logged_in"], status.word)
        }
    }

    @Test
    fun `허용 목록의 계정은 상태가 무엇이든 로그인된다`() {
        val bed = bed(pendingLimit = 0)
        AccountStatus.entries.forEach { status ->
            records.putAccount(OWNER, status, now)
            assertEquals(true, bed.me(bed.browser().signIn(OWNER))["logged_in"], status.word)
        }
        assertFalse("applyForAccount" in records.calls)
    }

    @Test
    fun `합치기 직전에 정지되거나 지워지면 not_allowed 이고 익명 기록의 차지를 푼다`() {
        listOf({ records.putAccount(STRANGER, AccountStatus.SUSPENDED, now); Unit }, { records.accounts.remove(STRANGER); Unit }).forEach { change ->
            records.putAccount(STRANGER, AccountStatus.APPROVED, now)
            beforeClaim = change
            records.calls.clear()
            assertStaysAnonymous("not_allowed", bed(pendingLimit = 50))
            assertTrue("mergeIntoAccount" in records.calls, "준비: 합치기까지 가지 않았다")
        }
    }

    @Test
    fun `계정 줄을 보지 못하면 storage_unavailable 이고 예외의 글은 로그에 없다`() {
        records.failing += "applyForAccount"
        assertStaysAnonymous("storage_unavailable", bed(pendingLimit = 50))
        val line = logs.lines.single { it.contains("storage_unavailable") }
        assertTrue(line.startsWith("ERROR") && line.contains("DataAccessResourceFailureException"), line)
        assertFalse(line.contains("connection refused"), line)
    }

    @Test
    fun `신청을 받는지는 설정만 보고 말하며 저장소에 닿지 않는다`() {
        records.failingAll = true
        assertEquals(true, bed(pendingLimit = 1).me(null)["applications_open"])
        assertEquals(false, bed(pendingLimit = 0).me(null)["applications_open"])
        assertTrue(records.calls.isEmpty())
    }

    // ── 탈퇴 ─────────────────────────────────────────────

    @Test
    fun `탈퇴의 몸에 실은 이름이 세션의 계정과 다르면 409 이고 아무것도 지우지 않는다`() {
        val bed = bed(pendingLimit = 0)
        fun body(login: String) = """{"confirm":"withdraw","login":$login}"""
        fun refused(status: Int, code: String, session: Cookie, login: String) {
            val before = records.accounts.toMap() to records.sessions.toMap()
            val response = bed.withdraw(session, body(login))
            assertEquals(status to true, response.status to response.contentAsString.contains("\"$code\""), "$login ${response.contentAsString}")
            assertNull(response.getHeader("Set-Cookie"), login)
            assertEquals(before, records.accounts.toMap() to records.sessions.toMap(), login)
        }
        val named = bed.browser().signIn(OWNER)
        listOf("\"someone-else\"", "\"\"", "\"${LOGIN_MARKER.lowercase()}\"", "null").forEach { refused(409, "account_changed", named, it) }
        listOf("7", "true", "[]", "{}").forEach { refused(400, "invalid_request", named, it) }
        assertTrue(logs.lines.none { it.contains(LOGIN_MARKER) || it.contains("someone-else") }, "이름이 로그에 있다")
        assertEquals(200, bed.withdraw(named, body("\"$LOGIN_MARKER\"")).status)

        val nameless = bed.browser().signIn(OWNER)
        records.sessions.replaceAll { _, session -> session.copy(githubLogin = null) }
        refused(409, "account_changed", nameless, "\"$LOGIN_MARKER\"")
        assertEquals(200, bed.withdraw(nameless, body("null")).status)
    }

    @Test
    fun `탈퇴하면 계정과 모든 세션이 사라지고 쿠키를 거두며 다시 오면 새 신청이다`() {
        records.putAccount(STRANGER, AccountStatus.APPROVED, now)
        val bed = bed(pendingLimit = 50)
        val phone = bed.browser(anonymousVisitor()).signIn(STRANGER)
        val laptop = bed.browser().signIn(STRANGER)
        val response = bed.withdraw(phone)
        assertEquals(200, response.status)
        assertEquals(mapOf("withdrawn" to true), AccountBed.dataOf(response))
        assertEquals(0, response.getCookie(VISITOR_COOKIE)?.maxAge)
        listOf(phone, laptop).forEach { assertEquals(false, bed.me(it)["logged_in"]) }
        assertTrue(records.accounts.isEmpty() && records.sessions.isEmpty())
        assertTrue(logs.lines.any { it.endsWith("account deleted account_id=$STRANGER by=self") }, logs.lines.toString())
        records.logins.clear(); loginStates.claims.clear()      // 앞의 로그인이 남긴 것
        assertStaysAnonymous("pending", bed)
    }

    @Test
    fun `허용 목록의 계정도 스스로는 탈퇴하고 다시 로그인할 수 있다`() {
        val bed = bed(pendingLimit = 0)
        assertEquals(200, bed.withdraw(bed.browser().signIn(OWNER)).status)
        assertTrue(records.accounts.isEmpty())
        bed.browser().signIn(OWNER)
    }

    @Test
    fun `탈퇴는 JSON 과 확인하는 몸과 듣는 세션이 모두 있어야 하고 아니면 아무것도 지우지 않는다`() {
        val bed = bed(pendingLimit = 0)
        val session = bed.browser().signIn(OWNER)
        fun refused(status: Int, code: String, cookie: Cookie?, body: String = """{"confirm":"withdraw"}""", contentType: String = "application/json") {
            val response = bed.withdraw(cookie, body, contentType)
            assertEquals(status, response.status, "$code $body")
            assertTrue(response.contentAsString.contains("\"$code\""), response.contentAsString)
            assertNull(response.getHeader("Set-Cookie"), "$code: 쿠키를 건드렸다")
        }
        listOf("text/plain", "application/x-www-form-urlencoded", "multipart/form-data; boundary=x").forEach { refused(415, "unsupported_media_type", session, contentType = it) }
        listOf("", "{}", "{", "[]", "null", """{"confirm":"WITHDRAW"}""", """{"confirm":true}""", """{"confirm":"withdraw"}x""", """{"confirm":"no","confirm":"withdraw"}""",
            """{"confirm":"withdraw","pad":"${"x".repeat(5_000)}"}""").forEach { refused(400, "invalid_request", session, it) }
        listOf(null, anonymousVisitor(), Cookie(VISITOR_COOKIE, VisitorToken.issueSession()), Cookie(VISITOR_COOKIE, "broken")).forEach { refused(401, "login_required", it) }
        assertFalse("withdrawAccount" in records.calls)
        listOf("findSessionVisitor", "withdrawAccount").forEach { failing ->
            records.failing += failing
            refused(503, "storage_unavailable", session)
            records.failing.clear()
        }
        assertEquals(true, bed.me(session)["logged_in"])
    }
}
