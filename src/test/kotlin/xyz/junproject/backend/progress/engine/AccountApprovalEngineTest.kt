package xyz.junproject.backend.progress.engine

import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.dao.DataAccessException
import org.springframework.dao.DataAccessResourceFailureException
import org.springframework.jdbc.core.JdbcTemplate
import xyz.junproject.backend.progress.domain.AccountStatus
import xyz.junproject.backend.progress.domain.AccountStatus.APPROVED
import xyz.junproject.backend.progress.domain.AccountStatus.PENDING
import xyz.junproject.backend.progress.domain.AccountStatus.REJECTED
import xyz.junproject.backend.progress.domain.AccountStatus.SUSPENDED
import xyz.junproject.backend.progress.engine.AccountEngineRows.Companion.NOW
import xyz.junproject.backend.progress.engine.AccountEngineRows.Companion.TODAY
import xyz.junproject.backend.progress.engine.AccountEngineRows.Companion.TOPIC
import xyz.junproject.backend.progress.engine.AccountEngineRows.Companion.hashOf
import xyz.junproject.backend.progress.infra.AccountTransactionStage
import xyz.junproject.backend.progress.infra.ProgressStore
import xyz.junproject.backend.progress.usecase.AccountApplication
import xyz.junproject.backend.progress.usecase.AccountEdit
import xyz.junproject.backend.progress.usecase.AccountLogin
import xyz.junproject.backend.progress.usecase.AccountMergeResult
import xyz.junproject.backend.progress.usecase.AccountRefusal
import xyz.junproject.backend.progress.usecase.AccountSessions
import java.sql.Connection
import java.time.Duration
import java.util.concurrent.Callable
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

/** 실제 PostgreSQL — 가입 신청의 상한 · 합치기 안의 재확인 · 정지 · 탈퇴와 삭제 · 이미 있는 표에 칸 더하기 */
@Tag("engine")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AccountApprovalEngineTest {
    private companion object {
        const val OWNER = 1L
        const val MEMBER = 7L
        /** 설정의 허용 목록에는 주인만 있다 */
        val SESSIONS = AccountSessions(setOf(OWNER))
    }

    private val schema = "account_approval_engine"
    private val administration = EngineSupport.administration(size = 2)
    private val administrationJdbc = JdbcTemplate(administration)
    private val pool = EngineSupport.schemaPool(schema, size = 16)
    private val jdbc = JdbcTemplate(pool)
    @Volatile private var atMergeStage: (AccountTransactionStage) -> Unit = {}
    @Volatile private var atDeleteStage: (AccountTransactionStage) -> Unit = {}
    private val store = ProgressStore(jdbc, mergeHook = { atMergeStage(it) }, deleteHook = { atDeleteStage(it) })
    private val rows = AccountEngineRows(jdbc, store, administrationJdbc)
    private val threads = Executors.newCachedThreadPool()
    private val browserHash = hashOf("b")

    @BeforeEach
    fun reset() {
        atMergeStage = {}
        atDeleteStage = {}
        EngineSupport.recreateSchema(administrationJdbc, schema)
        store.createSchema()
    }

    @AfterAll
    fun close() {
        threads.shutdownNow()
        administrationJdbc.execute("DROP SCHEMA IF EXISTS $schema CASCADE")
        pool.close()
        administration.close()
    }

    // ── 도우미 ────────────────────────────────────────────

    private fun <T> later(work: () -> T): Future<T> = threads.submit(Callable { work() })
    private fun <T> Future<T>.result(): T = get(30, TimeUnit.SECONDS)

    /** 커밋하지 않은 트랜잭션을 열어 두고 [work] 를 부른다 */
    private fun <T> withOpenTransaction(work: (Connection) -> T): T = pool.connection.use { connection ->
        connection.autoCommit = false
        try { work(connection) } finally { connection.rollback(); connection.autoCommit = true }
    }

    private fun Connection.run(sql: String) = createStatement().use { it.executeUpdate(sql) }

    private fun account(githubId: Long, status: AccountStatus, minute: Long = 0): Long = jdbc.queryForObject(
        "INSERT INTO account (github_id, github_login, created_at, last_login_at, status) VALUES (?, 'member', ?, ?, ?) RETURNING id",
        Long::class.java, githubId, AccountEngineRows.at(minute), AccountEngineRows.at(minute), status.word)!!

    private fun apply(githubId: Long, limit: Int, login: String? = "member") = store.applyForAccount(githubId, login, NOW, limit, SESSIONS)

    private fun login(githubId: Long, session: String, anonymousHash: String? = null): AccountMergeResult? =
        store.mergeIntoAccount(AccountLogin(githubId, "renamed", anonymousHash, null, session, NOW.plus(Duration.ofDays(31)), NOW, TODAY), SESSIONS)

    private fun change(accountId: Long, to: AccountStatus) = store.changeAccountStatus(accountId, to, NOW) { null }

    private fun applications() = rows.count("SELECT count(*) FROM account")

    // ── 표 ───────────────────────────────────────────────

    @Test
    fun `칸이 없던 표에 칸을 더하면 있던 줄은 신청이 되고 옛 코드의 넣기도 신청으로 남는다`() {
        jdbc.execute("ALTER TABLE account DROP COLUMN status, DROP COLUMN status_changed_at")
        val oldCodeInsert = "INSERT INTO account (github_id, github_login, created_at, last_login_at) VALUES (?, 'old', now(), now()) ON CONFLICT (github_id) DO UPDATE " +
            "SET github_login = EXCLUDED.github_login, last_login_at = EXCLUDED.last_login_at"
        jdbc.update(oldCodeInsert, OWNER)
        repeat(2) { ProgressStore(jdbc).createSchema() }
        jdbc.update(oldCodeInsert, OWNER); jdbc.update(oldCodeInsert, MEMBER)
        assertEquals(listOf("pending", "pending"), jdbc.queryForList("SELECT status FROM account", String::class.java))
        assertEquals(0, rows.count("SELECT count(status_changed_at) FROM account"))
        assertThrows(DataAccessException::class.java) { jdbc.update("UPDATE account SET status = 'gone'") }
        assertNotNull(login(OWNER, "owner"))
        assertNull(login(MEMBER, "member"))
    }

    @Test
    fun `칸이 있으면 표 준비는 계정 줄을 쥔 합치기를 기다리지 않는다`() {
        rows.visitor(browserHash).also { rows.attempt(it, TOPIC, 1, 1) }
        login(OWNER, "first")
        atMergeStage = { stage -> if (stage == AccountTransactionStage.AFTER_FIRST_LOCK) later { ProgressStore(jdbc).createSchema() }.get(3, TimeUnit.SECONDS) }
        assertEquals(1, login(OWNER, "second", browserHash)!!.moved["quiz_attempt"])
    }

    @Test
    fun `칸을 더하려다 계정 줄에 막히면 곧 실패하고 다음 사용이 다시 더한다`() {
        jdbc.execute("ALTER TABLE account DROP COLUMN status, DROP COLUMN status_changed_at")
        jdbc.update("INSERT INTO account (github_id, created_at, last_login_at) VALUES ($MEMBER, now(), now())")
        val starting = ProgressStore(jdbc)
        withOpenTransaction { connection ->
            connection.run("UPDATE account SET github_login = 'busy'")
            val preparation = later { runCatching { starting.createSchema() }.exceptionOrNull() }
            assertTrue(preparation.get(3, TimeUnit.SECONDS) is DataAccessException, "막혔는데 준비된 것으로 넘어갔다")
            assertThrows(DataAccessException::class.java) { starting.listAccounts(10, SESSIONS) }
        }
        assertEquals(listOf(PENDING), starting.listAccounts(10, SESSIONS).accounts.map { it.status })
    }

    @Test
    fun `깃 기록의 표가 없을 때 로그인과 표 준비가 겹쳐도 둘 다 성공한다`() {
        rows.visitor(browserHash).also { rows.attempt(it, TOPIC, 1, 1) }
        login(OWNER, "first")
        jdbc.execute("DROP TABLE git_record")
        lateinit var preparation: Future<Throwable?>
        atMergeStage = { stage ->
            if (stage == AccountTransactionStage.AFTER_FIRST_LOCK) {
                preparation = later { runCatching { ProgressStore(jdbc).createSchema() }.exceptionOrNull() }
                rows.awaitBlocked()
            }
        }
        assertEquals(1, login(OWNER, "second", browserHash)!!.moved["quiz_attempt"])
        assertNull(preparation.result())
        assertEquals(0, rows.count("SELECT count(*) FROM git_record"))
    }

    @Test
    fun `깃 기록의 표가 없을 때 계정 지우기의 도중에 표 준비가 시작돼도 둘 다 성공한다`() {
        val member = fullMember()
        jdbc.execute("DROP TABLE git_record")
        lateinit var preparation: Future<Throwable?>
        withOpenTransaction { connection ->
            connection.createStatement().use { it.executeQuery("SELECT id FROM account WHERE id = $member FOR UPDATE").close() }
            connection.run("DELETE FROM study_visitor WHERE account_id = $member")
            preparation = later { runCatching { ProgressStore(jdbc).createSchema() }.exceptionOrNull() }
            rows.awaitBlocked()
            assertEquals(1, connection.run("DELETE FROM account WHERE id = $member"))
            connection.commit()
        }
        assertNull(preparation.result())
        assertEquals(0, rows.count("SELECT count(*) FROM git_record"))
        assertEquals(0, rows.count("SELECT count(*) FROM account WHERE id = $member"))
    }

    @Test
    fun `깃 기록의 표를 만들려다 계정 줄에 막히면 곧 실패하고 다음 사용이 다시 만든다`() {
        account(MEMBER, APPROVED)
        jdbc.execute("DROP TABLE git_record")
        val starting = ProgressStore(jdbc)
        withOpenTransaction { connection ->
            connection.run("UPDATE account SET github_login = 'busy'")
            val preparation = later { runCatching { starting.createSchema() }.exceptionOrNull() }
            assertTrue(preparation.get(3, TimeUnit.SECONDS) is DataAccessException, "막혔는데 준비된 것으로 넘어갔다")
        }
        assertEquals(1, starting.listAccounts(10, SESSIONS).accounts.size)
        assertEquals(0, rows.count("SELECT count(*) FROM git_record"))
    }

    // ── 신청 ─────────────────────────────────────────────

    @Test
    fun `신청은 상한까지만 줄이 되고 허용 목록의 계정과 대기가 아닌 줄은 세지 않는다`() {
        account(OWNER, PENDING); account(101, APPROVED); account(102, REJECTED); account(103, SUSPENDED)
        assertEquals(AccountApplication.Received(1), apply(MEMBER, limit = 2))
        assertEquals(AccountApplication.Received(2), apply(8, limit = 2, login = null))
        assertEquals(AccountApplication.NotReceived, apply(9, limit = 2))
        assertEquals(AccountApplication.NotReceived, apply(9, limit = 0))
        assertEquals(6, applications())
        val listing = store.listAccounts(10, SESSIONS)
        assertEquals(2, listing.pendingCount)
        val applied = listing.accounts.single { it.githubId == MEMBER }
        assertEquals(listOf(PENDING, NOW, NOW, null), listOf(applied.status, applied.appliedAt, applied.lastLoginAt, applied.statusChangedAt))
    }

    @Test
    fun `이미 있는 줄은 상한과 무관하게 그 상태이고 신청의 이름만 새로 적는다`() {
        AccountStatus.entries.forEachIndexed { index, status -> account(100L + index, status) }
        val before = rows.snapshot().getValue("account")
        AccountStatus.entries.forEachIndexed { index, status -> assertEquals(AccountApplication.Known(status), apply(100L + index, limit = 0, login = "renamed")) }
        assertEquals(AccountApplication.Known(PENDING), apply(100, limit = 0, login = null), "이름의 꼴이 틀리면 전의 이름을 둔다")
        assertEquals(before.map { if (it!!.contains("pending")) it.replace("member", "renamed") else it }.toSet(), rows.snapshot().getValue("account").toSet())
    }

    @Test
    fun `한꺼번에 신청해도 상한을 넘지 않고 같은 사람은 한 줄이다`() {
        val people = 12
        val barrier = CyclicBarrier(people)
        val outcomes = (1..people).map { person -> later { barrier.await(30, TimeUnit.SECONDS); apply(200L + person, limit = 3) } }.map { it.result() }
        assertEquals(setOf(1, 2, 3), outcomes.filterIsInstance<AccountApplication.Received>().map { it.pendingCount }.toSet())
        assertEquals(3, applications())

        jdbc.update("DELETE FROM account")
        val same = List(people) { later { barrier.await(30, TimeUnit.SECONDS); apply(MEMBER, limit = 3) } }.map { it.result() }
        assertEquals(1, same.count { it is AccountApplication.Received })
        assertEquals(people - 1, same.count { it == AccountApplication.Known(PENDING) })
        assertEquals(1, applications())
    }

    @Test
    fun `아직 끝나지 않은 신청이 있으면 그 끝을 기다려 센다`() {
        withOpenTransaction { connection ->
            connection.prepareStatement("SELECT pg_advisory_xact_lock(${ProgressStore.APPLICATION_LOCK})").use { it.executeQuery().close() }
            connection.run("INSERT INTO account (github_id, created_at, last_login_at) VALUES (300, now(), now())")
            val second = later { apply(MEMBER, limit = 1) }
            rows.awaitBlocked()
            connection.commit()
            assertEquals(AccountApplication.NotReceived, second.result())
        }
        assertEquals(1, applications())
    }

    // ── 합치기 안의 재확인 ───────────────────────────────────

    @Test
    fun `승인된 계정만 합쳐지고 다른 상태나 없는 줄이면 아무것도 바뀌지 않는다`() {
        rows.visitor(browserHash).also { rows.attempt(it, TOPIC, 1, 1) }
        listOf(PENDING, REJECTED, SUSPENDED).forEachIndexed { index, status -> account(100L + index, status) }
        val before = rows.snapshot()
        listOf(100L, 101L, 102L, 999L).forEach { assertNull(login(it, "session", browserHash), "$it") }
        assertEquals(before, rows.snapshot())

        account(MEMBER, APPROVED)
        assertTrue(login(MEMBER, "approved", browserHash)!!.adopted)
        assertEquals(APPROVED, store.findSessionVisitor("approved", NOW)!!.status)
        assertNotNull(login(OWNER, "owner"), "허용 목록의 계정은 줄이 없어도 들어온다")
    }

    @Test
    fun `합치기가 계정 줄을 기다리는 사이 정지되거나 지워지면 아무것도 바뀌지 않는다`() {
        listOf("UPDATE account SET status = 'suspended'", "DELETE FROM account").forEach { sql ->
            reset()
            account(MEMBER, APPROVED)
            rows.visitor(browserHash).also { rows.attempt(it, TOPIC, 1, 1) }
            val (merged, committed) = withOpenTransaction { connection ->
                connection.run(sql)
                val merge = later { login(MEMBER, "late", browserHash) }
                rows.awaitBlocked()
                connection.commit()
                val afterCommit = rows.snapshot()
                merge.result() to afterCommit
            }
            assertNull(merged, sql)
            assertEquals(committed, rows.snapshot(), sql)
            assertNotNull(store.findVisitor(browserHash), "브라우저의 익명 기록이 사라졌다")
            assertEquals(0, rows.count("SELECT count(*) FROM account_session"))
        }
    }

    // ── 정지 ─────────────────────────────────────────────

    @Test
    fun `정지하면 그 계정의 세션만 모두 사라지고 풀어도 옛 세션은 듣지 않으며 기록은 남는다`() {
        val member = account(MEMBER, APPROVED); account(8, APPROVED)
        rows.visitor(browserHash).also { rows.attempt(it, TOPIC, 1, 1) }
        val owner = login(MEMBER, "phone", browserHash)!!.visitorId
        login(MEMBER, "laptop"); login(8, "other")

        val suspended = change(member, SUSPENDED) as AccountEdit.Done
        assertEquals(listOf(SUSPENDED, NOW), listOf(suspended.account.status, suspended.account.statusChangedAt))
        assertEquals(listOf("other"), jdbc.queryForList("SELECT token_hash FROM account_session", String::class.java))
        change(member, APPROVED)
        listOf("phone", "laptop").forEach { assertNull(store.findSessionVisitor(it, NOW), it) }
        assertEquals(owner, login(MEMBER, "again")!!.visitorId)
        assertEquals(1, store.countAttempts(owner))
        change(8, APPROVED)
        assertNotNull(store.findSessionVisitor("other", NOW), "정지가 아닌 바꿈이 세션을 지웠다")
    }

    @Test
    fun `허용 목록에서 빠진 대기를 거절하면 세션이 사라져 나중에 승인해도 옛 세션은 듣지 않는다`() {
        login(OWNER, "listed")
        val dropped = jdbc.queryForObject("SELECT id FROM account WHERE github_id = $OWNER AND status = 'pending'", Long::class.java)!!
        change(dropped, REJECTED)
        assertEquals(0, rows.count("SELECT count(*) FROM account_session"))
        change(dropped, APPROVED)
        assertNull(store.findSessionVisitor("listed", NOW))
        assertEquals(1, rows.count("SELECT count(*) FROM study_visitor WHERE account_id = $dropped"), "거절이 기록을 지웠다")
    }

    @Test
    fun `합치는 중에 온 정지는 방금 만든 세션까지 지운다`() {
        val member = account(MEMBER, APPROVED)
        lateinit var suspension: Future<AccountEdit>
        atMergeStage = { stage -> if (stage == AccountTransactionStage.BEFORE_COMMIT) { suspension = later { change(member, SUSPENDED) }; rows.awaitBlocked() } }
        assertNotNull(login(MEMBER, "just-made"))
        assertTrue(suspension.result() is AccountEdit.Done)
        assertNull(store.findSessionVisitor("just-made", NOW))
    }

    @Test
    fun `함께 온 두 바꾸기 가운데 뒤의 것은 앞의 결과를 보고 거절된다`() {
        val member = account(MEMBER, PENDING)
        withOpenTransaction { connection ->
            connection.run("UPDATE account SET status = 'rejected'")
            val second = later { store.changeAccountStatus(member, APPROVED, NOW) { if (it.status == PENDING) null else AccountRefusal.STATUS_CHANGED } }
            rows.awaitBlocked()
            connection.commit()
            assertEquals(AccountEdit.Refused(AccountRefusal.STATUS_CHANGED), second.result())
        }
        assertEquals("rejected", jdbc.queryForObject("SELECT status FROM account", String::class.java))
        assertEquals(AccountEdit.Refused(AccountRefusal.NOT_FOUND), change(member + 1, APPROVED))
    }

    // ── 탈퇴 · 삭제 ───────────────────────────────────────

    /** 모든 갈래의 기록을 가진 계정(세션 `mine` · `laptop`)과 남의 것 */
    private fun fullMember(): Long {
        val member = account(MEMBER, APPROVED); account(8, APPROVED)
        val browser = rows.visitor(browserHash)
        rows.learnAttempt(browser, TOPIC, 1, 1).also { rows.grade(it, 2); rows.opinion(it, 2); rows.check(it, "claude", 1, 2) }
        rows.reviewAttempt(browser, TOPIC, 2, 1); rows.reading(browser, TOPIC, true, 1); rows.prediction(browser, TOPIC, "s1", 1); rows.contrast(browser, TOPIC, "s1", 1)
        rows.hint(browser, TOPIC, 1, 1, 1); rows.connection(browser, TOPIC, 1, 1); rows.report(browser, TOPIC, "study_done", "v1", 1)
        login(MEMBER, "mine", browserHash); login(MEMBER, "laptop")
        login(8, "other", hashOf("c").also { hash -> rows.attempt(rows.visitor(hash), TOPIC, 1, 1) })
        rows.attempt(rows.visitor(hashOf("n")), TOPIC, 1, 1)
        AccountEngineRows.ALL_TABLES.forEach { assertTrue(rows.count("SELECT count(*) FROM $it") > 0, "준비: $it 이 비었다") }
        return member
    }

    @Test
    fun `탈퇴와 삭제는 그 계정의 것을 모든 표에서 지우고 남의 것은 그대로 둔다`() {
        listOf<(Long) -> Unit>({ assertTrue(store.withdrawAccount(it, "mine")) }, { assertTrue(store.deleteAccount(it) { null } is AccountEdit.Done) }).forEach { remove ->
            reset()
            val member = fullMember()
            remove(member)
            assertEquals(listOf(8L), jdbc.queryForList("SELECT github_id FROM account", Long::class.java))
            assertEquals(listOf("other"), jdbc.queryForList("SELECT token_hash FROM account_session", String::class.java))
            assertEquals(2, rows.count("SELECT count(*) FROM study_visitor"))
            assertEquals(2, rows.count("SELECT count(*) FROM quiz_attempt"))
            (AccountEngineRows.ALL_TABLES - setOf("account", "account_session", "study_visitor", "quiz_attempt")).forEach { assertEquals(0, rows.count("SELECT count(*) FROM $it"), it) }
        }
    }

    @Test
    fun `지우는 도중에 깨지면 아무것도 지워지지 않는다`() {
        val member = fullMember()
        val before = rows.snapshot()
        atDeleteStage = { if (it == AccountTransactionStage.BEFORE_COMMIT) throw DataAccessResourceFailureException("여기서 깨진다") }
        assertThrows(DataAccessException::class.java) { store.withdrawAccount(member, "mine") }
        assertThrows(DataAccessException::class.java) { store.deleteAccount(member) { null } }
        assertEquals(before, rows.snapshot())
    }

    @Test
    fun `탈퇴를 누른 사이 정지되면 지우지 않는다`() {
        val member = fullMember()
        withOpenTransaction { connection ->
            connection.run("UPDATE account SET status = 'suspended' WHERE id = $member")
            connection.run("DELETE FROM account_session WHERE account_id = $member")
            val withdrawal = later { store.withdrawAccount(member, "mine") }
            rows.awaitBlocked()
            connection.commit()
            assertFalse(withdrawal.result(), "정지된 계정의 줄이 사라져 다시 신청할 수 있게 된다")
        }
        assertEquals("suspended", jdbc.queryForObject("SELECT status FROM account WHERE id = $member", String::class.java))
        assertFalse(store.withdrawAccount(member, "other"), "남의 세션으로 지웠다")
    }

    @Test
    fun `탈퇴는 계정 줄에서 기다리는 동안 방문자 줄을 쥐지 않고 합치기와 교착하지 않는다`() {
        val member = fullMember()
        val target = jdbc.queryForObject("SELECT id FROM study_visitor WHERE account_id = $member", Long::class.java)!!
        lateinit var withdrawal: Future<Boolean>
        var ownerWasFree = false
        atMergeStage = { stage ->
            if (stage == AccountTransactionStage.AFTER_FIRST_LOCK) {
                withdrawal = later { store.withdrawAccount(member, "mine") }
                rows.awaitBlocked()
                ownerWasFree = try { administrationJdbc.queryForList("SELECT 1 FROM $schema.study_visitor WHERE id = $target FOR UPDATE NOWAIT"); true } catch (_: DataAccessException) { false }
            }
        }
        assertNotNull(login(MEMBER, "tablet"))
        assertTrue(withdrawal.result())
        assertTrue(ownerWasFree)
        assertEquals(0, rows.count("SELECT count(*) FROM account WHERE id = $member"))
        assertEquals(0, rows.count("SELECT count(*) FROM study_visitor WHERE id = $target"))
    }

    // ── 목록 ─────────────────────────────────────────────

    @Test
    fun `목록은 신청이 오래된 것부터 먼저이고 나머지는 최근 것부터이며 넘친 것을 알린다`() {
        account(1, APPROVED, 1); account(2, PENDING, 5); account(3, REJECTED, 9); account(4, PENDING, 2); account(5, SUSPENDED, 4)
        val whole = store.listAccounts(5, SESSIONS)
        assertEquals(listOf(4L, 2L, 3L, 5L, 1L), whole.accounts.map { it.githubId })
        assertFalse(whole.truncated)
        val part = store.listAccounts(4, SESSIONS)
        assertEquals(listOf(4L, 2L, 3L, 5L), part.accounts.map { it.githubId })
        assertTrue(part.truncated)
    }
}
