package xyz.junproject.backend.chat

import jakarta.servlet.http.Cookie
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.web.context.WebApplicationContext
import xyz.junproject.backend.chat.usecase.LlmUnreachable
import xyz.junproject.backend.content.SectionTestConfiguration
import xyz.junproject.backend.content.SectionTestFakes
import xyz.junproject.backend.content.SectionTestFakes.PREVIOUS_END_MARK
import xyz.junproject.backend.content.SectionTestFakes.SECTION_GUIDE_LINE
import xyz.junproject.backend.content.SectionTestFakes.SYSTEM_GUIDE
import xyz.junproject.backend.content.SectionTestFakes.codePoints
import xyz.junproject.backend.content.SectionTestFakes.fakes
import xyz.junproject.backend.content.SectionTestFakes.lastMessages
import xyz.junproject.backend.content.SectionTestFakes.messageCodePoints
import xyz.junproject.backend.content.SectionTestFakes.sessionCookie
import xyz.junproject.backend.content.SectionTestFakes.systemOf
import xyz.junproject.backend.content.domain.DocumentSections
import xyz.junproject.backend.progress.LogCapture
import xyz.junproject.backend.quiz.opinion.StreamedResponse
import xyz.junproject.backend.quiz.opinion.TopicAgentFakes
import java.net.ConnectException

/**
 * 절 단위 질의의 리뷰 반영(S1) — 계약 테스트(`ChatSectionBudgetTest`)가 덮지 않던 갈래:
 * 꼴이 틀린 `section_id` 의 로그 · 자동 넘김의 WARN 한 줄 · 글을 읽지 못할 때의 로그 · 절을 고른 요청의 몫의 차례 ·
 * 앞 절의 끝 · 작은 몫에서 고른 절의 첫 줄 · 진행 조각이 몫에 들지 않을 때 · 긴 제목의 자름 · 기록은 user 로 시작.
 * 실제 앱의 문맥에 같은 가짜들(`SectionTestConfiguration`)을 두고 HTTP 로 본다.
 */
@SpringBootTest(properties = [TopicAgentFakes.DATABASE_URL, TopicAgentFakes.DATABASE_USER, TopicAgentFakes.DATABASE_PASSWORD, TopicAgentFakes.REDIS_HEALTH_OFF])
@Import(SectionTestConfiguration::class)
class ChatSectionReviewTest {

    companion object {
        const val PATH = "cs/os/01-process/2-summary.md"
        const val COMPANION_PATH = "cs/os/02-thread/2-summary.md"
        const val QUESTION = "질문"
        const val UNKNOWN_SECTION_LOG = "chat section unknown"
    }

    @Autowired private lateinit var context: WebApplicationContext
    private lateinit var mockMvc: MockMvc
    private lateinit var logs: LogCapture

    @BeforeEach
    fun prepare() {
        SectionTestFakes.reset()
        logs = LogCapture()
        mockMvc = MockMvcBuilders.webAppContextSetup(context).build()
    }

    @AfterEach
    fun close() = logs.close()

    private fun idOf(document: String, title: String): String = DocumentSections.of(document).single { it.title == title }.id

    private fun chat(path: String = PATH, question: String = QUESTION, sectionId: Any? = SectionTestFakes.absent, companion: String? = null,
                     requestId: String? = null, extraCookies: Array<Cookie> = emptyArray()): StreamedResponse {
        val response = SectionTestFakes.chat(mockMvc, path, question, sessionCookie, *extraCookies,
            sectionId = sectionId, companionDocPath = companion, requestId = requestId)
        assertEquals(200, response.status, response.body)
        assertTrue(response.has("done"), "채팅이 done 으로 끝나지 않았다: ${response.body}")
        return response
    }

    private fun linesOf(requestId: String) = logs.lines.filter { it.contains("$requestId:") }

    // ── 로그 ──────────────────────────────────────────────

    @Test
    fun `꼴이 틀린 section_id 에는 WARN 이 없다`() {
        SectionTestFakes.install(mapOf(PATH to "# 글\n\n## 가\n\n본문\n"))
        listOf("", "x".repeat(10_000), "\u0000\n\r\t제어 글자", "../intro", "INTRO", "DEADBEEF", "deadbeef-0").forEachIndexed { index, value ->
            fakes.redis.clear()
            chat(sectionId = value, requestId = "req-malformed-$index")
            val warnings = linesOf("req-malformed-$index").filter { it.startsWith("WARN ") }
            assertTrue(warnings.isEmpty(), "(${value.take(20)}) 꼴이 틀린 값에 WARN 이 있다: $warnings")
        }
    }

    @Test
    fun `자동 넘김에서 모르는 절의 WARN 은 한 줄이다`() {
        SectionTestFakes.install(mapOf(PATH to "# 글\n\n## 가\n\n본문\n"))
        fakes.chatStream.behave = { _, _ -> throw LlmUnreachable(ConnectException("refused"), neverConnected = true) }
        val response = chat(sectionId = "deadbeef", requestId = "req-auto-unknown", extraCookies = arrayOf(TopicAgentFakes.ownerCookie))
        assertTrue(response.has("escalated"), "준비: 자동 넘김이 아니다: ${response.body}")
        assertEquals(1, linesOf("req-auto-unknown").count { it.contains(UNKNOWN_SECTION_LOG) }, "${linesOf("req-auto-unknown")}")
    }

    @Test
    fun `글을 읽지 못하면 절을 찾지 않고 모르는 절로 남기지 않는다`() {
        SectionTestFakes.install(mapOf(COMPANION_PATH to "# 다른 글\n"))   // PATH 는 저장소에 없다
        chat(sectionId = "intro", requestId = "req-unreadable")
        val lines = linesOf("req-unreadable")
        assertFalse(lines.any { it.contains(UNKNOWN_SECTION_LOG) }, "읽지 못한 글을 모르는 절로 남겼다: $lines")
        assertEquals(1, lines.count { it.contains("chat section not looked up: document unreadable") }, "$lines")
    }

    // ── 절을 고른 요청의 몫 ───────────────────────────────

    @Test
    fun `짧은 절과 진행 조각과 함께 보는 글의 합은 3400 이하이고 함께 보는 글은 진행 조각의 몫을 쓰지 않는다`() {
        val document = "# 글\n\n## 고른 절\n\nSECTION-FIRST-LINE 짧은 본문\n"
        SectionTestFakes.install(mapOf(PATH to document, COMPANION_PATH to "COMPANION-FIRST\n" + "ㅊ".repeat(15_000)))
        val fragment = "[학습자의 진행]\n" + "ㅍ".repeat(1_000)
        SectionTestFakes.learnerProgress.fragment = fragment
        chat(sectionId = idOf(document, "고른 절"), companion = COMPANION_PATH, extraCookies = arrayOf(SectionTestFakes.visitorCookie))
        val system = systemOf(lastMessages())
        assertTrue(system.contains(fragment), "진행 조각을 싣지 않았다")
        assertTrue(system.contains("COMPANION-FIRST"), "준비: 함께 보는 글이 실리지 않았다")
        val head = "$SYSTEM_GUIDE $SECTION_GUIDE_LINE\n\n[문서: $PATH — 지금 보는 절: 고른 절]\n"
        val documentShare = codePoints(system) - codePoints(head) - codePoints("[지금 보는 절: 고른 절]\n")
        assertTrue(system.startsWith(head), system.take(300))
        assertTrue(documentShare <= 3_400, "글의 몫(절 + 진행 조각 + 함께 보는 글)이 3400 을 넘는다: $documentShare")
    }

    @Test
    fun `앞 절의 끝에는 앞 절의 머리 줄이 없고 본문만 있다`() {
        val document = "# 글\n\n## 앞 절 PREV-HEAD\n\nPREV-BODY 짧은 본문\n\n## 뒤 절\n\n뒤 본문\n"
        SectionTestFakes.install(mapOf(PATH to document))
        chat(sectionId = idOf(document, "뒤 절"))
        val system = systemOf(lastMessages())
        val previous = system.substringAfter(PREVIOUS_END_MARK).substringBefore("[지금 보는 절:")
        assertTrue(previous.contains("PREV-BODY"), "앞 절의 본문이 없다: $previous")
        assertFalse(previous.contains("PREV-HEAD") || previous.contains("## "), "앞 절의 끝에 머리 줄이 있다: $previous")
    }

    @Test
    fun `질문이 길어 몫이 작아도 고른 절의 첫 줄이 남는다`() {
        val longPath = "cs/" + "p".repeat(900) + "/2-summary.md"
        val document = "# 글\n\n" + (1..40).joinToString("") { "## 목차 제목 번호 %02d 입니다\n\n본문\n\n".format(it) } +
            "## 앞 절\n\n" + "ㅁ".repeat(800) + "\n\n## 고른 절\n\nSECTION-FIRST-LINE\n" + "다".repeat(3_000) + "\n"
        SectionTestFakes.install(mapOf(longPath to document))
        chat(path = longPath, question = "q".repeat(2_000), sectionId = idOf(document, "고른 절"))
        val messages = lastMessages()
        assertTrue(systemOf(messages).contains("SECTION-FIRST-LINE"), "몫이 작을 때 고른 절의 첫 줄을 잃었다")
        assertTrue(messageCodePoints(messages) <= 4_000, "${messageCodePoints(messages)}")
    }

    // ── 절을 고르지 않은 요청 ─────────────────────────────

    @Test
    fun `절을 고르지 않은 요청에서 진행 조각이 몫에 들지 않으면 싣지 않는다`() {
        val longPath = "cs/" + "p".repeat(700) + "/2-summary.md"
        SectionTestFakes.install(mapOf(longPath to "DOC-FIRST-LINE\n" + "가".repeat(5_000)))
        SectionTestFakes.learnerProgress.fragment = "[학습자의 진행]\n" + "ㅍ".repeat(1_480)
        chat(path = longPath, question = "q".repeat(2_000), extraCookies = arrayOf(SectionTestFakes.visitorCookie))
        val messages = lastMessages()
        assertFalse(systemOf(messages).contains("[학습자의 진행]"), "몫에 들지 않는 진행 조각을 실었다")
        assertTrue(systemOf(messages).contains("DOC-FIRST-LINE"), "글의 머리가 없다")
        assertTrue(messageCodePoints(messages) <= 4_000, "${messageCodePoints(messages)}")
    }

    // ── 긴 제목 ───────────────────────────────────────────

    @Test
    fun `표지에 싣는 절의 제목은 앞 100 코드 포인트까지이고 메시지와 프롬프트가 상한을 지킨다`() {
        val title = "제".repeat(5_000)
        val document = "# 글\n\n## $title\n\n본문 TITLED-BODY\n\n## 다음\n\n다음 본문\n"
        SectionTestFakes.install(mapOf(PATH to document))
        SectionTestFakes.putHistory(PATH, (1..10).map { "H$it-" + "나".repeat(600) })
        val id = idOf(document, title)
        val shortTitle = "제".repeat(100) + "…"
        chat(sectionId = id)
        val messages = lastMessages()
        val system = systemOf(messages)
        assertTrue(messageCodePoints(messages) <= 4_000, "제목이 길 때 메시지가 4000 을 넘는다: ${messageCodePoints(messages)}")
        assertTrue(system.contains("[문서: $PATH — 지금 보는 절: $shortTitle]"), "문서 머리의 제목을 자르지 않았다")
        assertTrue(system.contains("[지금 보는 절: $shortTitle]\n"), "지금 보는 절의 표지의 제목을 자르지 않았다")
        // 절의 글은 머리 줄을 포함한 원문이라 5,000 자 머리 줄이 글의 몫을 채운다 — 절의 머리가 실리고 뒤는 자름 표지
        assertTrue(system.contains("[지금 보는 절: $shortTitle]\n## 제제제"), "고른 절의 머리 줄이 없다")
        assertTrue(system.contains(SectionTestFakes.SECTION_CUT_NOTICE), "넘치는 절에 자름 표지가 없다")

        val button = SectionTestFakes.escalate(mockMvc, PATH, QUESTION, sessionCookie, TopicAgentFakes.ownerCookie, sectionId = id)
        assertEquals(200, button.status, button.contentAsString)
        assertTrue(fakes.escalate.prompts.last().contains("[지금 보는 절: $shortTitle]\n"), "Claude 프롬프트의 제목을 자르지 않았다")
    }

    // ── 기록은 user 로 시작 ───────────────────────────────

    @Test
    fun `예산에 맞춰 자른 기록의 맨 앞이 답이면 그 항목만 빠지고 기록은 질문으로 시작한다`() {
        // 긴 글이 몫을 다 쓰면 기록에 남는 몫은 500 안팎 — 큰 질문 S1 은 들지 않고 S2(답) · S3 · S4 가 든다
        SectionTestFakes.install(mapOf(PATH to "DOC-FIRST-LINE\n" + "가".repeat(15_000)))
        SectionTestFakes.putHistory(PATH, listOf("S1-" + "나".repeat(590), "S2-짧은 답", "S3-짧은 질문", "S4-짧은 답"))
        chat()
        val history = lastMessages().drop(1).dropLast(1)
        assertEquals(listOf("user", "assistant"), history.map { it["role"] }, "기록이 질문으로 시작하지 않는다: $history")
        assertEquals(listOf("S3-짧은 질문", "S4-짧은 답"), history.map { it["content"] }, "맨 앞의 답 말고 다른 항목이 빠졌거나 이어지지 않는다")
    }
}
