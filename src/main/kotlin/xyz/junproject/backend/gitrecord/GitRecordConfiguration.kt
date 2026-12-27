package xyz.junproject.backend.gitrecord

import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.jdbc.core.JdbcTemplate
import tools.jackson.databind.ObjectMapper
import xyz.junproject.backend.content.usecase.NoteSourcePort
import xyz.junproject.backend.gitrecord.domain.GitHubApp
import xyz.junproject.backend.gitrecord.infra.GitHubAppClient
import xyz.junproject.backend.gitrecord.infra.GitRecordStore
import xyz.junproject.backend.gitrecord.infra.RedisGitRecordCheckLimit
import xyz.junproject.backend.gitrecord.usecase.GitRecordSaver
import xyz.junproject.backend.gitrecord.usecase.GitRecordService
import xyz.junproject.backend.progress.usecase.AccountSessions
import xyz.junproject.backend.progress.usecase.StudyProgressService
import xyz.junproject.backend.shared.infra.RequestLog
import xyz.junproject.backend.study.usecase.StudyQuestionPort
import java.time.Clock
import java.util.concurrent.Executor

/**
 * 깃 저장의 조립 — 로그인이 켜져 있고 세 값이 맞을 때만 켜진다. 값이 비거나 틀려도 앱은 뜨고 다른 기능은 그대로다.
 * 뜰 때 켜졌는지 한 줄을 남긴다: 셋 다 비면 INFO, 일부만 있거나 꼴이 틀리면 WARN 에 그 환경 변수의 이름만(값과 예외의 글은 싣지 않는다)
 */
@Configuration
class GitRecordConfiguration(
    @Value("\${GITHUB_APP_CLIENT_ID:}") private val clientId: String,
    @Value("\${GITHUB_APP_PRIVATE_KEY:}") private val privateKey: String,
    @Value("\${GITHUB_APP_SLUG:}") private val slug: String,
    private val accountSessions: AccountSessions,
) {
    private val logger = LoggerFactory.getLogger(GitRecordConfiguration::class.java)
    private val app: GitHubApp? = readApp()

    private fun readApp(): GitHubApp? {
        if (clientId.isBlank() && privateKey.isBlank() && slug.isBlank()) {
            logger.info("git record: off(not configured)")
            return null
        }
        val key = GitHubApp.parsePrivateKey(privateKey)
        val values = listOf(
            Triple("GITHUB_APP_CLIENT_ID", clientId, GitHubApp.usableClientId(clientId)),
            Triple("GITHUB_APP_PRIVATE_KEY", privateKey, key != null),
            Triple("GITHUB_APP_SLUG", slug, GitHubApp.usableSlug(slug)),
        )
        val missing = values.filter { (_, value, _) -> value.isBlank() }.map { (name, _, _) -> name }
        val malformed = values.filter { (_, value, usable) -> value.isNotBlank() && !usable }.map { (name, _, _) -> name }
        if (key == null || missing.isNotEmpty() || malformed.isNotEmpty()) {
            logger.warn("git record: off(missing=$missing malformed=$malformed)")
            return null
        }
        if (!accountSessions.enabled) {
            logger.warn("git record: off(account login is off)")
            return null
        }
        logger.info("git record: on")
        return GitHubApp(clientId, key, slug)
    }

    @Bean
    fun gitRecordService(
        studyJdbc: JdbcTemplate, redis: StringRedisTemplate, objectMapper: ObjectMapper, notes: NoteSourcePort, studyQuestions: StudyQuestionPort,
        studyProgressService: StudyProgressService, requestLog: RequestLog,
    ): GitRecordService {
        val clock = Clock.systemUTC()
        val records = GitRecordStore(studyJdbc)
        val github = app?.let { GitHubAppClient(it, objectMapper, clock) }
        val saver = github?.let { GitRecordSaver(records, it, notes, studyQuestions, accountSessions, clock, requestLog) }
        val executor = Executor { work -> Thread.ofVirtual().name("git-record-save").start(work) }
        return GitRecordService(app, github, records, saver, studyProgressService, accountSessions, RedisGitRecordCheckLimit(redis, clock), clock, requestLog, executor)
    }
}
