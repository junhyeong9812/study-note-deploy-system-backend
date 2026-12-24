package xyz.junproject.backend.account.infra

import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import xyz.junproject.backend.account.usecase.GitHubIdentity
import xyz.junproject.backend.account.usecase.GitHubIdentityPort
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * GitHub OAuth 의 두 호출 — code 를 access token 으로 바꾸고 `GET /user` 로 숫자 id 를 읽은 뒤 토큰을 버린다(어디에도 남기지 않고 부르는 쪽에도 주지 않는다).
 * 리다이렉트를 따르지 않고 · 재시도하지 않고 · 호출마다 연결 [connectTimeout] · 전체 [callTimeout] · 몸 [MAX_BODY_BYTES] 까지.
 * 던지지 않는다 — 실패는 정해진 낱말로만 돌려준다(GitHub 의 몸 · 예외의 글에는 값이 섞일 수 있다). 이 클래스는 로그를 남기지 않는다.
 */
class GitHubOAuthClient(
    private val clientId: String,
    private val clientSecret: String,
    private val redirectUri: String,
    private val objectMapper: ObjectMapper,
    private val webBaseUrl: String = "https://github.com",
    private val apiBaseUrl: String = "https://api.github.com",
    private val connectTimeout: Duration = Duration.ofSeconds(3),
    private val callTimeout: Duration = Duration.ofSeconds(5),
) : GitHubIdentityPort {
    override fun identify(code: String, verifier: String): GitHubIdentity {
        val exchanged = when (val answer = call(tokenRequest(code, verifier))) {
            is Answer.Failed -> return GitHubIdentity.Unavailable(TOKEN_STAGE, answer.cause)
            is Answer.Received -> answer
        }
        // 오류도 200 으로 올 수 있어 상태 코드가 아니라 몸으로 가른다
        val token = exchanged.json?.path("access_token")?.takeIf { it.isString }?.stringValue()
        if (token == null) return refusedExchange(exchanged)
        // 머리글에 실을 수 없는 글자가 있으면 JDK 의 예외 글에 토큰이 실린다 — 싣기 전에 본다
        if (!HEADER_SAFE.matches(token)) return GitHubIdentity.Unavailable(TOKEN_STAGE, "malformed")
        val user = when (val answer = call(userRequest(token))) {
            is Answer.Failed -> return GitHubIdentity.Unavailable(USER_STAGE, answer.cause)
            is Answer.Received -> answer
        }
        if (user.status != 200) return GitHubIdentity.Unavailable(USER_STAGE, "status_${user.status}")
        val profile = user.json ?: return GitHubIdentity.Unavailable(USER_STAGE, "malformed")
        val id = profile.path("id").takeIf { it.isIntegralNumber && it.canConvertToLong() }?.longValue()?.takeIf { it > 0 }
            ?: return GitHubIdentity.Unavailable(USER_STAGE, "malformed")
        return GitHubIdentity.Identified(id, profile.path("login").takeIf { it.isString }?.stringValue()?.takeIf(LOGIN::matches))
    }

    private fun refusedExchange(answer: Answer.Received): GitHubIdentity =
        when (val error = answer.json?.path("error")?.takeIf { it.isString }?.stringValue()) {
            "bad_verification_code" -> GitHubIdentity.CodeRejected
            "incorrect_client_credentials", "redirect_uri_mismatch" -> GitHubIdentity.Unavailable(TOKEN_STAGE, error, misconfigured = true)
            null -> GitHubIdentity.Unavailable(TOKEN_STAGE, if (answer.status == 200) "malformed" else "status_${answer.status}")
            else -> GitHubIdentity.Unavailable(TOKEN_STAGE, "other")
        }

    private fun tokenRequest(code: String, verifier: String): HttpRequest {
        val form = listOf("client_id" to clientId, "client_secret" to clientSecret, "code" to code, "redirect_uri" to redirectUri, "code_verifier" to verifier)
            .joinToString("&") { (name, value) -> "$name=${URLEncoder.encode(value, Charsets.UTF_8)}" }
        return HttpRequest.newBuilder(URI.create("$webBaseUrl/login/oauth/access_token"))
            .header("Accept", "application/json")
            .header("Content-Type", "application/x-www-form-urlencoded")
            .header("User-Agent", USER_AGENT)
            .POST(HttpRequest.BodyPublishers.ofString(form))
            .build()
    }

    private fun userRequest(token: String): HttpRequest = HttpRequest.newBuilder(URI.create("$apiBaseUrl/user"))
        .header("Authorization", "Bearer $token")
        .header("Accept", "application/vnd.github+json")
        .header("X-GitHub-Api-Version", API_VERSION)
        .header("User-Agent", USER_AGENT)
        .GET()
        .build()

    private sealed interface Answer {
        class Received(val status: Int, val json: JsonNode?) : Answer
        class Failed(val cause: String) : Answer
    }

    /** 한 번 부른다 — 머리글이 온 뒤 몸에서 멈춰도 [callTimeout] 에 끝난다. 끝나면 어떤 경우든 연결을 닫는다 */
    private fun call(request: HttpRequest): Answer {
        val client = HttpClient.newBuilder()
            .connectTimeout(connectTimeout)
            .followRedirects(HttpClient.Redirect.NEVER)   // client secret · 토큰이 다른 곳으로 가지 않게
            .version(HttpClient.Version.HTTP_1_1)
            .build()
        return try {
            client.sendAsync(request, HttpResponse.BodyHandlers.ofInputStream()).thenApply { response ->
                val body = response.body().use { it.readNBytes(MAX_BODY_BYTES + 1) }
                if (body.size > MAX_BODY_BYTES) Answer.Failed("body_too_large") else Answer.Received(response.statusCode(), jsonOf(body))
            }.get(callTimeout.toNanos(), TimeUnit.NANOSECONDS)
        } catch (_: TimeoutException) {
            Answer.Failed("timeout")
        } catch (_: ExecutionException) {
            Answer.Failed("unreachable")
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            Answer.Failed("interrupted")
        } finally {
            client.shutdownNow()
        }
    }

    private fun jsonOf(body: ByteArray): JsonNode? = try { objectMapper.readTree(body)?.takeIf { it.isObject } } catch (_: Exception) { null }

    private companion object {
        const val TOKEN_STAGE = "token"
        const val USER_STAGE = "user"
        const val API_VERSION = "2026-03-10"
        /** GitHub API 는 User-Agent 가 없는 요청을 거절한다 */
        const val USER_AGENT = "study-note-backend"
        const val MAX_BODY_BYTES = 64 * 1024
        val HEADER_SAFE = Regex("^[!-~]+$")
        /** 일반 계정은 영숫자와 `-`, 관리형 계정은 끝에 `_` 와 단축 코드 */
        val LOGIN = Regex("^[A-Za-z0-9_-]{1,39}$")
    }
}
