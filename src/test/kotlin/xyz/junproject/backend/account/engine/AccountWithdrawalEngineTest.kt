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
import org.springframework.mock.web.MockHttpServletResponse
import xyz.junproject.backend.account.AccountBed
import xyz.junproject.backend.account.SignupApplication
import xyz.junproject.backend.account.SignupApplication.Companion.LOGIN
import xyz.junproject.backend.account.SignupApplication.Companion.OWNER
import xyz.junproject.backend.account.SignupApplication.Companion.assertError
import xyz.junproject.backend.account.SignupApplication.Companion.assertNotStored
import xyz.junproject.backend.account.SignupApplication.Companion.dataOf
import xyz.junproject.backend.account.VISITOR_COOKIE
import xyz.junproject.backend.account.assertNoSecrets
import xyz.junproject.backend.account.assertRejected
import xyz.junproject.backend.progress.LogCapture
import xyz.junproject.backend.progress.domain.VisitorToken

/** 탈퇴 `POST /api/account/withdraw` — 실제 앱 · 실제 PostgreSQL · 실제 Redis. 구현을 보지 않고 계약에서 썼다 */
@Tag("engine")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AccountWithdrawalEngineTest {
    private companion object {
        const val FRIEND = 7001L
        const val OTHER = 7002L
    }

    private val database = SignupDatabase("account_withdrawal_engine")
    private lateinit var application: SignupApplication
    private lateinit var logs: LogCapture

    @BeforeAll
    fun startApplication() {
        database.recreate()
        application = database.application(LOGIN + ("ACCOUNT_PENDING_LIMIT" to "3"))
    }

    @AfterAll fun close() = database.close()
    @BeforeEach fun clear() { database.clear(); logs = LogCapture() }
    @AfterEach fun closeLogs() = logs.close()

    private fun assertWithdrawn(response: MockHttpServletResponse) {
        assertEquals(mapOf<String, Any?>("withdrawn" to true), dataOf(response, "탈퇴"))
        assertEquals("" to 0, response.getCookie(VISITOR_COOKIE)?.let { it.value to it.maxAge })
        assertNotStored(response, "탈퇴")
    }

    private fun assertRefused(status: Int, code: String, response: MockHttpServletResponse, what: String) {
        assertError(status, code, response, what)
        assertNotStored(response, what)
    }

    @Test
    fun `탈퇴하면 그 사람의 모든 줄이 지워지고 남의 줄은 글자까지 그대로이며 모든 기기가 끝난다`() {
        val other = database.member(application, OTHER, database.anonymous())
        database.fillEveryTable(database.visitorIdOf(OTHER), "cs/os/filled")
        val bystander = database.anonymous()
        val others = database.snapshot()

        database.account(FRIEND, "approved")
        val devices = List(3) { application.browser(database.anonymous("cs/os/device-$it")).signIn(FRIEND) }
        database.fillEveryTable(database.visitorIdOf(FRIEND), "cs/os/filled")
        val mine = database.snapshot()
        others.forEach { (table, rows) -> assertTrue(mine.getValue(table).size > rows.size, "준비: $table 에 탈퇴할 사람의 줄이 없다") }
        val id = database.idOf(FRIEND)

        assertWithdrawn(application.withdraw(devices[0]))
        assertEquals(others, database.snapshot())
        devices.forEach { assertEquals(false to 0, application.signedIn(it) to application.attemptsSeenBy(it)) }
        assertEquals(true to 1, application.signedIn(other) to application.attemptsSeenBy(bystander))
        assertEquals(1, logs.lines.count { it.contains("account deleted account_id=$id by=self") }, logs.lines.toString())
        assertNoSecrets(logs.lines, mapOf("GitHub 이름" to "person-$FRIEND", "세션 토큰" to devices[0].value), "로그")
        assertRefused(401, "login_required", application.withdraw(devices[1]), "이미 탈퇴한 사람의 다른 기기")

        // 다시 오려면 다시 신청한다
        assertRejected("pending", application.browser().loginAs(FRIEND))
        assertEquals("pending", database.statusOf(FRIEND))
        assertNotEquals(id, database.idOf(FRIEND))
        assertEquals(others - "account", database.snapshot() - "account")
    }

    @Test
    fun `허용 목록에 든 사람도 탈퇴할 수 있고 다시 로그인하면 빈 새 계정이다`() {
        val session = application.browser(database.anonymous()).signIn(OWNER)
        val id = database.idOf(OWNER)
        assertWithdrawn(application.withdraw(session, contentType = "application/json;charset=UTF-8"))
        assertTrue(database.snapshot().values.all { it.isEmpty() }, database.snapshot().toString())
        assertEquals(0, application.attemptsSeenBy(application.browser().signIn(OWNER)))
        assertNotEquals(id, database.idOf(OWNER))
    }

    @Test
    fun `몸이나 Content-Type 이 틀리면 거절하고 줄도 쿠키도 그대로다`() {
        val session = database.member(application, FRIEND, database.anonymous())
        val before = database.snapshot()
        val confirmed = """{"confirm":"withdraw"}"""
        listOf(null, "text/plain", "application/x-www-form-urlencoded", "multipart/form-data; boundary=x", "application/xml", "broken").forEach { contentType ->
            val response = application.withdraw(session, confirmed, contentType)
            assertRefused(415, "unsupported_media_type", response, "Content-Type $contentType")
            assertNull(response.getCookie(VISITOR_COOKIE), "Content-Type $contentType")
        }
        listOf(null, "", "{}", "null", "[]", "\"withdraw\"", "{broken", """{"confirm":null}""", """{"confirm":true}""", """{"confirm":"WITHDRAW"}""",
            """{"confirm":"withdraw "}""", """{"confirm":["withdraw"]}""", """{"withdraw":"confirm"}""").forEach { body ->
            val response = application.withdraw(session, body)
            assertRefused(400, "invalid_request", response, "몸 $body")
            assertNull(response.getCookie(VISITOR_COOKIE), "몸 $body")
        }
        assertEquals(before, database.snapshot())
        assertEquals(1, application.attemptsSeenBy(session))
    }

    @Test
    fun `세션이 없거나 듣지 않으면 login_required 이고 익명 기록도 그대로다`() {
        val visitor = database.anonymous()
        val suspended = database.member(application, FRIEND, database.anonymous()).also { database.setStatus(FRIEND, "suspended") }
        val expired = database.member(application, OTHER, database.anonymous())
        database.jdbc.update("UPDATE account_session SET expires_at = now() - interval '1 second' WHERE token_hash = ?", VisitorToken.hash(expired.value))
        val before = database.snapshot()
        mapOf("쿠키 없음" to null, "익명" to visitor, "모르는 세션" to Cookie(VISITOR_COOKIE, VisitorToken.issueSession()), "꼴이 틀린 토큰" to Cookie(VISITOR_COOKIE, "broken"),
            "정지된 사람" to suspended, "만료된 세션" to expired).forEach { (what, cookie) -> assertRefused(401, "login_required", application.withdraw(cookie), what) }
        assertNull(application.withdraw(visitor).getCookie(VISITOR_COOKIE), "익명 방문자의 쿠키를 건드렸다")
        assertEquals(before, database.snapshot())
        assertEquals(1, application.attemptsSeenBy(visitor))
    }

    @Test
    fun `지우다 DB 가 실패하면 503 이고 기록도 세션도 쿠키도 그대로다`() {
        val session = database.member(application, FRIEND, database.anonymous())
        database.fillEveryTable(database.visitorIdOf(FRIEND), "cs/os/filled")
        val before = database.snapshot()
        database.jdbc.execute("CREATE FUNCTION keep_account() RETURNS trigger LANGUAGE plpgsql AS \$\$ BEGIN RAISE EXCEPTION 'SQL-TEXT-MARKER'; END \$\$")
        database.jdbc.execute("CREATE TRIGGER keep_account BEFORE DELETE ON account FOR EACH ROW EXECUTE FUNCTION keep_account()")
        try {
            val response = application.withdraw(session)
            assertRefused(503, "storage_unavailable", response, "DB 오류")
            assertNull(response.getCookie(VISITOR_COOKIE))
        } finally {
            database.jdbc.execute("DROP TRIGGER keep_account ON account")
            database.jdbc.execute("DROP FUNCTION keep_account()")
        }
        assertEquals(before, database.snapshot())
        assertTrue(logs.lines.none { it.contains("account deleted") }, "지우지 않았는데 지웠다고 적었다")
        assertNoSecrets(logs.lines, mapOf("SQL 의 글" to "SQL-TEXT-MARKER"), "로그")
        assertWithdrawn(application.withdraw(session))
    }

    @Test
    fun `두 기기에서 동시에 탈퇴해도 막히지 않고 줄이 남지 않는다`() {
        repeat(3) { round ->
            database.clear()
            database.account(FRIEND, "approved")
            val devices = List(2) { application.browser(database.anonymous("cs/os/device-$it")).signIn(FRIEND) }
            val asked = database.whileHoldingAccount(FRIEND) {
                devices.map { device -> database.later { application.withdraw(device) } }.also { database.rows.awaitBlocked(2) }
            }.map { database.resultOf(it) }
            assertTrue(asked.any { it.status == 200 } && asked.all { it.status == 200 || it.status == 401 }, "($round) ${asked.map { it.contentAsString }}")
            assertTrue(database.snapshot().values.all { it.isEmpty() }, "($round) ${database.snapshot()}")
        }
    }

    @Test
    fun `탈퇴와 다른 기기의 로그인이 겹쳐도 지운 계정이 되살아나지 않는다`() {
        repeat(4) { round ->
            database.clear()
            val session = database.member(application, FRIEND)
            val visitor = database.anonymous()
            val phone = application.browser(visitor).start()
            val (withdrawal, login) = database.whileHoldingAccount(FRIEND) {
                val work = listOf<() -> MockHttpServletResponse>({ application.withdraw(session) }, { phone.callback("code-$FRIEND") })
                val order = if (round % 2 == 0) work else work.reversed()
                val asked = order.mapIndexed { index, request -> database.later(request).also { database.rows.awaitBlocked(index + 1) } }
                if (round % 2 == 0) asked[0] to asked[1] else asked[1] to asked[0]
            }
            assertWithdrawn(database.resultOf(withdrawal))
            val word = AccountBed.resultOf(database.resultOf(login))
            assertTrue(word in setOf("ok", "not_allowed"), "($round) $word")
            assertEquals(0 to 0, database.accounts() to database.count("SELECT count(*) FROM account_session"), "($round)")
            assertEquals(0, database.count("SELECT count(*) FROM study_visitor WHERE account_id IS NOT NULL"), "($round) 주인 없는 기록이 남았다")
            // 로그인이 졌으면 그 브라우저의 익명 기록은 그대로다
            if (word == "not_allowed") assertEquals(1, application.attemptsSeenBy(visitor), "($round)")
        }
    }
}
