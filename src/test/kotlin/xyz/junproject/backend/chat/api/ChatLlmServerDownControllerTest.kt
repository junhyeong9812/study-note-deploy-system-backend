package xyz.junproject.backend.chat.api

import jakarta.servlet.http.Cookie
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import tools.jackson.databind.ObjectMapper
import xyz.junproject.backend.chat.usecase.ChatEvent
import xyz.junproject.backend.chat.usecase.ChatService
import xyz.junproject.backend.chat.usecase.EscalateFixtures
import xyz.junproject.backend.chat.usecase.FakeEscalate
import xyz.junproject.backend.chat.usecase.FakeStream
import xyz.junproject.backend.chat.usecase.FakeVisitorQuota
import xyz.junproject.backend.chat.usecase.LlmServerState
import xyz.junproject.backend.chat.usecase.LlmUnreachable
import xyz.junproject.backend.chat.usecase.SteeredLlmServer
import xyz.junproject.backend.chat.usecase.VisitorQuotaFixtures
import xyz.junproject.backend.chat.usecase.VisitorQuotaResult
import xyz.junproject.backend.owner.api.OwnerCookie
import xyz.junproject.backend.owner.usecase.OwnerJudge
import xyz.junproject.backend.progress.LogCapture
import xyz.junproject.backend.shared.api.GlobalErrorHandler
import java.net.ConnectException
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

/**
 * 꺼짐일 때 채팅 경로의 답(명세 2절 task 04) — 실제 [ChatController] · [ChatService] 에 가짜 로컬 모델 · 가짜 실행 자리 · 가짜 한도,
 * 가짜 헬스로 상태를 옮긴 간직하는 쪽. 같은 요청을 "꺼짐"과 "켜짐 + 로컬이 연결 단계에서 실패"로 나란히 보내 본문 · 로그를 견준다.
 * - SSE: 넘길 수 있으면 `escalated` → `token` → `done`(로컬 호출 0) · 넘길 수 없으면 `error{llm_unreachable}`.
 * - 옛 계약의 글자 흐름(text/plain): 꺼짐이어도 넘기지 않고 실패의 글 한 줄(로컬 호출 0).
 */
class ChatLlmServerDownControllerTest {
    private val logs = LogCapture()
    @AfterEach fun closeLogs() = logs.close()

    private val ownerSecret = "0123456789abcdef0123456789abcdef"
    private val ownerMarkValue = "ow1.1764000000000.SsdDQjHHXxd2qHi5SeD58PoS0zumVJNEKlcZgUAgM54"
    private val judge = OwnerJudge(ownerSecret, Clock.fixed(Instant.ofEpochMilli(1_764_000_000_000L).plusSeconds(60), ZoneOffset.UTC), logs.requestLog)
    private val failureText = "\n[오류] 응답 생성에 실패했습니다. 잠시 후 다시 시도해주세요."
    private val body = """{"doc_path":"${EscalateFixtures.DOC_PATH}","question":"질문"}"""

    private fun neverConnected() = FakeStream { throw LlmUnreachable(ConnectException("refused"), neverConnected = true) }

    private fun mockMvc(stream: FakeStream, escalate: FakeEscalate, quota: FakeVisitorQuota, state: LlmServerState): MockMvc {
        val service = ChatService(EscalateFixtures.source(), stream, escalate, EscalateFixtures.FakeRedis().redis, logs.requestLog, EscalateFixtures.objectMapper,
            Clock.systemUTC(), quota, llmServer = SteeredLlmServer.at(state, logs.requestLog).keeper)
        return MockMvcBuilders.standaloneSetup(ChatController(service, logs.requestLog, ObjectMapper(), judge))
            .setControllerAdvice(GlobalErrorHandler(logs.requestLog)).build()
    }

    private enum class Caller(val word: String) { OWNER("주인"), VISITOR_WITH_ADDRESS("주소를 아는 방문자"), VISITOR_WITHOUT_ADDRESS("주소 없는 방문자") }

    private fun request(caller: Caller, accept: String, requestId: String): MockHttpServletRequestBuilder =
        post("/api/chat").contentType(MediaType.APPLICATION_JSON).accept(accept).content(body).header("X-Request-Id", requestId).apply {
            when (caller) {
                Caller.OWNER -> cookie(Cookie(OwnerCookie.NAME, ownerMarkValue))
                Caller.VISITOR_WITH_ADDRESS -> header("X-Visitor-Address", VisitorQuotaFixtures.ADDRESS)
                Caller.VISITOR_WITHOUT_ADDRESS -> Unit
            }
        }

    /** 한 요청 — 본문(끝까지 기다린다)과 그 요청의 로그(추적 ID 를 뺀 글) */
    private fun send(mockMvc: MockMvc, request: MockHttpServletRequestBuilder, requestId: String, finished: (String) -> Boolean): Pair<String, List<String>> {
        val result = mockMvc.perform(request).andReturn()
        val deadline = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < deadline && !finished(result.response.getContentAsString(Charsets.UTF_8))) Thread.sleep(20)
        Thread.sleep(100)
        val lines = logs.lines.filter { it.contains("$requestId:") }.map { it.replace("$requestId:", "<request>:").replace(Regex("duration_ms=\\d+"), "duration_ms=<n>") }
        return result.response.getContentAsString(Charsets.UTF_8) to lines
    }

    /** 끝 사건(done · error)의 블록이 빈 줄로 닫혔다 — `event:` 줄만 써지고 `data:` 줄이 아직인 순간을 끝으로 보지 않는다 */
    private val sseFinished = { text: String ->
        val lastEvent = maxOf(text.lastIndexOf("event:done"), text.lastIndexOf("event:error"))
        lastEvent >= 0 && text.indexOf("\n\n", lastEvent) >= 0
    }

    @Test
    fun `꺼져 있으면 로컬을 시도하지 않는다 - SSE 에서 넘길 수 있으면 넘기고 없으면 켜짐에서 연결 단계에 실패한 것과 본문과 로그가 같다`() {
        data class Case(val caller: Caller, val runner: Boolean, val quota: VisitorQuotaResult, val escalates: Boolean)
        val cases = listOf(
            Case(Caller.OWNER, runner = true, quota = VisitorQuotaResult.ALLOWED, escalates = true),
            Case(Caller.VISITOR_WITH_ADDRESS, runner = true, quota = VisitorQuotaResult.ALLOWED, escalates = true),
            Case(Caller.OWNER, runner = false, quota = VisitorQuotaResult.ALLOWED, escalates = false),
            Case(Caller.VISITOR_WITHOUT_ADDRESS, runner = true, quota = VisitorQuotaResult.ALLOWED, escalates = false),
            Case(Caller.VISITOR_WITH_ADDRESS, runner = true, quota = VisitorQuotaResult.TOTAL_LIMIT, escalates = false),
        )
        val wrong = mutableListOf<String>()
        cases.forEachIndexed { index, case ->
            val cell = "${case.caller.word} · 실행 자리 ${if (case.runner) "있음" else "없음"} · ${case.quota.word}"
            val results = listOf(LlmServerState.DOWN, LlmServerState.UP).map { state ->
                val stream = neverConnected()
                val escalate = FakeEscalate(available = case.runner, autoEscalation = case.runner)
                val quota = FakeVisitorQuota { case.quota }
                val requestId = "req-sse-$index-${state.word}"
                val (text, lines) = send(mockMvc(stream, escalate, quota, state), request(case.caller, MediaType.TEXT_EVENT_STREAM_VALUE, requestId), requestId, sseFinished)
                if (state == LlmServerState.DOWN && stream.calls.get() != 0) wrong += "$cell: 꺼짐인데 로컬을 불렀다"
                if (state == LlmServerState.UP && stream.calls.get() != 1) wrong += "$cell: 준비 — 켜짐인데 로컬을 ${stream.calls.get()}번 불렀다"
                if (escalate.calls.get() != (if (case.escalates) 1 else 0)) wrong += "$cell · ${state.word}: 실행 자리 호출 ${escalate.calls.get()}"
                Triple(text, lines, quota.calls.get())
            }
            val (down, up) = results
            if (case.escalates) {
                if (!(down.first.contains("event:escalated") && down.first.contains("event:done"))) wrong += "$cell: 넘기지 않았다 ${down.first}"
            } else {
                if (down.first != "event:error\ndata:{\"code\":\"llm_unreachable\"}\n\n") wrong += "$cell: 본문 '${down.first}'"
            }
            if (down != up) wrong += "$cell: 꺼짐 $down ≠ 켜짐+연결 실패 $up"
        }
        assertEquals(emptyList<String>(), wrong)
    }

    @Test
    fun `꺼져 있으면 로컬을 시도하지 않는다 - 옛 계약의 글자 흐름은 꺼짐에서도 넘기지 않고 켜짐에서 연결 단계에 실패한 것과 같다`() {
        val wrong = mutableListOf<String>()
        for (caller in listOf(Caller.OWNER, Caller.VISITOR_WITH_ADDRESS)) {
            val results = listOf(LlmServerState.DOWN, LlmServerState.UP).map { state ->
                val stream = neverConnected()
                val escalate = FakeEscalate()
                val quota = FakeVisitorQuota { VisitorQuotaResult.ALLOWED }
                val requestId = "req-plain-${caller.name}-${state.word}"
                val (text, lines) = send(mockMvc(stream, escalate, quota, state), request(caller, MediaType.TEXT_PLAIN_VALUE, requestId), requestId) { it.endsWith("시도해주세요.") }
                if (state == LlmServerState.DOWN && stream.calls.get() != 0) wrong += "${caller.word}: 꺼짐인데 로컬을 불렀다"
                if (state == LlmServerState.UP && stream.calls.get() != 1) wrong += "${caller.word}: 준비 — 켜짐인데 로컬을 ${stream.calls.get()}번 불렀다"
                if (escalate.calls.get() != 0) wrong += "${caller.word} · ${state.word}: 넘겼다"
                if (quota.calls.get() != 0) wrong += "${caller.word} · ${state.word}: 계수를 물었다"
                text to lines
            }
            val (down, up) = results
            if (down.first != failureText) wrong += "${caller.word}: 글 '${down.first}'"
            if (!down.second.any { it.contains("chat failed: LlmUnreachable") }) wrong += "${caller.word}: 실패의 로그가 없다 ${down.second}"
            if (down != up) wrong += "${caller.word}: 꺼짐 $down ≠ 켜짐+연결 실패 $up"
        }
        assertEquals(emptyList<String>(), wrong)
    }

    @Test
    fun `실행 자리가 없는데 꺼짐이면 SSE 는 로컬을 부르지 않고 llm_unreachable 이다`() {
        val stream = FakeStream { onEvent -> listOf(ChatEvent.Start, ChatEvent.Token("로컬"), ChatEvent.Done).forEach(onEvent) }
        val escalate = FakeEscalate(available = false, autoEscalation = false)
        val requestId = "req-sse-nowhere"
        val (text, _) = send(mockMvc(stream, escalate, FakeVisitorQuota(), LlmServerState.DOWN),
            request(Caller.OWNER, MediaType.TEXT_EVENT_STREAM_VALUE, requestId), requestId, sseFinished)
        assertEquals("event:error\ndata:{\"code\":\"llm_unreachable\"}\n\n", text)
        assertEquals(0, stream.calls.get())
        assertEquals(0, escalate.calls.get())
    }
}
