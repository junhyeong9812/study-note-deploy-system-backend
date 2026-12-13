package xyz.junproject.backend.chat.usecase

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.data.redis.RedisConnectionFailureException
import xyz.junproject.backend.chat.usecase.EscalateFixtures.ANSWER
import xyz.junproject.backend.chat.usecase.EscalateFixtures.DOC_PATH
import xyz.junproject.backend.chat.usecase.EscalateFixtures.QUESTION
import xyz.junproject.backend.chat.usecase.EscalateFixtures.SESSION
import xyz.junproject.backend.chat.usecase.VisitorQuotaFixtures.ADDRESS
import xyz.junproject.backend.chat.usecase.VisitorQuotaFixtures.HASH_KEY
import xyz.junproject.backend.progress.LogCapture
import xyz.junproject.backend.shared.infra.RedisVisitorQuota
import java.io.IOException
import java.net.ConnectException
import java.time.Instant

/**
 * 방문자의 자동 넘김(명세 2절 불변식 1 · 2 · 3 · 4 · 7 · 11) — `ChatService.chat` 에 가짜 로컬 모델 · 가짜 실행 자리 · 가짜 한도(또는 실제 계수 + 원자 증가를 지키는 가짜 Redis).
 * - 방문자는 ①첫 시도의 연결 단계 실패 ②실행 자리 ③마감까지 20초 이상 ④주소를 앎 ⑤한도 안 — 다섯이 모두 맞을 때만 넘어간다. 계수는 ①②③④가 맞은 순간에만 묻는다.
 * - 한도를 묻고(센 뒤) Claude 를 부른다. 한도 밖 · 주소 없음 · 계수 실패(답 · 던짐)는 닫는다 — 호출 0 · `llm_unreachable`.
 * - 주인은 주소 · 계수 · 설정과 무관하게 지금처럼 넘어가고 계수를 쓰지 않는다.
 * - 로그는 방문자의 결정마다 `visitor escalation: <낱말>` 한 줄 · 주소도 해시도 어느 로그에도 없다.
 */
class VisitorEscalationTest {
    private val logs = LogCapture()
    @AfterEach fun closeLogs() = logs.close()

    private val now: Instant = Instant.parse("2026-12-03T03:00:00Z")
    private val clock = MovableClock(now)

    private fun service(stream: FakeStream, escalate: EscalatePort, quota: VisitorQuotaPort,
                        history: EscalateFixtures.FakeRedis = EscalateFixtures.FakeRedis()) =
        ChatService(EscalateFixtures.source(), stream, escalate, history.redis, logs.requestLog, EscalateFixtures.objectMapper, clock, quota)

    private fun runner() = FakeEscalate(available = true, autoEscalation = true)
    private fun neverConnected() = FakeStream { throw LlmUnreachable(ConnectException("Connection refused"), neverConnected = true) }

    /** 한 요청 — 받은 이벤트와 던진 것 */
    private fun run(service: ChatService, owner: Boolean, visitorAddress: String?, requestId: String = "req-visitor-1",
                    receivedAt: Instant = now): Pair<List<ChatEvent>, Throwable?> {
        val events = mutableListOf<ChatEvent>()
        val thrown = try {
            service.chat(requestId, SESSION, DOC_PATH, QUESTION, owner, receivedAt, visitorAddress) { events += it }
            null
        } catch (error: Throwable) { error }
        return events to thrown
    }

    private fun visitorLines(requestId: String) = logs.lines.filter { it.contains("$requestId:") && it.contains("visitor escalation:") }

    // ---- 넘기는 경우 ----

    @Test
    fun `한도 안의 방문자는 로컬에 연결되지 못하면 Claude 로 넘어간다`() {
        val escalate = runner()
        val quota = FakeVisitorQuota { VisitorQuotaResult.ALLOWED }
        val (events, thrown) = run(service(neverConnected(), escalate, quota), owner = false, visitorAddress = ADDRESS)
        assertNull(thrown, "$thrown")
        assertEquals(listOf(ChatEvent.Escalated, ChatEvent.Token(ANSWER), ChatEvent.Done), events)
        assertEquals(1, escalate.calls.get())
        assertEquals(listOf(ADDRESS), quota.addresses, "계수에 주소가 그대로 가지 않았다")
    }

    @Test
    fun `방문자의 넘김도 마감은 요청을 받은 때부터 170초다`() {
        val escalate = runner()
        val receivedAt = now.minusSeconds(5)
        run(service(neverConnected(), escalate, FakeVisitorQuota()), owner = false, visitorAddress = ADDRESS, receivedAt = receivedAt)
        assertEquals(listOf(receivedAt.plusSeconds(170)), escalate.deadlines)
    }

    // ---- 조건의 표 ----

    private data class Local(val name: String, val connectFailure: Boolean, val behave: (onEvent: (ChatEvent) -> Unit) -> Unit)

    @Test
    fun `방문자는 다섯 조건이 모두 맞을 때만 넘어가고 계수는 넷이 맞은 순간에만 묻는다`() {
        val locals = listOf(
            Local("첫 시도의 연결 거부", true) { throw LlmUnreachable(ConnectException("refused"), neverConnected = true) },
            Local("연결 직후 끊김", false) { throw LlmUnreachable(IOException("no bytes"), neverConnected = false) },
            Local("줄이 가득 참", false) { onEvent -> onEvent(ChatEvent.Queued(9)); onEvent(ChatEvent.Error("queue_full")) },
            Local("로컬의 답", false) { onEvent -> listOf(ChatEvent.Start, ChatEvent.Token("로컬"), ChatEvent.Done).forEach(onEvent) },
        )
        val places = listOf("실행 자리", "없음", "단추만")
        val wrong = mutableListOf<String>()
        for (local in locals) for (place in places) for (enoughTime in listOf(true, false)) for (address in listOf(ADDRESS, null))
            for (allowed in listOf(true, false)) {
                val escalate = when (place) {
                    "실행 자리" -> FakeEscalate(available = true, autoEscalation = true)
                    "없음" -> FakeEscalate(available = false, autoEscalation = false)
                    else -> FakeEscalate(available = true, autoEscalation = false)
                }
                val quota = FakeVisitorQuota { if (allowed) VisitorQuotaResult.ALLOWED else VisitorQuotaResult.TOTAL_LIMIT }
                val receivedAt = if (enoughTime) now else now.minusSeconds(150).minusMillis(1)
                val (events, thrown) = run(service(FakeStream(local.behave), escalate, quota), owner = false, visitorAddress = address, receivedAt = receivedAt)
                val decisionMoment = local.connectFailure && place == "실행 자리" && enoughTime && address != null
                val shouldEscalate = decisionMoment && allowed
                val cell = "${local.name} · $place · 시간 ${if (enoughTime) "넉넉" else "20초 미만"} · 주소 ${address ?: "없음"} · 한도 ${if (allowed) "안" else "밖"}"
                if (escalate.calls.get() != (if (shouldEscalate) 1 else 0)) wrong += "$cell: 실행 자리 호출 ${escalate.calls.get()}"
                if (quota.calls.get() != (if (decisionMoment) 1 else 0)) wrong += "$cell: 계수를 물은 수 ${quota.calls.get()}"
                if (shouldEscalate) {
                    if (events != listOf(ChatEvent.Escalated, ChatEvent.Token(ANSWER), ChatEvent.Done)) wrong += "$cell: 이벤트 $events"
                } else {
                    if (events.any { it is ChatEvent.Escalated }) wrong += "$cell: 넘기지 않는데 escalated"
                    if (local.connectFailure && thrown !is LlmUnreachable) wrong += "$cell: llm_unreachable 로 끝나지 않았다 — $thrown"
                }
            }
        assertEquals(emptyList<String>(), wrong)
    }

    // ---- 한도 밖 · 닫는 경우 ----

    @Test
    fun `한도 밖이거나 계수가 답하지 못하면 방문자는 Claude 를 부르지 않고 llm_unreachable 로 끝난다`() {
        listOf(VisitorQuotaResult.PER_ADDRESS_LIMIT, VisitorQuotaResult.TOTAL_LIMIT, VisitorQuotaResult.COUNTER_UNAVAILABLE).forEach { result ->
            val escalate = runner()
            val (events, thrown) = run(service(neverConnected(), escalate, FakeVisitorQuota { result }), owner = false, visitorAddress = ADDRESS)
            assertEquals(0, escalate.calls.get(), "$result: 실행 자리를 불렀다")
            assertTrue(thrown is LlmUnreachable, "$result: llm_unreachable 로 끝나지 않았다 — $thrown")
            assertEquals(emptyList<ChatEvent>(), events, "$result: 한도라는 것이 이벤트로 나갔다")
        }
    }

    @Test
    fun `주소를 모르면 계수를 묻지 않고 넘기지 않는다`() {
        val escalate = runner()
        val quota = FakeVisitorQuota()
        val (events, thrown) = run(service(neverConnected(), escalate, quota), owner = false, visitorAddress = null)
        assertEquals(0, escalate.calls.get())
        assertEquals(0, quota.calls.get())
        assertTrue(thrown is LlmUnreachable, "$thrown")
        assertEquals(emptyList<ChatEvent>(), events)
    }

    @Test
    fun `계수가 던지면 닫는다 - 실행 자리 호출 0 이고 llm_unreachable 이다`() {
        listOf(RedisConnectionFailureException("redis down"), IllegalStateException("broken counter")).forEach { failure ->
            val escalate = runner()
            val (_, thrown) = run(service(neverConnected(), escalate, FakeVisitorQuota { throw failure }), owner = false, visitorAddress = ADDRESS)
            assertEquals(0, escalate.calls.get(), "${failure.javaClass.simpleName}: 실행 자리를 불렀다")
            assertTrue(thrown is LlmUnreachable, "${failure.javaClass.simpleName}: 계수의 예외가 새어 나왔다 — $thrown")
        }
    }

    @Test
    fun `실제 계수로도 저장소가 답하지 않거나 설정이 0 이거나 열쇠가 없으면 방문자를 넘기지 않는다`() {
        val cases = mapOf(
            "저장소가 답하지 않음" to { RedisVisitorQuota(AtomicFakeRedis().also { it.failing = true }.redis, 20, 5, HASH_KEY, clock) },
            "전체 0" to { RedisVisitorQuota(AtomicFakeRedis().redis, 0, 5, HASH_KEY, clock) },
            "한 주소 0" to { RedisVisitorQuota(AtomicFakeRedis().redis, 20, 0, HASH_KEY, clock) },
            "열쇠 없음" to { RedisVisitorQuota(AtomicFakeRedis().redis, 20, 5, null, clock) },
        )
        cases.forEach { (name, quota) ->
            val escalate = runner()
            val (_, thrown) = run(service(neverConnected(), escalate, quota()), owner = false, visitorAddress = ADDRESS)
            assertEquals(0, escalate.calls.get(), "$name: 방문자를 넘겼다")
            assertTrue(thrown is LlmUnreachable, "$name: $thrown")
        }
    }

    // ---- 주인 ----

    @Test
    fun `주인은 주소와 계수와 설정에 무관하게 넘어가고 계수를 쓰지 않는다`() {
        val quotas = mapOf<String, () -> FakeVisitorQuota>(
            "한 주소 한도 밖" to { FakeVisitorQuota { VisitorQuotaResult.PER_ADDRESS_LIMIT } },
            "전체 한도 밖" to { FakeVisitorQuota { VisitorQuotaResult.TOTAL_LIMIT } },
            "계수 못 씀" to { FakeVisitorQuota { VisitorQuotaResult.COUNTER_UNAVAILABLE } },
            "계수가 던짐" to { FakeVisitorQuota { throw RedisConnectionFailureException("redis down") } },
            "한도 안" to { FakeVisitorQuota { VisitorQuotaResult.ALLOWED } },
        )
        val wrong = mutableListOf<String>()
        quotas.forEach { (name, makeQuota) ->
            listOf(ADDRESS, null, "not-an-address").forEach { address ->
                val escalate = runner()
                val quota = makeQuota()
                val (events, thrown) = run(service(neverConnected(), escalate, quota), owner = true, visitorAddress = address)
                if (escalate.calls.get() != 1) wrong += "$name · 주소 $address: 실행 자리 호출 ${escalate.calls.get()}"
                if (quota.calls.get() != 0) wrong += "$name · 주소 $address: 주인인데 계수를 썼다"
                if (thrown != null || events != listOf(ChatEvent.Escalated, ChatEvent.Token(ANSWER), ChatEvent.Done)) wrong += "$name · 주소 $address: $events · $thrown"
            }
        }
        listOf(
            "저장소가 답하지 않음" to RedisVisitorQuota(AtomicFakeRedis().also { it.failing = true }.redis, 20, 5, HASH_KEY, clock),
            "설정 0" to RedisVisitorQuota(AtomicFakeRedis().redis, 0, 0, HASH_KEY, clock),
            "열쇠 없음" to RedisVisitorQuota(AtomicFakeRedis().redis, 20, 5, null, clock),
        ).forEach { (name, quota) ->
            val escalate = runner()
            run(service(neverConnected(), escalate, quota), owner = true, visitorAddress = ADDRESS)
            if (escalate.calls.get() != 1) wrong += "실제 계수 · $name: 주인인데 넘기지 않았다"
        }
        assertEquals(emptyList<String>(), wrong)
    }

    @Test
    fun `주인의 넘김은 방문자의 계수를 올리지 않는다`() {
        val counter = AtomicFakeRedis()
        val quota = RedisVisitorQuota(counter.redis, 20, 5, HASH_KEY, clock)
        repeat(3) { run(service(neverConnected(), runner(), quota), owner = true, visitorAddress = ADDRESS, requestId = "req-owner-$it") }
        assertEquals(emptyMap<String, Any>(), counter.counters.toMap(), "주인의 넘김이 계수를 올렸다")
    }

    // ---- 센 뒤에 부른다 ----

    @Test
    fun `Claude 를 부르기 전에 센다`() {
        val escalate = runner()
        val quota = FakeVisitorQuota { VisitorQuotaResult.ALLOWED }.watch(escalate)
        run(service(neverConnected(), escalate, quota), owner = false, visitorAddress = ADDRESS)
        assertEquals(listOf(0), quota.escalateCallsAtAsk, "계수를 물을 때 실행 자리를 이미 불렀다(또는 묻지 않았다)")
        assertEquals(1, escalate.calls.get())
    }

    @Test
    fun `실제 계수로 Claude 를 부르는 순간 이미 두 계수가 올라 있다`() {
        val counter = AtomicFakeRedis()
        val seen = mutableListOf<Map<String, Long>>()
        val escalate = runner().also { fake ->
            fake.answer = { seen += counter.counters.mapValues { it.value.get() }; EscalateResult.Answered(ANSWER, false) }
        }
        run(service(neverConnected(), escalate, RedisVisitorQuota(counter.redis, 20, 5, HASH_KEY, clock)), owner = false, visitorAddress = ADDRESS)
        assertEquals(1, seen.size, "실행 자리를 부르지 않았다")
        val addressKey = "claude-visitor:2026-12-03:address:${VisitorQuotaFixtures.hmacHex(HASH_KEY, ADDRESS)}"
        assertEquals(mapOf("claude-visitor:2026-12-03:total" to 1L, addressKey to 1L), seen.single())
    }

    @Test
    fun `한도를 다 쓴 주소는 다음 질문에 실행 자리를 부르지 않는다`() {
        val counter = AtomicFakeRedis()
        val quota = RedisVisitorQuota(counter.redis, 20, 5, HASH_KEY, clock)
        val escalate = runner()
        val outcomes = (1..7).map { index ->
            val (_, thrown) = run(service(neverConnected(), escalate, quota), owner = false, visitorAddress = ADDRESS, requestId = "req-visitor-$index")
            thrown is LlmUnreachable
        }
        assertEquals(5, escalate.calls.get(), "한 주소 다섯 번을 넘겨 불렀다")
        assertEquals(listOf(false, false, false, false, false, true, true), outcomes)
    }

    // ---- 이력 ----

    @Test
    fun `방문자가 받은 Claude 의 답은 이력에 출처 claude 로 남고 주소는 없다`() {
        val history = EscalateFixtures.FakeRedis()
        run(service(neverConnected(), runner(), FakeVisitorQuota(), history), owner = false, visitorAddress = ADDRESS)
        val command = history.commands.single()
        assertEquals("rightPushAll", command.name, "${history.commands}")
        assertEquals(EscalateFixtures.HISTORY_KEY, command.key)
        val (question, answer) = command.values.map { EscalateFixtures.objectMapper.readValue(it, Map::class.java) }
        assertEquals(mapOf("role" to "user", "content" to QUESTION), question)
        assertEquals(mapOf("role" to "assistant", "content" to ANSWER, "source" to "claude"), answer)
        assertTrue(command.values.none { it.contains(ADDRESS) }, "이력에 주소가 있다")
    }

    @Test
    fun `방문자가 넘어가지 않으면 이력을 쓰지 않는다`() {
        val history = EscalateFixtures.FakeRedis()
        run(service(neverConnected(), runner(), FakeVisitorQuota { VisitorQuotaResult.TOTAL_LIMIT }, history), owner = false, visitorAddress = ADDRESS)
        assertEquals(emptyList<EscalateFixtures.ListCommand>(), history.commands)
    }

    // ---- 로그 ----

    @Test
    fun `방문자의 결정마다 visitor escalation 의 낱말 한 줄이 남는다`() {
        val cases = listOf<Triple<String, String?, () -> VisitorQuotaPort>>(
            Triple("allowed", ADDRESS) { FakeVisitorQuota { VisitorQuotaResult.ALLOWED } },
            Triple("per_address_limit", ADDRESS) { FakeVisitorQuota { VisitorQuotaResult.PER_ADDRESS_LIMIT } },
            Triple("total_limit", ADDRESS) { FakeVisitorQuota { VisitorQuotaResult.TOTAL_LIMIT } },
            Triple("counter_unavailable", ADDRESS) { FakeVisitorQuota { VisitorQuotaResult.COUNTER_UNAVAILABLE } },
            Triple("counter_unavailable", ADDRESS) { FakeVisitorQuota { throw RedisConnectionFailureException("redis down") } },
            Triple("no_address", null) { FakeVisitorQuota { VisitorQuotaResult.ALLOWED } },
        )
        cases.forEachIndexed { index, (word, address, quota) ->
            val requestId = "req-visitor-log-$index"
            run(service(neverConnected(), runner(), quota()), owner = false, visitorAddress = address, requestId = requestId)
            val lines = visitorLines(requestId)
            assertEquals(1, lines.size, "$word: ${logs.lines}")
            assertTrue(lines.single().endsWith("visitor escalation: $word"), "$word: ${lines.single()}")
        }
    }

    @Test
    fun `계수가 답하지 못한 counter_unavailable 줄은 WARN 이고 다른 낱말은 INFO 그대로다`() {
        // 리뷰 1차: 계수가 답하지 못해 닫는 일이 info 한 줄이면 운영에서 묻힌다 — 낱말 · 줄의 꼴은 그대로, 수준만 warning
        val cases = listOf<Triple<String, String?, () -> VisitorQuotaPort>>(
            Triple("INFO", ADDRESS) { FakeVisitorQuota { VisitorQuotaResult.ALLOWED } },
            Triple("INFO", ADDRESS) { FakeVisitorQuota { VisitorQuotaResult.PER_ADDRESS_LIMIT } },
            Triple("INFO", ADDRESS) { FakeVisitorQuota { VisitorQuotaResult.TOTAL_LIMIT } },
            Triple("INFO", null) { FakeVisitorQuota { VisitorQuotaResult.ALLOWED } },
            Triple("WARN", ADDRESS) { FakeVisitorQuota { VisitorQuotaResult.COUNTER_UNAVAILABLE } },
            Triple("WARN", ADDRESS) { FakeVisitorQuota { throw RedisConnectionFailureException("redis down") } },
            Triple("WARN", ADDRESS) { RedisVisitorQuota(AtomicFakeRedis().also { it.failing = true }.redis, 20, 5, HASH_KEY, clock) },
            Triple("WARN", ADDRESS) { RedisVisitorQuota(AtomicFakeRedis().redis, 20, 5, null, clock) },
        )
        val wrong = mutableListOf<String>()
        cases.forEachIndexed { index, (level, address, quota) ->
            val requestId = "req-visitor-level-$index"
            run(service(neverConnected(), runner(), quota()), owner = false, visitorAddress = address, requestId = requestId)
            val lines = visitorLines(requestId)
            if (lines.size != 1 || !lines.single().startsWith("$level ")) wrong += "$index($level): $lines"
            if (level == "WARN" && lines.singleOrNull()?.endsWith("visitor escalation: counter_unavailable") != true) wrong += "$index: 낱말이 바뀜 $lines"
        }
        assertEquals(emptyList<String>(), wrong)
    }

    @Test
    fun `넘김의 조건이 맞지 않으면 visitor escalation 줄이 없다`() {
        val local = FakeStream { onEvent -> listOf(ChatEvent.Start, ChatEvent.Token("로컬"), ChatEvent.Done).forEach(onEvent) }
        run(service(local, runner(), FakeVisitorQuota()), owner = false, visitorAddress = ADDRESS, requestId = "req-visitor-alive")
        run(service(neverConnected(), FakeEscalate(available = false, autoEscalation = false), FakeVisitorQuota()), owner = false,
            visitorAddress = ADDRESS, requestId = "req-visitor-nowhere")
        assertEquals(emptyList<String>(), visitorLines("req-visitor-alive") + visitorLines("req-visitor-nowhere"))
    }

    @Test
    fun `주소도 주소의 해시도 어느 로그에도 없다 - 계수의 예외 글에 주소가 있어도`() {
        val ipv6 = "2001:db8:1:2::/64"
        val counter = AtomicFakeRedis()
        val realQuota = RedisVisitorQuota(counter.redis, 20, 1, HASH_KEY, clock)
        repeat(2) { run(service(neverConnected(), runner(), realQuota), owner = false, visitorAddress = ADDRESS, requestId = "req-visitor-leak-$it") }
        run(service(neverConnected(), runner(), realQuota), owner = false, visitorAddress = ipv6, requestId = "req-visitor-leak-6")
        run(service(neverConnected(), runner(), FakeVisitorQuota { throw IllegalStateException("counter failed for $ADDRESS") }),
            owner = false, visitorAddress = ADDRESS, requestId = "req-visitor-leak-throw")
        run(service(neverConnected(), runner(), RedisVisitorQuota(AtomicFakeRedis().also { it.failing = true }.redis, 20, 5, HASH_KEY, clock)),
            owner = false, visitorAddress = ADDRESS, requestId = "req-visitor-leak-down")
        assertTrue(logs.lines.any { it.contains("visitor escalation: allowed") }, "준비: 넘긴 로그가 없다 ${logs.lines}")
        val secrets = listOf(ADDRESS, ipv6, "2001:db8:1:2", VisitorQuotaFixtures.hmacHex(HASH_KEY, ADDRESS), VisitorQuotaFixtures.hmacHex(HASH_KEY, ipv6))
        val leaked = logs.lines.filter { line -> secrets.any { line.contains(it) } }
        assertEquals(emptyList<String>(), leaked)
    }

    // ---- 학습 채팅(`study_topic`) — 위키 채팅과 같은 넘김의 표 ----

    /** 열린 절이 하나인 학습 채팅의 재료 */
    private val studyChatPort = object : StudyChatPort {
        override fun viewFor(requestId: String, visitorToken: String?, topic: String): StudyChatView =
            StudyChatView(xyz.junproject.backend.content.domain.DocumentSections.of("# 정리\n\n## 첫 절\n\nDOCUMENT-MARKER 열린 절\n"), null, emptyMap(), "abcd1234/anon")
    }

    @Test
    fun `학습 채팅도 위키 채팅과 같은 넘김의 표다 - 주인 주소를 아는 방문자 주소를 모르는 방문자`() {
        val afterStartError: (onEvent: (ChatEvent) -> Unit) -> Unit = { onEvent -> onEvent(ChatEvent.Start); onEvent(ChatEvent.Error("upstream")) }
        val wrong = mutableListOf<String>()
        for (who in listOf("주인", "주소를 아는 방문자", "주소를 모르는 방문자")) for (runnerConfigured in listOf(true, false))
            for (connectStage in listOf(true, false)) for (enoughTime in listOf(true, false)) for (quotaLeft in listOf(true, false)) {
                val escalate = FakeEscalate(available = runnerConfigured, autoEscalation = runnerConfigured)
                val quota = FakeVisitorQuota { if (quotaLeft) VisitorQuotaResult.ALLOWED else VisitorQuotaResult.TOTAL_LIMIT }
                val stream = if (connectStage) neverConnected() else FakeStream(afterStartError)
                val service = ChatService(EscalateFixtures.source(), stream, escalate, EscalateFixtures.FakeRedis().redis, logs.requestLog,
                    EscalateFixtures.objectMapper, clock, quota, LearnerProgressPort.NONE, studyChatPort)
                val address = if (who == "주소를 아는 방문자") ADDRESS else null
                val receivedAt = if (enoughTime) now else now.minusSeconds(150).minusMillis(1)
                val events = mutableListOf<ChatEvent>()
                val thrown = try {
                    service.studyChat("req-study-escalation", SESSION, "cs/os/study-topic/2-summary.md", QUESTION, "cs/os/study-topic",
                        who == "주인", receivedAt, address) { events += it }
                    null
                } catch (error: Throwable) { error }
                val gatePassed = connectStage && runnerConfigured && enoughTime
                val shouldEscalate = gatePassed && (who == "주인" || (address != null && quotaLeft))
                val cell = "$who · 실행 자리 ${if (runnerConfigured) "있음" else "없음"} · ${if (connectStage) "연결 단계" else "연결 뒤"} · " +
                    "시간 ${if (enoughTime) "충분" else "모자람"} · 계수 ${if (quotaLeft) "남음" else "바닥"}"
                if (escalate.calls.get() != (if (shouldEscalate) 1 else 0)) wrong += "$cell: 실행 자리 호출 ${escalate.calls.get()}"
                if (quota.calls.get() != (if (gatePassed && who == "주소를 아는 방문자") 1 else 0)) wrong += "$cell: 계수를 물은 수 ${quota.calls.get()}"
                when {
                    shouldEscalate -> if (thrown != null || events != listOf(ChatEvent.Escalated, ChatEvent.Token(ANSWER), ChatEvent.Done)) wrong += "$cell: $events · $thrown"
                    connectStage -> if (thrown !is LlmUnreachable || events.isNotEmpty()) wrong += "$cell: llm_unreachable 로 끝나지 않았다 — $events · $thrown"
                    else -> if (thrown != null || events != listOf(ChatEvent.Start, ChatEvent.Error("upstream"))) wrong += "$cell: 로컬의 이벤트 그대로가 아니다 — $events · $thrown"
                }
            }
        assertEquals(emptyList<String>(), wrong)
    }

    // ---- 채점 의견의 넘김도 센 것을 되돌리지 않는다 ----

    @Test
    fun `채점 의견의 넘김이 거절되거나 끊겨도 방문자의 계수는 되돌리지 않는다`() {
        val outcomes: List<() -> EscalateResult> = EscalateRefusal.entries.map { reason -> { EscalateResult.Refused(reason) } } +
            listOf({ throw InterruptedException("client gone") })
        val counter = AtomicFakeRedis()
        val quota = RedisVisitorQuota(counter.redis, 20, 5, HASH_KEY, clock)
        val wrong = mutableListOf<String>()
        outcomes.forEachIndexed { index, outcome ->
            val address = VisitorQuotaFixtures.address(index)
            val escalate = FakeEscalate().also { fake -> fake.answer = { outcome() } }
            runCatching {
                service(FakeStream {}, escalate, quota).escalateElsewhere("req-opinion-refused-$index",
                    LlmUnreachable(ConnectException("refused"), neverConnected = true), "PROMPT", { false }, now, address)
            }
            if (escalate.calls.get() != 1) wrong += "$index: 준비 — 실행 자리를 부르지 않았다"
            val addressKey = "claude-visitor:2026-12-03:address:${VisitorQuotaFixtures.hmacHex(HASH_KEY, address)}"
            if (counter.value(addressKey) != 1L) wrong += "$index: 한 주소의 계수 ${counter.value(addressKey)}"
        }
        if (counter.value("claude-visitor:2026-12-03:total") != outcomes.size.toLong()) wrong += "전체 계수 ${counter.value("claude-visitor:2026-12-03:total")}"
        assertEquals(emptyList<String>(), wrong)
    }

    // ---- 로컬 모델이 살아 있으면 ----

    @Test
    fun `로컬 모델이 살아 있으면 주소가 있어도 계수를 묻지 않고 이벤트가 같다`() {
        val local = listOf(ChatEvent.Queued(1), ChatEvent.Start, ChatEvent.Token("가"), ChatEvent.Token("나"), ChatEvent.Done)
        val withoutAddress = run(service(FakeStream { onEvent -> local.forEach(onEvent) }, runner(), FakeVisitorQuota()), owner = false, visitorAddress = null)
        val quota = FakeVisitorQuota()
        val escalate = runner()
        val withAddress = run(service(FakeStream { onEvent -> local.forEach(onEvent) }, escalate, quota), owner = false, visitorAddress = ADDRESS)
        assertEquals(local, withAddress.first)
        assertEquals(withoutAddress, withAddress)
        assertEquals(0, quota.calls.get())
        assertEquals(0, escalate.calls.get())
    }

    // ---- 주소 없는 요청의 no_address 줄은 조건 셋을 지난 방문자에게만 ----

    /** 마감(받은 때부터 170초)까지 20초에서 1밀리초 모자란 때 받은 요청 */
    private fun receivedTooLate(): Instant = now.minusSeconds(150).minusMillis(1)

    @Test
    fun `조건이 맞지 않으면 주소 없는 요청에도 no_address 를 남기지 않는다`() {
        data class Mismatch(val name: String, val stream: () -> FakeStream, val escalate: () -> FakeEscalate, val receivedAt: Instant)
        val mismatches = listOf(
            Mismatch("연결된 뒤의 실패", { FakeStream { throw LlmUnreachable(IOException("no bytes"), neverConnected = false) } }, { runner() }, now),
            Mismatch("자동 넘김을 못 하는 곳", { neverConnected() }, { FakeEscalate(available = true, autoEscalation = false) }, now),
            Mismatch("남은 시간 20초 미만", { neverConnected() }, { runner() }, receivedTooLate()),
        )
        val wrong = mutableListOf<String>()
        mismatches.forEachIndexed { index, mismatch ->
            for (owner in listOf(false, true)) {
                val requestId = "req-visitor-no-address-mismatch-$index-$owner"
                val cell = "${mismatch.name} · ${if (owner) "주인" else "방문자"}"
                val escalate = mismatch.escalate()
                val quota = FakeVisitorQuota()
                val (events, thrown) = run(service(mismatch.stream(), escalate, quota), owner = owner, visitorAddress = null,
                    requestId = requestId, receivedAt = mismatch.receivedAt)
                if (thrown !is LlmUnreachable) wrong += "$cell: 준비 — llm_unreachable 로 끝나지 않았다 $events · $thrown"
                if (escalate.calls.get() != 0) wrong += "$cell: 실행 자리 호출 ${escalate.calls.get()}"
                if (quota.calls.get() != 0) wrong += "$cell: 계수를 물은 수 ${quota.calls.get()}"
                val lines = visitorLines(requestId)
                if (lines.isNotEmpty()) wrong += "$cell: visitor escalation 줄 $lines"
            }
        }
        assertEquals(emptyList<String>(), wrong)
    }

    @Test
    fun `주인은 주소가 없어도 넘어가고 visitor escalation 줄을 남기지 않는다`() {
        val escalate = runner()
        val quota = FakeVisitorQuota()
        val requestId = "req-owner-no-address"
        val (events, thrown) = run(service(neverConnected(), escalate, quota), owner = true, visitorAddress = null, requestId = requestId)
        assertNull(thrown, "$thrown")
        assertEquals(listOf(ChatEvent.Escalated, ChatEvent.Token(ANSWER), ChatEvent.Done), events)
        assertEquals(1, escalate.calls.get())
        assertEquals(0, quota.calls.get())
        assertTrue(logs.lines.any { it.contains("$requestId:") && it.contains("claude run: result=") }, "준비: 넘김의 줄이 없다 ${logs.lines}")
        assertEquals(emptyList<String>(), visitorLines(requestId))
    }

    // ---- 채점 의견의 넘김 — 판정이 먼저 · 프롬프트 검사는 넘기기로 정한 뒤 ----

    /** 상한을 한 글자 넘는 프롬프트 */
    private val overflowingPrompt = "가".repeat(ChatService.PROMPT_CHARS + 1)

    private fun promptOverLines(requestId: String) = logs.lines.filter { it.contains("$requestId:") && it.contains("claude not run: prompt over") }

    @Test
    fun `채점 의견의 넘김은 조건이 맞지 않으면 프롬프트가 넘쳐도 null 이고 주인과 계수를 묻지 않는다`() {
        data class Mismatch(val name: String, val unreachable: LlmUnreachable, val escalate: FakeEscalate, val receivedAt: Instant)
        val mismatches = listOf(
            Mismatch("연결된 뒤의 실패", LlmUnreachable(IOException("no bytes"), neverConnected = false), runner(), now),
            Mismatch("자동 넘김을 못 하는 곳", LlmUnreachable(ConnectException("refused"), neverConnected = true),
                FakeEscalate(available = true, autoEscalation = false), now),
            Mismatch("남은 시간 20초 미만", LlmUnreachable(ConnectException("refused"), neverConnected = true), runner(), receivedTooLate()),
        )
        val wrong = mutableListOf<String>()
        mismatches.forEachIndexed { index, mismatch ->
            for (address in listOf(ADDRESS, null)) {
                val requestId = "req-opinion-mismatch-$index-${address != null}"
                val quota = FakeVisitorQuota()
                var ownerAsked = 0
                val result = service(FakeStream {}, mismatch.escalate, quota).escalateElsewhere(requestId, mismatch.unreachable, overflowingPrompt,
                    { ownerAsked += 1; false }, mismatch.receivedAt, address)
                val cell = "${mismatch.name} · 주소 ${address ?: "없음"}"
                if (result != null) wrong += "$cell: 결과 $result"
                if (ownerAsked != 0) wrong += "$cell: 주인을 물은 수 $ownerAsked"
                if (quota.calls.get() != 0) wrong += "$cell: 계수를 물은 수 ${quota.calls.get()}"
                if (mismatch.escalate.calls.get() != 0) wrong += "$cell: 실행 자리 호출 ${mismatch.escalate.calls.get()}"
                if (promptOverLines(requestId).isNotEmpty()) wrong += "$cell: 프롬프트를 보았다 ${promptOverLines(requestId)}"
                if (visitorLines(requestId).isNotEmpty()) wrong += "$cell: visitor escalation 줄 ${visitorLines(requestId)}"
            }
        }
        assertEquals(emptyList<String>(), wrong)
    }

    @Test
    fun `채점 의견의 넘김은 방문자를 센 뒤에 프롬프트를 보고 넘치면 rejected 다`() {
        val escalate = runner()
        val quota = FakeVisitorQuota { VisitorQuotaResult.ALLOWED }
        var ownerAsked = 0
        val requestId = "req-opinion-overflow-visitor"
        val result = service(FakeStream {}, escalate, quota).escalateElsewhere(requestId,
            LlmUnreachable(ConnectException("refused"), neverConnected = true), overflowingPrompt, { ownerAsked += 1; false }, now, ADDRESS)
        assertEquals(EscalateResult.Refused(EscalateRefusal.REJECTED), result)
        assertEquals(0, escalate.calls.get(), "넘치는 프롬프트로 실행 자리를 불렀다")
        assertEquals(1, quota.calls.get(), "프롬프트를 보기 전에 세지 않았다")
        assertEquals(listOf(ADDRESS), quota.addresses)
        assertEquals(1, ownerAsked)
        val visitor = visitorLines(requestId)
        assertEquals(1, visitor.size, "${logs.lines}")
        assertTrue(visitor.single().endsWith("visitor escalation: allowed"), visitor.single())
        val promptOver = promptOverLines(requestId)
        assertEquals(1, promptOver.size, "${logs.lines}")
        assertTrue(logs.lines.indexOf(visitor.single()) < logs.lines.indexOf(promptOver.single()), "센 줄이 프롬프트 줄보다 뒤다 ${logs.lines}")
    }

    @Test
    fun `채점 의견의 넘김은 주인을 한 번 물은 뒤에 프롬프트를 보고 넘치면 rejected 다`() {
        val escalate = runner()
        val quota = FakeVisitorQuota()
        var ownerAsked = 0
        val requestId = "req-opinion-overflow-owner"
        val result = service(FakeStream {}, escalate, quota).escalateElsewhere(requestId,
            LlmUnreachable(ConnectException("refused"), neverConnected = true), overflowingPrompt, { ownerAsked += 1; true }, now, null)
        assertEquals(EscalateResult.Refused(EscalateRefusal.REJECTED), result)
        assertEquals(1, ownerAsked)
        assertEquals(0, quota.calls.get())
        assertEquals(0, escalate.calls.get())
        assertEquals(1, promptOverLines(requestId).size, "${logs.lines}")
        assertEquals(emptyList<String>(), visitorLines(requestId))
    }

    @Test
    fun `채점 의견의 넘김은 계수가 닫으면 프롬프트에 닿지 않고 null 이다`() {
        val closedAnswers = listOf<() -> VisitorQuotaResult>(
            { VisitorQuotaResult.PER_ADDRESS_LIMIT },
            { VisitorQuotaResult.TOTAL_LIMIT },
            { VisitorQuotaResult.COUNTER_UNAVAILABLE },
            { throw RedisConnectionFailureException("redis down") },
        )
        val wrong = mutableListOf<String>()
        closedAnswers.forEachIndexed { index, closedAnswer ->
            val escalate = runner()
            val quota = FakeVisitorQuota { closedAnswer() }
            val requestId = "req-opinion-overflow-closed-$index"
            val result = service(FakeStream {}, escalate, quota).escalateElsewhere(requestId,
                LlmUnreachable(ConnectException("refused"), neverConnected = true), overflowingPrompt, { false }, now, ADDRESS)
            if (result != null) wrong += "$index: 결과 $result"
            if (quota.calls.get() != 1) wrong += "$index: 계수를 물은 수 ${quota.calls.get()}"
            if (escalate.calls.get() != 0) wrong += "$index: 실행 자리 호출 ${escalate.calls.get()}"
            if (promptOverLines(requestId).isNotEmpty()) wrong += "$index: 프롬프트를 보았다 ${promptOverLines(requestId)}"
        }
        assertEquals(emptyList<String>(), wrong)
    }

    @Test
    fun `채점 의견의 넘김도 조건을 지난 주소 없는 방문자에게만 no_address 한 줄을 남긴다`() {
        val requestId = "req-opinion-no-address"
        val result = service(FakeStream {}, runner(), FakeVisitorQuota()).escalateElsewhere(requestId,
            LlmUnreachable(ConnectException("refused"), neverConnected = true), overflowingPrompt, { false }, now, null)
        assertNull(result)
        val lines = visitorLines(requestId)
        assertEquals(1, lines.size, "${logs.lines}")
        assertTrue(lines.single().startsWith("INFO ") && lines.single().endsWith("visitor escalation: no_address"), lines.single())
        assertEquals(emptyList<String>(), promptOverLines(requestId))
    }

    // ---- 남은 시간은 한 번만 잰다 — 계수 · 주인을 묻는 동안 흐른 시간으로 판정이 뒤집히지 않는다 ----

    /** 마감(받은 때부터 170초)까지 꼭 20초 남은 때 받은 요청 */
    private fun receivedJustInTime(): Instant = now.minusSeconds(150)

    /** 남은 시간을 20초 아래로(마감 전) 옮기는 만큼 */
    private val elapsedWhileAsking = java.time.Duration.ofSeconds(10)

    @Test
    fun `계수를 세는 동안 시간이 흘러도 센 방문자는 채팅에서 넘긴다`() {
        val escalate = runner()
        val quota = FakeVisitorQuota { clock.now = clock.now.plus(elapsedWhileAsking); VisitorQuotaResult.ALLOWED }
        val receivedAt = receivedJustInTime()
        val (events, thrown) = run(service(neverConnected(), escalate, quota), owner = false, visitorAddress = ADDRESS,
            requestId = "req-visitor-elapsed-count", receivedAt = receivedAt)
        assertEquals(now.plus(elapsedWhileAsking), clock.now, "준비: 계수가 시계를 옮기지 않았다")
        assertNull(thrown, "$thrown")
        assertEquals(listOf(ChatEvent.Escalated, ChatEvent.Token(ANSWER), ChatEvent.Done), events)
        assertEquals(1, escalate.calls.get())
        assertEquals(1, quota.calls.get())
        assertEquals(listOf(receivedAt.plusSeconds(170)), escalate.deadlines, "기한이 받은 때부터 170초가 아니다")
    }

    @Test
    fun `계수를 세는 동안 시간이 흘러도 센 방문자는 채점 의견에서 넘긴다`() {
        val escalate = runner()
        val quota = FakeVisitorQuota { clock.now = clock.now.plus(elapsedWhileAsking); VisitorQuotaResult.ALLOWED }
        val receivedAt = receivedJustInTime()
        val result = service(FakeStream {}, escalate, quota).escalateElsewhere("req-opinion-elapsed-count",
            LlmUnreachable(ConnectException("refused"), neverConnected = true), "PROMPT", { false }, receivedAt, ADDRESS)
        assertEquals(now.plus(elapsedWhileAsking), clock.now, "준비: 계수가 시계를 옮기지 않았다")
        assertEquals(EscalateResult.Answered(ANSWER, false), result)
        assertEquals(1, escalate.calls.get())
        assertEquals(1, quota.calls.get())
        assertEquals(listOf(receivedAt.plusSeconds(170)), escalate.deadlines, "기한이 받은 때부터 170초가 아니다")
    }

    @Test
    fun `주인을 묻는 동안 시간이 흘러도 주인의 채점 의견은 넘긴다`() {
        val escalate = runner()
        val quota = FakeVisitorQuota()
        var ownerAsked = 0
        val receivedAt = receivedJustInTime()
        val result = service(FakeStream {}, escalate, quota).escalateElsewhere("req-opinion-elapsed-owner",
            LlmUnreachable(ConnectException("refused"), neverConnected = true), "PROMPT",
            { ownerAsked += 1; clock.now = clock.now.plus(elapsedWhileAsking); true }, receivedAt, null)
        assertEquals(now.plus(elapsedWhileAsking), clock.now, "준비: 주인 판정이 시계를 옮기지 않았다")
        assertEquals(EscalateResult.Answered(ANSWER, false), result)
        assertEquals(1, ownerAsked)
        assertEquals(1, escalate.calls.get())
        assertEquals(0, quota.calls.get())
        assertEquals(listOf(receivedAt.plusSeconds(170)), escalate.deadlines, "기한이 받은 때부터 170초가 아니다")
    }
}
