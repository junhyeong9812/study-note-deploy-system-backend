package xyz.junproject.backend.chat

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.web.context.WebApplicationContext
import xyz.junproject.backend.content.SectionTestConfiguration
import xyz.junproject.backend.content.SectionTestFakes
import xyz.junproject.backend.content.SectionTestFakes.fakes
import xyz.junproject.backend.content.SectionTestFakes.sessionCookie
import xyz.junproject.backend.content.SectionTestFakes.systemOf
import xyz.junproject.backend.quiz.LanguagesQuizContent.CS
import xyz.junproject.backend.quiz.LanguagesQuizContent.DEEP_TOPIC
import xyz.junproject.backend.quiz.LanguagesQuizContent.ENDS_WITH_FILE_NAME
import xyz.junproject.backend.quiz.LanguagesQuizContent.LANGUAGES
import xyz.junproject.backend.quiz.LanguagesQuizContent.REJECTED
import xyz.junproject.backend.quiz.LanguagesQuizContent.underCs
import xyz.junproject.backend.quiz.opinion.SseReading
import xyz.junproject.backend.quiz.opinion.StreamedResponse
import xyz.junproject.backend.quiz.opinion.TopicAgentFakes
import xyz.junproject.backend.study.StudyFixture
import xyz.junproject.backend.study.StudyFixture.PARTS

/**
 * 학습 채팅(`study_topic`)의 세 길 — 채팅 · 주인의 단추 · 기록 — 이 언어 주제를 `cs` 와 같이 받고 같이 거절한다 —
 * 명세 study-note 저장소 `docs/cross-cutting/plans/2026-12-23/languages-in-path/requirement-spec.md` 2절의 불변식 1.
 * 실제 앱의 문맥(가짜 모델 · 가짜 글 저장소 · 메모리 Redis)에서 HTTP 로만 본다([StudyChatTest] 와 같은 문맥).
 */
@SpringBootTest(properties = [TopicAgentFakes.DATABASE_URL, TopicAgentFakes.DATABASE_USER, TopicAgentFakes.DATABASE_PASSWORD, TopicAgentFakes.REDIS_HEALTH_OFF])
@Import(SectionTestConfiguration::class)
class StudyChatLanguagesTopicTest {
    @Autowired private lateinit var context: WebApplicationContext
    private lateinit var mockMvc: MockMvc

    @BeforeEach
    fun prepare() {
        SectionTestFakes.reset()
        SectionTestFakes.install(StudyFixture.topicFiles(DEEP_TOPIC) + StudyFixture.topicFiles(underCs(DEEP_TOPIC)))
        mockMvc = MockMvcBuilders.webAppContextSetup(context).build()
    }

    private fun body(topic: String, question: String): ByteArray = SseReading.json.writeValueAsString(
        mapOf("doc_path" to "$topic/2-summary.md", "question" to question, "study_topic" to topic)).toByteArray(Charsets.UTF_8)

    private fun chat(topic: String, question: String = "이 절에서 무엇을 봐야 하나"): StreamedResponse =
        SseReading.send(mockMvc, MockMvcRequestBuilders.post("/api/chat").contentType(MediaType.APPLICATION_JSON)
            .accept(MediaType.TEXT_EVENT_STREAM).content(body(topic, question)).cookie(sessionCookie))

    private fun escalate(topic: String): MockHttpServletResponse =
        mockMvc.perform(MockMvcRequestBuilders.post("/api/chat/escalate").contentType(MediaType.APPLICATION_JSON)
            .content(body(topic, "이 절에서 무엇을 봐야 하나")).cookie(sessionCookie, TopicAgentFakes.ownerCookie)).andReturn().response

    private fun history(topic: String): MockHttpServletResponse =
        mockMvc.perform(MockMvcRequestBuilders.get("/api/chat/history").param("study_topic", topic).cookie(sessionCookie)).andReturn().response

    private fun assertOnlyOpenSections(text: String, what: String) {
        PARTS.take(2).forEach { assertTrue(text.contains(it.bodyMark), "($what) 열린 절의 ${it.bodyMark} 가 없다: ${text.take(1_500)}") }
        PARTS.drop(2).forEach { part ->
            listOf(part.titleMark, part.bodyMark).forEach { mark -> assertFalse(text.contains(mark), "($what) 닫힌 절의 $mark 가 실렸다: ${text.take(1_500)}") }
        }
    }

    @Test
    fun `채팅 - 언어 주제의 학습 채팅은 열린 절만 실은 cs 와 같은 메시지로 답한다`() {
        val systems = listOf(underCs(DEEP_TOPIC), DEEP_TOPIC).map { topic ->
            val response = chat(topic)
            assertEquals(200, response.status, "topic=$topic ${response.body}")
            assertTrue(response.has("done"), "topic=$topic 채팅이 done 으로 끝나지 않았다: ${response.body}")
            val system = systemOf(SectionTestFakes.lastMessages())
            assertOnlyOpenSections(system, topic)
            system.replace(topic, "TOPIC")
        }
        assertEquals(systems[0], systems[1], "언어 주제의 메시지가 cs 와 다르다")
    }

    @Test
    fun `주인의 단추 - 언어 주제의 프롬프트에도 열린 절만 실린다`() {
        listOf(underCs(DEEP_TOPIC), DEEP_TOPIC).forEach { topic ->
            val response = escalate(topic)
            assertEquals(200, response.status, "topic=$topic ${response.getContentAsString(Charsets.UTF_8)}")
            assertOnlyOpenSections(fakes.escalate.prompts.last(), topic)
        }
    }

    @Test
    fun `기록 - 언어 주제의 학습 채팅 기록이 그 주제로만 읽힌다`() {
        assertTrue(chat(DEEP_TOPIC, "LANG-CHAT-QUESTION-MARK 물은 것").has("done"), "준비: 언어 주제의 채팅이 끝나지 않았다")
        val waitUntil = System.currentTimeMillis() + 2_000       // 기록은 done 뒤에 쓴다
        while (System.currentTimeMillis() < waitUntil && fakes.redis.lists.values.sumOf { it.size } < 2) Thread.sleep(5)
        val languages = history(DEEP_TOPIC)
        assertEquals(200, languages.status, languages.getContentAsString(Charsets.UTF_8))
        assertTrue(languages.getContentAsString(Charsets.UTF_8).contains("LANG-CHAT-QUESTION-MARK"), languages.getContentAsString(Charsets.UTF_8))
        val cs = history(underCs(DEEP_TOPIC))
        assertEquals(200, cs.status)
        assertFalse(cs.getContentAsString(Charsets.UTF_8).contains("LANG-CHAT-QUESTION-MARK"), "같은 이름의 cs 주제에 언어의 기록이 섞였다")
    }

    @Test
    fun `cs 가 거절하는 꼴은 뿌리를 languages 로 바꿔도 채팅과 단추와 기록이 422 로 거절하고 모델을 부르지 않는다`() {
        val promptsBefore = fakes.escalate.prompts.size
        val wrong = (REJECTED + ENDS_WITH_FILE_NAME).flatMap { path ->
            listOf(CS, LANGUAGES).flatMap { root ->
                val topic = path.at(root)
                mapOf("채팅" to chat(topic).status, "단추" to escalate(topic).status, "기록" to history(topic).status)
                    .filterValues { it != 422 }.map { (site, status) -> "[$site · $root · ${path.what}] $status" }
            }
        }
        assertEquals(emptyList<String>(), wrong, "422 가 아닌 응답")
        assertEquals(0, fakes.chatStream.calls.get(), "거절된 요청이 모델을 불렀다")
        assertEquals(promptsBefore, fakes.escalate.prompts.size, "거절된 요청이 Claude 를 불렀다")
    }
}
