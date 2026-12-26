package xyz.junproject.backend.account

import jakarta.servlet.http.Cookie
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.web.util.UriComponentsBuilder
import tools.jackson.databind.json.JsonMapper
import xyz.junproject.backend.account.api.AccountController
import xyz.junproject.backend.account.usecase.AccountLoginService
import xyz.junproject.backend.account.usecase.GitHubIdentity
import xyz.junproject.backend.account.usecase.GitHubIdentityPort
import xyz.junproject.backend.account.usecase.LoginGate
import xyz.junproject.backend.account.usecase.LoginSettings
import xyz.junproject.backend.account.usecase.LoginStatePort
import xyz.junproject.backend.progress.LogCapture
import xyz.junproject.backend.progress.usecase.ProgressRecords
import xyz.junproject.backend.progress.usecase.StudyProgressService
import java.time.Clock
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/*
 * GitHub 로그인(T7)의 테스트가 함께 쓰는 자료 — 설계 study-note 저장소
 * `docs/cross-cutting/plans/2026-12-06/learning-path/t7-login-design.md` 9절. 구현을 보지 않고 쓴 테스트들이 쓴다.
 */

const val LOGIN_COOKIE = "__Host-study_login"
const val VISITOR_COOKIE = "study_visitor"

/** 메모리의 로그인 표시 — 단계마다 답을 정할 수 있다([admission] · [consumption] · [claim] 이 null 이면 실제 규칙대로) */
class ProgrammableLoginStates : LoginStatePort {
    val consumed: MutableSet<String> = ConcurrentHashMap.newKeySet()
    val claims = ConcurrentHashMap<String, Long>()
    val addresses = CopyOnWriteArrayList<String>()
    @Volatile var admission: LoginGate? = null
    @Volatile var consumption: LoginGate? = null
    @Volatile var claim: LoginGate? = null

    override fun admit(visitorAddress: String?): LoginGate { addresses += visitorAddress.toString(); return admission ?: LoginGate.PASSED }
    override fun consumeState(state: String): LoginGate =
        consumption ?: if (consumed.add(state)) LoginGate.PASSED else LoginGate.REFUSED
    override fun claimSource(anonymousTokenHash: String, githubId: Long): LoginGate =
        claim ?: if ((claims.putIfAbsent(anonymousTokenHash, githubId) ?: githubId) == githubId) LoginGate.PASSED else LoginGate.REFUSED
    override fun releaseSource(anonymousTokenHash: String, githubId: Long): Boolean { claims.remove(anonymousTokenHash, githubId); return true }
}

/** code 가 `code-<숫자 id>` 꼴인 가짜 GitHub — 여러 계정이 함께 로그인하는 시험에 쓴다. 부른 수를 센다 */
class CodeNamesAccount : GitHubIdentityPort {
    val calls = AtomicInteger()
    override fun identify(code: String, verifier: String): GitHubIdentity {
        calls.incrementAndGet()
        val githubId = code.removePrefix("code-").toLong()
        return GitHubIdentity.Identified(githubId, "user-$githubId")
    }
}

/** `/api/account/…` 의 시험대 — 실제 컨트롤러 · 서비스 위에 저장소 · 표시 · GitHub 을 끼운다 */
class AccountBed(
    val records: ProgressRecords,
    val progress: StudyProgressService,
    private val loginStates: LoginStatePort,
    private val github: GitHubIdentityPort,
    clock: Clock,
    logs: LogCapture,
    allowed: Set<Long>,
    nanoTime: () -> Long = System::nanoTime,
    pendingLimit: Int = 0,
) {
    companion object {
        const val LOGIN_SECRET = "LOGIN-SECRET-MARKER-0123456789abcdef"
        val json: JsonMapper = JsonMapper.builder().build()
        private val nextAddress = AtomicInteger()

        @Suppress("UNCHECKED_CAST")
        fun dataOf(response: MockHttpServletResponse): Map<String, Any?> =
            (json.readValue(response.contentAsString, Map::class.java) as Map<String, Any?>)["data"] as Map<String, Any?>

        fun resultOf(response: MockHttpServletResponse): Any? = dataOf(response)["result"]
    }

    private val mockMvc: MockMvc = MockMvcBuilders.standaloneSetup(AccountController(
        AccountLoginService(LoginSettings("client-id", FakeGitHub.REDIRECT_URI, LOGIN_SECRET, allowed, pendingLimit), github, loginStates, records, progress, clock,
            logs.requestLog, nanoTime), logs.requestLog)).build()

    /** 이 경로들의 모든 응답은 담아 두지 못한다(I15) */
    fun perform(request: MockHttpServletRequestBuilder): MockHttpServletResponse = mockMvc.perform(request).andReturn().response.also { response ->
        assertEquals("no-store", response.getHeader("Cache-Control"))
        assertEquals("Cookie", response.getHeader("Vary"))
    }

    fun browser(visitor: Cookie? = null) = Browser(this, visitor, "198.51.100.${nextAddress.incrementAndGet() % 250 + 1}")

    fun me(cookie: Cookie?): Map<String, Any?> = dataOf(perform(get("/api/account/me").apply { cookie?.let { cookie(it) } }))

    fun logout(cookie: Cookie?): MockHttpServletResponse =
        perform(post("/api/account/logout").contentType("application/json").content("{}").apply { cookie?.let { cookie(it) } })

    fun withdraw(cookie: Cookie?, body: String = """{"confirm":"withdraw"}""", contentType: String = "application/json"): MockHttpServletResponse =
        perform(post("/api/account/withdraw").contentType(contentType).content(body).apply { cookie?.let { cookie(it) } })
}

/** 브라우저 하나의 쿠키 상자 — 응답의 `Set-Cookie` 를 그대로 받아들인다 */
class Browser(private val bed: AccountBed, @Volatile var visitor: Cookie?, private val address: String) {
    @Volatile var login: Cookie? = null
    /** 마지막으로 시작한 로그인의 state(GitHub 으로 가는 주소에 실린 것) */
    @Volatile var state: String = ""

    val verifier: String get() = login!!.value.split('.')[3]

    private fun accept(response: MockHttpServletResponse): MockHttpServletResponse {
        response.getCookie(LOGIN_COOKIE)?.let { login = it.takeIf { cookie -> cookie.maxAge != 0 } }
        response.getCookie(VISITOR_COOKIE)?.let { visitor = it.takeIf { cookie -> cookie.maxAge != 0 } }
        return response
    }

    fun start(returnTo: String? = null): Browser {
        val response = accept(bed.perform(get("/api/account/login/start").apply { returnTo?.let { param("return_to", it) } }))
        assertEquals(200, response.status, "준비: 로그인을 시작하지 못했다")
        val url = UriComponentsBuilder.fromUriString(AccountBed.dataOf(response)["authorize_url"] as String).build()
        state = url.queryParams.getFirst("state")!!
        return this
    }

    /** 콜백 — [parameters] 를 그대로 싣는다. [cookies] 를 주면 쿠키 상자 대신 그것만 보낸다 */
    fun callbackWith(parameters: Map<String, String?>, cookies: List<Cookie> = listOfNotNull(login, visitor)): MockHttpServletResponse =
        accept(bed.perform(get("/api/account/login/callback").header("X-Visitor-Address", address).apply {
            parameters.forEach { (name, value) -> value?.let { param(name, it) } }
            if (cookies.isNotEmpty()) cookie(*cookies.toTypedArray())
        }))

    fun callback(code: String): MockHttpServletResponse = callbackWith(mapOf("code" to code, "state" to state))

    /** 그 GitHub 계정으로 시작부터 끝까지([CodeNamesAccount]) */
    fun loginAs(githubId: Long): MockHttpServletResponse = start().callback("code-$githubId")

    /** [loginAs] 가 `ok` 여야 한다 — 새 세션 쿠키 */
    fun signIn(githubId: Long): Cookie {
        val response = loginAs(githubId)
        assertEquals("ok", AccountBed.resultOf(response), response.contentAsString)
        return visitor!!
    }
}

/** 실패한 콜백의 겉모습 — 200 · 낱말 · 방문자 쿠키는 손대지 않음 · 로그인 쿠키만 만료 · 주소를 흘리지 않음(설계 5.1 · 6절) */
fun assertRejected(word: String, response: MockHttpServletResponse, what: String = word) {
    assertEquals(200, response.status, what)
    assertEquals(mapOf("result" to word, "return_to" to null), AccountBed.dataOf(response), what)
    assertNull(response.getCookie(VISITOR_COOKIE), "$what: 실패한 로그인이 방문자 쿠키를 바꿨다")
    assertEquals(0, response.getCookie(LOGIN_COOKIE)?.maxAge, "$what: 로그인 쿠키가 남았다")
    assertEquals("no-referrer", response.getHeader("Referrer-Policy"), what)
}

/** [outputs] 어디에도 [secrets] 가 없다 */
fun assertNoSecrets(outputs: Collection<String>, secrets: Map<String, String>, what: String) = secrets.forEach { (name, secret) ->
    assertTrue(secret.length >= 8, "준비: $name 이 너무 짧아 우연히 겹친다")
    assertTrue(outputs.none { it.contains(secret) }, "$what: $name 이 로그나 응답에 있다")
}
