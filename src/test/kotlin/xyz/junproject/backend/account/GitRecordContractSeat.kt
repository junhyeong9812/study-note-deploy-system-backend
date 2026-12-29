package xyz.junproject.backend.account

import io.mockk.mockk
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DelegatingDataSource
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import tools.jackson.databind.json.JsonMapper
import xyz.junproject.backend.gitrecord.api.GitRecordController
import xyz.junproject.backend.gitrecord.domain.GitHubApp
import xyz.junproject.backend.gitrecord.infra.GitHubAppClient
import xyz.junproject.backend.gitrecord.infra.GitRecordStore
import xyz.junproject.backend.gitrecord.usecase.GitRecordCheckLimit
import xyz.junproject.backend.gitrecord.usecase.GitRecordOutcome
import xyz.junproject.backend.gitrecord.usecase.GitRecordSaver
import xyz.junproject.backend.gitrecord.usecase.GitRecordService
import xyz.junproject.backend.gitrecord.usecase.RequestGate
import xyz.junproject.backend.progress.infra.ProgressStore
import xyz.junproject.backend.progress.usecase.AccountSessions
import xyz.junproject.backend.progress.usecase.StudyProgressService
import xyz.junproject.backend.quiz.FakeNoteSource
import xyz.junproject.backend.quiz.MutableClock
import xyz.junproject.backend.quiz.QuizContent
import xyz.junproject.backend.shared.infra.RequestLog
import xyz.junproject.backend.study.usecase.StudyQuestionPort
import java.sql.Connection
import java.time.Clock
import java.time.Instant
import java.util.UUID
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource

/**
 * 서버 프로세스 하나의 깃 저장 — 하루 한 번 저장의 시험이 구현의 클래스에 닿는 자리는 이 파일 하나다.
 * 살핌의 때 · 차지 · 기한은 고정한 [clock] 이 정한다. 세션과 App 의 JWT 는 실제 시계를 쓴다(가짜 GitHub 이 JWT 의 때를 실제로 본다)
 */
class GitRecordContractSeat(database: DataSource, val clock: MutableClock, on: Boolean = true) {
    /** 빌린 연결을 세고, [failure] 가 있으면 빌려주지 않는다 */
    class CountedDatabase(target: DataSource) : DelegatingDataSource(target) {
        val borrowed = AtomicInteger()
        @Volatile var failure: Throwable? = null
        override fun getConnection(): Connection {
            borrowed.incrementAndGet()
            failure?.let { throw it }
            return super.getConnection()
        }
    }

    /** 로그는 실제와 같게 남기고, 그 앞에 [before] 를 부른다 — 던지면 저장이 다 잡지 못한 예외가 된다 */
    private class InterruptibleLog(private val before: (String) -> Unit) : RequestLog(mockk<StringRedisTemplate>(relaxed = true)) {
        override fun log(requestId: String, message: String, level: String) { before(message); super.log(requestId, message, level) }
    }

    val database = CountedDatabase(database)
    val notes = FakeNoteSource().also(QuizContent::install)
    /** `executor` 가 받은 일을 돌리는 법 — 기본은 그 자리에서 돈다 */
    @Volatile var execute: (Runnable) -> Unit = Runnable::run
    @Volatile var beforeLog: (String) -> Unit = {}

    private val requestLog = InterruptibleLog { beforeLog(it) }
    /** 설정의 허용 목록에는 한 사람만 — 그 밖의 계정은 상태로만 허용된다 */
    private val sessions = AccountSessions(setOf(SignupApplication.CO_OWNER))
    private val service: GitRecordService
    private val web: MockMvc

    init {
        val jdbc = JdbcTemplate(this.database)
        val app = if (on) GitHubApp(GitRecordContractSettings.CLIENT_ID, GitHubApp.parsePrivateKey(GitRecordContractSettings.PRIVATE_KEY)!!, GitRecordContractSettings.SLUG) else null
        val github = app?.let { GitHubAppClient(it, JsonMapper.builder().build(), Clock.systemUTC()) }
        val records = GitRecordStore(jdbc)
        val saver = github?.let { GitRecordSaver(records, it, notes, StudyQuestionPort { _, _, _ -> emptyList() }, sessions, clock, requestLog, pause = {}) }
        val progress = StudyProgressService(ProgressStore(jdbc), Clock.systemUTC(), requestLog, accountSessions = sessions)
        service = GitRecordService(app, github, records, saver, progress, sessions, GitRecordCheckLimit { RequestGate.PASSED }, clock, requestLog, Executor { execute(it) })
        web = MockMvcBuilders.standaloneSetup(GitRecordController(service, requestLog)).build()
    }

    /** 살핌 한 번 — 던지지 않아야 한다 */
    fun saveDue() = service.saveDue()

    /** "지금 저장" — 시작했으면 null, 아니면 거절의 낱말 */
    fun saveNow(session: String, linkId: UUID): String? = when (val outcome = service.save("req-manual", session, linkId)) {
        is GitRecordOutcome.Done -> null
        is GitRecordOutcome.Refused -> outcome.refusal.word
    }

    /** 이 자리의 시계로 본 HTTP 의 답 */
    fun perform(request: org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder) = web.perform(request).andReturn().response

    fun at(instant: Instant) { clock.instant = instant }
}
