package xyz.junproject.backend.history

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
import org.springframework.http.MediaType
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
import xyz.junproject.backend.history.HistoryContent.BIRTH
import xyz.junproject.backend.owner.usecase.OwnerJudge
import xyz.junproject.backend.progress.domain.Grade
import xyz.junproject.backend.progress.usecase.ProgressRecords
import xyz.junproject.backend.progress.usecase.StudyProgressService
import xyz.junproject.backend.quiz.opinion.SseReading
import xyz.junproject.backend.quiz.opinion.StreamedResponse
import xyz.junproject.backend.quiz.opinion.TopicAgentFakes
import xyz.junproject.backend.shared.infra.RequestLog
import java.time.Clock
import java.time.Instant
import java.util.UUID

/**
 * 변천사 주제에는 학습자 진행 조각이 붙지 않는다(없는 글 `…/2-summary.md` 로 꾸며 불러도) · 읽는 화면의 채팅은 지금과 같다 — 명세 「task 02 의 계약 (확정)」 backend 2 의 끝: "학습자 진행 조각은 단계 학습에서 온 채팅 요청에만 붙는다
 * (연 글이 `post.md` 라는 것만으로 붙이지 않는다)". 변천사 편이 quiz 가 되고 방문자가 그 편을 풀었어도, 단계 학습 표시(`study_topic`) 없이
 * 편의 `post.md` 를 연 위키 채팅 · 주인의 단추 프롬프트에는 `[학습자의 진행]` 조각이 없다. 대조: 같은 방문자의 cs 정리 글 채팅에는 붙는다.
 * 실제 앱의 문맥(실제 설정 `learning-paths.json` — history 묶음의 rust 갈래)과 가짜 로컬 모델이 받은 메시지(`ChatLearnerProgressTest` 와 같은 틀).
 */
@SpringBootTest(properties = [TopicAgentFakes.DATABASE_URL, TopicAgentFakes.DATABASE_USER, TopicAgentFakes.DATABASE_PASSWORD, TopicAgentFakes.REDIS_HEALTH_OFF])
@Import(HistoryReadingChatProgressTest.Fakes::class)
@DirtiesContext
class HistoryReadingChatProgressTest {

    companion object {
        val NOW: Instant = Instant.parse("2026-12-10T03:00:00Z")
        val fakes = TopicAgentFakes(NOW)
        const val CS_TOPIC = "cs/os/02-beta"
        const val CS_SUMMARY = "$CS_TOPIC/2-summary.md"
        const val POST = "$BIRTH/post.md"
        const val SESSION = "123e4567-e89b-12d3-a456-426614174000"
        const val MARK = "[학습자의 진행]"
        const val HISTORY_WRONG_ANSWER = "HISTORY-MY-WRONG-ANSWER-MARK 내가 쓴 틀린 답"
        const val CS_WRONG_ANSWER = "CS-MY-WRONG-ANSWER-MARK 내가 쓴 틀린 답"
    }

    @TestConfiguration(proxyBeanMethods = false)
    class Fakes {
        @Bean @Primary fun historyChatTestNotes(): NoteSourcePort = fakes.gateableNotes
        @Bean @Primary fun historyChatTestTree(): TreeService = fakes.tree
        @Bean @Primary fun historyChatTestRequestLog(): RequestLog = fakes.requestLog
        @Bean @Primary fun historyChatTestRecords(): ProgressRecords = fakes.records
        @Bean @Primary fun historyChatTestProgress(): StudyProgressService = StudyProgressService(fakes.records, fakes.clock, fakes.requestLog)
        @Bean @Primary fun historyChatTestClock(): Clock = fakes.clock
        @Bean @Primary fun historyChatTestRedis(): StringRedisTemplate = fakes.redis.redis
        @Bean @Primary fun historyChatTestChatStream(): ChatStreamPort = fakes.chatStream
        @Bean @Primary fun historyChatTestEscalate(): EscalatePort = fakes.escalate
        @Bean @Primary fun historyChatTestVisitorQuota(): VisitorQuotaPort = fakes.visitorQuota
        @Bean @Primary fun historyChatTestOwnerJudge(): OwnerJudge = fakes.ownerJudge
    }

    @Autowired private lateinit var context: WebApplicationContext
    private lateinit var mockMvc: MockMvc
    private lateinit var sha: String

    @BeforeEach
    fun prepare() {
        fakes.reset()
        sha = (UUID.randomUUID().toString() + UUID.randomUUID().toString()).replace("-", "").take(40)
        val files = HistoryContent.episode(BIRTH) + mapOf(
            "$CS_TOPIC/1-question.md" to HistoryContent.csQuestions(CS_TOPIC),
            CS_SUMMARY to HistoryContent.csSummary(CS_TOPIC),
            "$CS_TOPIC/3-answer.md" to HistoryContent.csAnswers(CS_TOPIC),
        )
        val notes = fakes.notes
        notes.current.clear(); notes.history.clear(); notes.reads.clear(); notes.readsAt.clear()
        notes.head = sha
        files.forEach { (path, text) -> notes.history[sha to path] = text; notes.current[path] = text }
        fakes.tree.rebuild("history-chat-test", sha)
        mockMvc = MockMvcBuilders.webAppContextSetup(context).build()
    }

    @AfterEach
    fun close() = fakes.gateableNotes.open()

    private fun hashOf(topic: String, number: Int): String =
        HistoryContent.hashOf(fakes.notes.history.getValue(sha to "$topic/1-question.md"), fakes.notes.history.getValue(sha to "$topic/3-answer.md"), number)

    private fun visitorWithProgress(): Cookie {
        val (cookie, visitor) = fakes.knownVisitor()
        fakes.putAttempt(visitor, BIRTH, 1, HISTORY_WRONG_ANSWER, sha, hashOf(BIRTH, 1), grade = Grade.WRONG)
        fakes.putAttempt(visitor, BIRTH, 2, "HISTORY-CORRECT", sha, hashOf(BIRTH, 2), grade = Grade.CORRECT)
        fakes.putAttempt(visitor, CS_TOPIC, 1, CS_WRONG_ANSWER, sha, hashOf(CS_TOPIC, 1), grade = Grade.WRONG)
        return cookie
    }

    private fun chat(docPath: String, vararg cookies: Cookie): StreamedResponse =
        SseReading.send(mockMvc, SseReading.chatRequest(docPath, "질문", *cookies))

    private fun lastSystem(): String =
        fakes.chatStream.messageLists.last().filter { it["role"] == "system" }.joinToString("\n") { it["content"].orEmpty() }

    private fun assertDone(response: StreamedResponse) {
        assertEquals(200, response.status, response.body)
        assertTrue(response.has("done"), "채팅이 done 으로 끝나지 않았다: ${response.body}")
    }

    @Test
    fun `변천사 편의 post 를 연 위키 채팅에는 그 편을 푼 방문자여도 학습자의 진행 조각이 붙지 않는다`() {
        val cookie = visitorWithProgress()
        assertDone(chat(POST, Cookie("chat_session", SESSION), cookie))
        val system = lastSystem()
        assertTrue(system.contains("POST-INTRO-BODY-MARK"), "준비: post.md 의 글이 문서로 실리지 않았다: $system")
        assertFalse(system.contains(MARK), "읽는 화면의 채팅에 진행 조각이 붙었다: $system")
        assertFalse(system.contains(HISTORY_WRONG_ANSWER), "읽는 화면의 채팅에 방문자의 답이 실렸다: $system")
        // 쿠키 없는 같은 요청과 system 이 같다(지금과 같다)
        assertDone(chat(POST, Cookie("chat_session", SESSION)))
        assertEquals(lastSystem(), system, "방문자 쿠키가 있다는 것만으로 읽는 화면의 채팅이 바뀌었다")
        // 대조 — 같은 방문자의 cs 정리 글 채팅에는 붙는다(기능이 꺼져 있어서가 아니다)
        assertDone(chat(CS_SUMMARY, Cookie("chat_session", SESSION), cookie))
        assertTrue(lastSystem().contains(MARK) && lastSystem().contains(CS_WRONG_ANSWER), "대조: cs 정리 글의 채팅에 진행 조각이 없다: ${lastSystem()}")
    }

    @Test
    fun `없는 글 2-summary 로 꾸며 부른 변천사 편의 위키 채팅에도 진행 조각과 숨긴 질문 글이 없다`() {
        val cookie = visitorWithProgress()
        assertDone(chat("$BIRTH/2-summary.md", Cookie("chat_session", SESSION), cookie))
        val everything = fakes.chatStream.messageLists.last().joinToString("\n") { it["content"].orEmpty() }
        assertFalse(everything.contains(MARK), "꾸민 2-summary 경로의 채팅에 history 편의 진행 조각이 붙었다: $everything")
        assertFalse(everything.contains(HistoryContent.QUESTION_SECRET), "숨긴 질문 글의 문장이 모델에 가는 메시지에 실렸다: $everything")
        assertFalse(everything.contains(HISTORY_WRONG_ANSWER), "방문자의 답이 실렸다: $everything")
        // 대조 — 같은 방문자의 cs 정리 글 채팅에는 지금처럼 붙는다
        assertDone(chat(CS_SUMMARY, Cookie("chat_session", SESSION), cookie))
        assertTrue(lastSystem().contains(MARK) && lastSystem().contains(CS_WRONG_ANSWER), "대조: cs 정리 글의 채팅에 진행 조각이 없다: ${lastSystem()}")
    }

    @Test
    fun `변천사 편의 post 로 넘긴 주인의 단추 프롬프트에도 학습자의 진행 조각이 없다`() {
        val cookie = visitorWithProgress()
        val response = mockMvc.perform(MockMvcRequestBuilders.post("/api/chat/escalate").contentType(MediaType.APPLICATION_JSON)
            .content("""{"doc_path":"$POST","question":"질문"}""".toByteArray(Charsets.UTF_8))
            .cookie(Cookie("chat_session", SESSION), TopicAgentFakes.ownerCookie, cookie)).andReturn().response
        assertEquals(200, response.status, response.getContentAsString(Charsets.UTF_8))
        val prompt = fakes.escalate.prompts.last()
        assertTrue(prompt.contains("POST-INTRO-BODY-MARK"), "준비: post.md 의 글이 프롬프트에 없다: $prompt")
        assertFalse(prompt.contains(MARK) || prompt.contains(HISTORY_WRONG_ANSWER), "읽는 화면의 단추 프롬프트에 진행 조각이 붙었다: $prompt")
    }
}
