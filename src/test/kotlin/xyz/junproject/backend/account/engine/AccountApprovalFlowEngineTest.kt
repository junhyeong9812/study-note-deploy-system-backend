package xyz.junproject.backend.account.engine

import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.mock.web.MockHttpServletResponse
import xyz.junproject.backend.account.AccountBed
import xyz.junproject.backend.account.SignupApplication
import xyz.junproject.backend.account.SignupApplication.Companion.ADMIN_SECRET
import xyz.junproject.backend.account.SignupApplication.Companion.LOGIN
import xyz.junproject.backend.account.SignupApplication.Companion.OWNER
import xyz.junproject.backend.account.SignupApplication.Companion.assertError
import xyz.junproject.backend.account.SignupApplication.Companion.dataOf
import xyz.junproject.backend.progress.infra.ProgressStore

/** 실제 앱 — 주인이 누구인지 모를 때의 어드민 쪽 API · 신청한 사람의 로그인과 겹친 승인 · 거절 · 삭제 */
@Tag("engine")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AccountApprovalFlowEngineTest {
    private companion object {
        const val FRIEND = 7001L
        val SETTINGS = LOGIN + mapOf("ACCOUNT_PENDING_LIMIT" to "3", "ACCOUNT_ADMIN_SECRET" to ADMIN_SECRET)
    }

    private val database = SignupDatabase("account_approval_flow_engine")
    private lateinit var application: SignupApplication

    @BeforeAll
    fun startApplication() {
        database.recreate()
        application = database.application(SETTINGS)
    }

    @AfterAll fun close() = database.close()
    @BeforeEach fun clear() = database.clear()

    // ── 허용 목록을 쓸 수 없을 때 ─────────────────────────────

    @Test
    fun `허용 목록이 비었거나 꼴이 틀리면 누구도 바꾸거나 지우지 못하고 목록은 읽힌다`() {
        listOf("", "$OWNER,octo").forEach { allowed ->
            val unknowing = database.application(SETTINGS + ("ACCOUNT_ALLOWED_GITHUB_IDS" to allowed))
            database.clear()
            val owner = database.account(OWNER, "pending")
            val friend = database.account(FRIEND, "approved")
            database.anonymous()
            val before = database.snapshot()

            val listing = dataOf(unknowing.listAccounts(), "'$allowed'")
            assertEquals(listOf(true, true), (listing["accounts"] as List<*>).map { (it as Map<*, *>)["allowed_by_configuration"] }, "'$allowed'")
            assertEquals(listOf(1, false), listOf(listing["pending_count"], listing["login_available"]), "'$allowed'")
            listOf(unknowing.changeStatus(owner, "pending", "rejected"), unknowing.deleteAccount(owner, "pending"),
                unknowing.changeStatus(friend, "approved", "suspended"), unknowing.deleteAccount(friend, "approved"))
                .forEachIndexed { index, response -> assertError(409, "allowed_by_configuration", response, "'$allowed' $index") }
            assertError(404, "account_not_found", unknowing.deleteAccount(friend + 1_000, "approved"), "'$allowed'")
            assertError(401, "unauthorized", unknowing.deleteAccount(owner, "pending", secret = null), "'$allowed'")
            assertEquals(before, database.snapshot(), "'$allowed'")
        }
    }

    // ── 이름을 적으려 기다리는 사이의 바뀜 ───────────────────────

    /** 신청의 이름을 적는 문장이 계정 줄을 기다린다 */
    private fun awaitNameWrite() {
        val waiting = "SELECT count(*) FROM pg_stat_activity WHERE wait_event_type = 'Lock' AND query LIKE 'UPDATE account SET github_login = COALESCE%'"
        val until = System.nanoTime() + 2_500_000_000   // 앱의 잠금 상한(3초)보다 짧게
        while (database.administrationJdbc.queryForObject(waiting, Int::class.java) == 0) {
            check(System.nanoTime() < until) { "이름을 적는 문장이 기다리지 않는다" }
            Thread.sleep(10)
        }
    }

    private fun assertRemoved(response: MockHttpServletResponse) {
        assertEquals("not_allowed", AccountBed.resultOf(response))
        assertEquals(0, database.accounts(), "지운 사람이 새 신청으로 되살아났다")
    }

    @Test
    fun `신청한 사람의 로그인이 기다리는 사이 바뀌면 바뀐 상태로 답하고 지워졌으면 되살리지 않는다`() {
        mapOf("UPDATE account SET status = 'approved'" to "ok", "UPDATE account SET status = 'rejected'" to "not_allowed", "DELETE FROM account" to "not_allowed")
            .forEach { (change, word) ->
                database.clear()
                database.account(FRIEND, "pending")
                val browser = application.browser(database.anonymous()).start()
                val login = database.whileHoldingAccount(FRIEND) { held ->
                    database.later { browser.callback("code-$FRIEND") }.also { awaitNameWrite(); held.update(change) }
                }
                val response = database.resultOf(login)
                assertEquals(word, AccountBed.resultOf(response), change)
                if (change.startsWith("DELETE")) assertRemoved(response)
                assertEquals(1, application.attemptsSeenBy(browser.visitor), change)
            }
    }

    @Test
    fun `신청의 차례를 기다린 뒤에 본 줄이 지워져도 되살리지 않는다`() {
        val browser = application.browser().start()
        val login = database.whileHolding("SELECT 1") { removing ->
            database.whileHolding("SELECT pg_advisory_xact_lock(${ProgressStore.APPLICATION_LOCK})") {
                database.later { browser.callback("code-$FRIEND") }.also {
                    database.rows.awaitBlocked()
                    // 같은 사람의 다른 신청이 먼저 들어왔고, 그것이 막 지워지는 중이다
                    database.account(FRIEND, "pending")
                    removing.update("DELETE FROM account WHERE github_id = $FRIEND")
                }
            }.also { awaitNameWrite() }
        }
        assertRemoved(database.resultOf(login))
    }
}
