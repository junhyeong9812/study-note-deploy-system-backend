package xyz.junproject.backend.chat.usecase

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import xyz.junproject.backend.chat.usecase.EscalateFixtures.ANSWER
import xyz.junproject.backend.chat.usecase.EscalateFixtures.DOC_PATH
import xyz.junproject.backend.chat.usecase.EscalateFixtures.QUESTION
import xyz.junproject.backend.chat.usecase.EscalateFixtures.SESSION
import xyz.junproject.backend.chat.usecase.VisitorQuotaFixtures.ADDRESS
import xyz.junproject.backend.content.domain.DocumentSection
import xyz.junproject.backend.progress.LogCapture
import java.io.IOException
import java.net.ConnectException
import java.time.Instant

/**
 * LLM 서버의 상태에 따른 길 고르기(명세 2절 task 04) — 실제 [ChatService] 에 가짜 로컬 모델 · 가짜 실행 자리 · 가짜 한도 · 옮기는 시계와
 * 가짜 헬스로 상태를 옮긴 [LlmServerStateKeeper].
 * - 꺼짐이면 채팅 · 학습 채팅은 로컬을 부르지 않고(부른 수 0) 곧바로 넘김의 판정으로 간다. 넘길 수 있으면 넘기고, 넘길 수 없으면
 *   "켜짐 + 로컬이 연결 단계에서 실패"와 사건 · 던진 것의 종류 · 그 요청의 로그가 같다(두 실행을 나란히 견준다).
 * - 넘김의 조건(실행 자리 · 남은 시간 20초 · 주인 · 주소와 계수)과 한도의 계수는 꺼짐에서도 그대로다.
 * - 켜짐 · 알 수 없음이면 로컬을 먼저 시도한다 · 바쁜 것(연결된 뒤의 실패 · 오류 사건)은 상태를 바꾸지 않고 넘기지 않는다.
 */
class LlmServerDownRoutingTest {
    private val logs = LogCapture()
    @AfterEach fun closeLogs() = logs.close()

    private val now: Instant = Instant.parse("2026-12-14T03:00:00Z")
    private val clock = MovableClock(now)

    private val studyTopic = "cs/algorithm/06-binary-search"
    private val studyView = StudyChatView(listOf(DocumentSection("intro", "", null, 2, "# 정리\n${EscalateFixtures.DOCUMENT_MARK} 본문\n")), null, emptyMap())
    private val studyChatPort = object : StudyChatPort {
        override fun viewFor(requestId: String, visitorToken: String?, topic: String): StudyChatView = studyView
    }

    private fun service(stream: FakeStream, escalate: EscalatePort, quota: VisitorQuotaPort, llmServer: LlmServerStateKeeper) =
        ChatService(EscalateFixtures.source(), stream, escalate, EscalateFixtures.FakeRedis().redis, logs.requestLog, EscalateFixtures.objectMapper, clock,
            quota, studyChat = studyChatPort, llmServer = llmServer)

    private fun neverConnected() = FakeStream { throw LlmUnreachable(ConnectException("Connection refused"), neverConnected = true) }
    private fun liveLocal() = FakeStream { onEvent -> listOf(ChatEvent.Start, ChatEvent.Token("로컬"), ChatEvent.Done).forEach(onEvent) }

    /** 채팅의 두 입구 */
    private enum class Entry(val word: String) { WIKI("위키 채팅"), STUDY("학습 채팅") }

    /** 한 요청의 결과 — 사건 · 던진 것의 종류 · 그 요청이 남긴 로그(추적 ID 를 뺀 글) */
    private data class Outcome(val events: List<ChatEvent>, val thrown: String?, val requestLines: List<String>)

    private fun run(service: ChatService, entry: Entry, owner: Boolean, visitorAddress: String?, requestId: String,
                    receivedAt: Instant = now): Outcome {
        val events = mutableListOf<ChatEvent>()
        val thrown = try {
            when (entry) {
                Entry.WIKI -> service.chat(requestId, SESSION, DOC_PATH, QUESTION, owner, receivedAt, visitorAddress) { events += it }
                Entry.STUDY -> service.studyChat(requestId, SESSION, DOC_PATH, QUESTION, studyTopic, owner, receivedAt, visitorAddress) { events += it }
            }
            null
        } catch (error: Throwable) { error }
        val lines = logs.lines.filter { it.contains("$requestId:") }.map { it.replace("$requestId:", "<request>:") }
        return Outcome(events, thrown?.javaClass?.name, lines)
    }

    private fun runner() = FakeEscalate(available = true, autoEscalation = true)
    private fun nowhere() = FakeEscalate(available = false, autoEscalation = false)
    private fun buttonOnly() = FakeEscalate(available = true, autoEscalation = false)

    // ---- 순수 함수 ----

    @Test
    fun `꺼져 있으면 로컬을 시도하지 않는다 - 로컬을 부르기 전의 길 아홉 칸`() {
        val expected = mapOf(
            (LocalModelUse.CHAT to LlmServerState.UNKNOWN) to LocalRoute.LOCAL_FIRST,
            (LocalModelUse.CHAT to LlmServerState.UP) to LocalRoute.LOCAL_FIRST,
            (LocalModelUse.CHAT to LlmServerState.DOWN) to LocalRoute.SKIP_LOCAL,
            (LocalModelUse.QUIZ_OPINION to LlmServerState.UNKNOWN) to LocalRoute.LOCAL_FIRST,
            (LocalModelUse.QUIZ_OPINION to LlmServerState.UP) to LocalRoute.LOCAL_FIRST,
            (LocalModelUse.QUIZ_OPINION to LlmServerState.DOWN) to LocalRoute.SKIP_LOCAL,
            (LocalModelUse.QUERY_REWRITE to LlmServerState.UNKNOWN) to LocalRoute.LOCAL_FIRST,
            (LocalModelUse.QUERY_REWRITE to LlmServerState.UP) to LocalRoute.LOCAL_FIRST,
            (LocalModelUse.QUERY_REWRITE to LlmServerState.DOWN) to LocalRoute.SKIP,
        )
        assertEquals(LocalModelUse.entries.size * LlmServerState.entries.size, expected.size)
        val actual = LocalModelUse.entries.flatMap { use -> LlmServerState.entries.map { state -> (use to state) to EscalationDecision.beforeLocal(use, state) } }.toMap()
        assertEquals(expected, actual)
    }

    // ---- 넘길 수 있으면 ----

    @Test
    fun `꺼져 있으면 로컬을 시도하지 않는다 - 넘길 수 있으면 로컬을 부르지 않고 넘긴다`() {
        val wrong = mutableListOf<String>()
        for (entry in Entry.entries) for ((who, owner, address) in listOf(Triple("주인", true, null), Triple("주소를 아는 방문자", false, ADDRESS))) {
            // 꺼짐: 로컬을 부르지 않는다
            val downStream = liveLocal()
            val downEscalate = runner()
            val quota = FakeVisitorQuota { VisitorQuotaResult.ALLOWED }
            val llmServer = SteeredLlmServer.at(LlmServerState.DOWN, logs.requestLog).keeper
            val down = run(service(downStream, downEscalate, quota, llmServer), entry, owner, address, "req-down-${entry.name}-$owner")
            val cell = "${entry.word} · $who"
            if (downStream.calls.get() != 0) wrong += "$cell: 꺼짐인데 로컬을 ${downStream.calls.get()}번 불렀다"
            if (downEscalate.calls.get() != 1) wrong += "$cell: 꺼짐인데 넘기지 않았다 — 실행 자리 호출 ${downEscalate.calls.get()}"
            if (down.events != listOf(ChatEvent.Escalated, ChatEvent.Token(ANSWER), ChatEvent.Done)) wrong += "$cell: 사건 ${down.events}"
            if (down.thrown != null) wrong += "$cell: 던졌다 ${down.thrown}"
            if (llmServer.state != LlmServerState.DOWN) wrong += "$cell: 상태가 바뀌었다 ${llmServer.state}"

            // 대조 — 켜짐이면 같은 가짜 로컬을 한 번 부르고 넘기지 않는다
            val upStream = liveLocal()
            val upEscalate = runner()
            val up = run(service(upStream, upEscalate, FakeVisitorQuota { VisitorQuotaResult.ALLOWED }, SteeredLlmServer.at(LlmServerState.UP, logs.requestLog).keeper),
                entry, owner, address, "req-up-${entry.name}-$owner")
            if (upStream.calls.get() != 1) wrong += "$cell: 켜짐인데 로컬을 ${upStream.calls.get()}번 불렀다"
            if (upEscalate.calls.get() != 0) wrong += "$cell: 켜짐에서 로컬이 답했는데 넘겼다"
            if (up.events != listOf(ChatEvent.Start, ChatEvent.Token("로컬"), ChatEvent.Done)) wrong += "$cell: 켜짐의 사건 ${up.events}"
        }
        assertEquals(emptyList<String>(), wrong)
    }

    // ---- 꺼짐 = 켜짐 + 연결 단계의 실패 (나란히) ----

    @Test
    fun `꺼져 있으면 로컬을 시도하지 않는다 - 넘김의 판정은 켜짐에서 연결 단계에 실패한 것과 칸마다 같다`() {
        data class Place(val word: String, val make: () -> FakeEscalate)
        val places = listOf(Place("실행 자리", ::runner), Place("실행 자리 없음", ::nowhere), Place("단추만", ::buttonOnly))
        val callers = listOf(Triple("주인", true, null), Triple("주소를 아는 방문자", false, ADDRESS), Triple("주소 없는 방문자", false, null))
        val quotas = listOf<Pair<String, () -> VisitorQuotaResult>>(
            "계수 열림" to { VisitorQuotaResult.ALLOWED },
            "주소마다의 한도" to { VisitorQuotaResult.PER_ADDRESS_LIMIT },
            "계수가 던짐" to { throw IllegalStateException("counter broke") },
        )
        val times = listOf("20초 남음" to now.minusSeconds(150), "20초 미만" to now.minusSeconds(150).minusMillis(1))
        val wrong = mutableListOf<String>()
        var escalatedCells = 0
        var refusedCells = 0
        var cellIndex = 0
        for (entry in Entry.entries) for (place in places) for ((who, owner, address) in callers) for ((quotaWord, quotaAnswer) in quotas)
            for ((timeWord, receivedAt) in times) {
                cellIndex += 1
                val cell = "${entry.word} · ${place.word} · $who · $quotaWord · $timeWord"
                fun once(state: LlmServerState): Triple<Outcome, FakeStream, Pair<FakeEscalate, FakeVisitorQuota>> {
                    val stream = neverConnected()
                    val escalate = place.make()
                    val quota = FakeVisitorQuota { quotaAnswer() }
                    val outcome = run(service(stream, escalate, quota, SteeredLlmServer.at(state, logs.requestLog).keeper), entry, owner, address,
                        "req-side-$cellIndex-${state.word}", receivedAt)
                    return Triple(outcome, stream, escalate to quota)
                }
                val (down, downStream, downCalls) = once(LlmServerState.DOWN)
                val (up, upStream, upCalls) = once(LlmServerState.UP)
                if (downStream.calls.get() != 0) wrong += "$cell: 꺼짐인데 로컬을 불렀다"
                if (upStream.calls.get() != 1) wrong += "$cell: 준비 — 켜짐인데 로컬을 ${upStream.calls.get()}번 불렀다"
                if (down != up) wrong += "$cell: 꺼짐 $down ≠ 켜짐+연결 실패 $up"
                if (downCalls.first.calls.get() != upCalls.first.calls.get()) wrong += "$cell: 실행 자리 호출 ${downCalls.first.calls.get()} ≠ ${upCalls.first.calls.get()}"
                if (downCalls.second.calls.get() != upCalls.second.calls.get()) wrong += "$cell: 계수를 물은 수 ${downCalls.second.calls.get()} ≠ ${upCalls.second.calls.get()}"
                if (downCalls.first.calls.get() == 1) escalatedCells += 1
                if (down.thrown == LlmUnreachable::class.java.name) refusedCells += 1
            }
        assertEquals(emptyList<String>(), wrong)
        // 대조 — 표에 넘긴 칸과 llm_unreachable 로 끝난 칸이 모두 있다(같다는 것이 둘 다 비어서가 아니다)
        assertTrue(escalatedCells > 0 && refusedCells > 0, "넘긴 칸 $escalatedCells · 넘기지 않은 칸 $refusedCells")
        assertTrue(logs.lines.any { it.contains("visitor escalation: no_address") } && logs.lines.any { it.contains("visitor escalation: per_address_limit") },
            "준비: 방문자의 로그가 견줌에 들지 않았다")
    }

    @Test
    fun `꺼져 있으면 로컬을 시도하지 않는다 - 넘길 수 없는 칸은 llm_unreachable 이고 같은 로그를 남긴다`() {
        data class Case(val word: String, val escalate: () -> FakeEscalate, val owner: Boolean, val address: String?, val quota: VisitorQuotaResult,
                        val visitorLine: String?)
        val cases = listOf(
            Case("실행 자리 없음 · 주인", ::nowhere, true, null, VisitorQuotaResult.ALLOWED, null),
            Case("주소 없는 방문자", ::runner, false, null, VisitorQuotaResult.ALLOWED, "visitor escalation: no_address"),
            Case("계수 닫힘", ::runner, false, ADDRESS, VisitorQuotaResult.TOTAL_LIMIT, "visitor escalation: total_limit"),
        )
        val wrong = mutableListOf<String>()
        for (entry in Entry.entries) for (case in cases) {
            val cell = "${entry.word} · ${case.word}"
            val outcomes = listOf(LlmServerState.DOWN, LlmServerState.UP).map { state ->
                val stream = neverConnected()
                val escalate = case.escalate()
                val outcome = run(service(stream, escalate, FakeVisitorQuota { case.quota }, SteeredLlmServer.at(state, logs.requestLog).keeper),
                    entry, case.owner, case.address, "req-refused-${entry.name}-${case.word.hashCode()}-${state.word}")
                if (escalate.calls.get() != 0) wrong += "$cell · ${state.word}: 실행 자리를 불렀다"
                if (state == LlmServerState.DOWN && stream.calls.get() != 0) wrong += "$cell: 꺼짐인데 로컬을 불렀다"
                outcome
            }
            val (down, up) = outcomes
            if (down.thrown != LlmUnreachable::class.java.name) wrong += "$cell: llm_unreachable 로 끝나지 않았다 — ${down.thrown}"
            if (down.events.isNotEmpty()) wrong += "$cell: 사건이 나갔다 ${down.events}"
            if (down != up) wrong += "$cell: 꺼짐 $down ≠ 켜짐+연결 실패 $up"
            val visitorLines = down.requestLines.filter { it.contains("visitor escalation:") }
            if (case.visitorLine == null) { if (visitorLines.isNotEmpty()) wrong += "$cell: 방문자의 줄 $visitorLines" }
            else if (visitorLines.size != 1 || !visitorLines.single().endsWith(case.visitorLine)) wrong += "$cell: 방문자의 줄 $visitorLines"
        }
        assertEquals(emptyList<String>(), wrong)
    }

    // ---- 조건과 한도 ----

    @Test
    fun `꺼져 있어도 넘김의 조건과 한도는 그대로다`() {
        for (entry in Entry.entries) {
            fun down(escalate: FakeEscalate, quota: FakeVisitorQuota, owner: Boolean, address: String?, receivedAt: Instant = now, tag: String): Outcome {
                val stream = neverConnected()
                val outcome = run(service(stream, escalate, quota, SteeredLlmServer.at(LlmServerState.DOWN, logs.requestLog).keeper), entry, owner, address,
                    "req-limit-${entry.name}-$tag", receivedAt)
                assertEquals(0, stream.calls.get(), "${entry.word} · $tag: 꺼짐인데 로컬을 불렀다")
                return outcome
            }
            val word = entry.word

            // 주인은 계수를 묻지 않고 넘긴다
            val ownerEscalate = runner(); val ownerQuota = FakeVisitorQuota()
            down(ownerEscalate, ownerQuota, owner = true, address = null, tag = "owner")
            assertEquals(1, ownerEscalate.calls.get(), "$word: 주인을 넘기지 않았다")
            assertEquals(0, ownerQuota.calls.get(), "$word: 주인인데 계수를 물었다")

            // 주소를 아는 방문자는 계수를 한 번 센 뒤에 넘긴다
            val visitorEscalate = runner(); val visitorQuota = FakeVisitorQuota { VisitorQuotaResult.ALLOWED }.watch(visitorEscalate)
            val visitor = down(visitorEscalate, visitorQuota, owner = false, address = ADDRESS, tag = "visitor")
            assertEquals(listOf(ADDRESS), visitorQuota.addresses, "$word: 계수를 한 번 묻지 않았다")
            assertEquals(listOf(0), visitorQuota.escalateCallsAtAsk, "$word: 세기 전에 불렀다")
            assertEquals(1, visitorEscalate.calls.get())
            assertTrue(visitor.requestLines.any { it.endsWith("visitor escalation: allowed") }, "$word: ${visitor.requestLines}")

            // 계수가 닫히면 넘기지 않는다
            val closedEscalate = runner(); val closedQuota = FakeVisitorQuota { VisitorQuotaResult.PER_ADDRESS_LIMIT }
            val closed = down(closedEscalate, closedQuota, owner = false, address = ADDRESS, tag = "closed")
            assertEquals(1, closedQuota.calls.get())
            assertEquals(0, closedEscalate.calls.get(), "$word: 계수가 닫혔는데 넘겼다")
            assertEquals(LlmUnreachable::class.java.name, closed.thrown)

            // 남은 시간: 꼭 20초면 넘기고 20초 미만이면 넘기지 않으며 계수도 묻지 않는다
            val exactEscalate = runner()
            down(exactEscalate, FakeVisitorQuota(), owner = true, address = null, receivedAt = now.minusSeconds(150), tag = "exact")
            assertEquals(1, exactEscalate.calls.get(), "$word: 20초가 남았는데 넘기지 않았다")
            for ((who, owner, address) in listOf(Triple("주인", true, null), Triple("방문자", false, ADDRESS))) {
                val lateEscalate = runner(); val lateQuota = FakeVisitorQuota()
                val late = down(lateEscalate, lateQuota, owner, address, receivedAt = now.minusSeconds(150).minusMillis(1), tag = "late-$owner")
                assertEquals(0, lateEscalate.calls.get(), "$word · $who: 20초 미만인데 넘겼다")
                assertEquals(0, lateQuota.calls.get(), "$word · $who: 20초 미만인데 계수를 물었다")
                assertEquals(LlmUnreachable::class.java.name, late.thrown)
            }

            // 실행 자리가 없으면(단추만인 곳도) 넘기지 않고 계수를 묻지 않는다
            for ((placeWord, escalate) in listOf("실행 자리 없음" to nowhere(), "단추만" to buttonOnly())) {
                val quota = FakeVisitorQuota()
                val outcome = down(escalate, quota, owner = false, address = ADDRESS, tag = "place-${placeWord.hashCode()}")
                val ownerOutcome = down(escalate, quota, owner = true, address = null, tag = "place-owner-${placeWord.hashCode()}")
                assertEquals(0, escalate.calls.get(), "$word · $placeWord: 넘겼다")
                assertEquals(0, quota.calls.get(), "$word · $placeWord: 계수를 물었다")
                assertEquals(LlmUnreachable::class.java.name, outcome.thrown)
                assertEquals(LlmUnreachable::class.java.name, ownerOutcome.thrown)
            }
        }
    }

    // ---- 켜짐 · 알 수 없음 ----

    @Test
    fun `새 자리는 알 수 없음에서 시작해 로컬을 먼저 시도한다`() {
        for (entry in Entry.entries) {
            val fresh = SteeredLlmServer(logs.requestLog).keeper
            assertEquals(LlmServerState.UNKNOWN, fresh.state)
            val local = liveLocal()
            val escalate = runner()
            val answered = run(service(local, escalate, FakeVisitorQuota(), fresh), entry, owner = true, visitorAddress = null, requestId = "req-fresh-${entry.name}")
            assertEquals(1, local.calls.get(), "${entry.word}: 알 수 없음인데 로컬을 부르지 않았다")
            assertEquals(0, escalate.calls.get())
            assertEquals(listOf(ChatEvent.Start, ChatEvent.Token("로컬"), ChatEvent.Done), answered.events)

            // 알 수 없음에서 연결 단계에 실패하면 지금처럼 넘긴다
            val failing = neverConnected()
            val escalateAfter = runner()
            val escalated = run(service(failing, escalateAfter, FakeVisitorQuota(), SteeredLlmServer(logs.requestLog).keeper), entry, owner = true,
                visitorAddress = null, requestId = "req-fresh-fail-${entry.name}")
            assertEquals(1, failing.calls.get())
            assertEquals(1, escalateAfter.calls.get())
            assertEquals(listOf(ChatEvent.Escalated, ChatEvent.Token(ANSWER), ChatEvent.Done), escalated.events)
        }
        // 받지 않고 만든 서비스(늘 알 수 없음)도 로컬을 먼저 시도한다
        val local = liveLocal()
        ChatService(EscalateFixtures.source(), local, runner(), EscalateFixtures.FakeRedis().redis, logs.requestLog, EscalateFixtures.objectMapper, clock)
            .chat("req-default-1", SESSION, DOC_PATH, QUESTION, true, now) {}
        assertEquals(1, local.calls.get())
    }

    @Test
    fun `헬스는 200 인데 요청이 연결 단계에서 실패하면 지금처럼 넘긴다`() {
        for (entry in Entry.entries) {
            val steered = SteeredLlmServer.at(LlmServerState.UP, logs.requestLog)
            val stream = neverConnected()
            val escalate = runner()
            val outcome = run(service(stream, escalate, FakeVisitorQuota(), steered.keeper), entry, owner = true, visitorAddress = null,
                requestId = "req-up-fail-${entry.name}")
            assertEquals(1, stream.calls.get(), "${entry.word}: 켜짐인데 로컬을 부르지 않았다")
            assertEquals(1, escalate.calls.get(), "${entry.word}: 연결 단계에서 실패했는데 넘기지 않았다")
            assertEquals(listOf(ChatEvent.Escalated, ChatEvent.Token(ANSWER), ChatEvent.Done), outcome.events)
        }
    }

    @Test
    fun `실행 자리가 없는데 꺼짐이면 로컬을 부르지 않고 llm_unreachable 이다`() {
        for (entry in Entry.entries) for (owner in listOf(true, false)) {
            val stream = liveLocal()
            val escalate = nowhere()
            val quota = FakeVisitorQuota()
            val outcome = run(service(stream, escalate, quota, SteeredLlmServer.at(LlmServerState.DOWN, logs.requestLog).keeper), entry, owner,
                if (owner) null else ADDRESS, "req-nowhere-${entry.name}-$owner")
            assertEquals(0, stream.calls.get(), "${entry.word}: 꺼짐인데 로컬을 불렀다")
            assertEquals(0, escalate.calls.get())
            assertEquals(0, quota.calls.get())
            assertEquals(LlmUnreachable::class.java.name, outcome.thrown, "${entry.word}: ${outcome.events}")
            assertEquals(emptyList<ChatEvent>(), outcome.events)
        }
    }

    // ---- 바쁨 ----

    @Test
    fun `바쁜 것은 꺼짐이 아니다 - 켜짐에서 연결된 뒤의 실패와 오류 사건은 상태를 바꾸지 않고 넘기지 않는다`() {
        val busy = listOf<Pair<String, (onEvent: (ChatEvent) -> Unit) -> Unit>>(
            "연결 직후 끊김" to { throw LlmUnreachable(IOException("HTTP/1.1 header parser received no bytes"), neverConnected = false) },
            "줄이 가득 참" to { onEvent -> onEvent(ChatEvent.Queued(9)); onEvent(ChatEvent.Error("queue_full")) },
            "시작 뒤 upstream" to { onEvent -> onEvent(ChatEvent.Start); onEvent(ChatEvent.Error("upstream")) },
        )
        val wrong = mutableListOf<String>()
        for (entry in Entry.entries) for ((word, behave) in busy) for (owner in listOf(true, false)) {
            val steered = SteeredLlmServer.at(LlmServerState.UP, logs.requestLog)
            val escalate = runner()
            val quota = FakeVisitorQuota { VisitorQuotaResult.ALLOWED }
            val stream = FakeStream(behave)
            run(service(stream, escalate, quota, steered.keeper), entry, owner, if (owner) null else ADDRESS, "req-busy-${entry.name}-${word.hashCode()}-$owner")
            val cell = "${entry.word} · $word · ${if (owner) "주인" else "방문자"}"
            if (stream.calls.get() != 1) wrong += "$cell: 로컬을 ${stream.calls.get()}번 불렀다"
            if (escalate.calls.get() != 0) wrong += "$cell: 넘겼다"
            if (quota.calls.get() != 0) wrong += "$cell: 계수를 물었다"
            if (steered.keeper.state != LlmServerState.UP) wrong += "$cell: 상태가 ${steered.keeper.state} 로 바뀌었다"
        }
        assertEquals(emptyList<String>(), wrong)
    }
}
