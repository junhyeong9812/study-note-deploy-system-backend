package xyz.junproject.backend.account.engine

import jakarta.servlet.http.Cookie
import org.springframework.data.redis.connection.RedisStandaloneConfiguration
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.SingleConnectionDataSource
import xyz.junproject.backend.account.RenamableGitHub
import xyz.junproject.backend.account.SignupApplication
import xyz.junproject.backend.account.VISITOR_COOKIE
import xyz.junproject.backend.account.usecase.GitHubIdentityPort
import xyz.junproject.backend.progress.domain.ReviewSchedule
import xyz.junproject.backend.progress.domain.VisitorToken
import xyz.junproject.backend.progress.engine.AccountEngineRows
import xyz.junproject.backend.progress.engine.EngineSupport
import xyz.junproject.backend.progress.infra.ProgressStore
import java.net.URI
import java.sql.Timestamp
import java.time.Instant
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

/** 가입의 엔진 시험이 쓰는 스키마 하나 — 앱 여럿이 이 스키마와 실제 Redis 에 함께 붙는다. 상태는 SQL 로 바로 넣고 읽는다 */
class SignupDatabase(private val schema: String) : AutoCloseable {
    companion object {
        val STATUSES = listOf("pending", "approved", "rejected", "suspended")
    }

    private val administration = EngineSupport.administration(size = 2)
    val administrationJdbc = JdbcTemplate(administration)
    private val pool = EngineSupport.schemaPool(schema, size = 6)
    val jdbc = JdbcTemplate(pool)
    private val store = ProgressStore(jdbc)
    val rows = AccountEngineRows(jdbc, store, administrationJdbc)
    private val redisUrl = requireNotNull(System.getenv("BACKEND_TEST_REDIS_URL")?.takeIf { it.isNotBlank() }) { "BACKEND_TEST_REDIS_URL 이 없다 — scripts/engine-test.sh 로 돌린다" }
    private val redisFactory = URI.create(redisUrl)
        .let { LettuceConnectionFactory(RedisStandaloneConfiguration(it.host, if (it.port > 0) it.port else 6379)) }.apply { afterPropertiesSet(); start() }
    val redis = StringRedisTemplate(redisFactory)
    private val threads = Executors.newCachedThreadPool()
    private val applications = mutableListOf<SignupApplication>()
    val github = RenamableGitHub()

    fun recreate(withTables: Boolean = true) {
        EngineSupport.recreateSchema(administrationJdbc, schema)
        if (withTables) store.createSchema()
    }

    fun application(settings: Map<String, String>, github: GitHubIdentityPort = this.github): SignupApplication = SignupApplication(settings,
        "${EngineSupport.databaseUrl}?currentSchema=$schema", EngineSupport.databaseUser, EngineSupport.databasePassword, redisUrl, github).also { applications += it }

    /** 모든 줄과 로그인의 표시를 비운다 — 앱이 뜬 직후 뒤에서 도는 표 준비와 교착하지 않게 그 끝을 기다리고 같은 차례(계정 → 방문자)로 잠근다 */
    fun clear() {
        store.createSchema()
        jdbc.execute("TRUNCATE account, study_visitor CASCADE")
        redis.keys("account-login*")?.takeIf { it.isNotEmpty() }?.let { redis.delete(it) }
    }

    override fun close() {
        threads.shutdownNow()
        applications.forEach { it.close() }
        // 실제 앱이 남긴 로그 흐름 — Redis 의 모든 열쇠를 글자로 읽는 다른 시험이 깨지지 않게 지운다
        redis.delete("logs")
        administrationJdbc.execute("DROP SCHEMA IF EXISTS $schema CASCADE")
        redisFactory.destroy()
        pool.close()
        administration.close()
    }

    fun <T> later(work: () -> T): Future<T> = threads.submit(Callable { work() })
    fun <T> resultOf(future: Future<T>): T = future.get(30, TimeUnit.SECONDS)

    // ── 줄 ───────────────────────────────────────────────

    fun count(sql: String, vararg arguments: Any): Int = rows.count(sql, *arguments)
    fun accounts(): Int = count("SELECT count(*) FROM account")
    fun pendingRows(): Int = count("SELECT count(*) FROM account WHERE status = 'pending'")

    fun account(githubId: Long, status: String, appliedAt: Instant = Instant.now(), login: String? = github.nameOf(githubId)): Long = jdbc.queryForObject(
        "INSERT INTO account (github_id, github_login, created_at, last_login_at, status) VALUES (?, ?, ?, ?, ?) RETURNING id", Long::class.java,
        githubId, login, Timestamp.from(appliedAt), Timestamp.from(appliedAt), status)!!

    fun setStatus(githubId: Long, status: String) = check(jdbc.update("UPDATE account SET status = ? WHERE github_id = ?", status, githubId) == 1)
    fun statusOf(githubId: Long): String? = jdbc.queryForList("SELECT status FROM account WHERE github_id = ?", String::class.java, githubId).singleOrNull()
    fun idOf(githubId: Long): Long = jdbc.queryForObject("SELECT id FROM account WHERE github_id = ?", Long::class.java, githubId)!!
    fun sessionsOf(githubId: Long): Int = count("SELECT count(*) FROM account_session s JOIN account a ON a.id = s.account_id WHERE a.github_id = ?", githubId)
    fun visitorIdOf(githubId: Long): Long =
        jdbc.queryForObject("SELECT v.id FROM study_visitor v JOIN account a ON a.id = v.account_id WHERE a.github_id = ?", Long::class.java, githubId)!!

    /** 승인된 사람이 [application] 에 로그인한 브라우저의 쿠키 */
    fun member(application: SignupApplication, githubId: Long, visitor: Cookie? = null): Cookie {
        account(githubId, "approved")
        return application.browser(visitor).signIn(githubId)
    }

    /** 답 하나를 낸 익명 방문자의 쿠키 */
    fun anonymous(topic: String = AccountEngineRows.TOPIC): Cookie {
        val token = VisitorToken.issue()
        rows.attempt(rows.visitor(VisitorToken.hash(token), ReviewSchedule.dateOf(Instant.now())), topic, 1, 1)
        return Cookie(VISITOR_COOKIE, token)
    }

    /** 방문자에 매인 표와 시도에 매인 표 모두에 줄을 넣는다 */
    fun fillEveryTable(visitorId: Long, topic: String) {
        val attempt = rows.learnAttempt(visitorId, topic, 1, 1)
        rows.grade(attempt, 2); rows.opinion(attempt, 2); rows.check(attempt, "learner", 1, 2)
        rows.reviewAttempt(visitorId, topic, 2, 3)
        rows.reading(visitorId, topic, true, 4)
        rows.prediction(visitorId, topic, "section", 4); rows.contrast(visitorId, topic, "section", 5)
        rows.hint(visitorId, topic, 1, 1, 1); rows.connection(visitorId, topic, 1, 6); rows.report(visitorId, topic, "study_done", "version", 7)
    }

    fun snapshot(): Map<String, List<String?>> = rows.snapshot()

    // ── 겹침 ─────────────────────────────────────────────

    /** 다른 연결이 [lock] 으로 잠근 동안 [work] 를 하고 커밋한다 — [work] 는 그 연결로 바꾸고 읽는다 */
    fun <T> whileHolding(lock: String, work: (JdbcTemplate) -> T): T = pool.connection.use { connection ->
        connection.autoCommit = false
        try {
            val held = JdbcTemplate(SingleConnectionDataSource(connection, true))
            held.execute(lock)
            work(held).also { connection.commit() }
        } finally {
            connection.rollback()
            connection.autoCommit = true
        }
    }

    fun <T> whileHoldingAccount(githubId: Long, work: (JdbcTemplate) -> T): T = whileHolding("SELECT id FROM account WHERE github_id = $githubId FOR UPDATE", work)

    /** 잠근 연결이 보는 모든 표 */
    fun snapshotOf(held: JdbcTemplate): Map<String, List<String?>> = AccountEngineRows(held, store, administrationJdbc).snapshot()
}
