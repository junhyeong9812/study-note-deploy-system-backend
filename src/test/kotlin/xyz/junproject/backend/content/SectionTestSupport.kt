package xyz.junproject.backend.content

import jakarta.servlet.http.Cookie
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Primary
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.http.MediaType
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders
import xyz.junproject.backend.chat.usecase.ChatStreamPort
import xyz.junproject.backend.chat.usecase.EscalatePort
import xyz.junproject.backend.chat.usecase.LearnerProgressPort
import xyz.junproject.backend.chat.usecase.VisitorQuotaPort
import xyz.junproject.backend.content.usecase.NoteSourcePort
import xyz.junproject.backend.content.usecase.TreeService
import xyz.junproject.backend.owner.usecase.OwnerJudge
import xyz.junproject.backend.progress.usecase.ProgressRecords
import xyz.junproject.backend.progress.usecase.StudyProgressService
import xyz.junproject.backend.quiz.opinion.SseReading
import xyz.junproject.backend.quiz.opinion.StreamedResponse
import xyz.junproject.backend.quiz.opinion.TopicAgentFakes
import xyz.junproject.backend.shared.infra.RequestLog
import java.time.Clock
import java.time.Instant
import java.util.Collections
import java.util.UUID

/**
 * 절 단위 학습 프로세스 조각 1(S1 — 절 나누기와 절 단위 질의 · 채팅의 글자 예산)의 테스트가 함께 쓰는 가짜와 부르기.
 * 명세 `docs/cross-cutting/plans/2026-12-07/section-study-process/requirement-spec.md`(study-note 저장소) 의 "조각 1 의 계약".
 * 테스트는 앱의 문맥을 세우고 HTTP 로만 본다 — 새 기능의 타입에 기대지 않는다(구현보다 먼저 쓴 테스트).
 * 두 테스트 클래스(`DocSectionsApiTest` · `ChatSectionBudgetTest`)가 같은 설정을 쓴다 — 문맥 하나를 함께 쓴다.
 */
object SectionTestFakes {
    val NOW: Instant = Instant.parse("2026-12-07T03:00:00Z")
    val fakes = TopicAgentFakes(NOW)
    val learnerProgress = FakeLearnerProgress()

    const val SESSION = "123e4567-e89b-12d3-a456-426614170707"
    /** 진행 조각의 가짜가 받는 방문자 쿠키(가짜라 꼴만 맞으면 된다) */
    val visitorCookie: Cookie get() = Cookie(TopicAgentFakes.VISITOR_COOKIE, "S".repeat(43))
    val sessionCookie: Cookie get() = Cookie("chat_session", SESSION)

    /** 지금의 로컬 모델 지시(기존 채팅 테스트가 기대하는 꼴) */
    const val SYSTEM_GUIDE = "너는 공부 노트 위키의 문서 도우미다. 아래 문서를 근거로 한국어로 답한다. " +
        "문서에 없는 내용은 추측하지 말고 문서에 없다고 말한다."
    /** 절을 고른 요청에서 지시에 더하는 한 줄(계약의 글자) */
    const val SECTION_GUIDE_LINE = "지금 보는 절을 먼저 근거로 삼고, 다른 절의 내용을 물으면 목차에서 그 절의 이름을 알려 준다."
    const val PROMPT_LEAD = "다음 공부 노트 문서에 대한 질문에 정확하고 간결하게 한국어로 답해줘."
    const val TABLE_OF_CONTENTS_MARK = "[이 글의 목차]"
    const val PREVIOUS_END_MARK = "[앞 절의 끝]"
    const val SECTION_CUT_NOTICE = "(절이 길어 뒤는 싣지 못했다)"
    /** 로컬 모델에 가는 메시지 전체의 상한 · 글의 몫의 상한 · 기록 한 항목의 상한(코드 포인트) */
    const val MESSAGE_BUDGET = 4_000
    const val DOCUMENT_BUDGET = 3_400
    const val HISTORY_ITEM_BUDGET = 600

    /** 테스트마다 — 기록 · Redis · 모델 · 넘김 · 진행 조각을 처음으로 */
    fun reset() {
        fakes.reset()
        learnerProgress.fragment = null
        learnerProgress.calls.clear()
    }

    /** 새 판에 [files] 를 둔다(작업 트리와 판별 글 둘 다) — 판의 SHA 를 돌려준다 */
    fun install(files: Map<String, String>): String {
        val sha = (UUID.randomUUID().toString() + UUID.randomUUID().toString()).replace("-", "").take(40)
        val notes = fakes.notes
        notes.current.clear(); notes.history.clear(); notes.reads.clear(); notes.readsAt.clear()
        notes.failingPaths.clear()
        notes.head = sha
        files.forEach { (path, text) -> notes.history[sha to path] = text; notes.current[path] = text }
        return sha
    }

    /** 다른 판에만 있는 글 — 지금 판의 글은 그대로 */
    fun installAt(sha: String, files: Map<String, String>) {
        files.forEach { (path, text) -> fakes.notes.history[sha to path] = text }
    }

    // ── 부르기 ──────────────────────────────────────────

    fun sections(mockMvc: MockMvc, path: String?, at: String? = null): MockHttpServletResponse =
        mockMvc.perform(MockMvcRequestBuilders.get("/api/doc/sections").apply {
            if (path != null) param("path", path)
            if (at != null) param("at", at)
        }).andReturn().response

    fun document(mockMvc: MockMvc, path: String?, at: String? = null): MockHttpServletResponse =
        mockMvc.perform(MockMvcRequestBuilders.get("/api/doc").apply {
            if (path != null) param("path", path)
            if (at != null) param("at", at)
        }).andReturn().response

    /** `sections` 의 절들 — 200 이 아니면 그 응답을 단언의 실패로 보인다 */
    @Suppress("UNCHECKED_CAST")
    fun sectionListOf(response: MockHttpServletResponse): List<Map<String, Any?>> {
        org.junit.jupiter.api.Assertions.assertEquals(200, response.status, "절의 목록을 받지 못했다: ${response.getContentAsString(Charsets.UTF_8)}")
        val data = SseReading.envelope(response)["data"] as Map<String, Any?>
        return data["sections"] as List<Map<String, Any?>>
    }

    /** 그 글에서 제목이 [title] 인 절의 `id` — API 로 묻는다(채팅과 API 가 같은 나누기를 쓴다) */
    fun sectionIdOf(mockMvc: MockMvc, path: String, title: String): String {
        val matching = sectionListOf(sections(mockMvc, path)).filter { it["title"] == title }
        org.junit.jupiter.api.Assertions.assertEquals(1, matching.size, "제목이 '$title' 인 절이 하나가 아니다: $matching")
        return matching.single()["id"] as String
    }

    /** 본문의 칸이 없음 — [chatBody] 의 [sectionId] 기본값 */
    val absent = Any()

    fun chatBody(docPath: String, question: String, sectionId: Any? = absent, companionDocPath: String? = null): ByteArray {
        val body = linkedMapOf<String, Any?>("doc_path" to docPath, "question" to question)
        if (companionDocPath != null) body["companion_doc_path"] = companionDocPath
        if (sectionId !== absent) body["section_id"] = sectionId
        return SseReading.json.writeValueAsString(body).toByteArray(Charsets.UTF_8)
    }

    /** `POST /api/chat`(SSE) — 끝(done · error)까지 기다린다. [requestId] 를 주면 `X-Request-Id` 로 싣는다(그 요청의 로그를 가려 본다) */
    fun chat(mockMvc: MockMvc, docPath: String, question: String, vararg cookies: Cookie,
             sectionId: Any? = absent, companionDocPath: String? = null, requestId: String? = null): StreamedResponse =
        SseReading.send(mockMvc, MockMvcRequestBuilders.post("/api/chat").contentType(MediaType.APPLICATION_JSON).accept(MediaType.TEXT_EVENT_STREAM)
            .content(chatBody(docPath, question, sectionId, companionDocPath)).apply {
                if (cookies.isNotEmpty()) cookie(*cookies)
                if (requestId != null) header("X-Request-Id", requestId)
            })

    /** `POST /api/chat/escalate` — 주인의 단추 */
    fun escalate(mockMvc: MockMvc, docPath: String, question: String, vararg cookies: Cookie, sectionId: Any? = absent): MockHttpServletResponse =
        mockMvc.perform(MockMvcRequestBuilders.post("/api/chat/escalate").contentType(MediaType.APPLICATION_JSON)
            .content(chatBody(docPath, question, sectionId)).apply { if (cookies.isNotEmpty()) cookie(*cookies) }).andReturn().response

    // ── 읽기 ────────────────────────────────────────────

    /** 가장 나중에 모델이 받은 메시지 */
    fun lastMessages(): List<Map<String, String>> = fakes.chatStream.messageLists.last()

    fun systemOf(messages: List<Map<String, String>>): String =
        messages.filter { it["role"] == "system" }.joinToString("\n") { it["content"].orEmpty() }

    fun codePoints(text: String): Int = text.codePointCount(0, text.length)

    /** 메시지 전체(system + 기록 + 질문)의 내용의 코드 포인트 합 */
    fun messageCodePoints(messages: List<Map<String, String>>): Int = messages.sumOf { codePoints(it["content"].orEmpty()) }

    /** 홀로 선 서로게이트가 없다(UTF-8 로 바꿀 수 있다) */
    fun strictlyEncodable(text: String): Boolean = try {
        Charsets.UTF_8.newEncoder()
            .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
            .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
            .encode(java.nio.CharBuffer.wrap(text))
        true
    } catch (_: java.nio.charset.CharacterCodingException) {
        false
    }

    /** 대화 기록 한 항목(저장되는 JSON 의 꼴) */
    fun historyItem(role: String, content: String): String = SseReading.json.writeValueAsString(mapOf("role" to role, "content" to content))

    /** 그 글의 대화 기록을 Redis 에 바로 둔다 — 홀수 번째가 user(시간순) */
    fun putHistory(docPath: String, contents: List<String>) {
        val items = contents.mapIndexed { index, content -> historyItem(if (index % 2 == 0) "user" else "assistant", content) }
        fakes.redis.lists["chat:$SESSION:$docPath"] = Collections.synchronizedList(items.toMutableList())
    }
}

/** 진행 조각의 가짜 — [fragment] 를 그대로 돌려준다(방문자 쿠키가 있을 때만 불린다) */
class FakeLearnerProgress : LearnerProgressPort {
    @Volatile var fragment: String? = null
    val calls: MutableList<String> = Collections.synchronizedList(mutableListOf())
    override fun fragmentFor(requestId: String, visitorToken: String, docPath: String): String? {
        calls += docPath
        return fragment
    }
}

@TestConfiguration(proxyBeanMethods = false)
class SectionTestConfiguration {
    private val fakes = SectionTestFakes.fakes
    @Bean @Primary fun sectionTestNotes(): NoteSourcePort = fakes.gateableNotes
    @Bean @Primary fun sectionTestTree(): TreeService = fakes.tree
    @Bean @Primary fun sectionTestRequestLog(): RequestLog = fakes.requestLog
    @Bean @Primary fun sectionTestRecords(): ProgressRecords = fakes.records
    @Bean @Primary fun sectionTestProgress(): StudyProgressService = StudyProgressService(fakes.records, fakes.clock, fakes.requestLog)
    @Bean @Primary fun sectionTestClock(): Clock = fakes.clock
    @Bean @Primary fun sectionTestRedis(): StringRedisTemplate = fakes.redis.redis
    @Bean @Primary fun sectionTestChatStream(): ChatStreamPort = fakes.chatStream
    @Bean @Primary fun sectionTestEscalate(): EscalatePort = fakes.escalate
    @Bean @Primary fun sectionTestVisitorQuota(): VisitorQuotaPort = fakes.visitorQuota
    @Bean @Primary fun sectionTestOwnerJudge(): OwnerJudge = fakes.ownerJudge
    @Bean @Primary fun sectionTestLearnerProgress(): LearnerProgressPort = SectionTestFakes.learnerProgress
}
