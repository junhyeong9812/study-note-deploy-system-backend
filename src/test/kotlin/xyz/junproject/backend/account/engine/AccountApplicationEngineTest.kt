package xyz.junproject.backend.account.engine

import jakarta.servlet.http.Cookie
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders
import xyz.junproject.backend.account.AccountBed
import xyz.junproject.backend.account.SignupApplication
import xyz.junproject.backend.account.SignupApplication.Companion.CO_OWNER
import xyz.junproject.backend.account.SignupApplication.Companion.LOGIN
import xyz.junproject.backend.account.SignupApplication.Companion.LOGIN_OFF
import xyz.junproject.backend.account.SignupApplication.Companion.OWNER
import xyz.junproject.backend.account.SignupApplication.Companion.assertError
import xyz.junproject.backend.account.SignupBrowser
import xyz.junproject.backend.account.VISITOR_COOKIE
import xyz.junproject.backend.account.assertNoSecrets
import xyz.junproject.backend.account.assertRejected
import xyz.junproject.backend.content.usecase.TreeService
import xyz.junproject.backend.learning.report.ReportClient
import xyz.junproject.backend.learning.report.ReportFixture
import xyz.junproject.backend.learning.report.ReportFixture.PLAIN
import xyz.junproject.backend.learning.report.ReportWorld
import xyz.junproject.backend.progress.LogCapture
import xyz.junproject.backend.progress.domain.VisitorToken
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * 가입 신청과 허용 판정 — 실제 앱 · 실제 PostgreSQL · 실제 Redis, GitHub 만 가짜다. 브라우저가 겪는 것과 표의 줄로만 본다.
 * 구현을 보지 않고 계약(콜백의 결과 낱말 · 허용 판정)과 불변식 I26 · I27 · I29 에서 썼다.
 */
@Tag("engine")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AccountApplicationEngineTest {
    private companion object {
        const val LIMIT = 3
        const val FRIEND = 7001L
        const val NEWCOMER = 8001L
        val APPLICATION_LINE = Regex("INFO .*:account application received pending=(\\d+)$")
    }

    private val database = SignupDatabase("account_application_engine")
    /** 신청을 받는 두 자리(blue · green) · 받지 않는 자리 · 로그인이 꺼진 자리 — 모두 같은 DB 와 Redis */
    private lateinit var open: SignupApplication
    private lateinit var twin: SignupApplication
    private lateinit var closed: SignupApplication
    private lateinit var off: SignupApplication
    private lateinit var logs: LogCapture

    @BeforeAll
    fun startApplications() {
        database.recreate()
        val limited = LOGIN + ("ACCOUNT_PENDING_LIMIT" to "$LIMIT")
        open = database.application(limited)
        twin = database.application(limited)
        closed = database.application(LOGIN + ("ACCOUNT_PENDING_LIMIT" to "0"))
        off = database.application(LOGIN_OFF + ("ACCOUNT_PENDING_LIMIT" to "$LIMIT"))
    }

    @AfterAll fun close() = database.close()
    @BeforeEach fun clear() { database.clear(); logs = LogCapture() }
    @AfterEach fun closeLogs() = logs.close()

    // ── 도우미 ────────────────────────────────────────────

    /** 신청 로그의 대기 수들 */
    private fun loggedPending(): List<Int> = logs.lines.mapNotNull { APPLICATION_LINE.find(it)?.groupValues?.get(1)?.toInt() }

    /** 익명 기록의 차지가 남지 않았고, 다른 사람이 곧바로 그 기록으로 로그인할 수 있다 */
    private fun assertNotClaimed(visitor: Cookie, what: String) {
        assertEquals(false, database.redis.hasKey("account-login-source:${VisitorToken.hash(visitor.value)}"), "$what: 익명 기록의 차지가 남았다")
        assertEquals(1, open.attemptsSeenBy(visitor), "$what: 브라우저의 익명 기록이 보이지 않는다")
    }

    private fun wordsOf(responses: List<MockHttpServletResponse>): Map<Any?, Int> = responses.groupingBy { AccountBed.resultOf(it) }.eachCount()

    // ── 상태마다의 로그인 ───────────────────────────────────

    @Test
    fun `I26 승인된 사람은 신청의 상한과 무관하게 로그인되고 익명 기록이 합쳐진다`() {
        listOf(open, closed).forEachIndexed { index, application ->
            val session = database.member(application, FRIEND + index, database.anonymous())
            val me = application.me(session)
            assertEquals(listOf(true, true, "person-${FRIEND + index}"), listOf(me["available"], me["logged_in"], me["login"]))
            assertEquals(1, application.attemptsSeenBy(session))
            assertEquals("approved", database.statusOf(FRIEND + index))
        }
        assertEquals(emptyList<Int>(), loggedPending())
    }

    @Test
    fun `I26 거절되거나 정지된 사람의 로그인은 not_allowed 이고 아무것도 바꾸지 않는다`() {
        listOf(open, closed).forEach { application ->
            listOf("rejected", "suspended").forEach { status ->
                database.clear()
                database.account(FRIEND, status, login = "old-name")
                val visitor = database.anonymous()
                val before = database.snapshot()
                val browser = application.browser(visitor)
                assertRejected("not_allowed", browser.loginAs(FRIEND), status)
                assertEquals(before, database.snapshot(), status)
                assertEquals(visitor.value, browser.visitor?.value)
                assertNotClaimed(visitor, status)
            }
        }
        assertEquals(emptyList<Int>(), loggedPending())
    }

    @Test
    fun `I29 신청한 사람이 다시 로그인하면 pending 이고 이름만 새로 적힌다`() {
        fun withoutLogin() = database.jdbc.queryForList("SELECT (to_jsonb(a) - 'github_login')::text FROM account a ORDER BY 1", String::class.java)
        listOf(open, closed).forEach { application ->
            database.clear()
            val appliedAt = Instant.now().minus(Duration.ofDays(3))
            // 대기가 가득 차 있어도 이미 신청한 사람의 답은 같다
            database.account(FRIEND, "pending", appliedAt, login = "old-name")
            (1L until LIMIT).forEach { database.account(NEWCOMER + it, "pending", appliedAt) }
            val visitor = database.anonymous()
            val before = withoutLogin()
            val others = database.snapshot() - "account"
            repeat(2) { assertRejected("pending", application.browser(visitor).loginAs(FRIEND)) }
            assertEquals(before, withoutLogin(), "이름 밖의 칸이 바뀌었다")
            assertEquals("person-$FRIEND", database.jdbc.queryForObject("SELECT github_login FROM account WHERE github_id = ?", String::class.java, FRIEND))
            assertEquals(others, database.snapshot() - "account")
            assertNotClaimed(visitor, "pending")
        }
        assertEquals(emptyList<Int>(), loggedPending(), "새 신청이 아닌데 신청 로그를 남겼다")
    }

    @Test
    fun `I26 설정의 허용 목록에 든 사람은 줄의 상태가 무엇이든 로그인되고 세션이 듣는다`() {
        SignupDatabase.STATUSES.forEach { status ->
            database.clear()
            database.account(OWNER, status)
            val session = closed.browser(database.anonymous()).signIn(OWNER)
            assertEquals(true to 1, closed.signedIn(session) to closed.attemptsSeenBy(session), status)
        }
    }

    // ── 새 신청 ───────────────────────────────────────────

    @Test
    fun `I29 상한이 0 이면 처음 온 사람은 not_allowed 이고 어떤 표에도 줄이 생기지 않는다`() {
        val visitor = database.anonymous()
        val before = database.snapshot()
        assertRejected("not_allowed", closed.browser(visitor).loginAs(NEWCOMER))
        assertEquals(before, database.snapshot())
        assertNotClaimed(visitor, "상한 0")
        assertEquals(emptyList<Int>(), loggedPending())
    }

    @Test
    fun `I26 I29 처음 온 사람은 자기 계정 줄 하나만 남기고 로그인되지 않는다`() {
        val visitor = database.anonymous()
        val others = database.snapshot() - "account"
        val startedAt = Instant.now()
        val browser = open.browser(visitor)
        assertRejected("pending", browser.loginAs(NEWCOMER))
        val row = database.jdbc.queryForMap("SELECT github_id, github_login, status, status_changed_at, created_at = last_login_at AS same_time FROM account")
        assertEquals(mapOf<String, Any?>("github_id" to NEWCOMER, "github_login" to "person-$NEWCOMER", "status" to "pending", "status_changed_at" to null, "same_time" to true), row)
        val appliedAt = database.jdbc.queryForObject("SELECT created_at FROM account", java.sql.Timestamp::class.java)!!.toInstant()
        assertTrue(Duration.between(startedAt, appliedAt).abs() < Duration.ofSeconds(30), "신청 시각이 지금이 아니다: $appliedAt")
        assertEquals(others, database.snapshot() - "account")
        assertEquals(false, open.signedIn(browser.visitor))
        assertNotClaimed(visitor, "신청")
        assertEquals(listOf(1), loggedPending())

        // 같은 사람이 다른 브라우저에서 또 눌러도 한 줄이다
        repeat(3) { assertRejected("pending", open.browser().loginAs(NEWCOMER)) }
        assertEquals(1, database.accounts())
        assertEquals(listOf(1), loggedPending())
        // 신청하고 남은 익명 기록으로 허용된 사람이 곧 로그인할 수 있다
        assertEquals(1, open.attemptsSeenBy(open.browser(visitor).signIn(OWNER)))
    }

    @Test
    fun `I29 대기가 상한에 닿으면 처음 온 사람은 closed 이고 줄이 생기지 않지만 이미 있는 사람의 답은 그대로다`() {
        (1..LIMIT).forEach { assertRejected("pending", open.browser().loginAs(NEWCOMER + it)) }
        assertEquals((1..LIMIT).toList(), loggedPending())
        val visitor = database.anonymous()
        val before = database.snapshot()
        repeat(2) { assertRejected("closed", open.browser(visitor).loginAs(NEWCOMER)) }
        assertEquals(before, database.snapshot())
        assertNotClaimed(visitor, "가득")
        assertEquals(LIMIT, loggedPending().size, "만들지 않은 신청의 로그가 있다")

        assertRejected("pending", open.browser().loginAs(NEWCOMER + 1))
        database.member(open, FRIEND)
        open.browser().signIn(OWNER)
        // 자리가 나면 다시 받는다
        database.setStatus(NEWCOMER + 1, "rejected")
        assertRejected("pending", open.browser(visitor).loginAs(NEWCOMER))
    }

    @Test
    fun `I29 상한은 허용 목록에 없는 대기 줄만 센다`() {
        listOf(OWNER, CO_OWNER).forEach { database.account(it, "pending") }
        listOf("approved", "rejected", "suspended").forEachIndexed { index, status -> database.account(FRIEND + index, status) }
        (1 until LIMIT).forEach { database.account(NEWCOMER + it, "pending") }
        assertRejected("pending", open.browser().loginAs(NEWCOMER))
        assertEquals(listOf(LIMIT), loggedPending())
        assertRejected("closed", open.browser().loginAs(NEWCOMER + LIMIT))
        assertEquals(LIMIT + 2, database.pendingRows())
    }

    // ── 함께 온 신청 ───────────────────────────────────────

    @Test
    fun `I29 두 자리에서 서로 다른 사람들이 함께 신청해도 대기는 상한을 넘지 않는다`() {
        repeat(3) { round ->
            database.clear()
            database.account(FRIEND, "pending")
            val browsers = (1..4).map { index -> (if (index % 2 == 0) open else twin).browser().start() }
            // 넣기를 모두 멈춰 두고 넷이 겹치게 한다 — 세기와 넣기가 묶이지 않았으면 넷 다 빈자리를 본다
            val arrived = database.whileHolding("LOCK TABLE account IN SHARE ROW EXCLUSIVE MODE") {
                browsers.mapIndexed { index, browser -> database.later { browser.callback("code-${NEWCOMER + index}") } }.also { database.rows.awaitBlocked(4) }
            }
            assertEquals(mapOf<Any?, Int>("pending" to LIMIT - 1, "closed" to 4 - (LIMIT - 1)), wordsOf(arrived.map { database.resultOf(it) }), "($round)")
            assertEquals(LIMIT, database.pendingRows(), "($round)")
        }
        assertEquals(listOf(2, 2, 2, 3, 3, 3), loggedPending().sorted())
    }

    @Test
    fun `I29 자리가 하나 남았을 때 한 사람이 동시에 여러 번 신청하면 한 줄이고 모두 pending 이다`() {
        repeat(3) { round ->
            database.clear()
            (1 until LIMIT).forEach { database.account(FRIEND + it, "pending") }
            val browsers = (1..4).map { index -> (if (index % 2 == 0) open else twin).browser().start() }
            val arrived = database.whileHolding("LOCK TABLE account IN SHARE ROW EXCLUSIVE MODE") {
                browsers.map { browser -> database.later { browser.callback("code-$NEWCOMER") } }.also { database.rows.awaitBlocked(4) }
            }
            assertEquals(mapOf<Any?, Int>("pending" to 4), wordsOf(arrived.map { database.resultOf(it) }), "($round)")
            assertEquals(1, database.count("SELECT count(*) FROM account WHERE github_id = ?", NEWCOMER), "($round)")
        }
        assertEquals(List(3) { LIMIT }, loggedPending(), "신청 로그는 새 줄마다 하나다")
    }

    // ── 합치는 도중에 바뀐 허용 ───────────────────────────────

    /** 승인된 [FRIEND] 의 로그인이 계정 줄을 기다리는 동안 [change] 하고 커밋한다 — 로그인의 답과, 바꾼 직후의 모든 표 */
    private fun loginWhile(browser: SignupBrowser, githubId: Long = FRIEND, change: (JdbcTemplate) -> Unit):
        Pair<MockHttpServletResponse, Map<String, List<String?>>> {
        browser.start()
        val (login, expected) = database.whileHoldingAccount(githubId) { held ->
            val login = database.later { browser.callback("code-$githubId") }
            database.rows.awaitBlocked()
            change(held)
            login to database.snapshotOf(held)
        }
        return database.resultOf(login) to expected
    }

    @Test
    fun `I27 합치는 도중 정지되거나 거절되면 모두 되돌리고 같은 브라우저가 곧 다시 로그인할 수 있다`() {
        listOf("suspended", "rejected", "pending").forEach { status ->
            listOf(true, false).forEach { hasRecords ->
                val what = "$status · 앞서 로그인한 적 $hasRecords"
                database.clear()
                database.account(FRIEND, "approved")
                val elsewhere = if (hasRecords) open.browser(database.anonymous("cs/os/other")).signIn(FRIEND) else null
                val visitor = database.anonymous()
                val browser = open.browser(visitor)
                val (response, expected) = loginWhile(browser) { it.update("UPDATE account SET status = '$status' WHERE github_id = $FRIEND") }
                assertRejected("not_allowed", response, what)
                assertEquals(expected, database.snapshot(), what)
                assertEquals(visitor.value, browser.visitor?.value, what)
                assertNotClaimed(visitor, what)

                database.setStatus(FRIEND, "approved")
                assertEquals(if (hasRecords) 2 else 1, open.attemptsSeenBy(browser.signIn(FRIEND)), what)
                elsewhere?.let { assertEquals(2, open.attemptsSeenBy(it), what) }
            }
        }
        assertEquals(emptyList<Int>(), loggedPending())
    }

    @Test
    fun `I27 합치는 도중 계정이 지워지면 새로 만들지 않고 그 브라우저는 다시 신청하거나 다른 사람이 로그인할 수 있다`() {
        listOf(true, false).forEach { applyAgain ->
            database.clear()
            database.account(FRIEND, "approved")
            open.browser(database.anonymous("cs/os/other")).signIn(FRIEND)
            val visitor = database.anonymous()
            val browser = open.browser(visitor)
            val (response, expected) = loginWhile(browser) { held ->
                held.update("DELETE FROM study_visitor WHERE account_id = (SELECT id FROM account WHERE github_id = $FRIEND)")
                held.update("DELETE FROM account WHERE github_id = $FRIEND")
            }
            assertRejected("not_allowed", response)
            assertEquals(expected, database.snapshot())
            assertEquals(0, database.accounts(), "지워진 계정이 되살아났다")
            assertNotClaimed(visitor, "삭제")
            if (applyAgain) assertRejected("pending", browser.loginAs(FRIEND)) else assertEquals(1, open.attemptsSeenBy(browser.signIn(OWNER)))
        }
    }

    @Test
    fun `I27 다른 사람으로 바꿔 로그인하다 정지되면 앞 사람의 세션이 그대로 남는다`() {
        val browser = open.browser(database.anonymous())
        val ownerSession = browser.signIn(OWNER)
        database.account(FRIEND, "approved")
        val (response, expected) = loginWhile(browser) { it.update("UPDATE account SET status = 'suspended' WHERE github_id = $FRIEND") }
        assertRejected("not_allowed", response)
        assertEquals(expected, database.snapshot())
        assertEquals(ownerSession.value, browser.visitor?.value)
        assertEquals(true to 1, open.signedIn(ownerSession) to open.attemptsSeenBy(ownerSession))
    }

    @Test
    fun `I27 허용 목록에 든 사람은 합치는 도중 줄이 정지되거나 지워져도 로그인된다`() {
        listOf("UPDATE account SET status = 'suspended' WHERE github_id = $OWNER", "DELETE FROM account WHERE github_id = $OWNER").forEach { change ->
            database.clear()
            database.account(OWNER, "pending")
            val browser = open.browser(database.anonymous())
            val (response, _) = loginWhile(browser, OWNER) { it.update(change) }
            assertEquals("ok", AccountBed.resultOf(response), change)
            assertEquals(1, open.attemptsSeenBy(browser.visitor), change)
        }
    }

    // ── 이미 가진 세션 ─────────────────────────────────────

    @Test
    fun `I26 이미 가진 세션은 상태가 승인이 아니면 다음 요청부터 듣지 않고 기록은 남는다`() {
        val session = database.member(open, FRIEND, database.anonymous())
        val ownerSession = open.browser(database.anonymous()).signIn(OWNER)
        val records = database.rows.recordContents()
        (SignupDatabase.STATUSES - "approved").forEach { status ->
            listOf(open, closed).forEach { application ->
                database.setStatus(FRIEND, "approved")
                assertEquals(true to 1, application.signedIn(session) to application.attemptsSeenBy(session), "준비: 승인된 세션 $status")
                database.setStatus(FRIEND, status)
                assertEquals(false to 0, application.signedIn(session) to application.attemptsSeenBy(session), status)
                val deleted = application.perform(MockMvcRequestBuilders.delete("/api/quiz/my-records").cookie(session))
                assertEquals(0, SignupApplication.dataOf(deleted)["deleted_attempts"], "$status: 듣지 않는 세션이 기록을 지웠다")
                assertEquals(records, database.rows.recordContents(), status)
                assertEquals(true, application.signedIn(ownerSession), "$status: 남의 세션까지 멈췄다")
            }
        }
        // 허용 목록에 든 사람의 세션은 줄의 상태와 무관하다
        SignupDatabase.STATUSES.forEach { status -> database.setStatus(OWNER, status); assertEquals(true, open.signedIn(ownerSession), status) }
    }

    @Test
    fun `로그인이 꺼진 자리에서는 승인된 세션도 듣지 않고 신청도 탈퇴도 되지 않는다`() {
        val session = database.member(open, FRIEND, database.anonymous())
        assertEquals(mapOf<String, Any?>("available" to true, "logged_in" to true, "login" to "person-$FRIEND", "applications_open" to true), open.me(session))
        assertEquals(mapOf<String, Any?>("available" to true, "logged_in" to true, "login" to "person-$FRIEND", "applications_open" to false), closed.me(session))
        val before = database.snapshot()
        assertEquals(mapOf<String, Any?>("available" to false, "logged_in" to false, "login" to null, "applications_open" to false), off.me(session))
        assertEquals(0, off.attemptsSeenBy(session))
        assertRejected("login_unavailable", open.browser().start().callback("code-$NEWCOMER", through = off))
        assertError(401, "login_required", off.withdraw(session))
        assertEquals(before, database.snapshot())
        assertEquals(1, open.attemptsSeenBy(session))
    }

    @Test
    fun `로그인한 브라우저에서 다른 사람이 신청해도 지금의 세션은 그대로다`() {
        val browser = open.browser(database.anonymous())
        val session = browser.signIn(OWNER)
        assertRejected("pending", browser.loginAs(NEWCOMER))
        assertEquals(session.value, browser.visitor?.value)
        assertEquals(true to 1, open.signedIn(session) to open.attemptsSeenBy(session))
    }

    // ── 실패 ─────────────────────────────────────────────

    @Test
    fun `신청을 적다 DB 가 실패하면 storage_unavailable 이고 줄도 신청 로그도 남지 않는다`() {
        val visitor = database.anonymous()
        val before = database.snapshot()
        database.jdbc.execute("CREATE FUNCTION reject_account() RETURNS trigger LANGUAGE plpgsql AS \$\$ BEGIN RAISE EXCEPTION 'SQL-TEXT-MARKER'; END \$\$")
        database.jdbc.execute("CREATE TRIGGER reject_account BEFORE INSERT ON account FOR EACH ROW EXECUTE FUNCTION reject_account()")
        try {
            assertRejected("storage_unavailable", open.browser(visitor).loginAs(NEWCOMER))
        } finally {
            database.jdbc.execute("DROP TRIGGER reject_account ON account")
            database.jdbc.execute("DROP FUNCTION reject_account()")
        }
        assertEquals(before, database.snapshot())
        assertNotClaimed(visitor, "DB 오류")
        assertEquals(emptyList<Int>(), loggedPending())
        assertNoSecrets(logs.lines, mapOf("SQL 의 글" to "SQL-TEXT-MARKER", "GitHub 이름" to "person-$NEWCOMER"), "로그")
        assertRejected("pending", open.browser(visitor).loginAs(NEWCOMER))
    }

    // ── 익명은 그대로 ──────────────────────────────────────

    @Test
    fun `익명 방문자의 응답은 신청을 받든 로그인이 꺼졌든 신청을 한 뒤든 글자까지 같다`() {
        val world = ReportWorld()
        val sha = "c".repeat(40)
        val files = ReportFixture.baseFiles()
        (listOf(open, off).map { it.notes } + world.notes).forEach { notes ->
            notes.head = sha
            files.forEach { (path, text) -> notes.history[sha to path] = text; notes.current[path] = text }
        }
        listOf(open, off).forEach { it.context.getBean(TreeService::class.java).rebuild("account-application-engine", sha) }
        try {
            fun day(application: SignupApplication, applyInTheMiddle: Boolean): Map<String, String> {
                val client = ReportClient(application.mockMvc, world)
                val answers = linkedMapOf<String, String>()
                fun note(what: String, response: MockHttpServletResponse) {
                    val headers = response.headerNames.sorted().flatMap { name -> response.getHeaders(name).map { "$name: $it" } }
                    answers[what] = ReportFixture.maskIds((listOf("${response.status}") + headers + client.text(response)).joinToString("\n"))
                        .replace(Regex("study_visitor=[A-Za-z0-9_-]{43};"), "study_visitor=<토큰>;").replace(Regex("Expires=[^;]+"), "Expires=<벽시계>")
                        .replace(Regex("\\d{4}-\\d{2}-\\d{2}T[0-9:.]+(Z|[+-]\\d{2}:\\d{2})"), "<시각>").replace(Regex("\"visitor_label\":\"[0-9a-f]+\""), "\"visitor_label\":\"-\"")
                }
                fun reads(who: String, cookie: Cookie?) {
                    note("$who 질문", client.get("/api/quiz/questions", cookie, "topic" to PLAIN))
                    note("$who 다시 보기", client.get("/api/quiz/answers", cookie, "topic" to PLAIN, "number" to "1"))
                    note("$who 복습", client.get("/api/quiz/review", cookie))
                    note("$who 내 기록", client.myRecords(cookie))
                    note("$who 경로", client.path(cookie))
                    note("$who 히스토리", client.history(cookie))
                    note("$who 오늘의 복습", client.reviewToday(cookie))
                }
                reads("쿠키 없음", null)
                val first = client.quizAnswer(PLAIN, 1, Cookie("unrelated", "x"))
                note("첫 답", first)
                val visitor = Cookie(VISITOR_COOKIE, first.getCookie(VISITOR_COOKIE)!!.value)
                if (applyInTheMiddle) assertRejected("pending", application.browser(visitor).loginAs(NEWCOMER))
                val attemptId = UUID.randomUUID()
                note("답", client.quizAnswer(PLAIN, 2, visitor, attemptId))
                note("채점", client.quizGrade(attemptId, "PARTIAL", visitor))
                note("읽음", client.markReading(ReportFixture.READING, visitor))
                reads("공부한 방문자", visitor)
                note("지우기", client.perform(MockMvcRequestBuilders.delete("/api/quiz/my-records").cookie(visitor)))
                reads("지운 뒤", visitor)
                return answers
            }
            val whenOff = day(off, applyInTheMiddle = false)
            listOf("첫 답", "답", "채점", "읽음", "지우기").forEach { assertTrue(whenOff.getValue(it).startsWith("200"), "준비: $it — ${whenOff[it]}") }
            assertNotEquals(whenOff["쿠키 없음 내 기록"], whenOff["공부한 방문자 내 기록"], "준비: 기록이 저장되지 않았다")
            listOf(false, true).forEach { applied ->
                val whenOpen = day(open, applied)
                whenOff.forEach { (what, answer) -> assertEquals(answer, whenOpen[what], "$what · 도중에 신청 $applied") }
            }
        } finally {
            world.logs.close()
        }
    }
}
