package xyz.junproject.backend.learning.roadmap

import io.mockk.every
import jakarta.servlet.http.Cookie
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary
import org.springframework.data.redis.RedisConnectionFailureException
import org.springframework.data.redis.core.ListOperations
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.annotation.DirtiesContext
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.web.context.WebApplicationContext
import xyz.junproject.backend.chat.usecase.ChatService
import xyz.junproject.backend.chat.usecase.EscalateRefusal
import xyz.junproject.backend.chat.usecase.EscalateResult
import xyz.junproject.backend.content.usecase.NoteSourcePort
import xyz.junproject.backend.content.usecase.TreeService
import xyz.junproject.backend.learning.report.ReportClient
import xyz.junproject.backend.learning.report.ReportFixture
import xyz.junproject.backend.learning.report.ReportFixture.PLAIN
import xyz.junproject.backend.learning.report.ReportFixture.PLAIN_OTHER
import xyz.junproject.backend.learning.report.ReportWorld
import xyz.junproject.backend.learning.usecase.LearningPathService
import xyz.junproject.backend.learning.usecase.RoadmapAgentService
import xyz.junproject.backend.progress.usecase.StudyProgressService
import xyz.junproject.backend.quiz.opinion.InMemoryRedis
import xyz.junproject.backend.quiz.usecase.NewVisitorLimit
import xyz.junproject.backend.shared.infra.RequestLog
import xyz.junproject.backend.study.FakeGrader
import xyz.junproject.backend.study.usecase.QuotaLimits
import xyz.junproject.backend.study.usecase.RedisGradingQuota
import xyz.junproject.backend.study.usecase.StudyService
import java.time.Clock
import java.time.Duration
import java.time.Instant

/** 로드맵 에이전트의 API(설계 study-note `docs/cross-cutting/plans/2026-12-24/roadmap-agent/design.md`) — 실제 앱의 문맥에 가짜 Claude · 메모리 Redis · 가짜 기록 */
@SpringBootTest(
    properties = [
        "study.db.url=jdbc:postgresql://127.0.0.1:1/study",
        "study.db.user=study",
        "study.db.password=unused",
        "management.health.redis.enabled=false",
    ],
)
@Import(RoadmapAgentApiTest.Fakes::class)
@DirtiesContext
class RoadmapAgentApiTest {
    companion object {
        val world = ReportWorld()
        val redis = InMemoryRedis()
        val claude = FakeGrader()
        val SEEDED: Instant = Instant.parse("2026-12-20T00:00:00Z")
        const val SESSION = "11111111-2222-3333-4444-555555555555"
        const val QUESTION_MARK = "QUESTION-SECRET-MARK"
        const val ANSWER_MARK = "ANSWER-SECRET-MARK"

        @JvmStatic @AfterAll
        fun closeLogs() = world.logs.close()
    }

    @TestConfiguration(proxyBeanMethods = false)
    class Fakes {
        @Bean @Primary fun roadmapNotes(): NoteSourcePort = world.notes
        @Bean @Primary fun roadmapRequestLog(): RequestLog = world.logs.requestLog
        @Bean @Primary fun roadmapClock(): Clock = world.clock
        @Bean @Primary fun roadmapProgress(): StudyProgressService = world.progress
        @Bean @Primary fun roadmapStudy(newVisitorLimit: NewVisitorLimit): StudyService = world.studyService(newVisitorLimit)
        @Bean @Primary fun roadmapRedis(): StringRedisTemplate = redis.redis
        @Bean @Primary fun roadmapAgent(paths: LearningPathService, study: StudyService, chat: ChatService): RoadmapAgentService =
            RoadmapAgentService(paths, world.progress, study, chat, claude,
                RedisGradingQuota(redis.redis, world.clock, QuotaLimits.ROADMAP, "study-roadmap:"), world.clock, world.logs.requestLog)
    }

    @Autowired private lateinit var context: WebApplicationContext
    @Autowired private lateinit var treeService: TreeService
    private lateinit var client: ReportClient
    private val session = Cookie("chat_session", SESSION)

    @BeforeEach
    fun prepare() {
        world.reset()
        redis.clear()
        every { redis.redis.opsForList() } returns redis.listOperations
        claude.calls.set(0)
        claude.prompts.clear()
        claude.available = true
        claude.answer = { EscalateResult.Answered("$ANSWER_MARK 다음은 $PLAIN_OTHER 입니다.\n[추천: $PLAIN_OTHER]", false) }
        world.install(treeService, ReportFixture.baseFiles())
        client = ReportClient(MockMvcBuilders.webAppContextSetup(context).build(), world)
    }

    private fun ask(cookie: Cookie?, question: String = "$QUESTION_MARK 다음에 뭘 할까?"): MockHttpServletResponse = client.perform(
        MockMvcRequestBuilders.post("/api/learning/roadmap/questions").contentType(MediaType.APPLICATION_JSON)
            .content(client.json.writeValueAsString(mapOf("question" to question)).toByteArray()).cookie(*listOfNotNull(cookie, session).toTypedArray()))

    private fun messages(cookie: Cookie?): MockHttpServletResponse =
        client.perform(MockMvcRequestBuilders.get("/api/learning/roadmap/messages").cookie(*listOfNotNull(cookie, session).toTypedArray()))

    private fun assertRejected(status: Int, code: String, response: MockHttpServletResponse) {
        assertEquals(status, response.status, client.text(response))
        assertEquals(code, client.errorCode(response))
        assertEquals("no-store", response.getHeader(HttpHeaders.CACHE_CONTROL))
    }

    private fun learner() = world.knownVisitor().let { (cookie, visitor) -> world.seedCompleted(visitor, PLAIN, SEEDED); world.loggedIn(cookie) to visitor }

    @Suppress("UNCHECKED_CAST")
    private fun topicsOf(data: Map<String, Any?>): List<Any?> = (data["recommendations"] as List<Map<String, Any?>>).map { it["topic"] }

    @Test
    fun `진행과 보고가 실린 프롬프트로 묻고 답 · 추천을 저장해 다시 보여 주며 글자는 로그에 남기지 않는다`() {
        val (cookie, visitor) = learner()
        val mark = world.logMark()
        val reply = client.data(ask(cookie))
        assertEquals("$ANSWER_MARK 다음은 $PLAIN_OTHER 입니다.", reply["answer"])
        assertEquals(listOf(true, false), listOf(reply["saved"], reply["truncated"]))
        assertEquals(listOf<Any?>(PLAIN_OTHER), topicsOf(reply))
        val prompt = claude.prompts.single()
        assertTrue(prompt.contains("- $PLAIN | 2026-12-20 끝냄 | 질문 2 · 첫 답에 맞음 2 · 틀림 0"), prompt)
        assertTrue(prompt.contains("- $PLAIN | 끝냄 | 질문 2 · 답 2 · 맞음 2"), prompt)
        assertTrue(prompt.contains("- 2026-12-20 | 푼 수 2 · 맞은 수 2 · 읽은 수 0"), prompt)
        client.assertNoMarks(prompt, listOf(ReportFixture.LEARNER_MARK, ReportFixture.PLAIN_QUESTION_MARK, cookie.value, SESSION, world.visitorLabelOf(cookie)), "프롬프트")
        assertEquals(setOf("chat:$SESSION:roadmap/${visitor.id}"), redis.lists.keys.toSet())
        @Suppress("UNCHECKED_CAST")
        val stored = client.data(messages(cookie))["messages"] as List<Map<String, Any?>>
        assertEquals(listOf<Any?>("$QUESTION_MARK 다음에 뭘 할까?", reply["answer"]), stored.map { it["content"] })
        assertEquals(listOf<Any?>(PLAIN_OTHER), topicsOf(stored.last()))
        client.assertNoMarks(world.linesSince(mark).joinToString("\n"), listOf(QUESTION_MARK, ANSWER_MARK, cookie.value), "로그")
        // 이전 대화가 다음 질문에 실린다 · 다른 방문자에게는 보이지 않는다
        ask(cookie)
        assertTrue(claude.prompts.last().contains("Claude: $ANSWER_MARK"))
        assertEquals(emptyList<Any?>(), client.data(messages(world.knownVisitor().first))["messages"])
    }

    @Test
    fun `경로에 없는 주제는 추천에서 빠지고 본문에서도 가려지며 나중에 경로에서 빠진 주제도 다시 열 때 가린다`() {
        val (cookie, _) = learner()
        claude.answer = { EscalateResult.Answered("${PLAIN_OTHER}를 보고 cs/os/99-made-up 도 보세요.\n[추천: cs/os/99-made-up, ../$PLAIN, ${ReportFixture.OUTSIDE}, $PLAIN_OTHER]", false) }
        val reply = client.data(ask(cookie))
        assertEquals("${PLAIN_OTHER}를 보고 (경로에 없는 주제) 도 보세요.", reply["answer"])
        assertEquals(listOf<Any?>(PLAIN_OTHER), topicsOf(reply))
        world.commit(treeService, ReportFixture.plainFiles(PLAIN_OTHER, 2).keys.associateWith { null })
        val reopened = client.text(messages(cookie))
        assertFalse(reopened.contains(PLAIN_OTHER), reopened)
        assertTrue(reopened.contains("(경로에 없는 주제)를 보고") || reopened.contains("(경로에 없는 주제) 보고"), reopened)
    }

    @Test
    fun `하루 한도를 넘거나 아는 방문자가 아니거나 실행 자리가 없으면 Claude 를 부르지 않는다`() {
        val (cookie, _) = learner()
        repeat(QuotaLimits.ROADMAP.owner) { assertEquals(200, ask(cookie).status) }
        assertRejected(429, "daily_limit", ask(cookie))
        assertEquals(QuotaLimits.ROADMAP.owner, claude.calls.get())
        val visitors = world.fake.visitorsByHash.size
        assertRejected(401, "login_required", ask(null))
        assertEquals("none", client.data(messages(null))["progress"])
        assertEquals(visitors, world.fake.visitorsByHash.size)
        assertRejected(422, "invalid_request", ask(cookie, "가".repeat(1_001)))
        claude.available = false
        assertRejected(503, "claude_unavailable", ask(world.knownVisitor().first))
        assertEquals(false, client.data(messages(cookie))["available"])
        assertEquals(QuotaLimits.ROADMAP.owner, claude.calls.get())
    }

    @Test
    fun `재료를 읽는 사이 기록을 지우면 세지도 부르지도 않고 409 이며 기다리는 동안 지우면 답은 주되 저장하지 않는다`() {
        // 접은 기록은 보고 채우기(첫째)와 14일 기록(둘째)에서 읽는다 — 진행을 읽기 앞 · 뒤에 지운다
        listOf(1, 2).forEach { moment ->
            val (cookie, _) = learner()
            var reads = 0
            world.records.afterFoldedRead = { visitorId -> if (++reads == moment) world.deleteRecordsOf(visitorId) }
            assertRejected(409, "visitor_changed", ask(cookie))
            assertTrue(reads >= moment, "준비: $moment 번째 읽기에서 지우지 못했다")
            assertEquals(0, claude.calls.get())
            assertTrue(redis.values.isEmpty(), "횟수를 셌다: ${redis.values}")
        }

        world.records.afterFoldedRead = null
        val (secondCookie, second) = learner()
        claude.answer = { world.deleteRecordsOf(second.id); EscalateResult.Answered("답\n[추천: 없음]", false) }
        val reply = client.data(ask(secondCookie))
        assertEquals(listOf<Any?>("답", false), listOf(reply["answer"], reply["saved"]))
        assertTrue(redis.lists.isEmpty())
    }

    @Test
    fun `실행 자리의 거절은 제 코드로 답하고 용도를 모른다는 답은 ERROR 로 남는다`() {
        val (cookie, _) = learner()
        mapOf(EscalateRefusal.BUSY to (429 to "claude_busy"), EscalateRefusal.LIMIT_REACHED to (429 to "claude_limit"), EscalateRefusal.DISABLED to (429 to "claude_disabled"),
            EscalateRefusal.TIMEOUT to (504 to "claude_timeout"), EscalateRefusal.UNAVAILABLE to (503 to "claude_unavailable")).forEach { (reason, expected) ->
            claude.answer = { EscalateResult.Refused(reason) }
            assertRejected(expected.first, expected.second, ask(cookie))
        }
        claude.answer = { EscalateResult.Refused(EscalateRefusal.REJECTED, "unknown_purpose") }
        val mark = world.logMark()
        assertRejected(503, "claude_unavailable", ask(cookie))
        assertEquals(1, world.linesSince(mark).count { it.contains("roadmap run: result=rejected") && it.contains("code=unknown_purpose") })
        assertTrue(redis.lists.isEmpty())
    }

    @Test
    fun `남은 시간이 25초보다 적으면 세지도 부르지도 않고 25초면 부른다`() {
        val (cookie, _) = learner()
        world.records.afterFoldedRead = { world.clock.advance(Duration.ofMillis(15_001)) }       // 한 요청에서 두 번 읽는다
        assertRejected(504, "claude_timeout", ask(cookie))
        assertEquals(0, claude.calls.get())
        assertTrue(redis.values.isEmpty(), "횟수를 셌다: ${redis.values}")
        world.records.afterFoldedRead = { world.clock.advance(Duration.ofMillis(15_000)) }
        assertEquals(200, ask(cookie).status)
    }

    @Test
    fun `답이 추천 줄뿐이면 정해진 본문으로 답하고 쓸 추천이 없으면 503 이다`() {
        val (cookie, _) = learner()
        claude.answer = { EscalateResult.Answered("[추천: $PLAIN_OTHER]", false) }
        val reply = client.data(ask(cookie))
        assertEquals(RoadmapAgentService.RECOMMENDATIONS_ONLY, reply["answer"])
        assertEquals(listOf<Any?>(PLAIN_OTHER), topicsOf(reply))
        claude.answer = { EscalateResult.Answered("[추천: cs/os/99-made-up]", false) }
        assertRejected(503, "claude_unavailable", ask(cookie))
    }

    @Test
    fun `대화는 최근 40항목만 남고 자르기가 실패해도 저장된 답은 저장됐다고 답한다`() {
        val (cookie, visitor) = learner()
        val key = "chat:$SESSION:roadmap/${visitor.id}"
        repeat(20) { redis.listOperations.rightPushAll(key, """{"role":"user","content":"옛 질문 $it"}""", """{"role":"assistant","content":"옛 답 $it"}""") }
        assertEquals(true, client.data(ask(cookie))["saved"])
        assertEquals(RoadmapAgentService.CONVERSATION_KEPT, redis.lists.getValue(key).size)
        assertTrue(redis.lists.getValue(key).first().contains("옛 질문 1\""))
        assertTrue(redis.lists.getValue(key).last().contains(ANSWER_MARK))
        every { redis.redis.opsForList() } returns object : ListOperations<String, String> by redis.listOperations {
            override fun trim(key: String, start: Long, end: Long): Unit = throw RedisConnectionFailureException("trim down")
        }
        assertEquals(true, client.data(ask(cookie))["saved"])
        assertEquals(RoadmapAgentService.CONVERSATION_KEPT + 2, redis.lists.getValue(key).size)
    }
}
