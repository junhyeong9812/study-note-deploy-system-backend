package xyz.junproject.backend.chat

import jakarta.servlet.http.Cookie
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.web.context.WebApplicationContext
import xyz.junproject.backend.content.SectionTestConfiguration
import xyz.junproject.backend.content.SectionTestFakes
import xyz.junproject.backend.content.SectionTestFakes.fakes
import xyz.junproject.backend.content.SectionTestFakes.sessionCookie
import xyz.junproject.backend.progress.LogCapture
import xyz.junproject.backend.quiz.opinion.SseReading
import xyz.junproject.backend.quiz.opinion.TopicAgentFakes
import xyz.junproject.backend.study.RetrieveFixture
import xyz.junproject.backend.study.RetrieveFixture.ALPHA
import xyz.junproject.backend.study.RetrieveFixture.TOPIC
import xyz.junproject.backend.study.StudyFixture
import java.util.UUID

/**
 * 학습 채팅과 인출(명세 "조각 3b 의 계약" backend 5 와 "고침 1"의 4) — 인출 중인 절(그 절의 질문이 ANSWER · CONFIRM · RETRY)의 글은 학습 채팅의
 * 열린 범위(앞부분 · 고른 절 · 목차의 글 · 앞 절의 끝)에서 빠진다 · 정답의 요소 · 정답 글 · 힌트는 퀴즈의 상태와 상관없이 싣지 않는다.
 */
@SpringBootTest(properties = [TopicAgentFakes.DATABASE_URL, TopicAgentFakes.DATABASE_USER, TopicAgentFakes.DATABASE_PASSWORD, TopicAgentFakes.REDIS_HEALTH_OFF])
@Import(SectionTestConfiguration::class)
class StudyChatRetrieveTest {
    @Autowired private lateinit var context: WebApplicationContext
    private lateinit var mockMvc: MockMvc
    private lateinit var logs: LogCapture

    @BeforeEach
    fun prepare() {
        SectionTestFakes.reset()
        SectionTestFakes.install(RetrieveFixture.allFiles())
        logs = LogCapture()
        mockMvc = MockMvcBuilders.webAppContextSetup(context).build()
    }

    @AfterEach
    fun close() = logs.close()

    private fun post(path: String, body: Map<String, Any?>, cookie: Cookie): Int =
        mockMvc.perform(MockMvcRequestBuilders.post(path).contentType(MediaType.APPLICATION_JSON).content(SseReading.json.writeValueAsString(body))
            .cookie(cookie)).andReturn().response.status

    private fun chatText(cookie: Cookie, sectionId: String? = null): String {
        fakes.redis.clear()
        val body = linkedMapOf<String, Any?>("doc_path" to "$TOPIC/2-summary.md", "question" to "이 절에서 무엇을 봐야 하나", "study_topic" to TOPIC)
        if (sectionId != null) body["section_id"] = sectionId
        val response = SseReading.send(mockMvc, MockMvcRequestBuilders.post("/api/chat").contentType(MediaType.APPLICATION_JSON)
            .accept(MediaType.TEXT_EVENT_STREAM).content(SseReading.json.writeValueAsBytes(body)).cookie(sessionCookie, cookie))
        assertTrue(response.has("done"), "채팅이 끝나지 않았다: ${response.body}")
        return SectionTestFakes.lastMessages().joinToString("\n") { it["content"].orEmpty() }
    }

    private val forbidden = (1..3).flatMap { RetrieveFixture.hiddenMarks(it) }

    @Test
    fun `인출 중인 절의 글은 학습 채팅에 없고 퀴즈가 끝나면 돌아오며 요소 정답 힌트는 어느 때도 없다`() {
        val cookie = fakes.knownVisitor().first
        val alphaId = StudyFixture.sectionsOf()[ALPHA.order].id
        assertEquals(200, post("/api/study/predictions", mapOf("prediction_id" to UUID.randomUUID().toString(), "topic" to TOPIC, "section_id" to alphaId,
            "prediction" to StudyFixture.PREDICTION), cookie), "준비: 예측")
        val beforeContrast = chatText(cookie, alphaId)
        assertTrue(beforeContrast.contains(ALPHA.bodyMark), "준비: 대조 전(CONTRAST)에는 절의 글이 실린다")
        assertEquals(200, post("/api/study/contrasts", mapOf("contrast_id" to UUID.randomUUID().toString(), "topic" to TOPIC, "section_id" to alphaId,
            "verdict" to "SAME", "explanation" to null), cookie), "준비: 대조")

        val attemptId = UUID.randomUUID()
        val steps = linkedMapOf<String, () -> Unit>(
            "ANSWER" to {},
            "힌트를 연 ANSWER" to { assertEquals(200, post("/api/study/hints", mapOf("hint_id" to UUID.randomUUID().toString(), "topic" to TOPIC,
                "question" to "Q1", "draft" to RetrieveFixture.draft(1)), cookie)) },
            "CONFIRM" to { assertEquals(200, post("/api/study/answers", mapOf("attempt_id" to attemptId.toString(), "topic" to TOPIC, "question" to "Q1",
                "answer" to RetrieveFixture.ANSWER_TEXT), cookie)) },
            "RETRY" to { assertEquals(200, post("/api/study/confirmations", mapOf("attempt_id" to attemptId.toString(), "elements" to listOf(false, false, false)), cookie)) },
        )
        steps.forEach { (state, step) ->
            step()
            listOf(null, alphaId, StudyFixture.sectionsOf()[RetrieveFixture.ALPHA_SUB.order].id).forEach { chosen ->
                val text = chatText(cookie, chosen)
                assertFalse(text.contains(ALPHA.bodyMark), "($state · 고른 절 $chosen) 인출 중인 절의 글이 학습 채팅에 실렸다")
                forbidden.forEach { mark -> assertFalse(text.contains(mark), "($state) 학습 채팅에 $mark 가 실렸다") }
            }
        }
        val second = UUID.randomUUID()
        assertEquals(200, post("/api/study/answers", mapOf("attempt_id" to second.toString(), "topic" to TOPIC, "question" to "Q1",
            "answer" to RetrieveFixture.ANSWER_TEXT), cookie))
        assertEquals(200, post("/api/study/confirmations", mapOf("attempt_id" to second.toString(), "elements" to listOf(true, true, true)), cookie))
        val done = chatText(cookie, alphaId)
        assertTrue(done.contains(ALPHA.bodyMark), "퀴즈가 끝났는데 절의 글이 돌아오지 않았다")
        forbidden.forEach { mark -> assertFalse(done.contains(mark), "(DONE) 학습 채팅에 $mark 가 실렸다") }
    }
}
