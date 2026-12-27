package xyz.junproject.backend.account.engine

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import jakarta.servlet.http.Cookie
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary
import org.springframework.dao.DataAccessResourceFailureException
import org.springframework.data.redis.connection.RedisStandaloneConfiguration
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.annotation.DirtiesContext
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.web.context.WebApplicationContext
import xyz.junproject.backend.account.AccountBed
import xyz.junproject.backend.account.CodeNamesAccount
import xyz.junproject.backend.account.FakeGitHub
import xyz.junproject.backend.account.LOGIN_COOKIE
import xyz.junproject.backend.account.VISITOR_COOKIE
import xyz.junproject.backend.account.assertNoSecrets
import xyz.junproject.backend.account.assertRejected
import xyz.junproject.backend.account.infra.LoginStateConsumption
import xyz.junproject.backend.account.usecase.GitHubIdentityPort
import xyz.junproject.backend.account.usecase.LoginStatePort
import xyz.junproject.backend.chat.usecase.ChatHistoryPort
import xyz.junproject.backend.content.usecase.NoteSourcePort
import xyz.junproject.backend.content.usecase.TreeService
import xyz.junproject.backend.learning.report.ReportClient
import xyz.junproject.backend.learning.report.ReportFixture
import xyz.junproject.backend.learning.report.ReportFixture.PLAIN
import xyz.junproject.backend.learning.report.ReportFixture.PLAIN_OTHER
import xyz.junproject.backend.learning.report.ReportWorld
import xyz.junproject.backend.progress.LogCapture
import xyz.junproject.backend.progress.domain.Grade
import xyz.junproject.backend.progress.domain.ReviewSchedule
import xyz.junproject.backend.progress.domain.VisitorToken
import xyz.junproject.backend.progress.engine.AccountEngineRows
import xyz.junproject.backend.progress.engine.EngineSupport
import xyz.junproject.backend.progress.infra.AccountTransactionStage
import xyz.junproject.backend.progress.infra.ProgressStore
import xyz.junproject.backend.progress.usecase.AccountSessions
import xyz.junproject.backend.progress.usecase.AnswerSubmission
import xyz.junproject.backend.progress.usecase.PurgeOutcome
import xyz.junproject.backend.progress.usecase.StudyProgressService
import xyz.junproject.backend.quiz.FakeChatHistory
import xyz.junproject.backend.quiz.FakeNoteSource
import xyz.junproject.backend.quiz.MutableClock
import xyz.junproject.backend.shared.infra.RedisVisitorQuota
import xyz.junproject.backend.shared.infra.RequestLog
import xyz.junproject.backend.study.RetrieveFixture
import java.net.URI
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

/**
 * 로그인의 흐름 전체 — 실제 앱의 문맥(기존 API) · 실제 `/api/account/…` · 실제 PostgreSQL · 실제 Redis. GitHub 과 글 저장소만 가짜다.
 * 브라우저가 겪는 것으로 본다: 쿠키 상자를 든 [xyz.junproject.backend.account.Browser] 가 로그인하고, 같은 쿠키로 기존 API 를 부른다.
 * 설계 study-note 저장소 `…/learning-path/t7-login-design.md` 9.1 의 T-I… — 구현을 보지 않고 썼다.
 */
@Tag("engine")
@SpringBootTest(
    properties = [
        "study.db.url=jdbc:postgresql://127.0.0.1:1/study",
        "study.db.user=study",
        "study.db.password=unused",
        "management.health.redis.enabled=false",
    ],
)
@Import(AccountFlowEngineTest.Wiring::class)
@DirtiesContext
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AccountFlowEngineTest {

    /** 실제 Redis 의 표시를 감싼다 — 원천을 차지하기 직전에 끼어들 수 있다 */
    class HookedLoginStates(private val inner: LoginStatePort) : LoginStatePort by inner {
        @Volatile var beforeClaim: () -> Unit = {}
        override fun claimSource(anonymousTokenHash: String, githubId: Long) = run { beforeClaim(); inner.claimSource(anonymousTokenHash, githubId) }
    }

    /** 문맥이 뜰 때(엔진 테스트를 돌 때)에만 접속을 만든다 */
    class EngineWorld {
        val pool = HikariDataSource(HikariConfig().apply {
            jdbcUrl = "${EngineSupport.databaseUrl}?currentSchema=$SCHEMA"
            username = EngineSupport.databaseUser; password = EngineSupport.databasePassword
            maximumPoolSize = 12
        })
        val jdbc = JdbcTemplate(pool)
        @Volatile var atMergeStage: (AccountTransactionStage) -> Unit = {}
        val store = ProgressStore(jdbc, mergeHook = { atMergeStage(it) })
        val notes = FakeNoteSource()
        val clock = MutableClock(NOW)
        val logs = LogCapture()
        val chatHistory = FakeChatHistory()
        /** 지금의 허용 목록 — 비면 기능이 꺼진 것이다 */
        val allowed: MutableSet<Long> = ConcurrentHashMap.newKeySet()
        val progress = StudyProgressService(store, clock, logs.requestLog, accountSessions = AccountSessions(allowed))
        val redisFactory = URI.create(requireNotNull(System.getenv("BACKEND_TEST_REDIS_URL")?.takeIf { it.isNotBlank() }) {
            "BACKEND_TEST_REDIS_URL 이 없다 — scripts/engine-test.sh 로 돌린다"
        }).let { LettuceConnectionFactory(RedisStandaloneConfiguration(it.host, if (it.port > 0) it.port else 6379)) }.apply { afterPropertiesSet(); start() }
        val redis = StringRedisTemplate(redisFactory)
        val loginStates = HookedLoginStates(LoginStateConsumption(redis, clock, RedisVisitorQuota.deriveHashKey("test-runner-secret")))
    }

    companion object {
        const val SCHEMA = "account_flow_engine"
        const val ALICE = 4242L
        const val BORA = 5353L
        val NOW: Instant = ReportWorld.NOW
        val DAY: Duration = Duration.ofDays(1)
        val engine: EngineWorld by lazy { EngineWorld() }
    }

    @TestConfiguration(proxyBeanMethods = false)
    class Wiring {
        @Bean @Primary fun accountFlowNotes(): NoteSourcePort = engine.notes
        @Bean @Primary fun accountFlowRequestLog(): RequestLog = engine.logs.requestLog
        @Bean @Primary fun accountFlowClock(): Clock = engine.clock
        @Bean @Primary fun accountFlowChatHistory(): ChatHistoryPort = engine.chatHistory
        @Bean @Primary fun accountFlowProgress(): StudyProgressService = engine.progress
    }

    @Autowired private lateinit var context: WebApplicationContext
    @Autowired private lateinit var treeService: TreeService
    private val administration = EngineSupport.administration(size = 2)
    private val administrationJdbc = JdbcTemplate(administration)
    private val jdbc get() = engine.jdbc
    private lateinit var rows: AccountEngineRows
    private lateinit var client: ReportClient
    private lateinit var github: CodeNamesAccount
    private lateinit var bed: AccountBed
    private val helper = ReportWorld()              // 글의 계산(절 id · 질문 해시)만 — 기록은 실제 저장소에
    private val threads = Executors.newCachedThreadPool()
    /** 이 시험이 시작한 시각 */
    private var startedAt = NOW

    @BeforeEach
    fun reset() {
        EngineSupport.recreateSchema(administrationJdbc, SCHEMA)
        engine.store.createSchema()
        clearRedis()
        engine.atMergeStage = {}
        engine.loginStates.beforeClaim = {}
        // 새 방문자의 분당 상한은 앱의 문맥이 기억한다 — 시험마다 다른 분에서 시작한다
        startedAt = startedAt.plus(Duration.ofMinutes(2))
        engine.clock.instant = startedAt
        engine.allowed.clear(); engine.allowed += listOf(ALICE, BORA)
        rows = AccountEngineRows(jdbc, engine.store, administrationJdbc)
        install(ReportFixture.baseFiles())
        client = ReportClient(MockMvcBuilders.webAppContextSetup(context).build(), helper)
        github = CodeNamesAccount()
        bed = bedWith(github)
    }

    private fun clearRedis() { engine.redis.keys("account-login*")?.takeIf { it.isNotEmpty() }?.let { engine.redis.delete(it) } }

    private fun install(files: Map<String, String>) {
        val sha = ReportFixture.freshSha()
        listOf(engine.notes, helper.notes).forEach { notes ->
            notes.head = sha
            notes.current.clear()
            files.forEach { (path, text) -> notes.history[sha to path] = text; notes.current[path] = text }
        }
        treeService.rebuild("account-flow-engine", sha)
    }

    private fun bedWith(github: GitHubIdentityPort, allowed: Set<Long> = setOf(ALICE, BORA)) =
        AccountBed(engine.store, engine.progress, engine.loginStates, github, engine.clock, engine.logs, allowed)

    @AfterAll
    fun close() {
        threads.shutdownNow()
        clearRedis()
        administrationJdbc.execute("DROP SCHEMA IF EXISTS $SCHEMA CASCADE")
        engine.pool.close()
        administration.close()
        engine.redisFactory.destroy()
        engine.logs.close()
        helper.logs.close()
    }

    // ── 도우미 ────────────────────────────────────────────

    private fun <T> later(work: () -> T): Future<T> = threads.submit(Callable { work() })
    private fun <T> Future<T>.result(): T = get(30, TimeUnit.SECONDS)

    /** 답 하나를 낸 익명 방문자의 쿠키 */
    private fun anonymous(topic: String = PLAIN, number: Int = 1): Cookie {
        val token = VisitorToken.issue()
        engine.store.createVisitor(VisitorToken.hash(token), ReviewSchedule.dateOf(engine.clock.instant()), engine.clock.instant())
        return Cookie(VISITOR_COOKIE, token).also { client.ok(client.quizAnswer(topic, number, it), "답") }
    }

    private fun attemptsSeenBy(cookie: Cookie?): Any? = client.data(client.myRecords(cookie))["quiz_attempts"]
    private fun historyOf(cookie: Cookie?): Any? = client.data(client.history(cookie))["progress"]
    private fun deleteMyRecords(vararg cookies: Cookie): MockHttpServletResponse = client.perform(MockMvcRequestBuilders.delete("/api/quiz/my-records").cookie(*cookies))
    private fun count(sql: String, vararg arguments: Any) = rows.count(sql, *arguments)

    private fun ownerIdOf(githubId: Long): Long? = jdbc.queryForList(
        "SELECT v.id FROM study_visitor v JOIN account a ON a.id = v.account_id WHERE a.github_id = ?", Long::class.java, githubId).singleOrNull()
    private fun githubIdOf(session: Cookie): Long = jdbc.queryForObject(
        "SELECT a.github_id FROM account_session s JOIN account a ON a.id = s.account_id WHERE s.token_hash = ?", Long::class.java, VisitorToken.hash(session.value))!!
    private fun attemptsOwnedBy(githubId: Long): Int = ownerIdOf(githubId)?.let { engine.store.countAttempts(it) } ?: 0
    private fun expiryOf(session: Cookie): Instant =
        jdbc.queryForObject("SELECT expires_at FROM account_session WHERE token_hash = ?", java.sql.Timestamp::class.java, VisitorToken.hash(session.value))!!.toInstant()

    // ── 허용 목록 · 비밀값 ─────────────────────────────────

    @Test
    fun `T-I1 허용 목록 밖의 계정이 돌아오면 어떤 표도 바뀌지 않고 브라우저의 기록은 그대로 보인다`() {
        val visitor = anonymous()
        val before = rows.snapshot()
        listOf(1L, ALICE + 1, Long.MAX_VALUE).forEach { stranger ->
            val browser = bed.browser(visitor)
            assertRejected("not_allowed", browser.loginAs(stranger), "$stranger")
            assertEquals(visitor.value, browser.visitor?.value)
        }
        assertEquals(before, rows.snapshot())
        assertEquals(1, attemptsSeenBy(visitor))
        assertTrue(engine.redis.keys("account-login-source*").isNullOrEmpty(), "로그인할 수 없는 계정이 익명 기록을 차지했다")
        assertEquals(ALICE, githubIdOf(bed.browser(visitor).signIn(ALICE)))
    }

    @Test
    fun `T-I7 GitHub 의 토큰과 code 와 열쇠는 DB 에도 Redis 에도 로그에도 응답에도 없다`() {
        val code = "CODE-MARKER-0123456789"
        FakeGitHub().use { fakeGitHub ->
            val realClient = bedWith({ presented, verifier -> fakeGitHub.client(Duration.ofSeconds(20)).identify(presented, verifier) })
            val visitor = anonymous()
            val logsBefore = engine.logs.lines.size
            val browser = realClient.browser(visitor).start("/learn")
            val login = browser.login!!
            val verifier = browser.verifier
            val response = browser.callback(code)
            assertEquals("ok", AccountBed.resultOf(response), response.contentAsString)
            val session = browser.visitor!!
            assertEquals(1, attemptsSeenBy(session))

            val neverStored = mapOf("GitHub 토큰" to FakeGitHub.ACCESS_TOKEN, "code" to code, "state" to browser.state, "verifier" to verifier, "로그인 쿠키" to login.value,
                "client secret" to FakeGitHub.CLIENT_SECRET, "서명 열쇠" to AccountBed.LOGIN_SECRET, "세션 토큰" to session.value, "익명 토큰" to visitor.value)
            val database = rows.snapshot().flatMap { (table, contents) -> contents.map { "$table $it" } }
            val redisKeys = engine.redis.keys("*").orEmpty()
            val redisValues = redisKeys.map { "$it=${engine.redis.opsForValue().get(it)}" }
            assertTrue(redisKeys.any { it.startsWith("account-login") }, "준비: Redis 에 표시가 없다")
            assertNoSecrets(database, neverStored, "DB")
            assertNoSecrets(redisValues, neverStored, "Redis")
            assertNoSecrets(engine.logs.lines.drop(logsBefore), neverStored, "로그")
            assertNoSecrets(listOf(response.contentAsString), neverStored, "응답")
            assertNoSecrets(engine.logs.lines.drop(logsBefore), mapOf("GitHub 이름" to "octo-cat"), "로그")
        }
    }

    // ── 토큰과 기록 주인 ──────────────────────────────────

    @Test
    fun `T-I4b T-I10 로그인 전의 익명 토큰은 입양이든 합치기든 그 뒤 계정의 어떤 기록에도 닿지 않는다`() {
        repeat(2) { round ->
            val visitor = anonymous(number = round + 1)
            val attemptId = jdbc.queryForObject("SELECT attempt_id FROM quiz_attempt ORDER BY submitted_at DESC, question_number DESC LIMIT 1", UUID::class.java)!!
            val session = bed.browser(visitor).signIn(ALICE)
            assertNotEquals(visitor.value, session.value)
            assertEquals(round + 1, attemptsSeenBy(session), "($round) 계정의 기록")
            assertEquals(0, attemptsSeenBy(visitor), "($round) 옛 토큰")
            assertEquals("none", historyOf(visitor), "($round) 옛 토큰의 히스토리")
            assertNotEquals("none", historyOf(session))
            assertEquals(404, client.quizGrade(attemptId, "WRONG", visitor).status, "($round) 옛 토큰의 채점")
            assertEquals(0, client.data(deleteMyRecords(visitor))["deleted_attempts"], "($round) 옛 토큰의 지우기")
            assertEquals(round + 1, attemptsOwnedBy(ALICE))
            assertEquals(0, count("SELECT count(*) FROM quiz_grade"))
        }
    }

    @Test
    fun `T-I4a 다른 계정으로 바꿔 로그인하면 앞 계정의 기록은 그대로이고 그 세션만 끝난다`() {
        val browser = bed.browser(anonymous())
        val aliceHere = browser.signIn(ALICE)
        val aliceElsewhere = bed.browser().signIn(ALICE)
        val boraHere = browser.signIn(BORA)
        assertEquals(1, attemptsOwnedBy(ALICE))
        assertEquals(0, attemptsOwnedBy(BORA))
        assertEquals(0, attemptsSeenBy(boraHere))
        assertEquals("none", historyOf(aliceHere), "바꾸기 전의 세션 토큰이 아직 듣는다")
        assertEquals(1, attemptsSeenBy(aliceElsewhere), "다른 기기의 세션까지 끊겼다")
        // 같은 계정으로 다시 로그인해도 옛 세션은 남지 않는다
        val boraAgain = browser.signIn(BORA)
        assertNotEquals(boraHere.value, boraAgain.value)
        assertEquals("none", historyOf(boraHere))
        assertEquals(2, count("SELECT count(*) FROM account_session"))
    }

    @Test
    fun `T-I24 끝난 세션의 토큰으로 첫 답을 내면 서버가 새로 뽑은 익명 토큰의 방문자가 된다`() {
        val loggedOut = bed.browser().signIn(ALICE).also { bed.logout(it) }
        val expired = bed.browser().signIn(ALICE)
        engine.clock.advance(DAY.multipliedBy(32))
        val forged = Cookie(VISITOR_COOKIE, "s1_" + "A".repeat(43))
        listOf(loggedOut, expired, forged).forEach { presented ->
            val response = client.ok(client.quizAnswer(PLAIN, 1, presented), "첫 답")
            val issued = response.getCookie(VISITOR_COOKIE)!!.value
            assertTrue(Regex("[A-Za-z0-9_-]{43}").matches(issued), issued)
            assertFalse(presented.value.contains(issued))
            assertEquals(0, count("SELECT count(*) FROM study_visitor WHERE token_hash = ?", VisitorToken.hash(presented.value)))
            assertEquals(1, attemptsSeenBy(Cookie(VISITOR_COOKIE, issued)))
        }
        assertEquals(0, attemptsOwnedBy(ALICE))
    }

    // ── 한 번만 ──────────────────────────────────────────

    @Test
    fun `T-I5a 같은 state 로 돌아온 두 번째 콜백은 GitHub 도 저장소도 부르지 않는다`() {
        val browser = bed.browser(anonymous()).start()
        val login = browser.login!!
        val query = mapOf("code" to "code-$ALICE", "state" to browser.state)
        assertEquals("ok", AccountBed.resultOf(browser.callback("code-$ALICE")))
        val before = rows.snapshot()
        assertRejected("state_reused", browser.callbackWith(query, listOf(login, browser.visitor!!)))
        assertEquals(1, github.calls.get())
        assertEquals(before, rows.snapshot())
        // 함께 온 둘 가운데도 하나만
        val twins = bed.browser().start()
        val twinQuery = mapOf("code" to "code-$ALICE", "state" to twins.state)
        val twinCookie = listOf(twins.login!!)
        val results = List(4) { later { AccountBed.resultOf(bed.browser().callbackWith(twinQuery, twinCookie)) } }.map { it.result() }
        assertEquals(mapOf<Any?, Int>("ok" to 1, "state_reused" to 3), results.groupingBy { it }.eachCount())
    }

    @Test
    fun `T-I5b T-I20b 합친 뒤 쿠키를 받지 못한 브라우저가 다시 로그인하면 모든 기록이 그대로 보이고 두 번 세지 않는다`() {
        val phone = bed.browser(anonymous(PLAIN_OTHER, 1)).signIn(ALICE)
        val visitor = anonymous(PLAIN, 1)
        listOf(1, 2).forEach { number ->
            val attemptId = UUID.randomUUID()
            client.ok(client.quizAnswer(PLAIN, number, visitor, attemptId), "답")
            client.ok(client.quizGrade(attemptId, "CORRECT", visitor), "채점")
        }
        client.ok(client.markReading(ReportFixture.READING, visitor), "읽음")
        assertEquals("ok", AccountBed.resultOf(bed.browser(visitor).loginAs(ALICE)))         // 이 응답의 쿠키는 버려진다
        val records = rows.recordContents()
        val paths = client.text(client.paths(phone))

        val recovered = bed.browser(visitor).signIn(ALICE)
        assertEquals(records, rows.recordContents())
        assertEquals(paths, client.text(client.paths(recovered)))
        assertEquals(4, attemptsSeenBy(recovered))
        assertEquals("completed", client.topicStateOnPath(recovered, PLAIN))
        assertEquals(1, client.data(client.myRecords(recovered))["reading_marks"])
    }

    @Test
    fun `T-I5c 두 브라우저가 같은 계정으로 함께 로그인하면 둘 다 되고 기록은 한곳에 모인다`() {
        repeat(5) { round ->
            reset()
            val browsers = List(2) { bed.browser(anonymous()) }
            val together = CyclicBarrier(2)
            engine.loginStates.beforeClaim = { together.await(20, TimeUnit.SECONDS) }
            val results = browsers.map { browser -> later { AccountBed.resultOf(browser.loginAs(ALICE)) } }.map { it.result() }
            assertEquals(listOf<Any?>("ok", "ok"), results, "($round)")
            browsers.forEach { assertEquals(2, attemptsSeenBy(it.visitor), "($round)") }
            assertEquals(1, count("SELECT count(*) FROM study_visitor"), "($round)")
            assertEquals(1, count("SELECT count(*) FROM account"), "($round)")
        }
    }

    // ── 두 계정이 한 기록을 두고 ─────────────────────────────

    @Test
    fun `T-I5d 한 브라우저의 기록을 두고 두 계정이 겹치면 화면의 계정이 곧 기록을 받은 계정이다`() {
        repeat(10) { round ->
            reset()
            val visitor = anonymous()
            client.ok(client.quizAnswer(PLAIN, 2, visitor), "둘째 답")
            val together = CyclicBarrier(2)
            engine.loginStates.beforeClaim = { together.await(20, TimeUnit.SECONDS) }
            val tabs = listOf(ALICE, BORA).map { githubId -> bed.browser(visitor) to githubId }
            val responses = tabs.map { (tab, githubId) -> later { tab.loginAs(githubId) } }.map { it.result() }
            assertEquals(listOf("busy", "ok"), responses.map { AccountBed.resultOf(it).toString() }.sorted(), "($round)")
            assertRejected("busy", responses.single { AccountBed.resultOf(it) == "busy" }, "($round) 진 쪽")

            val winner = responses.indexOfFirst { AccountBed.resultOf(it) == "ok" }
            val shownAccount = githubIdOf(tabs[winner].first.visitor!!)
            assertEquals(tabs[winner].second, shownAccount, "($round)")
            assertEquals(2, attemptsOwnedBy(shownAccount), "($round) 화면의 계정이 기록을 받지 않았다")
            assertEquals(0, attemptsOwnedBy(tabs[1 - winner].second), "($round)")
            assertEquals(2, count("SELECT count(*) FROM quiz_attempt"), "($round)")
        }
    }

    @Test
    fun `T-I5d 앞 계정이 이미 가져간 뒤 옛 토큰을 내민 다른 계정도 busy 이고 실패한 계정은 차지를 푼다`() {
        val visitor = anonymous()
        engine.atMergeStage = { throw DataAccessResourceFailureException("고장") }
        assertRejected("storage_unavailable", bed.browser(visitor).loginAs(BORA))
        engine.atMergeStage = {}
        bed.browser(visitor).signIn(ALICE)                    // 실패한 BORA 의 차지가 남았다면 busy 다
        val before = rows.snapshot()
        assertRejected("busy", bed.browser(visitor).loginAs(BORA))
        assertEquals(before, rows.snapshot())
        assertEquals("ok", AccountBed.resultOf(bed.browser(visitor).loginAs(ALICE)), "같은 계정의 재시도")
    }

    // ── 실패와 겹침의 겉모습 ────────────────────────────────

    @Test
    fun `T-I6 합치다 DB 가 실패하면 저장 실패로 답하고 아무 줄도 쿠키도 바뀌지 않는다`() {
        bed.browser(anonymous()).signIn(ALICE)
        val visitor = anonymous()
        jdbc.execute("CREATE FUNCTION reject_session() RETURNS trigger LANGUAGE plpgsql AS \$\$ BEGIN RAISE EXCEPTION 'SQL-TEXT-MARKER'; END \$\$")
        jdbc.execute("CREATE TRIGGER reject_session BEFORE INSERT ON account_session FOR EACH ROW EXECUTE FUNCTION reject_session()")
        val before = rows.snapshot()
        val logsBefore = engine.logs.lines.size
        assertRejected("storage_unavailable", bed.browser(visitor).loginAs(ALICE))
        assertEquals(before, rows.snapshot())
        assertEquals(1, attemptsSeenBy(visitor))
        val lines = engine.logs.lines.drop(logsBefore)
        assertTrue(lines.any { it.startsWith("ERROR") && it.contains("account login") }, lines.toString())
        assertNoSecrets(lines, mapOf("SQL 의 글" to "SQL-TEXT-MARKER"), "로그")
        jdbc.execute("DROP TRIGGER reject_session ON account_session")
        assertEquals(2, attemptsSeenBy(bed.browser(visitor).signIn(ALICE)))
    }

    @Test
    fun `T-I20a 합치는 동안 옛 쿠키로 낸 답은 실패로 보이거나 계정에 있다`() {
        listOf(true, false).forEach { adoption ->
            reset()
            if (!adoption) bed.browser(anonymous()).signIn(ALICE)
            val visitor = anonymous()
            val existing = count("SELECT count(*) FROM quiz_attempt")
            lateinit var late: List<Future<MockHttpServletResponse>>
            engine.atMergeStage = { stage ->
                if (stage == AccountTransactionStage.AFTER_VISITORS_LOCKED) {
                    late = listOf(later { client.quizAnswer(PLAIN, 2, visitor) }, later { client.markReading(ReportFixture.READING, visitor) })
                    rows.awaitSettled(late)
                }
            }
            val session = bed.browser(visitor).signIn(ALICE)
            // 퀴즈의 답은 저장하지 못해도 200 이고 `saved` 가 말한다(정답은 보여 준다) — 읽음은 503 이다
            val (answered, marked) = late.map { it.result() }
            assertEquals(adoption to (if (adoption) 200 else 503), client.data(answered)["saved"] to marked.status, "입양: $adoption")
            val records = client.data(client.myRecords(session))
            assertEquals((existing + if (adoption) 1 else 0) to (if (adoption) 1 else 0), records["quiz_attempts"] to records["reading_marks"], "입양: $adoption")
            assertEquals(1, count("SELECT count(*) FROM study_visitor"), "입양: $adoption — 새 방문자가 생겼다")
        }
    }

    @Test
    fun `T-I20c 합친 뒤에 도착한 옛 토큰의 답은 새 익명 방문자에 남고 다음 로그인에서 합쳐진다`() {
        val visitor = anonymous()
        bed.browser(visitor).signIn(ALICE)
        val response = client.ok(client.quizAnswer(PLAIN, 2, visitor), "늦은 답")
        val stray = Cookie(VISITOR_COOKIE, response.getCookie(VISITOR_COOKIE)!!.value)
        assertNotEquals(visitor.value, stray.value)
        assertEquals(1, attemptsOwnedBy(ALICE))
        assertEquals(1, attemptsSeenBy(stray))
        assertEquals(2, attemptsSeenBy(bed.browser(stray).signIn(ALICE)))
    }

    // ── 합친 기록의 계산 ───────────────────────────────────

    @Test
    fun `T-I16 합친 계정의 모든 화면은 그 기록을 처음부터 한 방문자가 남긴 것과 같다`() {
        val laptop = anonymous(PLAIN_OTHER, 1)
        val account = bed.browser(laptop).signIn(ALICE)
        val phone = anonymous(PLAIN_OTHER, 2)
        val alone = anonymous(PLAIN_OTHER, 1).also { client.ok(client.quizAnswer(PLAIN_OTHER, 2, it), "답") }
        val hashes = ReportFixture.questionsAt(helper.notes, helper.notes.head, PLAIN).associate { it.number to it.hash }
        fun write(cookies: List<Cookie>, number: Int, daysAgo: Long, minute: Long, grade: Grade?) = cookies.forEach { cookie ->
            val visitorId = if (cookie.value == account.value) ownerIdOf(ALICE)!! else engine.store.findVisitor(VisitorToken.hash(cookie.value))!!.id
            val submittedAt = startedAt.minus(DAY.multipliedBy(daysAgo)).plusSeconds(minute * 60)
            val attempt = engine.store.recordAttempt(visitorId, AnswerSubmission(UUID.randomUUID(), PLAIN, number, "답 $daysAgo-$minute", helper.notes.head, hashes.getValue(number)), submittedAt)!!
            grade?.let { engine.store.recordGrade(visitorId, attempt.attemptId, it, submittedAt.plusSeconds(30)) }
        }
        // 질문 1: 계정이 먼저 틀리고 전화에서 나중에 맞음 · 질문 2: 전화의 맞음 뒤 계정에서 틀림
        write(listOf(account, alone), 1, 5, 0, Grade.WRONG); write(listOf(phone, alone), 1, 3, 0, Grade.CORRECT)
        write(listOf(phone, alone), 2, 4, 0, Grade.CORRECT); write(listOf(account, alone), 2, 2, 0, Grade.WRONG); write(listOf(phone, alone), 2, 6, 0, Grade.PARTIAL)
        // 읽음: 계정에서 읽음 → 전화에서 취소 — 나중에 누른 것이 이긴다
        listOf(account, alone).forEach { client.ok(client.markReading(ReportFixture.READING, it), "읽음") }
        engine.clock.advance(Duration.ofMinutes(1))
        listOf(phone, alone).forEach { cookie ->
            if (cookie.value == phone.value) client.ok(client.markReading(ReportFixture.READING, cookie), "읽음")
            client.ok(client.post("/api/learning/reading", mapOf("topic" to ReportFixture.READING, "read" to false), cookie), "읽음 취소")
        }

        val merged = bed.browser(phone).signIn(ALICE)
        assertEquals(mapOf(1 to Grade.CORRECT, 2 to Grade.WRONG), engine.store.questionAttemptsOf(ownerIdOf(ALICE)!!, 100).filter { it.topicPath == PLAIN }.associate { it.questionNumber to it.lastGrade })
        fun screens(cookie: Cookie): Map<String, String> = mapOf(
            "질문" to client.get("/api/quiz/questions", cookie, "topic" to PLAIN), "다시 보기 1" to client.get("/api/quiz/answers", cookie, "topic" to PLAIN, "number" to "1"),
            "다시 보기 2" to client.get("/api/quiz/answers", cookie, "topic" to PLAIN, "number" to "2"), "복습" to client.get("/api/quiz/review", cookie),
            "오늘의 복습" to client.reviewToday(cookie), "경로들" to client.paths(cookie), "경로" to client.path(cookie), "히스토리" to client.history(cookie, 14),
        ).mapValues { (_, response) ->
            assertEquals(200, response.status, client.text(response))
            ReportFixture.maskIds(client.text(response)).replace(Regex("\"visitor_label\":\"[0-9a-f]+\""), "\"visitor_label\":\"-\"")
        }
        val expected = screens(alone)
        screens(merged).forEach { (what, screen) -> assertEquals(expected[what], screen, what) }
        // 답 다섯과 읽음의 취소가 실제로 그 화면들에 들어 있다
        assertTrue(expected.getValue("다시 보기 2").let { screen -> listOf("답 6-0", "답 4-0", "답 2-0").all { screen.contains(it) } }, expected["다시 보기 2"])
        val records = client.data(client.myRecords(merged))
        assertEquals(7 to 0, records["quiz_attempts"] to records["reading_marks"])
    }

    @Test
    fun `로그인한 계정의 마지막 채점은 어느 기기에서 받았든 가장 나중의 것이고 다른 계정과 섞이지 않는다`() {
        fun answerAndGrade(number: Int, grade: String, cookie: Cookie) {
            engine.clock.advance(Duration.ofMinutes(1))
            val attemptId = UUID.randomUUID()
            client.ok(client.quizAnswer(PLAIN, number, cookie, attemptId), "답")
            client.ok(client.quizGrade(attemptId, grade, cookie), "채점")
        }
        @Suppress("UNCHECKED_CAST")
        fun lastGrades(cookie: Cookie): Map<Int, Any?> =
            (client.data(client.get("/api/quiz/questions", cookie, "topic" to PLAIN))["questions"] as List<Map<String, Any?>>)
                .associate { (it["number"] as Number).toInt() to (it["status"] as Map<String, Any?>).also { status -> assertTrue("last_grade" in status) }["last_grade"] }
                .filterValues { it != null }

        val laptopVisitor = anonymous(PLAIN_OTHER, 1)
        val phoneVisitor = anonymous(PLAIN_OTHER, 2)
        answerAndGrade(1, "CORRECT", laptopVisitor)
        answerAndGrade(1, "WRONG", phoneVisitor)                          // 로그인 전, 전화가 나중
        val laptop = bed.browser(laptopVisitor).signIn(ALICE)
        assertEquals(mapOf<Int, Any?>(1 to "CORRECT"), lastGrades(laptop), "전화가 로그인하기 전")
        val phone = bed.browser(phoneVisitor).signIn(ALICE)
        assertEquals(mapOf<Int, Any?>(1 to "WRONG"), lastGrades(laptop))

        answerAndGrade(1, "PARTIAL", laptop)
        answerAndGrade(2, "CORRECT", phone)
        val bora = bed.browser(anonymous(PLAIN_OTHER, 1)).signIn(BORA)
        answerAndGrade(1, "CORRECT", bora)
        val expected = mapOf<Int, Any?>(1 to "PARTIAL", 2 to "CORRECT")
        assertEquals(expected, lastGrades(laptop))
        assertEquals(expected, lastGrades(phone))
        assertEquals(mapOf<Int, Any?>(1 to "CORRECT"), lastGrades(bora))
    }

    /** ALPHA 절의 퀴즈가 Q1 · Q2 둘인 학습 콘텐츠 */
    private fun twoQuestionSection(topic: String): String = RetrieveFixture.study(topic).replace("- 퀴즈: Q2\n", "").replaceFirst("- 퀴즈: Q1\n", "- 퀴즈: Q1, Q2\n")

    @Test
    fun `T-I19e 한 절의 질문마다 다른 쪽이 남아도 절의 상태는 남은 기록으로 계산된다`() {
        val topic = RetrieveFixture.TOPIC
        install(ReportFixture.baseFiles() + ("$topic/4-study.md" to twoQuestionSection(topic)))
        val alpha = RetrieveFixture.ALPHA.order
        val account = bed.browser().signIn(ALICE)
        val phone = anonymous()
        fun tick() = engine.clock.advance(Duration.ofMinutes(1))
        fun answered(question: String, elements: List<Boolean>, cookie: Cookie): UUID {
            val attemptId = UUID.randomUUID()
            client.ok(client.answer(topic, question, cookie, attemptId), "$question 의 답"); tick()
            client.ok(client.confirm(attemptId, elements, cookie), "$question 의 확정"); tick()
            return attemptId
        }
        client.predictAndContrast(topic, alpha, phone, "DIFFERENT"); tick()
        client.predictAndContrast(topic, alpha, account, "SAME"); tick()                                  // 예측 · 대조는 계정이 나중
        val accountFirst = answered("Q1", listOf(true, false, false), account)                            // 계정의 Q1 은 다시 시도로
        val phoneFirst = answered("Q1", listOf(true, true, true), phone)                                  // Q1 은 전화가 나중 — 끝냄
        val phoneSecond = answered("Q2", listOf(true, true), phone)                                       // 전화의 Q2 는 끝냄
        val accountRetried = answered("Q1", listOf(true, true, true), account)                            // Q1 을 마쳐 Q2 로 간다
        val accountSecond = answered("Q2", listOf(true, false), account)                                  // Q2 는 계정이 나중 — 다시 시도
        // 전화가 Q1 의 쓴 시각을 계정보다 나중으로 만든다(채점 시각만 옮긴다 — 순서를 API 로 만들 수 없는 유일한 줄)
        jdbc.update("UPDATE quiz_grade SET graded_at = ? WHERE attempt_id = ?", java.sql.Timestamp.from(engine.clock.instant()), phoneFirst)

        val merged = bed.browser(phone).signIn(ALICE)
        val records = engine.store.studyRecordsOf(ownerIdOf(ALICE)!!, topic)
        assertEquals(setOf(phoneFirst, accountSecond), records.attempts.map { it.attemptId }.toSet(), "지운 답: $accountFirst · $accountRetried · $phoneSecond")
        assertEquals(listOf("SAME"), records.contrasts.map { it.verdict.name })
        @Suppress("UNCHECKED_CAST")
        val sections = client.data(client.studyTopic(merged, topic))["sections"] as List<Map<String, Any?>>
        fun sectionAt(order: Int) = sections.single { (it["order"] as Number).toInt() == order }
        @Suppress("UNCHECKED_CAST")
        val quiz = sectionAt(alpha)["quiz"] as List<Map<String, Any?>>
        assertEquals(mapOf<Any?, Any?>("Q1" to "DONE", "Q2" to "RETRY"), quiz.associate { it["question"] to it["state"] })
        assertEquals("QUIZ", sectionAt(alpha)["state"])
        assertEquals("LOCKED", sectionAt(RetrieveFixture.BRAVO.order)["state"])
        // 이어서 끝낼 수 있다
        answered("Q2", listOf(true, true), merged)
        client.ok(client.predict(topic, RetrieveFixture.BRAVO.order, merged), "다음 절의 예측")
    }

    // ── 로그아웃 · 지우기 · 허용 목록 ─────────────────────────

    @Test
    fun `T-I9 로그아웃한 토큰으로는 아무 기록도 보이지 않고 다른 기기는 그대로다`() {
        val here = bed.browser(anonymous()).signIn(ALICE)
        val elsewhere = bed.browser().signIn(ALICE)
        val response = bed.logout(here)
        assertEquals(mapOf<String, Any?>("logged_out" to true), AccountBed.dataOf(response))
        assertEquals(0, response.getCookie(VISITOR_COOKIE)?.maxAge)
        assertEquals(0, count("SELECT count(*) FROM account_session WHERE token_hash = ?", VisitorToken.hash(here.value)))
        assertEquals("none", historyOf(here))
        assertEquals(0, attemptsSeenBy(here))
        assertEquals(mapOf<String, Any?>("logged_out" to false), AccountBed.dataOf(bed.logout(here)))
        assertEquals(1, attemptsSeenBy(elsewhere))
    }

    @Test
    fun `T-I17 로그인한 채 지우면 두 기기의 기록이 모두 지워지고 확인 창과 응답의 수가 같다`() {
        val laptop = bed.browser(anonymous(PLAIN, 1)).signIn(ALICE)
        client.ok(client.markReading(ReportFixture.READING, laptop), "읽음")
        val phoneVisitor = anonymous(PLAIN, 2).also { client.ok(client.quizAnswer(PLAIN_OTHER, 1, it), "답") }
        val phone = bed.browser(phoneVisitor).signIn(ALICE)
        val bora = bed.browser(anonymous()).signIn(BORA)
        val bystander = anonymous()
        val chat = Cookie("chat_session", "c0ffee00-0000-4000-8000-000000000001")
        val othersChat = "c0ffee00-0000-4000-8000-000000000002"
        engine.chatHistory.sessionsWithHistory += listOf(chat.value, othersChat)

        val shown = client.data(client.perform(MockMvcRequestBuilders.get("/api/quiz/my-records").cookie(laptop, chat)))
        assertEquals(mapOf("quiz_attempts" to 3, "chat_history" to true, "reading_marks" to 1), shown)
        assertEquals(shown - "chat_history", client.data(client.myRecords(phone)) - "chat_history")
        val deleted = deleteMyRecords(laptop, chat)
        assertEquals(mapOf("quiz_records" to "deleted", "deleted_attempts" to 3, "chat_history" to "deleted", "reading_marks" to 1), client.data(deleted))
        assertEquals(0, deleted.getCookie(VISITOR_COOKIE)?.maxAge)

        listOf(laptop, phone).forEach { assertEquals("none", historyOf(it)); assertEquals(false, bed.me(it)["logged_in"]) }
        assertNull(ownerIdOf(ALICE))
        assertEquals(1, count("SELECT count(*) FROM account WHERE github_id = ?", ALICE), "계정 줄까지 지웠다")
        assertEquals(1 to 1, attemptsSeenBy(bora) to attemptsSeenBy(bystander))
        assertEquals(setOf(othersChat), engine.chatHistory.sessionsWithHistory.toSet(), "다른 브라우저의 대화까지 지웠다")
        engine.chatHistory.sessionsWithHistory.clear()
        // 다시 로그인하면 빈 계정이다
        assertEquals(0, attemptsSeenBy(bed.browser().signIn(ALICE)))
    }

    @Test
    fun `T-I13 T-I12 허용 목록에서 빠지거나 기능이 꺼지면 세션이 곧바로 멈추고 기록은 남는다`() {
        val session = bed.browser(anonymous()).signIn(ALICE)
        val bora = bed.browser().signIn(BORA)
        val before = rows.recordContents()
        engine.allowed -= ALICE
        assertEquals("none", historyOf(session)); assertEquals(false, bed.me(session)["logged_in"])
        assertEquals(true, bed.me(bora)["logged_in"], "남은 계정의 세션까지 멈췄다")
        assertEquals(0, client.data(deleteMyRecords(session))["deleted_attempts"], "빠진 계정의 세션이 기록을 지웠다")
        engine.allowed.clear()
        assertEquals("none", historyOf(session)); assertEquals("none", historyOf(bora))
        assertEquals(before, rows.recordContents())
        engine.allowed += ALICE
        assertEquals(1, attemptsSeenBy(session), "기록이 사라졌다")
    }

    // ── 세션의 수명 · 정리 ─────────────────────────────────

    @Test
    fun `T-I22 세션은 하루에 한 번만 늘어나고 마지막으로 쓴 뒤 30일은 듣고 31일 뒤에는 듣지 않는다`() {
        val session = bed.browser(anonymous()).signIn(ALICE)
        jdbc.execute("CREATE TABLE session_writes (written_at TIMESTAMPTZ DEFAULT now())")
        jdbc.execute("CREATE FUNCTION note_write() RETURNS trigger LANGUAGE plpgsql AS \$\$ BEGIN INSERT INTO session_writes DEFAULT VALUES; RETURN NEW; END \$\$")
        jdbc.execute("CREATE TRIGGER note_write AFTER UPDATE ON account_session FOR EACH ROW EXECUTE FUNCTION note_write()")
        fun writes() = count("SELECT count(*) FROM session_writes")
        fun signedInAt(instant: Instant): Any? { engine.clock.instant = instant; return bed.me(session)["logged_in"] }
        assertEquals(startedAt.plus(DAY.multipliedBy(31)), expiryOf(session))

        assertEquals(true, signedInAt(startedAt.plus(Duration.ofHours(23))))
        assertEquals(0, writes(), "하루가 지나지 않았는데 늘렸다")
        // 하루가 지난 뒤 함께 온 요청 여덟 — 한 번만 쓴다
        val used = startedAt.plus(DAY).plusSeconds(1)
        engine.clock.instant = used
        assertEquals(setOf<Any?>(1), List(8) { later { attemptsSeenBy(session) } }.map { it.result() }.toSet())
        assertEquals(1, writes())
        assertEquals(used.plus(DAY.multipliedBy(31)), expiryOf(session))

        val almost = used.plus(DAY.multipliedBy(30)).minusSeconds(1)
        assertEquals(true, signedInAt(almost), "마지막으로 쓴 지 30일이 안 됐는데 풀렸다")
        assertEquals(false, signedInAt(almost.plus(DAY.multipliedBy(31)).plusSeconds(1)), "31일을 쓰지 않았는데 듣는다")
        assertEquals(1, attemptsOwnedBy(ALICE), "세션이 풀리며 기록이 사라졌다")
    }

    @Test
    fun `T-I21 T-I22c 새벽 정리는 계정의 기록을 두고 오래된 익명 방문자와 만료된 세션만 지운다`() {
        val expired = bed.browser(anonymous()).signIn(ALICE)
        engine.clock.advance(DAY.multipliedBy(800))
        val live = bed.browser(anonymous()).signIn(BORA)
        val today = ReviewSchedule.dateOf(engine.clock.instant())
        val old = engine.store.createVisitor(AccountEngineRows.hashOf("old"), today.minusYears(1).minusDays(1), engine.clock.instant()).id
        val edge = engine.store.createVisitor(AccountEngineRows.hashOf("edge"), today.minusYears(1), engine.clock.instant()).id
        listOf(old, edge).forEach { rows.attempt(it, PLAIN, 1, 0) }
        assertTrue(count("SELECT count(*) FROM study_visitor WHERE id = ? AND last_visit_on < ?", ownerIdOf(ALICE)!!, java.sql.Date.valueOf(today.minusYears(1))) == 1, "준비: 계정이 오래 쉬었다")

        assertEquals(PurgeOutcome.Purged(1, 0), engine.progress.purgeInactiveVisitors("req-purge"))
        assertEquals(1, attemptsOwnedBy(ALICE))
        assertEquals(listOf(0, 1), listOf(old, edge).map { count("SELECT count(*) FROM study_visitor WHERE id = ?", it) })
        assertEquals(listOf(0, 1), listOf(expired, live).map { count("SELECT count(*) FROM account_session WHERE token_hash = ?", VisitorToken.hash(it.value)) })
        assertEquals(1, attemptsSeenBy(live))
        // 두 해를 쉰 사람도 다시 로그인하면 그대로다
        assertEquals(1, attemptsSeenBy(bed.browser().signIn(ALICE)))
    }

    @Test
    fun `한 주소에서 1분에 열한 번째 콜백은 GitHub 을 부르지 않는다`() {
        val browser = bed.browser()
        repeat(10) { browser.signIn(ALICE) }
        val calls = github.calls.get()
        assertRejected("busy", browser.loginAs(ALICE))
        assertEquals(calls, github.calls.get())
        assertEquals(true, bed.me(browser.visitor)["logged_in"], "막힌 로그인이 지금의 세션을 끊었다")
        assertNull(browser.login, "$LOGIN_COOKIE 가 남았다")
        engine.clock.advance(Duration.ofMinutes(1))
        browser.signIn(ALICE)
    }
}
