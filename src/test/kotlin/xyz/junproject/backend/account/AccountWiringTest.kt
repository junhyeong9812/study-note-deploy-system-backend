package xyz.junproject.backend.account

import io.mockk.mockk
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.data.redis.core.StringRedisTemplate
import tools.jackson.databind.ObjectMapper
import xyz.junproject.backend.account.usecase.AccountAdminService
import xyz.junproject.backend.account.usecase.AccountLoginService
import xyz.junproject.backend.account.usecase.AccountView
import xyz.junproject.backend.progress.LogCapture
import xyz.junproject.backend.progress.ProgressConfiguration
import xyz.junproject.backend.progress.domain.AccountStatus
import xyz.junproject.backend.progress.domain.VisitorToken
import xyz.junproject.backend.progress.usecase.AccountRow
import xyz.junproject.backend.progress.usecase.AccountSessions
import xyz.junproject.backend.progress.usecase.StudyProgressService
import xyz.junproject.backend.progress.usecase.VisitorLookup
import xyz.junproject.backend.shared.infra.RequestLog

/** 설정 다섯과 러너의 비밀값이 모두 있을 때만 켜지고, 그 값이 방문자를 찾는 쪽까지 닿는다 */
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
    private fun enabledWith(values: Map<String, String>, inspect: (AccountLoginService, AccountAdminService) -> Unit = { _, _ -> },
                            check: (AccountSessions, StudyProgressService) -> Unit = { _, _ -> }): Boolean {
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
                inspect(context.getBean(AccountLoginService::class.java), context.getBean(AccountAdminService::class.java))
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
        complete.keys.forEach { name ->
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
    fun `신청의 상한은 0 부터 1000 까지의 정수이고 비었거나 틀리면 닫힌다`() {
        fun limitOf(value: String?): Int {
            var limit = -1
            val values = if (value == null) complete else complete + ("ACCOUNT_PENDING_LIMIT" to value)
            assertTrue(enabledWith(values, inspect = { login, admin ->
                limit = admin.pendingLimit
                assertEquals(limit > 0, (login.me("req-1", null) as AccountView.Known).applicationsOpen)
            }), "상한이 로그인을 껐다")
            return limit
        }
        listOf(null to 0, "" to 0, "0" to 0, "1" to 1, "50" to 50, "1000" to 1000).forEach { (value, limit) -> assertEquals(limit, limitOf(value), "$value") }
        assertTrue(logs.lines.none { it.contains("ACCOUNT_PENDING_LIMIT") })
        listOf("1001", "-1", "+5", "5.0", "VALUE-MARKER").forEachIndexed { index, value ->
            assertEquals(0, limitOf(value), value)
            assertEquals(index + 1, logs.lines.count { it == "WARN account applications: off(malformed=[ACCOUNT_PENDING_LIMIT])" })
        }
        assertTrue(logs.lines.none { it.contains("VALUE-MARKER") })
    }

    /** 문맥을 띄우는 쪽은 값의 공백을 떼므로 설정을 바로 만든다 */
    @Test
    fun `공백만 든 상한은 비운 것이 아니라 틀린 꼴이다`() {
        fun configure(limit: String) = AccountConfiguration("", "", "", "", "", "", limit, "")
        val warning = "WARN account applications: off(malformed=[ACCOUNT_PENDING_LIMIT])"
        configure("")
        assertFalse(logs.lines.contains(warning))
        configure("  ")
        assertEquals(1, logs.lines.count { it == warning }, logs.lines.toString())
    }

    @Test
    fun `허용 목록을 쓸 수 없으면 어드민은 모든 계정을 목록에 든 것으로 본다`() {
        listOf("", "11,octo").forEach { allowed ->
            assertFalse(enabledWith(complete + ("ACCOUNT_ALLOWED_GITHUB_IDS" to allowed), inspect = { _, admin ->
                listOf(11L, 12L).forEach { githubId ->
                    val account = AccountRow(1, githubId, null, AccountStatus.PENDING, java.time.Instant.EPOCH, null, java.time.Instant.EPOCH)
                    assertTrue(admin.allowedByConfiguration(account), "'$allowed' $githubId")
                }
            }))
        }
    }

    @Test
    fun `로그인이 꺼져 있으면 신청도 닫히지만 어드민은 허용 목록의 계정을 그대로 알아본다`() {
        val secret = "VALUE-MARKER-admin-0123456789abcdef"
        assertFalse(enabledWith(complete - "GITHUB_OAUTH_CLIENT_ID" + mapOf("ACCOUNT_PENDING_LIMIT" to "50", "ACCOUNT_ADMIN_SECRET" to secret), inspect = { login, admin ->
            assertEquals(false, (login.me("req-1", null) as AccountView.Known).applicationsOpen)
            assertFalse(admin.loginAvailable)
            assertTrue(admin.authorizes(secret))
            fun row(githubId: Long) = AccountRow(1, githubId, null, AccountStatus.PENDING, java.time.Instant.EPOCH, null, java.time.Instant.EPOCH)
            assertEquals(listOf(true, false), listOf(11L, 12L).map { admin.allowedByConfiguration(row(it)) })
        }))
    }

    @Test
    fun `어드민의 비밀값이 짧으면 로그인은 그대로이고 WARN 에 이름만 남긴다`() {
        assertTrue(enabledWith(complete + ("ACCOUNT_ADMIN_SECRET" to "VALUE-MARKER"), inspect = { _, admin -> assertFalse(admin.authorizes("VALUE-MARKER")) }))
        assertTrue(logs.lines.contains("WARN account admin: off(malformed=[ACCOUNT_ADMIN_SECRET])"), logs.lines.toString())
        assertTrue(logs.lines.none { it.contains("VALUE-MARKER") })
    }
}
