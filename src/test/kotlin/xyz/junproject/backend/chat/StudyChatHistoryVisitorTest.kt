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
import xyz.junproject.backend.chat.usecase.LlmUnreachable
import xyz.junproject.backend.content.SectionTestConfiguration
import xyz.junproject.backend.content.SectionTestFakes
import xyz.junproject.backend.content.SectionTestFakes.SESSION
import xyz.junproject.backend.content.SectionTestFakes.fakes
import xyz.junproject.backend.content.SectionTestFakes.sessionCookie
import xyz.junproject.backend.content.SectionTestFakes.systemOf
import xyz.junproject.backend.progress.LogCapture
import xyz.junproject.backend.quiz.opinion.ScriptedChatStream
import xyz.junproject.backend.quiz.opinion.SseReading
import xyz.junproject.backend.quiz.opinion.StreamedResponse
import xyz.junproject.backend.quiz.opinion.TopicAgentFakes
import xyz.junproject.backend.study.StudyFixture
import xyz.junproject.backend.study.StudyFixture.ALPHA
import java.net.ConnectException
import java.util.UUID

/**
 * 학습 채팅의 기록 — 명세 "조각 3a 의 계약 — 고침 3"의 1(듀얼 리뷰 루프 2회차 · 리뷰어 탐침 `ReviewR2HistoryProbeTest` 와 고장 내기 MB1 · MB3 · MB4 를 옮김).
 * - 키 = `chat:{session}:study:{topic}/{판}/{방문자}` — 방문자 = 상태를 계산한 방문자의 번호(쿠키 없음 · 모르는 토큰 · 지운 방문자 = `anon`).
 * - 물러선 상태(꼴 어긋남 · 질문 파일 없음 · 콘텐츠 읽기 장애 · DB 실패)에서는 기록을 싣지도 쓰지도 않고 기록 GET 은 빈 목록.
 * - 판은 상태를 계산한 그 글로 — 학습 콘텐츠가 없으면 판 없음(기록 없음 · 위키의 키에도 쓰지 않는다).
 * - 고른 열린 절의 예측은 몫에 다 들어도 앞 1,000 코드 포인트만(넘으면 자름 표지).
 */
@SpringBootTest(properties = [TopicAgentFakes.DATABASE_URL, TopicAgentFakes.DATABASE_USER, TopicAgentFakes.DATABASE_PASSWORD, TopicAgentFakes.REDIS_HEALTH_OFF])
@Import(SectionTestConfiguration::class)
class StudyChatHistoryVisitorTest {
    companion object {
        const val TOPIC = StudyFixture.TOPIC
        val SUMMARY_PATH = "$TOPIC/2-summary.md"
        val STUDY_PATH = "$TOPIC/4-study.md"
        val WIKI_KEY = "chat:$SESSION:$SUMMARY_PATH"
        const val PREDICTION_MARK = "[학습자의 예측]"
        const val PREDICTION_CUT_NOTICE = "(예측이 길어 뒤는 싣지 못했다)"
        /** 열린 ALPHA 를 두고 받은 답 — ALPHA 의 본문을 인용한다 */
        val QUOTING_ANSWER = "ANSWER-QUOTE-MARK ${ALPHA.bodyMark} 첫 절의 글을 인용한 답"
    }

    @Autowired private lateinit var context: WebApplicationContext
    private lateinit var mockMvc: MockMvc
    private lateinit var logs: LogCapture

    @BeforeEach
    fun prepare() {
        SectionTestFakes.reset()
        SectionTestFakes.install(StudyFixture.allFiles())
        logs = LogCapture()
        mockMvc = MockMvcBuilders.webAppContextSetup(context).build()
    }

    @AfterEach
    fun close() = logs.close()

    // ── 부르기 ──────────────────────────────────────────

    private fun body(question: String, sectionId: String?): ByteArray {
        val body = linkedMapOf<String, Any?>("doc_path" to SUMMARY_PATH, "question" to question, "study_topic" to TOPIC)
        if (sectionId != null) body["section_id"] = sectionId
        return SseReading.json.writeValueAsBytes(body)
    }

    private fun storedItems() = fakes.redis.lists.values.sumOf { it.size }

    /** 학습 채팅 — done 이면 기록 두 줄을 기다린다([expectWrite] 가 거짓이면 기다리지 않는다) */
    private fun chat(vararg cookies: Cookie, question: String = "질문", sectionId: String? = null, expectWrite: Boolean = true): StreamedResponse {
        val before = storedItems()
        val response = SseReading.send(mockMvc, MockMvcRequestBuilders.post("/api/chat").contentType(MediaType.APPLICATION_JSON)
            .accept(MediaType.TEXT_EVENT_STREAM).content(body(question, sectionId)).cookie(sessionCookie, *cookies))
        assertTrue(response.has("done"), "채팅이 done 으로 끝나지 않았다: ${response.body}")
        if (expectWrite) {
            val waitUntil = System.currentTimeMillis() + 2_000
            while (System.currentTimeMillis() < waitUntil && storedItems() < before + 2) Thread.sleep(5)
        } else Thread.sleep(200)        // 쓰면 안 되는 채팅 — done 뒤의 늦은 쓰기를 잠깐 기다린다
        return response
    }

    private fun lastAll(): String = SectionTestFakes.lastMessages().joinToString("\n") { it["content"].orEmpty() }

    private fun buttonPrompt(vararg cookies: Cookie): String {
        val before = fakes.escalate.prompts.size
        val response = mockMvc.perform(MockMvcRequestBuilders.post("/api/chat/escalate").contentType(MediaType.APPLICATION_JSON)
            .content(body("단추 질문", null)).cookie(sessionCookie, TopicAgentFakes.ownerCookie, *cookies)).andReturn().response
        assertEquals(200, response.status, "단추: ${response.getContentAsString(Charsets.UTF_8)}")
        assertEquals(before + 1, fakes.escalate.prompts.size)
        return fakes.escalate.prompts.last()
    }

    private fun autoPrompt(vararg cookies: Cookie): String {
        fakes.chatStream.behave = { _, _ -> throw LlmUnreachable(ConnectException("refused"), neverConnected = true) }
        try {
            val before = fakes.escalate.prompts.size
            val response = SseReading.send(mockMvc, MockMvcRequestBuilders.post("/api/chat").contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.TEXT_EVENT_STREAM).content(body("자동 넘김 질문", null)).cookie(sessionCookie, TopicAgentFakes.ownerCookie, *cookies))
            assertTrue(response.has("escalated"), "자동 넘김이 일어나지 않았다: ${response.body}")
            assertEquals(before + 1, fakes.escalate.prompts.size)
            return fakes.escalate.prompts.last()
        } finally {
            fakes.chatStream.behave = ScriptedChatStream.answering(ScriptedChatStream.DEFAULT_ANSWER)
        }
    }

    /** `GET /api/chat/history?study_topic=` 의 메시지 글들 */
    @Suppress("UNCHECKED_CAST")
    private fun history(vararg cookies: Cookie): List<String> {
        val response = mockMvc.perform(MockMvcRequestBuilders.get("/api/chat/history").param("study_topic", TOPIC).cookie(sessionCookie, *cookies)).andReturn().response
        assertEquals(200, response.status, "기록 읽기: ${response.getContentAsString(Charsets.UTF_8)}")
        return (SseReading.data(response)["messages"] as List<Map<String, Any?>>).map { it["content"].toString() }
    }

    private fun post(path: String, body: Map<String, Any?>, cookie: Cookie) = assertEquals(200,
        mockMvc.perform(MockMvcRequestBuilders.post(path).contentType(MediaType.APPLICATION_JSON).content(SseReading.json.writeValueAsString(body))
            .cookie(cookie)).andReturn().response.status, "준비: $path 가 저장되지 않았다")

    private fun predict(cookie: Cookie, text: String = StudyFixture.PREDICTION) = post("/api/study/predictions", mapOf("prediction_id" to UUID.randomUUID().toString(),
        "topic" to TOPIC, "section_id" to StudyFixture.sectionsOf()[ALPHA.order].id, "prediction" to text), cookie)

    private fun contrast(cookie: Cookie) = post("/api/study/contrasts", mapOf("contrast_id" to UUID.randomUUID().toString(), "topic" to TOPIC,
        "section_id" to StudyFixture.sectionsOf()[ALPHA.order].id, "verdict" to "SAME", "explanation" to null), cookie)

    private fun key(visitor: String) = StudyFixture.studyHistoryKey(SESSION, TOPIC, StudyFixture.SUMMARY, StudyFixture.STUDY, visitor)

    // ── 1. 방문자마다의 기록 ─────────────────────────────

    @Test
    fun `학습 채팅의 기록 키에는 방문자를 달고 같은 세션이라도 다른 방문자의 기록은 싣지도 보이지도 않는다`() {
        val (first, firstVisitor) = fakes.knownVisitor()
        val (second, secondVisitor) = fakes.knownVisitor()
        chat(first, question = "FIRST-VISITOR-QUESTION-MARK 처음 방문자의 질문")
        assertEquals(2, fakes.redis.lists[key(firstVisitor.id.toString())]?.size, "방문자의 키(${key(firstVisitor.id.toString())})에 없다: ${fakes.redis.lists.keys}")

        chat(second, question = "SECOND-VISITOR-QUESTION-MARK 둘째 방문자의 질문")
        // 둘째 방문자의 대화는 둘째의 키에만 있고 첫째의 키에는 없다(단추를 부르기 전 — 단추의 답도 그 요청의 키에 쓰인다)
        assertEquals(2, fakes.redis.lists[key(secondVisitor.id.toString())]?.size, "둘째 방문자의 키에 없다")
        assertEquals(2, fakes.redis.lists[key(firstVisitor.id.toString())]?.size, "둘째 방문자의 대화가 첫째의 키에 들었다")
        assertFalse(fakes.redis.lists.getValue(key(firstVisitor.id.toString())).any { it.contains("SECOND-VISITOR-QUESTION-MARK") }, "첫째의 키에 둘째의 질문이 있다")
        assertFalse(lastAll().contains("FIRST-VISITOR-QUESTION-MARK"), "같은 세션의 다른 방문자 기록이 로컬 메시지에 실렸다")
        assertFalse(buttonPrompt(second).contains("FIRST-VISITOR-QUESTION-MARK"), "다른 방문자의 기록이 단추 프롬프트에 실렸다")
        assertFalse(history(second).any { it.contains("FIRST-VISITOR-QUESTION-MARK") }, "다른 방문자의 기록이 기록 응답에 있다")
        assertTrue(history(first).any { it.contains("FIRST-VISITOR-QUESTION-MARK") }, "자기 기록이 기록 응답에 없다")
    }

    @Test
    fun `쿠키 없음과 모르는 토큰은 anon 의 기록을 함께 쓰고 아는 방문자의 기록과 섞이지 않는다`() {
        val (known, _) = fakes.knownVisitor()
        chat(known, question = "KNOWN-QUESTION-MARK 아는 방문자의 질문")
        chat(question = "ANON-QUESTION-MARK 쿠키 없이 물은 것")
        assertEquals(2, fakes.redis.lists[key(StudyFixture.ANONYMOUS)]?.size, "쿠키 없는 기록이 anon 의 키에 없다: ${fakes.redis.lists.keys}")
        assertFalse(lastAll().contains("KNOWN-QUESTION-MARK"), "쿠키 없는 채팅에 아는 방문자의 기록이 실렸다")

        val unknown = Cookie(TopicAgentFakes.VISITOR_COOKIE, "U".repeat(43))
        chat(unknown, question = "모르는 토큰의 질문")
        assertTrue(lastAll().contains("ANON-QUESTION-MARK"), "모르는 토큰이 anon 의 기록을 쓰지 않는다")
        assertFalse(lastAll().contains("KNOWN-QUESTION-MARK"), "모르는 토큰의 채팅에 아는 방문자의 기록이 실렸다")
        assertFalse(history(unknown).any { it.contains("KNOWN-QUESTION-MARK") })
    }

    // ── 1. 물러선 상태 ───────────────────────────────────

    @Test
    fun `물러선 상태에서는 앞선 대화가 로컬 메시지와 단추와 자동 넘김과 기록 응답에 없고 그 상태의 대화는 저장되지 않는다`() {
        val cookie = fakes.knownVisitor().first
        predict(cookie)
        contrast(cookie)                                       // ALPHA 가 열린 절
        fakes.chatStream.behave = ScriptedChatStream.answering(QUOTING_ANSWER)
        chat(cookie, question = "OPEN-QUESTION-MARK 열린 첫 절에 대해", sectionId = StudyFixture.sectionsOf()[ALPHA.order].id)
        fakes.chatStream.behave = ScriptedChatStream.answering(ScriptedChatStream.DEFAULT_ANSWER)
        assertTrue(history(cookie).any { it.contains("ANSWER-QUOTE-MARK") }, "준비: 열린 절의 대화가 기록되지 않았다")

        val branches = linkedMapOf<String, () -> Unit>(
            "DB 실패" to { fakes.records.failingAll = true },
            "질문 파일 없음" to { SectionTestFakes.install(StudyFixture.allFiles() - "$TOPIC/1-question.md") },
            "꼴 어긋남" to { SectionTestFakes.install(StudyFixture.allFiles() + (STUDY_PATH to StudyFixture.malformedStudy(TOPIC))) },
            "콘텐츠 읽기 장애" to { fakes.notes.failingPaths += STUDY_PATH; fakes.notes.current.remove(STUDY_PATH) },
        )
        for ((branch, enter) in branches) {
            enter()
            try {
                val before = storedItems()
                chat(cookie, question = "RETREAT-QUESTION-MARK $branch 에서 물은 것", expectWrite = false)
                val local = lastAll()
                listOf("ANSWER-QUOTE-MARK", "OPEN-QUESTION-MARK", ALPHA.bodyMark).forEach { mark ->
                    assertFalse(local.contains(mark), "($branch) 앞선 대화($mark)가 로컬 메시지에 실렸다")
                }
                assertEquals(before, storedItems(), "($branch) 물러선 상태의 대화를 저장했다")
                listOf("단추" to buttonPrompt(cookie), "자동 넘김" to autoPrompt(cookie)).forEach { (what, prompt) ->
                    listOf("ANSWER-QUOTE-MARK", "OPEN-QUESTION-MARK", ALPHA.bodyMark).forEach { mark ->
                        assertFalse(prompt.contains(mark), "($branch) 앞선 대화($mark)가 $what 프롬프트에 실렸다")
                    }
                }
                assertEquals(emptyList<String>(), history(cookie), "($branch) 물러선 상태의 기록 응답이 빈 목록이 아니다")
            } finally {
                fakes.records.failingAll = false
                SectionTestFakes.install(StudyFixture.allFiles())
            }
        }
        // 되돌리면 앞선 대화가 그대로 있고 물러선 상태의 대화는 없다
        val restored = history(cookie)
        assertTrue(restored.any { it.contains("ANSWER-QUOTE-MARK") }, "물러선 동안 앞선 대화를 지웠다")
        assertFalse(restored.any { it.contains("RETREAT-QUESTION-MARK") }, "물러선 상태의 대화가 남았다")
    }

    // ── 1. 판이 없으면 기록이 없다(MB3 · MB4) ────────────

    @Test
    fun `학습 콘텐츠가 없으면 판이 없어 기록 응답이 빈 목록이고 채팅도 어디에도 쓰지 않는다`() {
        val cookie = fakes.knownVisitor().first
        SectionTestFakes.install(StudyFixture.allFiles() - STUDY_PATH)
        chat(cookie, question = "NO-STUDY-QUESTION-MARK 콘텐츠 없이 물은 것", expectWrite = false)
        assertFalse(fakes.redis.lists.values.any { list -> list.any { it.contains("NO-STUDY-QUESTION-MARK") } },
            "판이 없는데 기록을 썼다: ${fakes.redis.lists.keys}")
        assertEquals(emptyList<String>(), history(cookie), "판이 없는데 기록 응답이 비지 않았다")
        chat(cookie, question = "다음 질문", expectWrite = false)
        assertFalse(lastAll().contains("NO-STUDY-QUESTION-MARK"), "판이 없는 채팅이 앞의 대화를 실었다")
    }

    @Test
    fun `판을 모를 때 학습 채팅은 위키의 기록 키에 쓰지 않는다`() {
        val cookie = fakes.knownVisitor().first
        SectionTestFakes.install(StudyFixture.allFiles() - STUDY_PATH)
        chat(cookie, question = "UNKNOWN-VERSION-MARK 콘텐츠가 없을 때", expectWrite = false)
        SectionTestFakes.install(StudyFixture.allFiles())
        fakes.notes.current.remove(SUMMARY_PATH); fakes.notes.failingPaths += SUMMARY_PATH
        chat(cookie, question = "UNREADABLE-SUMMARY-MARK 정리 글을 읽지 못할 때", expectWrite = false)
        val wiki = fakes.redis.lists[WIKI_KEY].orEmpty()
        listOf("UNKNOWN-VERSION-MARK", "UNREADABLE-SUMMARY-MARK").forEach { mark ->
            assertFalse(wiki.any { it.contains(mark) }, "학습 채팅이 위키의 키($WIKI_KEY)에 썼다($mark)")
        }
    }

    // ── 예측은 앞 1,000 만(MB1) ──────────────────────────

    @Test
    fun `1000 코드 포인트를 넘는 예측은 몫에 다 들어도 앞 1000 만 싣고 자름 표지를 붙이며 1000 이하는 표지 없이 다 싣는다`() {
        val alphaId = StudyFixture.sectionsOf()[ALPHA.order].id
        val emoji = "😀"
        for ((prediction, cut) in listOf("PRED-START " + emoji.repeat(1_489) to true, "PRED-START " + emoji.repeat(989) to false)) {
            val cookie = fakes.knownVisitor().first
            predict(cookie, prediction)
            contrast(cookie)
            fakes.redis.clear()
            chat(cookie, question = "짧은 질문", sectionId = alphaId)
            val system = systemOf(SectionTestFakes.lastMessages())
            val loaded = system.codePoints().filter { it == emoji.codePointAt(0) }.count().toInt()
            val what = "예측 ${prediction.codePointCount(0, prediction.length)} 코드 포인트"
            assertTrue(system.contains(PREDICTION_MARK) && system.contains("PRED-START"), "($what) 예측이 없다")
            if (cut) {
                assertTrue(system.contains(PREDICTION_CUT_NOTICE), "($what) 1000 을 넘는 예측에 자름 표지가 없다")
                assertTrue(loaded <= 1_000 - "PRED-START ".length, "($what) 앞 1000 보다 많이 실었다: 짝 글자 $loaded")
                assertTrue(loaded >= 900, "($what) 몫이 넉넉한데 너무 적게 실었다: $loaded")
            } else {
                assertFalse(system.contains(PREDICTION_CUT_NOTICE), "($what) 1000 이하인데 자름 표지가 있다")
                assertEquals(989, loaded, "($what) 1000 이하의 예측을 다 싣지 않았다")
            }
        }
    }
}
