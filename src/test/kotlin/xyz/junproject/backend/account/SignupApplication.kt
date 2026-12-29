package xyz.junproject.backend.account

import jakarta.servlet.http.Cookie
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.springframework.beans.factory.config.BeanDefinitionCustomizer
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.context.TypeExcludeFilter
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.ApplicationContextInitializer
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.context.support.GenericApplicationContext
import org.springframework.core.type.classreading.MetadataReader
import org.springframework.core.type.classreading.MetadataReaderFactory
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.scheduling.annotation.ScheduledAnnotationBeanPostProcessor
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.web.context.WebApplicationContext
import org.springframework.web.util.UriComponentsBuilder
import tools.jackson.databind.json.JsonMapper
import xyz.junproject.backend.BackendApplication
import xyz.junproject.backend.account.usecase.GitHubIdentity
import xyz.junproject.backend.account.usecase.GitHubIdentityPort
import xyz.junproject.backend.content.usecase.NoteSourcePort
import xyz.junproject.backend.gitrecord.GitRecordSchedule
import xyz.junproject.backend.quiz.FakeNoteSource
import java.util.IdentityHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.function.Supplier

/*
 * 가입 신청 · 승인 · 정지 · 탈퇴의 시험이 함께 쓰는 자료. 구현을 보지 않고 계약에서 썼다 — 새 기능은 HTTP · SQL · 환경 변수의 이름으로만 만진다.
 */

/** code 가 `code-<숫자 id>` 꼴인 가짜 GitHub — 계정의 이름을 바꿀 수 있다 */
class RenamableGitHub : GitHubIdentityPort {
    private val names = ConcurrentHashMap<Long, String>()
    fun rename(githubId: Long, name: String) { names[githubId] = name }
    fun nameOf(githubId: Long): String = names[githubId] ?: "person-$githubId"
    override fun identify(code: String, verifier: String): GitHubIdentity =
        code.removePrefix("code-").toLong().let { GitHubIdentity.Identified(it, nameOf(it)) }
}

/** 실제 앱 하나 — 환경 변수의 이름으로 설정하고, 바깥으로 나가는 GitHub 과 글 저장소만 가짜로 바꾼다 */
class SignupApplication(
    settings: Map<String, String>,
    databaseUrl: String = "jdbc:postgresql://127.0.0.1:1/study", databaseUser: String = "study", databasePassword: String = "unused",
    redisUrl: String = "redis://127.0.0.1:1",
    github: GitHubIdentityPort = RenamableGitHub(),
) : AutoCloseable {
    companion object {
        /** 설정의 허용 목록에 든 두 사람 */
        const val OWNER = 4242L
        const val CO_OWNER = 5353L
        /** 꼭 32바이트 */
        const val ADMIN_SECRET = "ADMIN-SECRET-MARKER-0123456789ab"
        const val ADMIN_SECRET_HEADER = "X-Account-Admin-Secret"

        /** 켜진 로그인 */
        val LOGIN = mapOf(
            "GITHUB_OAUTH_CLIENT_ID" to "client-id", "GITHUB_OAUTH_CLIENT_SECRET" to FakeGitHub.CLIENT_SECRET,
            "GITHUB_OAUTH_REDIRECT_URI" to FakeGitHub.REDIRECT_URI, "ACCOUNT_LOGIN_SECRET" to AccountBed.LOGIN_SECRET,
            "ACCOUNT_ALLOWED_GITHUB_IDS" to "$OWNER,$CO_OWNER", "CLAUDE_RUNNER_SECRET" to "RUNNER-SECRET-MARKER",
        )
        val LOGIN_OFF = LOGIN + ("GITHUB_OAUTH_CLIENT_SECRET" to "")

        private val json: JsonMapper = JsonMapper.builder().build()

        @Suppress("UNCHECKED_CAST")
        fun bodyOf(response: MockHttpServletResponse): Map<String, Any?> =
            json.readValue(response.getContentAsString(Charsets.UTF_8), Map::class.java) as Map<String, Any?>

        /** 그 상태로 온 성공 봉투의 data */
        @Suppress("UNCHECKED_CAST")
        fun dataOf(response: MockHttpServletResponse, what: String = ""): Map<String, Any?> {
            assertEquals(200, response.status, "$what ${response.contentAsString}")
            assertEquals(true, bodyOf(response)["success"], "$what ${response.contentAsString}")
            return bodyOf(response)["data"] as Map<String, Any?>
        }

        /** 거절 봉투 — 상태와 낱말 */
        fun assertError(status: Int, code: String, response: MockHttpServletResponse, what: String = "") {
            assertEquals(status, response.status, "$what ${response.contentAsString}")
            assertEquals(false, bodyOf(response)["success"], what)
            assertEquals(code, (bodyOf(response)["error"] as Map<*, *>)["code"], what)
        }

        fun assertNotStored(response: MockHttpServletResponse, what: String) {
            assertEquals("no-store", response.getHeader("Cache-Control"), what)
            assertEquals("Cookie", response.getHeader("Vary"), what)
        }
    }

    /** 시험 클래스의 `@TestConfiguration` 이 이 앱의 훑기에 걸리지 않게 */
    private class WithoutTestConfigurations : TypeExcludeFilter() {
        override fun match(metadataReader: MetadataReader, metadataReaderFactory: MetadataReaderFactory): Boolean =
            metadataReader.annotationMetadata.isAnnotated(TestConfiguration::class.java.name)
        override fun equals(other: Any?): Boolean = other is WithoutTestConfigurations
        override fun hashCode(): Int = 1
    }

    val notes = FakeNoteSource()

    val context: ConfigurableApplicationContext = SpringApplicationBuilder(BackendApplication::class.java)
        .initializers(ApplicationContextInitializer<ConfigurableApplicationContext> { starting ->
            starting.beanFactory.registerSingleton("withoutTestConfigurations", WithoutTestConfigurations())
            (starting as GenericApplicationContext).registerBean("signupNotes", NoteSourcePort::class.java, Supplier<NoteSourcePort> { notes },
                BeanDefinitionCustomizer { it.isPrimary = true })
        })
        .run(*(mapOf("server.port" to "0", "management.health.redis.enabled" to "false", "spring.data.redis.url" to redisUrl,
            "study.db.url" to databaseUrl, "study.db.user" to databaseUser, "study.db.password" to databasePassword) + settings)
            .map { (name, value) -> "--$name=$value" }.toTypedArray())

    val mockMvc: MockMvc = MockMvcBuilders.webAppContextSetup(context as WebApplicationContext).build()

    init {
        assertTrue(replaceGitHub(github) > 0, "준비: GitHub 을 부르는 자리를 찾지 못했다 — 진짜 GitHub 에 요청하지 않게 멈춘다")
        // 앱이 1분 넘게 떠 있어도 하루 한 번 저장의 살핌이 시험이 만든 연결을 집지 않게 — 예약은 남아 시험이 보거나 손으로 부를 수 있다
        context.getBean(ScheduledAnnotationBeanPostProcessor::class.java).scheduledTasks.single { GitRecordSchedule::class.java.name in it.toString() }.cancel(false)
    }

    /**
     * 계정 패키지의 객체가 쥔 [GitHubIdentityPort] 를 모두 [github] 으로 바꾼다. 앱은 GitHub 의 주소를 설정으로 받지 않는다 —
     * 생성자의 꼴에 기대지 않게 칸의 형으로 찾는다
     */
    private fun replaceGitHub(github: GitHubIdentityPort): Int {
        val seen = IdentityHashMap<Any, Unit>()
        var replaced = 0
        fun visit(target: Any) {
            if (seen.put(target, Unit) != null) return
            generateSequence<Class<*>>(target.javaClass) { it.superclass }.filter { it.name.startsWith(PACKAGE) }.flatMap { it.declaredFields.toList() }
                .filter { !java.lang.reflect.Modifier.isStatic(it.modifiers) }.forEach { field ->
                    field.isAccessible = true
                    val value = field.get(target) ?: return@forEach
                    if (GitHubIdentityPort::class.java.isAssignableFrom(field.type)) { field.set(target, github); replaced++ }
                    else if (value.javaClass.name.startsWith(PACKAGE)) visit(value)
                }
        }
        context.beanDefinitionNames.filter { context.beanFactory.getType(it)?.name?.startsWith(PACKAGE) == true }.forEach { visit(context.getBean(it)) }
        return replaced
    }

    fun perform(request: MockHttpServletRequestBuilder): MockHttpServletResponse = mockMvc.perform(request).andReturn().response

    // ── 브라우저 쪽 ───────────────────────────────────────

    fun browser(visitor: Cookie? = null) = SignupBrowser(this, visitor)

    private fun MockHttpServletRequestBuilder.withCookie(cookie: Cookie?) = apply { cookie?.let { cookie(it) } }

    fun meResponse(cookie: Cookie?): MockHttpServletResponse = perform(get("/api/account/me").withCookie(cookie))
    fun me(cookie: Cookie?): Map<String, Any?> = dataOf(meResponse(cookie), "me")
    fun signedIn(cookie: Cookie?): Any? = me(cookie)["logged_in"]
    /** 그 쿠키로 보이는 답의 수 */
    fun attemptsSeenBy(cookie: Cookie?): Any? = dataOf(perform(get("/api/quiz/my-records").withCookie(cookie)), "내 기록")["quiz_attempts"]

    fun withdraw(cookie: Cookie?, body: String? = """{"confirm":"withdraw"}""", contentType: String? = "application/json"): MockHttpServletResponse =
        perform(post("/api/account/withdraw").withCookie(cookie).apply { contentType?.let { header("Content-Type", it) }; body?.let { content(it) } })

    // ── 어드민 쪽 ─────────────────────────────────────────

    private fun MockHttpServletRequestBuilder.withSecret(secret: String?) = apply { secret?.let { header(ADMIN_SECRET_HEADER, it) } }

    fun listAccounts(secret: String? = ADMIN_SECRET): MockHttpServletResponse = perform(get("/internal/accounts").withSecret(secret))
    fun changeStatusWith(id: Any, body: String?, secret: String? = ADMIN_SECRET, contentType: String = "application/json"): MockHttpServletResponse =
        perform(post("/internal/accounts/$id/status").contentType(contentType).withSecret(secret).apply { body?.let { content(it) } })
    fun changeStatus(id: Any, from: String, to: String, secret: String? = ADMIN_SECRET): MockHttpServletResponse =
        changeStatusWith(id, """{"from":"$from","to":"$to"}""", secret)
    fun deleteAccount(id: Any, from: String?, secret: String? = ADMIN_SECRET): MockHttpServletResponse =
        perform(delete("/internal/accounts/$id").withSecret(secret).apply { from?.let { param("from", it) } })

    override fun close() = context.close()
}

private const val PACKAGE = "xyz.junproject.backend.account"
private val nextAddress = AtomicInteger()

/** 브라우저 하나의 쿠키 상자 — 응답의 `Set-Cookie` 를 그대로 받아들인다. 주소가 저마다 달라 분당 한도가 섞이지 않는다 */
class SignupBrowser(private val application: SignupApplication, @Volatile var visitor: Cookie?) {
    private val address = nextAddress.incrementAndGet().let { "198.18.${it / 250}.${it % 250 + 1}" }
    @Volatile private var login: Cookie? = null
    @Volatile private var state = ""

    private fun accept(response: MockHttpServletResponse): MockHttpServletResponse {
        response.getCookie(LOGIN_COOKIE)?.let { login = it.takeIf { cookie -> cookie.maxAge != 0 } }
        response.getCookie(VISITOR_COOKIE)?.let { visitor = it.takeIf { cookie -> cookie.maxAge != 0 } }
        return response
    }

    fun start(): SignupBrowser {
        val response = accept(application.perform(get("/api/account/login/start")))
        val url = UriComponentsBuilder.fromUriString(SignupApplication.dataOf(response, "준비: 로그인의 시작")["authorize_url"] as String).build()
        state = url.queryParams.getFirst("state")!!
        return this
    }

    /** GitHub 에서 돌아온다 — [through] 로 다른 자리의 앱에 닿을 수 있다 */
    fun callback(code: String, through: SignupApplication = application): MockHttpServletResponse =
        accept(through.perform(get("/api/account/login/callback").header("X-Visitor-Address", address).param("code", code).param("state", state)
            .cookie(*listOfNotNull(login, visitor).toTypedArray())))

    fun loginAs(githubId: Long): MockHttpServletResponse = start().callback("code-$githubId")

    /** 로그인에 성공해야 한다 — 새 세션 쿠키 */
    fun signIn(githubId: Long): Cookie {
        val response = loginAs(githubId)
        assertEquals("ok", AccountBed.resultOf(response), "$githubId ${response.contentAsString}")
        return visitor!!
    }
}
