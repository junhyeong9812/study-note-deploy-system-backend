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
import xyz.junproject.backend.progress.domain.VisitorToken
import xyz.junproject.backend.progress.usecase.AccountSessions
import xyz.junproject.backend.progress.usecase.StudyProgressService
import xyz.junproject.backend.progress.usecase.VisitorLookup
import xyz.junproject.backend.shared.infra.RequestLog

/** 설정 다섯이 모두 있을 때만 켜지고, 그 값이 방문자를 찾는 쪽까지 닿는다 */
class AccountWiringTest {
    private val logs = LogCapture()
    @AfterEach fun close() = logs.close()

    private val complete = mapOf(
        "GITHUB_OAUTH_CLIENT_ID" to "client-id", "GITHUB_OAUTH_CLIENT_SECRET" to "VALUE-MARKER-secret",
        "GITHUB_OAUTH_REDIRECT_URI" to "https://study.example/api/account/github/callback",
        "ACCOUNT_LOGIN_SECRET" to "VALUE-MARKER-0123456789abcdef-0123", "ACCOUNT_ALLOWED_GITHUB_IDS" to "11, 22",
        "CLAUDE_RUNNER_SECRET" to "VALUE-MARKER-runner",
    )

    /** 이 설정으로 띄운다 — 로그인이 켜졌는가. 설정이 정한 값과 로그인의 시작이 어긋나지 않는지도 본다 */
    private fun enabledWith(values: Map<String, String>, check: (AccountSessions, StudyProgressService) -> Unit = { _, _ -> }): Boolean {
        var enabled = false
        ApplicationContextRunner()
            .withUserConfiguration(ProgressConfiguration::class.java, AccountConfiguration::class.java)
            .withBean(StringRedisTemplate::class.java, { mockk<StringRedisTemplate>(relaxed = true) })
            .withBean(RequestLog::class.java, { logs.requestLog })
            .withBean(ObjectMapper::class.java, { ObjectMapper() })
            .withPropertyValues("study.db.url=jdbc:postgresql://127.0.0.1:1/study", *values.map { (name, value) -> "$name=$value" }.toTypedArray())
            .run { context ->
                val sessions = context.getBean(AccountSessions::class.java)
                enabled = sessions.enabled
                assertEquals(enabled, context.getBean(AccountLoginService::class.java).start("req-1", "/") != null)
                check(sessions, context.getBean(StudyProgressService::class.java))
            }
        return enabled
    }

    private fun startupLines() = logs.lines.filter { it.contains("account login: ") }

    @Test
    fun `다섯 값이 모두 있으면 켜지고 방문자를 찾는 쪽이 세션 표를 본다`() {
        assertTrue(enabledWith(complete) { sessions, progress ->
            assertEquals(setOf(11L, 22L), sessions.allowedGithubIds)
            // DB 가 없으므로 세션 표를 보았다면 확인 불가다 — 보지 않았다면 모르는 토큰
            assertEquals(VisitorLookup.Unavailable, progress.identify("req-1", VisitorToken.issueSession()))
        })
        assertEquals(listOf("INFO account login: on(allowed=2)"), startupLines())
    }

    @Test
    fun `다섯이 모두 비었으면 INFO 한 줄로 꺼지고 세션 표를 보지 않는다`() {
        assertFalse(enabledWith(mapOf("CLAUDE_RUNNER_SECRET" to "runner")) { _, progress ->
            assertEquals(VisitorLookup.Unknown, progress.identify("req-1", VisitorToken.issueSession()))
        })
        assertEquals(listOf("INFO account login: off(not configured)"), startupLines())
    }

    @Test
    fun `일부만 있거나 꼴이 틀리면 WARN 에 이름만 남기고 꺼진다`() {
        (complete.keys - "CLAUDE_RUNNER_SECRET").forEach { name ->
            assertFalse(enabledWith(complete - name), "$name 없이 켜졌다")
            assertEquals("WARN account login: off(missing=[$name] malformed=[])", startupLines().last())
        }
        mapOf("GITHUB_OAUTH_REDIRECT_URI" to "https://study.example/callback#x", "ACCOUNT_LOGIN_SECRET" to "short", "ACCOUNT_ALLOWED_GITHUB_IDS" to "11,octo")
            .forEach { (name, value) ->
                assertFalse(enabledWith(complete + (name to value)), "$name 이 틀렸는데 켜졌다")
                assertEquals("WARN account login: off(missing=[] malformed=[$name])", startupLines().last())
            }
        assertTrue(logs.lines.none { it.contains("VALUE-MARKER") || it.contains("octo") })
    }

    @Test
    fun `켜졌는데 주소를 해시할 비밀값이 없으면 WARN 이 그 이름을 말한다`() {
        assertTrue(enabledWith(complete - "CLAUDE_RUNNER_SECRET"))
        assertTrue(startupLines().last().let { it.startsWith("WARN") && it.contains("CLAUDE_RUNNER_SECRET") }, startupLines().toString())
    }
}
