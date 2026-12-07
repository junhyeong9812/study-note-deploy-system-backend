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
import org.springframework.dao.DataAccessResourceFailureException
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.test.annotation.DirtiesContext
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.web.context.WebApplicationContext
import xyz.junproject.backend.chat.usecase.ChatStreamPort
import xyz.junproject.backend.chat.usecase.EscalatePort
import xyz.junproject.backend.chat.usecase.VisitorQuotaPort
import xyz.junproject.backend.content.usecase.NoteSourcePort
import xyz.junproject.backend.content.usecase.TreeService
import xyz.junproject.backend.owner.usecase.OwnerJudge
import xyz.junproject.backend.progress.domain.Grade
import xyz.junproject.backend.progress.usecase.FakeProgressRecords
import xyz.junproject.backend.progress.usecase.OpinionSource
import xyz.junproject.backend.progress.usecase.ProgressRecords
import xyz.junproject.backend.progress.usecase.QuizOpinion
import xyz.junproject.backend.progress.usecase.StudyProgressService
import xyz.junproject.backend.progress.usecase.Visitor
import xyz.junproject.backend.quiz.QuizContent
import xyz.junproject.backend.quiz.QuizContent.HEAD
import xyz.junproject.backend.quiz.QuizContent.TOPIC
import xyz.junproject.backend.quiz.opinion.SseReading.opinionRequest
import xyz.junproject.backend.shared.infra.RequestLog
import java.time.Clock
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 채점 의견의 소유와 저장의 차례(⑩ S4 조각 3 "설계 선검증의 반영" 1 · 4) — 구현 뒤 고장 내기가 잡지 못한 둘을 지킨다:
 * 남의 시도에 의견이 이미 저장돼 있어도 다른 방문자에게는 404 이고 그 글이 응답에 없다 · done 은 저장이 끝난 뒤에만 오고 저장이 실패하면 error 다.
 * 저장을 막거나 실패시키려고 가짜 공부 기록([FakeProgressRecords])을 [GatedRecords] 로 감싼다. 틀은 [QuizOpinionApiTest] 와 같다.
 */
@SpringBootTest(properties = [TopicAgentFakes.DATABASE_URL, TopicAgentFakes.DATABASE_USER, TopicAgentFakes.DATABASE_PASSWORD, TopicAgentFakes.REDIS_HEALTH_OFF])
@Import(QuizOpinionStorageOrderTest.Fakes::class)
@DirtiesContext
class QuizOpinionStorageOrderTest {

    /** 의견의 저장을 막거나([hold] — [release] 때까지) 실패시키는([failing]) 감싼 저장소. 그 밖은 [inner] 그대로 */
    class GatedRecords(val inner: FakeProgressRecords) : ProgressRecords by inner {
        @Volatile var failing = false
        @Volatile private var gate: CountDownLatch? = null
        @Volatile var entered = CountDownLatch(1)
            private set

        fun hold() { gate = CountDownLatch(1); entered = CountDownLatch(1) }
        fun release() { gate?.countDown(); gate = null }

        override fun recordOpinion(opinion: QuizOpinion): Boolean {
            gate?.let { waiting -> entered.countDown(); waiting.await(30, TimeUnit.SECONDS) }
            if (failing) throw DataAccessResourceFailureException("opinion write refused (fake)")
            return inner.recordOpinion(opinion)
        }
    }

    companion object {
        val NOW: Instant = Instant.parse("2026-12-06T03:00:00Z")
        val fakes = TopicAgentFakes(NOW).also { QuizContent.install(it.notes) }
        val gated = GatedRecords(fakes.records)
    }

    @TestConfiguration(proxyBeanMethods = false)
    class Fakes {
        @Bean @Primary fun storageOrderTestNotes(): NoteSourcePort = fakes.gateableNotes
        @Bean @Primary fun storageOrderTestTree(): TreeService = fakes.tree
        @Bean @Primary fun storageOrderTestRequestLog(): RequestLog = fakes.requestLog
        @Bean @Primary fun storageOrderTestRecords(): ProgressRecords = gated
        @Bean @Primary fun storageOrderTestProgress(): StudyProgressService = StudyProgressService(gated, fakes.clock, fakes.requestLog)
        @Bean @Primary fun storageOrderTestClock(): Clock = fakes.clock
        @Bean @Primary fun storageOrderTestRedis(): StringRedisTemplate = fakes.redis.redis
        @Bean @Primary fun storageOrderTestChatStream(): ChatStreamPort = fakes.chatStream
        @Bean @Primary fun storageOrderTestEscalate(): EscalatePort = fakes.escalate
        @Bean @Primary fun storageOrderTestVisitorQuota(): VisitorQuotaPort = fakes.visitorQuota
        @Bean @Primary fun storageOrderTestOwnerJudge(): OwnerJudge = fakes.ownerJudge
    }

    @Autowired private lateinit var context: WebApplicationContext
    private lateinit var mockMvc: MockMvc

    @BeforeEach
    fun prepare() {
        fakes.reset()
        gated.failing = false
        gated.release()
        fakes.tree.rebuild("storage-order-test", HEAD)
        mockMvc = MockMvcBuilders.webAppContextSetup(context).build()
    }

    @AfterEach
    fun close() {
        gated.release()
        fakes.chatStream.release()
    }

    private fun attempt(visitor: Visitor): UUID = fakes.putAttempt(visitor, TOPIC, 1, "ORDER-ANSWER-MARK 내 답", HEAD, QuizContent.hashOf(TOPIC, 1))

    private fun opinion(attemptId: UUID, cookie: Cookie): StreamedResponse = SseReading.send(mockMvc, opinionRequest(attemptId, cookie))

    @Suppress("UNCHECKED_CAST")
    private fun storedOpinion(attemptId: UUID, cookie: Cookie): Map<String, Any?>? {
        val response = mockMvc.perform(MockMvcRequestBuilders.get("/api/quiz/answers").param("topic", TOPIC).param("number", "1").cookie(cookie)).andReturn().response
        val rows = SseReading.data(response)["attempts"] as List<Map<String, Any?>>
        return rows.single { it["attempt_id"] == attemptId.toString() }["opinion"] as Map<String, Any?>?
    }

    @Test
    fun `남의 시도에 의견이 이미 저장돼 있어도 다른 방문자가 청하면 404 이고 그 글이 응답에 없다`() {
        val (ownerCookie, owner) = fakes.knownVisitor()
        val (otherCookie, _) = fakes.knownVisitor()
        val ownersAttempt = attempt(owner)
        val secret = "OWNERS-OPINION-MARK 주인의 의견\n[권하는 채점: 맞음]"
        fakes.records.recordOpinion(QuizOpinion(ownersAttempt, secret, Grade.CORRECT, OpinionSource.LOCAL, NOW))

        val response = opinion(ownersAttempt, otherCookie)
        assertEquals(404, response.status, response.body)
        assertEquals("not_found", response.errorCode(), response.body)
        assertFalse(response.streamed, response.body)
        assertFalse(response.body.contains("OWNERS-OPINION-MARK"), "남의 의견이 응답에 실렸다: ${response.body}")
        assertEquals(0, fakes.chatStream.calls.get())

        // 주인에게는 저장된 의견이 온다 — 위의 404 가 의견이 없어서가 아니다
        assertEquals(secret, opinion(ownersAttempt, ownerCookie).tokens)
    }

    @Test
    fun `저장이 끝나기 전에는 done 이 오지 않고 저장이 끝난 뒤에 온다`() {
        val (cookie, visitor) = fakes.knownVisitor()
        val attemptId = attempt(visitor)
        gated.hold()
        val running = SseReading.start(mockMvc, opinionRequest(attemptId, cookie))
        assertTrue(gated.entered.await(5, TimeUnit.SECONDS), "의견을 저장하러 가지 않았다")
        Thread.sleep(200)   // 저장 전에 done 을 보내는 구현이면 이 사이에 온다
        val before = running.response.getContentAsString(Charsets.UTF_8)
        assertTrue(before.contains("event:token"), "모델의 token 이 흐르지 않았다(준비): $before")
        assertFalse(before.contains("event:done"), "저장이 끝나기 전에 done 이 왔다: $before")

        gated.release()
        val after = SseReading.await(running)
        assertTrue(after.has("done"), after.body)
        assertEquals(ScriptedChatStream.DEFAULT_ANSWER, storedOpinion(attemptId, cookie)?.get("text"))
    }

    @Test
    fun `저장이 실패하면 done 이 아니라 error 가 오고 다시 청할 수 있다`() {
        val (cookie, visitor) = fakes.knownVisitor()
        val attemptId = attempt(visitor)
        gated.failing = true
        val failed = opinion(attemptId, cookie)
        assertTrue(failed.has("error"), failed.body)
        assertFalse(failed.has("done"), "저장하지 못했는데 done 이 왔다: ${failed.body}")
        assertNull(storedOpinion(attemptId, cookie))

        gated.failing = false
        assertTrue(opinion(attemptId, cookie).has("done"), "저장이 실패한 뒤 다시 청할 수 없다")
        assertEquals(ScriptedChatStream.DEFAULT_ANSWER, storedOpinion(attemptId, cookie)?.get("text"))
    }
}
