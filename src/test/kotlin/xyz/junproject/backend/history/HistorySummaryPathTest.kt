package xyz.junproject.backend.history

import io.mockk.mockk
import jakarta.servlet.http.Cookie
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.http.MediaType
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import tools.jackson.databind.ObjectMapper
import xyz.junproject.backend.chat.api.ChatController
import xyz.junproject.backend.chat.usecase.ChatService
import xyz.junproject.backend.content.domain.DocumentSections
import xyz.junproject.backend.history.HistoryContent.ANSWER_SECRET
import xyz.junproject.backend.history.HistoryContent.BIRTH
import xyz.junproject.backend.history.HistoryContent.CS_STUDY
import xyz.junproject.backend.history.HistoryContent.DEEP
import xyz.junproject.backend.history.HistoryContent.STUDY_SECRET
import xyz.junproject.backend.shared.api.GlobalErrorHandler
import xyz.junproject.backend.shared.infra.RequestLog
import java.nio.file.Path

/**
 * 정리 글의 자리 — 명세 「task 02 의 계약 (확정)」 backend 2: 주제의 뿌리가 `history` 이면 `post.md`, 아니면 `2-summary.md` — backend 한 곳에서 정하고
 * 단계 학습 · 학습 채팅의 요청 판정과 escalate 가 그것을 쓴다 · 단계 학습의 주제 응답에 그 경로를 실어 front 는 받은 것을 쓴다.
 * - 단계 학습: `history` 편은 `post.md` 의 절로 열린다(절의 id 는 `post.md` 를 나눈 것).
 * - 주제 응답의 정리 글 경로: 칸 이름은 [SUMMARY_PATH_FIELD](`summary_path` — front 테스트가 고정한 이름과 같다) · `history` 주제의 응답에만 싣는다
 *   (`cs` · `playground` 의 응답에는 그 칸이 없다 — 표본 `topic-contract.json` 은 바뀌지 않는다).
 * - 학습 채팅의 422 문구는 바뀌지 않는다(cs 의 거절 본문이 글자까지 같다).
 * - 학습 채팅(`study_topic`)의 요청 판정: `history` 주제 + `post.md` 는 받음 · `history` 주제 + `2-summary.md` 는 거절 · `cs` 는 지금 그대로. escalate 도 같은 판정.
 * 단계 학습은 실제 서비스(가짜 git — [HistoryGitBed]) · 채팅의 판정은 실제 [ChatController] 위의 가짜 [ChatService].
 */
class HistorySummaryPathTest {
    companion object {
        /** 단계 학습의 주제 응답에서 정리 글 경로의 칸 이름 — 계약 backend 2 의 "그 경로를 실어" · front 와 맞춘 이름 */
        const val SUMMARY_PATH_FIELD = "summary_path"
    }

    @TempDir lateinit var temp: Path

    private lateinit var bed: HistoryGitBed

    @BeforeEach
    fun prepare() {
        bed = HistoryGitBed(temp.toFile(), HistoryContent.after())
    }

    @AfterEach
    fun close() = bed.close()

    @Suppress("UNCHECKED_CAST")
    private fun sections(data: Map<String, Any?>) = data["sections"] as List<Map<String, Any?>>

    // ── 단계 학습은 post.md 의 절로 ──────────────────────

    @Test
    fun `history 주제의 단계 학습은 post 의 절로 열린다`() {
        val response = bed.studyTopic(BIRTH)
        val data = bed.data(response)
        assertEquals(true, data["available"], "변천사 편의 단계 학습이 열리지 않았다(정리 글을 2-summary.md 에서 찾았나): $data")
        val expected = DocumentSections.of(HistoryContent.post(BIRTH))
        assertEquals(4, expected.size, "준비: post.md 의 절 수")
        assertEquals(expected.indices.toList(), sections(data).map { (it["order"] as Number).toInt() }, "절의 차례가 post.md 의 절과 다르다")
        val intro = sections(data).single { (it["order"] as Number).toInt() == 0 }
        assertTrue((intro["markdown"] as String?).orEmpty().contains("POST-INTRO-BODY-MARK"), "머리말이 post.md 의 글이 아니다: $intro")
        val alpha = sections(data).single { (it["order"] as Number).toInt() == 1 }
        assertEquals(expected[1].id, alpha["id"], "네 단계 절의 id 가 post.md 를 나눈 것과 다르다: $alpha")
        assertEquals("PREDICT", alpha["state"])
        assertTrue((alpha["pre_reading_question"] as String?).orEmpty().contains("PRE-ALPHA-MARK"), "읽기 전 질문이 없다: $alpha")
        listOf(ANSWER_SECRET, STUDY_SECRET).forEach { secret -> assertFalse(bed.text(response).contains(secret), "시도 전에 $secret 이 실렸다") }

        // post.md 의 절 id 로 예측을 받는다
        val (cookie, _) = bed.knownVisitor()
        val predicted = bed.predict(BIRTH, expected[1].id, cookie)
        assertEquals(200, predicted.status, "post.md 의 절 id 로 낸 예측을 받지 않았다: ${bed.text(predicted)}")
    }

    @Test
    fun `주제 응답의 정리 글 경로는 history 에만 실린다 - history 는 post 이고 cs 에는 그 칸이 없다`() {
        assertEquals("$BIRTH/post.md", bed.data(bed.studyTopic(BIRTH))[SUMMARY_PATH_FIELD], "history 편의 정리 글 경로")
        val cs = bed.data(bed.studyTopic(CS_STUDY))
        assertEquals(true, cs["available"], "준비: cs 주제의 단계 학습이 열리지 않았다")
        assertFalse(cs.containsKey(SUMMARY_PATH_FIELD), "cs 주제의 응답에 $SUMMARY_PATH_FIELD 칸이 생겼다(응답이 글자까지 같아야 한다): ${cs.keys}")
    }

    @Test
    fun `주제 상태를 돌려주는 쓰기 응답에도 history 에만 정리 글 경로가 실린다 - 예측을 낸 응답`() {
        // 계약 backend 2 에 뒤늦게 더해진 줄: front 가 쓰기 응답으로 화면 상태를 갈아 끼우므로 그 응답에도 칸이 있어야 한다
        val (cookie, _) = bed.knownVisitor()
        val history = bed.predict(BIRTH, bed.sectionIdOf(BIRTH, 1), cookie)
        assertEquals("$BIRTH/post.md", bed.data(history)[SUMMARY_PATH_FIELD], "history 편에 예측을 낸 응답의 정리 글 경로: ${bed.text(history)}")
        val cs = bed.predict(CS_STUDY, bed.sectionIdOf(CS_STUDY, 1, summaryFile = "2-summary.md"), cookie)
        val csData = bed.data(cs)
        assertFalse(csData.containsKey(SUMMARY_PATH_FIELD), "cs 주제에 예측을 낸 응답에 $SUMMARY_PATH_FIELD 칸이 생겼다: ${csData.keys}")
    }

    // ── 학습 채팅의 요청 판정 ────────────────────────────

    private val chatService = mockk<ChatService>(relaxed = true)
    private val requestLog = mockk<RequestLog>(relaxed = true)
    private val json = ObjectMapper()
    private val ownerSecret = "0123456789abcdef0123456789abcdef"
    private val ownerMarkValue = "ow1.1764000000000.SsdDQjHHXxd2qHi5SeD58PoS0zumVJNEKlcZgUAgM54"
    private val chatMvc by lazy {
        val judge = xyz.junproject.backend.owner.usecase.OwnerJudge(
            ownerSecret, java.time.Clock.fixed(java.time.Instant.ofEpochMilli(1_764_000_000_000L).plusSeconds(60), java.time.ZoneOffset.UTC), requestLog)
        MockMvcBuilders.standaloneSetup(ChatController(chatService, requestLog, ObjectMapper(), judge))
            .setControllerAdvice(GlobalErrorHandler(requestLog)).build()
    }

    private fun studyBody(topic: String, docPath: String, companion: String? = null): ByteArray =
        json.writeValueAsString(buildMap {
            put("doc_path", docPath); put("question", "이 절에서 무엇을 봐야 하나"); put("study_topic", topic)
            if (companion != null) put("companion_doc_path", companion)
        }).toByteArray(Charsets.UTF_8)

    private fun studyChat(topic: String, docPath: String, companion: String? = null): MockHttpServletResponse =
        chatMvc.perform(post("/api/chat").contentType(MediaType.APPLICATION_JSON).accept(MediaType.TEXT_EVENT_STREAM)
            .content(studyBody(topic, docPath, companion)).cookie(Cookie("chat_session", "123e4567-e89b-12d3-a456-426614174000"))).andReturn().response

    private fun escalate(topic: String, docPath: String): MockHttpServletResponse =
        chatMvc.perform(post("/api/chat/escalate").contentType(MediaType.APPLICATION_JSON).content(studyBody(topic, docPath))
            .cookie(Cookie(xyz.junproject.backend.owner.api.OwnerCookie.NAME, ownerMarkValue))).andReturn().response

    private fun codeOf(response: MockHttpServletResponse): Any? = runCatching {
        @Suppress("UNCHECKED_CAST")
        ((json.readValue(response.getContentAsString(Charsets.UTF_8), Map::class.java) as Map<String, Any?>)["error"] as Map<String, Any?>?)?.get("code")
    }.getOrNull()

    private fun assertRejected(response: MockHttpServletResponse, what: String) {
        assertEquals(422, response.status, "$what: 거절하지 않았다 — ${response.getContentAsString(Charsets.UTF_8)}")
        assertEquals("invalid_request", codeOf(response), what)
    }

    private fun assertAccepted(response: MockHttpServletResponse, what: String) {
        assertNotEquals(422, response.status, "$what: 요청의 꼴로 거절했다 — ${response.getContentAsString(Charsets.UTF_8)}")
        assertNotEquals("invalid_request", codeOf(response), what)
    }

    @Test
    fun `학습 채팅은 history 주제에 post 를 받고 2-summary 를 거절하며 cs 는 지금 그대로다`() {
        val accepted = studyChat(BIRTH, "$BIRTH/post.md")
        assertAccepted(accepted, "history + post.md")
        assertTrue(accepted.status == 200, "history + post.md 의 학습 채팅이 스트림으로 시작하지 않았다: ${accepted.status}")
        assertRejected(studyChat(BIRTH, "$BIRTH/2-summary.md"), "history + 2-summary.md")
        assertRejected(studyChat(BIRTH, "history/rust/02-에디션/post.md"), "history + 다른 편의 post.md")
        assertRejected(studyChat(BIRTH, "$BIRTH/post.md", companion = "history/rust/02-에디션/post.md"), "history + 함께 보는 글")
        assertRejected(studyChat(DEEP, "$DEEP/post.md"), "판정 밖 편 + post.md")
        // cs 는 지금 그대로
        assertAccepted(studyChat(CS_STUDY, "$CS_STUDY/2-summary.md"), "cs + 2-summary.md")
        assertRejected(studyChat(CS_STUDY, "$CS_STUDY/post.md"), "cs + post.md")
    }

    @Test
    fun `학습 채팅과 escalate 의 422 본문은 글자까지 지금과 같다`() {
        val chatRejection = "{\"success\":false,\"error\":{\"code\":\"invalid_request\",\"detail\":\"study_topic: doc_path 는 그 주제의 2-summary.md · companion_doc_path 없음 · SSE\"}}"
        val escalateRejection = "{\"success\":false,\"error\":{\"code\":\"invalid_request\"}}"
        assertEquals(chatRejection, studyChat(CS_STUDY, "$CS_STUDY/post.md").getContentAsString(Charsets.UTF_8), "cs 학습 채팅의 422 본문")
        assertEquals(chatRejection, studyChat(BIRTH, "$BIRTH/2-summary.md").getContentAsString(Charsets.UTF_8), "history 학습 채팅의 422 본문(문구는 바꾸지 않는다)")
        assertEquals(escalateRejection, escalate(CS_STUDY, "$CS_STUDY/post.md").getContentAsString(Charsets.UTF_8), "cs escalate 의 422 본문")
    }

    @Test
    fun `escalate 도 학습 채팅과 같은 판정을 쓴다`() {
        assertAccepted(escalate(BIRTH, "$BIRTH/post.md"), "escalate history + post.md")
        assertRejected(escalate(BIRTH, "$BIRTH/2-summary.md"), "escalate history + 2-summary.md")
        assertRejected(escalate(DEEP, "$DEEP/post.md"), "escalate 판정 밖 편 + post.md")
        assertAccepted(escalate(CS_STUDY, "$CS_STUDY/2-summary.md"), "escalate cs + 2-summary.md")
        assertRejected(escalate(CS_STUDY, "$CS_STUDY/post.md"), "escalate cs + post.md")
    }
}
