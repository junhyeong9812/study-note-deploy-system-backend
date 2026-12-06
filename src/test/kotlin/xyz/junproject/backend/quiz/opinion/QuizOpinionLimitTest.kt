package xyz.junproject.backend.quiz.opinion

import jakarta.servlet.http.Cookie
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.test.annotation.DirtiesContext
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.web.context.WebApplicationContext
import xyz.junproject.backend.chat.usecase.ChatEvent
import xyz.junproject.backend.chat.usecase.ChatStreamPort
import xyz.junproject.backend.chat.usecase.EscalatePort
import xyz.junproject.backend.chat.usecase.LlmUnreachable
import xyz.junproject.backend.chat.usecase.VisitorQuotaPort
import xyz.junproject.backend.content.usecase.NoteSourcePort
import xyz.junproject.backend.content.usecase.TreeService
import xyz.junproject.backend.owner.usecase.OwnerJudge
import xyz.junproject.backend.progress.usecase.ProgressRecords
import xyz.junproject.backend.progress.usecase.StudyProgressService
import xyz.junproject.backend.progress.usecase.Visitor
import xyz.junproject.backend.quiz.QuizContent
import xyz.junproject.backend.quiz.QuizContent.HEAD
import xyz.junproject.backend.quiz.QuizContent.TOPIC
import xyz.junproject.backend.quiz.opinion.SseReading.opinionRequest
import xyz.junproject.backend.shared.infra.RequestLog
import java.net.ConnectException
import java.time.Clock
import java.time.Instant
import java.time.LocalDateTime
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * 채점 의견의 하루 한도(⑩ S4 조각 3 · T5a-1 의 5 와 "설계 선검증의 반영" 5 · 11): 방문자 하나의 한국 날짜 하루 모델 호출 100 ·
 * 넘으면 429 `daily_limit` 이고 모델을 부르지 않는다 · 저장된 의견을 다시 내는 것은 세지 않는다 · 모델이 시작하지 못한 실패(start 사건 전)는
 * 하나 돌려주고 시작한 뒤의 실패는 센다 · 503 `busy` 는 세지 않는다. 세는 곳(Redis)의 키는 보지 않는다 — 몇 번째에 거절하는지로만 본다.
 * 틀은 [QuizOpinionApiTest] 와 같다(가짜는 이 클래스의 것).
 */
@SpringBootTest(properties = [TopicAgentFakes.DATABASE_URL, TopicAgentFakes.DATABASE_USER, TopicAgentFakes.DATABASE_PASSWORD, TopicAgentFakes.REDIS_HEALTH_OFF])
@Import(QuizOpinionLimitTest.Fakes::class)
@DirtiesContext
class QuizOpinionLimitTest {

    companion object {
        /** 한국 시각 2026-12-06 12:00 */
        val NOW: Instant = Instant.parse("2026-12-06T03:00:00Z")
        val fakes = TopicAgentFakes(NOW).also { QuizContent.install(it.notes) }
        const val DAILY_LIMIT = 100

        fun kst(text: String): Instant = LocalDateTime.parse(text).atZone(TopicAgentFakes.SEOUL).toInstant()
    }

    @TestConfiguration(proxyBeanMethods = false)
    class Fakes {
        @Bean @Primary fun limitTestNotes(): NoteSourcePort = fakes.gateableNotes
        @Bean @Primary fun limitTestTree(): TreeService = fakes.tree
        @Bean @Primary fun limitTestRequestLog(): RequestLog = fakes.requestLog
        @Bean @Primary fun limitTestRecords(): ProgressRecords = fakes.records
        @Bean @Primary fun limitTestProgress(): StudyProgressService = StudyProgressService(fakes.records, fakes.clock, fakes.requestLog)
        @Bean @Primary fun limitTestClock(): Clock = fakes.clock
        @Bean @Primary fun limitTestRedis(): StringRedisTemplate = fakes.redis.redis
        @Bean @Primary fun limitTestChatStream(): ChatStreamPort = fakes.chatStream
        @Bean @Primary fun limitTestEscalate(): EscalatePort = fakes.escalate
        @Bean @Primary fun limitTestVisitorQuota(): VisitorQuotaPort = fakes.visitorQuota
        @Bean @Primary fun limitTestOwnerJudge(): OwnerJudge = fakes.ownerJudge
    }

    @Autowired private lateinit var context: WebApplicationContext
    private lateinit var mockMvc: MockMvc

    @BeforeEach
    fun prepare() {
        fakes.reset()
        fakes.tree.rebuild("opinion-limit-test", HEAD)
        mockMvc = MockMvcBuilders.webAppContextSetup(context).build()
    }

    @AfterEach
    fun close() = fakes.chatStream.release()

    private fun attempt(visitor: Visitor): UUID =
        fakes.putAttempt(visitor, TOPIC, 1, "LIMIT-ANSWER-MARK 내 답", HEAD, QuizContent.hashOf(TOPIC, 1))

    private fun opinion(attemptId: UUID, cookie: Cookie): StreamedResponse = SseReading.send(mockMvc, opinionRequest(attemptId, cookie))

    /** 새 시도마다 의견 하나 — 모두 done 이어야 한다 */
    private fun createOpinions(count: Int, cookie: Cookie, visitor: Visitor): List<UUID> = (1..count).map { index ->
        val attemptId = attempt(visitor)
        val response = opinion(attemptId, cookie)
        assertTrue(response.has("done"), "${index}번째 의견: ${response.status} ${response.body}")
        attemptId
    }

    private fun assertDailyLimit(response: StreamedResponse, what: String) {
        assertEquals(429, response.status, "$what: ${response.body}")
        assertEquals("daily_limit", response.errorCode(), "$what: ${response.body}")
        assertFalse(response.streamed, "$what: 스트림을 열었다")
    }

    @Test
    fun `방문자 하나는 하루에 의견을 100번 만들고 101번째는 429 daily_limit 이며 모델을 부르지 않는다`() {
        val (cookie, visitor) = fakes.knownVisitor()
        val made = createOpinions(DAILY_LIMIT, cookie, visitor)
        assertEquals(DAILY_LIMIT, fakes.chatStream.calls.get())

        assertDailyLimit(opinion(attempt(visitor), cookie), "101번째")
        assertEquals(DAILY_LIMIT, fakes.chatStream.calls.get(), "한도를 넘었는데 모델을 불렀다")
        assertEquals(0, fakes.escalate.calls.get())

        // 저장된 의견은 한도를 넘은 뒤에도 다시 낸다(세지 않는다)
        val again = opinion(made.first(), cookie)
        assertTrue(again.has("done"), again.body)
        assertEquals(ScriptedChatStream.DEFAULT_ANSWER, again.tokens)

        // 한도는 방문자마다
        val (otherCookie, other) = fakes.knownVisitor()
        assertTrue(opinion(attempt(other), otherCookie).has("done"), "다른 방문자가 막혔다")
    }

    @Test
    fun `저장된 의견을 다시 내는 것은 한도를 세지 않는다`() {
        val (cookie, visitor) = fakes.knownVisitor()
        val made = createOpinions(DAILY_LIMIT - 1, cookie, visitor)
        repeat(5) { assertTrue(opinion(made[it], cookie).has("done")) }
        assertEquals(DAILY_LIMIT - 1, fakes.chatStream.calls.get())

        assertTrue(opinion(attempt(visitor), cookie).has("done"), "저장된 의견을 다시 낸 것을 한도로 셌다")
        assertDailyLimit(opinion(attempt(visitor), cookie), "101번째")
    }

    @Test
    fun `하루의 경계는 한국 자정이다`() {
        val (cookie, visitor) = fakes.knownVisitor()
        fakes.clock.instant = kst("2026-12-06T23:59:00")
        createOpinions(DAILY_LIMIT, cookie, visitor)
        assertDailyLimit(opinion(attempt(visitor), cookie), "같은 날의 101번째")

        fakes.clock.instant = kst("2026-12-07T00:00:00")
        assertTrue(opinion(attempt(visitor), cookie).has("done"), "한국 날짜가 바뀌었는데 막혔다")
    }

    @Test
    fun `UTC 자정은 하루의 경계가 아니다`() {
        val (cookie, visitor) = fakes.knownVisitor()
        fakes.clock.instant = kst("2026-12-07T08:59:00")   // UTC 12-06 23:59
        createOpinions(DAILY_LIMIT, cookie, visitor)
        fakes.clock.instant = kst("2026-12-07T09:00:00")   // UTC 12-07 00:00 — 한국 날짜는 그대로
        assertDailyLimit(opinion(attempt(visitor), cookie), "UTC 의 날짜만 바뀐 101번째")
    }

    @Test
    fun `모델이 시작하지 못한 실패는 한도를 돌려준다`() {
        val (cookie, visitor) = fakes.knownVisitor()
        createOpinions(DAILY_LIMIT - 1, cookie, visitor)
        val beforeStart = listOf<(List<Map<String, String>>, (ChatEvent) -> Unit) -> Unit>(
            { _, onEvent -> listOf(ChatEvent.Queued(9), ChatEvent.Error("queue_full")).forEach(onEvent) },
            { _, onEvent -> listOf(ChatEvent.Queued(3), ChatEvent.Error("queue_timeout")).forEach(onEvent) },
            { _, _ -> throw LlmUnreachable(ConnectException("refused"), neverConnected = true) },
            { _, _ -> throw LlmUnreachable(java.net.SocketTimeoutException("header timeout"), neverConnected = false) },
        )
        beforeStart.forEachIndexed { index, failure ->
            fakes.chatStream.behave = failure
            val response = opinion(attempt(visitor), cookie)
            assertTrue(response.has("error"), "실패 $index: ${response.status} ${response.body}")
        }
        fakes.chatStream.behave = ScriptedChatStream.answering(ScriptedChatStream.DEFAULT_ANSWER)
        assertTrue(opinion(attempt(visitor), cookie).has("done"), "시작하지 못한 실패를 한도로 셌다")
        assertDailyLimit(opinion(attempt(visitor), cookie), "101번째")
    }

    @Test
    fun `모델이 시작한 뒤의 실패는 한도를 센다`() {
        val (cookie, visitor) = fakes.knownVisitor()
        createOpinions(DAILY_LIMIT - 1, cookie, visitor)
        fakes.chatStream.behave = { _, onEvent -> listOf(ChatEvent.Start, ChatEvent.Token("반쯤"), ChatEvent.Error("upstream")).forEach(onEvent) }
        assertTrue(opinion(attempt(visitor), cookie).has("error"))
        fakes.chatStream.behave = ScriptedChatStream.answering(ScriptedChatStream.DEFAULT_ANSWER)
        assertDailyLimit(opinion(attempt(visitor), cookie), "시작한 뒤 실패한 것까지 100번째")
    }

    @Test
    fun `다른 의견이 도는 중이라 503 busy 인 요청은 한도를 세지 않는다`() {
        val (cookie, visitor) = fakes.knownVisitor()
        createOpinions(DAILY_LIMIT - 2, cookie, visitor)
        fakes.chatStream.hold()
        val running = SseReading.start(mockMvc, opinionRequest(attempt(visitor), cookie))   // 99번째
        assertTrue(fakes.chatStream.entered.await(5, TimeUnit.SECONDS), "모델을 부르지 않았다")
        val waiting = attempt(visitor)
        repeat(3) {
            val busy = opinion(waiting, cookie)
            assertEquals(503, busy.status, busy.body)
            assertEquals("busy", busy.errorCode(), busy.body)
        }
        fakes.chatStream.release()
        assertTrue(SseReading.await(running).has("done"))

        assertTrue(opinion(waiting, cookie).has("done"), "busy 를 한도로 셌다")   // 100번째
        assertDailyLimit(opinion(attempt(visitor), cookie), "101번째")
    }
}
