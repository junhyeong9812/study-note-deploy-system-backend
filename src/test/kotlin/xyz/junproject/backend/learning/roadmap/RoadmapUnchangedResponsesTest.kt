package xyz.junproject.backend.learning.roadmap

import jakarta.servlet.http.Cookie
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.annotation.DirtiesContext
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.web.context.WebApplicationContext
import xyz.junproject.backend.chat.usecase.ChatStreamPort
import xyz.junproject.backend.chat.usecase.EscalatePort
import xyz.junproject.backend.chat.usecase.FakeEscalate
import xyz.junproject.backend.chat.usecase.LlmUnreachable
import xyz.junproject.backend.content.usecase.NoteSourcePort
import xyz.junproject.backend.content.usecase.TreeService
import xyz.junproject.backend.learning.report.ReportClient
import xyz.junproject.backend.learning.report.ReportFixture
import xyz.junproject.backend.learning.report.ReportFixture.PLAIN
import xyz.junproject.backend.learning.report.ReportFixture.PLAIN_OTHER
import xyz.junproject.backend.learning.report.ReportFixture.READING
import xyz.junproject.backend.learning.report.ReportWorld
import xyz.junproject.backend.progress.domain.Grade
import xyz.junproject.backend.progress.usecase.StudyProgressService
import xyz.junproject.backend.quiz.opinion.InMemoryRedis
import xyz.junproject.backend.quiz.opinion.ScriptedChatStream
import xyz.junproject.backend.quiz.opinion.SseReading
import xyz.junproject.backend.quiz.usecase.NewVisitorLimit
import xyz.junproject.backend.shared.infra.RequestLog
import xyz.junproject.backend.study.usecase.StudyService
import java.net.ConnectException
import java.time.Clock
import java.time.Instant

/**
 * 로드맵 에이전트가 들어오기 전의 코드(`5238d96`)에서 뜬 `/api/learning/…` · 채팅의 응답(`resources/roadmap/unchanged-responses.txt`)과 글자까지 같다 —
 * 상태 · 머리글 · 몸 · 저장한 대화 · 로컬 모델이 받은 글. 요청마다 달라지는 번호만 가린다. 그 응답을 일부러 바꾸는 작업은 이 파일을 다시 뜬다(실패의 글이 새 값이다).
 */
@SpringBootTest(properties = [
    "study.db.url=jdbc:postgresql://127.0.0.1:1/study", "study.db.user=study", "study.db.password=unused", "management.health.redis.enabled=false",
    "CLAUDE_RUNNER_SECRET=0123456789abcdef0123456789abcdef", "CLAUDE_VISITOR_DAILY_TOTAL=20", "CLAUDE_VISITOR_DAILY_PER_ADDRESS=5",
])
@Import(RoadmapUnchangedResponsesTest.Fakes::class)
@DirtiesContext
class RoadmapUnchangedResponsesTest {
    companion object {
        val world = ReportWorld()
        val redis = InMemoryRedis()
        val chatStream = ScriptedChatStream()
        const val SESSION = "11111111-2222-4333-8444-555555555555"
        const val SHA = "abababababababababababababababababababab"

        @JvmStatic @AfterAll
        fun closeLogs() = world.logs.close()
    }

    @TestConfiguration(proxyBeanMethods = false)
    class Fakes {
        @Bean @Primary fun unchangedNotes(): NoteSourcePort = world.notes
        @Bean @Primary fun unchangedRequestLog(): RequestLog = world.logs.requestLog
        @Bean @Primary fun unchangedClock(): Clock = world.clock
        @Bean @Primary fun unchangedProgress(): StudyProgressService = world.progress
        @Bean @Primary fun unchangedStudy(newVisitorLimit: NewVisitorLimit): StudyService = world.studyService(newVisitorLimit)
        @Bean @Primary fun unchangedRedis(): StringRedisTemplate = redis.redis
        @Bean @Primary fun unchangedChatStream(): ChatStreamPort = chatStream
        @Bean @Primary fun unchangedEscalate(): EscalatePort = FakeEscalate()
    }

    @Autowired private lateinit var context: WebApplicationContext
    @Autowired private lateinit var treeService: TreeService

    private fun masked(text: String) = ReportFixture.maskIds(text).replace(Regex("(study_visitor=)[^;]+"), "$1<token>")
        .replace(Regex("claude-visitor:\\d{4}-\\d{2}-\\d{2}"), "claude-visitor:<date>")

    private fun shown(what: String, response: MockHttpServletResponse): String = buildString {
        append("== $what\n${response.status} ${response.contentType}\n")
        listOf(HttpHeaders.CACHE_CONTROL, HttpHeaders.SET_COOKIE).forEach { name -> response.getHeaders(name).forEach { append("$name: ${it.replace(Regex("Expires=[^;]+; "), "")}\n") } }
        append(response.getContentAsString(Charsets.UTF_8)).append('\n')
    }

    /** 채팅은 done 을 낸 뒤에 대화를 저장한다 — 다음 요청이 그것을 읽게 [items] 줄이 쌓일 때까지 기다린다 */
    private fun awaitSaved(items: Int) {
        val deadline = System.nanoTime() + 10_000_000_000
        while (redis.lists.values.sumOf { it.size } < items && System.nanoTime() < deadline) Thread.sleep(5)
        assertEquals(items, redis.lists.values.sumOf { it.size }, "준비: 대화가 저장되지 않았다")
    }

    @Test
    fun `학습 경로와 채팅의 응답이 로드맵 에이전트가 들어오기 전과 글자까지 같다`() {
        world.install(treeService, ReportFixture.baseFiles(), SHA)
        val mockMvc = MockMvcBuilders.webAppContextSetup(context).build()
        val client = ReportClient(mockMvc, world)
        val (cookie, visitor) = world.knownVisitor()
        world.seedCompleted(visitor, PLAIN, Instant.parse("2026-12-20T00:00:00Z"))
        world.seedAttempt(visitor, PLAIN_OTHER, 1, Instant.parse("2026-12-21T00:00:00Z"), Grade.WRONG)
        val session = Cookie("chat_session", SESSION)
        val json = MediaType.APPLICATION_JSON
        fun reading(type: MediaType, content: String) =
            client.perform(MockMvcRequestBuilders.post("/api/learning/reading").contentType(type).content(content.toByteArray()).cookie(cookie))

        val actual = StringBuilder()
        listOf<Pair<String, () -> MockHttpServletResponse>>(
            "paths" to { client.paths(cookie) }, "paths 쿠키 없음" to { client.paths(null) },
            "path" to { client.path(cookie) }, "path 없음" to { client.path(cookie, "cs/nothing") },
            "history" to { client.history(cookie, 14) }, "history 범위 밖" to { client.history(cookie, 85) },
            "reports" to { client.reports(cookie) }, "reports 쿠키 없음" to { client.reports(null) }, "reports 범위 밖" to { client.reports(cookie, "limit" to "51") },
            "reading" to { client.markReading(READING, cookie) }, "reading 퀴즈 주제" to { client.markReading(PLAIN, cookie) }, "reading 없는 주제" to { client.markReading("cs/os/99-none", cookie) },
            "reading 415" to { reading(MediaType.TEXT_PLAIN, "{}") }, "reading 413" to { reading(json, "{\"topic\":\"${"a".repeat(5_000)}\"}") }, "reading 422" to { reading(json, "{") },
            "paths 읽음 뒤" to { client.paths(cookie) },
        ).forEach { (what, call) -> actual.append(shown(what, call())) }

        val document = "$PLAIN/2-summary.md"
        chatStream.behave = ScriptedChatStream.answering("로컬의 답입니다")
        actual.append(shown("chat", SseReading.send(mockMvc, SseReading.chatRequest(document, "질문 하나", cookie, session)).response))
        awaitSaved(2)
        actual.append(shown("chat 이어서", SseReading.send(mockMvc, SseReading.chatRequest(document, "질문 둘", cookie, session)).response))
        awaitSaved(4)
        actual.append(shown("chat 세션 없음", SseReading.send(mockMvc, SseReading.chatRequest(document, "질문 셋")).response))
        awaitSaved(6)
        chatStream.behave = { _, _ -> throw LlmUnreachable(ConnectException("refused"), neverConnected = true) }
        actual.append(shown("chat 넘김", SseReading.send(mockMvc, SseReading.chatRequest(document, "질문 넷", cookie, session).header("X-Visitor-Address", "203.0.113.7")).response))
        awaitSaved(8)
        actual.append(shown("chat history", client.perform(MockMvcRequestBuilders.get("/api/chat/history").param("doc_path", document).cookie(cookie, session))))
        actual.append("== 모델이 받은 글\n").append(chatStream.messageLists.joinToString("\n")).append('\n')
        // 세션 없이 온 대화의 번호는 무작위라 키 차례로 세우면 두 줄이 가끔 뒤바뀐다 — 정해진 세션의 대화를 먼저 적는다
        val conversations = redis.lists.entries.sortedWith(compareBy({ SESSION !in it.key }, { it.key }))
        actual.append("== 저장\n").append(conversations.joinToString("\n") { "${it.key} ${redis.timeToLive[it.key]} ${it.value}" })
            .append('\n').append(redis.values.toSortedMap().entries.joinToString("\n")).append('\n')

        val expected = javaClass.getResource("/roadmap/unchanged-responses.txt")?.readText() ?: ""
        assertEquals(expected, masked(actual.toString()))
    }
}
