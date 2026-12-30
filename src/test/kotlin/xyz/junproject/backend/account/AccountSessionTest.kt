package xyz.junproject.backend.account

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import xyz.junproject.backend.progress.LogCapture
import xyz.junproject.backend.progress.domain.ReviewSchedule
import xyz.junproject.backend.progress.domain.VisitorToken
import xyz.junproject.backend.progress.infra.ProgressStore
import xyz.junproject.backend.progress.usecase.AccountLogin
import xyz.junproject.backend.progress.usecase.AccountSessions
import xyz.junproject.backend.progress.usecase.DeleteOutcome
import xyz.junproject.backend.progress.usecase.FakeProgressRecords
import xyz.junproject.backend.progress.usecase.StudyProgressService
import xyz.junproject.backend.progress.usecase.VisitorLookup
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset

/** 세션 토큰으로 방문자를 찾는 길과 그 수명 · 옮길 표의 목록 */
class AccountSessionTest {
    private val logs = LogCapture()
    private val records = FakeProgressRecords()
    private val issuedAt = Instant.parse("2026-12-23T01:00:00Z")
    private val token = VisitorToken.issueSession()
    private val hash = VisitorToken.hash(token)
    private val day = Duration.ofDays(1)

    @AfterEach fun close() = logs.close()

    private fun service(at: Instant, allowed: Set<Long> = setOf(7)) =
        StudyProgressService(records, Clock.fixed(at, ZoneOffset.UTC), logs.requestLog, accountSessions = AccountSessions(allowed))

    private fun login() = records.mergeIntoAccount(AccountLogin(7, "octo", null, null, hash, issuedAt.plus(StudyProgressService.SESSION_LIFETIME), issuedAt,
        ReviewSchedule.dateOf(issuedAt)), AccountSessions(setOf(7)))

    private fun found(at: Instant) = service(at).identify("req-1", token) is VisitorLookup.Found

    @Test
    fun `익명 꼴은 세션 표를 보지 않고 세션 꼴은 방문자 표를 보지 않는다`() {
        records.failing += "findSessionVisitor"
        assertEquals(VisitorLookup.Unknown, service(issuedAt).identify("req-1", VisitorToken.issue()))
        assertEquals(listOf("findVisitor"), records.calls)
        records.failing.clear(); records.calls.clear()
        assertEquals(VisitorLookup.Unknown, service(issuedAt).identify("req-1", token))
        assertEquals(listOf("findSessionVisitor"), records.calls)
        records.failing += "findSessionVisitor"
        assertEquals(VisitorLookup.Unavailable, service(issuedAt).identify("req-1", token))
    }

    @Test
    fun `허용 목록에서 빠졌거나 기능이 꺼지면 세션이 듣지 않는다`() {
        login()
        assertTrue(found(issuedAt))
        assertEquals(VisitorLookup.Unknown, service(issuedAt, allowed = setOf(8)).identify("req-1", token))
        records.calls.clear()
        assertEquals(VisitorLookup.Unknown, service(issuedAt, allowed = emptySet()).identify("req-1", token))
        assertTrue(records.calls.isEmpty())
    }

    @Test
    fun `세션은 마지막으로 쓴 때부터 30일은 듣고 31일 뒤에는 듣지 않는다`() {
        login()
        val beforeThreshold = issuedAt.plus(Duration.ofHours(23))
        assertTrue(found(beforeThreshold))
        assertFalse("extendSession" in records.calls, "하루가 지나지 않았는데 세션 줄을 썼다")
        val snapshot = records.sessions.getValue(hash)
        assertTrue(found(beforeThreshold.plus(day.multipliedBy(30)).minusSeconds(1)))
        records.sessions[hash] = snapshot
        assertFalse(found(issuedAt.plus(day.multipliedBy(31)).plusSeconds(1)))

        val afterThreshold = issuedAt.plus(day).plusSeconds(1)
        repeat(5) { assertTrue(found(afterThreshold)) }
        assertEquals(afterThreshold.plus(day.multipliedBy(31)), records.sessions.getValue(hash).expiresAt)
        assertFalse(found(afterThreshold.plus(day.multipliedBy(31)).plusSeconds(1)))
    }

    @Test
    fun `로그인한 채 지우면 계정의 기록과 세션을 지운다`() {
        login()
        val visitorId = (service(issuedAt).identify("req-1", token) as VisitorLookup.Found).visitor.id
        assertEquals(DeleteOutcome.Deleted(0, 0, visitorId), service(issuedAt).deleteMine("req-1", token))
        assertEquals(listOf(7L), records.deletedAccounts)
        assertFalse("deleteVisitor" in records.calls)
        assertEquals(VisitorLookup.Unknown, service(issuedAt).identify("req-1", token))
    }

    @Test
    fun `방문자에 매인 표는 모두 합치기의 목록에 있다`() {
        val attached = ProgressStore.SCHEMA.filter { it.contains("REFERENCES study_visitor") }
            .map { Regex("CREATE TABLE IF NOT EXISTS (\\w+)").find(it)!!.groupValues[1] }.toSet()
        assertEquals(attached, ProgressStore.RECORD_TABLES.toSet() + "account_session")
    }
}
