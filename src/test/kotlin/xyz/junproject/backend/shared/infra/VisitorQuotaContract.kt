package xyz.junproject.backend.shared.infra

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.data.redis.core.StringRedisTemplate
import xyz.junproject.backend.chat.usecase.ChatEvent
import xyz.junproject.backend.chat.usecase.ChatService
import xyz.junproject.backend.chat.usecase.ConcurrentEscalate
import xyz.junproject.backend.chat.usecase.EscalateFixtures
import xyz.junproject.backend.chat.usecase.EscalateRefusal
import xyz.junproject.backend.chat.usecase.EscalateResult
import xyz.junproject.backend.chat.usecase.FakeStream
import xyz.junproject.backend.chat.usecase.LlmUnreachable
import xyz.junproject.backend.chat.usecase.MovableClock
import xyz.junproject.backend.chat.usecase.VisitorQuotaFixtures
import xyz.junproject.backend.chat.usecase.VisitorQuotaFixtures.ADDRESS
import xyz.junproject.backend.chat.usecase.VisitorQuotaFixtures.HASH_KEY
import xyz.junproject.backend.chat.usecase.VisitorQuotaFixtures.OTHER_ADDRESS
import xyz.junproject.backend.chat.usecase.VisitorQuotaResult
import xyz.junproject.backend.progress.LogCapture
import java.net.ConnectException
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 방문자 한도의 계수([RedisVisitorQuota])의 계약(명세 불변식 2 · 3 · 4 · 5 · 6 · 7) — 같은 테스트를 두 저장소에 돌린다:
 * 원자 증가를 지키는 가짜([RedisVisitorQuotaTest] — 단위 · Docker 빌드의 test) · 실제 Redis(`chat/engine/RedisVisitorQuotaEngineTest` — `@Tag("engine")`).
 * - 키: `claude-visitor:<서울의 날짜 yyyy-MM-dd>:total` · `claude-visitor:<날짜>:address:<HMAC-SHA256(열쇠, 주소) 의 소문자 16진수 64글자>` · TTL 이틀.
 * - 한 주소를 먼저 세고, 한 주소의 한도를 넘은 요청은 전체를 올리지 않는다. 동시에 와도 한도를 넘겨 허락하지 않는다.
 * - 저장소가 답하지 않음 · 한도 0 · 열쇠 없음 → 닫는다(던지지 않는다 · 0 과 열쇠 없음은 저장소에 쓰지 않는다).
 */
abstract class VisitorQuotaContract {
    /** 계수 키(`claude-visitor:*`)가 하나도 없는 저장소 */
    protected abstract val redis: StringRedisTemplate
    /** 답하지 않는 저장소 */
    protected abstract fun unreachableRedis(): StringRedisTemplate

    private val logs = LogCapture()
    @AfterEach fun closeLogs() = logs.close()

    /** 서울 12-03 12:00 */
    protected val clock = MovableClock(Instant.parse("2026-12-03T03:00:00Z"))

    protected fun quota(totalPerDay: Int = 20, perAddressPerDay: Int = 5, hashKey: ByteArray? = HASH_KEY, store: StringRedisTemplate = redis) =
        RedisVisitorQuota(store, totalPerDay, perAddressPerDay, hashKey, clock)

    private fun totalKey(date: String) = "claude-visitor:$date:total"
    private fun addressKey(date: String, address: String) = "claude-visitor:$date:address:${VisitorQuotaFixtures.hmacHex(HASH_KEY, address)}"
    private fun valueOf(key: String): Long? = redis.opsForValue().get(key)?.toLong()
    private fun counterKeys(): Set<String> = redis.keys("claude-visitor:*").orEmpty()

    // ---- 한도의 경계 ----

    @Test
    fun `한 주소는 하루 다섯 번까지 되고 여섯 번째는 per_address_limit 이다`() {
        val quota = quota()
        val results = (1..6).map { quota.tryUse(ADDRESS) }
        assertEquals(List(5) { VisitorQuotaResult.ALLOWED } + VisitorQuotaResult.PER_ADDRESS_LIMIT, results)
        assertEquals(VisitorQuotaResult.ALLOWED, quota.tryUse(OTHER_ADDRESS), "다른 주소까지 막혔다")
    }

    @Test
    fun `전체는 하루 스무 번까지 되고 스물한 번째는 total_limit 이다`() {
        val quota = quota()
        val results = (0 until 20).map { quota.tryUse(VisitorQuotaFixtures.address(it)) }
        assertEquals(List(20) { VisitorQuotaResult.ALLOWED }, results)
        assertEquals(VisitorQuotaResult.TOTAL_LIMIT, quota.tryUse(VisitorQuotaFixtures.address(20)))
    }

    @Test
    fun `한 주소의 한도를 넘은 요청은 전체 계수를 올리지 않는다`() {
        val quota = quota()
        repeat(8) { quota.tryUse(ADDRESS) }                       // 다섯은 되고 셋은 한 주소의 한도
        assertEquals(5L, valueOf(totalKey("2026-12-03")), "한 주소의 한도를 넘은 요청이 전체를 올렸다")
        val others = (1..15).map { quota.tryUse(VisitorQuotaFixtures.address(100 + it)) }   // ADDRESS 와 겹치지 않는 주소
        assertEquals(List(15) { VisitorQuotaResult.ALLOWED }, others, "한 주소의 거절이 전체 몫을 먹었다")
        assertEquals(VisitorQuotaResult.TOTAL_LIMIT, quota.tryUse(VisitorQuotaFixtures.address(116)))
    }

    // ---- 키 · TTL · 해시 ----

    @Test
    fun `키는 서울의 날짜와 주소의 HMAC 만 담고 값은 센 수다`() {
        val quota = quota()
        quota.tryUse(ADDRESS)
        quota.tryUse(ADDRESS)
        quota.tryUse(OTHER_ADDRESS)
        assertEquals(setOf(totalKey("2026-12-03"), addressKey("2026-12-03", ADDRESS), addressKey("2026-12-03", OTHER_ADDRESS)), counterKeys())
        assertEquals(3L, valueOf(totalKey("2026-12-03")))
        assertEquals(2L, valueOf(addressKey("2026-12-03", ADDRESS)))
        assertEquals(1L, valueOf(addressKey("2026-12-03", OTHER_ADDRESS)))
        assertTrue(counterKeys().none { it.contains(ADDRESS) || it.contains(OTHER_ADDRESS) }, "키에 주소가 있다: ${counterKeys()}")
    }

    @Test
    fun `IPv6 의 64비트 주소도 해시로만 키에 든다`() {
        val network = "2001:db8:1:2::/64"
        quota().tryUse(network)
        assertTrue(counterKeys().contains(addressKey("2026-12-03", network)), "${counterKeys()}")
        assertTrue(counterKeys().none { it.contains("2001") }, "키에 주소가 있다: ${counterKeys()}")
    }

    @Test
    fun `계수의 키는 이틀 뒤 스스로 사라진다`() {
        quota().tryUse(ADDRESS)
        val twoDays = Duration.ofDays(2).seconds
        listOf(totalKey("2026-12-03"), addressKey("2026-12-03", ADDRESS)).forEach { key ->
            val seconds = redis.getExpire(key, TimeUnit.SECONDS)
            assertNotNull(seconds, key)
            assertTrue(seconds!! in (twoDays - 120)..twoDays, "$key 의 TTL $seconds 초 — 이틀이 아니다")
        }
    }

    // ---- 하루의 경계 ----

    @Test
    fun `하루의 경계는 서울 자정이다`() {
        val quota = quota()
        clock.now = Instant.parse("2026-12-03T14:59:59Z")       // 서울 12-03 23:59:59
        repeat(5) { assertEquals(VisitorQuotaResult.ALLOWED, quota.tryUse(ADDRESS)) }
        assertEquals(VisitorQuotaResult.PER_ADDRESS_LIMIT, quota.tryUse(ADDRESS))
        clock.now = Instant.parse("2026-12-03T15:00:00Z")       // 서울 12-04 00:00:00
        assertEquals(VisitorQuotaResult.ALLOWED, quota.tryUse(ADDRESS), "서울의 자정이 지났는데 어제의 계수를 썼다")
        assertEquals(1L, valueOf(addressKey("2026-12-04", ADDRESS)))
        assertEquals(1L, valueOf(totalKey("2026-12-04")))
        assertEquals(5L, valueOf(totalKey("2026-12-03")))
    }

    @Test
    fun `UTC 자정은 하루의 경계가 아니다`() {
        val quota = quota()
        clock.now = Instant.parse("2026-12-02T23:59:59Z")       // 서울 12-03 08:59:59
        repeat(5) { assertEquals(VisitorQuotaResult.ALLOWED, quota.tryUse(ADDRESS)) }
        clock.now = Instant.parse("2026-12-03T00:00:01Z")       // 서울 12-03 09:00:01
        assertEquals(VisitorQuotaResult.PER_ADDRESS_LIMIT, quota.tryUse(ADDRESS), "UTC 자정에 계수가 새로 시작됐다")
        assertEquals(setOf(totalKey("2026-12-03"), addressKey("2026-12-03", ADDRESS)), counterKeys())
    }

    // ---- 닫는 경우 ----

    @Test
    fun `저장소가 답하지 않으면 던지지 않고 counter_unavailable 이다`() {
        val result = assertDoesNotThrow<VisitorQuotaResult> { quota(store = unreachableRedis()).tryUse(ADDRESS) }
        assertEquals(VisitorQuotaResult.COUNTER_UNAVAILABLE, result)
    }

    @Test
    fun `한도가 0 이하면 허락하지 않고 저장소에 쓰지 않는다`() {
        listOf(0 to 5, 20 to 0, 0 to 0, -1 to 5, 20 to -1).forEach { (total, perAddress) ->
            val result = quota(totalPerDay = total, perAddressPerDay = perAddress).tryUse(ADDRESS)
            assertNotEquals(VisitorQuotaResult.ALLOWED, result, "전체 $total · 한 주소 $perAddress")
            assertTrue(result.word in VisitorQuotaFixtures.WORDS, "$result")
            assertEquals(emptySet<String>(), counterKeys(), "전체 $total · 한 주소 $perAddress: 저장소에 썼다")
        }
    }

    @Test
    fun `해시의 열쇠가 없으면 counter_unavailable 이고 저장소에 쓰지 않는다`() {
        assertEquals(VisitorQuotaResult.COUNTER_UNAVAILABLE, quota(hashKey = null).tryUse(ADDRESS))
        assertEquals(emptySet<String>(), counterKeys())
    }

    // ---- 동시에 ----

    private fun <T> together(count: Int, work: (Int) -> T): List<T> {
        val pool = Executors.newFixedThreadPool(count)
        val gate = CountDownLatch(1)
        try {
            val futures = (0 until count).map { index -> pool.submit<T> { gate.await(); work(index) } }
            gate.countDown()
            return futures.map { it.get(30, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `서른 주소가 한꺼번에 와도 스물만 허락한다`() {
        val quota = quota(totalPerDay = 20, perAddressPerDay = 5)
        val results = together(30) { index -> quota.tryUse(VisitorQuotaFixtures.address(index)) }
        assertEquals(20, results.count { it == VisitorQuotaResult.ALLOWED }, "$results")
        assertEquals(10, results.count { it == VisitorQuotaResult.TOTAL_LIMIT }, "$results")
    }

    @Test
    fun `한 주소가 한꺼번에 서른 번 와도 다섯만 허락하고 전체는 다섯만 오른다`() {
        val quota = quota(totalPerDay = 20, perAddressPerDay = 5)
        val results = together(30) { quota.tryUse(ADDRESS) }
        assertEquals(5, results.count { it == VisitorQuotaResult.ALLOWED }, "$results")
        assertEquals(25, results.count { it == VisitorQuotaResult.PER_ADDRESS_LIMIT }, "$results")
        assertEquals(5L, valueOf(totalKey("2026-12-03")))
    }

    // ---- 채팅과 함께 ----

    private fun chatService(escalate: ConcurrentEscalate, quota: RedisVisitorQuota) = ChatService(
        EscalateFixtures.source(), FakeStream { throw LlmUnreachable(ConnectException("refused"), neverConnected = true) }, escalate,
        EscalateFixtures.FakeRedis().redis, logs.requestLog, EscalateFixtures.objectMapper, clock, quota)

    @Test
    fun `서른 방문자가 한꺼번에 질문해도 실행 자리 호출은 스물을 넘지 않는다`() {
        val escalate = ConcurrentEscalate()
        val service = chatService(escalate, quota(totalPerDay = 20, perAddressPerDay = 5))
        val ended = together(30) { index ->
            val events = java.util.Collections.synchronizedList(mutableListOf<ChatEvent>())
            try {
                service.chat("req-together-$index", EscalateFixtures.SESSION, EscalateFixtures.DOC_PATH, EscalateFixtures.QUESTION,
                    false, clock.now, VisitorQuotaFixtures.address(index)) { events += it }
                if (events.lastOrNull() == ChatEvent.Done) "answered" else "other $events"
            } catch (_: LlmUnreachable) { "llm_unreachable" }
        }
        assertTrue(escalate.calls.get() <= 20, "실행 자리 호출 ${escalate.calls.get()} — 한도 20 을 넘었다")
        assertEquals(20, escalate.calls.get(), "한도 안의 방문자를 넘기지 않았다: $ended")
        assertEquals(10, ended.count { it == "llm_unreachable" }, "$ended")
    }

    @Test
    fun `실행 자리가 거절하거나 실패하거나 시간 초과여도 센 것을 되돌리지 않는다`() {
        val outcomes = EscalateRefusal.entries.map { reason -> { EscalateResult.Refused(reason) as EscalateResult } } +
            listOf({ throw InterruptedException("client gone") })
        outcomes.forEachIndexed { index, outcome ->
            val address = VisitorQuotaFixtures.address(100 + index)
            val escalate = ConcurrentEscalate(outcome)
            runCatching {
                chatService(escalate, quota()).chat("req-refused-$index", EscalateFixtures.SESSION, EscalateFixtures.DOC_PATH,
                    EscalateFixtures.QUESTION, false, clock.now, address) {}
            }
            assertEquals(1, escalate.calls.get(), "준비: $index 번째에서 실행 자리를 부르지 않았다")
            assertEquals(1L, valueOf(addressKey("2026-12-03", address)), "$index 번째: 한 주소의 계수가 되돌려졌다")
        }
        assertEquals(outcomes.size.toLong(), valueOf(totalKey("2026-12-03")), "전체 계수가 되돌려졌다")
    }
}
