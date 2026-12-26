package xyz.junproject.backend.account

import jakarta.servlet.http.Cookie
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.annotation.DirtiesContext
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.web.context.WebApplicationContext
import xyz.junproject.backend.chat.usecase.ChatHistoryPort
import xyz.junproject.backend.content.usecase.NoteSourcePort
import xyz.junproject.backend.content.usecase.TreeService
import xyz.junproject.backend.learning.report.ReportClient
import xyz.junproject.backend.learning.report.ReportFixture
import xyz.junproject.backend.learning.report.ReportFixture.PLAIN
import xyz.junproject.backend.learning.report.ReportWorld
import xyz.junproject.backend.progress.domain.VisitorToken
import xyz.junproject.backend.progress.usecase.AccountLogin
import xyz.junproject.backend.progress.usecase.AccountSessions
import xyz.junproject.backend.progress.usecase.StudyProgressService
import xyz.junproject.backend.progress.usecase.VisitorLookup
import xyz.junproject.backend.quiz.FakeChatHistory
import xyz.junproject.backend.shared.infra.RequestLog
import xyz.junproject.backend.study.RetrieveFixture
import java.time.Clock
import java.time.Duration
import java.util.UUID

/**
 * 로그인이 생겨도 익명 방문자의 API 는 달라지지 않는다(I2 · I12) — 실제 앱의 문맥에서 같은 요청들을 기능이 꺼진 판과 켜진 판에 똑같이 보내
 * 상태 · 머리글 · 본문을 글자로 견준다. 켜고 끄는 것은 방문자를 찾는 서비스가 보는 허용 목록 하나다.
 */
@SpringBootTest(
    properties = [
        "study.db.url=jdbc:postgresql://127.0.0.1:1/study",
        "study.db.user=study",
        "study.db.password=unused",
        "management.health.redis.enabled=false",
    ],
)
@Import(AccountApiUnchangedTest.Fakes::class)
@DirtiesContext
class AccountApiUnchangedTest {

    companion object {
        const val GITHUB_ID = 4242L
        val world = ReportWorld()
        val chatHistory = FakeChatHistory()
        /** 지금의 허용 목록 — 비면 기능이 꺼진 것이다 */
        val allowed: MutableSet<Long> = mutableSetOf()
        val progress by lazy { StudyProgressService(world.records, world.clock, world.logs.requestLog, accountSessions = AccountSessions(allowed)) }

        @JvmStatic @AfterAll
        fun closeLogs() = world.logs.close()
    }

    @TestConfiguration(proxyBeanMethods = false)
    class Fakes {
        @Bean @Primary fun accountUnchangedNotes(): NoteSourcePort = world.notes
        @Bean @Primary fun accountUnchangedRequestLog(): RequestLog = world.logs.requestLog
        @Bean @Primary fun accountUnchangedClock(): Clock = world.clock
        @Bean @Primary fun accountUnchangedChatHistory(): ChatHistoryPort = chatHistory
        @Bean @Primary fun accountUnchangedProgress(): StudyProgressService = progress
    }

    @Autowired private lateinit var context: WebApplicationContext
    @Autowired private lateinit var treeService: TreeService
    private lateinit var client: ReportClient
    private val sha = "c".repeat(40)

    @BeforeEach
    fun prepare() {
        client = ReportClient(MockMvcBuilders.webAppContextSetup(context).build(), world)
        startAgain(enabled = false)
    }

    private fun startAgain(enabled: Boolean) {
        // 계정의 기록 주인은 익명의 지우기(deleteVisitor — world.reset 이 부른다)로 지워지지 않는다 — 계정의 길로 먼저 지운다
        world.fake.failing.clear()
        world.fake.visitorsByHash.keys.filter { it.startsWith("account:") }.forEach { world.fake.deleteAccountRecords(it.removePrefix("account:").toLong()) }
        world.reset()
        world.fake.sessions.clear()
        world.install(treeService, ReportFixture.baseFiles(), sha)
        allowed.clear()
        if (enabled) allowed += GITHUB_ID
    }

    private fun visitorWith(token: String): Cookie {
        world.fake.createVisitor(VisitorToken.hash(token), world.today(), world.clock.instant())
        return Cookie(VISITOR_COOKIE, token)
    }

    /** 응답 하나를 글자로 — 요청마다 새로 뽑는 값(UUID · 새 방문자의 토큰)과 벽시계에서 오는 쿠키의 Expires(뜻은 Max-Age 와 같다)만 가린다 */
    private fun textOf(response: MockHttpServletResponse): String {
        val headers = response.headerNames.sorted().flatMap { name -> response.getHeaders(name).map { "$name: $it" } }
        val whole = (listOf("${response.status}") + headers + client.text(response)).joinToString("\n")
        return ReportFixture.maskIds(whole).replace(Regex("study_visitor=[A-Za-z0-9_-]{43};"), "study_visitor=<새 익명 토큰>;")
            .replace(Regex("Expires=[^;]+"), "Expires=<벽시계>")
    }

    /** 익명 방문자의 하루 — 읽기와 쓰기, 쿠키의 네 가지 꼴, 저장소의 장애 */
    private fun anonymousDay(): Map<String, String> {
        val answers = linkedMapOf<String, String>()
        fun note(what: String, response: MockHttpServletResponse) { answers[what] = textOf(response) }
        fun reads(who: String, cookie: Cookie?) {
            note("$who 질문", client.get("/api/quiz/questions", cookie, "topic" to PLAIN))
            note("$who 다시 보기", client.get("/api/quiz/answers", cookie, "topic" to PLAIN, "number" to "1"))
            note("$who 복습 목록", client.get("/api/quiz/review", cookie))
            note("$who 지워질 수", client.myRecords(cookie))
            note("$who 경로들", client.paths(cookie))
            note("$who 경로", client.path(cookie))
            note("$who 히스토리", client.history(cookie))
            note("$who 보고", client.reports(cookie))
            note("$who 오늘의 복습", client.reviewToday(cookie))
            note("$who 단계 학습", client.studyTopic(cookie, RetrieveFixture.TOPIC))
        }
        val known = visitorWith("K".repeat(43))
        val unknown = Cookie(VISITOR_COOKIE, "U".repeat(43))
        val malformed = Cookie(VISITOR_COOKIE, "broken")

        reads("쿠키 없음", null); reads("모르는 토큰", unknown); reads("꼴이 틀린 토큰", malformed); reads("빈 방문자", known)

        listOf("쿠키 없음" to null, "모르는 토큰" to unknown, "꼴이 틀린 토큰" to malformed).forEach { (who, cookie) ->
            note("$who 첫 답", client.quizAnswer(PLAIN, 1, cookie ?: Cookie("unrelated", "x")))
            note("$who 첫 읽음", client.markReading(ReportFixture.READING, cookie ?: Cookie("unrelated", "x")))
            note("$who 남의 채점", client.quizGrade(UUID.fromString("00000000-0000-4000-8000-000000000001"), "CORRECT", cookie ?: Cookie("unrelated", "x")))
        }

        val attemptId = UUID.fromString("00000000-0000-4000-8000-000000000002")
        note("답", client.quizAnswer(PLAIN, 1, known, attemptId))
        note("같은 답 다시", client.quizAnswer(PLAIN, 1, known, attemptId))
        note("채점", client.quizGrade(attemptId, "PARTIAL", known))
        note("읽음", client.markReading(ReportFixture.READING, known))
        note("예측", client.predict(RetrieveFixture.TOPIC, RetrieveFixture.ALPHA.order, known))
        note("대조", client.contrast(RetrieveFixture.TOPIC, RetrieveFixture.ALPHA.order, known))
        note("힌트", client.hint(RetrieveFixture.TOPIC, "Q1", RetrieveFixture.draft(1), known))
        val studyAttempt = UUID.fromString("00000000-0000-4000-8000-000000000003")
        note("학습 답", client.answer(RetrieveFixture.TOPIC, "Q1", known, studyAttempt))
        note("학습 확정", client.confirm(studyAttempt, listOf(true, false, true), known))
        world.clock.advance(Duration.ofDays(2))
        reads("공부한 방문자", known)

        world.fake.failing += listOf("findVisitor", "createVisitor", "recordFirstAttempt")
        reads("장애 때", known)
        note("장애 때의 답", client.quizAnswer(PLAIN, 2, known))
        world.fake.failing.clear()

        note("지우기", client.perform(MockMvcRequestBuilders.delete("/api/quiz/my-records").cookie(known)))
        reads("지운 뒤", known)
        return answers
    }

    @Test
    fun `익명 방문자의 모든 응답은 로그인 기능이 꺼졌든 켜졌든 글자까지 같다`() {
        val whenOff = anonymousDay()
        assertFalse("findSessionVisitor" in world.fake.calls)
        startAgain(enabled = true)
        val whenOn = anonymousDay()

        assertEquals(whenOff.keys, whenOn.keys)
        whenOff.forEach { (what, answer) -> assertEquals(answer, whenOn[what], what) }
        assertFalse("findSessionVisitor" in world.fake.calls, "익명 토큰으로 세션 표를 보았다")
        // 견준 것이 비어 있지 않은지 — 쓰기가 실제로 저장되고 읽혔다
        listOf("답", "채점", "읽음", "예측", "대조", "힌트", "학습 답", "학습 확정", "지우기", "쿠키 없음 첫 답").forEach {
            assertTrue(whenOff.getValue(it).startsWith("200"), "준비: $it — ${whenOff[it]}")
        }
        assertTrue(whenOff.getValue("쿠키 없음 첫 답").contains("study_visitor=<새 익명 토큰>;"))
        assertNotEquals(whenOff["빈 방문자 히스토리"], whenOff["공부한 방문자 히스토리"])
        assertTrue(whenOff.getValue("장애 때의 답").contains("\"saved\":false"), whenOff["장애 때의 답"])
    }

    // ── 켜진 판의 경계 ─────────────────────────────────────

    /** 계정의 기록이 있는 세션 하나 — 저장소에 바로 만든다 */
    private fun signedIn(): Cookie {
        val token = VisitorToken.issueSession()
        val now = world.clock.instant()
        world.fake.mergeIntoAccount(AccountLogin(GITHUB_ID, "octo-cat", null, null, VisitorToken.hash(token), now.plus(Duration.ofDays(31)), now, world.today()), AccountSessions(setOf(GITHUB_ID)))
        return Cookie(VISITOR_COOKIE, token)
    }

    private fun countOf(cookie: Cookie?) = client.data(client.myRecords(cookie))["quiz_attempts"]

    @Test
    fun `요청이 말하는 계정 번호는 믿지 않는다 - 계정의 기록은 세션 토큰으로만 열린다`() {
        startAgain(enabled = true)
        val session = signedIn()
        client.ok(client.quizAnswer(PLAIN, 1, session), "로그인한 답")
        assertEquals(1, countOf(session), "준비: 세션으로는 보인다")

        val accountRow = world.fake.visitorsByHash.keys.single { it.startsWith("account:") }
        listOf(null, "account:$GITHUB_ID", accountRow, "A".repeat(43), "s1_" + "A".repeat(43), session.value.removePrefix("s1_"), session.value.dropLast(1),
            VisitorToken.hash(session.value)).forEach { token ->
            val request = MockMvcRequestBuilders.get("/api/quiz/my-records").param("account", "$GITHUB_ID").param("visitor_id", "1")
                .header("X-Account-Id", "$GITHUB_ID").header("X-GitHub-Id", "$GITHUB_ID").header("Authorization", "Bearer ${session.value}")
            token?.let { request.cookie(Cookie(VISITOR_COOKIE, it)) }
            assertEquals(0, client.data(client.perform(request))["quiz_attempts"], "토큰 $token 으로 계정의 기록이 보인다")
        }
    }

    @Test
    fun `기능이 꺼지면 세션은 듣지 않고 지우기는 계정의 기록을 남긴 채 쿠키만 거둔다`() {
        startAgain(enabled = true)
        val session = signedIn()
        client.ok(client.quizAnswer(PLAIN, 1, session), "로그인한 답")
        allowed.clear()
        world.fake.calls.clear()

        assertEquals(VisitorLookup.Unknown, progress.identify("req-1", session.value))
        assertEquals(0, countOf(session))
        val deleted = client.perform(MockMvcRequestBuilders.delete("/api/quiz/my-records").cookie(session))
        assertEquals(0, client.data(deleted)["deleted_attempts"])
        assertEquals(0, deleted.getCookie(VISITOR_COOKIE)?.maxAge)
        assertFalse("findSessionVisitor" in world.fake.calls, "꺼졌는데 세션 표를 보았다")

        allowed += GITHUB_ID
        assertEquals(1, countOf(session), "꺼진 동안 계정의 기록이 지워졌다")
    }
}
