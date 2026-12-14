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
import tools.jackson.databind.ObjectMapper
import xyz.junproject.backend.chat.usecase.ChatService
import xyz.junproject.backend.chat.usecase.ChatStreamPort
import xyz.junproject.backend.chat.usecase.EscalatePort
import xyz.junproject.backend.chat.usecase.EscalateResult
import xyz.junproject.backend.chat.usecase.LearnerProgressPort
import xyz.junproject.backend.chat.usecase.LlmServerState
import xyz.junproject.backend.chat.usecase.LlmServerStateKeeper
import xyz.junproject.backend.chat.usecase.LlmUnreachable
import xyz.junproject.backend.chat.usecase.SteeredLlmServer
import xyz.junproject.backend.chat.usecase.StudyChatPort
import xyz.junproject.backend.chat.usecase.VisitorQuotaPort
import xyz.junproject.backend.chat.usecase.VisitorQuotaResult
import xyz.junproject.backend.content.usecase.NoteSourcePort
import xyz.junproject.backend.content.usecase.TreeService
import xyz.junproject.backend.owner.usecase.OwnerJudge
import xyz.junproject.backend.progress.LogCapture
import xyz.junproject.backend.progress.usecase.ProgressRecords
import xyz.junproject.backend.progress.usecase.StudyProgressService
import xyz.junproject.backend.quiz.QuizContent
import xyz.junproject.backend.quiz.QuizContent.HEAD
import xyz.junproject.backend.quiz.QuizContent.TOPIC
import xyz.junproject.backend.quiz.domain.QuizSplitResult
import xyz.junproject.backend.quiz.domain.QuizSplitter
import xyz.junproject.backend.quiz.opinion.SseReading.opinionRequest
import xyz.junproject.backend.quiz.opinion.TopicAgentFakes.Companion.ADDRESS
import xyz.junproject.backend.quiz.opinion.TopicAgentFakes.Companion.ADDRESS_HEADER
import xyz.junproject.backend.shared.infra.RequestLog
import java.net.ConnectException
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset

/** 실제 시각에서 [shift] 만큼 옮긴 시계 — 넘김의 남은 시간을 줄인다(요청을 받은 때는 컨트롤러가 실제 시각으로 잰다) */
class ShiftedClock(@Volatile var shift: Duration = Duration.ZERO) : Clock() {
    override fun getZone(): ZoneId = ZoneOffset.UTC
    override fun withZone(zone: ZoneId?): Clock = this
    override fun instant(): Instant = Instant.now().plus(shift)
}

/** 실행 자리가 있고 없음을 바꿀 수 있는 가짜 — 부름은 [inner] 에 맡긴다(부른 수는 그쪽이 센다) */
class SwitchableRunner(private val inner: EscalatePort) : EscalatePort {
    @Volatile var runnerAvailable = true
    override val available: Boolean get() = runnerAvailable
    override val autoEscalation: Boolean get() = runnerAvailable
    override fun ask(requestId: String, prompt: String, deadline: Instant): EscalateResult = inner.ask(requestId, prompt, deadline)
}

/**
 * 꺼짐일 때의 채점 의견 `POST /api/quiz/opinions`(명세 2절 task 04) — [QuizOpinionApiTest] 와 같은 가짜들에 더해, 상태를 옮기는 간직하는 쪽
 * ([SteeredLlmServer] — 앱의 주기적인 확인도 같은 가짜 헬스를 부른다) · 실행 자리를 끄고 켜는 가짜 · 남은 시간을 줄이는 채팅 서비스의 시계를 @Primary 로.
 * - 꺼짐이면 의견은 로컬을 부르지 않고(부른 수 0) 곧바로 넘김의 판정으로 간다 — 넘길 수 있으면 Claude 의 의견(출처 claude),
 *   넘길 수 없으면 "켜짐 + 로컬이 연결 단계에서 실패"와 사건 · 코드 · 그 요청의 로그가 같다.
 * - 넘김의 조건과 방문자의 계수는 꺼짐에서도 그대로다.
 */
@SpringBootTest(properties = [TopicAgentFakes.DATABASE_URL, TopicAgentFakes.DATABASE_USER, TopicAgentFakes.DATABASE_PASSWORD, TopicAgentFakes.REDIS_HEALTH_OFF])
@Import(QuizOpinionLlmServerDownTest.Fakes::class)
@DirtiesContext
class QuizOpinionLlmServerDownTest {

    companion object {
        val NOW: Instant = Instant.parse("2026-12-14T03:00:00Z")
        val fakes = TopicAgentFakes(NOW)
        val llmServer = SteeredLlmServer(fakes.requestLog)
        val runner = SwitchableRunner(fakes.escalate)
        val chatClock = ShiftedClock()

        init {
            QuizContent.install(fakes.notes)
        }

        fun hashOf(topic: String, number: Int): String {
            val files = fakes.notes.filesAt(HEAD)
            return (QuizSplitter.split(files.getValue("$topic/1-question.md"), files.getValue("$topic/3-answer.md")) as QuizSplitResult.Split)
                .questions.single { it.number == number }.hash
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    class Fakes {
        @Bean @Primary fun downTestNotes(): NoteSourcePort = fakes.gateableNotes
        @Bean @Primary fun downTestTree(): TreeService = fakes.tree
        @Bean @Primary fun downTestRequestLog(): RequestLog = fakes.requestLog
        @Bean @Primary fun downTestRecords(): ProgressRecords = fakes.records
        @Bean @Primary fun downTestProgress(): StudyProgressService = StudyProgressService(fakes.records, fakes.clock, fakes.requestLog)
        @Bean @Primary fun downTestClock(): Clock = fakes.clock
        @Bean @Primary fun downTestRedis(): StringRedisTemplate = fakes.redis.redis
        @Bean @Primary fun downTestChatStream(): ChatStreamPort = fakes.chatStream
        @Bean @Primary fun downTestEscalate(): EscalatePort = runner
        @Bean @Primary fun downTestVisitorQuota(): VisitorQuotaPort = fakes.visitorQuota
        @Bean @Primary fun downTestOwnerJudge(): OwnerJudge = fakes.ownerJudge
        @Bean @Primary fun downTestLlmServer(): LlmServerStateKeeper = llmServer.keeper
        @Bean @Primary fun downTestChatService(objectMapper: ObjectMapper, learnerProgress: LearnerProgressPort, studyChat: StudyChatPort): ChatService =
            ChatService(fakes.gateableNotes, fakes.chatStream, runner, fakes.redis.redis, fakes.requestLog, objectMapper, chatClock,
                fakes.visitorQuota, learnerProgress, studyChat, llmServer.keeper)
    }

    @Autowired private lateinit var context: WebApplicationContext
    private lateinit var mockMvc: MockMvc
    private lateinit var logs: LogCapture

    @BeforeEach
    fun prepare() {
        fakes.reset()
        fakes.tree.rebuild("opinion-down-test", HEAD)
        runner.runnerAvailable = true
        chatClock.shift = Duration.ZERO
        llmServer.up()
        logs = LogCapture()
        mockMvc = MockMvcBuilders.webAppContextSetup(context).build()
    }

    @AfterEach
    fun close() {
        fakes.chatStream.release()
        logs.close()
    }

    private val claudeOpinion = "CLAUDE-OPINION-MARK 빠진 점이 하나 있다.\n[권하는 채점: 부분]"

    private fun neverConnected() {
        fakes.chatStream.behave = { _, _ -> throw LlmUnreachable(ConnectException("refused"), neverConnected = true) }
    }

    private enum class Caller(val word: String) { OWNER("주인"), VISITOR_WITH_ADDRESS("주소를 아는 방문자"), VISITOR_WITHOUT_ADDRESS("주소 없는 방문자") }

    /** 새 방문자의 새 시도에 의견을 청한다(하루 한도 · 점유가 섞이지 않게) — 응답과 그 요청의 로그(추적 ID · 시도 ID · 걸린 시간을 뺀 글) */
    private fun opinion(caller: Caller, requestId: String): Pair<StreamedResponse, List<String>> {
        val (cookie, visitor) = fakes.knownVisitor()
        val attemptId = fakes.putAttempt(visitor, TOPIC, 1, "MY-ANSWER-MARK 프로세스는 실행 중인 프로그램이다", HEAD, hashOf(TOPIC, 1))
        val cookies = if (caller == Caller.OWNER) arrayOf(cookie, TopicAgentFakes.ownerCookie) else arrayOf<Cookie>(cookie)
        val builder = opinionRequest(attemptId, *cookies).header("X-Request-Id", requestId)
        if (caller == Caller.VISITOR_WITH_ADDRESS) builder.header(ADDRESS_HEADER, ADDRESS)
        val response = sendUntilLastEventClosed(builder)
        val lines = logs.lines.filter { it.contains("$requestId:") }.map {
            it.replace("$requestId:", "<request>:").replace(attemptId.toString(), "<attempt>").replace(Regex("duration_ms=\\d+"), "duration_ms=<n>")
        }
        return response to lines
    }

    /**
     * 스트림이면 끝 사건(done · error)의 블록이 빈 줄로 닫힐 때까지 기다린 뒤 읽는다 — `event:` 줄만 써지고 `data:` 줄이 아직인 순간을
     * 끝으로 읽지 않게(그 순간에 읽으면 사건의 JSON 이 비어 있다). 스트림이 아니면 그대로
     */
    private fun sendUntilLastEventClosed(builder: org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder): StreamedResponse {
        val result = SseReading.start(mockMvc, builder)
        if (result.request.isAsyncStarted) {
            val deadline = System.currentTimeMillis() + 10_000
            while (System.currentTimeMillis() < deadline && !lastEventClosed(result.response.getContentAsString(Charsets.UTF_8))) Thread.sleep(5)
        }
        return SseReading.await(result)
    }

    private fun lastEventClosed(body: String): Boolean {
        val lastEvent = maxOf(body.lastIndexOf("event:done"), body.lastIndexOf("event:error"))
        return lastEvent >= 0 && body.indexOf("\n\n", lastEvent) >= 0
    }

    @Test
    fun `꺼져 있으면 로컬을 시도하지 않는다 - 채점 의견은 넘길 수 있으면 로컬을 부르지 않고 넘긴다`() {
        for (caller in listOf(Caller.OWNER, Caller.VISITOR_WITH_ADDRESS)) {
            fakes.reset()
            fakes.escalate.answer = { EscalateResult.Answered(claudeOpinion, false) }
            llmServer.down()
            val (response, _) = opinion(caller, "req-opinion-down-${caller.name}")
            assertEquals(0, fakes.chatStream.calls.get(), "${caller.word}: 꺼짐인데 로컬을 불렀다")
            assertEquals(1, fakes.escalate.calls.get(), "${caller.word}: 넘기지 않았다 ${response.body}")
            assertEquals(listOf("escalated", "token", "done"), response.events.map { it.name }, response.body)
            assertEquals(claudeOpinion, response.tokens)

            // 대조 — 켜짐이면 같은 가짜 로컬을 한 번 부르고 넘기지 않는다
            fakes.reset()
            llmServer.up()
            val (upResponse, _) = opinion(caller, "req-opinion-up-${caller.name}")
            assertEquals(1, fakes.chatStream.calls.get(), "${caller.word}: 켜짐인데 로컬을 ${fakes.chatStream.calls.get()}번 불렀다")
            assertEquals(0, fakes.escalate.calls.get())
            assertTrue(upResponse.has("done") && !upResponse.has("escalated"), upResponse.body)
        }
    }

    @Test
    fun `꺼져 있으면 로컬을 시도하지 않는다 - 채점 의견이 넘길 수 없으면 켜짐에서 연결 단계에 실패한 것과 사건과 코드와 로그가 같다`() {
        data class Case(val word: String, val caller: Caller, val runnerAvailable: Boolean, val quota: VisitorQuotaResult, val visitorLine: String?)
        val cases = listOf(
            Case("실행 자리 없음 · 주인", Caller.OWNER, false, VisitorQuotaResult.ALLOWED, null),
            Case("실행 자리 없음 · 방문자", Caller.VISITOR_WITH_ADDRESS, false, VisitorQuotaResult.ALLOWED, null),
            Case("주소 없는 방문자", Caller.VISITOR_WITHOUT_ADDRESS, true, VisitorQuotaResult.ALLOWED, "visitor escalation: no_address"),
            Case("계수 닫힘", Caller.VISITOR_WITH_ADDRESS, true, VisitorQuotaResult.PER_ADDRESS_LIMIT, "visitor escalation: per_address_limit"),
        )
        val wrong = mutableListOf<String>()
        cases.forEachIndexed { index, case ->
            val results = listOf(LlmServerState.DOWN, LlmServerState.UP).map { state ->
                fakes.reset()
                runner.runnerAvailable = case.runnerAvailable
                fakes.visitorQuota.answer = { case.quota }
                neverConnected()
                if (state == LlmServerState.DOWN) llmServer.down() else llmServer.up()
                val (response, lines) = opinion(case.caller, "req-opinion-refused-$index-${state.word}")
                if (state == LlmServerState.DOWN && fakes.chatStream.calls.get() != 0) wrong += "${case.word}: 꺼짐인데 로컬을 불렀다"
                if (state == LlmServerState.UP && fakes.chatStream.calls.get() != 1) wrong += "${case.word}: 준비 — 켜짐인데 로컬을 ${fakes.chatStream.calls.get()}번 불렀다"
                if (fakes.escalate.calls.get() != 0) wrong += "${case.word} · ${state.word}: Claude 를 불렀다"
                Triple(response.status to response.events.map { it.name }, response.errorCodes(), lines)
            }
            val (down, up) = results
            if (down.first != (200 to listOf("error")) || down.second != listOf<Any?>("unavailable")) wrong += "${case.word}: ${down.first} ${down.second}"
            val visitorLines = down.third.filter { it.contains("visitor escalation:") }
            if (case.visitorLine == null) { if (visitorLines.isNotEmpty()) wrong += "${case.word}: 방문자의 줄 $visitorLines" }
            else if (visitorLines.size != 1 || !visitorLines.single().endsWith(case.visitorLine)) wrong += "${case.word}: 방문자의 줄 $visitorLines"
            if (down.third.none { it.contains("quiz opinion result=unavailable") }) wrong += "${case.word}: 결과의 로그가 없다 ${down.third}"
            if (down != up) wrong += "${case.word}: 꺼짐 $down ≠ 켜짐+연결 실패 $up"
        }
        assertEquals(emptyList<String>(), wrong)
    }

    @Test
    fun `꺼져 있어도 넘김의 조건과 한도는 그대로다 - 채점 의견에서도`() {
        fun downOpinion(caller: Caller, tag: String): StreamedResponse {
            fakes.reset()
            fakes.escalate.answer = { EscalateResult.Answered(claudeOpinion, false) }
            llmServer.down()
            val (response, _) = opinion(caller, "req-opinion-limit-$tag")
            assertEquals(0, fakes.chatStream.calls.get(), "$tag: 꺼짐인데 로컬을 불렀다")
            return response
        }

        // 주인은 계수를 묻지 않고 넘긴다
        assertTrue(downOpinion(Caller.OWNER, "owner").has("escalated"))
        assertEquals(1, fakes.escalate.calls.get())
        assertEquals(0, fakes.visitorQuota.calls.get(), "주인인데 계수를 물었다")

        // 주소를 아는 방문자는 계수를 한 번 세고 넘긴다
        assertTrue(downOpinion(Caller.VISITOR_WITH_ADDRESS, "visitor").has("escalated"))
        assertEquals(listOf(ADDRESS), fakes.visitorQuota.addresses)
        assertEquals(1, fakes.escalate.calls.get())

        // 계수가 닫히면 넘기지 않는다(계수는 한 번 물었다)
        fakes.reset()
        fakes.visitorQuota.answer = { VisitorQuotaResult.TOTAL_LIMIT }
        llmServer.down()
        val closed = opinion(Caller.VISITOR_WITH_ADDRESS, "req-opinion-limit-closed").first
        assertEquals(listOf<Any?>("unavailable"), closed.errorCodes(), closed.body)
        assertEquals(1, fakes.visitorQuota.calls.get())
        assertEquals(0, fakes.escalate.calls.get())

        // 남은 시간이 20초 미만이면 넘기지 않고 계수도 묻지 않는다 — 채팅 서비스의 시계를 151초 앞으로
        for (caller in listOf(Caller.OWNER, Caller.VISITOR_WITH_ADDRESS)) {
            fakes.reset()
            llmServer.down()
            chatClock.shift = Duration.ofSeconds(151)
            val late = opinion(caller, "req-opinion-limit-late-${caller.name}").first
            chatClock.shift = Duration.ZERO
            assertEquals(listOf<Any?>("unavailable"), late.errorCodes(), "${caller.word}: ${late.body}")
            assertEquals(0, fakes.escalate.calls.get(), "${caller.word}: 20초 미만인데 넘겼다")
            assertEquals(0, fakes.visitorQuota.calls.get(), "${caller.word}: 20초 미만인데 계수를 물었다")
            assertEquals(0, fakes.chatStream.calls.get())
        }
        // 대조 — 같은 시계를 옮기지 않으면 넘긴다(위의 넘기지 않음이 시계 탓이다)
        assertTrue(downOpinion(Caller.OWNER, "not-late").has("escalated"))

        // 실행 자리가 없으면 넘기지 않고 계수를 묻지 않는다
        for (caller in listOf(Caller.OWNER, Caller.VISITOR_WITH_ADDRESS)) {
            fakes.reset()
            runner.runnerAvailable = false
            llmServer.down()
            val nowhere = opinion(caller, "req-opinion-limit-nowhere-${caller.name}").first
            assertEquals(listOf<Any?>("unavailable"), nowhere.errorCodes(), "${caller.word}: ${nowhere.body}")
            assertEquals(0, fakes.escalate.calls.get())
            assertEquals(0, fakes.visitorQuota.calls.get())
            assertEquals(0, fakes.chatStream.calls.get())
        }
    }
}
