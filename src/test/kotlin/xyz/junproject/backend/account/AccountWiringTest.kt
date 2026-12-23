package xyz.junproject.backend.account

import io.mockk.mockk
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.data.redis.core.StringRedisTemplate
import tools.jackson.databind.ObjectMapper
import xyz.junproject.backend.account.usecase.AccountLoginService
import xyz.junproject.backend.progress.LogCapture
import xyz.junproject.backend.progress.ProgressConfiguration
import xyz.junproject.backend.progress.usecase.AccountSessions
import xyz.junproject.backend.progress.usecase.StudyProgressService
import xyz.junproject.backend.shared.infra.RequestLog

/** 설정 다섯이 모두 있을 때만 켜지고, 그 값이 방문자를 찾는 쪽까지 닿는다 */
class AccountWiringTest {
    private val logs = LogCapture()
    @AfterEach fun close() = logs.close()

    private val complete = mapOf(
        "GITHUB_OAUTH_CLIENT_ID" to "client-id", "GITHUB_OAUTH_CLIENT_SECRET" to "VALUE-MARKER-secret",
        "GITHUB_OAUTH_REDIRECT_URI" to "https://study.example/api/account/github/callback",
        "ACCOUNT_LOGIN_SECRET" to "VALUE-MARKER-0123456789abcdef-0123", "ACCOUNT_ALLOWED_GITHUB_IDS" to "11, 22",
    )

    private fun sessionsWith(values: Map<String, String>): AccountSessions {
        var sessions: AccountSessions? = null
        ApplicationContextRunner()
            .withUserConfiguration(ProgressConfiguration::class.java, AccountConfiguration::class.java)
            .withBean(StringRedisTemplate::class.java, { mockk<StringRedisTemplate>(relaxed = true) })
            .withBean(RequestLog::class.java, { logs.requestLog })
            .withBean(ObjectMapper::class.java, { ObjectMapper() })
            .withPropertyValues("study.db.url=jdbc:postgresql://127.0.0.1:1/study", *values.map { (name, value) -> "$name=$value" }.toTypedArray())
            .run { context ->
                sessions = context.getBean(StudyProgressService::class.java).accountSessions
                assertEquals(sessions!!.enabled, context.getBean(AccountLoginService::class.java).start("req-1", "/") != null)
            }
        return sessions!!
    }

    @Test
    fun `다섯 값이 모두 있으면 켜지고 하나라도 비거나 틀리면 꺼지며 로그에는 이름만 남는다`() {
        assertEquals(AccountSessions(setOf(11, 22)), sessionsWith(complete))
        assertEquals(AccountSessions.OFF, sessionsWith(emptyMap()))
        complete.keys.forEach { name -> assertEquals(AccountSessions.OFF, sessionsWith(complete - name), "$name 없이 켜졌다") }
        mapOf("GITHUB_OAUTH_REDIRECT_URI" to "https://study.example/callback#x", "ACCOUNT_LOGIN_SECRET" to "short", "ACCOUNT_ALLOWED_GITHUB_IDS" to "11,octo")
            .forEach { (name, value) ->
                assertEquals(AccountSessions.OFF, sessionsWith(complete + (name to value)), "$name 이 틀렸는데 켜졌다")
                assertTrue(logs.lines.last { it.contains("account login: off") }.contains("malformed=[$name]"))
            }
        assertTrue(logs.lines.none { it.contains("VALUE-MARKER") || it.contains("octo") })
    }
}
