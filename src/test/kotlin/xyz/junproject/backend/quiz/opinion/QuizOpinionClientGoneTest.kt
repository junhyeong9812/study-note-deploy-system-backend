package xyz.junproject.backend.quiz.opinion

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.test.annotation.DirtiesContext
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.web.context.WebApplicationContext
import xyz.junproject.backend.chat.usecase.ChatEvent
import xyz.junproject.backend.chat.usecase.ChatStreamPort
import xyz.junproject.backend.chat.usecase.EscalatePort
import xyz.junproject.backend.chat.usecase.VisitorQuotaPort
import xyz.junproject.backend.content.usecase.NoteSourcePort
import xyz.junproject.backend.content.usecase.TreeService
import xyz.junproject.backend.owner.usecase.OwnerJudge
import xyz.junproject.backend.progress.usecase.ProgressRecords
import xyz.junproject.backend.progress.usecase.StudyProgressService
import xyz.junproject.backend.quiz.QuizContent
import xyz.junproject.backend.quiz.QuizContent.HEAD
import xyz.junproject.backend.quiz.QuizContent.TOPIC
import xyz.junproject.backend.shared.infra.RequestLog
import java.net.InetSocketAddress
import java.net.Socket
import java.time.Clock
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 브라우저가 의견의 스트림 중간에 떠나도 서버는 모델의 답을 끝까지 받아 저장한다(⑩ S4 조각 3 "설계 선검증의 반영" 4 — 이미 쓴 호출을 버리지 않는다 ·
 * 다시 열면 저장된 의견). 실제 서버(임의의 포트)에 소켓으로 붙어 첫 token 을 받은 뒤 소켓을 끊고(RST), 그 뒤에 가짜 모델이 나머지를 낸다.
 * 채팅은 이때 스트림을 접는다(지금 동작) — 의견은 접지 않는다.
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [TopicAgentFakes.DATABASE_URL, TopicAgentFakes.DATABASE_USER, TopicAgentFakes.DATABASE_PASSWORD, TopicAgentFakes.REDIS_HEALTH_OFF],
)
@Import(QuizOpinionClientGoneTest.Fakes::class)
@DirtiesContext
class QuizOpinionClientGoneTest {

    companion object {
        val NOW: Instant = Instant.parse("2026-12-06T03:00:00Z")
        val fakes = TopicAgentFakes(NOW).also { QuizContent.install(it.notes) }
    }

    @TestConfiguration(proxyBeanMethods = false)
    class Fakes {
        @Bean @Primary fun goneTestNotes(): NoteSourcePort = fakes.gateableNotes
        @Bean @Primary fun goneTestTree(): TreeService = fakes.tree
        @Bean @Primary fun goneTestRequestLog(): RequestLog = fakes.requestLog
        @Bean @Primary fun goneTestRecords(): ProgressRecords = fakes.records
        @Bean @Primary fun goneTestProgress(): StudyProgressService = StudyProgressService(fakes.records, fakes.clock, fakes.requestLog)
        @Bean @Primary fun goneTestClock(): Clock = fakes.clock
        @Bean @Primary fun goneTestRedis(): StringRedisTemplate = fakes.redis.redis
        @Bean @Primary fun goneTestChatStream(): ChatStreamPort = fakes.chatStream
        @Bean @Primary fun goneTestEscalate(): EscalatePort = fakes.escalate
        @Bean @Primary fun goneTestVisitorQuota(): VisitorQuotaPort = fakes.visitorQuota
        @Bean @Primary fun goneTestOwnerJudge(): OwnerJudge = fakes.ownerJudge
    }

    @LocalServerPort private var port: Int = 0
    @Autowired private lateinit var context: WebApplicationContext
    private lateinit var mockMvc: MockMvc
    private val rest = CountDownLatch(1)

    @BeforeEach
    fun prepare() {
        fakes.reset()
        mockMvc = MockMvcBuilders.webAppContextSetup(context).build()
    }

    @AfterEach
    fun close() = rest.countDown()

    @Test
    fun `브라우저가 중간에 떠나도 서버는 모델의 답을 끝까지 받아 저장하고 다시 열면 저장된 의견이 온다`() {
        val (cookie, visitor) = fakes.knownVisitor()
        val attemptId = fakes.putAttempt(visitor, TOPIC, 1, "GONE-ANSWER-MARK 내 답", HEAD, QuizContent.hashOf(TOPIC, 1))
        val firstToken = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val tail = (1..40).joinToString("") { "꼬리$it " }
        val fullText = "앞머리 " + tail + "\n[권하는 채점: 부분]"
        fakes.chatStream.behave = { _, onEvent ->
            try {
                onEvent(ChatEvent.Start)
                onEvent(ChatEvent.Token("앞머리 "))
                firstToken.countDown()
                rest.await(10, TimeUnit.SECONDS)
                (1..40).forEach { onEvent(ChatEvent.Token("꼬리$it ")); Thread.sleep(10) }
                onEvent(ChatEvent.Token("\n[권하는 채점: 부분]"))
                onEvent(ChatEvent.Done)
            } finally {
                finished.countDown()
            }
        }

        val body = """{"attempt_id":"$attemptId"}""".toByteArray(Charsets.UTF_8)
        Socket().use { socket ->
            socket.connect(InetSocketAddress("127.0.0.1", port), 5_000)
            socket.soTimeout = 3_000
            val head = "POST /api/quiz/opinions HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nContent-Type: application/json\r\n" +
                "Accept: text/event-stream\r\nCookie: ${cookie.name}=${cookie.value}\r\nContent-Length: ${body.size}\r\n\r\n"
            socket.getOutputStream().apply { write(head.toByteArray(Charsets.US_ASCII)); write(body); flush() }
            val received = StringBuilder()
            val buffer = ByteArray(4096)
            val deadline = System.currentTimeMillis() + 10_000
            while (!received.contains("event:token") && System.currentTimeMillis() < deadline) {
                val read = try {
                    socket.getInputStream().read(buffer)
                } catch (_: java.net.SocketTimeoutException) {
                    break
                }
                if (read < 0) break
                received.append(String(buffer, 0, read, Charsets.UTF_8))
            }
            assertTrue(received.contains("event:token"), "첫 token 을 받지 못했다: $received")
            assertTrue(firstToken.await(5, TimeUnit.SECONDS))
            socket.setSoLinger(true, 0)   // 닫을 때 RST — 서버의 다음 쓰기가 실패한다
        }
        rest.countDown()
        assertTrue(finished.await(15, TimeUnit.SECONDS), "가짜 모델이 끝나지 않았다")

        // 저장은 모델의 done 뒤 — 조금 기다린다
        val deadline = System.currentTimeMillis() + 5_000
        var stored: Map<String, Any?>? = null
        while (stored == null && System.currentTimeMillis() < deadline) {
            stored = opinionOf(attemptId, cookie)
            if (stored == null) Thread.sleep(50)
        }
        assertNotNull(stored, "브라우저가 떠난 뒤 받은 의견을 저장하지 않았다")
        assertEquals(fullText, stored!!["text"], "의견을 끝까지 받지 않았다")
        assertEquals("PARTIAL", stored["suggested_grade"])

        val again = SseReading.send(mockMvc, SseReading.opinionRequest(attemptId, cookie))
        assertEquals(fullText, again.tokens)
        assertEquals(1, fakes.chatStream.calls.get(), "다시 열었는데 모델을 또 불렀다")
    }

    @Suppress("UNCHECKED_CAST")
    private fun opinionOf(attemptId: java.util.UUID, cookie: jakarta.servlet.http.Cookie): Map<String, Any?>? {
        val response = mockMvc.perform(MockMvcRequestBuilders.get("/api/quiz/answers").param("topic", TOPIC).param("number", "1").cookie(cookie)).andReturn().response
        if (response.status != 200) return null
        val rows = SseReading.data(response)["attempts"] as List<Map<String, Any?>>
        return rows.single { it["attempt_id"] == attemptId.toString() }["opinion"] as Map<String, Any?>?
    }
}
