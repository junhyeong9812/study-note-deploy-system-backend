package xyz.junproject.backend.account

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import xyz.junproject.backend.account.api.AccountAdminController
import xyz.junproject.backend.account.usecase.AccountAdminService
import xyz.junproject.backend.progress.LogCapture
import xyz.junproject.backend.progress.domain.AccountStatus
import xyz.junproject.backend.progress.domain.AccountStatus.APPROVED
import xyz.junproject.backend.progress.domain.AccountStatus.PENDING
import xyz.junproject.backend.progress.domain.AccountStatus.REJECTED
import xyz.junproject.backend.progress.domain.AccountStatus.SUSPENDED
import xyz.junproject.backend.progress.usecase.AccountSessions
import xyz.junproject.backend.progress.usecase.FakeProgressRecords
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

/** `/internal/accounts` — 비밀값 · 거절의 차례 · 되는 바꿈 · 응답의 꼴 */
class AccountAdminControllerTest {
    private companion object {
        const val SECRET = "ADMIN-SECRET-MARKER-0123456789ab"      // 32바이트
        const val OWNER = 1L
        const val MEMBER = 7L
    }

    private val now = Instant.parse("2026-12-26T01:00:00Z")
    private val appliedAt = Instant.parse("2026-12-25T01:00:00Z")
    private val logs = LogCapture()
    private val records = FakeProgressRecords()

    @AfterEach fun close() = logs.close()

    private fun send(request: MockHttpServletRequestBuilder, presented: String? = SECRET, configured: String = SECRET): MockHttpServletResponse {
        val service = AccountAdminService(configured, AccountSessions(setOf(OWNER)), 50, true, records, Clock.fixed(now, ZoneOffset.UTC), logs.requestLog)
        presented?.let { request.header("X-Account-Admin-Secret", it) }
        return MockMvcBuilders.standaloneSetup(AccountAdminController(service, logs.requestLog)).build().perform(request).andReturn().response
    }

    private fun list() = get("/internal/accounts")
    private fun change(id: Any, from: String, to: String) = post("/internal/accounts/$id/status").contentType("application/json").content("""{"from":"$from","to":"$to"}""")
    private fun remove(id: Any, from: String?) = delete("/internal/accounts/$id").apply { from?.let { param("from", it) } }

    private fun assertRefused(status: Int, code: String, response: MockHttpServletResponse, what: String = code) {
        assertEquals(status, response.status, what)
        assertEquals(mapOf("success" to false, "error" to mapOf("code" to code)), AccountBed.json.readValue(response.contentAsString, Map::class.java), what)
    }

    @Test
    fun `비밀값이 없거나 틀리거나 설정이 비었거나 짧으면 모두 401 이고 저장소에 닿지 않는다`() {
        records.putAccount(MEMBER, PENDING, appliedAt)
        val short = "s".repeat(31)
        listOf(null to SECRET, "" to SECRET, SECRET.dropLast(1) + "x" to SECRET, SECRET.dropLast(1) to SECRET, SECRET + "x" to SECRET, "" to "", SECRET to "", short to short,
            " ".repeat(32) to " ".repeat(32)).forEach { (presented, configured) ->
            listOf(list(), change(MEMBER, "pending", "approved"), change("x", "x", "x"), remove(MEMBER, "pending"), remove("x", null)).forEach { request ->
                assertRefused(401, "unauthorized", send(request, presented, configured), "보낸 값 '$presented' 설정 '$configured'")
            }
        }
        assertTrue(records.calls.isEmpty(), records.calls.toString())
        assertEquals(200, send(list()).status)
        assertTrue(logs.lines.none { it.contains("SECRET-MARKER") })
    }

    @Test
    fun `목록은 정한 칸을 모두 싣고 시각은 UTC 의 글자이며 담아 두지 않는다`() {
        records.putAccount(OWNER, PENDING, appliedAt)
        records.putAccount(MEMBER, PENDING, appliedAt, login = null)
        val response = send(list())
        assertEquals("no-store", response.getHeader("Cache-Control"))
        fun account(id: Long, login: String?, listed: Boolean) = mapOf("id" to id.toInt(), "github_id" to id.toInt(), "github_login" to login, "status" to "pending",
            "applied_at" to "2026-12-25T01:00:00Z", "status_changed_at" to null, "last_login_at" to "2026-12-25T01:00:00Z", "allowed_by_configuration" to listed)
        assertEquals(mapOf("accounts" to listOf(account(OWNER, "user-1", true), account(MEMBER, null, false)), "pending_count" to 1, "pending_limit" to 50,
            "login_available" to true, "truncated" to false), AccountBed.dataOf(response))
    }

    @Test
    fun `되는 바꿈은 다섯뿐이고 그 밖은 422 다`() {
        val possible = setOf(PENDING to APPROVED, PENDING to REJECTED, REJECTED to APPROVED, APPROVED to SUSPENDED, SUSPENDED to APPROVED)
        AccountStatus.entries.forEach { from ->
            AccountStatus.entries.forEach { to ->
                val before = records.putAccount(MEMBER, from, appliedAt)
                val response = send(change(MEMBER, from.word, to.word))
                if (from to to in possible) {
                    assertEquals(200, response.status, "$from → $to")
                    val account = AccountBed.dataOf(response)["account"] as Map<*, *>
                    assertEquals(listOf(to.word, "2026-12-26T01:00:00Z"), listOf(account["status"], account["status_changed_at"]))
                    assertEquals(to, records.accounts.getValue(MEMBER).status)
                    assertTrue(logs.lines.last().endsWith("account status changed account_id=$MEMBER from=${from.word} to=${to.word}"), logs.lines.last())
                } else {
                    assertRefused(422, "transition_not_allowed", response, "$from → $to")
                    assertEquals(before, records.accounts[MEMBER])
                }
            }
        }
        assertTrue(logs.lines.none { it.contains("user-$MEMBER") }, "이름이 로그에 있다")
    }

    @Test
    fun `꼴이 틀리면 400 이고 저장소에 닿지 않는다`() {
        fun body(text: String) = post("/internal/accounts/$MEMBER/status").contentType("application/json").content(text)
        listOf(null, "text/plain", "application/x-www-form-urlencoded", "broken").forEach { type ->
            val request = post("/internal/accounts/$MEMBER/status").content("""{"from":"pending","to":"approved"}""")
            assertRefused(400, "invalid_request", send(request.apply { type?.let { header("Content-Type", it) } }), "Content-Type $type")
        }
        (listOf("", "{", "[]", "{}", """{"from":"pending"}""", """{"from":"pending","to":1}""", """{"from":"PENDING","to":"approved"}""").map(::body) +
            listOf("x", "0", "-7", "+7", "7.0", "99999999999999999999").flatMap { listOf(change(it, "pending", "approved"), remove(it, "pending")) } +
            listOf(remove(MEMBER, null), remove(MEMBER, ""), remove(MEMBER, "gone"))).forEach { assertRefused(400, "invalid_request", send(it)) }
        assertTrue(records.calls.isEmpty(), records.calls.toString())
    }

    @Test
    fun `거절은 있는지 - 허용 목록 - 바꿈의 짝 - 본 상태의 차례로 본다`() {
        records.putAccount(OWNER, APPROVED, appliedAt)
        records.putAccount(MEMBER, APPROVED, appliedAt)
        val before = records.accounts.toMap()
        assertRefused(404, "account_not_found", send(change(8, "pending", "pending")))
        assertRefused(409, "allowed_by_configuration", send(change(OWNER, "pending", "pending")))
        assertRefused(409, "allowed_by_configuration", send(change(OWNER, "approved", "suspended")))
        assertRefused(422, "transition_not_allowed", send(change(MEMBER, "pending", "suspended")))
        assertRefused(409, "status_changed", send(change(MEMBER, "pending", "approved")))
        assertRefused(404, "account_not_found", send(remove(8, "pending")))
        assertRefused(409, "allowed_by_configuration", send(remove(OWNER, "approved")))
        assertRefused(409, "status_changed", send(remove(MEMBER, "pending")))
        assertEquals(before, records.accounts.toMap())
    }

    @Test
    fun `삭제하면 줄이 사라지고 번호만 로그에 남는다`() {
        records.putAccount(MEMBER, REJECTED, appliedAt)
        val response = send(remove(MEMBER, "rejected"))
        assertEquals(200 to mapOf("deleted" to true), response.status to AccountBed.dataOf(response))
        assertTrue(records.accounts.isEmpty())
        assertTrue(logs.lines.last().endsWith("account deleted account_id=$MEMBER by=admin"), logs.lines.last())
    }

    @Test
    fun `저장소 오류는 503 이고 예외의 글은 로그에 없다`() {
        records.failingAll = true
        listOf(list(), change(MEMBER, "pending", "approved"), remove(MEMBER, "pending")).forEach { assertRefused(503, "storage_unavailable", send(it)) }
        assertEquals(3, logs.lines.count { it.startsWith("ERROR") && it.contains("DataAccessResourceFailureException") })
        assertTrue(logs.lines.none { it.contains("connection refused") })
    }
}
