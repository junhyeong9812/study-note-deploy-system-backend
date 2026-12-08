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

    // ── 고침 2 의 3: 인출 중의 기록은 따로 ──────────────

    private fun storedItems() = fakes.redis.lists.values.sumOf { it.size }

    /** 학습 채팅 하나 — 기록을 지우지 않고 done 뒤의 두 줄(질문 · 답) 쓰기를 기다린다. 그 요청의 모델 메시지 글을 돌려준다 */
    private fun chatKeeping(cookie: Cookie, question: String, sectionId: String? = null): String {
        val before = storedItems()
        val body = linkedMapOf<String, Any?>("doc_path" to "$TOPIC/2-summary.md", "question" to question, "study_topic" to TOPIC)
        if (sectionId != null) body["section_id"] = sectionId
        val response = SseReading.send(mockMvc, MockMvcRequestBuilders.post("/api/chat").contentType(MediaType.APPLICATION_JSON)
            .accept(MediaType.TEXT_EVENT_STREAM).content(SseReading.json.writeValueAsBytes(body)).cookie(sessionCookie, cookie))
        assertTrue(response.has("done"), "채팅이 끝나지 않았다: ${response.body}")
        val waitUntil = System.currentTimeMillis() + 2_000
        while (System.currentTimeMillis() < waitUntil && storedItems() < before + 2) Thread.sleep(5)
        return SectionTestFakes.lastMessages().joinToString("\n") { it["content"].orEmpty() }
    }

    @Suppress("UNCHECKED_CAST")
    private fun history(cookie: Cookie): List<String> {
        val response = mockMvc.perform(MockMvcRequestBuilders.get("/api/chat/history").param("study_topic", TOPIC).cookie(sessionCookie, cookie)).andReturn().response
        assertEquals(200, response.status, "기록 읽기: ${response.getContentAsString(Charsets.UTF_8)}")
        return (SseReading.data(response)["messages"] as List<Map<String, Any?>>).map { it["content"].toString() }
    }

    @Test
    fun `인출 중에는 그 전 대화가 모델의 문맥과 기록 GET 에 없고 인출 중의 대화는 따로 쌓이며 인출이 끝나면 옛 기록이 돌아온다`() {
        val cookie = fakes.knownVisitor().first
        val alphaId = StudyFixture.sectionsOf()[ALPHA.order].id
        assertEquals(200, post("/api/study/predictions", mapOf("prediction_id" to UUID.randomUUID().toString(), "topic" to TOPIC, "section_id" to alphaId,
            "prediction" to StudyFixture.PREDICTION), cookie), "준비: 예측")
        chatKeeping(cookie, "BEFORE-RETRIEVE-MARK 대조 전에 물은 것", alphaId)
        assertTrue(history(cookie).any { it.contains("BEFORE-RETRIEVE-MARK") }, "준비: 인출 전의 대화가 기록되지 않았다")

        // 대조 → ALPHA 의 Q1 이 ANSWER(인출 중)
        assertEquals(200, post("/api/study/contrasts", mapOf("contrast_id" to UUID.randomUUID().toString(), "topic" to TOPIC, "section_id" to alphaId,
            "verdict" to "SAME", "explanation" to null), cookie), "준비: 대조")
        assertFalse(history(cookie).any { it.contains("BEFORE-RETRIEVE-MARK") }, "인출 중의 기록 GET 에 그 전 대화가 있다")
        val during = chatKeeping(cookie, "DURING-RETRIEVE-MARK 인출 중에 물은 것")
        assertFalse(during.contains("BEFORE-RETRIEVE-MARK"), "인출 중의 모델 문맥에 그 전 대화가 실렸다")
        val duringHistory = history(cookie)
        assertTrue(duringHistory.any { it.contains("DURING-RETRIEVE-MARK") }, "인출 중의 대화가 쌓이지 않았다: $duringHistory")
        assertFalse(duringHistory.any { it.contains("BEFORE-RETRIEVE-MARK") })
        assertTrue(chatKeeping(cookie, "DURING-SECOND-MARK 인출 중 두 번째").contains("DURING-RETRIEVE-MARK"), "인출 중의 대화끼리 이어지지 않는다")

        // Q1 을 끝낸다 → 인출이 끝남
        val attemptId = UUID.randomUUID()
        assertEquals(200, post("/api/study/answers", mapOf("attempt_id" to attemptId.toString(), "topic" to TOPIC, "question" to "Q1",
            "answer" to RetrieveFixture.ANSWER_TEXT), cookie))
        assertEquals(200, post("/api/study/confirmations", mapOf("attempt_id" to attemptId.toString(), "elements" to listOf(true, true, true)), cookie))
        val after = history(cookie)
        assertTrue(after.any { it.contains("BEFORE-RETRIEVE-MARK") }, "인출이 끝났는데 옛 기록이 돌아오지 않았다: $after")
        assertFalse(after.any { it.contains("DURING-RETRIEVE-MARK") }, "인출 중의 대화가 옛 기록에 섞였다")
        val afterChat = chatKeeping(cookie, "AFTER-RETRIEVE-MARK 인출 뒤에 물은 것", alphaId)
        assertTrue(afterChat.contains("BEFORE-RETRIEVE-MARK"), "인출 뒤의 모델 문맥에 옛 기록이 없다")
        assertFalse(afterChat.contains("DURING-RETRIEVE-MARK"), "인출 뒤의 모델 문맥에 인출 중의 대화가 실렸다")
    }

    // ── 고침 3 의 1: 인출 국면의 키는 가린 범위마다 ─────

    private fun predictAndContrast(cookie: Cookie, order: Int) {
        val id = StudyFixture.sectionsOf()[order].id
        assertEquals(200, post("/api/study/predictions", mapOf("prediction_id" to UUID.randomUUID().toString(), "topic" to TOPIC, "section_id" to id,
            "prediction" to StudyFixture.PREDICTION), cookie), "준비: 차례 $order 예측")
        assertEquals(200, post("/api/study/contrasts", mapOf("contrast_id" to UUID.randomUUID().toString(), "topic" to TOPIC, "section_id" to id,
            "verdict" to "SAME", "explanation" to null), cookie), "준비: 차례 $order 대조")
    }

    private fun pass(cookie: Cookie, question: String, elements: Int) {
        val attemptId = UUID.randomUUID()
        assertEquals(200, post("/api/study/answers", mapOf("attempt_id" to attemptId.toString(), "topic" to TOPIC, "question" to question,
            "answer" to RetrieveFixture.ANSWER_TEXT), cookie), "준비: $question 의 답")
        assertEquals(200, post("/api/study/confirmations", mapOf("attempt_id" to attemptId.toString(), "elements" to List(elements) { true }), cookie),
            "준비: $question 의 확정")
    }

    @Test
    fun `절 인출 중의 대화는 통합 인출 때 기록 GET 과 모델 문맥에 없다 - 가린 범위마다 다른 키`() {
        val cookie = fakes.knownVisitor().first
        val alphaId = StudyFixture.sectionsOf()[ALPHA.order].id
        predictAndContrast(cookie, ALPHA.order)
        pass(cookie, "Q1", 3)
        predictAndContrast(cookie, RetrieveFixture.BRAVO.order)
        predictAndContrast(cookie, RetrieveFixture.CHARLIE.order)             // CHARLIE 의 Q2 인출 중 — CHARLIE 만 가린다
        val sectionPhase = chatKeeping(cookie, "SECTION-PHASE-MARK 절 C 인출 중에 물은 것", alphaId)
        assertTrue(sectionPhase.contains(ALPHA.bodyMark), "준비: 절 C 인출 중에는 ALPHA 의 글이 모델에 실린다")
        assertTrue(history(cookie).any { it.contains("SECTION-PHASE-MARK") }, "준비: 절 C 인출 중의 대화가 기록되지 않았다")

        pass(cookie, "Q2", 2)
        assertEquals(200, post("/api/study/connections", mapOf("connection_id" to UUID.randomUUID().toString(), "topic" to TOPIC,
            "texts" to listOf("CONNECTION-TEXT-MARK 두 모드와 인터럽트는 전환으로 이어진다")), cookie), "준비: 연결 쓰기")
        // 통합 퀴즈 Q3 ANSWER — 모든 네 단계 절을 가린다(다른 범위)
        assertFalse(history(cookie).any { it.contains("SECTION-PHASE-MARK") }, "통합 인출 중의 기록 GET 에 절 인출 때의 대화가 있다")
        val integrationPhase = chatKeeping(cookie, "INTEGRATION-PHASE-MARK 통합 인출 중에 물은 것")
        assertFalse(integrationPhase.contains(ALPHA.bodyMark), "준비: 통합 인출 중에는 ALPHA 의 글이 없다")
        assertFalse(integrationPhase.contains("SECTION-PHASE-MARK"), "통합 인출 중의 모델 문맥에 절 인출 때의 대화가 실렸다")
        assertTrue(history(cookie).any { it.contains("INTEGRATION-PHASE-MARK") }, "통합 인출 중의 대화가 쌓이지 않았다")

        val retrieveKeys = fakes.redis.lists.keys.filter { it.contains("retrieve:") }.toSet()
        assertEquals(2, retrieveKeys.size, "가린 범위마다 다른 키(표지 retrieve:<짧은 해시>)가 아니다: ${fakes.redis.lists.keys}")
    }
}
