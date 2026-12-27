package xyz.junproject.backend.gitrecord

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tools.jackson.databind.ObjectMapper
import xyz.junproject.backend.gitrecord.domain.GitHubApp
import xyz.junproject.backend.progress.LogCapture
import xyz.junproject.backend.progress.usecase.AccountSessions
import java.security.KeyPairGenerator
import java.time.Instant
import java.util.Base64

/** 켜짐 — 로그인이 켜져 있고 세 값이 맞을 때만. 값은 로그에 없다 */
class GitRecordSettingsTest {
    private val logs = LogCapture()
    @AfterEach fun close() = logs.close()

    private fun lineWith(key: String, slug: String, sessions: AccountSessions = AccountSessions(setOf(1)), clientId: String = "Iv1.app-client"): String {
        val before = logs.lines.size
        GitRecordConfiguration(clientId, key, slug, sessions)
        return logs.lines.drop(before).single { it.contains("git record: ") }
    }

    private fun keyText(algorithm: String, bits: Int): String =
        Base64.getEncoder().encodeToString(KeyPairGenerator.getInstance(algorithm).apply { initialize(bits) }.generateKeyPair().private.encoded)

    @Test
    fun `세 값과 로그인이 맞을 때만 켜지고 그 밖은 이름만 남긴다`() {
        val key = FakeGitHubRepositories.privateKeyText
        assertEquals("INFO git record: on", lineWith(key, "my-app"))
        assertEquals("INFO git record: off(not configured)", lineWith("", "", clientId = ""))
        assertEquals("WARN git record: off(missing=[GITHUB_APP_PRIVATE_KEY, GITHUB_APP_SLUG] malformed=[])", lineWith("", ""))
        assertEquals("WARN git record: off(missing=[GITHUB_APP_CLIENT_ID] malformed=[])", lineWith(key, "my-app", clientId = ""))
        listOf("ID-MARKER x", "ID-MARKER\"", "a".repeat(101)).forEach { wrong ->
            assertEquals("WARN git record: off(missing=[] malformed=[GITHUB_APP_CLIENT_ID])", lineWith(key, "my-app", clientId = wrong))
        }
        assertEquals("WARN git record: off(missing=[GITHUB_APP_SLUG] malformed=[])", lineWith(key, ""))
        assertEquals("WARN git record: off(missing=[GITHUB_APP_PRIVATE_KEY] malformed=[])", lineWith("", "my-app"))
        assertEquals("WARN git record: off(account login is off)", lineWith(key, "my-app", AccountSessions.OFF))
        val wrongKeys = listOf("KEY-MARKER-not-base64", Base64.getEncoder().encodeToString("KEY-MARKER".toByteArray()), keyText("RSA", 1024), keyText("EC", 256))
        wrongKeys.forEach { wrong -> assertEquals("WARN git record: off(missing=[] malformed=[GITHUB_APP_PRIVATE_KEY])", lineWith(wrong, "my-app")) }
        listOf("My-App", "-app", "app-", "a/b", "a".repeat(101), "SLUG-MARKER ").forEach { wrong ->
            assertEquals("WARN git record: off(missing=[] malformed=[GITHUB_APP_SLUG])", lineWith(key, wrong))
        }
        assertTrue(GitHubApp.usableSlug("a") && GitHubApp.usableSlug("a".repeat(100)))
    }

    @Test
    fun `JWT 는 App 의 열쇠로 서명되고 1분 앞에서 9분 뒤까지다`() {
        val token = FakeGitHubRepositories.app.token(Instant.ofEpochSecond(1_800_000_000))
        assertTrue(FakeGitHubRepositories.signedByApp(token))
        val (header, claims) = token.split('.').take(2).map { ObjectMapper().readTree(Base64.getUrlDecoder().decode(it)) }
        assertEquals("RS256", header.path("alg").stringValue())
        assertEquals(1_799_999_940L to 1_800_000_540L, claims.path("iat").longValue() to claims.path("exp").longValue())
        assertEquals(FakeGitHubRepositories.CLIENT_ID, claims.path("iss").stringValue())
    }
}
