package xyz.junproject.backend.gitrecord.engine

import com.zaxxer.hikari.HikariDataSource
import io.mockk.mockk
import jakarta.servlet.http.Cookie
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.jdbc.core.JdbcTemplate
import xyz.junproject.backend.account.SignupApplication
import xyz.junproject.backend.account.SignupApplication.Companion.LOGIN
import xyz.junproject.backend.account.engine.SignupDatabase
import xyz.junproject.backend.gitrecord.FakeGitHubRepositories
import xyz.junproject.backend.gitrecord.FakeGitHubRepositories.Companion.INSTALLATION_ID
import xyz.junproject.backend.gitrecord.FakeGitHubRepositories.Companion.OWNER_ID
import xyz.junproject.backend.gitrecord.FakeGitHubRepositories.Companion.REPOSITORY_ID
import xyz.junproject.backend.gitrecord.FakeGitHubRepositories.Reply
import xyz.junproject.backend.gitrecord.infra.GitRecordStore
import xyz.junproject.backend.gitrecord.usecase.GitRecordClaim
import xyz.junproject.backend.gitrecord.usecase.GitRecordLinkView
import xyz.junproject.backend.gitrecord.usecase.GitRecordOutcome
import xyz.junproject.backend.gitrecord.usecase.GitRecordRefusal
import xyz.junproject.backend.gitrecord.usecase.GitRecordSaver
import xyz.junproject.backend.gitrecord.usecase.GitRecordService
import xyz.junproject.backend.gitrecord.usecase.GitRecords
import xyz.junproject.backend.gitrecord.usecase.SaveFailure
import xyz.junproject.backend.gitrecord.usecase.SavedRecord
import xyz.junproject.backend.progress.LogCapture
import xyz.junproject.backend.progress.ProgressConfiguration
import xyz.junproject.backend.progress.domain.AccountStatus
import xyz.junproject.backend.progress.engine.EngineSupport
import xyz.junproject.backend.progress.infra.ProgressStore
import xyz.junproject.backend.progress.usecase.AccountSessions
import xyz.junproject.backend.progress.usecase.StudyProgressService
import xyz.junproject.backend.quiz.FakeNoteSource
import xyz.junproject.backend.quiz.MutableClock
import xyz.junproject.backend.quiz.domain.QuizQuestion
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** 하루 한 번 저장 — 진짜 PostgreSQL 과 가짜 GitHub 위에서 살핌부터 커밋까지 */
@Tag("engine")
class GitRecordDailyEngineTest {
    companion object {
        private const val TOPIC = "cs/os/process"
        private lateinit var database: SignupDatabase
        private lateinit var application: SignupApplication

        @BeforeAll @JvmStatic fun start() {
            database = SignupDatabase("git_record_daily_engine")
            database.recreate()
            application = database.application(LOGIN)
        }
        @AfterAll @JvmStatic fun stop() = database.close()
    }

    private val logs = LogCapture()
    private val github = FakeGitHubRepositories()
    private val clock = MutableClock(Instant.now().truncatedTo(ChronoUnit.MICROS))
    private val sessions = AccountSessions(setOf(SignupApplication.CO_OWNER))
    private val store = GitRecordStore(database.jdbc)

    @BeforeEach fun prepare() {
        database.clear()
        github.push("README.md" to "내 글")
    }
    @AfterEach fun close() { github.close(); logs.close() }

    private fun service(records: GitRecords = store, executor: Executor = Executor(Runnable::run)) = GitRecordService(FakeGitHubRepositories.app, github.client(clock), records,
        GitRecordSaver(records, github.client(clock), FakeNoteSource(), { _, _, _ -> listOf(QuizQuestion(1, null, "질문", "hash")) }, sessions, clock, logs.requestLog, pause = {}),
        StudyProgressService(ProgressStore(database.jdbc), clock, logs.requestLog, accountSessions = sessions), sessions, mockk(), clock, logs.requestLog, executor)

    /** 때가 된 연결 하나 — 기록이 없는 사람의 저장은 GitHub 에 닿지 않고 성공한다 */
    private fun link(githubId: Long, status: String = "approved", dueIn: Duration = Duration.ZERO, state: String = "linked"): Long =
        (if (database.statusOf(githubId) == null) database.account(githubId, status) else database.idOf(githubId)).also { accountId ->
            database.jdbc.update("INSERT INTO git_record (account_id, link_id, installation_id, repository_id, repository_name, is_private, state, next_save_at) VALUES (?, gen_random_uuid(), ?, ?, 'x', true, ?, ?)",
                accountId, INSTALLATION_ID, REPOSITORY_ID, state, Timestamp.from(clock.instant().plus(dueIn)))
        }
    /** 로그인했고 답이 하나 있는 저장소 주인의 때가 된 연결 */
    private fun owner(): Cookie = database.member(application, OWNER_ID).also {
        database.rows.attempt(database.visitorIdOf(OWNER_ID), TOPIC, 1, 1)
        link(OWNER_ID)
    }
    private fun row(accountId: Long): Map<String, Any?> = database.jdbc.queryForList("SELECT * FROM git_record WHERE account_id = ?", accountId).single()
    private fun instant(accountId: Long, column: String): Instant? = (row(accountId)[column] as Timestamp?)?.toInstant()
    private fun saved(): Set<Long> = database.jdbc.queryForList("SELECT account_id FROM git_record WHERE last_success_at IS NOT NULL", Long::class.java).filterNotNull().toSet()
    private fun recordLines() = logs.lines.filter { "git record" in it }
    private fun claimExpired(accountId: Long) =
        database.jdbc.update("UPDATE git_record SET claim_id = gen_random_uuid(), claimed_until = ? WHERE account_id = ?", Timestamp.from(clock.instant()), accountId)

    // ── 무엇을 저장하나 ───────────────────────────────────

    @Test
    fun `때가 된 연결을 커밋으로 올리고 다음은 이튿날 아침이다`() {
        val member = owner()
        val before = github.head
        val service = service()
        service.saveDue()
        assertNotEquals(before, github.head)
        assertEquals(setOf("study-record/$TOPIC.md"), github.recordedPaths())
        val accountId = database.idOf(OWNER_ID)
        assertEquals(GitRecordSaver.nextMorning(clock.instant()), instant(accountId, "next_save_at"))
        assertEquals(clock.instant(), instant(accountId, "last_attempt_at"))
        clock.advance(Duration.ofMinutes(4))
        assertEquals(GitRecordOutcome.Refused(GitRecordRefusal.TOO_SOON), service.save("req-1", member.value, row(accountId)["link_id"] as UUID), "자동 저장 뒤 5분은 누를 수 없다")
    }

    @Test
    fun `때가 됐고 이어져 있고 허용된 계정만 이른 것부터 저장한다`() {
        val later = link(6001)
        val same = link(6002)
        val early = link(6003, dueIn = Duration.ofDays(-3))
        val byConfiguration = link(SignupApplication.CO_OWNER, status = "suspended", dueIn = Duration.ofDays(-2))
        link(6004, dueIn = Duration.ofMillis(1))
        link(6005, dueIn = Duration.ofDays(-1), state = "stopped")
        listOf("pending", "rejected", "suspended").forEachIndexed { index, status -> link(6010L + index, status = status, dueIn = Duration.ofDays(-9)) }
        val claimed = mutableListOf<Long>()
        service(object : GitRecords by store {
            override fun claimDue(accountId: Long, linkId: UUID, claimId: UUID, permitted: List<AccountStatus>, now: Instant, until: Instant, later: Instant) =
                store.claimDue(accountId, linkId, claimId, permitted, now, until, later).also { claimed += accountId }
        }).saveDue()
        assertEquals(listOf(early, byConfiguration, later, same), claimed)
        assertEquals(claimed.toSet(), saved())
        database.setStatus(6012, "approved")
        service().saveDue()
        assertEquals(claimed.toSet() + database.idOf(6012), saved(), "정지가 풀리면 다음 살핌에서 저장된다")
    }

    /** 할 것을 읽은 뒤 [change] 가 끼어드는 저장소 */
    private inner class AfterReading(private val change: () -> Unit) : GitRecords by store {
        override fun dueLinks(now: Instant) = store.dueLinks(now).also { change() }
    }

    @Test
    fun `읽은 뒤 달라진 연결은 조용히 넘어간다`() {
        link(6001)
        fun set(assignment: String): () -> Unit = { database.jdbc.update("UPDATE git_record SET $assignment") }
        val changes = mapOf(
            "다시 연결" to set("link_id = gen_random_uuid()"),
            "멈춤" to set("state = 'stopped'"),
            "다른 자리가 이미 저장함" to set("next_save_at = next_save_at + interval '1 hour'"),
            "다른 자리가 저장 중" to set("claim_id = gen_random_uuid(), claimed_until = next_save_at + interval '15 minutes'"),
            "정지" to { database.setStatus(6001, "suspended") },
            "끊기" to { database.jdbc.update("DELETE FROM git_record"); Unit },
        )
        changes.forEach { (what, change) ->
            database.jdbc.update("DELETE FROM git_record")
            database.setStatus(6001, "approved")
            link(6001)
            var changed: List<Map<String, Any?>> = emptyList()
            service(AfterReading { assertEquals(1, store.dueLinks(clock.instant()).size, "준비 $what"); change(); changed = database.jdbc.queryForList("SELECT * FROM git_record") }).saveDue()
            assertEquals(changed, database.jdbc.queryForList("SELECT * FROM git_record"), what)
        }
        assertEquals(emptyList<String>(), recordLines())
    }

    // ── 한 번에 하나 ──────────────────────────────────────

    @Test
    fun `두 자리의 살핌이 함께 읽어도 저장은 한 번이다`() {
        owner()
        val before = github.head!!
        val bothRead = CyclicBarrier(2)
        val passes = (1..2).map { database.later { service(AfterReading { bothRead.await(20, TimeUnit.SECONDS) }).saveDue() } }
        passes.forEach { database.resultOf(it) }
        assertEquals(1, recordLines().count { "git record saved" in it }, recordLines().toString())
        assertEquals(1, recordLines().count { "daily pass: claimed=1" in it })
        assertEquals(listOf(before), github.commits.getValue(github.head!!).parents)
    }

    @Test
    fun `살핌과 지금 저장이 함께 차지해도 하나만 얻는다`() {
        val accountId = link(6001)
        val linkId = row(accountId)["link_id"] as UUID
        val permitted = listOf(AccountStatus.APPROVED)
        val now = clock.instant()
        val until = now.plusSeconds(900)
        repeat(5) {
            database.jdbc.update("UPDATE git_record SET claim_id = NULL, claimed_until = NULL, last_attempt_at = NULL, next_save_at = ?", Timestamp.from(now))
            val gate = CountDownLatch(1)
            val claims = (1..6).map { ordinal ->
                database.later<GitRecordClaim?> {
                    gate.await()
                    if (ordinal % 2 == 0) store.claim(accountId, linkId, UUID.randomUUID(), permitted, now, until, now.minusSeconds(300))
                    else store.claimDue(accountId, linkId, UUID.randomUUID(), permitted, now, until, until)?.claim
                }
            }
            gate.countDown()
            assertEquals(1, claims.count { database.resultOf(it) != null })
        }
    }

    @Test
    fun `지금 저장이 도는 동안의 살핌은 넘어가고 살핌이 도는 동안은 지금 저장을 시작하지 않는다`() {
        val member = owner()
        val accountId = database.idOf(OWNER_ID)
        val linkId = row(accountId)["link_id"] as UUID
        val waiting = mutableListOf<Runnable>()
        val manual = service(executor = Executor(waiting::add))
        assertTrue(manual.save("req-1", member.value, linkId) is GitRecordOutcome.Done)
        // 차지하면 다음 시각도 미뤄지므로 살아 있는 차지의 조건만 남긴다
        database.jdbc.update("UPDATE git_record SET next_save_at = ?", Timestamp.from(clock.instant()))
        val held = row(accountId)
        service().saveDue()
        assertEquals(held, row(accountId))
        waiting.single().run()
        database.jdbc.update("UPDATE git_record SET next_save_at = ?, last_attempt_at = NULL", Timestamp.from(clock.instant()))
        var during: Any? = null
        github.interfere = { if (during == null) during = manual.save("req-2", member.value, linkId); null }
        service().saveDue()
        assertEquals(GitRecordOutcome.Refused(GitRecordRefusal.SAVING), during)
    }

    @Test
    fun `차지하는 문장이 줄을 기다리는 동안 바뀐 것을 본다`() {
        val accountId = link(6001)
        val linkId = row(accountId)["link_id"] as UUID
        val now = clock.instant()
        val until = now.plusSeconds(900)
        val later = now.plusSeconds(90_000)
        fun claimWhile(change: String) = database.resultOf(database.whileHolding("SELECT 1 FROM git_record WHERE account_id = $accountId FOR UPDATE") { held ->
            database.later { store.claimDue(accountId, linkId, UUID.randomUUID(), listOf(AccountStatus.APPROVED), now, until, later) }.also {
                database.rows.awaitBlocked()
                held.update("UPDATE git_record SET $change")
            }
        })
        assertNull(claimWhile("next_save_at = next_save_at + interval '1 hour'"))
        // 끊긴 채 두 번 실패한 줄이 그 사이 풀렸으면 끊긴 것으로 세지 않는다
        database.jdbc.update("UPDATE git_record SET next_save_at = ?, failures = 2", Timestamp.from(now))
        claimExpired(accountId)
        assertEquals(false, claimWhile("claim_id = NULL, claimed_until = NULL, failures = 0")!!.interrupted)
        assertEquals(listOf(0, until), listOf(row(accountId)["failures"], instant(accountId, "next_save_at")))
    }

    // ── 실패 ─────────────────────────────────────────────

    @Test
    fun `가운데 연결의 실패는 앞뒤의 저장을 막지 않는다`() {
        val first = link(6001, dueIn = Duration.ofDays(-2))
        owner()
        database.jdbc.update("UPDATE git_record SET next_save_at = next_save_at - interval '1 day' WHERE account_id = ?", database.idOf(OWNER_ID))
        val last = link(6002)
        github.interfere = { Reply(500, emptyMap<String, Any>()) }
        service().saveDue()
        assertEquals(setOf(first, last), saved())
        val failed = database.idOf(OWNER_ID)
        assertEquals(listOf("linked", "github_unavailable", 1), listOf("state", "reason", "failures").map { row(failed)[it] })
        assertEquals(clock.instant().plus(Duration.ofHours(1)), instant(failed, "next_save_at"))
        assertTrue(recordLines().last().endsWith("git record daily pass: claimed=3"))
    }

    @Test
    fun `DB 가 답 없이 멈추면 소켓의 기한에 실패로 돌아오고 다음 살핌이 돈다`() {
        val early = link(6001, dueIn = Duration.ofDays(-1))
        val last = link(6002)
        StallingRelay(URI(EngineSupport.databaseUrl.removePrefix("jdbc:"))).use { relay ->
            HikariDataSource(ProgressConfiguration.poolSettings("jdbc:postgresql://127.0.0.1:${relay.port}/study?currentSchema=git_record_daily_engine",
                EngineSupport.databaseUser, EngineSupport.databasePassword, socketTimeout = Duration.ofSeconds(2))).use { pool ->
                val service = service(GitRecordStore(JdbcTemplate(pool)))
                fun pass() = database.resultOf(database.later { service.saveDue() })
                relay.stallOn = "ORDER BY g.next_save_at"
                pass()
                assertEquals(1, relay.stalled.get(), "준비: 할 것을 읽는 답이 멎었다")
                assertTrue(recordLines().single().contains("ERROR") && recordLines().single().contains("git record daily pass failed: "), recordLines().toString())
                assertEquals(emptySet<Long>(), saved())
                // 첫 연결을 차지하는 답이 멎어도 다음 연결은 저장한다
                relay.stallOn = "FOR UPDATE OF g"
                pass()
                assertEquals(2, relay.stalled.get(), "준비: 차지의 답이 멎었다")
                assertEquals(setOf(last), saved())
                clock.advance(Duration.ofMinutes(15))
                pass()
                assertEquals(setOf(early, last), saved(), "차지는 DB 에 남았으므로 기한이 지난 뒤 이어받는다")
            }
        }
    }

    @Test
    fun `운영 풀의 연결은 30초에 끊는다`() {
        val configuration = ProgressConfiguration()
        try {
            configuration.studyJdbc(EngineSupport.databaseUrl, EngineSupport.databaseUser, EngineSupport.databasePassword).dataSource!!.connection.use { assertEquals(30_000, it.networkTimeout) }
        } finally {
            configuration.closePool()
        }
    }

    /** DB 앞의 TCP 중계 — [stallOn] 이 든 문장을 보낸 연결 하나는 그 뒤로 답을 전하지 않는다(문장은 DB 에 닿는다) */
    private class StallingRelay(private val target: URI) : AutoCloseable {
        @Volatile var stallOn: String? = null
        val stalled = AtomicInteger()
        private val listener = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
        private val sockets = CopyOnWriteArrayList<Socket>()
        val port: Int get() = listener.localPort

        init { Thread.ofVirtual().start { while (true) { val client = try { listener.accept() } catch (_: IOException) { break }; relay(client) } } }

        private fun relay(client: Socket) {
            val server = Socket(target.host, target.port)
            sockets += listOf(client, server)
            val silent = AtomicBoolean()
            pump(client, server) { sent ->
                val word = stallOn
                if (word != null && word in sent) { silent.set(true); stallOn = null; stalled.incrementAndGet() }
                true
            }
            pump(server, client) { !silent.get() }
        }

        private fun pump(from: Socket, to: Socket, passes: (String) -> Boolean) = Thread.ofVirtual().start {
            val bytes = ByteArray(65_536)
            try {
                while (true) {
                    val count = from.getInputStream().read(bytes)
                    if (count < 0) break
                    if (passes(String(bytes, 0, count, Charsets.ISO_8859_1))) to.getOutputStream().write(bytes, 0, count)
                }
            } catch (_: IOException) {
                // 한쪽이 끊었다
            }
            runCatching { to.close() }
        }

        override fun close() { listener.close(); sockets.forEach { runCatching { it.close() } } }
    }

    /** 저장하다 서버가 꺼진다 — 끝을 적지 못한다 */
    private inner class Dying : GitRecords by store {
        override fun succeed(claim: GitRecordClaim, saved: SavedRecord, now: Instant, nextSaveAt: Instant) = Unit
        override fun fail(claim: GitRecordClaim, failure: SaveFailure, soon: Instant, later: Instant) = Unit
        override fun release(claim: GitRecordClaim) = Unit
    }

    @Test
    fun `거듭 끊기는 저장은 연달아 세 번째부터 이튿날 아침에만 다시 한다`() {
        val accountId = link(6001)
        val interrupted = "git record save failed reason=interrupted stage=claim status=-"
        fun dies(): List<Any?> { service(Dying()).saveDue(); return listOf(row(accountId)["failures"], instant(accountId, "next_save_at")) }
        fun afterClaim() = clock.instant().plus(Duration.ofMinutes(15))
        assertEquals(listOf(0, afterClaim()), dies())
        assertEquals(0, recordLines().count { interrupted in it })
        listOf(1, 2).forEach { failures ->
            clock.advance(Duration.ofMinutes(15))
            assertEquals(listOf(failures, afterClaim()), dies())
        }
        clock.advance(Duration.ofMinutes(15))
        val morning = GitRecordSaver.nextMorning(clock.instant())
        assertEquals(listOf(3, morning), dies())
        assertEquals(clock.instant(), instant(accountId, "last_attempt_at"), "이번 저장은 그대로 한다")
        assertEquals(3, recordLines().count { it.startsWith("WARN") && it.endsWith(interrupted) })
        clock.instant = morning.minusSeconds(1)
        assertEquals(listOf(3, morning), dies(), "아침까지 다시 하지 않는다")
        clock.instant = morning
        assertEquals(listOf(4, GitRecordSaver.nextMorning(morning)), dies())
        clock.instant = GitRecordSaver.nextMorning(morning)
        service().saveDue()
        assertEquals(listOf(0, setOf(accountId)), listOf(row(accountId)["failures"], saved()), "성공하면 0 으로 돌아간다")
    }

    @Test
    fun `지금 저장이 끊긴 저장을 이어받는 것은 세지 않는다`() {
        val member = owner()
        val accountId = database.idOf(OWNER_ID)
        database.jdbc.update("UPDATE git_record SET failures = 2")
        claimExpired(accountId)
        assertTrue(service(executor = Executor {}).save("req-1", member.value, row(accountId)["link_id"] as UUID) is GitRecordOutcome.Done)
        assertEquals(listOf(2, clock.instant().plus(Duration.ofMinutes(15))), listOf(row(accountId)["failures"], instant(accountId, "next_save_at")))
        assertEquals(emptyList<String>(), recordLines())
    }

    // ── 상태 ─────────────────────────────────────────────

    @Test
    fun `이틀 넘게 성공하지 못했는지와 다음 자동 저장을 답한다`() {
        val member = owner()
        val service = service()
        fun shown(assignment: String, vararg values: Any?): List<Any?> {
            database.jdbc.update("UPDATE git_record SET $assignment", *values)
            val link: GitRecordLinkView = (service.status("req-1", member.value) as GitRecordOutcome.Done).value.link!!
            return listOf(link.overdue, link.nextAutoSaveAt)
        }
        val now = clock.instant()
        val twoDaysAgo = now.minus(Duration.ofHours(48))
        assertEquals(listOf(false, now), shown("last_success_at = NULL"), "한 번도 성공하지 않았다")
        assertEquals(listOf(false, now), shown("last_success_at = ?", Timestamp.from(twoDaysAgo)))
        assertEquals(listOf(true, now), shown("last_success_at = ?", Timestamp.from(twoDaysAgo.minusMillis(1))))
        val past = now.minusSeconds(60)
        assertEquals(listOf(true, past), shown("next_save_at = ?", Timestamp.from(past)), "지난 시각도 그대로")
        assertEquals(listOf(true, null), shown("claim_id = gen_random_uuid(), claimed_until = ?", Timestamp.from(now.plusSeconds(1))), "저장 중")
        assertEquals(listOf(true, past), shown("claimed_until = ?", Timestamp.from(now)), "끊긴 저장은 저장 중이 아니다")
        assertEquals(listOf(true, null), shown("state = 'stopped', reason = 'became_public', claim_id = NULL, claimed_until = NULL"), "멈춤")
    }
}
