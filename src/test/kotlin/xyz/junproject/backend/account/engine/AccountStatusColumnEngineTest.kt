package xyz.junproject.backend.account.engine

import jakarta.servlet.http.Cookie
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.dao.DataIntegrityViolationException
import xyz.junproject.backend.account.SignupApplication.Companion.LOGIN
import xyz.junproject.backend.account.SignupApplication.Companion.OWNER
import xyz.junproject.backend.account.VISITOR_COOKIE
import xyz.junproject.backend.account.assertRejected
import xyz.junproject.backend.progress.domain.VisitorToken
import java.time.LocalDate

/** 상태 칸이 없던 DB 에서 뜨기 — 칸만 더해지고 있던 줄과 세션은 그대로다. 옛 표의 정의는 여기 글자로 적는다(지금의 코드에서 가져오지 않는다) */
@Tag("engine")
class AccountStatusColumnEngineTest {
    private companion object {
        const val FRIEND = 7001L
    }

    private val database = SignupDatabase("account_status_column_engine")

    @AfterEach fun close() = database.close()

    private fun createOldTables() {
        listOf(
            """CREATE TABLE study_visitor (id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY, token_hash TEXT NOT NULL UNIQUE, account_id BIGINT,
                last_visit_on DATE NOT NULL, created_at TIMESTAMPTZ NOT NULL)""",
            """CREATE TABLE account (id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY, github_id BIGINT NOT NULL UNIQUE, github_login TEXT,
                created_at TIMESTAMPTZ NOT NULL, last_login_at TIMESTAMPTZ NOT NULL)""",
            """CREATE TABLE account_session (token_hash TEXT PRIMARY KEY, account_id BIGINT NOT NULL REFERENCES account (id) ON DELETE CASCADE,
                visitor_id BIGINT NOT NULL REFERENCES study_visitor (id) ON DELETE CASCADE, created_at TIMESTAMPTZ NOT NULL, expires_at TIMESTAMPTZ NOT NULL)""",
        ).forEach { database.jdbc.execute(it) }
    }

    /** 옛 코드가 남긴 계정 · 기록 주인 · 세션 — 세션의 쿠키 */
    private fun oldMember(githubId: Long): Cookie {
        val token = VisitorToken.issueSession()
        val accountId = database.jdbc.queryForObject("INSERT INTO account (github_id, github_login, created_at, last_login_at) VALUES (?, ?, now() - interval '9 days', now() - interval '1 day') RETURNING id",
            Long::class.java, githubId, "old-$githubId")!!
        val visitorId = database.jdbc.queryForObject("INSERT INTO study_visitor (token_hash, account_id, last_visit_on, created_at) VALUES (?, ?, ?, now()) RETURNING id",
            Long::class.java, "account:$accountId", accountId, LocalDate.now(java.time.ZoneId.of("Asia/Seoul")))!!
        database.jdbc.update("INSERT INTO account_session (token_hash, account_id, visitor_id, created_at, expires_at) VALUES (?, ?, ?, now(), now() + interval '31 days')",
            VisitorToken.hash(token), accountId, visitorId)
        return Cookie(VISITOR_COOKIE, token)
    }

    private fun oldColumns(): List<String> = listOf("study_visitor", "account", "account_session").flatMap { table ->
        database.jdbc.queryForList("SELECT (to_jsonb(t) - 'status' - 'status_changed_at')::text FROM $table t", String::class.java).map { "$table $it" }
    }.sorted()

    @Test
    fun `옛 DB 에서 떠도 있던 줄과 세션은 그대로이고 모두 대기가 되며 다시 떠도 상태가 남는다`() {
        database.recreate(withTables = false)
        createOldTables()
        val ownerSession = oldMember(OWNER)
        val friendSession = oldMember(FRIEND)
        val before = oldColumns()

        val application = database.application(LOGIN + ("ACCOUNT_PENDING_LIMIT" to "3"))
        assertEquals(true, application.signedIn(ownerSession), "허용 목록에 든 사람의 옛 세션이 끊겼다")
        assertEquals(false, application.signedIn(friendSession), "승인되지 않은 옛 계정의 세션이 듣는다")
        assertEquals(before, oldColumns())
        assertEquals(2, database.count("SELECT count(*) FROM account WHERE status = 'pending' AND status_changed_at IS NULL"))
        assertRejected("pending", application.browser().loginAs(FRIEND))
        application.browser().signIn(OWNER)

        // 배포 중의 옛 코드가 넣는 줄도 닫힌 쪽이다 · 모르는 상태는 들어가지 않는다
        database.jdbc.update("INSERT INTO account (github_id, created_at, last_login_at) VALUES (31, now(), now())")
        assertEquals("pending", database.statusOf(31))
        assertThrows(DataIntegrityViolationException::class.java) { database.jdbc.update("UPDATE account SET status = 'unknown' WHERE github_id = 31") }
        assertThrows(DataIntegrityViolationException::class.java) { database.jdbc.update("UPDATE account SET status = NULL WHERE github_id = 31") }

        database.setStatus(FRIEND, "approved")
        val columns = database.jdbc.queryForList("SELECT to_jsonb(a)::text FROM account a ORDER BY 1", String::class.java)
        val restarted = database.application(LOGIN)
        assertEquals(true, restarted.signedIn(friendSession), "승인된 뒤에는 남아 있던 세션이 듣는다")
        assertEquals(columns, database.jdbc.queryForList("SELECT to_jsonb(a)::text FROM account a ORDER BY 1", String::class.java))
    }
}
