package xyz.junproject.backend.account

import jakarta.servlet.http.Cookie
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import xyz.junproject.backend.account.GitRecordContractSettings.ON
import xyz.junproject.backend.account.GitRecordContractSettings.PRIVATE_KEY
import xyz.junproject.backend.account.GitRecordContractSettings.SLUG
import xyz.junproject.backend.account.SignupApplication.Companion.LOGIN
import xyz.junproject.backend.account.SignupApplication.Companion.LOGIN_OFF
import xyz.junproject.backend.account.SignupApplication.Companion.assertError
import xyz.junproject.backend.account.SignupApplication.Companion.assertNotStored
import xyz.junproject.backend.account.SignupApplication.Companion.dataOf
import xyz.junproject.backend.progress.domain.VisitorToken
import java.security.KeyPairGenerator
import java.util.Base64

/** 깃 저장의 요청 넷과 맞는 몸 */
val GIT_RECORD_POSTS = linkedMapOf("check" to "{}", "link" to """{"repository_id":11,"public_confirmed":false}""", "save" to "{}", "unlink" to """{"confirm":"unlink"}""")

fun SignupApplication.gitRecord(cookie: Cookie?): MockHttpServletResponse = perform(get("/api/account/git-record").apply { cookie?.let { cookie(it) } })
fun SignupApplication.gitRecordPost(name: String, cookie: Cookie?, body: String? = GIT_RECORD_POSTS.getValue(name), contentType: String? = "application/json"): MockHttpServletResponse =
    perform(post("/api/account/git-record/$name").apply { cookie?.let { cookie(it) }; contentType?.let { header("Content-Type", it) }; body?.let { content(it) } })

/**
 * 깃 저장의 켜짐 · 꺼짐 · 몸의 꼴(계약 1 · 3절) — 닿지 못하는 DB 를 두고 실제 앱을 띄운다. DB 를 보아야 아는 답이면 503 이 되므로 그 밖의 답은 그 전에 정해졌다는 뜻이다.
 * 구현을 보지 않고 계약에서 썼다.
 */
@ExtendWith(OutputCaptureExtension::class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class GitRecordContractSettingsTest {
    private val github = GitRecordContractGitHub(GitRecordContractSettings.APP_KEYS.public)
    private val session = Cookie(VISITOR_COOKIE, VisitorToken.issueSession())

    @AfterAll fun close() = github.close()

    /** 켜고 끄는 줄(`git record: …`)만 */
    private fun startLines(output: CapturedOutput, from: Int) = output.all.substring(from).lines().filter { it.contains("git record: ") || it.contains("GITHUB_APP_") }

    private fun assertOff(application: SignupApplication, what: String) {
        listOf(null, session).forEach { cookie ->
            val response = application.gitRecord(cookie)
            assertEquals(mapOf<String, Any?>("available" to false, "install_url" to null, "link" to null), dataOf(response, what), what)
            assertNotStored(response, what)
        }
        GIT_RECORD_POSTS.forEach { (name, body) ->
            // 켜짐이 가장 먼저다 — Content-Type 도 몸도 틀려도 꺼졌다고 답한다
            listOf(body to "application/json", "{broken" to "application/json", body to "text/plain").forEach { (sent, contentType) ->
                val response = application.gitRecordPost(name, session, sent, contentType)
                assertError(404, "git_record_unavailable", response, "$what $name $sent $contentType")
                assertNotStored(response, "$what $name")
            }
        }
        assertEquals(emptyList<String>(), github.received.map { it.toString() }, "$what: 꺼졌는데 GitHub 에 닿았다")
    }

    @Test
    fun `값이 비거나 틀리면 깃 저장만 꺼지고 로그에는 변수의 이름만 남는다`(output: CapturedOutput) {
        github.reset()
        val key = "GITHUB_APP_PRIVATE_KEY"
        val slug = "GITHUB_APP_SLUG"
        val elliptic = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()
        // 설정 · 로그에 나와야 하는 이름(비면 INFO 의 not configured)
        listOf(
            Triple("둘 다 없음", emptyMap(), null),
            Triple("둘 다 빈 값", mapOf(key to "", slug to ""), null),
            Triple("열쇠만", mapOf(key to PRIVATE_KEY), slug),
            Triple("이름만", mapOf(slug to SLUG), key),
            Triple("base64 가 아닌 열쇠", mapOf(key to "KEY-VALUE-MARKER-%%%", slug to SLUG), key),
            Triple("열쇠가 아닌 base64", mapOf(key to Base64.getEncoder().encodeToString("KEY-VALUE-MARKER-0123456789".toByteArray()), slug to SLUG), key),
            Triple("1024비트", mapOf(key to GitRecordContractSettings.encoded(GitRecordContractSettings.rsa(1024)), slug to SLUG), key),
            Triple("RSA 가 아님", mapOf(key to GitRecordContractSettings.encoded(elliptic), slug to SLUG), key),
            Triple("이름의 대문자", mapOf(key to PRIVATE_KEY, slug to "SLUG-Marker"), slug),
            Triple("이름 끝의 -", mapOf(key to PRIVATE_KEY, slug to "slug-marker-"), slug),
            Triple("이름의 빗금", mapOf(key to PRIVATE_KEY, slug to "slug/marker"), slug),
            Triple("101자의 이름", mapOf(key to PRIVATE_KEY, slug to "s".repeat(101)), slug),
        ).forEach { (what, values, named) ->
            val before = output.all.length
            SignupApplication(LOGIN + values).use { application ->
                assertOff(application, what)
                assertEquals(true, application.me(null)["available"], "$what: 로그인까지 꺼졌다")
            }
            val lines = startLines(output, before)
            if (named == null) {
                assertEquals(1, lines.size, "$what $lines")
                assertTrue(lines.single().contains("INFO") && lines.single().contains("git record: off(not configured)"), "$what $lines")
            } else {
                assertTrue(lines.any { it.contains("WARN") && it.contains(named) }, "$what: $named 를 알리지 않았다 $lines")
            }
            val said = output.all.substring(before)
            values.values.filter { it.length >= 8 }.forEach { value -> assertFalse(said.contains(value), "$what: 값이 로그에 있다") }
            assertFalse(said.contains("KEY-VALUE-MARKER") || said.contains("InvalidKey") || said.contains("Illegal base64"), "$what: 값이나 예외의 글이 로그에 있다")
        }
    }

    @Test
    fun `로그인이 꺼져 있으면 값이 맞아도 깃 저장은 꺼진다`() {
        github.reset()
        SignupApplication(ON + LOGIN_OFF).use { assertOff(it, "로그인 꺼짐") }
    }

    @Test
    fun `맞는 값이면 켜졌다고 한 줄을 남기고 이름의 끝과 끝도 받는다`(output: CapturedOutput) {
        listOf("a", "a".repeat(100), SLUG).forEach { slug ->
            val before = output.all.length
            SignupApplication(ON + ("GITHUB_APP_SLUG" to slug)).close()
            val lines = startLines(output, before)
            assertEquals(1, lines.size, "$slug $lines")
            assertTrue(lines.single().contains("INFO") && lines.single().trimEnd().endsWith("git record: on"), lines.toString())
            assertFalse(output.all.substring(before).contains(PRIVATE_KEY), "열쇠가 로그에 있다")
        }
    }

    @Test
    fun `켜져 있으면 Content-Type 과 몸을 세션보다 먼저 보고 DB 오류는 503 이다`() {
        github.reset()
        SignupApplication(ON).use { application ->
            fun refused(status: Int, code: String, response: MockHttpServletResponse, what: String) { assertError(status, code, response, what); assertNotStored(response, what) }
            refused(503, "storage_unavailable", application.gitRecord(session), "GET")
            GIT_RECORD_POSTS.forEach { (name, body) ->
                listOf(null, "text/plain", "application/x-www-form-urlencoded", "multipart/form-data; boundary=x", "broken").forEach { contentType ->
                    listOf(body, "{broken").forEach { sent -> refused(415, "unsupported_media_type", application.gitRecordPost(name, null, sent, contentType), "$name $contentType") }
                }
                listOf(null, "", "null", "[]", "\"x\"", "{broken", "$body x").forEach { sent -> refused(400, "invalid_request", application.gitRecordPost(name, null, sent), "$name 몸 $sent") }
                refused(503, "storage_unavailable", application.gitRecordPost(name, session, contentType = "application/json;charset=UTF-8"), "$name DB 오류")
            }
            listOf("{}", """{"repository_id":11}""", """{"public_confirmed":true}""", """{"repository_id":"11","public_confirmed":true}""", """{"repository_id":null,"public_confirmed":true}""",
                """{"repository_id":1.5,"public_confirmed":true}""", """{"repository_id":99999999999999999999,"public_confirmed":true}""", """{"repository_id":[11],"public_confirmed":true}""",
                """{"repository_id":11,"public_confirmed":"true"}""", """{"repository_id":11,"public_confirmed":null}""", """{"repository_id":11,"public_confirmed":1}""",
            ).forEach { refused(400, "invalid_request", application.gitRecordPost("link", session, it), "link 몸 $it") }
            listOf("{}", """{"confirm":null}""", """{"confirm":true}""", """{"confirm":"UNLINK"}""", """{"confirm":"unlink "}""", """{"confirm":"withdraw"}""", """{"confirm":["unlink"]}""")
                .forEach { refused(400, "invalid_request", application.gitRecordPost("unlink", session, it), "unlink 몸 $it") }
        }
        assertEquals(0, github.received.size)
    }
}
