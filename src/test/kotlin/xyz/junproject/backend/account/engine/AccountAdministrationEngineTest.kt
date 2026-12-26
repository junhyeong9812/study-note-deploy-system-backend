package xyz.junproject.backend.account.engine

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
import xyz.junproject.backend.account.FakeGitHub
import xyz.junproject.backend.account.SignupApplication
import xyz.junproject.backend.account.SignupApplication.Companion.ADMIN_SECRET
import xyz.junproject.backend.account.SignupApplication.Companion.CO_OWNER
import xyz.junproject.backend.account.SignupApplication.Companion.LOGIN
import xyz.junproject.backend.account.SignupApplication.Companion.LOGIN_OFF
import xyz.junproject.backend.account.SignupApplication.Companion.OWNER
import xyz.junproject.backend.account.SignupApplication.Companion.assertError
import xyz.junproject.backend.account.SignupApplication.Companion.dataOf
import xyz.junproject.backend.account.assertNoSecrets
import xyz.junproject.backend.account.assertRejected
import xyz.junproject.backend.progress.LogCapture
import java.time.Duration
import java.time.Instant

/**
 * 어드민 쪽 API `/internal/accounts` — 실제 앱 · 실제 PostgreSQL · 실제 Redis. 구현을 보지 않고 계약과 불변식 I28 · I30 에서 썼다.
 */
@Tag("engine")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AccountAdministrationEngineTest {
    private companion object {
        const val LIMIT = 3
        const val FRIEND = 7001L
        const val OTHER = 7002L
        const val MISSING_ID = 9_000_000_000L
        val ALLOWED_CHANGES = setOf("pending" to "approved", "pending" to "rejected", "rejected" to "approved", "approved" to "suspended", "suspended" to "approved")
        val ACCOUNT_KEYS = setOf("id", "github_id", "github_login", "status", "applied_at", "status_changed_at", "last_login_at", "allowed_by_configuration")
    }

    private val database = SignupDatabase("account_administration_engine")
    private lateinit var application: SignupApplication
    private lateinit var logs: LogCapture

    @BeforeAll
    fun startApplication() {
        database.recreate()
        application = database.application(LOGIN + mapOf("ACCOUNT_PENDING_LIMIT" to "$LIMIT", "ACCOUNT_ADMIN_SECRET" to ADMIN_SECRET))
    }

    @AfterAll fun close() = database.close()
    @BeforeEach fun clear() { database.clear(); logs = LogCapture() }
    @AfterEach fun closeLogs() = logs.close()

    // ── 도우미 ────────────────────────────────────────────

    private fun list(of: SignupApplication = application): Map<String, Any?> = dataOf(of.listAccounts(), "목록")
    @Suppress("UNCHECKED_CAST")
    private fun accountsOf(data: Map<String, Any?>) = data["accounts"] as List<Map<String, Any?>>
    private fun githubIdsOf(accounts: List<Map<String, Any?>>) = accounts.map { (it["github_id"] as Number).toLong() }
    @Suppress("UNCHECKED_CAST")
    private fun changed(response: MockHttpServletResponse): Map<String, Any?> = dataOf(response, "상태 바꾸기").let { data ->
        assertEquals(setOf("account"), data.keys)
        data["account"] as Map<String, Any?>
    }
    private fun linesWith(text: String) = logs.lines.filter { it.contains(text) }
    private fun instantOf(value: Any?): Instant = (value as String).let { assertTrue(it.endsWith("Z"), "UTC 가 아니다: $it"); Instant.parse(it) }

    // ── 비밀값 ────────────────────────────────────────────

    @Test
    fun `I30 비밀값이 없거나 틀리면 계정 표를 읽지도 바꾸지도 않는다`() {
        val id = database.account(FRIEND, "pending")
        val before = database.snapshot()
        // 표를 통째로 잠갔다 — 읽기라도 했다면 여기서 기다리다 넘어간다
        database.whileHolding("LOCK TABLE account, account_session, study_visitor IN ACCESS EXCLUSIVE MODE") {
            listOf(null, "", ADMIN_SECRET.dropLast(1), ADMIN_SECRET + "0", ADMIN_SECRET.reversed()).forEach { secret ->
                listOf<() -> MockHttpServletResponse>({ application.listAccounts(secret) }, { application.changeStatus(id, "pending", "approved", secret) },
                    { application.deleteAccount(id, "pending", secret) }).forEach { request ->
                    val asked = database.later(request)
                    assertError(401, "unauthorized", asked.get(2, java.util.concurrent.TimeUnit.SECONDS), "머리글 $secret")
                }
            }
        }
        assertEquals(before, database.snapshot())
        assertNoSecrets(logs.lines, mapOf("비밀값" to ADMIN_SECRET.dropLast(1), "뒤집은 비밀값" to ADMIN_SECRET.reversed()), "로그")
        assertEquals("approved", changed(application.changeStatus(id, "pending", "approved"))["status"])
    }

    // ── 목록 ─────────────────────────────────────────────

    @Test
    fun `목록은 정해진 칸만 싣고 대기를 오래된 것부터 · 나머지를 최근 신청부터 보인다`() {
        val now = Instant.parse("2026-12-20T03:04:05Z")
        fun at(daysAgo: Long) = now.minus(Duration.ofDays(daysAgo))
        database.account(11, "approved", at(9)); database.account(12, "pending", at(2)); database.account(13, "rejected", at(1), login = null)
        database.account(14, "pending", at(8)); database.account(15, "suspended", at(5)); database.account(OWNER, "approved", at(3))
        database.jdbc.update("UPDATE account SET status_changed_at = ?, last_login_at = ? WHERE github_id = 11", java.sql.Timestamp.from(at(7)), java.sql.Timestamp.from(at(6)))

        val data = list()
        assertEquals(setOf("accounts", "pending_count", "pending_limit", "login_available", "truncated"), data.keys)
        assertEquals(listOf<Any?>(2, LIMIT, true, false), listOf(data["pending_count"], data["pending_limit"], data["login_available"], data["truncated"]))
        val accounts = accountsOf(data)
        assertEquals(listOf(14L, 12L, 13L, OWNER, 15L, 11L), githubIdsOf(accounts))
        accounts.forEach { assertEquals(ACCOUNT_KEYS, it.keys) }

        val approved = accounts.last()
        assertEquals(database.idOf(11), (approved["id"] as Number).toLong())
        assertEquals(listOf<Any?>("person-11", "approved", false), listOf(approved["github_login"], approved["status"], approved["allowed_by_configuration"]))
        assertEquals(listOf(at(9), at(7), at(6)), listOf("applied_at", "status_changed_at", "last_login_at").map { instantOf(approved[it]) })
        val rejected = accounts[2]
        assertEquals(listOf<Any?>(null, null), listOf(rejected["github_login"], rejected["status_changed_at"]))
        assertEquals(rejected["applied_at"], rejected["last_login_at"])
        assertEquals(listOf(OWNER), githubIdsOf(accounts.filter { it["allowed_by_configuration"] == true }))
    }

    @Test
    fun `아무도 없으면 빈 목록이다`() {
        assertEquals(mapOf("accounts" to emptyList<Any>(), "pending_count" to 0, "pending_limit" to LIMIT, "login_available" to true, "truncated" to false), list())
    }

    @Test
    fun `목록의 대기 수는 상한이 세는 것과 같이 허용 목록에 든 사람을 빼고 센다`() {
        listOf(OWNER, CO_OWNER, FRIEND).forEach { database.account(it, "pending") }
        assertEquals(1, list()["pending_count"])
    }

    @Test
    fun `목록은 1000줄까지이고 넘으면 truncated 이며 대기인 사람은 빠지지 않는다`() {
        val oldest = Instant.parse("2025-01-01T00:00:00Z")
        database.account(FRIEND, "pending", oldest)
        database.jdbc.update("INSERT INTO account (github_id, github_login, created_at, last_login_at, status) " +
            "SELECT 100000 + n, 'many-' || n, now() - n * interval '1 minute', now(), 'approved' FROM generate_series(1, 999) n")
        list().let { assertEquals(1000 to false, accountsOf(it).size to it["truncated"]) }
        database.account(OTHER, "rejected", oldest)
        list().let { data ->
            assertEquals(1000 to true, accountsOf(data).size to data["truncated"])
            assertEquals(FRIEND, githubIdsOf(accountsOf(data)).first(), "가장 오래된 대기가 빠졌다")
            assertFalse(OTHER in githubIdsOf(accountsOf(data)))
        }
    }

    @Test
    fun `로그인이 꺼져 있으면 목록이 그 사실을 말한다`() {
        val off = database.application(LOGIN_OFF + mapOf("ACCOUNT_PENDING_LIMIT" to "$LIMIT", "ACCOUNT_ADMIN_SECRET" to ADMIN_SECRET))
        database.account(FRIEND, "pending")
        val data = list(off)
        assertEquals(false to listOf(FRIEND), data["login_available"] to githubIdsOf(accountsOf(data)))
    }

    // ── 바꿈 ─────────────────────────────────────────────

    @Test
    fun `되는 바꿈은 다섯뿐이고 나머지 열하나는 422 이며 아무것도 바꾸지 않는다`() {
        SignupDatabase.STATUSES.forEach { from ->
            SignupDatabase.STATUSES.forEach { to ->
                database.clear()
                val id = database.account(FRIEND, from, Instant.parse("2026-12-20T03:04:05Z"))
                val bystander = database.account(OTHER, from)
                val before = database.snapshot()
                val response = application.changeStatus(id, from, to)
                if (from to to in ALLOWED_CHANGES) {
                    val account = changed(response)
                    assertEquals(ACCOUNT_KEYS, account.keys)
                    assertEquals(listOf<Any?>(to, "person-$FRIEND", false), listOf(account["status"], account["github_login"], account["allowed_by_configuration"]), "$from → $to")
                    assertEquals(id to FRIEND, (account["id"] as Number).toLong() to (account["github_id"] as Number).toLong())
                    assertEquals(Instant.parse("2026-12-20T03:04:05Z"), instantOf(account["applied_at"]))
                    assertTrue(Duration.between(instantOf(account["status_changed_at"]), Instant.now()).abs() < Duration.ofSeconds(30), "$from → $to: ${account["status_changed_at"]}")
                    assertEquals(account, accountsOf(list()).single { it["id"] == account["id"] }, "답과 목록이 다르다")
                    assertEquals(to to from, database.statusOf(FRIEND) to database.statusOf(OTHER), "$from → $to")
                    assertEquals(1, linesWith("account status changed account_id=$id from=$from to=$to").size, logs.lines.toString())
                } else {
                    assertError(422, "transition_not_allowed", response, "$from → $to")
                    assertEquals(before, database.snapshot(), "$from → $to")
                }
                assertTrue(linesWith("account_id=$bystander").isEmpty())
            }
        }
        assertEquals(ALLOWED_CHANGES.size, linesWith("account status changed").size)
    }

    @Test
    fun `거절은 꼴 · 있는지 · 허용 목록 · 바꿈의 짝 · 본 상태의 차례로 본다`() {
        val owner = database.account(OWNER, "pending")
        val friend = database.account(FRIEND, "approved")
        val before = database.snapshot()
        // 꼴이 있는지보다 먼저
        assertError(400, "invalid_request", application.changeStatus(MISSING_ID, "pending", "unknown"))
        assertError(400, "invalid_request", application.deleteAccount(MISSING_ID, "unknown"))
        // 있는지가 바꿈의 짝보다 먼저
        assertError(404, "account_not_found", application.changeStatus(MISSING_ID, "pending", "suspended"))
        assertError(404, "account_not_found", application.changeStatus(MISSING_ID, "pending", "approved"))
        assertError(404, "account_not_found", application.deleteAccount(MISSING_ID, "pending"))
        // 허용 목록이 바꿈의 짝과 본 상태보다 먼저
        assertError(409, "allowed_by_configuration", application.changeStatus(owner, "pending", "suspended"))
        assertError(409, "allowed_by_configuration", application.changeStatus(owner, "approved", "suspended"))
        assertError(409, "allowed_by_configuration", application.changeStatus(owner, "pending", "approved"))
        assertError(409, "allowed_by_configuration", application.deleteAccount(owner, "pending"))
        assertError(409, "allowed_by_configuration", application.deleteAccount(owner, "approved"))
        // 바꿈의 짝이 본 상태보다 먼저
        assertError(422, "transition_not_allowed", application.changeStatus(friend, "pending", "suspended"))
        assertError(409, "status_changed", application.changeStatus(friend, "pending", "approved"))
        assertError(409, "status_changed", application.changeStatus(friend, "suspended", "approved"))
        (SignupDatabase.STATUSES - "approved").forEach { assertError(409, "status_changed", application.deleteAccount(friend, it), it) }
        assertEquals(before, database.snapshot())
        assertTrue(linesWith("account status changed").isEmpty() && linesWith("account deleted").isEmpty(), "하지 않은 일의 로그가 있다")
    }

    @Test
    fun `같은 사람을 동시에 승인하고 거절하면 하나만 되고 진 쪽은 status_changed 이다`() {
        repeat(5) { round ->
            database.clear()
            val id = database.account(FRIEND, "pending")
            val asked = database.whileHoldingAccount(FRIEND) {
                listOf("approved", "rejected").map { to -> to to database.later { application.changeStatus(id, "pending", to) } }.also { database.rows.awaitBlocked(2) }
            }.map { (to, answer) -> to to database.resultOf(answer) }
            val (won, lost) = asked.partition { it.second.status == 200 }
            assertEquals(1 to 1, won.size to lost.size, "($round) ${asked.map { it.second.contentAsString }}")
            assertError(409, "status_changed", lost.single().second, "($round)")
            assertEquals(won.single().first, database.statusOf(FRIEND), "($round)")
            assertEquals(won.single().first, changed(won.single().second)["status"], "($round)")
        }
        assertEquals(5, linesWith("account status changed").size)
    }

    // ── 승인 · 정지 · 풀기가 로그인에 닿는다 ─────────────────────

    @Test
    fun `신청한 사람은 승인된 뒤에만 로그인되고 그때 익명 기록이 합쳐진다`() {
        val visitor = database.anonymous()
        val browser = application.browser(visitor)
        assertRejected("pending", browser.loginAs(FRIEND))
        val id = database.idOf(FRIEND)
        changed(application.changeStatus(id, "pending", "rejected"))
        assertRejected("not_allowed", browser.loginAs(FRIEND))
        changed(application.changeStatus(id, "rejected", "approved"))
        val session = browser.signIn(FRIEND)
        assertEquals(1, application.attemptsSeenBy(session))
        assertEquals(id, database.idOf(FRIEND))
    }

    @Test
    fun `I28 정지하면 모든 기기의 세션이 지워지고 풀어도 옛 세션은 듣지 않으며 다시 로그인하면 기록이 보인다`() {
        val id = database.account(FRIEND, "approved")
        val devices = List(2) { application.browser(database.anonymous("cs/os/device-$it")).signIn(FRIEND) }
        database.fillEveryTable(database.visitorIdOf(FRIEND), "cs/os/filled")
        val other = database.member(application, OTHER, database.anonymous())
        val seen = application.attemptsSeenBy(devices[0])
        val records = database.rows.recordContents() to database.rows.attemptContents()

        changed(application.changeStatus(id, "approved", "suspended"))
        assertEquals(0 to 1, database.sessionsOf(FRIEND) to database.sessionsOf(OTHER))
        devices.forEach { assertEquals(false to 0, application.signedIn(it) to application.attemptsSeenBy(it)) }
        assertRejected("not_allowed", application.browser().loginAs(FRIEND))
        assertEquals(records, database.rows.recordContents() to database.rows.attemptContents(), "정지가 기록을 바꿨다")

        changed(application.changeStatus(id, "suspended", "approved"))
        devices.forEach { assertEquals(false to 0, application.signedIn(it) to application.attemptsSeenBy(it), "풀자 옛 세션이 되살아났다") }
        assertEquals(seen, application.attemptsSeenBy(application.browser().signIn(FRIEND)))
        assertEquals(true, application.signedIn(other), "남의 세션이 끝났다")
    }

    @Test
    fun `I28 로그인과 정지가 겹쳐도 정지된 뒤에 남는 세션이 없다`() {
        repeat(5) { round ->
            database.clear()
            val id = database.account(FRIEND, "approved")
            val browser = application.browser(database.anonymous()).start()
            val (login, suspension) = database.whileHoldingAccount(FRIEND) {
                val work = listOf<() -> MockHttpServletResponse>({ browser.callback("code-$FRIEND") }, { application.changeStatus(id, "approved", "suspended") })
                val order = if (round % 2 == 0) work else work.reversed()
                val asked = order.mapIndexed { index, request -> database.later(request).also { database.rows.awaitBlocked(index + 1) } }
                if (round % 2 == 0) asked[0] to asked[1] else asked[1] to asked[0]
            }
            changed(database.resultOf(suspension))
            assertTrue(AccountBed.resultOf(database.resultOf(login)) in setOf("ok", "not_allowed"), "($round)")
            assertEquals(0, database.sessionsOf(FRIEND), "($round) 정지한 계정에 세션이 남았다")
            assertEquals("suspended", database.statusOf(FRIEND), "($round)")
        }
    }

    // ── 삭제 ─────────────────────────────────────────────

    @Test
    fun `삭제는 상태가 무엇이든 그 사람의 모든 줄을 지우고 남의 줄은 글자까지 그대로 둔다`() {
        SignupDatabase.STATUSES.forEach { status ->
            database.clear()
            database.member(application, OTHER, database.anonymous())
            database.fillEveryTable(database.visitorIdOf(OTHER), "cs/os/filled")
            database.anonymous()
            val others = database.snapshot()

            val session = database.member(application, FRIEND, database.anonymous())
            database.fillEveryTable(database.visitorIdOf(FRIEND), "cs/os/filled")
            database.setStatus(FRIEND, status)
            val id = database.idOf(FRIEND)
            assertEquals(mapOf<String, Any?>("deleted" to true), dataOf(application.deleteAccount(id, status), status))
            assertEquals(others, database.snapshot(), status)
            assertEquals(false, application.signedIn(session), status)
            assertEquals(1, linesWith("account deleted account_id=$id by=admin").size, logs.lines.toString())
            assertError(404, "account_not_found", application.deleteAccount(id, status), "두 번째 삭제")
        }
        // 지운 사람은 다시 신청한다
        assertRejected("pending", application.browser().loginAs(FRIEND))
    }

    // ── 실패와 로그 ────────────────────────────────────────

    @Test
    fun `DB 가 실패하면 셋 다 503 이고 아무것도 바뀌지 않는다`() {
        val id = database.account(FRIEND, "approved")
        val before = database.snapshot()
        database.jdbc.execute("ALTER TABLE account RENAME TO account_hidden")
        try {
            assertError(503, "storage_unavailable", application.listAccounts())
            assertError(503, "storage_unavailable", application.changeStatus(id, "approved", "suspended"))
            assertError(503, "storage_unavailable", application.deleteAccount(id, "approved"))
        } finally {
            database.jdbc.execute("ALTER TABLE account_hidden RENAME TO account")
        }
        assertEquals(before, database.snapshot())
    }

    @Test
    fun `정지가 세션을 지우다 실패하면 상태도 그대로다`() {
        val session = database.member(application, FRIEND)
        val before = database.snapshot()
        database.jdbc.execute("CREATE FUNCTION keep_session() RETURNS trigger LANGUAGE plpgsql AS \$\$ BEGIN RAISE EXCEPTION 'SQL-TEXT-MARKER'; END \$\$")
        database.jdbc.execute("CREATE TRIGGER keep_session BEFORE DELETE ON account_session FOR EACH ROW EXECUTE FUNCTION keep_session()")
        try {
            assertError(503, "storage_unavailable", application.changeStatus(database.idOf(FRIEND), "approved", "suspended"))
        } finally {
            database.jdbc.execute("DROP TRIGGER keep_session ON account_session")
            database.jdbc.execute("DROP FUNCTION keep_session()")
        }
        assertEquals(before, database.snapshot())
        assertEquals(true, application.signedIn(session))
        assertTrue(linesWith("account status changed").isEmpty())
        assertNoSecrets(logs.lines, mapOf("SQL 의 글" to "SQL-TEXT-MARKER"), "로그")
    }

    @Test
    fun `신청부터 삭제까지의 로그에 이름도 비밀값도 토큰도 없다`() {
        FakeGitHub().use { github ->
            github.userAnswer = { github.send(it, 200, """{"id":$FRIEND,"login":"NAME-MARKER-friend"}""") }
            val real = database.application(LOGIN + mapOf("ACCOUNT_PENDING_LIMIT" to "$LIMIT", "ACCOUNT_ADMIN_SECRET" to ADMIN_SECRET),
                { code, verifier -> github.client(Duration.ofSeconds(20)).identify(code, verifier) })
            logs.close(); logs = LogCapture()         // 앱이 뜨며 로그의 설정을 다시 읽었을 수 있다
            val code = "CODE-MARKER-0123456789"
            val visitor = database.anonymous()
            val browser = real.browser(visitor)
            assertRejected("pending", browser.start().callback(code))
            val id = database.idOf(FRIEND)
            changed(real.changeStatus(id, "pending", "approved"))
            assertEquals("ok", AccountBed.resultOf(browser.start().callback(code)))
            val session = browser.visitor!!
            assertError(401, "unauthorized", real.changeStatus(id, "approved", "suspended", "WRONG-MARKER-0123456789abcdef0123"))
            changed(real.changeStatus(id, "approved", "suspended"))
            dataOf(real.deleteAccount(id, "suspended"))

            val lines = logs.lines
            listOf("account application received pending=1", "account status changed account_id=$id from=pending to=approved",
                "account status changed account_id=$id from=approved to=suspended", "account deleted account_id=$id by=admin").forEach { expected ->
                assertEquals(1, lines.count { it.contains(expected) }, "$expected: $lines")
            }
            val secrets = mapOf("GitHub 이름" to "NAME-MARKER-friend", "어드민의 비밀값" to ADMIN_SECRET, "틀린 비밀값" to "WRONG-MARKER", "GitHub 토큰" to FakeGitHub.ACCESS_TOKEN,
                "client secret" to FakeGitHub.CLIENT_SECRET, "서명 열쇠" to AccountBed.LOGIN_SECRET, "code" to code, "익명 토큰" to visitor.value, "세션 토큰" to session.value)
            assertNoSecrets(lines, secrets, "로그")
            assertNoSecrets(database.redis.opsForStream<String, String>().range("logs", org.springframework.data.domain.Range.unbounded()).orEmpty().map { it.value.toString() }, secrets, "로그 흐름")
        }
    }
}
