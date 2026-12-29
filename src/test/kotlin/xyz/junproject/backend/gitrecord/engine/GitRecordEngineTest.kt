package xyz.junproject.backend.gitrecord.engine

import jakarta.servlet.http.Cookie
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.dao.DataAccessResourceFailureException
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import xyz.junproject.backend.account.SignupApplication
import xyz.junproject.backend.account.SignupApplication.Companion.LOGIN
import xyz.junproject.backend.account.SignupApplication.Companion.assertError
import xyz.junproject.backend.account.SignupApplication.Companion.bodyOf
import xyz.junproject.backend.account.SignupApplication.Companion.dataOf
import xyz.junproject.backend.account.engine.SignupDatabase
import xyz.junproject.backend.gitrecord.FakeGitHubRepositories
import xyz.junproject.backend.gitrecord.FakeGitHubRepositories.Companion.INSTALLATION_ID
import xyz.junproject.backend.gitrecord.FakeGitHubRepositories.Companion.OWNER_ID
import xyz.junproject.backend.gitrecord.FakeGitHubRepositories.Companion.REPOSITORY_ID
import xyz.junproject.backend.gitrecord.FakeGitHubRepositories.Reply
import xyz.junproject.backend.gitrecord.api.GitRecordController
import xyz.junproject.backend.gitrecord.infra.GitRecordStore
import xyz.junproject.backend.gitrecord.infra.RedisGitRecordCheckLimit
import xyz.junproject.backend.gitrecord.usecase.GitRecordCheckLimit
import xyz.junproject.backend.gitrecord.usecase.GitRecordClaim
import xyz.junproject.backend.gitrecord.usecase.GitRecordSaver
import xyz.junproject.backend.gitrecord.usecase.GitRecordService
import xyz.junproject.backend.gitrecord.usecase.GitRecords
import xyz.junproject.backend.gitrecord.usecase.NewGitRecordLink
import xyz.junproject.backend.gitrecord.usecase.RequestGate
import xyz.junproject.backend.progress.LogCapture
import xyz.junproject.backend.progress.domain.AccountStatus
import xyz.junproject.backend.progress.domain.ReviewSchedule
import xyz.junproject.backend.progress.engine.AccountEngineRows
import xyz.junproject.backend.progress.infra.ProgressStore
import xyz.junproject.backend.progress.usecase.AccountSessions
import xyz.junproject.backend.progress.usecase.StudyProgressService
import xyz.junproject.backend.quiz.FakeNoteSource
import xyz.junproject.backend.quiz.MutableClock
import xyz.junproject.backend.quiz.domain.QuizQuestion
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor

/** 연결과 저장 — 진짜 PostgreSQL · Redis 와 가짜 GitHub 위에서 요청부터 커밋까지 */
@Tag("engine")
class GitRecordEngineTest {
    companion object {
        private const val PATH = "/api/account/git-record"
        private const val TOPIC = "cs/os/process"
        private const val FILE = "study-record/$TOPIC.md"
        private lateinit var database: SignupDatabase
        private lateinit var application: SignupApplication

        @BeforeAll @JvmStatic fun start() {
            database = SignupDatabase("git_record_engine")
            database.recreate()
            application = database.application(LOGIN)
        }
        @AfterAll @JvmStatic fun stop() = database.close()
    }

    private val logs = LogCapture()
    private val github = FakeGitHubRepositories()
    private val clock = MutableClock(Instant.now())
    private val sessions = AccountSessions(setOf(SignupApplication.CO_OWNER))
    private val store = GitRecordStore(database.jdbc)
    /** 시작했지만 아직 돌리지 않은 저장 */
    private val waiting = ConcurrentLinkedQueue<Runnable>()
    private lateinit var member: Cookie
    private var accountId = 0L

    @BeforeEach fun prepare() {
        database.clear()
        database.redis.keys("account-git-record*")?.takeIf { it.isNotEmpty() }?.let { database.redis.delete(it) }
        database.github.rename(OWNER_ID, FakeGitHubRepositories.LOGIN)
        // 시험 앱의 허용 목록에 든 사람이라 상태는 이 시험의 [sessions] 가 본다
        member = database.member(application, OWNER_ID)
        accountId = database.idOf(OWNER_ID)
        github.push("README.md" to "내 글")
    }
    @AfterEach fun close() { github.close(); logs.close() }

    private fun mockMvc(store: GitRecords = this.store, limit: GitRecordCheckLimit = GitRecordCheckLimit { RequestGate.PASSED }) = ProgressStore(database.jdbc).let { progressStore ->
        val saver = GitRecordSaver(store, github.client(clock), FakeNoteSource(), { _, _, _ -> listOf(QuizQuestion(1, null, "질문", "hash")) }, sessions, clock, logs.requestLog, pause = {})
        MockMvcBuilders.standaloneSetup(GitRecordController(GitRecordService(FakeGitHubRepositories.app, github.client(clock), store, saver,
            StudyProgressService(progressStore, clock, logs.requestLog, accountSessions = sessions), sessions, limit, clock, logs.requestLog, Executor(waiting::add)), logs.requestLog)).build()
    }
    private val web by lazy { mockMvc() }

    private fun saveBody(linkId: Any?) = """{"link_id":"$linkId"}"""
    /** 저장은 따로 주지 않으면 지금 연결의 번호를 싣는다 */
    private fun send(action: String, body: String = if (action == "save") saveBody(shown()?.get("link_id") ?: UUID.randomUUID()) else "{}", through: org.springframework.test.web.servlet.MockMvc = web): MockHttpServletResponse =
        through.perform(post("$PATH/$action").contentType("application/json").content(body).cookie(member)).andReturn().response
    private fun linkBody(id: Long = REPOSITORY_ID, confirmed: Boolean = false) = """{"repository_id":$id,"public_confirmed":$confirmed}"""
    @Suppress("UNCHECKED_CAST")
    private fun shown(): Map<String, Any?>? = dataOf(web.perform(get(PATH).cookie(member)).andReturn().response)["link"] as Map<String, Any?>?
    private fun finishSaves() { while (true) (waiting.poll() ?: return).run() }
    private fun linked() { assertEquals(200, send("link", linkBody()).status); finishSaves() }
    private fun later(minutes: Long = 6) = clock.advance(Duration.ofMinutes(minutes))
    private fun removeLink() { database.jdbc.update("DELETE FROM git_record WHERE account_id = ?", accountId) }
    private fun column(name: String): Any? = database.jdbc.queryForList("SELECT $name FROM git_record").single()[name]
    private fun attempt(githubId: Long = OWNER_ID, topic: String = TOPIC, minute: Long = 1) = database.rows.attempt(database.visitorIdOf(githubId), topic, 1, minute)

    // ── 확인과 연결 ───────────────────────────────────────

    @Test
    fun `확인하고 연결하면 첫 저장이 돌고 상태에 드러난다`() {
        attempt()
        assertNull(shown())
        assertEquals(mapOf("repository" to mapOf("id" to REPOSITORY_ID.toInt(), "name" to FakeGitHubRepositories.REPOSITORY_NAME, "private" to true, "fork" to false)), dataOf(send("check")))
        assertEquals("""{"permissions":{"metadata":"read"}}""", github.received.single { it.path.endsWith("/access_tokens") }.body)
        assertEquals(0, database.count("SELECT count(*) FROM git_record"), "확인은 쓰지 않는다")
        val started = clock.instant()
        @Suppress("UNCHECKED_CAST") val link = dataOf(send("link", linkBody()))["link"] as Map<String, Any?>
        assertEquals(listOf(true, "linked", null, null), listOf(link["saving"], link["state"], link["reason"], link["last_success_at"]))
        assertEquals("https://github.com/settings/installations/$INSTALLATION_ID", link["settings_url"])
        assertError(409, "saving", send("save"))
        finishSaves()
        assertEquals(setOf(FILE), github.recordedPaths())
        val after = shown()!!
        assertEquals(setOf("link_id", "repository_name", "private", "state", "reason", "saving", "last_success_at", "last_attempt_at", "next_manual_save_at", "settings_url", "overdue", "next_auto_save_at"), after.keys)
        assertEquals(false, after["saving"])
        assertTrue(Duration.between(started.plusSeconds(300), Instant.parse(after["next_manual_save_at"] as String)).abs() < Duration.ofMillis(1))
        assertEquals(github.head, column("last_commit_sha"))
        assertEquals(GitRecordSaver.nextMorning(clock.instant()), (column("next_save_at") as java.sql.Timestamp).toInstant())
        assertError(429, "too_soon", send("save"))
        later()
        assertEquals(202, send("save").status)
    }

    @Test
    fun `설치와 저장소가 조건에 맞지 않으면 까닭을 답하고 연결하지 않는다`() {
        val installation = github.installation!!
        val repository = github.repository
        fun refused(status: Int, word: String, change: () -> Unit) {
            change()
            assertError(status, word, send("check"), word)
            assertError(status, word, send("link", linkBody(confirmed = true)), word)
            assertEquals(0, database.count("SELECT count(*) FROM git_record"), word)
            github.installation = installation; github.repository = repository; github.otherRepositories = 0; github.interfere = { null }
        }
        refused(409, "account_mismatch") { github.installation = installation + ("account" to mapOf("id" to 99, "login" to FakeGitHubRepositories.LOGIN)) }
        refused(409, "not_installed") { github.installation = null }
        refused(409, "installation_suspended") { github.installation = installation + ("suspended_at" to "2026-12-01T00:00:00Z") }
        refused(409, "permission_missing") { github.installation = installation + ("permissions" to mapOf("contents" to "read")) }
        refused(409, "permission_missing") { github.installation = installation + ("permissions" to mapOf("metadata" to "read")) }
        refused(409, "all_repositories") { github.installation = installation + ("repository_selection" to "all") }
        refused(409, "too_many_repositories") { github.otherRepositories = 1 }
        refused(409, "no_repository") { github.interfere = { if (it.path == "/installation/repositories") Reply(200, mapOf("total_count" to 0, "repositories" to emptyList<Any>())) else null } }
        refused(409, "account_mismatch") { github.repository = repository + ("owner" to mapOf("id" to 99, "login" to "someone")) }
        refused(409, "repository_archived") { github.repository = repository + ("archived" to true) }
        refused(409, "repository_archived") { github.repository = repository + ("disabled" to true) }
        refused(503, "git_record_misconfigured") { github.interfere = { Reply(401, emptyMap<String, Any>()) } }
        listOf(500, 429, 403, 418).forEach { status -> refused(503, "github_unavailable") { github.interfere = { Reply(status, emptyMap<String, Any>()) } } }
        assertError(409, "repository_changed", send("link", linkBody(id = REPOSITORY_ID + 1)))
        github.repository += "private" to false
        assertError(409, "repository_public", send("link", linkBody()))
        assertEquals(200, send("link", linkBody(confirmed = true)).status)
        database.jdbc.update("DELETE FROM git_record")
        database.jdbc.update("UPDATE account SET github_login = NULL")
        val asked = github.received.size
        assertError(409, "account_mismatch", send("check"))
        assertEquals(asked, github.received.size)
    }

    @Test
    fun `확인하는 사이 끊기거나 다시 연결되거나 허용이 풀리면 연결하지 않는다`() {
        fun during(change: () -> Unit) { github.interfere = { if (it.path == "/installation/repositories") change(); null } }
        val relink = { database.jdbc.update("UPDATE git_record SET link_id = gen_random_uuid()"); Unit }
        linked(); later()
        during(relink)
        assertError(409, "link_changed", send("link", linkBody()))
        during { removeLink() }
        assertError(409, "link_changed", send("link", linkBody()))
        assertNull(store.linkOf(accountId), "끊은 연결이 되살아났다")
        during { if (store.linkOf(accountId) == null) database.jdbc.update("INSERT INTO git_record (account_id, link_id, installation_id, repository_id, repository_name, is_private, state, next_save_at) " +
            "VALUES (?, gen_random_uuid(), 1, 5, '다른 창', true, 'linked', now())", accountId) }
        assertError(409, "link_changed", send("link", linkBody()))
        assertEquals(5L, column("repository_id"))
        removeLink()
        during { database.setStatus(OWNER_ID, "suspended") }
        assertError(401, "login_required", send("link", linkBody()))
        assertNull(store.linkOf(accountId))
    }

    @Test
    fun `같은 저장소로 다시 연결하면 지난 저장이 남고 다른 저장소면 비운다`() {
        attempt()
        linked()
        assertNotNull(column("last_commit_sha"))
        val before = listOf(column("last_success_at"), column("last_attempt_at"), column("last_commit_sha"), column("link_id"))
        database.jdbc.update("UPDATE git_record SET state = 'stopped', reason = 'became_public', failures = 4")
        val body = dataOf(send("link", linkBody()))["link"] as Map<*, *>
        assertEquals(false, body["saving"], "5분 안이라 저장은 시작하지 못해도 연결은 된다")
        assertEquals(before.dropLast(1), listOf(column("last_success_at"), column("last_attempt_at"), column("last_commit_sha")))
        assertNotEquals(before.last(), column("link_id"))
        assertEquals(listOf("linked", null, 0), listOf(column("state"), column("reason"), column("failures")))
        github.repository += "id" to REPOSITORY_ID + 1
        assertEquals(true, (dataOf(send("link", linkBody(id = REPOSITORY_ID + 1)))["link"] as Map<*, *>)["saving"])
        assertEquals(listOf(null, null), listOf(column("last_success_at"), column("last_commit_sha")))
    }

    @Test
    fun `확인과 연결은 합쳐 분당 다섯 번이고 셀 수 없으면 GitHub 을 부르지 않는다`() {
        val limited = mockMvc(limit = RedisGitRecordCheckLimit(database.redis, clock))
        repeat(4) { assertEquals(200, send("check", through = limited).status) }
        assertEquals(200, send("link", linkBody(), limited).status)
        val asked = github.received.size
        assertError(429, "too_many_requests", send("check", through = limited))
        assertError(503, "storage_unavailable", send("check", through = mockMvc(limit = { RequestGate.UNAVAILABLE })))
        assertEquals(asked, github.received.size)
        clock.advance(Duration.ofMinutes(1))
        assertEquals(200, send("check", through = limited).status)
    }

    @Test
    fun `연결 줄을 쓴 뒤의 DB 오류는 연결의 성공을 바꾸지 않는다`() {
        linked()
        val lastSuccess = shown()!!["last_success_at"]
        later()
        /** 줄을 쓴 뒤의 차지([failsClaim])나 다시 읽기가 실패하는 저장소 */
        class FailingAfterWrite(private val failsClaim: Boolean, private val written: GitRecords = store) : GitRecords by written {
            private var wrote = false
            private var claimed = false
            private fun broken(): Nothing = throw DataAccessResourceFailureException("DB")
            override fun writeLink(accountId: Long, expected: UUID?, link: NewGitRecordLink, permitted: List<AccountStatus>, now: Instant) =
                written.writeLink(accountId, expected, link, permitted, now).also { wrote = true }
            override fun claim(accountId: Long, linkId: UUID, claimId: UUID, permitted: List<AccountStatus>, now: Instant, until: Instant, attemptedBefore: Instant) =
                if (failsClaim) broken() else written.claim(accountId, linkId, claimId, permitted, now, until, attemptedBefore).also { claimed = true }
            override fun linkOf(accountId: Long) = if (wrote && claimed) broken() else written.linkOf(accountId)
        }
        listOf(true, false).forEach { failsClaim ->
            val response = send("link", linkBody(), mockMvc(FailingAfterWrite(failsClaim)))
            val link = dataOf(response, "차지의 실패 $failsClaim")["link"] as Map<*, *>
            assertEquals(listOf(!failsClaim, "linked", null, FakeGitHubRepositories.REPOSITORY_NAME, lastSuccess),
                listOf(link["saving"], link["state"], link["reason"], link["repository_name"], link["last_success_at"]))
            assertNotNull(store.linkOf(accountId))
        }
    }

    @Test
    fun `저장을 시작한 뒤의 읽기 실패는 저장의 시작을 바꾸지 않는다`() {
        attempt()
        linked()
        later()
        val before = shown()!!
        /** 차지한 뒤의 읽기만 실패하는 저장소 */
        class FailingAfterClaim(private val written: GitRecords = store) : GitRecords by written {
            private var claimed = false
            override fun claim(accountId: Long, linkId: UUID, claimId: UUID, permitted: List<AccountStatus>, now: Instant, until: Instant, attemptedBefore: Instant) =
                written.claim(accountId, linkId, claimId, permitted, now, until, attemptedBefore).also { claimed = true }
            override fun linkOf(accountId: Long) = if (claimed) throw DataAccessResourceFailureException("DB") else written.linkOf(accountId)
        }
        val response = send("save", through = mockMvc(FailingAfterClaim()))
        assertEquals(202, response.status)
        val link = (bodyOf(response)["data"] as Map<*, *>)["link"]
        assertEquals(before + mapOf("saving" to true, "last_attempt_at" to clock.instant().toString(), "next_manual_save_at" to clock.instant().plusSeconds(300).toString(),
            "next_auto_save_at" to null), link)
        assertEquals(1, waiting.size)
    }

    @Test
    fun `GitHub 의 확인이 길어지면 다음 호출을 하지 않는다`() {
        listOf("/installation" to 1, "/access_tokens" to 2).forEach { (slow, calls) ->
            val before = github.received.size
            github.interfere = { if (it.path.endsWith(slow)) clock.advance(Duration.ofSeconds(36)); null }
            assertError(503, "github_unavailable", send("check"), slow)
            assertEquals(calls, github.received.size - before)
        }
    }

    // ── 차지 ─────────────────────────────────────────────

    @Test
    fun `동시에 차지해도 하나만 얻고 기한이 지나면 다시 얻는다`() {
        linked(); later()
        val now = clock.instant()
        val gate = CountDownLatch(1)
        val permitted = listOf(AccountStatus.APPROVED)
        val linkId = store.linkOf(accountId)!!.linkId
        val claims = (1..6).map { database.later { gate.await(); GitRecordStore(database.jdbc).claim(accountId, linkId, UUID.randomUUID(), permitted, now, now.plusSeconds(900), now.minusSeconds(300)) } }
        gate.countDown()
        assertEquals(1, claims.count { database.resultOf(it) != null })
        // 5분은 지났지만 차지가 살아 있다
        val second = now.plusSeconds(600)
        assertNull(store.claim(accountId, linkId, UUID.randomUUID(), permitted, second, second.plusSeconds(900), second.minusSeconds(300)))
        clock.instant = now.plusSeconds(901)
        assertEquals(listOf(false, "interrupted"), shown()!!.let { listOf(it["saving"], it["reason"]) })
        assertEquals(202, send("save").status)
        assertNull(store.claim(accountId, linkId, UUID.randomUUID(), emptyList(), clock.instant().plusSeconds(9999), clock.instant(), clock.instant().plusSeconds(9999)), "허용되지 않으면 얻지 못한다")
    }

    @Test
    fun `자리가 다 찼으면 차지하지 않고 연결이 없으면 그렇게 답한다`() {
        assertError(409, "not_linked", send("save"))
        linked(); later()
        val people = listOf(6001L, 6002L).map { githubId -> database.member(application, githubId).also {
            database.jdbc.update("INSERT INTO git_record (account_id, link_id, installation_id, repository_id, repository_name, is_private, state, next_save_at) " +
                "VALUES (?, gen_random_uuid(), 1, 5, 'x', true, 'linked', now())", database.idOf(githubId))
        } }
        val mine = member
        people.forEach { member = it; assertEquals(202, send("save").status) }
        member = mine
        assertError(503, "busy", send("save"))
        assertEquals(0, database.count("SELECT count(*) FROM git_record WHERE account_id = ? AND claim_id IS NOT NULL", accountId))
        finishSaves()
        assertEquals(202, send("save").status, "끝난 저장은 자리를 돌려준다")
    }

    /** 차지하는 문장의 바로 앞에 [before], 뒤에 [after] 가 끼어드는 저장소 */
    private inner class AroundClaim(private val before: () -> Unit, private val after: () -> Unit = {}) : GitRecords by store {
        override fun claim(accountId: Long, linkId: UUID, claimId: UUID, permitted: List<AccountStatus>, now: Instant, until: Instant, attemptedBefore: Instant): GitRecordClaim? {
            before()
            return store.claim(accountId, linkId, claimId, permitted, now, until, attemptedBefore).also { after() }
        }
    }
    private fun row(): Map<String, Any?> = database.jdbc.queryForList("SELECT * FROM git_record").single()
    private fun relink() { database.jdbc.update("UPDATE git_record SET link_id = gen_random_uuid(), repository_id = 5, claim_id = NULL, claimed_until = NULL") }

    @Test
    fun `화면이 본 연결이 아니면 저장을 시작하지 않고 줄과 자리와 저장소가 그대로다`() {
        attempt()
        linked()
        val seen = shown()!!["link_id"]
        attempt(minute = 2)
        assertEquals(200, send("link", linkBody()).status)
        later()
        val before = row()
        val asked = github.received.size
        // 동시 저장의 자리(2)보다 많이 누른다
        repeat(3) { assertError(409, "link_changed", send("save", saveBody(seen))) }
        assertEquals(before, row())
        assertEquals(0, waiting.size)
        assertEquals(asked, github.received.size)
        assertEquals(202, send("save", saveBody(before["link_id"])).status)
        assertError(409, "link_changed", send("save", saveBody(seen)), "저장 중보다 먼저 본다")
        finishSaves()
        assertError(409, "link_changed", send("save", saveBody(seen)), "5분 제한보다 먼저 본다")
        assertTrue(github.received.drop(asked).any { it.writes }, "맞는 번호의 저장은 올라간다")
        removeLink()
        assertError(409, "not_linked", send("save", saveBody(seen)))
    }

    @Test
    fun `차지하기 직전에 다시 연결되면 저장을 시작하지 않는다`() {
        attempt()
        linked()
        attempt(minute = 2)
        later()
        val asked = github.received.size
        lateinit var relinked: Map<String, Any?>
        val interrupted = mockMvc(AroundClaim(before = { relink(); relinked = row() }))
        repeat(3) {
            assertError(409, "link_changed", send("save", through = interrupted))
            assertEquals(relinked, row())
        }
        // 차지하는 문장이 줄을 기다리는 동안
        val seen = saveBody(row()["link_id"])
        val replaced = UUID.randomUUID()
        val waited = database.whileHolding("SELECT 1 FROM git_record WHERE account_id = $accountId FOR UPDATE") { held ->
            database.later { send("save", seen) }.also {
                database.rows.awaitBlocked()
                held.update("UPDATE git_record SET link_id = ? WHERE account_id = ?", replaced, accountId)
            }
        }
        assertError(409, "link_changed", database.resultOf(waited))
        assertEquals(relinked + mapOf("link_id" to replaced), row())
        assertError(409, "not_linked", send("save", through = mockMvc(AroundClaim(before = { removeLink() }))))
        assertEquals(0, waiting.size)
        assertEquals(asked, github.received.size)
    }

    @Test
    fun `연결한 뒤 첫 저장을 차지하기 직전에 다른 창이 다시 연결하면 첫 저장은 시작하지 않고 연결은 성공이다`() {
        attempt()
        lateinit var relinked: Map<String, Any?>
        val response = send("link", linkBody(), mockMvc(AroundClaim(before = { relink(); relinked = row() })))
        assertEquals(200, response.status, response.contentAsString)
        assertEquals(relinked, row())
        assertEquals(0, waiting.size)
        assertEquals(0, github.writes.size)
    }

    @Test
    fun `차지하지 못한 까닭은 그 사이 돌던 저장이 끝나도 저장 중이고 허용이 풀렸으면 로그인이다`() {
        linked(); later()
        val busy = AroundClaim(
            before = { database.jdbc.update("UPDATE git_record SET claim_id = gen_random_uuid(), claimed_until = ?", java.sql.Timestamp.from(clock.instant().plusSeconds(60))) },
            after = { database.jdbc.update("UPDATE git_record SET claim_id = NULL, claimed_until = NULL") })
        assertError(409, "saving", send("save", through = mockMvc(busy)))
        assertError(401, "login_required", send("save", through = mockMvc(AroundClaim(before = { database.setStatus(OWNER_ID, "suspended") }))))
        assertEquals(0, waiting.size)
    }

    // ── 올리기 직전 ───────────────────────────────────────

    @Test
    fun `올리기 전에 끝난 끊기 · 탈퇴 · 정지 · 기록 지우기 · 다시 연결이 있으면 브랜치는 그대로다`() {
        val changes = linkedMapOf<String, () -> Unit>(
            "끊기" to { removeLink() },
            "정지" to { database.setStatus(OWNER_ID, "suspended") },
            "기록 지우기" to { database.jdbc.update("DELETE FROM study_visitor WHERE account_id = ?", accountId) },
            "지우고 다시 로그인" to { database.jdbc.update("DELETE FROM study_visitor WHERE account_id = ?", accountId); application.browser().signIn(OWNER_ID) },
            "다시 연결" to { database.jdbc.update("UPDATE git_record SET link_id = gen_random_uuid(), claim_id = NULL, claimed_until = NULL") },
            "다른 저장소" to { database.jdbc.update("UPDATE git_record SET repository_id = 5") },
            "탈퇴" to { database.jdbc.update("DELETE FROM study_visitor WHERE account_id = ?", accountId); database.jdbc.update("DELETE FROM account WHERE id = ?", accountId) },
        )
        changes.forEach { (what, change) ->
            database.clear()
            member = database.member(application, OWNER_ID)
            accountId = database.idOf(OWNER_ID)
            attempt()
            assertEquals(200, send("link", linkBody()).status, what)
            var reached = false
            github.interfere = { if (it.method == "POST" && it.path.endsWith("/git/commits")) { reached = true; change() }; null }
            val before = github.head
            finishSaves()
            github.interfere = { null }
            assertTrue(reached, what)
            assertEquals(before, github.head, "$what: 올라갔다")
            assertEquals(0, database.count("SELECT count(*) FROM git_record WHERE claim_id IS NOT NULL OR last_success_at IS NOT NULL OR reason IS NOT NULL"), what)
        }
    }

    @Test
    fun `올리기 전에 차지의 기한이 지났으면 브랜치는 그대로다`() {
        attempt()
        assertEquals(200, send("link", linkBody()).status)
        var reached = false
        github.interfere = {
            if (it.method == "POST" && it.path.endsWith("/git/commits")) {
                reached = true
                database.jdbc.update("UPDATE git_record SET claimed_until = ?", java.sql.Timestamp.from(clock.instant().minusSeconds(1)))
            }
            null
        }
        val before = github.head
        finishSaves()
        assertTrue(reached)
        assertEquals(before, github.head)
        assertNull(column("last_success_at"))
    }

    // ── 파일의 내용 ───────────────────────────────────────

    @Test
    fun `그 계정의 보이는 기록만 싣는다`() {
        database.member(application, 6001)
        val mine = attempt()
        val theirs = attempt(6001)
        attempt(6001, "cs/os/thread")
        val visitor = database.visitorIdOf(OWNER_ID)
        val rows = database.rows
        val undecided = rows.learnAttempt(visitor, TOPIC, 1, 2)
        val reviewed = rows.reviewAttempt(visitor, TOPIC, 1, 3).also { rows.grade(it, 4, "PARTIAL") }
        rows.learnAttempt(visitor, "cs/os/hidden", 1, 2)
        rows.reading(visitor, "cs/os/read", true, 1)
        rows.reading(visitor, "cs/os/unread", true, 1); rows.reading(visitor, "cs/os/unread", false, 2)
        rows.prediction(visitor, "cs/os/predicted", "s", 1); rows.contrast(visitor, "cs/os/contrasted", "s", 1); rows.connection(visitor, "cs/os/connected", 1, 1)
        linked()
        assertEquals(listOf("connected", "contrasted", "predicted", "process", "read").map { "study-record/cs/os/$it.md" }, github.recordedPaths().toList())
        val text = github.textAt(github.head!!, FILE)!!
        assertTrue(text.contains("답 $mine") && text.contains("답 $reviewed"), text)
        assertFalse(text.contains("$theirs") || text.contains("$undecided"), text)
        assertTrue(text.contains(Regex("### .* · 복습 · 부분 · 바꾼 질문\n")), text)
        assertTrue(text.contains("- 질문 1: 부분 1번 · 채점 안 함 1번 · 다음 복습 "), text)
    }

    @Test
    fun `답을 낸 뒤 포기한 복습도 포기라고 적는다`() {
        val visitor = database.visitorIdOf(OWNER_ID)
        val rows = database.rows
        val gaveUp = rows.reviewAttempt(visitor, TOPIC, 1, 1).also { rows.grade(it, 2, "WRONG") }
        database.jdbc.update("UPDATE review_attempt SET give_up_id = gen_random_uuid() WHERE attempt_id = ?", gaveUp)
        rows.reviewAttempt(visitor, TOPIC, 1, 3).also { rows.grade(it, 4, "WRONG") }
        linked()
        val titles = github.textAt(github.head!!, FILE)!!.lines().filter { it.startsWith("### ") }.map { it.substringAfter(" · ") }
        assertEquals(listOf("복습 · 틀림 · 바꾼 질문", "복습 · 틀림 · 포기 · 바꾼 질문"), titles)
    }

    @Test
    fun `도움을 받은 맞음의 다음 복습은 그 이튿날이다`() {
        val visitor = database.visitorIdOf(OWNER_ID)
        val rows = database.rows
        val twoDaysLater = 1L + 2 * 24 * 60
        rows.attempt(visitor, TOPIC, 1, 1).also { rows.grade(it, 1) }
        val helped = rows.learnAttempt(visitor, TOPIC, 1, twoDaysLater).also { rows.grade(it, twoDaysLater) }
        database.jdbc.update("UPDATE study_attempt SET hints_used = 1 WHERE attempt_id = ?", helped)
        linked()
        val nextDay = ReviewSchedule.dateOf(AccountEngineRows.at(twoDaysLater).toInstant()).plusDays(1)
        val text = github.textAt(github.head!!, FILE)!!
        assertTrue(text.contains("- 질문 1: 맞음 2번 · 다음 복습 $nextDay\n"), text)
    }

    @Test
    fun `기록을 지워도 연결은 남고 계정이 지워지면 함께 지워진다`() {
        linked()
        database.jdbc.update("DELETE FROM study_visitor WHERE account_id = ?", accountId)
        assertNotNull(store.linkOf(accountId))
        database.jdbc.update("DELETE FROM account WHERE id = ?", accountId)
        assertEquals(0, database.count("SELECT count(*) FROM git_record"))
    }

    // ── 실패와 끊기 ───────────────────────────────────────

    @Test
    fun `실패가 이어지면 늦추고 모르는 거절은 세 번에 멈추며 성공하면 돌아온다`() {
        attempt()
        linked()
        fun saveWith(status: Int): List<Any?> {
            later()
            github.interfere = { if (it.path == "/installation/repositories") Reply(status, emptyMap<String, Any>()) else null }
            assertEquals(202, send("save").status)
            finishSaves()
            github.interfere = { null }
            return listOf(column("state"), column("reason"), column("failures"), Duration.between(clock.instant(), (column("next_save_at") as java.sql.Timestamp).toInstant()).toMinutes() in 59..60)
        }
        assertEquals(listOf("linked", "rejected", 1, true), saveWith(418))
        assertEquals(listOf("linked", "github_unavailable", 2, true), saveWith(500))
        assertEquals(listOf("linked", "github_unavailable", 3), saveWith(500).take(3))
        assertEquals(GitRecordSaver.nextMorning(clock.instant()), (column("next_save_at") as java.sql.Timestamp).toInstant())
        assertEquals(listOf("linked", "rejected", 4), saveWith(418).take(3))
        assertEquals(listOf("stopped", "rejected", 5), saveWith(418).take(3))
        assertEquals(listOf("stopped", "rejected", 6), saveWith(500).take(3), "멈춘 것은 다른 실패로 풀리지도 까닭이 바뀌지도 않는다")
        database.jdbc.update("UPDATE git_record SET claim_id = gen_random_uuid(), claimed_until = ?", java.sql.Timestamp.from(clock.instant().minusSeconds(1)))
        assertEquals(listOf("stopped", "rejected", false), shown()!!.let { listOf(it["state"], it["reason"], it["saving"]) }, "도중에 끊겨도 멈춘 까닭을 보인다")
        github.repository += "archived" to true
        later(); send("save"); finishSaves()
        assertEquals(listOf("stopped", "repository_gone"), listOf(column("state"), column("reason")), "새로 멈추는 까닭으로는 바뀐다")
        github.repository += "archived" to false
        github.repository += "name" to "renamed"
        later()
        assertEquals(202, send("save").status)
        finishSaves()
        assertEquals(listOf("linked", null, "renamed"), shown()!!.let { listOf(it["state"], it["reason"], it["repository_name"]) })
        assertEquals(0, column("failures"))
        github.repository += "private" to false
        later(); send("save"); finishSaves()
        assertEquals(listOf("stopped", "became_public", true), shown()!!.let { listOf(it["state"], it["reason"], it["private"]) })
    }

    @Test
    fun `화면이 본 연결만 끊고 두 번째는 없던 것이라고 답한다`() {
        fun body(linkId: Any?) = """{"confirm":"unlink","link_id":"$linkId"}"""
        linked()
        val seen = shown()!!["link_id"]
        assertEquals(column("link_id").toString(), seen)
        assertEquals(200, send("link", linkBody()).status)
        assertError(409, "link_changed", send("unlink", body(seen)), "다른 창에서 다시 연결했다")
        val now = shown()!!["link_id"]
        assertNotEquals(seen, now)
        assertEquals(mapOf("unlinked" to true), dataOf(send("unlink", body(now))))
        assertEquals(mapOf("unlinked" to false), dataOf(send("unlink", body(now))))
        assertNull(shown())
    }
}
