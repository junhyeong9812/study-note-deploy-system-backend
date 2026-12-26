package xyz.junproject.backend.account

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import xyz.junproject.backend.account.SignupApplication.Companion.ADMIN_SECRET
import xyz.junproject.backend.account.SignupApplication.Companion.LOGIN
import xyz.junproject.backend.account.SignupApplication.Companion.LOGIN_OFF
import xyz.junproject.backend.account.SignupApplication.Companion.assertError

/**
 * 가입의 설정 둘(`ACCOUNT_PENDING_LIMIT` · `ACCOUNT_ADMIN_SECRET`) — 닿지 못하는 DB 를 두고 실제 앱을 띄운다.
 * DB 를 보아야 아는 답이면 503 이 되므로, 그 밖의 답은 DB 를 보기 전에 정해졌다는 뜻이다. 구현을 보지 않고 계약에서 썼다.
 */
@ExtendWith(OutputCaptureExtension::class)
class AccountSignupSettingsTest {

    private fun <T> withApplication(settings: Map<String, String>, check: (SignupApplication) -> T): T = SignupApplication(settings).use(check)
    private fun limit(value: String) = mapOf("ACCOUNT_PENDING_LIMIT" to value)

    @Test
    fun `신청을 받는지는 로그인이 켜져 있고 상한이 0 보다 클 때만 참이고 DB 를 보지 않는다`() {
        listOf(
            Triple(LOGIN, "1", true), Triple(LOGIN, "1000", true),
            Triple(LOGIN, "0", false), Triple(LOGIN, "", false), Triple(LOGIN, null, false),
            Triple(LOGIN_OFF, "50", false), Triple(emptyMap(), "50", false),
        ).forEach { (login, value, open) ->
            withApplication(login + (value?.let(::limit) ?: emptyMap())) { application ->
                assertEquals(mapOf<String, Any?>("available" to (login == LOGIN), "logged_in" to false, "login" to null, "applications_open" to open),
                    application.me(null), "상한 $value · 로그인 ${login == LOGIN}")
            }
        }
    }

    @Test
    fun `상한의 꼴이 틀리면 신청을 받지 않고 경고에 변수의 이름만 남긴다`(output: CapturedOutput) {
        listOf("-1", "1001", "LIMIT-MARKER", "7.25").forEach { value ->
            val before = output.all.length
            withApplication(LOGIN + limit(value)) { application -> assertEquals(false, application.me(null)["applications_open"], value) }
            val warnings = output.all.substring(before).lines().filter { it.contains("ACCOUNT_PENDING_LIMIT") }
            assertEquals(1, warnings.size, "$value: $warnings")
            assertTrue(warnings.single().contains("WARN"), warnings.single())
            assertFalse(warnings.single().substringAfter("ACCOUNT_PENDING_LIMIT").contains(value), "값이 로그에 있다: ${warnings.single()}")
        }
    }

    @Test
    fun `어드민의 비밀값이 비었거나 짧거나 요청의 값이 틀리면 DB 에 닿기 전에 401 이다`() {
        val short = ADMIN_SECRET.dropLast(1)
        assertEquals(32 to 31, ADMIN_SECRET.toByteArray().size to short.toByteArray().size)
        listOf(
            null to listOf(null, "", ADMIN_SECRET), "" to listOf(null, "", ADMIN_SECRET), short to listOf(null, short, ADMIN_SECRET),
            ADMIN_SECRET to listOf(null, "", short, ADMIN_SECRET + "x", ADMIN_SECRET.lowercase(), "x".repeat(32)),
        ).forEach { (configured, presented) ->
            withApplication(LOGIN + limit("50") + (configured?.let { mapOf("ACCOUNT_ADMIN_SECRET" to it) } ?: emptyMap())) { application ->
                presented.forEach { secret ->
                    val what = "설정 $configured · 머리글 $secret"
                    assertError(401, "unauthorized", application.listAccounts(secret), what)
                    assertError(401, "unauthorized", application.changeStatus(1, "pending", "approved", secret), what)
                    assertError(401, "unauthorized", application.deleteAccount(1, "pending", secret), what)
                }
                if (configured != ADMIN_SECRET) return@withApplication
                // 비밀값이 꼴보다 먼저다 — 몸 · 번호 · Content-Type 이 틀려도 비밀값부터 말한다
                assertError(401, "unauthorized", application.changeStatusWith(1, "{broken", null), "깨진 몸")
                assertError(401, "unauthorized", application.changeStatusWith(1, null, null), "없는 몸")
                assertError(401, "unauthorized", application.changeStatusWith(1, "x", null, contentType = "text/plain"), "글 몸")
                assertError(401, "unauthorized", application.changeStatus("abc", "pending", "approved", null), "숫자가 아닌 번호")
                assertError(401, "unauthorized", application.deleteAccount("abc", null, null), "숫자가 아닌 번호의 삭제")
                // 맞으면 비로소 DB 를 본다
                assertError(503, "storage_unavailable", application.listAccounts(), "맞는 비밀값의 목록")
                assertError(503, "storage_unavailable", application.changeStatus(1, "pending", "approved"), "맞는 비밀값의 바꿈")
                assertError(503, "storage_unavailable", application.deleteAccount(1, "pending"), "맞는 비밀값의 삭제")
            }
        }
    }

    @Test
    fun `상태 바꾸기와 삭제의 꼴이 틀리면 DB 에 닿기 전에 400 이다`() = withApplication(LOGIN + ("ACCOUNT_ADMIN_SECRET" to ADMIN_SECRET)) { application ->
        listOf(
            null, "", "{broken", "null", "[]", "\"approved\"", "{}", """{"from":"pending"}""", """{"to":"approved"}""", """{"from":null,"to":"approved"}""",
            """{"from":"pending","to":null}""", """{"from":"pending","to":1}""", """{"from":["pending"],"to":"approved"}""", """{"from":"PENDING","to":"approved"}""",
            """{"from":"pending","to":"deleted"}""", """{"from":"","to":"approved"}""", """{"from":"pending","to":" approved"}""",
        ).forEach { body -> assertError(400, "invalid_request", application.changeStatusWith(1, body), "몸 $body") }
        assertError(400, "invalid_request", application.changeStatus("abc", "pending", "approved"), "숫자가 아닌 번호")
        listOf(null, "", "PENDING", "deleted").forEach { from -> assertError(400, "invalid_request", application.deleteAccount(1, from), "본 상태 $from") }
        assertError(400, "invalid_request", application.deleteAccount("abc", "pending"), "숫자가 아닌 번호의 삭제")
    }
}
