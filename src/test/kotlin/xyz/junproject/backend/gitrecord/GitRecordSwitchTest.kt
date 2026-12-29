package xyz.junproject.backend.gitrecord

import jakarta.servlet.http.Cookie
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.scheduling.config.FixedDelayTask
import org.springframework.scheduling.config.ScheduledTaskHolder
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import xyz.junproject.backend.account.SignupApplication
import xyz.junproject.backend.account.SignupApplication.Companion.LOGIN
import xyz.junproject.backend.account.SignupApplication.Companion.assertError
import xyz.junproject.backend.account.VISITOR_COOKIE
import xyz.junproject.backend.progress.domain.VisitorToken
import java.time.Duration

/** 실제 앱을 띄워 — 켜짐 · 요청의 꼴 · 다른 기능이 그대로인 것. DB 와 Redis 는 없다 */
class GitRecordSwitchTest {
    private val path = "/api/account/git-record"
    private val on = LOGIN + mapOf("GITHUB_APP_CLIENT_ID" to FakeGitHubRepositories.CLIENT_ID, "GITHUB_APP_PRIVATE_KEY" to FakeGitHubRepositories.privateKeyText, "GITHUB_APP_SLUG" to FakeGitHubRepositories.SLUG)
    private val bodies = mapOf("check" to "{}", "link" to """{"repository_id":1,"public_confirmed":false}""", "save" to """{"link_id":"00000000-0000-0000-0000-000000000001"}""", "unlink" to """{"confirm":"unlink","link_id":"00000000-0000-0000-0000-000000000001"}""")

    private fun SignupApplication.answer(request: MockHttpServletRequestBuilder): MockHttpServletResponse =
        mockMvc.perform(request).andReturn().response.also { SignupApplication.assertNotStored(it, "$path ${it.status}") }

    private fun SignupApplication.send(action: String, body: String, contentType: String = "application/json") =
        answer(post("$path/$action").contentType(contentType).content(body))

    @Test
    fun `꺼져 있으면 상태만 답하고 로그인은 그대로다`() {
        listOf(LOGIN, on - "GITHUB_APP_SLUG", on - "GITHUB_APP_CLIENT_ID", on + ("GITHUB_APP_PRIVATE_KEY" to "wrong"), on + ("GITHUB_OAUTH_CLIENT_SECRET" to "")).forEach { settings ->
            SignupApplication(settings).use { application ->
                assertEquals(mapOf("available" to false, "install_url" to null, "link" to null), SignupApplication.dataOf(application.answer(get(path))))
                bodies.forEach { (action, body) -> assertError(404, "git_record_unavailable", application.send(action, body), action) }
                assertError(404, "git_record_unavailable", application.send("save", "x", "text/plain"), "켜짐을 먼저 본다")
                val loginStart = application.mockMvc.perform(get("/api/account/login/start")).andReturn().response.status
                assertEquals(if (settings["GITHUB_OAUTH_CLIENT_SECRET"] == "") 404 else 200, loginStart)
            }
        }
    }

    @Test
    fun `하루 한 번 저장의 살핌은 앞의 것이 끝난 뒤 5분마다 돈다`() = SignupApplication(LOGIN).use { application ->
        val tasks = application.context.getBeansOfType(ScheduledTaskHolder::class.java).values.flatMap { it.scheduledTasks }.map { it.task }
        val pass = tasks.single { GitRecordSchedule::class.java.name in it.toString() } as FixedDelayTask
        assertEquals(Duration.ofMinutes(5), pass.intervalDuration)
    }

    @Test
    fun `켜져 있으면 꼴을 세션보다 먼저 보고 DB 가 없으면 그렇게 답한다`() = SignupApplication(on).use { application ->
        assertError(401, "login_required", application.answer(get(path)))
        bodies.forEach { (action, body) ->
            assertError(415, "unsupported_media_type", application.send(action, body, "text/plain"), action)
            listOf("", "[]", "{", "$body x").forEach { assertError(400, "invalid_request", application.send(action, it), "$action $it") }
            assertError(401, "login_required", application.send(action, body), action)
        }
        listOf("{}", """{"repository_id":1}""", """{"repository_id":"1","public_confirmed":true}""", """{"repository_id":1.5,"public_confirmed":true}""",
            """{"repository_id":0,"public_confirmed":true}""", """{"repository_id":1,"public_confirmed":"true"}""").forEach {
            assertError(400, "invalid_request", application.send("link", it), it)
        }
        listOf("{}", """{"confirm":"unlink"}""", """{"confirm":"yes","link_id":"00000000-0000-0000-0000-000000000001"}""", """{"confirm":"unlink","link_id":"1-1-1-1-1"}""",
            """{"confirm":"unlink","link_id":"x"}""", """{"confirm":"unlink","link_id":1}""").forEach { assertError(400, "invalid_request", application.send("unlink", it), it) }
        listOf("{}", """{"link_id":null}""", """{"link_id":1}""", """{"link_id":"x"}""", """{"link_id":"1-1-1-1-1"}""").forEach { assertError(400, "invalid_request", application.send("save", it), it) }
        val session = Cookie(VISITOR_COOKIE, VisitorToken.issueSession())
        assertError(503, "storage_unavailable", application.answer(get(path).cookie(session)))
    }
}
