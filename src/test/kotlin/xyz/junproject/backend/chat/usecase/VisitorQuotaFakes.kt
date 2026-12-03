package xyz.junproject.backend.chat.usecase

import io.mockk.every
import io.mockk.mockk
import org.springframework.data.redis.RedisConnectionFailureException
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.data.redis.core.ValueOperations
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * 가짜 방문자 한도 — 받은 주소를 남기고 [answer] 를 돌려준다(던지면 그대로 던진다). [calls] 는 물은 수.
 * [escalateCallsAtAsk]: 물을 때 가짜 실행 자리가 이미 받은 호출 수(센 뒤에 부르는가를 본다 — [watch] 로 이을 때만)
 */
class FakeVisitorQuota(var answer: (visitorAddress: String) -> VisitorQuotaResult = { VisitorQuotaResult.ALLOWED }) : VisitorQuotaPort {
    val calls = AtomicInteger()
    val addresses: MutableList<String> = java.util.Collections.synchronizedList(mutableListOf())
    val escalateCallsAtAsk: MutableList<Int> = java.util.Collections.synchronizedList(mutableListOf())
    private var watched: FakeEscalate? = null

    fun watch(escalate: FakeEscalate): FakeVisitorQuota = also { watched = escalate }

    override fun tryUse(visitorAddress: String): VisitorQuotaResult {
        calls.incrementAndGet()
        addresses += visitorAddress
        watched?.let { escalateCallsAtAsk += it.calls.get() }
        return answer(visitorAddress)
    }
}

/** 여러 스레드에서 불러도 되는 가짜 실행 자리 — 부른 수만 센다 */
class ConcurrentEscalate(var answer: () -> EscalateResult = { EscalateResult.Answered(EscalateFixtures.ANSWER, false) }) : EscalatePort {
    override val available: Boolean = true
    override val autoEscalation: Boolean = true
    val calls = AtomicInteger()
    override fun ask(requestId: String, prompt: String, deadline: Instant): EscalateResult {
        calls.incrementAndGet()
        return answer()
    }
}

/**
 * 원자 증가를 지키는 가짜 Redis(계수용) — `opsForValue().increment(key)` 는 키마다 [AtomicLong] 으로 원자적이고,
 * `expire(key, Duration)` · `expire(key, long, TimeUnit)` 은 TTL 을 남기고, `getExpire(key, TimeUnit)` · `opsForValue().get(key)` · `keys(pattern)` ·
 * `hasKey(key)` · `delete(key)` 로 읽는다. 읽기(get)는 한 번 양보한다 — "읽고 나서 올리기"의 경합이 드러나게.
 * [failing] 이 참이면 모든 명령이 [RedisConnectionFailureException] 을 던진다(Redis 가 답하지 않음).
 * 계약(TESTING-visitor-escalation.md): 계수의 구현은 이 명령들만 쓴다(스크립트 · 파이프라인 · 트랜잭션을 쓰지 않는다).
 */
class AtomicFakeRedis {
    @Volatile var failing = false
    val counters = ConcurrentHashMap<String, AtomicLong>()
    val timeToLive = ConcurrentHashMap<String, Duration>()

    private fun checkUp() {
        if (failing) throw RedisConnectionFailureException("fake redis is down")
    }

    private val valueDelegate = mockk<ValueOperations<String, String>>(relaxed = true)
    val valueOperations: ValueOperations<String, String> = object : ValueOperations<String, String> by valueDelegate {
        override fun increment(key: String): Long? {
            checkUp()
            return counters.computeIfAbsent(key) { AtomicLong() }.incrementAndGet()
        }
        override fun increment(key: String, delta: Long): Long? {
            checkUp()
            return counters.computeIfAbsent(key) { AtomicLong() }.addAndGet(delta)
        }
        override fun get(key: Any): String? {
            checkUp()
            Thread.yield()
            return counters[key]?.get()?.toString()
        }
    }

    val redis: StringRedisTemplate = mockk<StringRedisTemplate>(relaxed = true).also { template ->
        every { template.opsForValue() } returns valueOperations
        every { template.expire(any(), any<Duration>()) } answers {
            checkUp()
            val key = firstArg<String>()
            if (counters.containsKey(key)) { timeToLive[key] = secondArg(); true } else false
        }
        every { template.expire(any(), any<Long>(), any<TimeUnit>()) } answers {
            checkUp()
            val key = firstArg<String>()
            if (counters.containsKey(key)) { timeToLive[key] = Duration.ofMillis(thirdArg<TimeUnit>().toMillis(secondArg())); true } else false
        }
        every { template.getExpire(any(), any<TimeUnit>()) } answers {
            checkUp()
            val key = firstArg<String>()
            when {
                !counters.containsKey(key) -> -2L
                else -> timeToLive[key]?.let { secondArg<TimeUnit>().convert(it) } ?: -1L
            }
        }
        every { template.keys(any()) } answers {
            checkUp()
            val pattern = Regex(firstArg<String>().split("*").joinToString(".*") { Regex.escape(it) })
            counters.keys.filter { pattern.matches(it) }.toSet()
        }
        every { template.hasKey(any()) } answers { checkUp(); counters.containsKey(firstArg<String>()) }
        every { template.delete(any<String>()) } answers { checkUp(); timeToLive.remove(firstArg<String>()); counters.remove(firstArg<String>()) != null }
    }

    fun value(key: String): Long? = counters[key]?.get()
}

object VisitorQuotaFixtures {
    const val ADDRESS = "203.0.113.7"
    const val OTHER_ADDRESS = "198.51.100.23"
    /** 테스트의 해시 열쇠(32바이트) */
    val HASH_KEY: ByteArray = "visitor-hash-key-for-tests-0001!".toByteArray(Charsets.UTF_8)

    /** HMAC-SHA256 의 소문자 16진수 */
    fun hmacHex(key: ByteArray, text: String): String = hmac(key, text).joinToString("") { "%02x".format(it) }

    fun hmac(key: ByteArray, text: String): ByteArray =
        Mac.getInstance("HmacSHA256").run { init(SecretKeySpec(key, "HmacSHA256")); doFinal(text.toByteArray(Charsets.UTF_8)) }

    /** 테스트 주소 n 번째 — 문서용 대역 203.0.113.0/24 · 198.51.100.0/24 */
    fun address(index: Int): String = if (index < 250) "203.0.113.${index + 1}" else "198.51.100.${index - 249}"

    val WORDS = setOf("allowed", "per_address_limit", "total_limit", "no_address", "counter_unavailable")
}
