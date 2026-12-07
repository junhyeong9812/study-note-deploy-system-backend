package xyz.junproject.backend.chat.api

import io.mockk.every
import io.mockk.mockk
import jakarta.servlet.http.Cookie
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.http.MediaType
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.json.JsonMapper
import xyz.junproject.backend.chat.usecase.ChatEvent
import xyz.junproject.backend.chat.usecase.ChatService
import xyz.junproject.backend.chat.usecase.ChatStreamPort
import xyz.junproject.backend.chat.usecase.EscalateFixtures
import xyz.junproject.backend.chat.usecase.FakeEscalate
import xyz.junproject.backend.chat.usecase.LlmUnreachable
import xyz.junproject.backend.chat.usecase.MovableClock
import xyz.junproject.backend.content.usecase.NoteSourcePort
import xyz.junproject.backend.owner.api.OwnerCookie
import xyz.junproject.backend.owner.usecase.OwnerJudge
import xyz.junproject.backend.progress.LogCapture
import xyz.junproject.backend.shared.api.GlobalErrorHandler
import java.net.ConnectException
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

/**
 * 채팅이 함께 보는 글(`companion_doc_path`)을 받는다 — 명세 `docs/cross-cutting/plans/2026-12-06/pane-quiz-chat-layout/`(study-note 저장소) 0절 "채팅의 요청" · 2절 backend 줄.
 * `POST /api/chat` · `POST /api/chat/escalate` 의 본문에 선택 칸 하나:
 * 1. 없거나 null 이면 요청 · 프롬프트 · 기록이 지금과 같다(글 하나).
 * 2. 있으면 `doc_path` 와 같은 검증(안전한 md 경로 · 숨김 아님) — 어긋나면 422 `invalid_request` · 글을 읽지 않고 모델을 부르지 않는다. `doc_path` 와 같으면 없는 것으로 친다.
 * 3. system 글에 `[문서: <경로>]` 머리와 함께 주 글 먼저 · 함께 보는 글 다음. 두 글 본문의 합은 3,400자 이하 — 각자 1,700 을 몫으로 받고 짧은 쪽의 남는 몫을 다른 쪽이 쓴다.
 * 4. 함께 보는 글을 읽지 못하면 빼고 주 글만으로 답한다.
 * 5. 기록의 키는 세션 × `doc_path`.
 * 6. Claude 넘김(단추 · 자동 넘김)의 프롬프트에도 같은 규칙으로 두 글이 실린다.
 * 실제 [ChatController] · [ChatService] 에 가짜 로컬 모델(받은 메시지를 남긴다) · 가짜 Claude 쪽 · 가짜 글 저장소(읽기 요청을 남긴다) · 가짜 Redis.
 */
class ChatCompanionDocumentTest {
    private val logs = LogCapture()
    @AfterEach fun closeLogs() = logs.close()

    private val ownerSecret = "0123456789abcdef0123456789abcdef"
    private val ownerMarkValue = "ow1.1764000000000.SsdDQjHHXxd2qHi5SeD58PoS0zumVJNEKlcZgUAgM54"
    private val judge = OwnerJudge(ownerSecret, Clock.fixed(Instant.ofEpochMilli(1_764_000_000_000L).plusSeconds(60), ZoneOffset.UTC), logs.requestLog)
    private val json = JsonMapper.builder().build()
    private val buttonClock = MovableClock(Instant.parse("2026-12-06T03:00:00Z"))

    private val mainPath = "cs/main-topic/2-summary.md"            // doc_path (오른쪽 창의 B 글)
    private val companionPath = "cs/companion-topic/2-summary.md"  // companion_doc_path (왼쪽의 A 글)
    private val mainBody = "# 주 글\nMAIN-BODY-MARKER 본문"
    private val companionBody = "# 함께 보는 글\nCOMPANION-BODY-MARKER 본문"
    private val systemGuide = "너는 공부 노트 위키의 문서 도우미다. 아래 문서를 근거로 한국어로 답한다. " +
        "문서에 없는 내용은 추측하지 말고 문서에 없다고 말한다."
    private val promptLead = "다음 공부 노트 문서에 대한 질문에 정확하고 간결하게 한국어로 답해줘."

    /** 가짜 글 저장소 — 읽기 요청을 [reads] 에 남기고, 없는 글은 NoSuchFileException */
    private inner class FakeSource(private val documents: Map<String, String>) {
        val reads: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val port: NoteSourcePort = mockk<NoteSourcePort>().also {
            every { it.readFile(any()) } answers {
                val path = firstArg<String>()
                reads += path
                documents[path] ?: throw java.nio.file.NoSuchFileException(path)
            }
        }
    }

    /** 가짜 로컬 모델 — 받은 메시지를 [messageLists] 에 남기고 start · token · done 을 낸다 */
    private class RecordingStream : ChatStreamPort {
        val messageLists: MutableList<List<Map<String, String>>> = Collections.synchronizedList(mutableListOf())
        override fun stream(requestId: String, messages: List<Map<String, String>>, onEvent: (ChatEvent) -> Unit) {
            messageLists += messages
            listOf(ChatEvent.Start, ChatEvent.Token("답"), ChatEvent.Done).forEach(onEvent)
        }
    }

    /** 가짜 로컬 모델 — 연결 단계에서 실패한다(자동 넘김의 조건) */
    private class NeverConnectedStream : ChatStreamPort {
        val calls = AtomicInteger()
        override fun stream(requestId: String, messages: List<Map<String, String>>, onEvent: (ChatEvent) -> Unit) {
            calls.incrementAndGet()
            throw LlmUnreachable(ConnectException("refused"), neverConnected = true)
        }
    }

    private fun mockMvc(service: ChatService): MockMvc = MockMvcBuilders
        .standaloneSetup(ChatController(service, logs.requestLog, ObjectMapper(), judge))
        .setControllerAdvice(GlobalErrorHandler(logs.requestLog)).build()

    private fun streamingService(source: FakeSource, stream: ChatStreamPort, escalate: FakeEscalate = FakeEscalate(),
                                 redis: EscalateFixtures.FakeRedis = EscalateFixtures.FakeRedis()) =
        ChatService(source.port, stream, escalate, redis.redis, logs.requestLog, EscalateFixtures.objectMapper, Clock.systemUTC())

    private fun buttonService(source: FakeSource, escalate: FakeEscalate, redis: EscalateFixtures.FakeRedis = EscalateFixtures.FakeRedis()) =
        ChatService(source.port, RecordingStream(), escalate, redis.redis, logs.requestLog, EscalateFixtures.objectMapper, buttonClock)

    /** 본문 — [companion] 이 [absent] 면 칸을 싣지 않는다 · null 이면 `null` 로 싣는다 */
    private val absent = Any()
    private fun body(companion: Any? = absent, question: String = "질문"): String {
        val fields = linkedMapOf<String, Any?>("doc_path" to mainPath, "question" to question)
        if (companion !== absent) fields["companion_doc_path"] = companion
        return ObjectMapper().writeValueAsString(fields)
    }

    private fun streamed(mockMvc: MockMvc, requestBody: String, owner: Boolean = false): String {
        var builder = post("/api/chat").contentType(MediaType.APPLICATION_JSON).accept(MediaType.TEXT_EVENT_STREAM_VALUE)
            .content(requestBody).cookie(Cookie(ChatSessionCookie.NAME, EscalateFixtures.SESSION))
        if (owner) builder = builder.cookie(Cookie(OwnerCookie.NAME, ownerMarkValue))
        val result = mockMvc.perform(builder).andReturn()
        assertEquals(200, result.response.status, "스트림이 시작되지 않았다: ${result.response.contentAsString}")
        val deadline = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < deadline &&
            !result.response.getContentAsString(Charsets.UTF_8).let { it.contains("event:done") || it.contains("event:error") }) Thread.sleep(20)
        Thread.sleep(50)
        return result.response.getContentAsString(Charsets.UTF_8)
    }

    private fun button(mockMvc: MockMvc, requestBody: String): MockHttpServletResponse =
        mockMvc.perform(post("/api/chat/escalate").contentType(MediaType.APPLICATION_JSON).content(requestBody)
            .cookie(Cookie(OwnerCookie.NAME, ownerMarkValue)).cookie(Cookie(ChatSessionCookie.NAME, EscalateFixtures.SESSION)))
            .andReturn().response

    private fun errorCode(response: MockHttpServletResponse) =
        (json.readValue(response.contentAsString, Map::class.java)["error"] as? Map<*, *>)?.get("code")

    /** 모델이 받은 system 글(들) — 하나로 이어 본다 */
    private fun systemTextOf(messages: List<Map<String, String>>): String =
        messages.filter { it["role"] == "system" }.joinToString("\n") { it["content"].orEmpty() }

    private fun singleDocumentSystem(path: String, document: String) = "$systemGuide\n\n[문서: $path]\n$document"
    private fun singleDocumentPrompt(path: String, document: String, question: String = "질문") =
        "$promptLead\n[문서: $path]\n$document\n\n[이전 대화]\n\n\n[질문]\n$question"

    // ---- 1 · 2: 없거나 null 이거나 doc_path 와 같으면 지금과 같다 ----

    @Test
    fun `함께 보는 글이 없거나 null 이거나 doc_path 와 같으면 프롬프트는 글 하나다`() {
        listOf(absent, null, "", mainPath).forEach { companion ->
            val source = FakeSource(mapOf(mainPath to mainBody, companionPath to companionBody))
            val stream = RecordingStream()
            val sse = streamed(mockMvc(streamingService(source, stream)), body(companion))
            assertTrue(sse.contains("event:done"), "($companion) $sse")
            val messages = stream.messageLists.single()
            assertEquals(listOf(
                mapOf("role" to "system", "content" to singleDocumentSystem(mainPath, mainBody)),
                mapOf("role" to "user", "content" to "질문"),
            ), messages, "($companion) 프롬프트가 지금과 다르다")
            assertEquals(listOf(mainPath), source.reads.distinct(), "($companion) 주 글 밖의 글을 읽었다")
        }
    }

    @Test
    fun `넘김의 프롬프트도 함께 보는 글이 없거나 null 이거나 doc_path 와 같으면 글 하나다`() {
        listOf(absent, null, "", mainPath).forEach { companion ->
            val source = FakeSource(mapOf(mainPath to mainBody, companionPath to companionBody))
            val escalate = FakeEscalate()
            val response = button(mockMvc(buttonService(source, escalate)), body(companion))
            assertEquals(200, response.status, "($companion) ${response.contentAsString}")
            assertEquals(singleDocumentPrompt(mainPath, mainBody), escalate.prompts.single(), "($companion)")
        }
    }

    // ---- 2: doc_path 와 같은 검증 ----

    private val rejectedCompanionPaths = listOf(
        "docs/plan.md",                                                              // 숨김 폴더
        "templates/note.md",                                                         // 숨김 폴더
        "cs/algorithm/06-binary-search/practice/01-boundary-search/problem.md",      // 실습 폴더(숨김)
        "../etc/passwd.md",                                                          // 거슬러 오르기
        "cs/../docs/plan.md",
        "/etc/passwd.md",                                                            // 절대 경로
        "~/note.md",
        "./docs/plan.md",                                                            // 마디 `.`
        "cs//a.md",                                                                  // 빈 마디
        "cs/.git/config.md",
        "cs/a.txt",                                                                  // md 가 아님
    )

    @Test
    fun `함께 보는 글이 숨김이나 위험한 경로면 채팅은 422 invalid_request 이고 글을 읽지 않고 모델을 부르지 않는다`() {
        rejectedCompanionPaths.forEach { companion ->
            val source = FakeSource(mapOf(mainPath to mainBody, companion to "비밀 글"))
            val stream = RecordingStream()
            val response = mockMvc(streamingService(source, stream)).perform(post("/api/chat").contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.TEXT_EVENT_STREAM_VALUE).content(body(companion))).andReturn().response
            assertEquals(422, response.status, "$companion: ${response.contentAsString}")
            assertEquals("invalid_request", errorCode(response), companion)
            assertTrue(source.reads.isEmpty(), "$companion: 글을 읽었다 ${source.reads}")
            assertTrue(stream.messageLists.isEmpty(), "$companion: 모델을 불렀다")
        }
    }

    @Test
    fun `함께 보는 글이 숨김이나 위험한 경로면 넘김은 422 invalid_request 이고 글을 읽지 않고 Claude 를 부르지 않는다`() {
        rejectedCompanionPaths.forEach { companion ->
            val source = FakeSource(mapOf(mainPath to mainBody, companion to "비밀 글"))
            val escalate = FakeEscalate()
            val redis = EscalateFixtures.FakeRedis()
            val response = button(mockMvc(buttonService(source, escalate, redis)), body(companion))
            assertEquals(422, response.status, "$companion: ${response.contentAsString}")
            assertEquals("invalid_request", errorCode(response), companion)
            assertTrue(source.reads.isEmpty(), "$companion: 글을 읽었다 ${source.reads}")
            assertEquals(0, escalate.calls.get(), "$companion: Claude 를 불렀다")
            assertTrue(redis.commands.isEmpty(), "$companion: 기록을 썼다")
        }
    }

    // ---- 3: 두 글의 차례 ----

    @Test
    fun `주 글 먼저 함께 보는 글 다음으로 두 글을 문서 머리와 함께 싣는다`() {
        val source = FakeSource(mapOf(mainPath to mainBody, companionPath to companionBody))
        val stream = RecordingStream()
        val sse = streamed(mockMvc(streamingService(source, stream)), body(companionPath))
        assertTrue(sse.contains("event:done"), sse)
        val messages = stream.messageLists.single()
        val system = systemTextOf(messages)
        assertTrue(system.startsWith(systemGuide), system)
        val mainAt = system.indexOf("[문서: $mainPath]\n$mainBody")
        val companionAt = system.indexOf("[문서: $companionPath]\n$companionBody")
        assertTrue(mainAt >= 0, "주 글이 머리와 함께 실리지 않았다: $system")
        assertTrue(companionAt >= 0, "함께 보는 글이 머리와 함께 실리지 않았다: $system")
        assertTrue(mainAt < companionAt, "주 글이 먼저가 아니다: $system")
        assertEquals(mapOf("role" to "user", "content" to "질문"), messages.last(), "새 질문이 마지막이 아니다")
        assertTrue(source.reads.containsAll(listOf(mainPath, companionPath)), "${source.reads}")
    }

    @Test
    fun `옛 글자 흐름의 요청도 두 글을 싣는다`() {
        val source = FakeSource(mapOf(mainPath to mainBody, companionPath to companionBody))
        val stream = RecordingStream()
        val response = mockMvc(streamingService(source, stream)).perform(post("/api/chat").contentType(MediaType.APPLICATION_JSON)
            .accept(MediaType.TEXT_PLAIN_VALUE).content(body(companionPath))
            .cookie(Cookie(ChatSessionCookie.NAME, EscalateFixtures.SESSION))).andReturn().response
        assertEquals(200, response.status, response.contentAsString)
        val deadline = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < deadline && stream.messageLists.isEmpty()) Thread.sleep(20)
        val system = systemTextOf(stream.messageLists.single())
        val mainAt = system.indexOf("[문서: $mainPath]\n$mainBody")
        val companionAt = system.indexOf("[문서: $companionPath]\n$companionBody")
        assertTrue(mainAt >= 0 && mainAt < companionAt, "두 글이 차례대로 실리지 않았다: $system")
    }

    // ---- 3: 두 글의 합은 3,400자 이하 · 각자 1,700 · 남는 몫은 다른 쪽이 ----
    // 조각 1(절 단위 질의): 로컬 모델의 글의 몫이 12,000자에서 3,400 코드 포인트로 줄었다 — 아래의 수는 그 몫의 절반(1,700)에서 나온다

    /** 주 글은 `X` 로만 · 함께 보는 글은 `Y` 로만 만들어 모델이 받은 글에서 센다(안내 · 경로 · 질문에는 두 글자가 없다) */
    private fun loadedCharacters(mainLength: Int, companionLength: Int): Pair<Int, Int> {
        val source = FakeSource(mapOf(mainPath to "X".repeat(mainLength), companionPath to "Y".repeat(companionLength)))
        val stream = RecordingStream()
        val sse = streamed(mockMvc(streamingService(source, stream)), body(companionPath))
        assertTrue(sse.contains("event:done"), sse)
        val text = stream.messageLists.single().joinToString("\n") { it["content"].orEmpty() }
        return text.count { it == 'X' } to text.count { it == 'Y' }
    }

    @Test
    fun `두 글이 모두 길면 각자 1700자씩 싣고 합은 3400자다`() {
        assertEquals(1_700 to 1_700, loadedCharacters(20_000, 20_000))
    }

    @Test
    fun `두 글이 모두 몫 안이면 둘 다 그대로 싣는다`() {
        assertEquals(1_700 to 1_700, loadedCharacters(1_700, 1_700))
        assertEquals(1_500 to 1_500, loadedCharacters(1_500, 1_500))
    }

    @Test
    fun `몫을 한 글자 넘는 글은 남는 몫이 없으면 1700자로 잘린다`() {
        assertEquals(1_700 to 1_700, loadedCharacters(1_701, 1_700))
        assertEquals(1_700 to 1_700, loadedCharacters(1_700, 1_701))
    }

    @Test
    fun `함께 보는 글이 짧으면 남는 몫을 주 글이 쓴다`() {
        assertEquals(2_400 to 1_000, loadedCharacters(20_000, 1_000))
    }

    @Test
    fun `주 글이 짧으면 남는 몫을 함께 보는 글이 쓴다`() {
        assertEquals(1_000 to 2_400, loadedCharacters(1_000, 20_000))
    }

    @Test
    fun `상한이 홀수이고 두 글이 모두 길면 몫의 합은 상한과 같다`() {
        assertEquals(3 to 4, ChatService.documentShares(100, 100, 7))
    }

    // ---- 4: 함께 보는 글을 읽지 못하면 빼고 답한다 ----

    @Test
    fun `없는 함께 보는 글은 빼고 주 글만으로 답한다`() {
        val source = FakeSource(mapOf(mainPath to mainBody))   // companionPath 는 저장소에 없다
        val stream = RecordingStream()
        val sse = streamed(mockMvc(streamingService(source, stream)), body(companionPath))
        assertTrue(sse.contains("event:done"), sse)
        assertFalse(sse.contains("event:error"), sse)
        assertTrue(source.reads.contains(companionPath), "함께 보는 글을 읽으려 하지 않았다: ${source.reads}")
        val messages = stream.messageLists.single()
        assertEquals(listOf(
            mapOf("role" to "system", "content" to singleDocumentSystem(mainPath, mainBody)),
            mapOf("role" to "user", "content" to "질문"),
        ), messages)
        val warnings = logs.lines.filter { it.contains("chat companion document left out: unreadable (") }
        assertEquals(1, warnings.size, logs.lines.toString())
        assertTrue(warnings.single().startsWith("WARN "), warnings.single())
        assertTrue(warnings.single().contains("unreadable (NoSuchFileException)"), warnings.single())
        assertFalse(warnings.single().contains(companionPath), "warning 줄에 경로가 실렸다: ${warnings.single()}")
    }

    @Test
    fun `넘김에서도 없는 함께 보는 글은 빼고 주 글만으로 답한다`() {
        val source = FakeSource(mapOf(mainPath to mainBody))
        val escalate = FakeEscalate()
        val response = button(mockMvc(buttonService(source, escalate)), body(companionPath))
        assertEquals(200, response.status, response.contentAsString)
        assertTrue(source.reads.contains(companionPath), "함께 보는 글을 읽으려 하지 않았다: ${source.reads}")
        assertEquals(singleDocumentPrompt(mainPath, mainBody), escalate.prompts.single())
    }

    // ---- 5: 기록의 키 ----

    @Test
    fun `채팅 기록의 키는 세션과 doc_path 이고 함께 보는 글은 키에 들지 않는다`() {
        val source = FakeSource(mapOf(mainPath to mainBody, companionPath to companionBody))
        val redis = EscalateFixtures.FakeRedis()
        streamed(mockMvc(streamingService(source, RecordingStream(), redis = redis)), body(companionPath))
        val command = redis.commands.single()
        assertEquals("chat:${EscalateFixtures.SESSION}:$mainPath", command.key)
        assertEquals(2, command.values.size, command.values.toString())

        val buttonRedis = EscalateFixtures.FakeRedis()
        val response = button(mockMvc(buttonService(source, FakeEscalate(), buttonRedis)), body(companionPath))
        assertEquals(200, response.status, response.contentAsString)
        assertEquals("chat:${EscalateFixtures.SESSION}:$mainPath", buttonRedis.commands.single().key)
    }

    // ---- 6: Claude 넘김 ----

    @Test
    fun `단추로 넘긴 프롬프트에도 주 글 먼저 함께 보는 글 다음으로 두 글이 실린다`() {
        val source = FakeSource(mapOf(mainPath to mainBody, companionPath to companionBody))
        val escalate = FakeEscalate()
        val response = button(mockMvc(buttonService(source, escalate)), body(companionPath))
        assertEquals(200, response.status, response.contentAsString)
        assertDocumentsInOrder(escalate.prompts.single())
    }

    @Test
    fun `자동 넘김의 프롬프트에도 주 글 먼저 함께 보는 글 다음으로 두 글이 실린다`() {
        val source = FakeSource(mapOf(mainPath to mainBody, companionPath to companionBody))
        val escalate = FakeEscalate()
        val stream = NeverConnectedStream()
        val sse = streamed(mockMvc(streamingService(source, stream, escalate)), body(companionPath), owner = true)
        assertTrue(sse.contains("event:escalated") && sse.contains("event:done"), sse)
        assertDocumentsInOrder(escalate.prompts.single())
    }

    private fun assertDocumentsInOrder(prompt: String) {
        assertTrue(prompt.startsWith(promptLead), prompt)
        val mainAt = prompt.indexOf("[문서: $mainPath]\n$mainBody")
        val companionAt = prompt.indexOf("[문서: $companionPath]\n$companionBody")
        val historyAt = prompt.indexOf("[이전 대화]")
        assertTrue(mainAt >= 0, "주 글이 머리와 함께 실리지 않았다: $prompt")
        assertTrue(companionAt >= 0, "함께 보는 글이 머리와 함께 실리지 않았다: $prompt")
        assertTrue(mainAt < companionAt, "주 글이 먼저가 아니다: $prompt")
        assertTrue(companionAt < historyAt, "글이 이전 대화 뒤에 실렸다: $prompt")
        assertTrue(prompt.endsWith("[질문]\n질문"), prompt)
    }

    /** 단추로 넘긴 프롬프트에서 주 글(`X`) · 함께 보는 글(`Y`)의 글자 수 */
    private fun escalatedCharacters(mainLength: Int, companionLength: Int): Pair<Int, Int> {
        val source = FakeSource(mapOf(mainPath to "X".repeat(mainLength), companionPath to "Y".repeat(companionLength)))
        val escalate = FakeEscalate()
        val response = button(mockMvc(buttonService(source, escalate)), body(companionPath))
        assertEquals(200, response.status, response.contentAsString)
        val prompt = escalate.prompts.single()
        return prompt.count { it == 'X' } to prompt.count { it == 'Y' }
    }

    @Test
    fun `넘김에서 두 글이 모두 길면 각자 20000자씩 싣는다`() {
        assertEquals(20_000 to 20_000, escalatedCharacters(30_000, 30_000))
    }

    @Test
    fun `넘김에서 한쪽이 짧으면 남는 몫을 다른 쪽이 쓴다`() {
        assertEquals(5_000 to 35_000, escalatedCharacters(5_000, 50_000))
        assertEquals(35_000 to 5_000, escalatedCharacters(50_000, 5_000))
    }

    @Test
    fun `넘김의 프롬프트에서도 두 글이 다 실리고 두 글의 합은 문서의 상한 40000자 이하다`() {
        val source = FakeSource(mapOf(mainPath to "X".repeat(30_000), companionPath to "Y".repeat(30_000)))
        val escalate = FakeEscalate()
        val response = button(mockMvc(buttonService(source, escalate)), body(companionPath))
        assertEquals(200, response.status, response.contentAsString)
        val prompt = escalate.prompts.single()
        val mainCount = prompt.count { it == 'X' }
        val companionCount = prompt.count { it == 'Y' }
        assertTrue(mainCount > 0 && companionCount > 0, "두 글이 다 실리지 않았다: X=$mainCount Y=$companionCount")
        assertTrue(mainCount + companionCount <= 40_000, "두 글의 합이 상한을 넘는다: ${mainCount + companionCount}")
        assertTrue(prompt.length <= 60_000, "프롬프트가 60000자를 넘는다: ${prompt.length}")
        assertTrue(prompt.indexOf("[문서: $mainPath]") < prompt.indexOf("[문서: $companionPath]"), "주 글이 먼저가 아니다")
    }
}
