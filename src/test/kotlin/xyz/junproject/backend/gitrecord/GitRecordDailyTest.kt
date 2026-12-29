package xyz.junproject.backend.gitrecord

import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.dao.DataAccessResourceFailureException
import xyz.junproject.backend.gitrecord.usecase.DueGitRecord
import xyz.junproject.backend.gitrecord.usecase.DueGitRecordClaim
import xyz.junproject.backend.gitrecord.usecase.GitHubAppPort
import xyz.junproject.backend.gitrecord.usecase.GitRecordClaim
import xyz.junproject.backend.gitrecord.usecase.GitRecordSaver
import xyz.junproject.backend.gitrecord.usecase.GitRecordService
import xyz.junproject.backend.gitrecord.usecase.GitRecords
import xyz.junproject.backend.progress.LogCapture
import xyz.junproject.backend.progress.domain.AccountStatus
import xyz.junproject.backend.progress.usecase.AccountSessions
import xyz.junproject.backend.quiz.FakeNoteSource
import xyz.junproject.backend.quiz.MutableClock
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.Semaphore

/** 하루 한 번 저장의 살핌이 어떻게 돌고 끝나는가 — 표의 조건은 엔진 시험이 본다 */
class GitRecordDailyTest {
    private val logs = LogCapture()
    private val clock = MutableClock(Instant.parse("2026-12-24T03:00:00Z"))
    private val sessions = AccountSessions(setOf(1L))
    private val github = mockk<GitHubAppPort>()
    private val records = mockk<GitRecords>(relaxed = true)
    /** 차지한 계정 — 차지한 차례 */
    private val claimed = CopyOnWriteArrayList<Long>()
    private val succeeded = CopyOnWriteArrayList<Long>()
    /** 그 계정의 기록을 읽을 때 하는 일 */
    private val onRead = ConcurrentHashMap<Long, () -> Unit>()

    init {
        due(1, 2, 3)
        every { records.claimDue(any(), any(), any(), any(), any(), any(), any()) } answers {
            val accountId = firstArg<Long>()
            claimed += accountId
            DueGitRecordClaim(GitRecordClaim(thirdArg(), accountId, accountId, visitorId = accountId, installationId = 1, repositoryId = 1, private = true), interrupted = false)
        }
        // 파일이 없는 기록은 GitHub 에 닿지 않고 성공한다
        every { records.topicsOf(any()) } answers { onRead[firstArg()]?.invoke(); emptyList() }
        every { records.holds(any(), any(), any()) } returns true
        every { records.succeed(any(), any(), any(), any()) } answers { succeeded += firstArg<GitRecordClaim>().accountId }
    }
    @AfterEach fun close() = logs.close()

    private fun due(vararg accountIds: Long) =
        every { records.dueLinks(any()) } returns accountIds.map { DueGitRecord(it, it, AccountStatus.APPROVED, UUID.randomUUID()) }

    private fun service(executor: Executor = Executor(Runnable::run), on: Boolean = true) = GitRecordService(FakeGitHubRepositories.app.takeIf { on }, github, records,
        GitRecordSaver(records, github, FakeNoteSource(), { _, _, _ -> emptyList() }, sessions, clock, logs.requestLog, pause = {}),
        mockk(), sessions, mockk(), clock, logs.requestLog, executor)

    private fun recordLines() = logs.lines.filter { "git record" in it }

    @Test
    fun `꺼져 있으면 아무것에도 닿지 않는다`() {
        service(Executor { fail<Unit>("일을 넘겼다") }, on = false).saveDue()
        verify(exactly = 0) { records.dueLinks(any()) }
        assertEquals(emptyList<String>(), recordLines())
    }

    @Test
    fun `때가 된 것을 차례대로 저장하고 수를 남기며 할 것이 없으면 남기지 않는다`() {
        val service = service()
        service.saveDue()
        assertEquals(listOf(1L, 2L, 3L), succeeded)
        assertTrue(recordLines().last().startsWith("INFO") && recordLines().last().endsWith("git record daily pass: claimed=3"), recordLines().toString())
        val requestIds = recordLines().map { it.substringAfter(' ').substringBefore(':') }
        assertEquals(4, requestIds.toSet().size, "저장마다 새 요청 번호")
        due()
        val before = recordLines().size
        service.saveDue()
        assertEquals(before, recordLines().size)
    }

    @Test
    fun `가운데 연결이 실패하거나 던져도 다음 연결과 다음 살핌이 돈다`() {
        val service = service()
        onRead[2] = { throw DataAccessResourceFailureException("SECRET") }
        service.saveDue()
        assertEquals(listOf(1L, 3L), succeeded)
        // 저장이 끝을 적지도 못하고 던진다
        onRead[2] = {}
        every { records.succeed(match { it.accountId == 2L }, any(), any(), any()) } throws StackOverflowError("SECRET")
        service.saveDue()
        assertEquals(listOf(1L, 3L, 1L, 3L), succeeded)
        // 차지하지도 못한다
        every { records.claimDue(2, any(), any(), any(), any(), any(), any()) } throws DataAccessResourceFailureException("SECRET")
        service.saveDue()
        assertEquals(listOf(1L, 3L, 1L, 3L, 1L, 3L), succeeded)
        // 저장 하나의 실패로 남긴다 — 살핌은 실패하지 않았다
        assertEquals(listOf("reason=storage_unavailable stage=records status=-", "reason=internal stage=finish status=-", "reason=storage_unavailable stage=claim status=-"),
            recordLines().filter { "git record save failed " in it }.map { assertTrue(it.startsWith("WARN"), it); it.substringAfter("save failed ") })
        assertTrue(recordLines().none { "daily pass failed" in it })
        assertTrue(recordLines().last().endsWith("claimed=2"))
        assertTrue(logs.lines.none { "SECRET" in it })
    }

    @Test
    fun `DB 를 읽지 못하거나 시작하지 못하면 한 줄을 남기고 다음 살핌이 돈다`() {
        var rejects = true
        val service = service(Executor { if (rejects) throw RejectedExecutionException("SECRET") else it.run() })
        service.saveDue()
        rejects = false
        every { records.dueLinks(any()) } throws DataAccessResourceFailureException("SECRET")
        service.saveDue()
        assertEquals(listOf("RejectedExecutionException", "DataAccessResourceFailureException"), recordLines().map { assertTrue(it.startsWith("ERROR"), it); it.substringAfter("git record daily pass failed: ") })
        due(1)
        service.saveDue()
        assertEquals(listOf(1L), succeeded)
    }

    @Test
    fun `앞 살핌이 도는 동안은 하지 않고 끝나면 다시 돈다`() {
        val waiting = mutableListOf<Runnable>()
        val service = service(Executor(waiting::add))
        service.saveDue()
        service.saveDue()
        assertEquals(1, waiting.size)
        var during = -1
        onRead[2] = { service.saveDue(); during = waiting.size }
        waiting[0].run()
        assertEquals(1, during)
        service.saveDue()
        assertEquals(2, waiting.size)
    }

    @Test
    fun `어떻게 끝나도 자리를 돌려주고 저장마다 자리를 하나만 쓴다`() {
        val service = service()
        val during = mutableListOf<Int>()
        onRead[1] = { during += freeSlots(service); throw StackOverflowError() }
        every { records.claimDue(2, any(), any(), any(), any(), any(), any()) } returns null
        every { records.claimDue(3, any(), any(), any(), any(), any(), any()) } throws DataAccessResourceFailureException("DB")
        repeat(3) { service.saveDue() }
        assertEquals(listOf(1, 1, 1), during)
        assertEquals(2, freeSlots(service))
    }

    private fun freeSlots(service: GitRecordService): Int =
        (GitRecordService::class.java.getDeclaredField("saveSlots").apply { isAccessible = true }.get(service) as Semaphore).availablePermits()
}
