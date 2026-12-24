package xyz.junproject.backend.account

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tools.jackson.databind.ObjectMapper
import xyz.junproject.backend.account.infra.GitHubOAuthClient
import xyz.junproject.backend.account.usecase.GitHubIdentity
import java.time.Duration

/** GitHub 의 두 호출 — 요청의 꼴과, 답 · 실패의 갈래(던지지 않는다 · 정해진 낱말만) */
class GitHubOAuthClientTest {
    private val github = FakeGitHub()
    @AfterEach fun close() = github.close()

    private fun identify(timeout: Duration = Duration.ofSeconds(5)) = github.client(timeout).identify("code&1", "verifier")

    @Test
    fun `code 와 비밀값은 토큰 교환의 몸에만 싣고 토큰은 user 의 머리글에만 싣는다`() {
        assertEquals(GitHubIdentity.Identified(4242, "octo-cat"), identify())
        val (exchange, user) = github.received
        assertEquals("client_id=client-id&client_secret=${FakeGitHub.CLIENT_SECRET}&code=code%261&" +
            "redirect_uri=https%3A%2F%2Fstudy.example%2Fapi%2Faccount%2Fgithub%2Fcallback&code_verifier=verifier", exchange.body)
        assertEquals("application/json", exchange.headers["accept"])
        assertEquals("Bearer ${FakeGitHub.ACCESS_TOKEN}", user.headers["authorization"])
        assertEquals("2026-03-10", user.headers["x-github-api-version"])
        assertEquals("study-note-backend", user.headers["user-agent"])
        assertEquals(2, github.received.size)
    }

    @Test
    fun `토큰 교환의 거절은 상태 코드가 아니라 몸의 낱말로 가른다`() {
        github.tokenAnswer = { github.send(it, 200, """{"error":"bad_verification_code"}""") }
        assertEquals(GitHubIdentity.CodeRejected, identify())
        github.tokenAnswer = { github.send(it, 200, """{"error":"incorrect_client_credentials"}""") }
        assertEquals(GitHubIdentity.Unavailable("token", "incorrect_client_credentials", misconfigured = true), identify())
        github.tokenAnswer = { github.send(it, 200, """{"error":"${FakeGitHub.ACCESS_TOKEN}"}""") }
        assertEquals(GitHubIdentity.Unavailable("token", "other"), identify(), "GitHub 의 글을 옮겼다")
        github.tokenAnswer = { github.send(it, 502, "<html>") }
        assertEquals(GitHubIdentity.Unavailable("token", "status_502"), identify())
        github.tokenAnswer = { github.send(it, 200, """{"access_token":"a\nb"}""") }
        assertEquals(GitHubIdentity.Unavailable("token", "malformed"), identify())
        assertTrue(github.received.none { it.path == "/user" })
    }

    @Test
    fun `user 의 id 가 양의 정수가 아니면 쓸 수 없고 login 의 꼴이 틀리면 null 로 진행한다`() {
        listOf("""{"id":"4242","login":"a"}""", """{"id":0}""", """{"id":4.5}""", """{"login":"a"}""", "[]", "x").forEach { body ->
            github.userAnswer = { github.send(it, 200, body) }
            assertEquals(GitHubIdentity.Unavailable("user", "malformed"), identify(), body)
        }
        github.userAnswer = { github.send(it, 200, """{"id":4242,"login":"<b>"}""") }
        assertEquals(GitHubIdentity.Identified(4242, null), identify())
        github.userAnswer = { github.send(it, 401, """{"id":4242,"login":"a"}""") }
        assertEquals(GitHubIdentity.Unavailable("user", "status_401"), identify())
    }

    @Test
    fun `몸에서 멈추면 기한에 끝나고 너무 큰 몸과 리다이렉트는 받지 않는다`() {
        github.tokenAnswer = { exchange -> exchange.sendResponseHeaders(200, 100); exchange.responseBody.write('{'.code); exchange.responseBody.flush(); Thread.sleep(10_000) }
        val startedAt = System.nanoTime()
        assertEquals(GitHubIdentity.Unavailable("token", "timeout"), identify(Duration.ofMillis(500)))
        assertTrue(System.nanoTime() - startedAt < 5_000_000_000, "기한을 넘겨 기다렸다")
        github.tokenAnswer = { github.send(it, 200, " ".repeat(64 * 1024 + 1)) }
        assertEquals(GitHubIdentity.Unavailable("token", "body_too_large"), identify())
        github.tokenAnswer = { it.responseHeaders.add("Location", "/user"); github.send(it, 302, "") }
        assertEquals(GitHubIdentity.Unavailable("token", "status_302"), identify())
        assertTrue(github.received.none { it.path == "/user" })
        val unreachable = GitHubOAuthClient("client-id", "secret", FakeGitHub.REDIRECT_URI, ObjectMapper(), "http://127.0.0.1:1", "http://127.0.0.1:1")
        assertEquals(GitHubIdentity.Unavailable("token", "unreachable"), unreachable.identify("code", "verifier"))
    }
}
