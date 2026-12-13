package xyz.junproject.backend.chat.api

import jakarta.servlet.http.Cookie
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.http.MediaType
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.MvcResult
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.request
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import tools.jackson.databind.ObjectMapper
import xyz.junproject.backend.chat.usecase.AtomicFakeRedis
import xyz.junproject.backend.chat.usecase.ChatEvent
import xyz.junproject.backend.chat.usecase.ChatService
import xyz.junproject.backend.chat.usecase.EscalateFixtures
import xyz.junproject.backend.chat.usecase.FakeEscalate
import xyz.junproject.backend.chat.usecase.FakeStream
import xyz.junproject.backend.chat.usecase.FakeVisitorQuota
import xyz.junproject.backend.chat.usecase.LlmUnreachable
import xyz.junproject.backend.chat.usecase.VisitorQuotaFixtures
import xyz.junproject.backend.chat.usecase.VisitorQuotaFixtures.ADDRESS
import xyz.junproject.backend.chat.usecase.VisitorQuotaFixtures.HASH_KEY
import xyz.junproject.backend.chat.usecase.VisitorQuotaPort
import xyz.junproject.backend.chat.usecase.VisitorQuotaResult
import xyz.junproject.backend.owner.api.OwnerCookie
import xyz.junproject.backend.owner.usecase.OwnerJudge
import xyz.junproject.backend.progress.LogCapture
import xyz.junproject.backend.shared.api.GlobalErrorHandler
import xyz.junproject.backend.shared.infra.RedisVisitorQuota
import java.net.ConnectException
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

/**
 * 머리글 `X-Visitor-Address` 에서 방문자의 넘김까지(명세 불변식 1 · 4 · 7 · 9 · 11 · 7절 "한 주소") — 실제 [ChatController] · [ChatService] ·
 * 실제 주인 판정에 가짜 로컬 모델 · 가짜 실행 자리 · 가짜 한도(또는 실제 계수 + 원자 증가를 지키는 가짜 Redis).
 * - 컨트롤러는 머리글을 정규화해(IPv4 그대로 · IPv6 앞 64비트 · 꼴이 틀리면 없음) 서비스에 넘긴다. 머리글은 주인 판정에 닿지 않는다.
 * - 단추(`/api/chat/escalate`)는 머리글이 있어도 방문자에게 403 `owner_only`.
 * - 로컬이 살아 있으면 머리글이 있어도 SSE 가 바이트까지 같다.
 * - 주소도 해시도 응답 · 이력 · 로그에 없다.
 */
class ChatVisitorEscalationControllerTest {
    private val logs = LogCapture()
    @AfterEach fun closeLogs() = logs.close()

    private val ownerSecret = "0123456789abcdef0123456789abcdef"
    private val ownerMarkValue = "ow1.1764000000000.SsdDQjHHXxd2qHi5SeD58PoS0zumVJNEKlcZgUAgM54"
    private val judge = OwnerJudge(ownerSecret, Clock.fixed(Instant.ofEpochMilli(1_764_000_000_000L).plusSeconds(60), ZoneOffset.UTC), logs.requestLog)
    private val header = "X-Visitor-Address"

    private fun mockMvc(service: ChatService): MockMvc = MockMvcBuilders
        .standaloneSetup(ChatController(service, logs.requestLog, ObjectMapper(), judge))
        .setControllerAdvice(GlobalErrorHandler(logs.requestLog)).build()

    /** SSE 는 요청을 받은 때를 실제 시각으로 잰다 — 서비스도 실제 시계 */
    private fun service(stream: FakeStream, escalate: FakeEscalate, quota: VisitorQuotaPort,
                        history: EscalateFixtures.FakeRedis = EscalateFixtures.FakeRedis()) =
        ChatService(EscalateFixtures.source(), stream, escalate, history.redis, logs.requestLog, EscalateFixtures.objectMapper, Clock.systemUTC(), quota)

    private val neverConnected = FakeStream { throw LlmUnreachable(ConnectException("refused"), neverConnected = true) }
    private val body = """{"doc_path":"${EscalateFixtures.DOC_PATH}","question":"질문"}"""

    private fun chatRequest(accept: String = MediaType.TEXT_EVENT_STREAM_VALUE) =
        post("/api/chat").contentType(MediaType.APPLICATION_JSON).accept(accept).content(body)

    private fun streamed(mockMvc: MockMvc, builder: MockHttpServletRequestBuilder): Pair<String, MvcResult> {
        val result = mockMvc.perform(builder).andExpect(request().asyncStarted()).andReturn()
        val deadline = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < deadline &&
            !result.response.getContentAsString(Charsets.UTF_8).let { it.contains("event:done") || it.contains("event:error") }) Thread.sleep(20)
        Thread.sleep(50)
        return result.response.getContentAsString(Charsets.UTF_8) to result
    }

    private fun assertEscalated(sse: String) {
        val escalatedAt = sse.indexOf("event:escalated\ndata:{}")
        val tokenAt = sse.indexOf("event:token\ndata:{\"text\":\"${EscalateFixtures.ANSWER}\"}")
        val doneAt = sse.indexOf("event:done")
        assertTrue(escalatedAt >= 0 && escalatedAt < tokenAt && tokenAt < doneAt, sse)
        assertFalse(sse.contains("llm_unreachable"), sse)
    }

    private fun assertNotEscalated(sse: String, what: String) {
        assertTrue(sse.contains("event:error\ndata:{\"code\":\"llm_unreachable\"}"), "$what: $sse")
        assertFalse(sse.contains("escalated"), "$what: $sse")
    }

    // ---- 넘기는 경우 ----

    @Test
    fun `방문자 주소 머리글이 있고 한도 안이면 방문자의 질문도 escalated token done 으로 나간다`() {
        val escalate = FakeEscalate()
        val quota = FakeVisitorQuota { VisitorQuotaResult.ALLOWED }
        val (sse, _) = streamed(mockMvc(service(neverConnected, escalate, quota)), chatRequest().header(header, ADDRESS))
        assertEscalated(sse)
        assertEquals(1, escalate.calls.get())
        assertEquals(listOf(ADDRESS), quota.addresses)
    }

    @Test
    fun `머리글의 IPv6 는 앞 64비트로 계수에 넘긴다`() {
        val quota = FakeVisitorQuota { VisitorQuotaResult.ALLOWED }
        streamed(mockMvc(service(neverConnected, FakeEscalate(), quota)), chatRequest().header(header, "2001:DB8:1:2:aaaa:bbbb:cccc:dddd"))
        assertEquals(listOf("2001:db8:1:2::/64"), quota.addresses)
    }

    // ---- 넘기지 않는 경우 ----

    @Test
    fun `머리글이 없거나 꼴이 틀리면 방문자를 넘기지 않고 계수를 묻지 않으며 no_address 한 줄이 남는다`() {
        val attempts = mapOf<String, (MockHttpServletRequestBuilder) -> MockHttpServletRequestBuilder>(
            "머리글 없음" to { it },
            "빈 값" to { it.header(header, "") },
            "글자" to { it.header(header, "unknown") },
            "범위 밖" to { it.header(header, "203.0.113.256") },
            "목록" to { it.header(header, "203.0.113.7, 198.51.100.23") },
            "포트" to { it.header(header, "203.0.113.7:443") },
            "머리글 둘" to { it.header(header, ADDRESS, VisitorQuotaFixtures.OTHER_ADDRESS) },
        )
        attempts.entries.forEachIndexed { index, (what, customize) ->
            val escalate = FakeEscalate()
            val quota = FakeVisitorQuota { VisitorQuotaResult.ALLOWED }
            val requestId = "req-visitor-header-$index"
            val (sse, _) = streamed(mockMvc(service(neverConnected, escalate, quota)), customize(chatRequest().header("X-Request-Id", requestId)))
            assertNotEscalated(sse, what)
            assertEquals(0, escalate.calls.get(), "$what: 실행 자리를 불렀다")
            assertEquals(0, quota.calls.get(), "$what: 계수를 물었다 ${quota.addresses}")
            val lines = logs.lines.filter { it.contains("$requestId:") && it.contains("visitor escalation:") }
            assertEquals(1, lines.size, "$what: ${logs.lines}")
            assertTrue(lines.single().endsWith("visitor escalation: no_address"), "$what: ${lines.single()}")
        }
    }

    @Test
    fun `한도를 넘으면 지금의 llm_unreachable 이고 한도라는 것을 알리지 않는다`() {
        listOf(VisitorQuotaResult.PER_ADDRESS_LIMIT, VisitorQuotaResult.TOTAL_LIMIT, VisitorQuotaResult.COUNTER_UNAVAILABLE).forEach { result ->
            val escalate = FakeEscalate()
            val (sse, _) = streamed(mockMvc(service(neverConnected, escalate, FakeVisitorQuota { result })), chatRequest().header(header, ADDRESS))
            assertEquals("event:error\ndata:{\"code\":\"llm_unreachable\"}\n\n", sse, "$result")
            assertEquals(0, escalate.calls.get(), "$result")
        }
    }

    @Test
    fun `옛 계약의 글자 흐름에서는 머리글이 있어도 넘기지 않는다`() {
        val escalate = FakeEscalate()
        val quota = FakeVisitorQuota { VisitorQuotaResult.ALLOWED }
        val result = mockMvc(service(neverConnected, escalate, quota)).perform(chatRequest(MediaType.TEXT_PLAIN_VALUE).header(header, ADDRESS)).andReturn()
        val deadline = System.currentTimeMillis() + 3_000
        while (System.currentTimeMillis() < deadline && result.response.getContentAsString(Charsets.UTF_8).isEmpty()) Thread.sleep(20)
        Thread.sleep(100)
        assertEquals(0, escalate.calls.get())
        assertEquals(0, quota.calls.get())
    }

    // ---- 머리글로 주인이 될 수 없다 ----

    @Test
    fun `머리글로는 주인이 되지 않는다 - 한도 밖이면 머리글에 무엇을 넣어도 부르지 않는다`() {
        listOf(ADDRESS, ownerMarkValue, "owner", "true").forEachIndexed { index, value ->
            val escalate = FakeEscalate()
            val requestId = "req-visitor-forged-$index"
            streamed(mockMvc(service(neverConnected, escalate, FakeVisitorQuota { VisitorQuotaResult.TOTAL_LIMIT })),
                chatRequest().header(header, value).header("X-Request-Id", requestId))
            assertEquals(0, escalate.calls.get(), "머리글 '$value' 로 넘어갔다")
            assertTrue(logs.lines.any { it.contains("$requestId:") && it.contains("owner=false") }, "머리글 '$value': ${logs.lines}")
        }
    }

    @Test
    fun `주인은 머리글이 있어도 계수를 쓰지 않고 한도 밖이어도 넘어간다`() {
        val escalate = FakeEscalate()
        val quota = FakeVisitorQuota { VisitorQuotaResult.TOTAL_LIMIT }
        val (sse, _) = streamed(mockMvc(service(neverConnected, escalate, quota)),
            chatRequest().header(header, ADDRESS).cookie(Cookie(OwnerCookie.NAME, ownerMarkValue)))
        assertEscalated(sse)
        assertEquals(1, escalate.calls.get())
        assertEquals(0, quota.calls.get(), "주인인데 계수를 썼다")
    }

    @Test
    fun `단추는 방문자에게 머리글이 있어도 403 owner_only 이고 부르지 않는다`() {
        val escalate = FakeEscalate()
        val quota = FakeVisitorQuota { VisitorQuotaResult.ALLOWED }
        val response: MockHttpServletResponse = mockMvc(service(FakeStream {}, escalate, quota)).perform(
            post("/api/chat/escalate").contentType(MediaType.APPLICATION_JSON).content(body).header(header, ADDRESS)).andReturn().response
        assertEquals(403, response.status, response.contentAsString)
        assertTrue(response.contentAsString.contains("\"owner_only\""), response.contentAsString)
        assertEquals(0, escalate.calls.get())
        assertEquals(0, quota.calls.get())
    }

    // ---- 로컬이 살아 있으면 ----

    @Test
    fun `로컬이 살아 있으면 방문자 주소 머리글이 있어도 SSE 가 지금과 바이트까지 같고 계수를 묻지 않는다`() {
        val escalate = FakeEscalate()
        val quota = FakeVisitorQuota { VisitorQuotaResult.ALLOWED }
        val local = FakeStream { onEvent -> listOf(ChatEvent.Queued(2), ChatEvent.Start, ChatEvent.Token("안녕\n하세요"), ChatEvent.Done).forEach(onEvent) }
        val (sse, _) = streamed(mockMvc(service(local, escalate, quota)), chatRequest().header(header, ADDRESS))
        assertEquals(
            "event:queued\ndata:{\"position\":2}\n\nevent:start\ndata:{}\n\nevent:token\ndata:{\"text\":\"안녕\\n하세요\"}\n\nevent:done\ndata:{}\n\n",
            sse,
        )
        assertEquals(0, escalate.calls.get())
        assertEquals(0, quota.calls.get())
    }

    // ---- 주소가 새지 않는다 ----

    @Test
    fun `주소도 해시도 응답과 이력과 로그에 없고 방문자의 Claude 답은 이력에 출처 claude 로 남는다`() {
        val history = EscalateFixtures.FakeRedis()
        val counter = AtomicFakeRedis()
        val quota = RedisVisitorQuota(counter.redis, 20, 5, HASH_KEY, Clock.systemUTC())
        val escalate = FakeEscalate()
        val (sse, result) = streamed(mockMvc(service(neverConnected, escalate, quota, history)),
            chatRequest().header(header, ADDRESS).header("X-Request-Id", "req-visitor-leak"))
        assertEscalated(sse)
        assertEquals(1, escalate.calls.get())

        val hash = VisitorQuotaFixtures.hmacHex(HASH_KEY, ADDRESS)
        val responseHeaders = result.response.headerNames.flatMap { name -> result.response.getHeaders(name).map { "$name: $it" } }
        val places = mapOf(
            "응답" to listOf(sse) + responseHeaders,
            "이력" to history.commands.flatMap { it.values + it.key },
            "로그" to logs.lines,
        )
        places.forEach { (place, texts) ->
            assertTrue(texts.none { it.contains(ADDRESS) || it.contains(hash) }, "$place 에 주소나 해시가 있다: $texts")
        }
        val command = history.commands.single()
        assertEquals("rightPushAll", command.name)
        assertTrue(command.values[1].contains("\"source\":\"claude\""), command.values.toString())
        assertTrue(logs.lines.any { it.contains("req-visitor-leak:") && it.endsWith("visitor escalation: allowed") }, logs.lines.toString())
    }

    // ---- 옛 글자 흐름의 no_address ----

    @Test
    fun `옛 글자 흐름에서 연결된 뒤에 실패하면 no_address 를 남기지 않는다`() {
        val escalate = FakeEscalate()
        val quota = FakeVisitorQuota { VisitorQuotaResult.ALLOWED }
        val connectedThenFailed = FakeStream { throw LlmUnreachable(java.io.IOException("no bytes"), neverConnected = false) }
        val requestId = "req-visitor-plain-connected"
        val result = mockMvc(service(connectedThenFailed, escalate, quota))
            .perform(chatRequest(MediaType.TEXT_PLAIN_VALUE).header("X-Request-Id", requestId)).andReturn()
        val deadline = System.currentTimeMillis() + 3_000
        while (System.currentTimeMillis() < deadline && !result.response.getContentAsString(Charsets.UTF_8).contains("[오류]")) Thread.sleep(20)
        Thread.sleep(100)
        assertTrue(logs.lines.any { it.contains("$requestId:") && it.contains("chat failed: LlmUnreachable") }, "준비: 실패의 줄이 없다 ${logs.lines}")
        assertTrue(result.response.getContentAsString(Charsets.UTF_8).contains("[오류]"), result.response.getContentAsString(Charsets.UTF_8))
        assertEquals(0, escalate.calls.get())
        assertEquals(0, quota.calls.get())
        assertEquals(emptyList<String>(), logs.lines.filter { it.contains("$requestId:") && it.contains("visitor escalation:") })
    }
}
