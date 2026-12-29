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
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit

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
        assertEquals(listOf("StackOverflowError", "DataAccessResourceFailureException"), recordLines().filter { "daily pass failed: " in it }.map { it.substringAfter("failed: ") })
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

    /** 살핌마다 스레드 하나 — 돌아오지 않는 읽기를 [Held.release] 로 놓는다 */
    private inner class Held(private val accountId: Long) {
        private val arrived = CountDownLatch(1)
        private val released = CountDownLatch(1)
        init { onRead[accountId] = { arrived.countDown(); check(released.await(20, TimeUnit.SECONDS)) } }
        fun awaitArrived() { assertTrue(arrived.await(20, TimeUnit.SECONDS)); onRead.remove(accountId) }
        fun release() = released.countDown()
    }
    private val passes = CopyOnWriteArrayList<Thread>()
    private fun Thread.finish() { join(20_000); assertFalse(isAlive) }
    private val threads = Executor { work -> passes += Thread.ofVirtual().start(work) }

    @Test
    fun `앞 살핌이 도는 동안은 하지 않고 한 연결에 15분 넘게 매이면 버리고 새로 시작한다`() {
        val service = service(threads)
        val first = Held(1)
        service.saveDue()
        first.awaitArrived()
        clock.advance(Duration.ofMinutes(15))
        service.saveDue()
        assertEquals(1, passes.size, "꼭 15분은 아직 버리지 않는다")
        clock.advance(Duration.ofSeconds(1))
        due(2, 3)
        val second = Held(2)
        service.saveDue()
        second.awaitArrived()
        assertEquals(listOf(1L, 2L), claimed)
        // 버려진 살핌이 깨어난다 — 다음 연결로 가지 않고 새 살핌의 표시를 지우지 않는다
        first.release()
        passes[0].finish()
        assertEquals(listOf(1L, 2L), claimed)
        service.saveDue()
        assertEquals(2, passes.size, "새 살핌이 아직 돌고 있다")
        second.release()
        passes[1].finish()
        assertEquals(listOf(1L, 2L, 3L), claimed)
        service.saveDue()
        assertEquals(3, passes.size)
        passes[2].finish()
    }

    @Test
    fun `여러 연결을 합쳐 15분이 넘은 살핌은 버리지 않는다`() {
        val service = service(threads)
        onRead[1] = { clock.advance(Duration.ofMinutes(9)) }
        val second = Held(2)
        service.saveDue()
        second.awaitArrived()
        clock.advance(Duration.ofMinutes(9))
        service.saveDue()
        assertEquals(1, passes.size)
        second.release()
        passes[0].finish()
        assertEquals(listOf(1L, 2L, 3L), succeeded)
    }

    @Test
    fun `버려진 살핌이 거듭돼도 자동 저장이 이어지고 자리는 한 번만 돌려준다`() {
        val service = service(threads)
        // 동시 저장의 자리(2)보다 많이 버린다
        val stuck = (1L..3L).map { accountId ->
            due(accountId)
            Held(accountId).also { service.saveDue(); it.awaitArrived(); clock.advance(Duration.ofMinutes(16)) }
        }
        assertEquals(listOf(1L, 2L, 3L), claimed)
        due(4)
        service.saveDue()
        passes[3].finish()
        assertTrue(4L in succeeded)
        stuck.forEach { it.release() }
        passes.forEach { it.finish() }
        assertEquals(2, slotsOf(service))
    }

    private fun slotsOf(service: GitRecordService): Int =
        (GitRecordService::class.java.getDeclaredField("saveSlots").apply { isAccessible = true }.get(service) as java.util.concurrent.Semaphore).availablePermits()
}
